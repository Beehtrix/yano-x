package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 T1, a micro-measurement (reported, not gated): the bytes and the commit-path time the capture adds per
 * committed block at 100 and 1,000 payments per block. A payment is shaped like M0's asset-payments transfer (about four
 * state writes: two balance puts, a replay-window marker put and the delete of an expired marker). The same blocks
 * are committed into a store with capture off and one with capture on; the stage time is the queue's own (admission
 * plus encoding).
 */
@Timeout(300)
class StateHistoryCaptureCostTest {
    private static final int ACCOUNTS = 10_000;
    private static final int WARMUP = 10;
    private static final int MEASURED = Integer.getInteger("adr076.t1.blocks", 30);

    @TempDir
    Path directory;

    @Test
    void reportsTheBytesAndTimeTheCaptureAddsPerBlock() {
        for (int payments : new int[]{100, 1_000}) {
            Result off = run(directory.resolve("off-" + payments), payments, false);
            Result on = run(directory.resolve("on-" + payments), payments, true);
            double bytesPerBlock = (double) on.recordBytes / MEASURED;
            System.out.printf("ADR-076 T1: payments/block=%d blocks=%d recordBytes/block=%.0f bytes/payment=%.1f "
                            + "parts/block=%.2f stageMs/block=%.3f commitMs/block off=%.3f on=%.3f (+%.3f)%n",
                    payments, MEASURED, bytesPerBlock, bytesPerBlock / payments,
                    (double) on.parts / MEASURED, on.stageNanos / 1e6 / MEASURED,
                    off.commitNanos / 1e6 / MEASURED, on.commitNanos / 1e6 / MEASURED,
                    (on.commitNanos - off.commitNanos) / 1e6 / MEASURED);
            assertThat(on.recordBytes).isPositive();
            assertThat(off.recordBytes).isZero();
        }
    }

    private record Result(long recordBytes, long parts, long stageNanos, long commitNanos) {
    }

    private static Result run(Path path, int payments, boolean capture) {
        Random random = new Random(1);
        long recordBytes = 0;
        long parts = 0;
        long stageNanos = 0;
        long commitNanos = 0;
        try (AppLedgerStore store = new AppLedgerStore(path.toString(), LoggerFactory.getLogger("t1"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, new byte[32]))) {
            StateHistoryQueue queue = capture ? store.enableStateHistoryForTesting(StateHistorySettings.DEFAULTS,
                    () -> Long.MAX_VALUE, System::currentTimeMillis) : null;
            CandidateState funding = StateHistoryQueueTest.candidate(store);
            for (int account = 0; account < ACCOUNTS; account++) {
                funding.put(balanceKey(account), balance(1_000_000));
            }
            StateHistoryQueueTest.commit(store, funding);
            long sequence = 0;
            for (int block = 0; block < WARMUP + MEASURED; block++) {
                CandidateState candidate = StateHistoryQueueTest.candidate(store);
                for (int payment = 0; payment < payments; payment++) {
                    int from = random.nextInt(ACCOUNTS);
                    int to = random.nextInt(ACCOUNTS);
                    candidate.put(balanceKey(from), balance(random.nextInt(1_000_000)));
                    candidate.put(balanceKey(to), balance(random.nextInt(1_000_000)));
                    candidate.put(markerKey(sequence), marker(sequence));
                    if (sequence >= payments) {
                        candidate.delete(markerKey(sequence - payments));
                    }
                    sequence++;
                }
                long stagedBefore = queue == null ? 0 : (Long) queue.status(0).get("stageNanos");
                long started = System.nanoTime();
                StateHistoryQueueTest.commit(store, candidate);
                long elapsed = System.nanoTime() - started;
                if (block >= WARMUP) {
                    commitNanos += elapsed;
                    if (queue != null) {
                        Map<String, Object> status = queue.status(0);
                        stageNanos += (Long) status.get("stageNanos") - stagedBefore;
                        recordBytes += (Long) status.get("lastRecordBytes");
                        parts += store.stateChangeRecordParts(store.tipHeight()).size();
                    }
                }
            }
        }
        return new Result(recordBytes, parts, stageNanos, commitNanos);
    }

    private static byte[] balanceKey(int account) {
        byte[] key = new byte[36];
        System.arraycopy("bal/".getBytes(), 0, key, 0, 4);
        ByteBuffer.wrap(key, 4, 4).putInt(account);
        Arrays.fill(key, 8, 36, (byte) (account * 31));
        return key;
    }

    private static byte[] balance(long amount) {
        byte[] value = new byte[100];
        ByteBuffer.wrap(value).putLong(amount);
        return value;
    }

    private static byte[] markerKey(long sequence) {
        byte[] key = new byte[43];
        System.arraycopy("rw/".getBytes(), 0, key, 0, 3);
        ByteBuffer.wrap(key, 3, 8).putLong(sequence);
        Arrays.fill(key, 11, 43, (byte) sequence);
        return key;
    }

    private static byte[] marker(long sequence) {
        byte[] value = new byte[48];
        ByteBuffer.wrap(value).putLong(sequence);
        return value;
    }
}
