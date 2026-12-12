package az.urlshortener.controller;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.dto.request.CreateUrlRequest;
import az.urlshortener.dto.response.CreateUrlResponse;
import az.urlshortener.dto.response.CursorPage;
import az.urlshortener.dto.response.UrlSummary;
import az.urlshortener.entity.UrlByUserEntity;
import az.urlshortener.entity.UrlEntity;
import az.urlshortener.exception.InvalidRequestException;
import az.urlshortener.service.UrlService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.cassandra.core.query.CassandraPageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.UUID;

/**
 * The caller is identified by the {@code X-User-Id} header (a UUID) until real authentication exists; without it a
 * link is created anonymously.
 */
@RestController
@RequestMapping("/api/v1/urls")
public class UrlController {

    static final String USER_HEADER = "X-User-Id";

    private final UrlService urlService;
    private final UrlShortenerProperties properties;

    public UrlController(UrlService urlService, UrlShortenerProperties properties) {
        this.urlService = urlService;
        this.properties = properties;
    }

    /** 201 Created; {@code Location} is the new short link itself. 409 if the custom alias is taken. */
    @PostMapping
    public ResponseEntity<CreateUrlResponse> create(@RequestHeader(name = USER_HEADER, required = false) UUID userId,
                                                    @Valid @RequestBody CreateUrlRequest request) {
        UrlEntity url = urlService.create(request.longUrl(), request.customAlias(), request.expiresAt(), userId);
        String shortUrl = properties.shortUrl(url.shortCode());
        return ResponseEntity.created(URI.create(shortUrl))
                .body(new CreateUrlResponse(url.shortCode(), shortUrl, url.longUrl(), url.createdAt(), url.expiresAt()));
    }

    /** The caller's links, newest first. Expired links are gone (Cassandra TTL). */
    @GetMapping
    public CursorPage<UrlSummary> listMine(@RequestHeader(USER_HEADER) UUID userId,
                                           @RequestParam(required = false) String cursor,
                                           @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        Slice<UrlByUserEntity> slice = urlService.listByUser(userId, limit, decodeCursor(cursor));

        var items = slice.getContent().stream()
                .map(u -> new UrlSummary(u.shortCode(), properties.shortUrl(u.shortCode()), u.longUrl(),
                        u.createdAt(), u.expiresAt()))
                .toList();
        return new CursorPage<>(items, slice.hasNext() ? encodeCursor(slice) : null);
    }

    /** The cursor is Cassandra's paging state, made URL-safe. */
    private static String encodeCursor(Slice<?> slice) {
        ByteBuffer state = ((CassandraPageRequest) slice.getPageable()).getPagingState();
        return state == null ? null : Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(state));
    }

    private static ByteBuffer decodeCursor(String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return null;
        }
        try {
            return ByteBuffer.wrap(Base64.getUrlDecoder().decode(cursor));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("Invalid cursor");
        }
    }

    private static byte[] bytes(ByteBuffer buffer) {
        ByteBuffer copy = buffer.duplicate();
        byte[] out = new byte[copy.remaining()];
        copy.get(out);
        return out;
    }
}
