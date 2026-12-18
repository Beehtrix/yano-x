package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.RocksIterator;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * The folder of the state history archive (ADR-076 D5, D6): one thread per runtime that folds snapshots from sealed
 * segments, never from the queue. At every multiple {@code S₂} of {@code snapshot-every-heights} it builds
 * {@code snapshot(S₂)} from the newest usable snapshot {@code S₁ < S₂} (or the empty trie at height 0 when the archive
 * starts at genesis) plus the write records {@code S₁+1..S₂}: the last write per key wins, deletes remove the key, and
 * the result is written ordered by key as canonical CBOR records {@code [key, value]} in ZSTD chunks (D4's codec).
 *
 * <p>The records are applied in height order into a scratch RocksDB (the net delta), whose keys are then merged in key
 * order with the base snapshot's state parts as they stream, one chunk read and one written at a time, so memory stays
 * bounded at any snapshot size (H6). Each height's per-block entry put (exactly one, a put of {@code blockKey(H)}:
 * D5's single-put check, made by the reader) is not merged: the entries {@code S₁+1..S₂} are written in height order as
 * new shared entry parts {@code entries/<from>-<to>-<sha>.zst}, and the new manifest lists the base's entry parts, by
 * path and SHA-256, after checking that each exists at its manifest size, then the new ones (r16). New entry parts go
 * through {@code entries/.tmp-…}, are decoded and checked, fsynced and renamed (a name already there with the same
 * SHA-256 is reused, one with other bytes is replaced), and {@code entries/} is fsynced before the snapshot is
 * published. The snapshot is written into {@code snapshots/.tmp-…}, each part is decoded and checked against its
 * identity, each file and that directory are fsynced, the directory is renamed to {@code <height>-<id>} and
 * {@code snapshots/} is fsynced, as segments are (D4). A fold in progress when the runtime stops is abandoned and
 * redone; its temporary directories are deleted at the next start, and the entry parts it renamed are reused.</p>
 *
 * <p>A base whose entry part is missing or of another size holds the fold, as a gap does: the part is rewritten from
 * the local segments of its heights when they are there and the result has the manifest's compressed SHA-256;
 * otherwise the status names it, for {@code appchain history import} to restore.</p>
 *
 * <p>Retention (D5, D7) runs on this thread too, so it never races a fold: every deletion of the archive happens
 * between folds. Local entry parts are never deleted (r16a). The newest {@code snapshot-keep} snapshots stay; an older one that was folded here is derived data
 * and is deleted, with or without a store, unless it is the newest verified snapshot, the snapshot below it, or the
 * base of a covered interval that does not start at genesis. A local sole copy (a segment, or a snapshot not folded
 * here) is deleted only when {@code storage.history.local-retention} allows it, it is not the newest segment, it
 * is not a segment newer than the newest verified snapshot, with the body archive (D11) it holds no height above the
 * body cursor, and then, checked last, every configured store's copy
 * reads back now equal to it, size and SHA-256 of every file ({@link StoreCopies}). Coverage for the pinned bases counts the segments the stores hold, so a segment that left the local
 * disk never turns the snapshot above it into a pinned base: the two rules use one view.</p>
 *
 * <p>Nothing here runs on, waits for, or holds a lock of the consensus, execution or commit paths (H1, H6): a
 * failure is logged, reported in the status ({@code DEGRADED}), and retried with backoff.</p>
 */
final class StateHistoryFolder implements AutoCloseable {
    static final long POLL_INTERVAL_MS = 30_000;
    static final long MAX_BACKOFF_MS = 300_000;
    static final String WORK = ".fold-work";
    /** Bytes the merge appends between stop and free-space checks. */
    static final long CHECK_BYTES = 8L * 1024 * 1024;

    /** The steps of a fold, for fault injection (tests). */
    enum Step {
        /** The net delta is in the scratch store; nothing is written yet. */
        DELTA_BUILT,
        /** The new entry parts have their names; {@code entries/} is not fsynced yet, the snapshot not written. */
        ENTRY_PARTS_RENAMED,
        /** Every part and the manifest are written into the temporary directory, none fsynced yet. */
        FILES_WRITTEN,
        /** The directory has its final name. */
        RENAMED
    }

    @FunctionalInterface
    interface Faults {
        Faults NONE = step -> { };

        void at(Step step) throws Exception;
    }

    /** What the configured stores hold (ADR-076 D7); the uploader provides it. */
    interface StoreCopies {
        StoreCopies NONE = new StoreCopies() {
            @Override
            public java.util.Collection<StateHistoryArchiveView.Segment> segments() {
                return List.of();
            }

            @Override
            public boolean listedInEveryStore(StateHistorySource.Kind kind, String name) {
                return false;
            }

            @Override
            public Optional<Problem> confirmEveryStore(StateHistorySource.Kind kind, String name,
                                                       List<CopyFile> files) {
                return Optional.of(Problem.differs("no store is configured"));
            }
        };

        /** Why a store check did not confirm: a copy that differs or is missing, or a store that did not answer. */
        record Problem(String reason, boolean storeUnavailable) {
            static Problem differs(String reason) {
                return new Problem(reason, false);
            }

            static Problem unavailable(String reason) {
                return new Problem(reason, true);
            }
        }

        /**
         * One file of a local object, as its manifest records it.
         *
         * @param entryPart whether it is a shared entry part ({@code entries/<name>}) rather than a file of the object
         */
        record CopyFile(String name, long bytes, String sha256, boolean entryPart) {
            CopyFile(String name, long bytes, String sha256) {
                this(name, bytes, sha256, false);
            }
        }

        /** The segments at least one store holds, for coverage. */
        java.util.Collection<StateHistoryArchiveView.Segment> segments();

        /**
         * Whether at least one store is configured and every one last reported the object, with its upload marker:
         * a cheap filter, never enough to delete.
         */
        boolean listedInEveryStore(StateHistorySource.Kind kind, String name);

        /**
         * Reads the object back from every store now and compares each file's size and SHA-256, and the manifest's,
         * with the local copy. Empty when every store holds an equal copy; otherwise why not.
         */
        Optional<Problem> confirmEveryStore(StateHistorySource.Kind kind, String name, List<CopyFile> files);
    }

    private final StateHistoryQueue queue;
    private final AppLedgerStore ledger;
    private final StateHistorySegment.ChainIdentity chain;
    private final StateHistorySettings settings;
    private final Path directory;
    private final Path snapshotsDir;
    private final Path entriesDir;
    private final LocalStateHistorySource source;
    private final LongSupplier clockMs;
    private final LongSupplier freeSpace;
    private final Faults faults;
    private final Logger log;
    private final Object wakeup = new Object();
    private final Path anchor;
    private volatile StateHistorySealer.Fsync fsync = StateHistorySealer.Fsync.DEFAULT;
    private volatile StoreCopies copies = StoreCopies.NONE;
    private volatile Thread thread;
    private volatile boolean stopping;
    private boolean started;
    private boolean anchorParentWarned;

    // Written by the folder thread only; read by status.
    private volatile String waiting;
    /** Why the fold in progress stopped for want of free space; set by the stop checks. */
    private volatile String spaceShortage;
    private volatile String foldFailure;
    private volatile long backoffMs;
    private volatile long folds;
    private volatile long deleted;
    private volatile long deletedSegments;
    private volatile long deletedSegmentBytes;
    private volatile long awaitingVerifySegments;
    private volatile long awaitingVerifyBytes;
    private volatile long heldByStoreCheck;
    private volatile String storeCheckFailure;
    /** The first store check failure of the running retention pass (folder thread only). */
    private String storeCheckFailurePass;
    /** A store did not answer in the running retention pass: no further object is checked until the next pass. */
    private boolean storeUnavailablePass;
    private volatile long lastFoldMillis;
    private volatile long lastFoldHeight;
    private volatile long lastFoldRows;
    private volatile long lastFoldDeltaRows;
    private volatile long lastFoldBytes;
    private volatile long lastFoldEntryParts;
    private volatile long lastFoldEntryPartBytes;
    private volatile long entryPartsRestored;
    /** An entry part a fold base references that is missing and was not rewritten: named in the status. */
    private volatile String entryPartMissing;
    private final AtomicReference<StateHistoryArchiveView.Snapshot> newest = new AtomicReference<>();
    /** Manifests parsed on earlier passes: a pass every 30 seconds parses only new ones. */
    private final StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
    private volatile int snapshotCount;

    StateHistoryFolder(StateHistoryQueue queue, AppLedgerStore ledger, StateHistorySegment.ChainIdentity chain,
                       StateHistorySettings settings, Path directory, LongSupplier clockMs, LongSupplier freeSpace,
                       Faults faults, Logger log) {
        this.queue = Objects.requireNonNull(queue, "queue");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.chain = Objects.requireNonNull(chain, "chain");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.snapshotsDir = directory.resolve(StateHistorySnapshot.SNAPSHOTS);
        this.entriesDir = directory.resolve(StateHistorySnapshot.ENTRIES);
        this.source = new LocalStateHistorySource(directory);
        this.anchor = firstExistingAncestor(directory.toAbsolutePath());
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.freeSpace = Objects.requireNonNull(freeSpace, "freeSpace");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** Starts the folder thread: daemon, below normal priority. */
    synchronized void start(String name) {
        if (thread != null) {
            throw new IllegalStateException("the state history folder is already running");
        }
        Thread worker = new Thread(this::loop, "app-chain-history-folder-" + name);
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        thread = worker;
        worker.start();
    }

    /**
     * One pass: temporary files are deleted once, then at most one fold is made when one is due, then retention. The
     * thread calls it every {@link #POLL_INTERVAL_MS}; tests call it directly. Throws what the pass failed with.
     */
    void runOnce() throws Exception {
        if (!started) {
            deleteTemporaryFiles();
            started = true;
        }
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(source, chain, manifests);
        observe(view);
        OptionalLong start = queue.start();
        if (start.isEmpty()) {
            waiting = "no height has been archived yet";
            return;
        }
        Optional<FoldPlan> plan = plan(view, start.getAsLong());
        if (plan.isPresent() && !stopping) {
            fold(view, plan.get());
            view = StateHistoryArchiveView.scan(source, chain, manifests);
            observe(view);
        }
        retain(view);
    }

    /** The fold that is due now, if any; otherwise {@link #waiting} says why not. */
    private Optional<FoldPlan> plan(StateHistoryArchiveView view, long start) throws Exception {
        long every = settings.snapshotEveryHeights();
        long newestAny = view.snapshots().stream().mapToLong(StateHistoryArchiveView.Snapshot::height).max()
                .orElse(0);
        long target = (newestAny / every + 1) * every;
        Optional<StateHistoryArchiveView.Snapshot> base = view.newestUsable(target - 1, List.of());
        long baseHeight;
        if (base.isPresent()) {
            baseHeight = base.get().height();
        } else if (start <= 1) {
            baseHeight = 0;
        } else {
            waiting = "no snapshot base: the archive starts at height " + start
                    + "; folds wait for an imported snapshot at or below height " + (start - 1);
            return Optional.empty();
        }
        StateHistoryArchiveView.Cover cover = view.cover(baseHeight, target);
        if (!cover.complete()) {
            waiting = cover.gapAt() > view.newestSealed()
                    ? "waiting for height " + target + " to be sealed"
                    : "height " + cover.gapAt() + " is in no present segment; the fold of height " + target
                    + " from height " + baseHeight + " waits for it";
            return Optional.empty();
        }
        List<StateHistorySnapshot.EntryPart> baseEntries = List.of();
        if (base.isPresent()) {
            // r16a: the base's entry parts are reused by reference, so each must exist at its manifest size first.
            baseEntries = StateHistoryArchiveView.entryParts(source, base.get().name(), baseHeight);
            StateHistoryArchiveView.checkEntryCover(base.get().name(), baseHeight, baseEntries);
            Optional<String> missing = missingEntryPart(view, base.get().name(), baseEntries);
            if (missing.isPresent()) {
                entryPartMissing = missing.get();
                waiting = missing.get() + "; the fold of height " + target + " waits for it";
                return Optional.empty();
            }
        }
        entryPartMissing = null;
        waiting = null;
        return Optional.of(new FoldPlan(base.orElse(null), baseHeight, target, cover.pieces(), baseEntries));
    }

    private record FoldPlan(StateHistoryArchiveView.Snapshot base, long baseHeight, long target,
                            List<StateHistoryArchiveView.Piece> pieces,
                            List<StateHistorySnapshot.EntryPart> baseEntries) {
    }

    /**
     * The first of {@code parts} (referenced by snapshot {@code owner}) that is not in {@code entries/} at its manifest
     * size and could not be rewritten from the local segments, described for the status; empty when all are there.
     */
    private Optional<String> missingEntryPart(StateHistoryArchiveView view, String owner,
                                              List<StateHistorySnapshot.EntryPart> parts) throws Exception {
        for (StateHistorySnapshot.EntryPart part : parts) {
            if (source.entrySize(part.name()) == part.bytes()) {
                continue;
            }
            String why = rewriteEntryPart(view, part);
            if (why != null) {
                return Optional.of("entry part " + part.path() + ", which snapshot " + owner + " references, is "
                        + "missing or of another size and " + why + "; restore it with appchain history import "
                        + "--from <store | dir>");
            }
        }
        return Optional.empty();
    }

    /**
     * Restores an entry part in place from the local segments of its heights (D5, r16a): their per-block entries are
     * written as one chunk, which must have the manifest's compressed SHA-256, then fsynced, renamed to its name
     * (replacing a damaged file) and {@code entries/} fsynced. {@code null} when restored; otherwise why not.
     */
    String rewriteEntryPart(StateHistoryArchiveView view, StateHistorySnapshot.EntryPart part) throws Exception {
        StateHistoryArchiveView.Cover cover = view.cover(part.from() - 1, part.to());
        if (!cover.complete()) {
            return "height " + cover.gapAt() + " is in no local segment to rewrite it from";
        }
        Files.createDirectories(entriesDir);
        Path temporary = entriesDir.resolve(StateHistorySnapshot.TEMP_PREFIX + "restore-" + System.nanoTime());
        Files.createDirectory(temporary);
        try {
            StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(temporary, StateHistorySnapshot.ENTRIES);
            StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(256);
            view.readHeights(cover.pieces(), settings.maxRecordBytes(), () -> stopping, (height, rows) -> {
                for (StateChangeRecordCodec.Entry row : rows) {
                    if (StateHistorySnapshot.isEntryKey(row.key())) {
                        StateHistoryChunks.encodeEntry(row.key(), row.value(), encoded);
                        writer.appendRecord(encoded.array(), encoded.length(), height);
                    }
                }
            });
            List<StateHistoryChunks.Chunk> chunks = writer.finish();
            if (chunks.size() != 1 || !chunks.getFirst().sha256().equals(part.sha256())) {
                return "rewriting it from the local segments does not give its SHA-256 (another compressor "
                        + "version?)";
            }
            StateHistoryChunks.checkWritten(temporary, chunks);
            Path written = temporary.resolve(chunks.getFirst().name());
            fsync.fsync(written);
            Files.move(written, entriesDir.resolve(part.name()), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            fsync.fsync(entriesDir);
            entryPartsRestored++;
            log.warn("State history: entry part {} was missing or damaged and is rewritten from the local segments",
                    part.path());
            return null;
        } finally {
            StateHistorySegment.deleteTree(temporary);
        }
    }

    // ---- folding (D5) -------------------------------------------------------------------------------------------

    private void fold(StateHistoryArchiveView view, FoldPlan plan) throws Exception {
        long startedAt = System.nanoTime();
        spaceShortage = null;
        if (lowOnSpace()) {
            throw new IOException(spaceShortage);
        }
        AppBlock block = ledger.block(plan.target()).orElseThrow(() ->
                new IllegalStateException("the ledger has no block at height " + plan.target()));
        Files.createDirectories(snapshotsDir);
        Path work = directory.resolve(WORK);
        StateHistorySegment.deleteTree(work);
        Path temporary = snapshotsDir.resolve(StateHistorySnapshot.TEMP_PREFIX + plan.target() + "-"
                + System.nanoTime());
        Files.createDirectory(temporary);
        Files.createDirectories(entriesDir);
        Path entriesTemporary = entriesDir.resolve(StateHistorySnapshot.TEMP_PREFIX + plan.target() + "-"
                + System.nanoTime());
        Files.createDirectory(entriesTemporary);
        boolean renamed = false;
        try {
            List<StateHistoryChunks.Chunk> parts;
            List<StateHistoryChunks.Chunk> entryChunks;
            long rows;
            long deltaRows;
            StateHistoryChunks.Writer entryWriter = new StateHistoryChunks.Writer(entriesTemporary,
                    StateHistorySnapshot.ENTRIES);
            StateHistoryChunks.RecordBuffer encodedEntry = new StateHistoryChunks.RecordBuffer(256);
            long[] entryHeights = {0};
            try (StateHistoryDelta delta = StateHistoryDelta.build(view, plan.pieces(), settings.maxRecordBytes(),
                    work.resolve("delta"), () -> stopping || lowOnSpace(), (height, key, value) -> {
                        // The reader checked it: the one put of blockKey(height). Written once, in height order.
                        StateHistoryChunks.encodeEntry(key, value, encodedEntry);
                        entryWriter.appendRecord(encodedEntry.array(), encodedEntry.length(), height);
                        entryHeights[0]++;
                    })) {
                faults.at(Step.DELTA_BUILT);
                deltaRows = delta.rows();
                if (entryHeights[0] != plan.target() - plan.baseHeight()) {
                    throw new IllegalStateException("the write records " + (plan.baseHeight() + 1) + ".."
                            + plan.target() + " gave " + entryHeights[0] + " per-block entries");
                }
                entryChunks = entryWriter.finish();
                StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(temporary, StateHistorySnapshot.PART);
                rows = merge(view, plan, writer, delta);
                parts = writer.finish();
                // The last part is written now: the snapshot is renamed in only with min-free still free.
                if (lowOnSpace()) {
                    throw new IOException(spaceShortage);
                }
            } catch (Exception stopped) {
                String shortage = spaceShortage;
                if (shortage != null && !stopping) {
                    throw new IOException(shortage, stopped);
                }
                throw stopped;
            } finally {
                StateHistorySegment.deleteTree(work);
            }
            List<StateHistorySnapshot.Part> entries = new ArrayList<>();
            long bytes = 0;
            for (StateHistoryChunks.Chunk part : parts) {
                bytes += part.bytes();
                entries.add(StateHistorySnapshot.Part.of(part));
            }
            // r16, r16a: the new entry parts get their names, then entries/ is fsynced, before the snapshot exists.
            List<StateHistorySnapshot.EntryPart> newEntryParts = installEntryParts(entriesTemporary, entryChunks);
            faults.at(Step.ENTRY_PARTS_RENAMED);
            syncArchiveDirectories(entriesDir);
            long entryBytes = newEntryParts.stream().mapToLong(StateHistorySnapshot.EntryPart::bytes).sum();
            List<StateHistorySnapshot.EntryPart> referenced = new ArrayList<>(plan.baseEntries());
            referenced.addAll(newEntryParts);
            StateHistorySnapshot.Base base = plan.base() == null ? StateHistorySnapshot.Base.EMPTY
                    : new StateHistorySnapshot.Base(plan.baseHeight(), StateHistorySnapshot.idOf(plan.base().name()));
            StateHistorySnapshot.Manifest manifest = new StateHistorySnapshot.Manifest(chain, plan.target(),
                    block.stateRoot(), base, rows, entries, referenced);
            byte[] manifestBytes = manifest.encode();
            writeFile(temporary.resolve(StateHistorySnapshot.MANIFEST), manifestBytes);
            faults.at(Step.FILES_WRITTEN);
            // D4, D5: every part is decoded and checked against its identity before the rename, as a seal's chunks.
            StateHistoryChunks.checkWritten(temporary, parts);
            for (StateHistorySnapshot.Part part : entries) {
                fsync.fsync(temporary.resolve(part.name()));
            }
            fsync.fsync(temporary.resolve(StateHistorySnapshot.MANIFEST));
            fsync.fsync(temporary);
            syncArchiveDirectories(snapshotsDir);
            Path target = snapshotsDir.resolve(StateHistorySnapshot.directoryName(plan.target(), manifestBytes));
            if (Files.exists(target)) {
                // A directory under the final name that the scan did not count (incomplete or unreadable):
                // replaced, or every pass would fold this height again.
                Path damaged = snapshotsDir.resolve(StateHistorySnapshot.TEMP_PREFIX + "deleted-"
                        + target.getFileName() + "-" + System.nanoTime());
                Files.move(target, damaged, StandardCopyOption.ATOMIC_MOVE);
                fsync.fsync(snapshotsDir);
                StateHistorySegment.deleteTree(damaged);
                log.warn("State history: snapshot {} was damaged and is replaced", target.getFileName());
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            renamed = true;
            faults.at(Step.RENAMED);
            fsync.fsync(snapshotsDir);
            folds++;
            lastFoldMillis = (System.nanoTime() - startedAt) / 1_000_000;
            lastFoldHeight = plan.target();
            lastFoldRows = rows;
            lastFoldDeltaRows = deltaRows;
            lastFoldBytes = bytes;
            lastFoldEntryParts = newEntryParts.size();
            lastFoldEntryPartBytes = entryBytes;
            log.info("State history: folded snapshot {} from height {} ({} state entries in {} compressed bytes, {} "
                            + "new entry part(s) of {} bytes, {} referenced, {} change rows) in {} ms",
                    target.getFileName(), plan.baseHeight(), rows, bytes, newEntryParts.size(), entryBytes,
                    referenced.size(), deltaRows, lastFoldMillis);
        } finally {
            try {
                StateHistorySegment.deleteTree(entriesTemporary);
                if (!renamed) {
                    StateHistorySegment.deleteTree(temporary);
                }
            } catch (IOException cleanup) {
                log.debug("State history: temporary directory {} left for the next start", temporary, cleanup);
            }
        }
    }

    /**
     * Gives each new entry part its name in {@code entries/} (r16): each is decoded and checked against its identity
     * and fsynced first. A name already there with the same SHA-256 is reused (a fold redone after an abandoned one);
     * one with other bytes is a damaged file and is replaced. {@code entries/} itself is fsynced by the caller.
     */
    private List<StateHistorySnapshot.EntryPart> installEntryParts(Path temporary,
                                                                   List<StateHistoryChunks.Chunk> chunks)
            throws IOException {
        StateHistoryChunks.checkWritten(temporary, chunks);
        List<StateHistorySnapshot.EntryPart> installed = new ArrayList<>();
        for (StateHistoryChunks.Chunk chunk : chunks) {
            StateHistorySnapshot.EntryPart part = StateHistorySnapshot.EntryPart.of(chunk);
            Path written = temporary.resolve(chunk.name());
            Path target = entriesDir.resolve(part.name());
            if (Files.isRegularFile(target) && Files.size(target) == part.bytes()
                    && StateHistorySegment.sha256Hex(target).equals(part.sha256())) {
                installed.add(part);
                continue;
            }
            fsync.fsync(written);
            if (Files.exists(target)) {
                log.warn("State history: entry part {} was damaged and is replaced", part.path());
            }
            Files.move(written, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            installed.add(part);
        }
        return installed;
    }

    /**
     * Streams the base snapshot's state-part entries (keys strictly ascending, none with the entry prefix) and the
     * delta's keys (the per-block entries routed out) together, in key order: a delta key replaces or deletes the base
     * entry; returns the number of entries written.
     */
    private long merge(StateHistoryArchiveView view, FoldPlan plan, StateHistoryChunks.Writer writer,
                       StateHistoryDelta delta) throws Exception {
        long[] written = {0};
        MergeChecks checks = new MergeChecks(writer);
        try (RocksIterator changes = delta.iterator()) {
            changes.seekToFirst();
            if (plan.base() != null) {
                view.readStateParts(plan.base(), settings.maxRecordBytes(), () -> stopping, (key, value) -> {
                    while (changes.isValid() && Arrays.compareUnsigned(changes.key(), key) < 0) {
                        written[0] += emitChange(changes, checks);
                        changes.next();
                    }
                    if (changes.isValid() && Arrays.equals(changes.key(), key)) {
                        written[0] += emitChange(changes, checks);
                        changes.next();
                    } else {
                        checks.append(key, value);
                        written[0]++;
                    }
                });
            }
            for (; changes.isValid(); changes.next()) {
                written[0] += emitChange(changes, checks);
            }
            changes.status();
        }
        return written[0];
    }

    /**
     * Appends the merged entries to the snapshot's chunks, with the merge's stop and free-space check: every 4096
     * entries and every {@link #CHECK_BYTES} appended.
     */
    private final class MergeChecks {
        private final StateHistoryChunks.Writer writer;
        private final StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(4096);
        private long entries;
        private long bytes;

        MergeChecks(StateHistoryChunks.Writer writer) {
            this.writer = writer;
        }

        void append(byte[] key, byte[] value) throws IOException, InterruptedException {
            StateHistoryChunks.encodeEntry(key, value, encoded);
            writer.appendEntry(encoded.array(), encoded.length());
            appended(key.length + value.length);
        }

        void appended(long entryBytes) throws InterruptedException {
            bytes += entryBytes;
            if ((++entries & 0xFFF) == 0 || bytes >= CHECK_BYTES) {
                bytes = 0;
                if (stopping || lowOnSpace()) {
                    throw new InterruptedException("stopping");
                }
            }
        }
    }

    private static int emitChange(RocksIterator change, MergeChecks checks) throws Exception {
        byte[] value = StateHistoryDelta.value(change.value());
        if (value == null) {
            checks.appended(0);
            return 0;
        }
        checks.append(change.key(), value);
        return 1;
    }

    // ---- retention (D5, D7) -------------------------------------------------------------------------------------

    /**
     * Retention (D5, D7), in one view of the archive: the local segments and snapshots plus the segments the stores
     * hold, so the pinned bases (rule 3) and the deletion of sole copies (rule 1) cannot disagree.
     *
     * <p>Snapshots kept: the newest {@code snapshot-keep} not marked bad; the newest verified one and its predecessor
     * (the base its manifest names, else the newest good snapshot strictly below it); and every pinned base, a good
     * snapshot the segments do not reach from the good snapshot below it (or from height 0). Any other snapshot folded
     * here is deleted (derived data), including one marked bad; a snapshot not folded here is a sole copy, deleted only
     * under {@link #soleCopyMayGo}, and a bad one is left for the operator.</p>
     *
     * <p>Segments: a local segment is deleted only when it is not the newest, its newest height is at or below the
     * newest verified snapshot (rule 2), and {@link #soleCopyMayGo} holds. One held back by rule 2 alone counts as
     * awaiting {@code appchain history verify} in the status.</p>
     */
    private void retain(StateHistoryArchiveView view) throws IOException {
        StoreCopies stores = copies;
        StateHistoryArchiveView covering = view.withSegments(stores.segments());
        List<StateHistoryArchiveView.Snapshot> snapshots = view.snapshots();
        List<StateHistoryArchiveView.Snapshot> good = snapshots.stream().filter(snapshot -> !snapshot.bad()).toList();
        Set<String> keep = new HashSet<>();
        // The first good snapshot after each gap: the segments do not reach it from the good snapshot below (or from
        // height 0), so it is where the covered interval above the gap starts.
        long previousHeight = 0;
        for (StateHistoryArchiveView.Snapshot snapshot : good) {
            if (!covering.cover(previousHeight, snapshot.height()).complete()) {
                keep.add(snapshot.name());
            }
            previousHeight = snapshot.height();
        }
        for (int index = Math.max(0, good.size() - settings.snapshotKeep()); index < good.size(); index++) {
            keep.add(good.get(index).name());
        }
        Optional<StateHistoryArchiveView.Snapshot> newestVerified = good.stream()
                .filter(StateHistoryArchiveView.Snapshot::verified).reduce((older, newer) -> newer);
        newestVerified.ifPresent(verified -> {
            keep.add(verified.name());
            predecessor(good, verified).ifPresent(below -> keep.add(below.name()));
        });
        long tip = ledger.tipHeight();
        long now = clockMs.getAsLong();
        boolean changed = false;
        long held = 0;
        storeCheckFailurePass = null;
        storeUnavailablePass = false;
        for (StateHistoryArchiveView.Snapshot snapshot : snapshots) {
            if (stopping) {
                break;
            }
            if (keep.contains(snapshot.name())) {
                continue;
            }
            if (!snapshot.manifest().folded()) {
                // A sole copy: the cheap conditions first, then every store's copy read back now.
                if (snapshot.bad() || !retentionAllows(snapshot.height(), tip, now)
                        || !stores.listedInEveryStore(StateHistorySource.Kind.SNAPSHOT, snapshot.name())) {
                    continue;
                }
                // D7: each store alone must serve it, its referenced entry parts included (read from its manifest).
                List<StoreCopies.CopyFile> files = new ArrayList<>(snapshot.manifest().parts().stream()
                        .map(part -> new StoreCopies.CopyFile(part.name(), part.bytes(), part.sha256())).toList());
                List<StateHistorySnapshot.EntryPart> referenced;
                try {
                    referenced = view.entryParts(snapshot);
                } catch (StateHistoryRefusal unreadable) {
                    held++;
                    continue;
                }
                referenced.forEach(part -> files.add(new StoreCopies.CopyFile(part.name(), part.bytes(),
                        part.sha256(), true)));
                if (!confirmed(stores, StateHistorySource.Kind.SNAPSHOT, snapshot.name(), files)) {
                    held++;
                    continue;
                }
            }
            delete(StateHistorySource.Kind.SNAPSHOT, snapshot.name());
            source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, snapshot.name());
            source.unmark(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, snapshot.name());
            deleted++;
            changed = true;
            log.info("State history: snapshot {} {} and was deleted", snapshot.name(),
                    snapshot.bad() ? "is marked bad" : snapshot.manifest().folded() ? "is beyond snapshot-keep"
                            : "is held by every store");
        }
        long verifiedHeight = newestVerified.map(StateHistoryArchiveView.Snapshot::height).orElse(-1L);
        long newestSegment = view.newestSealed();
        long awaiting = 0;
        long awaitingBytes = 0;
        for (StateHistoryArchiveView.Segment segment : view.segments()) {
            if (stopping) {
                break;
            }
            // The newest manifest stays (H5, D7): the start checks compare it with the ledger. Rule 4 (D11): with the
            // body archive, a segment with heights above the body cursor stays, whatever the stores hold.
            if (segment.to() >= newestSegment || settings.archiveBodies() && segment.to() > ledger.pruneCursor()
                    || !retentionAllows(segment.to(), tip, now)
                    || !stores.listedInEveryStore(StateHistorySource.Kind.SEGMENT, segment.name())) {
                continue;
            }
            long bytes = segment.files().stream().mapToLong(StateHistorySegment.FileEntry::bytes).sum();
            if (segment.to() > verifiedHeight) {
                // Rule 2, before any store is read: newer than the newest verified snapshot. Only appchain history
                // verify moves it.
                awaiting++;
                awaitingBytes += bytes;
                continue;
            }
            List<StoreCopies.CopyFile> files = segment.files().stream()
                    .map(file -> new StoreCopies.CopyFile(file.name(), file.bytes(), file.sha256())).toList();
            if (!confirmed(stores, StateHistorySource.Kind.SEGMENT, segment.name(), files)) {
                held++;
                continue;
            }
            delete(StateHistorySource.Kind.SEGMENT, segment.name());
            deletedSegments++;
            deletedSegmentBytes += bytes;
            changed = true;
            log.info("State history: segment {} reads back equal from every store and was deleted locally",
                    segment.name());
        }
        awaitingVerifySegments = awaiting;
        awaitingVerifyBytes = awaitingBytes;
        heldByStoreCheck = held;
        storeCheckFailure = storeCheckFailurePass;
        if (changed) {
            observe(StateHistoryArchiveView.scan(source, chain, manifests));
        }
    }

    /** Whether {@code local-retention} lets a local sole copy whose newest height is {@code height} go. */
    private boolean retentionAllows(long height, long tip, long now) {
        StateHistorySettings.LocalRetention retention = settings.upload().localRetention();
        if (retention.kind() == StateHistorySettings.LocalRetention.Kind.ALL) {
            return false;
        }
        long blockTime = retention.kind() == StateHistorySettings.LocalRetention.Kind.AGE
                ? ledger.block(height).map(AppBlock::timestamp).orElse(-1L) : -1;
        return retention.allows(height, tip, blockTime, now);
    }

    /**
     * Rule 1 at delete time (ADR-076 r15c): every store's copy is read back now and must equal the local one. A
     * failure keeps the local copy and is reported; after a store that did not answer, the rest of the pass keeps
     * every local copy without asking the stores again.
     */
    private boolean confirmed(StoreCopies stores, StateHistorySource.Kind kind, String name,
                              List<StoreCopies.CopyFile> files) {
        if (storeUnavailablePass) {
            // A store failed earlier in this pass: waiting out its timeout for every eligible object would only
            // delay folds. The local copies stay; the next pass checks again.
            return false;
        }
        Optional<StoreCopies.Problem> problem = stores.confirmEveryStore(kind, name, files);
        if (problem.isEmpty()) {
            return true;
        }
        storeUnavailablePass = problem.get().storeUnavailable();
        String reason = kind.directory() + "/" + name + " stays locally: " + problem.get().reason();
        if (!reason.equals(storeCheckFailure)) {
            log.warn("State history: {}", reason);
        }
        if (storeCheckFailurePass == null) {
            storeCheckFailurePass = reason;
        }
        return false;
    }

    /** Renames the object out of sight first, so a stop mid-delete never leaves a partial object under its name. */
    private void delete(StateHistorySource.Kind kind, String name) throws IOException {
        Path path = source.object(kind, name);
        Path parent = path.getParent();
        Path doomed = parent.resolve(StateHistorySnapshot.TEMP_PREFIX + "deleted-" + name);
        Files.move(path, doomed, StandardCopyOption.ATOMIC_MOVE);
        fsync.fsync(parent);
        StateHistorySegment.deleteTree(doomed);
    }

    /** The snapshot {@code verified} was folded from, else the newest good snapshot strictly below it. */
    private static Optional<StateHistoryArchiveView.Snapshot> predecessor(
            List<StateHistoryArchiveView.Snapshot> good, StateHistoryArchiveView.Snapshot verified) {
        StateHistorySnapshot.Base base = verified.manifest().base();
        if (base != null && base.height() > 0) {
            Optional<StateHistoryArchiveView.Snapshot> named = good.stream()
                    .filter(snapshot -> snapshot.height() == base.height()
                            && StateHistorySnapshot.idOf(snapshot.name()).equals(base.id()))
                    .findFirst();
            if (named.isPresent()) {
                return named;
            }
        }
        return good.stream().filter(snapshot -> snapshot.height() < verified.height())
                .reduce((older, newer) -> newer);
    }

    // ---- status and lifecycle (D6) ------------------------------------------------------------------------------

    private void observe(StateHistoryArchiveView view) {
        List<StateHistoryArchiveView.Snapshot> snapshots = view.snapshots();
        newest.set(snapshots.isEmpty() ? null : snapshots.getLast());
        snapshotCount = snapshots.size();
    }

    /**
     * The folder's part of {@code storage.history}: the newest snapshot, whether it is verified, the snapshot count,
     * the last fold, why no fold is due, and a fold failure, which makes an {@code OK} or {@code LAGGING} archive
     * {@code DEGRADED}.
     */
    void addStatus(Map<String, Object> status) {
        StateHistoryArchiveView.Snapshot snapshot = newest.get();
        status.put("newestSnapshotHeight", snapshot == null ? 0L : snapshot.height());
        status.put("newestSnapshotVerified", snapshot != null && snapshot.verified() && !snapshot.bad());
        if (snapshot != null && snapshot.bad()) {
            status.put("newestSnapshotBad", true);
        }
        status.put("snapshots", snapshotCount);
        status.put("snapshotEveryHeights", settings.snapshotEveryHeights());
        status.put("folds", folds);
        status.put("lastFoldHeight", lastFoldHeight);
        status.put("lastFoldMillis", lastFoldMillis);
        status.put("lastFoldEntries", lastFoldRows);
        status.put("lastFoldChangeRows", lastFoldDeltaRows);
        status.put("lastFoldBytes", lastFoldBytes);
        status.put("lastFoldEntryParts", lastFoldEntryParts);
        status.put("lastFoldEntryPartBytes", lastFoldEntryPartBytes);
        status.put("newestSnapshotEntryParts", snapshot == null ? 0 : snapshot.manifest().entryPartCount());
        status.put("newestSnapshotEntryPartBytes", snapshot == null ? 0L : snapshot.manifest().entryPartBytes());
        status.put("entryPartsRestored", entryPartsRestored);
        status.put("deletedSnapshots", deleted);
        status.put("localRetention", settings.upload().localRetention().describe());
        status.put("deletedSegments", deletedSegments);
        status.put("deletedSegmentBytes", deletedSegmentBytes);
        status.put("awaitingVerifySegments", awaitingVerifySegments);
        status.put("awaitingVerifyBytes", awaitingVerifyBytes);
        status.put("heldByStoreCheck", heldByStoreCheck);
        String checkFailure = storeCheckFailure;
        if (checkFailure != null) {
            // A store's copy that does not read back equal: the local copy stays, and the store needs attention.
            status.put("storeCheckFailure", checkFailure);
            Object state = status.get("state");
            if ("OK".equals(state) || "LAGGING".equals(state)) {
                status.put("state", "DEGRADED");
            }
        }
        String reason = waiting;
        if (reason != null) {
            status.put("foldWaiting", reason);
        }
        String missingPart = entryPartMissing;
        if (missingPart != null) {
            // A shared entry part the next fold needs: the archive is DEGRADED until it is restored.
            status.put("entryPartMissing", missingPart);
            Object state = status.get("state");
            if ("OK".equals(state) || "LAGGING".equals(state)) {
                status.put("state", "DEGRADED");
            }
        }
        String failure = foldFailure;
        if (failure != null) {
            status.put("foldFailure", failure);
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

    /** Stops the thread, abandoning a fold in progress, and waits for it; before the ledger closes (D6). */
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
            worker.interrupt();
            try {
                worker.join(10_000);
            } catch (InterruptedException wait) {
                interrupted = true;
            }
            if (worker.isAlive()) {
                log.warn("State history folder still stopping; the ledger closes after it");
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
                if (foldFailure != null) {
                    log.info("State history folder recovered");
                }
                foldFailure = null;
                backoffMs = 0;
            } catch (Throwable failure) {
                LifecycleFailures.rethrowIfProcessFatal(failure);
                if (stopping) {
                    break;
                }
                backoffMs = Math.min(MAX_BACKOFF_MS, Math.max(POLL_INTERVAL_MS, backoffMs * 2));
                waitMs = backoffMs;
                foldFailure = StateHistoryArchiveView.describe(failure);
                log.warn("State history folder failed; retrying in {} ms (errorType={})", backoffMs,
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

    /**
     * Whether the archive volume's usable space is below {@code min-free-mb} (the threshold capture keeps on the
     * ledger volume); records why in {@link #spaceShortage}. A fold writes a scratch delta and a whole snapshot.
     */
    private boolean lowOnSpace() {
        long free = freeSpace.getAsLong();
        if (free >= settings.minFreeBytes()) {
            return false;
        }
        spaceShortage = "the archive volume has " + free + " bytes usable, below storage.history.min-free-mb ("
                + settings.minFreeBytes() + " bytes); the fold is abandoned and retried";
        return true;
    }

    /** The usable space of the volume holding {@code directory} (or its first existing ancestor). */
    static long usableSpace(Path directory) {
        Path existing = directory.toAbsolutePath();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        try {
            return existing == null ? 0 : Files.getFileStore(existing).getUsableSpace();
        } catch (IOException unknown) {
            return 0;
        }
    }

    private void deleteTemporaryFiles() throws IOException {
        StateHistorySegment.deleteTree(directory.resolve(WORK));
        for (Path parent : List.of(snapshotsDir, entriesDir)) {
            if (!Files.isDirectory(parent)) {
                continue;
            }
            try (var entries = Files.list(parent)) {
                for (Path entry : (Iterable<Path>) entries::iterator) {
                    if (entry.getFileName().toString().startsWith(StateHistorySnapshot.TEMP_PREFIX)) {
                        StateHistorySegment.deleteTree(entry);
                    }
                }
            }
        }
    }

    /**
     * Fsyncs every directory from {@code from} ({@code snapshots/} or {@code entries/}) up to the archive's first
     * pre-existing ancestor, as seals do.
     */
    private void syncArchiveDirectories(Path from) throws IOException {
        for (Path path = from.toAbsolutePath(); path != null; path = path.getParent()) {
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
                        above, anchor, StateHistoryArchiveView.describe(failure));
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

    private static void writeFile(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
    }

    /** What the configured stores hold, for retention (the uploader; none without stores). */
    void storeCopies(StoreCopies stores) {
        this.copies = Objects.requireNonNull(stores, "stores");
    }

    /** Observes every fsync the folder makes (tests). */
    void fsyncForTesting(StateHistorySealer.Fsync observer) {
        this.fsync = Objects.requireNonNull(observer, "observer");
    }

    Path snapshotsDirectory() {
        return snapshotsDir;
    }

    String entryPartMissing() {
        return entryPartMissing;
    }

    String waiting() {
        return waiting;
    }

    String foldFailure() {
        return foldFailure;
    }
}
