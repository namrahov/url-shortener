package az.urlshortener.util;

import az.urlshortener.config.UrlShortenerProperties;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Leases a Snowflake worker id (0..1023) from Redis so that no two running instances use the same one.
 *
 * <p>Per worker id there are two keys:
 * <ul>
 *   <li>{@code <prefix><id>} — the lease: {@code SET key token NX PX ttl}. Only one instance gets it; it expires by
 *       itself if the owner crashes. Renewal and release check the token, so an instance can never extend or delete a
 *       lease that has meanwhile gone to someone else.</li>
 *   <li>{@code <prefix><id>:bound} — the highest timestamp the owner may put into an id (never expires). The next
 *       owner only issues ids with later timestamps. This is the fencing: even if an old owner wakes up from a GC
 *       pause and an id slips out before it notices, that id's timestamp is below the new owner's range.</li>
 * </ul>
 *
 * <p>Remaining risks, covered by the optional {@code INSERT ... IF NOT EXISTS} on generated codes: Redis losing the
 * keys (crash between AOF fsyncs, failover to a lagging replica) and large wall-clock skew between instances.
 */
@Component
public class WorkerIdLeaseService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerIdLeaseService.class);

    private static final int WORKER_ID_COUNT = (int) SnowflakeIdGenerator.MAX_WORKER_ID + 1;

    /** Safety margin: the local lease ends this much before Redis expires the key. */
    private static final long SAFETY_MARGIN_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** KEYS: lease, bound. ARGV: token, ttlMs, reservedUntilMs. Returns the previous bound, or -1 if the id is taken. */
    private static final RedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            if not redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then
              return -1
            end
            local prev = tonumber(redis.call('GET', KEYS[2]) or '0')
            redis.call('SET', KEYS[2], string.format('%.0f', math.max(prev, tonumber(ARGV[3]))))
            return prev
            """, Long.class);

    /** KEYS: lease, bound. ARGV: token, ttlMs, reservedUntilMs. Returns 1 if still ours and renewed, 0 if lost. */
    private static final RedisScript<Long> RENEW = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return 0
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            local prev = tonumber(redis.call('GET', KEYS[2]) or '0')
            if tonumber(ARGV[3]) > prev then
              redis.call('SET', KEYS[2], ARGV[3])
            end
            return 1
            """, Long.class);

    /** KEYS: lease, bound. ARGV: token, lastUsedMs. Lowers the bound to what was actually used, frees the id. */
    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return 0
            end
            redis.call('SET', KEYS[2], ARGV[2])
            redis.call('DEL', KEYS[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final SnowflakeIdGenerator generator;
    private final String keyPrefix;
    private final long ttlMs;
    private final long renewIntervalMs;

    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    /** Guarded by {@code this}. -1 = no lease. */
    private long workerId = -1;
    private String token;

    public WorkerIdLeaseService(StringRedisTemplate redis, SnowflakeIdGenerator generator,
                                UrlShortenerProperties properties) {
        this.redis = redis;
        this.generator = generator;
        this.keyPrefix = properties.snowflake().leaseKeyPrefix();
        this.ttlMs = properties.snowflake().leaseTtl().toMillis();
        this.renewIntervalMs = properties.snowflake().renewInterval().toMillis();
    }

    /** Current worker id, or -1 when this instance holds no lease. */
    public synchronized long workerId() {
        return workerId;
    }

    /** Acquires a lease if there is none, renews it otherwise. Runs every renew-interval. */
    synchronized void tick() {
        try {
            if (workerId < 0) {
                acquire();
            } else {
                renew();
            }
        } catch (RuntimeException e) {
            // Redis unreachable: keep the current lease until it runs out on its own (validUntilNanos), retry next tick.
            log.warn("Worker id lease {} failed: {}", workerId < 0 ? "acquisition" : "renewal", e.toString());
        }
    }

    private void acquire() {
        String newToken = UUID.randomUUID().toString();
        // Random starting point: instances starting together do not all fight over id 0, 1, 2, ...
        int offset = ThreadLocalRandom.current().nextInt(WORKER_ID_COUNT);

        for (int i = 0; i < WORKER_ID_COUNT; i++) {
            int id = (offset + i) % WORKER_ID_COUNT;
            long startNanos = System.nanoTime();
            long reservedUntilMs = System.currentTimeMillis() + ttlMs;

            Long previousBound = redis.execute(ACQUIRE, keys(id), newToken, String.valueOf(ttlMs),
                    String.valueOf(reservedUntilMs));
            if (previousBound != null && previousBound >= 0) {
                workerId = id;
                token = newToken;
                generator.activate(id, previousBound, reservedUntilMs, validUntil(startNanos));
                log.info("Leased Snowflake worker id {} (ids after {} ms)", id, previousBound);
                return;
            }
        }
        log.error("All {} Snowflake worker ids are leased; this instance cannot create short URLs", WORKER_ID_COUNT);
    }

    private void renew() {
        long startNanos = System.nanoTime();
        long reservedUntilMs = System.currentTimeMillis() + ttlMs;

        Long renewed = redis.execute(RENEW, keys(workerId), token, String.valueOf(ttlMs),
                String.valueOf(reservedUntilMs));
        if (renewed != null && renewed == 1) {
            generator.extend(reservedUntilMs, validUntil(startNanos));
        } else {
            // Expired (e.g. after a long pause) and possibly taken by another instance: stop at once.
            generator.deactivate();
            log.warn("Lost the lease on Snowflake worker id {}; acquiring a new one", workerId);
            workerId = -1;
            token = null;
            acquire();
        }
    }

    private synchronized void release() {
        if (workerId < 0) {
            return;
        }
        long lastUsedMs = generator.deactivate();
        try {
            redis.execute(RELEASE, keys(workerId), token, String.valueOf(lastUsedMs));
            log.info("Released Snowflake worker id {}", workerId);
        } catch (RuntimeException e) {
            log.warn("Could not release Snowflake worker id {}; it frees up when the lease expires", workerId, e);
        }
        workerId = -1;
        token = null;
    }

    /** Request start + TTL - margin: Redis starts the TTL later than we sent the command, so we stop first. */
    private long validUntil(long startNanos) {
        return startNanos + TimeUnit.MILLISECONDS.toNanos(ttlMs) - SAFETY_MARGIN_NANOS;
    }

    private List<String> keys(long id) {
        return List.of(keyPrefix + id, keyPrefix + id + ":bound");
    }

    // --- lifecycle: lease before the web server takes traffic, release after it stopped ---

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "worker-id-lease");
            t.setDaemon(true);
            return t;
        });
        tick(); // synchronously, so the first request can already create URLs
        scheduler.scheduleWithFixedDelay(this::tick, renewIntervalMs, renewIntervalMs, TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdownNow();
        release();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Lower than the web server's phases: starts before it, stops after it. */
    @Override
    public int getPhase() {
        return 0;
    }
}
