package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.model.EvaluationResult;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The exit relayer (ADR-059 D9): eligible claims are planned per shard and the built proof {@code Exit} passes the
 * compiled vault and shard validators, on a token and the ADA vault; ineligible claims (not matured, not anchored,
 * braked by a paused domain, or already nullified on L1) are not relayed, and an aged user claim is relayed despite
 * the brake (V3 maximum claim age).
 */
class ExitRelayerTest {
    static final DomainStatusV1 ACTIVE = new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 50, 0, PayoutWorld.EXIT_DELAY);

    static ClaimLeafV1 reservedAt(ClaimLeafV1 leaf, long atMs) {
        return new ClaimLeafV1(leaf.claimId(), leaf.vaultId(), leaf.kind(), leaf.value(), leaf.vaultLovelace(),
                leaf.recipient(), leaf.reservedHeight(), atMs);
    }

    static List<ExitRelayer.Candidate> reserved(List<ClaimLeafV1> leaves) {
        return leaves.stream().map(leaf -> new ExitRelayer.Candidate(leaf, ClaimStatus.RESERVED)).toList();
    }

    void exitPasses(AssetId asset, int k) throws Exception {
        PayoutWorld world = new PayoutWorld(asset);
        int shard = 2;
        List<ClaimLeafV1> claims = world.claims(shard, k);
        world.anchor(claims, 50_000);
        List<ExitRelayer.Batch> batches = ExitRelayer.plan(reserved(claims), world.pins, world.exitMode,
                world.anchorHeight, ACTIVE,
                PayoutWorld.NOW_MS, index -> world.mirrors[index]);
        assertThat(batches).singleElement().satisfies(batch -> assertThat(batch.claims()).hasSize(k));
        PayoutTxBuilder.Built built = ExitRelayer.build(world.context(shard), batches.getFirst(),
                key -> Optional.of(world.state.proof(key)), world.mirrors[shard], world.evaluator());
        List<EvaluationResult> results = world.evaluate(built);
        long mem = results.stream().mapToLong(r -> r.getExUnits().getMem().longValueExact()).sum();
        System.out.printf("EXIT| %s k=%d mem=%d bytes=%d fee=%s%n", asset.isAda() ? "ada" : "token", k, mem,
                built.cbor().length, built.fee());
        assertThat(mem).isLessThan(16_500_000L);
        assertThat(built.transaction().getBody().getRequiredSigners()).isEmpty();
        assertThat(built.transaction().getBody().getValidityStartInterval()).isEqualTo(PayoutWorld.NOW_SLOT);
    }

    @Test
    void theBuiltTokenExitPassesTheCompiledValidators() throws Exception {
        exitPasses(PayoutWorld.TOKEN, 1);
        exitPasses(PayoutWorld.TOKEN, 8);
    }

    @Test
    void theBuiltAdaExitPassesTheCompiledValidators() throws Exception {
        exitPasses(AssetId.ADA, 1);
        exitPasses(AssetId.ADA, 8);
    }

    /**
     * ADR-066 D4: a forced {@code ALL} below the payout minimum is reserved but never queued for a co-signed Settle;
     * it is paid by this permissionless Exit, whose builder adds the missing lovelace from the funding inputs (059-V5).
     * A sub-minimum ADA claim, a credit-only claim and a token claim without vault lovelace all pass the compiled
     * validators unchanged.
     */
    @Test
    void subMinimumClaimsExitWithALovelaceSupplement() throws Exception {
        PayoutWorld ada = new PayoutWorld(AssetId.ADA);
        ClaimLeafV1 small = ada.claim(6, 1);
        small = new ClaimLeafV1(small.claimId(), small.vaultId(), small.kind(),
                org.yanoproject.x.assets.contracts.AssetValue.single(AssetId.ADA, java.math.BigInteger.valueOf(
                        300_000)), java.math.BigInteger.ZERO, small.recipient(), small.reservedHeight(),
                small.reservedAtMs());
        exitsWithSupplement(ada, small);

        PayoutWorld token = new PayoutWorld(PayoutWorld.TOKEN);
        ClaimLeafV1 base = token.claim(6, 2);
        ClaimLeafV1 creditOnly = new ClaimLeafV1(base.claimId(), base.vaultId(), base.kind(),
                org.yanoproject.x.assets.contracts.AssetValue.EMPTY, java.math.BigInteger.valueOf(200_000),
                base.recipient(), base.reservedHeight(), base.reservedAtMs());
        exitsWithSupplement(token, creditOnly);

        PayoutWorld bare = new PayoutWorld(PayoutWorld.TOKEN);
        ClaimLeafV1 tokens = bare.claim(6, 3);
        ClaimLeafV1 noLovelace = new ClaimLeafV1(tokens.claimId(), tokens.vaultId(), tokens.kind(), tokens.value(),
                java.math.BigInteger.ZERO, tokens.recipient(), tokens.reservedHeight(), tokens.reservedAtMs());
        exitsWithSupplement(bare, noLovelace);
    }

    private void exitsWithSupplement(PayoutWorld world, ClaimLeafV1 leaf) throws Exception {
        world.anchor(List.of(leaf), 50_000);
        assertThat(PayoutTxBuilder.payoutSupplement(world.pins, leaf, PayoutWorld.PARAMS)).isPositive();
        List<ExitRelayer.Batch> batches = ExitRelayer.plan(reserved(List.of(leaf)), world.pins, world.exitMode,
                world.anchorHeight, ACTIVE, PayoutWorld.NOW_MS, index -> world.mirrors[index]);
        assertThat(batches).singleElement().satisfies(batch -> assertThat(batch.claims()).containsExactly(leaf));
        PayoutTxBuilder.Built built = ExitRelayer.build(world.context(6), batches.getFirst(),
                key -> Optional.of(world.state.proof(key)), world.mirrors[6], world.evaluator());
        world.evaluate(built);
        var payout = built.transaction().getBody().getOutputs().getFirst();
        assertThat(payout.getValue().getCoin()).isGreaterThan(leaf.vaultLovelace()
                .add(leaf.value().quantityOf(AssetId.ADA)));
    }

    @Test
    void ineligibleClaimsAreNotRelayed() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ClaimLeafV1 immature = reservedAt(world.claim(4, 1), PayoutWorld.NOW_MS - PayoutWorld.HOUR);
        ClaimLeafV1 unanchored = world.claim(4, 9); // reserved at height 109, above the anchor
        ClaimLeafV1 paidElsewhere = world.claim(4, 3);
        ClaimLeafV1 eligible = world.claim(4, 4);
        world.anchor(List.of(immature, paidElsewhere, eligible), unanchored.reservedHeight() - 1);
        world.mirrors[4].insert(paidElsewhere.claimId());
        List<ExitRelayer.Candidate> candidates = new ArrayList<>(reserved(List.of(immature, unanchored, paidElsewhere,
                eligible)));
        candidates.add(new ExitRelayer.Candidate(world.claim(4, 5), ClaimStatus.PAID));
        List<ExitRelayer.Batch> batches = ExitRelayer.plan(candidates, world.pins, world.exitMode,
                world.anchorHeight, ACTIVE,
                PayoutWorld.NOW_MS, index -> world.mirrors[index]);
        assertThat(batches).singleElement().satisfies(batch -> assertThat(batch.claims()).containsExactly(eligible));

        // A paused domain brakes every claim, except a user claim past its maximum age (V3).
        DomainStatusV1 paused = new DomainStatusV1(DomainStatusV1.Status.PAUSED, 50, 0, PayoutWorld.EXIT_DELAY);
        ClaimLeafV1 aged = reservedAt(world.claim(4, 6),
                PayoutWorld.NOW_MS - PayoutWorld.EXIT_DELAY - PayoutWorld.MAX_PAUSE);
        assertThat(ExitRelayer.plan(reserved(List.of(eligible, aged)), world.pins, world.exitMode,
                world.anchorHeight, paused,
                PayoutWorld.NOW_MS, index -> world.mirrors[index]))
                .singleElement().satisfies(batch -> assertThat(batch.claims()).containsExactly(aged));

        // Forcing an immature claim past the relayer gets it rejected by the vault script on phase 2 (V3).
        PayoutWorld fresh = new PayoutWorld(PayoutWorld.TOKEN);
        ClaimLeafV1 young = reservedAt(fresh.claim(4, 7), PayoutWorld.NOW_MS - PayoutWorld.HOUR);
        fresh.anchor(List.of(young), 60_000);
        assertThatThrownBy(() -> ExitRelayer.build(fresh.context(4), new ExitRelayer.Batch(4, List.of(young)),
                key -> Optional.of(fresh.state.proof(key)), fresh.mirrors[4], fresh.evaluator()))
                .isInstanceOf(PayoutTxBuilder.BuildException.class).hasMessageContaining("evaluation failed");
    }

    /** The normal-mode planner and builder refuse once the exit-mode thread is not {@code NORMAL}. */
    @Test
    void theNormalModeRelayerRefusesOnceTheThreadIsNotNormal() {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        List<ClaimLeafV1> claims = world.claims(3, 1);
        world.anchor(claims, 50_000);
        world.enterExitMode();
        assertThatThrownBy(() -> ExitRelayer.plan(reserved(claims), world.pins, world.exitMode, world.anchorHeight,
                ACTIVE, PayoutWorld.NOW_MS, index -> world.mirrors[index])).hasMessage(ExitRelayer.EXIT_MODE_REFUSAL);
        assertThatThrownBy(() -> ExitRelayer.build(world.context(3), new ExitRelayer.Batch(3, claims),
                key -> Optional.of(world.state.proof(key)), world.mirrors[3], world.evaluator()))
                .hasMessage(ExitRelayer.EXIT_MODE_REFUSAL);
    }

    /** An {@code EXIT}-mode context: the exit-mode thread is the only state reference, no live anchor. */
    static PayoutTxBuilder.Context frozenContext(PayoutWorld world, int shard) {
        PayoutTxBuilder.Context base = world.context(shard);
        return new PayoutTxBuilder.Context(base.pins(), base.vaultUtxos(), base.shardInput(), world.exitMode,
                world.exitMode, base.scriptRefs(), base.funding(), base.validFromSlot(), base.ttlSlot(),
                base.protocolParams(), base.maxVaultInputs());
    }

    /**
     * ADR-059 D8g §4, M4a: once the thread is {@code EXIT}, the relayer pays the user withdrawals {@code RESERVED} in
     * the frozen root with no exit delay and no status check (a claim reserved an hour ago, a {@code PAUSED} frozen
     * status), proved under the frozen root with no live anchor, on a token vault and the ADA vault, in a batch the
     * compiled validators accept; it names no required signer. A claim reserved above the frozen height, a governed
     * claim, a claim already nullified on L1 and a {@code PAID} claim are not planned.
     */
    @Test
    void inExitModeReservedUserClaimsArePaidFromTheFrozenRootWithNoDelayNoStatusAndNoAnchor() throws Exception {
        for (AssetId asset : List.of(PayoutWorld.TOKEN, AssetId.ADA)) {
            PayoutWorld world = new PayoutWorld(asset);
            int shard = 5;
            List<ClaimLeafV1> claims = new ArrayList<>();
            for (ClaimLeafV1 leaf : world.claims(shard, 3)) claims.add(reservedAt(leaf, PayoutWorld.NOW_MS - 1_000));
            ClaimLeafV1 nullified = world.claim(shard, 77);
            ClaimLeafV1 base = world.claim(shard, 78);
            ClaimLeafV1 governed = new ClaimLeafV1(base.claimId(), base.vaultId(),
                    org.yanoproject.x.assets.contracts.ClaimKind.SWEEP_OPERATIONAL, base.value(), base.vaultLovelace(),
                    base.recipient(), base.reservedHeight(), base.reservedAtMs());
            ClaimLeafV1 paid = world.claim(shard, 79);
            List<ClaimLeafV1> frozen = new ArrayList<>(claims);
            frozen.addAll(List.of(nullified, governed, paid));
            world.state.put(world.statusKey, new DomainStatusV1(DomainStatusV1.Status.PAUSED, 50, 0,
                    PayoutWorld.EXIT_DELAY).encode());
            world.anchor(frozen, 50_000);
            world.enterExitMode();
            // The nullified claim's id is on L1 in the planner's view of the shard.
            ShardMirror seen = ShardMirror.of(shard, List.of(nullified.claimId()));
            ClaimLeafV1 afterFreeze = world.claim(shard, 9_000_000); // reserved at height 9,000,100, above 50,000
            List<ExitRelayer.Candidate> candidates = new ArrayList<>(reserved(frozen));
            candidates.set(frozen.indexOf(paid), new ExitRelayer.Candidate(paid, ClaimStatus.PAID));
            candidates.add(new ExitRelayer.Candidate(afterFreeze, ClaimStatus.RESERVED));

            List<ExitRelayer.Batch> batches = ExitRelayer.planFrozen(candidates, world.pins, world.exitMode,
                    index -> index == shard ? seen : world.mirrors[index]);

            assertThat(batches).singleElement().satisfies(batch -> assertThat(batch.claims())
                    .containsExactlyInAnyOrderElementsOf(claims));
            PayoutTxBuilder.Built built = ExitRelayer.buildFrozen(frozenContext(world, shard), batches.getFirst(),
                    key -> Optional.of(world.state.proof(key)), world.mirrors[shard], world.evaluator());
            world.evaluate(built);
            assertThat(built.transaction().getBody().getRequiredSigners()).isNullOrEmpty();
            assertThat(built.transaction().getBody().getReferenceInputs()).extracting(input -> input.getTransactionId()
                    + "#" + input.getIndex()).doesNotContain(world.anchor.outpoint().toString());
            assertThat(built.claimIds()).containsExactlyInAnyOrderElementsOf(claims.stream()
                    .map(ClaimLeafV1::claimId).toList());
        }
    }

    /** The frozen-root builder refuses a governed claim (I22), a live anchor reference and a {@code NORMAL} thread. */
    @Test
    void theFrozenRootBuilderRefusesGovernedClaimsALiveAnchorAndANormalThread() {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ClaimLeafV1 base = world.claim(2, 1);
        ClaimLeafV1 governed = new ClaimLeafV1(base.claimId(), base.vaultId(),
                org.yanoproject.x.assets.contracts.ClaimKind.SWEEP_OPERATIONAL, base.value(), base.vaultLovelace(),
                base.recipient(), base.reservedHeight(), base.reservedAtMs());
        ClaimLeafV1 user = world.claim(2, 2);
        world.anchor(List.of(governed, user), 5_000);
        assertThatThrownBy(() -> ExitRelayer.planFrozen(reserved(List.of(user)), world.pins, world.exitMode,
                index -> world.mirrors[index])).isInstanceOf(UserExits.Refused.class);
        world.enterExitMode();
        assertThatThrownBy(() -> ExitRelayer.buildFrozen(frozenContext(world, 2), new ExitRelayer.Batch(2,
                List.of(governed)), key -> Optional.of(world.state.proof(key)), world.mirrors[2], world.evaluator()))
                .hasMessageContaining("I22");
        PayoutTxBuilder.Context base2 = world.context(2);
        PayoutTxBuilder.Context withAnchor = new PayoutTxBuilder.Context(base2.pins(), base2.vaultUtxos(),
                base2.shardInput(), world.anchor, world.exitMode, base2.scriptRefs(), base2.funding(),
                base2.validFromSlot(), base2.ttlSlot(), base2.protocolParams(), base2.maxVaultInputs());
        assertThatThrownBy(() -> ExitRelayer.buildFrozen(withAnchor, new ExitRelayer.Batch(2, List.of(user)),
                key -> Optional.of(world.state.proof(key)), world.mirrors[2], world.evaluator()))
                .hasMessageContaining("references no live anchor");
    }

    @Test
    void batchesAreCappedAtMaxExitBatchAndAProofOfAnotherLeafIsRefused() {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        List<ClaimLeafV1> claims = world.claims(1, 11);
        world.anchor(claims, 50_000);
        List<ExitRelayer.Batch> batches = ExitRelayer.plan(reserved(claims), world.pins, world.exitMode,
                world.anchorHeight, ACTIVE,
                PayoutWorld.NOW_MS, index -> world.mirrors[index]);
        assertThat(batches).extracting(batch -> batch.claims().size()).containsExactly(8, 3);
        ClaimLeafV1 first = claims.getFirst();
        StateProof other = world.state.proof(PayoutWorld.cat(PayoutWorld.CLAIM_PREFIX, claims.get(1).claimId().bytes()));
        assertThatThrownBy(() -> ExitRelayer.build(world.context(1), new ExitRelayer.Batch(1, List.of(first)),
                key -> Optional.of(other), world.mirrors[1], world.evaluator()))
                .hasMessageContaining("not of its committed leaf");
    }
}
