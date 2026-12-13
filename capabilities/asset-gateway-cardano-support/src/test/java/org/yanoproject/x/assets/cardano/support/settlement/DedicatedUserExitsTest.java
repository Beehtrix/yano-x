package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.FEE_ADDRESS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_SLOT;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.PARAMS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.cat;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.filled;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.outpoint;

/**
 * ADR-059 D8f, D8g, D9: the user's trustless way out of a dedicated native vault (a token vault and the ADA vault).
 * Every {@link DedicatedUserExits} transaction is built from L1 outputs and state proofs alone, signed by no operator,
 * and evaluated against the real {@code AssetVaultValidator} and the nullifier shard of every shard backend (julc and
 * Aiken); each unmet precondition is refused first. After a freeze a holder whose balance is backed only by fragmented
 * and unaccepted custody leaves in full: accept-proved, consolidate, then balance-exit.
 */
class DedicatedUserExitsTest {
    private static final byte[] HOLDER = "alice".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HOLDER_KEY = filled(28, 0xd1);
    private static final byte[] EXIT_PREFIX = "ap/x/".getBytes(StandardCharsets.US_ASCII);
    private static final List<AssetId> ASSETS = List.of(PayoutWorld.TOKEN, AssetId.ADA);

    @Test
    void inNormalModeAMaturedClaimExitsAndACreditedDepositIsAcceptedByProof() throws Exception {
        for (ShardBackend backend : ShardBackend.values()) {
            for (AssetId asset : ASSETS) {
                PayoutWorld world = new PayoutWorld(asset, backend);
                ClaimLeafV1 leaf = world.claim(5, 1);
                ResolvedOutput deposit = world.deposit(3);
                world.credit(List.of(deposit), 900, 950);
                world.anchor(List.of(leaf), 1_001);

                PayoutTxBuilder.Built exit = DedicatedUserExits.exitClaim(world.context(5), leaf, ClaimStatus.RESERVED,
                        1_001, proofs(world), world.mirrors[5], NOW_MS, world.evaluator());
                world.evaluate(exit);
                assertThat(exit.requiredSigners()).as("%s %s", backend, asset).isEmpty();

                AcceptTxBuilder.Built accept = DedicatedUserExits.acceptProved(world.acceptContext(), List.of(deposit),
                        proofs(world), world.evaluator());
                world.evaluate(accept);
                assertThat(accept.requiredSigners()).isEmpty();
            }
        }
    }

    @Test
    void afterAFreezeAHolderLeavesInFullFromFragmentedAndUnacceptedCustodyOnEveryBackend() throws Exception {
        for (ShardBackend backend : ShardBackend.values()) {
            for (AssetId asset : ASSETS) {
                holderLeavesInFull(new PayoutWorld(asset, backend));
            }
        }
    }

    /**
     * ADR-066 D8 item 3: a ledger running as the composite component {@code payments} stores every record at the
     * component's physical key, and its vault is the same validator applied with the component's key parameters (its
     * own script hash). A matured claim exits under the anchor, a credited deposit is accepted by proof, and after a
     * freeze a holder (a 28-byte account) leaves in full: balance exit, claim exit, uncredited and unrecorded deposits
     * returned, each evaluated against the scripts on every backend.
     */
    @Test
    void aCompositeComponentsLedgerHasEveryWayOutOnEveryBackend() throws Exception {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        byte[] account = filled(ProofKeyLayout.ACCOUNT_BYTES, 0xa1);
        for (ShardBackend backend : ShardBackend.values()) {
            for (AssetId asset : ASSETS) {
                PayoutWorld world = new PayoutWorld(asset, backend, layout);
                assertThat(world.vaultHash).isNotEqualTo(new PayoutWorld(asset, backend).vaultHash);
                ClaimLeafV1 leaf = world.claim(5, 1);
                ResolvedOutput deposit = world.deposit(3);
                world.credit(List.of(deposit), 900, 950);
                world.anchor(List.of(leaf), 1_001);
                // The state holds the component's physical keys, not the ledger's local ones.
                byte[] localClaim = cat("ap/claim/".getBytes(StandardCharsets.US_ASCII), leaf.claimId().bytes());
                assertThat(world.state.nativeProof(layout.physicalKey(localClaim), 1_001).value())
                        .isEqualTo(leaf.encode());
                assertThat(cat(layout.claimKeyPrefix(), leaf.claimId().bytes()))
                        .isEqualTo(layout.physicalKey(localClaim));
                world.evaluate(DedicatedUserExits.exitClaim(world.context(5), leaf, ClaimStatus.RESERVED, 1_001,
                        proofs(world), world.mirrors[5], NOW_MS, world.evaluator()));
                world.evaluate(DedicatedUserExits.acceptProved(world.acceptContext(), List.of(deposit),
                        proofs(world), world.evaluator()));
                holderLeavesInFull(new PayoutWorld(asset, backend, layout), account);
            }
        }
    }

