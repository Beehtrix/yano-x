package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-059 addition 15: machines that emit no outcomes keep byte-identical state roots. The golden roots were
 * computed on the commit before outcome commitments existed (08dc9b36e) with this exact corpus, and re-pinned at
 * ADR-071 M1, which writes a permanent entry for every block.
 */
class RootStabilityTest {
    static final String ORDERED_LOG_GOLDEN = "5fcf5205980f42173a47e005d1295c195baf1295d0f2ee878196216603afe32b";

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
