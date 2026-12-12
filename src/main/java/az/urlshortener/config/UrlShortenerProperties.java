package az.urlshortener.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;

/**
 * @param baseUrl          public origin of the short links, e.g. {@code https://short.ly}; short URL = baseUrl + "/" + code
 * @param snowflake        id generator settings
 * @param generatedCodeLwt also write generated codes with {@code INSERT ... IF NOT EXISTS}: a last line of defence
 *                         against two instances sharing a worker id, paid for with a Paxos round on every create.
 *                         Custom aliases always use it.
 */
@Validated
@ConfigurationProperties("url-shortener")
public record UrlShortenerProperties(@NotNull URI baseUrl, @Valid @NotNull Snowflake snowflake,
                                     boolean generatedCodeLwt) {

    /**
     * Worker ids are leased from Redis, not configured: see {@code WorkerIdLeaseService}.
     *
     * @param leaseTtl       how long a lease lives without renewal; after a crash, the worker id is free again after this
     * @param renewInterval  how often the lease is renewed; must leave room for a few failed renewals before expiry
     * @param leaseKeyPrefix Redis key prefix; a separate prefix per cluster gives each its own worker-id namespace
     */
    public record Snowflake(@NotNull Duration leaseTtl, @NotNull Duration renewInterval,
                            @NotBlank String leaseKeyPrefix) {

        public Snowflake {
            if (leaseTtl != null && renewInterval != null && renewInterval.multipliedBy(3).compareTo(leaseTtl) > 0) {
                throw new IllegalArgumentException("renew-interval must be at most a third of lease-ttl, got "
                        + renewInterval + " / " + leaseTtl);
            }
        }
    }

    public String shortUrl(String shortCode) {
        String base = baseUrl.toString();
        return (base.endsWith("/") ? base : base + "/") + shortCode;
    }
}
