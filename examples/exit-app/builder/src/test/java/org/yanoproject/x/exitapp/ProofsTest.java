package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/** A snapshot serves a proof only under its own root and when the proof verifies; otherwise a node still can. */
class ProofsTest {
    @Test
    void aSnapshotOfAnotherRootAtTheSameHeightDoesNotHideTheNodesProof() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(5, 1);
        d.anchor(List.of(leaf), 1_001);
        byte[] key = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());
        Snapshot other = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(key),
                Map.of(leaf.claimId().hex(), "vault:0")));
        d.anchor(List.of(d.claim(6, 2)), 1_001);
        byte[] root = d.root();
        assertThat(other.at(1_001, root)).isFalse();

        assertThat(new Proofs(Optional.of(other), Nodes.NONE).at(1_001, root).inclusion(key)).isEmpty();
        assertThat(new Proofs(Optional.of(other), new TestChain.FakeNodes(d)).at(1_001, root).inclusion(key))
                .hasValueSatisfying(proof -> assertThat(proof.value()).isEqualTo(leaf.encode()));
    }

    @Test
    void aSavedProofThatDoesNotVerifyFallsBackToTheNode() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(5, 1);
        ClaimLeafV1 sibling = d.claim(6, 2);
        d.anchor(List.of(leaf, sibling), 1_001);
        byte[] key = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());
        byte[] siblingKey = Codec.concat(CLAIM_PREFIX, sibling.claimId().bytes());
        var file = TestChain.snapshot(d, 1_001, "ANCHORED", List.of(key, siblingKey), Map.of());
        // The saved proof of the claim carries the sibling's path: it does not fold to the root for this key.
        ObjectNode proofs = (ObjectNode) file.get("proofs");
        ((ObjectNode) proofs.get(Codec.hex(key))).put("proofWireHex", proofs.path(Codec.hex(siblingKey))
                .path("proofWireHex").asText());
        Snapshot tampered = Snapshot.parse(file);
        assertThat(tampered.at(1_001, d.root())).isTrue();

        assertThat(new Proofs(Optional.of(tampered), Nodes.NONE).at(1_001, d.root()).inclusion(key)).isEmpty();
        assertThat(new Proofs(Optional.of(tampered), new TestChain.FakeNodes(d)).at(1_001, d.root())
                .inclusion(key)).hasValueSatisfying(proof -> assertThat(proof.value()).isEqualTo(leaf.encode()));
    }
}
