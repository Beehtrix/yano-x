package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndexedStateMachine;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedMessageIndexedStateMachine;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-067 M3 (Fable's M2 review, item 1): a machine's opt-in to the parallel executor and its commit-only prefixes pass
 * through every wrapper the runtime puts around a resolved machine (the resolver's startup marker and the two
 * finalized-message indexes), so the engine engages the executor for it. Without the forwarding every wrapped machine
 * reports {@code SERIAL}.
 */
class ParallelExecutionForwardingTest {
    private static final byte[] QUEUE = "q/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] META = "meta".getBytes(StandardCharsets.UTF_8);

    private static AppStateMachine machine(ParallelExecutionSupport support) {
        return new AppStateMachine() {
            @Override public String id() { return "opting-in"; }
            @Override public ParallelExecutionSupport parallelExecution() { return support; }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter effects) { }
        };
    }

    /** The wrappers in the order {@code AppLedgerRuntime} applies them to a resolved plugin machine. */
    private static AppStateMachine asTheRuntimeWrapsIt(AppStateMachine resolved) {
        AppStateMachine marked = AppLedgerRuntime.startupMarkedStateMachine(resolved, resolved.id());
        AppStateMachine indexed = new FinalizedMessageIndexedStateMachine(marked,
                FinalizedMessageIndexedStateMachine.configuration(
                        Map.of(FinalizedMessageIndexedStateMachine.ENABLED_SETTING, "true"), 100).orElseThrow());
        return new FinalizedBlockMessageRootIndexedStateMachine(indexed,
                FinalizedBlockMessageRootIndexedStateMachine.configuration(Map.of(), 100));
    }

    @Test
    void theSupportValueAndItsCommitOnlyPrefixesReachTheEngine() {
        ParallelExecutionSupport support = ParallelExecutionSupport.optimistic(List.of(QUEUE, META));
        AppStateMachine wrapped = asTheRuntimeWrapsIt(machine(support));
        ParallelExecutionSupport seen = wrapped.parallelExecution();
        assertThat(seen.parallel()).isTrue();
        assertThat(seen.commitOnlyKeyPrefixes()).containsExactly(QUEUE, META);
        assertThat(seen.commitOnly("q/7".getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(seen.commitOnly("used/7".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(ParallelBlockExecution.configured(ParallelExecutionMode.ON, 64).engages(wrapped)).isTrue();
    }

    @Test
    void aSerialMachineStaysSerialThroughTheWrappers() {
        AppStateMachine wrapped = asTheRuntimeWrapsIt(machine(ParallelExecutionSupport.SERIAL));
        assertThat(wrapped.parallelExecution().parallel()).isFalse();
        assertThat(ParallelBlockExecution.configured(ParallelExecutionMode.ON, 64).engages(wrapped)).isFalse();
    }
}
