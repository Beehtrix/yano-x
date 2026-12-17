package org.yanoproject.x.framework.runtime.appchain;

import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * The sealer of the state history archive (ADR-076 D4, D6): one thread per runtime that turns the oldest queued range
 * of write records into an immutable Parquet segment and then removes the range from the queue.
 *
 * <p>A range is sealed once it holds {@code segment-heights} heights, {@code segment-max-mb} of records, or its oldest
 * height has been queued {@code segment-max-seconds}. The range is read under one RocksDB snapshot and ends at the
 * first height that is not queued, so a segment never spans a gap. The rows are streamed in key order to Parquet parts
 * through a throwaway DuckDB instance, then: everything is written into {@code segments/.tmp-…}, each file and that
 * directory are fsynced, the directory is renamed to {@code <from>-<to>-<id>}, {@code segments/} is fsynced, and only
 * then is the range deleted from the queue ({@code DeleteRange}) and the byte counter lowered (H2, H8). The deleted range
 * is reclaimed with {@code DeleteFilesInRange} and a non-exclusive {@code CompactRange} on this thread.</p>
 *
 * <p>At start, temporary directories are deleted; a complete segment whose heights are all still queued in memory (a
 * stop after the rename, before the range left the queue) is checked: under one queue snapshot every height must have
 * a complete, decodable record (otherwise the pass fails and the segment is kept); if none is in the column family any
 * more, the segment is kept and memory corrected; else each height's digest recomputed from its rows is compared with
 * the queued record's and the manifest's. If all match the range leaves the queue; if the segment differs it is
 * deleted (reported at ERROR and in {@code lastError}) and the range is sealed anew.</p>
 *
 * <p>Before sealing, and again periodically, every manifest must name this chain and the newest manifest's state
 * root must equal the ledger's header root at its height, which must be at most the tip (H10); otherwise the archive is
 * {@code FAILED}, nothing is sealed, and capture continues into the bounded queue. Present segments feed the queue's
 * coverage ({@link StateHistoryQueue.SealedCoverage}). Nothing here runs on, waits for, or holds a lock of the
 * consensus, execution or commit paths (H1, H6): a failure is logged, reported in the status, and retried with
 * backoff.</p>
 */
final class StateHistorySealer implements AutoCloseable {
    /** How often presence, chain identity and the newest root are checked again. */
    static final long CHECK_INTERVAL_MS = 60_000;
    static final long POLL_INTERVAL_MS = 1_000;
    static final long MAX_BACKOFF_MS = 300_000;
    static final String DUCKDB_TEMP = ".duckdb-tmp";

    /** The steps of a seal and of its recovery, for fault injection (tests). */
    enum Step {
        /** Every file is written into the temporary directory, none fsynced yet. */
        FILES_WRITTEN,
        /** Each file is fsynced. */
        FILES_FSYNCED,
        /** The temporary directory is fsynced. */
        DIRECTORY_FSYNCED,
        /** The directory has its final name. */
        RENAMED,
        /** {@code segments/} is fsynced. */
        SEGMENTS_FSYNCED,
        /** The range is deleted from the queue; the counter is not yet lowered. */
        RANGE_DELETED,
        /** Recovery: a complete segment matched the queued records; its range is still queued. */
        RECOVERY_VERIFIED,
        /** Recovery: the matched range is deleted from the queue; the counter is not yet lowered. */
        RECOVERY_RANGE_DELETED
    }

    @FunctionalInterface
    interface Faults {
        Faults NONE = step -> { };

        void at(Step step) throws Exception;
    }

    /**
     * A segment found under {@code segments/}: its name (range and id), chain identity, first and last roots and file
     * sizes. Per-height digests are not kept; recovery reads the manifest from disk.
     */
    private record Known(StateHistorySegment.Located located, StateHistorySegment.ChainIdentity chain,
                         byte[] prevStateRoot, byte[] stateRoot, Map<String, Long> fileSizes, boolean present) {
        static Known of(StateHistorySegment.Located located, StateHistorySegment.Manifest manifest) {
            return new Known(located, manifest.chain(), manifest.prevStateRoot(), manifest.stateRoot(),
                    StateHistorySegment.fileSizes(manifest), false);
        }

        Known withPresence() {
            return new Known(located, chain, prevStateRoot, stateRoot, fileSizes,
                    StateHistorySegment.present(located.directory(), fileSizes));
        }

        long from() {
            return located.from();
        }

        long to() {
            return located.to();
        }
    }

