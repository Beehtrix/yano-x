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
 * <p>At start, temporary directories are deleted; a complete segment whose heights are all still queued (a stop after
 * the rename, before the {@code DeleteRange}) is checked against its manifest and each height's digest recomputed from
 * its rows is compared with the queued record's; if all match the range leaves the queue, otherwise the segment is
 * deleted and the range is sealed anew.</p>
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

    /** A segment found under {@code segments/}, with the manifest facts the sealer uses. */
    private record Known(StateHistorySegment.Located located, StateHistorySegment.Manifest manifest, boolean present) {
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
    private final Map<String, Object> manifestCache = new HashMap<>();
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

    /** Heights in present segments, for coverage. */
    List<long[]> coverage() {
        List<long[]> ranges = new ArrayList<>();
        for (Known known : segments) {
            if (known.present()) {
                ranges.add(new long[]{known.manifest().from(), known.manifest().to()});
            }
        }
        return ranges;
    }

    /** The newest sealed height among present segments; 0 when there is none. */
    long newestSealedHeight() {
        long newest = 0;
        for (Known known : segments) {
            if (known.present()) {
                newest = Math.max(newest, known.manifest().to());
            }
        }
        return newest;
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
        status.put("segments", coverage().size());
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
            if (!known.manifest().chain().equals(chain)) {
                failure = "segment " + known.located().directory().getFileName() + " belongs to chain "
                        + known.manifest().chain().chainId() + " (genesis " + known.manifest().chain().genesisId()
                        + "), not this chain";
                break;
            }
            if (known.present() && (newest == null || known.manifest().to() > newest.manifest().to())) {
                newest = known;
            }
        }
        if (failure == null && newest != null) {
            long tip = ledger.tipHeight();
            long height = newest.manifest().to();
            if (height > tip) {
                failure = "the newest sealed height " + height + " is above the tip " + tip;
            } else {
                byte[] headerRoot = ledger.block(height).map(AppBlock::stateRoot).orElse(null);
                if (headerRoot == null || !Arrays.equals(headerRoot, newest.manifest().stateRoot())) {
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

    /** Lists {@code segments/}, reading each new manifest once, and checks each segment's presence. */
    private void refreshSegments() throws IOException {
        List<Known> found = new ArrayList<>();
        Map<String, Object> seen = new HashMap<>();
        for (StateHistorySegment.Located located : StateHistorySegment.list(segmentsDir)) {
            String name = located.directory().getFileName().toString();
            Object cached = manifestCache.get(name);
            if (cached == null) {
                try {
                    cached = StateHistorySegment.readManifest(located);
                } catch (IOException | RuntimeException unreadable) {
                    cached = describe(unreadable);
                    warn("segment " + name + " is unreadable and counts as absent: " + cached);
                }
            }
            seen.put(name, cached);
            if (cached instanceof StateHistorySegment.Manifest manifest) {
                found.add(new Known(located, manifest,
                        StateHistorySegment.present(located.directory(), manifest)));
            }
        }
        manifestCache.clear();
        manifestCache.putAll(seen);
        segments = List.copyOf(found);
    }

    // ---- recovery (D4) ------------------------------------------------------------------------------------------

    private void deleteTemporaryDirectories() throws IOException {
        Files.createDirectories(segmentsDir);
        StateHistorySegment.deleteTree(directory.resolve(DUCKDB_TEMP));
        try (var entries = Files.list(segmentsDir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                if (entry.getFileName().toString().startsWith(StateHistorySegment.TEMP_PREFIX)) {
                    StateHistorySegment.deleteTree(entry);
                }
            }
        }
    }

    private void recover() throws Exception {
        for (StateHistorySegment.Located located : StateHistorySegment.list(segmentsDir)) {
            if (stopping) {
                return;
            }
            if (!queue.allQueued(located.from(), located.to())) {
                continue;
            }
            Mismatch mismatch;
            long bytes = 0;
            try {
                StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(located);
                String files = StateHistorySegment.verifyFiles(located.directory(), manifest);
                if (files != null) {
                    mismatch = new Mismatch(0, files);
                } else {
                    long[] queuedBytes = new long[1];
                    mismatch = compareWithQueue(located, manifest, queuedBytes);
                    bytes = queuedBytes[0];
                }
            } catch (IOException | RuntimeException unreadable) {
                mismatch = new Mismatch(0, describe(unreadable));
            }
            if (mismatch != null) {
                String message = "segment " + located.directory().getFileName() + " of still-queued heights "
                        + located.from() + ".." + located.to() + " does not match the queue"
                        + (mismatch.height() > 0 ? " at height " + mismatch.height() : "") + " (" + mismatch.reason()
                        + "); it is deleted and the range sealed anew";
                log.error("State history: {}", message);
                queue.recordError(message);
                StateHistorySegment.deleteTree(located.directory());
                StateHistorySegment.fsync(segmentsDir);
                discarded++;
                continue;
            }
            StateHistorySegment.fsync(segmentsDir);
            faults.at(Step.RECOVERY_VERIFIED);
            queue.deleteRange(located.from(), located.to());
            faults.at(Step.RECOVERY_RANGE_DELETED);
            queue.sealed(located.from(), located.to(), bytes);
            recovered++;
            log.info("State history: segment {} matched the queue; its heights left the queue",
                    located.directory().getFileName());
            compact(located.from(), located.to());
        }
        refreshSegments();
    }

    /** Why a segment does not match the queue: the first mismatching height, or 0 when none is known. */
    private record Mismatch(long height, String reason) {
    }

    /**
     * Recomputes each height's digest from the segment's change rows and compares it with the queued record's digest
     * and the manifest's; {@code null} when all match. Sums the queued records' bytes into {@code queuedBytes[0]}.
     */
    private Mismatch compareWithQueue(StateHistorySegment.Located located, StateHistorySegment.Manifest manifest,
                                    long[] queuedBytes) throws Exception {
        if (!manifest.chain().equals(chain)) {
            return new Mismatch(0, "it belongs to another chain");
        }
        byte[] headerRoot = located.to() <= ledger.tipHeight()
                ? ledger.block(located.to()).map(AppBlock::stateRoot).orElse(null) : null;
        if (headerRoot == null || !Arrays.equals(headerRoot, manifest.stateRoot())) {
            return new Mismatch(located.to(), "its state root differs from this ledger's header root");
        }
        long count = located.to() - located.from() + 1;
        if (manifest.heights().size() != count) {
            return new Mismatch(0, "the manifest lists " + manifest.heights().size() + " heights, not " + count);
        }
        List<List<StateChangeRecordCodec.Entry>> rows = new ArrayList<>();
        for (long index = 0; index < count; index++) {
            rows.add(new ArrayList<>());
        }
        Mismatch[] problem = new Mismatch[1];
        StateHistoryParquet parquet = openParquet(located.directory());
        try {
            for (StateHistorySegment.FileEntry file : manifest.files()) {
                if (file.name().equals(StateHistorySegment.BLOCKS)) {
                    continue;
                }
                parquet.readChanges(file.name(), row -> {
                    if (problem[0] != null) {
                        return;
                    }
                    if (row.height() < located.from() || row.height() > located.to()) {
                        problem[0] = new Mismatch(0, "a row of height " + row.height() + " is outside the segment");
                        return;
                    }
                    List<StateChangeRecordCodec.Entry> height = rows.get((int) (row.height() - located.from()));
                    if (row.ordinal() != height.size()) {
                        problem[0] = new Mismatch(row.height(), "its rows are out of order");
                        return;
                    }
                    height.add(new StateChangeRecordCodec.Entry(row.key(), row.value()));
                });
            }
        } finally {
            closeParquet(parquet);
        }
        if (problem[0] != null) {
            return problem[0];
        }
        try (StateHistoryQueue.QueueSnapshot snapshot = queue.snapshot()) {
            snapshot.seek(located.from());
            for (long index = 0; index < count; index++) {
                long height = located.from() + index;
                Optional<StateHistoryQueue.QueuedRecord> record = snapshot.next(height);
                if (record.isEmpty()) {
                    return new Mismatch(height, "it is no longer queued");
                }
                queuedBytes[0] += record.get().bytes();
                byte[] fromRows = StateChangeRecordCodec.digest(rows.get((int) index));
                byte[] fromQueue = StateChangeRecordCodec.digest(StateChangeRecordCodec.decode(record.get().parts()));
                StateHistorySegment.HeightDigest listed = manifest.heights().get((int) index);
                if (!Arrays.equals(fromRows, fromQueue)) {
                    return new Mismatch(height, "its rows differ from its queued record");
                }
                if (listed.height() != height || !Arrays.equals(listed.digest(), fromQueue)) {
                    return new Mismatch(height, "the manifest's digest differs");
                }
            }
        }
        return null;
    }

    // ---- sealing (D4) -------------------------------------------------------------------------------------------

    private void seal() throws Exception {
        StateHistoryQueue.QueuedRange range = queue.oldestQueuedRange().orElseThrow();
        long from = range.from();
        long startedAt = System.nanoTime();
        Files.createDirectories(segmentsDir);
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
                StateHistorySegment.fsync(temporary.resolve(file));
            }
            StateHistorySegment.fsync(temporary.resolve(StateHistorySegment.MANIFEST));
            faults.at(Step.FILES_FSYNCED);
            StateHistorySegment.fsync(temporary);
            faults.at(Step.DIRECTORY_FSYNCED);
            Path target = segmentsDir.resolve(StateHistorySegment.directoryName(from, to, manifestBytes));
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            renamed = true;
            StateHistorySegment.Located located = StateHistorySegment.parseName(target).orElseThrow();
            List<Known> withNew = new ArrayList<>(segments);
            withNew.add(new Known(located, manifest, true));
            segments = List.copyOf(withNew);
            manifestCache.put(target.getFileName().toString(), manifest);
            faults.at(Step.RENAMED);
            StateHistorySegment.fsync(segmentsDir);
            faults.at(Step.SEGMENTS_FSYNCED);
            queue.deleteRange(from, to);
            faults.at(Step.RANGE_DELETED);
            queue.sealed(from, to, recordBytes);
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

    /** The manifests of the segments the sealer knows, ascending by range (tests). */
    List<StateHistorySegment.Manifest> manifests() {
        List<StateHistorySegment.Manifest> manifests = new ArrayList<>();
        for (Known known : segments) {
            manifests.add(known.manifest());
        }
        return manifests;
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
