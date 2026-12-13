package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A_ID;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;

/**
 * ADR-059 D8g §7: a shard's paid-id set rebuilt from L1 alone. Real transactions (two claim exits, then
 * {@code EnterExitMode} and a {@code BalanceExit}) spend one open-vault shard; the history double records each spend
 * as an indexer shows it, and the rebuild replays it to the live root, escape nullifier included. Any history that
 * leaves out, adds or reorders an insert is refused.
 */
class ShardHistoryTest {
    private static final int SHARD = 9;

    /** A recorded L1 history: each shard output's creating transaction. */
    private static final class History implements ShardHistory.L1 {
        final Map<ResolvedOutput.Outpoint, ShardHistory.Creation> creations = new HashMap<>();

        @Override
        public Optional<ShardHistory.Creation> creation(ResolvedOutput shardOutput) {
            return Optional.ofNullable(creations.get(shardOutput.outpoint()));
        }

        History with(ResolvedOutput.Outpoint at, ShardHistory.Creation creation) {
            History copy = new History();
            copy.creations.putAll(creations);
            copy.creations.put(at, creation);
            return copy;
        }
    }

    private record Run(OpenVaultWorld world, History history, List<Hash32> inserted,
                       List<ResolvedOutput> shardOutputs) {
    }

    /** Two claim exits on {@link #SHARD} in NORMAL, then exit mode and a balance exit whose escape routes there. */
    private static Run run(OpenVaultBackend backend) throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(backend);
        History history = new History();
        List<ResolvedOutput> shardOutputs = new ArrayList<>();
        shardOutputs.add(world.shards[SHARD]);
        history.creations.put(world.shards[SHARD].outpoint(), new ShardHistory.Creation(Optional.empty(), List.of()));
        byte[] holder = holderOn(world, SHARD);
        world.state.put(OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(OpenVaultWorld.EXIT_PREFIX,
                LANE_A_ID.bytes()), holder), new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID,
                BigInteger.valueOf(250), BigInteger.valueOf(1_500_000)).encode());
        List<ClaimLeafV1> claims = List.of(world.claim(LANE_A, SHARD, 1), world.claim(LANE_A, SHARD, 2));
        world.anchor(claims, 1_001);
        StateProof.Source proofs = key -> Optional.of(world.state.proof(key));
        List<Hash32> inserted = new ArrayList<>();
        for (ClaimLeafV1 claim : claims) {
            ResolvedOutput before = world.shards[SHARD];
            PayoutTxBuilder.Built exit = UserExits.exitClaim(world.payoutContext(world.laneA, SHARD), claim,
                    ClaimStatus.RESERVED, world.anchorHeight, proofs, world.mirrors[SHARD], NOW_MS, world.evaluator());
            world.evaluate(exit.transaction(), exit.cbor(), exit.resolvedInputs());
            world.confirm(exit);
            record(history, world, exit.cbor(), exit.transaction(), before);
            shardOutputs.add(world.shards[SHARD]);
            inserted.add(claim.claimId());
        }
        world.reanchor(1_002, NOW_MS - OpenVaultWorld.HEARTBEAT);
        EnterExitMode.Built enter = EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator());
        world.include(enter);

        ResolvedOutput before = world.shards[SHARD];
        OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PayoutWorld.PARAMS), LANE_A, holder,
                OpenVaultWorld.HOLDER_KEY, PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY),
                world.custody, world.shards[SHARD], world.mirrors[SHARD], proofs, 8, world.evaluator());
        world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        confirm(world, balance);
        record(history, world, balance.cbor(), balance.transaction(), before);
        shardOutputs.add(world.shards[SHARD]);
        inserted.add(GatewayIds.escapeNullifier(LANE_A_ID, holder));
        return new Run(world, history, inserted, shardOutputs);
    }

    @Test
    void aShardSetRebuiltFromL1HistoryFoldsToTheLiveRootEscapeNullifiersIncludedOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            Run run = run(backend);
            OpenVaultWorld world = run.world();

            ShardMirror rebuilt = ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                    world.pins.shardAddress(), world.shards[SHARD], run.history(), 100);

            assertThat(rebuilt.ids()).containsExactlyInAnyOrderElementsOf(run.inserted());
            assertThat(rebuilt.root()).isEqualTo(world.mirrors[SHARD].root());
            assertThat(rebuilt.contains(run.inserted().getLast())).isTrue();
        }
    }

    @Test
    void theRedeemerAndTheContinuationShowTheSameIds() throws Exception {
        Run run = run(OpenVaultBackend.AIKEN);
        for (ShardHistory.Creation creation : run.history().creations.values()) {
            if (creation.previous().isEmpty()) continue;
            assertThat(creation.inserted()).hasSize(1);
        }
        // fromContinuations ignores outputs elsewhere and ids of other shards.
        Hash32 other = run.world().claim(LANE_A, SHARD + 1, 5).claimId();
        ResolvedOutput foreign = new ResolvedOutput(PayoutWorld.outpoint(0x7e, 0), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(2_000_000), new TreeMap<>(), Optional.of(new org.yanoproject.x.assets.contracts
                .LaneContinuationV1(LANE_A_ID, List.of(run.inserted().getFirst())).encode()), Optional.empty());
        ResolvedOutput otherShard = new ResolvedOutput(PayoutWorld.outpoint(0x7e, 1), run.world().pins.address(),
                BigInteger.valueOf(2_000_000), new TreeMap<>(), Optional.of(new org.yanoproject.x.assets.contracts
                .LaneContinuationV1(LANE_A_ID, List.of(other)).encode()), Optional.empty());
        assertThat(ShardHistory.fromContinuations(List.of(foreign, otherShard), run.world().pins.address(), SHARD))
                .isEmpty();
    }

    @Test
    void aTamperedOrIncompleteHistoryIsRefused() throws Exception {
        Run run = run(OpenVaultBackend.JULC);
        OpenVaultWorld world = run.world();
        List<ResolvedOutput> outputs = run.shardOutputs();
        ResolvedOutput live = world.shards[SHARD];
        ResolvedOutput.Outpoint last = live.outpoint();
        ShardHistory.Creation balanceStep = run.history().creations.get(last);

        // Another id in place of the escape nullifier.
        Hash32 forged = world.claim(LANE_A, SHARD, 77).claimId();
        assertThatThrownBy(() -> rebuild(world, run.history().with(last, new ShardHistory.Creation(
                balanceStep.previous(), List.of(forged))))).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("does not fold");
        // The escape nullifier left out of its spend, or an extra id added.
        assertThatThrownBy(() -> rebuild(world, run.history().with(last, new ShardHistory.Creation(
                balanceStep.previous(), List.of())))).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("inconsistent");
        assertThatThrownBy(() -> rebuild(world, run.history().with(last, new ShardHistory.Creation(
                balanceStep.previous(), List.of(run.inserted().getLast(), forged)))))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("does not fold");
        // A spend skipped: the balance exit's previous output is the bootstrap.
        assertThatThrownBy(() -> rebuild(world, run.history().with(last, new ShardHistory.Creation(
                Optional.of(outputs.getFirst()), balanceStep.inserted())))).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("does not fold");
        // A history that cannot show a step, or names a non-thread output.
        History gap = run.history().with(last, balanceStep);
        gap.creations.remove(outputs.get(1).outpoint());
        assertThatThrownBy(() -> rebuild(world, gap)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("not available");
        assertThatThrownBy(() -> rebuild(world, run.history().with(last, new ShardHistory.Creation(
                Optional.of(world.fee), balanceStep.inserted())))).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("is not shard 9's thread output");
        // A bound on the walk counts spends, not the bootstrap: three spends fit in three steps, not in two.
        assertThat(ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(), live,
                run.history(), 3).ids()).hasSize(3);
        assertThatThrownBy(() -> ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(), live, run.history(), 2)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("longer than 2");
    }

    /** EX2: a verified checkpoint on the thread replays only the spends after it; a wrong one costs the full walk. */
    @Test
    void aVerifiedCheckpointReplaysOnlyFromThereAndAWrongOneIsIgnored() throws Exception {
        Run run = run(OpenVaultBackend.AIKEN);
        OpenVaultWorld world = run.world();
        ResolvedOutput afterClaims = run.shardOutputs().get(2);
        int[] reads = new int[1];
        ShardHistory.L1 counting = out -> {
            reads[0]++;
            return run.history().creation(out);
        };
        ShardHistory.Checkpoint good = new ShardHistory.Checkpoint(afterClaims.outpoint(),
                java.util.Set.copyOf(run.inserted().subList(0, 2)));

        ShardMirror fromCheckpoint = ShardHistory.rebuild(SHARD,
                world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(), world.shards[SHARD], counting, 1, Optional.of(good));
        assertThat(reads[0]).isEqualTo(1);
        assertThat(fromCheckpoint.ids()).containsExactlyInAnyOrderElementsOf(run.inserted());

        reads[0] = 0;
        ShardHistory.Checkpoint current = new ShardHistory.Checkpoint(world.shards[SHARD].outpoint(),
                fromCheckpoint.ids());
        assertThat(ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(),
                world.shards[SHARD], counting, 1, Optional.of(current)).root()).isEqualTo(fromCheckpoint.root());
        assertThat(reads[0]).isZero();

        // A checkpoint whose ids do not fold to its output's root is ignored: the walk goes to the bootstrap.
        reads[0] = 0;
        ShardHistory.Checkpoint wrong = new ShardHistory.Checkpoint(afterClaims.outpoint(),
                java.util.Set.of(run.inserted().getFirst()));
        assertThat(ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(),
                world.shards[SHARD], counting, 100, Optional.of(wrong)).ids())
                .containsExactlyInAnyOrderElementsOf(run.inserted());
        assertThat(reads[0]).isEqualTo(4);
    }

    /** EX1: a SweepExit leaves no vault output; its one id is output 0's SweepPaidV1. */
    @Test
    void aSweepsIdIsReadFromItsSweepPaidDatum() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        Hash32 swept = world.claim(LANE_A, SHARD, 31).claimId();
        ResolvedOutput payout = new ResolvedOutput(PayoutWorld.outpoint(0x7f, 0), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(2_000_000), new TreeMap<>(), Optional.of(
                new org.yanoproject.x.assets.contracts.SweepPaidV1(swept).encode()), Optional.empty());
        ResolvedOutput change = new ResolvedOutput(PayoutWorld.outpoint(0x7f, 1), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(5_000_000), new TreeMap<>(), Optional.empty(), Optional.empty());

        assertThat(ShardHistory.fromContinuations(List.of(payout, change), world.pins.address(), SHARD))
                .containsExactly(swept);
        assertThat(ShardHistory.fromContinuations(List.of(payout, change), world.pins.address(), SHARD + 1))
                .isEmpty();
        // Only output 0, and only when the transaction left nothing at the vault address.
        ResolvedOutput moved = new ResolvedOutput(PayoutWorld.outpoint(0x7f, 1), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(2_000_000), new TreeMap<>(), payout.inlineDatum(), Optional.empty());
        assertThat(ShardHistory.fromContinuations(List.of(change, moved), world.pins.address(), SHARD)).isEmpty();
        ResolvedOutput vault = new ResolvedOutput(PayoutWorld.outpoint(0x7f, 2), world.pins.address(),
                BigInteger.valueOf(2_000_000), new TreeMap<>(), Optional.empty(), Optional.empty());
        assertThat(ShardHistory.fromContinuations(List.of(payout, vault), world.pins.address(), SHARD)).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private static ShardMirror rebuild(OpenVaultWorld world, ShardHistory.L1 history) {
        return ShardHistory.rebuild(SHARD, world.pins.lane(OpenVaultWorld.LANE_A).shardToken(SHARD),
                world.pins.shardAddress(),
                world.shards[SHARD], history, 100);
    }

    /**
     * Records the creation of the new shard output as an indexer shows it: the shard input it spent, and the ids from
     * the transaction's shard redeemer, which must agree with its vault continuation.
     */
    private static void record(History history, OpenVaultWorld world, byte[] cbor, Transaction tx,
                               ResolvedOutput before) {
        List<Hash32> fromRedeemer = ShardHistory.fromRedeemer(cbor, before.outpoint()).orElseThrow();
        assertThat(ShardHistory.fromContinuations(outputs(tx, world), world.pins.address(), SHARD))
                .isEqualTo(fromRedeemer);
        history.creations.put(world.shards[SHARD].outpoint(), new ShardHistory.Creation(Optional.of(before),
                fromRedeemer));
    }

    private static List<ResolvedOutput> outputs(Transaction tx, OpenVaultWorld world) {
        List<ResolvedOutput> outputs = new ArrayList<>();
        Hash32 txId = Hash32.ofHex(com.bloxbean.cardano.client.transaction.util.TransactionUtil.getTxHash(tx));
        List<TransactionOutput> body = tx.getBody().getOutputs();
        for (int i = 0; i < body.size(); i++) {
            TransactionOutput out = body.get(i);
            outputs.add(new ResolvedOutput(new ResolvedOutput.Outpoint(txId, i), SettleBodyCheck.addressBytes(out),
                    out.getValue().getCoin(), new TreeMap<>(SettleBodyCheck.assets(out)),
                    out.getInlineDatum() == null ? Optional.empty() : Optional.of(OpenVaultWorld.datum(out)),
                    Optional.empty()));
        }
        return outputs;
    }

    /** Applies an included {@code BalanceExit}: [payout, continuation, shard, change]. */
    private static void confirm(OpenVaultWorld world, OpenVaultTxBuilder.Built built) {
        world.mirrors[built.shardIndex()].apply(built.shardPlan().orElseThrow());
        world.setShard(built.shardIndex(), new ResolvedOutput.Outpoint(built.txId(), 2),
                world.mirrors[built.shardIndex()].root());
        for (ResolvedOutput spent : built.resolvedInputs()) {
            world.custody.removeIf(out -> out.outpoint().equals(spent.outpoint()));
        }
        TransactionOutput continuation = built.transaction().getBody().getOutputs().get(1);
        world.custody.add(world.add(new ResolvedOutput(new ResolvedOutput.Outpoint(built.txId(), 1),
                SettleBodyCheck.addressBytes(continuation), continuation.getValue().getCoin(),
                new TreeMap<>(SettleBodyCheck.assets(continuation)), Optional.of(OpenVaultWorld.datum(continuation)),
                Optional.empty())));
    }

    /** A holder id whose escape nullifier in lane A routes to {@code shard}. */
    private static byte[] holderOn(OpenVaultWorld world, int shard) {
        for (int i = 0; ; i++) {
            byte[] holder = ("holder-" + i).getBytes(StandardCharsets.US_ASCII);
            if (UserExits.balanceExitShard(world.pins, LANE_A, holder) == shard) return holder;
        }
    }
}
