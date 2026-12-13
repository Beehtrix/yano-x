package org.yanoproject.x.framework.proof;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRootV1;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** R6: a proof binds source, lookup key, height and ordinal to a trusted root. */
class OutcomeProofVerifierTest {
    private static final String MPF = AppChainProofVerifier.MPF_BLAKE2B256_V1;
    private static final long HEIGHT = 12;

    private List<OutcomeRecordV1> records;
    private MpfTrie trie;
    private byte[] leaf;

    @BeforeEach
    void setUp() {
        records = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            records.add(new OutcomeRecordV1(HEIGHT, i, i == 3 ? "escrow" : "payments",
                    new byte[]{(byte) i}, new byte[]{(byte) (40 + i)}));
        }
        List<byte[]> hashes = records.stream().map(OutcomeRecordV1::hash).toList();
        leaf = new OutcomeRootV1(OutcomeKeys.outcomesRoot(hashes), records.size(), 1_000).encode();
        trie = new MpfTrie(new MapNodeStore());
        trie.put("app/other".getBytes(), new byte[]{1});
        trie.put(OutcomeKeys.rootKey(HEIGHT), leaf);
        trie.put(OutcomeKeys.rootKey(HEIGHT + 1), new OutcomeRootV1(new byte[32], 1, 2_000).encode());
    }

    @Test
    void verifiesAndReturnsTheRecord() {
        var result = OutcomeProofVerifier.verifyFor(proof(2, HEIGHT), OutcomeProofVerifier.Expected.of(
                "payments", new byte[]{2}), trie.getRootHash(), MPF);
        assertThat(result.valid()).as(result.reason()).isTrue();
        assertThat(result.record().orElseThrow().body()).containsExactly(42);
        assertThat(OutcomeProofVerifier.verifyFor(proof(2, HEIGHT), OutcomeProofVerifier.Expected.at(
                "payments", new byte[]{2}, HEIGHT, 2), trie.getRootHash(), MPF).valid()).isTrue();
    }

    @Test
    void refusesAnotherSourceKeyHeightOrOrdinal() {
        byte[] root = trie.getRootHash();
        assertThat(OutcomeProofVerifier.verifyFor(proof(3, HEIGHT),
                OutcomeProofVerifier.Expected.of("payments", new byte[]{3}), root, MPF).reason()).contains("source");
        assertThat(OutcomeProofVerifier.verifyFor(proof(2, HEIGHT),
                OutcomeProofVerifier.Expected.of("payments", new byte[]{4}), root, MPF).reason()).contains("key");
        assertThat(OutcomeProofVerifier.verifyFor(proof(2, HEIGHT),
                OutcomeProofVerifier.Expected.at("payments", new byte[]{2}, HEIGHT + 1, 2), root, MPF).valid())
                .isFalse();
        assertThat(OutcomeProofVerifier.verifyFor(proof(2, HEIGHT),
                OutcomeProofVerifier.Expected.at("payments", new byte[]{2}, HEIGHT, 1), root, MPF).valid())
                .isFalse();
        // The record claims height 12 but the state proof is of another height's leaf.
        assertThat(OutcomeProofVerifier.verifyFor(proof(2, HEIGHT + 1),
                OutcomeProofVerifier.Expected.of("payments", new byte[]{2}), root, MPF).valid()).isFalse();
    }

    @Test
    void refusesAChangedOrdinalPathCountLeafOrRoot() {
        byte[] root = trie.getRootHash();
        var expected = OutcomeProofVerifier.Expected.of("payments", new byte[]{2});
        OutcomeProof good = proof(2, HEIGHT);
        // the record re-stamped with another ordinal
        OutcomeRecordV1 moved = new OutcomeRecordV1(HEIGHT, 1, "payments", new byte[]{2}, new byte[]{42});
        assertThat(OutcomeProofVerifier.verifyFor(with(good, moved.encode(), good.merklePath(), good.count()),
                expected, root, MPF).valid()).isFalse();
        // another ordinal's path
        assertThat(OutcomeProofVerifier.verifyFor(with(good, good.record(), proof(1, HEIGHT).merklePath(),
                good.count()), expected, root, MPF).valid()).isFalse();
        // a count that disagrees with the leaf
        assertThat(OutcomeProofVerifier.verifyFor(with(good, good.record(), good.merklePath(), 6),
                expected, root, MPF).valid()).isFalse();
        // an untrusted root
        byte[] other = root.clone();
        other[0] ^= 1;
        assertThat(OutcomeProofVerifier.verifyFor(good, expected, other, MPF).valid()).isFalse();
        // a body swapped under the same key
        OutcomeRecordV1 forged = new OutcomeRecordV1(HEIGHT, 2, "payments", new byte[]{2}, new byte[]{99});
        assertThat(OutcomeProofVerifier.verifyFor(with(good, forged.encode(), good.merklePath(), good.count()),
                expected, root, MPF).valid()).isFalse();
        assertThat(OutcomeProofVerifier.verifyFor(null, expected, root, MPF).valid()).isFalse();
    }

    @Test
    void verifiesUnderALaterRootThatStillHoldsTheLeaf() {
        OutcomeProof early = proof(0, HEIGHT);
        trie.put("app/later".getBytes(), new byte[]{9});
        OutcomeProof later = proof(0, HEIGHT);
        var expected = OutcomeProofVerifier.Expected.of("payments", new byte[]{0});
        assertThat(OutcomeProofVerifier.verifyFor(later, expected, trie.getRootHash(), MPF).valid()).isTrue();
        assertThat(OutcomeProofVerifier.verifyFor(early, expected, trie.getRootHash(), MPF).valid()).isFalse();
    }

    private OutcomeProof proof(int ordinal, long stateKeyHeight) {
        List<byte[]> hashes = records.stream().map(OutcomeRecordV1::hash).toList();
        byte[] key = OutcomeKeys.rootKey(stateKeyHeight);
        return new OutcomeProof(records.get(ordinal).encode(), records.size(),
                OutcomeKeys.outcomeProof(hashes, ordinal), trie.get(key), key, 20, trie.getRootHash(),
                trie.getProofWire(key).orElseThrow());
    }

    private static OutcomeProof with(OutcomeProof proof, byte[] record, List<EffectProofStep> path, int count) {
        return new OutcomeProof(record, count, path, proof.rootValue(), proof.stateKey(), proof.stateHeight(),
                proof.stateRoot(), proof.stateProofWire());
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<ByteBuffer, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] hash) { return nodes.get(ByteBuffer.wrap(hash)); }
        @Override public void put(byte[] hash, byte[] node) { nodes.put(ByteBuffer.wrap(hash.clone()), node); }
        @Override public void delete(byte[] hash) { nodes.remove(ByteBuffer.wrap(hash)); }
    }
}
