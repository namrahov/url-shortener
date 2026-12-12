package az.urlshortener.repository;

import az.urlshortener.entity.UrlByUserEntity;
import az.urlshortener.entity.UrlEntity;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.data.cassandra.core.query.CassandraPageRequest;
import org.springframework.data.cassandra.core.query.Criteria;
import org.springframework.data.cassandra.core.query.Query;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Repository;

/**
 * CQL for the two tables. Written by hand on top of {@link CassandraOperations} because the interesting parts —
 * {@code IF NOT EXISTS}, {@code USING TTL}, paging state — are options of individual statements.
 */
@Repository
public class UrlRepository {

    private final CassandraOperations cassandra;

    public UrlRepository(CassandraOperations cassandra) {
        this.cassandra = cassandra;
    }

    /**
     * {@code INSERT INTO urls ... [IF NOT EXISTS] [USING TTL n]}.
     *
     * <p>Without {@code IF NOT EXISTS} an INSERT is an upsert: it silently overwrites an existing row. With it, Cassandra
     * runs a lightweight transaction (Paxos among the replicas, ~4 round trips instead of 1) and applies the write only
     * if the row does not exist; an expired row (TTL) counts as not existing.
     *
     * @param ttl null = keep forever; otherwise Cassandra deletes the row by itself when it runs out
     * @return false if {@code ifNotExists} and the short code was already taken
     */
    public boolean insert(UrlEntity url, boolean ifNotExists, Duration ttl) {
        return cassandra.insert(url, options(ifNotExists, ttl)).wasApplied();
    }

    /** Plain upsert into the query table: it is a copy of {@code urls}, uniqueness is decided there. */
    public void insertByUser(UrlByUserEntity url, Duration ttl) {
        cassandra.insert(url, options(false, ttl));
    }

    /** {@code SELECT * FROM urls WHERE short_code = ?} — a single-partition read. */
    public Optional<UrlEntity> findByShortCode(String shortCode) {
        return Optional.ofNullable(cassandra.selectOneById(shortCode, UrlEntity.class));
    }

    /**
     * {@code SELECT * FROM urls_by_user WHERE user_id = ?}, newest first, one page. Cassandra pages with an opaque
     * paging state (where the previous page stopped), not with OFFSET.
     *
     * @param pagingState null for the first page
     */
    public Slice<UrlByUserEntity> findByUser(UUID userId, int limit, ByteBuffer pagingState) {
        Query query = Query.query(Criteria.where("user_id").is(userId))
                .pageRequest(CassandraPageRequest.of(PageRequest.ofSize(limit), pagingState));
        return cassandra.slice(query, UrlByUserEntity.class);
    }

    /**
     * {@code UPDATE urls [USING TTL n] SET long_url = ?, version = ? WHERE short_code = ? IF version = ?}
     *
     * <p>Optimistic locking with an LWT: the write applies only if nobody changed the row since we read it. Two
     * concurrent edits both read version 5; the first one moves it to 6, the second one's {@code IF version = 5} fails.
     *
     * <p>{@code USING TTL}: an UPDATE writes new cells, and new cells get only the TTL given here. Without it, on an
     * expiring link {@code long_url} would live forever while the other columns expire — a half-deleted row.
     *
     * @param expectedVersion null for rows older than the version column ({@code IF version = null} matches them)
     * @param ttl             remaining lifetime of the link; null = never expires
     * @return false if the version no longer matched (or the row is gone)
     */
    public boolean updateLongUrl(String shortCode, String longUrl, long newVersion, Long expectedVersion,
                                 Duration ttl) {
        if (ttl == null) {
            return cassandra.getCqlOperations().execute(
                    "UPDATE urls SET long_url = ?, version = ? WHERE short_code = ? IF version = ?",
                    longUrl, newVersion, shortCode, expectedVersion);
        }
        return cassandra.getCqlOperations().execute(
                "UPDATE urls USING TTL ? SET long_url = ?, version = ? WHERE short_code = ? IF version = ?",
                (int) ttl.toSeconds(), longUrl, newVersion, shortCode, expectedVersion);
    }

    /** Keeps the copy in {@code urls_by_user} in line after {@link #updateLongUrl}. */
    public void updateLongUrlByUser(UUID userId, Instant createdAt, String shortCode, String longUrl, Duration ttl) {
        String where = " SET long_url = ? WHERE user_id = ? AND created_at = ? AND short_code = ?";
        if (ttl == null) {
            cassandra.getCqlOperations().execute("UPDATE urls_by_user" + where, longUrl, userId, createdAt, shortCode);
        } else {
            cassandra.getCqlOperations().execute("UPDATE urls_by_user USING TTL ?" + where,
                    (int) ttl.toSeconds(), longUrl, userId, createdAt, shortCode);
        }
    }

    /**
     * {@code DELETE FROM urls WHERE short_code = ? IF version = ?}: not if the link was changed after we read it.
     *
     * @return false if the version no longer matched (or the row is gone)
     */
    public boolean deleteIfVersion(String shortCode, Long expectedVersion) {
        return cassandra.getCqlOperations().execute(
                "DELETE FROM urls WHERE short_code = ? IF version = ?", shortCode, expectedVersion);
    }

    public void deleteByUser(UUID userId, Instant createdAt, String shortCode) {
        cassandra.getCqlOperations().execute(
                "DELETE FROM urls_by_user WHERE user_id = ? AND created_at = ? AND short_code = ?",
                userId, createdAt, shortCode);
    }

    /** Unconditional delete (tests, cleanup). */
    public void deleteByShortCode(String shortCode) {
        cassandra.deleteById(shortCode, UrlEntity.class);
    }

    private static InsertOptions options(boolean ifNotExists, Duration ttl) {
        InsertOptions.InsertOptionsBuilder builder = InsertOptions.builder();
        if (ifNotExists) {
            builder.withIfNotExists();
        }
        if (ttl != null) {
            builder.ttl(ttl);
        }
        return builder.build();
    }
}
