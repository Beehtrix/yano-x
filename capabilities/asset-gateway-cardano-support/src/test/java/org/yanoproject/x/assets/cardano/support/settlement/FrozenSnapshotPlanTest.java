package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.filled;

/**
 * The keys a {@code frozen-snapshot} saves (ADR-059 D8g §7): for a dedicated vault and for the open vault's named
 * lanes, exactly the holder's exit leaves, the reserved claims paying the holder's key, and the deposit records the
 * proved Accept and the refunds read; and a snapshot holding only those keys' proofs is enough for the user's exits.
 */
class FrozenSnapshotPlanTest {
    private static final byte[] EXIT_PREFIX = "ap/x/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HOLDER = "alice".getBytes(StandardCharsets.US_ASCII);

    @Test
    void aDedicatedVaultsPlanIsTheHoldersLeafClaimsAndTheVaultsDepositRecordsOnBothBackends() throws Exception {
        for (ShardBackend backend : ShardBackend.values()) {
            PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN, backend);
            ClaimLeafV1 mine = world.claim(5, 1);           // pays 0x60 ‖ filled(28, 0x81)
            ClaimLeafV1 theirs = world.claim(6, 2);         // pays another key
            ClaimLeafV1 elsewhere = new ClaimLeafV1(Hash32.of(filled(32, 0x44)), Hash32.of(filled(32, 0x45)),
                    ClaimKind.USER_WITHDRAWAL, mine.value(), mine.vaultLovelace(), mine.recipient(), 100, NOW_MS);
            ResolvedOutput deposit = world.deposit(3);
            world.credit(List.of(deposit), 900, 950);
            world.anchor(List.of(mine, theirs), 1_001);
            byte[] holderKey = filled(28, 0x81);
            List<ResolvedOutput> vaultOutputs = new ArrayList<>(world.vaultUtxos);
            vaultOutputs.add(deposit);

            List<FrozenSnapshotPlan.Entry> plan = FrozenSnapshotPlan.dedicated(world.pins, EXIT_PREFIX,
                    List.of(new FrozenSnapshotPlan.Holder(holderKey, HOLDER)), List.of(mine, theirs, elsewhere),
                    vaultOutputs, true);

            assertThat(keys(plan)).containsExactlyInAnyOrder(
                    hex(OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(EXIT_PREFIX, world.pins.vaultId().bytes()),
                            HOLDER)),
                    hex(OpenVaultTxBuilder.concat(world.pins.claimKeyPrefix(), mine.claimId().bytes())),
                    hex(DedicatedUserExits.depositKey(world.pins, deposit)));
            assertThat(plan).filteredOn(entry -> entry.claim().isPresent()).singleElement()
                    .satisfies(entry -> assertThat(entry.claim()).contains(mine));

