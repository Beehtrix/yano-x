package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.assets.contracts.VaultOutputShape;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.DAY;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.FEE_ADDRESS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.HOUR;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_SLOT;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.PARAMS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.TOKEN;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.cat;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.filled;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.outpoint;

/**
 * ADR-061 D2, D5, D11: the user's trustless way out of a CIP-113 vault. Every {@link ProgrammableUserExits}
 * transaction is built from L1 outputs and state proofs alone, signed by no operator, and evaluated against the pinned
 * CIP-113 v0.0.1 scripts (PLB, the dispatcher, the transfer delegate and the transfer hooks) and the custody scripts
 * {@code h} and {@code e} of both backends; each unmet precondition is refused before anything is built. A transfer
 * hook that refuses the vault blocks every way out: the stated {@code ISSUER_CONTROLLED} limit.
 */
class ProgrammableUserExitsTest {
    private static final byte[] HOLDER = "alice".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HOLDER_KEY = filled(28, 0xd1);
    private static final byte[] REFUND_KEY = filled(28, 0xc1);

    @Test
    void aMaturedAnchoredClaimExitsInNormalModeOnBothBackends() throws Exception {
        for (ProgrammableBackend backend : ProgrammableBackend.values()) {
            Scene scene = new Scene(world(backend, false));
            ClaimLeafV1 leaf = scene.claim(5, 1);
            scene.world.anchor(Map.of(claimKey(leaf), leaf.encode()), 1_001);

            PayoutTxBuilder.Built exit = ProgrammableUserExits.exitClaim(scene.payoutContext(5,
                    scene.world.base.anchor), scene.cip113(), leaf, ClaimStatus.RESERVED, 1_001, scene.proofs(),
                    scene.mirrors[5], NOW_MS, scene.world.evaluator());

            scene.evaluate(exit.transaction(), exit.cbor(), exit.resolvedInputs());
            assertThat(exit.claimIds()).containsExactly(leaf.claimId());
            assertThat(exit.transaction().getBody().getRequiredSigners()).as("%s", backend).isNullOrEmpty();
            assertThat(SettleBodyCheck.addressBytes(exit.transaction().getBody().getOutputs().getFirst()))
                    .isEqualTo(leaf.recipient());
        }
    }

    @Test
    void inExitModeEveryWayOutIsBuiltFromTheFrozenRootAndPassesTheScriptsOnBothBackends() throws Exception {
        for (ProgrammableBackend backend : ProgrammableBackend.values()) exitModeWaysOut(backend);
    }

    /**
     * ADR-066 D8 (Fable M9): a CIP-113 vault whose ledger is the composite component {@code payments}: its custody and
     * exit delegate take the component's key parameters (their own scripts), and in exit mode the claim exit, the
     * balance exit through the delegate and the refunds are proved at the component's physical keys and pass them.
     */
    @Test
    void aCompositeComponentsProgrammableVaultHasEveryWayOutOnBothBackends() throws Exception {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        for (ProgrammableBackend backend : ProgrammableBackend.values()) {
            ProgrammableWorld composite = world(backend, false, layout);
            ProgrammableWorld standalone = world(backend, false);
            assertThat(composite.custody.custodyHash()).isNotEqualTo(standalone.custody.custodyHash());
            assertThat(composite.custody.exitDelegateHash()).isNotEqualTo(standalone.custody.exitDelegateHash());
            exitModeWaysOut(composite);
        }
    }

    private static void exitModeWaysOut(ProgrammableBackend backend) throws Exception {
        exitModeWaysOut(world(backend, false));
    }

