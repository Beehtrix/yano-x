package org.yanoproject.x.framework.api.appchain;

import java.util.Objects;

/**
 * What this node knows about a message id it has not finalized under that id (ADR app-layer/008.1.1, I1.2b).
 *
 * @param messageId        the id asked about (lowercase hex)
 * @param state            the state of that id on this node
 * @param currentMessageId the id now carrying the message: the same id unless it was re-sequenced
 */
public record PendingMessageStatus(String messageId, State state, String currentMessageId) {

    /** The state of an unfinalized id on the node that reports it. */
    public enum State {
        /** Held in this node's pending pool, not finalized yet. */
        PENDING,
        /**
         * This node accepted the message, a later message of the same sender was finalized first, and the node
         * signed the same topic, body and expiry again under a new seq: see {@code currentMessageId}.
         */
        RESEQUENCED,
        /**
         * This node accepted the message, a later message of the same sender was finalized first, and the node
         * did not sequence it again. It can never be finalized; resubmit it.
         */
        DROPPED_STALE
    }

    public PendingMessageStatus {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(currentMessageId, "currentMessageId");
    }
}