            // Only the planned keys' proofs and the domain status leaf (which every snapshot saves first), as a
            // snapshot file serves them, carry the claim exit and the proved Accept; each one also passes the
            // snapshot's own check.
            Set<String> saved = new HashSet<>(keys(plan));
            saved.add(hex(world.pins.domainStatusKey()));
            StateProof.Source snapshot = key -> saved.contains(hex(key)) ? Optional.of(world.state.proof(key))
                    : Optional.empty();
            for (FrozenSnapshotPlan.Entry entry : plan) {
                byte[] key = entry.key();
                boolean present = provable(world.state, key);
                assertThat(present ? NodeStateProofs.proves(world.state.nativeProof(key, 1_001), 1_001,
                        world.state.root(), key) : UserExits.provesAbsent(world.state.absence(key), key,
                        world.state.root())).as(entry.what()).isTrue();
            }
            world.evaluate(DedicatedUserExits.exitClaim(world.context(5), mine, ClaimStatus.RESERVED, 1_001, snapshot,
                    world.mirrors[5], NOW_MS, world.evaluator()));
            world.evaluate(DedicatedUserExits.acceptProved(world.acceptContext(), List.of(deposit), snapshot,
                    world.evaluator()));
        }
    }

    @Test
    void theOpenVaultsPlanIsTheNamedLanesLeavesClaimsRefundsAndLaneDeposits() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        byte[] holderKey = OpenVaultWorld.REFUND_KEY;
        ClaimLeafV1 claim = world.claim(OpenVaultWorld.LANE_A, 5, 1);
        ClaimLeafV1 paying = new ClaimLeafV1(claim.claimId(), claim.vaultId(), claim.kind(), claim.value(),
                claim.vaultLovelace(), PayoutWorld.cat(new byte[] {0x00}, holderKey, filled(28, 0x99)),
                claim.reservedHeight(), claim.reservedAtMs());
        ClaimLeafV1 other = world.claim(OpenVaultWorld.LANE_A, 6, 2);
        ResolvedOutput laneDeposit = world.deposit(OpenVaultWorld.LANE_A, 40, 3_000_000);
        ResolvedOutput otherLane = world.deposit(OpenVaultWorld.LANE_B, 7, 3_000_000);
        List<ResolvedOutput> outputs = new ArrayList<>(world.custody);
        outputs.add(laneDeposit);
        outputs.add(otherLane);

        List<FrozenSnapshotPlan.Entry> plan = FrozenSnapshotPlan.openVault(world.pins,
                List.of(new FrozenSnapshotPlan.Holder(holderKey, HOLDER)), List.of(OpenVaultWorld.LANE_A),
                List.of(paying, other), outputs);

        // The refund key of every world deposit is the holder's, so both deposits are refundable to it; the lane
        // deposit is listed once.
        assertThat(keys(plan)).containsExactlyInAnyOrder(
                hex(OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(OpenVaultWorld.EXIT_PREFIX,
                        OpenVaultWorld.LANE_A_ID.bytes()), HOLDER)),
                hex(OpenVaultTxBuilder.concat(PayoutWorld.CLAIM_PREFIX, paying.claimId().bytes())),
                hex(OpenVaultTxBuilder.depositKey(world.pins, laneDeposit)),
                hex(OpenVaultTxBuilder.depositKey(world.pins, otherLane)));

        // Another holder gets the lane's deposits (for accept-proved) but neither refunds nor claims.
        List<FrozenSnapshotPlan.Entry> stranger = FrozenSnapshotPlan.openVault(world.pins,
                List.of(new FrozenSnapshotPlan.Holder(filled(28, 0x12), "bob".getBytes(StandardCharsets.US_ASCII))),
                List.of(OpenVaultWorld.LANE_A), List.of(paying, other), outputs);
        assertThat(keys(stranger)).contains(hex(OpenVaultTxBuilder.depositKey(world.pins, laneDeposit)))
                .doesNotContain(hex(OpenVaultTxBuilder.depositKey(world.pins, otherLane)),
                        hex(OpenVaultTxBuilder.concat(PayoutWorld.CLAIM_PREFIX, paying.claimId().bytes())));
    }

    /**
     * Codex round 4, 3: with no lane or vault named, a snapshot still holds each holder's reserved claims and the
     * deposits refundable to the holder's key, in the open vault and in every dedicated vault; only the exit leaves
     * and the backing deposits of other depositors need a target.
     */
    @Test
    void withNoTargetTheHoldersClaimsAndRefundableDepositsAreStillPlanned() {
        PayoutWorld dedicated = new PayoutWorld(PayoutWorld.TOKEN);
        ResolvedOutput deposit = dedicated.deposit(3);     // refundable to PayoutWorld.REFUND_KEY
        ClaimLeafV1 template = dedicated.claim(5, 1);
        ClaimLeafV1 refundKeysClaim = new ClaimLeafV1(template.claimId(), template.vaultId(), template.kind(),
                template.value(), template.vaultLovelace(), PayoutWorld.cat(new byte[] {0x60},
                PayoutWorld.REFUND_KEY), template.reservedHeight(), template.reservedAtMs());
        List<ResolvedOutput> vaultOutputs = new ArrayList<>(dedicated.vaultUtxos);
        vaultOutputs.add(deposit);
        FrozenSnapshotPlan.Holder holder = new FrozenSnapshotPlan.Holder(PayoutWorld.REFUND_KEY, HOLDER);
        FrozenSnapshotPlan.Holder stranger = new FrozenSnapshotPlan.Holder(filled(28, 0x12), HOLDER);

        assertThat(keys(FrozenSnapshotPlan.dedicated(dedicated.pins, EXIT_PREFIX, List.of(holder),
                List.of(refundKeysClaim), vaultOutputs, false))).containsExactlyInAnyOrder(
                hex(OpenVaultTxBuilder.concat(dedicated.pins.claimKeyPrefix(), refundKeysClaim.claimId().bytes())),
                hex(DedicatedUserExits.depositKey(dedicated.pins, deposit)));
        assertThat(FrozenSnapshotPlan.dedicated(dedicated.pins, EXIT_PREFIX, List.of(stranger),
                List.of(refundKeysClaim), vaultOutputs, false)).isEmpty();

        OpenVaultWorld open = new OpenVaultWorld(OpenVaultBackend.JULC);
        ResolvedOutput mine = open.deposit(OpenVaultWorld.LANE_A, 40, 3_000_000);   // refundable to REFUND_KEY
        ClaimLeafV1 lane = open.claim(OpenVaultWorld.LANE_A, 5, 1);
        ClaimLeafV1 paying = new ClaimLeafV1(lane.claimId(), lane.vaultId(), lane.kind(), lane.value(),
                lane.vaultLovelace(), OpenVaultWorld.REFUND_ADDRESS, lane.reservedHeight(), lane.reservedAtMs());
        List<ResolvedOutput> outputs = new ArrayList<>(open.custody);
        outputs.add(mine);
        assertThat(keys(FrozenSnapshotPlan.openVault(open.pins, List.of(new FrozenSnapshotPlan.Holder(
                OpenVaultWorld.REFUND_KEY, HOLDER)), List.of(), List.of(paying), outputs)))
                .containsExactlyInAnyOrder(
                        hex(OpenVaultTxBuilder.concat(PayoutWorld.CLAIM_PREFIX, paying.claimId().bytes())),
                        hex(OpenVaultTxBuilder.depositKey(open.pins, mine)));
        assertThat(FrozenSnapshotPlan.openVault(open.pins, List.of(stranger), List.of(), List.of(paying), outputs))
                .isEmpty();
    }

    private static boolean provable(PayoutWorld.StateTrie state, byte[] key) {
        try {
            return NodeStateProofs.proves(state.nativeProof(key, 1_001), 1_001, state.root(), key);
        } catch (RuntimeException absent) {
            return false;
        }
    }

    private static Set<String> keys(List<FrozenSnapshotPlan.Entry> plan) {
        return plan.stream().map(entry -> hex(entry.key())).collect(Collectors.toSet());
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
