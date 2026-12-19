package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.Slice;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The capture side of the state history archive (ADR-076 D3, D6): the durable queue of write records in the column
 * family {@code app_state_changes}, its admission bound, the skip notes that explain uncaptured heights, and the
 * coverage of {@code [history/start, tip]} computed from the queued heights.
 *
 * <p>Only the winning commit of the runtime's own ledger stages a record, into the block's synced batch
 * ({@link #stage}); the record is durable exactly when the block is. Nothing here reads the queue's values on the
 * commit path: admission reads the exact byte counter and the last free-space sample, which a small daemon timer of
 * its own refreshes once a second. A height that is not captured gets a skip note ({@code app_meta}
 * {@code history/skipped/<from>} → {@code to} and a reason) in the same batch, and the commit proceeds (H1).</p>
 *
 * <p>Coverage is computed, not stored: a height from {@code history/start} to the tip is covered if it is queued or in
 * a sealed segment that is present (the sealer adds those, {@link SealedCoverage}); any other height is a gap, which
 * its skip note, if any, explains.</p>
 */
final class StateHistoryQueue implements AutoCloseable {
    static final byte[] KEY_START = "history/start".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SKIP_PREFIX = "history/skipped/".getBytes(StandardCharsets.US_ASCII);
    /** A free-space sample older than this counts as low space. */
    static final long SAMPLE_MAX_AGE_MS = 5_000;
    static final long SAMPLE_INTERVAL_MS = 1_000;
    /** Gap ranges reported in the status, oldest first. */
    static final int STATUS_MAX_GAPS = 100;

    /** Why a height was not captured; the skip note's reason. */
    enum SkipReason {
        QUEUE_FULL("queue-full"),
        LOW_FREE_SPACE("low-free-space"),
        FREE_SPACE_UNKNOWN("free-space-sample-stale"),
        RECORD_TOO_LARGE("record-too-large"),
        ENCODING_FAILED("encoding-failed"),
        NO_WRITE_RECORD("no-write-record"),
        INTERNAL("internal"),
        /** Queued, then dropped by the operator because its write record could not be read. */
        DROPPED_UNREADABLE("dropped-unreadable");

        final String wire;

        SkipReason(String wire) {
            this.wire = wire;
        }
    }

    /** Heights held in present sealed segments (ADR-076 D4, D6); the sealer provides it. */
    @FunctionalInterface
    interface SealedCoverage {
        SealedCoverage NONE = () -> List.of();

        /** Inclusive {@code [from, to]} height ranges, in any order, possibly overlapping. */
        List<long[]> ranges();
    }

    /** A skip note: heights {@code from..to} were not captured, for {@code reason}. */
    record SkipNote(long from, long to, String reason) {
    }

    /** What one commit staged; applied to memory once the batch is durable, or checked if the commit failed. */
    static final class Ticket {
        private final long height;
        private boolean startWritten;
        private long recordBytes = -1;
        private SkipNote note;
        private boolean settled;

        private Ticket(long height) {
            this.height = height;
        }

        long height() {
            return height;
        }

        boolean captured() {
            return recordBytes >= 0;
        }

        long recordBytes() {
            return recordBytes;
        }

        SkipNote note() {
            return note;
        }
    }

    private record FreeSpace(long bytes, long sampledAtMs) {
    }

    private final RocksDB db;
    private final ColumnFamilyHandle queueCf;
    private final ColumnFamilyHandle metaCf;
    private final StateHistorySettings settings;
    private final LongSupplier freeSpaceProbe;
    private final LongSupplier clockMs;
    private final Logger log;
    /** Serializes {@link #dropUnreadable} calls; not the queue's monitor, which commits take. */
    private final Object dropLock = new Object();
    private final ScheduledExecutorService sampler;
    private volatile FreeSpace freeSpace;
    private volatile SealedCoverage sealed = SealedCoverage.NONE;

    /**
     * A run of consecutive queued heights with its record bytes and the time its oldest height joined memory (at
     * commit, or at start for heights queued before it); the sealer's thresholds read them (ADR-076 D4).
     */
    record QueuedRange(long from, long to, long bytes, long firstQueuedMs) {
        long heights() {
            return to - from + 1;
        }
    }

    // Guarded by this.
    private long queuedBytes;
    private final TreeMap<Long, QueuedRange> queued = new TreeMap<>();
    /** The height of a commit staged and not yet settled, else 0; coverage is not judged at or above it. */
    private long unsettled;
    private long start;
    private SkipNote openNote;
    private SkipReason suspended;
    private String lastError;
    private long captured;
    private long skipped;
    private long lastRecordBytes;
    private long lastStageNanos;
    private long stageNanosTotal;

    /**
     * Opens the queue over the ledger's column families and rebuilds its memory from them: the byte counter and the
     * queued heights from the queue's keys (one step per part, values not copied), the start and the newest skip note
     * from {@code app_meta}. With {@code timer} the free space is sampled now and then once a second on a daemon thread.
     */
    StateHistoryQueue(RocksDB db, ColumnFamilyHandle queueCf, ColumnFamilyHandle metaCf, StateHistorySettings settings,
                      LongSupplier freeSpaceProbe, LongSupplier clockMs, boolean timer, String name, Logger log) {
        this.db = Objects.requireNonNull(db, "db");
        this.queueCf = Objects.requireNonNull(queueCf, "queueCf");
        this.metaCf = Objects.requireNonNull(metaCf, "metaCf");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.freeSpaceProbe = Objects.requireNonNull(freeSpaceProbe, "freeSpaceProbe");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.log = Objects.requireNonNull(log, "log");
        rebuild();
        sampleFreeSpace();
        if (timer) {
            this.sampler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "app-chain-history-space-" + name);
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
            sampler.scheduleWithFixedDelay(this::sampleFreeSpace, SAMPLE_INTERVAL_MS, SAMPLE_INTERVAL_MS,
                    TimeUnit.MILLISECONDS);
        } else {
            this.sampler = null;
        }
    }

    /** The usable space of the volume holding {@code path}. */
    static LongSupplier volumeFreeSpace(Path path) {
        return () -> {
            try {
                return Files.getFileStore(path).getUsableSpace();
            } catch (IOException failure) {
                throw new IllegalStateException("free space of " + path + " unreadable", failure);
            }
        };
    }

    /** Takes one free-space sample; a failed read leaves the last sample, which then goes stale. */
    void sampleFreeSpace() {
        try {
            freeSpace = new FreeSpace(freeSpaceProbe.getAsLong(), clockMs.getAsLong());
        } catch (RuntimeException failure) {
            log.debug("State history free-space sample failed", failure);
        }
    }

    /** The sealer's present segments, for coverage (ADR-076 M1b). */
    void sealedCoverage(SealedCoverage coverage) {
        this.sealed = Objects.requireNonNull(coverage, "coverage");
    }

    /**
     * Stages height {@code height}'s write record into the block's batch, or a skip note when it is not admitted or
     * cannot be encoded; writes {@code history/start} in the batch of the first block committed with capture on.
     * Never throws for an archive reason: an internal failure rolls the batch back to where it was and stages the
     * start, if not yet written, and a skip note with reason {@code internal}. It throws only when that rollback
     * fails, since the batch's content is then unknown.
     *
     * @param writes the winning candidate's write set, or {@code null} when it has none to give
     */
    synchronized Ticket stage(WriteBatch batch, long height, StateChangeRecordCodec.Writes writes) {
        long startedAt = System.nanoTime();
        Ticket ticket = new Ticket(height);
        if (unsettled == 0 || height < unsettled) {
            unsettled = height;
        }
        batch.setSavePoint();
        try {
            if (start == 0) {
                batch.put(metaCf, KEY_START, u64(height));
                ticket.startWritten = true;
            }
            SkipReason skip;
            StateChangeRecordCodec.Size size = null;
            if (writes == null) {
                skip = SkipReason.NO_WRITE_RECORD;
            } else {
                size = StateChangeRecordCodec.measure(writes);
                skip = admit(size.bytes());
            }
            if (skip == null) {
                skip = encode(batch, height, writes, size);
            }
            if (skip == null) {
                ticket.recordBytes = size.bytes();
                queuedBytes += size.bytes();
                lastRecordBytes = size.bytes();
            } else {
                ticket.note = openOrExtend(height, skip);
                batch.put(metaCf, skipKey(ticket.note.from()), skipValue(ticket.note));
            }
            batch.popSavePoint();
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            rollback(batch, failure);
            if (ticket.captured()) {
                queuedBytes -= ticket.recordBytes;
            }
            ticket.startWritten = false;
            ticket.recordBytes = -1;
            ticket.note = null;
            lastError = "stage at height " + height + ": " + describe(failure);
            log.warn("State history: height {} not captured (errorType={})", height,
                    failure.getClass().getName(), failure);
            noteInternal(batch, ticket);
        } finally {
            lastStageNanos = System.nanoTime() - startedAt;
            stageNanosTotal += lastStageNanos;
        }
        return ticket;
    }

    /** The batch {@code ticket} was staged into is durable: the height joins memory. */
    synchronized void durable(Ticket ticket) {
        if (ticket.settled) {
            return;
        }
        settle(ticket);
        if (ticket.startWritten) {
            start = ticket.height;
        }
        if (ticket.captured()) {
            addQueued(ticket.height, ticket.recordBytes, clockMs.getAsLong());
            captured++;
        } else {
            skipped++;
        }
        if (ticket.note != null) {
            openNote = ticket.note;
        }
    }

    /**
     * The commit {@code ticket} belongs to failed after it was staged. The batch is atomic, so whether it landed is
     * read back from one key it wrote; if it did not, the record's bytes are uncharged.
     */
    synchronized void commitFailed(Ticket ticket) {
        if (ticket.settled) {
            return;
        }
        boolean landed;
        try {
            landed = landed(ticket);
        } catch (RocksDBException failure) {
            // Unknown: keep the charge (the counter is only an admission bound) and leave the memory as it was.
            lastError = "commit at height " + ticket.height + " unreadable after a failure: " + describe(failure);
            settle(ticket);
            return;
        }
        if (landed) {
            durable(ticket);
            return;
        }
        settle(ticket);
        if (ticket.captured()) {
            queuedBytes -= ticket.recordBytes;
        }
    }

    /**
     * A sealed range left the queue (ADR-076 D4, M1b): its heights leave the queued ranges and its bytes the counter.
     * Called after the range's {@code DeleteRange} is durable. Heights above it keep their range's age.
     */
    synchronized void sealed(long from, long to, long bytes) {
        sealed(from, to, bytes, -1);
    }

    /**
     * As {@link #sealed(long, long, long)}; when {@code remainderQueuedSinceMs} is not negative, the heights above the
     * range start a new age from it. The sealer passes its seal's start when the seal took every height its range
     * held at that start: the heights left were committed during the seal and are not yet due. A seal cut by a height or
     * byte cap passes {@code -1}, so the backlog keeps its age and drains.
     */
    synchronized void sealed(long from, long to, long bytes, long remainderQueuedSinceMs) {
        if (from > to || bytes < 0) {
            throw new IllegalArgumentException("sealed range [" + from + ", " + to + "] of " + bytes + " bytes");
        }
        queuedBytes = Math.max(0, queuedBytes - bytes);
        removeQueued(from, to, bytes, remainderQueuedSinceMs);
    }

    /**
     * Heights {@code [from, to]} are no longer in the column family (their segment is durable and their
     * {@code DeleteRange} landed) but are still in memory: they leave memory with the bytes memory attributes to them.
     */
    synchronized void forget(long from, long to) {
        long bytes = 0;
        Map.Entry<Long, QueuedRange> first = queued.floorEntry(from);
        for (QueuedRange range : queued.subMap(first != null ? first.getKey() : from, true, to, true).values()) {
            long overlap = Math.min(to, range.to()) - Math.max(from, range.from()) + 1;
            if (overlap > 0) {
                bytes += range.bytes() * overlap / range.heights();
            }
        }
        queuedBytes = Math.max(0, queuedBytes - bytes);
        removeQueued(from, to, bytes, -1);
    }

    /**
     * The operator's repair of a damaged queue: drops the queued heights {@code [from, to]}, which the sealer can never
     * seal, so it seals the rest. Refused unless every height of the range is queued and its write record cannot be
     * read: its own parts, point-read until one is absent or its read reports corruption, are none or do not decode
     * whole. A readable record is never dropped, whatever its neighbours hold. Drops run one at a time. One synced
     * batch deletes the range and writes a skip note {@code dropped-unreadable} for it, so the heights become a gap
     * that the status reports ({@code DEGRADED}) until {@code appchain history import} fills it.
     *
     * @return the skip note written
     * @throws IllegalArgumentException if the range is empty or not all queued
     * @throws IllegalStateException    if a height of the range is readable
     */
    SkipNote dropUnreadable(long from, long to) throws RocksDBException {
        synchronized (dropLock) { // one drop at a time: each checks, deletes and notes its range whole
            return dropUnreadableLocked(from, to);
        }
    }

    private SkipNote dropUnreadableLocked(long from, long to) throws RocksDBException {
        if (from < 1 || to < from) {
            throw new IllegalArgumentException("a range of heights from <= to, from >= 1, is required");
        }
        if (!allQueued(from, to)) {
            throw new IllegalArgumentException("heights " + from + ".." + to + " are not all queued; only queued "
                    + "heights are dropped");
        }
        long bytes;
        org.rocksdb.Snapshot snapshot = db.getSnapshot();
        try (ReadOptions read = new ReadOptions().setSnapshot(snapshot)) {
            for (long height = from; height <= to; height++) {
                if (readable(read, height)) {
                    throw new IllegalStateException("the write record of height " + height + " reads; only heights "
                            + "whose record cannot be read are dropped");
                }
            }
            bytes = storedBytes(snapshot, from, to);
        } finally {
            db.releaseSnapshot(snapshot);
        }
        SkipNote note = new SkipNote(from, to, SkipReason.DROPPED_UNREADABLE.wire);
        try (WriteBatch batch = new WriteBatch();
             org.rocksdb.WriteOptions options = new org.rocksdb.WriteOptions().setSync(true)) {
            batch.deleteRange(queueCf, StateChangeRecordCodec.key(from, 0), StateChangeRecordCodec.key(to + 1, 0));
            batch.put(metaCf, skipKey(from), skipValue(note));
            db.write(options, batch);
        }
        // The counter is an admission bound: it loses exactly the bytes deleted, or nothing when they could not be
        // measured (it then stays above the bytes held until a restart recounts them, never below).
        sealed(from, to, Math.max(0, bytes));
        log.warn("State history: dropped the unreadable queued heights {}..{}; they are a gap until "
                + "'appchain history import' fills it", from, to);
        return note;
    }

    /** The value bytes the queue holds for heights {@code [from, to]} in {@code snapshot}; {@code -1} if unreadable. */
    private long storedBytes(org.rocksdb.Snapshot snapshot, long from, long to) throws RocksDBException {
        byte[] noCopy = new byte[0];
        long bytes = 0;
        try (Slice bound = new Slice(StateChangeRecordCodec.key(to + 1, 0));
             ReadOptions options = new ReadOptions().setSnapshot(snapshot).setIterateUpperBound(bound);
             RocksIterator iterator = db.newIterator(queueCf, options)) {
            for (iterator.seek(StateChangeRecordCodec.key(from, 0)); iterator.isValid(); iterator.next()) {
                bytes += iterator.value(noCopy);
            }
            iterator.status();
            return bytes;
        } catch (RocksDBException failure) {
            if (failure.getStatus() == null || failure.getStatus().getCode() != org.rocksdb.Status.Code.Corruption) {
                throw failure;
            }
            return -1;
        }
    }

    /**
     * Whether {@code height}'s record reads and decodes: its own parts are point-read ({@code 0, 1, ...}) until one
     * is absent or its lookup reports corruption, and what was read must decode whole. A lookup past the last part can
     * land in a neighbour's damaged block; that corruption is not the record's. Any other read error is thrown.
     */
    private boolean readable(ReadOptions read, long height) throws RocksDBException {
        List<byte[]> parts = new ArrayList<>();
        try {
            byte[] part;
            while ((part = db.get(queueCf, read, StateChangeRecordCodec.key(height, parts.size()))) != null) {
                parts.add(part);
            }
        } catch (RocksDBException failure) {
            if (failure.getStatus() == null || failure.getStatus().getCode() != org.rocksdb.Status.Code.Corruption) {
                throw failure;
            }
        }
        if (parts.isEmpty()) {
            return false;
        }
        try {
            StateChangeRecordCodec.decode(parts);
            return true;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /** Flushes the queue's memtable to a table file (tests: damage on disk). */
    void flushForTesting() throws RocksDBException {
        try (org.rocksdb.FlushOptions options = new org.rocksdb.FlushOptions().setWaitForFlush(true)) {
            db.flush(options, queueCf);
        }
    }

    /** Damages one part of a queued record in place, its first byte inverted (tests: a damaged queue). */
    void damagePartForTesting(long height, int part) throws RocksDBException {
        byte[] key = StateChangeRecordCodec.key(height, part);
        byte[] value = db.get(queueCf, key);
        value[0] = (byte) ~value[0];
        db.put(queueCf, key, value);
    }

    /** Deletes one part of a queued record without touching memory (tests: a damaged queue). */
    void deletePartForTesting(long height, int part) throws RocksDBException {
        db.delete(queueCf, StateChangeRecordCodec.key(height, part));
    }

    /** The oldest run of queued heights, if any. */
    synchronized java.util.Optional<QueuedRange> oldestQueuedRange() {
        Map.Entry<Long, QueuedRange> first = queued.firstEntry();
        return first == null ? java.util.Optional.empty() : java.util.Optional.of(first.getValue());
    }

    /** Whether every height of {@code [from, to]} is queued. */
    synchronized boolean allQueued(long from, long to) {
        Map.Entry<Long, QueuedRange> range = queued.floorEntry(from);
        return range != null && range.getValue().to() >= to;
    }

    /**
     * Opens a consistent read of the queue (one RocksDB snapshot) for the sealer; the caller closes it. Reads only,
     * off the commit path.
     */
    QueueSnapshot snapshot() {
        return new QueueSnapshot();
    }

    /**
     * Deletes the sealed range {@code [from, to]} from the queue with one synced {@code DeleteRange} (ADR-076 D4); the
     * caller then lowers the counter with {@link #sealed}. Called only after the segment holding the range is durable
     * under its final name (H2).
     */
    void deleteRange(long from, long to) throws RocksDBException {
        try (org.rocksdb.WriteOptions options = new org.rocksdb.WriteOptions().setSync(true)) {
            db.deleteRange(queueCf, options, StateChangeRecordCodec.key(from, 0), StateChangeRecordCodec.key(to + 1, 0));
        }
    }

    /**
     * Reclaims the space of a deleted range (ADR-076 D3): {@code DeleteFilesInRange} and a non-exclusive
     * {@code CompactRange} limited to it. On the sealer's thread, after {@link #deleteRange}.
     */
    void compactSealedRange(long from, long to) throws RocksDBException {
        byte[] begin = StateChangeRecordCodec.key(from, 0);
        byte[] end = StateChangeRecordCodec.key(to + 1, 0);
        db.deleteFilesInRanges(queueCf, List.of(begin, end), false);
        try (org.rocksdb.CompactRangeOptions options = new org.rocksdb.CompactRangeOptions()
                .setExclusiveManualCompaction(false)) {
            db.compactRange(queueCf, begin, end, options);
        }
    }

    /** One queued height's record, read under a {@link QueueSnapshot}. */
    record QueuedRecord(long height, List<byte[]> parts, long bytes) {
    }

    /**
     * A read of the queue under one RocksDB snapshot: records are returned height by height, ascending, from a
     * starting height; reading stops at the first height that is not queued in the snapshot.
     */
    final class QueueSnapshot implements AutoCloseable {
        private final org.rocksdb.Snapshot snapshot;
        private final ReadOptions options;
        private RocksIterator iterator;

        private QueueSnapshot() {
            this.snapshot = db.getSnapshot();
            this.options = new ReadOptions().setSnapshot(snapshot);
        }

        /** Positions the read at height {@code height}. */
        void seek(long height) {
            if (iterator == null) {
                iterator = db.newIterator(queueCf, options);
            }
            iterator.seek(StateChangeRecordCodec.key(height, 0));
        }

        /** The record of {@code height} if it is the next one queued in the snapshot; otherwise empty. */
        java.util.Optional<QueuedRecord> next(long height) throws RocksDBException {
            List<byte[]> parts = new ArrayList<>();
            long bytes = 0;
            while (iterator.isValid()) {
                byte[] key = iterator.key();
                if (StateChangeRecordCodec.height(key) != height) {
                    break;
                }
                if (StateChangeRecordCodec.part(key) != parts.size()) {
                    throw new IllegalStateException("the write record of height " + height + " lacks part "
                            + parts.size());
                }
                byte[] value = iterator.value();
                parts.add(value);
                bytes += value.length;
                iterator.next();
            }
            iterator.status();
            return parts.isEmpty() ? java.util.Optional.empty()
                    : java.util.Optional.of(new QueuedRecord(height, parts, bytes));
        }

        /** The record of {@code height} in the snapshot, wherever the read is positioned. */
        java.util.Optional<QueuedRecord> read(long height) throws RocksDBException {
            seek(height);
            return next(height);
        }

        @Override
        public void close() {
            if (iterator != null) {
                iterator.close();
            }
            options.close();
            db.releaseSnapshot(snapshot);
        }
    }

    /** Records an archive error for the status's {@code lastError} (the sealer's, ADR-076 D4). */
    synchronized void recordError(String message) {
        lastError = Objects.requireNonNull(message, "message");
    }

    synchronized long queuedBytes() {
        return queuedBytes;
    }

    synchronized OptionalLong start() {
        return start == 0 ? OptionalLong.empty() : OptionalLong.of(start);
    }

    synchronized boolean suspended() {
        return suspended != null;
    }

    /** The queued heights as inclusive {@code [from, to]} ranges, ascending. */
    synchronized List<long[]> queuedRanges() {
        List<long[]> ranges = new ArrayList<>(queued.size());
        queued.values().forEach(range -> ranges.add(new long[]{range.from(), range.to()}));
        return ranges;
    }

    /**
     * The gaps of {@code [history/start, tip]}: heights neither queued nor in a present sealed segment, as inclusive
     * ranges, ascending. Empty before the start is written. A height whose commit is staged and not yet settled (its
     * batch may be durable while memory has not caught up) is not judged: the range ends below it.
     */
    List<long[]> gaps(long tipHeight) {
        long from;
        long tip;
        List<long[]> covered;
        synchronized (this) {
            tip = unsettled == 0 ? tipHeight : Math.min(tipHeight, unsettled - 1);
            if (start == 0 || tip < start) {
                return List.of();
            }
            from = start;
            covered = queuedRanges();
        }
        covered = new ArrayList<>(covered);
        covered.addAll(sealed.ranges());
        covered.sort((a, b) -> Long.compare(a[0], b[0]));
        List<long[]> gaps = new ArrayList<>();
        long next = from;
        for (long[] range : covered) {
            if (range[1] < next) {
                continue;
            }
            if (range[0] > next) {
                gaps.add(new long[]{next, Math.min(range[0] - 1, tip)});
            }
            next = Math.max(next, range[1] + 1);
            if (next > tip) {
                break;
            }
        }
        if (next <= tip) {
            gaps.add(new long[]{next, tip});
        }
        gaps.removeIf(gap -> gap[0] > tip);
        return gaps;
    }

    /** The skip notes that overlap {@code [from, to]}, ascending; read from {@code app_meta}, off the commit path. */
    List<SkipNote> skipNotes(long from, long to) throws RocksDBException {
        List<SkipNote> notes = new ArrayList<>();
        byte[] upper = Arrays.copyOf(SKIP_PREFIX, SKIP_PREFIX.length + 8);
        ByteBuffer.wrap(upper, SKIP_PREFIX.length, 8).putLong(to == Long.MAX_VALUE ? to : to + 1);
        try (Slice bound = new Slice(upper);
             ReadOptions options = new ReadOptions().setIterateUpperBound(bound);
             RocksIterator iterator = db.newIterator(metaCf, options)) {
            // Notes do not overlap, so only the newest one starting at or below from can reach into the range.
            iterator.seekForPrev(skipKey(from));
            if (!iterator.isValid() || !startsWith(iterator.key(), SKIP_PREFIX)) {
                iterator.seek(SKIP_PREFIX);
            }
            while (iterator.isValid()) {
                SkipNote note = decodeNote(iterator.key(), iterator.value());
                if (note != null && note.to() >= from) {
                    notes.add(note);
                }
                iterator.next();
            }
            iterator.status();
        }
        return notes;
    }

    /**
     * {@code storage.history} of the node's status (ADR-076 D6): state, start, queue bytes and heights, whether capture
     * is suspended, the gaps of {@code [start, tip]} with their skip notes, and the last error. Off the commit path.
     */
    Map<String, Object> status(long tip) {
        Map<String, Object> status = new LinkedHashMap<>();
        List<long[]> gaps = gaps(tip);
        synchronized (this) {
            status.put("state", gaps.isEmpty() && suspended == null ? "OK" : "DEGRADED");
            status.put("start", start);
            status.put("queueBytes", queuedBytes);
            status.put("queueMaxBytes", settings.queueMaxBytes());
            long heights = 0;
            for (QueuedRange range : queued.values()) {
                heights += range.heights();
            }
            status.put("queueHeights", heights);
            status.put("queueFrom", queued.isEmpty() ? 0 : queued.firstKey());
            status.put("queueTo", queued.isEmpty() ? 0 : queued.lastEntry().getValue().to());
            status.put("captureSuspended", suspended != null);
            if (suspended != null) {
                status.put("suspendedReason", suspended.wire);
            }
            FreeSpace sample = freeSpace;
            status.put("freeSpaceBytes", sample == null ? -1 : sample.bytes());
            status.put("freeSpaceSampleAgeMs", sample == null ? -1 : clockMs.getAsLong() - sample.sampledAtMs());
            status.put("captured", captured);
            status.put("skipped", skipped);
            status.put("lastRecordBytes", lastRecordBytes);
            status.put("lastStageNanos", lastStageNanos);
            status.put("stageNanos", stageNanosTotal);
            if (lastError != null) {
                status.put("lastError", lastError);
            }
        }
        List<Map<String, Object>> reported = new ArrayList<>();
        long gapHeights = 0;
        for (long[] gap : gaps) {
            gapHeights += gap[1] - gap[0] + 1;
            if (reported.size() >= STATUS_MAX_GAPS) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("from", gap[0]);
            entry.put("to", gap[1]);
            List<Map<String, Object>> notes = new ArrayList<>();
            try {
                for (SkipNote note : skipNotes(gap[0], gap[1])) {
                    notes.add(Map.of("from", note.from(), "to", note.to(), "reason", note.reason()));
                }
            } catch (RocksDBException failure) {
                entry.put("skipNotesError", describe(failure));
            }
            entry.put("skipNotes", notes);
            reported.add(entry);
        }
        status.put("gapCount", gaps.size());
        status.put("gapHeights", gapHeights);
        status.put("gaps", reported);
        if (gaps.size() > STATUS_MAX_GAPS) {
            status.put("gapsTruncated", true);
        }
        return status;
    }

    /** Stops the free-space timer and waits for it; called before the ledger closes. */
    @Override
    public void close() {
        if (sampler != null) {
            sampler.shutdownNow();
            try {
                sampler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * D3 admission for a record of {@code size} bytes: {@code null} to capture, else why not. A record above
     * {@code max-record-mb} is skipped on its own; a full queue, low or unknown free space suspends capture until the
     * queue is below half its bound and the free space above the threshold plus 25 % (hysteresis).
     */
    private SkipReason admit(long size) {
        if (size > settings.maxRecordBytes()) {
            return SkipReason.RECORD_TOO_LARGE;
        }
        OptionalLong free = freshFreeSpace();
        if (suspended != null) {
            boolean resume = queuedBytes < settings.queueMaxBytes() / 2 && free.isPresent()
                    && free.getAsLong() > settings.minFreeBytes() + settings.minFreeBytes() / 4;
            if (!resume) {
                return suspended;
            }
            log.info("State history capture resumed (queueBytes={}, freeBytes={})", queuedBytes, free.getAsLong());
            suspended = null;
        }
        SkipReason reason = null;
        if (queuedBytes + size > settings.queueMaxBytes()) {
            reason = SkipReason.QUEUE_FULL;
        } else if (free.isEmpty()) {
            reason = SkipReason.FREE_SPACE_UNKNOWN;
        } else if (free.getAsLong() < settings.minFreeBytes() + size) {
            reason = SkipReason.LOW_FREE_SPACE;
        }
        if (reason != null) {
            suspended = reason;
            log.warn("State history capture suspended: {} (queueBytes={}, recordBytes={}, freeBytes={})",
                    reason.wire, queuedBytes, size, free.isPresent() ? free.getAsLong() : -1);
        }
        return reason;
    }

    private OptionalLong freshFreeSpace() {
        FreeSpace sample = freeSpace;
        if (sample == null || clockMs.getAsLong() - sample.sampledAtMs() > SAMPLE_MAX_AGE_MS) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(sample.bytes());
    }

    /**
     * Encodes the record part by part after a save point; on failure the batch is rolled back to it, so no partial
     * record remains, and the height is skipped.
     */
    private SkipReason encode(WriteBatch batch, long height, StateChangeRecordCodec.Writes writes,
                              StateChangeRecordCodec.Size size) {
        batch.setSavePoint();
        try {
            StateChangeRecordCodec.encode(writes, size, (part, bytes, length) -> batch.put(queueCf,
                    StateChangeRecordCodec.key(height, part),
                    length == bytes.length ? bytes : Arrays.copyOf(bytes, length)));
            batch.popSavePoint();
            return null;
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            rollback(batch, failure);
            lastError = "encode at height " + height + ": " + describe(failure);
            log.warn("State history: write record of height {} ({} bytes) not encoded (errorType={})", height,
                    size.bytes(),
                    failure.getClass().getName(), failure);
            return SkipReason.ENCODING_FAILED;
        }
    }

    /**
     * After an internal failure rolled the batch back: stages the start, if not yet written, and a skip note with
     * reason {@code internal}, so the height is explained. If that fails too, the batch is rolled back again and the
     * height is left without a note.
     */
    private void noteInternal(WriteBatch batch, Ticket ticket) {
        batch.setSavePoint();
        try {
            if (start == 0) {
                batch.put(metaCf, KEY_START, u64(ticket.height));
                ticket.startWritten = true;
            }
            ticket.note = openOrExtend(ticket.height, SkipReason.INTERNAL);
            batch.put(metaCf, skipKey(ticket.note.from()), skipValue(ticket.note));
            batch.popSavePoint();
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            rollback(batch, failure);
            ticket.startWritten = false;
            ticket.note = null;
            log.warn("State history: skip note of height {} not staged (errorType={})", ticket.height,
                    failure.getClass().getName(), failure);
        }
    }

    private void settle(Ticket ticket) {
        ticket.settled = true;
        if (unsettled == ticket.height) {
            unsettled = 0;
        }
    }

    private SkipNote openOrExtend(long height, SkipReason reason) {
        SkipNote open = openNote;
        if (open != null && open.to() == height - 1 && open.reason().equals(reason.wire)) {
            return new SkipNote(open.from(), height, reason.wire);
        }
        return new SkipNote(height, height, reason.wire);
    }

    private boolean landed(Ticket ticket) throws RocksDBException {
        if (ticket.captured()) {
            return db.get(queueCf, StateChangeRecordCodec.key(ticket.height, 0)) != null;
        }
        if (ticket.note != null) {
            byte[] stored = db.get(metaCf, skipKey(ticket.note.from()));
            return stored != null && Arrays.equals(stored, skipValue(ticket.note));
        }
        if (ticket.startWritten) {
            byte[] stored = db.get(metaCf, KEY_START);
            return stored != null && ByteBuffer.wrap(stored).getLong() == ticket.height;
        }
        return false;
    }

    private void rollback(WriteBatch batch, Throwable failure) {
        try {
            batch.rollbackToSavePoint();
        } catch (RocksDBException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            throw new IllegalStateException("state history: write batch rollback failed", failure);
        }
    }

    private void rebuild() {
        long bytes = 0;
        byte[] noCopy = new byte[0];
        long now = clockMs.getAsLong();
        try (RocksIterator iterator = db.newIterator(queueCf)) {
            long height = -1;
            long heightBytes = 0;
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 12) {
                    throw new IllegalStateException("app_state_changes holds a key of " + key.length + " bytes");
                }
                long size = iterator.value(noCopy);
                bytes += size;
                long keyHeight = StateChangeRecordCodec.height(key);
                if (keyHeight != height) {
                    if (height >= 0) {
                        addQueued(height, heightBytes, now);
                    }
                    height = keyHeight;
                    heightBytes = 0;
                }
                heightBytes += size;
            }
            iterator.status();
            if (height >= 0) {
                addQueued(height, heightBytes, now);
            }
            byte[] startBytes = db.get(metaCf, KEY_START);
            start = startBytes == null ? 0 : ByteBuffer.wrap(startBytes).getLong();
            openNote = newestNote();
        } catch (RocksDBException failure) {
            throw new IllegalStateException("state history queue unreadable", failure);
        }
        queuedBytes = bytes;
    }

    private SkipNote newestNote() {
        byte[] upper = Arrays.copyOf(SKIP_PREFIX, SKIP_PREFIX.length + 9);
        Arrays.fill(upper, SKIP_PREFIX.length, upper.length, (byte) 0xFF);
        try (RocksIterator iterator = db.newIterator(metaCf)) {
            iterator.seekForPrev(upper);
            if (iterator.isValid() && startsWith(iterator.key(), SKIP_PREFIX)) {
                return decodeNote(iterator.key(), iterator.value());
            }
            return null;
        }
    }

    private void addQueued(long height, long bytes, long nowMs) {
        Map.Entry<Long, QueuedRange> below = queued.floorEntry(height);
        if (below != null && below.getValue().to() >= height) {
            return;
        }
        long from = height;
        long to = height;
        long total = bytes;
        long first = nowMs;
        if (below != null && below.getValue().to() == height - 1) {
            from = below.getKey();
            total += below.getValue().bytes();
            first = Math.min(first, below.getValue().firstQueuedMs());
        }
        QueuedRange next = queued.get(height + 1);
        if (next != null) {
            queued.remove(height + 1);
            to = next.to();
            total += next.bytes();
            first = Math.min(first, next.firstQueuedMs());
        }
        queued.put(from, new QueuedRange(from, to, total, first));
    }

    /**
     * Removes {@code [from, to]} holding {@code bytes} from the queued ranges. A range cut in two keeps its remaining
     * bytes split by height count; the per-range bytes only drive the sealer's size threshold.
     */
    private void removeQueued(long from, long to, long bytes, long remainderQueuedSinceMs) {
        Map.Entry<Long, QueuedRange> first = queued.floorEntry(from);
        List<QueuedRange> overlapping = new ArrayList<>(queued.subMap(
                first != null ? first.getKey() : from, true, to, true).values());
        long remainingBytes = bytes;
        for (QueuedRange range : overlapping) {
            if (range.to() < from) {
                continue;
            }
            queued.remove(range.from());
            long cutFrom = Math.max(from, range.from());
            long cutTo = Math.min(to, range.to());
            long kept = range.heights() - (cutTo - cutFrom + 1);
            long keptBytes = Math.max(0, range.bytes() - Math.min(range.bytes(), remainingBytes));
            remainingBytes = Math.max(0, remainingBytes - range.bytes());
            long below = cutFrom - range.from();
            if (below > 0) {
                long share = kept == 0 ? 0 : keptBytes * below / kept;
                queued.put(range.from(), new QueuedRange(range.from(), cutFrom - 1, share, range.firstQueuedMs()));
                keptBytes -= share;
            }
            if (range.to() > cutTo) {
                queued.put(cutTo + 1, new QueuedRange(cutTo + 1, range.to(), keptBytes,
                        remainderQueuedSinceMs >= 0 ? remainderQueuedSinceMs : range.firstQueuedMs()));
            }
        }
    }

    static byte[] skipKey(long from) {
        return ByteBuffer.allocate(SKIP_PREFIX.length + 8).put(SKIP_PREFIX).putLong(from).array();
    }

    private static byte[] skipValue(SkipNote note) {
        byte[] reason = note.reason().getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(8 + reason.length).putLong(note.to()).put(reason).array();
    }

    private static SkipNote decodeNote(byte[] key, byte[] value) {
        if (key.length != SKIP_PREFIX.length + 8 || value.length < 8) {
            return null;
        }
        long from = ByteBuffer.wrap(key, SKIP_PREFIX.length, 8).getLong();
        long to = ByteBuffer.wrap(value, 0, 8).getLong();
        return new SkipNote(from, to, new String(value, 8, value.length - 8, StandardCharsets.UTF_8));
    }

    private static boolean startsWith(byte[] key, byte[] prefix) {
        return key.length >= prefix.length && Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static byte[] u64(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    private static String describe(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }
}
