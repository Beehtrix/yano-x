package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * Proposer and ingress admission of intents: the refusal codes, and each signature verified once however many of the
 * admission's rules check it.
 */
class AssetPaymentsAdmissionVerdictsTest {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();

    final AssetPaymentsStateMachineTest l1 = new AssetPaymentsStateMachineTest();
    final TestWallet alice = l1.alice;
    final TestWallet bob = l1.bob;
    final PaymentsHarness ledger = l1.ledger;
    int nonce = 9_000;

    IntentEnvelopeV1 pay(long notAfter) {
        return envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, OWNER, ++nonce, notAfter,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 1));
    }

    static AppMessage message(PaymentsMessageV1 intent) {
        return AssetPaymentsReplayAndSweepTest.appMessage(intent, 1);
    }

    AdmissionResult admit(AppMessage message, long tipTimestamp) {
        return ledger.machine.validateForBlock(message, new AdmissionContext(ledger.height + 1, ledger.writer(),
                tipTimestamp));
    }

    static byte[] flipLastByte(byte[] bytes) {
        byte[] out = bytes.clone();
        out[out.length - 1] ^= 1;
        return out;
    }

    /** The cases and their admission codes ("" when admitted). */
    record Case(String name, AppMessage message, long tipTimestamp, String code) {
    }

    List<Case> cases() {
        l1.fund();
        long tip = T0 + 1_000;
        List<Case> cases = new ArrayList<>();
        IntentEnvelopeV1 good = pay(T0 + 60_000);
        cases.add(new Case("good", message(owner(alice, good)), tip, ""));
        PaymentsMessageV1.Owner signed = owner(alice, pay(T0 + 60_000));
        cases.add(new Case("bad owner signature",
                message(new PaymentsMessageV1.Owner(flipLastByte(signed.coseSign1()), signed.coseKey())), tip,
                "INVALID_INTENT"));
        cases.add(new Case("signed by another wallet", message(owner(bob, pay(T0 + 60_000))), tip,
                "UNAUTHENTICATED"));
        IntentEnvelopeV1.Domain other = new IntentEnvelopeV1.Domain(NETWORK_MAGIC, 0, "another-chain",
                Hash32.ofHex(GENESIS), "asset-payments");
        IntentEnvelopeV1 elsewhere = new IntentEnvelopeV1(other, AssetPaymentsContract.TRANSFER, alice.accountId(),
                OWNER, new byte[16], T0 + 60_000, AssetPaymentsStateMachineTest.transferBody(USDM, bob, 1));
        cases.add(new Case("wrong domain", message(owner(alice, elsewhere)), tip, "WRONG_DOMAIN"));
        cases.add(new Case("expired", message(owner(alice, pay(T0 + 500))), tip, "EXPIRED"));
        IntentEnvelopeV1 used = pay(T0 + 60_000);
        ledger.block(T0 + 2_000, intent(owner(alice, used)));
        cases.add(new Case("replayed", message(owner(alice, used)), T0 + 2_000, "REPLAYED"));
        TestWallet next = TestWallet.of(0x17);
        IntentEnvelopeV1 rotate = envelope(alice.accountId(), WalletAuthorizer.ROTATE_OWNER, OWNER, ++nonce,
                T0 + 60_000, WalletAuthorizer.rotationBody(next.credential()));
        PaymentsMessageV1.Rotation rotation = rotation(alice, next, rotate);
        cases.add(new Case("rotation", message(rotation), T0 + 2_000, ""));
        cases.add(new Case("rotation with a bad new signature", message(new PaymentsMessageV1.Rotation(
                rotation.currentSign1(), rotation.currentKey(), flipLastByte(rotation.newSign1()),
                rotation.newKey())), T0 + 2_000, "UNAUTHENTICATED"));
        byte[] sessionSeed = filled(32, 0x31);
        IntentEnvelopeV1 authorize = envelope(alice.accountId(), WalletAuthorizer.AUTHORIZE_SESSION, OWNER, ++nonce,
                T0 + 60_000, new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                        List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(USDM_VAULT,
                        BigInteger.valueOf(50), BigInteger.valueOf(1_000))), List.of(), T0 + 3_600_000).encode());
        ledger.block(T0 + 3_000, intent(owner(alice, authorize)));
        Hash32 grant = PaymentsRecords.AccountRecordV1.decode(ledger.get(AssetPaymentsContract.accountKey(
                alice.accountId())).orElseThrow()).grants().getFirst();
        cases.add(new Case("session", session(sessionSeed, grant, false), T0 + 3_000, ""));
        cases.add(new Case("session with a bad signature", session(sessionSeed, grant, true), T0 + 3_000,
                "UNAUTHENTICATED"));
        cases.add(new Case("session naming no grant", session(sessionSeed, Hash32.of(filled(32, 0x44)), false),
                T0 + 3_000, "UNAUTHENTICATED"));
        return cases;
    }

    AppMessage session(byte[] seed, Hash32 grant, boolean badSignature) {
        IntentEnvelopeV1 transfer = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(grant), ++nonce, T0 + 60_000,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 1));
        byte[] signature = WalletEd25519.sign(transfer.encode(), seed);
        return message(new PaymentsMessageV1.Session(transfer.encode(),
                badSignature ? flipLastByte(signature) : signature));
    }

    /** How many signatures each case verifies: one per distinct signature, none for a session naming no grant. */
    static int expectedChecks(Case c) {
        if (c.name().startsWith("rotation")) return 2;
        if (c.name().equals("session naming no grant")) return 0;
        return 1;
    }

    static String code(AdmissionResult result) {
        return result.isAccepted() ? "" : result.reason();
    }

    /** The intent admission as two separate calls: the structural check, then the kernel. */
    AdmissionResult asSeparateChecks(AppMessage message, long tipTimestamp) {
        AssetPaymentsStateMachine machine = (AssetPaymentsStateMachine) ledger.machine;
        AdmissionResult structural = machine.validate(message);
        if (!structural.isAccepted()) return structural;
        AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(CHAIN, settings());
        AssetPaymentsKernel kernel = new AssetPaymentsKernel(machine, parsed,
                new WalletAuthorizer(parsed.intentDomain(), parsed.maxIntentTtlMs()), false, (height, failure) -> { });
        return kernel.admitIntent(PaymentsMessageV1.decode(message.getBody()),
                new AdmissionContext(ledger.height + 1, ledger.writer(), tipTimestamp));
    }

    @Test
    void refusalCodesAreTheSameAsTheSeparateChecks() {
        for (Case c : cases()) {
            assertThat(code(admit(c.message(), c.tipTimestamp()))).as(c.name()).isEqualTo(c.code());
            assertThat(code(asSeparateChecks(c.message(), c.tipTimestamp()))).as(c.name() + " as separate checks")
                    .isEqualTo(c.code());
        }
    }

    /**
     * Counts the signatures admission computes, with a verifier and a memory of the test's own: each distinct signature
     * once, however many of admission's rules check it, and none when the same message is admitted again.
     */
    @Test
    void admissionVerifiesEachSignatureOnce() {
        for (Case c : cases()) {
            AtomicInteger checks = new AtomicInteger();
            WalletEd25519.withVerifier((signature, bytes, key) -> {
                checks.incrementAndGet();
                return WalletEd25519.verifyUncached(signature, bytes, key);
            }, () -> {
                assertThat(code(admit(c.message(), c.tipTimestamp()))).as(c.name()).isEqualTo(c.code());
                assertThat(checks.get()).as(c.name()).isEqualTo(expectedChecks(c));
                assertThat(code(admit(c.message(), c.tipTimestamp()))).as(c.name()).isEqualTo(c.code());
                assertThat(checks.get()).as(c.name() + " again").isEqualTo(expectedChecks(c));
                return null;
            });
        }
    }

    @Test
    void aVerifierExceptionIsARejection() {
        for (Case c : cases()) {
            if (!c.code().isEmpty()) continue;
            // Every check throws: the intent is refused exactly as one whose signature does not verify
            // ("bad owner signature"), as the separate checks refuse it when their check throws.
            AdmissionResult failing = WalletEd25519.withVerifier((signature, bytes, key) -> {
                throw new IllegalStateException("verifier unavailable");
            }, () -> admit(c.message(), c.tipTimestamp()));
            // validate() checks an owner or rotation signature itself; a session signature is checked by authorize.
            assertThat(code(failing)).as(c.name())
                    .isEqualTo(c.name().startsWith("session") ? "UNAUTHENTICATED" : "INVALID_INTENT");
            // Nothing was kept: the intent is admitted once the verifier answers.
            assertThat(code(admit(c.message(), c.tipTimestamp()))).as(c.name()).isEmpty();
        }
    }
}
