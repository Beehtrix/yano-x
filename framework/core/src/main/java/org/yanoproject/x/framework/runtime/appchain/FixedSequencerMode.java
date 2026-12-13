package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.util.Locale;
import java.util.Map;

/**
 * ADR-005 S1 with the ADR-073 sticky view: the configured proposer F is the preferred leader. The engine owns the
 * leader rule ({@link FixedLeaderRule}): a backup that wins a view change keeps leading until it fails or F wins a
 * hand-back opportunity. F is part of the chain's consensus profile (ADR-073 D9). This mode only validates the setting
 * and reports F.
 */
final class FixedSequencerMode implements SequencerMode {

    static final String ID = "fixed";

    private String proposerHex;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void init(SequencerContext context) {
        String configured = context.settings().getOrDefault("sequencer.proposer", "").trim();
        if (configured.isEmpty()) {
            throw new IllegalArgumentException(
                    "sequencer.mode=fixed requires sequencer.proposer (member public key hex)");
        }
        this.proposerHex = configured.toLowerCase(Locale.ROOT);
    }

    @Override
    public Map<String, Object> status() {
        return Map.of("mode", ID, "configuredProposer", proposerHex);
    }
}
