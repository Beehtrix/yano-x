package org.yanoproject.x.framework.api.appchain.outcomes;

import java.util.Objects;

/**
 * A node's answer to an outcome-proof request. An integrity failure (an entry in the requested root's state whose
 * side-store rows are missing) is never a status: the node raises it as an error.
 *
 * @param status what the node found
 * @param proof  the proof, present only for {@link Status#AVAILABLE}
 */
public record OutcomeProofLookup(Status status, OutcomeProof proof) {

    /** The statuses of the proof route (ADR-059 D14, R13, R28). */
    public enum Status {
        /** A proof follows. */
        AVAILABLE,
        /**
         * No index row for that source and key: every miss of a lookup by id alone. Not an authenticated absence:
         * outcome roots cannot prove that a record never existed.
         */
        NOT_INDEXED,
        /** The record exists, but the requested state root precedes its block, so it cannot hold its entry. */
        NOT_IN_ROOT,
        /** No committed block at the requested root height. */
        NO_ROOT,
        /** The requested root's state proofs were pruned on this node, before or during the read. */
        STATE_PRUNED,
        /**
         * The record's block is older than this node's retained history (ADR-071 D9, the {@code prune-history}
         * tier), or a lookup by id alone missed on a node that has dropped history, which cannot tell an older record
         * from none.
         * An {@code archive} or a {@code prune-proofs} node can answer.
         */
        PRUNED
    }

    public OutcomeProofLookup {
        Objects.requireNonNull(status, "status");
        if ((status == Status.AVAILABLE) != (proof != null)) {
            throw new IllegalArgumentException("only an available lookup carries a proof");
        }
    }

    public static OutcomeProofLookup available(OutcomeProof proof) {
        return new OutcomeProofLookup(Status.AVAILABLE, Objects.requireNonNull(proof, "proof"));
    }

    public static OutcomeProofLookup of(Status status) {
        return new OutcomeProofLookup(status, null);
    }
}
