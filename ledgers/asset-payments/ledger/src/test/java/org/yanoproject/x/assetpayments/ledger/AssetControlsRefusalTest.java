package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Datum;
import com.bloxbean.cardano.yaci.core.model.Redeemer;
import com.bloxbean.cardano.yaci.core.model.RedeemerTag;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.FreezeAccount;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.PauseTransfers;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.UnfreezeAccount;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedOutcome;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedReason;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultPayoutObserverProvider;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.smartWallet;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_ADDRESS;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_ADDRESS;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_HASH;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.enterprise;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.envelope;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intent;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intentId;

/**
 * ADR-066 D4, D5a, D6 and I59, I62 (§10 "Freeze and hold", "I59", pause): every row of the D4 table for owner- and
 * session-signed intents, for a freeze (one asset) and a hold (every asset); relaxing {@code FREEZE}; the issuer pause;
 * L1-driven steps and governance identical for a restricted and an unrestricted account; and the forced {@code ALL}
 * below the payout minimum, reserved and never queued.
 */
class AssetControlsRefusalTest {
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    final byte[] aliceSession = filled(32, 0x31);
    final byte[] bobSession = filled(32, 0x32);

    /** alice and bob with USDM, ADA and a USDM session each. */
    Ledger funded(Ledger ledger) {
        ledger.register(alice, bob, carol);
        List<Message> deposits = new ArrayList<>(List.of(ledger.usdm(alice, 100), ledger.usdm(bob, 100)));
        deposits.addAll(List.of(ledger.ada(alice, 10_000_000)));
        deposits.addAll(List.of(ledger.ada(bob, 10_000_000)));
        ledger.block(deposits.toArray(Message[]::new));
        assertThat(ledger.intent(alice, session(ledger, alice, aliceSession))).isEmpty();
        assertThat(ledger.intent(bob, session(ledger, bob, bobSession))).isEmpty();
        return ledger;
    }

