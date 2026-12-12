package az.urlshortener.dto.cache;

import az.urlshortener.entity.UrlEntity;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;

/**
 * What the redirect path caches per short code, in Caffeine and (as JSON) in Redis under {@code url:{code}}.
 *
 * <p>{@code longUrl == null} is a negative entry: "this code does not exist". Caching misses stops repeated lookups
 * of unknown codes (typos, scanners) from all reaching Cassandra, but such entries must be short-lived: the code may
 * be created a moment later (a custom alias someone checked before claiming it).
 *
 * @param expiresAt null = never expires
 */
public record CachedUrl(String longUrl, Instant expiresAt) {

    private static final CachedUrl MISSING = new CachedUrl(null, null);

    public static CachedUrl of(UrlEntity url) {
        return new CachedUrl(url.longUrl(), url.expiresAt());
    }

    public static CachedUrl missing() {
        return MISSING;
    }

    @JsonIgnore // not a JSON property
    public boolean isMissing() {
        return longUrl == null;
    }

    public boolean isExpiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
