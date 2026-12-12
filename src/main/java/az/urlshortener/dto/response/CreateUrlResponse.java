package az.urlshortener.dto.response;

import java.time.Instant;

public record CreateUrlResponse(String shortCode, String shortUrl, String longUrl, Instant createdAt) {
}
