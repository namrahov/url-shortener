package az.urlshortener.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Redirect cache settings. A positive entry never outlives the link's own {@code expiresAt}, whatever these say.
 *
 * @param localTtl         L1 (Caffeine, per instance). Short: until invalidation events exist it is how long an
 *                         instance may serve an outdated mapping.
 * @param localNegativeTtl L1 entry for "code does not exist"
 * @param localMaxSize     L1 entries per instance; least recently/frequently used ones are evicted first
 * @param redisTtl         L2 (Redis, shared). Long: it only bounds memory, a create evicts the key explicitly.
 * @param redisNegativeTtl L2 entry for "code does not exist"
 */
@Validated
@ConfigurationProperties("url-shortener.cache")
public record CacheProperties(@NotNull Duration localTtl, @NotNull Duration localNegativeTtl,
                              @Min(1) long localMaxSize, @NotNull Duration redisTtl,
                              @NotNull Duration redisNegativeTtl) {
}
