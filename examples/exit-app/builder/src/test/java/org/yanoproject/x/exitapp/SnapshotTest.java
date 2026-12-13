package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.CLAIM_PREFIX;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.STATUS_KEY;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.TOKEN;

/**
 * The {@code gw frozen-snapshot} file: parsed and shape-checked; its proofs are served only at its height and only
 * when they fold to the root in use; a tampered or misplaced proof reads as unavailable; absence proofs are checked.
 */
class SnapshotTest {
    final ExitAppFixtures.Dedicated world = new ExitAppFixtures.Dedicated(TOKEN);
    final ClaimLeafV1 leaf = world.claim(5, 1);
    final byte[] claimKey = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());

    ObjectNode file() {
        world.anchor(List.of(leaf), 1_001);
        return TestChain.snapshot(world, 1_001, "ANCHORED", List.of(claimKey, STATUS_KEY,
                        TestChain.ascii("ap/deposit/none")),
                Map.of(leaf.claimId().hex(), "vault:0"));
    }

    @Test
    void aSnapshotServesCheckedProofsAtItsHeightAndRootOnly() {
        Snapshot snapshot = Snapshot.parse(file());
        Proofs proofs = new Proofs(Optional.of(snapshot), Nodes.NONE);
        byte[] root = world.root();

        assertThat(snapshot.height()).isEqualTo(1_001);
        assertThat(snapshot.claims()).containsEntry(leaf.claimId().hex(), "vault:0");
        assertThat(proofs.at(1_001, root).inclusion(claimKey)).hasValueSatisfying(p ->
                assertThat(p.value()).isEqualTo(leaf.encode()));
        assertThat(proofs.at(1_000, root).inclusion(claimKey)).isEmpty();
        assertThat(proofs.at(1_001, new byte[32]).inclusion(claimKey)).isEmpty();
        assertThat(proofs.absence(1_001, root, TestChain.ascii("ap/deposit/none"))).isPresent();
        assertThat(proofs.absence(1_001, root, claimKey)).isEmpty();
        assertThat(proofs.covers(1_001, root)).isTrue();
        assertThat(proofs.covers(1_002, root)).isFalse();
        assertThat(proofs.snapshotMismatch(1_002, root)).hasValueSatisfying(reason -> assertThat(reason)
                .contains("the snapshot is of height 1001").contains("the root in use is height 1002"));
        assertThat(proofs.snapshotMismatch(1_001, root)).isEmpty();
    }

    @Test
    void aTamperedOrMisplacedProofReadsAsUnavailable() {
        ObjectNode file = file();
        ObjectNode envelope = (ObjectNode) file.get("proofs").get(Codec.hex(claimKey));
        envelope.put("valueHex", "00");
        Proofs proofs = new Proofs(Optional.of(Snapshot.parse(file)), Nodes.NONE);
        assertThat(proofs.at(1_001, world.root()).inclusion(claimKey)).isEmpty();

        ObjectNode misplaced = file();
        ((ObjectNode) misplaced.get("proofs")).set(Codec.hex(STATUS_KEY), misplaced.get("proofs")
                .get(Codec.hex(claimKey)).deepCopy());
        assertThatThrownBy(() -> Snapshot.parse(misplaced)).hasMessageContaining("not an envelope of that key");
    }

    @Test
    void aMalformedSnapshotIsRefusedWithWhatIsWrong() {
        ObjectNode version = file();
        version.put("version", 2);
        assertThatThrownBy(() -> Snapshot.parse(version)).hasMessageContaining("version 1");
        ObjectNode root = file();
        root.put("stateRoot", "abcd");
        assertThatThrownBy(() -> Snapshot.parse(root)).hasMessageContaining("stateRoot");
        ObjectNode mode = file();
        mode.put("mode", "LIVE");
        assertThatThrownBy(() -> Snapshot.parse(mode)).hasMessageContaining("EXIT or ANCHORED");
        ObjectNode claim = file();
        ((ObjectNode) claim.get("claims")).put(leaf.claimId().hex(), "not-a-unit");
        assertThatThrownBy(() -> Snapshot.parse(claim)).hasMessageContaining("lane unit");
        ObjectNode height = file();
        height.put("height", -4);
        assertThatThrownBy(() -> Snapshot.parse(height)).hasMessageContaining("height");
    }
}
