package az.urlshortener.repository;

import az.urlshortener.dto.cache.CachedUrl;

import java.time.Duration;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * L2: {@code url:{code}} -> JSON of {@link CachedUrl}, shared by all instances. Calls go through {@code RedisGuard}.
 */
@Repository
public class UrlCacheRepository {

    /**
     * KEYS: url:{code}. ARGV: json, version, ttlMs. Writes only if Redis holds no copy or an older one; 1 = written.
     *
     * <p>This is the fix for the invalidation race: a reader loads version 5 from Cassandra, an update writes version 6
     * (and puts it here), then the slow reader tries to cache its version 5 — and is refused, because the
     * check-and-set runs atomically inside Redis. With a plain DEL on update instead, the reader's late SET would
     * put the old mapping back for the whole TTL.
     */
    private static final RedisScript<Long> SET_IF_NEWER = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1])
            if current then
              local ok, decoded = pcall(cjson.decode, current)
              if ok and type(decoded) == 'table' and tonumber(decoded.version)
                 and tonumber(decoded.version) >= tonumber(ARGV[2]) then
                return 0
              end
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            return 1
            """, Long.class);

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

    /**
     * Caches {@code url} unless Redis already holds the same or a newer version.
     *
     * @return true if written
     */
    public boolean putIfNewer(String shortCode, CachedUrl url, Duration ttl) {
        Long written = redis.execute(SET_IF_NEWER, List.of(key(shortCode)), json.writeValueAsString(url),
                String.valueOf(url.version()), String.valueOf(ttl.toMillis()));
        return written != null && written == 1;
    }

    static String key(String shortCode) {
        return "url:" + shortCode;
    }
}
