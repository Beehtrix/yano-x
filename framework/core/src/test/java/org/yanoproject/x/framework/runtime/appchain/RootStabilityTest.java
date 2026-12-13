package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-059 addition 15: machines that emit no outcomes keep byte-identical state roots. The golden roots were
 * computed on the commit before outcome commitments existed (08dc9b36e) with this exact corpus, and re-pinned at
 * ADR-071 M1, which writes a permanent entry for every block, and M2, where the ordered log writes nothing of its
 * own.
 */
class RootStabilityTest {
    static final String ORDERED_LOG_GOLDEN = "348df36791c431c2e48ac2ab8009fb80d44b28cb45f2a530e4b02376f373cabd";

    @Test
    void orderedLogRootsAreUnchanged() {
        StateMachineConformance.Result result = StateMachineConformance.builder(new AppStateMachineProvider() {
                    @Override public String id() { return OrderedLogStateMachine.ID; }
                    @Override public AppStateMachine create() { return new OrderedLogStateMachine(); }
                })
                .seed(7)
                .blocks(20)
                .messagesPerBlock(4)
                .runs(2)
                .run();
        assertThat(result.deterministic()).isTrue();
        String root = result.outcomesPerRun().getFirst().get(20L).root();
        System.out.println("ROOT_STABILITY ordered-log " + root);
        assertThat(root).isEqualTo(ORDERED_LOG_GOLDEN);
    }
}
