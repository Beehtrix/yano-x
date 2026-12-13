package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.M;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.keys;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.smartWallet;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.DOMAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 D6a (§10 "KYC", I62, I65): verifier attestations on {@code asset-payments.kyc}, stored per
 * {@code (account, verifier)} and ordered by the verifier's {@code seq}; known verifiers; the sender and receiver
 * flags; the forced transfer's verified destination; and nothing gated beyond transfers.
 */
class AssetControlsKycTest {
    /** Trusted by USDM and EURC. */
    static final TestWallet V1 = TestWallet.of(0x61);
    /** Trusted by USDM only. */
    static final TestWallet V2 = TestWallet.of(0x62);
    /** Listed by no policy, ever. */
    static final TestWallet UNKNOWN = TestWallet.of(0x63);
    static final Hash32 CLAIMS = Hash32.of(filled(32, 0xc1));
    static final long FAR = PaymentsHarness.T0 + 365L * 86_400_000;

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);

    /** USDM and EURC controlled, both with KYC; USDM trusts V1 and V2, EURC trusts V1. */
    static Map<String, String> settings(boolean sender, boolean receiver) {
        Map<String, String> settings = ControlsFixture.twoVaults();
        for (int vault : new int[] {1, 2}) {
            String c = M + "vaults." + vault + ".controls.";
            settings.put(c + "powers", "FREEZE,FORCED_TRANSFER,PAUSE,KYC");
            settings.put(c + "kyc.require-sender", String.valueOf(sender));
            settings.put(c + "kyc.require-receiver", String.valueOf(receiver));
            settings.put(c + "kyc.verifiers", vault == 1 ? keys(V1, V2) : keys(V1));
        }
        return settings;
    }

    Ledger funded(boolean sender, boolean receiver) {
        Ledger ledger = new Ledger(settings(sender, receiver));
        ledger.register(alice, bob);
        ledger.block(ledger.cip113(USDM_VAULT, alice, 100), ledger.cip113(USDM_VAULT, bob, 100),
                ledger.cip113(EURC_VAULT, alice, 100), ledger.cip113(EURC_VAULT, bob, 100));
        assertThat(ledger.ledger.balance(EURC_VAULT, alice)).isEqualTo(BigInteger.valueOf(100));
        return ledger;
    }

    static KycAttestationV1.Body body(TestWallet verifier, TestWallet account, long seq, long issued, long expires) {
        return new KycAttestationV1.Body(DOMAIN, account.accountId(), verifier.keyHash(), seq, issued, expires,
                CLAIMS);
    }

    static Message attest(TestWallet signer, KycAttestationV1.Body body) {
        byte[][] cose = signer.signData(body.encode());
        return new Message(KycAttestationV1.TOPIC, KycAttestationV1.assemble(body, cose[0], cose[1]).encode());
    }

    static Message attest(TestWallet verifier, TestWallet account, long seq, long expires) {
        return attest(verifier, body(verifier, account, seq, PaymentsHarness.T0, expires));
    }

    static Optional<KycAttestationV1.EntryV1> entry(Ledger ledger, TestWallet account, TestWallet verifier) {
        return ledger.ledger.get(AssetPaymentsContract.kycKey(account.accountId(), verifier.keyHash()))
                .map(KycAttestationV1.EntryV1::decode);
    }

    String transfer(Ledger ledger, TestWallet from, org.yanoproject.x.assets.contracts.AssetId asset, TestWallet to) {
        return ledger.intent(from, ledger.transfer(from, asset, to, 1));
    }

    static void writesNothing(Ledger ledger, Message message) {
        AssetControlsIssuerTest.writesNothing(ledger, message);
    }

    // ------------------------------------------------------------------ admission of attestations

    @Test
    void genesisMakesItsVerifiersKnownAndIndexesThem() {
        Ledger ledger = new Ledger(settings(true, true));
        ledger.block();
        for (TestWallet verifier : List.of(V1, V2)) {
            assertThat(ledger.ledger.get(AssetPaymentsContract.kycVerifierKey(verifier.keyHash()))).isPresent();
        }
        assertThat(ledger.ledger.get(AssetPaymentsContract.kycVerifierKey(UNKNOWN.keyHash()))).isEmpty();
        // Listed by two assets, V1 is indexed once.
        assertThat(ledger.ledger.get(AssetPaymentsContract.kycVerifierSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0])).contains(2L);
        List<String> indexed = List.of(0L, 1L).stream().map(i -> HexFormat.of().formatHex(ledger.ledger.get(
                AssetPaymentsContract.kycVerifierIndexKey(i)).orElseThrow())).toList();
        assertThat(indexed).containsExactlyInAnyOrder(HexFormat.of().formatHex(V1.keyHash()),
                HexFormat.of().formatHex(V2.keyHash()));
    }

    /** H2: a failed read while admitting an attestation is the store's: it escapes, so the message stays for retry. */
    @Test
    void aFailedReadDuringAdmissionKeepsTheAttestationForRetry() {
        Ledger ledger = funded(true, true);
        Message attestation = attest(V1, alice, 1, FAR);
        byte[] verifier = AssetPaymentsContract.kycVerifierKey(V1.keyHash());
        var machine = ledger.ledger.machine;
        ledger.ledger.failRead = key -> java.util.Arrays.equals(key, verifier);
        assertThatThrownBy(() -> machine.validateForBlock(AssetControlsIssuerTest.appMessage(attestation),
                ledger.ledger.height + 1, ledger.ledger.writer())).isInstanceOf(IllegalStateException.class);
        ledger.ledger.failRead = key -> false;
        assertThat(machine.validateForBlock(AssetControlsIssuerTest.appMessage(attestation), ledger.ledger.height + 1,
                ledger.ledger.writer()).isAccepted()).isTrue();
    }

    @Test
    void anUnregisteredAccountOrAnUnknownVerifierWritesNothing() {
        Ledger ledger = funded(true, true);
        writesNothing(ledger, attest(V1, carol, 1, FAR));
        writesNothing(ledger, attest(UNKNOWN, alice, 1, FAR));
        // A signature by another key than the named verifier, and another domain.
        writesNothing(ledger, attest(UNKNOWN, body(V1, alice, 1, PaymentsHarness.T0, FAR)));
        writesNothing(ledger, attest(V1, new KycAttestationV1.Body(Hash32.of(filled(32, 0x99)), alice.accountId(),
                V1.keyHash(), 1, PaymentsHarness.T0, FAR, CLAIMS)));
        writesNothing(ledger, new Message(KycAttestationV1.TOPIC, new byte[] {(byte) 0x81, 0x00}));
        ledger.block(attest(V1, alice, 1, FAR));
        assertThat(entry(ledger, alice, V1)).isPresent();
    }

    /** R5: the verifier's CIP-8 address must be on the domain's network, as for issuer commands. */
    @Test
    void anAttestationSignedFromAnotherNetworkWritesNothing() {
        Ledger ledger = funded(true, true);
        byte[] mainnet = V1.address().clone();
        mainnet[0] = 0x61;
        TestWallet elsewhere = new TestWallet(V1.seed(), V1.publicKey(), mainnet,
                org.yanoproject.x.walletauth.CardanoCredential.fromAddress(mainnet));
        writesNothing(ledger, attest(elsewhere, body(V1, alice, 1, PaymentsHarness.T0, FAR)));
        ledger.block(attest(V1, alice, 1, FAR));
        assertThat(entry(ledger, alice, V1)).isPresent();
    }

    /**
     * R5: in one block, an attestation that comes before the {@code SetKycPolicy} first listing its verifier writes
     * nothing (the verifier is not yet known); after it, the attestation is stored.
     */
    @Test
    void aVerifierIsKnownOnlyFromThePolicyCommandOnInBlockOrder() {
        IssuerCommandV1.SetKycPolicy listing = new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(
                true, false, List.of(V1.keyHash(), UNKNOWN.keyHash())));
        Ledger before = funded(true, false);
        before.block(attest(UNKNOWN, alice, 1, FAR), before.issuer(listing, before.nextCommand(), ADMIN1, ADMIN2));
        assertThat(before.ledger.get(AssetPaymentsContract.kycVerifierKey(UNKNOWN.keyHash()))).isPresent();
        assertThat(entry(before, alice, UNKNOWN)).isEmpty();
        Ledger after = funded(true, false);
        after.block(after.issuer(listing, after.nextCommand(), ADMIN1, ADMIN2), attest(UNKNOWN, alice, 1, FAR));
        assertThat(entry(after, alice, UNKNOWN)).isPresent();
        assertThat(transfer(after, alice, USDM, bob)).isEmpty();
    }

    @Test
    void oneAttestationServesTwoAssetsThatTrustItsVerifier() {
        Ledger ledger = funded(true, false);
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        assertThat(transfer(ledger, alice, EURC, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        ledger.block(attest(V1, alice, 1, FAR));
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
        assertThat(transfer(ledger, alice, EURC, bob)).isEmpty();
        // V2 serves USDM only.
        ledger.block(attest(V2, bob, 1, FAR));
        assertThat(transfer(ledger, bob, USDM, alice)).isEmpty();
        assertThat(transfer(ledger, bob, EURC, alice)).isEqualTo(ControlRecords.KYC_REQUIRED);
    }

    @Test
    void anAttestationExpiringAtTheBlockTimeNoLongerCounts() {
        Ledger ledger = funded(true, false);
        long nextBlock = ledger.now() + 1_000;
        ledger.block(attest(V1, alice, 1, nextBlock + 1_000));
        // The transfer runs in the block whose timestamp is exactly the expiry.
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        long following = ledger.now() + 1_000;
        ledger.block(attest(V1, alice, 2, following + 1_001));
        assertThat(ledger.now()).isEqualTo(following);
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
    }

    @Test
    void aRevocationIsKeptAndAReplayOfTheOlderAttestationWritesNothing() {
        Ledger ledger = funded(true, false);
        Message first = attest(V1, alice, 1, FAR);
        ledger.block(first);
        ledger.block(attest(V1, alice, 2, 0));
        assertThat(entry(ledger, alice, V1).orElseThrow().revoked()).isTrue();
        assertThat(entry(ledger, alice, V1).orElseThrow().seq()).isEqualTo(2);
        writesNothing(ledger, first);
        // The same seq again, or a lower one, never overrides it.
        writesNothing(ledger, attest(V1, alice, 2, FAR));
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        ledger.block(attest(V1, alice, 3, FAR));
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
    }

    @Test
    void aClockSkewedAttestationDoesNotShadowALaterRevocation() {
        Ledger ledger = funded(true, false);
        // Signed by a verifier whose clock ran a day ahead: issued in the future.
        ledger.block(attest(V1, body(V1, alice, 1, ledger.now() + 86_400_000, FAR)));
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
        // The revocation, issued earlier by the clock, is later by seq: it wins.
        ledger.block(attest(V1, body(V1, alice, 2, ledger.now() - 86_400_000, 0)));
        assertThat(entry(ledger, alice, V1).orElseThrow().revoked()).isTrue();
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
    }

    @Test
    void aVerifierRemovedFromEveryPolicyOnlyUpdatesExistingPairs() {
        Ledger ledger = funded(true, false);
        ledger.block(attest(V2, alice, 1, FAR));
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
        // USDM's kycManager (here the admin) removes V2; no asset trusts it any more.
        assertThat(ledger.run(new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(true, false,
                List.of(V1.keyHash()))), ADMIN1, ADMIN2)).contains("");
        // Removing a verifier ends the effect of its attestations for that asset at once.
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        // A removed verifier cannot create a new entry, but its revocation of an existing one is stored.
        writesNothing(ledger, attest(V2, bob, 1, FAR));
        ledger.block(attest(V2, alice, 2, 0));
        assertThat(entry(ledger, alice, V2).orElseThrow().revoked()).isTrue();
        // Restoring trust cannot revive the older attestation: the revocation stands.
        assertThat(ledger.run(new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(true, false,
                List.of(V1.keyHash(), V2.keyHash()))), ADMIN1, ADMIN2)).contains("");
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        // V2 stays known throughout.
        assertThat(ledger.ledger.get(AssetPaymentsContract.kycVerifierKey(V2.keyHash()))).isPresent();
    }

    @Test
    void aNewlyListedVerifierBecomesKnownAndTheKycManagerSetsThePolicy() {
        Map<String, String> settings = settings(true, false);
        TestWallet manager = TestWallet.of(0x57);
        settings.put(M + "vaults.1.controls.roles.kyc-manager.threshold", "1");
        settings.put(M + "vaults.1.controls.roles.kyc-manager.keys", keys(manager));
        Ledger ledger = new Ledger(settings);
        ledger.register(alice, bob);
        writesNothing(ledger, attest(UNKNOWN, alice, 1, FAR));
        assertThat(ledger.run(new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(true, false,
                List.of(UNKNOWN.keyHash()))), manager)).contains("");
        assertThat(ledger.ledger.get(AssetPaymentsContract.kycVerifierKey(UNKNOWN.keyHash()))).isPresent();
        ledger.block(attest(UNKNOWN, alice, 1, FAR));
        assertThat(entry(ledger, alice, UNKNOWN)).isPresent();
    }

    // ------------------------------------------------------------------ what KYC gates

    @Test
    void eachFlagGatesOnlyItsSide() {
        Ledger senderOnly = funded(true, false);
        senderOnly.block(attest(V1, alice, 1, FAR));
        assertThat(transfer(senderOnly, bob, USDM, alice)).isEqualTo(ControlRecords.KYC_REQUIRED);
        assertThat(transfer(senderOnly, alice, USDM, bob)).isEmpty();

        Ledger receiverOnly = funded(false, true);
        receiverOnly.block(attest(V1, alice, 1, FAR));
        assertThat(transfer(receiverOnly, bob, USDM, alice)).isEmpty();
        assertThat(transfer(receiverOnly, alice, USDM, bob)).isEqualTo(ControlRecords.RECIPIENT_KYC_REQUIRED);

        Ledger neither = funded(false, false);
        assertThat(transfer(neither, alice, USDM, bob)).isEmpty();
    }

    @Test
    void aForcedTransferAlwaysNeedsAVerifiedDestination() {
        Ledger ledger = funded(false, false);
        IssuerCommandV1.ForcedTransfer move = new IssuerCommandV1.ForcedTransfer(alice.accountId(), bob.accountId(),
                BigInteger.TEN, REASON);
        assertThat(ledger.run(move, ENFORCER1, ENFORCER2)).contains(ControlRecords.RECIPIENT_KYC_REQUIRED);
        ledger.block(attest(V1, bob, 1, FAR));
        assertThat(ledger.run(move, ENFORCER1, ENFORCER2)).contains("");
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(110));
    }

    @Test
    void relaxingKycEndsTheChecks() {
        Ledger ledger = funded(true, true);
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT, AssetControlsV1.KYC));
        assertThat(ledger.controls().kyc()).isEmpty();
        assertThat(transfer(ledger, alice, USDM, bob)).isEmpty();
        assertThat(transfer(ledger, alice, EURC, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
    }

    @Test
    void depositsWithdrawalsAndExitsOfAnUnverifiedAccountAreUnaffected() {
        Ledger ledger = funded(true, true);
        assertThat(transfer(ledger, alice, USDM, bob)).isEqualTo(ControlRecords.KYC_REQUIRED);
        ledger.block(ledger.cip113(USDM_VAULT, alice, 5));
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(105));
        assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 10, 1_000_000)))
                .isEmpty();
        Hash32 request = ledger.nextRequest();
        ledger.block(ledger.forced(request, alice, USDM_VAULT, null, smartWallet(alice)));
        assertThat(ledger.forcedRecord(request).orElseThrow().outcome())
                .isEqualTo(PaymentsRecords.ForcedOutcome.RESERVED);
        // J4: exit mode freezes the root at this height. The unverified holder's reserved claim, its status and the
        // holder's exit leaf are in that frozen state, so a proof Exit or BalanceExit pays them; no KYC check exists
        // on that path. (Building and validating the Exit itself is ExitRelayerTest's, in the support module.)
        Hash32 claimId = ledger.forcedRecord(request).orElseThrow().id().orElseThrow();
        long frozenHeight = ledger.ledger.height;
        byte[] claimLeaf = AssetPaymentsWithdrawalTest.RECORDS.claimLeafKey(claimId);
        byte[] claimStatus = AssetPaymentsWithdrawalTest.RECORDS.claimStatusKey(claimId);
        byte[] exitLeaf = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, alice.accountId());
        Map<String, byte[]> frozen = new TreeMap<>(ledger.ledger.state);
        Hash32 tx = ledger.chain.nextTx();
        ledger.block(OpenVaultFixture.Chain.l1(OpenVaultFixture.EXIT, tx, 0,
                new org.yanoproject.x.assets.contracts.ExitModeObservationV1(tx, 0, 1_000,
                        Hash32.of(OpenVaultFixture.L1_BLOCK), Hash32.of(filled(32, 0x5f)), frozenHeight,
                        PaymentsHarness.T0).encode()));
        assertThat(PaymentsRecords.ExitModeV1.decode(ledger.ledger.get(AssetPaymentsContract.exitModeKey())
                .orElseThrow()).frozenHeight()).isEqualTo(frozenHeight);
        for (byte[] key : List.of(claimLeaf, claimStatus, exitLeaf)) {
            String hex = HexFormat.of().formatHex(key);
            assertThat(frozen).as(hex).containsKey(hex);
            assertThat(ledger.ledger.state.get(hex)).as(hex).isEqualTo(frozen.get(hex));
        }
        assertThat(AssetPaymentsWithdrawalTest.status(ledger.ledger, claimId).orElseThrow().status())
                .isEqualTo(org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus.RESERVED);
        assertThat(ledger.ledger.minAda(USDM_VAULT, alice)).isPositive();
    }

    // ------------------------------------------------------------------ I65, I62

    /** I65: an accepted attestation writes one key, holding exactly the listed fields and no signature. */
    @Test
    void theStoredEntryHoldsOnlyTheListedFields() {
        Ledger ledger = funded(true, true);
        Map<String, byte[]> before = new TreeMap<>(ledger.ledger.state);
        KycAttestationV1.Body body = body(V1, alice, 7, PaymentsHarness.T0 + 5, FAR);
        ledger.block(attest(V1, body));
        Map<String, byte[]> after = new TreeMap<>(ledger.ledger.state);
        before.keySet().forEach(after::remove);
        String key = HexFormat.of().formatHex(AssetPaymentsContract.kycKey(alice.accountId(), V1.keyHash()));
        assertThat(after.keySet()).containsExactly(key);
        byte[] stored = after.get(key);
        // [1, account, verifier, seq, issued, expires, claims_hash]: seven elements, nothing else.
        assertThat(AssetCbor.decodeArray(stored).getDataItems()).hasSize(7);
        assertThat(stored).isEqualTo(new KycAttestationV1.EntryV1(alice.accountId(), V1.keyHash(), 7,
                PaymentsHarness.T0 + 5, FAR, CLAIMS).encode());
        byte[][] cose = V1.signData(body.encode());
        assertThat(contains(stored, cose[1])).isFalse();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("address");
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) if (haystack[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    /**
     * I62 with KYC on: a verified and an unverified twin see the same deposits, voluntary withdrawal, forced
     * withdrawal and exit mode, and end in the same state apart from the attestation itself.
     */
    @Test
    void depositsWithdrawalsAndExitModeDoNotDependOnKyc() {
        Ledger verified = funded(true, true);
        Ledger unverified = funded(true, true);
        verified.block(attest(V1, alice, 1, FAR));
        unverified.block();
        List<Ledger> both = List.of(verified, unverified);
        for (Ledger ledger : both) {
            List<Message> step = new ArrayList<>(List.of(ledger.cip113(USDM_VAULT, alice, 7)));
            step.addAll(List.of(ledger.ada(alice, 3_000_000)));
            ledger.block(step.toArray(Message[]::new));
            assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 10, 1_000_000)))
                    .isEmpty();
            ledger.block(ledger.forced(Hash32.of(filled(32, 0x94)), alice, USDM_VAULT, null, smartWallet(alice)),
                    ledger.forced(Hash32.of(filled(32, 0x95)), alice, PaymentsHarness.ADA_VAULT, null,
                            alice.address()));
            ledger.block(ledger.chain.exitMode());
            ledger.block(ledger.cip113(USDM_VAULT, alice, 3));
        }
        assertThat(without(verified, "ap/kyc/")).isEqualTo(without(unverified, "ap/kyc/"));
        assertThat(entry(verified, alice, V1)).isPresent();
    }

    static Map<String, String> without(Ledger ledger, String prefix) {
        Map<String, String> out = new TreeMap<>();
        ledger.ledger.state.forEach((key, value) -> {
            String ascii = new String(HexFormat.of().parseHex(key), StandardCharsets.ISO_8859_1);
            if (!ascii.startsWith(prefix)) out.put(key, HexFormat.of().formatHex(value));
        });
        return out;
    }
}
