package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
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
 * ADR-071 D6 (M5): replay protection rests on the intents' replay window alone; admission refuses an intent only once
 * the committed tip is past its {@code notAfterMs}; the window's sweep keeps pace with sustained traffic and drains a
 * burst; and no key of the retired used-intent queue is ever written (T10).
 */
class AssetPaymentsReplayAndSweepTest {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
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
     * is refused as unauthenticated; expiry comes before the marker, so a signed, expired intent whose window marker
     * still exists is refused as expired.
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
        assertThat(ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(envelope)))).isPresent();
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
        assertThat(component.get(AssetPaymentsContract.intentMarkerKey(intentId(envelope)))).isPresent();
        assertThat(kernel.admit(forged, late).reason()).isEqualTo("UNAUTHENTICATED");
        assertThat(kernel.admit(signed, late).reason()).isEqualTo("EXPIRED");
        assertThat(kernel.admit(signed, new AdmissionContext(2, component.writer(), notAfter)).reason())
                .isEqualTo("REPLAYED");
    }

    // ------------------------------------------------------------------ replay without receipts in state

    /**
     * I5: the window's marker refuses a replay while it exists; it is swept only in a block whose timestamp is past the
     * intent's {@code notAfterMs}, and from then on every block refuses the intent as expired. No second receipt is
     * ever emitted.
     */
    @Test
    void aReplayIsRefusedByTheMarkerBeforeTheSweepAndAsExpiredAfterIt() {
        PaymentsHarness ledger = new PaymentsHarness();
        long notAfter = T0 + 20_000;
        IntentEnvelopeV1 envelope = register(notAfter);
        PaymentsHarness.Message message = intent(owner(alice, envelope));
        ledger.block(T0, message);
        Hash32 id = intentId(envelope);
        assertThat(ledger.blockOutcomes).hasSize(1);
        assertThat(ledger.get(AssetPaymentsContract.receiptKey(id))).isEmpty();
        assertThat(INTENT_WINDOW.expiryOf(ledger::get, id.bytes())).contains(notAfter);
        // The intent-used view answers the marker's value, [not_after_ms].
        assertThat(PaymentsViewQueries.decodeSingle(ledger.query(PaymentsViewQueries.INTENT_USED, id.bytes())))
                .hasValueSatisfying(value -> assertThat(value).isEqualTo(PaymentsRecords.encodeU64s(notAfter)));
        // Up to and at notAfterMs the marker stays and refuses the replay; no second receipt is emitted.
        ledger.block(T0 + 1_000, message);
        assertThat(ledger.blockOutcomes).isEmpty();
        ledger.block(notAfter, message);
        assertThat(ledger.blockOutcomes).isEmpty();
        assertThat(ledger.get(AssetPaymentsContract.intentMarkerKey(id))).isPresent();
        assertThat(admit(ledger, appMessage(owner(alice, envelope), 1), notAfter).reason()).isEqualTo("REPLAYED");
        // One millisecond later the marker is swept, and every later block refuses the intent as expired.
        ledger.block(notAfter + 1, message);
        assertThat(ledger.get(AssetPaymentsContract.intentMarkerKey(id))).isEmpty();
        assertThat(PaymentsViewQueries.decodeSingle(ledger.query(PaymentsViewQueries.INTENT_USED, id.bytes())))
                .isEmpty();
        assertThat(ledger.blockOutcomes).isEmpty();
        assertThat(ledger.outcomes).hasSize(1);
        assertThat(admit(ledger, appMessage(owner(alice, envelope), 1), notAfter + 1).reason())
                .isEqualTo("EXPIRED");
        ledger.block(notAfter + 2, message);
        assertThat(ledger.outcomes).hasSize(1);
    }

    /**
     * The window's span is {@code max-intent-ttl-ms}, the authorizer's TTL cap: an intent expiring exactly at the cap
     * is recorded, one millisecond further is refused as the TTL refusal ({@code UNAUTHENTICATED}: no write, no
     * receipt), and the window's own answer for it is {@code TOO_FAR}.
     */
    @Test
    void theWindowSpanIsTheIntentTtlCapAndTooFarIsTheTtlRefusal() {
        long ttl = 20_000;
        Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
        settings.put("machines.asset-payments.max-intent-ttl-ms", String.valueOf(ttl));
        PaymentsHarness ledger = new PaymentsHarness(settings);
        ledger.block(T0);
        long now = T0 + 1_000;
        IntentEnvelopeV1 tooFar = register(now + ttl + 1);
        IntentEnvelopeV1 atCap = register(now + ttl);
        ReplayWindow window = AssetPaymentsContract.intentWindow(ttl);
        assertThat(window.maxSpan()).isEqualTo(ttl);
        assertThat(window.check(ledger::get, intentId(tooFar).bytes(), now + ttl + 1, now))
                .isEqualTo(ReplayWindow.Admission.TOO_FAR);
        byte[] digest = ledger.digest();
        ledger.block(now, intent(owner(alice, tooFar)));
        assertThat(ledger.blockOutcomes).isEmpty();
        assertThat(ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(tooFar)))).isEmpty();
        assertThat(counters(ledger)).containsEntry("intents.unauthenticated", 1L);
        assertThat(windowKeys(ledger)).isEmpty();
        assertThat(ledger.digest()).isEqualTo(digest);
        ledger.block(now + 1, intent(owner(alice, atCap)));
        assertThat(ledger.blockOutcomes).hasSize(1);
        assertThat(INTENT_WINDOW.expiryOf(ledger::get, intentId(atCap).bytes())).contains(now + ttl);
    }

    /**
     * ADR-071 D6: what a block writes to the window. Every recorded intent (accepted or refused) has its one marker,
     * and the block one bucket with its ids sorted by their bytes and the bucket's latest {@code notAfterMs}, and the
     * meta. An intent that does not authenticate, is replayed or is malformed writes nothing.
     */
    @Test
    void aBlockWritesOneMarkerPerRecordedIntentAndOneSortedBucket() {
        PaymentsHarness ledger = new PaymentsHarness();
        List<IntentEnvelopeV1> recorded = new ArrayList<>();
        List<PaymentsHarness.Message> messages = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            IntentEnvelopeV1 envelope = register(T0 + 30_000 + i * 1_000L);
            recorded.add(envelope);
            messages.add(intent(owner(alice, envelope)));
        }
        // Every registration after the first is a business refusal (already registered): recorded too. A replay
        // within the block and a forged signature are not.
        messages.add(intent(owner(alice, recorded.getFirst())));
        IntentEnvelopeV1 forgedEnvelope = register(T0 + 40_000);
        byte[] forged = owner(alice, forgedEnvelope).encode();
        forged[forged.length - 70] ^= 1;
        messages.add(new PaymentsHarness.Message(AssetPaymentsContract.INTENT_TOPIC, forged));
        ledger.block(T0, messages.toArray(PaymentsHarness.Message[]::new));
        assertThat(ledger.blockOutcomes).hasSize(6);
        for (IntentEnvelopeV1 envelope : recorded) {
            assertThat(INTENT_WINDOW.expiryOf(ledger::get, intentId(envelope).bytes()))
                    .contains(envelope.notAfterMs());
        }
        assertThat(ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(forgedEnvelope)))).isEmpty();
        assertThat(INTENT_WINDOW.meta(ledger::get)).isEqualTo(new ReplayWindow.Meta(0, 0, 1));
        List<byte[]> ids = recorded.stream().map(envelope -> intentId(envelope).bytes())
                .sorted(java.util.Arrays::compareUnsigned).toList();
        byte[] bucket = org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter.encode(w -> {
            w.writeArrayHeader(2).writeUint(T0 + 35_000).writeArrayHeader(ids.size());
            ids.forEach(w::writeBytes);
        });
        assertThat(ledger.get(INTENT_WINDOW.bucketKey(0))).hasValueSatisfying(value -> assertThat(value)
                .isEqualTo(bucket));
        // Exactly the markers, the bucket and the meta: 6 + 2 window keys.
        assertThat(windowKeys(ledger)).hasSize(8);
        // A block without intents writes nothing to the window.
        java.util.TreeMap<String, byte[]> before = new java.util.TreeMap<>(windowState(ledger));
        ledger.block(T0 + 1_000);
        assertThat(windowState(ledger)).containsExactlyEntriesOf(before);
    }

    /**
     * The merge records an intent in the window only after its writes are committed, and the decision has already
     * read the marker as absent and applied the window's bounds; so a merge the window refuses is a broken invariant,
     * not an intent's outcome: it fails the block (nothing of the attempt is kept) and emits no receipt.
     */
    @Test
    void aMergeTheWindowRefusesFailsTheBlockAndEmitsNoReceipt() {
        PaymentsHarness ledger = new PaymentsHarness();
        AssetPaymentsStateMachine machine = (AssetPaymentsStateMachine) ledger.machine;
        java.util.TreeMap<String, byte[]> state = new java.util.TreeMap<>();
        org.yanoproject.x.assets.contracts.AssetAccounts.Store store =
                new org.yanoproject.x.assets.contracts.AssetAccounts.Store() {
                    @Override public java.util.Optional<byte[]> get(byte[] key) {
                        return java.util.Optional.ofNullable(state.get(java.util.HexFormat.of().formatHex(key)));
                    }
                    @Override public void put(byte[] key, byte[] value) {
                        state.put(java.util.HexFormat.of().formatHex(key), value);
                    }
                    @Override public void delete(byte[] key) { state.remove(java.util.HexFormat.of().formatHex(key)); }
                };
        Hash32 id = Hash32.of(PaymentsHarness.filled(32, 0x42));
        ReplayWindow.BlockWork work = AssetPaymentsContract.intentWindow(600_000).open(StagedStore.window(store), T0);
        assertThat(work.insert(id.bytes(), T0 + 1_000)).isEqualTo(ReplayWindow.Admission.ADMITTED);
        List<byte[]> emitted = new ArrayList<>();
        var recorded = new AssetPaymentsStateMachine.IntentDecision.Recorded(List.of(), id, T0 + 1_000,
                List.of(new org.yanoproject.x.framework.api.appchain.transition.TransitionPlan.Outcome(id.bytes(),
                        new byte[] {1})), "intents.accepted.TRANSFER");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> machine.mergeIntent(recorded, store, 1,
                        (key, body) -> emitted.add(body), work))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("REPLAYED");
        assertThat(emitted).isEmpty();
        assertThat(work.inserted()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ the sweep budget (R14, R27)

    /** ADR-066 D3: the issuer commands' marker budget. The intents' window has its own (ADR-071 D6). */
    @Test
    void theIssuerBudgetIsTwiceTheBlocksMessagesWithAFloorOf64() {
        assertThat(AssetPaymentsContract.pruneBudget(0)).isEqualTo(64);
        assertThat(AssetPaymentsContract.pruneBudget(32)).isEqualTo(64);
        assertThat(AssetPaymentsContract.pruneBudget(33)).isEqualTo(66);
        assertThat(AssetPaymentsContract.pruneBudget(2_000)).isEqualTo(4_000);
        assertThat(AssetPaymentsContract.pruneBudget(Integer.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
    }

    /**
     * T16, T17, I7 at unit scale: sustained traffic with mixed expiries, then a burst at four times the rate, then
     * sustained traffic again, then a lull. At a steady rate a marker written at block time {@code t} is gone in the
     * first block past {@code t + max-intent-ttl-ms} (every bucket ahead of it has expired by then, and each block's
     * budget, twice what it inserted, covers what expires). After the rate drops the burst's markers drain at the
     * budget and the backlog stays bounded (ADR-071, sweep backlog). In the lull the budget falls to its floor of 64
     * and the backlog drains at that rate. No key of the retired used-intent queue is ever written.
     */
    @Test
    void underSustainedTrafficAndABurstEveryMarkerGoesByTheSpanAndTheBacklogDrains() {
        long ttl = 20_000;
        Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
        settings.put("machines.asset-payments.max-intent-ttl-ms", String.valueOf(ttl));
        PaymentsHarness ledger = new PaymentsHarness(settings);
        Map<Hash32, Long> written = new LinkedHashMap<>();
        long time = T0;
        long burstStart = T0 + 31_000;
        long peak = 0;
        for (int block = 0; block < 60; block++) {
            int perBlock = block >= 30 && block < 40 ? 400 : 100; // the burst
            time += 1_000;
            List<PaymentsHarness.Message> messages = new ArrayList<>();
            List<Hash32> ids = new ArrayList<>();
            for (int i = 0; i < perBlock; i++) {
                // Expiries mixed across the whole TTL, long ones ahead of short ones in the block.
                long notAfter = time + 1 + ((long) (perBlock - i) * 7_919 % (ttl - 1));
                IntentEnvelopeV1 envelope = register(notAfter);
                messages.add(intent(owner(alice, envelope)));
                ids.add(intentId(envelope));
            }
            ledger.block(time, messages.toArray(PaymentsHarness.Message[]::new));
            for (Hash32 id : ids) written.put(id, time);
            assertThat(ledger.blockOutcomes).hasSize(perBlock);
            long live = 0;
            for (Map.Entry<Hash32, Long> entry : written.entrySet()) {
                boolean present = ledger.get(AssetPaymentsContract.intentMarkerKey(entry.getKey())).isPresent();
                if (present) live++;
                if (entry.getValue() + ttl < time && entry.getValue() < burstStart) {
                    assertThat(present).as("a marker written at %d is past the span at %d", entry.getValue(), time)
                            .isFalse();
                }
            }
            // One span of the burst's rate, plus the block's own.
            assertThat(live).isLessThanOrEqualTo(ttl / 1_000 * 400 + perBlock);
            peak = Math.max(peak, live);
            assertThat(retiredKeys(ledger)).isEmpty();
        }
        assertThat(peak).isGreaterThan(ttl / 1_000 * 100);
        // The lull: empty blocks remove at least the floor of 64 a block until the window is empty.
        long remaining = live(ledger, written.keySet());
        while (remaining > 0) {
            time += ttl;
            ledger.block(time);
            long now = live(ledger, written.keySet());
            assertThat(remaining - now).isEqualTo(Math.min(remaining, ReplayWindow.MIN_SWEEP_BUDGET));
            remaining = now;
        }
        ReplayWindow.Meta meta = INTENT_WINDOW.meta(ledger::get);
        assertThat(meta.headSeq()).isEqualTo(meta.tailSeq()).isEqualTo(60);
        assertThat(windowKeys(ledger)).containsExactly(java.util.HexFormat.of().formatHex(INTENT_WINDOW.metaKey()));
        assertThat(retiredKeys(ledger)).isEmpty();
    }

    private static long live(PaymentsHarness ledger, java.util.Collection<Hash32> ids) {
        return ids.stream().filter(id -> ledger.get(AssetPaymentsContract.intentMarkerKey(id)).isPresent()).count();
    }

    /** The state's keys under the intents' window ({@code ap/rw/intents/}), hex. */
    static List<String> windowKeys(PaymentsHarness ledger) {
        return List.copyOf(windowState(ledger).keySet());
    }

    static java.util.TreeMap<String, byte[]> windowState(PaymentsHarness ledger) {
        String prefix = hex("ap/rw/intents/");
        java.util.TreeMap<String, byte[]> out = new java.util.TreeMap<>();
        ledger.state.forEach((key, value) -> {
            if (key.startsWith(prefix)) out.put(key, value);
        });
        return out;
    }

    /** T10: keys of the retired used-intent marker and queue ({@code ap/used/}, {@code ap/used-queue*}). */
    static List<String> retiredKeys(PaymentsHarness ledger) {
        String used = hex("ap/used");
        return ledger.state.keySet().stream().filter(key -> key.startsWith(used)).toList();
    }

    private static String hex(String ascii) {
        return java.util.HexFormat.of().formatHex(ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> counters(PaymentsHarness ledger) {
        return (Map<String, Long>) ledger.machine.operationalStatus().get("counters");
    }
}
