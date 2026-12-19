package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateProof;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The node cache inside the MPF backend: roots, reads and proofs are the same with it on, off and nearly full, across
 * blocks, pruning and a restart; and each lifecycle rule (candidate overlay, durable-only admission, prune drop,
 * integrity from disk) holds.
 */
class MpfNodeCacheLedgerTest {
    private static final StateCommitmentIdentity IDENTITY =
            StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(0x67, 32));
    private static final long TINY = 256 * 1024;

    @Test
    void rootsReadsAndProofsMatchWithTheCacheOnOffAndTiny(@TempDir Path directory) {
        long[] bounds = {MpfNodeCache.DEFAULT_MAX_BYTES, 0, TINY};
        AppLedgerStore[] ledgers = new AppLedgerStore[bounds.length];
        for (int i = 0; i < bounds.length; i++) ledgers[i] = open(directory.resolve("l" + i), bounds[i]);
        SplittableRandom random = new SplittableRandom(20261210);
        byte[][] keys = new byte[400][];
        for (int i = 0; i < keys.length; i++) keys[i] = bytes("account-" + i);
        try {
            for (int height = 1; height <= 90; height++) {
                if (height == 45) { // restart every node: a new cache over the same store
                    for (int i = 0; i < ledgers.length; i++) {
                        ledgers[i].close();
                        ledgers[i] = open(directory.resolve("l" + i), bounds[i]);
                    }
                }
                CandidateState[] candidates = new CandidateState[ledgers.length];
                for (int i = 0; i < ledgers.length; i++) candidates[i] = begin(ledgers[i], height);
                int operations = 1 + random.nextInt(120);
                for (int op = 0; op < operations; op++) {
                    byte[] key = keys[random.nextInt(keys.length)];
                    int kind = random.nextInt(10);
                    byte[] value = new byte[random.nextInt(80)];
                    random.nextBytes(value);
                    for (CandidateState candidate : candidates) {
                        switch (kind) {
                            case 0, 1, 2, 3, 4 -> candidate.put(key, value);
                            case 5, 6 -> candidate.delete(key);
                            default -> { }
                        }
                    }
                    if (kind >= 7) {
                        Optional<byte[]> expected = candidates[1].get(key);
                        for (CandidateState candidate : candidates) {
                            assertSame(candidate.get(key), expected, "candidate read at " + height);
                        }
                    }
                }
                byte[] root = null;
                for (int i = 0; i < ledgers.length; i++) {
                    byte[] committed = commit(ledgers[i], candidates[i], height);
                    if (root == null) root = committed;
                    assertThat(committed).as("root at " + height + " with bound " + bounds[i]).isEqualTo(root);
                }
                if (height % 30 == 0) { // prune on every node alike
                    for (AppLedgerStore ledger : ledgers) ledger.pruneStateProofsBefore(height - 10);
                }
                compareCommitted(ledgers, keys, random, height);
                for (int i = 0; i < ledgers.length; i++) assertCoherent(ledgers[i], bounds[i]);
            }
            MpfNodeCache.Stats full = ledgers[0].mpfNodeCache().orElseThrow().stats();
            MpfNodeCache.Stats tiny = ledgers[2].mpfNodeCache().orElseThrow().stats();
            assertThat(full.hits()).isPositive();
            assertThat(full.clears()).as("the prunes at 60 and 90 drop only the nodes they deleted").isZero();
            assertThat(tiny.evictions()).isPositive();
            assertThat(tiny.bytes()).isLessThanOrEqualTo(TINY);
            assertThat(ledgers[1].mpfNodeCache().orElseThrow().stats().entries()).isZero();
        } finally {
            for (AppLedgerStore ledger : ledgers) ledger.close();
        }
    }

    @Test
    void aDiscardedCandidatesNodesNeverReachTheCache(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory, MpfNodeCache.DEFAULT_MAX_BYTES)) {
            commit(ledger, write(begin(ledger, 1), 1), 1);
            CandidateState candidate = begin(ledger, 2);
            candidate.put(bytes("discarded"), bytes("value"));
            byte[] discardedRoot = candidate.stateRoot();
            assertThat(candidate.get(bytes("discarded"))).contains(bytes("value"));
            candidate.discard();

            MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
            assertThat(cache.contains(discardedRoot)).isFalse();
            assertThat(cache.get(discardedRoot)).isNull();
            assertThat(ledger.stateGet(bytes("discarded"))).isEmpty();
        }
    }

    @Test
    void onlyADurableBlocksNodesAreAdmitted(@TempDir Path directory) {
        AtomicBoolean failWrite = new AtomicBoolean();
        StateCommitFaultInjector faults = point -> {
            if (failWrite.get() && point == StateCommitFaultInjector.FaultPoint.BEFORE_DURABLE_WRITE) {
                throw new IllegalStateException("injected: power lost before the write");
            }
        };
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("node-cache"), IDENTITY, faults)) {
            byte[] committedRoot = commit(ledger, write(begin(ledger, 1), 1), 1);
            MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
            assertThat(cache.contains(committedRoot)).as("a durable block's root is admitted").isTrue();

            failWrite.set(true);
            CandidateState candidate = write(begin(ledger, 2), 2);
            byte[] lostRoot = candidate.stateRoot();
            assertThatThrownBy(() -> commit(ledger, candidate, 2)).hasMessageContaining("injected");

            assertThat(ledger.tipHeight()).isEqualTo(1);
            assertThat(ledger.mpfNodeStore().get(lostRoot)).isNull();
            assertThat(cache.contains(lostRoot)).as("a block that never became durable admits nothing").isFalse();
            assertThat(cache.get(lostRoot)).isNull();
        }
    }

    @Test
    void aPruneDropsExactlyTheDeletedNodesFromTheCache(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory, MpfNodeCache.DEFAULT_MAX_BYTES)) {
            List<byte[]> roots = new ArrayList<>();
            for (int height = 1; height <= 8; height++) {
                roots.add(commit(ledger, write(begin(ledger, height), height), height));
            }
            MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
            assertThat(ledger.stateBackend().get(2, bytes("key-2"))).isPresent();
            assertThat(cache.contains(roots.get(1))).isTrue();

            assertThat(ledger.pruneStateProofsBefore(5)).isPositive();

            assertThat(ledger.mpfNodeStore().get(roots.get(1))).as("the old root was swept").isNull();
            assertThat(cache.contains(roots.get(1))).as("and no cached copy outlives it").isFalse();
            assertThat(cache.get(roots.get(1))).isNull();
            assertThat(cache.contains(roots.get(7))).as("a retained root stays cached").isTrue();
            assertThat(cache.stats().clears()).isZero();
            // A pruned height is refused by the watermark, before any trie read.
            assertThat(ledger.stateBackend().get(2, bytes("key-2"))).isEmpty();
            assertThat(ledger.stateBackend().prove(2, bytes("key-2"))).isEmpty();
            assertThat(ledger.stateBackend().get(8, bytes("key-8"))).contains(bytes("value-8"));
        }
    }

    @Test
    void bytesStagedInABatchSessionNeverEnterTheCache(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = open(directory, MpfNodeCache.DEFAULT_MAX_BYTES)) {
            commit(ledger, write(begin(ledger, 1), 1), 1);
            MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
            RocksDbNodeStore store = ledger.mpfNodeStore();
            byte[] key = MpfNodeCacheTest.hash(77);
            byte[] staged = MpfNodeCacheTest.branch(77);
            try (WriteBatch batch = new WriteBatch()) {
                store.withBatch(batch, () -> {
                    store.put(key, staged);
                    assertThat(store.get(key)).as("the session sees its staged node").isEqualTo(staged);
                    assertThat(cache.get(key)).as("the cache reads committed nodes only").isNull();
                    return null;
                });
                // The batch is discarded, never written.
            }
            assertThat(store.get(key)).isNull();
            assertThat(cache.contains(key)).isFalse();
            assertThat(cache.get(key)).isNull();
        }
    }

    @Test
    void theIntegrityCheckReadsTheStoreNotTheCache(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory, MpfNodeCache.DEFAULT_MAX_BYTES)) {
            byte[] root = commit(ledger, write(begin(ledger, 1), 1), 1);
            assertThat(ledger.mpfNodeCache().orElseThrow().contains(root)).isTrue();
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();

            ledger.mpfNodeStore().delete(root); // a damaged store

            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isFalse();
        }
    }

    @Test
    void concurrentHistoricalReadsAndProofsWhileBlocksCommit(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = open(directory, 512 * 1024)) {
            for (int height = 1; height <= 20; height++) commit(ledger, sweep(begin(ledger, height), height), height);
            AtomicBoolean done = new AtomicBoolean();
            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch started = new CountDownLatch(threads);
            List<Future<Integer>> readers = new ArrayList<>();
            MpfTrie verifier = new MpfTrie(new MpfNodeCacheTest.CountingStore());
            try {
                for (int t = 0; t < threads; t++) {
                    int seed = t;
                    readers.add(pool.submit(() -> {
                        SplittableRandom random = new SplittableRandom(seed);
                        started.countDown();
                        int reads = 0;
                        while (!done.get() || reads < 2_000) {
                            long tip = ledger.tipHeight();
                            long height = 1 + random.nextLong(tip);
                            int index = random.nextInt(SWEEP_KEYS);
                            byte[] key = bytes("sweep-" + index);
                            Optional<byte[]> expected = expectedSweep(height, index);
                            assertSame(ledger.stateBackend().get(height, key), expected, "get at " + height);
                            if (random.nextInt(8) == 0) {
                                StateProof proof = ledger.stateBackend().prove(height, key).orElseThrow();
                                assertThat(verifier.verifyProofWire(proof.snapshot().stateRoot(), key,
                                        expected.orElse(null), expected.isPresent(), proof.nativeProof()))
                                        .as("proof at " + height).isTrue();
                            }
                            reads++;
                        }
                        return reads;
                    }));
                }
                started.await();
                for (int height = 21; height <= 80; height++) {
                    commit(ledger, sweep(begin(ledger, height), height), height);
                }
                done.set(true);
                for (Future<Integer> reader : readers) assertThat(reader.get(120, TimeUnit.SECONDS)).isPositive();
            } finally {
                done.set(true);
                pool.shutdownNow();
            }
            MpfNodeCache.Stats stats = ledger.mpfNodeCache().orElseThrow().stats();
            assertThat(stats.hits()).isPositive();
            assertThat(stats.evictions()).isPositive();
            assertThat(stats.bytes()).isLessThanOrEqualTo(512 * 1024);
            assertCoherent(ledger, 512 * 1024);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static final int SWEEP_KEYS = 300;

    /** Height {@code h} writes {@code sweep-i} as {@code h:i} for every {@code i} with {@code (h + i) % 3 == 0}. */
    private static CandidateState sweep(CandidateState candidate, long height) {
        for (int i = 0; i < SWEEP_KEYS; i++) {
            if ((height + i) % 3 == 0) candidate.put(bytes("sweep-" + i), bytes(height + ":" + i));
        }
        return candidate;
    }

    private static Optional<byte[]> expectedSweep(long height, int index) {
        long last = height - Math.floorMod(height + index, 3);
        return last >= 1 ? Optional.of(bytes(last + ":" + index)) : Optional.empty();
    }

    private static void compareCommitted(AppLedgerStore[] ledgers, byte[][] keys, SplittableRandom random,
                                         long tip) {
        long oldest = ledgers[1].stateBackend().oldestProvableHeight();
        for (AppLedgerStore ledger : ledgers) {
            assertThat(ledger.stateBackend().oldestProvableHeight()).isEqualTo(oldest);
        }
        for (int probe = 0; probe < 40; probe++) {
            byte[] key = keys[random.nextInt(keys.length)];
            long height = probe % 2 == 0 ? tip : oldest + random.nextLong(tip - oldest + 1);
            Optional<byte[]> expected = ledgers[1].stateBackend().get(height, key);
            Optional<StateProof> expectedProof = ledgers[1].stateBackend().prove(height, key);
            for (AppLedgerStore ledger : ledgers) {
                assertSame(ledger.stateBackend().get(height, key), expected, "get at " + height);
                Optional<StateProof> proof = ledger.stateBackend().prove(height, key);
                assertThat(proof.isPresent()).isEqualTo(expectedProof.isPresent());
                proof.ifPresent(actual -> {
                    assertThat(actual.nativeProof()).as("proof at " + height).isEqualTo(expectedProof.get().nativeProof());
                    assertThat(actual.presence()).isEqualTo(expectedProof.get().presence());
                });
            }
        }
    }

    /** Every cached node is byte-for-byte what the store holds under its key, and the bound holds. */
    private static void assertCoherent(AppLedgerStore ledger, long bound) {
        MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
        cache.entries().forEach((key, value) -> assertThat(ledger.mpfNodeStore().get(key))
                .as("cached node equals the stored node").isEqualTo(value));
        assertThat(cache.stats().bytes()).isLessThanOrEqualTo(bound);
    }

    private static AppLedgerStore open(Path path, long bound) {
        AppLedgerStore ledger = new AppLedgerStore(path.toString(), LoggerFactory.getLogger("node-cache"), IDENTITY);
        ledger.mpfNodeCacheMaxBytes(bound);
        return ledger;
    }

    private static CandidateState begin(AppLedgerStore ledger, long height) {
        byte[] root = ledger.stateRoot() != null ? ledger.stateRoot() : new byte[32];
        CandidateState candidate = ledger.stateBackend().beginCandidate(height - 1, root, height);
        new StateCommitmentGuard(IDENTITY).apply(height, candidate);
        return candidate;
    }

    private static CandidateState write(CandidateState candidate, long height) {
        candidate.put(bytes("key-" + height), bytes("value-" + height));
        candidate.put(bytes("changing"), bytes("at-" + height));
        return candidate;
    }

    private static byte[] commit(AppLedgerStore ledger, CandidateState candidate, long height) {
        StagedStateCommit prepared = null;
        try {
            prepared = (StagedStateCommit) candidate.prepare();
            byte[] previousHash = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "node-cache", height, previousHash, height,
                    repeated((int) height, 32), 1_700_000_000_000L + height, AppBlockCodec.messagesRoot(List.of()),
                    prepared.stateRoot(), List.of(), new byte[32], FinalityCert.empty());
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
            }
            return prepared.stateRoot();
        } finally {
            if (prepared != null) {
                prepared.close();
            } else {
                candidate.discard();
            }
        }
    }

    private static void assertSame(Optional<byte[]> actual, Optional<byte[]> expected, String what) {
        assertThat(actual.isPresent()).as(what + " presence").isEqualTo(expected.isPresent());
        expected.ifPresent(value -> assertThat(actual.orElseThrow()).as(what).isEqualTo(value));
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
