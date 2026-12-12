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
 * @param version   the row's version; a negative entry for a code that never existed has 0, one for a deleted link
 *                  has the deletion's version. Redis keeps the higher version when two writers race.
 */
public record CachedUrl(String longUrl, Instant expiresAt, long version) {

    private static final CachedUrl MISSING = new CachedUrl(null, null, 0);

    public static CachedUrl of(UrlEntity url) {
        return new CachedUrl(url.longUrl(), url.expiresAt(), url.versionOrZero());
    }

    /** Not found in Cassandra. */
    public static CachedUrl missing() {
        return MISSING;
    }

    /** Deleted on purpose: a negative entry that outranks every copy read before the deletion. */
    public static CachedUrl deleted(long version) {
        return new CachedUrl(null, null, version);
    }

    @JsonIgnore // not a JSON property
    public boolean isMissing() {
        return longUrl == null;
    }

    public boolean isExpiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
