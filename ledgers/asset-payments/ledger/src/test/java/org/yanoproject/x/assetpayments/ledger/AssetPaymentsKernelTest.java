package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.RuleFact;
import org.yanoproject.x.framework.api.appchain.transition.RuleValueView;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlans;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.envelope;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intentId;

/**
 * ADR-066 D7: the payments kernel as a composite component would call it ({@code transitionKernel()}): intents only,
 * a pure decision whose approved plan is exactly what the standalone machine commits, business refusals as
 * {@code Rejected(code)} that write nothing, the D8 verified facts and value views, the wire descriptors with the
 * signed parts as evidence, and the component-mode amount bound.
 */
class AssetPaymentsKernelTest {
    static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);

    @SuppressWarnings("unchecked")
    static TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel(Ledger ledger) {
        return (TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts>) ledger.ledger.machine
                .transitionKernel().orElseThrow();
    }

    /** A copy of the ledger's committed state as a component view, with reads failing where {@code failing} says. */
    static final class View implements AppStateWriter {
        final TreeMap<String, byte[]> state;
        Predicate<byte[]> failing = key -> false;

        View(PaymentsHarness ledger) {
            state = new TreeMap<>();
            ledger.state.forEach((key, value) -> state.put(key, value.clone()));
        }

        @Override public Optional<byte[]> get(byte[] key) {
            if (failing.test(key)) throw new IllegalStateException("store unavailable");
            return Optional.ofNullable(state.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
        }
        @Override public byte[] stateRoot() { return new byte[32]; }
        @Override public void put(byte[] key, byte[] value) { state.put(HexFormat.of().formatHex(key), value.clone()); }
        @Override public void delete(byte[] key) { state.remove(HexFormat.of().formatHex(key)); }
    }

    static boolean same(TreeMap<String, byte[]> left, TreeMap<String, byte[]> right) {
        return left.keySet().equals(right.keySet()) && left.entrySet().stream()
                .allMatch(entry -> java.util.Arrays.equals(entry.getValue(), right.get(entry.getKey())));
    }

    /** The context of the next block, at its height and block time. */
    static TransitionContext next(Ledger ledger) {
        return new TransitionContext(ledger.ledger.height + 1, ledger.now() + 1_000, 0, new byte[32],
                AssetPaymentsContract.INTENT_TOPIC, filled(32, 0x5e));
    }

    static PaymentsMessageV1 decode(PaymentsHarness.Message message) {
        return PaymentsMessageV1.decode(message.body());
    }

    Ledger funded(Map<String, String> settings) {
        Ledger ledger = new Ledger(settings);
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 100));
        return ledger;
    }

    @Test
    void theKernelDeclaresIntentsOnlyWithTheSignedPartsAsEvidence() {
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(new Ledger());
        assertThat(kernel.commands()).extracting(CommandDescriptor::commandName)
                .containsExactly("owner", "session", "rotation");
        for (CommandDescriptor command : kernel.commands()) {
            assertThat(command.layout()).isEqualTo(CommandDescriptor.Layout.ARRAY);
            assertThat(command.fields().subList(0, 2)).extracting(CommandDescriptor.Field::name)
                    .containsExactly("version", "kind");
            // G3: every field is evidence, the version and kind included, so a binding can only copy the message.
            assertThat(command.fields()).allMatch(field -> field.role() == CommandDescriptor.Role.EVIDENCE);
            assertThat(command.fields().subList(2, command.fields().size())).allMatch(field -> field.type()
                    == org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.Type.BYTES);
        }
        assertThat(kernel.commands().get(2).fields()).hasSize(6);
        assertThat(kernel.ruleFacts()).extracting(RuleFact::name).containsExactly("action", "account",
                "ownerKeyHash", "viaSession", "asset", "toAccount", "vaultId", "recipient", "amount");
        assertThat(kernel.ruleValueViews()).extracting(RuleValueView::namespace)
                .containsExactly("account", "hold", "frozen", "kyc", "balance");
        // D8: the intent outcome events, the after-commit events of the L1-driven steps, and every ledger setting.
        assertThat(kernel.events()).extracting(event -> event.eventId()).containsExactly(
                "asset-payments.transfer.accepted.v1", "asset-payments.withdrawal.reserved.v1",
                "asset-payments.session.authorized.v1");
        assertThat(kernel.afterCommitEvents()).extracting(event -> event.eventId()).containsExactly(
                "asset-payments.deposit.recorded.v1", "asset-payments.payout.confirmed.v1",
                "asset-payments.forced.recorded.v1");
        assertThat(kernel.configuration().settings()).hasSizeLessThanOrEqualTo(64);
        // The codec is the wire codec: what the ingress accepts is what the kernel decodes.
        PaymentsHarness.Message intent = new Ledger().chain.register(alice);
        assertThat(kernel.codec().encode(kernel.codec().decode(intent.body()))).isEqualTo(intent.body());
    }

    /** An approved plan is exactly what the standalone machine commits for the same intent at the same block. */
    @Test
    void anApprovedPlanIsWhatTheStandaloneMachineCommits() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 30);
        PaymentsHarness.Message message = ledger.chain.owner(alice, transfer);
        View view = new View(ledger.ledger);
        TransitionContext context = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(message), context, view);
        TransitionDecision decision = kernel.decide(decode(message), context, facts);
        assertThat(decision).isInstanceOf(TransitionDecision.Approved.class);
        // The decision wrote nothing to its view.
        assertThat(same(view.state, ledger.ledger.state)).isTrue();
        var plan = ((TransitionDecision.Approved) decision).plan();
        // ADR-059 r28: the receipt is the plan's one outcome record, never a state write.
        assertThat(plan.receipts()).isEmpty();
        assertThat(plan.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.lookupKey()).isEqualTo(intentId(transfer).bytes());
            assertThat(PaymentsRecords.ReceiptV1.decode(outcome.body()).outcome())
                    .isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        });
        assertThat(plan.consumptions()).anyMatch(write -> java.util.Arrays.equals(write.key(),
                AssetPaymentsContract.intentMarkerKey(intentId(transfer))));
        assertThat(plan.effects()).isEmpty();
        java.util.List<byte[]> emitted = new java.util.ArrayList<>();
        TransitionPlans.commit(plan, view, new AppEffectEmitter() {
            @Override public EffectId emit(EffectIntent intent) { throw new AssertionError("no effect"); }
            @Override public long pendingCount() { return 0; }
        }, (key, body) -> emitted.add(body));
        assertThat(emitted).singleElement().isEqualTo(plan.outcomes().getFirst().body());
        ledger.block(message);
        assertThat(ledger.chain.reason(transfer)).isEmpty();
        assertThat(ledger.ledger.blockOutcomes).singleElement().satisfies(record ->
                assertThat(record.body()).isEqualTo(plan.outcomes().getFirst().body()));
        assertThat(view.state.keySet()).isEqualTo(ledger.ledger.state.keySet());
        view.state.forEach((key, value) -> assertThat(value).as(key).isEqualTo(ledger.ledger.state.get(key)));
        Map<String, Object> values = kernel.ruleFactValues(decode(message), context, facts);
        assertThat(values).containsEntry("action", AssetPaymentsContract.TRANSFER).containsEntry("asset",
                USDM.toString()).containsEntry("amount", 30L).containsEntry("viaSession", false);
        assertThat((byte[]) values.get("account")).isEqualTo(alice.accountId());
        assertThat((byte[]) values.get("toAccount")).isEqualTo(bob.accountId());
        assertThat((byte[]) values.get("vaultId")).isEqualTo(USDM_VAULT.bytes());
        assertThat((byte[]) values.get("ownerKeyHash")).isEqualTo(alice.keyHash());
    }

    /**
     * Business refusals (the ADR-066 freeze among them) are {@code Rejected(code)} and write nothing; the kernel keeps
     * the receipt's asset and amount beside the rejection for the standalone driver, which still consumes the intent.
     */
    @Test
    void aBusinessRefusalIsRejectedWithItsReceiptContextAndConsumesNothingInTheKernel() {
        Ledger ledger = funded(ControlsFixture.settings());
        ledger.block(ledger.issuer(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON),
                ledger.nextCommand(), FREEZER));
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 7);
        PaymentsHarness.Message message = ledger.chain.owner(alice, transfer);
        View view = new View(ledger.ledger);
        TransitionContext context = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(message), context, view);
        TransitionDecision decision = kernel.decide(decode(message), context, facts);
        assertThat(decision).isInstanceOf(TransitionDecision.Rejected.class);
        assertThat(((TransitionDecision.Rejected) decision).rejection().code())
                .isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        AssetPaymentsKernel.Decided decided = facts.decided();
        assertThat(decided.disposition()).isEqualTo(AssetPaymentsKernel.Disposition.REFUSED);
        assertThat(decided.asset()).contains(USDM);
        assertThat(decided.amount()).isEqualTo(BigInteger.valueOf(7));
        assertThat(same(view.state, ledger.ledger.state)).isTrue();
        // Unconsumed: the same intent is still decided, not REPLAYED; the standalone machine consumes it.
        assertThat(view.get(AssetPaymentsContract.intentMarkerKey(intentId(transfer)))).isEmpty();
        ledger.block(message);
        assertThat(ledger.chain.reason(transfer)).isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        assertThat(ledger.ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(transfer)))).isPresent();
        View after = new View(ledger.ledger);
        assertThat(((TransitionDecision.Rejected) kernel.decide(decode(message), next(ledger),
                kernel.facts(decode(message), next(ledger), after))).rejection().code()).isEqualTo("REPLAYED");
    }

    @Test
    void anUnauthenticatedIntentIsRejectedAndASessionIntentCarriesViaSession() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 forged = ledger.transfer(alice, USDM, bob, 1);
        PaymentsHarness.Message wrongKey = PaymentsHarness.intent(PaymentsHarness.owner(bob, forged));
        TransitionContext context = next(ledger);
        View view = new View(ledger.ledger);
        assertThat(((TransitionDecision.Rejected) kernel.decide(decode(wrongKey), context,
                kernel.facts(decode(wrongKey), context, view))).rejection().code()).isEqualTo("UNAUTHENTICATED");

        byte[] seed = filled(32, 0x55);
        byte[] sessionKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        IntentEnvelopeV1 grant = ledger.chain.env(alice, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.TEN, BigInteger.TEN)), List.of(),
                        ledger.now() + 600_000).encode());
        ledger.block(ledger.chain.owner(alice, grant));
        IntentEnvelopeV1 spend = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(intentId(grant)), ++ledger.chain.nonce, ledger.now() + 600_000,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.TWO).encode());
        PaymentsHarness.Message session = PaymentsHarness.intent(PaymentsHarness.session(seed, spend));
        TransitionContext later = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(session), later, new View(ledger.ledger));
        assertThat(kernel.decide(decode(session), later, facts)).isInstanceOf(TransitionDecision.Approved.class);
        assertThat(kernel.ruleFactValues(decode(session), later, facts)).containsEntry("viaSession", true)
                .containsEntry("amount", 2L);
    }

    /**
     * D8 (G4): the component-mode kernel refuses an amount above 2^63-1 at admission, before any rule reads the facts;
     * 2^63-1 itself is admitted and decided as any amount. The standalone machine has no such bound, so its parity
     * holds above 2^63-1.
     */
    @Test
    void theComponentKernelRefusesAnAmountRulesCannotRepresentAtAdmission() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        record Case(BigInteger amount, boolean admitted) { }
        for (Case amount : List.of(new Case(TWO_63.subtract(BigInteger.ONE), true), new Case(TWO_63, false),
                new Case(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), false))) {
            IntentEnvelopeV1 transfer = ledger.chain.env(alice, AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(USDM, bob.accountId(), amount.amount()).encode());
            PaymentsMessageV1 message = decode(ledger.chain.owner(alice, transfer));
            var admission = kernel.admit(message);
            assertThat(admission.isAccepted()).as(amount.amount().toString()).isEqualTo(amount.admitted());
            if (amount.admitted()) {
                TransitionContext context = next(ledger);
                AssetPaymentsKernel.Facts facts = kernel.facts(message, context, new View(ledger.ledger));
                assertThat(((TransitionDecision.Rejected) kernel.decide(message, context, facts)).rejection().code())
                        .isEqualTo("INSUFFICIENT_BALANCE");
                assertThat(kernel.ruleFactValues(message, context, facts)).containsEntry("amount", Long.MAX_VALUE);
            } else {
                assertThat(admission.reason()).isEqualTo(AssetPaymentsKernel.AMOUNT_UNREPRESENTABLE);
            }
            // Standalone: the same intent is decided on its balance, and consumed.
            assertThat(ledger.intent(alice, transfer)).isEqualTo("INSUFFICIENT_BALANCE");
        }
        // A session message carries its envelope in the clear; the bound reads it the same way.
        IntentEnvelopeV1 session = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(Hash32.of(filled(32, 0x01))), ++ledger.chain.nonce,
                ledger.now() + 600_000, new PaymentsBodies.Transfer(USDM, bob.accountId(), TWO_63).encode());
        assertThat(kernel.admit(decode(PaymentsHarness.intent(PaymentsHarness.session(filled(32, 0x55), session))))
                .reason()).isEqualTo(AssetPaymentsKernel.AMOUNT_UNREPRESENTABLE);
        // The standalone driver's kernel admits every amount.
        assertThat(new AssetPaymentsKernel(null, AssetPaymentsSettings.parse(PaymentsHarness.CHAIN,
                PaymentsHarness.settings()), null, false, (height, failure) -> { })
                .admit(decode(ledger.chain.owner(alice, ledger.chain.env(alice, AssetPaymentsContract.TRANSFER,
                        new PaymentsBodies.Transfer(USDM, bob.accountId(), TWO_63).encode())))).isAccepted())
                .isTrue();
    }

    /**
     * G2: the facts hold the whole decision, so a change to the view after {@code facts} cannot change what
     * {@code decide} returns.
     */
    @Test
    void theDecisionIsAPureFunctionOfTheFacts() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        PaymentsMessageV1 message = decode(ledger.chain.owner(alice, ledger.transfer(alice, USDM, bob, 30)));
        TransitionContext context = next(ledger);
        View view = new View(ledger.ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(message, context, view);
        TransitionDecision first = kernel.decide(message, context, facts);
        // Empty the balance behind the facts' back: the decision stays the one the facts hold.
        view.delete(PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, alice.accountId()));
        view.failing = key -> true;
        TransitionDecision second = kernel.decide(message, context, facts);
        assertThat(first).isInstanceOf(TransitionDecision.Approved.class);
        assertThat(second).isSameAs(first);
    }

    /**
     * G1, ADR-071 D6: two payments in one cascade. Each plan carries the replay window: it consumes only its own
     * marker, and the window's bucket and meta are mutations, so no consumption key repeats across the cascade. The
     * window closes per committing plan, so the two intents land in two buckets; the standalone machine closes once per
     * block and writes one bucket with both ids, sorted. Every other key is the same.
     */
    @Test
    void twoPaymentsInOneCascadeConsumeOnlyTheirOwnMarkers() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 first = ledger.transfer(alice, USDM, bob, 10);
        IntentEnvelopeV1 second = ledger.transfer(alice, USDM, bob, 20);
        PaymentsHarness.Message one = ledger.chain.owner(alice, first);
        PaymentsHarness.Message two = ledger.chain.owner(alice, second);
        View overlay = new View(ledger.ledger);
        TransitionContext context = next(ledger);
        java.util.Set<String> consumed = new java.util.HashSet<>();
        for (Map.Entry<PaymentsHarness.Message, IntentEnvelopeV1> intent : List.of(Map.entry(one, first),
                Map.entry(two, second))) {
            PaymentsMessageV1 message = decode(intent.getKey());
            var plan = ((TransitionDecision.Approved) kernel.decide(message, context,
                    kernel.facts(message, context, overlay))).plan();
            assertThat(plan.consumptions()).hasSize(1);
            assertThat(plan.consumptions().getFirst().key())
                    .isEqualTo(AssetPaymentsContract.intentMarkerKey(intentId(intent.getValue())));
            assertThat(plan.mutations()).anyMatch(write -> java.util.Arrays.equals(write.key(),
                    PaymentsHarness.INTENT_WINDOW.metaKey()));
            for (var write : plan.consumptions()) {
                assertThat(consumed.add(HexFormat.of().formatHex(write.key()))).isTrue();
            }
            TransitionPlans.commit(plan, overlay, new AppEffectEmitter() {
                @Override public EffectId emit(EffectIntent effect) { throw new AssertionError("no effect"); }
                @Override public long pendingCount() { return 0; }
            }, (key, body) -> { });
        }
        ledger.block(one, two);
        assertThat(ledger.chain.reason(first)).isEmpty();
        assertThat(ledger.chain.reason(second)).isEmpty();
        assertThat(same(withoutWindowUpkeep(overlay.state), withoutWindowUpkeep(ledger.ledger.state))).isTrue();
        var window = PaymentsHarness.INTENT_WINDOW;
        // The registrations' block wrote bucket 0; the cascade wrote buckets 1 and 2, the ledger's block bucket 1.
        assertThat(window.meta(key -> overlay.get(key))).isEqualTo(new ReplayWindow.Meta(0, 0, 3));
        assertThat(window.meta(key -> ledger.ledger.get(key))).isEqualTo(new ReplayWindow.Meta(0, 0, 2));
        assertThat(overlay.get(window.markerKey(intentId(first).bytes()))).isPresent();
        assertThat(overlay.get(window.markerKey(intentId(second).bytes()))).isPresent();
    }

    /** The state without the replay window's buckets and meta, which a plan-carried window writes per plan. */
    private static java.util.TreeMap<String, byte[]> withoutWindowUpkeep(Map<String, byte[]> state) {
        String buckets = HexFormat.of().formatHex(PaymentsHarness.INTENT_WINDOW.bucketKey(0)).substring(0,
                HexFormat.of().formatHex(PaymentsHarness.INTENT_WINDOW.bucketKey(0)).length() - 16);
        String meta = HexFormat.of().formatHex(PaymentsHarness.INTENT_WINDOW.metaKey());
        java.util.TreeMap<String, byte[]> out = new java.util.TreeMap<>(state);
        out.keySet().removeIf(key -> key.startsWith(buckets) || key.equals(meta));
        return out;
    }

    /**
     * ADR-071 D6: the window's {@code TOO_FAR} is the intent-TTL refusal. A component kernel whose authorizer allows a
     * longer TTL than {@code max-intent-ttl-ms} (the window's span) still refuses an intent past the span, as
     * {@code UNAUTHENTICATED}, with nothing written; at the span it is approved and its plan carries the marker.
     */
    @Test
    void aPlanCarriedWindowRefusesAnIntentPastItsSpanAsTheTtlRefusal() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        AssetPaymentsSettings settings = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN,
                ControlsFixture.uncontrolled());
        AssetPaymentsKernel loose = new AssetPaymentsKernel((AssetPaymentsStateMachine) ledger.ledger.machine,
                settings, new WalletAuthorizer(settings.intentDomain(), Long.MAX_VALUE), true,
                (height, failure) -> { });
        TransitionContext context = next(ledger);
        long span = settings.maxIntentTtlMs();
        for (long notAfter : new long[] {context.timestamp() + span + 1, context.timestamp() + span}) {
            IntentEnvelopeV1 transfer = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                    new IntentEnvelopeV1.Owner(), ++ledger.chain.nonce, notAfter,
                    new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.ONE).encode());
            PaymentsMessageV1 message = decode(ledger.chain.owner(alice, transfer));
            View view = new View(ledger.ledger);
            AssetPaymentsKernel.Facts facts = loose.facts(message, context, view);
            TransitionDecision decision = loose.decide(message, context, facts);
            if (notAfter > context.timestamp() + span) {
                assertThat(facts.decided().disposition()).isEqualTo(AssetPaymentsKernel.Disposition.UNAUTHENTICATED);
                assertThat(((TransitionDecision.Rejected) decision).rejection().code()).isEqualTo("UNAUTHENTICATED");
            } else {
                var plan = ((TransitionDecision.Approved) decision).plan();
                assertThat(plan.consumptions()).singleElement().satisfies(write -> assertThat(write.key())
                        .isEqualTo(AssetPaymentsContract.intentMarkerKey(intentId(transfer))));
            }
            assertThat(same(view.state, ledger.ledger.state)).isTrue();
        }
    }

    /**
     * ADR-071 D6, plan-carried: a composite plan's close sweeps expired buckets, so a later committing intent deletes
     * the markers and buckets that expired before its block, in its own mutations.
     */
    @Test
    void aLaterPlanSweepsTheExpiredMarkersOfEarlierPlans() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        View overlay = new View(ledger.ledger);
        TransitionContext first = next(ledger);
        IntentEnvelopeV1 early = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Owner(), ++ledger.chain.nonce, first.timestamp() + 10_000,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.ONE).encode());
        PaymentsMessageV1 earlyMessage = decode(ledger.chain.owner(alice, early));
        var earlyPlan = ((TransitionDecision.Approved) kernel.decide(earlyMessage, first,
                kernel.facts(earlyMessage, first, overlay))).plan();
        commit(earlyPlan, overlay);
        var window = PaymentsHarness.INTENT_WINDOW;
        // Bucket 0 holds the registrations, bucket 1 the early intent.
        assertThat(window.meta(overlay::get)).isEqualTo(new ReplayWindow.Meta(0, 0, 2));
        long span = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, ControlsFixture.uncontrolled()).maxIntentTtlMs();
        TransitionContext later = new TransitionContext(first.height() + 5, first.timestamp() + span + 1, 0,
                new byte[32], AssetPaymentsContract.INTENT_TOPIC, filled(32, 0x5f));
        IntentEnvelopeV1 late = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Owner(), ++ledger.chain.nonce, later.timestamp() + 10_000,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.ONE).encode());
        PaymentsMessageV1 lateMessage = decode(ledger.chain.owner(alice, late));
        var latePlan = ((TransitionDecision.Approved) kernel.decide(lateMessage, later,
                kernel.facts(lateMessage, later, overlay))).plan();
        assertThat(latePlan.mutations()).anySatisfy(write -> {
            assertThat(write.kind()).isEqualTo(org.yanoproject.x.framework.api.appchain.transition.StateMutation
                    .Kind.DELETE);
            assertThat(write.key()).isEqualTo(window.markerKey(intentId(early).bytes()));
        });
        commit(latePlan, overlay);
        assertThat(overlay.get(window.markerKey(intentId(early).bytes()))).isEmpty();
        assertThat(overlay.get(window.bucketKey(0))).isEmpty();
        assertThat(overlay.get(window.bucketKey(1))).isEmpty();
        assertThat(overlay.get(window.markerKey(intentId(late).bytes()))).isPresent();
        assertThat(window.meta(overlay::get)).isEqualTo(new ReplayWindow.Meta(2, 0, 3));
    }

    private static void commit(org.yanoproject.x.framework.api.appchain.transition.TransitionPlan plan, View view) {
        TransitionPlans.commit(plan, view, new AppEffectEmitter() {
            @Override public EffectId emit(EffectIntent effect) { throw new AssertionError("no effect"); }
            @Override public long pendingCount() { return 0; }
        }, (key, body) -> { });
    }

    /**
     * Z5: an unexpected failure while deciding is counted once, when the facts are established; {@code decide} only
     * returns the stored {@code INTENT_FAILED} decision, however often it is called.
     */
    @Test
    void anUnexpectedFailureIsCountedOnceAndDecideHasNoSideEffect() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        PaymentsMessageV1 message = decode(ledger.chain.owner(alice, ledger.transfer(alice, USDM, bob, 1)));
        TransitionContext context = next(ledger);
        View view = new View(ledger.ledger);
        // An unreadable replay-window meta makes closing the plan's window fail after the transfer itself succeeded.
        view.put(PaymentsHarness.INTENT_WINDOW.metaKey(), new byte[] {0x01});
        AssetPaymentsKernel.Facts facts = kernel.facts(message, context, view);
        assertThat(facts.decided().disposition()).isEqualTo(AssetPaymentsKernel.Disposition.FAILED);
        assertThat(dropped(ledger)).isEqualTo(1);
        TransitionDecision first = kernel.decide(message, context, facts);
        TransitionDecision second = kernel.decide(message, context, facts);
        assertThat(((TransitionDecision.Rejected) first).rejection().code())
                .isEqualTo(AssetPaymentsKernel.INTENT_FAILED);
        assertThat(second).isSameAs(first);
        assertThat(dropped(ledger)).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    static long dropped(Ledger ledger) {
        Map<String, Long> counters = (Map<String, Long>) ledger.ledger.machine.operationalStatus().get("counters");
        return counters.getOrDefault("dropped.intent", 0L);
    }

    /** A failure of the store is never a decision: the store's own exception escapes from the kernel. */
    @Test
    void aStoreFailureEscapesTheKernel() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 1);
        PaymentsMessageV1 message = decode(ledger.chain.owner(alice, transfer));
        TransitionContext context = next(ledger);
        View accountUnavailable = new View(ledger.ledger);
        byte[] account = AssetPaymentsContract.accountKey(alice.accountId());
        accountUnavailable.failing = key -> java.util.Arrays.equals(key, account);
        assertThatThrownBy(() -> kernel.facts(message, context, accountUnavailable))
                .isExactlyInstanceOf(IllegalStateException.class).hasMessage("store unavailable");
        // A read the decision makes fails while the facts are established, never later.
        View leafUnavailable = new View(ledger.ledger);
        byte[] leaf = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, alice.accountId());
        leafUnavailable.failing = key -> java.util.Arrays.equals(key, leaf);
        assertThatThrownBy(() -> kernel.facts(message, context, leafUnavailable))
                .isExactlyInstanceOf(IllegalStateException.class).hasMessage("store unavailable");
    }

    /** D8 value views: exact keys, decoded fields, and the balance saturated at 2^63-1 with its flag. */
    @Test
    void valueViewsReadExactKeysAndSaturateTheBalance() {
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(new Ledger());
        byte[] account = alice.accountId();
        byte[] vaultAndAccount = TestWallet.cat(USDM_VAULT.bytes(), account);
        assertThat(kernel.ruleValueKey("balance", vaultAndAccount))
                .isEqualTo(PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, account));
        assertThat(kernel.ruleValueKey("frozen", vaultAndAccount))
                .isEqualTo(AssetPaymentsContract.frozenKey(USDM_VAULT, account));
        assertThat(kernel.ruleValueKey("hold", account)).isEqualTo(AssetPaymentsContract.accountHoldKey(account));
        assertThat(kernel.ruleValueKey("account", account)).isEqualTo(AssetPaymentsContract.accountKey(account));
        assertThat(kernel.ruleValueKey("kyc", TestWallet.cat(account, bob.keyHash())))
                .isEqualTo(AssetPaymentsContract.kycKey(account, bob.keyHash()));
        assertThatThrownBy(() -> kernel.ruleValueKey("balance", account)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> kernel.ruleValueKey("reserved", account))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] stored = new ExitLeafV1(alice.keyHash(), USDM_VAULT, TWO_63, BigInteger.valueOf(2_000_000)).encode();
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, stored)).containsEntry("amount", Long.MAX_VALUE)
                .containsEntry("amountSaturated", true).containsEntry("minAdaCredit", 2_000_000L)
                .containsEntry("minAdaCreditSaturated", false);
        byte[] exact = new ExitLeafV1(alice.keyHash(), USDM_VAULT, TWO_63.subtract(BigInteger.ONE), BigInteger.ZERO)
                .encode();
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, exact)).containsEntry("amount", Long.MAX_VALUE)
                .containsEntry("amountSaturated", false);
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, new byte[] {0x01})).isEmpty();
        byte[] hold = new ControlRecords.AccountHoldV1(REASON, 3, 9).encode();
        assertThat(kernel.ruleValueFields("hold", account, hold)).containsEntry("decisionSequence", 3L)
                .containsEntry("height", 9L);
        PaymentsRecords.AccountRecordV1 record = new PaymentsRecords.AccountRecordV1(0, alice.keyHash(), 4, 1,
                List.of(Hash32.of(filled(32, 0x01))));
        assertThat(kernel.ruleValueFields("account", account, record.encode())).containsEntry("grants", 1L)
                .containsEntry("rotations", 1L).containsEntry("createdHeight", 4L);
        assertThat(AssetId.ADA.toString()).isEqualTo("lovelace");
    }
}
