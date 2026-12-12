package az.urlshortener.dto.response;

import java.time.Instant;

/** @param expiresAt null = never expires */
public record CreateUrlResponse(String shortCode, String shortUrl, String longUrl, Instant createdAt,
                                Instant expiresAt) {
}
