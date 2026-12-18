package org.yanoproject.x.framework.runtime.appchain;

import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.publication.ObjectDigest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The uploader of the state history archive (ADR-076 D6, D7): one thread per runtime that copies every sealed segment
 * and every snapshot to each configured store, under {@code v1/<namespace>/history/<segments|snapshots>/<name>/}.
 *
 * <p>One object at a time, one store at a time: its files first, its manifest last. A snapshot's shared entry parts
 * (r16) come before its own files: each is uploaded once per store ({@code …/history/entries/<name>}), verified and
 * marked on its own ({@code markers/uploaded/<alias>/entries/<name>}), and skipped only when its marker exists
 * <b>and</b> the store's listing has it at its manifest size (r16a). Each file's local SHA-256 must be
 * the one its manifest records (a damaged local file is never uploaded), and each upload is verified before the next
 * file: the store confirms the SHA-256 it holds (an S3 put carries the checksum, which S3 checks), or the object is
 * read back through the store's authenticated read and its size and SHA-256 compared. A put is create-only, so an
 * object already there with the same bytes counts as uploaded and one with other bytes is an error. Only when every
 * file and the manifest are verified is {@code markers/uploaded/<alias>/<segments|snapshots>/<name>} written; a stop
 * or crash before that leaves the object to upload again, which re-puts the same keys and creates no duplicate.</p>
 *
 * <p>Each store is listed in full at start ({@code ListObjectsV2}, every page) and again, at most every
 * {@link #RELIST_INTERVAL_MS}, while some segment it holds is not on the local disk, so a part deleted from the store
 * is noticed. A segment counts as held by a store when the listing has every file at its manifest size, and a
 * snapshot when it also has every entry part its manifest references (an upload marker alone is not presence, D6). A
 * snapshot manifest written before M8 in a store is refused by name: M8 starts from a fresh store prefix. The sealer adds the heights of segments held by a store to coverage, and the
 * folder's retention deletes a local sole copy only when every store holds it ({@link StoreCopies}).</p>
 *
 * <p>An optional rate limit ({@code storage.history.upload-max-mbps}) paces uploads on average, file by file. A store
 * that fails is reported in the status ({@code DEGRADED} with {@code uploadFailure}) and retried with backoff; nothing
 * here runs on, waits for, or holds a lock of the consensus, execution, commit or API paths, and it never reads the
 * ledger (H1, H6).</p>
 */
final class StateHistoryUploader implements AutoCloseable, StateHistoryBodyArchive.Stores {
    static final long POLL_INTERVAL_MS = 10_000;
    static final long MAX_BACKOFF_MS = 300_000;
    static final long RELIST_INTERVAL_MS = 600_000;
    /** The marker directory of uploads: {@code markers/uploaded/<alias>/…}. */
    static final String UPLOADED = "uploaded";
    private static final HexFormat HEX = HexFormat.of();
    private static final int BUFFER = 1 << 16;

    /** The steps of one object's upload, for fault injection (tests). */
    enum Step {
        /** One file is put and verified; {@code key} names it. */
        FILE_VERIFIED,
        /** The manifest is put and verified; the marker is not yet written. */
        MANIFEST_VERIFIED
    }

    @FunctionalInterface
    interface Faults {
        Faults NONE = (step, alias, key) -> { };

        void at(Step step, String alias, String key) throws Exception;
    }

    /** A local file or manifest that does not match: that object is skipped, the others are still uploaded. */
    static final class LocalMismatchException extends IOException {
        LocalMismatchException(String message) {
            super(message);
        }
    }

    /** A store that answered with an object other than the local one, or none: the store works, its copy differs. */
    static final class StoreMismatchException extends IOException {
        StoreMismatchException(String message) {
            super(message);
        }
    }

    /** Waits between files to keep the average rate; tests observe it. */
    @FunctionalInterface
    interface Pacer {
        Pacer SLEEP = Thread::sleep;

        void pause(long millis) throws InterruptedException;
    }

    /** One store's state: what its last listing held, plus what was uploaded since. */
    private static final class StoreState {
        final StateHistoryStores.Target target;
        final StoreStateHistorySource source;
        final StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
        /** Segments present in the store by name; {@code null} until the first listing succeeds. */
        volatile Map<String, StateHistoryArchiveView.Segment> segments;
        volatile Set<String> snapshots;
        /** Entry parts in the store by name, with their sizes: the last listing plus uploads since. */
        volatile Map<String, Long> entries;
        volatile long listedAtMs;
        /** The last failure of a listing or an upload to this store; {@code null} while it works. */
        volatile String failure;
        volatile long uploads;
        volatile long uploadedBytes;

        StoreState(StateHistoryStores.Target target, String namespaceHex) {
            this.target = target;
            this.source = new StoreStateHistorySource(target.store(), namespaceHex, null, 0);
        }

        boolean listed() {
            return segments != null;
        }
    }

    private final StateHistoryStores stores;
    private final StateHistorySegment.ChainIdentity chain;
    private final StateHistorySettings settings;
    private final LocalStateHistorySource local;
    private final LongSupplier clockMs;
    private final Faults faults;
    private final Logger log;
    private final List<StoreState> states;
    private final StateHistoryArchiveView.Manifests localManifests = new StateHistoryArchiveView.Manifests();
    private final Object wakeup = new Object();
    /**
     * Local objects that do not match their manifests, by {@code <kind>/<name>}, as the last pass found them: built
     * during a pass and published at its end, so status reads one consistent map.
     */
    private volatile Map<String, String> localMismatches = Map.of();
    private volatile Pacer pacer = Pacer.SLEEP;
    private volatile Thread thread;
    private volatile boolean stopping;

    // Written by the uploader thread only; read by status.
    private volatile String uploadFailure;
    private volatile long backoffMs;
    private volatile long backlogObjects;
    private volatile long backlogBytes;
    private volatile long uploads;
    private volatile long uploadedBytes;
    private volatile long lastUploadMillis;
    private volatile long passes;

    StateHistoryUploader(StateHistoryStores stores, StateHistorySegment.ChainIdentity chain,
                         StateHistorySettings settings, Path directory, LongSupplier clockMs, Faults faults,
                         Logger log) {
        this.stores = Objects.requireNonNull(stores, "stores");
        this.chain = Objects.requireNonNull(chain, "chain");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.local = new LocalStateHistorySource(Objects.requireNonNull(directory, "directory"));
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.log = Objects.requireNonNull(log, "log");
        List<StoreState> created = new ArrayList<>();
        for (StateHistoryStores.Target target : stores.targets()) {
            created.add(new StoreState(target, stores.namespaceHex()));
        }
        this.states = List.copyOf(created);
    }

    /** Starts the uploader thread: daemon, below normal priority. */
    synchronized void start(String name) {
        if (thread != null) {
            throw new IllegalStateException("the state history uploader is already running");
        }
        Thread worker = new Thread(this::loop, "app-chain-history-uploader-" + name);
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        thread = worker;
        worker.start();
    }

    /**
     * One pass: each store is listed when due, then every local segment and snapshot not yet marked uploaded to a
     * store that works is uploaded to it, oldest first. The thread calls it every {@link #POLL_INTERVAL_MS}; tests
     * call it directly. Throws the first store failure of the pass, after every store had its turn.
     */
    void runOnce() throws Exception {
        passes++;
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(local, chain, localManifests);
        Map<String, String> mismatches = new LinkedHashMap<>();
        IOException first = null;
        for (StoreState state : states) {
            if (stopping) {
                return;
            }
            try {
                if (listingDue(state)) {
                    list(state, view);
                }
                uploadAll(state, view, mismatches);
                if (state.failure != null) {
                    log.info("State history: store '{}' works again", state.target.alias());
                }
                state.failure = null;
            } catch (IOException | RuntimeException failure) {
                if (stopping) {
                    return;
                }
                state.failure = StateHistoryArchiveView.describe(failure);
                if (first == null) {
                    first = new IOException("store '" + state.target.alias() + "': " + state.failure, failure);
                }
            }
        }
        // What this pass found replaces the last pass's: an object repaired, removed or replaced locally is no longer
        // reported.
        localMismatches = java.util.Collections.unmodifiableMap(mismatches);
        backlog(view);
        if (first != null) {
            throw first;
        }
    }

    /** Lists every store again on the next pass (tests; an operator's repair). */
    void relistNow() {
        for (StoreState state : states) {
            state.listedAtMs = Long.MIN_VALUE / 2;
        }
    }

    /**
     * A store is listed on the first pass, after a failure, and every {@link #RELIST_INTERVAL_MS}, so an object
     * removed from it or put back there shows in coverage within one interval.
     */
    private boolean listingDue(StoreState state) {
        return !state.listed() || state.failure != null
                || clockMs.getAsLong() - state.listedAtMs >= RELIST_INTERVAL_MS;
    }

    /**
     * Lists the store. A snapshot counts as held when its manifest and state parts are listed at their sizes and, for
     * a snapshot this node has, every entry part its local manifest references is listed at its size (D6, D7): the
     * one manifest read at a time (H6).
     */
    private void list(StoreState state, StateHistoryArchiveView localView) throws IOException {
        StateHistoryArchiveView remote = StateHistoryArchiveView.scan(state.source, chain, state.manifests);
        if (!remote.preM8Snapshots().isEmpty()) {
            throw new IOException("the store holds snapshot " + remote.preM8Snapshots().getFirst() + " written "
                    + "before per-block entry parts (ADR-076 M8); M8 starts from a fresh store prefix: give the "
                    + "archive another bucket or prefix");
        }
        Map<String, Long> entries = new ConcurrentHashMap<>(state.source.listEntries());
        Map<String, StateHistoryArchiveView.Segment> segments = new ConcurrentHashMap<>();
        remote.segments().forEach(segment -> segments.put(segment.name(), segment));
        Set<String> snapshots = ConcurrentHashMap.newKeySet();
        Set<String> localSnapshots = new java.util.HashSet<>();
        localView.snapshots().forEach(snapshot -> localSnapshots.add(snapshot.name()));
        for (StateHistoryArchiveView.Snapshot snapshot : remote.snapshots()) {
            if (!localSnapshots.contains(snapshot.name()) || entryPartsListed(snapshot, entries)) {
                snapshots.add(snapshot.name());
            }
        }
        for (String problem : remote.problems()) {
            log.debug("State history: store '{}': {}", state.target.alias(), problem);
        }
        state.segments = segments;
        state.snapshots = snapshots;
        state.entries = entries;
        state.listedAtMs = clockMs.getAsLong();
    }

    /** Whether every entry part the local manifest of {@code snapshot} references is in {@code entries} at its size. */
    private boolean entryPartsListed(StateHistoryArchiveView.Snapshot snapshot, Map<String, Long> entries)
            throws IOException {
        try {
            for (StateHistorySnapshot.EntryPart part : StateHistoryArchiveView.entryParts(local, snapshot.name(),
                    snapshot.height())) {
                if (!Long.valueOf(part.bytes()).equals(entries.get(part.name()))) {
                    return false;
                }
            }
            return true;
        } catch (StateHistoryRefusal unreadable) {
            return false;
        }
    }

    // ---- uploading (D7) -----------------------------------------------------------------------------------------

    /** One file of an object to upload: its name, size and SHA-256 as the manifest records them. */
    private record LocalFile(String name, long bytes, String sha256) {
    }

    private void uploadAll(StoreState state, StateHistoryArchiveView view, Map<String, String> mismatches)
            throws IOException {
        for (StateHistoryArchiveView.Segment segment : view.segments()) {
            if (stopping) {
                return;
            }
            if (uploadOrSkip(state, StateHistorySource.Kind.SEGMENT, segment.name(), files(segment), mismatches)) {
                state.segments.put(segment.name(), segment);
            }
        }
        for (StateHistoryArchiveView.Snapshot snapshot : view.snapshots()) {
            if (stopping) {
                return;
            }
            if (uploadOrSkip(state, StateHistorySource.Kind.SNAPSHOT, snapshot.name(), files(snapshot),
                    mismatches)) {
                state.snapshots.add(snapshot.name());
            }
        }
    }

    /**
     * Uploads every entry part a snapshot references that the store lacks (r16, r16a), each verified and marked on its
     * own, before the snapshot's own files and manifest. A part is skipped only when its marker exists and the store's
     * listing (or an upload since) has it at its manifest size. Returns the bytes put.
     */
    private long uploadEntryParts(StoreState state, String snapshot, long height)
            throws IOException, InterruptedException {
        List<StateHistorySnapshot.EntryPart> parts;
        try {
            parts = StateHistoryArchiveView.entryParts(local, snapshot, height);
        } catch (StateHistoryRefusal unreadable) {
            throw new LocalMismatchException("the local manifest of snapshots/" + snapshot + " cannot be read: "
                    + unreadable.getMessage());
        }
        String marker = marker(state.target.alias());
        long bytes = 0;
        for (StateHistorySnapshot.EntryPart part : parts) {
            if (stopping) {
                throw new InterruptedException("stopping");
            }
            if (local.entryMarked(marker, part.name())
                    && Long.valueOf(part.bytes()).equals(state.entries.get(part.name()))) {
                continue;
            }
            local.unmarkEntry(marker, part.name());
            String key = state.source.entryKey(part.name());
            Path path = local.entryPath(part.name());
            if (!Files.isRegularFile(path)) {
                throw new LocalMismatchException("the entry part " + part.path() + ", which snapshots/" + snapshot
                        + " references, is missing locally; snapshots/" + snapshot + " is not uploaded");
            }
            put(state, key, part.path(), path, part.bytes(), part.sha256());
            local.markEntry(marker, part.name(), ("{\"key\":\"" + key + "\",\"bytes\":" + part.bytes()
                    + ",\"uploadedAtMs\":" + clockMs.getAsLong() + "}").getBytes(StandardCharsets.UTF_8));
            state.entries.put(part.name(), part.bytes());
            bytes += part.bytes();
            try {
                faults.at(Step.FILE_VERIFIED, state.target.alias(), key);
            } catch (IOException | RuntimeException | InterruptedException failure) {
                throw failure;
            } catch (Exception injected) {
                throw new IOException(injected.getMessage(), injected);
            }
        }
        return bytes;
    }

    /**
     * {@link #upload}, except that a local file that does not match its manifest is recorded and skipped, so one bad
     * local object does not hold back the others. A store failure still ends the pass.
     */
    private boolean uploadOrSkip(StoreState state, StateHistorySource.Kind kind, String name, List<LocalFile> files,
                                 Map<String, String> mismatches) throws IOException {
        String object = kind.directory() + "/" + name;
        try {
            return upload(state, kind, name, files);
        } catch (LocalMismatchException mismatch) {
            // Logged once: when the last pass did not find it (another store this pass may find it again).
            if (mismatches.put(object, mismatch.getMessage()) == null && !localMismatches.containsKey(object)) {
                log.warn("State history: {}", mismatch.getMessage());
            }
            return false;
        }
    }

    private static List<LocalFile> files(StateHistoryArchiveView.Segment segment) {
        return segment.files().stream().map(file -> new LocalFile(file.name(), file.bytes(), file.sha256())).toList();
    }

    private static List<LocalFile> files(StateHistoryArchiveView.Snapshot snapshot) {
        return snapshot.manifest().parts().stream()
                .map(part -> new LocalFile(part.name(), part.bytes(), part.sha256())).toList();
    }

    /**
     * Uploads one object to one store unless it is marked uploaded there: files first, manifest last, each verified;
     * then the marker. True when it was uploaded now; false when it was already marked or vanished locally (a folded
     * snapshot deleted by retention).
     */
    private boolean upload(StoreState state, StateHistorySource.Kind kind, String name, List<LocalFile> files)
            throws IOException {
        String marker = marker(state.target.alias());
        boolean listed = kind == StateHistorySource.Kind.SEGMENT ? state.segments.containsKey(name)
                : state.snapshots.contains(name);
        if (listed && local.marked(marker, kind, name)) {
            return false;
        }
        // Not marked, or marked but gone from the store (removed there): put again. A put of an object the store
        // holds with the same bytes counts as uploaded once verified.
        local.unmark(marker, kind, name);
        long started = System.nanoTime();
        long bytes = 0;
        Path object = local.object(kind, name);
        try {
            if (kind == StateHistorySource.Kind.SNAPSHOT) {
                long height = StateHistorySnapshot.parseName(name).orElseThrow()[0];
                bytes += uploadEntryParts(state, name, height);
            }
            for (LocalFile file : files) {
                if (stopping) {
                    return false;
                }
                put(state, state.source.key(kind, name, file.name()), kind.directory() + "/" + name + "/"
                        + file.name(), object.resolve(file.name()), file.bytes(), file.sha256());
                bytes += file.bytes();
                faults.at(Step.FILE_VERIFIED, state.target.alias(), state.source.key(kind, name, file.name()));
            }
            Path manifest = object.resolve(StateHistorySegment.MANIFEST);
            long manifestBytes = Files.size(manifest);
            String manifestSha = StateHistorySegment.sha256Hex(manifest);
            if (!name.endsWith("-" + manifestSha.substring(0, 16))) {
                throw new LocalMismatchException("the local manifest of " + kind.directory() + "/" + name
                        + " does not match its name; it is not uploaded");
            }
            if (stopping) {
                return false;
            }
            put(state, state.source.key(kind, name, StateHistorySegment.MANIFEST), kind.directory() + "/" + name
                    + "/" + StateHistorySegment.MANIFEST, manifest, manifestBytes, manifestSha);
            bytes += manifestBytes;
            faults.at(Step.MANIFEST_VERIFIED, state.target.alias(),
                    state.source.key(kind, name, StateHistorySegment.MANIFEST));
        } catch (NoSuchFileException vanished) {
            if (!Files.isDirectory(object)) {
                return false;
            }
            throw vanished;
        } catch (IOException | RuntimeException failure) {
            throw failure;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception injected) {
            throw new IOException(injected.getMessage(), injected);
        }
        local.mark(marker, kind, name, ("{\"key\":\"" + state.source.key(kind, name, "") + "\",\"bytes\":" + bytes
                + ",\"uploadedAtMs\":" + clockMs.getAsLong() + "}").getBytes(StandardCharsets.UTF_8));
        long millis = (System.nanoTime() - started) / 1_000_000;
        state.uploads++;
        state.uploadedBytes += bytes;
        uploads++;
        uploadedBytes += bytes;
        lastUploadMillis = millis;
        log.info("State history: uploaded {}/{} to store '{}' ({} bytes, verified) in {} ms", kind.directory(), name,
                state.target.alias(), bytes, millis);
        return true;
    }

    /**
     * Puts one local file and verifies it. Its local SHA-256 must be {@code sha256} (the manifest's); the store must
     * confirm that SHA-256, or the object is read back and its size and SHA-256 compared.
     */
    private void put(StoreState state, String key, String local, Path path, long size, String sha256)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        ObjectDigest digest;
        MessageDigest sha = sha256();
        try (InputStream in = new DigestInputStream(Files.newInputStream(path), sha)) {
            digest = ObjectDigest.of(in, Long.MAX_VALUE);
        }
        if (digest.size() != size || !HEX.formatHex(sha.digest()).equals(sha256)) {
            throw new LocalMismatchException("the local file " + local + " does not match its manifest; it is not "
                    + "uploaded");
        }
        StatePublicationStore.PutResult result = state.target.store().put(key, path, digest.contentHash(), size,
                digest.cid());
        if (result.sha256().isPresent()) {
            if (!HEX.formatHex(result.sha256().get()).equals(sha256)) {
                throw new IOException("the store holds " + key + " with another SHA-256; it is not marked uploaded");
            }
        } else {
            readBack(state, key, size, sha256);
        }
        pace(size + (result.sha256().isPresent() ? 0 : size), started);
    }

    private void readBack(StoreState state, String key, long size, String sha256) throws IOException {
        MessageDigest sha = sha256();
        long read = 0;
        try (InputStream in = state.target.store().get(key, size)
                .orElseThrow(() -> new StoreMismatchException("the store does not hold " + key))) {
            byte[] buffer = new byte[BUFFER];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                sha.update(buffer, 0, n);
                read += n;
            }
        }
        if (read != size || !HEX.formatHex(sha.digest()).equals(sha256)) {
            throw new StoreMismatchException("the store returns " + key + " with " + read + " bytes and another "
                    + "SHA-256 than the local file");
        }
    }

    /** Keeps the average rate within {@code upload-max-mbps}: waits until {@code bytes} took their share of time. */
    private void pace(long bytes, long startedNanos) throws InterruptedException {
        long rate = settings.upload().maxBytesPerSecond();
        if (rate <= 0) {
            return;
        }
        long dueMs = bytes * 1000 / rate;
        long tookMs = (System.nanoTime() - startedNanos) / 1_000_000;
        if (dueMs > tookMs) {
            pacer.pause(dueMs - tookMs);
        }
    }

    private void backlog(StateHistoryArchiveView view) {
        long objects = 0;
        long bytes = 0;
        for (StoreState state : states) {
            String marker = marker(state.target.alias());
            for (StateHistoryArchiveView.Segment segment : view.segments()) {
                if (!local.marked(marker, StateHistorySource.Kind.SEGMENT, segment.name())) {
                    objects++;
                    bytes += segment.files().stream().mapToLong(StateHistorySegment.FileEntry::bytes).sum();
                }
            }
            for (StateHistoryArchiveView.Snapshot snapshot : view.snapshots()) {
                if (!local.marked(marker, StateHistorySource.Kind.SNAPSHOT, snapshot.name())) {
                    objects++;
                    bytes += snapshot.manifest().parts().stream().mapToLong(StateHistorySnapshot.Part::bytes).sum();
                }
            }
        }
        backlogObjects = objects;
        backlogBytes = bytes;
    }

    static String marker(String alias) {
        return UPLOADED + "/" + alias;
    }

    // ---- what the stores hold (D6, D7) --------------------------------------------------------------------------

    /** The heights of segments some store holds, from the last listings plus uploads since. */
    List<long[]> coverage() {
        List<long[]> ranges = new ArrayList<>();
        for (StateHistoryArchiveView.Segment segment : segments()) {
            ranges.add(new long[]{segment.from(), segment.to()});
        }
        return ranges;
    }

    @Override
    public Collection<StateHistoryArchiveView.Segment> segments() {
        Map<String, StateHistoryArchiveView.Segment> union = new LinkedHashMap<>();
        for (StoreState state : states) {
            Map<String, StateHistoryArchiveView.Segment> held = state.segments;
            if (held != null) {
                held.forEach(union::putIfAbsent);
            }
        }
        return union.values();
    }

    /**
     * Whether every configured store last reported the object: each store works, its listing (or an upload since)
     * has it, and its upload marker exists. Cheap and possibly stale: a filter, never enough to delete.
     */
    @Override
    public boolean listedInEveryStore(StateHistorySource.Kind kind, String name) {
        if (states.isEmpty()) {
            return false;
        }
        for (StoreState state : states) {
            if (state.failure != null || !state.listed()) {
                return false;
            }
            boolean present = kind == StateHistorySource.Kind.SEGMENT ? state.segments.containsKey(name)
                    : state.snapshots.contains(name);
            if (!present || !local.marked(marker(state.target.alias()), kind, name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * D7 rule 1 at delete time: reads the manifest and every file of the object back from every store now and
     * compares size and SHA-256 with the local copy. Empty when all match; otherwise why not. Called by the folder's
     * retention, on its thread, just before it deletes a local sole copy.
     */
    @Override
    public Optional<StateHistoryFolder.StoreCopies.Problem> confirmEveryStore(StateHistorySource.Kind kind,
            String name, List<StateHistoryFolder.StoreCopies.CopyFile> files) {
        if (states.isEmpty()) {
            return Optional.of(StateHistoryFolder.StoreCopies.Problem.differs("no store is configured"));
        }
        long manifestBytes;
        String manifestSha;
        try {
            // A local manifest that cannot be read concerns this object only: it stays, and the pass goes on.
            Path manifest = local.object(kind, name).resolve(StateHistorySegment.MANIFEST);
            manifestBytes = Files.size(manifest);
            manifestSha = StateHistorySegment.sha256Hex(manifest);
        } catch (IOException failure) {
            return Optional.of(StateHistoryFolder.StoreCopies.Problem.differs("the local manifest of "
                    + kind.directory() + "/" + name + " cannot be read: " + StateHistoryArchiveView.describe(failure)));
        }
        if (!name.endsWith("-" + manifestSha.substring(0, 16))) {
            return Optional.of(StateHistoryFolder.StoreCopies.Problem.differs("the local manifest of "
                    + kind.directory() + "/" + name + " does not match its name"));
        }
        try {
            for (StoreState state : states) {
                if (stopping) {
                    return Optional.of(StateHistoryFolder.StoreCopies.Problem.unavailable("the uploader is stopping"));
                }
                readBack(state, state.source.key(kind, name, StateHistorySegment.MANIFEST), manifestBytes,
                        manifestSha);
                for (StateHistoryFolder.StoreCopies.CopyFile file : files) {
                    readBack(state, file.entryPart() ? state.source.entryKey(file.name())
                            : state.source.key(kind, name, file.name()), file.bytes(), file.sha256());
                }
            }
            return Optional.empty();
        } catch (StoreMismatchException differs) {
            return Optional.of(StateHistoryFolder.StoreCopies.Problem.differs(differs.getMessage()));
        } catch (IOException | RuntimeException failure) {
            // A store that is down, closed or timing out (an object larger than the local one also ends here): the
            // local copy stays, and the folder checks no further object against the stores in this pass.
            return Optional.of(StateHistoryFolder.StoreCopies.Problem.unavailable(
                    StateHistoryArchiveView.describe(failure)));
        }
    }

    @Override
    public boolean configured() {
        return !states.isEmpty();
    }

    /**
     * D11: copies segment {@code name} whole from the first store whose listing holds it into {@code directory}: the
     * manifest its name binds, then every file it lists, each checked by size and SHA-256 and fsynced, then the
     * directory. Called on the sealer thread for a segment no local copy holds; a failure leaves the directory to the
     * caller and tries the next store.
     */
    @Override
    public void fetchSegment(String name, Path directory) throws IOException {
        IOException last = null;
        for (StoreState state : states) {
            Map<String, StateHistoryArchiveView.Segment> held = state.segments;
            if (held == null || !held.containsKey(name)) {
                continue;
            }
            try {
                StateHistorySegment.deleteTree(directory);
                Files.createDirectories(directory);
                byte[] manifestBytes = state.source.manifest(StateHistorySource.Kind.SEGMENT, name);
                StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(name, manifestBytes);
                for (StateHistorySegment.FileEntry file : manifest.files()) {
                    Path target = directory.resolve(file.name());
                    String key = state.source.key(StateHistorySource.Kind.SEGMENT, name, file.name());
                    MessageDigest sha = sha256();
                    long copied;
                    try (InputStream in = state.target.store().get(key, file.bytes())
                            .orElseThrow(() -> new StoreMismatchException("the store does not hold " + key));
                         java.io.OutputStream out = Files.newOutputStream(target,
                                 java.nio.file.StandardOpenOption.CREATE_NEW)) {
                        copied = new DigestInputStream(in, sha).transferTo(out);
                    }
                    if (copied != file.bytes() || !HEX.formatHex(sha.digest()).equals(file.sha256())) {
                        throw new StoreMismatchException("the store returns " + key + " with " + copied
                                + " bytes and another SHA-256 than its manifest lists");
                    }
                    StateHistorySegment.fsync(target);
                }
                Path manifestFile = directory.resolve(StateHistorySegment.MANIFEST);
                Files.write(manifestFile, manifestBytes, java.nio.file.StandardOpenOption.CREATE_NEW);
                StateHistorySegment.fsync(manifestFile);
                StateHistorySegment.fsync(directory);
                return;
            } catch (IOException | RuntimeException failure) {
                last = new IOException("store '" + state.target.alias() + "': "
                        + StateHistoryArchiveView.describe(failure), failure);
            }
        }
        throw last != null ? last : new NoSuchFileException("no history store lists segment " + name);
    }

    // ---- status and lifecycle (D6) ------------------------------------------------------------------------------

    /**
     * The uploader's part of {@code storage.history}: each store's state, the backlog of objects not yet uploaded to
     * every store, totals, the rate limit, and a failure, which makes an {@code OK} or {@code LAGGING} archive
     * {@code DEGRADED}.
     */
    void addStatus(Map<String, Object> status) {
        List<Map<String, Object>> stored = new ArrayList<>();
        for (StoreState state : states) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("alias", state.target.alias());
            entry.put("type", state.target.type());
            String failure = state.failure;
            entry.put("state", failure != null ? "FAILING" : state.listed() ? "OK" : "NOT_LISTED");
            Map<String, StateHistoryArchiveView.Segment> held = state.segments;
            Set<String> snapshots = state.snapshots;
            entry.put("segments", held == null ? 0 : held.size());
            entry.put("snapshots", snapshots == null ? 0 : snapshots.size());
            Map<String, Long> entryParts = state.entries;
            entry.put("entryParts", entryParts == null ? 0 : entryParts.size());
            entry.put("listedAtMs", state.listed() ? state.listedAtMs : 0L);
            entry.put("uploads", state.uploads);
            entry.put("uploadedBytes", state.uploadedBytes);
            if (failure != null) {
                entry.put("lastError", failure);
            }
            stored.add(entry);
        }
        status.put("stores", stored);
        status.put("storeKeyPrefix", stores.keyPrefix());
        status.put("uploadBacklogObjects", backlogObjects);
        status.put("uploadBacklogBytes", backlogBytes);
        status.put("uploads", uploads);
        status.put("uploadedBytes", uploadedBytes);
        status.put("lastUploadMillis", lastUploadMillis);
        status.put("uploadMaxBytesPerSecond", settings.upload().maxBytesPerSecond());
        Map<String, String> mismatches = localMismatches;
        status.put("uploadLocalMismatches", mismatches.size());
        String failure = uploadFailure;
        if (failure == null && !mismatches.isEmpty()) {
            failure = mismatches.values().iterator().next();
        }
        if (failure == null) {
            for (StoreState state : states) {
                if (state.failure != null) {
                    failure = "store '" + state.target.alias() + "': " + state.failure;
                    break;
                }
            }
        }
        if (failure != null) {
            status.put("uploadFailure", failure);
            Object state = status.get("state");
            if ("OK".equals(state) || "LAGGING".equals(state)) {
                status.put("state", "DEGRADED");
            }
        }
    }

    /** Runs the next pass now instead of at the next poll. */
    void wake() {
        synchronized (wakeup) {
            wakeup.notifyAll();
        }
    }

    /**
     * Stops the thread and waits for it, then closes the stores. An upload in progress is abandoned (its object is
     * not marked, so it is uploaded again later); a store call that does not end on interrupt is cut by closing its
     * store after a short wait. The uploader never touches the ledger, so the ledger may close after this returns.
     */
    @Override
    public void close() {
        stopping = true;
        Thread worker = thread;
        synchronized (wakeup) {
            wakeup.notifyAll();
        }
        boolean interrupted = false;
        boolean storesClosed = false;
        while (worker != null && worker.isAlive()) {
            worker.interrupt();
            try {
                worker.join(storesClosed ? 10_000 : 5_000);
            } catch (InterruptedException wait) {
                interrupted = true;
            }
            if (worker.isAlive()) {
                if (!storesClosed) {
                    // Cuts a store call blocked in I/O.
                    stores.close();
                    storesClosed = true;
                } else {
                    log.warn("State history uploader still stopping");
                }
            }
        }
        if (!storesClosed) {
            stores.close();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void loop() {
        while (!stopping) {
            long waitMs = POLL_INTERVAL_MS;
            try {
                runOnce();
                if (uploadFailure != null) {
                    log.info("State history uploader recovered");
                }
                uploadFailure = null;
                backoffMs = 0;
            } catch (Throwable failure) {
                LifecycleFailures.rethrowIfProcessFatal(failure);
                if (stopping) {
                    break;
                }
                backoffMs = Math.min(MAX_BACKOFF_MS, Math.max(POLL_INTERVAL_MS, backoffMs * 2));
                waitMs = backoffMs;
                uploadFailure = StateHistoryArchiveView.describe(failure);
                log.warn("State history uploader failed; retrying in {} ms (errorType={}): {}", backoffMs,
                        failure.getClass().getName(), uploadFailure);
            }
            synchronized (wakeup) {
                if (stopping) {
                    break;
                }
                try {
                    wakeup.wait(waitMs);
                } catch (InterruptedException interrupted) {
                    if (stopping) {
                        break;
                    }
                }
            }
        }
    }

    /** Records the uploader's pass failure, as the thread does (tests that call {@link #runOnce()}). */
    void recordFailureForTesting(Throwable failure) {
        uploadFailure = failure == null ? null : StateHistoryArchiveView.describe(failure);
    }

    /** Observes the waits of the rate limit (tests). */
    void pacerForTesting(Pacer observer) {
        this.pacer = Objects.requireNonNull(observer, "observer");
    }

    long passes() {
        return passes;
    }

    String uploadFailure() {
        return uploadFailure;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
