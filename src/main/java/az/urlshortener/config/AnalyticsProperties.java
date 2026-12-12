package az.urlshortener.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param topic           Kafka topic of click events
 * @param topicPartitions created with this many partitions if missing; the consumer group scales up to this many
 * @param bufferCapacity  click events held in memory while Kafka is slow or down; beyond that new clicks are dropped
 *                        (redirects never wait for analytics)
 * @param consumerEnabled run the batch consumer in this instance; in production it would be its own deployment
 */
@Validated
@ConfigurationProperties("url-shortener.analytics")
public record AnalyticsProperties(@NotBlank String topic, @Min(1) int topicPartitions, @Min(1) int bufferCapacity,
                                  boolean consumerEnabled) {
}
