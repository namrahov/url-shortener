package az.urlshortener.service;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.dto.cache.CachedUrl;
import az.urlshortener.entity.UrlByUserEntity;
import az.urlshortener.entity.UrlEntity;
import az.urlshortener.exception.AliasAlreadyTakenException;
import az.urlshortener.exception.ConcurrentUrlChangeException;
import az.urlshortener.exception.InvalidRequestException;
import az.urlshortener.exception.NotUrlOwnerException;
import az.urlshortener.exception.UrlNotFoundException;
import az.urlshortener.exception.WorkerIdUnavailableException;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.Base62;
import az.urlshortener.util.SnowflakeIdGenerator;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Service;

/**
 * URL creation is synchronous: the caller needs the short link in the response, and ~116 creations/s on average is
 * far too little to justify a queue (which would force polling or webhooks on the client). The response is sent only
 * after Cassandra accepted the write, so a returned link always resolves.
 */
@Service
public class UrlService {

    private static final Logger log = LoggerFactory.getLogger(UrlService.class);

    /** Cassandra's maximum TTL. */
    static final Duration MAX_TTL = Duration.ofSeconds(630_720_000); // 20 years
    static final Duration MIN_TTL = Duration.ofMinutes(1);

    private final UrlRepository urlRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final LongUrlValidator longUrlValidator;
    private final CustomAliasValidator aliasValidator;
    private final RedirectService redirectService;
    private final boolean generatedCodeLwt;
    private final Clock clock;

    @Autowired
    public UrlService(UrlRepository urlRepository, SnowflakeIdGenerator idGenerator, LongUrlValidator longUrlValidator,
                      CustomAliasValidator aliasValidator, RedirectService redirectService,
                      UrlShortenerProperties properties) {
        this(urlRepository, idGenerator, longUrlValidator, aliasValidator, redirectService,
                properties.generatedCodeLwt(), Clock.systemUTC());
    }

    UrlService(UrlRepository urlRepository, SnowflakeIdGenerator idGenerator, LongUrlValidator longUrlValidator,
               CustomAliasValidator aliasValidator, RedirectService redirectService, boolean generatedCodeLwt,
               Clock clock) {
        this.urlRepository = urlRepository;
        this.idGenerator = idGenerator;
        this.longUrlValidator = longUrlValidator;
        this.aliasValidator = aliasValidator;
        this.redirectService = redirectService;
        this.generatedCodeLwt = generatedCodeLwt;
        this.clock = clock;
    }

    /**
     * @param customAlias null = generate a code
     * @param expiresAt   null = never expires
     * @param userId      null = anonymous; otherwise the link also goes into urls_by_user
     */
    public UrlEntity create(String rawLongUrl, String customAlias, Instant expiresAt, UUID userId) {
        String longUrl = longUrlValidator.validate(rawLongUrl);
        // Cassandra timestamps have millisecond precision: truncate, so the response matches what is stored.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Duration ttl = ttlUntil(expiresAt, now);

        UrlEntity url = customAlias != null
                ? createWithAlias(customAlias, longUrl, now, expiresAt, userId, ttl)
                : createWithGeneratedCode(longUrl, expiresAt, userId, ttl);

        // Someone may have requested this code before it existed (typical for a custom alias), leaving a cached 404.
        redirectService.onCreated(url.shortCode(), CachedUrl.of(url));

        if (userId != null) {
            // Second table, second write: Cassandra has no cross-partition transaction (and an LWT cannot join a
            // multi-partition batch). If this fails the link works but is missing from the user's list.
            urlRepository.insertByUser(UrlByUserEntity.of(url), ttl);
        }
        return url;
    }

    public Slice<UrlByUserEntity> listByUser(UUID userId, int limit, ByteBuffer pagingState) {
        return urlRepository.findByUser(userId, limit, pagingState);
    }

    /**
     * Points an existing link to a new target. Order: Cassandra first (durable), caches after
     * ({@link RedirectService#onUpdated}); a change is never visible in a cache before it is stored.
     *
     * @throws UrlNotFoundException          unknown or expired code
     * @throws NotUrlOwnerException          not the link's creator (or an anonymous link)
     * @throws ConcurrentUrlChangeException  changed by someone else since we read it
     */
    public UrlEntity updateLongUrl(String shortCode, UUID userId, String rawLongUrl) {
        String longUrl = longUrlValidator.validate(rawLongUrl);
        Instant now = clock.instant();
        UrlEntity current = findOwned(shortCode, userId, now);

        long newVersion = UrlEntity.nextVersion(current.versionOrZero(), now);
        // The remaining lifetime: the new cells must expire together with the rest of the row.
        Duration ttl = current.expiresAt() == null ? null : roundUpToSeconds(Duration.between(now, current.expiresAt()));

        if (!urlRepository.updateLongUrl(shortCode, longUrl, newVersion, current.version(), ttl)) {
            throw new ConcurrentUrlChangeException(shortCode);
        }
        UrlEntity updated = new UrlEntity(shortCode, longUrl, current.createdAt(), current.expiresAt(),
                current.userId(), newVersion);

        urlRepository.updateLongUrlByUser(userId, current.createdAt(), shortCode, longUrl, ttl);
        redirectService.onUpdated(shortCode, CachedUrl.of(updated));
        return updated;
    }