    /** Durability of a directory entry or file; tests observe it. */
    @FunctionalInterface
    interface Fsync {
        Fsync DEFAULT = StateHistorySegment::fsync;

        void fsync(Path path) throws IOException;
    }

    private final StateHistoryQueue queue;
    private final AppLedgerStore ledger;
    private final StateHistorySegment.ChainIdentity chain;
    private final StateHistorySettings settings;
    private final Path directory;
    private final Path segmentsDir;
    private final LongSupplier clockMs;
    private final Faults faults;
    private final Logger log;
    private final Object wakeup = new Object();
    private final AtomicReference<StateHistoryParquet> active = new AtomicReference<>();
    private volatile Thread thread;
    private volatile boolean stopping;

    // Written by the sealer thread only; read by status.
    private volatile List<Known> segments = List.of();
    /** Summaries of readable manifests by directory name; a manifest that could not be read is read again. */
    private final Map<String, Known> summaries = new HashMap<>();
    private volatile Fsync fsync = Fsync.DEFAULT;
    /** Heights of the segments the configured stores hold (ADR-076 D6, D7); none without stores. */
    private volatile java.util.function.Supplier<List<long[]>> storeCoverage = List::of;
    /** The first existing ancestor of the archive directory when the sealer was made; directories below it are ours. */
    private final Path anchor;
    private boolean anchorParentWarned;
    private volatile boolean started;
    private volatile long nextCheckMs;
    private volatile String checkFailure;
    private volatile String sealFailure;
    private volatile long backoffMs;
    private volatile String lastWarning;
    private volatile long seals;
    private volatile long lastSealMillis;
    private volatile long lastSealBytes;
    private volatile long lastSealRecordBytes;
    private volatile long lastSealHeights;
    private volatile long lastSealAtMs;
    private volatile long recovered;
    private volatile long discarded;

    StateHistorySealer(StateHistoryQueue queue, AppLedgerStore ledger, StateHistorySegment.ChainIdentity chain,
                       StateHistorySettings settings, Path directory, LongSupplier clockMs, Faults faults,
                       Logger log) {
        this.queue = Objects.requireNonNull(queue, "queue");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.chain = Objects.requireNonNull(chain, "chain");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.segmentsDir = directory.resolve(StateHistorySegment.SEGMENTS);
        this.anchor = firstExistingAncestor(directory.toAbsolutePath());
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.log = Objects.requireNonNull(log, "log");
        queue.sealedCoverage(this::coverage);
    }

    /** Starts the sealer thread: daemon, below normal priority. */
    synchronized void start(String name) {
        if (thread != null) {
            throw new IllegalStateException("the state history sealer is already running");
        }
        Thread worker = new Thread(this::loop, "app-chain-history-sealer-" + name);
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        thread = worker;
        worker.start();
    }

    /**
     * One pass: recovery once, the start checks when due, then a seal of the oldest queued range when it is due. The
     * thread calls it once a second; tests call it directly. Throws what the pass failed with.
     */
    void runOnce() throws Exception {
        long now = clockMs.getAsLong();
        if (!started || now >= nextCheckMs) {
            if (!started) {
                deleteTemporaryDirectories();
            }
            check();
            nextCheckMs = now + CHECK_INTERVAL_MS;
        }
        if (checkFailure != null) {
            // H10: nothing is recovered or sealed against an archive that does not match this chain and ledger.
            return;
        }
        if (!started) {
            recover();
            started = true;
        }
        while (!stopping && sealDue(clockMs.getAsLong())) {
            try {
                seal();
            } catch (Exception failure) {
                // The next pass starts with recovery: a segment renamed before the failure is checked against the
                // queue and its range removed, rather than sealed a second time.
                started = false;
                throw failure;
            }
        }
    }

    /** Runs the start checks and refreshes presence now, as the periodic pass does. */
    void checkNow() throws IOException {
        check();
        nextCheckMs = clockMs.getAsLong() + CHECK_INTERVAL_MS;
    }