    private static void holderLeavesInFull(PayoutWorld world) throws Exception {
        holderLeavesInFull(world, HOLDER);
    }

    private static void holderLeavesInFull(PayoutWorld world, byte[] holder) throws Exception {
        boolean ada = world.asset.isAda();
        // Accepted custody in three small fragments, a CREDITED deposit the operators never accepted, an UNCREDITED
        // deposit, a deposit never recorded, a reserved claim, and the holder's exit leaf.
        world.vaultUtxos.clear();
        List<ResolvedOutput> fragments = List.of(fragment(world, 0, ada), fragment(world, 1, ada),
                fragment(world, 2, ada));
        ResolvedOutput unaccepted = world.deposit(3);
        world.credit(List.of(unaccepted), 900, 950);
        ResolvedOutput held = world.deposit(4);
        DepositRecordV1 uncredited = world.record(held, 900, DepositAdmission.Reason.UNKNOWN_ACTION);
        world.state.put(AcceptTxBuilder.depositKey(world.pins, uncredited.depositId()), uncredited.encode());
        ResolvedOutput unrecorded = world.deposit(5);
        ClaimLeafV1 reserved = world.claim(6, 4);
        // Token vault: 700 of the asset and 1.5 ADA; ADA vault: 25 ADA (its leaf carries no vault lovelace).
        BigInteger amount = BigInteger.valueOf(ada ? 25_000_000L : 700);
        ExitLeafV1 leaf = new ExitLeafV1(HOLDER_KEY, world.vaultId, amount,
                BigInteger.valueOf(ada ? 0 : 1_500_000));
        world.state.put(cat(cat(world.exitPrefix, world.vaultId.bytes()), holder), leaf.encode());
        world.anchor(List.of(reserved), 1_001);
        world.enterExitMode();
        int shard = DedicatedUserExits.balanceExitShard(world.pins, holder);

        // The fragments alone do not cover the balance.
        assertThatThrownBy(() -> balanceExit(world, holder, shard, 8)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("accept-proved");
        // 1. Accept the credited deposit under the frozen root, no anchor referenced, only a fee payer.
        AcceptTxBuilder.Built accepted = DedicatedUserExits.acceptProved(exitAcceptContext(world),
                List.of(unaccepted), proofs(world), world.evaluator());
        world.evaluate(accepted);
        assertThat(accepted.transaction().getBody().getReferenceInputs())
                .noneMatch(ref -> ref.getTransactionId().equals(world.anchor.outpoint().txId().hex()));
        world.include(accepted);
        // Two inputs cannot yet back it: the custody is fragmented.
        assertThatThrownBy(() -> balanceExit(world, holder, shard, 2)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("consolidate");
        // 2. Consolidate the fragments.
        AcceptTxBuilder.Built merged = DedicatedUserExits.consolidate(exitAcceptContext(world), world.vaultUtxos, 3,
                world.evaluator());
        world.evaluate(merged);
        assertThat(merged.deposits()).containsExactlyInAnyOrderElementsOf(fragments);
        assertThat(merged.requiredSigners()).isEmpty();
        world.include(merged);
        // 3. The balance leaves in full, signed by the holder key.
        PayoutTxBuilder.Built balance = balanceExit(world, holder, shard, 2);
        world.evaluate(balance);
        assertThat(balance.requiredSigners()).singleElement().isEqualTo(HOLDER_KEY);
        var payout = balance.transaction().getBody().getOutputs().getFirst();
        if (ada) {
            assertThat(payout.getValue().getCoin()).isEqualTo(amount);
        } else {
            assertThat(SettleBodyCheck.assets(payout)).containsEntry(world.asset, amount);
        }
        assertThat(GatewayPlutus.decodeContinuation(balance.transaction().getBody().getOutputs().get(1)
                .getInlineDatum())).containsExactly(GatewayIds.escapeNullifier(world.vaultId, holder));

        // The claim exits under the frozen root (from custody that covers it); the uncredited and the unrecorded
        // deposits go back whole.
        custody(world, 9, ada ? 0 : 5_000, 40_000_000L);
        PayoutTxBuilder.Built claim = DedicatedUserExits.exitClaim(exitContext(world, 6, 8), reserved,
                ClaimStatus.RESERVED, 0, proofs(world), world.mirrors[6], NOW_MS, world.evaluator());
        world.evaluate(claim);
        AcceptTxBuilder.Built refund = DedicatedUserExits.refundUncredited(exitAcceptContext(world), held,
                proofs(world), world.evaluator());
        world.evaluate(refund);
        assertThat(refund.requiredSigners()).singleElement().isEqualTo(PayoutWorld.REFUND_KEY);
        var absence = world.state.absence(DedicatedUserExits.depositKey(world.pins, unrecorded));
        AcceptTxBuilder.Built absent = DedicatedUserExits.refundAbsent(exitAcceptContext(world), unrecorded,
                Optional.of(absence), world.evaluator());
        world.evaluate(absent);
        assertThat(absent.transaction().getBody().getOutputs().getFirst().getValue().getCoin())
                .isEqualTo(unrecorded.lovelace());
    }

    @Test
    void theWaysOutRefuseEveryUnmetPreconditionBeforeBuilding() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ResolvedOutput credited = world.deposit(3);
        world.credit(List.of(credited), 900, 950);
        ExitLeafV1 leaf = new ExitLeafV1(HOLDER_KEY, world.vaultId, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        world.state.put(cat(cat(EXIT_PREFIX, world.vaultId.bytes()), HOLDER), leaf.encode());
        world.anchor(List.of(), 1_001);
        int shard = DedicatedUserExits.balanceExitShard(world.pins, HOLDER);

        // NORMAL: none of the exit-mode ways out is available.
        assertThatThrownBy(() -> balanceExit(world, shard, 8)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("exit mode");
        assertThatThrownBy(() -> DedicatedUserExits.consolidate(world.acceptContext(), world.vaultUtxos, 2,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit mode");
        assertThatThrownBy(() -> DedicatedUserExits.refundUncredited(world.acceptContext(), credited, proofs(world),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit mode");
        // Another custody kind's pins are refused.
        OpenVaultWorld open = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        assertThatThrownBy(() -> DedicatedUserExits.exitClaim(open.payoutContext(open.laneA, 5),
                open.claim(OpenVaultWorld.LANE_A, 5, 1), ClaimStatus.RESERVED, 1_001, key -> Optional.empty(),
                open.mirrors[5], NOW_MS, open.evaluator())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UserExits");

        world.enterExitMode();
        // Another key cannot take the holder's balance; a node without the proof is named; a balance whose escape id
        // is on L1 has left.
        assertThatThrownBy(() -> DedicatedUserExits.balanceExit(exitContext(world, shard, 8), EXIT_PREFIX, HOLDER,
                filled(28, 0x01), recipient(), world.mirrors[shard], proofs(world), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("holder key");
        assertThatThrownBy(() -> DedicatedUserExits.balanceExit(exitContext(world, shard, 8), EXIT_PREFIX, HOLDER,
                HOLDER_KEY, recipient(), world.mirrors[shard], key -> Optional.empty(), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("ask another node");
        ShardMirror exited = ShardMirror.of(shard, List.of(GatewayIds.escapeNullifier(world.vaultId, HOLDER)));
        assertThatThrownBy(() -> DedicatedUserExits.balanceExit(exitContext(world, shard, 8), EXIT_PREFIX, HOLDER,
                HOLDER_KEY, recipient(), exited, proofs(world), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("already exited");
        // A credited deposit is custody, not refundable; a recorded one has no absence proof; an absence proof of
        // another key is refused; an output off the vault is not refundable.
        assertThatThrownBy(() -> DedicatedUserExits.refundUncredited(exitAcceptContext(world), credited,
                proofs(world), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("CREDITED");
        assertThatThrownBy(() -> DedicatedUserExits.refundAbsent(exitAcceptContext(world), credited,
                Optional.empty(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("refund-uncredited");
        ResolvedOutput other = world.deposit(7);
        var wrongKey = world.state.absence(DedicatedUserExits.depositKey(world.pins, other));
        assertThatThrownBy(() -> DedicatedUserExits.refundAbsent(exitAcceptContext(world), credited,
                Optional.of(wrongKey), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("not of this deposit");
        assertThatThrownBy(() -> DedicatedUserExits.refundUncredited(exitAcceptContext(world), world.fee,
                proofs(world), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("nothing of this vault");
        // Consolidate needs two accepted outputs; EXIT's proved Accept references no anchor.
        assertThatThrownBy(() -> DedicatedUserExits.consolidate(exitAcceptContext(world),
                List.of(world.vaultUtxos.getFirst(), credited), 2, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("fewer than two");
        assertThatThrownBy(() -> DedicatedUserExits.acceptProved(world.acceptContext(), List.of(credited),
                proofs(world), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("no anchor");
    }

    // ------------------------------------------------------------------ fixtures

    /** An accepted fragment: 100 of the asset and 3 ADA, or 8 ADA in the ADA vault. */
    /**
     * Codex round 4: a matured claim of 1,001 tokens backed only by nine 112-token outputs exits in NORMAL in one
     * nine-input transaction that passes the scripts; with no fixed cap below the custody size, only the evaluated
     * limits decide, and too low a bound is refused with a plain reason.
     */
    @Test
    void aMaturedClaimSpendsNineCustodyOutputsInOneExitOnEveryBackend() throws Exception {
        for (ShardBackend backend : ShardBackend.values()) {
            PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN, backend);
            world.vaultUtxos.clear();
            for (int i = 0; i < 9; i++) custody(world, i, 112, 2_000_000L);
            ClaimLeafV1 leaf = world.claim(5, 1);
            assertThat(leaf.value().quantityOf(PayoutWorld.TOKEN)).isEqualTo(BigInteger.valueOf(1_001));
            world.anchor(List.of(leaf), 1_001);
            PayoutTxBuilder.Context base = world.context(5);
            PayoutTxBuilder.Context uncapped = new PayoutTxBuilder.Context(base.pins(), base.vaultUtxos(),
                    base.shardInput(), base.anchor(), base.exitMode(), base.scriptRefs(), base.funding(),
                    base.validFromSlot(), base.ttlSlot(), base.protocolParams(), base.vaultUtxos().size());

            PayoutTxBuilder.Built exit = DedicatedUserExits.exitClaim(uncapped, leaf, ClaimStatus.RESERVED, 1_001,
                    proofs(world), world.mirrors[5], NOW_MS, world.evaluator());

            world.evaluate(exit);
            assertThat(exit.resolvedInputs()).filteredOn(in -> in.sameAddress(world.pins.vaultAddress()))
                    .hasSize(9);
            assertThatThrownBy(() -> DedicatedUserExits.exitClaim(base, leaf, ClaimStatus.RESERVED, 1_001,
                    proofs(world), world.mirrors[5], NOW_MS, world.evaluator()))
                    .isInstanceOf(UserExits.Refused.class).hasMessageContaining("more vault custody inputs");
        }
    }

    private static ResolvedOutput fragment(PayoutWorld world, int index, boolean ada) {
        return custody(world, index, ada ? 0 : 100, ada ? 8_000_000L : 3_000_000L);
    }

    /** An accepted {@code VaultContinuationV1([])} holding {@code quantity} of the asset and {@code lovelace}. */
    private static ResolvedOutput custody(PayoutWorld world, int index, long quantity, long lovelace) {
        ResolvedOutput out = world.add(new ResolvedOutput(outpoint(0x6e, index), world.pins.vaultAddress(),
                BigInteger.valueOf(lovelace), quantity == 0 ? new TreeMap<>() : PayoutWorld.assets(world.asset,
                quantity), Optional.of(PayoutWorld.continuationDatum()), Optional.empty()));
        world.vaultUtxos.add(out);
        return out;
    }

    private static PayoutTxBuilder.Built balanceExit(PayoutWorld world, int shard, int maxVaultInputs) {
        return balanceExit(world, HOLDER, shard, maxVaultInputs);
    }

    private static PayoutTxBuilder.Built balanceExit(PayoutWorld world, byte[] holder, int shard,
                                                     int maxVaultInputs) {
        return DedicatedUserExits.balanceExit(exitContext(world, shard, maxVaultInputs), world.exitPrefix, holder,
                HOLDER_KEY, recipient(), world.mirrors[shard], proofs(world), world.evaluator());
    }

    private static byte[] recipient() {
        return cat(new byte[] {0x60}, HOLDER_KEY);
    }

    /** An EXIT-mode payout context: the exit-mode thread in the anchor's place (not referenced by the scripts). */
    private static PayoutTxBuilder.Context exitContext(PayoutWorld world, int shard, int maxVaultInputs) {
        return new PayoutTxBuilder.Context(world.pins, world.vaultUtxos, world.shards[shard], world.exitMode,
                world.exitMode, List.of(world.vaultRef, world.shardRef), new PayoutTxBuilder.Funding(
                List.of(world.fee), FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 600, PARAMS, maxVaultInputs);
    }

    private static AcceptTxBuilder.Context exitAcceptContext(PayoutWorld world) {
        return new AcceptTxBuilder.Context(world.pins, null, world.exitMode, List.of(world.vaultRef),
                new PayoutTxBuilder.Funding(List.of(world.fee), FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 600, PARAMS);
    }

    private static StateProof.Source proofs(PayoutWorld world) {
        return key -> Optional.of(world.state.proof(key));
    }
}
