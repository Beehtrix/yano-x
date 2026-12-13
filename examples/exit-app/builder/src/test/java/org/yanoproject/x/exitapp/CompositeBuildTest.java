package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;
import static org.yanoproject.x.exitapp.BuildTest.FEE_KEY;
import static org.yanoproject.x.exitapp.BuildTest.action;
import static org.yanoproject.x.exitapp.BuildTest.assertBuilt;

/**
 * ADR-066 D8 item 3 and D9 (M3): a chain whose {@code asset-payments} is the composite component {@code payments}
 * keeps its trustless exit in the exit app. The manifest names the component; its key prefixes are the component's
 * physical ones (checked against the derivation); the support world stores every record at those physical keys and
 * its vault and inbox are the validators applied with them. A forced withdrawal, its recorded burn, a proof
 * {@code Exit}, a {@code BalanceExit} and a {@code RefundUncredited} are each built through the planner and evaluated
 * by the julc phase-2 evaluator.
 */
class CompositeBuildTest {
    static final ProofKeyLayout LAYOUT = ProofKeyLayout.composite("payments");

    /** The L1 of the last planner: it counts the phase-2 evaluations that passed. */
    TestChain.FakeL1 l1;

    ExitPlanner planner(ExitAppFixtures.Dedicated d, byte[] inbox, Deployment.EscapeScripts scripts) {
        l1 = new TestChain.FakeL1(d);
        return TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d, inbox), scripts), l1);
    }

    /** Built, and every script of it passed the julc phase-2 evaluator. */
    void assertEvaluated(ExitPlanner.Built built, int before) throws Exception {
        assertBuilt(built);
        assertThat(l1.evaluated).as("phase-2 evaluations").isGreaterThan(before);
    }

    @Test
    void theManifestCarriesTheComponentAndItsDerivedPrefixes() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        ObjectNode manifest = TestChain.dedicatedManifest(d);
        assertThat(manifest.path("keys").path("componentId").asText()).isEqualTo("payments");
        Deployment deployment = TestChain.deployment(manifest, Deployment.EscapeScripts.NONE);
        assertThat(deployment.layout()).isEqualTo(LAYOUT);
        assertThat(deployment.claimPrefix()).isEqualTo(LAYOUT.claimKeyPrefix());
        assertThat(deployment.exitPrefix()).isEqualTo(LAYOUT.exitKeyPrefix());
        assertThat(deployment.forcedPins().forcedKey(Hash32.of(filled(32, 1))))
                .isEqualTo(LAYOUT.physicalKey(ascii("ap/forced/" + "\u0001".repeat(32))));
        // The drill's bug: a composite chain's anchor carries its state machine id, not the payments application id.
        // The payments domain keeps chain.applicationId; the anchor pins take anchor.applicationId.
        assertThat(manifest.path("chain").path("applicationId").asText()).isEqualTo("asset-payments");
        assertThat(manifest.path("anchor").path("applicationId").asText()).isEqualTo("declarative-composite");
        assertThat(deployment.anchor().applicationId()).isEqualTo(ascii("declarative-composite"));
        assertThat(deployment.domainId()).isEqualTo(DOMAIN);
        // The vault derives only under the anchor's own application id (the fixture's exit-mode thread is a stand-in,
        // so only the vault's derivation is compared here; the forced test below evaluates the component's inbox).
        ObjectNode split = TestChain.dedicatedManifest(d, inboxHash(LAYOUT));
        assertThat(ManifestDerivations.problems(TestChain.deployment(split, Deployment.EscapeScripts.NONE)))
                .noneMatch(problem -> problem.startsWith("dedicatedVaults"));
        ((ObjectNode) split.path("anchor")).remove("applicationId");
        assertThat(ManifestDerivations.problems(TestChain.deployment(split, Deployment.EscapeScripts.NONE)))
                .anyMatch(problem -> problem.startsWith("dedicatedVaults[index 0].scriptHash"));
        // A prefix that is not the named component's, or the standalone one under a component id, is refused.
        ObjectNode standaloneKeys = TestChain.dedicatedManifest(d);
        ((ObjectNode) standaloneKeys.path("keys")).put("claimPrefix", Codec.hex(ascii("ap/claim/")));
        assertThatThrownBy(() -> TestChain.deployment(standaloneKeys, Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining("keys.claimPrefix")
                .hasMessageContaining("component payments");
        ObjectNode otherComponent = TestChain.dedicatedManifest(d);
        ((ObjectNode) otherComponent.path("keys")).put("componentId", "shop");
        assertThatThrownBy(() -> TestChain.deployment(otherComponent, Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining("keys.domainStatusKey");
        ObjectNode tooLong = TestChain.dedicatedManifest(d);
        ((ObjectNode) tooLong.path("keys")).put("componentId", "p" + "a".repeat(21));
        assertThatThrownBy(() -> TestChain.deployment(tooLong, Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining("keys.componentId")
                .hasMessageContaining("65 bytes");
        // A standalone manifest names no component and keeps the ledger's local prefixes.
        ObjectNode standalone = TestChain.dedicatedManifest(new ExitAppFixtures.Dedicated(TOKEN));
        assertThat(standalone.path("keys").has("componentId")).isFalse();
        assertThat(TestChain.deployment(standalone, Deployment.EscapeScripts.NONE).layout())
                .isEqualTo(ProofKeyLayout.standalone());
    }

    @Test
    void aForcedWithdrawalIsMintedAtTheComponentsInboxAndItsRecordBurnsIt() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        byte[] inbox = inboxHash(LAYOUT);
        assertThat(inbox).isNotEqualTo(INBOX_HASH);
        d.anchor(List.of(), 1_001);
        ExitPlanner planner = planner(d, inbox, new Deployment.EscapeScripts(Optional.empty(),
                Optional.of(inboxScript(LAYOUT))));
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        ExitAction withdraw = ExitAction.of(ExitAction.Kind.FORCED_WITHDRAW, null).withdraw(Codec.hex(account),
                d.pins().vaultId().hex(), "40", Codec.hex(FEE_ADDRESS), Codec.hex(FEE_KEY)).build();

        ExitPlanner.Built minted = planner.build(withdraw, TestChain.wallet(d), new Proofs(Optional.empty(),
                Nodes.NONE));

        assertEvaluated(minted, 0);
        assertThat(Transaction.deserialize(minted.cbor()).getBody().getMint()).singleElement()
                .satisfies(mint -> assertThat(mint.getPolicyId()).isEqualTo(Codec.hex(inbox)));

        // The ledger recorded a request at the component's forced key; the anchored record burns it.
        ForcedRequests.Request request = ForcedRequests.Request.withdrawal(account, d.pins().vaultId(),
                Optional.empty(), FEE_ADDRESS, FEE_KEY);
        Hash32 requestId = Hash32.of(filled(32, 0x5d));
        d.add(new ResolvedOutput(outpoint(0x5e, 0), Codec.enterpriseScript(inbox, 0), BigInteger.valueOf(3_000_000),
                new TreeMap<>(Map.of(AssetId.of(inbox, requestId.bytes()), BigInteger.ONE)),
                Optional.of(forcedDatum(request, NOW_MS - DAY)), Optional.empty()));
        d.put(Codec.concat(LAYOUT.forcedKeyPrefix(), requestId.bytes()), new byte[] {(byte) 0x85, 1, 0, 0x40, 0, 7});
        d.anchor(List.of(), 1_002);

        int evaluated = l1.evaluated;
        ExitPlanner.Built burned = planner.build(action(ExitAction.Kind.FORCED_BURN).requestId(requestId.hex())
                .build(), TestChain.wallet(d), new Proofs(Optional.empty(), new TestChain.FakeNodes(d)));

        assertEvaluated(burned, evaluated);
        assertThat(burned.expected().orElseThrow().payTo()).isEqualTo(Codec.enterpriseKey(FEE_KEY, 0));
    }

    @Test
    void aClaimExitsUnderTheLiveAnchorFromTheComponentsPhysicalKey() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        ClaimLeafV1 leaf = d.claim(6, 4);
        d.anchor(List.of(leaf), 1_001);
        byte[] claimKey = Codec.concat(LAYOUT.claimKeyPrefix(), leaf.claimId().bytes());
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED",
                List.of(claimKey, LAYOUT.domainStatusKey()), Map.of(leaf.claimId().hex(), "vault:0")));

        ExitPlanner.Built built = planner(d, STAND_IN_INBOX, Deployment.EscapeScripts.NONE).build(
                action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex()).build(), TestChain.wallet(d),
                new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertEvaluated(built, 0);
        assertThat(built.summary().path("mode").asText()).isEqualTo("NORMAL");
        assertThat(built.expected().orElseThrow().assets()).containsEntry(TOKEN, BigInteger.valueOf(1_004));
    }

    @Test
    void aClaimExitsAgainstTheFrozenRootWithNodeProofs() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        ClaimLeafV1 leaf = d.claim(6, 4);
        d.anchor(List.of(leaf), 1_001);
        d.enterExitMode();
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "EXIT", List.of(Codec.concat(
                LAYOUT.claimKeyPrefix(), leaf.claimId().bytes())), Map.of(leaf.claimId().hex(), "vault:0")));

        ExitPlanner.Built built = planner(d, STAND_IN_INBOX, Deployment.EscapeScripts.NONE).build(
                action(ExitAction.Kind.EXIT_CLAIM).claimId(leaf.claimId().hex()).build(), TestChain.wallet(d),
                new Proofs(Optional.of(snapshot), new TestChain.FakeNodes(d)));

        assertEvaluated(built, 0);
        assertThat(built.summary().path("mode").asText()).isEqualTo("EXIT");
    }

    @Test
    void aBalanceLeavesInExitModeFromTheComponentsExitLeaf() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        byte[] account = WalletIdentity.paymentAccount(FEE_KEY, 0);
        assertThat(account).hasSize(ProofKeyLayout.ACCOUNT_BYTES);
        d.put(Codec.concat(LAYOUT.exitKeyPrefix(), d.pins().vaultId().bytes(), account), new ExitLeafV1(FEE_KEY,
                d.pins().vaultId(), BigInteger.valueOf(700), BigInteger.valueOf(1_500_000)).encode());
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ExitPlanner planner = planner(d, STAND_IN_INBOX, Deployment.EscapeScripts.NONE);
        Deployment.Target target = planner.deployment().targets().getFirst();

        ExitPlanner.Built built = planner.build(ExitAction.of(ExitAction.Kind.BALANCE_EXIT, target)
                .holder(Codec.hex(account), Codec.hex(FEE_KEY), Codec.hex(FEE_ADDRESS)).build(), TestChain.wallet(d),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(d)));

        assertEvaluated(built, 0);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(FEE_KEY);
        assertThat(built.expected().orElseThrow().assets()).containsEntry(TOKEN, BigInteger.valueOf(700));
    }

    @Test
    void anUncreditedDepositGoesBackWholeInExitMode() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        ResolvedOutput deposit = d.deposit(4);
        d.uncredited(deposit);
        d.anchor(List.of(), 1_001);
        d.enterExitMode();

        ExitPlanner.Built built = planner(d, STAND_IN_INBOX, Deployment.EscapeScripts.NONE).build(
                action(ExitAction.Kind.REFUND_UNCREDITED).outpoint(Codec.outpoint(deposit.outpoint())).build(),
                TestChain.wallet(d), new Proofs(Optional.empty(), new TestChain.FakeNodes(d)));

        assertEvaluated(built, 0);
        assertThat(built.requiredSigners()).singleElement().isEqualTo(REFUND_KEY);
        assertThat(built.expected().orElseThrow().assets()).isEqualTo(deposit.assets());
    }

    /**
     * Fable M9: the snapshot path on a composite. A saved frozen snapshot of the component's physical keys, and no
     * node, is enough for discovery to find the wallet's claim and its balance leaf ready, and the claim's Exit built
     * from that snapshot passes the scripts.
     */
    @Test
    void aSnapshotOfTheComponentsKeysAloneFindsAndBuildsTheWalletsExits() throws Exception {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN, LAYOUT);
        ClaimLeafV1 claim = d.claim(6, 4);
        byte[] holder = filled(28, 0x84);
        byte[] account = WalletIdentity.paymentAccount(holder, 0);
        byte[] exitKey = Codec.concat(LAYOUT.exitKeyPrefix(), d.pins().vaultId().bytes(), account);
        d.put(exitKey, new ExitLeafV1(holder, d.pins().vaultId(), BigInteger.valueOf(700),
                BigInteger.valueOf(1_500_000)).encode());
        d.anchor(List.of(claim), 1_001);
        d.enterExitMode();
        byte[] claimKey = Codec.concat(LAYOUT.claimKeyPrefix(), claim.claimId().bytes());
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "EXIT", List.of(claimKey, exitKey,
                LAYOUT.domainStatusKey()), Map.of(claim.claimId().hex(), "vault:0")));
        Proofs proofs = new Proofs(Optional.of(snapshot), Nodes.NONE);
        ExitPlanner planner = planner(d, STAND_IN_INBOX, Deployment.EscapeScripts.NONE);

        ObjectNode result = new Discovery(planner).discover(DiscoveryTest.wallet(holder), proofs);
        assertThat(result.path("proofSource").path("snapshot").path("matches").asBoolean()).isTrue();
        assertThat(DiscoveryTest.exits(result, "BALANCE_EXIT")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("action").path("holderAccountId").asText()).isEqualTo(Codec.hex(account));
        });
        WalletIdentity recipient = WalletIdentity.of(List.of(claim.recipient()), 0, List.of());
        ObjectNode claims = new Discovery(planner).discover(recipient, proofs);
        assertThat(DiscoveryTest.exits(claims, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(claim.claimId().hex());
        });

        ExitPlanner.Built built = planner.build(action(ExitAction.Kind.EXIT_CLAIM).claimId(claim.claimId().hex())
                .build(), TestChain.wallet(d), proofs);
        assertEvaluated(built, 0);
        assertThat(built.summary().path("mode").asText()).isEqualTo("EXIT");
    }

    private static byte[] ascii(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