    /**
     * Heights in present segments of this chain, for coverage: local ones, and those a configured store holds with
     * every file at its manifest size (D6), so a segment deleted locally after upload stays covered while a store has
     * it.
     */
    List<long[]> coverage() {
        List<long[]> ranges = new ArrayList<>();
        for (Known known : segments) {
            if (counts(known)) {
                ranges.add(new long[]{known.from(), known.to()});
            }
        }
        ranges.addAll(storeCoverage.get());
        return ranges;
    }

    /** Adds the heights of segments the configured stores hold to coverage (the uploader provides them). */
    void storeCoverage(java.util.function.Supplier<List<long[]>> ranges) {
        this.storeCoverage = Objects.requireNonNull(ranges, "ranges");
    }

    /** The newest sealed height among present segments of this chain; 0 when there is none. */
    long newestSealedHeight() {
        long newest = 0;
        for (Known known : segments) {
            if (counts(known)) {
                newest = Math.max(newest, known.to());
            }
        }
        return newest;
    }

    private boolean counts(Known known) {
        return known.present() && known.chain().equals(chain);
    }

    /** Whether the archive is {@code FAILED}: a start check failed, or the last seal pass failed. */
    boolean failed() {
        return checkFailure != null || sealFailure != null;
    }

    /**
     * The sealer's part of {@code storage.history}: newest sealed height, seal lag, last seal, failure; and the
     * archive's state, which is {@code FAILED} on a failed check or seal, the queue's {@code DEGRADED} on gaps or
     * suspended capture, {@code LAGGING} when the oldest queued range is overdue, else {@code OK}.
     */
    void addStatus(Map<String, Object> status, long tip) {
        long newest = newestSealedHeight();
        status.put("newestSealedHeight", newest);
        long start = status.get("start") instanceof Number number ? number.longValue() : 0;
        status.put("sealLagHeights", start == 0 ? 0 : Math.max(0, tip - Math.max(newest, start - 1)));
        Optional<StateHistoryQueue.QueuedRange> oldest = queue.oldestQueuedRange();
        long now = clockMs.getAsLong();
        status.put("oldestQueuedAgeMs", oldest.map(range -> Math.max(0, now - range.firstQueuedMs())).orElse(0L));
        status.put("segments", (int) segments.stream().filter(this::counts).count());
        status.put("seals", seals);
        status.put("lastSealMillis", lastSealMillis);
        status.put("lastSealBytes", lastSealBytes);
        status.put("lastSealRecordBytes", lastSealRecordBytes);
        status.put("lastSealHeights", lastSealHeights);
        status.put("lastSealAtMs", lastSealAtMs);
        status.put("recoveredSegments", recovered);
        status.put("discardedSegments", discarded);
        boolean lagging = oldest.map(range -> overdue(range, now)).orElse(false);
        status.put("lagging", lagging);
        String failure = checkFailure != null ? checkFailure : sealFailure;
        if (failure != null) {
            status.put("failure", failure);
            status.put("state", "FAILED");
        } else if ("OK".equals(status.get("state")) && lagging) {
            status.put("state", "LAGGING");
        }
        String warning = lastWarning;
        if (warning != null) {
            status.put("lastWarning", warning);
        }
    }

