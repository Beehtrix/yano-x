package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

/**
 * The node cache against a large state, serial (mode off): {@code accounts} accounts of three keys each (registration,
 * balance, nonce) and three shared keys, then payment-shaped blocks through the production backend on RocksDB. A
 * payment reads the shared keys and both parties' keys (8 lookups) and writes the sender's balance and nonce and the
 * recipient's balance; parties are uniform over every account, so leaves are mostly cold. Each round measures the
 * same blocks with the cache off and on, after warm-up blocks. Execute is the block's reads and writes and its root (the
 * prepare); commit is the durable write, reported apart because a synced write's time varies with the disk. Not a test; run {@code main} with the test runtime
 * class path. Arguments: accounts (1,000,000), payments per block (1,000), measured blocks (8), rounds (2), and an
 * optional store directory to reuse a loaded state.
 */
public final class MpfNodeCacheBenchmark {
    private static final StateCommitmentIdentity IDENTITY =
            StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(0x6b, 32));
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final int WARM_UP_BLOCKS = 3;
    private static final int LOAD_KEYS_PER_BLOCK = 60_000;

    private MpfNodeCacheBenchmark() {
    }

    public static void main(String[] arguments) throws Exception {
        int accounts = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 1_000_000;
        int payments = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 1_000;
        int blocks = arguments.length > 2 ? Integer.parseInt(arguments[2]) : 8;
        int rounds = arguments.length > 3 ? Integer.parseInt(arguments[3]) : 2;
        Path directory = arguments.length > 4 ? Path.of(arguments[4]) : Files.createTempDirectory("mpf-node-cache");
        long[] bounds = {0, MpfNodeCache.DEFAULT_MAX_BYTES};
        try (AppLedgerStore ledger = new AppLedgerStore(directory.toString(),
                LoggerFactory.getLogger("node-cache-benchmark"), IDENTITY)) {
            if (ledger.tipHeight() == 0) {
                long started = System.nanoTime();
                load(ledger, accounts);
                System.out.printf("loaded %,d accounts (%,d keys) in %.1f s at %s%n", accounts, 3L * accounts + 3,
                        (System.nanoTime() - started) / 1e9, directory);
            }
            SplittableRandom random = new SplittableRandom(67);
            System.out.printf("%,d accounts, %,d payments per block, %d measured blocks after %d warm-up; per payment%n",
                    accounts, payments, blocks, WARM_UP_BLOCKS);
            for (int round = 0; round < rounds; round++) {
                for (long bound : bounds) {
                    MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
                    cache.resize(0); // starts empty
                    cache.resize(bound);
                    for (int block = 0; block < WARM_UP_BLOCKS; block++) payBlock(ledger, accounts, payments, random);
                    MpfNodeCache.Stats before = cache.stats();
                    long[] totals = new long[4];
                    List<Double> walls = new ArrayList<>();
                    for (int block = 0; block < blocks; block++) {
                        long[] measured = payBlock(ledger, accounts, payments, random);
                        totals[0] += measured[0];
                        totals[1] += measured[1];
                        totals[2] += measured[2];
                        totals[3] += measured[3];
                        walls.add(measured[0] / 1e3 / payments);
                    }
                    MpfNodeCache.Stats after = cache.stats();
                    double count = (double) blocks * payments;
                    long hits = after.hits() - before.hits();
                    long misses = after.misses() - before.misses();
                    System.out.printf("round %d cache %4d MiB: execute %6.1f us wall, %6.1f us cpu; commit %5.1f us;"
                                    + " %5.2f lookups, %5.1f node reads (%5.1f from the store), hit rate %5.1f%%, cache"
                                    + " %,d MiB; execute wall per block %s%n",
                            round, bound >> 20, totals[0] / 1e3 / count, totals[1] / 1e3 / count,
                            totals[3] / 1e3 / count, totals[2] / count,
                            (hits + misses) / count, misses / count,
                            hits + misses == 0 ? 0 : 100.0 * hits / (hits + misses), after.bytes() >> 20,
                            walls.stream().map(wall -> String.format("%.0f", wall)).toList());
                }
            }
        }
    }

    /** One payment block, committed: {@code [wall ns, thread cpu ns, key lookups]}. */
    private static long[] payBlock(AppLedgerStore ledger, int accounts, int payments, SplittableRandom random) {
        long height = ledger.tipHeight() + 1;
        int[] senders = new int[payments];
        int[] recipients = new int[payments];
        for (int i = 0; i < payments; i++) {
            senders[i] = random.nextInt(accounts);
            recipients[i] = random.nextInt(accounts);
        }
        long cpu = THREADS.getCurrentThreadCpuTime();
        long started = System.nanoTime();
        CandidateState candidate = begin(ledger, height);
        long lookups = 0;
        for (int i = 0; i < payments; i++) {
            for (int shared = 0; shared < 3; shared++) {
                candidate.get(key("shared", shared));
                lookups++;
            }
            for (String part : new String[] {"reg", "bal", "non"}) {
                candidate.get(key(part, senders[i]));
                lookups++;
            }
            candidate.get(key("reg", recipients[i]));
            byte[] recipientBalance = candidate.get(key("bal", recipients[i])).orElse(new byte[48]);
            lookups += 2;
            candidate.put(key("bal", senders[i]), value(48, height * 31 + i));
            candidate.put(key("non", senders[i]), value(8, height));
            recipientBalance = recipientBalance.clone();
            recipientBalance[0]++;
            candidate.put(key("bal", recipients[i]), recipientBalance);
        }
        StagedStateCommit prepared = (StagedStateCommit) candidate.prepare(); // the root: every trie update
        long executed = System.nanoTime() - started;
        long executedCpu = THREADS.getCurrentThreadCpuTime() - cpu;
        long committing = System.nanoTime();
        commit(ledger, prepared, height);
        return new long[] {executed, executedCpu, lookups, System.nanoTime() - committing};
    }

    private static void load(AppLedgerStore ledger, int accounts) {
        long height = ledger.tipHeight() + 1;
        CandidateState candidate = begin(ledger, height);
        for (int shared = 0; shared < 3; shared++) candidate.put(key("shared", shared), value(96, shared));
        int pending = 3;
        for (int account = 0; account < accounts; account++) {
            candidate.put(key("reg", account), value(40, account));
            candidate.put(key("bal", account), value(48, account));
            candidate.put(key("non", account), value(8, 0));
            pending += 3;
            if (pending >= LOAD_KEYS_PER_BLOCK) {
                commit(ledger, candidate, height++);
                candidate = begin(ledger, height);
                pending = 0;
            }
        }
        commit(ledger, candidate, height);
    }

    private static CandidateState begin(AppLedgerStore ledger, long height) {
        byte[] root = ledger.stateRoot() != null ? ledger.stateRoot() : new byte[32];
        CandidateState candidate = ledger.stateBackend().beginCandidate(height - 1, root, height);
        new StateCommitmentGuard(IDENTITY).apply(height, candidate);
        return candidate;
    }

    private static void commit(AppLedgerStore ledger, CandidateState candidate, long height) {
        StagedStateCommit prepared = null;
        try {
            prepared = (StagedStateCommit) candidate.prepare();
        } finally {
            if (prepared == null) candidate.discard();
        }
        commit(ledger, prepared, height);
    }

    private static void commit(AppLedgerStore ledger, StagedStateCommit prepared, long height) {
        try (prepared) {
            byte[] previousHash = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "node-cache-benchmark", height, previousHash,
                    height, repeated((int) height, 32), 1_700_000_000_000L + height,
                    AppBlockCodec.messagesRoot(List.of()), prepared.stateRoot(), List.of(), new byte[32],
                    FinalityCert.empty());
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
            }
        }
    }

    private static byte[] key(String part, int index) {
        return ("acct/" + part + "/" + index).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(int length, long seed) {
        byte[] value = new byte[length];
        new SplittableRandom(seed).nextBytes(value);
        return value;
    }

    private static byte[] repeated(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
