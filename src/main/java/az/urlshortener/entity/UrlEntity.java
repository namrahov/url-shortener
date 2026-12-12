package az.urlshortener.entity;

import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKey;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of the {@code urls} table: short code -> long URL. {@code short_code} is the partition key, so a lookup by
 * code goes straight to the replicas that own it.
 *
 * @param expiresAt null = never expires
 * @param userId    null = created anonymously (such links cannot be changed or deleted)
 * @param version   raised on every change, see {@link #nextVersion}; null on rows older than the column
 */
@Table("urls")
public record UrlEntity(
        @PrimaryKey("short_code") String shortCode,
        @Column("long_url") String longUrl,
        @Column("created_at") Instant createdAt,
        @Column("expires_at") Instant expiresAt,
        @Column("user_id") UUID userId,
        @Column("version") Long version) {

    public long versionOrZero() {
        return version == null ? 0 : version;
    }

    /**
     * Next version: above the current one and at least the current time in ms. Time-based rather than a plain counter,
     * so that a code deleted and then created again starts above the deleted one's version (which caches may still
     * hold as a "deleted" marker).
     */
    public static long nextVersion(long current, Instant now) {
        return Math.max(current + 1, now.toEpochMilli());
    }
}
