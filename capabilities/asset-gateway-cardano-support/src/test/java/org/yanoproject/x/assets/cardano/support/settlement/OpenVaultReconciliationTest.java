package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_B;

/**
 * ADR-065 D12, D16: the reconciliation of a two-lane open vault, per lane, with held, released, malformed,
 * credited-but-unaccepted, in-flight and unattributed outputs at the one open address.
 */
class OpenVaultReconciliationTest {
    static BigInteger n(long value) {
        return BigInteger.valueOf(value);
    }

    static AssetAccounts.VaultCounters counters(long available, long lovelaceAvailable) {
        return new AssetAccounts.VaultCounters(n(available), BigInteger.ZERO, n(available), BigInteger.ZERO,
                n(lovelaceAvailable), BigInteger.ZERO, n(lovelaceAvailable), BigInteger.ZERO);
    }

    @Test
    void eachLaneIsReconciledAgainstItsOwnCustodyAndTheRestIsTheOpenVaultBucket() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        Map<Hash32, DepositRecordV1> records = new HashMap<>();
        ResolvedOutput credited = world.deposit(LANE_A, 500, 3_000_000);
        ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
        ResolvedOutput released = world.deposit(LANE_A, 70, 2_500_000);
        ResolvedOutput malformed = world.deposit(LANE_B, 5, 2_000_000);
        ResolvedOutput inFlight = world.deposit(LANE_A, 9, 2_200_000);
        ResolvedOutput mixed = world.deposit(1_700_000, Map.of(LANE_A, n(1), OpenVaultWorld.STRAY, n(1)));
        for (DepositRecordV1 record : List.of(
                world.record(credited, 900, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE),
                world.record(held, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.PENDING_LISTING),
                world.record(released, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.RELEASED),
                world.record(malformed, 900, DepositRecordV1.Status.UNCREDITED,
                        DepositAdmission.Reason.DATUM_MALFORMED),
                world.record(mixed, 900, DepositRecordV1.Status.UNATTRIBUTED, DepositAdmission.Reason.MIXED_ASSETS))) {
            records.put(record.depositId(), record);
        }
        ResolvedOutput stray = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x71, 0), world.pins.address(),
                n(1_500_000), new TreeMap<>(Map.of(OpenVaultWorld.STRAY, n(3))), Optional.empty(), Optional.empty()));
        records.put(world.record(stray, 900, DepositRecordV1.Status.UNATTRIBUTED, DepositAdmission.Reason.NOT_A_DEPOSIT)
                .depositId(), world.record(stray, 900, DepositRecordV1.Status.UNATTRIBUTED,
                DepositAdmission.Reason.NOT_A_DEPOSIT));
        List<ResolvedOutput> scan = new ArrayList<>(world.utxos.values());

        // Lane A owes its custody's 1,000,000 plus the credited 500, and that lovelace less the floor.
        VaultReconciliation.Consensus a = new VaultReconciliation.Consensus(1_000,
                counters(1_000_500, 60_000_000 + 3_000_000), id -> Optional.ofNullable(records.get(id)), List.of(),
                Set.of());
        VaultReconciliation.Consensus b = new VaultReconciliation.Consensus(1_000, counters(1_000_000, 60_000_000),
                id -> Optional.ofNullable(records.get(id)), List.of(), Set.of());
        VaultReconciliation.OpenReport report = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, a), new VaultReconciliation.OpenLane(world.laneB, b)),
                id -> Optional.ofNullable(records.get(id)), new VaultReconciliation.L1Scan(Optional.of(
                new VaultReconciliation.L1Point(10, "ab".repeat(32))), scan, true), 1_000);

        assertThat(report.lanes()).extracting(VaultReconciliation.Report::verdict)
                .containsExactly(VaultReconciliation.Verdict.BALANCED, VaultReconciliation.Verdict.BALANCED);
        VaultReconciliation.Unit laneAsset = report.lanes().getFirst().units().getFirst();
        assertThat(laneAsset.accepted()).isEqualTo(n(1_000_000));
        assertThat(laneAsset.creditedUnaccepted()).isEqualTo(n(500));
        assertThat(report.lanes().get(1).units().getFirst().accepted()).isEqualTo(n(1_000_000));

        Map<String, BigInteger> bucket = new TreeMap<>();
        report.bucket().units().forEach(unit -> bucket.put(unit.unit(), unit.l1Total()));
        assertThat(report.bucket().vaultId()).isEqualTo(OpenVaultWorld.OPEN_ID);
        assertThat(bucket).containsEntry("lovelace:held", n(3_000_000))
                .containsEntry("lovelace:released", n(2_500_000))
                .containsEntry("lovelace:malformed", n(2_000_000))
                .containsEntry("lovelace:in-flight", n(2_200_000))
                .containsEntry("lovelace:unattributed", n(1_700_000 + 1_500_000));
        assertThat(report.bucket().verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);

        // A shortfall in one lane is that lane's alone: the other lane and the bucket are unaffected.
        VaultReconciliation.Consensus short_ = new VaultReconciliation.Consensus(1_000,
                counters(1_000_600, 60_000_000 + 3_000_000), id -> Optional.ofNullable(records.get(id)), List.of(),
                Set.of());
        VaultReconciliation.OpenReport discrepancy = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, short_), new VaultReconciliation.OpenLane(world.laneB, b)),
                id -> Optional.ofNullable(records.get(id)), new VaultReconciliation.L1Scan(Optional.of(
                new VaultReconciliation.L1Point(10, "ab".repeat(32))), scan, true), 1_000);
        assertThat(discrepancy.lanes()).extracting(VaultReconciliation.Report::verdict)
                .containsExactly(VaultReconciliation.Verdict.DISCREPANCY, VaultReconciliation.Verdict.BALANCED);
    }

    static VaultReconciliation.L1Scan scan(List<ResolvedOutput> outputs) {
        return new VaultReconciliation.L1Scan(Optional.of(new VaultReconciliation.L1Point(10, "ab".repeat(32))),
                outputs, true);
    }

    /**
     * Q11 (O3): lane B's payout on a shard does not explain lane A's shortfall. Only claims whose nullifiers explain
     * the live root count as in flight, and they count for their own lane.
     */
    @Test
    void anotherLanesPayoutNeverMasksALanesShortfall() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 4;
        ClaimLeafV1 paidB = world.claim(LANE_B, shard, 1);
        ClaimLeafV1 reservedA = world.claim(LANE_A, shard, 2);
        ShardMirror live = ShardMirror.of(shard, List.of(paidB.claimId()));
        Hash32 root = Hash32.of(live.root());
        // The live lane continuations name lane B's paid claim; lane A's reserved claim is named by none.
        VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard, root, List.of(),
                List.of(List.of(reservedA.claimId()), List.of(paidB.claimId())), List.of(reservedA, paidB));
        assertThat(attribution.pending()).containsExactly(paidB.claimId());
        assertThat(attribution.conservative()).isFalse();
        Set<Hash32> pending = attribution.pending();
        List<ResolvedOutput> custody = new ArrayList<>(world.custody);
        // Lane A is short by its reserved claim's quantity: custody holds 1,000,000, the counters owe 1,000,000 plus
        // the reserved claim. Lane B's paid claim already left its custody.
        long a = reservedA.value().quantityOf(LANE_A).longValueExact();
        long b = paidB.value().quantityOf(LANE_B).longValueExact();
        VaultReconciliation.Consensus laneA = new VaultReconciliation.Consensus(1_000, new AssetAccounts.VaultCounters(
                n(1_000_000 + a), BigInteger.ZERO, n(1_000_000), n(a), n(60_000_000), BigInteger.ZERO,
                n(60_000_000 - 1_500_000), n(1_500_000)), id -> Optional.empty(), List.of(reservedA), Set.of(),
                Optional.of(pending));
        VaultReconciliation.Consensus laneB = new VaultReconciliation.Consensus(1_000, new AssetAccounts.VaultCounters(
                n(1_000_000), BigInteger.ZERO, n(1_000_000 - b), n(b), n(60_000_000), BigInteger.ZERO,
                n(60_000_000 - 1_500_000), n(1_500_000)), id -> Optional.empty(), List.of(paidB), Set.of(),
                Optional.of(pending));
        List<ResolvedOutput> l1 = new ArrayList<>();
        for (ResolvedOutput out : custody) {
            // Lane B's continuation paid b tokens and 1.5 ADA out.
            boolean laneBCont = out.assets().containsKey(LANE_B);
            l1.add(laneBCont ? new ResolvedOutput(out.outpoint(), out.address(), out.lovelace().subtract(n(1_500_000)),
                    new TreeMap<>(Map.of(LANE_B, n(1_000_000 - b))), out.inlineDatum(), Optional.empty()) : out);
        }
        VaultReconciliation.OpenReport report = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, laneA), new VaultReconciliation.OpenLane(world.laneB,
                        laneB)), id -> Optional.empty(), scan(l1), 1_000);
        assertThat(report.lanes().getFirst().verdict()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
        assertThat(report.lanes().get(1).verdict()).isEqualTo(VaultReconciliation.Verdict.IN_FLIGHT);
    }

    /**
     * Q20 (O9): one lane's chained payouts. Settle 1 landed (not yet confirmed) and Settle 2 spent its continuation,
     * so only Settle 2's ids are on a live continuation: the root cannot be explained, and that shard alone falls back
     * to the conservative rule (its reserved claims may be pending), never UNAVAILABLE.
     */
    @Test
    void chainedPayoutsOfOneLaneFallBackConservativelyForTheirShardOnly() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 5;
        ClaimLeafV1 first = world.claim(LANE_A, shard, 11);
        ClaimLeafV1 second = world.claim(LANE_A, shard, 12);
        ClaimLeafV1 waiting = world.claim(LANE_A, shard, 13);
        Hash32 root = Hash32.of(ShardMirror.of(shard, List.of(first.claimId(), second.claimId())).root());
        VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard, root, List.of(),
                List.of(List.of(second.claimId())), List.of(first, second, waiting));
        assertThat(attribution.conservative()).isTrue();
        assertThat(attribution.pending()).containsExactlyInAnyOrder(first.claimId(), second.claimId(),
                waiting.claimId());
        // This node's own pending insert of Settle 1 completes the explanation: no fallback.
        VaultReconciliation.Attribution withOwn = VaultReconciliation.attributeShard(shard, root, List.of(),
                List.of(List.of(second.claimId()), List.of(first.claimId())), List.of(first, second, waiting));
        assertThat(withOwn.conservative()).isFalse();
        assertThat(withOwn.pending()).containsExactlyInAnyOrder(first.claimId(), second.claimId());
    }

    /**
     * Q20: nine or more lanes with live continuations on one shard. Ids already committed as paid are removed and
     * empty groups dropped before the search bound, so the one unconfirmed payout is still attributed exactly.
     */
    @Test
    void nineLanesOfAlreadyPaidContinuationsDoNotExhaustTheSearch() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 7;
        List<Hash32> paid = new ArrayList<>();
        List<List<Hash32>> groups = new ArrayList<>();
        for (int lane = 0; lane < 10; lane++) {
            AssetId asset = AssetId.of(PayoutWorld.filled(28, 0x30 + lane), "L".getBytes());
            ClaimLeafV1 claim = world.claim(asset, shard, 20 + lane);
            paid.add(claim.claimId());
            groups.add(List.of(claim.claimId()));
            groups.add(List.of(claim.claimId())); // a duplicate continuation
        }
        ClaimLeafV1 open = world.claim(LANE_A, shard, 40);
        List<Hash32> all = new ArrayList<>(paid);
        all.add(open.claimId());
        groups.add(List.of(open.claimId()));
        Hash32 root = Hash32.of(ShardMirror.of(shard, all).root());
        VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard, root, paid, groups,
                List.of(open));
        assertThat(attribution.conservative()).isFalse();
        assertThat(attribution.pending()).containsExactly(open.claimId());
    }

    /** ADR-065 D16 r12: an exit-mode address report is the raw custody per unit, unclassified, with no verdict. */
    @Test
    void anExitModeAddressReportIsRawCustodyAndNeverADiscrepancy() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        List<ResolvedOutput> outputs = new ArrayList<>(world.custody);
        outputs.add(world.deposit(1_500_000, Map.of(LANE_A, n(7), OpenVaultWorld.STRAY, n(2))));
        VaultReconciliation.Report report = VaultReconciliation.exitModeAddress(OpenVaultWorld.OPEN_ID,
                world.pins.address(), new VaultReconciliation.L1Point(10, "ab".repeat(32)), outputs, 1_000,
                java.util.OptionalLong.of(900));
        assertThat(report.verdict()).isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(report.outputs()).isEqualTo(5);
        Map<String, BigInteger> totals = new TreeMap<>();
        report.units().forEach(unit -> totals.put(unit.unit(), unit.l1Total()));
        assertThat(totals).containsEntry("lovelace", n(2 * 60_000_000L + 2 * OpenVaultWorld.FLOOR + 1_500_000))
                .containsEntry(LANE_A.toString(), n(1_000_007)).containsEntry(LANE_B.toString(), n(1_000_000))
                .containsEntry(OpenVaultWorld.STRAY.toString(), n(2));
        assertThat(report.units()).extracting(VaultReconciliation.Unit::verdict)
                .containsOnly(VaultReconciliation.Verdict.EXIT_MODE);
    }

    /**
     * Q28: this node's pending inserts are one group per transaction. S1 and S2 landed (S2 spent S1's continuation, so
     * S1's ids are on no live continuation) and S3 is still pending: per-transaction groups explain the root with S1 and
     * S2 exactly, and S3 is not counted as in flight.
     */
    @Test
    void ownPendingInsertsAreOneGroupPerTransaction() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 9;
        ClaimLeafV1 s1 = world.claim(LANE_A, shard, 51);
        ClaimLeafV1 s2 = world.claim(LANE_A, shard, 52);
        ClaimLeafV1 s3 = world.claim(LANE_A, shard, 53);
        Hash32 root = Hash32.of(ShardMirror.of(shard, List.of(s1.claimId(), s2.claimId())).root());
        List<List<Hash32>> groups = List.of(List.of(s2.claimId()), // S2's live continuation
                List.of(s1.claimId()), List.of(s2.claimId()), List.of(s3.claimId())); // this node's three pending txs
        VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard, root, List.of(),
                groups, List.of(s1, s2, s3));
        assertThat(attribution.conservative()).isFalse();
        assertThat(attribution.pending()).containsExactlyInAnyOrder(s1.claimId(), s2.claimId());
        // One merged group of every pending insert could never explain the root: the shard would fall back.
        assertThat(VaultReconciliation.attributeShard(shard, root, List.of(), List.of(List.of(s2.claimId()),
                List.of(s1.claimId(), s2.claimId(), s3.claimId())), List.of(s1, s2, s3)).conservative()).isTrue();
    }

    /**
     * Q29: only accepted custody of a listed lane is payout evidence. Eight look-alikes (unlisted lane ids, a value
     * that is not lane-clean, another address) plus one genuine continuation give exactly the genuine group.
     */
    @Test
    void lookAlikeContinuationsAreNeverAttributionGroups() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 10;
        ClaimLeafV1 genuine = world.claim(LANE_A, shard, 61);
        List<ResolvedOutput> outputs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Hash32 unlisted = org.yanoproject.x.assets.contracts.GatewayIds.laneId(PayoutWorld.DOMAIN,
                    AssetId.of(PayoutWorld.filled(28, 0x40 + i), "X".getBytes()));
            outputs.add(new ResolvedOutput(PayoutWorld.outpoint(0x74, i), world.pins.address(), n(2_000_000),
                    new TreeMap<>(), Optional.of(new org.yanoproject.x.assets.contracts.LaneContinuationV1(unlisted,
                    List.of(world.claim(LANE_A, shard, 70 + i).claimId())).encode()), Optional.empty()));
        }
        byte[] laneADatum = new org.yanoproject.x.assets.contracts.LaneContinuationV1(OpenVaultWorld.LANE_A_ID,
                List.of(genuine.claimId())).encode();
        outputs.add(new ResolvedOutput(PayoutWorld.outpoint(0x74, 6), world.pins.address(), n(2_000_000),
                new TreeMap<>(Map.of(LANE_A, n(5), OpenVaultWorld.STRAY, n(1))), Optional.of(laneADatum),
                Optional.empty())); // not lane-clean
        outputs.add(new ResolvedOutput(PayoutWorld.outpoint(0x74, 7), PayoutWorld.FEE_ADDRESS, n(2_000_000),
                new TreeMap<>(), Optional.of(laneADatum), Optional.empty())); // another address
        outputs.add(new ResolvedOutput(PayoutWorld.outpoint(0x74, 8), world.pins.address(), n(2_000_000),
                new TreeMap<>(Map.of(LANE_A, n(5))), Optional.of(laneADatum), Optional.empty())); // genuine
        List<List<Hash32>> groups = VaultReconciliation.continuationGroups(outputs, List.of(world.laneA,
                world.laneB));
        assertThat(groups).containsExactly(List.of(genuine.claimId()));
        Hash32 root = Hash32.of(ShardMirror.of(shard, List.of(genuine.claimId())).root());
        VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard, root, List.of(),
                groups, List.of(genuine));
        assertThat(attribution.conservative()).isFalse();
        assertThat(attribution.pending()).containsExactly(genuine.claimId());
    }
}
