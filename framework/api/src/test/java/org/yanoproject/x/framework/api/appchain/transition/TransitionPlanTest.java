package org.yanoproject.x.framework.api.appchain.transition;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransitionPlanTest {

    @Test
    void rejectedDecisionCannotMutateCandidate() {
        MapWriter writer = new MapWriter();
        boolean committed = TransitionPlans.commitIfApproved(
                TransitionDecision.reject("DENIED", "test"), writer,
                AppEffectEmitter.rejecting("effects forbidden"));

        assertThat(committed).isFalse();
        assertThat(writer.values).isEmpty();
    }

    @Test
    void plansAreDefensiveBoundedAndRejectAmbiguousKeys() {
        byte[] key = {1};
        byte[] value = {2};
        TransitionPlan plan = TransitionPlan.mutations(List.of(StateMutation.put(key, value)));
        key[0] = 9;
        value[0] = 9;

        MapWriter writer = new MapWriter();
        TransitionPlans.commit(plan, writer, AppEffectEmitter.rejecting("effects forbidden"));
        assertThat(writer.get(new byte[]{1})).hasValueSatisfying(actual ->
                assertThat(actual).containsExactly(2));

        assertThatThrownBy(() -> new TransitionPlan(
                List.of(StateMutation.put(new byte[]{1}, new byte[]{1})), List.of(),
                List.of(), List.of(StateMutation.delete(new byte[]{1}))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate state key");
    }

    private static final class MapWriter implements AppStateWriter {
        private final Map<Key, byte[]> values = new LinkedHashMap<>();

        @Override public void put(byte[] key, byte[] value) {
            values.put(new Key(key), value.clone());
        }
        @Override public void delete(byte[] key) { values.remove(new Key(key)); }
        @Override public Optional<byte[]> get(byte[] key) {
            byte[] value = values.get(new Key(key));
            return value != null ? Optional.of(value.clone()) : Optional.empty();
        }
        @Override public byte[] stateRoot() { return new byte[32]; }
    }

    private record Key(byte[] bytes) {
        private Key { bytes = bytes.clone(); }
        @Override public boolean equals(Object other) {
            return other instanceof Key that && Arrays.equals(bytes, that.bytes);
        }
        @Override public int hashCode() { return Arrays.hashCode(bytes); }
    }
}
