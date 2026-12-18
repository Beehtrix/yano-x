package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A pruning pass thread rests as long as it worked, and a stop ends its rest at once. */
class PruningPaceTest {
    @Test
    void aSliceOfWorkIsFollowedByAnEqualRest() {
        PruningPace pace = new PruningPace();
        long workedUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60);
        while (System.nanoTime() < workedUntil) {
            Thread.onSpinWait();
        }
        long restStarted = System.nanoTime();
        assertThat(pace.pace(() -> false)).isTrue();
        long rested = System.nanoTime() - restStarted;

        assertThat(rested).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(55));
        // The next slice starts after the rest: an immediate call does not rest again.
        long again = System.nanoTime();
        assertThat(pace.pace(() -> false)).isTrue();
        assertThat(System.nanoTime() - again).isLessThan(PruningPace.SLICE_NANOS);
    }

    /** A mark worker that waited for work, idle, earns no rest for that wait. */
    @Test
    void idleTimeEarnsNoRest() {
        PruningPace pace = new PruningPace();
        long idleUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60);
        while (System.nanoTime() < idleUntil) {
            Thread.onSpinWait();
        }
        pace.idle();
        long started = System.nanoTime();
        assertThat(pace.pace(() -> false)).isTrue();
        assertThat(System.nanoTime() - started).isLessThan(PruningPace.SLICE_NANOS);
    }

    @Test
    void aStopEndsTheRestAndTheWork() {
        PruningPace pace = new PruningPace();
        long workedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < workedUntil) {
            Thread.onSpinWait();
        }
        long restStarted = System.nanoTime();
        long stopAt = restStarted + TimeUnit.MILLISECONDS.toNanos(30);

        assertThat(pace.pace(() -> System.nanoTime() >= stopAt)).isFalse();
        assertThat(System.nanoTime() - restStarted).isLessThan(TimeUnit.MILLISECONDS.toNanos(500));
    }
}
