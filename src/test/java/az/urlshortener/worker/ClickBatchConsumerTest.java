package az.urlshortener.worker;

import az.urlshortener.dto.event.ClickEvent;
import az.urlshortener.repository.ClickRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClickBatchConsumerTest {

    private final JsonMapper json = JsonMapper.builder().build();

    /** ClickHouse stand-in: records every batch; can fail. */
    private static final class FakeClickHouse extends ClickRepository {
        final List<List<ClickEvent>> batches = new ArrayList<>();
        boolean down;

        FakeClickHouse() {
            super(new az.urlshortener.config.ClickHouseProperties(java.net.URI.create("http://x"), "db", "u", null),
                    JsonMapper.builder().build());
        }

        @Override
        public void insertBatch(Collection<ClickEvent> events) {
            if (down) {
                throw new ResourceAccessException("Connection refused");
            }
            batches.add(List.copyOf(events));
        }
    }

    private final FakeClickHouse clickHouse = new FakeClickHouse();
    private final ClickBatchConsumer consumer = new ClickBatchConsumer(clickHouse, json);

    private ConsumerRecord<String, String> record(long offset, String value) {
        return new ConsumerRecord<>("url-clicks", 0, offset, null, value);
    }

    private String eventJson(UUID id) {
        return json.writeValueAsString(new ClickEvent(id, "abc", Instant.parse("2026-12-13T12:00:00Z"), "AZ", "MOBILE"));
    }

    @Test
    void wholePollIsOneInsert() {
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            records.add(record(i, eventJson(UUID.randomUUID())));
        }

        consumer.onBatch(records);

        assertThat(clickHouse.batches).hasSize(1);
        assertThat(clickHouse.batches.getFirst()).hasSize(5000);
    }

    @Test
    void duplicatesWithinABatchAreStoredOnce() {
        UUID id = UUID.randomUUID();

        consumer.onBatch(List.of(record(0, eventJson(id)), record(1, eventJson(id)), record(2, eventJson(UUID.randomUUID()))));

        assertThat(clickHouse.batches.getFirst()).hasSize(2);
    }

    @Test
    void malformedRecordsAreSkippedNotRetriedForever() {
        consumer.onBatch(List.of(record(0, "not json"), record(1, "{\"shortCode\":\"abc\"}"),
                record(2, eventJson(UUID.randomUUID()))));

        assertThat(clickHouse.batches.getFirst()).hasSize(1);
    }

    @Test
    void clickHouseFailurePropagatesSoTheBatchIsNotCommitted() {
        clickHouse.down = true;

        assertThatThrownBy(() -> consumer.onBatch(List.of(record(0, eventJson(UUID.randomUUID())))))
                .isInstanceOf(ResourceAccessException.class);
    }
}
