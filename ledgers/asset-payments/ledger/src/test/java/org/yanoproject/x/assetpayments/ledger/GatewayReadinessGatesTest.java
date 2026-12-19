package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1.Status;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.*;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * Gateway readiness gates: the ledger credits a deposit, to a dedicated vault or a lane, and a claim of a held deposit,
 * only once the gateway's L1 setup is verified by finalized observations: the anchor bootstrap carrying the genesis
 * membership at a height no greater than the applying block's, then a first advance under it (059-D8b); the shards of
 * the deposit's vault; and the exit-mode thread placed with {@code NORMAL}. The chains here start with none of these
 * facts ({@code ready = false}), so the frozen reference, which predates the gates, is not run.
 */
class GatewayReadinessGatesTest {
    final TestWallet alice = TestWallet.of(1);
    static final List<byte[]> OTHERS = List.of(filled(32, 0x7a));

    static Map<AssetId, BigInteger> of(AssetId asset, long quantity) {
        return Map.of(asset, BigInteger.valueOf(quantity));
    }

    static Chain chain(Map<String, String> settings) {
        return new Chain(new PaymentsHarness(settings, profile(1), MEMBERSHIP, false));
    }

    /** An open-vault chain with alice registered and the NEWT lane listed and funded. */
    Chain lane() {
        Chain chain = chain(openSettings());
        chain.block(chain.register(alice));
        chain.list(NEWT, "NEWT");
        chain.block(chain.topUp(NEWT_LANE, FLOOR).message());
        return chain;
    }

    static PaymentsRecords.OpenVaultGateV1 gate(Chain chain) {
        return chain.ledger.get(AssetPaymentsContract.openVaultGateKey()).map(PaymentsRecords.OpenVaultGateV1::decode)
                .orElse(PaymentsRecords.OpenVaultGateV1.NONE);
    }

    /** Deposits {@code quantity} NEWT for alice and returns its record. */
    DepositRecordV1 depositNewt(Chain chain, long quantity) {
        Observed deposit = chain.deposit(alice, of(NEWT, quantity));
        chain.block(deposit.message());
        return chain.record(deposit.depositId());
    }

    // ------------------------------------------------------------------ the anchor gate

    @Test
    void anAnchorBootstrapWithAnotherMembershipIsNeverRecorded() {
        Chain chain = lane();
        chain.block(chain.shardBootstrap(), chain.threadPlaced(), chain.anchor(true, 1, OTHERS, 1));
        assertThat(gate(chain).anchorBootstrapTx()).isEmpty();
        chain.block(chain.anchor(false, 7, MEMBERS, 2));
        assertThat(gate(chain).anchored()).isFalse();
        DepositRecordV1 record = depositNewt(chain, 10);
        assertThat(record.reason()).isEqualTo(Reason.PENDING_LISTING);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();
    }

    @Test
    void anAnchorBootstrapWithTheGenesisMembersButAnotherThresholdIsNeverRecorded() {
        Chain chain = lane();
        chain.block(chain.anchor(true, 1, MEMBERS, 1));
        assertThat(gate(chain).anchorBootstrapTx()).isEmpty();
        chain.block(chain.anchor(true, 1, MEMBERS.subList(0, 2), 2));
        assertThat(gate(chain).anchorBootstrapTx()).isEmpty();
        chain.block(chain.anchor(true, 1, MEMBERS, 2));
        assertThat(gate(chain).anchorBootstrapTx()).isPresent();
    }

    @Test
    void anAnchorBootstrapAboveTheApplyingHeightIsNeverRecorded() {
        Chain chain = lane();                                     // heights 1-3
        chain.block(chain.anchor(true, 5, MEMBERS, 2));            // height 4
        assertThat(gate(chain).anchorBootstrapTx()).isEmpty();
        chain.block(chain.anchor(true, 5, MEMBERS, 2));            // height 5
        assertThat(gate(chain).anchorBootstrapTx()).isPresent();
        assertThat(gate(chain).anchorBootstrapHeight()).isEqualTo(5);
    }