    /** Stops the thread, abandoning a seal in progress, and waits for it; before the ledger closes (D6). */
    @Override
    public void close() {
        stopping = true;
        Thread worker = thread;
        synchronized (wakeup) {
            wakeup.notifyAll();
        }
        if (worker == null) {
            return;
        }
        boolean interrupted = false;
        while (worker.isAlive()) {
            StateHistoryParquet parquet = active.get();
            if (parquet != null) {
                parquet.cancel();
            }
            worker.interrupt();
            try {
                worker.join(10_000);
            } catch (InterruptedException wait) {
                interrupted = true;
            }
            if (worker.isAlive()) {
                log.warn("State history sealer still stopping; the ledger closes after it");
            }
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
                if (sealFailure != null) {
                    log.info("State history sealer recovered");
                }
                sealFailure = null;
                backoffMs = 0;
            } catch (Throwable failure) {
                LifecycleFailures.rethrowIfProcessFatal(failure);
                if (stopping) {
                    break;
                }
                backoffMs = Math.min(MAX_BACKOFF_MS, Math.max(POLL_INTERVAL_MS, backoffMs * 2));
                waitMs = backoffMs;
                sealFailure = describe(failure);
                log.warn("State history sealer failed; retrying in {} ms (errorType={})", backoffMs,
                        failure.getClass().getName(), failure);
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

    private boolean sealDue(long now) {
        Optional<StateHistoryQueue.QueuedRange> oldest = queue.oldestQueuedRange();
        if (oldest.isEmpty()) {
            return false;
        }
        StateHistoryQueue.QueuedRange range = oldest.get();
        return range.heights() >= settings.segmentHeights() || range.bytes() >= settings.segmentMaxBytes()
                || now - range.firstQueuedMs() >= settings.segmentMaxSeconds() * 1000;
    }

    private boolean overdue(StateHistoryQueue.QueuedRange range, long now) {
        return range.heights() >= 2 * settings.segmentHeights() || range.bytes() >= 2 * settings.segmentMaxBytes()
                || now - range.firstQueuedMs() >= 2 * settings.segmentMaxSeconds() * 1000;
    }

    // ---- start checks and presence (D6) -------------------------------------------------------------------------

    private void check() throws IOException {
        refreshSegments();
        String failure = null;
        Known newest = null;
        for (Known known : segments) {
            if (!known.chain().equals(chain)) {
                failure = "segment " + known.located().directory().getFileName() + " belongs to chain "
                        + known.chain().chainId() + " (genesis " + known.chain().genesisId() + "), not this chain";
                break;
            }
            if (known.present() && (newest == null || known.to() > newest.to())) {
                newest = known;
            }
        }
        if (failure == null && newest != null) {
            long tip = ledger.tipHeight();
            long height = newest.to();
            if (height > tip) {
                failure = "the newest sealed height " + height + " is above the tip " + tip;
            } else {
                byte[] headerRoot = ledger.block(height).map(AppBlock::stateRoot).orElse(null);
                if (headerRoot == null || !Arrays.equals(headerRoot, newest.stateRoot())) {
                    failure = "the newest segment's state root at height " + height
                            + " differs from this ledger's header root";
                }
            }
        }
        if (failure != null && !failure.equals(checkFailure)) {
            log.error("State history archive FAILED: {}; nothing is sealed, capture continues into the queue",
                    failure);
        } else if (failure == null && checkFailure != null) {
            log.info("State history archive start checks pass again");
        }
        checkFailure = failure;
    }

    /**
     * Lists {@code segments/}, reading each new manifest once into a summary, and checks each segment's presence. A
     * manifest that cannot be read counts as absent and is read again next time.
     */
    private void refreshSegments() throws IOException {
        List<Known> found = new ArrayList<>();
        Map<String, Known> seen = new HashMap<>();
        for (StateHistorySegment.Located located : StateHistorySegment.list(segmentsDir)) {
            String name = located.directory().getFileName().toString();
            Known summary = summaries.get(name);
            if (summary == null) {
                try {
                    summary = Known.of(located, StateHistorySegment.readManifest(located));
                } catch (IOException | RuntimeException unreadable) {
                    warn("segment " + name + " is unreadable and counts as absent: " + describe(unreadable));
                    continue;
                }
            }
            seen.put(name, summary);
            found.add(summary.withPresence());
        }
        summaries.clear();
        summaries.putAll(seen);
        segments = List.copyOf(found);
    }

    // ---- recovery (D4) ------------------------------------------------------------------------------------------

    private void deleteTemporaryDirectories() throws IOException {
        createSegmentsDirectory();
        StateHistorySegment.deleteTree(directory.resolve(DUCKDB_TEMP));
        try (var entries = Files.list(segmentsDir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                if (entry.getFileName().toString().startsWith(StateHistorySegment.TEMP_PREFIX)) {
                    StateHistorySegment.deleteTree(entry);
                }
            }
        }
    }

    /** Creates the archive directory and {@code segments/} when missing; {@link #syncArchiveDirectories()} makes them durable. */
    private void createSegmentsDirectory() throws IOException {
        Files.createDirectories(segmentsDir);
    }

    /**
     * Fsyncs every directory from {@code segments/} up to and including the anchor (the first ancestor of the archive
     * directory that existed when the sealer was made), then the anchor's parent: called before each segment's rename
     * and before each recovery {@code DeleteRange}, so every directory entry the archive needs is durable, even when an
     * earlier pass created a directory and failed before its fsync. A failure at or below the anchor propagates; the
     * anchor's parent held the anchor before the archive existed, so a failure there is logged once and ignored.
     */
    private void syncArchiveDirectories() throws IOException {
        for (Path path = segmentsDir.toAbsolutePath(); path != null; path = path.getParent()) {
            fsync.fsync(path);
            if (path.equals(anchor)) {
                break;
            }
        }
        Path above = anchor == null ? null : anchor.getParent();
        if (above == null) {
            return;
        }
        try {
            fsync.fsync(above);
        } catch (IOException | RuntimeException failure) {
            if (!anchorParentWarned) {
                anchorParentWarned = true;
                log.warn("State history: fsync of {} failed and is ignored; it held {} before the archive did: {}",
                        above, anchor, describe(failure));
            }
        }
    }

    private static Path firstExistingAncestor(Path directory) {
        Path path = directory.getParent();
        while (path != null && !Files.isDirectory(path)) {
            path = path.getParent();
        }
        return path;
    }

    /**
     * For each complete segment whose heights are all still queued in memory (a stop after its rename and before its
     * range left the queue): the queue is read first, under one snapshot, and every height must have a complete,
     * decodable record (an error there fails the pass and keeps the segment). If no height is in the column family any
     * more, the range had already been deleted: the segment is kept and memory corrected. Otherwise the segment is
     * compared height by height; if it matches, its files are made durable and the range leaves the queue; if it
     * differs, it is deleted and the range sealed anew.
     */
    private void recover() throws Exception {
        for (StateHistorySegment.Located located : StateHistorySegment.list(segmentsDir)) {
            if (stopping) {
                return;
            }
            if (!queue.allQueued(located.from(), located.to())) {
                continue;
            }
            String name = located.directory().getFileName().toString();
            try (StateHistoryQueue.QueueSnapshot snapshot = queue.snapshot()) {
                QueuedDigests queued = readQueued(snapshot, located);
                if (queued == null) {
                    queue.forget(located.from(), located.to());
                    recovered++;
                    log.info("State history: the heights of segment {} had already left the queue; memory corrected",
                            name);
                    compact(located.from(), located.to());
                    continue;
                }
                StateHistorySegment.Manifest[] manifest = new StateHistorySegment.Manifest[1];
                Mismatch mismatch = compareWithQueue(located, queued, manifest);
                if (mismatch != null) {
                    String message = "segment " + name + " of still-queued heights " + located.from() + ".."
                            + located.to() + " does not match the queue"
                            + (mismatch.height() > 0 ? " at height " + mismatch.height() : "") + " ("
                            + mismatch.reason() + "); it is deleted and the range sealed anew";
                    log.error("State history: {}", message);
                    queue.recordError(message);
                    StateHistorySegment.deleteTree(located.directory());
                    fsync.fsync(segmentsDir);
                    discarded++;
                    continue;
                }
                for (StateHistorySegment.FileEntry file : manifest[0].files()) {
                    fsync.fsync(located.directory().resolve(file.name()));
                }
                fsync.fsync(located.directory().resolve(StateHistorySegment.MANIFEST));
                fsync.fsync(located.directory());
                syncArchiveDirectories();
                faults.at(Step.RECOVERY_VERIFIED);
                queue.deleteRange(located.from(), located.to());
                faults.at(Step.RECOVERY_RANGE_DELETED);
                queue.sealed(located.from(), located.to(), queued.bytes());
                recovered++;
                log.info("State history: segment {} matched the queue; its heights left the queue", name);
                compact(located.from(), located.to());
            }
        }
        refreshSegments();
    }

    /** The queued records of a segment's range: each height's digest, and their bytes. */
    private record QueuedDigests(List<byte[]> digests, long bytes) {
    }

    /**
     * Reads every height of {@code located} from the queue snapshot, one record at a time: its digest and size.
     * {@code null} when no height is in the column family; a read or decode error, or a range only partly there,
     * throws (queue-side trouble keeps the segment).
     */
    private QueuedDigests readQueued(StateHistoryQueue.QueueSnapshot snapshot, StateHistorySegment.Located located)
            throws Exception {
        List<byte[]> digests = new ArrayList<>();
        long bytes = 0;
        long absent = 0;
        snapshot.seek(located.from());
        for (long height = located.from(); height <= located.to(); height++) {
            Optional<StateHistoryQueue.QueuedRecord> record = snapshot.next(height);
            if (record.isEmpty()) {
                absent++;
                digests.add(null);
                continue;
            }
            bytes += record.get().bytes();
            digests.add(StateChangeRecordCodec.digest(StateChangeRecordCodec.decode(record.get().parts())));
        }
        if (absent == digests.size()) {
            return null;
        }
        if (absent > 0) {
            throw new IllegalStateException(absent + " of the heights " + located.from() + ".." + located.to()
                    + " of segment " + located.directory().getFileName() + " are not in the queue; it is kept");
        }
        return new QueuedDigests(digests, bytes);
    }

    /** Why a segment does not match the queue: the first mismatching height, or 0 when none is known. */
    private record Mismatch(long height, String reason) {
    }

    /**
     * Compares the segment with the queued records, holding one height's rows at a time: each height's digest
     * recomputed from its rows (ordinals consecutive, keys strictly ascending) against the queued record's and the
     * manifest's. {@code null} when all match; the manifest read goes into {@code manifest[0]}. Only a definite
     * difference is a mismatch; an I/O or DuckDB error throws.
     */
    private Mismatch compareWithQueue(StateHistorySegment.Located located, QueuedDigests queued,
                                      StateHistorySegment.Manifest[] manifest) throws Exception {
        try {
            manifest[0] = StateHistorySegment.readManifest(located);
        } catch (java.nio.file.NoSuchFileException | IllegalArgumentException damaged) {
            return new Mismatch(0, describe(damaged));
        }
        StateHistorySegment.Manifest read = manifest[0];
        if (!read.chain().equals(chain)) {
            return new Mismatch(0, "it belongs to another chain");
        }
        byte[] headerRoot = located.to() <= ledger.tipHeight()
                ? ledger.block(located.to()).map(AppBlock::stateRoot).orElse(null) : null;
        if (headerRoot == null || !Arrays.equals(headerRoot, read.stateRoot())) {
            return new Mismatch(located.to(), "its state root differs from this ledger's header root");
        }
        long count = located.to() - located.from() + 1;
        if (read.heights().size() != count) {
            return new Mismatch(0, "the manifest lists " + read.heights().size() + " heights, not " + count);
        }
        String files = StateHistorySegment.verifyFiles(located.directory(), read);
        if (files != null) {
            return new Mismatch(0, files);
        }
        HeightCheck check = new HeightCheck(located, queued, read);
        StateHistoryParquet parquet = openParquet(located.directory());
        try {
            for (StateHistorySegment.FileEntry file : read.files()) {
                if (file.name().equals(StateHistorySegment.BLOCKS)) {
                    continue;
                }
                parquet.readChanges(file.name(), check::accept);
            }
        } finally {
            closeParquet(parquet);
        }
        return check.finish();
    }

    /** Streams a segment's change rows, one height at a time, against the queued digests and the manifest. */
    private static final class HeightCheck {
        private final StateHistorySegment.Located located;
        private final QueuedDigests queued;
        private final StateHistorySegment.Manifest manifest;
        private final List<StateChangeRecordCodec.Entry> rows = new ArrayList<>();
        private long height;
        private Mismatch mismatch;

        HeightCheck(StateHistorySegment.Located located, QueuedDigests queued, StateHistorySegment.Manifest manifest) {
            this.located = located;
            this.queued = queued;
            this.manifest = manifest;
            this.height = located.from();
        }

        void accept(StateHistoryParquet.ChangeRow row) {
            if (mismatch != null) {
                return;
            }
            if (row.height() < height || row.height() > located.to()) {
                mismatch = new Mismatch(row.height(), "a row is out of order or outside the segment");
                return;
            }
            while (height < row.height() && mismatch == null) {
                completeHeight();
            }
            if (mismatch != null) {
                return;
            }
            if (row.ordinal() != rows.size()) {
                mismatch = new Mismatch(height, "its rows are out of order");
                return;
            }
            if (!rows.isEmpty() && Arrays.compareUnsigned(rows.getLast().key(), row.key()) >= 0) {
                mismatch = new Mismatch(height, "its keys are not strictly ascending");
                return;
            }
            rows.add(new StateChangeRecordCodec.Entry(row.key(), row.value()));
        }

        Mismatch finish() {
            while (height <= located.to() && mismatch == null) {
                completeHeight();
            }
            return mismatch;
        }

        /** Compares the current height's rows, then drops them and moves to the next height. */
        private void completeHeight() {
            int index = (int) (height - located.from());
            byte[] fromRows = StateChangeRecordCodec.digest(rows);
            StateHistorySegment.HeightDigest listed = manifest.heights().get(index);
            if (!Arrays.equals(fromRows, queued.digests().get(index))) {
                mismatch = new Mismatch(height, "its rows differ from its queued record");
            } else if (listed.height() != height || !Arrays.equals(listed.digest(), fromRows)) {
                mismatch = new Mismatch(height, "the manifest's digest differs");
            }
            rows.clear();
            height++;
        }
    }

    // ---- sealing (D4) -------------------------------------------------------------------------------------------

    private void seal() throws Exception {
        StateHistoryQueue.QueuedRange range = queue.oldestQueuedRange().orElseThrow();
        long from = range.from();
        long startedAt = System.nanoTime();
        long startedAtMs = clockMs.getAsLong();
        createSegmentsDirectory();
        Path temporary = segmentsDir.resolve(StateHistorySegment.TEMP_PREFIX + from + "-" + System.nanoTime());
        Files.createDirectory(temporary);
        boolean renamed = false;
        try {
            List<StateHistorySegment.HeightDigest> heights = new ArrayList<>();
            long recordBytes = 0;
            long rowCount = 0;
            byte[] prevRoot;
            byte[] firstPrevRoot;
            byte[] lastRoot = null;
            List<String> files;
            StateHistoryParquet parquet = openParquet(temporary);
            try (StateHistoryQueue.QueueSnapshot snapshot = queue.snapshot()) {
                firstPrevRoot = from > 1 ? headerBlock(from - 1).stateRoot() : null;
                prevRoot = firstPrevRoot;
                snapshot.seek(from);
                long limit = Math.min(range.to(), from + settings.segmentHeights() - 1);
                for (long height = from; height <= limit; height++) {
                    if (stopping) {
                        throw new IllegalStateException("the sealer is stopping");
                    }
                    Optional<StateHistoryQueue.QueuedRecord> record = snapshot.next(height);
                    if (record.isEmpty()) {
                        break;
                    }
                    if (!heights.isEmpty() && recordBytes + record.get().bytes() > settings.segmentMaxBytes()) {
                        break;
                    }
                    List<StateChangeRecordCodec.Entry> entries =
                            new ArrayList<>(StateChangeRecordCodec.decode(record.get().parts()));
                    entries.sort((a, b) -> Arrays.compareUnsigned(a.key(), b.key()));
                    for (int ordinal = 0; ordinal < entries.size(); ordinal++) {
                        StateChangeRecordCodec.Entry entry = entries.get(ordinal);
                        parquet.appendChange(new StateHistoryParquet.ChangeRow(height, ordinal, entry.key(),
                                entry.value()));
                    }
                    byte[] digest = StateChangeRecordCodec.digest(entries);
                    AppBlock block = headerBlock(height);
                    parquet.appendBlock(new StateHistoryParquet.BlockRow(height, AppBlockCodec.blockHash(block),
                            block.timestamp(), block.stateRoot(), prevRoot, entries.size(), digest));
                    heights.add(new StateHistorySegment.HeightDigest(height, digest, entries.size()));
                    recordBytes += record.get().bytes();
                    rowCount += entries.size();
                    prevRoot = block.stateRoot();
                    lastRoot = block.stateRoot();
                }
                if (heights.isEmpty()) {
                    throw new IllegalStateException("height " + from + " is not queued in the sealer's snapshot");
                }
                files = parquet.finish();
            } finally {
                closeParquet(parquet);
            }
            long to = from + heights.size() - 1;
            List<StateHistorySegment.FileEntry> entries = new ArrayList<>();
            long parquetBytes = 0;
            for (String file : files) {
                Path path = temporary.resolve(file);
                long size = Files.size(path);
                parquetBytes += size;
                entries.add(new StateHistorySegment.FileEntry(file, size, StateHistorySegment.sha256Hex(path)));
            }
            StateHistorySegment.Manifest manifest = new StateHistorySegment.Manifest(chain, from, to, firstPrevRoot,
                    lastRoot, rowCount, queue.gaps(to), heights, entries);
            byte[] manifestBytes = manifest.encode();
            writeFile(temporary.resolve(StateHistorySegment.MANIFEST), manifestBytes);
            faults.at(Step.FILES_WRITTEN);
            for (String file : files) {
                fsync.fsync(temporary.resolve(file));
            }
            fsync.fsync(temporary.resolve(StateHistorySegment.MANIFEST));
            faults.at(Step.FILES_FSYNCED);
            fsync.fsync(temporary);
            faults.at(Step.DIRECTORY_FSYNCED);
            syncArchiveDirectories();
            Path target = segmentsDir.resolve(StateHistorySegment.directoryName(from, to, manifestBytes));
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            renamed = true;
            StateHistorySegment.Located located = StateHistorySegment.parseName(target).orElseThrow();
            Known summary = Known.of(located, manifest);
            List<Known> withNew = new ArrayList<>(segments);
            withNew.add(summary.withPresence());
            segments = List.copyOf(withNew);
            summaries.put(target.getFileName().toString(), summary);
            faults.at(Step.RENAMED);
            fsync.fsync(segmentsDir);
            faults.at(Step.SEGMENTS_FSYNCED);
            queue.deleteRange(from, to);
            faults.at(Step.RANGE_DELETED);
            // D4: a seal that took every height its range held at its start leaves only heights committed during it,
            // which start a new age; a seal cut by a cap leaves a backlog that keeps its age.
            queue.sealed(from, to, recordBytes, to == range.to() ? startedAtMs : -1);
            seals++;
            lastSealMillis = (System.nanoTime() - startedAt) / 1_000_000;
            lastSealBytes = parquetBytes;
            lastSealRecordBytes = recordBytes;
            lastSealHeights = heights.size();
            lastSealAtMs = clockMs.getAsLong();
            log.info("State history: sealed heights {}..{} ({} rows, {} record bytes, {} Parquet bytes) in {} ms",
                    from, to, rowCount, recordBytes, parquetBytes, lastSealMillis);
            compact(from, to);
        } finally {
            if (!renamed) {
                try {
                    StateHistorySegment.deleteTree(temporary);
                } catch (IOException cleanup) {
                    log.debug("State history: temporary directory {} left for the next start", temporary, cleanup);
                }
            }
        }
    }

    /** Reclaims a deleted range's space; a failure here is reported, not retried, and never undoes the seal. */
    private void compact(long from, long to) {
        try {
            queue.compactSealedRange(from, to);
        } catch (Exception failure) {
            warn("compaction of the sealed range " + from + ".." + to + " failed: " + describe(failure));
        }
    }

    private AppBlock headerBlock(long height) {
        return ledger.block(height).orElseThrow(() ->
                new IllegalStateException("the ledger has no block at height " + height));
    }

    private StateHistoryParquet openParquet(Path files) throws java.sql.SQLException {
        StateHistoryParquet parquet = StateHistoryParquet.open(files, settings.memoryLimitBytes(),
                directory.resolve(DUCKDB_TEMP));
        active.set(parquet);
        if (stopping) {
            parquet.cancel();
        }
        return parquet;
    }

    private void closeParquet(StateHistoryParquet parquet) throws java.sql.SQLException {
        active.compareAndSet(parquet, null);
        parquet.close();
    }

    private static void writeFile(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
    }

    private void warn(String message) {
        lastWarning = message;
        log.warn("State history: {}", message);
    }

    /** The manifests of the segments the sealer knows, read from disk, ascending by range (tests). */
    List<StateHistorySegment.Manifest> manifests() {
        List<StateHistorySegment.Manifest> manifests = new ArrayList<>();
        for (Known known : segments) {
            try {
                manifests.add(StateHistorySegment.readManifest(known.located()));
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        return manifests;
    }

    /** Observes every fsync the sealer makes (tests). */
    void fsyncForTesting(Fsync observer) {
        this.fsync = Objects.requireNonNull(observer, "observer");
    }

    /** The directory of each present segment, by its name (tests). */
    Map<String, Path> segmentDirectories() {
        Map<String, Path> directories = new LinkedHashMap<>();
        for (Known known : segments) {
            directories.put(known.located().directory().getFileName().toString(), known.located().directory());
        }
        return directories;
    }

    Path segmentsDirectory() {
        return segmentsDir;
    }

    String checkFailure() {
        return checkFailure;
    }

    String sealFailure() {
        return sealFailure;
    }

    private static String describe(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }
}
