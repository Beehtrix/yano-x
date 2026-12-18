package org.yanoproject.x.framework.runtime.appchain;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A local archive directory first, another source for the objects and files it lacks (ADR-076 D7, D9): a store the
 * node uploads to, or a directory of segments being imported. Markers are kept in the local directory only.
 */
final class LayeredStateHistorySource implements StateHistorySource {
    private final LocalStateHistorySource local;
    private final StateHistorySource fallback;

    LayeredStateHistorySource(LocalStateHistorySource local, StateHistorySource fallback) {
        this.local = Objects.requireNonNull(local, "local");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public List<String> names(Kind kind) throws IOException {
        Set<String> names = new LinkedHashSet<>(local.names(kind));
        names.addAll(fallback.names(kind));
        return new ArrayList<>(names);
    }

    @Override
    public byte[] manifest(Kind kind, String name) throws IOException {
        if (local.size(kind, name, StateHistorySegment.MANIFEST) >= 0) {
            return local.manifest(kind, name);
        }
        return fallback.manifest(kind, name);
    }

    @Override
    public long size(Kind kind, String name, String file) throws IOException {
        long size = local.size(kind, name, file);
        return size >= 0 ? size : fallback.size(kind, name, file);
    }

    @Override
    public Path file(Kind kind, String name, String file) throws IOException {
        return local.size(kind, name, file) >= 0 ? local.file(kind, name, file) : fallback.file(kind, name, file);
    }

    @Override
    public long entrySize(String name) throws IOException {
        long size = local.entrySize(name);
        return size >= 0 ? size : fallback.entrySize(name);
    }

    @Override
    public Path entryFile(String name) throws IOException {
        return local.entrySize(name) >= 0 ? local.entryFile(name) : fallback.entryFile(name);
    }

    @Override
    public boolean local(Kind kind, String name) {
        return local.local(kind, name);
    }

    @Override
    public boolean marked(String marker, Kind kind, String name) {
        return local.marked(marker, kind, name);
    }

    @Override
    public void mark(String marker, Kind kind, String name, byte[] content) throws IOException {
        local.mark(marker, kind, name, content);
    }

    @Override
    public void unmark(String marker, Kind kind, String name) throws IOException {
        local.unmark(marker, kind, name);
    }
}
