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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A pruning pass marks and sweeps without the exclusive state lock: reads, proofs, candidates and commits go on while
 * it runs, and a block that writes again a node the mark found unreachable keeps it.
 */
class MpfConcurrentPruningTest {
    private static final StateCommitmentIdentity IDENTITY =
            StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(0x71, 32));
    /** Well under a block interval; a blocked call would wait for the whole held pass instead. */
    private static final long BOUND_MS = 2_000;

    @Test
    void readsProofsCandidatesAndCommitsDoNotWaitForARunningPass(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = ledger(directory)) {
            for (int height = 1; height <= 20; height++) {
                commit(ledger, height, Map.of("key-" + height, "value-" + height, "changing", "at-" + height));
            }
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            Map<String, CountDownLatch> entered = Map.of("mark", new CountDownLatch(1), "sweep", new CountDownLatch(1));
            Map<String, CountDownLatch> release = Map.of("mark", new CountDownLatch(1), "sweep", new CountDownLatch(1));
            backend.pruneHook = phase -> {
                entered.get(phase).countDown();
                await(release.get(phase));
            };
            ExecutorService pruner = Executors.newSingleThreadExecutor();
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Future<Integer> pass = pruner.submit(() -> ledger.pruneStateProofsBefore(15));
                long height = 20;
                for (String phase : List.of("mark", "sweep")) {
                    assertThat(entered.get(phase).await(10, TimeUnit.SECONDS)).as("pass reached " + phase).isTrue();
                    // The watermark moved before anything is marked: a pruned height is refused, not read.
                    assertThat(ledger.stateBackend().snapshot(14)).isEmpty();
                    long next = ++height;
                    Future<?> work = caller.submit(() -> {
                        assertThat(ledger.stateBackend().get(next - 1, bytes("changing")))
                                .contains(bytes("at-" + (next - 1)));
                        assertThat(ledger.stateBackend().prove(next - 1, bytes("key-1"))).isPresent();
                        assertThat(ledger.stateGet(bytes("key-3"))).contains(bytes("value-3"));
                        commit(ledger, next, Map.of("key-" + next, "value-" + next, "changing", "at-" + next));
                        assertThat(ledger.stateBackend().get(next, bytes("key-" + next)))
                                .contains(bytes("value-" + next));
                    });
                    work.get(BOUND_MS, TimeUnit.MILLISECONDS);
                    assertThat(pass).as("the pass is still held at " + phase).isNotDone();
                    release.get(phase).countDown();
                }
                assertThat(pass.get(30, TimeUnit.SECONDS)).isPositive();
            } finally {
                release.values().forEach(CountDownLatch::countDown);
                pruner.shutdownNow();
                caller.shutdownNow();
            }
            backend.pruneHook = null;

            assertThat(ledger.tipHeight()).isEqualTo(22);
            assertThat(ledger.stateBackend().oldestProvableHeight()).isEqualTo(15);
            assertProofs(ledger, 15, 22);
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();
            assertThat(ledger.mpfProofGcCompletedWatermark()).isEqualTo(15);
            assertCacheMirrorsStore(ledger);
        }
    }

    /**
     * Nodes are content-addressed: a block that brings the state back to an earlier one writes again exactly the nodes
     * of that earlier root. When the mark (over the retained roots) found those nodes unreachable, the sweep must not
     * delete them once the block has written them.
     */
    @Test
    void aBlockThatRecreatesUnmarkedNodesDuringThePassKeepsThem(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = ledger(directory)) {
            List<byte[]> roots = new ArrayList<>();
            roots.add(null);
            roots.add(commit(ledger, 1, Map.of("a", "x", "b", "y")));
            roots.add(commit(ledger, 2, Map.of("a", "z")));
            roots.add(commit(ledger, 3, Map.of("a", "w")));
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            byte[][] recreated = new byte[1][];
            backend.pruneHook = phase -> {
                if (phase.equals("sweep")) {
                    // After the mark of version 3 alone, before the sweep: version 1's nodes are unmarked.
                    recreated[0] = commit(ledger, 4, Map.of("a", "x"));
                }
            };

            int deleted = ledger.pruneStateProofsBefore(3);
            backend.pruneHook = null;

            assertThat(recreated[0]).as("block 4 restores version 1's state, so its root").isEqualTo(roots.get(1));
            assertThat(deleted).as("version 2's own nodes are swept").isPositive();
            assertThat(ledger.mpfNodeStore().get(roots.get(2))).isNull();
            assertThat(ledger.mpfNodeStore().get(roots.get(1))).as("written again by block 4").isNotNull();
            assertThat(ledger.stateBackend().get(4, bytes("a"))).contains(bytes("x"));
            assertThat(ledger.stateBackend().get(4, bytes("b"))).contains(bytes("y"));
            assertThat(ledger.stateBackend().get(3, bytes("a"))).contains(bytes("w"));
            assertThat(ledger.stateBackend().snapshot(2)).isEmpty();
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();
            assertCacheMirrorsStore(ledger);

            // The kept nodes carry the chain on, and a later pass finds the trie whole.
            commit(ledger, 5, Map.of("a", "v"));
            assertThat(ledger.pruneStateProofsBefore(4)).isGreaterThanOrEqualTo(0);
            assertThat(ledger.stateBackend().get(4, bytes("a"))).contains(bytes("x"));
            assertThat(ledger.stateBackend().get(5, bytes("b"))).contains(bytes("y"));
        }
    }

    /** No version lies below height 1: a pass there completes at once, without a mark or a sweep. */
    @Test
    void aPassWithNothingBelowHeightOneCompletesWithoutASweep(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory)) {
            for (int height = 1; height <= 3; height++) {
                commit(ledger, height, Map.of("key-" + height, "value-" + height));
            }
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            List<String> phases = new ArrayList<>();
            backend.pruneHook = phases::add;
            assertThat(ledger.mpfProofGcCompletedWatermark()).isZero();

            assertThat(ledger.pruneStateProofsBefore(1)).isZero();
            assertThat(ledger.mpfProofGcCompletedWatermark()).isEqualTo(1);
            assertThat(ledger.pruneStateProofsBefore(1)).isZero();

            assertThat(phases).as("no mark and no sweep ran").isEmpty();
            assertProofs(ledger, 1, 3);
            ledger.pruneStateProofsBefore(2);
            assertThat(phases).containsExactly("mark", "sweep");
        }
    }

    /**
     * Blocks flip a few hundred of a few thousand keys between two values, so they keep writing again nodes earlier
     * versions held, while another thread runs pass after pass at {@code tip - 4}. Every value at every height the
     * passes must keep reads back; afterwards every proof, the integrity check and the cache agree with the store,
     * also after a reopen. It runs until {@code MIN_SWEEPS} passes have swept and advanced the completed watermark
     * (and at least {@code MIN_MS}), with a generous cap, so a slow machine runs longer instead of passing vacuously.
     */
    @Test
    void blocksThatKeepRecreatingNodesSurviveBackToBackPasses(@TempDir Path directory) throws Exception {
        int keys = 3_000;
        int perBlock = 300;
        int window = 4;
        int minSweeps = 25;
        long minMs = 4_000;
        long capMs = 120_000;
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicLong sweeps = new AtomicLong();
        AtomicLong deleted = new AtomicLong();
        TreeMap<Long, Map<String, String>> model = new TreeMap<>();
        long checks = 0;
        try (AppLedgerStore ledger = ledger(directory)) {
            Thread pruner = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        long tip = ledger.tipHeight();
                        if (tip > window + 2) {
                            long completed = ledger.mpfProofGcCompletedWatermark();
                            deleted.addAndGet(ledger.pruneStateProofsBefore(tip - window));
                            if (ledger.mpfProofGcCompletedWatermark() > completed) {
                                sweeps.incrementAndGet(); // a pass that marked, swept and moved the watermark
                            }
                        } else {
                            Thread.sleep(5);
                        }
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            }, "prune-stress");
            pruner.start();
            Map<String, String> state = new HashMap<>();
            SplittableRandom random = new SplittableRandom(7);
            long height = 0;
            long started = System.nanoTime();
            try {
                while (failure.get() == null) {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    if (elapsedMs >= capMs || sweeps.get() >= minSweeps && elapsedMs >= minMs) {
                        break;
                    }
                    height++;
                    Map<String, String> writes = new LinkedHashMap<>();
                    for (int i = 0; i < perBlock; i++) {
                        writes.put("key-" + random.nextInt(keys), "v" + random.nextInt(2));
                    }
                    commit(ledger, height, writes);
                    state.putAll(writes);
                    model.put(height, new HashMap<>(state));
                    while (model.size() > window) {
                        model.pollFirstEntry();
                    }
                    // Every height from tip - window + 1 is kept by whichever pass runs.
                    for (Map.Entry<Long, Map<String, String>> version : model.entrySet()) {
                        if (version.getKey() != height && height % 5 != 0) {
                            continue;
                        }
                        for (Map.Entry<String, String> entry : version.getValue().entrySet()) {
                            Optional<byte[]> read = ledger.stateBackend().get(version.getKey(), bytes(entry.getKey()));
                            assertThat(read).as("value of " + entry.getKey() + " at " + version.getKey()
                                    + " (tip " + height + ")").contains(bytes(entry.getValue()));
                            checks++;
                        }
                    }
                }
            } finally {
                stop.set(true);
                pruner.join(TimeUnit.SECONDS.toMillis(30));
            }
            if (failure.get() != null) {
                throw new AssertionError("pruning pass failed", failure.get());
            }
            assertThat(pruner.isAlive()).isFalse();
            assertThat(sweeps.get()).as("passes that swept while blocks committed").isGreaterThanOrEqualTo(minSweeps);
            assertThat(deleted.get()).isPositive();
            for (Map.Entry<Long, Map<String, String>> version : model.entrySet()) {
                byte[] root = ledger.stateBackend().snapshot(version.getKey()).orElseThrow().stateRoot();
                MpfTrie verifier = new MpfTrie(ledger.mpfNodeStore(), root);
                for (Map.Entry<String, String> entry : version.getValue().entrySet()) {
                    StateProof proof = ledger.stateBackend().prove(version.getKey(), bytes(entry.getKey()))
                            .orElseThrow();
                    assertThat(verifier.verifyProofWire(root, proof.canonicalKey(), proof.value(), true,
                            proof.nativeProof())).isTrue();
                }
            }
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();
            assertCacheMirrorsStore(ledger);
        }
        try (AppLedgerStore reopened = ledger(directory)) {
            for (Map.Entry<Long, Map<String, String>> version : model.entrySet()) {
                for (Map.Entry<String, String> entry : version.getValue().entrySet()) {
                    assertThat(reopened.stateBackend().get(version.getKey(), bytes(entry.getKey())))
                            .contains(bytes(entry.getValue()));
                }
            }
        }
        assertThat(checks).isPositive();
    }

    /** A node that retained state references but the store lacks aborts the pass before the sweep deletes anything. */
    @Test
    void aMissingReferencedNodeAbortsThePassBeforeAnythingIsDeleted(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = ledger(directory)) {
            for (int height = 1; height <= 8; height++) {
                commit(ledger, height, Map.of("key-" + height, "value-" + height, "changing", "at-" + height));
            }
            RocksDbNodeStore nodes = ledger.mpfNodeStore();
            byte[] child = MpfReachableMarks.children(nodes.get(ledger.stateRoot())).getFirst();
            nodes.db().delete(nodes.nodesHandle(), nodes.keyPrefixer().prefix(child));
            long stored = storedNodeCount(nodes);
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            List<String> phases = new ArrayList<>();
            backend.pruneHook = phases::add;

            assertThatThrownBy(() -> ledger.pruneStateProofsBefore(5))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("pruning pass aborted: node " + HexFormat.of().formatHex(child))
                    .hasMessageContaining("missing or malformed");

            assertThat(phases).containsExactly("mark");
            assertThat(storedNodeCount(nodes)).as("nothing deleted").isEqualTo(stored);
            assertThat(ledger.mpfProofGcCompletedWatermark()).as("the pass did not complete").isLessThan(5);
        }
    }

    /**
     * A stop (an interrupt of the pass's thread, as the runtime's shutdown sends) ends a sweep within a step, without
     * completing the pass. The next pass then leaves exactly the nodes one uninterrupted pass leaves.
     */
    @Test
    void anInterruptStopsTheSweepAndTheNextPassCompletesIt(@TempDir Path directory) throws Exception {
        java.util.Set<String> expected;
        try (AppLedgerStore reference = ledger(directory.resolve("reference"))) {
            fillManyVersions(reference);
            assertThat(reference.pruneStateProofsBefore(15)).isPositive();
            expected = storedNodes(reference.mpfNodeStore());
        }
        try (AppLedgerStore ledger = ledger(directory.resolve("stopped"))) {
            fillManyVersions(ledger);
            long stored = storedNodeCount(ledger.mpfNodeStore());
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            Thread passThread = Thread.currentThread();
            Thread[] stopper = new Thread[1];
            backend.pruneHook = phase -> {
                if (phase.equals("sweep")) {
                    // The stop lands while the sweep scans and deletes (or before its first step).
                    stopper[0] = Thread.ofPlatform().start(() -> {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(30));
                        passThread.interrupt();
                    });
                }
            };
            long started = System.nanoTime();
            try {
                assertThatThrownBy(() -> {
                    ledger.pruneStateProofsBefore(15);
                    stopper[0].join(); // the pass outran the stop: wait for it, so the next line is not reached
                }).isInstanceOf(IllegalStateException.class).hasMessageContaining("stopped");
                assertThat(Thread.interrupted()).as("the interrupt stays set for the caller").isTrue();
            } finally {
                stopper[0].join();
                Thread.interrupted();
                backend.pruneHook = null;
            }
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10);
            assertThat(ledger.mpfProofGcCompletedWatermark()).as("the pass did not complete").isLessThan(15);
            assertThat(storedNodeCount(ledger.mpfNodeStore())).isGreaterThan(expected.size()).isLessThanOrEqualTo(
                    stored);
            assertProofs(ledger, 15, 20);

            ledger.pruneStateProofsBefore(15);

            assertThat(ledger.mpfProofGcCompletedWatermark()).isEqualTo(15);
            assertThat(storedNodes(ledger.mpfNodeStore())).isEqualTo(expected);
            assertProofs(ledger, 15, 20);
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();
            assertCacheMirrorsStore(ledger);
        }
    }

    /** Twenty versions of a few thousand keys: enough garbage below height 15 for a sweep of many steps. */
    private static void fillManyVersions(AppLedgerStore ledger) {
        SplittableRandom random = new SplittableRandom(20261218);
        for (int height = 1; height <= 20; height++) {
            Map<String, String> writes = new LinkedHashMap<>();
            writes.put("key-" + height, "value-" + height);
            for (int write = 0; write < 2_000; write++) {
                writes.put("account-" + random.nextInt(5_000), "balance-" + random.nextInt());
            }
            commit(ledger, height, writes);
        }
    }

    private static java.util.Set<String> storedNodes(RocksDbNodeStore nodes) {
        java.util.Set<String> stored = new java.util.HashSet<>();
        try (org.rocksdb.ReadOptions options = nodes.keyPrefixer().createNamespaceScanReadOptions();
             org.rocksdb.RocksIterator iterator = nodes.db().newIterator(nodes.nodesHandle(), options)) {
            for (iterator.seek(nodes.keyPrefixer().namespaceStart()); iterator.isValid(); iterator.next()) {
                if (!nodes.keyPrefixer().hasCorrectPrefix(iterator.key())) break;
                stored.add(HexFormat.of().formatHex(iterator.key()));
            }
        }
        return stored;
    }

    private static long storedNodeCount(RocksDbNodeStore nodes) {
        long count = 0;
        try (org.rocksdb.ReadOptions options = nodes.keyPrefixer().createNamespaceScanReadOptions();
             org.rocksdb.RocksIterator iterator = nodes.db().newIterator(nodes.nodesHandle(), options)) {
            for (iterator.seek(nodes.keyPrefixer().namespaceStart()); iterator.isValid(); iterator.next()) {
                if (!nodes.keyPrefixer().hasCorrectPrefix(iterator.key())) break;
                count++;
            }
        }
        return count;
    }

    /** The written-key filter never misses a recorded key, whatever its length, and rarely claims a new one. */
    @Test
    void writtenNodesHasNoFalseNegatives() {
        MpfAuthenticatedStateBackend.WrittenNodes written = new MpfAuthenticatedStateBackend.WrittenNodes();
        int recorded = 3_000_000;
        int batch = 10_000;
        SplittableRandom keys = new SplittableRandom(20261215);
        for (int done = 0; done < recorded; done += batch) {
            List<byte[]> hashes = new ArrayList<>(batch);
            for (int i = 0; i < batch; i++) {
                hashes.add(randomKey(keys, 32));
            }
            written.record(hashes);
        }
        List<byte[]> odd = List.of(bytes("short"), new byte[0], randomKey(keys, 40), new byte[32]);
        written.record(odd);

        SplittableRandom replay = new SplittableRandom(20261215);
        for (int i = 0; i < recorded; i++) {
            byte[] key = randomKey(replay, 32);
            if (!written.contains(key)) {
                throw new AssertionError("recorded key " + i + " not found");
            }
        }
        odd.forEach(key -> assertThat(written.contains(key)).isTrue());
        int falsePositives = 0;
        SplittableRandom fresh = new SplittableRandom(99);
        for (int i = 0; i < 1_000_000; i++) {
            if (written.contains(randomKey(fresh, 32))) falsePositives++;
        }
        // About 0.2 expected at 3 million keys (k = 4 over 2^29 bits).
        assertThat(falsePositives).isLessThan(20);
    }

    private static byte[] randomKey(SplittableRandom random, int length) {
        byte[] key = new byte[length];
        random.nextBytes(key);
        return key;
    }

    private static void assertCacheMirrorsStore(AppLedgerStore ledger) {
        ledger.mpfNodeCache().orElseThrow().entries().forEach((key, value) ->
                assertThat(ledger.mpfNodeStore().get(key)).as("every cached node is stored").isEqualTo(value));
    }

    private static void assertProofs(AppLedgerStore ledger, int first, int last) {
        for (int height = first; height <= last; height++) {
            byte[] root = ledger.stateBackend().snapshot(height).orElseThrow().stateRoot();
            StateProof inclusion = ledger.stateBackend().prove(height, bytes("key-" + height)).orElseThrow();
            MpfTrie verifier = new MpfTrie(ledger.mpfNodeStore(), root);
            assertThat(verifier.verifyProofWire(root, inclusion.canonicalKey(), inclusion.value(), true,
                    inclusion.nativeProof())).as("proof at " + height).isTrue();
        }
    }

    private static byte[] commit(AppLedgerStore ledger, long height, Map<String, String> writes) {
        byte[] baseRoot = ledger.stateRoot() != null ? ledger.stateRoot() : new byte[32];
        CandidateState candidate = ledger.stateBackend().beginCandidate(height - 1, baseRoot, height);
        StagedStateCommit prepared = null;
        try {
            new StateCommitmentGuard(IDENTITY).apply(height, candidate);
            new LinkedHashMap<>(writes).forEach((key, value) -> candidate.put(bytes(key), bytes(value)));
            prepared = (StagedStateCommit) candidate.prepare();
            List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages = List.of();
            byte[] previousHash = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "mpf-concurrent-pruning", height,
                    previousHash, height, repeated((int) height, 32),
                    1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages),
                    prepared.stateRoot(), messages, new byte[32], FinalityCert.empty());
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
            }
            return prepared.stateRoot();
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

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test latch not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static AppLedgerStore ledger(Path directory) {
        return new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("mpf-concurrent-pruning-test"), IDENTITY);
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
