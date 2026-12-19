package org.yanoproject.x.framework.cardano;

import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.util.Map;

/**
 * ADR-005 S2 / ADR-008.2: rotating proposership. The engine owns the leader rule: the view-0 leader of each height is
 * drawn from the consensus context and the parent block hash, and higher views advance through the sorted members
 * (consensus guide §6.2). It reads no L1 clock. This mode has no settings and answers no leader question; the
 * engine's {@code leader} status field names the leader (ADR-073 D7).
 */
final class RotatingSequencerMode implements SequencerMode {

    static final String ID = "rotating";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void init(SequencerContext context) {
    }

    @Override
    public Map<String, Object> status() {
        return Map.of("mode", ID);
    }
}
