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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Read path of a redirect, cache-aside over three levels:
 * <pre>
 *   L1 Caffeine (this instance's RAM)  ->  L2 Redis (shared)  ->  Cassandra (source of truth)
 * </pre>
 * A miss on one level is filled from the next one down, and the answer is written back on the way up.
 *
 * <p>And what a change (create, update, delete) does to the caches, in this order, after Cassandra accepted it:
 * <ol>
 *   <li>Redis gets the new state with its version (write-through, not DEL: see {@link UrlCacheRepository});</li>
 *   <li>this instance drops the code from L1;</li>
 *   <li>a Pub/Sub broadcast makes every other instance drop it from L1.</li>
 * </ol>
 */
@Service
public class RedirectService {

    private static final Logger log = LoggerFactory.getLogger(RedirectService.class);

    private final AsyncCache<String, CachedUrl> localCache;
    private final UrlCacheRepository redisCache;
    private final UrlRepository urlRepository;
    private final RedisGuard redisGuard;
    private final CacheInvalidationService invalidation;
    private final CacheProperties properties;
    private final Clock clock;

    @Autowired
    public RedirectService(AsyncCache<String, CachedUrl> urlLocalCache, UrlCacheRepository redisCache,
                           UrlRepository urlRepository, RedisGuard redisGuard, CacheInvalidationService invalidation,
                           CacheProperties properties) {
        this(urlLocalCache, redisCache, urlRepository, redisGuard, invalidation, properties, Clock.systemUTC());
    }

    RedirectService(AsyncCache<String, CachedUrl> localCache, UrlCacheRepository redisCache,
                    UrlRepository urlRepository, RedisGuard redisGuard, CacheInvalidationService invalidation,
                    CacheProperties properties, Clock clock) {
        this.localCache = localCache;
        this.redisCache = redisCache;
        this.urlRepository = urlRepository;
        this.redisGuard = redisGuard;
        this.invalidation = invalidation;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * @return the long URL to redirect to
     * @throws UrlNotFoundException unknown, deleted or expired code
     */
    public String resolve(String shortCode) {
        // While invalidation messages may be getting lost, an L1 copy could be outdated: skip L1 altogether.
        CachedUrl url = invalidation.isLocalCacheTrusted()
                ? getFromLocalCache(shortCode)
                : loadFromRedisOrCassandra(shortCode);
        // Checked on every hit, not only when loading: a cached copy may be read after the link expired.
        if (url.isMissing() || url.isExpiredAt(clock.instant())) {
            throw new UrlNotFoundException(shortCode);
        }
        return url.longUrl();
    }

    // --- after a change ---

    /**
     * A new link. Fences off a cached "does not exist" from before (typical for a custom alias someone looked up
     * before claiming it). Only for a short time: caching every new link for a day would fill Redis with links
     * nobody clicks; after that the normal read path caches it on first use.
     */
    public void onCreated(String shortCode, CachedUrl created) {
        publishChange(shortCode, created, properties.redisNegativeTtl());
    }

    /** A changed target: cached for the normal TTL, since the link is evidently in use. */
    public void onUpdated(String shortCode, CachedUrl updated) {
        publishChange(shortCode, updated, redisTtl(updated, clock.instant()));
    }

    /**
     * A deleted link: a "deleted" marker with the deletion's version, which outranks any copy of the link a slow
     * reader may still try to cache. It only has to outlive such in-flight reads, so it is short-lived.
     */
    public void onDeleted(String shortCode, long deletionVersion) {
        publishChange(shortCode, CachedUrl.deleted(deletionVersion), properties.redisNegativeTtl());
    }

    private void publishChange(String shortCode, CachedUrl newState, Duration redisTtl) {
        try {
            redisGuard.call(() -> redisCache.putIfNewer(shortCode, newState, redisTtl));
        } catch (CacheUnavailableException e) {
            // Cassandra has the change, Redis may still hold the old copy until its TTL. A production system would
            // retry this from a durable queue (outbox); here the TTL is the bound.
            log.error("Could not update the Redis copy of {} after a change; it may be stale for up to {}",
                    shortCode, properties.redisTtl(), e);
        }
        localCache.synchronous().invalidate(shortCode);
        redisGuard.runQuietly(() -> invalidation.publish(shortCode));
    }

    // --- read path ---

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
            if (ttl.isPositive()) {
                // If a change happened since our read, Redis holds a newer version and refuses this one.
                redisGuard.runQuietly(() -> redisCache.putIfNewer(shortCode, loaded, ttl));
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
