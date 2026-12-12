package az.urlshortener.repository;

import az.urlshortener.dto.cache.CachedUrl;

import java.time.Duration;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * L2: {@code url:{code}} -> JSON of {@link CachedUrl}, shared by all instances. Calls go through {@code RedisGuard}.
 */
@Repository
public class UrlCacheRepository {

    private final StringRedisTemplate redis;
    private final JsonMapper json;

    public UrlCacheRepository(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
    }

    /** @return null if the key is absent (a cache miss, not "code does not exist") */
    public CachedUrl get(String shortCode) {
        String value = redis.opsForValue().get(key(shortCode));
        return value == null ? null : json.readValue(value, CachedUrl.class);
    }

    /** {@code SET url:{code} json PX ttl} */
    public void put(String shortCode, CachedUrl url, Duration ttl) {
        redis.opsForValue().set(key(shortCode), json.writeValueAsString(url), ttl);
    }

    public void delete(String shortCode) {
        redis.delete(key(shortCode));
    }

    static String key(String shortCode) {
        return "url:" + shortCode;
    }
}
