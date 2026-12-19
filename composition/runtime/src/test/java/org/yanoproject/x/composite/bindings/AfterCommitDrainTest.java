package org.yanoproject.x.composite.bindings;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.ComponentGeneration;
import org.yanoproject.x.composite.CompositeWorkflow;
import org.yanoproject.x.composite.CompositeWorkflowContext;
import org.yanoproject.x.composite.WorkflowDescriptor;
import org.yanoproject.x.composite.bindings.CascadeHarness.MemoryState;
import org.yanoproject.x.composite.bindings.CascadeHarness.RecordKernel;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.composite.contracts.BindingSourceV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.MessageCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.EventDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.testkit.AppChainTestProfiles;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-066 D8 steps 1-4 at the engine: after-commit events drained before message sources, by position against the
 * after-event share of the block budgets, from the generation they were enqueued under.
 */
class AfterCommitDrainTest {
    private static final String EVENT = "deposit.recorded.v1";
    private static final byte[] NODE = new byte[]{5, 5, 5};

    @Test
    void anEventFiresOnceAfterItsStepAndItsReceiptAndDequeueCommitTogether() {
        Fixture fixture = new Fixture(limits(4096, 32), false);
        fixture.enqueue(7, 3);
        fixture.apply(2);
        assertThat(fixture.ledgerRecords()).hasSize(1);
        BindingReceiptV1 receipt = fixture.receipt(0);
        assertThat(receipt.accepted()).isTrue();
        assertThat(receipt.height()).isEqualTo(2);
        assertThat(receipt.steps().getFirst().eventsProduced()).containsExactly(EVENT);
        assertThat(fixture.header().count()).isZero();
        // The derived command carries the stored origin's sender and the origin's block index as provenance.
        TransitionContext derived = fixture.ledger.decided.getFirst();
        assertThat(derived.sender()).containsExactly(NODE);
        assertThat(derived.height()).isEqualTo(2);
        assertThat(derived.originalMessageIndex()).isEqualTo(3);
        assertThat(derived.messageId()).containsExactly(EventBindingWorkflow.derivedId(
                EventBindingWorkflow.afterSourceId("vault", 0), "credit", 1));
        fixture.apply(3);
        assertThat(fixture.ledgerRecords()).hasSize(1);
    }

    /**
     * ADR-071 T22 (I13): with no binding claim key, a drained entry is never cascaded twice. The entry leaves its
     * queue in the transition that ran its cascade, so a restarted engine, a node catching up block by block and a
     * node replaying from a snapshot all cascade each event exactly once, with identical outcomes and state.
     */
    @Test
    void aDrainedEntryIsNeverCascadedTwiceAcrossRestartCatchUpAndReplay() {
        BindingIrV1 document = document(limits(4096, 2), false, 1, true);
        Fixture running = new Fixture(document);
        for (int amount = 1; amount <= 3; amount++) running.enqueue(amount, 0);
        Fixture snapshot = new Fixture(document);
        snapshot.copyFrom(running);

        running.apply(2);
        assertThat(running.header().count()).isEqualTo(1);
        Fixture restored = new Fixture(document);
        restored.copyFrom(running);
        // Restart: a fresh engine over the committed state drains only what is left, then nothing.
        running.applyWith(running.workflow(document, 1), 3);
        running.applyWith(running.workflow(document, 1), 4);
        assertThat(running.ledgerRecords()).hasSize(3);
        assertThat(running.header().count()).isZero();
        for (long eventId = 0; eventId < 3; eventId++) {
            byte[] source = EventBindingWorkflow.afterSourceId("vault", eventId);
            assertThat(running.outcomes).filteredOn(record -> record.source().equals(BindingReceiptV1.OUTCOME_SOURCE)
                    && java.util.Arrays.equals(record.lookupKey(), source)).hasSize(1);
            assertThat(running.receipt(eventId).accepted()).isTrue();
        }
        // No receipt and no claim in state: the workflow's own namespace is empty after every block.
        assertThat(running.workflow.values).isEmpty();

        // Catch-up from genesis and replay from the snapshot after block 2 reproduce outcomes and state bit for bit.
        for (long height = 2; height <= 4; height++) snapshot.apply(height);
        restored.apply(3);
        restored.apply(4);
        assertThat(snapshot.outcomes).isEqualTo(running.outcomes);
        assertThat(restored.outcomes).isEqualTo(running.outcomes.stream()
                .filter(record -> record.height() > 2).toList());
        for (Fixture other : List.of(snapshot, restored)) {
            assertThat(hexed(other.ledgerState)).isEqualTo(hexed(running.ledgerState));
            assertThat(hexed(other.vault)).isEqualTo(hexed(running.vault));
            assertThat(other.workflow.values).isEmpty();
            assertThat(other.header()).isEqualTo(running.header());
        }
    }

