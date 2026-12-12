package az.urlshortener.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/**
 * Syntax and scheme of {@code longUrl} are checked by {@code LongUrlValidator}; reserved aliases by
 * {@code CustomAliasValidator}.
 *
 * @param customAlias optional; letters, digits, '-' and '_', 3-30 characters
 * @param expiresAt   optional; ISO-8601 instant, e.g. 2027-01-01T00:00:00Z
 */
public record CreateUrlRequest(
        @NotBlank @Size(max = 2048) String longUrl,
        @Pattern(regexp = "[A-Za-z0-9_-]{3,30}", message = "must be 3-30 letters, digits, '-' or '_'") String customAlias,
        Instant expiresAt) {
}
