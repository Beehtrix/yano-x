package org.yanoproject.x.composite;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;

import java.util.Optional;

/** Capability-limited views for only the participant generations declared by a workflow. */
public interface CompositeWorkflowContext {
    enum ClaimResult {
        CLAIMED,
        EXACT_REPLAY,
        CONFLICT
    }

    AppStateWriter state(ComponentGeneration participant);

    AppEffectEmitter effects(ComponentGeneration owner);

    /** Read-only effective policy at this block's candidate height; never a node-local registry cache. */
    TopicWire.EffectiveOutcome topicPolicy(String topic);

    /** Content-addressed schema IR from the same committed registry used by {@link #topicPolicy(String)}. */
    Optional<byte[]> topicSchema(String irHash);

    /** Authenticated state scoped to the workflow id, retained across profile epochs. */
    default AppStateWriter workflowState() {
        throw new UnsupportedOperationException("workflow state is unavailable");
    }

    /** Remaining reserved quota, including effects emitted by prior cascades in this block. */
    default int remainingEffectCapacity() {
        throw new UnsupportedOperationException("workflow quota view is unavailable");
    }

    /**
     * Claim one stable workflow operation id inside the current atomic block.
     * The existing claim is never overwritten. Callers must treat both replay
     * outcomes as deterministic business no-ops rather than throwing from
     * block application and repeatedly poisoning proposer selection.
     */
    ClaimResult claim(String operationId, byte[] commandHash);

    /**
     * ADR-066 D8, framework item 7: another generation (by {@code fromHeight}) of this same workflow, kept executable
     * while after-commit queue entries pinned to it remain. Its participants are reachable through this context's
     * {@link #state} and {@link #effects}, and its effects count against this context's quota. Empty when the
     * generation is not in the executable catalog.
     */
    default Optional<CompositeWorkflow> generation(long fromHeight) {
        return Optional.empty();
    }
}
