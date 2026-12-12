package az.urlshortener.config;

import az.urlshortener.dto.cache.CachedUrl;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UrlExpiryTest {

    private final LocalCacheConfig.UrlExpiry expiry =
            new LocalCacheConfig.UrlExpiry(Duration.ofSeconds(60), Duration.ofSeconds(5));

    @Test
    void permanentLinkLivesForTheLocalTtl() {
        assertThat(expiry.expireAfterCreate("a", new CachedUrl("https://x.com", null, 1), 0))
                .isEqualTo(Duration.ofSeconds(60).toNanos());
    }

    @Test
    void negativeEntryIsShortLived() {
        assertThat(expiry.expireAfterCreate("a", CachedUrl.missing(), 0)).isEqualTo(Duration.ofSeconds(5).toNanos());
    }

    @Test
    void linkExpiringSoonerEndsTheEntryAtItsExpiry() {
        long nanos = expiry.expireAfterCreate("a",
                new CachedUrl("https://x.com", Instant.now().plusSeconds(10), 1), 0);

        assertThat(nanos).isBetween(Duration.ofSeconds(9).toNanos(), Duration.ofSeconds(10).toNanos());
    }

    @Test
    void alreadyExpiredLinkIsDroppedAtOnce() {
        assertThat(expiry.expireAfterCreate("a", new CachedUrl("https://x.com", Instant.now().minusSeconds(1), 1), 0))
                .isZero();
    }
}
