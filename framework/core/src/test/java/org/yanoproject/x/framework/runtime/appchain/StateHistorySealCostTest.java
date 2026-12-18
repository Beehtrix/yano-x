package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 M1b measurement (reported, not gated): the time and peak heap of sealing at 1,000 payments per block, the
 * compressed archive bytes per payment, and the start-up rebuild of the queue's memory with a full queue.
 *
 * <p>By default a short run (40 blocks, 8 MiB segments) checks that the measurement works. With the environment
 * variable {@code ADR076_SEAL_COST=full} it commits blocks until the queue holds {@code ADR076_QUEUE_MIB} MiB
 * (default 2,048), times the queue rebuild at a restart, and seals with the default settings (512 MiB
 * segments).</p>
 */
class StateHistorySealCostTest {
    private static final int PAYMENTS = 1_000;

    @TempDir
    Path directory;

    @Test
    void reportsSealTimeBytesPerPaymentPeakHeapAndRebuildTime() throws Exception {
        boolean full = "full".equals(System.getenv("ADR076_SEAL_COST"));
        long queueTarget = full ? Long.parseLong(System.getenv().getOrDefault("ADR076_QUEUE_MIB", "2048")) << 20
                : 0;
        StateHistorySettings settings = new StateHistorySettings(64L << 30, 0, 64L << 20, java.util.Optional.empty());
        if (!full) {
            settings = settings.withSealing(10_000, 8L << 20, 900);
        }
        StateHistoryTestChain chain = StateHistoryTestChain.open(directory.resolve("ledger"), settings);
        Random random = new Random(76);
        int blocks = 0;
        long commitStarted = System.nanoTime();
        while (full ? chain.queue.queuedBytes() < queueTarget : blocks < 40) {
            chain.commit(StateHistoryTestChain.payments(chain.store.tipHeight() + 1, PAYMENTS, random));
            chain.records.clear();
            blocks++;
        }
        long commitMillis = (System.nanoTime() - commitStarted) / 1_000_000;
        long queued = chain.queue.queuedBytes();

        chain.close();
        // The ledger open at a restart, including the rebuild of the queue's memory from its keys and value sizes.
        long rebuildStarted = System.nanoTime();
        StateHistoryTestChain restarted = StateHistoryTestChain.open(directory.resolve("ledger"), settings);
        long rebuildMillis = (System.nanoTime() - rebuildStarted) / 1_000_000;
        try {
            assertThat(restarted.queue.queuedBytes()).isEqualTo(queued);
            StateHistorySealer sealer = restarted.sealer();
            System.gc();
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP) {
                    pool.resetPeakUsage();
                }
            }
            long heapBefore = usedHeap();
            long sealStarted = System.nanoTime();
            sealer.runOnce();
            long sealMillis = (System.nanoTime() - sealStarted) / 1_000_000;
            long peakHeap = 0;
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP) {
                    peakHeap += pool.getPeakUsage().getUsed();
                }
            }

            long segments = sealer.manifests().size();
            long sealedHeights = 0;
            long changeBytes = 0;
            long changeRawBytes = 0;
            long blockBytes = 0;
            for (StateHistorySegment.Manifest manifest : sealer.manifests()) {
                sealedHeights += manifest.to() - manifest.from() + 1;
                for (StateHistorySegment.FileEntry file : manifest.files()) {
                    if (file.changes()) {
                        changeBytes += file.bytes();
                        changeRawBytes += file.rawBytes();
                    } else {
                        blockBytes += file.bytes();
                    }
                }
            }
            assertThat(segments).isPositive();
            Map<String, Object> status = StateHistorySealerRecoveryTest.status(restarted, sealer);
            System.out.printf("ADR-076 M1b seal: mode=%s payments/block=%d blocks=%d queueMiB=%.1f commitMs=%d "
                            + "rebuildMs=%d rebuildMiBps=%.0f segments=%d sealedHeights=%d sealMs=%d "
                            + "sealMsPerSegment=%.0f queueBytes/payment=%.1f writeRecordBytes/payment=%.1f "
                            + "changeZstBytes/payment=%.1f blockZstBytes/height=%.1f "
                            + "peakHeapMiB=%.0f heapBeforeMiB=%.0f lastSealMs=%s lastSealBytes=%s%n",
                    full ? "full" : "short", PAYMENTS, blocks, queued / 1048576.0, commitMillis, rebuildMillis,
                    rebuildMillis == 0 ? 0 : queued / 1048576.0 / (rebuildMillis / 1000.0), segments, sealedHeights,
                    sealMillis, (double) sealMillis / segments, (double) queued / blocks / PAYMENTS,
                    (double) changeRawBytes / (sealedHeights * PAYMENTS),
                    (double) changeBytes / (sealedHeights * PAYMENTS), (double) blockBytes / sealedHeights,
                    peakHeap / 1048576.0,
                    heapBefore / 1048576.0, status.get("lastSealMillis"), status.get("lastSealBytes"));
        } finally {
            restarted.close();
        }
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }
}
