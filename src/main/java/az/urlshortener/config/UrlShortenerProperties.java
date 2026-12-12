package az.urlshortener.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;

/**
 * @param baseUrl   public origin of the short links, e.g. {@code https://short.ly}; short URL = baseUrl + "/" + code
 * @param snowflake id generator settings
 */
@Validated
@ConfigurationProperties("url-shortener")
public record UrlShortenerProperties(@NotNull URI baseUrl, @Valid @NotNull Snowflake snowflake) {

    /** @param workerId 0..1023; must differ between instances running at the same time */
    public record Snowflake(@Min(0) @Max(1023) long workerId) {
    }

    public String shortUrl(String shortCode) {
        String base = baseUrl.toString();
        return (base.endsWith("/") ? base : base + "/") + shortCode;
    }
}