    IntentEnvelopeV1 session(Ledger ledger, TestWallet owner, byte[] seed) {
        byte[] key = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        return ledger.chain.env(owner, WalletAuthorizer.AUTHORIZE_SESSION, new PaymentsBodies.AuthorizeSession(key,
                List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(USDM_VAULT,
                BigInteger.valueOf(50), BigInteger.valueOf(1_000)), new SessionGrantV1.Limit(ADA_VAULT,
                BigInteger.valueOf(5_000_000), BigInteger.valueOf(50_000_000))), List.of(),
                ledger.now() + 3_600_000).encode());
    }

    /** A session-signed transfer under the first grant of {@code owner} (its grant id is its intent id). */
    String sessionTransfer(Ledger ledger, TestWallet owner, byte[] seed, Hash32 grantId, org.yanoproject.x.assets
            .contracts.AssetId asset, TestWallet to, long amount) {
        IntentEnvelopeV1 transfer = envelope(owner.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(grantId), ++ledger.chain.nonce, ledger.now() + 600_000,
                new PaymentsBodies.Transfer(asset, to.accountId(), BigInteger.valueOf(amount)).encode());
        ledger.block(intent(new org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1.Session(transfer.encode(),
                WalletEd25519.sign(transfer.encode(), seed))));
        return ledger.chain.reason(transfer);
    }

    Hash32 grant(Ledger ledger, TestWallet owner) {
        return PaymentsRecords.AccountRecordV1.decode(ledger.ledger.get(AssetPaymentsContract.accountKey(
                owner.accountId())).orElseThrow()).grants().getFirst();
    }

    String transfer(Ledger ledger, TestWallet from, org.yanoproject.x.assets.contracts.AssetId asset, TestWallet to,
                    long amount) {
        return ledger.intent(from, ledger.transfer(from, asset, to, amount));
    }

    // ------------------------------------------------------------------ D4: freeze

    @Test
    void aFreezeRefusesEveryRowOfTheD4TableForItsAssetOnly() {
        Ledger ledger = funded(new Ledger());
        Hash32 aliceGrant = grant(ledger, alice);
        Hash32 bobGrant = grant(ledger, bob);
        assertThat(ledger.run(new FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        // Transfer out and in, owner- and session-signed.
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        assertThat(sessionTransfer(ledger, alice, aliceSession, aliceGrant, USDM, bob, 1))
                .isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        assertThat(transfer(ledger, bob, USDM, alice, 1)).isEqualTo(ControlRecords.RECIPIENT_FROZEN);
        assertThat(sessionTransfer(ledger, bob, bobSession, bobGrant, USDM, alice, 1))
                .isEqualTo(ControlRecords.RECIPIENT_FROZEN);
        // Voluntary withdrawal.
        assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 10, 1_000_000)))
                .isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        // Deposits credit; a forced withdrawal is reserved.
        ledger.block(ledger.usdm(alice, 5));
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(105));
        Hash32 request = ledger.nextRequest();
        ledger.block(ledger.forced(request, alice, USDM_VAULT, 10L, smartWallet(alice)));
        assertThat(ledger.forcedRecord(request).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RESERVED);
        // Session authorize and revoke are allowed.
        IntentEnvelopeV1 second = session(ledger, alice, filled(32, 0x39));
        assertThat(ledger.intent(alice, second)).isEmpty();
        assertThat(ledger.intent(alice, ledger.chain.env(alice, WalletAuthorizer.REVOKE_SESSION,
                new PaymentsBodies.RevokeSession(intentId(second)).encode()))).isEmpty();
        // Another asset of the same account is unaffected, out and in.
        assertThat(transfer(ledger, alice, org.yanoproject.x.assets.contracts.AssetId.ADA, bob, 1_000_000))
                .isEmpty();
        assertThat(sessionTransfer(ledger, bob, bobSession, bobGrant, org.yanoproject.x.assets.contracts.AssetId.ADA,
                alice, 1_000_000)).isEmpty();
        // Owner rotation is allowed and does not lift the freeze: it is keyed by the account id.
        TestWallet next = TestWallet.of(0x17);
        IntentEnvelopeV1 rotate = ledger.chain.env(alice, WalletAuthorizer.ROTATE_OWNER,
                WalletAuthorizer.rotationBody(next.credential()));
        ledger.block(intent(PaymentsHarness.rotation(alice, next, rotate)));
        assertThat(ledger.chain.reason(rotate)).isEmpty();
        IntentEnvelopeV1 afterRotation = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Owner(), ++ledger.chain.nonce, ledger.now() + 600_000,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.ONE).encode());
        ledger.block(intent(PaymentsHarness.owner(next, afterRotation)));
        assertThat(ledger.chain.reason(afterRotation)).isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        // Unfreezing restores transfers.
        assertThat(ledger.run(new UnfreezeAccount(alice.accountId()), FREEZER)).contains("");
        assertThat(ledger.run(new UnfreezeAccount(alice.accountId()), FREEZER)).contains("NOT_FROZEN");
        assertThat(transfer(ledger, bob, USDM, alice, 1)).isEmpty();
        ledger.ledger.checkInvariants();
    }

    @Test
    void relaxingFreezeLiftsEveryExistingFreezeOfTheVault() {
        Ledger ledger = funded(new Ledger());
        assertThat(ledger.run(new FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        assertThat(ledger.run(new FreezeAccount(bob.accountId(), REASON), FREEZER)).contains("");
        assertThat(transfer(ledger, alice, USDM, carol, 1)).isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT, AssetControlsV1.FREEZE));
        // The entries stay but are inert; FORCED_TRANSFER went with FREEZE.
        assertThat(ledger.ledger.get(AssetPaymentsContract.frozenKey(USDM_VAULT, alice.accountId()))).isPresent();
        assertThat(ledger.controls().has(AssetControlsV1.FORCED_TRANSFER)).isFalse();
        assertThat(transfer(ledger, alice, USDM, carol, 1)).isEmpty();
        assertThat(transfer(ledger, carol, USDM, bob, 1)).isEmpty();
        assertThat(ledger.intent(bob, ledger.withdraw(bob, USDM_VAULT, smartWallet(bob), 10, 1_000_000))).isEmpty();
    }

    // ------------------------------------------------------------------ D6: hold

    @Test
    void aHoldRefusesEveryAssetAndEveryRowOfTheD4Table() {
        Ledger ledger = funded(new Ledger());
        Hash32 aliceGrant = grant(ledger, alice);
        Hash32 bobGrant = grant(ledger, bob);
        PaymentsGovernanceV1.DecisionV1 hold = ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(),
                REASON));
        assertThat(hold.outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(ledger.ledger.get(AssetPaymentsContract.accountHoldKey(alice.accountId()))
                .map(ControlRecords.AccountHoldV1::decode)).contains(new ControlRecords.AccountHoldV1(REASON, 0,
                ledger.ledger.height));
        for (org.yanoproject.x.assets.contracts.AssetId asset : List.of(USDM,
                org.yanoproject.x.assets.contracts.AssetId.ADA)) {
            assertThat(transfer(ledger, alice, asset, bob, 1)).isEqualTo(ControlRecords.ACCOUNT_HELD);
            assertThat(sessionTransfer(ledger, alice, aliceSession, aliceGrant, asset, bob, 1))
                    .isEqualTo(ControlRecords.ACCOUNT_HELD);
            assertThat(transfer(ledger, bob, asset, alice, 1)).isEqualTo(ControlRecords.RECIPIENT_HELD);
            assertThat(sessionTransfer(ledger, bob, bobSession, bobGrant, asset, alice, 1))
                    .isEqualTo(ControlRecords.RECIPIENT_HELD);
        }
        assertThat(ledger.intent(alice, ledger.withdraw(alice, ADA_VAULT, alice.address(), 2_000_000, 0)))
                .isEqualTo(ControlRecords.ACCOUNT_HELD);
        assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 1, 1_000_000)))
                .isEqualTo(ControlRecords.ACCOUNT_HELD);
        ledger.block(ledger.ada(alice, 3_000_000));
        assertThat(ledger.ledger.balance(ADA_VAULT, alice)).isEqualTo(BigInteger.valueOf(13_000_000));
        Hash32 request = ledger.nextRequest();
        ledger.block(ledger.forced(request, alice, ADA_VAULT, 2_000_000L, alice.address()));
        assertThat(ledger.forcedRecord(request).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RESERVED);
        assertThat(ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON)).reason())
                .isEqualTo("ALREADY_HELD");
        assertThat(ledger.govern(new PaymentsGovernanceV1.AccountResume(alice.accountId())).outcome())
                .isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(ledger.govern(new PaymentsGovernanceV1.AccountResume(alice.accountId())).reason())
                .isEqualTo("NOT_HELD");
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEmpty();
        ledger.ledger.checkInvariants();
    }

    @Test
    void everyChainHasTheEscapeHatchAHoldNeeds() {
        // Gateway readiness gates: every chain runs the exit-mode thread and its forced inbox, so a hold always has
        // the escape hatch, and a genesis without it is refused.
        OpenVaultFixture.Chain plain = new OpenVaultFixture.Chain(new PaymentsHarness());
        assertThat(plain.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON)).outcome())
                .isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        Map<String, String> without = new java.util.LinkedHashMap<>(PaymentsHarness.settings());
        without.keySet().removeIf(key -> key.startsWith("machines.asset-payments.forced."));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, without))
                .hasMessageContaining("forced.*");
    }

    // ------------------------------------------------------------------ D5a: issuer pause

    @Test
    void anIssuerPauseRefusesTransfersAndVoluntaryWithdrawalsOnly() {
        Ledger ledger = funded(new Ledger());
        assertThat(ledger.run(new PauseTransfers(false, REASON), PAUSER)).contains("NOT_PAUSED");
        assertThat(ledger.run(new PauseTransfers(true, REASON), PAUSER)).contains("");
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEqualTo(ControlRecords.ASSET_PAUSED_BY_ISSUER);
        assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 1, 1_000_000)))
                .isEqualTo(ControlRecords.ASSET_PAUSED_BY_ISSUER);
        // Other assets, deposits and forced withdrawals are unaffected.
        assertThat(transfer(ledger, alice, org.yanoproject.x.assets.contracts.AssetId.ADA, bob, 1)).isEmpty();
        ledger.block(ledger.usdm(alice, 5));
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(105));
        Hash32 request = ledger.nextRequest();
        ledger.block(ledger.forced(request, alice, USDM_VAULT, 5L, smartWallet(alice)));
        assertThat(ledger.forcedRecord(request).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RESERVED);
        assertThat(ledger.run(new PauseTransfers(false, REASON), PAUSER)).contains("");
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEmpty();
        // The members' TRANSFERS_PAUSED refuses independently; either one refuses.
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT,
                PaymentsRecords.AssetStatus.TRANSFERS_PAUSED));
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEqualTo("TRANSFERS_PAUSED");
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT, PaymentsRecords.AssetStatus.ACTIVE));
        // Relaxing PAUSE ends a pause.
        assertThat(ledger.run(new PauseTransfers(true, REASON), PAUSER)).contains("");
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT, AssetControlsV1.PAUSE));
        assertThat(ledger.ledger.get(AssetPaymentsContract.issuerPauseKey(USDM_VAULT))).isEmpty();
        assertThat(transfer(ledger, alice, USDM, bob, 1)).isEmpty();
    }

    // ------------------------------------------------------------------ I59, I62

    static final List<String> CONTROL_KEYS = List.of("ap/frozen", "ap/account-hold/", "ap/issuer-pause/",
            "ap/issuer-used", "ap/issuer-receipt", "ap/gov-");

    /**
     * Two chains see the same L1 observations and the same intents; on one, alice is frozen, held and her asset
     * paused. Deposits, a payout confirmation, forced requests, an unrelated governance command and exit mode leave
     * both chains in the same state, apart from the control records themselves.
     */
    @Test
    void l1DrivenStepsAndGovernanceDoNotDependOnControls() {
        Ledger restricted = new Ledger();
        Ledger free = new Ledger();
        List<Ledger> both = List.of(restricted, free);
        L1Observer payouts = new AssetVaultPayoutObserverProvider().create(OpenVaultFixture.PAYOUTS,
                AssetPaymentsPayoutTest.payoutSettings());
        both.forEach(ledger -> ledger.register(alice, bob));
        for (Ledger ledger : both) {
            List<Message> deposits = new ArrayList<>(List.of(ledger.usdm(alice, 100)));
            deposits.addAll(List.of(ledger.ada(alice, 10_000_000)));
            deposits.addAll(List.of(ledger.observer.l1(output(EURC_ADDRESS, alice, lovelace(1_500_000),
                    token(EURC, 50)))));
            ledger.block(deposits.toArray(Message[]::new));
        }
        // alice's EURC withdrawal is reserved before any restriction.
        for (Ledger ledger : both) {
            assertThat(ledger.intent(alice, ledger.withdraw(alice, EURC_VAULT, alice.address(), 40, 1_000_000)))
                    .isEmpty();
        }
        // The restrictions, on one chain only, in as many blocks as the other chain spends idle.
        long before = restricted.ledger.height;
        restricted.block(restricted.issuer(new FreezeAccount(alice.accountId(), REASON), restricted.nextCommand(),
                FREEZER), restricted.issuer(new PauseTransfers(true, REASON), restricted.nextCommand(), PAUSER));
        restricted.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON));
        while (free.ledger.height < restricted.ledger.height) free.block();
        assertThat(free.ledger.height).isEqualTo(restricted.ledger.height).isGreaterThan(before);
        // The same L1 steps and governance on both.
        for (Ledger ledger : both) {
            ClaimLeafV1 claim = eurcClaim(ledger);
            List<Message> step = new ArrayList<>(List.of(ledger.usdm(alice, 7)));
            step.addAll(List.of(ledger.ada(alice, 1_000_000)));
            step.add(ledger.forced(Hash32.of(filled(32, 0x91)), alice, USDM_VAULT, null, smartWallet(alice)));
            step.add(ledger.forced(Hash32.of(filled(32, 0x92)), alice, ADA_VAULT, 3_000_000L, alice.address()));
            step.addAll(List.of(eurcSettle(payouts, claim, alice.address(), 0x71)));
            ledger.block(step.toArray(Message[]::new));
            assertThat(decideStatus(ledger).outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
            ledger.block(ledger.chain.exitMode());
            ledger.block(ledger.usdm(alice, 3));
        }
        for (Ledger ledger : both) {
            assertThat(ledger.forcedRecord(Hash32.of(filled(32, 0x91))).orElseThrow().outcome())
                    .isEqualTo(ForcedOutcome.RESERVED);
            assertThat(ledger.forcedRecord(Hash32.of(filled(32, 0x92))).orElseThrow().outcome())
                    .isEqualTo(ForcedOutcome.RESERVED);
            assertThat(AssetPaymentsWithdrawalTest.status(ledger.ledger, eurcClaim(ledger).claimId()).orElseThrow()
                    .status()).isEqualTo(SettlementRecords.ClaimStatus.PAID);
            assertThat(ledger.ledger.get(AssetPaymentsContract.exitModeKey())).isPresent();
        }
        assertThat(withoutControls(restricted)).isEqualTo(withoutControls(free));
        assertThat(restricted.ledger.get(AssetPaymentsContract.accountHoldKey(alice.accountId()))).isPresent();
    }

    /**
     * I59, I62 on an open-vault chain (065-I58): a held account's {@code CLAIM_DEPOSIT} credits, and its
     * {@code RELEASE_DEPOSIT} and a forced release reach exactly the records an unheld twin chain reaches.
     */
    @Test
    void aHeldAccountClaimsAndReleasesHeldDepositsLikeAnUnheldOne() {
        Ledger held = new Ledger(AssetPaymentsForcedWithdrawalTest.open());
        Ledger free = new Ledger(AssetPaymentsForcedWithdrawalTest.open());
        List<Ledger> both = List.of(held, free);
        both.forEach(ledger -> ledger.register(alice));
        held.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON));
        free.block();
        assertThat(held.ledger.get(AssetPaymentsContract.accountHoldKey(alice.accountId()))).isPresent();
        List<List<OpenVaultFixture.Observed>> deposits = new ArrayList<>();
        for (Ledger ledger : both) {
            List<OpenVaultFixture.Observed> three = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                three.add(ledger.chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.valueOf(10 + i))));
            }
            ledger.block(three.stream().map(OpenVaultFixture.Observed::message).toArray(Message[]::new));
            assertThat(ledger.chain.held(alice)).hasSize(3);
            ledger.chain.creditable(OpenVaultFixture.NEWT, "NEWT");
            deposits.add(three);
        }
        for (int i = 0; i < both.size(); i++) {
            Ledger ledger = both.get(i);
            List<OpenVaultFixture.Observed> three = deposits.get(i);
            IntentEnvelopeV1 claim = ledger.chain.claim(alice, three.get(0).depositId());
            assertThat(ledger.intent(alice, claim)).isEmpty();
            IntentEnvelopeV1 release = ledger.chain.release(alice, three.get(1).depositId());
            assertThat(ledger.intent(alice, release)).isEmpty();
            Hash32 request = Hash32.of(filled(32, 0x93));
            ledger.block(ledger.forced(request, alice, three.get(2).depositId(), null, alice.address()));
            assertThat(ledger.forcedRecord(request).orElseThrow()).isEqualTo(
                    PaymentsRecords.ForcedRecordV1.released(three.get(2).depositId(), ledger.ledger.height));
            assertThat(ledger.ledger.balance(OpenVaultFixture.NEWT_LANE, alice)).isEqualTo(BigInteger.TEN);
            assertThat(ledger.chain.record(three.get(0).depositId()).status())
                    .isEqualTo(org.yanoproject.x.assets.contracts.DepositRecordV1.Status.CREDITED);
            assertThat(ledger.chain.record(three.get(1).depositId()).reason())
                    .isEqualTo(org.yanoproject.x.assets.contracts.DepositAdmission.Reason.RELEASED);
            assertThat(ledger.chain.record(three.get(2).depositId()).reason())
                    .isEqualTo(org.yanoproject.x.assets.contracts.DepositAdmission.Reason.RELEASED);
            assertThat(ledger.chain.held(alice)).isEmpty();
        }
        assertThat(withoutControls(held)).isEqualTo(withoutControls(free));
    }

    private PaymentsGovernanceV1.DecisionV1 decideStatus(Ledger ledger) {
        return ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(EURC_VAULT,
                PaymentsRecords.AssetStatus.DEPOSITS_PAUSED));
    }

    static Map<String, String> withoutControls(Ledger ledger) {
        Map<String, String> out = new TreeMap<>();
        ledger.ledger.state.forEach((key, value) -> {
            String ascii = new String(HexFormat.of().parseHex(key), StandardCharsets.ISO_8859_1);
            if (CONTROL_KEYS.stream().noneMatch(ascii::startsWith)) out.put(key, HexFormat.of().formatHex(value));
        });
        return out;
    }

    ClaimLeafV1 eurcClaim(Ledger ledger) {
        Hash32 claimId = Hash32.of(ledger.ledger.get(AssetPaymentsContract.claimIndexKey(0)).orElseThrow());
        return ledger.ledger.get(AssetPaymentsWithdrawalTest.RECORDS.claimLeafKey(claimId)).map(ClaimLeafV1::decode)
                .orElseThrow();
    }

    /** A thread-authenticated Settle of an EURC claim, as the payout observer reports it. */
    static Message[] eurcSettle(L1Observer observer, ClaimLeafV1 leaf, byte[] recipient, int txByte) {
        int shard = leaf.claimId().bytes()[31] & 0x0f;
        String shardPolicy = AssetPaymentsPayoutTest.shardPolicy(0xa3);
        String shardAddress = enterprise(AssetPaymentsPayoutTest.shardHash(shardPolicy, EURC_HASH));
        List<TransactionOutput> outputs = List.of(
                AssetPaymentsPayoutTest.output(AssetPaymentsPayoutTest.bech32(recipient), null,
                        AssetPaymentsPayoutTest.lovelace(1_700_000), AssetPaymentsPayoutTest.token(
                                HexFormat.of().formatHex(EURC.policyId()), EURC.assetName(),
                                leaf.value().quantityOf(EURC).longValueExact())),
                AssetPaymentsPayoutTest.output(EURC_ADDRESS, AssetPaymentsPayoutTest.constr(1,
                        AssetPaymentsPayoutTest.list(AssetPaymentsPayoutTest.bstr(leaf.claimId().bytes()))),
                        AssetPaymentsPayoutTest.lovelace(2_000_000)),
                AssetPaymentsPayoutTest.output(shardAddress, AssetPaymentsPayoutTest.constr(0, new byte[] {1},
                        new byte[] {(byte) shard}, AssetPaymentsPayoutTest.bstr(filled(32, 7))),
                        AssetPaymentsPayoutTest.lovelace(1_200_000),
                        AssetPaymentsPayoutTest.token(shardPolicy,
                                ShardBackend.shardTokenName(shard, EURC_HASH), 1)));
        TransactionBody tx = TransactionBody.builder().txHash(HexFormat.of().formatHex(filled(32, txByte)))
                .outputs(outputs).mint(List.of()).build();
        byte[] settle = AssetPaymentsPayoutTest.constr(0, AssetPaymentsPayoutTest.list(AssetPaymentsPayoutTest.constr(
                0, AssetPaymentsPayoutTest.bstr(leaf.claimId().bytes()))), new byte[] {(byte) shard});
        Witnesses witnesses = Witnesses.builder().redeemers(List.of(Redeemer.builder().tag(RedeemerTag.Spend)
                .index(0).data(Datum.builder().cbor(HexFormat.of().formatHex(settle)).build()).build())).build();
        return observer.observe(2_000, filled(32, 0xb2), Block.builder().transactionBodies(List.of(tx))
                .transactionWitness(List.of(witnesses)).build()).stream().map(PaymentsHarness::deposit)
                .toArray(Message[]::new);
    }

    // ------------------------------------------------------------------ D4: small balance (r9)

    /**
     * A forced {@code ALL} whose amount is positive but below the payout minimum is reserved for any account, here a
     * held one in a {@code DEPOSITS_PAUSED} vault and an unrestricted one, and is never queued for settlement; an
     * exact amount below the minimum, or {@code ALL} of nothing, is still {@code BELOW_MINIMUM}. A topped-up account
     * withdraws everything through the ordinary queued claim.
     */
    @Test
    void aForcedAllBelowTheMinimumIsReservedButNeverQueued() {
        Ledger ledger = new Ledger(ControlsFixture.settings(), true);
        ledger.register(alice, bob, carol);
        List<Message> deposits = new ArrayList<>(List.of(ledger.ada(alice, 500_000)));
        deposits.addAll(List.of(ledger.ada(bob, 600_000)));
        deposits.addAll(List.of(ledger.ada(carol, 700_000)));
        ledger.block(deposits.toArray(Message[]::new));
        assertThat(ledger.ledger.balance(ADA_VAULT, alice)).isEqualTo(BigInteger.valueOf(500_000));
        ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON));
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(ADA_VAULT,
                PaymentsRecords.AssetStatus.DEPOSITS_PAUSED));
        int emitted = ledger.ledger.emitted.size();
        Hash32 exact = ledger.nextRequest();
        Hash32 held = ledger.nextRequest();
        Hash32 unrestricted = ledger.nextRequest();
        ledger.block(ledger.forced(exact, alice, ADA_VAULT, 500_000L, alice.address()));
        ledger.block(ledger.forced(held, alice, ADA_VAULT, null, alice.address()),
                ledger.forced(unrestricted, bob, ADA_VAULT, null, bob.address()));
        assertThat(ledger.forcedRecord(exact).orElseThrow().reason()).isEqualTo(ForcedReason.BELOW_MINIMUM);
        for (Hash32 request : List.of(held, unrestricted)) {
            PaymentsRecords.ForcedRecordV1 record = ledger.forcedRecord(request).orElseThrow();
            assertThat(record.outcome()).isEqualTo(ForcedOutcome.RESERVED);
            assertThat(AssetPaymentsWithdrawalTest.status(ledger.ledger, record.id().orElseThrow()).orElseThrow()
                    .status()).isEqualTo(SettlementRecords.ClaimStatus.RESERVED);
        }
        ClaimLeafV1 leaf = ledger.ledger.get(AssetPaymentsWithdrawalTest.RECORDS.claimLeafKey(
                ledger.forcedRecord(held).orElseThrow().id().orElseThrow())).map(ClaimLeafV1::decode).orElseThrow();
        assertThat(leaf.value().quantityOf(org.yanoproject.x.assets.contracts.AssetId.ADA))
                .isEqualTo(BigInteger.valueOf(500_000));
        assertThat(ledger.ledger.balance(ADA_VAULT, alice)).isZero();
        // Never queued, never batched.
        assertThat(ledger.ledger.emitted).hasSize(emitted);
        for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
            assertThat(ledger.ledger.get(AssetPaymentsContract.settleQueueMetaKey(ADA_VAULT, shard))).isEmpty();
        }
        // ALL of an empty balance is still BELOW_MINIMUM.
        Hash32 empty = ledger.nextRequest();
        ledger.block(ledger.forced(empty, alice, ADA_VAULT, null, alice.address()));
        assertThat(ledger.forcedRecord(empty).orElseThrow().reason()).isEqualTo(ForcedReason.BELOW_MINIMUM);
        // A topped-up account (deposits open again) withdraws everything through an ordinary queued claim.
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(ADA_VAULT, PaymentsRecords.AssetStatus.ACTIVE));
        ledger.block(ledger.ada(carol, 1_000_000));
        Hash32 topped = ledger.nextRequest();
        ledger.block(ledger.forced(topped, carol, ADA_VAULT, null, carol.address()));
        Hash32 claim = ledger.forcedRecord(topped).orElseThrow().id().orElseThrow();
        assertThat(ledger.ledger.emitted.stream().filter(entry -> entry.getValue().type()
                .equals(SettlementBatchV1.EFFECT_TYPE)).flatMap(entry -> SettlementBatchV1.decode(entry.getValue()
                .payload()).claimIds().stream())).contains(claim);
        ledger.ledger.checkInvariants();
    }

    /** A forced transfer can leave a token balance of zero with a min-ADA credit below the minimum (D4, r9). */
    @Test
    void aSmallCreditLeftByAForcedTransferLeavesByExitOnly() {
        Map<String, String> settings = ControlsFixture.settings();
        settings.put("machines.asset-payments.min-ada-payout", "3000000");
        Ledger ledger = new Ledger(settings, true);
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 100), ledger.usdm(bob, 1));
        assertThat(ledger.run(new org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.ForcedTransfer(
                alice.accountId(), bob.accountId(), BigInteger.valueOf(100), REASON), ENFORCER1, ENFORCER2))
                .contains("");
        assertThat(ledger.usdmBalance(alice)).isZero();
        assertThat(ledger.ledger.minAda(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(2_000_000));
        int emitted = ledger.ledger.emitted.size();
        Hash32 request = ledger.nextRequest();
        ledger.block(ledger.forced(request, alice, USDM_VAULT, null, alice.address()));
        Hash32 claimId = ledger.forcedRecord(request).orElseThrow().id().orElseThrow();
        ClaimLeafV1 leaf = ledger.ledger.get(AssetPaymentsWithdrawalTest.RECORDS.claimLeafKey(claimId))
                .map(ClaimLeafV1::decode).orElseThrow();
        assertThat(leaf.vaultLovelace()).isEqualTo(BigInteger.valueOf(2_000_000));
        assertThat(leaf.value().isEmpty()).isTrue();
        assertThat(ledger.ledger.emitted).hasSize(emitted);
        assertThat(ledger.ledger.minAda(USDM_VAULT, alice)).isZero();
        ledger.ledger.checkInvariants();
    }
}
