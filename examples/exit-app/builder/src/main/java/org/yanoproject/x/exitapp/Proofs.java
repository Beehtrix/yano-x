package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.client.MpfProofConverter;
import org.yanoproject.x.client.ProofVerifier;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;

import java.util.Optional;

/**
 * Where state proofs come from for one request: the snapshot the browser uploaded and the configured nodes, asked per
 * key (snapshot first when it was taken at the height and root in use and its proof verifies, then the nodes).
 * Every proof is checked: an inclusion proof must be of the key at exactly the height and root in use and fold to
 * that root ({@link NodeStateProofs#at}); an absence proof must prove the key absent under that root
 * ({@link UserExits#provesAbsent}). The root comes from L1 (the frozen root, or the live anchor's), never from a
 * source.
 */
public final class Proofs {
    private final Optional<Snapshot> snapshot;
    private final Nodes nodes;

    public Proofs(Optional<Snapshot> snapshot, Nodes nodes) {
        this.snapshot = snapshot;
        this.nodes = nodes;
    }

    public Optional<Snapshot> snapshot() {
        return snapshot;
    }

    public Nodes nodes() {
        return nodes;
    }

    /** The checked proofs under {@code (height, root)}. */
    public StateProof.Source at(long height, byte[] root) {
        byte[] pinned = root.clone();
        return NodeStateProofs.at(height, pinned, (h, key) -> inclusion(h, pinned, key));
    }

    /**
     * A native inclusion proof of {@code key} at {@code height} under {@code root}: the snapshot's when the snapshot
     * was taken at exactly that height and root and its proof folds to that root, else a node's. A snapshot of
     * another root, or a saved proof that does not verify, never hides a node's proof.
     */
    public Optional<NodeStateProofs.NativeProof> inclusion(long height, byte[] root, byte[] key) {
        Optional<NodeStateProofs.NativeProof> saved = snapshot.filter(s -> s.at(height, root))
                .flatMap(s -> Optional.ofNullable(s.proofs().get(Codec.hex(key))))
                .flatMap(envelope -> nativeProof(envelope, height))
                .filter(proof -> NodeStateProofs.proves(proof, height, root, key));
        if (saved.isPresent()) return saved;
        return nodes.proof(height, key).flatMap(envelope -> nativeProof(envelope, height));
    }

    /** A checked absence proof of {@code key} under {@code (height, root)}: the snapshot's, else a node's. */
    public Optional<MpfNormalizedNonMembershipProof> absence(long height, byte[] root, byte[] key) {
        Optional<MpfNormalizedNonMembershipProof> saved = snapshot.filter(s -> s.at(height, root))
                .flatMap(s -> Optional.ofNullable(s.proofs().get(Codec.hex(key))))
                .flatMap(envelope -> absenceOf(envelope, height, root, key));
        if (saved.isPresent()) return saved;
        return nodes.proof(height, key).flatMap(envelope -> absenceOf(envelope, height, root, key));
    }

    /** Whether any source can serve proofs under {@code (height, root)}. */
    public boolean covers(long height, byte[] root) {
        return nodes.configured() || snapshot.filter(s -> s.at(height, root)).isPresent();
    }

    /**
     * The plain reason a snapshot cannot serve the root in use (B5), or empty when there is none or it matches. A
     * request with no node and such a snapshot is refused with this reason.
     */
    public Optional<String> snapshotMismatch(long height, byte[] root) {
        return snapshot.filter(s -> !s.at(height, root)).map(s -> "the snapshot is of height " + s.height()
                + " (root " + Codec.hex(s.stateRoot()) + "), the root in use is height " + height + " (root "
                + Codec.hex(root) + ")");
    }

    /** Why no proof source covers {@code (height, root)}. */
    public String uncovered(long height, byte[] root) {
        return snapshotMismatch(height, root).map(reason -> reason + ", and no node is configured")
                .orElse("no proof source: upload a snapshot taken at height " + height
                        + ", or ask a builder configured with a node");
    }

    /** The native inclusion proof of a PRESENT envelope at exactly {@code height}. */
    static Optional<NodeStateProofs.NativeProof> nativeProof(JsonNode node, long height) {
        try {
            if (!"PRESENT".equals(node.path("presence").asText()) || node.path("committedHeight").asLong() != height) {
                return Optional.empty();
            }
            return Optional.of(new NodeStateProofs.NativeProof(height, Codec.hex(node.path("stateRoot").asText(null),
                    32, 32, "state root"), Codec.hex(node.path("key").asText(null), 1, 1024, "key"),
                    Codec.hex(node.path("valueHex").asText(null), 0, 1 << 20, "value"),
                    Codec.hex(node.path("proofWireHex").asText(null), 1, 1 << 20, "proof")));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /**
     * The absence proof an ABSENT envelope carries, normalized with the client SDK's converter and checked to prove
     * {@code key} absent under {@code root}; empty for anything else.
     */
    static Optional<MpfNormalizedNonMembershipProof> absenceOf(JsonNode node, long height, byte[] root, byte[] key) {
        try {
            if (!"ABSENT".equals(node.path("presence").asText())
                    || (node.has("committedHeight") && node.path("committedHeight").asLong() != height)) {
                return Optional.empty();
            }
            ProofVerifier.ProfileMetadata metadata = ProofVerifier.profileMetadata(ProofVerifier.MPF_BLAKE2B256_V1)
                    .orElseThrow();
            AppChainClient.Proof proof = new AppChainClient.Proof(node.path("key").asText(),
                    node.path("chainId").asText("snapshot"), node.path("stateRoot").asText(),
                    node.path("proofWireHex").asText(), null, height, height, 1, ProofVerifier.MPF_BLAKE2B256_V1,
                    metadata.backend(), metadata.commitmentFormatId(), metadata.formatFingerprintHex(),
                    "00".repeat(32), metadata.proofEncodingId(), metadata.nativeVersioning(),
                    metadata.physicalDelete(), height, AppChainClient.ProofPresence.ABSENT, null, null);
            MpfNormalizedNonMembershipProof absence = MpfProofConverter.convertAbsence(proof);
            return UserExits.provesAbsent(absence, key, root) ? Optional.of(absence) : Optional.empty();
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }
}
