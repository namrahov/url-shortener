package az.urlshortener.dto.response;

import java.time.Instant;

public record UrlSummary(String shortCode, String shortUrl, String longUrl, Instant createdAt, Instant expiresAt) {
}
