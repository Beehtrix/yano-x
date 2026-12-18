package org.yanoproject.x.framework.runtime.appchain;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * The pace of one thread of a proof-pruning pass (a mark worker or the sweep): after each slice of work of at least
 * {@link #SLICE_NANOS} it rests as long as the slice took. A pass thread therefore works at most half of the time and
 * puts at most half of its unpaced load on the disk and the CPU. The rest follows the work: when blocks or another
 * process keep the disk busy, each slice takes longer and so does the rest after it. Not thread-safe: one per thread.
 */
final class PruningPace {
    /** The shortest slice of work before a rest: long enough that a rest is not mostly timer overhead. */
    static final long SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    /** How often a rest looks at its stop condition. */
    private static final long STOP_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private long sliceStart = System.nanoTime();

    /**
     * Rests when the current slice has lasted {@link #SLICE_NANOS}, as long as it lasted, then starts the next slice;
     * otherwise returns at once. A rest ends early once {@code stopped} is true.
     *
     * @return whether to go on: {@code false} once {@code stopped} is true
     */
    boolean pace(BooleanSupplier stopped) {
        long worked = System.nanoTime() - sliceStart;
        if (worked >= SLICE_NANOS) {
            rest(worked, stopped);
            sliceStart = System.nanoTime();
        }
        return !stopped.getAsBoolean();
    }

    /** Starts a new slice now: time a thread spent idle, not working, earns no rest. */
    void idle() {
        sliceStart = System.nanoTime();
    }

    /**
     * Rests for {@code nanos}, or until {@code stopped} is true.
     *
     * @return whether to go on: {@code false} once {@code stopped} is true
     */
    static boolean rest(long nanos, BooleanSupplier stopped) {
        long until = System.nanoTime() + nanos;
        for (long left = nanos; left > 0 && !stopped.getAsBoolean(); left = until - System.nanoTime()) {
            LockSupport.parkNanos(Math.min(left, STOP_CHECK_NANOS));
        }
        return !stopped.getAsBoolean();
    }
}
