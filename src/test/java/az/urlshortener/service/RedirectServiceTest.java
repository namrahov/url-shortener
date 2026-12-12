package az.urlshortener.service;

import az.urlshortener.config.CacheProperties;
import az.urlshortener.dto.cache.CachedUrl;
import az.urlshortener.entity.UrlEntity;
import az.urlshortener.exception.UrlNotFoundException;
import az.urlshortener.repository.UrlCacheRepository;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.RedisGuard;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The three cache levels and the change path, with in-memory fakes for Redis, Pub/Sub and Cassandra. */
class RedirectServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final CacheProperties PROPS = new CacheProperties(Duration.ofSeconds(60), Duration.ofSeconds(5),
            1000, Duration.ofHours(24), Duration.ofSeconds(30));

    /** Cassandra stand-in: rows by code, counts reads; {@code duringRead} runs between reading and returning. */
    private static class FakeCassandra extends UrlRepository {
        final Map<String, UrlEntity> rows = new HashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile long delayMs;
        volatile Runnable duringRead;

        FakeCassandra() {
            super(null);
        }

        @Override
        public Optional<UrlEntity> findByShortCode(String shortCode) {
            reads.incrementAndGet();
            Optional<UrlEntity> row = Optional.ofNullable(rows.get(shortCode));
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Runnable hook = duringRead;
            if (hook != null) {
                duringRead = null;
                hook.run();
            }
            return row;
        }
    }

    /** Redis stand-in with the same "only if newer" rule as the Lua script; can be "down". */
    private static final class FakeRedis extends UrlCacheRepository {
        final Map<String, CachedUrl> values = new HashMap<>();
        final Map<String, Duration> ttls = new HashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile boolean down;

        FakeRedis() {
            super(null, null);
        }

        @Override
        public synchronized CachedUrl get(String shortCode) {
            failIfDown();
            reads.incrementAndGet();
            return values.get(shortCode);
        }

        @Override
        public synchronized boolean putIfNewer(String shortCode, CachedUrl url, Duration ttl) {
            failIfDown();
            CachedUrl current = values.get(shortCode);
            if (current != null && current.version() >= url.version()) {
                return false;
            }
            values.put(shortCode, url);
            ttls.put(shortCode, ttl);
            return true;
        }

        private void failIfDown() {
            if (down) {
                throw new RedisConnectionFailureException("down");
            }
        }
    }

    /** Pub/Sub stand-in: records broadcasts; L1 trust is switchable. */
    private static final class FakeInvalidation extends CacheInvalidationService {
        final List<String> published = new CopyOnWriteArrayList<>();
        volatile boolean trusted = true;

        FakeInvalidation(AsyncCache<String, CachedUrl> cache) {
            super(null, cache);
        }

        @Override
        public void publish(String shortCode) {
            published.add(shortCode);
        }

        @Override
        public boolean isLocalCacheTrusted() {
            return trusted;
        }
    }

    private final FakeCassandra cassandra = new FakeCassandra();
    private final FakeRedis redis = new FakeRedis();
    private final AsyncCache<String, CachedUrl> local = Caffeine.newBuilder().buildAsync();
    private final FakeInvalidation invalidation = new FakeInvalidation(local);
    private final RedirectService service = newService(cassandra);

    private RedirectService newService(UrlRepository repository) {
        return new RedirectService(local, redis, repository, new RedisGuard(), invalidation, PROPS,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private UrlEntity row(String code, String longUrl, Instant expiresAt, long version) {
        UrlEntity url = new UrlEntity(code, longUrl, NOW.minusSeconds(3600), expiresAt, null, version);
        cassandra.rows.put(code, url);
        return url;
    }

    private UrlEntity row(String code, String longUrl) {
        return row(code, longUrl, null, 1);
    }

    // --- read path ---

    @Test
    void cassandraHitFillsRedisAndLocal() {
        row("abc", "https://example.com");

        assertThat(service.resolve("abc")).isEqualTo("https://example.com");

        assertThat(redis.values.get("abc").longUrl()).isEqualTo("https://example.com");
        assertThat(redis.ttls.get("abc")).isEqualTo(Duration.ofHours(24));
        assertThat(local.synchronous().getIfPresent("abc")).isNotNull();
    }

    @Test
    void localHitTouchesNeitherRedisNorCassandra() {
        row("abc", "https://example.com");
        service.resolve("abc");
        int redisReads = redis.reads.get();

        for (int i = 0; i < 100; i++) {
            service.resolve("abc");
        }

        assertThat(cassandra.reads).hasValue(1);
        assertThat(redis.reads).hasValue(redisReads);
    }

    @Test
    void redisHitSkipsCassandra() {
        redis.values.put("abc", new CachedUrl("https://from-redis.example", null, 1));

        assertThat(service.resolve("abc")).isEqualTo("https://from-redis.example");
        assertThat(cassandra.reads).hasValue(0);
    }

    @Test
    void unknownCodeIsNegativelyCachedWithShortTtl() {
        assertThatThrownBy(() -> service.resolve("nope")).isInstanceOf(UrlNotFoundException.class);
        assertThatThrownBy(() -> service.resolve("nope")).isInstanceOf(UrlNotFoundException.class);

        assertThat(cassandra.reads).hasValue(1);
        assertThat(redis.values.get("nope").isMissing()).isTrue();
        assertThat(redis.ttls.get("nope")).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void redisTtlNeverOutlivesTheLink() {
        row("soon", "https://example.com", NOW.plusSeconds(90), 1);

        service.resolve("soon");

        assertThat(redis.ttls.get("soon")).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void expiredLinkIsNotFoundEvenIfTheRowIsStillThere() {
        row("old", "https://example.com", NOW.minusMillis(1), 1); // TTL rounding: row outlives expiresAt briefly

        assertThatThrownBy(() -> service.resolve("old")).isInstanceOf(UrlNotFoundException.class);
    }

    @Test
    void expiredCachedCopyIsNotServed() {
        redis.values.put("old", new CachedUrl("https://example.com", NOW.minusSeconds(1), 1));

        assertThatThrownBy(() -> service.resolve("old")).isInstanceOf(UrlNotFoundException.class);
    }

    @Test
    void redisDownFallsBackToCassandra() {
        row("abc", "https://example.com");
        redis.down = true;

        assertThat(service.resolve("abc")).isEqualTo("https://example.com");
        assertThat(redis.values).isEmpty();
    }

    @Test
    void concurrentMissesForOneCodeLoadItOnce() throws Exception {
        row("viral", "https://example.com/viral");
        cassandra.delayMs = 200;
        int threads = 32;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return service.resolve("viral");
                }));
            }
            start.countDown();
            for (Future<String> r : results) {
                assertThat(r.get()).isEqualTo("https://example.com/viral");
            }
        }

        assertThat(cassandra.reads).hasValue(1);
        assertThat(redis.reads).hasValue(1);
    }

    @Test
    void failedLoadIsNotCached() {
        FakeCassandra broken = new FakeCassandra() {
            int calls;

            @Override
            public Optional<UrlEntity> findByShortCode(String shortCode) {
                if (calls++ == 0) {
                    throw new IllegalStateException("Cassandra timeout");
                }
                return Optional.of(new UrlEntity(shortCode, "https://example.com", NOW, null, null, 1L));
            }
        };
        RedirectService svc = newService(broken);

        assertThatThrownBy(() -> svc.resolve("abc")).isInstanceOf(IllegalStateException.class);
        assertThat(svc.resolve("abc")).isEqualTo("https://example.com");
    }

    @Test
    void untrustedLocalCacheIsBypassed() {
        row("abc", "https://example.com");
        invalidation.trusted = false; // invalidation messages may be getting lost

        service.resolve("abc");
        service.resolve("abc");
        service.resolve("abc");

        assertThat(redis.reads).hasValue(3);
        assertThat(local.synchronous().getIfPresent("abc")).isNull();
    }

    // --- change path ---

    @Test
    void updateIsVisibleImmediatelyAndBroadcast() {
        row("abc", "https://old.example");
        service.resolve("abc"); // cached in L1 and Redis

        UrlEntity updated = row("abc", "https://new.example", null, 2);
        service.onUpdated("abc", CachedUrl.of(updated));

        assertThat(service.resolve("abc")).isEqualTo("https://new.example");
        assertThat(redis.values.get("abc").version()).isEqualTo(2);
        assertThat(invalidation.published).containsExactly("abc");
    }

    @Test
    void staleReaderCannotPutTheOldMappingBackIntoRedis() {
        row("abc", "https://old.example");
        // The race from the design: our read gets version 1 from Cassandra, then — before we fill the caches — an
        // update stores version 2 and runs its invalidation.
        cassandra.duringRead = () -> {
            UrlEntity updated = row("abc", "https://new.example", null, 2);
            service.onUpdated("abc", CachedUrl.of(updated));
        };

        String servedToTheRacingRequest = service.resolve("abc");

        assertThat(servedToTheRacingRequest).isEqualTo("https://old.example"); // it started before the update
        assertThat(redis.values.get("abc").longUrl()).isEqualTo("https://new.example"); // fill refused
        assertThat(service.resolve("abc")).isEqualTo("https://new.example"); // and L1 did not keep v1 either
    }

    @Test
    void deletedLinkIsGoneAtOnceAndCannotBeRevivedByAStaleReader() {
        row("abc", "https://example.com");
        service.resolve("abc");
        cassandra.duringRead = () -> {
            cassandra.rows.remove("abc");
            service.onDeleted("abc", 2);
        };
        local.synchronous().invalidate("abc");
        redis.values.remove("abc");

        service.resolve("abc"); // read v1, then the delete happened

        assertThat(redis.values.get("abc").isMissing()).isTrue();
        assertThat(redis.ttls.get("abc")).isEqualTo(Duration.ofSeconds(30));
        assertThatThrownBy(() -> service.resolve("abc")).isInstanceOf(UrlNotFoundException.class);
    }

    @Test
    void createReplacesAnEarlierNegativeEntry() {
        assertThatThrownBy(() -> service.resolve("promo")).isInstanceOf(UrlNotFoundException.class);
        UrlEntity created = row("promo", "https://example.com/promo", null, NOW.toEpochMilli());

        service.onCreated("promo", CachedUrl.of(created));

        assertThat(service.resolve("promo")).isEqualTo("https://example.com/promo");
        assertThat(redis.ttls.get("promo")).isEqualTo(Duration.ofSeconds(30)); // short: only a fence
    }

    @Test
    void codeCreatedAgainAfterDeletionOutranksTheDeletedMarker() {
        service.onDeleted("abc", NOW.toEpochMilli()); // deleted at NOW
        UrlEntity recreated = row("abc", "https://again.example", null, NOW.toEpochMilli() + 5);

        service.onCreated("abc", CachedUrl.of(recreated));

        assertThat(service.resolve("abc")).isEqualTo("https://again.example");
    }

    @Test
    void redisDownDuringAChangeStillInvalidatesL1() {
        row("abc", "https://old.example");
        service.resolve("abc");
        redis.down = true;

        UrlEntity updated = row("abc", "https://new.example", null, 2);
        service.onUpdated("abc", CachedUrl.of(updated));

        assertThat(local.synchronous().getIfPresent("abc")).isNull();
        assertThat(service.resolve("abc")).isEqualTo("https://new.example"); // from Cassandra
    }
}
