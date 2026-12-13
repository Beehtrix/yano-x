package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-073 D7: the rotating mode's leader is the engine's rule (context and parent hash); the mode keeps no window
 * schedule, no settings and no leader answers, and its status names no proposer.
 */
class RotatingSequencerModeTest {

    private static final SequencerContext CONTEXT = new SequencerContext() {
        @Override public String chainId() { return "rot-chain"; }
        @Override public String selfKeyHex() { return "11".repeat(32); }
        @Override public List<String> membersAt(long height) { return List.of("11".repeat(32), "22".repeat(32)); }
        @Override public long currentL1Slot() { throw new AssertionError("the rotating mode reads no L1 clock"); }
        @Override public Map<String, String> settings() { return Map.of(); }
    };

    @Test
    void theModeOnlyReportsItself() {
        RotatingSequencerMode mode = new RotatingSequencerMode();
        mode.init(CONTEXT);
        assertThat(mode.id()).isEqualTo("rotating");
        assertThat(mode.status()).isEqualTo(Map.of("mode", "rotating"));
    }

    @Test
    void theEngineNeverAsksItWhoLeads() {
        RotatingSequencerMode mode = new RotatingSequencerMode();
        mode.init(CONTEXT);
        assertThatThrownBy(() -> mode.shouldProposeNow(1)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> mode.checkProposal(new byte[32], 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
