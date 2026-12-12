package az.urlshortener.service;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.exception.InvalidLongUrlException;

import java.net.URI;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LongUrlValidatorTest {

    private final LongUrlValidator validator = new LongUrlValidator(new UrlShortenerProperties(
            URI.create("https://short.ly"),
            new UrlShortenerProperties.Snowflake(Duration.ofSeconds(30), Duration.ofSeconds(10), "k:"), false));

    @ParameterizedTest
    @ValueSource(strings = {
            "https://example.com/article",
            "http://example.com",
            "HTTPS://Example.com/a?b=c#d",
            "https://user@example.com:8443/path"
    })
    void acceptsHttpAndHttpsUrls(String url) {
        assertThat(validator.validate(url)).isEqualTo(url);
    }

    @Test
    void stripsSurroundingWhitespace() {
        assertThat(validator.validate("  https://example.com  ")).isEqualTo("https://example.com");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "ftp://example.com/file",
            "example.com/no-scheme",
            "https://",
            "https:///path-only",
            "https://exa mple.com",
            "https://short.ly/abc123",
            "https://SHORT.LY/abc123"
    })
    void rejectsUnsafeOrInvalidUrls(String url) {
        assertThatThrownBy(() -> validator.validate(url)).isInstanceOf(InvalidLongUrlException.class);
    }
}
