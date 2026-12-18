package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What a proof-pruning pass costs the blocks that commit while it runs, on a real {@link AppLedgerStore}. Not a unit
 * test.
 *
 * <pre>
 * build DIR ACCOUNTS BLOCKS CHANGES          a ledger of ACCOUNTS accounts (genesis blocks of 50,000), then BLOCKS
 *                                            blocks of CHANGES random balance updates each
 * run DIR WINDOW CHANGES INTERVAL_MS THREADS commits a block of CHANGES updates every INTERVAL_MS for 150 s (120 s warm-up, 30 s baseline), then runs
 *                                            one pass that keeps the newest WINDOW versions (THREADS mark workers)
 *                                            while the blocks go on, and 30 s more; prints the pass's duration and
 *                                            the commit latency before, during the mark, during the sweep and
 *                                            after the pass; writes every commit to DIR/commits.csv
 * </pre>
 *
 * <p>A run changes the ledger: copy the built directory for each run (on APFS {@code cp -cR} clones it at once).
 * Run it through {@code ./gradlew :framework:core:benchmarkMpfPruningPass -PpruneBench="run DIR ..."} (2 GB heap,
 * the node's minimum).</p>
 */
public final class MpfPruningPassBenchmark {
    private static final StateCommitmentIdentity IDENTITY =
            StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(0x71, 32));
    private static final int GENESIS_BLOCK_ACCOUNTS = 50_000;
    /** Warm-up (JIT, node cache) before the measured baseline, which is the {@link #BASELINE_MS} before the pass. */
    private static final long WARMUP_MS = 120_000;
    private static final long BASELINE_MS = 30_000;
    private static final long TAIL_MS = 30_000;

    private MpfPruningPassBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        switch (args[0]) {
            case "build" -> build(dir, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                    Integer.parseInt(args[4]));
            case "run" -> run(dir, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Long.parseLong(args[4]),
                    Integer.parseInt(args[5]));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void build(Path dir, int accounts, int blocks, int changes) throws java.io.IOException {
        SplittableRandom random = new SplittableRandom(20261218);
        long started = System.nanoTime();
        try (AppLedgerStore ledger = ledger(dir)) {
            for (int first = 0; first < accounts; first += GENESIS_BLOCK_ACCOUNTS) {
                List<byte[][]> writes = new ArrayList<>();
                for (int account = first; account < Math.min(accounts, first + GENESIS_BLOCK_ACCOUNTS); account++) {
                    writes.add(new byte[][]{bytes("account-" + account), bytes("balance-" + random.nextInt())});
                }
                commit(ledger, ledger.tipHeight() + 1, writes);
            }
            for (int block = 0; block < blocks; block++) {
                commit(ledger, ledger.tipHeight() + 1, updates(random, accounts, changes));
                if (block % 100 == 0) {
                    System.out.printf("built %d blocks in %.0f s%n", block, (System.nanoTime() - started) / 1e9);
                }
            }
            System.out.printf("BUILT tip=%d in %.0f s%n", ledger.tipHeight(), (System.nanoTime() - started) / 1e9);
        }
        // The run phase updates exactly these accounts, so it measures updates, not trie growth.
        java.nio.file.Files.writeString(dir.resolve("accounts"), Integer.toString(accounts));
    }

    private static void run(Path dir, int window, int changes, long intervalMs, int threads) throws Exception {
        try (AppLedgerStore ledger = ledger(dir)) {
            int accountCount = Integer.parseInt(java.nio.file.Files.readString(dir.resolve("accounts")).trim());
            List<long[]> samples = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicBoolean stop = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicLong passStart = new AtomicLong(Long.MAX_VALUE);
            AtomicLong passEnd = new AtomicLong(Long.MAX_VALUE);
            AtomicLong sweepStart = new AtomicLong(Long.MAX_VALUE);
            ((MpfAuthenticatedStateBackend) ledger.stateBackend()).pruneHook = phase -> {
                if (phase.equals("sweep")) {
                    sweepStart.set(System.nanoTime());
                }
            };
            Thread blocks = new Thread(() -> {
                SplittableRandom random = new SplittableRandom(7);
                long next = System.nanoTime();
                try {
                    while (!stop.get()) {
                        List<byte[][]> writes = updates(random, accountCount, changes);
                        long began = System.nanoTime();
                        commit(ledger, ledger.tipHeight() + 1, writes);
                        samples.add(new long[]{began, System.nanoTime() - began});
                        next += TimeUnit.MILLISECONDS.toNanos(intervalMs);
                        long wait = next - System.nanoTime();
                        if (wait > 0) {
                            TimeUnit.NANOSECONDS.sleep(wait);
                        } else {
                            next = System.nanoTime(); // a late block starts the next interval, like a proposer
                        }
                    }
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "bench-blocks");
            blocks.start();
            long tip;
            long retainFrom;
            int deleted;
            try {
                Thread.sleep(WARMUP_MS + BASELINE_MS);
                tip = ledger.tipHeight();
                retainFrom = tip - window + 1;
                passStart.set(System.nanoTime());
                deleted = ledger.pruneStateProofsBefore(retainFrom, null, () -> new long[0], threads);
                passEnd.set(System.nanoTime());
                Thread.sleep(TAIL_MS);
            } finally {
                // The writer commits through the ledger: stop it before the ledger closes, also after a failure.
                stop.set(true);
                blocks.join();
            }
            if (failure.get() != null) {
                throw new IllegalStateException("block commits failed", failure.get());
            }
            List<long[]> copy;
            synchronized (samples) {
                copy = new ArrayList<>(samples);
            }
            System.out.printf("RESULT tipAtPass=%d retainFrom=%d deleted=%d passSeconds=%.1f markSeconds=%.1f%n", tip,
                    retainFrom, deleted, (passEnd.get() - passStart.get()) / 1e9,
                    (sweepStart.get() - passStart.get()) / 1e9);
            List<String> csv = new ArrayList<>(List.of("offsetFromPassStartMs,commitMs"));
            copy.forEach(s -> csv.add(String.format("%.0f,%.1f", (s[0] - passStart.get()) / 1e6, s[1] / 1e6)));
            java.nio.file.Files.write(dir.resolve("commits.csv"), csv);
            long baselineFrom = passStart.get() - TimeUnit.MILLISECONDS.toNanos(BASELINE_MS);
            report("before", copy.stream().filter(s -> s[0] >= baselineFrom && s[0] < passStart.get())
                    .mapToLong(s -> s[1]).toArray());
            report("mark", copy.stream().filter(s -> s[0] >= passStart.get() && s[0] < sweepStart.get())
                    .mapToLong(s -> s[1]).toArray());
            report("sweep", copy.stream().filter(s -> s[0] >= sweepStart.get() && s[0] < passEnd.get())
                    .mapToLong(s -> s[1]).toArray());
            report("during", copy.stream().filter(s -> s[0] >= passStart.get() && s[0] < passEnd.get())
                    .mapToLong(s -> s[1]).toArray());
            report("after", copy.stream().filter(s -> s[0] >= passEnd.get()).mapToLong(s -> s[1]).toArray());
        }
    }

    private static void report(String phase, long[] nanos) {
        if (nanos.length == 0) {
            System.out.printf("COMMIT %s n=0%n", phase);
            return;
        }
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        long overOneSecond = Arrays.stream(sorted).filter(n -> n > 1_000_000_000L).count();
        System.out.printf("COMMIT %s n=%d p50=%.1f ms p95=%.1f ms p99=%.1f ms max=%.1f ms over1s=%d%n", phase,
                sorted.length, at(sorted, 0.50), at(sorted, 0.95), at(sorted, 0.99), sorted[sorted.length - 1] / 1e6,
                overOneSecond);
    }

    private static double at(long[] sorted, double quantile) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(quantile * sorted.length) - 1)] / 1e6;
    }

    private static List<byte[][]> updates(SplittableRandom random, int accounts, int changes) {
        List<byte[][]> writes = new ArrayList<>(changes);
        for (int change = 0; change < changes; change++) {
            writes.add(new byte[][]{bytes("account-" + random.nextInt(accounts)), bytes("balance-" + random.nextInt())});
        }
        return writes;
    }

    private static void commit(AppLedgerStore ledger, long height, List<byte[][]> writes) {
        byte[] baseRoot = ledger.stateRoot() != null ? ledger.stateRoot() : new byte[32];
        CandidateState candidate = ledger.stateBackend().beginCandidate(height - 1, baseRoot, height);
        StagedStateCommit prepared = null;
        try {
            new StateCommitmentGuard(IDENTITY).apply(height, candidate);
            for (byte[][] write : writes) {
                candidate.put(write[0], write[1]);
            }
            prepared = (StagedStateCommit) candidate.prepare();
            List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages = List.of();
            byte[] previousHash = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "mpf-pruning-bench", height,
                    previousHash, height, repeated((int) height, 32),
                    1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages),
                    prepared.stateRoot(), messages, new byte[32], FinalityCert.empty());
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
            }
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            if (prepared != null) {
                prepared.close();
            } else {
                candidate.discard();
            }
        }
    }

    private static AppLedgerStore ledger(Path dir) {
        return new AppLedgerStore(dir.resolve("ledger").toString(), LoggerFactory.getLogger("mpf-pruning-bench"),
                IDENTITY);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] repeated(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
