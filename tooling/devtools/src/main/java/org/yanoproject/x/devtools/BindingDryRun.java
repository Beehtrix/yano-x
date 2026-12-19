package org.yanoproject.x.devtools;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.composite.contracts.BindingCbor;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Executes one bounded fixture block through the real catalog-created composite state machine.
 *
 * <p>This is an execution rehearsal, not a node or cryptographic verifier. Source envelopes, base state/root,
 * membership, and consensus context are caller-supplied assumptions; no message signature, finality certificate,
 * state proof, or L1 anchor is authenticated. The receipt bytes the engine emits as outcome records are returned
 * unchanged. No
 * external effect is delivered, and no post-state commitment root is invented. A fresh machine must be supplied
 * for every run so operational caches cannot leak between fixtures.
 */
final class BindingDryRun {
    private static final int MAX_STATE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 16_384;
    private BindingDryRun() { }

    /**
     * Physical authenticated-state key/value pair, not a machine-local logical key.
     * Fixture inputs require values; a null output value denotes a committed deletion.
     */
    record Entry(String keyHex, String valueHex) { }

    /** Already-authenticated envelope assumptions; the command body uses the ordinary target machine's wire format. */
    record Message(String messageIdHex, String senderHex, long senderSeq, long expiresAt,
                   String topic, String bodyHex, String authProofHex) { }

    /** One explicit block, including an empty block; always executes the machine's complete block lifecycle. */
    record Fixture(long height, long timestamp, String stateRootHex, long pendingEffects,
                   List<Entry> state, List<Message> messages) {
        Fixture {
            if (height < 1 || timestamp < 0 || pendingEffects < 0) {
                throw new IllegalArgumentException("fixture counters");
            }
            state = List.copyOf(Objects.requireNonNull(state, "state"));
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
            if (state.size() > MAX_ENTRIES || messages.size() > 4096) {
                throw new IllegalArgumentException("fixture entry/message count limit");
            }
            hex(stateRootHex, 32, 32);
        }
    }

    /**
     * JSON-ready rehearsal output, with canonical receipt bytes and decoded diagnostic fields. {@code receipts}
     * holds every binding receipt the block emitted, in emission order; each entry's {@code messageIdHex} is the
     * receipt's source id and outcome lookup key (ADR-071 D2): a fixture message's id, or
     * {@code EventBindingWorkflow.afterSourceId(component, eventId)} for an after-commit event the block drained,
     * which an empty block can do too. {@code dispositions} is report-only metadata aligned with fixture message order: {@code executed} for a
     * message with a binding receipt, or {@code not-routed} for a message on a topic a component owns directly
     * (ADR-066 D8), which reaches that component without a cascade and has no binding receipt. Message ids are
     * unique in a block and finalize once (ADR-071 D5), so a fixture repeating one is refused. Dispositions are
     * never part of the legacy standard output.
     */
    record Result(String assurance, List<Map<String, Object>> receipts, List<Map<String, Object>> effects,
                  List<Entry> stateChanges, List<Entry> postState, List<String> dispositions) { }

    static final String EXECUTED = "executed";
    static final String NOT_ROUTED = "not-routed";

