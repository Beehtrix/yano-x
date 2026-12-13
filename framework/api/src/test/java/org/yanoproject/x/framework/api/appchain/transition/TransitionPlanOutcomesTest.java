package org.yanoproject.x.framework.api.appchain.transition;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransitionPlanOutcomesTest {

    @Test
    void existingConstructorsCarryNoOutcomesAndCopiesKeepThem() {
        TransitionPlan legacy = new TransitionPlan(List.of(StateMutation.put(new byte[]{1}, new byte[]{1})),
                List.of(), List.of(), List.of());
        assertThat(legacy.outcomes()).isEmpty();

        TransitionPlan.Outcome outcome = new TransitionPlan.Outcome(new byte[]{7}, new byte[]{8});
        TransitionPlan plan = new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(outcome));
        TransitionPlan copied = plan
                .withEvents(List.of(new TransitionEvent("e", TransitionScalars.encode(Map.of("x", 1L)))))
                .withMutations(List.of(StateMutation.put(new byte[]{2}, new byte[]{2})));
        assertThat(copied.outcomes()).containsExactly(outcome);
        assertThat(copied.events()).hasSize(1);
        assertThat(copied.mutations()).hasSize(1);
    }

    @Test
    void outcomesAreBoundedAndEmittedInOrder() {
        List<TransitionPlan.Outcome> tooMany = new ArrayList<>(Collections.nCopies(
                TransitionPlan.MAX_OUTCOMES_PER_PLAN + 1, new TransitionPlan.Outcome(new byte[]{1}, new byte[0])));
        assertThatThrownBy(() -> new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(), tooMany))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TransitionPlan.Outcome(new byte[65], new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);

        TransitionPlan plan = new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(
                new TransitionPlan.Outcome(new byte[]{1}, new byte[]{1}),
                new TransitionPlan.Outcome(new byte[]{2}, new byte[]{2})));
        OutcomeBuffer buffer = new OutcomeBuffer(3);
        TransitionPlans.emitOutcomes(plan, buffer.emitter("payments"));
        assertThat(buffer.records()).extracting(record -> record.lookupKey()[0]).containsExactly((byte) 1, (byte) 2);
    }

    @Test
    void aCommitterWithoutAnEmitterRefusesAPlanWithOutcomes() {
        TransitionPlan plan = new TransitionPlan(List.of(StateMutation.put(new byte[]{9}, new byte[]{9})), List.of(),
                List.of(), List.of(), List.of(), List.of(new TransitionPlan.Outcome(new byte[]{1}, new byte[]{1})));
        Map<String, byte[]> writes = new HashMap<>();
        AppStateWriter writer =
                new AppStateWriter() {
                    @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
                    @Override public byte[] stateRoot() { return new byte[32]; }
                    @Override public void put(byte[] key, byte[] value) { writes.put("k", value); }
                    @Override public void delete(byte[] key) { }
                };
        var effects = AppEffectEmitter.rejecting("none");
        assertThatThrownBy(() -> TransitionPlans.commit(plan, writer, effects))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outcome emitter");
        assertThatThrownBy(() -> TransitionPlans.commitIfApproved(TransitionDecision.approve(plan), writer, effects))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(writes).as("refused before any write").isEmpty();
        OutcomeBuffer buffer = new OutcomeBuffer(1);
        TransitionPlans.commit(plan, writer, effects, buffer.emitter("kv"));
        assertThat(writes).hasSize(1);
        assertThat(buffer.records()).hasSize(1);
    }
}