    @Test
    void aBudgetStoppedEventIsDeferredWithoutAReceiptAndFiresNextBlock() {
        // maxDerivedPerBlock 2: the after-event share is one derived command per block.
        Fixture fixture = new Fixture(limits(2, 32), false);
        fixture.enqueue(1, 0);
        fixture.enqueue(2, 0);
        fixture.apply(2);
        assertThat(fixture.receiptBytes(0)).isPresent();
        assertThat(fixture.receiptBytes(1)).isEmpty();
        assertThat(fixture.header()).isEqualTo(new AfterCommitEvents.Header(1, 2, 1, 0, -1));
        assertThat(fixture.engine.operationalStatus()).containsEntry("afterDeferred", 1);
        fixture.apply(3);
        assertThat(fixture.receipt(1).accepted()).isTrue();
        assertThat(fixture.ledgerRecords()).hasSize(2);
        assertThat(fixture.header().count()).isZero();
    }

    @Test
    void aPoisonHeadThatCannotFitIsFinalAndDoesNotBlockTheQueue() {
        // An amount above 100 fans out to two derived commands, more than the share of one can ever hold.
        Fixture fixture = new Fixture(limits(2, 32), true);
        fixture.enqueue(500, 0);
        fixture.enqueue(1, 0);
        fixture.apply(2);
        BindingReceiptV1 poison = fixture.receipt(0);
        assertThat(poison.accepted()).isFalse();
        assertThat(poison.code()).isEqualTo("CAPACITY_EXCEEDED");
        assertThat(fixture.receiptBytes(1)).isEmpty();
        assertThat(fixture.header().head()).isEqualTo(1);
        fixture.apply(3);
        assertThat(fixture.receipt(1).accepted()).isTrue();
        assertThat(fixture.ledgerRecords()).hasSize(1);
    }

    @Test
    void theDrainIsCappedAndHalfOfEachBudgetStaysWithMessageSources() {
        Fixture capped = new Fixture(limits(4096, 2), false);
        for (int index = 0; index < 3; index++) capped.enqueue(index + 1, 0);
        capped.apply(2);
        assertThat(capped.header().count()).isEqualTo(1);
        assertThat(capped.ledgerRecords()).hasSize(2);

        // Three queued events and one user message, with two derived commands per block: the queue takes one,
        // the message still derives its own.
        Fixture shared = new Fixture(limits(2, 32), false);
        for (int index = 0; index < 3; index++) shared.enqueue(index + 1, 0);
        shared.apply(2, CascadeHarness.message(9, "vault.command.v1", new byte[]{1}));
        assertThat(shared.header().count()).isEqualTo(2);
        assertThat(shared.ledgerRecords()).hasSize(2);
        assertThat(BindingReceiptV1.decode(shared.receiptBytes(CascadeHarness.message(9, "vault.command.v1",
                new byte[]{1}).getMessageId()).orElseThrow()).accepted()).isTrue();
    }

