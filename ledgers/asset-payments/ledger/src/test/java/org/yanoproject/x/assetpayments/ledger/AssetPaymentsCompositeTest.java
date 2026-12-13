package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.composite.CompositeStateKeys;
import org.yanoproject.x.composite.CompositeStateMachine;
import org.yanoproject.x.composite.bindings.DeclarativeCompositeProvider;
import org.yanoproject.x.composite.bindings.EventBindingWorkflow;
import org.yanoproject.x.composite.contracts.BindingCbor;
import org.yanoproject.x.composite.contracts.BindingExpressionV1;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Call;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Field;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Literal;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Scope;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.composite.contracts.BindingSourceV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineResolver;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.MessageCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.EventDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.RuleFact;
import org.yanoproject.x.framework.api.appchain.transition.RuleValueView;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionEvent;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-066 D8 (M3): {@code asset-payments} as a component of a declarative composite. L1, governance, issuer and KYC
 * topics are the component's own; intents enter through the binding workflow and the kernel. The registry and holder
 * components are test machines offering the surfaces the D8 example reads: a governed holder record with
 * {@code maxTransfer} (the KYC-tier rule) and a held signed message (the pass-through target binding).
 */
class AssetPaymentsCompositeTest {
    static final String INGRESS = "payments.command.v1";
    static final long EXPIRY = T0 + 600_000;
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final AssetPaymentsStateMachineTest deposits = new AssetPaymentsStateMachineTest();
    int nonce;

    // ------------------------------------------------------------------ the D8 composite

