package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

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
