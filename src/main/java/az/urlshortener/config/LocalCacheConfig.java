package az.urlshortener.config;

import az.urlshortener.dto.cache.CachedUrl;

import java.time.Duration;
import java.time.Instant;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * L1: short code -> {@link CachedUrl} in each instance's own memory, in front of Redis.
 *
 * <p>This is what absorbs a hot key: a link going viral at 500K redirects/s is answered from RAM by every instance,
 * and costs Redis one read per instance per TTL instead of one read per redirect.
 *
 * <p>Async cache on purpose: while a key is being loaded it holds a future, so concurrent misses for the same code
 * wait for that one load instead of each going to Redis and Cassandra (request coalescing / stampede protection
 * within one instance).
 */
@Configuration
public class LocalCacheConfig {

    @Bean
    public AsyncCache<String, CachedUrl> urlLocalCache(CacheProperties properties) {
        return Caffeine.newBuilder()
                .maximumSize(properties.localMaxSize())
                .expireAfter(new UrlExpiry(properties.localTtl(), properties.localNegativeTtl()))
                .buildAsync();
    }

    /** Per-entry lifetime: misses are short-lived, and no entry outlives the link's own expiry. */
    static final class UrlExpiry implements Expiry<String, CachedUrl> {

        private final long ttlNanos;
        private final long negativeTtlNanos;

        UrlExpiry(Duration ttl, Duration negativeTtl) {
            this.ttlNanos = ttl.toNanos();
            this.negativeTtlNanos = negativeTtl.toNanos();
        }

        @Override
        public long expireAfterCreate(String code, CachedUrl value, long currentTime) {
            if (value.isMissing()) {
                return negativeTtlNanos;
            }
            if (value.expiresAt() == null) {
                return ttlNanos;
            }
            long untilExpiry = Duration.between(Instant.now(), value.expiresAt()).toNanos();
            return Math.max(0, Math.min(ttlNanos, untilExpiry));
        }

        @Override
        public long expireAfterUpdate(String code, CachedUrl value, long currentTime, long currentDuration) {
            return expireAfterCreate(code, value, currentTime);
        }

        @Override
        public long expireAfterRead(String code, CachedUrl value, long currentTime, long currentDuration) {
            return currentDuration; // reads do not extend the lifetime
        }
    }
}
