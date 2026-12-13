package org.yanoproject.x.composite.bindings;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.composite.ComponentGeneration;
import org.yanoproject.x.composite.CompositeStateKeys;
import org.yanoproject.x.composite.CompositeWorkflow;
import org.yanoproject.x.composite.CompositeWorkflowContext;
import org.yanoproject.x.composite.WorkflowDescriptor;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.schema.CborSchema;
import org.yanoproject.x.framework.api.appchain.topics.TopicMessageView;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionEvent;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlans;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.framework.api.appchain.transition.TransitionWorkAccounting;
import org.yanoproject.x.framework.api.appchain.transition.TransitionWorkBudget;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Executes declarative cascades in breadth-first order with one business-failure boundary per source message.
 *
 * <p>Each command reads a component-scoped overlay containing earlier approved writes in the same cascade.
 * Plans, derived effects, and the bounded receipt are checked before component state is committed. A rejected
 * cascade keeps its receipt and work accounting, but does not commit its component plans. Work already spent
 * is deliberately not refunded: repeatedly failing commands must not bypass the per-block work limits.
 *
 * <p>Each cascade's receipt is an outcome record (ADR-071 D2), source {@link BindingReceiptV1#OUTCOME_SOURCE}, lookup
 * key the source message id, emitted after the cascade's plans commit; no receipt is written to state. A source runs
 * once: a message id finalizes at most once (ADR-071 D5), and an after-commit entry leaves its queue in the same
 * transition as its cascade.
 *
 * <p>Every step, source or derived, also passes the admission rules attached to its target component (ADR-031.3):
 * rules that do not read facts after the kernel's admit hooks and before work is reserved, and fact rules only after
 * the kernel approved, with the facts instance that produced the approval. A denial is one more per-source-message
 * rejection; each step's receipt records the rules that held and the first that did not. Rules may read declared
 * state through the cascade overlays and quantify over the kernel's write view of the decoded command; write
 * coverage comes only from the facts instance of the approval (ADR-031.4).
 *
 * <p>The enclosing composite/host transaction supplies block-level atomicity. Infrastructure failures during
 * commit propagate to that transaction; this class must not turn a partially committed infrastructure failure
 * into an ordinary rejected-message receipt. Instances retain only non-consensus diagnostic snapshots
 * between blocks; all execution decisions use the supplied block context and authenticated state.
 *
 * <p><b>After-commit events</b> (ADR-066 D8, framework item 7). Before the block's message sources, the workflow drains
 * the participants' after-commit queues ({@link AfterCommitEvents}): in committed component order, starting at the
 * component with a non-empty queue that the block height selects, then queue order, at most
 * {@code afterEventsPerBlock} events. Each event is a cascade source whose id is
 * {@code blake2b-256("after" ‖ componentId ‖ u64(eventId))}; the cascade uses the stored origin's sender, the origin's
 * block index as provenance, and the draining block's height and timestamp for every check. Queued events consume at
 * most half of each block budget (derived commands, expression work, crypto work and effects); the other half stays
 * reserved for message sources. A completed or step-rejected cascade is final: its receipt and the dequeue commit
 * together. A cascade stopped by a block budget is decided by position: after an earlier cascade of the block it is
 * <em>deferred</em>, with no receipt, and stays at the head; as the block's first cascade, on fresh
 * budgets, it can never fit and is rejected with a receipt like any final outcome. An entry is drained by the bindings
 * of the workflow generation it was enqueued under ({@link CompositeWorkflowContext#generation}), against that
 * generation's half of its own derived and expression budgets (Codex P4). No step of a cascade
 * sourced from an after-commit event may cross a topic writer policy.
 */
public final class EventBindingWorkflow implements CompositeWorkflow {
    public static final String ID = "event-bindings";
    private static final byte[] WORK_KEY = "work".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EXPRESSION_KEY = "expression-work".getBytes(StandardCharsets.US_ASCII);
    /** A source cascade's outcome; only an after-commit cascade can be {@code DEFERRED}. */
    enum Outcome { ACCEPTED, REJECTED, DEFERRED }
    private final BindingProgram program;
    private final WorkflowDescriptor descriptor;
    private final Map<String, ComponentGeneration> generations;
    private final Map<String, String> ingress;
    private final AppChainConsensusProfile consensus;
    private volatile Map<String, Object> diagnostics = Map.of();

    public EventBindingWorkflow(BindingProgram program, WorkflowDescriptor descriptor,
                                Map<String, ComponentGeneration> generations, AppChainConsensusProfile consensus) {
        this.program = program;
        this.descriptor = descriptor;
        this.generations = Map.copyOf(generations);
        this.consensus = consensus;
        Map<String, String> routes = new LinkedHashMap<>();
        program.ir().components().forEach(component -> routes.put(component.ingressTopic(), component.id()));
        this.ingress = Map.copyOf(routes);
    }
    @Override public WorkflowDescriptor descriptor() { return descriptor; }

    /**
     * ADR-066 D8: the after-commit subscriptions this generation's bindings hold for one component, which the composite
     * passes to the component's {@code apply} for each block; empty when no binding subscribes to its events.
     */
    public Optional<AfterCommitEvents.Subscription> afterCommitSubscription(String componentId) {
        Set<String> events = program.afterCommitSubscriptions().get(componentId);
        return events == null || events.isEmpty() ? Optional.empty()
                : Optional.of(new AfterCommitEvents.Subscription(events, descriptor.fromHeight()));
    }

    /**
     * The resolved slot and static-ness of each rule attachment, keyed {@code <component>/<index>}: {@code fact} or
     * {@code admission}, then {@code true} or {@code false}. A rule that reads write coverage is a fact rule even
     * without reading {@code facts.*} (ADR-031.4 §1.6); the classification depends only on the committed profile and
     * the kernels' declarations, so capability manifests stay deterministic.
     */
    public Map<String, List<String>> ruleAttachmentSlots() {
        Map<String, List<String>> slots = new LinkedHashMap<>();
        for (var component : program.ir().components()) {
            var rules = program.rules().component(component.id());
            rules.ordered().forEach(rule -> slots.put(component.id() + "/" + rule.index(), List.of(
                    rule.factRule() ? "fact" : "admission", Boolean.toString(rule.isStatic()))));
        }
        return Map.copyOf(slots);
    }
    /** Returns the last locally completed apply's counters, never read by execution or persisted as authority. */
    @Override public Map<String, Object> operationalStatus() { return diagnostics; }

    /**
     * Rejects malformed commands and statically impossible subscribed-baseline size/work before pooling.
     * Uses full committed allowances, never a node-local remaining-block counter; stateful authorization,
     * native event output and dynamic fan-out remain authoritative apply-time checks. Static admission rules
     * attached to the source component are then evaluated with a fresh local budget, over the command and its write
     * view; this is advisory, since block-time evaluation is authoritative and followers never run it. A refusal
     * carries structured details (rule, deny code, deciding write) for REST callers (bloxbean/yano#153).
     */
    @Override public AdmissionResult validate(AppMessage source) {
        return validate(source, null);
    }

    /**
     * ADR-059 addition 16: the same admission, with the committed tip's timestamp and the source component's
     * namespaced committed reader handed to its kernel ({@link TransitionKernel#admit(Object, AdmissionContext)}).
     */
    @Override public AdmissionResult validateForBlock(AppMessage source, AdmissionContext context) {
        return validate(source, Objects.requireNonNull(context, "context"));
    }

    private AdmissionResult validate(AppMessage source, AdmissionContext admission) {
        String component = ingress.get(source.getTopic());
        if (component == null) return AdmissionResult.reject("UNKNOWN_BINDING_SOURCE");
        try {
            var limits = program.ir().limits();
            var baseline = baselineEstimate(component, source.getTopic(), source.getSender(), source.getMessageId(),
                    source.getBody());
            long mandatory = mandatoryWork(source.getBody(), baseline);
            if (mandatory > limits.maxExpressionWorkPerCascade()
                    || baseline != null && baseline.decodingWork() > limits.maxExpressionWorkPerBlock()) {
                return AdmissionResult.reject("COMMAND_WORK_EXCEEDED");
            }
        } catch (BindingFailure predictable) {
            return AdmissionResult.reject(predictable.code());
        }
        if (TopicMessageView.of(source).flatMap(TopicMessageView::schemaHash).isPresent()
                && !TopicRuleViews.acceptsTopicSchema(program.kernel(component).commands())) {
            return AdmissionResult.reject("TOPIC_SCHEMA_INCOMPATIBLE");
        }
        AdmissionContext componentAdmission = admission == null ? null : admission.withCommittedState(
                CompositeStateKeys.componentReader(component, admission.committedState()));
        return validateKernel(program.kernel(component), component, source, componentAdmission);
    }

    /**
     * Decoding failures are bad input; failures in the stateless admission implementation are not. An accepted
     * command then passes the component's static rules, which may read its write view.
     */
    private <C> AdmissionResult validateKernel(TransitionKernel<C, ?> kernel, String component, AppMessage source,
                                               AdmissionContext admission) {
        byte[] body = source.getBody();
        var codec = kernel.codec();
        C command;
        try {
            command = codec.decode(body);
        } catch (RuntimeException malformed) {
            return AdmissionResult.reject("MALFORMED_SOURCE_COMMAND");
        }
        AdmissionResult admitted = Objects.requireNonNull(
                admission == null ? kernel.admit(command) : kernel.admit(command, admission),
                admission == null ? "kernel returned null stateless admission" : "kernel returned null admission");
        if (!admitted.isAccepted()) return admitted;
        return program.rules().advisory(component, source, program.ir().limits(), () -> kernel.ruleWrites(command));
    }

    /**
     * Processes routed messages in their original block order, sharing one work budget across all cascades.
     * Transient authenticated work counters are removed before the successfully applied block is finalized.
     *
     * @param execution routed messages together with their original block positions
     * @param context participant-scoped writers, effect emitters, and the transient workflow work counters
     */
    @Override public void apply(AppBlockExecutionContext execution, CompositeWorkflowContext context) {
        var limits = program.ir().limits();
        Work work = new Work(limits.maxExpressionWorkPerBlock(), limits.maxDerivedPerBlock());
        Work after = drainAfterEvents(execution, context, work);
        int visible = 0;
        for (AppMessage source : execution.messages()) {
            int index = execution.originalMessageIndex(visible++);
            cascade(source, TransitionContext.of(execution.block(), index, source), context, work, null, execution);
        }
        context.workflowState().delete(WORK_KEY);
        context.workflowState().delete(EXPRESSION_KEY);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("height", execution.block().height());
        status.put("accepted", work.accepted);
        status.put("rejected", work.rejected);
        status.put("derived", work.derived);
        status.put("evaluationWork", work.expressions.used());
        status.put("afterDrained", after.accepted + after.rejected);
        status.put("afterDeferred", after.deferred);
        status.put("afterQueues", after.queues);
        diagnostics = Map.copyOf(status);
    }

    /**
     * Drains after-commit queues before the block's message sources (ADR-066 D8 steps 2 and 3) against the
     * after-event share of the block budgets, then charges what the share used to the block's budgets.
     *
     * @return the share's counters, for diagnostics
     */
    private Work drainAfterEvents(AppBlockExecutionContext execution, CompositeWorkflowContext context, Work work) {
        AppBlock block = execution.block();
        var limits = program.ir().limits();
        List<String> order = program.ir().components().stream().map(BindingIrV1.Component::id).toList();
        boolean pending = false;
        for (String component : order) {
            var store = AfterCommitEvents.Store.of(context.state(generations.get(component)));
            if (AfterCommitEvents.header(store).count() > 0) pending = true;
        }
        int effects = pending ? context.remainingEffectCapacity() : 0;
        Work share = afterShare(effects);
        if (!pending) {
            share.queues = queueStatus(order, context);
            return share;
        }
        // Codex N13: the start rotates over the fixed committed order, so no non-empty queue can be passed over
        // forever by a changing set of others; empty queues are skipped.
        int start = (int) Math.floorMod(block.height(), (long) order.size());
        int drained = 0;
        int ran = 0;
        // Codex P4: an entry pinned to an earlier generation is drained against that generation's own share of
        // its limits, so a profile that lowers a budget can never turn a queued event into a capacity rejection.
        // Effect and crypto shares stay block-wide: every share reads the same remaining capacity.
        Map<Long, Work> shares = new LinkedHashMap<>();
        shares.put(descriptor.fromHeight(), share);
        drain:
        for (int offset = 0; offset < order.size(); offset++) {
            String component = order.get((start + offset) % order.size());
            var store = AfterCommitEvents.Store.of(context.state(generations.get(component)));
            while (drained < limits.afterEventsPerBlock()) {
                var entry = AfterCommitEvents.peek(store).orElse(null);
                if (entry == null) break;
                EventBindingWorkflow owner = entry.workflowGeneration() == descriptor.fromHeight() ? this
                        : context.generation(entry.workflowGeneration())
                                .filter(EventBindingWorkflow.class::isInstance).map(EventBindingWorkflow.class::cast)
                                .orElseThrow(() -> new IllegalStateException(
                                        "after-commit entry pins an unavailable workflow generation: "
                                                + entry.workflowGeneration()));
                Work ownerShare = shares.computeIfAbsent(entry.workflowGeneration(),
                        generation -> owner.afterShare(effects));
                Outcome outcome = owner.afterCascade(component, entry, execution, context, ownerShare, ran++ == 0);
                if (outcome == Outcome.DEFERRED) break drain;
                // ADR-071 I13: the entry leaves the queue in the transition that ran its cascade, so no restart,
                // catch-up or replay can cascade it twice; this removal is its only idempotency guard.
                AfterCommitEvents.remove(store, entry);
                drained++;
            }
        }
        for (Work used : shares.values()) {
            // A pinned generation's share can exceed the active budget; what remains for message sources saturates.
            work.expressions.absorb(used.expressions.used());
            work.derived += used.derived;
            if (used == share) continue;
            share.accepted += used.accepted;
            share.rejected += used.rejected;
            share.deferred += used.deferred;
        }
        share.queues = queueStatus(order, context);
        return share;
    }

    /** This generation's after-event share: half of its block budgets, and half of the block's effect capacity. */
    private Work afterShare(int effects) {
        var limits = program.ir().limits();
        Work share = new Work(limits.maxExpressionWorkPerBlock() / 2, limits.maxDerivedPerBlock() / 2);
        share.afterShare(effects, effects / 2);
        return share;
    }

    /**
     * Node-local diagnostics of each non-empty or overflowed queue after the drain (Codex N18): entries still queued,
     * events dropped because the queue was full or unencodable, and the last dropped event id.
     */
    private Map<String, Object> queueStatus(List<String> order, CompositeWorkflowContext context) {
        Map<String, Object> queues = new LinkedHashMap<>();
        for (String component : order) {
            var store = AfterCommitEvents.Store.of(context.state(generations.get(component)));
            var header = AfterCommitEvents.header(store);
            if (header.count() == 0 && header.overflow() == 0) continue;
            queues.put(component, Map.of("afterQueued", header.count(), "afterDropped", header.overflow(),
                    "lastDroppedId", header.lastDroppedId()));
        }
        return Map.copyOf(queues);
    }

    /** One queued event as a cascade source: its stored origin's sender, the draining block's height and time. */
    private Outcome afterCascade(String component, AfterCommitEvents.Entry entry, AppBlockExecutionContext execution,
                                 CompositeWorkflowContext context, Work share, boolean first) {
        if (!generations.containsKey(component)) {
            throw new IllegalStateException("after-commit entry names a component outside its generation");
        }
        AppBlock block = execution.block();
        byte[] id = afterSourceId(component, entry.eventId());
        String topic = program.ir().components().stream().filter(candidate -> candidate.id().equals(component))
                .findFirst().orElseThrow().ingressTopic();
        byte[] sender = entry.origin().sender();
        AppMessage source = AppMessage.builder().messageId(id).chainId(block.chainId()).topic(topic).sender(sender)
                .senderSeq(entry.eventId()).expiresAt(Long.MAX_VALUE).body(entry.payload()).authScheme(0)
                .authProof(new byte[0]).build();
        TransitionContext origin = new TransitionContext(block.height(), block.timestamp(), entry.origin().index(),
                id, topic, sender);
        return cascade(source, origin, context, share, new After(component, entry.transitionEvent(), first),
                execution);
    }

    /**
     * The source id of an after-commit event (ADR-066 D8 step 2): {@code blake2b-256("after" ‖ componentId ‖
     * u64(eventId))}, the component id in ASCII and the event id big-endian. It feeds the derived command identity.
     */
    public static byte[] afterSourceId(String componentId, long eventId) {
        byte[] domain = "after".getBytes(StandardCharsets.US_ASCII);
        byte[] component = componentId.getBytes(StandardCharsets.US_ASCII);
        return Blake2bUtil.blake2bHash256(ByteBuffer.allocate(domain.length + component.length + Long.BYTES)
                .put(domain).put(component).putLong(eventId).array());
    }

    /** Only subscribed baseline events need a scalar envelope; native-only commands retain host body capacity. */
    private BindingPayload.Estimate baselineEstimate(String component, String topic, byte[] sender,
                                                     byte[] messageId, byte[] body) {
        return program.bindings(component, BindingProgram.BASELINE).isEmpty() ? null
                : BindingPayload.estimate(topic, sender, messageId, body, program.ir().limits().maxEventPayloadBytes());
    }

    private static long mandatoryWork(byte[] body, BindingPayload.Estimate baseline) {
        return 1L + body.length + (baseline == null ? 0 : baseline.preparationWork() + baseline.decodingWork());
    }

    /**
     * Host-bounded source preparation spends only cascade work. Binding-selected processing and all derived
     * dispatches spend shared block work as well, preventing derived amplification from escaping that budget.
     */
    private static void chargeStep(long units, boolean shared, BindingExpressionEvaluator.Budget cascade,
                                   BindingExpressionEvaluator.Budget block) {
        if (shared) BindingWork.charge(units, cascade, block);
        else cascade.charge(units);
    }

    private Outcome cascade(AppMessage source, TransitionContext origin, CompositeWorkflowContext context, Work work,
                            After after, AppBlockExecutionContext execution) {
        String component = after != null ? after.component : ingress.get(source.getTopic());
        if (component == null) throw new IllegalStateException("source route is not declared");
        var limits = program.ir().limits();
        var expressionBudget = new BindingExpressionEvaluator.Budget(limits.maxExpressionWorkPerCascade());
        Map<String, Overlay> overlays = new LinkedHashMap<>();
        generations.forEach((id, generation) -> overlays.put(id, new Overlay(context.state(generation))));
        List<Planned> plans = new ArrayList<>();
        List<BindingReceiptV1.Step> trace = new ArrayList<>();
        ArrayDeque<Step> queue = new ArrayDeque<>();
        queue.add(new Step(component, source.getBody(), origin, null, 0, 0, false,
                after == null ? null : after.event));
        Set<String> consumed = new HashSet<>();
        Set<String> written = new HashSet<>();
        int produced = 0;
        Step current = queue.getFirst();
        String failure = null;
        List<String> currentEvents = List.of();
        List<BindingReceiptV1.Condition> conditions = new ArrayList<>();
        BindingReceiptV1.RuleTrace currentRules = BindingReceiptV1.RuleTrace.NONE;
        work.budgetStop = false;
        long refusedCharges = work.expressions.failures();
        try {
            // Codex P6: a queued after-commit event is checked only where a binding matches (below), so an event
            // whose conditions are all false completes with its receipt even when the derived allowance is spent.
            if (after == null && work.derived >= work.derivedCap
                    && program.ir().bindings().stream()
                            .anyMatch(binding -> binding.sourceComponent().equals(component))) {
                throw work.stop(new BindingFailure("CAPACITY_EXCEEDED"));
            }
            while (!queue.isEmpty()) {
                current = queue.removeFirst();
                currentEvents = List.of();
                conditions = new ArrayList<>();
                currentRules = BindingReceiptV1.RuleTrace.NONE;
                if (current.depth > limits.maxCascadeDepth()) throw new BindingFailure("LIMIT_DEPTH");
                List<TransitionEvent> events;
                if (current.after != null) {
                    // ADR-066 D8: the committed step's event is the source; there is no command to decide. Its
                    // preparation is charged to the block's after-event share too.
                    chargeStep(1L + current.body.length, true, expressionBudget, work.expressions);
                    events = List.of(current.after);
                    currentEvents = List.of(current.after.eventId());
                } else {
                    var baselineEstimate = baselineEstimate(current.component, current.context.topic(), origin.sender(),
                            current.context.messageId(), current.body);
                    try {
                        long mandatory = mandatoryWork(current.body, baselineEstimate);
                        if (mandatory > limits.maxExpressionWorkPerCascade()) {
                            chargeStep(mandatory, current.depth > 0, expressionBudget, work.expressions);
                            throw new BindingFailure("COMMAND_WORK_EXCEEDED");
                        }
                        if (baselineEstimate != null
                                && baselineEstimate.decodingWork() > limits.maxExpressionWorkPerBlock()) {
                            BindingWork.charge(baselineEstimate.decodingWork(), expressionBudget, work.expressions);
                            throw new BindingFailure("COMMAND_WORK_EXCEEDED");
                        }
                    } catch (BindingFailure exhausted) {
                        throw new BindingFailure("COMMAND_WORK_EXCEEDED");
                    }
                    chargeStep(1L + current.body.length
                                    + (baselineEstimate == null ? 0 : baselineEstimate.preparationWork()),
                            current.depth > 0, expressionBudget, work.expressions);
                    Map<String, AppStateReader> participants = new LinkedHashMap<>();
                    for (String id : program.readParticipants(current.component)) {
                        participants.put(id, overlays.get(id));
                    }
                    if (current.depth > 0) {
                        checkTopicPolicy(current, context, expressionBudget, work.expressions, after != null);
                    }
                    else if (TopicMessageView.of(source).flatMap(TopicMessageView::schemaHash).isPresent()
                            && !TopicRuleViews.acceptsTopicSchema(program.kernel(current.component).commands())) {
                        throw new BindingFailure("TOPIC_SCHEMA_INCOMPATIBLE");
                    }
                    var rules = new BindingRules.Run(source, current.depth > 0);
                    TransitionDecision decision;
                    try {
                        decision = decide(program.kernel(current.component), current, overlays.get(current.component),
                                Map.copyOf(participants), context, bindingContext(origin, current), overlays,
                                expressionBudget, work.expressions, rules, work);
                    } finally {
                        currentRules = rules.trace();
                    }
                    if (decision instanceof TransitionDecision.Rejected rejected)
                            throw new BindingFailure(rejected.rejection().code());
                    TransitionPlan plan = ((TransitionDecision.Approved) decision).plan();
                    preflightMutations(current.component, plan, consumed, written);
                    plans.add(new Planned(current, plan));
                    overlays.get(current.component).apply(plan);
                    events = new ArrayList<>(plan.events());
                    if (events.stream().anyMatch(event -> BindingProgram.BASELINE.equals(event.eventId()))) {
                        throw new BindingFailure("RESERVED_EVENT_ID");
                    }
                    if (baselineEstimate != null) {
                        byte[] body = current.body;
                        byte[] baseline = TransitionScalars.encode(Map.of("topic", current.context.topic(),
                                "sender", origin.sender(), "messageId", current.context.messageId(), "body", body,
                                "bodyHash", Blake2bUtil.blake2bHash256(body), "bodyLength", (long) body.length));
                        events.add(new TransitionEvent(BindingProgram.BASELINE, baseline));
                    }
                    // The semantic event exists even when no subscriber requires its expensive scalar payload.
                    currentEvents = new ArrayList<>(plan.events().stream().map(TransitionEvent::eventId).toList());
                    currentEvents.add(BindingProgram.BASELINE);
                }
                Map<String, Object> producing = bindingContext(origin, current);
                for (TransitionEvent event : events) {
                    if (event.payload().length > limits.maxEventPayloadBytes())
                            throw new BindingFailure("EVENT_PAYLOAD_TOO_LARGE");
                    var selected = program.bindings(current.component, event.eventId());
                    chargeStep(1L + event.payload().length, current.depth > 0 || !selected.isEmpty(),
                            expressionBudget, work.expressions);
                    Map<String, Object> values = TransitionScalars.decode(event.payload());
                    validateEvent(current.component, event.eventId(), values);
                    for (var binding : selected) {
                        if (conditions.size() == BindingReceiptV1.MAX_CONDITION_RECORDS) {
                            throw new BindingFailure("RECEIPT_CAPACITY_EXCEEDED");
                        }
                        int failed = program.condition(binding, values, producing, overlays::get, expressionBudget,
                                work.expressions);
                        conditions.add(new BindingReceiptV1.Condition(binding.id(), failed));
                        if (failed >= 0) continue;
                        if (produced == limits.maxDerivedPerSourceMessage()) throw new BindingFailure("LIMIT_FANOUT");
                        if (work.derived >= work.derivedCap) {
                            throw work.stop(new BindingFailure("CAPACITY_EXCEEDED"));
                        }
                        produced++;
                        work.derived++;
                        byte[] id = derivedId(source.getMessageId(), binding.id(), produced);
                        byte[] payload;
                        try {
                            payload = program.payload(binding, values, producing, event.payload(), expressionBudget,
                                    work.expressions);
                        } catch (BindingFailure mappingFailure) {
                            // Preserve the parent's visited outcomes, then name the attempted child whose
                            // payload could not be built. No unvisited event/condition is manufactured.
                            trace.add(new BindingReceiptV1.Step(current.ordinal, current.depth, current.binding,
                                    current.component, current.context.messageId(), currentEvents, conditions,
                                    currentRules, "PLANNED", "", current.raw));
                            String targetComponent = binding.target() instanceof BindingIrV1.CommandTarget command
                                    ? command.component() : current.component;
                            String targetTopic = program.ir().components().stream()
                                    .filter(componentSpec -> componentSpec.id().equals(targetComponent))
                                    .findFirst().orElseThrow().ingressTopic();
                            var derived = new TransitionContext(origin.height(), origin.timestamp(),
                                    origin.originalMessageIndex(), id, targetTopic, origin.sender());
                            current = new Step(targetComponent, new byte[0], derived, binding.id(), produced,
                                    current.depth + 1,
                                    binding.target().mapping().kind() == BindingIrV1.MappingKind.RAW_BODY, null);
                            currentEvents = List.of();
                            conditions = new ArrayList<>();
                            currentRules = BindingReceiptV1.RuleTrace.NONE;
                            throw mappingFailure;
                        }
                        if (binding.target() instanceof BindingIrV1.CommandTarget target) {
                            String topic = program.ir().components().stream()
                                    .filter(c -> c.id().equals(target.component()))
                                    .findFirst().orElseThrow().ingressTopic();
                            TransitionContext derived = new TransitionContext(origin.height(), origin.timestamp(),
                                    origin.originalMessageIndex(), id, topic, origin.sender());
                            queue.addLast(new Step(target.component(), payload, derived, binding.id(), produced,
                                    current.depth + 1, target.mapping().kind() == BindingIrV1.MappingKind.RAW_BODY,
                                    null));
                        } else {
                            var target = (BindingIrV1.EffectTarget) binding.target();
                            EffectIntent effect = new EffectIntent(target.effectType(), payload,
                                    "binding/" + HexFormat.of().formatHex(id),
                                    target.gate().equals("app-final")
                                            ? FinalityGate.APP_FINAL : FinalityGate.L1_ANCHORED,
                                    target.resultPolicy().equals("none") ? ResultPolicy.NONE : ResultPolicy.CHAIN,
                                    target.expiryBlocks(), source.getMessageId());
                            TransitionContext effectContext = new TransitionContext(origin.height(), origin.timestamp(),
                                    origin.originalMessageIndex(), id, current.context.topic(), origin.sender());
                            plans.add(new Planned(new Step(current.component, payload, effectContext, binding.id(),
                                    produced, current.depth + 1, false, null),
                                    new TransitionPlan(List.of(), List.of(effect), List.of(), List.of())));
                            trace.add(new BindingReceiptV1.Step(produced, current.depth + 1, binding.id(),
                                    current.component, id, List.of(), List.of(), "EFFECT_PLANNED", "", false));
                        }
                    }
                }
                trace.add(new BindingReceiptV1.Step(current.ordinal, current.depth, current.binding,
                        current.component, current.context.messageId(), currentEvents,
                        conditions, currentRules, "PLANNED", "", current.raw));
                // Fail before any commit if the trace no longer fits its outcome-record cap.
                try { receipt(source, origin, true, null, "", trace).encode(); }
                catch (IllegalArgumentException capacity) { throw new BindingFailure("RECEIPT_CAPACITY_EXCEEDED"); }
            }
            EffectFailure effectFailure = preflightEffects(plans, origin.height(), work.remainingEffects(context));
            if (effectFailure != null) {
                current = effectFailure.step();
                BindingFailure stopped = new BindingFailure(effectFailure.code());
                throw effectFailure.code().equals("EFFECT_CAPACITY_EXCEEDED") ? work.stop(stopped) : stopped;
            }
        } catch (BindingFailure rejected) {
            failure = rejected.code();
            if (rejected.bindingId() != null && conditions.size() < BindingReceiptV1.MAX_CONDITION_RECORDS) {
                conditions.add(new BindingReceiptV1.Condition(rejected.bindingId(), rejected.clause()));
            }
        }
        if (failure != null && after != null && !after.first
                && (work.budgetStop || work.expressions.failures() > refusedCharges)) {
            // ADR-066 D8 step 3: stopped by the after-event share after an earlier cascade of this block. No
            // receipt is emitted and nothing is written, so the event stays at the head and is retried next block.
            work.deferred++;
            return Outcome.DEFERRED;
        }
        if (failure != null) {
            int failedOrdinal = current.ordinal;
            var prior = trace.stream().filter(step -> step.ordinal() == failedOrdinal).findFirst();
            if (prior.isPresent()) {
                currentEvents = prior.get().eventsProduced();
                conditions = prior.get().conditions();
                currentRules = prior.get().rules();
            }
            trace.removeIf(step -> step.ordinal() == failedOrdinal);
            trace.add(new BindingReceiptV1.Step(current.ordinal, current.depth, current.binding,
                    current.component, current.context.messageId(), currentEvents, conditions,
                    currentRules, "REJECTED", failure, current.raw));
        }
        trace.sort(Comparator.comparingInt(BindingReceiptV1.Step::ordinal));
        BindingReceiptV1 receipt = receipt(source, origin, failure == null,
                failure == null ? null : current.ordinal, failure == null ? "" : failure, trace);
        byte[] encoded;
        while (true) {
            try { encoded = receipt.encode(); break; }
            catch (IllegalArgumentException tooLarge) {
                failure = "RECEIPT_CAPACITY_EXCEEDED";
                compactFailureTrace(trace, current.ordinal);
                receipt = receipt(source, origin, false, current.ordinal, "RECEIPT_CAPACITY_EXCEEDED", trace);
            }
        }
        // Receipt encoding is part of approval, never a fallible operation after component commits.
        // No broad catch surrounds commit: remaining failures are infrastructure/invariant failures.
        // ADR-059 §7 framework addition 15, ADR-066 D7 (r16): only an approved cascade commits, plan by plan, and each
        // plan's outcome records are emitted with its writes, in plan order, under its component's id (the workflow's
        // view is unscoped, so it is scoped once per plan). A rejected cascade commits no plan.
        if (failure == null) {
            for (Planned plan : plans) {
                ComponentGeneration generation = generations.get(plan.step.component);
                TransitionPlans.commit(plan.plan, context.state(generation), context.effects(generation),
                        execution.withOutcomeSource(plan.step.component).outcomes());
            }
        }
        context.workflowState().put(WORK_KEY, ByteBuffer.allocate(4).putInt(work.derived).array());
        context.workflowState().put(EXPRESSION_KEY, ByteBuffer.allocate(8).putLong(work.expressions.used()).array());
        // ADR-071 D2: the receipt is the cascade's outcome record, emitted after its plans commit, accepted or not.
        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), encoded);
        if (failure == null) work.accepted++; else work.rejected++;
        return failure == null ? Outcome.ACCEPTED : Outcome.REJECTED;
    }

    /**
     * Reduces an oversized rejection trace without removing the diagnostic that explains its failure.
     * Higher-ordinal non-failed history is omitted first. If the failed step alone exceeds the byte cap,
     * its event names are omitted, while every visited condition (including the exact failing clause), its
     * admission-rule trace, binding, target, message id, original code, and raw-body marker is retained.
     *
     * <p>The remaining failed step necessarily fits: at most {@link BindingReceiptV1#MAX_CONDITION_RECORDS} conditions
     * with 127-character binding names, a maximal rule trace, maximal names and code, and the envelope stay below
     * {@link BindingReceiptV1#MAX_BYTES} (pinned by a test). A missing failed step or an oversized event-free failed
     * step is therefore an infrastructure invariant violation, not another truncation.
     *
     * @param trace mutable trace sorted by derivation ordinal
     * @param failedOrdinal ordinal that must remain represented by its diagnostic step
     */
    static void compactFailureTrace(List<BindingReceiptV1.Step> trace, int failedOrdinal) {
        if (trace.stream().noneMatch(step -> step.ordinal() == failedOrdinal)) {
            throw new IllegalStateException("rejected trace has no failed step");
        }
        for (int index = trace.size() - 1; index >= 0; index--) {
            if (trace.get(index).ordinal() != failedOrdinal) {
                trace.remove(index);
                return;
            }
        }
        var failed = trace.getFirst();
        if (failed.eventsProduced().isEmpty()) {
            throw new IllegalStateException("event-free failure diagnostic exceeds receipt limit");
        }
        trace.set(0, new BindingReceiptV1.Step(failed.ordinal(), failed.depth(), failed.bindingId(),
                failed.targetComponentId(), failed.messageId(), List.of(), failed.conditions(), failed.rules(),
                failed.status(), failed.code(), failed.rawBody()));
    }

    private void checkTopicPolicy(Step step, CompositeWorkflowContext context,
                                  BindingExpressionEvaluator.Budget cascade, BindingExpressionEvaluator.Budget block,
                                  boolean afterCommit) {
        TopicWire.EffectiveOutcome outcome = context.topicPolicy(step.context.topic());
        if (outcome.kind() == TopicWire.OutcomeKind.UNREGISTERED_REJECT) {
            throw new BindingFailure("TOPIC_UNREGISTERED");
        }
        if (outcome.kind() != TopicWire.OutcomeKind.POLICY) return;
        if (outcome.policy().retired()) throw new BindingFailure("TOPIC_RETIRED");
        if (!outcome.policy().schema().isEmpty()
                && !TopicRuleViews.acceptsTopicSchema(program.kernel(step.component).commands())) {
            throw new BindingFailure("TOPIC_SCHEMA_INCOMPATIBLE");
        }
        // ADR-066 D8 step 4: crossing is forbidden on every step of a cascade sourced from an after-commit event.
        boolean permitted = !afterCommit && program.ir().bindings().stream()
                .filter(binding -> binding.id().equals(step.binding)).findFirst().orElseThrow().crossesTopicPolicy();
        if (outcome.policy().writers().keys() != null && !permitted) {
            throw new BindingFailure("RULE_TOPIC_POLICY_CROSSING");
        }
        if (step.body.length > outcome.policy().maxPayloadBytes()) {
            throw new BindingFailure("TOPIC_PAYLOAD_TOO_LARGE");
        }
        if (!outcome.policy().schema().isEmpty()) {
            byte[] ir = context.topicSchema(outcome.policy().schema()).orElse(null);
            if (ir == null) throw new BindingFailure("TOPIC_SCHEMA_REJECTED");
            // Core exposes a bounded predicate, not measured work. Reserve its full evaluation allowance so
            // small payloads cannot amplify expensive schemas beyond the committed cascade and block budgets.
            BindingWork.charge((long) ir.length + step.body.length + CborSchema.MAX_EVALUATION_STEPS, cascade, block);
            if (!CborSchema.accepts(ir, step.body)) throw new BindingFailure("TOPIC_SCHEMA_REJECTED");
        }
    }

    /**
     * Decodes, admits and decides one step. The admission slot runs after both admit hooks and before any work is
     * reserved, so a denied command reserves none; the verified-fact slot runs only after an approved decision,
     * with the facts instance that produced it. A fact-rule denial discards the approved plan, which is safe
     * because plans commit only at the end of the cascade.
     */
    private <C, F> TransitionDecision decide(TransitionKernel<C, F> kernel, Step step, AppStateReader state,
                                            Map<String, AppStateReader> participants,
                                            CompositeWorkflowContext context, Map<String, Object> ruleContext,
                                            Map<String, Overlay> overlays, BindingExpressionEvaluator.Budget cascade,
                                            BindingExpressionEvaluator.Budget block, BindingRules.Run rules,
                                            Work work) {
        C command;
        var codec = kernel.codec();
        try { command = codec.decode(step.body); }
        catch (RuntimeException malformed) {
            throw new BindingFailure(step.depth == 0 ? "MALFORMED_SOURCE_COMMAND" : "MALFORMED_DERIVED_COMMAND");
        }
        // Both hooks are pure/repeatable: the default contextual hook delegates to stateless admission,
        // but an override must not bypass configured command bounds for derived messages.
        AdmissionResult admitted = Objects.requireNonNull(kernel.admit(command), "kernel admission");
        if (admitted.isAccepted()) {
            admitted = Objects.requireNonNull(kernel.admit(command, step.context), "kernel admission");
        }
        if (!admitted.isAccepted()) {
            String reason = kernelReason(admitted);
            throw new BindingFailure(reason != null ? reason : "ADMISSION");
        }
        program.rules().admissionSlot(step.component, step.body, ruleContext, overlays::get, cascade, block, rules,
                () -> kernel.ruleWrites(command));
        kernel.workRequest(command, step.context).ifPresent(request -> {
            var budget = program.workBudget(step.component, request.reference());
            var owner = generations.get(request.reference().participantId());
            if (work.cryptoShare && !withinHalf(context.state(owner), budget, step.context.height(),
                    request.units())) {
                throw work.stop(new BindingFailure("CRYPTO_WORK_EXCEEDED"));
            }
            if (!TransitionWorkAccounting.reserve(context.state(owner), budget, step.context.height(),
                    request.units())) {
                throw work.stop(new BindingFailure("CRYPTO_WORK_EXCEEDED"));
            }
        });
        F facts = kernel.facts(command, step.context, state, participants);
        TransitionDecision decision = kernel.decide(command, step.context, facts);
        if (decision instanceof TransitionDecision.Approved && program.rules().needsFacts(step.component, rules)) {
            program.rules().factSlot(step.component, kernel.ruleFactValues(command, step.context, facts), ruleContext,
                    overlays::get, cascade, block, rules, () -> kernel.ruleWrites(command),
                    () -> kernel.ruleWriteCoverage(command, step.context, facts));
        }
        return decision;
    }
    /**
     * A kernel's bounded admission reason ({@code [A-Z][A-Z0-9_]{0,62}}, not an engine rule code), which becomes the
     * step's code, for example {@code AMOUNT_UNREPRESENTABLE}; {@code null} for any other reason, or none, where the
     * step's code is the generic {@code ADMISSION}.
     */
    static String kernelReason(AdmissionResult rejected) {
        String reason = rejected.reason();
        return reason != null && reason.matches("[A-Z][A-Z0-9_]{0,62}")
                && !reason.startsWith(BindingIrV1.AdmissionRule.RESERVED_PREFIX) ? reason : null;
    }

    /** ADR-066 D8: whether a reservation stays within half of the block's crypto work budget. */
    private static boolean withinHalf(AppStateReader state, TransitionWorkBudget budget, long height, int units) {
        int used = state.get(budget.key()).filter(value -> value.length == TransitionWorkAccounting.ENCODED_BYTES)
                .map(ByteBuffer::wrap).filter(value -> value.getLong(0) == height).map(value -> value.getInt(8))
                .orElse(0);
        return units >= 0 && (long) used + units <= budget.maximumUnits() / 2;
    }

    private void validateEvent(String component, String event, Map<String, Object> values) {
        var schema = program.schema(component, event);
        values.forEach((field, value) -> {
            if (schema.get(field) != BindingExpressionEvaluator.type(value))
                    throw new BindingFailure("EVENT_TYPE_ERROR");
        });
        if (!BindingProgram.BASELINE.equals(event)) {
            var kernel = program.kernel(component);
            var descriptor = java.util.stream.Stream.concat(kernel.events().stream(),
                            kernel.afterCommitEvents().stream())
                    .filter(candidate -> candidate.eventId().equals(event)).findFirst().orElseThrow();
            if (descriptor.fields().stream().anyMatch(field -> field.required() && !values.containsKey(field.name()))) {
                throw new BindingFailure("EVENT_MISSING_FIELD");
            }
        }
    }
    /** Ordinary writes may overlap across steps; one-use consumption keys may not be overwritten or reused. */
    private void preflightMutations(String component, TransitionPlan plan,
                                            Set<String> consumed, Set<String> written) {
        for (StateMutation mutation : allWrites(plan)) {
            if (program.isAccountingKey(component, mutation.key())) {
                throw new BindingFailure("RESERVED_ACCOUNTING_KEY");
            }
            if (AfterCommitEvents.reserved(mutation.key())) throw new BindingFailure("RESERVED_AFTER_QUEUE_KEY");
            try { CompositeStateKeys.componentKey(component, mutation.key()); }
            catch (IllegalArgumentException tooLarge) { throw new BindingFailure("STATE_KEY_LIMIT"); }
            String key = component + "/" + HexFormat.of().formatHex(mutation.key());
            if (consumed.contains(key)) throw new BindingFailure("CONSUMPTION_CONFLICT");
        }
        for (StateMutation mutation : plan.consumptions()) {
            String key = component + "/" + HexFormat.of().formatHex(mutation.key());
            if (written.contains(key) || !consumed.add(key)) throw new BindingFailure("CONSUMPTION_CONFLICT");
        }
        for (StateMutation mutation : allWrites(plan)) {
            written.add(component + "/" + HexFormat.of().formatHex(mutation.key()));
        }
    }
    /** Returns the exact failing step so effect-only derivations are diagnosable in rejected receipts. */
    private EffectFailure preflightEffects(List<Planned> plans, long height, int remaining) {
        int count = 0;
        for (Planned plan : plans) for (EffectIntent intent : plan.plan.effects()) {
            if (plan.step.depth > program.ir().limits().maxCascadeDepth()) {
                return new EffectFailure(plan.step, "LIMIT_DEPTH");
            }
            if (++count > remaining) return new EffectFailure(plan.step, "EFFECT_CAPACITY_EXCEEDED");
            if (!consensus.effectsEnabled() || intent.payload().length > consensus.effectsMaxPayloadBytes()) {
                return new EffectFailure(plan.step, "EFFECT_PAYLOAD_LIMIT");
            }
            long expiry = intent.expiryBlocks() == 0
                    ? Math.min(consensus.effectsMaxExpiryBlocks(),
                            consensus.effectsResultWindowBlocks()) : intent.expiryBlocks();
            if (intent.result() == ResultPolicy.CHAIN && (expiry > consensus.effectsMaxExpiryBlocks()
                    || expiry > consensus.effectsResultWindowBlocks() || expiry > Long.MAX_VALUE - height)) {
                return new EffectFailure(plan.step, "EFFECT_EXPIRY_LIMIT");
            }
        }
        return null;
    }
    private static List<StateMutation> allWrites(TransitionPlan plan) {
        List<StateMutation> all = new ArrayList<>(plan.mutations());
        all.addAll(plan.consumptions());
        all.addAll(plan.receipts());
        return all;
    }
    private static BindingReceiptV1 receipt(AppMessage source, TransitionContext origin, boolean accepted,
                                            Integer failed, String code, List<BindingReceiptV1.Step> trace) {
        return new BindingReceiptV1(source.getMessageId(), origin.height(), accepted, failed, code, trace);
    }
    /**
     * Derives a replay-stable identifier using domain-separated Blake2b-256.
     * The preimage is the ASCII domain (including its NUL terminator), source id, ASCII binding id,
     * and the four-byte big-endian derivation ordinal. Changing this layout changes consensus behavior.
     *
     * @param source original source-message id, expected to contain 32 bytes
     * @param binding validated binding identifier
     * @param ordinal one-based derivation ordinal within the source cascade
     * @return a fresh 32-byte identifier
     */
    public static byte[] derivedId(byte[] source, String binding, int ordinal) {
        byte[] domain = "yano-x-derived-command-v1\0".getBytes(StandardCharsets.US_ASCII);
        byte[] name = binding.getBytes(StandardCharsets.US_ASCII);
        return Blake2bUtil.blake2bHash256(ByteBuffer.allocate(domain.length + source.length + name.length + 4)
                .put(domain).put(source).put(name).putInt(ordinal).array());
    }
    /**
     * The {@code context.*} values of one step (ADR-031.3 §5.3): the source height and originator sender, which
     * every step shares, and the step's own derivation record. Bindings see the step that produced their event;
     * rules see the step being admitted.
     */
    private static Map<String, Object> bindingContext(TransitionContext origin, Step step) {
        return Map.of("height", origin.height(), "sender", origin.sender(), "derived", step.depth > 0,
                "depth", (long) step.depth, "binding", step.binding == null ? "" : step.binding);
    }
    private record Step(String component, byte[] body, TransitionContext context,
                        String binding, int ordinal, int depth, boolean raw, TransitionEvent after) { }
    /** An after-commit source: its queue owner, its event, and whether it is the block's first cascade. */
    private record After(String component, TransitionEvent event, boolean first) { }
    private record Planned(Step step, TransitionPlan plan) { }
    private record EffectFailure(Step step, String code) { }
    private static final class Work {
        private int derived;
        private int accepted;
        private int rejected;
        private int deferred;
        private final int derivedCap;
        private final BindingExpressionEvaluator.Budget expressions;
        /** The after-event share: crypto work halved, effects bounded by {@code effectLimit} of the block. */
        private boolean cryptoShare;
        private int initialEffects = -1;
        private int effectLimit;
        /**
         * ADR-066 D8 step 3 (Codex N12): whether the current cascade was stopped by a block-level budget check (derived
         * commands, crypto work or effect capacity); with a refused block expression charge, only this defers an
         * after-commit cascade. A step's own business rejection is final whatever the budgets hold.
         */
        private boolean budgetStop;
        private Map<String, Object> queues = Map.of();
        BindingFailure stop(BindingFailure failure) {
            budgetStop = true;
            return failure;
        }
        Work(long maximum, int derivedCap) {
            expressions = new BindingExpressionEvaluator.Budget(maximum);
            this.derivedCap = derivedCap;
        }
        void afterShare(int initialEffects, int effectLimit) {
            this.cryptoShare = true;
            this.initialEffects = initialEffects;
            this.effectLimit = effectLimit;
        }
        int remainingEffects(CompositeWorkflowContext context) {
            int remaining = context.remainingEffectCapacity();
            if (initialEffects < 0) return remaining;
            return Math.max(0, Math.min(remaining, effectLimit - (initialEffects - remaining)));
        }
    }
    private static final class Overlay implements AppStateReader {
        private final AppStateReader parent;
        private final Map<String, Optional<byte[]>> changes = new LinkedHashMap<>();
        Overlay(AppStateReader parent) { this.parent = parent; }
        void apply(TransitionPlan plan) {
            for (StateMutation mutation : allWrites(plan)) {
                changes.put(HexFormat.of().formatHex(mutation.key()),
                        mutation.kind() == StateMutation.Kind.PUT ? Optional.of(mutation.value()) : Optional.empty());
            }
        }
        @Override public Optional<byte[]> get(byte[] key) {
            String id = HexFormat.of().formatHex(key);
            return (changes.containsKey(id) ? changes.get(id) : parent.get(key)).map(byte[]::clone);
        }
        @Override public byte[] stateRoot() { return parent.stateRoot().clone(); }
        @Override public long committedHeight() { return parent.committedHeight(); }
    }
}