    private static void exitModeWaysOut(ProgrammableWorld built) throws Exception {
        Scene scene = new Scene(built);
        ProgrammableWorld world = scene.world;
        ProofKeyLayout layout = world.layout;
        ClaimLeafV1 reserved = scene.claim(6, 4);
        // An uncredited deposit holding the asset and a second registered policy (two hooks), and an unrecorded one
        // holding an unregistered token too (a TokenDoesNotExist proof).
        TreeMap<AssetId, BigInteger> held = ProgrammableWorld.assets(TOKEN, 40);
        held.put(ProgrammableWorld.ASSET_B, BigInteger.valueOf(7));
        ResolvedOutput uncredited = scene.deposit(0, held);
        TreeMap<AssetId, BigInteger> junk = ProgrammableWorld.assets(TOKEN, 9);
        junk.put(ProgrammableWorld.UNREGISTERED, BigInteger.ONE);
        ResolvedOutput unrecorded = scene.deposit(1, junk);
        DepositRecordV1 record = scene.record(uncredited, DepositRecordV1.Status.UNCREDITED);
        ExitLeafV1 leaf = new ExitLeafV1(HOLDER_KEY, world.vaultId(), BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        Map<byte[], byte[]> state = new LinkedHashMap<>();
        state.put(cat(layout.claimKeyPrefix(), reserved.claimId().bytes()), reserved.encode());
        state.put(cat(layout.depositKeyPrefix(), record.depositId().bytes()), record.encode());
        state.put(cat(cat(layout.exitKeyPrefix(), world.vaultId().bytes()), HOLDER), leaf.encode());
        world.anchor(state, 1_001);
        world.enterExitMode();
        UserExits.Mode mode = UserExits.mode(world.exitMode);
        assertThat(mode.exit()).isTrue();
        assertThat(mode.frozenRoot()).isEqualTo(world.base.state.root());

        // exit-claim under the frozen root: no live anchor referenced, no signature.
        PayoutTxBuilder.Built claimExit = ProgrammableUserExits.exitClaim(scene.payoutContext(6, world.exitMode),
                scene.cip113(), reserved, ClaimStatus.RESERVED, 0, scene.proofs(), scene.mirrors[6], NOW_MS,
                world.evaluator());
        scene.evaluate(claimExit.transaction(), claimExit.cbor(), claimExit.resolvedInputs());
        assertThat(claimExit.transaction().getBody().getReferenceInputs())
                .noneMatch(ref -> ref.getTransactionId().equals(world.base.anchor.outpoint().txId().hex()));

        // balance-exit of the holder's leaf, signed by its holder key, paid to the holder's smart wallet.
        int shard = ProgrammableUserExits.balanceExitShard(world.pins(), HOLDER);
        PayoutTxBuilder.Built balance = ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), layout.exitKeyPrefix(), HOLDER, HOLDER_KEY, world.keyWallet(HOLDER_KEY),
                scene.mirrors[shard], scene.proofs(), world.evaluator());
        scene.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        Hash32 escape = GatewayIds.escapeNullifier(world.vaultId(), HOLDER);
        assertThat(balance.claimIds()).containsExactly(escape);
        assertThat(balance.requiredSigners()).singleElement().isEqualTo(HOLDER_KEY);
        var outputs = balance.transaction().getBody().getOutputs();
        assertThat(SettleBodyCheck.assets(outputs.getFirst())).containsEntry(TOKEN, BigInteger.valueOf(250));
        assertThat(GatewayPlutus.decodeContinuation(outputs.get(1).getInlineDatum())).containsExactly(escape);