    @Test
    void anEntryIsDrainedByTheGenerationItWasEnqueuedUnder() {
        Fixture original = new Fixture(limits(4096, 32), false);
        // The replacement generation (from height 5) has no binding on the event.
        BindingIrV1 replacement = document(limits(4096, 32), false, 5, false);
        EventBindingWorkflow next = original.workflow(replacement, 5);
        original.enqueue(4, 0);
        original.pinned.put(1L, original.engine);
        original.applyWith(next, 6);
        assertThat(original.ledgerRecords()).hasSize(1);
        assertThat(original.receipt(0).accepted()).isTrue();

        Fixture orphan = new Fixture(limits(4096, 32), false);
        orphan.enqueue(4, 0);
        assertThatThrownBy(() -> orphan.applyWith(orphan.workflow(replacement, 5), 6))
                .hasMessageContaining("unavailable workflow generation");
    }

    /**
     * Codex P4: a later profile lowers maxDerivedPerBlock to 1 (its after-event share would be zero) while an event
     * pinned to the earlier generation is queued. The entry is drained against its own generation's share, so it
     * fires instead of being rejected for capacity.
     */
    @Test
    void aPinnedEntryIsDrainedWithinItsOwnGenerationsShare() {
        Fixture original = new Fixture(limits(4096, 32), false);
        EventBindingWorkflow lowered = original.workflow(document(limits(1, 32), false, 5, false), 5);
        original.enqueue(4, 0);
        original.pinned.put(1L, original.engine);
        original.applyWith(lowered, 6);
        assertThat(original.receipt(0).accepted()).isTrue();
        assertThat(original.ledgerRecords()).hasSize(1);
        assertThat(original.header().count()).isZero();
    }