    @Test
    void theKycTierRuleReadsTheGovernedHolderLimitOverVerifiedFacts() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 within = transfer(alice, bob, 40);
        IntentEnvelopeV1 above = transfer(alice, bob, 60);
        AppMessage first = chain.intent(owner(alice, within));
        AppMessage second = chain.intent(owner(alice, above));
        chain.block(first, second);
        assertThat(chain.receipt(first).accepted()).isTrue();
        BindingReceiptV1 denied = chain.receipt(second);
        assertThat(denied.accepted()).isFalse();
        assertThat(denied.code()).isEqualTo("ADMISSION_RULE_DENIED");
        assertThat(denied.steps().getFirst().rules().failure().denyCode()).isEqualTo("TIER_LIMIT_EXCEEDED");
        assertThat(chain.balance(alice)).isEqualTo(60);
        // The denied intent consumed nothing: no single-use marker, no ledger receipt.
        assertThat(chain.payments(AssetPaymentsContract.intentMarkerKey(intentId(above)))).isEmpty();
        assertThat(chain.paymentsReceipt(intentId(above))).isEmpty();
        // ADR-059 r28: the accepted cascade emitted its receipt, under the component id.
        assertThat(chain.paymentsReceipt(intentId(within))).get().extracting(PaymentsRecords.ReceiptV1::outcome)
                .isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
    }

    /**
     * ADR-059 addition 16 (R26): composite ingress admission authenticates against the payments component's own
     * namespaced committed state and refuses an intent only once the committed tip is past its notAfterMs.
     */
    @Test
    void ingressAdmissionReadsTheComponentsNamespaceAndTheTip() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 pay = transfer(alice, bob, 5);
        AppMessage message = chain.intent(owner(alice, pay));
        long tip = T0 + chain.height * 1_000;
        assertThat(chain.machine.validateForBlock(message, new org.yanoproject.x.framework.api.appchain
                .AdmissionContext(chain.height + 1, chain.writer(), tip)).isAccepted()).isTrue();
        var late = chain.machine.validateForBlock(message, new org.yanoproject.x.framework.api.appchain
                .AdmissionContext(chain.height + 1, chain.writer(), EXPIRY + 1));
        assertThat(late.reason()).isEqualTo("EXPIRED");
        // An account the component never registered is refused: the kernel reads only the component's own keys.
        TestWallet carol = TestWallet.of(3);
        var unknown = chain.machine.validateForBlock(chain.intent(owner(carol, transfer(carol, bob, 1))),
                new org.yanoproject.x.framework.api.appchain.AdmissionContext(chain.height + 1, chain.writer(), tip));
        assertThat(unknown.reason()).isEqualTo("UNAUTHENTICATED");
        chain.block(message);
        assertThat(chain.paymentsReceipt(intentId(pay))).isPresent();
        var replay = chain.machine.validateForBlock(message, new org.yanoproject.x.framework.api.appchain
                .AdmissionContext(chain.height + 1, chain.writer(), tip + 1_000));
        assertThat(replay.reason()).isEqualTo("REPLAYED");
    }

    @Test
    void transferAcceptedIsABindingSourceThatMarksAnOrderPaidAtomically() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 pay = transfer(alice, bob, 25);
        chain.block(chain.intent(owner(alice, pay)));
        Map<String, Object> order = chain.record(intentId(pay).bytes()).orElseThrow();
        assertThat(order).containsEntry("amount", 25L).containsEntry("from", alice.accountId());
        assertThat(chain.balance(bob)).isEqualTo(25);
    }

    @Test
    void aPassThroughTargetBindingCopiesTheSignedTransferFieldByField() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 pay = transfer(alice, bob, 30);
        AppMessage held = chain.hold(owner(alice, pay));
        chain.block(held);
        BindingReceiptV1 receipt = chain.receipt(held);
        assertThat(receipt.accepted()).isTrue();
        // The holder step, the derived payment, and the order its transfer.accepted event marks paid.
        assertThat(receipt.steps()).extracting(BindingReceiptV1.Step::targetComponentId)
                .containsExactly("holder", "payments", "registry");
        assertThat(chain.record(intentId(pay).bytes())).isPresent();
        assertThat(chain.balance(bob)).isEqualTo(30);
        // The derived payment was verified as a direct submission: its ledger receipt names alice.
        assertThat(chain.paymentsReceipt(intentId(pay))).get().extracting(PaymentsRecords.ReceiptV1::accountId)
                .isEqualTo(alice.accountId());
    }

    /** I64: a refused derived payment rejects the cascade and consumes nothing; the intent stays submittable. */
    @Test
    void aRefusedPassThroughPaymentRejectsTheCascadeAndLeavesTheIntentUnconsumed() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 tooMuch = transfer(bob, alice, 5);
        AppMessage held = chain.hold(owner(bob, tooMuch));
        int before = chain.outcomes.size();
        chain.block(held);
        BindingReceiptV1 receipt = chain.receipt(held);
        assertThat(receipt.accepted()).isFalse();
        assertThat(receipt.code()).isEqualTo("INSUFFICIENT_BALANCE");
        assertThat(chain.payments(AssetPaymentsContract.intentMarkerKey(intentId(tooMuch)))).isEmpty();
        // The rejected cascade emitted only its binding receipt, not even the holder step's records.
        assertThat(chain.paymentsReceipt(intentId(tooMuch))).isEmpty();
        assertThat(chain.outcomes.subList(before, chain.outcomes.size()))
                .extracting(org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1::source)
                .containsExactly(BindingReceiptV1.OUTCOME_SOURCE);
        // Nothing of the cascade committed: the holder's own write is gone too.
        assertThat(chain.state.keySet()).noneMatch(key -> key.startsWith(hex(CompositeStateKeys.componentKey(
                "holder", "held/".getBytes(StandardCharsets.US_ASCII)))));
        // Once bob holds funds, the same signed intent is accepted on the payments ingress directly.
        chain.block(chain.intent(owner(alice, transfer(alice, bob, 10))));
        AppMessage direct = chain.intent(owner(bob, tooMuch));
        chain.block(direct);
        assertThat(chain.receipt(direct).accepted()).isTrue();
        assertThat(chain.payments(AssetPaymentsContract.intentMarkerKey(intentId(tooMuch)))).isPresent();
    }

    /** M2 review Z3: a derived transfer above 2^63-1 is refused AMOUNT_UNREPRESENTABLE in the receipt. */
    @Test
    void aDerivedPaymentAboveTheSignedRangeKeepsTheKernelAdmissionCode() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.fund(this);
        IntentEnvelopeV1 huge = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, OWNER, ++nonce, EXPIRY,
                new org.yanoproject.x.assetpayments.contracts.PaymentsBodies.Transfer(USDM, bob.accountId(),
                        BigInteger.ONE.shiftLeft(63)).encode());
        AppMessage held = chain.hold(owner(alice, huge));
        chain.block(held);
        BindingReceiptV1 receipt = chain.receipt(held);
        assertThat(receipt.accepted()).isFalse();
        assertThat(receipt.code()).isEqualTo("AMOUNT_UNREPRESENTABLE");
        assertThat(receipt.failedStepOrdinal()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ after-commit events

    @Test
    void aBindingOnACreditedDepositFiresOnceAfterTheDepositCommits() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.block(chain.intent(register(alice)), chain.intent(register(bob)));
        AppMessage[] observed = chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                token(USDM, 100))));
        chain.block(observed);
        assertThat(chain.balance(alice)).isEqualTo(100);
        Hash32 depositId = depositId(observed[0]);
        Map<String, Object> marked = chain.record(depositId.bytes()).orElseThrow();
        assertThat(marked).containsEntry("amount", 100L).containsEntry("status", "CREDITED")
                .containsEntry("from", alice.accountId());
        BindingReceiptV1 receipt = chain.afterReceipt(0);
        assertThat(receipt.accepted()).isTrue();
        assertThat(receipt.steps().getFirst().eventsProduced()).containsExactly(
                AssetPaymentsKernel.DEPOSIT_RECORDED);
        assertThat(chain.header().count()).isZero();
        // Re-delivery records nothing new, so nothing fires again.
        chain.block(observed);
        assertThat(chain.afterReceiptBytes(1)).isEmpty();
    }

    @Test
    void aDepositEventStoppedByTheBlockBudgetFiresInTheNextBlock() {
        // Two derived commands per block: one for after-commit events, one kept for messages.
        Composite chain = new Composite(limits(2, 32), false);
        chain.block(chain.intent(register(alice)), chain.intent(register(bob)));
        AppMessage[] observed = chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                token(USDM, 100)), output(USDM_ADDRESS, bob, lovelace(1_500_000), token(USDM, 7))));
        chain.block(observed);
        assertThat(chain.balance(alice)).isEqualTo(100);
        assertThat(chain.balance(bob)).isEqualTo(7);
        assertThat(chain.afterReceipt(0).accepted()).isTrue();
        assertThat(chain.afterReceiptBytes(1)).isEmpty();
        assertThat(chain.record(depositId(observed[1]).bytes())).isEmpty();
        chain.block();
        assertThat(chain.afterReceipt(1).accepted()).isTrue();
        assertThat(chain.record(depositId(observed[1]).bytes())).isPresent();
    }

    @Test
    void aPoisonDepositEventIsFinalAndDoesNotBlockTheQueue() {
        // A deposit above 1,000 fans out twice, more than the one derived command the share ever holds.
        Composite chain = new Composite(limits(2, 32), true);
        chain.block(chain.intent(register(alice)), chain.intent(register(bob)));
        AppMessage[] observed = chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                token(USDM, 5_000)), output(USDM_ADDRESS, bob, lovelace(1_500_000), token(USDM, 7))));
        chain.block(observed);
        BindingReceiptV1 poison = chain.afterReceipt(0);
        assertThat(poison.accepted()).isFalse();
        assertThat(poison.code()).isEqualTo("CAPACITY_EXCEEDED");
        assertThat(chain.balance(alice)).isEqualTo(5_000);
        chain.block();
        assertThat(chain.afterReceipt(1).accepted()).isTrue();
        assertThat(chain.header().count()).isZero();
    }

    @Test
    void aBindingOnAPayoutFiresOnceForAClaimThatNewlyBecomesPaid() {
        Map<String, String> settings = chainSettings();
        Composite chain = new Composite(settings, l1Document(settings, List.of("~l1/" + OBSERVER,
                "~l1/" + AssetPaymentsPayoutTest.PAYOUTS), AssetPaymentsKernel.PAYOUT_CONFIRMED, "claimId",
                "amount", "recipient"));
        chain.block(chain.intent(register(alice)));
        chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 100)))));
        ClaimLeafV1 leaf = chain.reserve(alice, 60, 1_000_000);
        AssetPaymentsPayoutTest payouts = new AssetPaymentsPayoutTest();
        AppMessage[] paid = chain.l1(payouts.settle(leaf, alice.address(), true));
        chain.block(paid);
        Map<String, Object> marked = chain.record(leaf.claimId().bytes()).orElseThrow();
        assertThat(marked).containsEntry("amount", 60L).containsEntry("from", alice.address());
        assertThat(chain.afterReceipt(0).accepted()).isTrue();
        // Redelivery of the payout is a no-op for the ledger, so no second event fires.
        chain.block(paid);
        assertThat(chain.afterReceiptBytes(1)).isEmpty();
        assertThat(chain.header()).isEqualTo(new AfterCommitEvents.Header(1, 1, 0, 0, -1));
    }

    @Test
    void aBindingOnAForcedRequestFiresOnceItIsRecorded() {
        Map<String, String> settings = AssetPaymentsForcedWithdrawalTest.dedicated();
        Composite chain = new Composite(settings, l1Document(settings, List.of("~l1/" + OBSERVER,
                "~l1/" + AssetPaymentsPayoutTest.PAYOUTS, "~l1/" + OpenVaultFixture.EXIT,
                "~l1/" + AssetPaymentsForcedWithdrawalTest.FORCED), AssetPaymentsKernel.FORCED_RECORDED, "requestId",
                "originHeight", "account"));
        chain.block(chain.intent(register(alice)));
        chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 100)))));
        Hash32 requestId = Hash32.of(filled(32, 0x31));
        Hash32 tx = Hash32.of(filled(32, 0x32));
        Message request = OpenVaultFixture.Chain.l1(AssetPaymentsForcedWithdrawalTest.FORCED, tx, 0,
                org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1.request(DOMAIN, tx, 0, 1_000,
                        Hash32.of(OpenVaultFixture.L1_BLOCK), requestId, Optional.of(
                                new org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1(alice.accountId(),
                                        USDM_VAULT, Optional.of(BigInteger.TEN), alice.address(), alice.keyHash(),
                                        T0))).encode());
        AppMessage observed = chain.l1(request)[0];
        chain.block(observed);
        String outcome = chain.payments(AssetPaymentsContract.forcedKey(requestId))
                .map(org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedRecordV1::decode)
                .orElseThrow().outcome().name();
        Map<String, Object> marked = chain.record(requestId.bytes()).orElseThrow();
        assertThat(marked).containsEntry("status", outcome).containsEntry("from", alice.accountId())
                .containsEntry("amount", chain.height);
        assertThat(chain.afterReceipt(0).accepted()).isTrue();
        // A redelivered request is a duplicate: nothing new is recorded, so nothing fires.
        chain.block(observed);
        assertThat(chain.afterReceiptBytes(1)).isEmpty();
    }

    @Test
    void aFullQueueDropsTheEventButNeverTheDeposit() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false);
        chain.block(chain.intent(register(alice)));
        AfterCommitEvents.Store store = chain.paymentsStore();
        var subscription = new AfterCommitEvents.Subscription(java.util.Set.of(AssetPaymentsKernel.DEPOSIT_RECORDED),
                1);
        for (int index = 0; index < AfterCommitEvents.CAPACITY; index++) {
            AfterCommitEvents.offer(store, subscription, AssetPaymentsKernel.DEPOSIT_RECORDED,
                    TransitionScalars.encode(Map.of("filler", (long) index)), new AfterCommitEvents.Origin(
                            new byte[]{1}, 1, 0));
        }
        chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 9)))));
        assertThat(chain.balance(alice)).isEqualTo(9);
        AfterCommitEvents.Header header = chain.header();
        assertThat(header.overflow()).isEqualTo(1);
        assertThat(header.lastDroppedId()).isEqualTo(AfterCommitEvents.CAPACITY);
        // Codex N18: the drop is counted in the ledger's diagnostics and reported by the workflow.
        assertThat(chain.machine.operationalStatus().toString())
                .contains("after.dropped." + AssetPaymentsKernel.DEPOSIT_RECORDED).contains("afterDropped=1");
        // The drain went on: 32 malformed fillers were final, rejected, and left the queue.
        assertThat(header.count()).isEqualTo(AfterCommitEvents.CAPACITY - 32);
    }

    @Test
    void l1ObservationsAreProcessedWithEveryBlockBudgetExhausted() {
        // One unit of block expression work and one derived command: every intent of the block is refused for
        // budget, while the component's own apply still records the deposit.
        Composite chain = new Composite(new BindingIrV1.Limits(8, 32, 1, 65536, 2, 8, 65536, 128, 16, 65536,
                1048576, 1, 4, 32), false, false);
        AppMessage registration = chain.intent(register(alice));
        AppMessage[] observed = chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                token(USDM, 3))));
        List<AppMessage> block = new ArrayList<>(List.of(registration));
        block.addAll(List.of(observed));
        chain.block(block.toArray(AppMessage[]::new));
        assertThat(chain.receipt(registration).accepted()).isFalse();
        assertThat(chain.payments(depositRecordKey(depositId(observed[0])))).isPresent();
    }

    @Test
    void noQueueIsWrittenWithoutASubscribingBinding() {
        Composite chain = new Composite(BindingIrV1.Limits.DEFAULT, false, false);
        chain.block(chain.intent(register(alice)));
        chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 9)))));
        assertThat(chain.balance(alice)).isEqualTo(9);
        assertThat(chain.payments(AfterCommitEvents.headerKey())).isEmpty();
    }

    // ------------------------------------------------------------------ profile construction

    @Test
    void rulesAndBindingsNamingNonIntentStepsAreRejectedStatically() {
        for (String command : List.of("issuer", "kyc", "governance", "deposit", "owner")) {
            var rule = new BindingIrV1.AdmissionRule("by-command", "DENIED", command, List.of(),
                    List.of(clause(new Call("eq", List.of(new Field(Scope.CONTEXT, "derived"), new Literal(false))))));
            assertThatThrownBy(() -> new Composite(document(BindingIrV1.Limits.DEFAULT, List.of(rule), List.of(),
                    List.of(new BindingIrV1.RuleAttachment("by-command", Map.of())))))
                    .as(command).hasMessageContaining("rule selects command");
        }
        for (String command : List.of("issuer", "kyc", "governance", "deposit")) {
            var binding = new BindingIrV1.Binding("to-payments", "holder", "intent.held.v1", List.of(),
                    new BindingIrV1.CommandTarget("payments", command, passThroughMapping()));
            assertThatThrownBy(() -> new Composite(document(BindingIrV1.Limits.DEFAULT, List.of(), List.of(binding),
                    List.of()))).as(command).hasMessageContaining("unknown or duplicate target command");
        }
        var raw = new BindingIrV1.Binding("raw", "holder", "intent.held.v1", List.of(),
                new BindingIrV1.CommandTarget("payments", "owner", BindingIrV1.Mapping.raw("coseSign1")));
        assertThatThrownBy(() -> new Composite(document(BindingIrV1.Limits.DEFAULT, List.of(), List.of(raw),
                List.of()))).hasMessageContaining("BINDING_EVIDENCE_UNSATISFIABLE");
    }

    @Test
    void sixteenVaultsFitOneComponentConfiguration() {
        Map<String, String> settings = new LinkedHashMap<>(chainSettings());
        settings.keySet().removeIf(key -> key.contains(".vaults."));
        for (int index = 0; index < 16; index++) {
            byte[] hash = filled(28, 0x10 + index);
            String asset = index == 0 ? "lovelace" : POLICY + "." + String.format("%02x", index);
            for (String prefix : List.of("machines.asset-payments.", "observers." + OBSERVER + ".",
                    "observers." + AssetPaymentsPayoutTest.PAYOUTS + ".")) {
                String v = prefix + "vaults." + index + ".";
                settings.put(v + "asset", asset);
                settings.put(v + "script-hash", hex(hash));
                settings.put(v + "address", enterprise(hash));
            }
            settings.put("machines.asset-payments.vaults." + index + ".ticker", "T" + index);
        }
        OpenVaultFixture.mirror(settings);
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        assertThat(configuration).hasSizeLessThanOrEqualTo(64);
        var component = paymentsComponent(configuration, List.of(), owned(settings));
        CompositeStateMachine machine = (CompositeStateMachine) new DeclarativeCompositeProvider().create(
                new Context(settings, new BindingIrV1(List.of(component), List.of(), BindingIrV1.Limits.DEFAULT, 1),
                        null));
        assertThat(machine.profile().components()).hasSize(1);
        Map<String, String> expanded = AssetPaymentsSettings.expandComponentConfiguration(
                DeclarativeCompositeProvider.childSettings(settings, "asset-payments", configuration));
        assertThat(expanded).containsEntry("machines.asset-payments.vaults.15.ticker", "T15")
                .doesNotContainKey("machines.asset-payments.wiring-observer-id");
        assertThat(AssetPaymentsSettings.parse(CHAIN, expanded).vaults()).hasSize(16);
    }

    @Test
    void aProfileWithAForcedInboxCompilesThroughTheChildProjection() {
        Map<String, String> settings = AssetPaymentsForcedWithdrawalTest.dedicated();
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        Map<String, String> child = DeclarativeCompositeProvider.childSettings(settings, "asset-payments",
                configuration);
        AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(CHAIN,
                AssetPaymentsSettings.expandComponentConfiguration(child));
        AssetPaymentsSettings direct = AssetPaymentsSettings.parse(CHAIN, settings);
        assertThat(parsed.forced()).isPresent().isEqualTo(direct.forced());
        assertThat(parsed.payoutObserverId()).isEqualTo(direct.payoutObserverId());
        assertThat(parsed.domainRecord().encode()).isEqualTo(direct.domainRecord().encode());
    }

    @Test
    void theCompositeComponentIdIsTheLedgersAndALongOneIsRefusedAtConstruction() {
        AppStateMachineContext child = new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return PaymentsHarness.settings(); }
            @Override public Optional<String> componentId() { return Optional.of("payments"); }
        };
        assertThat(AssetPaymentsStateMachineProvider.settings(child))
                .containsEntry("machines.asset-payments.component-id", "payments");
        Map<String, String> differing = new LinkedHashMap<>(PaymentsHarness.settings());
        differing.put("machines.asset-payments.component-id", "other");
        assertThatThrownBy(() -> AssetPaymentsStateMachineProvider.settings(new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return differing; }
            @Override public Optional<String> componentId() { return Optional.of("payments"); }
        })).hasMessageContaining("differs from the component id");
        // Standalone, nothing is added.
        assertThat(AssetPaymentsStateMachineProvider.settings(PaymentsHarness.context(PaymentsHarness.settings(),
                Optional.of(profile(1)), MEMBERSHIP))).doesNotContainKey("machines.asset-payments.component-id");

        String longId = "payments-component-ids";
        assertThat(longId).hasSize(22);
        BindingIrV1.Component component = paymentsComponent(
                AssetPaymentsSettings.componentConfigurationOf(chainSettings()), List.of());
        BindingIrV1.Component renamed = new BindingIrV1.Component(longId, component.machineId(),
                component.ingressTopic(), component.configuration(), 0, 1, List.of(), Map.of(),
                component.ownedTopics());
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(new Context(chainSettings(),
                new BindingIrV1(List.of(renamed), List.of(), BindingIrV1.Limits.DEFAULT, 1), null)))
                .hasStackTraceContaining("longer than 21 characters");
    }

    @Test
    void onAChainWithEffectsAPaymentsComponentNeedsAnEffectQuota() {
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(chainSettings());
        BindingIrV1.Component none = paymentsComponent(configuration, List.of());
        BindingIrV1.Component one = new BindingIrV1.Component(none.id(), none.machineId(), none.ingressTopic(),
                none.configuration(), 1, 1, List.of(), Map.of(), none.ownedTopics());
        Context withoutQuota = new Context(chainSettings(),
                new BindingIrV1(List.of(none), List.of(), BindingIrV1.Limits.DEFAULT, 1), null, profile(1, true));
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(withoutQuota))
                .hasMessageContaining("needs maxEffectsPerBlock >= 1");
        Context withQuota = new Context(chainSettings(),
                new BindingIrV1(List.of(one), List.of(), BindingIrV1.Limits.DEFAULT, 1), null, profile(1, true));
        assertThat(new DeclarativeCompositeProvider().create(withQuota)).isInstanceOf(CompositeStateMachine.class);
        // Without effects the ledger emits none, so a zero quota is enough.
        assertThat(new DeclarativeCompositeProvider().create(new Context(chainSettings(),
                new BindingIrV1(List.of(none), List.of(), BindingIrV1.Limits.DEFAULT, 1), null)))
                .isInstanceOf(CompositeStateMachine.class);
    }

    /**
     * Fable M9: two settlement queues ready in one block share the payments component's one effect slot. The
     * composite's quota, not the chain's, refuses the second batch; the refused queue keeps its claims and emits in
     * the next block, so neither queue starves. Claims reserved through the ingress are batched from the next block:
     * the component's step, which flushes, runs before the ingress workflow decides the block's intents.
     */
    @Test
    void twoReadySettlementQueuesShareTheComponentsOneEffectSlot() {
        BindingIrV1.Component base = paymentsComponent(AssetPaymentsSettings.componentConfigurationOf(
                chainSettings()), List.of());
        BindingIrV1.Component payments = new BindingIrV1.Component(base.id(), base.machineId(), base.ingressTopic(),
                base.configuration(), 1, 1, List.of(), Map.of(), base.ownedTopics());
        Composite chain = new Composite(chainSettings(), new BindingIrV1(List.of(payments), List.of(),
                BindingIrV1.Limits.DEFAULT, 1), profile(1, true));
        List<EffectIntent> emitted = new ArrayList<>();
        chain.effects = new AppEffectEmitter() {
            @Override public EffectId emit(EffectIntent intent) {
                emitted.add(intent);
                return new EffectId(CHAIN, chain.height, emitted.size() - 1);
            }
            @Override public long pendingCount() { return 0; }
        };
        chain.block(chain.intent(register(alice)));
        chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(10_000_000), token(USDM, 100)))));
        assertThat(emitted).isEmpty();

        long sequence = chain.payments(AssetPaymentsContract.claimSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        chain.block(chain.intent(withdrawal(recipient(sequence, 3))),
                chain.intent(withdrawal(recipient(sequence + 1, 9))));
        // The ingress workflow reserves the claims after the component's own step has flushed this block.
        assertThat(emitted).isEmpty();
        assertThat(chain.payments(AssetPaymentsContract.settleQueueMetaKey(USDM_VAULT, 3))).isPresent();
        assertThat(chain.payments(AssetPaymentsContract.settleQueueMetaKey(USDM_VAULT, 9))).isPresent();
        chain.block();
        assertThat(emitted).as("one batch in the first block both queues are ready").hasSize(1);
        chain.block();
        assertThat(emitted).as("the refused queue emits in the next block").hasSize(2);
        chain.block();
        assertThat(emitted).hasSize(2);
        assertThat(emitted.stream().map(intent -> SettlementBatchV1.decode(intent.payload()).shardIndex()))
                .containsExactly(3, 9);
    }

    private static final long WITHDRAWAL_LOVELACE = 1_400_000;

    private PaymentsMessageV1 withdrawal(byte[] recipient) {
        return owner(alice, envelope(alice.accountId(), AssetPaymentsContract.REQUEST_WITHDRAWAL, OWNER, ++nonce,
                EXPIRY, new PaymentsBodies.RequestWithdrawal(USDM_VAULT, recipient, BigInteger.valueOf(5),
                        BigInteger.valueOf(WITHDRAWAL_LOVELACE)).encode()));
    }

    /** A recipient whose claim, reserved at {@code sequence}, routes to {@code shard}. */
    private byte[] recipient(long sequence, int shard) {
        for (int salt = 0; ; salt++) {
            byte[] recipient = new byte[29];
            recipient[0] = 0x60;
            Arrays.fill(recipient, 1, 29, (byte) 0x5a);
            recipient[1] = (byte) salt;
            recipient[2] = (byte) (salt >>> 8);
            Hash32 claimId = org.yanoproject.x.assets.contracts.GatewayIds.claimId(DOMAIN, USDM_VAULT,
                    org.yanoproject.x.assets.contracts.ClaimKind.USER_WITHDRAWAL, alice.accountId(), recipient,
                    org.yanoproject.x.assets.contracts.AssetValue.single(USDM, BigInteger.valueOf(5)),
                    BigInteger.valueOf(WITHDRAWAL_LOVELACE), sequence);
            if (SettlementBatchV1.shardOf(claimId) == shard) return recipient;
        }
    }

    @Test
    void eventQuantitiesAreSaturatedAndExact() {
        BigInteger max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
        assertThat(AssetPaymentsKernel.quantityFields("amount", BigInteger.valueOf(Long.MAX_VALUE)))
                .containsEntry("amount", Long.MAX_VALUE).containsEntry("amountSaturated", false);
        Map<String, Object> above = AssetPaymentsKernel.quantityFields("amount", BigInteger.ONE.shiftLeft(63));
        assertThat(above).containsEntry("amount", Long.MAX_VALUE).containsEntry("amountSaturated", true);
        assertThat((byte[]) above.get("amountU64")).containsExactly(0x80, 0, 0, 0, 0, 0, 0, 0);
        assertThat((byte[]) AssetPaymentsKernel.quantityFields("amount", max).get("amountU64"))
                .containsExactly(-1, -1, -1, -1, -1, -1, -1, -1);
        assertThat((byte[]) AssetPaymentsKernel.quantityFields("amount", BigInteger.TWO).get("amountU64"))
                .containsExactly(0, 0, 0, 0, 0, 0, 0, 2);
    }

    // ------------------------------------------------------------------ helpers

    IntentEnvelopeV1 transfer(TestWallet from, TestWallet to, long amount) {
        return envelope(from.accountId(), AssetPaymentsContract.TRANSFER, OWNER, ++nonce, EXPIRY,
                AssetPaymentsStateMachineTest.transferBody(USDM, to, amount));
    }

    PaymentsMessageV1 register(TestWallet wallet) {
        return owner(wallet, envelope(wallet.accountId(), WalletAuthorizer.REGISTER_ACCOUNT, OWNER, ++nonce, EXPIRY,
                org.yanoproject.x.assetpayments.contracts.PaymentsBodies.REGISTER_ACCOUNT));
    }

    static Hash32 depositId(AppMessage observation) {
        return org.yanoproject.x.assets.contracts.AssetDepositClaimV1.decode(
                org.yanoproject.x.framework.api.appchain.l1view.L1Observation.decode(observation.getBody()).claim())
                .depositId();
    }

    static byte[] depositRecordKey(Hash32 depositId) {
        return new org.yanoproject.x.assets.contracts.DepositAdmission(AssetPaymentsContract.PREFIX, OBSERVER,
                vaultId -> Optional.empty()).recordKey(depositId);
    }

    static BindingIrV1.Limits limits(int derivedPerBlock, int afterEvents) {
        return new BindingIrV1.Limits(8, 32, derivedPerBlock, 65536, 2, 8, 65536, 128, 16, 65536, 1048576,
                33554432, 4, afterEvents);
    }

    static BindingIrV1.ExpressionClause clause(BindingExpressionV1.Node node) {
        return new BindingIrV1.ExpressionClause(new BindingExpressionV1(BindingExpressionV1.Type.BOOLEAN, node));
    }

    /** D8's YAML example: {@code facts.action != "TRANSFER" || (holder present && amount <= maxTransfer)}. */
    static BindingIrV1.AdmissionRule kycTier() {
        var expression = new Call("or", List.of(
                new Call("ne", List.of(new Field(Scope.FACTS, "action"), new Literal("TRANSFER"))),
                new Call("and", List.of(Field.read("holder", "present"),
                        new Call("le", List.of(new Field(Scope.FACTS, "amount"),
                                Field.readValue("holder", "maxTransfer")))))));
        return new BindingIrV1.AdmissionRule("kyc-tier", "TIER_LIMIT_EXCEEDED", null, List.of(), List.of(
                new BindingIrV1.Read("holder", "registry", "holders",
                        new BindingSourceV1.Field(Scope.FACTS, "account"))), List.of(clause(expression)));
    }

    static BindingIrV1.Mapping passThroughMapping() {
        return BindingIrV1.Mapping.fields(List.of(
                new BindingIrV1.Assignment("version", new BindingSourceV1.Field("version")),
                new BindingIrV1.Assignment("kind", new BindingSourceV1.Field("kind")),
                new BindingIrV1.Assignment("coseSign1", new BindingSourceV1.Field("coseSign1")),
                new BindingIrV1.Assignment("coseKey", new BindingSourceV1.Field("coseKey"))));
    }

    static BindingIrV1.Mapping record(String key, String amount, String from) {
        return BindingIrV1.Mapping.fields(List.of(
                new BindingIrV1.Assignment("key", new BindingSourceV1.Field(key)),
                new BindingIrV1.Assignment("amount", new BindingSourceV1.Field(amount)),
                new BindingIrV1.Assignment("status", new BindingSourceV1.Literal("PAID")),
                new BindingIrV1.Assignment("from", new BindingSourceV1.Field(from))));
    }

    /**
     * The chain settings of every composite here: the harness ledger with a payout observer and the escape hatch
     * (forced inbox and exit-mode observer), which a payments component always needs (ADR-066 D8, Fable M1).
     */
    static Map<String, String> chainSettings() {
        return AssetPaymentsForcedWithdrawalTest.dedicated();
    }

    /** The topics a payments component on these settings owns (Codex N5). */
    static List<String> owned(Map<String, String> settings) {
        return AssetPaymentsSettings.parse(CHAIN, settings).componentOwnedTopics();
    }

    static BindingIrV1.Component paymentsComponent(Map<String, Object> configuration,
                                                   List<BindingIrV1.RuleAttachment> admission) {
        return paymentsComponent(configuration, admission, owned(chainSettings()));
    }

    static BindingIrV1.Component paymentsComponent(Map<String, Object> configuration,
                                                   List<BindingIrV1.RuleAttachment> admission, List<String> owned) {
        Map<String, BindingSourceV1.Literal> literals = new LinkedHashMap<>();
        configuration.forEach((key, value) -> literals.put(key, new BindingSourceV1.Literal(value)));
        return new BindingIrV1.Component("payments", AssetPaymentsContract.STATE_MACHINE_ID, INGRESS, literals, 0, 1,
                admission, Map.of(), owned.stream().sorted().toList());
    }

    static BindingIrV1 document(BindingIrV1.Limits limits, List<BindingIrV1.AdmissionRule> rules,
                                List<BindingIrV1.Binding> bindings, List<BindingIrV1.RuleAttachment> admission) {
        var payments = paymentsComponent(AssetPaymentsSettings.componentConfigurationOf(chainSettings()), admission);
        return new BindingIrV1(List.of(payments,
                new BindingIrV1.Component("registry", "test-registry", "registry.command.v1", Map.of(), 0),
                new BindingIrV1.Component("holder", "test-holder", "holder.command.v1", Map.of(), 0)),
                rules, bindings, limits, 1);
    }

    /** The D8 composite: the KYC-tier rule, the order and deposit source bindings, and the pass-through target. */
    static BindingIrV1 d8(BindingIrV1.Limits limits, boolean poison, boolean afterBinding) {
        List<BindingIrV1.Binding> bindings = new ArrayList<>(List.of(
                new BindingIrV1.Binding("order-paid", "payments", AssetPaymentsKernel.TRANSFER_ACCEPTED, List.of(),
                        new BindingIrV1.CommandTarget("registry", "put", record("intentId", "amount", "from"))),
                new BindingIrV1.Binding("pass-through", "holder", "intent.held.v1", List.of(),
                        new BindingIrV1.CommandTarget("payments", "owner", passThroughMapping()))));
        if (afterBinding) {
            bindings.add(new BindingIrV1.Binding("deposit-mark", "payments", AssetPaymentsKernel.DEPOSIT_RECORDED,
                    List.of(), new BindingIrV1.CommandTarget("registry", "put", BindingIrV1.Mapping.fields(List.of(
                            new BindingIrV1.Assignment("key", new BindingSourceV1.Field("depositId")),
                            new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                            new BindingIrV1.Assignment("status", new BindingSourceV1.Field("status")),
                            new BindingIrV1.Assignment("from", new BindingSourceV1.Field("account")))))));
        }
        if (poison) {
            bindings.add(new BindingIrV1.Binding("deposit-large", "payments", AssetPaymentsKernel.DEPOSIT_RECORDED,
                    List.of(new BindingIrV1.FieldClause("amount", BindingIrV1.Operator.GT,
                            List.of(new BindingSourceV1.Literal(1_000L)))),
                    new BindingIrV1.CommandTarget("registry", "put", BindingIrV1.Mapping.fields(List.of(
                            new BindingIrV1.Assignment("key", new BindingSourceV1.Field("depositId")),
                            new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                            new BindingIrV1.Assignment("status", new BindingSourceV1.Literal("LARGE")),
                            new BindingIrV1.Assignment("from", new BindingSourceV1.Field("account")))))));
        }
        return document(limits, List.of(kycTier()), bindings,
                List.of(new BindingIrV1.RuleAttachment("kyc-tier", Map.of())));
    }

    /** A composite whose only binding marks the given L1-driven after-commit event in the registry. */
    static BindingIrV1 l1Document(Map<String, String> settings, List<String> observers, String event, String key,
                                  String amount, String from) {
        List<String> owned = owned(settings);
        assertThat(owned).containsAll(observers);
        Map<String, BindingSourceV1.Literal> literals = new LinkedHashMap<>();
        AssetPaymentsSettings.componentConfigurationOf(settings)
                .forEach((name, value) -> literals.put(name, new BindingSourceV1.Literal(value)));
        var payments = new BindingIrV1.Component("payments", AssetPaymentsContract.STATE_MACHINE_ID, INGRESS,
                literals, 0, 1, List.of(), Map.of(), owned.stream().sorted().toList());
        var binding = new BindingIrV1.Binding("l1-mark", "payments", event, List.of(),
                new BindingIrV1.CommandTarget("registry", "put", BindingIrV1.Mapping.fields(List.of(
                        new BindingIrV1.Assignment("key", new BindingSourceV1.Field(key)),
                        new BindingIrV1.Assignment("amount", new BindingSourceV1.Field(amount)),
                        new BindingIrV1.Assignment("status", new BindingSourceV1.Field(
                                event.equals(AssetPaymentsKernel.FORCED_RECORDED) ? "outcome" : "asset")),
                        new BindingIrV1.Assignment("from", new BindingSourceV1.Field(from))))));
        return new BindingIrV1(List.of(payments,
                new BindingIrV1.Component("registry", "test-registry", "registry.command.v1", Map.of(), 0),
                new BindingIrV1.Component("holder", "test-holder", "holder.command.v1", Map.of(), 0)),
                List.of(), List.of(binding), BindingIrV1.Limits.DEFAULT, 1);
    }

    static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    /** A running D8 composite over an in-memory state. */
    final class Composite {
        final TreeMap<String, byte[]> state = new TreeMap<>();
        final CompositeStateMachine machine;
        long height;
        int identity;

        Composite(BindingIrV1.Limits limits, boolean poison) {
            this(limits, poison, true);
        }

        Composite(BindingIrV1.Limits limits, boolean poison, boolean afterBinding) {
            this(d8(limits, poison, afterBinding));
        }

        Composite(BindingIrV1 document) {
            this(chainSettings(), document);
        }

        Composite(Map<String, String> settings, BindingIrV1 document) {
            this(settings, document, profile(1));
        }

        Composite(Map<String, String> settings, BindingIrV1 document, AppChainConsensusProfile consensus) {
            // Alice and bob are KYC-tier holders with a 50 transfer limit; nobody else is.
            byte[] tier = TransitionScalars.encode(Map.of("maxTransfer", 50L));
            Map<String, byte[]> holders = Map.of(hex(TestWallet.of(1).accountId()), tier,
                    hex(TestWallet.of(2).accountId()), tier);
            machine = (CompositeStateMachine) new DeclarativeCompositeProvider().create(
                    new Context(settings, document, holders, consensus));
            // Gateway readiness gates: the payments component starts with the gateway's L1 setup verified, as
            // PaymentsHarness's chains do.
            AfterCommitEvents.Store payments = paymentsStore();
            PaymentsHarness.readiness(AssetPaymentsSettings.parse(CHAIN, OpenVaultFixture.mirror(
                    new LinkedHashMap<>(settings)))).forEach(payments::put);
        }

        /** The chain's emitter: effects disabled unless a test records them. */
        AppEffectEmitter effects = AppEffectEmitter.rejecting("effects are disabled");

        /** Reserves a user withdrawal of {@code wallet}'s USDM in the component's state, as the intent would. */
        ClaimLeafV1 reserve(TestWallet wallet, long amount, long vaultLovelace) {
            AfterCommitEvents.Store payments = paymentsStore();
            org.yanoproject.x.assets.contracts.AssetAccounts.Store store =
                    new org.yanoproject.x.assets.contracts.AssetAccounts.Store() {
                @Override public Optional<byte[]> get(byte[] key) { return payments.get(key); }
                @Override public void put(byte[] key, byte[] value) { payments.put(key, value); }
                @Override public void delete(byte[] key) { payments.delete(key); }
            };
            var value = org.yanoproject.x.assets.contracts.AssetValue.single(USDM, BigInteger.valueOf(amount));
            Hash32 claimId = org.yanoproject.x.assets.contracts.GatewayIds.claimId(DOMAIN, USDM_VAULT,
                    org.yanoproject.x.assets.contracts.ClaimKind.USER_WITHDRAWAL, wallet.accountId(),
                    wallet.address(), value, BigInteger.valueOf(vaultLovelace), 1);
            ClaimLeafV1 leaf = new ClaimLeafV1(claimId, USDM_VAULT,
                    org.yanoproject.x.assets.contracts.ClaimKind.USER_WITHDRAWAL, value,
                    BigInteger.valueOf(vaultLovelace), wallet.address(), height, T0);
            new org.yanoproject.x.assets.contracts.AssetAccounts(AssetPaymentsContract.PREFIX, store).reserve(
                    USDM_VAULT, wallet.accountId(), BigInteger.valueOf(amount), BigInteger.valueOf(vaultLovelace));
            new org.yanoproject.x.assets.contracts.PayoutConfirmation(AssetPaymentsContract.PREFIX,
                    AssetPaymentsPayoutTest.PAYOUTS, DOMAIN, 86_400_000L, id -> Optional.empty())
                    .writeReserved(store, leaf);
            return leaf;
        }

        void fund(AssetPaymentsCompositeTest test) {
            block(intent(test.register(test.alice)), intent(test.register(test.bob)));
            block(l1(test.deposits.l1(output(USDM_ADDRESS, test.alice, lovelace(1_500_000), token(USDM, 100)))));
        }

        AppMessage intent(PaymentsMessageV1 message) {
            return message(INGRESS, message.encode());
        }

        AppMessage hold(PaymentsMessageV1 message) {
            return message("holder.command.v1", message.encode());
        }

        AppMessage[] l1(Message... messages) {
            return Arrays.stream(messages).map(message -> message(message.topic(), message.body()))
                    .toArray(AppMessage[]::new);
        }

        AppMessage message(String topic, byte[] body) {
            byte[] id = new byte[32];
            id[0] = 0x4d;
            id[30] = (byte) (++identity >>> 8);
            id[31] = (byte) identity;
            return AppMessage.builder().messageId(id).chainId(CHAIN).topic(topic).sender(DEFAULT_SENDER)
                    .senderSeq(identity).expiresAt(Long.MAX_VALUE).body(body).authScheme(0)
                    .authProof(new byte[]{1}).build();
        }

        void block(AppMessage... messages) {
            height++;
            AppBlock block = new AppBlock(1, CHAIN, height, new byte[32], height, new byte[32], T0 + height * 1_000,
                    new byte[32], new byte[32], List.of(messages), new byte[32], FinalityCert.empty());
            // ADR-059 addition 15: the runtime's outcome buffer, with the composite's id as the outer source.
            var buffer = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer(height);
            machine.apply(AppBlockExecutionContext.fromValidatedBlock(block).withOutcomes(buffer, machine.id()),
                    writer(), effects);
            outcomes.addAll(buffer.records());
        }

        /** Every outcome record the chain's blocks emitted, in order. */
        final List<org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1> outcomes = new ArrayList<>();

        /** ADR-059 D14 (r28): the payments component's receipt of an intent, an outcome record, never a state key. */
        Optional<PaymentsRecords.ReceiptV1> paymentsReceipt(Hash32 intentId) {
            assertThat(payments(AssetPaymentsContract.receiptKey(intentId))).isEmpty();
            return outcomes.stream().filter(record -> record.source().equals("payments")
                            && Arrays.equals(record.lookupKey(), intentId.bytes())).findFirst()
                    .map(record -> PaymentsRecords.ReceiptV1.decode(record.body()));
        }

        AppStateWriter writer() {
            return new AppStateWriter() {
                @Override public Optional<byte[]> get(byte[] key) {
                    return Optional.ofNullable(state.get(hex(key))).map(byte[]::clone);
                }
                @Override public void put(byte[] key, byte[] value) { state.put(hex(key), value.clone()); }
                @Override public void delete(byte[] key) { state.remove(hex(key)); }
                @Override public byte[] stateRoot() { return new byte[32]; }
                @Override public long committedHeight() { return height - 1; }
            };
        }

        Optional<byte[]> payments(byte[] key) {
            return Optional.ofNullable(state.get(hex(CompositeStateKeys.componentKey("payments", key))));
        }

        AfterCommitEvents.Store paymentsStore() {
            AppStateWriter writer = writer();
            return new AfterCommitEvents.Store() {
                @Override public Optional<byte[]> get(byte[] key) {
                    return writer.get(CompositeStateKeys.componentKey("payments", key));
                }
                @Override public void put(byte[] key, byte[] value) {
                    writer.put(CompositeStateKeys.componentKey("payments", key), value);
                }
                @Override public void delete(byte[] key) {
                    writer.delete(CompositeStateKeys.componentKey("payments", key));
                }
            };
        }

        AfterCommitEvents.Header header() {
            return AfterCommitEvents.header(paymentsStore());
        }

        long balance(TestWallet wallet) {
            return payments(KEYS.exitLeafKey(USDM_VAULT, wallet.accountId()))
                    .map(org.yanoproject.x.assets.contracts.ExitLeafV1::decode)
                    .map(leaf -> leaf.amount().longValueExact()).orElse(0L);
        }

        Optional<Map<String, Object>> record(byte[] key) {
            return Optional.ofNullable(state.get(hex(CompositeStateKeys.componentKey("registry",
                    RegistryKernel.recordKey(key))))).map(TransitionScalars::decode);
        }

        BindingReceiptV1 receipt(AppMessage source) {
            return BindingReceiptV1.decode(receiptBytes(source.getMessageId()).orElseThrow());
        }

        Optional<byte[]> afterReceiptBytes(long eventId) {
            return receiptBytes(EventBindingWorkflow.afterSourceId("payments", eventId));
        }

        /** ADR-071 D2: a binding receipt is the outcome record keyed by its source message id. */
        Optional<byte[]> receiptBytes(byte[] sourceId) {
            var matches = outcomes.stream().filter(record -> record.source().equals(BindingReceiptV1.OUTCOME_SOURCE)
                    && Arrays.equals(record.lookupKey(), sourceId)).toList();
            assertThat(matches).hasSizeLessThanOrEqualTo(1);
            return matches.stream().findFirst().map(record -> record.body());
        }

        BindingReceiptV1 afterReceipt(long eventId) {
            return BindingReceiptV1.decode(afterReceiptBytes(eventId).orElseThrow());
        }
    }

    /** The parent chain context: the payments settings, the D8 document, and the test machines. */
    static final class Context implements AppStateMachineContext {
        private final Map<String, String> settings = new LinkedHashMap<>();
        private final Map<String, byte[]> holders;

        private final AppChainConsensusProfile consensus;

        Context(Map<String, String> chain, BindingIrV1 document, Map<String, byte[]> holders) {
            this(chain, document, holders, profile(1));
        }

        Context(Map<String, String> chain, BindingIrV1 document, Map<String, byte[]> holders,
                AppChainConsensusProfile consensus) {
            this.consensus = consensus;
            chain.forEach((key, value) -> {
                if (!key.startsWith("machines.")) settings.put(key, value);
            });
            settings.put(DeclarativeCompositeProvider.IR_SETTING, hex(document.encode()));
            this.holders = holders == null ? Map.of() : holders;
        }

        @Override public String chainId() { return CHAIN; }
        @Override public Map<String, String> settings() { return Map.copyOf(settings); }
        @Override public Optional<AppChainConsensusProfile> consensusProfile() { return Optional.of(consensus); }
        @Override public Optional<AppChainMembershipView> membershipView() { return Optional.of(MEMBERSHIP); }
        @Override public Optional<AppStateMachineResolver> stateMachineResolver() {
            return Optional.of((id, context) -> switch (id) {
                case AssetPaymentsContract.STATE_MACHINE_ID -> new AssetPaymentsStateMachineProvider().create(context);
                case "test-registry" -> new Registry(holders);
                case "test-holder" -> new Holder();
                default -> throw new IllegalArgumentException("unknown machine " + id);
            });
        }
    }

    /** A governed record registry: holder limits seeded at genesis, and {@code put} records written by bindings. */
    static final class Registry implements AppStateMachine {
        private final Map<String, byte[]> holders;
        Registry(Map<String, byte[]> holders) { this.holders = holders; }
        @Override public String id() { return "test-registry"; }
        @Override public Optional<TransitionKernel<?, ?>> transitionKernel() {
            return Optional.of(new RegistryKernel());
        }
        @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                    AppEffectEmitter effects) {
            if (execution.block().height() != 1) return;
            holders.forEach((account, record) -> state.put(RegistryKernel.holderKey(HexFormat.of().parseHex(account)),
                    record));
        }
    }

    static final class RegistryKernel implements TransitionKernel<List<Object>, Boolean> {
        static byte[] holderKey(byte[] account) { return concat("holder/", account); }
        static byte[] recordKey(byte[] key) { return concat("rec/", key); }
        private static byte[] concat(String prefix, byte[] key) {
            byte[] head = prefix.getBytes(StandardCharsets.US_ASCII);
            byte[] out = Arrays.copyOf(head, head.length + key.length);
            System.arraycopy(key, 0, out, head.length, key.length);
            return out;
        }
        @Override public MessageCodec<List<Object>> codec() {
            return new MessageCodec<>() {
                @Override public byte[] encode(List<Object> value) { return BindingCbor.encode(value); }
                @SuppressWarnings("unchecked")
                @Override public List<Object> decode(byte[] body) {
                    return new ArrayList<>((List<Object>) BindingCbor.decode(body, Math.max(1, body.length)));
                }
                @SuppressWarnings("unchecked")
                @Override public Class<List<Object>> type() { return (Class<List<Object>>) (Class<?>) List.class; }
            };
        }
        @Override public Boolean facts(List<Object> command, TransitionContext context, AppStateReader state) {
            return Boolean.TRUE;
        }
        @Override public TransitionDecision decide(List<Object> command, TransitionContext context, Boolean facts) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("amount", command.get(2));
            if (command.get(3) != null) value.put("status", command.get(3));
            if (command.get(4) != null) value.put("from", command.get(4));
            return TransitionDecision.approve(new TransitionPlan(List.of(StateMutation.put(
                    recordKey((byte[]) command.get(1)), TransitionScalars.encode(value))), List.of(), List.of(),
                    List.of()));
        }
        @Override public List<CommandDescriptor> commands() {
            return List.of(new CommandDescriptor("put", CommandDescriptor.Layout.ARRAY_WITH_OPCODE, 1, List.of(
                    data("key", TransitionScalars.Type.BYTES, true),
                    data("amount", TransitionScalars.Type.INTEGER, true),
                    data("status", TransitionScalars.Type.TEXT, false),
                    data("from", TransitionScalars.Type.BYTES, false))));
        }
        @Override public List<EventDescriptor> events() { return List.of(); }
        @Override public ConfigurationDescriptor configuration() { return ConfigurationDescriptor.empty(); }
        @Override public List<RuleValueView> ruleValueViews() {
            return List.of(new RuleValueView("holders", List.of(),
                    List.of(new RuleFact("maxTransfer", RuleFact.Type.INTEGER))));
        }
        @Override public byte[] ruleValueKey(String namespace, byte[] key) {
            if (!"holders".equals(namespace)) throw new IllegalArgumentException("namespace");
            return holderKey(key);
        }
        @Override public Map<String, Object> ruleValueFields(String namespace, byte[] key, byte[] stored) {
            return Map.of(RuleValueView.VALUE_PREFIX + "maxTransfer", TransitionScalars.decode(stored)
                    .get("maxTransfer"));
        }
        private static CommandDescriptor.Field data(String name, TransitionScalars.Type type, boolean required) {
            return new CommandDescriptor.Field(name, type, required, CommandDescriptor.Role.DATA);
        }
    }

    /** Holds a user's signed payments message and exposes its parts, so a binding can copy them field by field. */
    static final class Holder implements AppStateMachine {
        @Override public String id() { return "test-holder"; }
        @Override public Optional<TransitionKernel<?, ?>> transitionKernel() { return Optional.of(new HolderKernel()); }
        @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                    AppEffectEmitter effects) {
        }
    }

    static final class HolderKernel implements TransitionKernel<byte[], Boolean> {
        @Override public MessageCodec<byte[]> codec() {
            return new MessageCodec<>() {
                @Override public byte[] encode(byte[] value) { return value.clone(); }
                @Override public byte[] decode(byte[] body) { return body.clone(); }
                @Override public Class<byte[]> type() { return byte[].class; }
            };
        }
        @Override public Boolean facts(byte[] command, TransitionContext context, AppStateReader state) {
            return Boolean.TRUE;
        }
        @Override public TransitionDecision decide(byte[] command, TransitionContext context, Boolean facts) {
            List<?> parts = (List<?>) BindingCbor.decode(command, command.length);
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("version", parts.get(0));
            event.put("kind", parts.get(1));
            event.put("coseSign1", parts.get(2));
            event.put("coseKey", parts.get(3));
            byte[] key = ("held/" + hex(context.messageId())).getBytes(StandardCharsets.US_ASCII);
            return TransitionDecision.approve(new TransitionPlan(List.of(StateMutation.put(key, command)), List.of(),
                    List.of(), List.of(), List.of(new TransitionEvent("intent.held.v1",
                    TransitionScalars.encode(event)))));
        }
        @Override public List<CommandDescriptor> commands() {
            return List.of(new CommandDescriptor("hold", CommandDescriptor.Layout.RAW_BYTES, 0, List.of()));
        }
        @Override public List<EventDescriptor> events() {
            return List.of(new EventDescriptor("intent.held.v1", List.of(
                    field("version", TransitionScalars.Type.INTEGER), field("kind", TransitionScalars.Type.INTEGER),
                    field("coseSign1", TransitionScalars.Type.BYTES), field("coseKey", TransitionScalars.Type.BYTES))));
        }
        @Override public ConfigurationDescriptor configuration() { return ConfigurationDescriptor.empty(); }
        private static CommandDescriptor.Field field(String name, TransitionScalars.Type type) {
            return new CommandDescriptor.Field(name, type, true, CommandDescriptor.Role.DATA);
        }
    }

    @SuppressWarnings("unused")
    private static AssetId unused() { return USDM; }
}
