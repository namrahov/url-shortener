package az.urlshortener.util;

import az.urlshortener.exception.ClockMovedBackwardsException;
import az.urlshortener.exception.WorkerIdUnavailableException;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnowflakeIdGeneratorTest {

    private static final long T0 = SnowflakeIdGenerator.EPOCH + 1_000_000;
    private static final long FAR = Long.MAX_VALUE / 4;

    /** Returns the queued timestamps in order, then keeps returning the last one. */
    private static final class ScriptedClockGenerator extends SnowflakeIdGenerator {
        private final Deque<Long> times = new ArrayDeque<>();
        private long last;

        ScriptedClockGenerator(long... times) {
            for (long t : times) {
                this.times.add(t);
            }
        }

        @Override
        long currentTimeMillis() {
            if (!times.isEmpty()) {
                last = times.poll();
            }
            return last;
        }
    }

    private static long validFor(long seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    private static ScriptedClockGenerator active(long workerId, long... times) {
        var generator = new ScriptedClockGenerator(times);
        generator.activate(workerId, 0, FAR, validFor(60));
        return generator;
    }

    @Test
    void idCarriesTimestampWorkerAndSequence() {
        var generator = active(7, T0, T0);

        long first = generator.nextId();
        long second = generator.nextId();

        assertThat(SnowflakeIdGenerator.timestampOf(first)).isEqualTo(T0);
        assertThat(SnowflakeIdGenerator.workerIdOf(first)).isEqualTo(7);
        assertThat(SnowflakeIdGenerator.sequenceOf(first)).isZero();
        assertThat(SnowflakeIdGenerator.sequenceOf(second)).isEqualTo(1);
        assertThat(second).isGreaterThan(first);
    }

    @Test
    void differentWorkersNeverCollideInTheSameMillisecond() {
        long a = active(1, T0).nextId();
        long b = active(2, T0).nextId();

        assertThat(a).isNotEqualTo(b);
        assertThat(Base62.encode(a)).isNotEqualTo(Base62.encode(b));
    }

    @Test
    void sequenceOverflowWaitsForTheNextMillisecond() {
        long[] clock = new long[4098];
        Arrays.fill(clock, T0);
        clock[4097] = T0 + 1;
        var generator = active(0, clock);

        long last = 0;
        for (int i = 0; i < 4096; i++) {
            last = generator.nextId();
        }
        assertThat(SnowflakeIdGenerator.sequenceOf(last)).isEqualTo(4095);

        long next = generator.nextId(); // 4097th id: sequence wraps, so it must move to T0 + 1
        assertThat(SnowflakeIdGenerator.timestampOf(next)).isEqualTo(T0 + 1);
        assertThat(SnowflakeIdGenerator.sequenceOf(next)).isZero();
        assertThat(next).isGreaterThan(last);
    }

    @Test
    void smallClockRollbackIsWaitedOut() {
        var generator = active(0, T0, T0 - 2, T0);

        long first = generator.nextId();
        long second = generator.nextId();

        assertThat(second).isGreaterThan(first);
    }

    @Test
    void largeClockRollbackIsRefused() {
        var generator = active(0, T0, T0 - 1_000);

        generator.nextId();

        assertThatThrownBy(generator::nextId).isInstanceOf(ClockMovedBackwardsException.class);
    }

    // --- lease ---

    @Test
    void refusesWithoutLease() {
        assertThatThrownBy(new SnowflakeIdGenerator()::nextId).isInstanceOf(WorkerIdUnavailableException.class);
    }

    @Test
    void refusesOnceTheLeaseRanOutOnTheMonotonicClock() {
        // Simulates waking up from a GC pause longer than the lease: the worker id may be someone else's by now.
        var generator = new ScriptedClockGenerator(T0);
        generator.activate(5, 0, FAR, System.nanoTime() - 1);

        assertThat(generator.isActive()).isFalse();
        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
    }

    @Test
    void extendKeepsTheGeneratorRunning() {
        var generator = new ScriptedClockGenerator(T0, T0 + 1);
        generator.activate(5, 0, T0, validFor(60));
        generator.nextId();

        generator.extend(T0 + 10, validFor(60));

        assertThat(SnowflakeIdGenerator.timestampOf(generator.nextId())).isEqualTo(T0 + 1);
    }

    @Test
    void refusesTimestampsUpToThePreviousOwnersBound() {
        // The previous owner of worker id 5 may have used timestamps up to T0 + 100.
        var generator = new ScriptedClockGenerator(T0 + 50, T0 + 100, T0 + 101);
        generator.activate(5, T0 + 100, FAR, validFor(60));

        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
        assertThat(SnowflakeIdGenerator.timestampOf(generator.nextId())).isEqualTo(T0 + 101);
    }

    @Test
    void refusesTimestampsBeyondTheReservedRange() {
        var generator = new ScriptedClockGenerator(T0 + 31_000);
        generator.activate(5, 0, T0 + 30_000, validFor(60));

        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
    }

    @Test
    void deactivateStopsAndReportsTheHighestUsedTimestamp() {
        var generator = new ScriptedClockGenerator(T0, T0 + 7);
        generator.activate(5, 0, FAR, validFor(60));
        generator.nextId();
        generator.nextId();

        assertThat(generator.deactivate()).isEqualTo(T0 + 7);
        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
    }

    @Test
    void deactivateWithoutIdsKeepsTheInheritedBound() {
        var generator = new SnowflakeIdGenerator();
        generator.activate(5, T0 + 500, FAR, validFor(60));

        assertThat(generator.deactivate()).isEqualTo(T0 + 500);
    }

    @Test
    void realClockIdsAreUniqueAndIncreasing() {
        var generator = new SnowflakeIdGenerator();
        generator.activate(3, 0, FAR, validFor(60));
        Set<Long> seen = new HashSet<>();
        long previous = -1;

        for (int i = 0; i < 100_000; i++) {
            long id = generator.nextId();
            assertThat(id).isGreaterThan(previous);
            previous = id;
            seen.add(id);
        }

        assertThat(seen).hasSize(100_000);
    }

    @Test
    void rejectsWorkerIdOutside10Bits() {
        var generator = new SnowflakeIdGenerator();
        assertThatThrownBy(() -> generator.activate(-1, 0, FAR, validFor(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generator.activate(1024, 0, FAR, validFor(60)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
