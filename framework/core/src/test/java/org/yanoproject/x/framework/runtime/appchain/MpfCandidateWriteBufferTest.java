package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The MPF candidate's write buffer against an incremental reference: a trie that applies every write as it comes, as
 * the candidate did before. Every read, every mid-block root, every committed root and every proof must agree.
 */
class MpfCandidateWriteBufferTest {
    private static final byte[] ZERO = new byte[32];

    /** The incremental reference: one trie over an in-memory node store, every write applied at once. */
    private static final class Reference {
        final MapNodeStore nodes = new MapNodeStore();
        MpfTrie trie = new MpfTrie(nodes);

        Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(trie.get(key));
        }

        byte[] root() {
            byte[] root = trie.getRootHash();
            return root != null ? root : ZERO.clone();
        }
    }

    private static AppLedgerStore open(Path directory) {
        return new AppLedgerStore(directory.resolve("ledger").toString(), LoggerFactory.getLogger("write-buffer"));
    }

    private static CandidateState begin(AppLedgerStore ledger) {
        byte[] root = ledger.stateRoot();
        return ledger.stateBackend().beginCandidate(ledger.tipHeight(), root != null ? root : ZERO, ledger.tipHeight()
                + 1);
    }

    private static byte[] commit(AppLedgerStore ledger, CandidateState candidate) {
        StagedStateCommit prepared = (StagedStateCommit) candidate.prepare();
        long height = ledger.tipHeight() + 1;
        byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
        AppBlock block = block(height, previous, prepared.stateRoot());
        try (prepared; WriteBatch batch = new WriteBatch()) {
            ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        }
        return prepared.stateRoot();
    }

    @Test
    void randomInterleavingsMatchTheIncrementalReference(@TempDir Path directory) {
        SplittableRandom random = new SplittableRandom(20261208);
        byte[][] keys = new byte[12][];
        for (int i = 0; i < keys.length; i++) keys[i] = bytes("key-" + i);
        Reference reference = new Reference();
        try (AppLedgerStore ledger = open(directory)) {
            for (int block = 0; block < 40; block++) {
                CandidateState candidate = begin(ledger);
                int operations = 1 + random.nextInt(60);
                for (int op = 0; op < operations; op++) {
                    byte[] key = keys[random.nextInt(keys.length)];
                    switch (random.nextInt(10)) {
                        case 0, 1, 2, 3 -> {
                            byte[] value = random.nextInt(8) == 0 ? new byte[0] : bytes("v" + random.nextInt(5));
                            candidate.put(key, value);
                            reference.trie.put(key, value);
                        }
                        case 4, 5 -> {
                            candidate.delete(key);
                            reference.trie.delete(key);
                        }
                        case 6, 7, 8 -> assertSame(candidate.get(key), reference.get(key), "get at block " + block);
                        default -> assertThat(candidate.stateRoot()).as("mid-block root at block " + block)
                                .isEqualTo(reference.root());
                    }
                }
                if (random.nextInt(5) == 0) {
                    candidate.discard();
                    // The reference drops the block as well: rebuild it at the committed root.
                    byte[] committed = ledger.stateRoot();
                    reference.trie = committed == null || Arrays.equals(committed, ZERO)
                            ? new MpfTrie(reference.nodes) : new MpfTrie(reference.nodes, committed);
                    continue;
                }
                byte[] root = commit(ledger, candidate);
                assertThat(root).as("final root at block " + block).isEqualTo(reference.root());
                for (byte[] key : keys) {
                    Optional<byte[]> expected = reference.get(key);
                    assertSame(ledger.stateGet(key), expected, "committed value");
                    if (Arrays.equals(root, ZERO)) continue; // an empty trie has no proofs
                    Optional<byte[]> proof = ledger.stateProofWire(key);
                    Optional<byte[]> expectedProof = reference.trie.getProofWire(key);
                    assertThat(proof.isPresent()).as("proof presence").isEqualTo(expectedProof.isPresent());
                    if (proof.isEmpty()) continue;
                    assertThat(proof.get()).isEqualTo(expectedProof.get());
                    assertThat(reference.trie.verifyProofWire(root, key, expected.orElse(null), expected.isPresent(),
                            proof.get())).as("proof verifies").isTrue();
                }
            }
        }
    }

    // ------------------------------------------------------------------ named cases

    private interface Steps {
        void run(CandidateState candidate, MpfTrie reference);
    }

    /** One committed base block, then {@code steps} on both; every read is compared and the final roots too. */
    private void sameAsReference(Path directory, boolean emptyBase, Steps steps) {
        Reference reference = new Reference();
        try (AppLedgerStore ledger = open(directory)) {
            if (!emptyBase) {
                CandidateState base = begin(ledger);
                base.put(bytes("present"), bytes("base"));
                base.put(bytes("other"), bytes("base"));
                reference.trie.put(bytes("present"), bytes("base"));
                reference.trie.put(bytes("other"), bytes("base"));
                assertThat(commit(ledger, base)).isEqualTo(reference.root());
            }
            CandidateState candidate = begin(ledger);
            steps.run(candidate, reference.trie);
            for (String name : List.of("present", "other", "absent", "fresh")) {
                assertSame(candidate.get(bytes(name)), reference.get(bytes(name)), name);
            }
            assertThat(candidate.stateRoot()).isEqualTo(reference.root());
            assertThat(commit(ledger, candidate)).isEqualTo(reference.root());
        }
    }

    private static void both(CandidateState candidate, MpfTrie reference, String key, String value) {
        candidate.put(bytes(key), value == null ? new byte[0] : bytes(value));
        reference.put(bytes(key), value == null ? new byte[0] : bytes(value));
    }

    private static void bothDelete(CandidateState candidate, MpfTrie reference, String key) {
        candidate.delete(bytes(key));
        reference.delete(bytes(key));
    }

    @Test
    void deleteThenPut(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> {
            bothDelete(c, r, "present");
            assertThat(c.get(bytes("present"))).isEmpty();
            both(c, r, "present", "again");
            assertThat(c.get(bytes("present"))).hasValue(bytes("again"));
        });
    }

    @Test
    void putThenDeleteOfAKeyAbsentFromTheBase(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> {
            both(c, r, "fresh", "new");
            bothDelete(c, r, "fresh");
            assertThat(c.get(bytes("fresh"))).isEmpty();
        });
    }

    @Test
    void deleteOfAnAbsentKeyOnAnEmptyBase(@TempDir Path directory) {
        sameAsReference(directory, true, (c, r) -> bothDelete(c, r, "absent"));
    }

    @Test
    void deleteOfAnAbsentKeyOnANonEmptyBase(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> bothDelete(c, r, "absent"));
    }

    @Test
    void anEmptyValueReadsBackAsAnEmptyValue(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> {
            both(c, r, "fresh", null);
            assertThat(c.get(bytes("fresh"))).hasValueSatisfying(value -> assertThat(value).isEmpty());
            c.stateRoot();
            assertThat(c.get(bytes("fresh"))).hasValueSatisfying(value -> assertThat(value).isEmpty());
        });
    }

    @Test
    void overwriteWithTheSameValue(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> both(c, r, "present", "base"));
    }

    @Test
    void writesAfterAMidBlockFlush(@TempDir Path directory) {
        sameAsReference(directory, false, (c, r) -> {
            both(c, r, "fresh", "one");
            assertThat(c.stateRoot()).isEqualTo(r.getRootHash());
            both(c, r, "fresh", "two");
            bothDelete(c, r, "other");
            assertThat(c.get(bytes("fresh"))).hasValue(bytes("two"));
            assertThat(c.stateRoot()).isEqualTo(r.getRootHash());
            both(c, r, "other", "back");
        });
    }

    @Test
    void theHeightOneMarkerIsWrittenAndCheckedThroughTheBuffer(@TempDir Path directory) {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF,
                repeated(0x25, 32));
        StateCommitmentGuard guard = new StateCommitmentGuard(identity);
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("write-buffer"), identity)) {
            CandidateState first = begin(ledger);
            guard.apply(1, first);
            assertThat(first.get(StateCommitmentIdentity.markerKey())).hasValue(identity.canonicalBytes());
            assertThatThrownBy(() -> guard.apply(1, first)).hasMessageContaining("exists before");
            commit(ledger, first);
            CandidateState second = begin(ledger);
            guard.apply(2, second);
            second.delete(StateCommitmentIdentity.markerKey());
            assertThatThrownBy(() -> guard.apply(2, second)).hasMessageContaining("absent or mismatched");
            second.discard();
            guard.verifyRetained(ledger, "write-buffer");
        }
    }

    @Test
    void aValueChangedByTheCallerAfterPutIsNotSeen(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory)) {
            CandidateState candidate = begin(ledger);
            byte[] value = bytes("original");
            candidate.put(bytes("k"), value);
            value[0] = 'X';
            byte[] read = candidate.get(bytes("k")).orElseThrow();
            assertThat(read).isEqualTo(bytes("original"));
            read[0] = 'Y';
            assertThat(candidate.get(bytes("k"))).hasValue(bytes("original"));
            MpfTrie reference = new MpfTrie(new MapNodeStore());
            reference.put(bytes("k"), bytes("original"));
            assertThat(commit(ledger, candidate)).isEqualTo(reference.getRootHash());
        }
    }

    @Test
    void argumentsAreCheckedAtTheWrite(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory)) {
            CandidateState candidate = begin(ledger);
            assertThatThrownBy(() -> candidate.put(bytes("k"), null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> candidate.put(new byte[0], bytes("v")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> candidate.delete(new byte[0])).isInstanceOf(IllegalArgumentException.class);
            candidate.discard();
            assertThatThrownBy(() -> candidate.put(bytes("k"), bytes("v"))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> candidate.delete(bytes("k"))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void aFailedFlushKeepsEveryWriteAndARetryGivesTheSameRoot(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory)) {
            CandidateState base = begin(ledger);
            MpfTrie reference = new MpfTrie(new MapNodeStore());
            for (int i = 0; i < 20; i++) {
                base.put(bytes("k" + i), bytes("v" + i));
                reference.put(bytes("k" + i), bytes("v" + i));
            }
            byte[] committedRoot = commit(ledger, base);
            // Reads left before the node store fails; MAX_VALUE means it never fails.
            AtomicInteger readsLeft = new AtomicInteger(Integer.MAX_VALUE);
            RocksDbNodeStore durable = ledger.mpfNodeStore();
            RocksDbNodeStore flaky = new RocksDbNodeStore(durable.db(), durable.nodesHandle(),
                    durable.keyPrefixer()) {
                @Override
                public byte[] get(byte[] key) {
                    if (readsLeft.getAndUpdate(n -> n == Integer.MAX_VALUE ? n : n - 1) <= 0) {
                        throw new IllegalStateException("node store unavailable");
                    }
                    return super.get(key);
                }
            };
            MpfAuthenticatedStateBackend backend = new MpfAuthenticatedStateBackend(ledger, flaky,
                    ledger.stateCommitmentIdentity(), StateCommitFaultInjector.NONE);
            // The store fails below the node cache: with the cache on, nodes read once would never fail again.
            backend.nodeCache().resize(0);

            CandidateState candidate = backend.beginCandidate(1, committedRoot, 2);
            for (int i = 0; i < 20; i += 2) {
                candidate.put(bytes("k" + i), bytes("w" + i));
                reference.put(bytes("k" + i), bytes("w" + i));
            }
            candidate.delete(bytes("k3"));
            reference.delete(bytes("k3"));
            // Fail part-way through the flush, after some buffered entries have reached the trie.
            readsLeft.set(5);
            assertThatThrownBy(candidate::stateRoot).hasStackTraceContaining("node store unavailable");
            readsLeft.set(Integer.MAX_VALUE);
            assertThat(candidate.get(bytes("k4"))).hasValue(bytes("w4"));
            assertThat(candidate.get(bytes("k3"))).isEmpty();
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());

            // A candidate whose flush failed is discarded without touching the committed store.
            CandidateState abandoned = backend.beginCandidate(1, committedRoot, 2);
            candidate.discard();
            abandoned.put(bytes("k0"), bytes("never"));
            readsLeft.set(0);
            assertThatThrownBy(abandoned::prepare).hasStackTraceContaining("node store unavailable");
            readsLeft.set(Integer.MAX_VALUE);
            abandoned.discard();
            assertThat(ledger.tipHeight()).isEqualTo(1);
            assertThat(ledger.stateRoot()).isEqualTo(committedRoot);
            assertThat(ledger.stateGet(bytes("k0"))).hasValue(bytes("v0"));
            assertThat(ledger.stateBackend().verifyIntegrity().valid()).isTrue();
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void assertSame(Optional<byte[]> actual, Optional<byte[]> expected, String what) {
        assertThat(actual.isPresent()).as(what + " presence").isEqualTo(expected.isPresent());
        expected.ifPresent(value -> assertThat(actual.orElseThrow()).as(what).isEqualTo(value));
    }

    private static AppBlock block(long height, byte[] previousHash, byte[] root) {
        AppMessage message = AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(repeated((int) height, 32))
                .chainId("write-buffer-chain")
                .topic("topic")
                .sender(repeated(8, 32))
                .senderSeq(height)
                .expiresAt(0)
                .body(bytes("body"))
                .authScheme(1)
                .authProof(repeated(9, 64))
                .build();
        List<AppMessage> messages = List.of(message);
        return new AppBlock(AppBlock.BLOCK_VERSION, "write-buffer-chain", height, previousHash, 0, new byte[0],
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages), root, messages, repeated(8, 32),
                FinalityCert.empty());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] repeated(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] key) {
            byte[] value = nodes.get(java.util.HexFormat.of().formatHex(key));
            return value != null ? value.clone() : null;
        }

        @Override public void put(byte[] key, byte[] value) {
            nodes.put(java.util.HexFormat.of().formatHex(key), value.clone());
        }

        @Override public void delete(byte[] key) {
            nodes.remove(java.util.HexFormat.of().formatHex(key));
        }
    }
}
