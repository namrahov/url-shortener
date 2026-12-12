package az.urlshortener.entity;

import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code urls_by_user}: the same link as in {@code urls}, laid out for "a user's links, newest first". */
@Table("urls_by_user")
public record UrlByUserEntity(
        @PrimaryKeyColumn(name = "user_id", ordinal = 0, type = PrimaryKeyType.PARTITIONED) UUID userId,
        @PrimaryKeyColumn(name = "created_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                ordering = Ordering.DESCENDING) Instant createdAt,
        @PrimaryKeyColumn(name = "short_code", ordinal = 2, type = PrimaryKeyType.CLUSTERED) String shortCode,
        @Column("long_url") String longUrl,
        @Column("expires_at") Instant expiresAt) {

    public static UrlByUserEntity of(UrlEntity url) {
        return new UrlByUserEntity(url.userId(), url.createdAt(), url.shortCode(), url.longUrl(), url.expiresAt());
    }
}
