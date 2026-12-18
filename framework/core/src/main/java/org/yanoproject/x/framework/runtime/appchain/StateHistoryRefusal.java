package org.yanoproject.x.framework.runtime.appchain;

/**
 * A history answer refused (ADR-076 H3): the archive could not produce a state whose root equals the trusted root, or
 * its rows are not in their recorded order. It names the height that failed; it never carries a partial answer. A
 * refusal caused by a shared entry part that is missing or does not match its manifest (D5, r16a) also names the part:
 * that is a damaged file, restored in place, not a bad snapshot.
 */
public final class StateHistoryRefusal extends Exception {
    private final long height;
    private final String entryPart;

    public StateHistoryRefusal(long height, String reason) {
        this(height, reason, null);
    }

    StateHistoryRefusal(long height, String reason, String entryPart) {
        super("refused at height " + height + ": " + reason);
        this.height = height;
        this.entryPart = entryPart;
    }

    /** The height whose check failed. */
    public long height() {
        return height;
    }

    /** The entry part ({@code entries/<name>}) that is missing or damaged; {@code null} for any other refusal. */
    public String entryPart() {
        return entryPart;
    }
}
