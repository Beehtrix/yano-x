package org.yanoproject.x.framework.api.appchain.transition;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;

import java.util.List;
import java.util.Objects;

/** Mechanical commit adapter for an already-approved transition plan. */
public final class TransitionPlans {
    private TransitionPlans() {
    }

    /**
     * Commits a plan's writes and effects. A plan that reports outcome records needs an emitter: this overload
     * refuses it, before any write, so its outcomes are never silently dropped.
     *
     * @throws IllegalArgumentException when the plan has outcomes
     */
    public static void commit(
            TransitionPlan plan,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
        Objects.requireNonNull(plan, "plan");
        if (!plan.outcomes().isEmpty()) {
            throw new IllegalArgumentException("a plan with outcome records must be committed with an outcome emitter");
        }
        commitWrites(plan, writer, effects);
    }

    /** Commits a plan's writes and effects, then emits its outcome records once the writes are final. */
    public static void commit(
            TransitionPlan plan,
            AppStateWriter writer,
            AppEffectEmitter effects,
            AppOutcomeEmitter outcomes
    ) {
        Objects.requireNonNull(outcomes, "outcomes");
        commitWrites(Objects.requireNonNull(plan, "plan"), writer, effects);
        emitOutcomes(plan, outcomes);
    }

    private static void commitWrites(TransitionPlan plan, AppStateWriter writer, AppEffectEmitter effects) {
        Objects.requireNonNull(writer, "writer");
        Objects.requireNonNull(effects, "effects");
        apply(plan.mutations(), writer);
        apply(plan.consumptions(), writer);
        apply(plan.receipts(), writer);
        plan.effects().forEach(effects::emit);
    }

    /**
     * Emits the plan's outcome records, in order. Call it only once the plan's writes are final in the block
     * (ADR-059 §7 framework addition 15): for a standalone machine right after {@link #commit}, for a composite
     * when the cascade commits.
     */
    public static void emitOutcomes(
            TransitionPlan plan,
            AppOutcomeEmitter outcomes
    ) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(outcomes, "outcomes");
        for (TransitionPlan.Outcome outcome : plan.outcomes()) {
            outcomes.emit(outcome.lookupKey(), outcome.body());
        }
    }

    /** {@link #commit(TransitionPlan, AppStateWriter, AppEffectEmitter)} for an approved decision. */
    public static boolean commitIfApproved(
            TransitionDecision decision,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
        if (decision instanceof TransitionDecision.Approved approved) {
            commit(approved.plan(), writer, effects);
            return true;
        }
        return false;
    }

    /** {@link #commit(TransitionPlan, AppStateWriter, AppEffectEmitter, AppOutcomeEmitter)} for an approved one. */
    public static boolean commitIfApproved(
            TransitionDecision decision,
            AppStateWriter writer,
            AppEffectEmitter effects,
            AppOutcomeEmitter outcomes
    ) {
        if (decision instanceof TransitionDecision.Approved approved) {
            commit(approved.plan(), writer, effects, outcomes);
            return true;
        }
        return false;
    }

    private static void apply(List<StateMutation> mutations, AppStateWriter writer) {
        for (StateMutation mutation : mutations) {
            if (mutation.kind() == StateMutation.Kind.PUT) {
                writer.put(mutation.key(), mutation.value());
            } else {
                writer.delete(mutation.key());
            }
        }
    }
}
