package org.yanoproject.x.exitapp;

/**
 * The deployment's data-availability mode (ADR-059 D8g §7 and §9, r28), as the manifest states it: where exit proofs
 * come from once the operators are gone. The label and the one sentence of meaning are the trust label's
 * data-availability field, worded as the ledger words it ({@code DataAvailability.Mode}). The scripts, exit mode and
 * every exit path are the same in all modes.
 */
public enum DataAvailabilityMode {
    PUBLISHED("published", "PUBLISHED", "Anyone can rebuild the state at the frozen root from L1 and the published"
            + " data, so exits work with every operator gone for as long as a store keeps that data: only a store"
            + " run independently of the operators outlives them."),
    MEMBER_RETENTION("member-retention", "MEMBER_RETENTION", "Exits work while one member organization survives"
            + " and serves proofs, or with the user's own saved proofs for the frozen root."),
    NONE("none", "OPERATORS_ONLY", "Exits need an operator's proofs, or the user's own saved proofs for the"
            + " frozen root."),
    /** The manifest does not state the mode (one written before r28): the page says so instead of guessing. */
    UNSTATED("unstated", "UNSTATED", "The deployment manifest does not state the data-availability mode: exits work"
            + " with proofs from a node, from published data, or from the user's own saved proofs.");

    /** The genesis default {@code checkpoint-interval-blocks}. */
    public static final long DEFAULT_CHECKPOINT_INTERVAL_BLOCKS = 86_400;
    /** The smallest checkpoint interval genesis accepts. */
    public static final long MIN_CHECKPOINT_INTERVAL_BLOCKS = 1_000;

    private final String wire;
    private final String label;
    private final String meaning;

    DataAvailabilityMode(String wire, String label, String meaning) {
        this.wire = wire;
        this.label = label;
        this.meaning = meaning;
    }

    /** The genesis setting's value, such as {@code member-retention}. */
    public String wire() {
        return wire;
    }

    /** The trust label's data-availability field, such as {@code MEMBER_RETENTION}. */
    public String label() {
        return label;
    }

    /** What the mode guarantees without operators, in one sentence. */
    public String meaning() {
        return meaning;
    }

    /** The mode of a manifest's {@code dataAvailability.mode}; {@link #UNSTATED} when absent. */
    public static DataAvailabilityMode of(ExitManifest.DataAvailability field) {
        if (field == null || field.mode() == null) return UNSTATED;
        for (DataAvailabilityMode mode : values()) {
            if (mode != UNSTATED && mode.wire.equals(field.mode())) return mode;
        }
        throw new IllegalArgumentException("is published, member-retention or none");
    }
}
