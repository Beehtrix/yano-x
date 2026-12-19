package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-067 D6, D13: the payments driver reads its intents' predicted keys ahead once per block, after its prologue,
 * and only through a context the runtime bound. The read-ahead itself never changes an outcome; the parity runs are
 * {@link AssetPaymentsParallelParityTest}.
 */
class AssetPaymentsPrefetchTest {
    final AssetPaymentsStateMachineTest chain = new AssetPaymentsStateMachineTest();
    final PaymentsHarness ledger = chain.ledger;
    final TestWallet alice = chain.alice;
    final TestWallet bob = chain.bob;
    final TestWallet carol = TestWallet.of(3);
    final List<List<byte[]>> prefetched = new ArrayList<>();

    void record(Collection<byte[]> keys) {
        prefetched.add(List.copyOf(keys));
    }

    @Test
    void theBlocksIntentsArePredictedOnceWithEveryKeyATransferReads() {
        chain.fund();
        byte[] sessionSeed = filled(32, 0x44);
        IntentEnvelopeV1 grant = chain.env(alice, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                        List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.valueOf(50), BigInteger.valueOf(50))),
                        List.of(), T0 + 50_000).encode());
        ledger.block(T0 + 2_000, intent(owner(alice, grant)));
        Hash32 grantId = intentId(grant);

        ledger.executorThreads = 0; // the ledger reads ahead only without the executor (executorParityTest)
        ledger.prefetch = this::record;
        IntentEnvelopeV1 pay = chain.env(alice, AssetPaymentsContract.TRANSFER,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 5));
        IntentEnvelopeV1 sessionPay = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(grantId), ++chain.nonce, AssetPaymentsStateMachineTest.EXPIRY,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 3));
        IntentEnvelopeV1 registerCarol = chain.env(carol, WalletAuthorizer.REGISTER_ACCOUNT,
                PaymentsBodies.REGISTER_ACCOUNT);
        ledger.block(T0 + 3_000, intent(owner(alice, pay)), intent(session(sessionSeed, sessionPay)),
                intent(owner(carol, registerCarol)),
                new Message(AssetPaymentsContract.INTENT_TOPIC, new byte[] {1, 2, 3}));

        assertThat(ledger.receipt(pay).orElseThrow().outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(ledger.receipt(sessionPay).orElseThrow().outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(ledger.receipt(registerCarol).orElseThrow().outcome())
                .isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(prefetched).hasSize(1);
        List<byte[]> keys = prefetched.getFirst();
        Set<ByteBuffer> distinct = new HashSet<>();
        keys.forEach(key -> distinct.add(ByteBuffer.wrap(key)));
        assertThat(distinct).as("each key once").hasSameSizeAs(keys);
        assertThat(distinct).contains(
                wrap(AssetPaymentsContract.exitModeKey()),
                wrap(PaymentsHarness.INTENT_WINDOW.metaKey()),
                wrap(AssetPaymentsContract.accountKey(alice.accountId())),
                wrap(AssetPaymentsContract.accountKey(bob.accountId())),
                wrap(AssetPaymentsContract.accountKey(carol.accountId())),
                wrap(AssetPaymentsContract.intentMarkerKey(intentId(pay))),
                wrap(AssetPaymentsContract.intentMarkerKey(intentId(sessionPay))),
                wrap(AssetPaymentsContract.intentMarkerKey(intentId(registerCarol))),
                wrap(AssetPaymentsContract.grantKey(grantId)),
                wrap(AssetPaymentsContract.usageKey(grantId, USDM_VAULT)),
                wrap(AssetPaymentsContract.registryKey(USDM_VAULT)),
                wrap(KEYS.exitLeafKey(USDM_VAULT, alice.accountId())),
                wrap(KEYS.exitLeafKey(USDM_VAULT, bob.accountId())),
                wrap(AssetPaymentsContract.controlsKey(USDM_VAULT)),
                wrap(AssetPaymentsContract.issuerPauseKey(USDM_VAULT)),
                wrap(AssetPaymentsContract.accountHoldKey(alice.accountId())),
                wrap(AssetPaymentsContract.accountHoldKey(bob.accountId())),
                wrap(AssetPaymentsContract.frozenKey(USDM_VAULT, alice.accountId())),
                wrap(AssetPaymentsContract.frozenKey(USDM_VAULT, bob.accountId())));
    }

    @Test
    void aBlockWithoutIntentsOrWithoutABoundContextReadsNothingAhead() {
        ledger.executorThreads = 0; // the ledger reads ahead only without the executor (executorParityTest)
        ledger.prefetch = this::record;
        chain.fund(); // a block of registrations, then a block of deposits only
        assertThat(prefetched).hasSize(1);
        prefetched.clear();
        ledger.block(T0 + 2_000);
        assertThat(prefetched).isEmpty();

        ledger.prefetch = null;
        IntentEnvelopeV1 pay = chain.env(alice, AssetPaymentsContract.TRANSFER,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 5));
        ledger.block(T0 + 3_000, intent(owner(alice, pay)));
        assertThat(ledger.receipt(pay).orElseThrow().outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(prefetched).isEmpty();
    }

    @Test
    void aMalformedEnvelopeOrTransferBodyIsPredictedNoFurtherAndNeverThrows() {
        chain.fund();
        ledger.executorThreads = 0; // the ledger reads ahead only without the executor (executorParityTest)
        ledger.prefetch = this::record;
        // A well-formed session wrapper around bytes that are no envelope: nothing of it can be predicted.
        PaymentsMessageV1.Session garbage = new PaymentsMessageV1.Session(new byte[] {(byte) 0xa1, 1}, new byte[64]);
        ledger.block(T0 + 2_000, intent(garbage));
        assertThat(set(prefetched.getFirst())).containsExactlyInAnyOrder(
                wrap(AssetPaymentsContract.exitModeKey()), wrap(PaymentsHarness.INTENT_WINDOW.metaKey()));

        // A signed, well-formed envelope whose body (the CBOR array [1]) is no transfer: its account and marker only.
        prefetched.clear();
        IntentEnvelopeV1 badBody = chain.env(alice, AssetPaymentsContract.TRANSFER, new byte[] {(byte) 0x81, 1});
        ledger.block(T0 + 3_000, intent(owner(alice, badBody)));
        assertThat(set(prefetched.getFirst())).containsExactlyInAnyOrder(
                wrap(AssetPaymentsContract.exitModeKey()), wrap(PaymentsHarness.INTENT_WINDOW.metaKey()),
                wrap(AssetPaymentsContract.accountKey(alice.accountId())),
                wrap(AssetPaymentsContract.intentMarkerKey(intentId(badBody))));
        assertThat(ledger.receipt(badBody).orElseThrow().reason()).isEqualTo("BAD_BODY");
    }

    private static Set<ByteBuffer> set(List<byte[]> keys) {
        Set<ByteBuffer> out = new HashSet<>();
        keys.forEach(key -> out.add(ByteBuffer.wrap(key)));
        return out;
    }

    private static ByteBuffer wrap(byte[] key) {
        return ByteBuffer.wrap(key);
    }
}
