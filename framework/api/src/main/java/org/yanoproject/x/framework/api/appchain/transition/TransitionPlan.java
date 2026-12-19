package org.yanoproject.x.framework.api.appchain.transition;

import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Immutable, bounded result of one capability decision.
 *
 * <p>Mutations, one-use consumptions, and receipts are separate so callers can
 * audit application intent, but their keys must be globally unique within the
 * plan. This removes write-order ambiguity and lets commit remain mechanical.</p>
 *
 * <p>{@code outcomes} (ADR-059 §7 framework addition 15, ADR-066 D7) are outcome records the plan reports once it
 * commits, in order. They are not state writes: the committer emits them through the block's outcome emitter, and
 * only when the plan's writes are final (a composite, when the whole cascade commits).</p>
 */
public record TransitionPlan(
        List<StateMutation> mutations,
        List<EffectIntent> effects,
        List<StateMutation> consumptions,
        List<StateMutation> receipts,
        List<TransitionEvent> events,
        List<Outcome> outcomes
) {
    public static final int MAX_STATE_OPERATIONS = 32_768;
    public static final int MAX_EFFECTS = 1_048_576;
    public static final int MAX_KEY_BYTES = 4_096;
    public static final int MAX_VALUE_BYTES = 1_048_576;
    public static final int MAX_EVENTS_PER_PLAN = 256;
    public static final int MAX_EVENT_PAYLOAD_BYTES = TransitionEvent.MAX_PAYLOAD_BYTES;
    public static final int MAX_OUTCOMES_PER_PLAN = 256;

    public TransitionPlan {
        mutations = immutableMutations(mutations, "mutations");
        consumptions = immutableMutations(consumptions, "consumptions");
        receipts = immutableMutations(receipts, "receipts");
        effects = effects == null ? List.of() : List.copyOf(effects);
        events = events == null ? List.of() : List.copyOf(events);
        outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
        if (outcomes.size() > MAX_OUTCOMES_PER_PLAN) {
            throw new IllegalArgumentException("transition plan exceeds outcome limit");
        }
        if (events.size() > MAX_EVENTS_PER_PLAN) {
            throw new IllegalArgumentException("transition plan exceeds event limit");
        }
        int stateOperations = mutations.size() + consumptions.size() + receipts.size();
        if (stateOperations > MAX_STATE_OPERATIONS) {
            throw new IllegalArgumentException("transition plan exceeds state-operation limit");
        }
        if (effects.size() > MAX_EFFECTS || effects.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("transition plan has invalid effects");
        }
        HashSet<BytesKey> keys = new HashSet<>();
        for (StateMutation mutation : all(mutations, consumptions, receipts)) {
            if (mutation.key().length > MAX_KEY_BYTES
                    || mutation.value() != null && mutation.value().length > MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("transition plan exceeds key/value byte limits");
            }
            if (!keys.add(new BytesKey(mutation.key()))) {
                throw new IllegalArgumentException("transition plan contains a duplicate state key");
            }
        }
    }

    /** A plan without outcome records. */
    public TransitionPlan(List<StateMutation> mutations, List<EffectIntent> effects,
                          List<StateMutation> consumptions, List<StateMutation> receipts,
                          List<TransitionEvent> events) {
        this(mutations, effects, consumptions, receipts, events, List.of());
    }

    public TransitionPlan(List<StateMutation> mutations, List<EffectIntent> effects,
                          List<StateMutation> consumptions, List<StateMutation> receipts) {
        this(mutations, effects, consumptions, receipts, List.of(), List.of());
    }

    /** The same plan with {@code replacement} as its events. */
    public TransitionPlan withEvents(List<TransitionEvent> replacement) {
        return new TransitionPlan(mutations, effects, consumptions, receipts, replacement, outcomes);
    }

    /** The same plan with {@code replacement} as its mutations. */
    public TransitionPlan withMutations(List<StateMutation> replacement) {
        return new TransitionPlan(replacement, effects, consumptions, receipts, events, outcomes);
    }

    /**
     * One outcome record a plan reports, emitted with the committing component's source.
     *
     * @param lookupKey the record's lookup key, 1..64 bytes
     * @param body      the record body, at most 16 KiB
     */
    public record Outcome(byte[] lookupKey, byte[] body) {
        public Outcome {
            lookupKey = OutcomeRecordV1
                    .requireLookupKey(lookupKey).clone();
            Objects.requireNonNull(body, "body");
            if (body.length > OutcomeKeys.MAX_BODY_BYTES) {
                throw new IllegalArgumentException("outcome body exceeds 16 KiB");
            }
            body = body.clone();
        }

        @Override public byte[] lookupKey() { return lookupKey.clone(); }
        @Override public byte[] body() { return body.clone(); }

        @Override public boolean equals(Object other) {
            return other instanceof Outcome that && Arrays.equals(lookupKey, that.lookupKey)
                    && Arrays.equals(body, that.body);
        }

        @Override public int hashCode() {
            return 31 * Arrays.hashCode(lookupKey) + Arrays.hashCode(body);
        }
    }

    public static TransitionPlan of(List<StateMutation> mutations, List<EffectIntent> effects,
                                    List<StateMutation> consumptions, List<StateMutation> receipts,
                                    List<TransitionEvent> events) {
        return new TransitionPlan(mutations, effects, consumptions, receipts, events);
    }

    public static TransitionPlan mutations(List<StateMutation> mutations) {
        return new TransitionPlan(mutations, List.of(), List.of(), List.of());
    }

    public static TransitionPlan empty() {
        return mutations(List.of());
    }

    private static List<StateMutation> immutableMutations(
            List<StateMutation> values,
            String field
    ) {
        if (values == null) return List.of();
        if (values.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(field + " must not contain null");
        }
        return List.copyOf(values);
    }

    @SafeVarargs
    private static List<StateMutation> all(List<StateMutation>... groups) {
        List<StateMutation> all = new ArrayList<>();
        for (List<StateMutation> group : groups) all.addAll(group);
        return all;
    }

    private record BytesKey(byte[] value) {
        private BytesKey { value = value.clone(); }
        @Override public boolean equals(Object other) {
            return other instanceof BytesKey that && java.util.Arrays.equals(value, that.value);
        }
        @Override public int hashCode() { return java.util.Arrays.hashCode(value); }
    }
}
