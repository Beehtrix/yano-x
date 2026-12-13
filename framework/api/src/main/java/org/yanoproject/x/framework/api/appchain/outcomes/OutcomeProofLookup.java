package org.yanoproject.x.framework.api.appchain.outcomes;

import java.util.Objects;

/**
 * A node's answer to an outcome-proof request. An integrity failure (a leaf in the requested root's state whose
 * side-store rows are missing although retention has not pruned them) is never a status: the node raises it as an
 * error.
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
        /**
         * Only for a request that names the record's height and ordinal (from a saved receipt): retention has
         * already pruned that block's side-store rows on this node.
         */
        PRUNED,
        /** The record exists, but the requested state root precedes its block, so it cannot hold its leaf. */
        NOT_IN_ROOT,
        /** No committed block at the requested root height. */
        NO_ROOT,
        /** The requested root's state proofs were pruned on this node, before or during the read. */
        STATE_PRUNED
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
