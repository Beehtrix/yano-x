package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * One build per exit kind, end to end through the planner: the deployment comes from a manifest of a support-module
 * world (its compiled validators applied with real parameters), L1 is that world's outputs, proofs are its state
 * trie's (as node envelopes or a snapshot), funding is the wallet's CIP-30 output, and every script is evaluated by
 * the julc phase-2 evaluator inside the support builders before a transaction is returned.
 */
class BuildTest {
    static final byte[] FEE_KEY = Arrays.copyOfRange(FEE_ADDRESS, 1, 29);

    static ExitAction.Builder action(ExitAction.Kind kind) {
        return ExitAction.of(kind, null);
    }

    static void assertBuilt(ExitPlanner.Built built) throws Exception {
        assertThat(TransactionUtil.getTxHash(built.cbor())).isEqualTo(built.txId().hex());
        Transaction tx = Transaction.deserialize(built.cbor());
        assertThat(tx.getWitnessSet().getVkeyWitnesses()).isNullOrEmpty();
        assertThat(built.fee()).isEqualTo(tx.getBody().getFee()).isPositive();
        assertThat(built.ttlSlot()).isGreaterThan(built.validFromSlot());
        built.expected().ifPresent(expected -> assertThat(tx.getBody().getOutputs())
                .anyMatch(out -> ExitPlanner.pays(out, expected)));
    }

    /** {@code built.inputTxs} is the source of each distinct non-wallet body input's transaction, by tx id. */
    static void assertInputTxs(ExitPlanner.Built built, ExitPlanner.Wallet wallet) throws Exception {
        List<ResolvedOutput.Outpoint> own = wallet.utxos().stream().map(Cip30Utxo::outpoint).toList();
        List<String> expected = Transaction.deserialize(built.cbor()).getBody().getInputs().stream()
                .map(in -> new ResolvedOutput.Outpoint(Hash32.ofHex(in.getTransactionId()), in.getIndex()))
                .filter(outpoint -> !own.contains(outpoint)).map(ResolvedOutput.Outpoint::txId).distinct().sorted()
                .map(id -> Codec.hex(TestChain.sourceCbor(id))).toList();
        assertThat(built.inputTxs().stream().map(Codec::hex).toList()).isEqualTo(expected);
    }