    /** Same checks and order as {@link #updateLongUrl}. */
    public void delete(String shortCode, UUID userId) {
        Instant now = clock.instant();
        UrlEntity current = findOwned(shortCode, userId, now);

        if (!urlRepository.deleteIfVersion(shortCode, current.version())) {
            throw new ConcurrentUrlChangeException(shortCode);
        }
        urlRepository.deleteByUser(userId, current.createdAt(), shortCode);
        redirectService.onDeleted(shortCode, UrlEntity.nextVersion(current.versionOrZero(), now));
    }

    /**
     * @throws UrlNotFoundException unknown or expired code
     * @throws NotUrlOwnerException not the link's creator (or an anonymous link)
     */
    public UrlEntity getOwned(String shortCode, UUID userId) {
        return findOwned(shortCode, userId, clock.instant());
    }

    /** Read at LOCAL_QUORUM, straight from Cassandra: changes are decided on the source of truth, never a cache. */
    private UrlEntity findOwned(String shortCode, UUID userId, Instant now) {
        UrlEntity current = urlRepository.findByShortCode(shortCode)
                .filter(url -> url.expiresAt() == null || now.isBefore(url.expiresAt()))
                .orElseThrow(() -> new UrlNotFoundException(shortCode));
        if (current.userId() == null || !current.userId().equals(userId)) {
            throw new NotUrlOwnerException(shortCode);
        }
        return current;
    }

    private UrlEntity createWithAlias(String alias, String longUrl, Instant now, Instant expiresAt, UUID userId,
                                      Duration ttl) {
        aliasValidator.validate(alias);
        UrlEntity url = new UrlEntity(alias, longUrl, now, expiresAt, userId, now.toEpochMilli());
        // Two users may ask for the same alias at the same moment: "read, then insert if missing" would let both win.
        // IF NOT EXISTS makes check-and-insert one atomic step on the replicas.
        if (!urlRepository.insert(url, true, ttl)) {
            throw new AliasAlreadyTakenException(alias);
        }
        return url;
    }

    private UrlEntity createWithGeneratedCode(String longUrl, Instant expiresAt, UUID userId, Duration ttl) {
        // Unique id -> Base62. The code is unique because the id is; no lookup-before-insert.
        for (int attempt = 1; attempt <= 2; attempt++) {
            long id = idGenerator.nextId();
            String shortCode = Base62.encode(id);
            Instant createdAt = Instant.ofEpochMilli(SnowflakeIdGenerator.timestampOf(id));
            UrlEntity url = new UrlEntity(shortCode, longUrl, createdAt, expiresAt, userId, createdAt.toEpochMilli());

            if (urlRepository.insert(url, generatedCodeLwt, ttl)) {
                return url;
            }
            // Only reachable with generated-code-lwt: the generator produced an existing code, which means two
            // instances shared a worker id. The LWT stopped the overwrite; a fresh id normally differs.
            log.error("Generated short code {} already exists (worker id {}): worker id collision?",
                    shortCode, SnowflakeIdGenerator.workerIdOf(id));
        }
        throw new WorkerIdUnavailableException("Generated short codes collide; worker id is shared with another instance");
    }

    private static Duration ttlUntil(Instant expiresAt, Instant now) {
        if (expiresAt == null) {
            return null;
        }
        Duration ttl = Duration.between(now, expiresAt);
        if (ttl.compareTo(MIN_TTL) < 0) {
            throw new InvalidRequestException("expiresAt must be at least " + MIN_TTL.toMinutes() + " minute in the future");
        }
        if (ttl.compareTo(MAX_TTL) > 0) {
            throw new InvalidRequestException("expiresAt must be at most 20 years in the future");
        }
        return roundUpToSeconds(ttl);
    }

    /** CQL TTLs are whole seconds; rounding up means a row never disappears before its expiresAt. */
    private static Duration roundUpToSeconds(Duration ttl) {
        return Duration.ofSeconds(ttl.getSeconds() + (ttl.getNano() > 0 ? 1 : 0));
    }
}