        // refund-uncredited and refund-absent: the exact value to the refund smart wallet, signed by the refund key.
        AcceptTxBuilder.Built refund = ProgrammableUserExits.refundUncredited(scene.acceptContext(), scene.cip113(),
                uncredited, scene.proofs(), world.evaluator());
        scene.evaluate(refund.transaction(), refund.cbor(), refund.resolvedInputs());
        assertThat(refund.depositIds()).containsExactly(record.depositId());
        assertThat(SettleBodyCheck.assets(refund.transaction().getBody().getOutputs().getFirst())).isEqualTo(held);
        var absence = world.base.state.absence(ProgrammableUserExits.depositKey(world.pins(), unrecorded));
        AcceptTxBuilder.Built absent = ProgrammableUserExits.refundAbsent(scene.acceptContext(), scene.cip113(),
                unrecorded, Optional.of(absence), world.evaluator());
        scene.evaluate(absent.transaction(), absent.cbor(), absent.resolvedInputs());
        assertThat(absent.requiredSigners()).singleElement().isEqualTo(REFUND_KEY);
        assertThat(SettleBodyCheck.addressBytes(absent.transaction().getBody().getOutputs().getFirst()))
                .isEqualTo(world.keyWallet(REFUND_KEY));
    }

    @Test
    void theWaysOutRefuseEveryUnmetPreconditionBeforeBuilding() throws Exception {
        Scene scene = new Scene(world(ProgrammableBackend.JULC, false));
        ProgrammableWorld world = scene.world;
        ClaimLeafV1 fresh = new ClaimLeafV1(scene.claim(5, 2).claimId(), world.vaultId(), ClaimKind.USER_WITHDRAWAL,
                AssetValue.single(TOKEN, BigInteger.valueOf(7)), BigInteger.valueOf(1_500_000),
                world.keyWallet(filled(28, 0x81)), 100, NOW_MS - HOUR);
        ResolvedOutput credited = scene.deposit(0, ProgrammableWorld.assets(TOKEN, 40));
        DepositRecordV1 record = scene.record(credited, DepositRecordV1.Status.CREDITED);
        ExitLeafV1 leaf = new ExitLeafV1(HOLDER_KEY, world.vaultId(), BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        Map<byte[], byte[]> state = new LinkedHashMap<>();
        state.put(claimKey(fresh), fresh.encode());
        state.put(cat(PayoutWorld.DEPOSIT_PREFIX, record.depositId().bytes()), record.encode());
        state.put(exitKey(world, HOLDER), leaf.encode());
        world.anchor(state, 1_001);
        int shard = ProgrammableUserExits.balanceExitShard(world.pins(), HOLDER);
        byte[] wallet = world.keyWallet(HOLDER_KEY);

        // NORMAL: the claim's exit delay is checked as for any vault, and e's ways out are not available.
        assertThatThrownBy(() -> ProgrammableUserExits.exitClaim(scene.payoutContext(5, world.base.anchor),
                scene.cip113(), fresh, ClaimStatus.RESERVED, 1_001, scene.proofs(), scene.mirrors[5], NOW_MS,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit delay");
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, wallet, scene.mirrors[shard],
                scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("exit mode");
        assertThatThrownBy(() -> ProgrammableUserExits.refundUncredited(scene.acceptContext(), scene.cip113(),
                credited, scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("exit mode");
        // A native-vault builder never takes CIP-113 custody.
        assertThatThrownBy(() -> UserExits.exitClaim(scene.payoutContext(5, world.base.anchor), fresh,
                ClaimStatus.RESERVED, 1_001, scene.proofs(), scene.mirrors[5], NOW_MS, world.evaluator()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ProgrammableUserExits");

        world.enterExitMode();
        // Another key cannot take the holder's balance; tokens go only to a smart wallet; a node without the proof
        // is named, not trusted; a balance whose escape id is on L1 has left.
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, filled(28, 0x01), wallet, scene.mirrors[shard],
                scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("holder key");
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, cat(new byte[] {0x60}, HOLDER_KEY),
                scene.mirrors[shard], scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("smart wallet");
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, wallet, scene.mirrors[shard],
                key -> Optional.empty(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("ask another node");
        ShardMirror exited = ShardMirror.of(shard, List.of(GatewayIds.escapeNullifier(world.vaultId(), HOLDER)));
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, wallet, exited, scene.proofs(),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("already exited");
        // A credited deposit is custody, not refundable; a recorded one has no absence proof; an absence proof of
        // another key is refused; an output that is not deposit-shaped is not refundable.
        assertThatThrownBy(() -> ProgrammableUserExits.refundUncredited(scene.acceptContext(), scene.cip113(),
                credited, scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("CREDITED");
        assertThatThrownBy(() -> ProgrammableUserExits.refundAbsent(scene.acceptContext(), scene.cip113(), credited,
                Optional.empty(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("refund-uncredited");
        ResolvedOutput other = scene.deposit(1, ProgrammableWorld.assets(TOKEN, 3));
        var wrongKey = world.base.state.absence(ProgrammableUserExits.depositKey(world.pins(), other));
        assertThatThrownBy(() -> ProgrammableUserExits.refundAbsent(scene.acceptContext(), scene.cip113(), credited,
                Optional.of(wrongKey), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("not of this deposit");
        assertThatThrownBy(() -> ProgrammableUserExits.refundUncredited(scene.acceptContext(), scene.cip113(),
                scene.custody.getFirst(), scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("not deposit-shaped");
    }

    /**
     * ADR-061 D11: every way out is a CIP-113 transfer, so a substandard that refuses the vault (here a hook that
     * fails every transaction) blocks each of them. Nothing is built; the exits work again once the hook passes.
     */
    @Test
    void aRefusingTransferHookBlocksEveryWayOutOfThatAsset() throws Exception {
        Scene scene = new Scene(world(ProgrammableBackend.JULC, true));
        ProgrammableWorld world = scene.world;
        ClaimLeafV1 reserved = scene.claim(6, 4);
        ResolvedOutput deposit = scene.deposit(0, ProgrammableWorld.assets(TOKEN, 40));
        DepositRecordV1 record = scene.record(deposit, DepositRecordV1.Status.UNCREDITED);
        Map<byte[], byte[]> state = new LinkedHashMap<>();
        state.put(claimKey(reserved), reserved.encode());
        state.put(cat(PayoutWorld.DEPOSIT_PREFIX, record.depositId().bytes()), record.encode());
        state.put(exitKey(world, HOLDER), new ExitLeafV1(HOLDER_KEY, world.vaultId(), BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000)).encode());
        world.anchor(state, 1_001);
        world.enterExitMode();
        int shard = ProgrammableUserExits.balanceExitShard(world.pins(), HOLDER);

        assertThatThrownBy(() -> ProgrammableUserExits.exitClaim(scene.payoutContext(6, world.exitMode),
                scene.cip113(), reserved, ClaimStatus.RESERVED, 0, scene.proofs(), scene.mirrors[6], NOW_MS,
                world.evaluator())).isInstanceOf(PayoutTxBuilder.BuildException.class)
                .hasMessageContaining("script evaluation failed");
        assertThatThrownBy(() -> ProgrammableUserExits.balanceExit(scene.payoutContext(shard, world.exitMode),
                scene.cip113(), ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, world.keyWallet(HOLDER_KEY),
                scene.mirrors[shard], scene.proofs(), world.evaluator()))
                .isInstanceOf(PayoutTxBuilder.BuildException.class).hasMessageContaining("script evaluation failed");
        assertThatThrownBy(() -> ProgrammableUserExits.refundUncredited(scene.acceptContext(), scene.cip113(),
                deposit, scene.proofs(), world.evaluator())).isInstanceOf(PayoutTxBuilder.BuildException.class)
                .hasMessageContaining("script evaluation failed");
    }

    /**
     * Codex: a credit the operators never accepted still becomes custody. A proved {@code Accept} under the live
     * anchor ({@code NORMAL}) and under the frozen root ({@code EXIT}, no anchor), with only a fee payer; then a
     * {@code BalanceExit} that only the accepted deposit can back succeeds.
     */
    @Test
    void aCreditedDepositIsAcceptedByProofInEitherModeAndThenBacksABalanceExitOnBothBackends() throws Exception {
        for (ProgrammableBackend backend : ProgrammableBackend.values()) {
            Scene scene = new Scene(world(backend, false), false);
            ProgrammableWorld world = scene.world;
            ResolvedOutput floor = world.add(new ResolvedOutput(outpoint(0x61, 1), world.vaultWallet(),
                    BigInteger.valueOf(PayoutWorld.FLOOR), new TreeMap<>(),
                    Optional.of(new byte[] {(byte) 0xd8, 0x7b, (byte) 0x80}), Optional.empty()));
            scene.custody.add(floor);
            ResolvedOutput early = scene.deposit(0, ProgrammableWorld.assets(TOKEN, 120));
            ResolvedOutput late = scene.deposit(1, ProgrammableWorld.assets(TOKEN, 300));
            Map<byte[], byte[]> state = new LinkedHashMap<>();
            for (ResolvedOutput deposit : List.of(early, late)) {
                DepositRecordV1 record = scene.record(deposit, DepositRecordV1.Status.CREDITED);
                state.put(cat(PayoutWorld.DEPOSIT_PREFIX, record.depositId().bytes()), record.encode());
            }
            state.put(exitKey(world, HOLDER), new ExitLeafV1(HOLDER_KEY, world.vaultId(), BigInteger.valueOf(250),
                    BigInteger.valueOf(1_500_000)).encode());
            world.anchor(state, 1_001);

            // NORMAL: under the referenced live anchor.
            AcceptTxBuilder.Built normal = ProgrammableUserExits.acceptProved(scene.acceptContext(world.base.anchor),
                    scene.cip113(), List.of(early), scene.proofs(), world.evaluator());
            scene.evaluate(normal.transaction(), normal.cbor(), normal.resolvedInputs());
            assertThat(normal.requiredSigners()).isEmpty();
            assertThat(GatewayPlutus.decodeContinuation(normal.transaction().getBody().getOutputs().getFirst()
                    .getInlineDatum())).isEmpty();

            // EXIT: the operators accepted nothing; the frozen root proves the credit, no anchor is referenced.
            world.enterExitMode();
            assertThatThrownBy(() -> scene.balanceExit(8)).isInstanceOf(PayoutTxBuilder.CustodyShort.class);
            AcceptTxBuilder.Built frozen = ProgrammableUserExits.acceptProved(scene.acceptContext(), scene.cip113(),
                    List.of(late), scene.proofs(), world.evaluator());
            scene.evaluate(frozen.transaction(), frozen.cbor(), frozen.resolvedInputs());
            assertThat(frozen.transaction().getBody().getReferenceInputs())
                    .noneMatch(ref -> ref.getTransactionId().equals(world.base.anchor.outpoint().txId().hex()));
            scene.include(frozen);
            PayoutTxBuilder.Built balance = scene.balanceExit(8);
            scene.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        }
    }

    /**
     * Codex: fragmented custody is merged by {@code Consolidate} (EXIT, delegated to {@code e}) with only a fee
     * payer, after which a {@code BalanceExit} bounded to one vault input succeeds where it could not before.
     */
    @Test
    void fragmentedCustodyIsConsolidatedThenBacksABalanceExitOnBothBackends() throws Exception {
        for (ProgrammableBackend backend : ProgrammableBackend.values()) {
            Scene scene = new Scene(world(backend, false), false);
            ProgrammableWorld world = scene.world;
            List<ResolvedOutput> fragments = List.of(scene.continuation(0, 100, 3_000_000),
                    scene.continuation(1, 100, 3_000_000), scene.continuation(2, 100, 3_000_000));
            world.anchor(Map.of(exitKey(world, HOLDER), new ExitLeafV1(HOLDER_KEY, world.vaultId(),
                    BigInteger.valueOf(250), BigInteger.valueOf(1_500_000)).encode()), 1_001);
            world.enterExitMode();
            assertThatThrownBy(() -> scene.balanceExit(1)).isInstanceOf(PayoutTxBuilder.LimitExceeded.class);

            AcceptTxBuilder.Built merged = ProgrammableUserExits.consolidate(scene.acceptContext(), scene.cip113(),
                    fragments, world.evaluator());
            scene.evaluate(merged.transaction(), merged.cbor(), merged.resolvedInputs());
            assertThat(merged.requiredSigners()).isEmpty();
            ResolvedOutput one = scene.include(merged);
            assertThat(one.quantityOf(TOKEN)).isEqualTo(BigInteger.valueOf(300));
            assertThat(one.lovelace()).isEqualTo(BigInteger.valueOf(9_000_000));

            PayoutTxBuilder.Built balance = scene.balanceExit(1);
            scene.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        }
    }

    @Test
    void acceptProvedAndConsolidateRefuseEveryUnmetPrecondition() throws Exception {
        Scene scene = new Scene(world(ProgrammableBackend.JULC, false));
        ProgrammableWorld world = scene.world;
        ResolvedOutput credited = scene.deposit(0, ProgrammableWorld.assets(TOKEN, 40));
        ResolvedOutput uncredited = scene.deposit(1, ProgrammableWorld.assets(TOKEN, 40));
        TreeMap<AssetId, BigInteger> mixed = ProgrammableWorld.assets(TOKEN, 40);
        mixed.put(ProgrammableWorld.ASSET_B, BigInteger.ONE);
        ResolvedOutput foreign = scene.deposit(2, mixed);
        ResolvedOutput unrecorded = scene.deposit(3, ProgrammableWorld.assets(TOKEN, 40));
        Map<byte[], byte[]> state = new LinkedHashMap<>();
        for (var entry : Map.of(credited, DepositRecordV1.Status.CREDITED, uncredited,
                DepositRecordV1.Status.UNCREDITED).entrySet()) {
            DepositRecordV1 record = scene.record(entry.getKey(), entry.getValue());
            state.put(cat(PayoutWorld.DEPOSIT_PREFIX, record.depositId().bytes()), record.encode());
        }
        world.anchor(state, 1_001);
        byte[] absentKey = ProgrammableUserExits.depositKey(world.pins(), unrecorded);
        StateProof.Source recorded = key -> java.util.Arrays.equals(key, absentKey) ? Optional.empty()
                : Optional.of(world.base.state.proof(key));

        // NORMAL needs the referenced anchor; UNCREDITED, unrecorded or mixed outputs are not accepted by proof.
        assertThatThrownBy(() -> ProgrammableUserExits.acceptProved(scene.acceptContext(), scene.cip113(),
                List.of(credited), scene.proofs(), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("referenced live anchor");
        assertThatThrownBy(() -> ProgrammableUserExits.acceptProved(scene.acceptContext(world.base.anchor),
                scene.cip113(), List.of(uncredited), scene.proofs(), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not CREDITED");
        assertThatThrownBy(() -> ProgrammableUserExits.acceptProved(scene.acceptContext(world.base.anchor),
                scene.cip113(), List.of(unrecorded), recorded, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("never credited");
        assertThatThrownBy(() -> ProgrammableUserExits.acceptProved(scene.acceptContext(world.base.anchor),
                scene.cip113(), List.of(foreign), scene.proofs(), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("holding only its asset");
        // Consolidate runs only in exit mode.
        assertThatThrownBy(() -> ProgrammableUserExits.consolidate(scene.acceptContext(), scene.cip113(),
                scene.custody, world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("exit mode");

        world.enterExitMode();
        // EXIT references no anchor; Consolidate merges two or more accepted custody outputs, never a deposit.
        assertThatThrownBy(() -> ProgrammableUserExits.acceptProved(scene.acceptContext(world.base.anchor),
                scene.cip113(), List.of(credited), scene.proofs(), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("no anchor");
        assertThatThrownBy(() -> ProgrammableUserExits.consolidate(scene.acceptContext(), scene.cip113(),
                List.of(scene.custody.getFirst()), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("two or more");
        assertThatThrownBy(() -> ProgrammableUserExits.consolidate(scene.acceptContext(), scene.cip113(),
                List.of(scene.custody.getFirst(), credited), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("not accepted custody");
    }

    // ------------------------------------------------------------------ fixtures

    private static ProgrammableWorld world(ProgrammableBackend backend, boolean refusingHook) throws Exception {
        return world(backend, refusingHook, ProofKeyLayout.standalone());
    }

    private static ProgrammableWorld world(ProgrammableBackend backend, boolean refusingHook, ProofKeyLayout layout)
            throws Exception {
        return new ProgrammableWorld(backend, backend == ProgrammableBackend.AIKEN ? ShardBackend.AIKEN
                : ShardBackend.JULC, false, refusingHook, layout);
    }

    /** The CIP-113 vault's L1: accepted custody at the smart wallet, its 16 shards, and the user's fee output. */
    private static final class Scene {
        final ProgrammableWorld world;
        final List<ResolvedOutput> custody = new ArrayList<>();
        final ResolvedOutput[] shards = new ResolvedOutput[16];
        final ShardMirror[] mirrors = new ShardMirror[16];

        Scene(ProgrammableWorld world) {
            this(world, true);
        }

        /** {@code withCustody}: a continuation with plenty of the asset and a floor top-up; none otherwise. */
        Scene(ProgrammableWorld world, boolean withCustody) {
            this.world = world;
            if (withCustody) {
                continuation(0, 1_000_000, 40_000_000);
                custody.add(world.add(new ResolvedOutput(outpoint(0x61, 1), world.vaultWallet(),
                        BigInteger.valueOf(PayoutWorld.FLOOR), new TreeMap<>(),
                        Optional.of(new byte[] {(byte) 0xd8, 0x7b, (byte) 0x80}), Optional.empty())));
            }
            for (int shard = 0; shard < 16; shard++) {
                mirrors[shard] = new ShardMirror(shard);
                shards[shard] = world.add(new ResolvedOutput(outpoint(0x62, shard), world.shard.address(),
                        BigInteger.valueOf(2_000_000), ProgrammableWorld.assets(AssetId.of(PayoutWorld.SHARD_POLICY,
                        new byte[] {(byte) shard}), 1), Optional.of(ProgrammableVaultTxAssemblerTest.shardDatum(shard,
                        mirrors[shard].root())), Optional.empty()));
            }
        }

        ProgrammableSettlement.Cip113 cip113() {
            return ProgrammableSettlementTest.cip113(world);
        }

        StateProof.Source proofs() {
            return key -> Optional.of(world.base.state.proof(key));
        }

        /** An accepted {@code VaultContinuationV1([])} at the vault smart wallet, added to the custody. */
        ResolvedOutput continuation(int index, long tokens, long lovelace) {
            ResolvedOutput out = world.add(new ResolvedOutput(outpoint(0x61, index), world.vaultWallet(),
                    BigInteger.valueOf(lovelace), ProgrammableWorld.assets(TOKEN, tokens), Optional.of(new byte[] {
                    (byte) 0xd8, 0x7a, (byte) 0x81, (byte) 0x80}), Optional.empty()));
            custody.add(out);
            return out;
        }

        /** Applies an included merge (accept or consolidate): its inputs leave the custody, its output 0 joins. */
        ResolvedOutput include(AcceptTxBuilder.Built built) throws Exception {
            custody.removeAll(built.deposits());
            var out = built.transaction().getBody().getOutputs().getFirst();
            ResolvedOutput merged = world.add(new ResolvedOutput(new ResolvedOutput.Outpoint(built.txId(), 0),
                    SettleBodyCheck.addressBytes(out), out.getValue().getCoin(),
                    new TreeMap<>(SettleBodyCheck.assets(out)), Optional.of(out.getInlineDatum().serializeToBytes()),
                    Optional.empty()));
            custody.add(merged);
            return merged;
        }

        /** {@code reference}: the live anchor in {@code NORMAL}, the exit-mode thread in {@code EXIT}. */
        PayoutTxBuilder.Context payoutContext(int shard, ResolvedOutput reference) {
            return payoutContext(shard, reference, 8);
        }

        PayoutTxBuilder.Context payoutContext(int shard, ResolvedOutput reference, int maxVaultInputs) {
            return new PayoutTxBuilder.Context(world.pins(), custody, shards[shard], reference, world.exitMode,
                    List.of(), new PayoutTxBuilder.Funding(List.of(world.base.fee), FEE_ADDRESS), NOW_SLOT,
                    NOW_SLOT + 600, PARAMS, maxVaultInputs);
        }

        AcceptTxBuilder.Context acceptContext() {
            return acceptContext(null);
        }

        /** {@code anchor}: the live anchor a {@code NORMAL} proved Accept references; null otherwise. */
        AcceptTxBuilder.Context acceptContext(ResolvedOutput anchor) {
            return new AcceptTxBuilder.Context(world.pins(), anchor, world.exitMode, List.of(),
                    new PayoutTxBuilder.Funding(List.of(world.base.fee), FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 600,
                    PARAMS);
        }

        /** A balance-exit of the holder's 250-token leaf, from at most {@code maxVaultInputs} custody outputs. */
        PayoutTxBuilder.Built balanceExit(int maxVaultInputs) {
            int shard = ProgrammableUserExits.balanceExitShard(world.pins(), HOLDER);
            return ProgrammableUserExits.balanceExit(payoutContext(shard, world.exitMode, maxVaultInputs), cip113(),
                    ProgrammableWorld.EXIT_PREFIX, HOLDER, HOLDER_KEY, world.keyWallet(HOLDER_KEY), mirrors[shard],
                    proofs(), world.evaluator());
        }

        /** A reserved user claim on {@code shard}, matured, paying a key-owned smart wallet. */
        ClaimLeafV1 claim(int shard, int seed) {
            byte[] id = filled(32, 0x20 + seed);
            id[31] = (byte) ((id[31] & 0xf0) | shard);
            return new ClaimLeafV1(Hash32.of(id), world.vaultId(), ClaimKind.USER_WITHDRAWAL,
                    AssetValue.single(TOKEN, BigInteger.valueOf(500 + seed)), BigInteger.valueOf(1_500_000),
                    world.keyWallet(filled(28, 0x80 + seed)), 100 + seed, NOW_MS - 2 * DAY);
        }

        /** A deposit-shaped output at the vault smart wallet, refundable to the refund key's smart wallet. */
        ResolvedOutput deposit(int seed, TreeMap<AssetId, BigInteger> assets) {
            ProgrammableDepositDatumV1 datum = new ProgrammableDepositDatumV1(filled(28, 0xb5),
                    world.keyWallet(REFUND_KEY), REFUND_KEY, outpoint(0x30, seed).txId(), 0, seed);
            return world.add(new ResolvedOutput(outpoint(0x31, seed), world.vaultWallet(),
                    BigInteger.valueOf(3_000_000), assets, Optional.of(datum.encode()), Optional.empty()));
        }

        /** The record admission writes for {@code deposit}, keyed by its origin-keyed {@code DepositId}. */
        DepositRecordV1 record(ResolvedOutput deposit, DepositRecordV1.Status status) {
            ProgrammableDepositDatumV1 datum = ProgrammableDepositDatumV1.depositShaped(deposit.inlineDatum()
                    .orElseThrow(), world.plb, 0).orElseThrow();
            Hash32 id = datum.depositId(world.vaultId());
            boolean credited = status == DepositRecordV1.Status.CREDITED;
            BigInteger quantity = deposit.quantityOf(TOKEN);
            return new DepositRecordV1(id, world.vaultId(), deposit.outpoint().txId(), deposit.outpoint().index(),
                    NOW_SLOT - 10_000, 900, VaultOutputShape.DEPOSIT, status, credited ? DepositAdmission.Reason.NONE
                    : DepositAdmission.Reason.UNKNOWN_ACTION, filled(28, 0xb5), quantity, deposit.lovelace(), 0,
                    Hash32.of(filled(32, 0x5e)), credited ? quantity : BigInteger.ZERO,
                    credited ? deposit.lovelace() : BigInteger.ZERO);
        }

        void evaluate(Transaction tx, byte[] cbor, List<ResolvedOutput> resolved) throws Exception {
            world.evaluate(new ProgrammableVaultTxAssembler.Assembled(tx, cbor, null, resolved, null, null, null,
                    Map.of()));
            PayoutWorld.assertBalanced(tx, resolved);
        }
    }

    private static byte[] claimKey(ClaimLeafV1 leaf) {
        return cat(PayoutWorld.CLAIM_PREFIX, leaf.claimId().bytes());
    }

    private static byte[] exitKey(ProgrammableWorld world, byte[] holder) {
        return cat(cat(ProgrammableWorld.EXIT_PREFIX, world.vaultId().bytes()), holder);
    }
}
