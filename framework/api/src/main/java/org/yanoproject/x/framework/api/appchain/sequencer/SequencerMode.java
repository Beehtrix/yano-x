package org.yanoproject.x.framework.api.appchain.sequencer;

import java.util.Map;

/**
 * Pluggable sequencer (consensus-mode) SPI — ADR app-layer/008.2 §2.7.
 * A mode decides the LIVE path only: who may propose now, and whose proposals
 * are acceptable. It can never weaken finality — threshold certificates,
 * one-vote-per-height vote locks, and catch-up verification (membership at
 * height + cert) are framework-enforced outside this interface.
 *
 * <p>Built-ins: {@code fixed} (ADR-005 S1, with the ADR-073 sticky view) and
 * {@code rotating} (S2). The engine owns both built-in leader rules and never
 * asks a built-in mode who leads; {@link #shouldProposeNow} and
 * {@link #checkProposal} are asked only of custom modes, at view 0, and every
 * higher view uses the engine's rule. Custom modes ship via
 * {@link SequencerModeProvider} (ServiceLoader — plugin jar or library mode)
 * and are selected with {@code yano.app-chain.sequencer.mode}. All members of
 * a chain must run the same mode id: it is part of the consensus profile
 * (ADR-073 D9).
 */
public interface SequencerMode {

    /** Stable mode id, matched against {@code sequencer.mode}. */
    String id();

    /** Called once before use; fail fast here on bad/missing settings. */
    void init(SequencerContext context);

    /**
     * Custom modes only: whether THIS node may propose the block at {@code height} right now, at view 0. The engine
     * never calls it for a built-in mode; a custom mode must override it.
     */
    default boolean shouldProposeNow(long height) {
        throw new UnsupportedOperationException("sequencer mode '" + id()
                + "' does not decide view-0 proposers (built-in modes use the engine's leader rule)");
    }

    /**
     * Custom modes only: the live-path verdict on a received view-0 proposal for {@code height}. The engine never
     * calls it for a built-in mode; a custom mode must override it.
     */
    default ProposalEligibility checkProposal(byte[] proposerKey, long height) {
        throw new UnsupportedOperationException("sequencer mode '" + id()
                + "' does not judge view-0 proposals (built-in modes use the engine's leader rule)");
    }

    /**
     * Mode-specific status for observability. A custom mode that decides view 0 itself should report the proposer it
     * schedules for the open height as {@code currentProposer}: the node's role and the epoch-observation gate (which
     * offers L1 epoch observations only from the scheduled proposer) read it, and fall back to the engine's leader
     * rule without it.
     */
    default Map<String, Object> status() {
        return Map.of();
    }

    enum ProposalEligibility {
        /** Proposer is eligible — continue verification. */
        ACCEPT,
        /** Proposer is not eligible — reject fail-closed. */
        REJECT,
        /** Cannot decide yet (e.g. local clock behind) — retry shortly. */
        DEFER
    }
}
