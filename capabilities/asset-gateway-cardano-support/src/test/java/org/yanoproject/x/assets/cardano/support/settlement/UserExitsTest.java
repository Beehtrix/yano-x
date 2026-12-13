package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A_ID;

/**
 * The user's trustless way out (ADR-059 D9, ADR-065 D16): each {@link UserExits} transaction built from L1 outputs
 * and state proofs alone and evaluated against the applied open-vault scripts, and each precondition refused before
 * anything is built.
 */
class UserExitsTest {
    private static final ProtocolParams PP = PayoutWorld.PARAMS;
    private static final byte[] HOLDER = "alice".getBytes(StandardCharsets.US_ASCII);

    // ------------------------------------------------------------------ exit-claim (NORMAL)

    @Test
    void aMaturedReservedClaimExitsPermissionlesslyUnderTheAnchorOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) maturedClaimExits(backend);
    }

    private static void maturedClaimExits(OpenVaultBackend backend) throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(backend);
        int shard = 5;
        ClaimLeafV1 leaf = world.claim(LANE_A, shard, 1);
        world.anchor(List.of(leaf), 1_001);

        PayoutTxBuilder.Built exit = UserExits.exitClaim(world.payoutContext(world.laneA, shard), leaf,
                ClaimStatus.RESERVED, world.anchorHeight, anchored(world), world.mirrors[shard], PayoutWorld.NOW_MS,
                world.evaluator());

        world.evaluate(exit.transaction(), exit.cbor(), exit.resolvedInputs());
        assertThat(exit.claimIds()).containsExactly(leaf.claimId());
        assertThat(exit.transaction().getBody().getRequiredSigners()).isNullOrEmpty();
    }

    @Test
    void aCreditOnlyLaneWithdrawalExitsToo() throws Exception {
        // A lane claim may carry lovelace only (its min-ADA credit, 059-D11): its lane is the leaf's vault id, which
        // the caller resolves through the registry, never from the value.
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ClaimLeafV1 template = world.claim(LANE_A, 7, 9);
        ClaimLeafV1 creditOnly = new ClaimLeafV1(template.claimId(), LANE_A_ID, ClaimKind.USER_WITHDRAWAL,
                AssetValue.EMPTY, BigInteger.valueOf(1_500_000), template.recipient(), template.reservedHeight(),
                template.reservedAtMs());
        world.anchor(List.of(creditOnly), 1_001);

        PayoutTxBuilder.Built exit = UserExits.exitClaim(world.payoutContext(world.laneA, 7), creditOnly,
                ClaimStatus.RESERVED, world.anchorHeight, anchored(world), world.mirrors[7], PayoutWorld.NOW_MS,
                world.evaluator());

        world.evaluate(exit.transaction(), exit.cbor(), exit.resolvedInputs());
        assertThat(exit.transaction().getBody().getOutputs().getFirst().getValue().getMultiAssets()).isNullOrEmpty();
    }

    @Test
    void exitClaimRefusesEveryUnmetPreconditionBeforeBuilding() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 5;
        ClaimLeafV1 matured = world.claim(LANE_A, shard, 1);
        ClaimLeafV1 fresh = new ClaimLeafV1(world.claim(LANE_A, shard, 2).claimId(), LANE_A_ID,
                ClaimKind.USER_WITHDRAWAL, AssetValue.single(LANE_A, BigInteger.valueOf(7)),
                BigInteger.valueOf(1_500_000), matured.recipient(), 100, PayoutWorld.NOW_MS - PayoutWorld.HOUR);
        ClaimLeafV1 late = new ClaimLeafV1(world.claim(LANE_A, shard, 3).claimId(), LANE_A_ID,
                ClaimKind.USER_WITHDRAWAL, AssetValue.single(LANE_A, BigInteger.valueOf(7)),
                BigInteger.valueOf(1_500_000), matured.recipient(), 5_000, matured.reservedAtMs());
        world.anchor(List.of(matured, fresh, late), 1_001);
        PayoutTxBuilder.Context context = world.payoutContext(world.laneA, shard);

        assertThatThrownBy(() -> UserExits.exitClaim(context, fresh, ClaimStatus.RESERVED, world.anchorHeight,
                anchored(world), world.mirrors[shard], PayoutWorld.NOW_MS, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit delay").hasMessageContaining("1440");
        assertThatThrownBy(() -> UserExits.exitClaim(context, late, ClaimStatus.RESERVED, world.anchorHeight,
                anchored(world), world.mirrors[shard], PayoutWorld.NOW_MS, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not anchored yet");
        assertThatThrownBy(() -> UserExits.exitClaim(context, matured, ClaimStatus.PAID, world.anchorHeight,
                anchored(world), world.mirrors[shard], PayoutWorld.NOW_MS, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("PAID");
        assertThatThrownBy(() -> UserExits.exitClaim(context, matured, ClaimStatus.RESERVED, world.anchorHeight,
                key -> Optional.empty(), world.mirrors[shard], PayoutWorld.NOW_MS, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("ask another node");
        assertThatThrownBy(() -> UserExits.exitClaim(world.payoutContext(world.laneB, shard), matured,
                ClaimStatus.RESERVED, world.anchorHeight, anchored(world), world.mirrors[shard], PayoutWorld.NOW_MS,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("belongs to vault");
        ShardMirror paid = ShardMirror.of(shard, List.of(matured.claimId()));
        assertThatThrownBy(() -> UserExits.exitClaim(context, matured, ClaimStatus.RESERVED, world.anchorHeight,
                anchored(world), paid, PayoutWorld.NOW_MS, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("already paid on L1");
    }

    // ------------------------------------------------------------------ exit mode

    @Test
    void inExitModeEveryWayOutIsBuiltFromTheFrozenRootAndPassesTheScriptsOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) exitModeWaysOut(backend);
    }

    /**
     * ADR-066 D8 (Fable M9): an open vault whose ledger is the composite component {@code payments} is its own script,
     * applied with the component's key parameters; in exit mode the lane claim Exit, the uncredited refund and the
     * balance exit are proved at the component's physical keys and pass that script on both backends.
     */
    @Test
    void aCompositeComponentsOpenVaultHasEveryWayOutOnBothBackends() throws Exception {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            assertThat(new OpenVaultWorld(backend, layout).vaultHash)
                    .isNotEqualTo(new OpenVaultWorld(backend).vaultHash);
            exitModeWaysOut(backend, layout);
        }
    }

    private static void exitModeWaysOut(OpenVaultBackend backend) throws Exception {
        exitModeWaysOut(backend, ProofKeyLayout.standalone());
    }

    private static void exitModeWaysOut(OpenVaultBackend backend, ProofKeyLayout layout) throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(backend, layout);
        int claimShard = 6;
        ClaimLeafV1 reserved = world.claim(LANE_A, claimShard, 4);
        ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
        world.put(world.record(held, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.PENDING_LISTING));
        ResolvedOutput unrecorded = world.deposit(OpenVaultWorld.UNLISTED, 9, 3_000_000);
        ExitLeafV1 leaf = new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        world.state.put(exitKey(layout, HOLDER), leaf.encode());
        world.anchor(List.of(reserved), 1_001);
        world.enterExitMode();
        UserExits.Mode mode = UserExits.mode(world.exitMode);
        assertThat(mode.exit()).isTrue();
        assertThat(mode.frozenHeight()).isEqualTo(world.anchorHeight);
        assertThat(mode.frozenRoot()).isEqualTo(world.state.root());
        StateProof.Source frozen = key -> Optional.of(world.state.proof(key));

        // exit-claim of a claim reserved at the freeze: proved under the frozen root, no live anchor referenced.
        PayoutTxBuilder.Context exitContext = new PayoutTxBuilder.Context(world.laneA, world.custody,
                world.shards[claimShard], world.exitMode, world.exitMode, List.of(world.vaultRef, world.shardRef),
                new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, PP, 8);
        PayoutTxBuilder.Built claimExit = UserExits.exitClaim(exitContext, reserved, ClaimStatus.RESERVED, 0, frozen,
                world.mirrors[claimShard], PayoutWorld.NOW_MS, world.evaluator());
        world.evaluate(claimExit.transaction(), claimExit.cbor(), claimExit.resolvedInputs());
        assertThat(claimExit.transaction().getBody().getReferenceInputs())
                .noneMatch(ref -> ref.getTransactionId().equals(world.anchor.outpoint().txId().hex()));

        // refund-uncredited of a held deposit, refund-absent of one that was never recorded.
        OpenVaultTxBuilder.Built uncredited = UserExits.refundUncredited(world.openContext(PP), held, frozen,
                world.evaluator());
        world.evaluate(uncredited.transaction(), uncredited.cbor(), uncredited.resolvedInputs());
        byte[] absentKey = OpenVaultTxBuilder.depositKey(world.pins, unrecorded);
        OpenVaultTxBuilder.Built absent = UserExits.refundAbsent(world.openContext(PP), unrecorded,
                Optional.of(world.state.absence(absentKey)), world.evaluator());
        world.evaluate(absent.transaction(), absent.cbor(), absent.resolvedInputs());
        assertThat(absent.requiredSigners()).singleElement().isEqualTo(OpenVaultWorld.REFUND_KEY);

        // balance-exit of the holder's lane A leaf, signed by its holder key.
        int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
        OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                OpenVaultWorld.HOLDER_KEY, PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY),
                world.custody, world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator());
        world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        assertThat(LaneContinuationV1.decode(OpenVaultWorld.datum(balance.transaction().getBody().getOutputs().get(1))))
                .contains(new LaneContinuationV1(LANE_A_ID, List.of(GatewayIds.escapeNullifier(LANE_A_ID, HOLDER))));
    }

    @Test
    void theExitModeWaysOutRefuseEveryUnmetPrecondition() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
        world.put(world.record(held, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.PENDING_LISTING));
        ExitLeafV1 leaf = new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        world.state.put(exitKey(HOLDER), leaf.encode());
        world.reanchor(1_001);
        StateProof.Source proofs = key -> Optional.of(world.state.proof(key));
        int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
        byte[] recipient = PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY);

        // NORMAL: none of the exit-mode ways out is available.
        assertThatThrownBy(() -> UserExits.refundUncredited(world.openContext(PP), held, proofs, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit mode");
        assertThatThrownBy(() -> UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                OpenVaultWorld.HOLDER_KEY, recipient, world.custody, world.shards[shard], world.mirrors[shard], proofs,
                8, world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit mode");
        assertThatThrownBy(() -> UserExits.frozenProofs(UserExits.mode(world.exitMode),
                (height, key) -> Optional.empty()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("no frozen root");

        world.enterExitMode();
        // Another key cannot take the holder's balance; a node without the proof is named, not trusted.
        assertThatThrownBy(() -> UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                PayoutWorld.filled(28, 0x01), recipient, world.custody, world.shards[shard], world.mirrors[shard],
                proofs, 8, world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("holder key");
        assertThatThrownBy(() -> UserExits.balanceExit(world.openContext(PP), LANE_A, "bob".getBytes(
                StandardCharsets.US_ASCII), OpenVaultWorld.HOLDER_KEY, recipient, world.custody, world.shards[shard],
                world.mirrors[shard], key -> Optional.empty(), 8, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("ask another node");
        // A recorded deposit has no absence proof; an absence proof of another key is refused.
        assertThatThrownBy(() -> UserExits.refundAbsent(world.openContext(PP), held, Optional.empty(),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("refund-uncredited");
        ResolvedOutput other = world.deposit(OpenVaultWorld.UNLISTED, 3, 3_000_000);
        var wrongKey = world.state.absence(OpenVaultTxBuilder.depositKey(world.pins, other));
        assertThatThrownBy(() -> UserExits.refundAbsent(world.openContext(PP), held, Optional.of(wrongKey),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("not of this deposit");
        assertThatThrownBy(() -> UserExits.refundUncredited(world.openContext(PP), held, key -> Optional.empty(),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("refund-absent");
    }

    // ------------------------------------------------------------------ accept-proved

    /**
     * A permissionless proved Accept in exit mode turns a CREDITED but unaccepted deposit into lane custody, from the
     * frozen root alone, so a balance exit that needs it is not short of custody with the operators offline.
     */
    @Test
    void aProvedAcceptInExitModeBacksABalanceExitOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            OpenVaultWorld world = new OpenVaultWorld(backend);
            ResolvedOutput deposit = world.deposit(LANE_A, 500, 3_000_000);
            world.put(world.record(deposit, 900, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE));
            ExitLeafV1 leaf = new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID, BigInteger.valueOf(400),
                    BigInteger.valueOf(1_500_000));
            world.state.put(exitKey(HOLDER), leaf.encode());
            world.reanchor(1_001);
            world.enterExitMode();
            StateProof.Source frozen = key -> Optional.of(world.state.proof(key));
            // Lane A's only accepted custody is its floor top-up: the 400 must come from the deposit.
            world.custody.removeIf(out -> out.quantityOf(LANE_A).signum() > 0);
            AcceptTxBuilder.Context context = new AcceptTxBuilder.Context(world.laneA, null, world.exitMode,
                    List.of(world.vaultRef), new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS),
                    PayoutWorld.NOW_SLOT, PayoutWorld.NOW_SLOT + 600, PP);

            AcceptTxBuilder.Built accept = UserExits.acceptProved(context, List.of(deposit), frozen,
                    world.evaluator());

            world.evaluate(accept.transaction(), accept.cbor(), accept.resolvedInputs());
            assertThat(accept.requiredSigners()).isEmpty();
            world.utxos.remove(deposit.outpoint());
            world.custody.add(world.add(accept.continuation()));
            int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
            OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                    OpenVaultWorld.HOLDER_KEY, PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY),
                    world.custody, world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator());
            world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        }
    }

    @Test
    void acceptProvedRefusesWhatItCannotProve() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ResolvedOutput uncredited = world.deposit(LANE_A, 500, 3_000_000);
        ResolvedOutput otherLane = world.deposit(OpenVaultWorld.LANE_B, 5, 3_000_000);
        world.reanchor(1_001);
        world.enterExitMode();
        StateProof.Source frozen = key -> Optional.empty();
        AcceptTxBuilder.Context exit = new AcceptTxBuilder.Context(world.laneA, null, world.exitMode,
                List.of(world.vaultRef), new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS),
                PayoutWorld.NOW_SLOT, PayoutWorld.NOW_SLOT + 600, PP);
        assertThatThrownBy(() -> UserExits.acceptProved(exit, List.of(uncredited), frozen, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("refund it instead");
        assertThatThrownBy(() -> UserExits.acceptProved(exit, List.of(otherLane), frozen, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not an unaccepted deposit");
        assertThatThrownBy(() -> UserExits.acceptProved(world.acceptContext(world.laneA, PP), List.of(uncredited),
                frozen, world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("references no anchor");
    }

    // ------------------------------------------------------------------ consolidate (R6)

    /**
     * Fragmented lane custody: a balance exit needing more inputs than its cap is refused with a pointer to
     * consolidate; the permissionless Consolidate merges the fragments, and the balance exit then fits.
     */
    @Test
    void fragmentedCustodyIsConsolidatedThenExitedOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            OpenVaultWorld world = new OpenVaultWorld(backend);
            world.state.put(exitKey(HOLDER), new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID,
                    BigInteger.valueOf(250), BigInteger.valueOf(1_500_000)).encode());
            world.reanchor(1_001);
            world.enterExitMode();
            world.custody.removeIf(out -> out.quantityOf(LANE_A).signum() > 0);
            for (int i = 0; i < 6; i++) {
                world.custody.add(world.add(new ResolvedOutput(PayoutWorld.outpoint(0x6f, i), world.pins.address(),
                        BigInteger.valueOf(2_000_000), PayoutWorld.assets(LANE_A, 60),
                        Optional.of(new LaneContinuationV1(LANE_A_ID, List.of()).encode()), Optional.empty())));
            }
            StateProof.Source frozen = key -> Optional.of(world.state.proof(key));
            int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
            byte[] recipient = PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY);
            assertThatThrownBy(() -> UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                    OpenVaultWorld.HOLDER_KEY, recipient, world.custody, world.shards[shard], world.mirrors[shard],
                    frozen, 2, world.evaluator())).isInstanceOf(UserExits.Refused.class)
                    .hasMessageContaining("consolidate");

            OpenVaultTxBuilder.Built merged = UserExits.consolidate(world.openContext(PP), LANE_A, world.custody, 6,
                    world.evaluator());
            world.evaluate(merged.transaction(), merged.cbor(), merged.resolvedInputs());
            assertThat(merged.requiredSigners()).isEmpty();
            var out = merged.transaction().getBody().getOutputs().getFirst();
            world.custody.removeIf(old -> merged.resolvedInputs().stream()
                    .anyMatch(in -> in.outpoint().equals(old.outpoint())));
            world.custody.add(world.add(new ResolvedOutput(new ResolvedOutput.Outpoint(merged.txId(), 0),
                    SettleBodyCheck.addressBytes(out), out.getValue().getCoin(),
                    new TreeMap<>(SettleBodyCheck.assets(out)), Optional.of(OpenVaultWorld.datum(out)),
                    Optional.empty())));

            OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                    OpenVaultWorld.HOLDER_KEY, recipient, world.custody, world.shards[shard], world.mirrors[shard],
                    frozen, 2, world.evaluator());
            world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        }
    }

    /**
     * Codex 4: Conway withdraws a reward account whole, so a delegated EXIT action must withdraw the exit delegate's
     * full live balance (e.g. a returned governance deposit). With a positive balance each delegated action withdraws
     * exactly it, balances with it in the change, and passes the scripts on both backends.
     */
    @Test
    void delegatedExitActionsWithdrawTheDelegatesWholePositiveBalanceOnBothBackends() throws Exception {
        BigInteger reward = BigInteger.valueOf(2_500_000);
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            OpenVaultWorld world = new OpenVaultWorld(backend);
            ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
            world.put(world.record(held, 900, DepositRecordV1.Status.UNCREDITED,
                    DepositAdmission.Reason.PENDING_LISTING));
            world.state.put(exitKey(HOLDER), new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID,
                    BigInteger.valueOf(250), BigInteger.valueOf(1_500_000)).encode());
            world.reanchor(1_001);
            world.enterExitMode();
            StateProof.Source frozen = key -> Optional.of(world.state.proof(key));
            int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
            List<OpenVaultTxBuilder.Built> built = List.of(
                    UserExits.balanceExit(world.openContext(PP, reward), LANE_A, HOLDER, OpenVaultWorld.HOLDER_KEY,
                            PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY), world.custody,
                            world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator()),
                    UserExits.consolidate(world.openContext(PP, reward), LANE_A, world.custody, 8,
                            world.evaluator()),
                    UserExits.refundUncredited(world.openContext(PP, reward), held, frozen, world.evaluator()));
            for (OpenVaultTxBuilder.Built tx : built) {
                world.evaluate(tx.transaction(), tx.cbor(), tx.resolvedInputs());
                assertThat(tx.transaction().getBody().getWithdrawals()).singleElement()
                        .satisfies(withdrawal -> assertThat(withdrawal.getCoin()).isEqualTo(reward));
            }
        }
    }

    @Test
    void consolidateRunsInExitModeOnlyAndNeedsTwoOutputs() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        world.reanchor(1_001);
        assertThatThrownBy(() -> UserExits.consolidate(world.openContext(PP), LANE_A, world.custody, 6,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit mode");
        world.enterExitMode();
        assertThatThrownBy(() -> UserExits.consolidate(world.openContext(PP), LANE_A, world.custody, 1,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("at least two");
        List<ResolvedOutput> one = world.custody.stream().filter(out -> out.quantityOf(LANE_A).signum() > 0)
                .toList();
        assertThatThrownBy(() -> UserExits.consolidate(world.openContext(PP), OpenVaultWorld.LANE_B, one, 6,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("fewer than two");
    }

    // ------------------------------------------------------------------ owner rotation, recipients, snapshot checks

    /**
     * Codex 7: after ROTATE_OWNER the exit leaf stays at the stable account id but names the new holder key; the
     * holder id and the signing key are separate inputs, and only the proved leaf's holder key may sign.
     */
    @Test
    void aRotatedOwnerExitsTheStableAccountsLeafWithTheNewKey() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        byte[] rotatedKey = PayoutWorld.filled(28, 0xd7);
        world.state.put(exitKey(HOLDER), new ExitLeafV1(rotatedKey, LANE_A_ID, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000)).encode());
        world.reanchor(1_001);
        world.enterExitMode();
        StateProof.Source frozen = key -> Optional.of(world.state.proof(key));
        int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
        byte[] recipient = PayoutWorld.cat(new byte[] {0x60}, rotatedKey);

        OpenVaultTxBuilder.Built built = UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER, rotatedKey,
                recipient, world.custody, world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator());
        world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
        assertThat(built.requiredSigners()).singleElement().isEqualTo(rotatedKey);
        assertThatThrownBy(() -> UserExits.balanceExit(world.openContext(PP), LANE_A, HOLDER,
                OpenVaultWorld.HOLDER_KEY, recipient, world.custody, world.shards[shard], world.mirrors[shard],
                frozen, 8, world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("holder key");
    }

    /** Codex 8: a recipient pays a key by network and payment credential, whatever its stake part. */
    @Test
    void aRecipientPaysAKeyByNetworkAndPaymentCredential() {
        byte[] key = PayoutWorld.filled(28, 0x41);
        assertThat(UserExits.paysKey(PayoutWorld.cat(new byte[] {0x60}, key), key, 0)).isTrue();
        assertThat(UserExits.paysKey(PayoutWorld.cat(new byte[] {0x00}, key, PayoutWorld.filled(28, 0x99)), key, 0))
                .isTrue();
        assertThat(UserExits.paysKey(PayoutWorld.cat(new byte[] {0x61}, key), key, 0)).isFalse();
        assertThat(UserExits.paysKey(PayoutWorld.cat(new byte[] {0x70}, key), key, 0)).isFalse();
        assertThat(UserExits.paysKey(PayoutWorld.cat(new byte[] {0x60}, PayoutWorld.filled(28, 0x42)), key, 0))
                .isFalse();
        assertThat(UserExits.paysKey(new byte[] {0x60}, key, 0)).isFalse();
    }

    /** Codex 5, 9: a saved absence proof must be of the exact key under the exact root. */
    @Test
    void anAbsenceProofIsCheckedForItsKeyAndRoot() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        byte[] key = "ap/forced/missing".getBytes(StandardCharsets.US_ASCII);
        var absence = world.state.absence(key);
        assertThat(UserExits.provesAbsent(absence, key, world.state.root())).isTrue();
        assertThat(UserExits.provesAbsent(absence, "ap/forced/other".getBytes(StandardCharsets.US_ASCII),
                world.state.root())).isFalse();
        assertThat(UserExits.provesAbsent(absence, key, PayoutWorld.filled(32, 1))).isFalse();
    }

    private static StateProof.Source anchored(OpenVaultWorld world) {
        return key -> Optional.of(world.state.proof(key));
    }

    private static byte[] exitKey(ProofKeyLayout layout, byte[] holder) {
        return OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(layout.exitKeyPrefix(), LANE_A_ID.bytes()), holder);
    }

    private static byte[] exitKey(byte[] holder) {
        return OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(OpenVaultWorld.EXIT_PREFIX, LANE_A_ID.bytes()),
                holder);
    }
}