    @Test
    void anOpenLaneClaimExitsUnderTheLiveAnchorFromASnapshotAlone() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        ClaimLeafV1 leaf = o.claim(LANE_A, 5, 1);
        o.anchor(List.of(leaf), 1_001);
        Deployment deployment = TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE);
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        ExitPlanner planner = TestChain.planner(deployment, l1);
        byte[] claimKey = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(o, 1_001, "ANCHORED", List.of(claimKey, STATUS_KEY),
                Map.of(leaf.claimId().hex(), Codec.unit(LANE_A))));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(o), new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertBuilt(built);
        assertInputTxs(built, TestChain.wallet(o));
        assertThat(built.inputTxs()).as("custody and shard inputs").isNotEmpty();
        assertThat(l1.evaluated).as("phase-2 evaluations").isPositive();
        assertThat(built.requiredSigners()).isEmpty();
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(leaf.recipient());
        assertThat(built.expected().get().assets()).containsEntry(LANE_A, BigInteger.valueOf(1_001));
        assertThat(built.summary().path("mode").asText()).isEqualTo("NORMAL");
    }

    @Test
    void aDedicatedClaimExitsAgainstTheFrozenRootWithNodeProofs() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(6, 4);
        d.anchor(List.of(leaf), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "EXIT", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes())), Map.of(leaf.claimId().hex(), "vault:0")));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(d), new Proofs(Optional.of(snapshot), new TestChain.FakeNodes(d)));

        assertBuilt(built);
        assertThat(built.summary().path("mode").asText()).isEqualTo("EXIT");
        assertThat(built.expected().orElseThrow().assets()).containsEntry(TOKEN, BigInteger.valueOf(1_004));
    }

    @Test
    void aDedicatedBalanceLeavesInExitModeToTheBrowsersRecipient() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        d.put(Codec.concat(EXIT_PREFIX, d.pins().vaultId().bytes(), account), new ExitLeafV1(FEE_KEY,
                d.pins().vaultId(), BigInteger.valueOf(700), BigInteger.valueOf(1_500_000)).encode());
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Deployment.Target target = planner.deployment().targets().getFirst();

        ExitPlanner.Built built = planner.build(ExitAction.of(ExitAction.Kind.BALANCE_EXIT, target)
                .holder(Codec.hex(account), Codec.hex(FEE_KEY), Codec.hex(FEE_ADDRESS)).build(), TestChain.wallet(d),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(d)));

        assertBuilt(built);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(FEE_KEY);
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(FEE_ADDRESS);
        assertThat(built.expected().get().assets()).containsEntry(TOKEN, BigInteger.valueOf(700));
        assertThat(built.expected().get().lovelace()).isEqualTo(BigInteger.valueOf(1_500_000));
    }

    @Test
    void anOpenLaneBalanceLeavesInExitModeThroughTheExitDelegate() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        Hash32 lane = o.pins().laneId(LANE_A);
        o.put(Codec.concat(EXIT_PREFIX, lane.bytes(), account), new ExitLeafV1(FEE_KEY, lane, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000)).encode());
        o.anchor(List.of(), 1_001);
        o.enterExitMode();
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        l1.rewards.put(Codec.hex(Codec.scriptReward(o.pins().open().exitDelegateHash(), 0)), BigInteger.ZERO);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), l1);

        ExitPlanner.Built built = planner.build(ExitAction.of(ExitAction.Kind.BALANCE_EXIT,
                planner.deployment().lane(LANE_A).orElseThrow()).holder(Codec.hex(account), Codec.hex(FEE_KEY),
                Codec.hex(FEE_ADDRESS)).build(), TestChain.wallet(o),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(o)));

        assertBuilt(built);
        assertThat(built.expected().orElseThrow().assets()).containsEntry(LANE_A, BigInteger.valueOf(250));
    }

    @Test
    void aCip113TokenClaimExitsUnderTheLiveAnchorToItsSmartWalletAtOutputZero() throws Exception {
        ExitAppFixtures.Cip113 c = new ExitAppFixtures.Cip113();
        ClaimLeafV1 leaf = c.claim(5, 1, FEE_KEY);
        c.anchor(List.of(leaf), 1_001);
        TestChain.FakeL1 l1 = new TestChain.FakeL1(c);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.cip113Manifest(c),
                Deployment.EscapeScripts.NONE), l1);
        byte[] claimKey = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(c, 1_001, "ANCHORED", List.of(claimKey, STATUS_KEY),
                Map.of(leaf.claimId().hex(), "vault:1")));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(c), new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertBuilt(built);
        assertThat(l1.evaluated).as("phase-2 evaluations").isPositive();
        assertThat(built.requiredSigners()).isEmpty();
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(c.keyWallet(FEE_KEY));
        assertThat(built.expected().get().assets()).containsEntry(TOKEN, BigInteger.valueOf(501));
        Transaction tx = Transaction.deserialize(built.cbor());
        assertThat(ExitPlanner.pays(tx.getBody().getOutputs().getFirst(), built.expected().get())).isTrue();
        assertThat(built.summary().path("vault").path("kind").asText()).isEqualTo("CIP113");
    }

    @Test
    void aCip113BalanceLeavesInExitModeToTheHoldersSmartWalletAtOutputZero() throws Exception {
        ExitAppFixtures.Cip113 c = new ExitAppFixtures.Cip113();
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        Hash32 vaultId = c.pins().vaultId();
        c.put(Codec.concat(EXIT_PREFIX, vaultId.bytes(), account), new ExitLeafV1(FEE_KEY, vaultId,
                BigInteger.valueOf(250), BigInteger.valueOf(1_500_000)).encode());
        c.anchor(List.of(), 1_001);
        c.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.cip113Manifest(c),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(c));
        Deployment.Target target = planner.deployment().targets().getFirst();
        byte[] smartWallet = c.keyWallet(FEE_KEY);

        ExitPlanner.Built built = planner.build(ExitAction.of(ExitAction.Kind.BALANCE_EXIT, target)
                .holder(Codec.hex(account), Codec.hex(FEE_KEY), Codec.hex(smartWallet)).build(), TestChain.wallet(c),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(c)));

        assertBuilt(built);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(FEE_KEY);
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(smartWallet);
        assertThat(built.expected().get().assets()).containsEntry(TOKEN, BigInteger.valueOf(250));
        Transaction tx = Transaction.deserialize(built.cbor());
        assertThat(ExitPlanner.pays(tx.getBody().getOutputs().getFirst(), built.expected().get())).isTrue();
        assertThat(built.summary().path("mode").asText()).isEqualTo("EXIT");
    }

    @Test
    void anUnregisteredExitDelegateRefusesTheOpenVaultsExitModeActions() {
        ExitAppFixtures.Open o = TestChain.open();
        o.anchor(List.of(), 1_001);
        o.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));
        assertThatThrownBy(() -> planner.build(ExitAction.of(ExitAction.Kind.CONSOLIDATE,
                planner.deployment().lane(LANE_A).orElseThrow()).build(), TestChain.wallet(o),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(o))))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("is not registered");
    }

    @Test
    void aDedicatedUncreditedDepositGoesBackWholeInExitMode() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ResolvedOutput deposit = d.deposit(4);
        d.uncredited(deposit);
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.REFUND_UNCREDITED)
                .outpoint(Codec.outpoint(deposit.outpoint())).build(), TestChain.wallet(d),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(d)));

        assertBuilt(built);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(REFUND_KEY);
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(Codec.enterpriseKey(REFUND_KEY, 0));
        assertThat(built.expected().get().assets()).isEqualTo(deposit.assets());
    }

    @Test
    void anUnrecordedOpenDepositGoesBackWithTheNodesAbsenceProof() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        ResolvedOutput deposit = o.deposit(LANE_A, 9, 3_000_000);
        o.anchor(List.of(), 1_001);
        o.enterExitMode();
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        l1.rewards.put(Codec.hex(Codec.scriptReward(o.pins().open().exitDelegateHash(), 0)), BigInteger.ZERO);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), l1);

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.REFUND_ABSENT)
                .outpoint(Codec.outpoint(deposit.outpoint())).build(), TestChain.wallet(o),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(o)));

        assertBuilt(built);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(o.refundKey());
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(o.refundAddress());
    }

    @Test
    void aReleasedOpenDepositGoesBackUnderTheLiveAnchor() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        ResolvedOutput deposit = o.deposit(LANE_A, 40, 3_000_000);
        o.record(deposit, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.RELEASED);
        o.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.REFUND_RELEASED)
                .outpoint(Codec.outpoint(deposit.outpoint())).build(), TestChain.wallet(o),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(o)));

        assertBuilt(built);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(o.refundKey());
    }

    @Test
    void aCreditedDepositIsAcceptedByProofAndCustodyIsConsolidatedInExitMode() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ResolvedOutput deposit = d.deposit(3);
        d.credit(List.of(deposit), 900, 950);
        TestChain.FakeL1 l1 = new TestChain.FakeL1(d);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), l1);
        Deployment.Target vault = planner.deployment().targets().getFirst();
        Proofs proofs = new Proofs(Optional.empty(), new TestChain.FakeNodes(d));

        ExitPlanner.Built accept = planner.build(ExitAction.of(ExitAction.Kind.ACCEPT_PROVED, vault).build(),
                TestChain.wallet(d), proofs);
        assertBuilt(accept);
        assertThat(accept.expected()).isEmpty();
        assertThat(accept.requiredSigners()).isEmpty();
        assertThat(accept.summary().path("deposits").asInt()).isEqualTo(1);

        d.enterExitMode();
        ExitPlanner.Built merged = planner.build(ExitAction.of(ExitAction.Kind.CONSOLIDATE, vault).maxInputs(2)
                .build(), TestChain.wallet(d), proofs);
        assertBuilt(merged);
        assertThat(merged.summary().path("merged").asInt()).isEqualTo(2);
    }

    @Test
    void aStaleAnchorEntersExitModeWithThePinnedReferenceScript() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        o.reanchor(1_001, NOW_MS - 80 * HOUR);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.ENTER_EXIT_MODE).trigger("stale", null)
                .build(), TestChain.wallet(o), new Proofs(Optional.empty(), Nodes.NONE));

        assertBuilt(built);
        assertThat(built.summary().path("frozenHeight").asLong()).isEqualTo(1_001);
        assertThat(built.requiredSigners()).isEmpty();
    }

    @Test
    void aFreshAnchorRefusesTheStaleTriggerWithTheTimeItWouldHold() {
        ExitAppFixtures.Open o = TestChain.open();
        o.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));
        assertThatThrownBy(() -> planner.build(action(ExitAction.Kind.ENTER_EXIT_MODE).trigger("stale", null)
                .build(), TestChain.wallet(o), new Proofs(Optional.empty(), Nodes.NONE)))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("becomes stale at");
    }

    @Test
    void aForcedWithdrawalIsMintedFromTheRequestersOwnOutputs() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        o.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, INBOX_HASH),
                new Deployment.EscapeScripts(Optional.empty(), Optional.of(INBOX_SCRIPT))), new TestChain.FakeL1(o));
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        ExitAction withdraw = ExitAction.of(ExitAction.Kind.FORCED_WITHDRAW, null).withdraw(Codec.hex(account),
                o.pins().laneId(LANE_A).hex(), "40", Codec.hex(FEE_ADDRESS), Codec.hex(FEE_KEY)).build();

        ExitPlanner.Built built = planner.build(withdraw, TestChain.wallet(o), new Proofs(Optional.empty(),
                Nodes.NONE));

        assertBuilt(built);
        assertThat(built.inputTxs()).as("a posting spends wallet funding only").isEmpty();
        assertThat(built.summary().path("lockedLovelace").asText()).matches("[1-9][0-9]*");
        Transaction tx = Transaction.deserialize(built.cbor());
        assertThat(tx.getBody().getMint()).singleElement()
                .satisfies(mint -> assertThat(mint.getPolicyId()).isEqualTo(Codec.hex(INBOX_HASH)));

        // Another key's request cannot be funded from this wallet: it holds nothing at that key.
        ExitAction foreign = ExitAction.of(ExitAction.Kind.FORCED_WITHDRAW, null).withdraw(Codec.hex(account),
                o.pins().laneId(LANE_A).hex(), "ALL", Codec.hex(FEE_ADDRESS), Codec.hex(filled(28, 0x44))).build();
        assertThatThrownBy(() -> planner.build(foreign, TestChain.wallet(o), new Proofs(Optional.empty(),
                Nodes.NONE))).isInstanceOf(UserExits.Refused.class).hasMessageContaining("at the requester key");
    }

    @Test
    void aForcedRequestIsBurnedInExitModeAndItsLovelaceReturnsToTheRequester() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        ForcedRequests.Request request = ForcedRequests.Request.withdrawal(account, o.pins().laneId(LANE_A),
                Optional.empty(), FEE_ADDRESS, FEE_KEY);
        Hash32 requestId = Hash32.of(filled(32, 0x5d));
        TreeMap<AssetId, BigInteger> token = new TreeMap<>(Map.of(AssetId.of(INBOX_HASH, requestId.bytes()),
                BigInteger.ONE));
        o.add(new ResolvedOutput(outpoint(0x5e, 0), Codec.enterpriseScript(INBOX_HASH, 0),
                BigInteger.valueOf(3_000_000), token, Optional.of(ExitAppFixtures.forcedDatum(request,
                NOW_MS - DAY)), Optional.empty()));
        o.anchor(List.of(), 1_001);
        o.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, INBOX_HASH),
                new Deployment.EscapeScripts(Optional.empty(), Optional.of(INBOX_SCRIPT))), new TestChain.FakeL1(o));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.FORCED_BURN).requestId(requestId.hex())
                .build(), TestChain.wallet(o), new Proofs(Optional.empty(), Nodes.NONE));

        assertBuilt(built);
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(Codec.enterpriseKey(FEE_KEY, 0));
        assertThat(built.expected().get().lovelace()).isGreaterThanOrEqualTo(BigInteger.valueOf(3_000_000));
        assertThat(built.summary().path("path").asText()).isEqualTo("EXIT_MODE");
    }

    // ------------------------------------------------------------------ refusals with a plain reason

    @Test
    void aClaimExitsFromItsSavedProofWhenTheSnapshotHasNoClaimsIndex() throws Exception {
        ExitAppFixtures.Open o = TestChain.open();
        ClaimLeafV1 leaf = o.claim(LANE_A, 5, 1);
        o.anchor(List.of(leaf), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));
        var file = TestChain.snapshot(o, 1_001, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes()), STATUS_KEY), Map.of());
        file.remove("claims");
        Proofs proofs = new Proofs(Optional.of(Snapshot.parse(file)), Nodes.NONE);

        assertThat(planner.claimView(leaf.claimId(), proofs).target().asset()).isEqualTo(LANE_A);
        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(o), proofs);

        assertBuilt(built);
        assertThat(built.expected().orElseThrow().payTo()).isEqualTo(leaf.recipient());
        assertThat(built.expected().get().assets()).containsEntry(LANE_A, BigInteger.valueOf(1_001));

        Hash32 unsaved = Hash32.of(filled(32, 0x3d));
        assertThatThrownBy(() -> planner.claimView(unsaved, proofs)).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("no node is configured");
    }

    /**
     * An index-less snapshot whose saved claim leaf is damaged does not hide the node's claim: with a node the build
     * reads the node's committed claim and proofs; with none it is refused as before.
     */
    @Test
    void aDamagedIndexLessSavedLeafFallsBackToTheNodesClaim() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(6, 4);
        ClaimLeafV1 other = d.claim(7, 2);
        d.anchor(List.of(leaf, other), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        byte[] claimKey = Codec.concat(CLAIM_PREFIX, leaf.claimId().bytes());
        TestChain.FakeNodes envelopes = new TestChain.FakeNodes(d);
        Nodes node = new Nodes() {
            @Override
            public boolean configured() {
                return true;
            }

            @Override
            public Optional<JsonNode> proof(long height, byte[] key) {
                return envelopes.proof(height, key);
            }

            @Override
            public Optional<byte[]> query(String path, byte[] params) {
                if (!path.equals(SettlementQueries.CLAIM) || !Arrays.equals(params, leaf.claimId().bytes())) {
                    return Optional.empty();
                }
                return Optional.of(SettlementQueries.encodeClaim(Optional.of(leaf.encode()), Optional.of(
                        SettlementRecords.ClaimStatusV1.reserved(leaf.claimId(), 1_000).encode())));
            }

            @Override
            public Optional<JsonNode> plugin(String path) {
                return Optional.empty();
            }
        };
        for (String damage : List.of("00", Codec.hex(other.encode()))) {
            var file = TestChain.snapshot(d, 1_001, "ANCHORED", List.of(claimKey, STATUS_KEY), Map.of());
            file.remove("claims");
            ((ObjectNode) file.path("proofs").path(Codec.hex(claimKey)))
                    .put("valueHex", damage);
            Snapshot snapshot = Snapshot.parse(file);

            ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                    .build(), TestChain.wallet(d), new Proofs(Optional.of(snapshot), node));
            assertBuilt(built);
            assertThat(built.expected().orElseThrow().payTo()).isEqualTo(leaf.recipient());
            assertThat(built.expected().get().assets()).containsEntry(TOKEN, BigInteger.valueOf(1_004));

            assertThatThrownBy(() -> planner.claimView(leaf.claimId(), new Proofs(Optional.of(snapshot),
                    Nodes.NONE))).isInstanceOf(UserExits.Refused.class)
                    .hasMessageContaining(damage.equals("00") ? "does not decode" : "holds another claim");
        }
    }

    @Test
    void aBuildWhoseInputSourceTheL1ApiDoesNotServeGoesOutWithoutIt() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(6, 4);
        d.anchor(List.of(leaf), 1_001);
        TestChain.FakeL1 l1 = new TestChain.FakeL1(d);
        l1.servesCbor = false;
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), l1);
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes()), STATUS_KEY), Map.of(leaf.claimId().hex(), "vault:0")));

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(d), new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertThat(built.inputTxs()).as("the page warns instead").isEmpty();
        assertThat(l1.cborRequests).isNotEmpty().doesNotContain(d.fee().outpoint().txId());
    }

    @Test
    void aClaimWhoseDelayHasNotElapsedIsRefusedWithTheTime() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 template = d.claim(5, 2);
        ClaimLeafV1 fresh = new ClaimLeafV1(template.claimId(), template.vaultId(), template.kind(), template.value(),
                template.vaultLovelace(), template.recipient(), template.reservedHeight(), NOW_MS - HOUR);
        d.anchor(List.of(fresh), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(
                CLAIM_PREFIX, fresh.claimId().bytes()), STATUS_KEY), Map.of(fresh.claimId().hex(), "vault:0")));
        assertThatThrownBy(() -> planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(fresh.claimId().hex())
                .build(), TestChain.wallet(d), new Proofs(Optional.of(snapshot), Nodes.NONE)))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("exit delay");
    }

    @Test
    void aSnapshotOfAnotherRootWithNoNodeIsRefusedNamingBothHeights() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(5, 1);
        d.anchor(List.of(leaf), 1_001);
        Snapshot stale = Snapshot.parse(TestChain.snapshot(d, 999, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes())), Map.of(leaf.claimId().hex(), "vault:0")));
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        assertThatThrownBy(() -> planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex())
                .build(), TestChain.wallet(d), new Proofs(Optional.of(stale), Nodes.NONE)))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("the snapshot is of height 999")
                .hasMessageContaining("height 1001");
    }

    @Test
    void aWalletWithOnlyTokenOutputsIsToldToSendItselfPlainAda() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ResolvedOutput mixed = d.add(new ResolvedOutput(outpoint(0x5f, 0), FEE_ADDRESS, BigInteger.valueOf(9_000_000),
                new TreeMap<>(Map.of(TOKEN, BigInteger.TEN)), Optional.empty(), Optional.empty()));
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        ExitPlanner.Wallet wallet = new ExitPlanner.Wallet(List.of(Cip30Utxo.decode(TestChain.cip30(mixed))),
                FEE_ADDRESS);
        assertThatThrownBy(() -> planner.build(ExitAction.of(ExitAction.Kind.CONSOLIDATE,
                planner.deployment().targets().getFirst()).build(), wallet, new Proofs(Optional.empty(), Nodes.NONE)))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("send yourself plain ADA first");
    }

    @Test
    void aBalanceExitBeforeExitModeIsRefused() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        d.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        assertThatThrownBy(() -> planner.build(ExitAction.of(ExitAction.Kind.BALANCE_EXIT,
                planner.deployment().targets().getFirst()).holder(Codec.hex(account), Codec.hex(FEE_KEY),
                Codec.hex(FEE_ADDRESS)).build(), TestChain.wallet(d), new Proofs(Optional.empty(),
                new TestChain.FakeNodes(d)))).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("exit mode");
    }
}
