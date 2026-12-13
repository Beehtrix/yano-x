package org.yanoproject.x.framework.api.appchain;

import java.util.Objects;

/**
 * What advisory admission may know about the next block (ADR-059 §7 framework addition 16): the candidate height,
 * the committed state it builds on, and the committed tip block's timestamp.
 *
 * <p>The runtime supplies it on local submission, on proposal selection, and through a composite's ingress, where
 * {@code committedState} is the component's namespaced view. The timestamp lets a machine refuse a message that has
 * already expired at the tip, before it reaches a block. Admission stays advisory: {@code apply} decides, against
 * the block's own timestamp.</p>
 *
 * @param candidateHeight the height of the block the message would join, at least 1
 * @param committedState  the committed state at {@code candidateHeight - 1}; valid only during the call
 * @param tipTimestampMs  the committed tip block's timestamp, or 0 before the first block
 */
public record AdmissionContext(long candidateHeight, AppStateReader committedState, long tipTimestampMs) {

    public AdmissionContext {
        if (candidateHeight < 1) {
            throw new IllegalArgumentException("candidate height must be at least 1");
        }
        Objects.requireNonNull(committedState, "committedState");
        if (tipTimestampMs < 0) {
            throw new IllegalArgumentException("tip timestamp must not be negative");
        }
    }

    /** The same context over another committed view, such as a component's namespace. */
    public AdmissionContext withCommittedState(AppStateReader state) {
        return new AdmissionContext(candidateHeight, state, tipTimestampMs);
    }
}
