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
 * @param userId    null = created anonymously
 */
@Table("urls")
public record UrlEntity(
        @PrimaryKey("short_code") String shortCode,
        @Column("long_url") String longUrl,
        @Column("created_at") Instant createdAt,
        @Column("expires_at") Instant expiresAt,
        @Column("user_id") UUID userId) {
}
