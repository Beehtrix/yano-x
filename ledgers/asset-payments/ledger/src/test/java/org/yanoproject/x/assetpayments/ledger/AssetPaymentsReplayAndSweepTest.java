package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-059 D14 (r28): replay protection rests on the single-use marker alone; admission refuses an intent only once
 * the committed tip is past its {@code notAfterMs}; and the marker sweep keeps pace with sustained traffic.
 */
class AssetPaymentsReplayAndSweepTest {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    static final long SKEW = AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS;
    static final long DAY = 86_400_000L;

    final TestWallet alice = TestWallet.of(1);
    int nonce;

    IntentEnvelopeV1 register(long notAfter) {
        return envelope(alice.accountId(), WalletAuthorizer.REGISTER_ACCOUNT, OWNER, ++nonce, notAfter,
                PaymentsBodies.REGISTER_ACCOUNT);
    }

    static AppMessage appMessage(PaymentsMessageV1 intent, int sequence) {
        byte[] body = intent.encode();
        byte[] sender = DEFAULT_SENDER;
        return AppMessage.builder().messageId(AppMessage.computeMessageId(CHAIN, AssetPaymentsContract.INTENT_TOPIC,
                        sender, sequence, 4_000_000_000L, body)).chainId(CHAIN)
                .topic(AssetPaymentsContract.INTENT_TOPIC)
                .sender(sender).senderSeq(sequence).expiresAt(4_000_000_000L).body(body).authScheme(0)
                .authProof(new byte[64]).build();
    }

    static AdmissionResult admit(PaymentsHarness ledger, AppMessage message, long tipTimestamp) {
        return ledger.machine.validateForBlock(message, new AdmissionContext(ledger.height + 1, ledger.writer(),
                tipTimestamp));
    }

    // ------------------------------------------------------------------ admission (G2, framework addition 16)

    @Test
    void anIdleChainWhoseTipIsDaysOldAdmitsAFreshIntentWithAShortTtl() {
        PaymentsHarness ledger = new PaymentsHarness();
        ledger.block(T0);
        long now = T0 + 3 * DAY;
        IntentEnvelopeV1 fresh = register(now + 30_000);
        AppMessage message = appMessage(owner(alice, fresh), 1);
        // notAfterMs - tip is three days, far past max-intent-ttl-ms: the cap is apply's, against the block time.
        assertThat(admit(ledger, message, ledger.lastTimestamp).isAccepted()).isTrue();
        ledger.block(now, intent(owner(alice, fresh)));
        assertThat(ledger.receipt(fresh)).get().extracting(PaymentsRecords.ReceiptV1::outcome)
                .isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
    }

    @Test
    void admissionRefusesOnlyAnIntentWhoseNotAfterIsBeforeTheTip() {
        PaymentsHarness ledger = new PaymentsHarness();
        ledger.block(T0);
        IntentEnvelopeV1 envelope = register(T0 + 10_000);
        AppMessage message = appMessage(owner(alice, envelope), 1);
        assertThat(admit(ledger, message, T0 + 10_000).isAccepted()).isTrue();
        AdmissionResult late = admit(ledger, message, T0 + 10_001);
        assertThat(late.isAccepted()).isFalse();
        assertThat(late.reason()).isEqualTo("EXPIRED");
        // The context-free overload judges no clock, as before.
        assertThat(ledger.machine.validateForBlock(message, ledger.height + 1, ledger.writer()).isAccepted())
                .isTrue();
        // A forged signature is still refused first.
        byte[] forged = owner(alice, envelope).encode();
        forged[forged.length - 70] ^= 1;
        assertThat(admit(ledger, appMessage(PaymentsMessageV1.decode(forged), 2), T0).isAccepted()).isFalse();
    }

