package az.urlshortener.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;

/**
 * ClickHouse HTTP interface. The password comes from the environment ({@code CLICKHOUSE_PASSWORD}), never from a
 * file in the repository; the local Docker ClickHouse needs none.
 */
@Validated
@ConfigurationProperties("url-shortener.clickhouse")
public record ClickHouseProperties(@NotNull URI url, @NotBlank String database, @NotBlank String user,
                                   String password) {
}
