package az.urlshortener.service;

import az.urlshortener.entity.UrlEntity;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.Base62;
import az.urlshortener.util.SnowflakeIdGenerator;

import java.time.Instant;

import org.springframework.stereotype.Service;

/**
 * URL creation is synchronous: the caller needs the short link in the response, and ~116 creations/s on average is
 * far too little to justify a queue (which would force polling or webhooks on the client). The response is sent only
 * after Cassandra accepted the write, so a returned link always resolves.
 */
@Service
public class UrlService {

    private final UrlRepository urlRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final LongUrlValidator longUrlValidator;

    public UrlService(UrlRepository urlRepository, SnowflakeIdGenerator idGenerator, LongUrlValidator longUrlValidator) {
        this.urlRepository = urlRepository;
        this.idGenerator = idGenerator;
        this.longUrlValidator = longUrlValidator;
    }

    public UrlEntity create(String rawLongUrl) {
        String longUrl = longUrlValidator.validate(rawLongUrl);

        // Unique id -> Base62. The code is unique because the id is; no lookup-before-insert, no retry loop.
        long id = idGenerator.nextId();
        String shortCode = Base62.encode(id);
        Instant createdAt = Instant.ofEpochMilli(SnowflakeIdGenerator.timestampOf(id));

        // Plain INSERT (an upsert in Cassandra). Protecting against a duplicated worker id with
        // INSERT ... IF NOT EXISTS (LWT) is a later step; it costs a Paxos round on every write.
        return urlRepository.insert(new UrlEntity(shortCode, longUrl, createdAt, null, null));
    }
}