    @Test
    void aGenesisBootstrapAloneNeverOpensCreditUntilAnAdvanceUnderTheGenesisMembers() {
        Chain chain = lane();
        chain.block(chain.shardBootstrap(), chain.threadPlaced(), chain.anchor(true, 1, MEMBERS, 2));
        assertThat(gate(chain).anchorBootstrapTx()).isPresent();
        assertThat(depositNewt(chain, 3).reason()).isEqualTo(Reason.PENDING_LISTING);
        chain.block(chain.anchor(false, 2, OTHERS, 1));
        assertThat(gate(chain).anchored()).isFalse();
        assertThat(depositNewt(chain, 4).reason()).isEqualTo(Reason.PENDING_LISTING);
        chain.block(chain.anchor(false, 2, MEMBERS, 2));
        assertThat(gate(chain).anchored()).isTrue();
        assertThat(depositNewt(chain, 5).status()).isEqualTo(Status.CREDITED);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(5));
    }

    // ------------------------------------------------------------------ the open vault

    @Test
    void openVaultCreditAndHeldClaimsWaitForThePlacedThread() {
        Chain chain = lane();
        DepositRecordV1 held = depositNewt(chain, 10);
        chain.openGate();
        assertThat(gate(chain).anchored()).isTrue();
        DepositRecordV1 unplaced = depositNewt(chain, 7);
        assertThat(unplaced.reason()).isEqualTo(Reason.PENDING_LISTING);
        IntentEnvelopeV1 early = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, early));
        assertThat(chain.reason(early)).isEqualTo("THREAD_NOT_PLACED");
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();

        chain.block(chain.threadPlaced());
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, claim));
        assertThat(chain.record(held.depositId()).status()).isEqualTo(Status.CREDITED);
        assertThat(depositNewt(chain, 5).status()).isEqualTo(Status.CREDITED);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(15));
    }

    @Test
    void openVaultCreditWaitsForTheOpenVaultsShards() {
        Chain chain = lane();
        chain.block(chain.threadPlaced(), chain.anchor(true, MEMBERS, 2), chain.anchor(false, MEMBERS, 2));
        DepositRecordV1 held = depositNewt(chain, 10);
        assertThat(held.reason()).isEqualTo(Reason.PENDING_LISTING);
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, claim));
        assertThat(chain.reason(claim)).isEqualTo("NOT_BOOTSTRAPPED");
    }

    @Test
    void onceEveryVaultWideFactCommitsAHeldClaimOnAnUnfundedOrDisabledLaneIsStillRefused() {
        Chain chain = chain(openSettings());
        chain.block(chain.register(alice));
        chain.block(chain.shardBootstrap(), chain.threadPlaced(), chain.anchor(true, MEMBERS, 2),
                chain.anchor(false, MEMBERS, 2));
        chain.list(NEWT, "NEWT");
        DepositRecordV1 unfunded = depositNewt(chain, 10);
        assertThat(unfunded.reason()).isEqualTo(Reason.PENDING_LISTING);
        IntentEnvelopeV1 claim = chain.claim(alice, unfunded.depositId());
        chain.block(chain.owner(alice, claim));
        assertThat(chain.reason(claim)).isEqualTo("LANE_NOT_FUNDED");

        chain.block(chain.topUp(NEWT_LANE, FLOOR).message());
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED));
        IntentEnvelopeV1 paused = chain.claim(alice, unfunded.depositId());
        chain.block(chain.owner(alice, paused));
        assertThat(chain.reason(paused)).isEqualTo("DEPOSITS_PAUSED");
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();
    }

    // ------------------------------------------------------------------ dedicated vaults

    /** One ADA deposit to the dedicated ADA vault for alice, through the real deposit observer. */
    DepositRecordV1 depositAda(Chain chain, AssetPaymentsStateMachineTest l1, long lovelace) {
        var messages = l1.l1(AssetPaymentsStateMachineTest.output(ADA_ADDRESS, alice,
                AssetPaymentsStateMachineTest.lovelace(lovelace)));
        chain.block(messages);
        Hash32 id = org.yanoproject.x.assets.contracts.AssetDepositClaimV1.decode(
                L1Observation.decode(messages[0].body()).claim()).depositId();
        return chain.ledger.depositRecord(id).orElseThrow();
    }

    @Test
    void aDedicatedVaultCreditsOnlyOnceItsShardsTheAnchorAndTheThreadAreVerified() {
        Chain chain = chain(PaymentsHarness.settings());
        AssetPaymentsStateMachineTest l1 = new AssetPaymentsStateMachineTest();
        chain.block(chain.register(alice));
        DepositRecordV1 early = depositAda(chain, l1, 1_000_000);
        assertThat(early.status()).isEqualTo(Status.UNCREDITED);
        assertThat(early.reason()).isEqualTo(Reason.DEPOSITS_PAUSED);

        chain.block(chain.shardBootstrap(0, ADA_VAULT));
        assertThat(depositAda(chain, l1, 2_000_000).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        chain.block(chain.anchor(true, MEMBERS, 2), chain.anchor(false, MEMBERS, 2));
        assertThat(depositAda(chain, l1, 3_000_000).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        assertThat(chain.ledger.balance(ADA_VAULT, alice)).isZero();

        chain.block(chain.threadPlaced());
        assertThat(depositAda(chain, l1, 4_000_000).status()).isEqualTo(Status.CREDITED);
        assertThat(chain.ledger.balance(ADA_VAULT, alice)).isEqualTo(BigInteger.valueOf(4_000_000));
        // The record of a deposit that arrived before the chain was ready never changes (a dedicated vault's).
        assertThat(chain.ledger.depositRecord(early.depositId()).orElseThrow().status()).isEqualTo(Status.UNCREDITED);
    }

    @Test
    void aDedicatedVaultsShardsAreItsOwn() {
        Chain chain = chain(PaymentsHarness.settings());
        AssetPaymentsStateMachineTest l1 = new AssetPaymentsStateMachineTest();
        chain.block(chain.register(alice));
        // Another vault's bootstrap, the ADA vault's under another ordinal, and a rejected one verify nothing.
        Hash32 tx = chain.nextTx();
        List<Long> none = List.of();
        ShardBootstrapObservationV1 rejected = new ShardBootstrapObservationV1(DOMAIN, ADA_VAULT, tx, 1_000,
                Hash32.of(L1_BLOCK), ShardBootstrapObservationV1.Reason.WRONG_ADDRESS, none);
        chain.block(chain.shardBootstrap(1, USDM_VAULT), chain.shardBootstrap(1, ADA_VAULT),
                Chain.l1(BOOTSTRAP, tx, 0, rejected.encode()), chain.threadPlaced(), chain.anchor(true, MEMBERS, 2),
                chain.anchor(false, MEMBERS, 2));
        assertThat(chain.ledger.get(AssetPaymentsContract.readyShardsKey(ADA_VAULT))).isEmpty();
        assertThat(chain.ledger.get(AssetPaymentsContract.readyShardsKey(USDM_VAULT))).isPresent();
        assertThat(depositAda(chain, l1, 1_000_000).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        chain.block(chain.shardBootstrap(0, ADA_VAULT));
        assertThat(depositAda(chain, l1, 2_000_000).status()).isEqualTo(Status.CREDITED);
    }

    @Test
    void aThreadPlacementIsRecordedOnlyWithItsOwnEnvelope() {
        Chain chain = chain(PaymentsHarness.settings());
        Hash32 tx = chain.nextTx();
        byte[] claim = new org.yanoproject.x.assets.contracts.ExitThreadPlacementV1(tx, 0, 1_000, Hash32.of(L1_BLOCK))
                .encode();
        chain.block(Chain.l1(EXIT, chain.nextTx(), 0, claim), Chain.l1(EXIT, tx, 1, claim));
        assertThat(chain.ledger.get(AssetPaymentsContract.readyThreadKey())).isEmpty();
        chain.block(Chain.l1(EXIT, tx, 0, claim));
        assertThat(chain.ledger.get(AssetPaymentsContract.readyThreadKey()).map(PaymentsRecords.ReadyFactV1::decode)
                .map(PaymentsRecords.ReadyFactV1::txId)).contains(tx);
    }

    // ------------------------------------------------------------------ genesis

    /** A settling node's executor vaults, each with the shard of {@code seeds[i]}, over the harness's domain. */
    static Map<String, String> settling(String... seeds) {
        Map<String, String> settings = PaymentsHarness.settings();
        String e = AssetPaymentsSettings.EXECUTOR;
        settings.put(e + "domain.address-network-id", "0");
        settings.put(e + "domain.network-magic", String.valueOf(NETWORK_MAGIC));
        settings.put(e + "domain.chain-id", CHAIN);
        settings.put(e + "domain.genesis-id", GENESIS);
        settings.put(e + "forced-inbox.policy-id", INBOX_POLICY);
        settings.put(e + "exit-mode.policy-id", EXIT_POLICY);
        settings.put(e + "exit-mode.script-hash", EXIT_SCRIPT);
        String[][] vaults = {{"lovelace", java.util.HexFormat.of().formatHex(ADA_HASH), ADA_ADDRESS},
                {USDM.toString(), java.util.HexFormat.of().formatHex(USDM_HASH), USDM_ADDRESS},
                {EURC.toString(), java.util.HexFormat.of().formatHex(EURC_HASH), EURC_ADDRESS}};
        for (int i = 0; i < vaults.length; i++) {
            settings.put(e + "vaults." + i + ".asset", vaults[i][0]);
            settings.put(e + "vaults." + i + ".script-hash", vaults[i][1]);
            settings.put(e + "vaults." + i + ".address", vaults[i][2]);
            settings.put(e + "vaults." + i + ".shard-policy-id", shardOf(seeds[i]));
            settings.put(e + "vaults." + i + ".shard-seed", seeds[i]);
            settings.put("observers." + BOOTSTRAP + ".vaults." + i + ".shard-policy-id", shardOf(seeds[i]));
            settings.put("observers." + BOOTSTRAP + ".vaults." + i + ".shard-seed", seeds[i]);
        }
        return settings;
    }

    /** The shard script (its own policy) a seed derives, as the executor and the observer derive it. */
    static String shardOf(String seed) {
        String[] parts = seed.split("#");
        return java.util.HexFormat.of().formatHex(org.yanoproject.x.assets.cardano.support.settlement.ShardBackend.JULC
                .derive(java.util.HexFormat.of().parseHex(parts[0]), Long.parseLong(parts[1]), 0).scriptHash());
    }

    @Test
    void theShardBootstrapObserverWatchesTheShardsTheExecutorSettlesWith() {
        String[] seeds = {"a1".repeat(32) + "#0", "a2".repeat(32) + "#0", "a3".repeat(32) + "#1"};
        assertThat(AssetPaymentsSettings.parse(CHAIN, settling(seeds))).isNotNull();
        // An observer watching the shard derived from another seed is refused, by policy and by seed.
        Map<String, String> otherShard = settling(seeds);
        otherShard.put("observers." + BOOTSTRAP + ".vaults.1.shard-policy-id", shardOf("b2".repeat(32) + "#0"));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, otherShard))
                .hasMessageContaining("vaults.1.shard-policy-id must equal");
        Map<String, String> otherSeed = settling(seeds);
        otherSeed.put("observers." + BOOTSTRAP + ".vaults.2.shard-seed", "a3".repeat(32) + "#0");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, otherSeed))
                .hasMessageContaining("vaults.2.shard-seed must equal");
        // An asset written in another case is never skipped: it is refused as not canonical.
        Map<String, String> upperCase = settling(seeds);
        upperCase.put(AssetPaymentsSettings.EXECUTOR + "vaults.1.asset", USDM.toString().toUpperCase());
        upperCase.put("observers." + BOOTSTRAP + ".vaults.1.shard-seed", "b2".repeat(32) + "#0");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, upperCase))
                .hasMessageContaining(AssetPaymentsSettings.EXECUTOR + "vaults.1.asset");
        Map<String, String> unwatched = settling(seeds);
        unwatched.remove("observers." + BOOTSTRAP + ".vaults.0.shard-seed");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, unwatched))
                .hasMessageContaining("vaults.0.shard-seed must equal");
    }

    @Test
    void everyChainConfiguresTheReadinessObserversAndAMembershipView() {
        String m = "machines.asset-payments.";
        for (String missing : List.of(m + "anchor-observer-id", m + "shard-bootstrap-observer-id",
                m + "exit-mode-observer-id", "observers." + ANCHOR + ".type", "observers." + BOOTSTRAP + ".type")) {
            Map<String, String> settings = PaymentsHarness.settings();
            settings.remove(missing);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).as(missing)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // Without the exit-mode thread (and so without its forced inbox) no chain starts either.
        Map<String, String> noThread = PaymentsHarness.settings();
        noThread.keySet().removeIf(key -> key.startsWith(m + "forced.") || key.equals(m + "exit-mode-observer-id"));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, noThread))
                .hasMessageContaining("exit-mode-observer-id is required");
        assertThatThrownBy(() -> new AssetPaymentsStateMachineProvider().create(
                new org.yanoproject.x.framework.api.appchain.AppStateMachineContext() {
                    @Override public String chainId() { return CHAIN; }
                    @Override public Map<String, String> settings() { return PaymentsHarness.settings(); }
                    @Override public java.util.Optional<org.yanoproject.x.framework.api.appchain
                            .AppChainConsensusProfile> consensusProfile() { return java.util.Optional.of(profile(1)); }
                })).hasMessageContaining("membership view");
    }
}
