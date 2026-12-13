package org.yanoproject.x.composite;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.util.Map;

/**
 * Declared deterministic coordinator for one versioned cross-component command route.
 * Expected business-precondition failures, duplicate commands, and conflicts
 * must be handled as deterministic per-message no-ops. Throwing for such an
 * admitted message can poison the proposer pool and repeatedly abort block
 * construction. Exceptions are reserved for state corruption, impossible
 * invariants, or framework contract violations. The routed execution context
 * retains the original globally authenticated block identity and indexes.
 */
public interface CompositeWorkflow {
    WorkflowDescriptor descriptor();

    /** Cached diagnostics only; implementations must never consult this map for a consensus decision. */
    default Map<String, Object> operationalStatus() { return Map.of(); }

    default AppStateMachine.AdmissionResult validate(AppMessage routedMessage) {
        return AppStateMachine.AdmissionResult.accept();
    }

    /** Candidate-height admission without exposing undeclared component state. */
    default AppStateMachine.AdmissionResult validateForBlock(
            AppMessage routedMessage,
            long candidateHeight
    ) {
        return validate(routedMessage);
    }

    /**
     * Admission with the committed tip's timestamp and committed state (ADR-059 §7 framework addition 16). The
     * context's reader is the whole composite's committed view; a workflow hands each component kernel only that
     * component's namespace. Advisory, like every admission. The default ignores the context.
     */
    default AppStateMachine.AdmissionResult validateForBlock(
            AppMessage routedMessage,
            AdmissionContext context
    ) {
        return validateForBlock(routedMessage, context.candidateHeight());
    }

    void apply(AppBlockExecutionContext execution, CompositeWorkflowContext context);
}
