package org.yanoproject.x.framework.runtime.appchain;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Where an archive's sealed segments and snapshots are read from (ADR-076 D4, D8): a local archive directory today;
 * an object store with a local cache can implement the same reads (D7). Everything read through it is untrusted:
 * manifests and files are checked against their names and sizes, and every answer is checked against a trusted root.
 * Markers ({@code verified}, {@code bad}) are always kept locally.
 */
public interface StateHistorySource {
    /** The two kinds of archive object. */
    enum Kind {
        SEGMENT(StateHistorySegment.SEGMENTS),
        SNAPSHOT(StateHistorySnapshot.SNAPSHOTS);

        private final String directory;

        Kind(String directory) {
            this.directory = directory;
        }

        /** The directory (or key prefix) objects of this kind live under. */
        public String directory() {
            return directory;
        }
    }

    /** The directory (or key prefix) of the shared per-block entry parts (ADR-076 D4, D5, r16): files, not objects. */
    String ENTRIES = "entries";

    /** A marker {@code appchain history verify} writes for an object that matched its trusted roots. */
    String VERIFIED = "verified";
    /** A marker {@code appchain history verify} writes for a snapshot that did not; it is never used again. */
    String BAD = "bad";

    /** The names of the objects of {@code kind}, temporary ones excluded, in no particular order. */
    List<String> names(Kind kind) throws IOException;

    /** The manifest bytes of an object. */
    byte[] manifest(Kind kind, String name) throws IOException;

    /** The size of one file of an object; {@code -1} when it is absent. */
    long size(Kind kind, String name, String file) throws IOException;

    /** A local path of one file of an object, fetched into a local cache first by a remote source. */
    Path file(Kind kind, String name, String file) throws IOException;

    /** The size of the entry part {@code entries/<name>}; {@code -1} when it is absent. */
    long entrySize(String name) throws IOException;

    /** A local path of the entry part {@code entries/<name>}, fetched into a local cache first by a remote source. */
    Path entryFile(String name) throws IOException;

    /** Whether the local marker {@code marker} exists for an object. */
    boolean marked(String marker, Kind kind, String name);

    /** Writes the local marker {@code marker} for an object (durably, replacing an older one). */
    void mark(String marker, Kind kind, String name, byte[] content) throws IOException;

    /** Removes a marker of an object, if there is one. */
    void unmark(String marker, Kind kind, String name) throws IOException;

    /**
     * Whether the object is in a local archive directory, as opposed to only in a store. A store lists an object whose
     * upload is still in progress; a local directory names only complete ones (written aside, then renamed in).
     */
    default boolean local(Kind kind, String name) {
        return false;
    }

    /** The archive directory {@code directory}, as the node writes it. */
    static StateHistorySource local(Path directory) {
        return new LocalStateHistorySource(directory);
    }

    /** The archive directory {@code directory} first, {@code fallback} for what it lacks; markers in the directory. */
    static StateHistorySource layered(Path directory, StateHistorySource fallback) {
        return new LayeredStateHistorySource(new LocalStateHistorySource(directory), fallback);
    }
}
