package az.urlshortener.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Syntax and scheme of {@code longUrl} are checked by {@code LongUrlValidator}. */
public record CreateUrlRequest(@NotBlank @Size(max = 2048) String longUrl) {
}
