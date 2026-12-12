package az.urlshortener.util;

import az.urlshortener.exception.ClockMovedBackwardsException;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnowflakeIdGeneratorTest {

    private static final long T0 = SnowflakeIdGenerator.EPOCH + 1_000_000;

    /** Returns the queued timestamps in order, then keeps returning the last one. */
    private static final class ScriptedClockGenerator extends SnowflakeIdGenerator {
        private final Deque<Long> times = new ArrayDeque<>();
        private long last;

        ScriptedClockGenerator(long workerId, long... times) {
            super(workerId);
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

    @Test
    void idCarriesTimestampWorkerAndSequence() {
        var generator = new ScriptedClockGenerator(7, T0, T0);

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
        long a = new ScriptedClockGenerator(1, T0).nextId();
        long b = new ScriptedClockGenerator(2, T0).nextId();

        assertThat(a).isNotEqualTo(b);
        assertThat(Base62.encode(a)).isNotEqualTo(Base62.encode(b));
    }

    @Test
    void sequenceOverflowWaitsForTheNextMillisecond() {
        long[] clock = new long[4098];
        java.util.Arrays.fill(clock, T0);
        clock[4097] = T0 + 1;
        var generator = new ScriptedClockGenerator(0, clock);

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
        var generator = new ScriptedClockGenerator(0, T0, T0 - 2, T0);

        long first = generator.nextId();
        long second = generator.nextId();

        assertThat(second).isGreaterThan(first);
    }

    @Test
    void largeClockRollbackIsRefused() {
        var generator = new ScriptedClockGenerator(0, T0, T0 - 1_000);

        generator.nextId();

        assertThatThrownBy(generator::nextId).isInstanceOf(ClockMovedBackwardsException.class);
    }

    @Test
    void realClockIdsAreUniqueAndIncreasing() {
        var generator = new SnowflakeIdGenerator(3);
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
        assertThatThrownBy(() -> new SnowflakeIdGenerator(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SnowflakeIdGenerator(1024)).isInstanceOf(IllegalArgumentException.class);
    }
}
