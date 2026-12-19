package org.yanoproject.x.framework.api.appchain.replay;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Admission;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.ExpiryDomain;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Meta;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.SweepReport;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.api.appchain.replay.ReplayWindowTest.ascii;
import static org.yanoproject.x.framework.api.appchain.replay.ReplayWindowTest.id;

/**
 * ADR-071 T24: sustained fan-out after expiry. Messages that each insert many window ids (up to the 32-authorization
 * case, counted through the same block work as derived commands) run for several expiry spans.
 *
 * <p>While each block's budget covers the ids expiring in it (sustained load), the live marker count stays bounded by
 * the ids of one span plus one block's budget and no expired marker outlives its block's sweep. When the insert rate
 * drops after a full span, the budget falls below what expires: an expired backlog builds, the sweep carries an
 * offset forward, and the honest bound is the ids of the current span plus one earlier span (about two spans of ids);
 * the backlog then drains, because every budget is at least twice that block's inserts.
 */
class ReplayWindowFanOutTest {
    private static final long BLOCK_MS = 1_000;
    private static final long SPAN_MS = 60_000;
    private static final int MESSAGES_PER_BLOCK = 20;
    private static final int MAX_IDS_PER_MESSAGE = 32;
    private static final int BLOCKS = 300;

    private final ReplayWindow window = ReplayWindow.of(ascii("ns/"), "auth", ExpiryDomain.TIME_MS, SPAN_MS);

    @Test
    void liveMarkersStayBoundedAtThirtyTwoIdsPerMessage() {
        run(new Random(1), true);
    }

    @Test
    void liveMarkersStayBoundedUnderVaryingFanOut() {
        for (int seed = 2; seed <= 6; seed++) {
            run(new Random(seed), false);
        }
    }

    /**
     * Codex's rate drop: 640 ids per block for 61 blocks (one full span), then 20 per block. At block 62 the first
     * bucket has expired but the budget is 64, so the sweep stops inside it at offset 64 and carries that forward.
     * The one-span-plus-budget bound does not hold here; live markers stay within the current span's ids plus the
     * peak span's ids, and the backlog drains.
     */
    @Test
    void aRateDropCarriesTheSweepForwardAndStaysWithinTwoSpans() {
        MemoryStore state = new MemoryStore();
        Deque<long[]> recent = new ArrayDeque<>();
        int next = 0;
        long live = 0;
        long peakSpanIds = 0;
        boolean oneSpanBoundBroken = false;
        Integer drainedAt = null;
        for (int height = 1; height <= 1_200; height++) {
            long now = height * BLOCK_MS;
            int ids = height <= 61 ? MESSAGES_PER_BLOCK * MAX_IDS_PER_MESSAGE : 20;
            ReplayWindow.BlockWork block = window.open(state, now);
            for (int i = 0; i < ids; i++) {
                assertThat(block.insert(id(next++), now + SPAN_MS)).isEqualTo(Admission.ADMITTED);
            }
            SweepReport report = block.close();
            live += report.inserted() - report.markersDeleted();
            recent.addLast(new long[] {now, report.inserted()});
            while (recent.peekFirst()[0] + SPAN_MS < now) {
                recent.removeFirst();
            }
            long idsOfOneSpan = recent.stream().mapToLong(entry -> entry[1]).sum();
            peakSpanIds = Math.max(peakSpanIds, idsOfOneSpan);

            if (height == 61) {
                assertThat(report.markersDeleted()).isZero();
                assertThat(report.meta()).isEqualTo(new Meta(0, 0, 61));
            }
            if (height == 62) {
                assertThat(report.budget()).isEqualTo(ReplayWindow.MIN_SWEEP_BUDGET);
                assertThat(report.markersDeleted()).isEqualTo(64);
                assertThat(report.meta()).isEqualTo(new Meta(0, 64, 62));
            }
            if (height == 63) {
                assertThat(report.meta()).isEqualTo(new Meta(0, 128, 63));
            }
            oneSpanBoundBroken |= live > idsOfOneSpan + report.budget();
            assertThat(live).as("height %d", height).isLessThanOrEqualTo(idsOfOneSpan + peakSpanIds);
            assertThat(live).isLessThanOrEqualTo(2 * peakSpanIds);
            if (drainedAt == null && height > 61 && live == idsOfOneSpan) {
                drainedAt = height;
            }
            if (height % 100 == 0) {
                assertThat(state.countWithPrefix(ascii("ns/rw/auth/m/"))).isEqualTo(live);
            }
        }
        assertThat(peakSpanIds).isEqualTo(61L * MESSAGES_PER_BLOCK * MAX_IDS_PER_MESSAGE);
        assertThat(oneSpanBoundBroken).as("the one-span bound needs a budget that covers what expires").isTrue();
        assertThat(drainedAt).as("the backlog drains").isNotNull();
        assertThat(live).isEqualTo(60L * 20 + 20);
    }

    private void run(Random random, boolean fullFanOut) {
        MemoryStore state = new MemoryStore();
        byte[] markerPrefix = ascii("ns/rw/auth/m/");
        Deque<long[]> recent = new ArrayDeque<>();  // [now, ids inserted] of the blocks in the last span
        int next = 0;
        long maxLive = 0;
        long maxLiveFirstHalf = 0;
        for (int height = 1; height <= BLOCKS; height++) {
            long now = height * BLOCK_MS;
            long expiry = now + SPAN_MS;
            ReplayWindow.BlockWork block = window.open(state, now);
            for (int m = 0; m < MESSAGES_PER_BLOCK; m++) {
                int fanOut = fullFanOut ? MAX_IDS_PER_MESSAGE : 1 + random.nextInt(MAX_IDS_PER_MESSAGE);
                for (int a = 0; a < fanOut; a++) {
                    assertThat(block.insert(id(next++), expiry)).isEqualTo(Admission.ADMITTED);
                }
            }
            SweepReport report = block.close();
            assertThat(report.budget()).isEqualTo(Math.max(ReplayWindow.MIN_SWEEP_BUDGET, 2 * report.inserted()));

            recent.addLast(new long[] {now, report.inserted()});
            while (recent.peekFirst()[0] + SPAN_MS < now) {
                recent.removeFirst();
            }
            long idsOfOneSpan = recent.stream().mapToLong(entry -> entry[1]).sum();
            long live = state.countWithPrefix(markerPrefix);
            assertThat(live).as("height %d", height).isLessThanOrEqualTo(idsOfOneSpan + report.budget());
            // Sustained load: every block's budget covers what expires in it, so nothing expired stays behind.
            assertThat(live).as("height %d", height).isEqualTo(idsOfOneSpan);

            maxLive = Math.max(maxLive, live);
            if (height <= BLOCKS / 2) {
                maxLiveFirstHalf = Math.max(maxLiveFirstHalf, live);
            }
        }
        if (fullFanOut) {
            // A plateau: one span of ids (61 blocks of 640), reached in the first span and never exceeded.
            assertThat(maxLive).isEqualTo(maxLiveFirstHalf).isEqualTo(61L * MESSAGES_PER_BLOCK * MAX_IDS_PER_MESSAGE);
        }
        long buckets = state.countWithPrefix(ascii("ns/rw/auth/b/"));
        assertThat(buckets).isEqualTo(recent.size());
    }
}
