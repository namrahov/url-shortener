package az.urlshortener.repository;

import az.urlshortener.entity.UrlByUserEntity;
import az.urlshortener.entity.UrlEntity;

import java.nio.ByteBuffer;
import java.time.Duration;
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
