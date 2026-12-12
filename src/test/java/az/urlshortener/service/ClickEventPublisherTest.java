package az.urlshortener.service;

import az.urlshortener.dto.event.ClickEvent;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClickEventPublisherTest {

    private static final Duration BACKOFF = Duration.ofMillis(50);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ClickEventPublisher publisher;

    @AfterEach
    void stop() {
        if (publisher != null && publisher.isRunning()) {
            publisher.stop();
        }
    }

    private static ClickEvent event() {
        return new ClickEvent(UUID.randomUUID(), "abc", Instant.now(), "AZ", "MOBILE");
    }

    private double count(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void eventsReachTheSender() throws InterruptedException {
        List<ClickEvent> sent = new CopyOnWriteArrayList<>();
        publisher = new ClickEventPublisher(e -> {
            sent.add(e);
            return CompletableFuture.completedFuture(null);
        }, 100, BACKOFF, meters);
        publisher.start();

        for (int i = 0; i < 10; i++) {
            publisher.publish(event());
        }

        await(() -> sent.size() == 10);
        assertThat(count("url.clicks.published")).isEqualTo(10);
    }

    @Test
    void publishNeverBlocksEvenWhenKafkaHangs() {
        CountDownLatch kafkaBack = new CountDownLatch(1);
        publisher = new ClickEventPublisher(e -> {
            try {
                kafkaBack.await(); // e.g. send() waiting for broker metadata
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(null);
        }, 5, BACKOFF, meters);
        publisher.start();

        long start = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            publisher.publish(event());
        }
        long tookMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(tookMs).isLessThan(500);
        // at most 1 stuck in send(), 5 buffered, the rest dropped
        assertThat(count("url.clicks.dropped", "reason", "buffer_full")).isBetween(994.0, 995.0);
        kafkaBack.countDown();
    }

    @Test
    void eventsRefusedWhileKafkaIsUnreachableAreRetriedNotDropped() throws InterruptedException {
        AtomicBoolean kafkaUp = new AtomicBoolean(false);
        List<ClickEvent> sent = new CopyOnWriteArrayList<>();
        publisher = new ClickEventPublisher(e -> {
            if (!kafkaUp.get()) {
                throw new TimeoutException("Topic not present in metadata after 2000 ms");
            }
            sent.add(e);
            return CompletableFuture.completedFuture(null);
        }, 100, BACKOFF, meters);
        publisher.start();

        List<ClickEvent> events = List.of(event(), event(), event());
        events.forEach(publisher::publish);
        Thread.sleep(300); // several failed attempts
        kafkaUp.set(true);

        await(() -> sent.size() == 3);
        assertThat(sent).containsExactlyElementsOf(events); // order kept
        assertThat(count("url.clicks.dropped", "reason", "send_failed")).isZero();
    }

    @Test
    void eventsTheProducerGaveUpOnAreCountedAsDropped() throws InterruptedException {
        publisher = new ClickEventPublisher(
                e -> CompletableFuture.failedFuture(new TimeoutException("Expiring 1 record(s): 120000 ms passed")),
                100, BACKOFF, meters);
        publisher.start();

        publisher.publish(event());
        publisher.publish(event());

        await(() -> count("url.clicks.dropped", "reason", "send_failed") == 2);
        assertThat(count("url.clicks.published")).isZero();
    }

    @Test
    void stopSendsWhatIsStillBuffered() {
        List<ClickEvent> sent = new CopyOnWriteArrayList<>();
        publisher = new ClickEventPublisher(e -> {
            sent.add(e);
            return CompletableFuture.completedFuture(null);
        }, 100, BACKOFF, meters);
        publisher.start();
        for (int i = 0; i < 50; i++) {
            publisher.publish(event());
        }

        publisher.stop();

        assertThat(sent).hasSize(50);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 5 s").isLessThan(deadline);
            Thread.sleep(20);
        }
    }
}
