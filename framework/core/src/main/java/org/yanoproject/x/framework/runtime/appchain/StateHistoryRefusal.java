package org.yanoproject.x.framework.runtime.appchain;

/**
 * A history answer refused (ADR-076 H3): the archive could not produce a state whose root equals the trusted root, or
 * its rows are not in their recorded order. It names the height that failed; it never carries a partial answer.
 */
public final class StateHistoryRefusal extends Exception {
    private final long height;

    public StateHistoryRefusal(long height, String reason) {
        super("refused at height " + height + ": " + reason);
        this.height = height;
    }

    /** The height whose check failed. */
    public long height() {
        return height;
    }
}
