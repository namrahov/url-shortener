package az.urlshortener.service;

import az.urlshortener.dto.cache.CachedUrl;

import java.time.Duration;
import java.util.UUID;

import com.github.benmanes.caffeine.cache.AsyncCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Keeps the L1 (Caffeine) copies of all instances in line: broadcast over Redis Pub/Sub.
 *
 * <p>Whoever changes a mapping publishes its short code on {@link #CHANNEL}; every instance (the publisher included)
 * is subscribed and drops that code from its L1, so its next redirect reads Redis, which already holds the new
 * version. Pub/Sub, not a Kafka consumer group: in a group each message reaches only one instance, but every instance
 * has its own L1 and must see every message.
 *
 * <p><b>Lost messages.</b> Redis Pub/Sub keeps nothing for a subscriber that is not connected: messages sent
 * meanwhile are gone. So L1 is only trusted while the subscription is known to work:
 * <ul>
 *   <li>Lost: the subscription connection dropped (Lettuce reports it, see CacheInvalidationConfig), or this
 *       instance's own heartbeat ping has not come back for {@link #STALE_AFTER} (a connection that hangs without
 *       dropping). From then on L1 is bypassed: redirects read Redis directly.</li>
 *   <li>Back: the first own ping that arrives again proves the subscription is live. Messages sent during the gap
 *       may be missing, so L1 is cleared before it is trusted again.</li>
 * </ul>
 * A message lost without the gap being noticed is still bounded by the L1 TTL (the last safety net).
 */
@Service
public class CacheInvalidationService {

    public static final String CHANNEL = "url-invalidation";

    private static final long HEARTBEAT_INTERVAL_MS = 1000;
    /** Three missed pings in a row: ignores one slow ping, still reacts within seconds. */
    private static final Duration STALE_AFTER = Duration.ofSeconds(3);

    private static final Logger log = LoggerFactory.getLogger(CacheInvalidationService.class);

    private final StringRedisTemplate redis;
    private final AsyncCache<String, CachedUrl> localCache;

    /** Own channel, so each instance gets only its own pings (one message per second, not one per instance). */
    private final String pingChannel = CHANNEL + ":ping:" + UUID.randomUUID();
    /** Not trusted until the subscription has delivered the first ping. */
    private volatile boolean trusted;
    private volatile long lastPingNanos = System.nanoTime();

    public CacheInvalidationService(StringRedisTemplate redis, AsyncCache<String, CachedUrl> urlLocalCache) {
        this.redis = redis;
        this.localCache = urlLocalCache;
    }

    /**
     * Call after the Redis write, so an instance reloading on the message already finds the new version there.
     * The message carries only the code, never the mapping: receivers reload it from Redis.
     */
    public void publish(String shortCode) {
        redis.convertAndSend(CHANNEL, shortCode);
    }

    /** Subscriber side, called for every message on {@link #CHANNEL}. */
    public void onMessage(String shortCode) {
        // Invalidating also drops a load still in flight, so an old mapping read just before the change is not put
        // into L1 when that load completes (it is only handed to the requests already waiting for it).
        localCache.synchronous().invalidate(shortCode);
        log.debug("L1 invalidated: {}", shortCode);
    }

    /** False while invalidations may be getting lost: then do not read L1, go to Redis. */
    public boolean isLocalCacheTrusted() {
        return trusted;
    }

    public String pingChannel() {
        return pingChannel;
    }

    @Scheduled(fixedRate = HEARTBEAT_INTERVAL_MS)
    void heartbeat() {
        try {
            redis.convertAndSend(pingChannel, "ping");
        } catch (RuntimeException e) {
            log.debug("Heartbeat ping not sent: {}", e.getMessage()); // Redis down: the silence check below catches it
        }
        if (trusted && System.nanoTime() - lastPingNanos > STALE_AFTER.toNanos()) {
            distrust("no heartbeat for " + STALE_AFTER.toSeconds() + " s");
        }
    }

    /** Own ping came back through the subscription: it works (again). */
    public void onPing() {
        lastPingNanos = System.nanoTime();
        if (!trusted) {
            synchronized (this) {
                if (!trusted) {
                    // Clear first, trust after: a request must never read a copy that may have missed a message.
                    localCache.synchronous().invalidateAll();
                    trusted = true;
                    log.info("L1 invalidation channel live; L1 cache cleared and in use again");
                }
            }
        }
    }

    /** The Pub/Sub connection dropped (Lettuce reconnects and resubscribes by itself; {@link #onPing} notices). */
    public void onSubscriptionLost() {
        distrust("subscription connection lost");
    }

    private synchronized void distrust(String reason) {
        if (trusted) {
            trusted = false;
            log.warn("L1 invalidation channel down ({}); L1 cache bypassed until it is back", reason);
        }
    }
}
