package az.urlshortener.service;

import az.urlshortener.config.AnalyticsProperties;
import az.urlshortener.dto.event.ClickEvent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hands click events to Kafka without ever making a redirect wait.
 *
 * <p>The decision for "Kafka is down" (design section 9): <b>redirect first, analytics best effort.</b> A short link
 * that stops working because the analytics pipeline is down would be far worse than a gap in the click counts.
 * <ul>
 *   <li>{@link #publish} only puts the event into a bounded in-memory queue: no network, no blocking, microseconds.</li>
 *   <li>One background thread takes events from the queue and calls {@code KafkaTemplate.send}, which can block
 *       (no broker metadata, full producer buffer) — on this thread, not on a request thread.</li>
 *   <li>Kafka unavailable: events the producer already accepted are retried by it for up to
 *       {@code delivery.timeout.ms} (2 min); events it refuses (no broker reachable) go back to the front of the
 *       queue and are retried every second. Nothing is lost while the queue has room.</li>
 *   <li>Kafka down for longer: the queue fills up and new clicks are dropped and counted
 *       ({@code url.clicks.dropped}). Redirects keep working.</li>
 * </ul>
 * Not durable: events still in memory are lost if the instance crashes. Where every click is money (billing per
 * click) that is not good enough; then a disk-backed buffer or the CDN/edge access logs would be the source.
 */
@Component
public class ClickEventPublisher implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ClickEventPublisher.class);

    /** Pause before retrying after Kafka refused an event outright (no broker reachable). */
    private static final Duration RETRY_BACKOFF = Duration.ofSeconds(1);

    private final BlockingDeque<ClickEvent> queue;
    private final Function<ClickEvent, CompletableFuture<?>> sender;
    private final long retryBackoffMs;
    private final Counter published;
    private final Counter droppedBufferFull;
    private final Counter droppedSendFailed;

    private volatile boolean running;
    private Thread senderThread;

    @Autowired
    public ClickEventPublisher(KafkaTemplate<String, String> kafka, JsonMapper json, AnalyticsProperties properties,
                               MeterRegistry meters) {
        // No key: records are spread over all partitions. Keyed by short code, a viral link would put all its clicks
        // into one partition and overload the one consumer reading it; click analytics needs no per-link ordering.
        this(event -> kafka.send(properties.topic(), json.writeValueAsString(event)),
                properties.bufferCapacity(), RETRY_BACKOFF, meters);
    }

    ClickEventPublisher(Function<ClickEvent, CompletableFuture<?>> sender, int capacity, Duration retryBackoff,
                        MeterRegistry meters) {
        this.queue = new LinkedBlockingDeque<>(capacity);
        this.sender = sender;
        this.retryBackoffMs = retryBackoff.toMillis();
        this.published = meters.counter("url.clicks.published");
        this.droppedBufferFull = meters.counter("url.clicks.dropped", "reason", "buffer_full");
        this.droppedSendFailed = meters.counter("url.clicks.dropped", "reason", "send_failed");
        meters.gauge("url.clicks.buffered", queue, BlockingDeque::size);
    }

    /** Never blocks. Drops the event if the buffer is full. */
    public void publish(ClickEvent event) {
        if (!queue.offer(event)) {
            droppedBufferFull.increment();
        }
    }

    private void sendLoop() {
        while (running || !queue.isEmpty()) {
            ClickEvent event;
            try {
                event = queue.pollFirst(200, TimeUnit.MILLISECONDS);
                if (event != null && !send(event)) {
                    // Kafka unreachable: keep the event (at the front, order preserved) and wait before trying again.
                    // During shutdown there is no point waiting: it is dropped.
                    if (!running || !queue.offerFirst(event)) {
                        droppedSendFailed.increment();
                    }
                    Thread.sleep(retryBackoffMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** @return false if Kafka refused the event outright (to be retried); true once the producer has it */
    private boolean send(ClickEvent event) {
        try {
            sender.apply(event).whenComplete((result, error) -> {
                if (error == null) {
                    published.increment();
                } else {
                    // The producer already retried for delivery.timeout.ms (2 min): Kafka was down too long.
                    droppedSendFailed.increment();
                    log.debug("Click event {} not delivered: {}", event.eventId(), error.toString());
                }
            });
            return true;
        } catch (RuntimeException e) {
            // Thrown synchronously: no broker metadata within max.block.ms, i.e. no broker reachable.
            log.debug("Click event {} not sent, will retry: {}", event.eventId(), e.toString());
            return false;
        }
    }

    // --- lifecycle: started before the web server takes traffic, stopped after it drained ---

    @Override
    public void start() {
        running = true;
        senderThread = new Thread(this::sendLoop, "click-event-sender");
        senderThread.setDaemon(true);
        senderThread.start();
    }

    /** Hands the remaining buffered events to the producer, which flushes them when it closes. */
    @Override
    public void stop() {
        running = false;
        try {
            senderThread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<ClickEvent> left = new ArrayList<>();
        queue.drainTo(left);
        if (!left.isEmpty()) {
            log.warn("{} click events were still buffered at shutdown and are lost", left.size());
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 0;
    }
}