    @Test
    void aComponentKernelAdmitsAgainstItsCommittedViewAndTheTip() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put("machines.asset-payments.component-id", "payments");
        PaymentsHarness ledger = new PaymentsHarness(settings);
        ledger.block(T0);
        @SuppressWarnings("unchecked")
        TransitionKernel<PaymentsMessageV1, ?> kernel = (TransitionKernel<PaymentsMessageV1, ?>)
                ledger.machine.transitionKernel().orElseThrow();
        IntentEnvelopeV1 envelope = register(T0 + 10_000);
        PaymentsMessageV1 command = owner(alice, envelope);
        assertThat(kernel.admit(command, new AdmissionContext(2, ledger.writer(), T0 + 3 * DAY)).reason())
                .isEqualTo("EXPIRED");
        assertThat(kernel.admit(command, new AdmissionContext(2, ledger.writer(), T0)).isAccepted()).isTrue();
        ledger.block(T0 + 1_000, intent(command));
        assertThat(ledger.receipt(envelope)).isPresent();
        assertThat(kernel.admit(command, new AdmissionContext(3, ledger.writer(), T0 + 1_000)).reason())
                .isEqualTo("REPLAYED");
    }

    /**
     * D12: the order of admission's refusals. Authentication comes first, so a bad signature on an expired envelope
     * is refused as unauthenticated; expiry comes before the marker, so a signed, expired intent whose marker still
     * exists is refused as expired.
     */
    @Test
    void admissionAuthenticatesFirstThenJudgesExpiryThenTheMarker() {
        PaymentsHarness ledger = new PaymentsHarness();
        long notAfter = T0 + 20_000;
        IntentEnvelopeV1 envelope = register(notAfter);
        PaymentsMessageV1.Owner signed = owner(alice, envelope);
        byte[] badSignature = signed.coseSign1();
        badSignature[badSignature.length - 1] ^= 1;
        PaymentsMessageV1.Owner forged = new PaymentsMessageV1.Owner(badSignature, signed.coseKey());
        // The standalone ledger verifies an owner's COSE signature structurally, before any clock or state.
        assertThat(admit(ledger, appMessage(forged, 1), notAfter + 1).reason()).isEqualTo("INVALID_INTENT");
        ledger.block(T0, intent(signed));
        assertThat(ledger.get(AssetPaymentsContract.usedKey(intentId(envelope)))).isPresent();
        assertThat(admit(ledger, appMessage(signed, 2), notAfter).reason()).isEqualTo("REPLAYED");
        assertThat(admit(ledger, appMessage(signed, 2), notAfter + 1).reason()).isEqualTo("EXPIRED");
        assertThat(admit(ledger, appMessage(forged, 3), notAfter + 1).reason()).isEqualTo("INVALID_INTENT");

        // A composite's component kernel: the same order, the signature refused as unauthenticated.
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put("machines.asset-payments.component-id", "payments");
        PaymentsHarness component = new PaymentsHarness(settings);
        component.block(T0, intent(signed));
        @SuppressWarnings("unchecked")
        TransitionKernel<PaymentsMessageV1, ?> kernel = (TransitionKernel<PaymentsMessageV1, ?>)
                component.machine.transitionKernel().orElseThrow();
        AdmissionContext late = new AdmissionContext(2, component.writer(), notAfter + 1);
        assertThat(component.get(AssetPaymentsContract.usedKey(intentId(envelope)))).isPresent();
        assertThat(kernel.admit(forged, late).reason()).isEqualTo("UNAUTHENTICATED");
        assertThat(kernel.admit(signed, late).reason()).isEqualTo("EXPIRED");
        assertThat(kernel.admit(signed, new AdmissionContext(2, component.writer(), notAfter)).reason())
                .isEqualTo("REPLAYED");
    }

    // ------------------------------------------------------------------ replay without receipts in state

    @Test
    void aReplayIsRefusedByTheMarkerBeforePruningAndAsExpiredAfterIt() {
        PaymentsHarness ledger = new PaymentsHarness();
        long notAfter = T0 + 20_000;
        IntentEnvelopeV1 envelope = register(notAfter);
        PaymentsHarness.Message message = intent(owner(alice, envelope));
        ledger.block(T0, message);
        Hash32 id = intentId(envelope);
        assertThat(ledger.blockOutcomes).hasSize(1);
        assertThat(ledger.get(AssetPaymentsContract.receiptKey(id))).isEmpty();
        // Up to and at notAfterMs + skew the marker stays and refuses the replay; no second receipt is emitted.
        ledger.block(notAfter, message);
        assertThat(ledger.blockOutcomes).isEmpty();
        ledger.block(notAfter + SKEW, message);
        assertThat(ledger.blockOutcomes).isEmpty();
        assertThat(ledger.get(AssetPaymentsContract.usedKey(id))).isPresent();
        assertThat(admit(ledger, appMessage(owner(alice, envelope), 1), notAfter).reason()).isEqualTo("REPLAYED");
        // One millisecond later the marker is pruned, and every later block refuses the intent as expired.
        ledger.block(notAfter + SKEW + 1, message);
        assertThat(ledger.get(AssetPaymentsContract.usedKey(id))).isEmpty();
        assertThat(ledger.blockOutcomes).isEmpty();
        assertThat(ledger.outcomes).hasSize(1);
        assertThat(admit(ledger, appMessage(owner(alice, envelope), 1), notAfter + SKEW + 1).reason())
                .isEqualTo("EXPIRED");
    }

    // ------------------------------------------------------------------ the sweep budget (R14, R27)

    @Test
    void theBudgetIsTwiceTheBlocksMessagesWithAFloorOf64() {
        assertThat(AssetPaymentsContract.pruneBudget(0)).isEqualTo(64);
        assertThat(AssetPaymentsContract.pruneBudget(32)).isEqualTo(64);
        assertThat(AssetPaymentsContract.pruneBudget(33)).isEqualTo(66);
        assertThat(AssetPaymentsContract.pruneBudget(2_000)).isEqualTo(4_000);
        assertThat(AssetPaymentsContract.pruneBudget(Integer.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
    }

    /**
     * Sustained traffic above the old fixed budget of 64, with mixed expiries: while traffic lasts, every marker is
     * gone by the FIFO bound (written at {@code t}, removable by {@code t + maxIntentTtlMs + maxForwardSkewMs}), and
     * state holds at most the markers of that window plus one block's writes. Once traffic stops, the budget falls back
     * to its floor of 64 and the tail drains at that rate: a lull only delays removals.
     */
    @Test
    void underSustainedTrafficWithMixedExpiriesEveryMarkerGoesByTheFifoBound() {
        long ttl = 20_000;
        int perBlock = 100;
        int blocks = 45;
        Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
        settings.put("machines.asset-payments.max-intent-ttl-ms", String.valueOf(ttl));
        PaymentsHarness ledger = new PaymentsHarness(settings);
        Map<Hash32, Long> written = new LinkedHashMap<>();
        long time = T0;
        for (int block = 0; block < blocks; block++) {
            time += 1_000;
            List<PaymentsHarness.Message> messages = new ArrayList<>();
            List<Hash32> ids = new ArrayList<>();
            for (int i = 0; i < perBlock; i++) {
                // Expiries mixed across the whole TTL, long ones ahead of short ones in the queue.
                long notAfter = time + SKEW + 1 + ((long) (perBlock - i) * 7_919 % (ttl - SKEW));
                IntentEnvelopeV1 envelope = register(notAfter);
                messages.add(intent(owner(alice, envelope)));
                ids.add(intentId(envelope));
            }
            ledger.block(time, messages.toArray(PaymentsHarness.Message[]::new));
            for (Hash32 id : ids) written.put(id, time);
            assertThat(ledger.blockOutcomes).hasSize(perBlock);
            long live = 0;
            for (Map.Entry<Hash32, Long> entry : written.entrySet()) {
                boolean present = ledger.get(AssetPaymentsContract.usedKey(entry.getKey())).isPresent();
                if (present) live++;
                if (entry.getValue() + ttl + SKEW < time) {
                    assertThat(present).as("a marker written at %d is past the FIFO bound at %d", entry.getValue(),
                            time).isFalse();
                }
            }
            assertThat(live).isLessThanOrEqualTo((ttl + SKEW) / 1_000 * perBlock + perBlock);
        }
        // The lull: empty blocks remove at least the floor of 64 a block until the queue is empty.
        long remaining = remaining(ledger);
        while (remaining > 0) {
            time += ttl + SKEW;
            ledger.block(time);
            long now = remaining(ledger);
            assertThat(remaining - now).isEqualTo(Math.min(remaining, AssetPaymentsContract.MAX_PRUNE_PER_BLOCK));
            remaining = now;
        }
        assertThat(written.keySet()).noneMatch(id -> ledger.get(AssetPaymentsContract.usedKey(id)).isPresent());
    }

    private static long remaining(PaymentsHarness ledger) {
        long[] meta = PaymentsRecords.decodeU64s(ledger.get(AssetPaymentsContract.usedQueueMetaKey()).orElseThrow(),
                2);
        return meta[1] - meta[0];
    }
}
