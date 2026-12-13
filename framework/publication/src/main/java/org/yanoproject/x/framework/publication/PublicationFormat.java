package org.yanoproject.x.framework.publication;

/**
 * Constants of the published-state formats, version 1 ({@code state-publication-v1.cddl}, ADR-059 D8g §7).
 *
 * <p>Every object is uncompressed canonical CBOR (RFC 8949 §4.2.1) and starts with a tag and a version, so a reader
 * refuses anything it does not know. Two exporters of the same state produce identical bytes.</p>
 */
public final class PublicationFormat {

    /** The format version every v1 object carries. */
    public static final int VERSION = 1;

    public static final String CHANGE_SET_TAG = "yano-x/state-change-set";
    public static final String CHECKPOINT_TAG = "yano-x/state-checkpoint";
    public static final String CHECKPOINT_PART_TAG = "yano-x/state-checkpoint-part";

    /** Format limit on one object (a change set or a checkpoint part). */
    public static final long MAX_OBJECT_BYTES = 4L * 1024 * 1024 * 1024;

    /**
     * Checkpoint part cut: a part closes right after the entry that brings the whole encoded part, its headers
     * included, to at least this many bytes; the last part holds the rest. Deterministic, so every exporter cuts at
     * the same entries.
     */
    public static final long PART_TARGET_BYTES = 1024L * 1024 * 1024;

    /** Largest full-entry key, in bytes: a disclosed key must fit it, or the export is refused. */
    public static final int MAX_KEY_BYTES = 1024;

    /** Largest full-entry value, in bytes: a disclosed value must fit it, or the export is refused. */
    public static final int MAX_VALUE_BYTES = 16 * 1024 * 1024;

    /** Largest checkpoint manifest our decode bounds accept, in bytes. */
    public static final int MAX_MANIFEST_BYTES = 16 * 1024 * 1024;

    /** Largest number of disclosure rules in one header. */
    public static final int MAX_DISCLOSURE_RULES = 1024;

    /** Largest CID, in bytes. */
    public static final int MAX_CID_BYTES = 64;

    /** Paths, roots and hashes are 32 bytes. */
    public static final int HASH_BYTES = 32;

    /** Transaction metadata label of the publication pointer. */
    public static final long POINTER_LABEL = 7015;

    private PublicationFormat() {
    }
}
