package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-066 D8 (Codex N2): the runtime resolver's wrapper keeps a machine's custody flag and effect need. */
class StartupMarkedSafeguardsTest {
    @Test
    void theResolverWrapperDelegatesCustodyAndEffectNeeds() {
        AppStateMachine custody = AppLedgerRuntime.startupMarkedStateMachine(new AppStateMachine() {
            @Override public String id() { return "vault"; }
            @Override public boolean retainsCustody() { return true; }
            @Override public int requiredEffectsPerBlock() { return 2; }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter effects) { }
        }, "vault");
        assertThat(custody.retainsCustody()).isTrue();
        assertThat(custody.requiredEffectsPerBlock()).isEqualTo(2);
        AppStateMachine plain = AppLedgerRuntime.startupMarkedStateMachine(new AppStateMachine() {
            @Override public String id() { return "log"; }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter effects) { }
        }, "log");
        assertThat(plain.retainsCustody()).isFalse();
        assertThat(plain.requiredEffectsPerBlock()).isZero();
    }
}
