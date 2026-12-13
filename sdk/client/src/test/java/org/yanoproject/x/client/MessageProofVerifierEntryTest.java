package org.yanoproject.x.client;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.proof.MessageProofPackageV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 D1, I11: a message proof accepted on the authenticated per-block entry binds the entry key the verifier
 * derives from the inclusion proof's height, never a key the package names, and the entry's message root and count.
 */
class MessageProofVerifierEntryTest {
    private static final String CHAIN = "entry-chain";
    private static final StateCommitmentIdentity IDENTITY = StateCommitmentIdentity.explicit(
            StateCommitmentProfiles.MPF, filled(3));
    private static final long TRUSTED_HEIGHT = 9;

    @Test
    void theEntryAtTheProofHeightIsAcceptedAsTheAuthenticatedBlockRecord() {
        AppMessage target = message("target");
        AppBlock block = block(5, List.of(target, message("other")));
        MpfTrie trie = trie();
        trie.put(FinalizedBlockMessageRootIndex.blockKey(5), entry(block));
        var result = MessageProofVerifier.verify(pkg(target, block, envelope(trie, 5)), trust(trie));

        assertThat(result.accepted()).isTrue();
        assertThat(result.messageRootStateBound()).isTrue();
        assertThat(result.finalityEvidence())
                .isEqualTo(ProofLabVocabulary.FinalityEvidence.AUTHENTICATED_BLOCK_RECORD);
    }

    /**
     * I11: the same entry value under another height's key (as when two blocks carry the same messages, root and
     * count) proves nothing about the proof's height: the verifier derives the key from that height.
     */
    @Test
    void anEntryProvenAtAnotherHeightsKeyIsRefused() {
        AppMessage target = message("target");
        AppBlock block = block(5, List.of(target));
        byte[] value = entry(block);
        MpfTrie trie = trie();
        trie.put(FinalizedBlockMessageRootIndex.blockKey(6), value);
        trie.put(FinalizedBlockMessageRootIndex.blockKey(4), value);
        for (long other : new long[] {4, 6}) {
            var result = MessageProofVerifier.verify(pkg(target, block, envelope(trie, other)), trust(trie));
            assertThat(result.messageRootStateBound()).as("entry of height %d", other).isFalse();
            assertThat(result.accepted()).as("entry of height %d", other).isFalse();
        }
    }

    /** I2 on the verifier side: an entry whose message root or count differs from the inclusion proof is refused. */
    @Test
    void anEntryOfOtherMessagesIsRefused() {
        AppMessage target = message("target");
        AppBlock block = block(5, List.of(target, message("other")));
        for (AppBlock entryBlock : List.of(block(5, List.of(target)),
                block(5, List.of(target, message("other"), message("third"))),
                block(5, List.of(target, message("swapped"))))) {
            MpfTrie trie = trie();
            trie.put(FinalizedBlockMessageRootIndex.blockKey(5), entry(entryBlock));
            var result = MessageProofVerifier.verify(pkg(target, block, envelope(trie, 5)), trust(trie));
            assertThat(result.accepted()).as("%d messages", entryBlock.messages().size()).isFalse();
        }
    }

    private static MessageProofPackageV1 pkg(AppMessage target, AppBlock block, StateProofEnvelope entryProof) {
        MessageInclusionProof inclusion = MessageInclusionProof.fromBlock(block, target.getMessageId()).orElseThrow();
        return new MessageProofPackageV1(MessageProofPackageV1.SCHEMA, CHAIN, IDENTITY, target.getMessageId(),
                null, inclusion, null, entryProof, null, null,
                MessageProofPackageV1.VerificationPolicy.NODE_CONFIRMED_ANCHOR_LINKAGE,
                ProofLabVocabulary.Availability.NOT_PROVEN, null);
    }

    private static StateProofEnvelope envelope(MpfTrie trie, long entryHeight) {
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(entryHeight);
        StateProof proof = new StateProof(new StateSnapshot(IDENTITY, TRUSTED_HEIGHT, trie.getRootHash()), key,
                trie.get(key), StateProof.Presence.PRESENT, StateCommitmentProfiles.MPF.proofEncodingId(),
                trie.getProofWire(key).orElseThrow());
        return new StateProofEnvelope(1, CHAIN, filled(5), proof, FinalityCert.empty());
    }

    private static MessageProofVerifier.TrustContext trust(MpfTrie trie) {
        return new MessageProofVerifier.TrustContext(CHAIN, IDENTITY, TRUSTED_HEIGHT, trie.getRootHash(), null,
                ProofLabVocabulary.TrustLevel.CALLER_PINNED_ROOT, null);
    }

    private static byte[] entry(AppBlock block) {
        return new FinalizedBlockMessageRootIndex.BlockRecord(block.messagesRoot(), block.messages().size(),
                new byte[32], 0, block.timestamp(), filled(0x0e)).canonicalBytes();
    }

    private static MpfTrie trie() {
        MpfTrie trie = new MpfTrie(new MapNodeStore());
        trie.put("app/unrelated".getBytes(StandardCharsets.UTF_8), new byte[] {1});
        return trie;
    }

    private static AppBlock block(long height, List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, filled(9), 0, new byte[0], 1_000 + height,
                AppBlockCodec.messagesRoot(messages), filled(7), messages, filled(1), FinalityCert.empty());
    }

    private static AppMessage message(String body) {
        byte[] sender = filled(2);
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        byte[] id = AppMessage.computeMessageId(CHAIN, "records", sender, 1, 2_000_000_000L, payload);
        return AppMessage.builder().version(AppMessage.ENVELOPE_VERSION).messageId(id).chainId(CHAIN)
                .topic("records").sender(sender).senderSeq(1).expiresAt(2_000_000_000L).body(payload)
                .authScheme(0).authProof(new byte[0]).build();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] key) {
            byte[] value = nodes.get(HexFormat.of().formatHex(key));
            return value != null ? value.clone() : null;
        }

        @Override public void put(byte[] key, byte[] value) {
            nodes.put(HexFormat.of().formatHex(key), value.clone());
        }

        @Override public void delete(byte[] key) {
            nodes.remove(HexFormat.of().formatHex(key));
        }
    }
}
