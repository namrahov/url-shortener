package az.urlshortener.service;

import az.urlshortener.config.CacheProperties;
import az.urlshortener.dto.cache.CachedUrl;
import az.urlshortener.exception.CacheUnavailableException;
import az.urlshortener.exception.UrlNotFoundException;
import az.urlshortener.repository.UrlCacheRepository;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.RedisGuard;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.github.benmanes.caffeine.cache.AsyncCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Read path of a redirect, cache-aside over three levels:
 * <pre>
 *   L1 Caffeine (this instance's RAM)  ->  L2 Redis (shared)  ->  Cassandra (source of truth)
 * </pre>
 * A miss on one level is filled from the next one down, and the answer is written back on the way up.
 */
@Service
public class RedirectService {

    private final AsyncCache<String, CachedUrl> localCache;
    private final UrlCacheRepository redisCache;
    private final UrlRepository urlRepository;
    private final RedisGuard redisGuard;
    private final CacheProperties properties;
    private final Clock clock;

    @Autowired
    public RedirectService(AsyncCache<String, CachedUrl> urlLocalCache, UrlCacheRepository redisCache,
                           UrlRepository urlRepository, RedisGuard redisGuard, CacheProperties properties) {
        this(urlLocalCache, redisCache, urlRepository, redisGuard, properties, Clock.systemUTC());
    }

    RedirectService(AsyncCache<String, CachedUrl> localCache, UrlCacheRepository redisCache,
                    UrlRepository urlRepository, RedisGuard redisGuard, CacheProperties properties, Clock clock) {
        this.localCache = localCache;
        this.redisCache = redisCache;
        this.urlRepository = urlRepository;
        this.redisGuard = redisGuard;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * @return the long URL to redirect to
     * @throws UrlNotFoundException unknown or expired code
     */
    public String resolve(String shortCode) {
        CachedUrl url = getFromLocalCache(shortCode);
        // Checked on every hit, not only when loading: a cached copy may be read after the link expired.
        if (url.isMissing() || url.isExpiredAt(clock.instant())) {
            throw new UrlNotFoundException(shortCode);
        }
        return url.longUrl();
    }

    /**
     * Drops a code from this instance's L1 and from Redis. Called after a create, so that a negative entry ("does not
     * exist") cached before the code was created does not keep answering 404. Other instances' L1 negative entries
     * still live up to local-negative-ttl (a few seconds) until invalidation events exist.
     */
    public void evict(String shortCode) {
        localCache.synchronous().invalidate(shortCode);
        redisGuard.runQuietly(() -> redisCache.delete(shortCode));
    }

    /**
     * L1, with request coalescing: the first request that misses a code puts a future into the cache and loads it on
     * its own thread; concurrent requests for the same code find that future and wait for it instead of loading again.
     */
    private CachedUrl getFromLocalCache(String shortCode) {
        CompletableFuture<CachedUrl> mine = new CompletableFuture<>();
        CompletableFuture<CachedUrl> existing = localCache.asMap().putIfAbsent(shortCode, mine);
        if (existing != null) {
            return join(existing);
        }
        try {
            mine.complete(loadFromRedisOrCassandra(shortCode));
        } catch (RuntimeException e) {
            mine.completeExceptionally(e); // failed futures are removed, the next request tries again
            throw e;
        }
        return join(mine);
    }

    /** L2, then Cassandra. */
    private CachedUrl loadFromRedisOrCassandra(String shortCode) {
        boolean redisUp = true;
        try {
            CachedUrl cached = redisGuard.call(() -> redisCache.get(shortCode));
            if (cached != null) {
                return cached;
            }
        } catch (CacheUnavailableException e) {
            // Redis down or breaker open: redirects keep working from Cassandra, just slower.
            redisUp = false;
        }

        Instant now = clock.instant();
        CachedUrl loaded = urlRepository.findByShortCode(shortCode)
                .map(CachedUrl::of)
                // Cassandra's TTL rounds up to whole seconds, so the row can outlive expiresAt by up to a second.
                .filter(url -> !url.isExpiredAt(now))
                .orElse(CachedUrl.missing());

        if (redisUp) {
            Duration ttl = redisTtl(loaded, now);
            if (!ttl.isZero()) {
                redisGuard.runQuietly(() -> redisCache.put(shortCode, loaded, ttl));
            }
        }
        return loaded;
    }

    /** Short for misses; never beyond the link's own expiry. */
    private Duration redisTtl(CachedUrl url, Instant now) {
        if (url.isMissing()) {
            return properties.redisNegativeTtl();
        }
        if (url.expiresAt() == null) {
            return properties.redisTtl();
        }
        Duration untilExpiry = Duration.between(now, url.expiresAt());
        return untilExpiry.compareTo(properties.redisTtl()) < 0 ? untilExpiry : properties.redisTtl();
    }

    private static CachedUrl join(CompletableFuture<CachedUrl> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}
