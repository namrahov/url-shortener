package az.urlshortener.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** New redirect target; checked by {@code LongUrlValidator} like on create. */
public record UpdateUrlRequest(@NotBlank @Size(max = 2048) String longUrl) {
}
