package az.urlshortener.worker;

import az.urlshortener.dto.event.ClickEvent;
import az.urlshortener.repository.ClickRepository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Batch worker: Kafka -> ClickHouse.
 *
 * <p>Gets up to 5000 events per poll (see spring.kafka.consumer in application.yml) and writes them with one INSERT.
 * The listener container commits the batch's offsets only after this method returned normally, i.e. after
 * ClickHouse accepted the insert. If ClickHouse is down the method throws, nothing is committed, and the error
 * handler (KafkaConfig) retries the same batch until it succeeds: Kafka keeps the events meanwhile.
 *
 * <p>Delivery is at least once: a crash between the insert and the commit replays the batch. Duplicates are removed
 * by eventId — within a batch here, across batches by the ReplacingMergeTree table.
 */
@Component
public class ClickBatchConsumer {

    private static final Logger log = LoggerFactory.getLogger(ClickBatchConsumer.class);

    private final ClickRepository clickRepository;
    private final JsonMapper json;

    public ClickBatchConsumer(ClickRepository clickRepository, JsonMapper json) {
        this.clickRepository = clickRepository;
        this.json = json;
    }

    @KafkaListener(topics = "${url-shortener.analytics.topic}",
            autoStartup = "${url-shortener.analytics.consumer-enabled}")
    public void onBatch(List<ConsumerRecord<String, String>> records) {
        Map<UUID, ClickEvent> events = new LinkedHashMap<>(records.size() * 2);
        for (ConsumerRecord<String, String> record : records) {
            ClickEvent event = parse(record);
            if (event != null) {
                events.putIfAbsent(event.eventId(), event);
            }
        }
        clickRepository.insertBatch(events.values()); // throws -> batch not committed, retried
        log.debug("Stored {} click events ({} records)", events.size(), records.size());
    }

    /** A malformed record is skipped: retrying it would never succeed and would block the partition forever. */
    private ClickEvent parse(ConsumerRecord<String, String> record) {
        try {
            ClickEvent event = json.readValue(record.value(), ClickEvent.class);
            if (event.eventId() == null || event.shortCode() == null || event.clickedAt() == null) {
                throw new IllegalArgumentException("missing field");
            }
            return event;
        } catch (RuntimeException e) {
            log.warn("Skipping malformed click event at {}-{}@{}: {}", record.topic(), record.partition(),
                    record.offset(), e.getMessage());
            return null;
        }
    }
}
