package org.yanoproject.x.framework.runtime.appchain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A local archive directory (ADR-076 D4): {@code segments/}, {@code snapshots/}, {@code entries/} and
 * {@code markers/}.
 */
final class LocalStateHistorySource implements StateHistorySource {
    static final String MARKERS = "markers";

    private final Path directory;

    LocalStateHistorySource(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    Path directory() {
        return directory;
    }

    @Override
    public List<String> names(Kind kind) throws IOException {
        Path parent = directory.resolve(kind.directory());
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(parent)) {
            return names;
        }
        try (var entries = Files.list(parent)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(".") && Files.isDirectory(entry)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    @Override
    public byte[] manifest(Kind kind, String name) throws IOException {
        return Files.readAllBytes(object(kind, name).resolve(StateHistorySegment.MANIFEST));
    }

    @Override
    public long size(Kind kind, String name, String file) throws IOException {
        try {
            return Files.size(object(kind, name).resolve(file));
        } catch (NoSuchFileException missing) {
            return -1;
        }
    }

    @Override
    public Path file(Kind kind, String name, String file) {
        return object(kind, name).resolve(file);
    }

    @Override
    public long entrySize(String name) throws IOException {
        try {
            return Files.size(entryPath(name));
        } catch (NoSuchFileException missing) {
            return -1;
        }
    }

    @Override
    public Path entryFile(String name) {
        return entryPath(name);
    }

    /** {@code entries/<name>}: an entry part's local path. */
    Path entryPath(String name) {
        if (!StateHistorySnapshot.isEntryPartName(name)) {
            throw new IllegalArgumentException("not an entry part name: " + name);
        }
        return directory.resolve(ENTRIES).resolve(name);
    }

    /** Whether the local marker {@code marker} exists for the entry part {@code name} (an upload marker, D7). */
    boolean entryMarked(String marker, String name) {
        return Files.isRegularFile(entryMarkerPath(marker, name));
    }

    /** Writes the local marker {@code marker} for the entry part {@code name}, durably. */
    void markEntry(String marker, String name, byte[] content) throws IOException {
        writeMarker(entryMarkerPath(marker, name), name, content);
    }

    /** Removes the marker {@code marker} of the entry part {@code name}, if present. */
    void unmarkEntry(String marker, String name) throws IOException {
        Path target = entryMarkerPath(marker, name);
        if (Files.deleteIfExists(target)) {
            StateHistorySegment.fsync(target.getParent());
        }
    }

    private Path entryMarkerPath(String marker, String name) {
        entryPath(name);
        return directory.resolve(MARKERS).resolve(marker).resolve(ENTRIES).resolve(name);
    }

    @Override
    public boolean marked(String marker, Kind kind, String name) {
        return Files.isRegularFile(markerPath(marker, kind, name));
    }

    @Override
    public void mark(String marker, Kind kind, String name, byte[] content) throws IOException {
        writeMarker(markerPath(marker, kind, name), name, content);
    }

    private static void writeMarker(Path target, String name, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(".tmp-" + name + "-" + System.nanoTime());
        Files.write(temporary, content);
        StateHistorySegment.fsync(temporary);
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        StateHistorySegment.fsync(target.getParent());
    }

    /** Removes a marker, if present (a deleted snapshot's markers go with it). */
    @Override
    public void unmark(String marker, Kind kind, String name) throws IOException {
        Path target = markerPath(marker, kind, name);
        if (Files.deleteIfExists(target)) {
            StateHistorySegment.fsync(target.getParent());
        }
    }

    @Override
    public boolean local(Kind kind, String name) {
        return Files.isDirectory(object(kind, name));
    }

    Path object(Kind kind, String name) {
        if (name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            throw new IllegalArgumentException("not an archive object name: " + name);
        }
        return directory.resolve(kind.directory()).resolve(name);
    }

    private Path markerPath(String marker, Kind kind, String name) {
        object(kind, name);
        return directory.resolve(MARKERS).resolve(marker).resolve(kind.directory()).resolve(name);
    }
}
