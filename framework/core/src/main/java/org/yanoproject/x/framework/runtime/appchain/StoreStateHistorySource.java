package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * An archive read from an object store (ADR-076 D7, D8): the objects under {@code v1/<namespace>/history/}, as the
 * uploader writes them, and the shared entry parts under {@code …/history/entries/}. Each {@link #names} call lists
 * that kind's keys in full (every page), and {@link #listEntries} the entry parts; sizes come from the
 * listing, manifests and files from the store's authenticated read. A file is fetched into {@code fetchDirectory} when
 * first asked for and kept there, least recently used first out, while the fetched files stay within
 * {@code cacheBytes} (the file just fetched always stays). Everything read is untrusted, as from a local directory:
 * manifests are checked against their names, presence against manifest sizes, and answers against trusted roots.
 *
 * <p>Markers ({@code verified}, {@code bad}) are not written to the store: this source keeps them in memory, so a
 * reading from a store alone leaves no lasting markers. {@link #layered} combines a local directory, which keeps them,
 * with a store.</p>
 */
public final class StoreStateHistorySource implements StateHistorySource, AutoCloseable {
    /** The largest manifest read: a segment of many heights lists one digest per height. */
    public static final long MAX_MANIFEST_BYTES = 64L * 1024 * 1024;

    private final StatePublicationStore store;
    private final String prefix;
    private final Path fetchDirectory;
    private final long cacheBytes;
    /** By kind: object name to its files' listed sizes. */
    private final Map<Kind, Map<String, Map<String, Long>>> listings = new HashMap<>();
    /** Entry part name to its listed size; {@code null} until listed. */
    private Map<String, Long> entries;
    private final Set<String> markers = new HashSet<>();
    private final LinkedHashMap<Path, Long> fetched = new LinkedHashMap<>(16, 0.75f, true);
    private long fetchedBytes;

    /**
     * @param namespaceHex   the chain's publication namespace, as its keys carry it
     * @param fetchDirectory where fetched files are kept; {@code null} for a source that never fetches files
     * @param cacheBytes     the most bytes of fetched files kept at once
     */
    public StoreStateHistorySource(StatePublicationStore store, String namespaceHex, Path fetchDirectory,
                                   long cacheBytes) {
        this.store = Objects.requireNonNull(store, "store");
        if (!namespaceHex.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("a publication namespace is 64 lowercase hex digits");
        }
        if (!store.canList()) {
            throw new IllegalArgumentException("this store cannot list its objects and read them back");
        }
        this.prefix = StateHistoryStores.keyPrefix(namespaceHex);
        this.fetchDirectory = fetchDirectory;
        this.cacheBytes = cacheBytes;
    }

    /** A local archive directory first, this store for what it lacks; markers are kept in the directory. */
    public static StateHistorySource layered(Path localDirectory, StoreStateHistorySource store) {
        return new LayeredStateHistorySource(new LocalStateHistorySource(localDirectory), store);
    }

    /** The key of one file of an object. */
    String key(Kind kind, String name, String file) {
        return prefix + kind.directory() + "/" + name + "/" + file;
    }

    @Override
    public synchronized List<String> names(Kind kind) throws IOException {
        String kindPrefix = prefix + kind.directory() + "/";
        Map<String, Map<String, Long>> objects = new HashMap<>();
        for (StatePublicationStore.Listed listed : store.list(kindPrefix)) {
            String rest = listed.key().substring(kindPrefix.length());
            int slash = rest.indexOf('/');
            if (slash <= 0 || rest.indexOf('/', slash + 1) >= 0) {
                continue;
            }
            objects.computeIfAbsent(rest.substring(0, slash), name -> new HashMap<>())
                    .put(rest.substring(slash + 1), listed.size());
        }
        listings.put(kind, objects);
        if (kind == Kind.SNAPSHOT) {
            // A new reading of the snapshots lists the entry parts they reference afresh, when first asked for.
            entries = null;
        }
        return new ArrayList<>(objects.keySet());
    }

    @Override
    public byte[] manifest(Kind kind, String name) throws IOException {
        try (InputStream in = store.get(key(kind, name, StateHistorySegment.MANIFEST), MAX_MANIFEST_BYTES)
                .orElseThrow(() -> new NoSuchFileException(key(kind, name, StateHistorySegment.MANIFEST)))) {
            return in.readAllBytes();
        }
    }

    /** The key of an entry part: {@code …/history/entries/<name>}. */
    String entryKey(String name) {
        return prefix + ENTRIES + "/" + checkedName(name);
    }

    /** Lists the entry parts in full (every page): name to size. */
    public synchronized Map<String, Long> listEntries() throws IOException {
        String entriesPrefix = prefix + ENTRIES + "/";
        Map<String, Long> listed = new HashMap<>();
        for (StatePublicationStore.Listed object : store.list(entriesPrefix)) {
            String name = object.key().substring(entriesPrefix.length());
            if (StateHistorySnapshot.isEntryPartName(name)) {
                listed.put(name, object.size());
            }
        }
        entries = listed;
        return Map.copyOf(listed);
    }

    @Override
    public synchronized long entrySize(String name) throws IOException {
        if (entries == null) {
            listEntries();
        }
        Long size = entries.get(name);
        return size == null ? -1 : size;
    }

    @Override
    public synchronized Path entryFile(String name) throws IOException {
        if (fetchDirectory == null) {
            throw new UnsupportedOperationException("this store source fetches no files");
        }
        long size = entrySize(name);
        if (size < 0) {
            throw new NoSuchFileException(entryKey(name));
        }
        return fetch(entryKey(name), fetchDirectory.resolve(ENTRIES).resolve(checkedName(name)), size);
    }

    @Override
    public synchronized long size(Kind kind, String name, String file) throws IOException {
        if (!listings.containsKey(kind)) {
            names(kind);
        }
        Map<String, Long> files = listings.get(kind).get(name);
        Long size = files == null ? null : files.get(file);
        return size == null ? -1 : size;
    }

    @Override
    public synchronized Path file(Kind kind, String name, String file) throws IOException {
        if (fetchDirectory == null) {
            throw new UnsupportedOperationException("this store source fetches no files");
        }
        long size = size(kind, name, file);
        if (size < 0) {
            throw new NoSuchFileException(key(kind, name, file));
        }
        return fetch(key(kind, name, file),
                fetchDirectory.resolve(kind.directory()).resolve(checkedName(name)).resolve(checkedName(file)), size);
    }

    /** Fetches {@code key} of the listed {@code size} into {@code target}, or reuses the copy fetched before. */
    private Path fetch(String key, Path target, long size) throws IOException {
        String file = target.getFileName().toString();
        if (fetched.containsKey(target) && Files.isRegularFile(target) && Files.size(target) == size) {
            fetched.get(target);
            return target;
        }
        forget(target);
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(".tmp-" + file + "-" + System.nanoTime());
        try (InputStream in = store.get(key, size).orElseThrow(() -> new NoSuchFileException(key));
             OutputStream out = Files.newOutputStream(temporary)) {
            long copied = in.transferTo(out);
            if (copied != size) {
                throw new IOException(key + " has " + copied + " bytes, not the listed " + size);
            }
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        }
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        fetched.put(target, size);
        fetchedBytes += size;
        evict(target);
        return target;
    }

    /** Drops the least recently used fetched files, never {@code keep}, while the cache is over its bound. */
    private void evict(Path keep) throws IOException {
        Iterator<Map.Entry<Path, Long>> entries = fetched.entrySet().iterator();
        while (fetchedBytes > cacheBytes && entries.hasNext()) {
            Map.Entry<Path, Long> entry = entries.next();
            if (entry.getKey().equals(keep)) {
                continue;
            }
            Files.deleteIfExists(entry.getKey());
            fetchedBytes -= entry.getValue();
            entries.remove();
        }
    }

    private void forget(Path target) throws IOException {
        Long size = fetched.remove(target);
        if (size != null) {
            fetchedBytes -= size;
        }
        Files.deleteIfExists(target);
    }

    private static String checkedName(String name) {
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            throw new IllegalArgumentException("not an archive object name: " + name);
        }
        return name;
    }

    @Override
    public synchronized boolean marked(String marker, Kind kind, String name) {
        return markers.contains(marker + "/" + kind.directory() + "/" + name);
    }

    @Override
    public synchronized void mark(String marker, Kind kind, String name, byte[] content) {
        markers.add(marker + "/" + kind.directory() + "/" + name);
    }

    @Override
    public synchronized void unmark(String marker, Kind kind, String name) {
        markers.remove(marker + "/" + kind.directory() + "/" + name);
    }

    /** Closes the store (a source made for one command owns it; the node's uploader never closes its sources). */
    @Override
    public void close() {
        store.close();
    }
}