    static Result execute(AppStateMachine machine, BindingCatalogSession.ContextInput context, Fixture fixture) {
        AppChainConsensusProfile consensus = context.consensusProfile();
        if (fixture.messages().size() > consensus.maxBlockMessages()) {
            throw new IllegalArgumentException("fixture exceeds consensus maxBlockMessages");
        }
        Memory state = new Memory(fixture);
        List<AppMessage> messages = new ArrayList<>();
        long bodyBytes = 0;
        for (Message input : fixture.messages()) {
            byte[] body = hex(input.bodyHex(), 0, consensus.maxMessageBytes());
            bodyBytes = Math.addExact(bodyBytes, body.length);
            if (bodyBytes > consensus.maxBlockBytes()) throw new IllegalArgumentException("fixture block byte limit");
            if (input.topic() == null || input.topic().isBlank() || input.topic().startsWith("~")
                    || input.topic().length() > 127 || input.senderSeq() < 0 || input.expiresAt() < 0) {
                throw new IllegalArgumentException("fixture supports ordinary, bounded source envelopes only");
            }
            messages.add(AppMessage.builder().messageId(hex(input.messageIdHex(), 32, 32))
                    .chainId(context.chainId()).topic(input.topic()).sender(hex(input.senderHex(), 32, 32))
                    .senderSeq(input.senderSeq()).expiresAt(input.expiresAt()).body(body).authScheme(0)
                    .authProof(input.authProofHex() == null ? new byte[0]
                            : hex(input.authProofHex(), 0, 4096)).build());
        }
        // ADR-071 D5: a message id finalizes once, so a block never repeats one.
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (AppMessage message : messages) {
            if (!seen.add(HexFormat.of().formatHex(message.getMessageId()))) {
                throw new IllegalArgumentException("fixture message ids must be unique");
            }
        }
        String member = context.membership().members().getFirst();
        machine.init(state, new AppChainInfo(context.chainId(), member, context.membership().members().size()));
        for (AppMessage message : messages) {
            var admission = machine.validateForBlock(
                    AppBlockExecutionContext.machineMessage(message), fixture.height(), state);
            if (!admission.isAccepted()) {
                throw new IllegalArgumentException("fixture admission rejected: " + describe(admission));
            }
        }
        List<Map<String, Object>> effects = new ArrayList<>();
        AppEffectEmitter emitter = new AppEffectEmitter() {
            @Override public EffectId emit(EffectIntent intent) {
                if (!consensus.effectsEnabled() || effects.size() >= consensus.effectsMaxPerBlock()
                        || intent.payload().length > consensus.effectsMaxPayloadBytes()) {
                    throw new IllegalArgumentException("fixture effect exceeds consensus limits");
                }
                EffectId id = new EffectId(context.chainId(), fixture.height(), effects.size());
                effects.add(Map.of("effectId", id.canonical(), "type", intent.type(),
                        "payloadHex", HexFormat.of().formatHex(intent.payload()), "gate", intent.gate().name(),
                        "result", intent.result().name(), "scope", intent.scope(),
                        "expiryBlocks", intent.expiryBlocks()));
                return id;
            }
            @Override public long pendingCount() { return fixture.pendingEffects(); }
        };
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, context.chainId(), fixture.height(),
                new byte[32], 0, new byte[0], fixture.timestamp(), new byte[32], new byte[32], messages,
                hex(member, 32, 32), FinalityCert.empty());
        // ADR-071 D2: binding receipts are the block's outcome records, collected as the runtime would.
        OutcomeBuffer outcomes = new OutcomeBuffer(fixture.height());
        machine.apply(AppBlockExecutionContext.fromValidatedBlock(block).withOutcomes(outcomes, machine.id()), state,
                emitter);
        // Every binding receipt the block emitted, in emission order, under its outcome lookup key: a fixture
        // message's id, or the derived source id of an after-commit event the block drained.
        List<Map<String, Object>> receipts = new ArrayList<>();
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (OutcomeRecordV1 record : outcomes.records()) {
            if (!record.source().equals(BindingReceiptV1.OUTCOME_SOURCE)) continue;
            byte[] encoded = record.body();
            String key = HexFormat.of().formatHex(record.lookupKey());
            keys.add(key);
            // Refuse to present malformed plugin output as a binding receipt.
            BindingReceiptV1 decoded = BindingReceiptV1.decode(encoded);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("messageIdHex", key);
            entry.put("receiptHex", HexFormat.of().formatHex(encoded));
            entry.put("receipt", jsonValue(BindingCbor.decode(encoded, BindingReceiptV1.MAX_BYTES)));
            List<Map<String, Object>> trace = ruleTrace(decoded);
            if (!trace.isEmpty()) entry.put("rules", trace);
            Map<String, Object> refusal = ruleRefusal(decoded);
            if (refusal != null) entry.put("refusal", refusal);
            receipts.add(entry);
        }
        // A message on a topic its component owns (ADR-066 D8) reaches that component directly and has no receipt.
        List<String> dispositions = messages.stream()
                .map(message -> keys.contains(HexFormat.of().formatHex(message.getMessageId())) ? EXECUTED : NOT_ROUTED)
                .toList();
        return new Result("execution-only; fixture inputs are not authenticated; no post-state root or finality claim",
                List.copyOf(receipts), List.copyOf(effects), state.changes(), state.snapshot(),
                List.copyOf(dispositions));
    }

    /**
     * Each step's admission-rule trace (ADR-031.3 §5.8), readable without the positional receipt layout; empty
     * when no step evaluated a rule.
     */
    static List<Map<String, Object>> ruleTrace(BindingReceiptV1 receipt) {
        if (receipt.steps().stream().allMatch(step -> step.rules().equals(BindingReceiptV1.RuleTrace.NONE))) {
            return List.of();
        }
        return receipt.steps().stream().map(step -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("ordinal", step.ordinal());
            value.put("depth", step.depth());
            value.put("component", step.targetComponentId());
            value.put("held", step.rules().heldCount());
            value.put("failure", step.rules().failure() == null ? null : failure(step.rules().failure()));
            return value;
        }).toList();
    }

    /**
     * Explains a receipt refused by an admission rule: the step, the rule and clause, and the §5.8 consequence that
     * a refused step rejects its source message, so every earlier step of the cascade is rolled back.
     */
    static Map<String, Object> ruleRefusal(BindingReceiptV1 receipt) {
        if (receipt.accepted()) return null;
        var failed = receipt.steps().stream().filter(step -> step.ordinal() == receipt.failedStepOrdinal())
                .findFirst().orElse(null);
        if (failed == null || failed.rules().failure() == null) return null;
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("code", receipt.code());
        value.put("ordinal", failed.ordinal());
        value.put("depth", failed.depth());
        value.put("component", failed.targetComponentId());
        value.putAll(failure(failed.rules().failure()));
        String cause = switch (receipt.code()) {
            case "EXPRESSION_CAPACITY_EXCEEDED" -> "Evaluating an admission rule exhausted the expression work budget";
            case "ADMISSION_RULE_INPUT" -> "An admission rule had no usable input (the command view, the kernel's "
                    + "verified facts, a read's decoded value, or the write view)";
            case "ADMISSION_RULE_ERROR" -> "An admission rule read or clause could not be evaluated, so the rule "
                    + "failed closed";
            default -> "An admission rule refused the step";
        };
        String kept = " No business state is written: only this receipt, framework accounting, and any "
                + "non-refundable crypto work the kernel reserved before a verified-fact rule ran.";
        value.put("explanation", failed.depth() == 0 ? cause + " at the source command." + kept
                : cause + " at depth " + failed.depth() + ". A refused step rejects its source message, so the "
                        + "whole cascade is rolled back, including the source command and every earlier step "
                        + "(ADR-031.3 §5.8)." + kept);
        return value;
    }

    /**
     * The text of an ingress refusal: the code, then the rule and deny code from its structured details
     * ({@code CODE/rule/deny}), and the deciding write when one decided (bloxbean/yano#153).
     */
    static String describe(AdmissionResult admission) {
        StringBuilder text = new StringBuilder(String.valueOf(admission.reason()));
        var details = admission.details();
        if (details.get("rule") != null) text.append('/').append(details.get("rule"));
        if (details.get("deny") != null) text.append('/').append(details.get("deny"));
        if (details.get("write") != null) text.append(" at write ").append(details.get("write"));
        return text.toString();
    }

    private static Map<String, Object> failure(BindingReceiptV1.RuleFailure failure) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("rule", failure.ruleId());
        value.put("clause", failure.failedClause());
        value.put("denyCode", failure.denyCode());
        // ADR-031.4: the write that decided a quantifier; omitted when none did, so other outputs are unchanged.
        if (failure.writeIndex() != null) value.put("write", failure.writeIndex());
        return value;
    }

    private static Object jsonValue(Object value) {
        if (value instanceof byte[] bytes) return Map.of("bytesHex", HexFormat.of().formatHex(bytes));
        if (value instanceof List<?> list) return list.stream().map(BindingDryRun::jsonValue).toList();
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            map.forEach((key, child) -> result.put(key.toString(), jsonValue(child)));
            return result;
        }
        return value;
    }

    private static byte[] hex(String value, int minimum, int maximum) {
        if (value == null || value.length() < minimum * 2 || value.length() > maximum * 2) {
            throw new IllegalArgumentException("fixture hex byte length");
        }
        return HexFormat.of().parseHex(value);
    }

    /** Read-your-writes fixture adapter with defensive copying and fixed memory quotas. */
    private static final class Memory implements AppStateWriter {
        private final Map<String, byte[]> values = new TreeMap<>();
        private final Map<String, String> changed = new TreeMap<>();
        private final Fixture fixture;
        private int bytes;

        Memory(Fixture fixture) {
            this.fixture = fixture;
            for (Entry entry : fixture.state()) {
                byte[] key = hex(entry.keyHex(), 1, 4096);
                if (values.containsKey(HexFormat.of().formatHex(key))) {
                    throw new IllegalArgumentException("duplicate fixture state key");
                }
                put(key, hex(entry.valueHex(), 0, 1_048_576));
            }
            changed.clear();
        }

        @Override public Optional<byte[]> get(byte[] key) {
            byte[] value = values.get(HexFormat.of().formatHex(key));
            return value == null ? Optional.empty() : Optional.of(value.clone());
        }
        @Override public byte[] stateRoot() { return hex(fixture.stateRootHex(), 32, 32); }
        @Override public long committedHeight() { return fixture.height() - 1; }
        @Override public void put(byte[] key, byte[] value) {
            if (key.length == 0 || key.length > 4096 || value.length > 1_048_576) {
                throw new IllegalArgumentException("fixture state value/key limit");
            }
            String encoded = HexFormat.of().formatHex(key);
            byte[] previous = values.get(encoded);
            long size = (long) bytes + key.length + value.length
                    - (previous == null ? 0 : key.length + previous.length);
            if (size > MAX_STATE_BYTES || previous == null && values.size() >= MAX_ENTRIES) {
                throw new IllegalArgumentException("fixture state capacity exceeded");
            }
            bytes = (int) size;
            values.put(encoded, value.clone());
            changed.put(encoded, HexFormat.of().formatHex(value));
            if (changed.size() > MAX_ENTRIES) throw new IllegalArgumentException("fixture mutation capacity exceeded");
        }
        @Override public void delete(byte[] key) {
            String encoded = HexFormat.of().formatHex(key);
            byte[] previous = values.remove(encoded);
            if (previous != null) bytes -= key.length + previous.length;
            changed.put(encoded, null);
            if (changed.size() > MAX_ENTRIES) throw new IllegalArgumentException("fixture mutation capacity exceeded");
        }
        List<Entry> changes() {
            return changed.entrySet().stream().map(entry -> new Entry(entry.getKey(), entry.getValue())).toList();
        }
        /** Complete physical rehearsal state, never an authenticated node export or calculated root. */
        List<Entry> snapshot() {
            return values.entrySet().stream().map(entry -> new Entry(entry.getKey(),
                    HexFormat.of().formatHex(entry.getValue()))).toList();
        }
    }
}
