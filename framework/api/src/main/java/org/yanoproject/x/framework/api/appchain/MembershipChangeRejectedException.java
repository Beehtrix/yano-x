package org.yanoproject.x.framework.api.appchain;

import java.util.Objects;

/**
 * A membership change (admin add, remove or threshold) refused before it is
 * applied (static mode) or its command is submitted (governed mode). {@link #code()} is a stable machine-readable
 * reason; the message explains it for operators.
 */
public final class MembershipChangeRejectedException extends IllegalArgumentException {

    /**
     * The resulting threshold-of-members pair could not certify blocks under the
     * chain's {@code consensus.max-byzantine-members} fault bound.
     */
    public static final String QUORUM_INVALID = "MEMBERSHIP_QUORUM_INVALID";

    /**
     * The resulting membership leaves a fresh proposal, after the NewView reserve, too little room for one maximal
     * message (ADR-068 D11 floor).
     */
    public static final String REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET = "REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET";

    /**
     * The chain has not finalized a block past its cutover target yet (ADR-068 D7): the membership after the target
     * is the one every member's cutover checked, so a direct admin change waits until then.
     */
    public static final String CUTOVER_TARGET_NOT_PASSED = "MEMBERSHIP_CUTOVER_TARGET_NOT_PASSED";

    /** A static add names an existing member with a different threshold; the threshold has its own call. */
    public static final String ALREADY_MEMBER = "MEMBERSHIP_ALREADY_MEMBER";

    private final String code;

    public MembershipChangeRejectedException(String code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    /** Stable machine-readable reason, such as {@link #QUORUM_INVALID}. */
    public String code() {
        return code;
    }
}
