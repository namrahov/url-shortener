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

/** The three cache levels with in-memory fakes for Redis and Cassandra. */
class RedirectServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final CacheProperties PROPS = new CacheProperties(Duration.ofSeconds(60), Duration.ofSeconds(5),
            1000, Duration.ofHours(24), Duration.ofSeconds(30));

    /** Cassandra stand-in: rows by code, counts reads, can be slowed down. */
    private static class FakeCassandra extends UrlRepository {
        final Map<String, UrlEntity> rows = new HashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile long delayMs;

        FakeCassandra() {
            super(null);
        }

        @Override
        public Optional<UrlEntity> findByShortCode(String shortCode) {
            reads.incrementAndGet();
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return Optional.ofNullable(rows.get(shortCode));
        }
    }

    /** Redis stand-in: values with their TTL; can be "down". */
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
        public synchronized void put(String shortCode, CachedUrl url, Duration ttl) {
            failIfDown();
            values.put(shortCode, url);
            ttls.put(shortCode, ttl);
        }

        @Override
        public synchronized void delete(String shortCode) {
            failIfDown();
            values.remove(shortCode);
        }

        private void failIfDown() {
            if (down) {
                throw new RedisConnectionFailureException("down");
            }
        }
    }

    private final FakeCassandra cassandra = new FakeCassandra();
    private final FakeRedis redis = new FakeRedis();
    private final AsyncCache<String, CachedUrl> local = Caffeine.newBuilder().buildAsync();
    private final RedirectService service = new RedirectService(local, redis, cassandra, new RedisGuard(), PROPS,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private void row(String code, String longUrl, Instant expiresAt) {
        cassandra.rows.put(code, new UrlEntity(code, longUrl, NOW.minusSeconds(3600), expiresAt, null));
    }

    @Test
    void cassandraHitFillsRedisAndLocal() {
        row("abc", "https://example.com", null);

        assertThat(service.resolve("abc")).isEqualTo("https://example.com");

        assertThat(redis.values.get("abc").longUrl()).isEqualTo("https://example.com");
        assertThat(redis.ttls.get("abc")).isEqualTo(Duration.ofHours(24));
        assertThat(local.synchronous().getIfPresent("abc")).isNotNull();
    }

    @Test
    void localHitTouchesNeitherRedisNorCassandra() {
        row("abc", "https://example.com", null);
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
        redis.values.put("abc", new CachedUrl("https://from-redis.example", null));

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
    void evictRemovesANegativeEntryEverywhere() {
        assertThatThrownBy(() -> service.resolve("promo")).isInstanceOf(UrlNotFoundException.class);
        row("promo", "https://example.com/promo", null); // created after someone looked it up

        service.evict("promo");

        assertThat(service.resolve("promo")).isEqualTo("https://example.com/promo");
    }

    @Test
    void redisTtlNeverOutlivesTheLink() {
        row("soon", "https://example.com", NOW.plusSeconds(90));

        service.resolve("soon");

        assertThat(redis.ttls.get("soon")).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void expiredLinkIsNotFoundEvenIfTheRowIsStillThere() {
        row("old", "https://example.com", NOW.minusMillis(1)); // TTL rounding: row outlives expiresAt briefly

        assertThatThrownBy(() -> service.resolve("old")).isInstanceOf(UrlNotFoundException.class);
    }

    @Test
    void expiredCachedCopyIsNotServed() {
        redis.values.put("old", new CachedUrl("https://example.com", NOW.minusSeconds(1)));

        assertThatThrownBy(() -> service.resolve("old")).isInstanceOf(UrlNotFoundException.class);
    }

    @Test
    void redisDownFallsBackToCassandra() {
        row("abc", "https://example.com", null);
        redis.down = true;

        assertThat(service.resolve("abc")).isEqualTo("https://example.com");
        assertThat(redis.values).isEmpty();
    }

    @Test
    void concurrentMissesForOneCodeLoadItOnce() throws Exception {
        row("viral", "https://example.com/viral", null);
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
                return Optional.of(new UrlEntity(shortCode, "https://example.com", NOW, null, null));
            }
        };
        var svc = new RedirectService(Caffeine.newBuilder().buildAsync(), redis, broken, new RedisGuard(), PROPS,
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> svc.resolve("abc")).isInstanceOf(IllegalStateException.class);
        assertThat(svc.resolve("abc")).isEqualTo("https://example.com");
    }
}
