package az.urlshortener.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
public class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    /** Created at startup if missing (KafkaAdmin). One replica: the dev cluster has one broker. */
    @Bean
    public NewTopic clickTopic(AnalyticsProperties properties) {
        return TopicBuilder.name(properties.topic())
                .partitions(properties.topicPartitions())
                .replicas(1)
                .build();
    }

    /**
     * A failed batch (ClickHouse down or rejecting) is retried with growing pauses, without limit: skipping it would
     * commit its offsets and lose those clicks for good. While it retries, this consumer does not advance, and Kafka
     * keeps everything behind it. (Malformed records never get here: the consumer skips them itself.)
     */
    @Bean
    public CommonErrorHandler clickBatchErrorHandler() {
        var backOff = new ExponentialBackOff(1_000, 2.0);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(Long.MAX_VALUE);
        var handler = new DefaultErrorHandler((record, e) ->
                log.error("Gave up on click batch at {}", record, e), backOff);
        handler.setRetryListeners((record, e, attempt) ->
                log.warn("Storing click batch failed (attempt {}): {}", attempt, e.toString()));
        return handler;
    }
}
