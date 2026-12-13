package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-071 I13: an archive replay waits for a slow batch while it makes progress and fails only when it stalls. */
class ArchiveReplayWaitTest {
    private static final long STALL_MS = 100;

    @Test
    void aSlowBatchThatKeepsCommittingIsAwaited() throws Exception {
        AtomicLong tip = new AtomicLong(10);
        CompletableFuture<AppChainEngine.CertifiedBatch> batch = new CompletableFuture<>();
        ScheduledExecutorService engine = Executors.newSingleThreadScheduledExecutor();
        try {
            // One block every 60 ms, 8 blocks: the batch takes about five stall periods.
            engine.scheduleAtFixedRate(() -> {
                if (tip.incrementAndGet() == 18) {
                    batch.complete(new AppChainEngine.CertifiedBatch(8, 0, 0));
                }
            }, 60, 60, TimeUnit.MILLISECONDS);

            AppChainEngine.CertifiedBatch done = AppLedgerRuntime.awaitReplayedBatch(batch, 11, tip::get, STALL_MS);

            assertThat(done.applied()).isEqualTo(8);
            assertThat(tip.get()).isGreaterThanOrEqualTo(18);
        } finally {
            engine.shutdownNow();
        }
    }

    @Test
    void aBatchWhoseTipStopsMovingFails() {
        CompletableFuture<AppChainEngine.CertifiedBatch> stuck = new CompletableFuture<>();

        assertThatThrownBy(() -> AppLedgerRuntime.awaitReplayedBatch(stuck, 11, () -> 10, STALL_MS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("made no progress")
                .hasMessageContaining("from height 11");
    }
}
