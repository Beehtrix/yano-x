package org.yanoproject.x.exitapp;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The builder's "now" (found on the published devnet drill: after the L1's time was advanced, the exit app built a
 * proved Accept whose validity window ended 600,000 slots before the L1 tip, from the wall clock, and L1 refused it).
 */
class L1ClockTest {
    @Test
    void theL1TipTimeWinsWhereItIsAheadAndIsReadAtMostOncePerRefresh() {
        AtomicLong wall = new AtomicLong(1_000_000);
        AtomicLong tipTime = new AtomicLong(5_000_000);
        AtomicInteger reads = new AtomicInteger();
        LongSupplier clock = ExitApp.l1Clock(tip(tipTime, reads), wall::get, 5_000);

        assertThat(clock.getAsLong()).isEqualTo(5_000_000);
        tipTime.set(9_000_000);
        wall.addAndGet(1_000);
        assertThat(clock.getAsLong()).as("cached within the refresh").isEqualTo(5_000_000);
        wall.addAndGet(5_000);
        assertThat(clock.getAsLong()).isEqualTo(9_000_000);
        assertThat(reads.get()).isEqualTo(2);
    }

    @Test
    void theWallClockStandsWhereItIsAheadOrTheTipIsUnreadable() {
        AtomicLong wall = new AtomicLong(10_000_000);
        AtomicLong tipTime = new AtomicLong(9_990_000);
        assertThat(ExitApp.l1Clock(tip(tipTime, new AtomicInteger()), wall::get, 5_000).getAsLong())
                .isEqualTo(10_000_000);
        L1 down = new ForwardingL1(null) {
            @Override
            public Tip tip() {
                throw new L1.Unavailable("down");
            }
        };
        assertThat(ExitApp.l1Clock(down, wall::get, 5_000).getAsLong()).isEqualTo(10_000_000);
    }

    static L1 tip(AtomicLong timeMs, AtomicInteger reads) {
        return new ForwardingL1(null) {
            @Override
            public Tip tip() {
                reads.incrementAndGet();
                return new Tip(timeMs.get() / 1000, timeMs.get(), "00".repeat(32));
            }
        };
    }
}
