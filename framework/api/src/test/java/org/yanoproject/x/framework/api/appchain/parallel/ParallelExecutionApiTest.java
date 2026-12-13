package org.yanoproject.x.framework.api.appchain.parallel;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParallelExecutionApiTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void commitOnlyKeysAreDeclaredByPrefix() {
        ParallelExecutionSupport support = ParallelExecutionSupport.optimistic(List.of(bytes("q/"), bytes("meta")));
        assertThat(support.parallel()).isTrue();
        assertThat(support.commitOnly(bytes("q/1"))).isTrue();
        assertThat(support.commitOnly(bytes("meta"))).isTrue();
        assertThat(support.commitOnly(bytes("q"))).isFalse();
        assertThat(support.commitOnly(bytes("x/q/1"))).isFalse();
        assertThat(ParallelExecutionSupport.optimistic().commitOnly(bytes("q/1"))).isFalse();
        assertThat(ParallelExecutionSupport.SERIAL.parallel()).isFalse();
        assertThatThrownBy(() -> ParallelExecutionSupport.optimistic(List.of(new byte[0])))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] prefix = bytes("p/");
        ParallelExecutionSupport copied = ParallelExecutionSupport.optimistic(List.of(prefix));
        prefix[0] = 'z';
        assertThat(copied.commitOnly(bytes("p/1"))).isTrue();
    }

    @Test
    void theDefaultMergeAppliesWritesInKeyOrderAndKeepsTheLastWritePerKey() {
        List<String> applied = new ArrayList<>();
        AppStateWriter writer = new AppStateWriter() {
            @Override public void put(byte[] key, byte[] value) {
                applied.add("put " + new String(key, StandardCharsets.UTF_8) + "="
                        + new String(value, StandardCharsets.UTF_8));
            }
            @Override public void delete(byte[] key) {
                applied.add("delete " + new String(key, StandardCharsets.UTF_8));
            }
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public byte[] stateRoot() { return new byte[32]; }
        };
        CommitHook.<String>mergeWrites().committed(0, List.of(
                StateMutation.put(bytes("b"), bytes("1")),
                StateMutation.put(bytes("a"), bytes("1")),
                StateMutation.delete(bytes("b")),
                StateMutation.put(new byte[]{(byte) 0xff}, bytes("hi"))), "result", writer);
        assertThat(applied).containsExactly("put a=1", "put b=1", "delete b", "put �=hi");
    }

    @Test
    void aTaskOutputIsImmutable() {
        List<StateMutation> writes = new ArrayList<>(List.of(StateMutation.put(bytes("a"), bytes("1"))));
        TaskOutput<String> output = new TaskOutput<>(writes, "r");
        writes.clear();
        assertThat(output.writes()).hasSize(1);
        assertThatThrownBy(() -> output.writes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(TaskOutput.of("x").writes()).isEmpty();
    }
}