    /**
     * Codex P6: once the share's derived allowance is spent, a queued event whose conditions are all false still
     * completes with its receipt in the same block; only a matching binding is stopped by the allowance.
     */
    @Test
    void anEventMatchingNoBindingCompletesWhenTheDerivedShareIsSpent() {
        var mapping = BindingIrV1.Mapping.fields(List.of(
                new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("deposit"))));
        BindingIrV1 small = new BindingIrV1(List.of(
                new BindingIrV1.Component("vault", "vault", "vault.command.v1", Map.of(), 0),
                new BindingIrV1.Component("ledger", "ledger", "ledger.command.v1",
                        Map.of("tier", new BindingSourceV1.Literal("standard")), 0)), List.of(),
                List.of(new BindingIrV1.Binding("credit-small", "vault", EVENT, List.of(
                        new BindingIrV1.FieldClause("amount", BindingIrV1.Operator.LT,
                                List.of(new BindingSourceV1.Literal(100L)))),
                        new BindingIrV1.CommandTarget("ledger", "transfer", mapping))), limits(2, 32), 1);
        Fixture fixture = new Fixture(small);
        fixture.enqueue(1, 0);
        fixture.enqueue(200, 0);
        fixture.enqueue(2, 0);
        fixture.apply(2);
        assertThat(fixture.receipt(0).accepted()).isTrue();
        BindingReceiptV1 unmatched = fixture.receipt(1);
        assertThat(unmatched.accepted()).isTrue();
        assertThat(unmatched.steps().getFirst().conditions()).singleElement()
                .satisfies(condition -> assertThat(condition.failedClause()).isZero());
        // The third matches, and the spent allowance defers it to the next block.
        assertThat(fixture.receiptBytes(2)).isEmpty();
        assertThat(fixture.header().count()).isEqualTo(1);
        fixture.apply(3);
        assertThat(fixture.receipt(2).accepted()).isTrue();
        assertThat(fixture.ledgerRecords()).hasSize(2);
    }

    @Test
    void anAfterCommitBindingCannotCrossATopicWriterPolicy() {
        assertThatThrownBy(() -> new Fixture(limits(4096, 32), false, true))
                .hasMessageContaining("cannot cross a topic writer policy");
    }

    @Test
    void subscriptionsAreTheBoundAfterCommitEventsOnly() {
        Fixture fixture = new Fixture(limits(4096, 32), false);
        assertThat(fixture.engine.afterCommitSubscription("vault")).contains(
                new AfterCommitEvents.Subscription(Set.of(EVENT), 1));
        assertThat(fixture.engine.afterCommitSubscription("ledger")).isEmpty();
        assertThat(fixture.workflow(document(limits(4096, 32), false, 1, false), 1)
                .afterCommitSubscription("vault")).isEmpty();
    }

    /** Codex N12: a step's own rejection is final; only a refused block-budget check defers the event. */
    @Test
    void aBusinessRejectionOfALaterCascadeIsFinalNotDeferred() {
        Fixture fixture = new Fixture(limits(4096, 32), false);
        // The ledger refuses with a code that looks like a budget code: still a business rejection.
        fixture.ledger.rejectCode = "CRYPTO_WORK_EXCEEDED";
        fixture.enqueue(1, 0);
        fixture.enqueue(2, 0);
        fixture.apply(2);
        assertThat(fixture.receipt(0).accepted()).isFalse();
        assertThat(fixture.receipt(1).accepted()).isFalse();
        assertThat(fixture.receipt(1).code()).isEqualTo("CRYPTO_WORK_EXCEEDED");
        assertThat(fixture.header().count()).isZero();
        assertThat(fixture.engine.operationalStatus()).containsEntry("afterDeferred", 0);
    }

    /** Codex N13: the start rotates over the fixed committed component order and skips empty queues. */
    @Test
    void theDrainStartRotatesOverTheCommittedOrderAndSkipsEmptyQueues() {
        Fixture fixture = new Fixture(twoVaults(limits(4096, 1)));
        for (int index = 0; index < 3; index++) {
            fixture.enqueue(fixture.vault, index + 1, 0);
            fixture.enqueue(fixture.vault2, index + 11, 0);
        }
        // Order vault, ledger, vault2: height 3 starts at vault, 4 at ledger (empty, so vault2), 5 at vault2.
        fixture.apply(3);
        assertThat(fixture.headerOf(fixture.vault).count()).isEqualTo(2);
        fixture.apply(4);
        assertThat(fixture.headerOf(fixture.vault2).count()).isEqualTo(2);
        fixture.apply(5);
        assertThat(fixture.headerOf(fixture.vault2).count()).isEqualTo(1);
        assertThat(fixture.headerOf(fixture.vault).count()).isEqualTo(2);
    }

    /** Codex N18: each queue's backlog and drops are node-local diagnostics of the workflow. */
    @Test
    void theWorkflowReportsQueuedAndDroppedEventsPerComponent() {
        Fixture fixture = new Fixture(limits(4096, 1), false);
        fixture.enqueue(1, 0);
        fixture.enqueue(2, 0);
        fixture.apply(2);
        assertThat(fixture.engine.operationalStatus().get("afterQueues")).isEqualTo(Map.of("vault",
                Map.of("afterQueued", 1L, "afterDropped", 0L, "lastDroppedId", -1L)));
    }

    /** Fable M7: queued events get half of the derived budget, so they need at least two derived commands. */
    @Test
    void afterCommitBindingsNeedTwoDerivedCommandsPerBlock() {
        assertThatThrownBy(() -> new Fixture(limits(1, 32), false))
                .hasMessageContaining("after-commit bindings need maxDerivedPerBlock >= 2");
        assertThat(new Fixture(limits(2, 32), false).engine.afterCommitSubscription("vault")).isPresent();
        BindingIrV1 effects = new BindingIrV1(List.of(
                new BindingIrV1.Component("vault", "vault", "vault.command.v1", Map.of(), 0),
                new BindingIrV1.Component("ledger", "ledger", "ledger.command.v1",
                        Map.of("tier", new BindingSourceV1.Literal("standard")), 0)), List.of(),
                List.of(new BindingIrV1.Binding("credit", "vault", EVENT, List.of(),
                        new BindingIrV1.CommandTarget("ledger", "transfer", BindingIrV1.Mapping.fields(List.of(
                                new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                                new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("deposit")))))),
                        new BindingIrV1.Binding("notify", "ledger", "recorded.v1", List.of(),
                                new BindingIrV1.EffectTarget("notify", "app-final", "none", 0,
                                        BindingIrV1.Mapping.identity()))), limits(4096, 32), 1);
        Fixture reaching = new Fixture(effects);
        assertThat(reaching.engine).isNotNull();
        assertThat(new BindingProgram(effects, Map.of("vault", new VaultKernel(), "ledger", new RecordKernel()))
                .afterCommitReachesEffect()).isTrue();
        assertThat(new BindingProgram(document(limits(4096, 32), false, 1, true), Map.of("vault", new VaultKernel(),
                "ledger", new RecordKernel())).afterCommitReachesEffect()).isFalse();
    }

    private static BindingIrV1 twoVaults(BindingIrV1.Limits limits) {
        var mapping = BindingIrV1.Mapping.fields(List.of(
                new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("deposit"))));
        return new BindingIrV1(List.of(
                new BindingIrV1.Component("vault", "vault", "vault.command.v1", Map.of(), 0),
                new BindingIrV1.Component("ledger", "ledger", "ledger.command.v1",
                        Map.of("tier", new BindingSourceV1.Literal("standard")), 0),
                new BindingIrV1.Component("vault2", "vault", "vault2.command.v1", Map.of(), 0)), List.of(),
                List.of(new BindingIrV1.Binding("credit", "vault", EVENT, List.of(),
                                new BindingIrV1.CommandTarget("ledger", "transfer", mapping)),
                        new BindingIrV1.Binding("credit2", "vault2", EVENT, List.of(),
                                new BindingIrV1.CommandTarget("ledger", "transfer", mapping))), limits, 1);
    }

    private static BindingIrV1.Limits limits(int derivedPerBlock, int afterEvents) {
        return new BindingIrV1.Limits(8, 32, derivedPerBlock, 65536, 2, 8, 65536, 128, 16, 65536, 1048576,
                33554432, 4, afterEvents);
    }

    private static BindingIrV1 document(BindingIrV1.Limits limits, boolean poison, long generation, boolean bound) {
        return document(limits, poison, generation, bound, false);
    }

    private static BindingIrV1 document(BindingIrV1.Limits limits, boolean poison, long generation, boolean bound,
                                        boolean crossing) {
        List<BindingIrV1.Binding> bindings = new ArrayList<>();
        var mapping = BindingIrV1.Mapping.fields(List.of(
                new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("deposit"))));
        if (bound) {
            bindings.add(new BindingIrV1.Binding("credit", "vault", EVENT, List.of(),
                    new BindingIrV1.CommandTarget("ledger", "transfer", mapping), crossing));
            if (poison) {
                bindings.add(new BindingIrV1.Binding("credit-large", "vault", EVENT, List.of(
                        new BindingIrV1.FieldClause("amount", BindingIrV1.Operator.GT,
                                List.of(new BindingSourceV1.Literal(100L)))),
                        new BindingIrV1.CommandTarget("ledger", "transfer", mapping)));
            }
        }
        // The user-message path: a vault command's baseline event derives one ledger transfer.
        bindings.add(new BindingIrV1.Binding("user", "vault", BindingProgram.BASELINE, List.of(),
                new BindingIrV1.CommandTarget("ledger", "transfer", BindingIrV1.Mapping.fields(List.of(
                        new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("bodyLength")),
                        new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("user")))))));
        return new BindingIrV1(List.of(
                new BindingIrV1.Component("vault", "vault", "vault.command.v1", Map.of(), 0),
                new BindingIrV1.Component("ledger", "ledger", "ledger.command.v1",
                        Map.of("tier", new BindingSourceV1.Literal("standard")), 0)),
                List.of(), bindings, limits, generation);
    }

    /** One workflow generation over in-memory component states, with older generations by height. */
    private static final class Fixture implements CompositeWorkflowContext {
        final MemoryState vault = new MemoryState();
        final MemoryState vault2 = new MemoryState();
        final MemoryState ledgerState = new MemoryState();
        final MemoryState workflow = new MemoryState();
        final List<OutcomeRecordV1> outcomes = new ArrayList<>();
        final RecordKernel ledger = new RecordKernel();
        final Map<Long, CompositeWorkflow> pinned = new LinkedHashMap<>();
        final Map<String, ComponentGeneration> generations = Map.of(
                "vault", new ComponentGeneration("vault", "1", 1), "ledger", new ComponentGeneration("ledger", "1", 1),
                "vault2", new ComponentGeneration("vault2", "1", 1));
        final EventBindingWorkflow engine;

        Fixture(BindingIrV1.Limits limits, boolean poison) {
            this(limits, poison, false);
        }

        Fixture(BindingIrV1.Limits limits, boolean poison, boolean crossing) {
            this(document(limits, poison, 1, true, crossing));
        }

        Fixture(BindingIrV1 document) {
            ledger.selfId = "ledger";
            engine = workflow(document, 1);
        }

        EventBindingWorkflow workflow(BindingIrV1 ir, long generation) {
            Map<String, TransitionKernel<?, ?>> kernels = new LinkedHashMap<>();
            ir.components().forEach(component -> kernels.put(component.id(),
                    component.id().equals("ledger") ? ledger : new VaultKernel()));
            BindingProgram program = new BindingProgram(ir, kernels);
            var descriptor = new WorkflowDescriptor(EventBindingWorkflow.ID, "1",
                    ir.components().stream().map(BindingIrV1.Component::ingressTopic).toList(), generation, 0,
                    ir.components().stream().map(component -> generations.get(component.id())).toList(), 16);
            return new EventBindingWorkflow(program, descriptor, generations, AppChainTestProfiles.enabledEffects(16));
        }

        /** Copies another fixture's committed component and workflow state, as a snapshot restore does. */
        void copyFrom(Fixture other) {
            List.of(vault, vault2, ledgerState, workflow).forEach(state -> state.values.clear());
            vault.values.putAll(other.vault.values);
            vault2.values.putAll(other.vault2.values);
            ledgerState.values.putAll(other.ledgerState.values);
            workflow.values.putAll(other.workflow.values);
        }

        void enqueue(long amount, int index) {
            enqueue(vault, amount, index);
        }

        void enqueue(MemoryState store, long amount, int index) {
            byte[] depositId = new byte[]{(byte) amount};
            AfterCommitEvents.offer(AfterCommitEvents.Store.of(store),
                    new AfterCommitEvents.Subscription(Set.of(EVENT), 1), EVENT,
                    TransitionScalars.encode(Map.of("depositId", depositId, "amount", amount)),
                    new AfterCommitEvents.Origin(NODE, 1, index));
        }

        void apply(long height, AppMessage... messages) {
            applyWith(engine, height, messages);
        }

        void applyWith(EventBindingWorkflow workflow, long height, AppMessage... messages) {
            AppBlock block = new AppBlock(1, "chain", height, new byte[32], 0, new byte[0], height,
                    new byte[32], new byte[32], List.of(messages), new byte[32], FinalityCert.empty());
            OutcomeBuffer buffer = new OutcomeBuffer(block.height());
            workflow.apply(AppBlockExecutionContext.fromValidatedBlock(block).withOutcomes(buffer, "composite"), this);
            outcomes.addAll(buffer.records());
        }

        AfterCommitEvents.Header header() {
            return headerOf(vault);
        }

        AfterCommitEvents.Header headerOf(MemoryState store) {
            return AfterCommitEvents.header(AfterCommitEvents.Store.of(store));
        }

        Optional<byte[]> receiptBytes(long eventId) {
            return receiptBytes(EventBindingWorkflow.afterSourceId("vault", eventId));
        }

        Optional<byte[]> receiptBytes(byte[] sourceMessageId) {
            return CascadeHarness.receiptBytes(outcomes, sourceMessageId);
        }

        BindingReceiptV1 receipt(long eventId) {
            return BindingReceiptV1.decode(receiptBytes(eventId).orElseThrow());
        }

        List<String> ledgerRecords() { return ledgerState.businessKeys(); }

        @Override public AppStateWriter state(ComponentGeneration participant) {
            return switch (participant.componentId()) {
                case "vault" -> vault;
                case "vault2" -> vault2;
                default -> ledgerState;
            };
        }
        @Override public AppEffectEmitter effects(ComponentGeneration owner) {
            return new AppEffectEmitter() {
                @Override public EffectId emit(org.yanoproject.x.framework.api.appchain.effects.EffectIntent intent) {
                    throw new AssertionError("no effects");
                }
                @Override public long pendingCount() { return 0; }
            };
        }
        @Override public TopicWire.EffectiveOutcome topicPolicy(String topic) {
            return new TopicWire.EffectiveOutcome(TopicWire.OutcomeKind.DISABLED, null, null, List.of());
        }
        @Override public Optional<byte[]> topicSchema(String irHash) { return Optional.empty(); }
        @Override public AppStateWriter workflowState() { return workflow; }
        @Override public int remainingEffectCapacity() { return 16; }
        @Override public ClaimResult claim(String id, byte[] hash) {
            throw new AssertionError("event bindings claim nothing (ADR-071 D10)");
        }
        @Override public Optional<CompositeWorkflow> generation(long fromHeight) {
            return Optional.ofNullable(pinned.get(fromHeight));
        }
    }

    /** A vault whose L1 steps run in its own apply; its kernel only declares the after-commit event. */
    static final class VaultKernel implements TransitionKernel<byte[], Object> {
        @Override public MessageCodec<byte[]> codec() {
            return new MessageCodec<>() {
                @Override public byte[] encode(byte[] value) { return value.clone(); }
                @Override public byte[] decode(byte[] body) { return body.clone(); }
                @Override public Class<byte[]> type() { return byte[].class; }
            };
        }
        @Override public Object facts(byte[] command, TransitionContext context, AppStateReader state) {
            return Boolean.TRUE;
        }
        @Override public TransitionDecision decide(byte[] command, TransitionContext context, Object facts) {
            return TransitionDecision.approve(new TransitionPlan(List.of(), List.of(), List.of(), List.of(),
                    List.of()));
        }
        @Override public List<CommandDescriptor> commands() {
            return List.of(new CommandDescriptor("raw", CommandDescriptor.Layout.RAW_BYTES, 0, List.of()));
        }
        @Override public List<EventDescriptor> events() { return List.of(); }
        @Override public List<EventDescriptor> afterCommitEvents() {
            return List.of(new EventDescriptor(EVENT, List.of(
                    new CommandDescriptor.Field("depositId", TransitionScalars.Type.BYTES, true,
                            CommandDescriptor.Role.DATA),
                    new CommandDescriptor.Field("amount", TransitionScalars.Type.INTEGER, true,
                            CommandDescriptor.Role.DATA))));
        }
        @Override public ConfigurationDescriptor configuration() { return ConfigurationDescriptor.empty(); }
    }

    private static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }

    private static Map<String, String> hexed(MemoryState state) {
        Map<String, String> values = new java.util.TreeMap<>();
        state.values.forEach((key, value) -> values.put(key, hex(value)));
        return values;
    }
}
