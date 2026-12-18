package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * One reading of an archive (ADR-076 D4, D5): the present segments and snapshots of one chain, and the plan of which
 * segment each height is read from. A segment or snapshot counts only when its manifest matches its name, names this
 * chain, and each of its own files is there at its manifest size; anything else is listed in {@link #problems()} and
 * ignored (a snapshot whose manifest is readable but whose state part is missing is also listed in
 * {@link #incompleteSnapshots()}). Overlapping segments are allowed; each height is read from one of them.
 *
 * <p>A scan keeps a small summary per snapshot, never its entry-part list (H6, r16a): the shared entry parts a snapshot
 * references are read from its manifest when the snapshot is used ({@link #entryParts}), and checked there, by the
 * reader, by the fold and by {@code verify}.</p>
 */
final class StateHistoryArchiveView {
    /**
     * A present segment of this chain: only what reading it needs. The manifest's per-height digests are dropped at
     * scan, so a view's size does not grow with the heights an archive holds (H6).
     */
    record Segment(String name, long from, long to, long rows, List<StateHistorySegment.FileEntry> files) {
        Segment {
            files = List.copyOf(files);
        }

        /** Whether the segment has a body part (ADR-076 D11). */
        boolean hasBodies() {
            return StateHistorySegment.hasBodies(files);
        }

        /** Its body chunks (ADR-076 D11), in manifest order. */
        List<StateHistorySegment.FileEntry> bodyFiles() {
            return files.stream().filter(StateHistorySegment.FileEntry::bodies).toList();
        }
    }

    /**
     * A present snapshot of this chain, with its local markers. Its manifest is a
     * {@link StateHistorySnapshot.Manifest#summary() summary}: no entry-part list (H6).
     */
    record Snapshot(String name, StateHistorySnapshot.Manifest manifest, boolean bad, boolean verified) {
        long height() {
            return manifest.height();
        }
    }

    /** A snapshot of this chain whose manifest is readable but one of whose own files is missing or of another size. */
    record IncompleteSnapshot(String name, long height, String missing) {
    }

    /** A segment of this archive named for heights {@code from..to} that is left out: incomplete or unreadable. */
    record LeftOutSegment(String name, long from, long to, String reason) {
    }

    /** The heights {@code from..to} read from one segment. */
    record Piece(Segment segment, long from, long to) {
    }

    /** The pieces of a range; {@code gapAt} is the first height no segment holds, or {@code -1} when none. */
    record Cover(List<Piece> pieces, long gapAt) {
        boolean complete() {
            return gapAt < 0;
        }
    }

    /** Receives one height's rows in key order; an empty list for a height that wrote nothing. */
    @FunctionalInterface
    interface HeightSink {
        void accept(long height, List<StateChangeRecordCodec.Entry> rows) throws Exception;
    }

    private final StateHistorySource source;
    private final List<Segment> segments;
    private final List<Snapshot> snapshots;
    private final List<String> problems;
    private final List<IncompleteSnapshot> incomplete;
    private final List<String> preM8;
    private final List<LeftOutSegment> leftOut;

    private StateHistoryArchiveView(StateHistorySource source, List<Segment> segments, List<Snapshot> snapshots,
                                    List<String> problems, List<IncompleteSnapshot> incomplete, List<String> preM8,
                                    List<LeftOutSegment> leftOut) {
        this.source = source;
        this.segments = List.copyOf(segments);
        this.snapshots = List.copyOf(snapshots);
        this.problems = List.copyOf(problems);
        this.incomplete = List.copyOf(incomplete);
        this.preM8 = List.copyOf(preM8);
        this.leftOut = List.copyOf(leftOut);
    }

    /**
     * The parsed manifests of earlier scans, by directory name, so a scan parses only what is new. Only immutable
     * parsed data of this chain is kept: a manifest that cannot be read or names another chain is read again on the
     * next scan, an entry whose directory is gone is dropped, and presence, file sizes and snapshot markers are read
     * fresh on every scan. Each entry keeps its manifest's length: a manifest whose size changed (deleted, truncated,
     * rewritten) is read and checked again.
     */
    static final class Manifests {
        private Map<String, Cached<Segment>> segments = new HashMap<>();
        private Map<String, Cached<StateHistorySnapshot.Manifest>> snapshots = new HashMap<>();
        private final AtomicLong parses = new AtomicLong();

        /** Manifests parsed so far (tests). */
        long parses() {
            return parses.get();
        }

        /** A parsed manifest and the length of the file it was parsed from. */
        private record Cached<T>(T value, long manifestBytes) {
        }

        /** The cached entry of {@code name} if its manifest still has the length it was parsed at. */
        private static <T> T current(Map<String, Cached<T>> cache, StateHistorySource source,
                                     StateHistorySource.Kind kind, String name) throws IOException {
            Cached<T> cached = cache.get(name);
            if (cached == null || source.size(kind, name, StateHistorySegment.MANIFEST) != cached.manifestBytes()) {
                return null;
            }
            return cached.value();
        }
    }

    /** Reads every manifest of {@code source} and keeps what is present and of {@code chain}. */
    static StateHistoryArchiveView scan(StateHistorySource source, StateHistorySegment.ChainIdentity chain)
            throws IOException {
        return scan(source, chain, new Manifests());
    }

    /** As {@link #scan(StateHistorySource, StateHistorySegment.ChainIdentity)}, parsing only what {@code known} lacks. */
    static StateHistoryArchiveView scan(StateHistorySource source, StateHistorySegment.ChainIdentity chain,
                                        Manifests known) throws IOException {
        List<Segment> segments = new ArrayList<>();
        List<Snapshot> snapshots = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        List<IncompleteSnapshot> incomplete = new ArrayList<>();
        List<String> preM8 = new ArrayList<>();
        List<LeftOutSegment> leftOut = new ArrayList<>();
        synchronized (known) {
            Map<String, Manifests.Cached<Segment>> segmentsSeen = new HashMap<>();
            for (String name : source.names(StateHistorySource.Kind.SEGMENT)) {
                if (StateHistorySegment.parseName(name).isEmpty()) {
                    continue;
                }
                try {
                    Segment segment = Manifests.current(known.segments, source, StateHistorySource.Kind.SEGMENT,
                            name);
                    long manifestBytes;
                    if (segment == null) {
                        known.parses.incrementAndGet();
                        byte[] bytes = source.manifest(StateHistorySource.Kind.SEGMENT, name);
                        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(name, bytes);
                        if (!manifest.chain().equals(chain)) {
                            problems.add("segment " + name + " belongs to chain " + manifest.chain().chainId());
                            continue;
                        }
                        segment = new Segment(name, manifest.from(), manifest.to(), manifest.rows(),
                                manifest.files());
                        manifestBytes = bytes.length;
                    } else {
                        manifestBytes = known.segments.get(name).manifestBytes();
                    }
                    segmentsSeen.put(name, new Manifests.Cached<>(segment, manifestBytes));
                    if (missing(source, StateHistorySource.Kind.SEGMENT, name,
                            segment.files().stream().map(StateHistorySegment.FileEntry::name).toList(),
                            segment.files().stream().map(StateHistorySegment.FileEntry::bytes).toList()) == null) {
                        segments.add(segment);
                    } else {
                        problems.add("segment " + name + " is incomplete");
                        leftOut.add(leftOut(name, "a file is missing or of another size than its manifest lists"));
                    }
                } catch (IOException | RuntimeException unreadable) {
                    problems.add("segment " + name + " is unreadable: " + unreadable.getMessage());
                    leftOut.add(leftOut(name, "it is unreadable: " + unreadable.getMessage()));
                }
            }
            Map<String, Manifests.Cached<StateHistorySnapshot.Manifest>> snapshotsSeen = new HashMap<>();
            for (String name : source.names(StateHistorySource.Kind.SNAPSHOT)) {
                if (StateHistorySnapshot.parseName(name).isEmpty()) {
                    continue;
                }
                try {
                    StateHistorySnapshot.Manifest manifest = Manifests.current(known.snapshots, source,
                            StateHistorySource.Kind.SNAPSHOT, name);
                    long manifestBytes;
                    if (manifest == null) {
                        known.parses.incrementAndGet();
                        byte[] bytes = source.manifest(StateHistorySource.Kind.SNAPSHOT, name);
                        // The summary only: the entry-part list grows with the height and is not kept (H6).
                        manifest = StateHistorySnapshot.readManifest(name, bytes).summary();
                        if (!manifest.chain().equals(chain)) {
                            problems.add("snapshot " + name + " belongs to chain " + manifest.chain().chainId());
                            continue;
                        }
                        manifestBytes = bytes.length;
                    } else {
                        manifestBytes = known.snapshots.get(name).manifestBytes();
                    }
                    snapshotsSeen.put(name, new Manifests.Cached<>(manifest, manifestBytes));
                    String missing = missing(source, StateHistorySource.Kind.SNAPSHOT, name,
                            manifest.parts().stream().map(StateHistorySnapshot.Part::name).toList(),
                            manifest.parts().stream().map(StateHistorySnapshot.Part::bytes).toList());
                    if (missing == null) {
                        snapshots.add(new Snapshot(name, manifest,
                                source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, name),
                                source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, name)));
                    } else {
                        problems.add("snapshot " + name + " is incomplete");
                        incomplete.add(new IncompleteSnapshot(name, manifest.height(), missing));
                    }
                } catch (StateHistorySnapshot.PreM8Manifest old) {
                    problems.add("snapshot " + name + " is refused: " + old.getMessage());
                    preM8.add(name);
                } catch (IOException | RuntimeException unreadable) {
                    problems.add("snapshot " + name + " is unreadable: " + unreadable.getMessage());
                }
            }
            known.segments = segmentsSeen;
            known.snapshots = snapshotsSeen;
        }
        segments.sort(Comparator.comparingLong(Segment::from).thenComparingLong(Segment::to)
                .thenComparing(Segment::name));
        snapshots.sort(Comparator.comparingLong(Snapshot::height).thenComparing(Snapshot::name));
        incomplete.sort(Comparator.comparingLong(IncompleteSnapshot::height).thenComparing(IncompleteSnapshot::name));
        return new StateHistoryArchiveView(source, segments, snapshots, problems, incomplete, preM8, leftOut);
    }

    private static LeftOutSegment leftOut(String name, String reason) {
        long[] range = StateHistorySegment.parseName(name).orElseThrow();
        return new LeftOutSegment(name, range[0], range[1], reason);
    }

    /** A view of these segments alone, sorted as a scan sorts them (tests). */
    static StateHistoryArchiveView ofSegments(StateHistorySource source, List<Segment> segments) {
        List<Segment> sorted = new ArrayList<>(segments);
        sorted.sort(Comparator.comparingLong(Segment::from).thenComparingLong(Segment::to)
                .thenComparing(Segment::name));
        return new StateHistoryArchiveView(source, sorted, List.of(), List.of(), List.of(), List.of(), List.of());
    }

    /**
     * This view with {@code extra} segments added (by name; a segment it has already is kept), for coverage only: the
     * added segments are those a store holds, which are read from the store, not from this view's source.
     */
    StateHistoryArchiveView withSegments(java.util.Collection<Segment> extra) {
        Map<String, Segment> byName = new java.util.LinkedHashMap<>();
        segments.forEach(segment -> byName.put(segment.name(), segment));
        extra.forEach(segment -> byName.putIfAbsent(segment.name(), segment));
        List<Segment> sorted = new ArrayList<>(byName.values());
        sorted.sort(Comparator.comparingLong(Segment::from).thenComparingLong(Segment::to)
                .thenComparing(Segment::name));
        return new StateHistoryArchiveView(source, sorted, snapshots, problems, incomplete, preM8, leftOut);
    }

    /** The first of {@code files} that is absent or of another size than listed; {@code null} when all are there. */
    private static String missing(StateHistorySource source, StateHistorySource.Kind kind, String name,
                                  List<String> files, List<Long> sizes) throws IOException {
        for (int index = 0; index < files.size(); index++) {
            if (source.size(kind, name, files.get(index)) != sizes.get(index)) {
                return files.get(index);
            }
        }
        return null;
    }

    StateHistorySource source() {
        return source;
    }

    List<Segment> segments() {
        return segments;
    }

    List<Snapshot> snapshots() {
        return snapshots;
    }

    List<String> problems() {
        return problems;
    }

    /** Snapshots with a readable manifest whose own files are not all there, ascending by height. */
    List<IncompleteSnapshot> incompleteSnapshots() {
        return incomplete;
    }

    /** The segments of this archive left out of it, incomplete or unreadable, with the range their names give. */
    List<LeftOutSegment> leftOutSegments() {
        return leftOut;
    }

    /** Snapshots whose manifest was written before M8 (version 1): refused by name. */
    List<String> preM8Snapshots() {
        return preM8;
    }

    /**
     * The entry parts {@code snapshot} references, in height order, read from its manifest now (a scan keeps none,
     * H6). The name binds the manifest's bytes, so this is the manifest the scan read.
     */
    List<StateHistorySnapshot.EntryPart> entryParts(Snapshot snapshot) throws IOException, StateHistoryRefusal {
        return entryParts(source, snapshot.name(), snapshot.height());
    }

    static List<StateHistorySnapshot.EntryPart> entryParts(StateHistorySource source, String name, long height)
            throws IOException, StateHistoryRefusal {
        try {
            return StateHistorySnapshot.readManifest(name, source.manifest(StateHistorySource.Kind.SNAPSHOT, name))
                    .entryParts();
        } catch (IllegalArgumentException unreadable) {
            throw new StateHistoryRefusal(height, "the manifest of snapshot " + name + " is not readable: "
                    + unreadable.getMessage());
        }
    }

    /** The newest height of a present segment; 0 when there is none. */
    long newestSealed() {
        return segments.stream().mapToLong(Segment::to).max().orElse(0);
    }

    /** The newest snapshot at or below {@code height} that is not marked bad and not in {@code excluded}. */
    Optional<Snapshot> newestUsable(long height, List<String> excluded) {
        Snapshot found = null;
        for (Snapshot snapshot : snapshots) {
            if (snapshot.height() <= height && !snapshot.bad() && !excluded.contains(snapshot.name())) {
                found = snapshot;
            }
        }
        return Optional.ofNullable(found);
    }

    /**
     * Which segment each height {@code after+1..to} is read from: at each height, the segment holding it that reaches
     * furthest. Stops at the first height no segment holds. One sweep over the segments, sorted by {@code from}: a
     * segment passed over at one height ends at or before the piece taken there, so it cannot hold a later height.
     */
    Cover cover(long after, long to) {
        List<Piece> pieces = new ArrayList<>();
        long height = after + 1;
        int next = 0;
        while (height <= to) {
            Segment best = null;
            while (next < segments.size() && segments.get(next).from() <= height) {
                Segment segment = segments.get(next++);
                if (segment.to() >= height && (best == null || segment.to() > best.to())) {
                    best = segment;
                }
            }
            if (best == null) {
                return new Cover(pieces, height);
            }
            long end = Math.min(best.to(), to);
            pieces.add(new Piece(best, height, end));
            height = end + 1;
        }
        return new Cover(pieces, -1);
    }

    /** Receives one height's archived messages in block order (ADR-076 D11); an empty list for a height without. */
    @FunctionalInterface
    interface BodySink {
        void accept(long height, List<byte[]> messages) throws Exception;
    }

    /**
     * Streams the body part of {@code segment} (ADR-076 D11) for heights {@code from..to}, one height at a time and in
     * height order, every height of the range once, holding one chunk in memory at a time. Each chunk read is
     * checked first by its stored size and compressed SHA-256 and then by its decoded size and SHA-256, all as the
     * manifest lists them. The records must lie in their chunk's listed range and the segment's, in block order: at
     * each height, ordinals from 0 on with none skipped or repeated; a chunk read whole must hold the record count
     * listed. One height's messages together are bounded by the largest block ({@code AppChainConfig.MAX_BLOCK_BYTES}).
     * Anything else refuses at the height where it was found. A record's message is checked by the caller.
     */
    void readBodies(Segment segment, long from, long to, BooleanSupplier stopping, BodySink sink) throws Exception {
        if (!segment.hasBodies()) {
            throw new StateHistoryRefusal(from, "segment " + segment.name() + " has no body part");
        }
        if (from < segment.from() || to > segment.to() || to < from) {
            throw new IllegalArgumentException("heights " + from + ".." + to + " are not in segment "
                    + segment.name());
        }
        long[] next = {from};
        long currentHeight = -1;
        List<byte[]> current = new ArrayList<>();
        long currentBytes = 0;
        long previousHeight = -1;
        int previousOrdinal = -1;
        boolean done = false;
        for (StateHistorySegment.FileEntry file : segment.bodyFiles()) {
            if (done) {
                break;
            }
            if (stopping.getAsBoolean()) {
                throw new InterruptedException("stopping");
            }
            if (file.records() == 0 || file.last() < from || file.first() > to) {
                continue;
            }
            StateHistoryChunks.BodyRecords records = new StateHistoryChunks.BodyRecords(
                    readStoredChunk(segment, file, next[0]));
            long read = 0;
            while (records.hasNext()) {
                StateHistoryChunks.BodyRecord record;
                try {
                    record = records.next();
                } catch (RuntimeException malformed) {
                    throw new StateHistoryRefusal(Math.max(next[0], currentHeight), "segment " + segment.name()
                            + " holds a malformed body record in " + file.name() + ": " + malformed.getMessage());
                }
                read++;
                long height = record.height();
                if (height < file.first() || height > file.last() || height < segment.from()
                        || height > segment.to()) {
                    throw new StateHistoryRefusal(Math.max(from, Math.min(to, height)), "segment " + segment.name()
                            + "'s " + file.name() + " holds a body record of height " + height + ", outside the "
                            + "heights its manifest lists");
                }
                if (height < from) {
                    continue;
                }
                if (height > to) {
                    done = true;
                    break;
                }
                boolean inOrder = previousHeight < 0 ? record.ordinal() == 0
                        : height > previousHeight ? record.ordinal() == 0
                        : height == previousHeight && record.ordinal() == previousOrdinal + 1;
                if (!inOrder) {
                    throw new StateHistoryRefusal(height, "segment " + segment.name() + " holds the message at "
                            + "ordinal " + record.ordinal() + " of height " + height + " out of block order");
                }
                previousHeight = height;
                previousOrdinal = record.ordinal();
                if (height != currentHeight) {
                    if (currentHeight >= 0) {
                        sink.accept(currentHeight, current);
                        next[0] = currentHeight + 1;
                        current = new ArrayList<>();
                        currentBytes = 0;
                    }
                    while (next[0] < height) {
                        sink.accept(next[0]++, List.of());
                    }
                    currentHeight = height;
                }
                currentBytes += record.message().length;
                if (currentBytes > AppChainConfig.MAX_BLOCK_BYTES) {
                    throw new StateHistoryRefusal(height, "segment " + segment.name() + " holds more than "
                            + AppChainConfig.MAX_BLOCK_BYTES
                            + " bytes of messages for height " + height + ", more than a block holds");
                }
                current.add(record.message());
            }
            if (!done && read != file.records()) {
                throw new StateHistoryRefusal(Math.max(from, Math.min(to, file.first())), "segment "
                        + segment.name() + "'s " + file.name() + " holds " + read + " body records, not the "
                        + file.records() + " its manifest lists");
            }
        }
        if (currentHeight >= 0) {
            sink.accept(currentHeight, current);
            next[0] = currentHeight + 1;
        }
        while (next[0] <= to) {
            sink.accept(next[0]++, List.of());
        }
    }

    /**
     * One chunk of {@code segment} read and checked as a stored object and by its decoded identity: its size and
     * compressed SHA-256, then its decoded size and SHA-256, as the manifest lists them.
     */
    private byte[] readStoredChunk(Segment segment, StateHistorySegment.FileEntry file, long height)
            throws IOException, StateHistoryRefusal {
        String name = segment.name() + "/" + file.name();
        java.nio.file.Path path = source.file(StateHistorySource.Kind.SEGMENT, segment.name(), file.name());
        if (file.rawBytes() > StateHistoryChunks.MAX_BODY_CHUNK_BYTES) {
            throw new StateHistoryRefusal(height, "segment " + segment.name() + " lists " + file.rawBytes()
                    + " uncompressed bytes for " + file.name() + ", more than a body chunk holds");
        }
        long size = java.nio.file.Files.size(path);
        if (size != file.bytes()) {
            throw new StateHistoryRefusal(height, name + " holds " + size + " bytes, not the " + file.bytes()
                    + " its manifest lists");
        }
        byte[] compressed = java.nio.file.Files.readAllBytes(path);
        if (!StateHistoryChunks.sha256Hex(compressed, 0, compressed.length).equals(file.sha256())) {
            throw new StateHistoryRefusal(height, name + " does not match its manifest's SHA-256");
        }
        try {
            return StateHistoryChunks.decode(compressed, name, file.rawBytes(), file.rawSha256());
        } catch (IllegalArgumentException damaged) {
            throw new StateHistoryRefusal(height, "segment " + segment.name() + " is damaged: "
                    + damaged.getMessage());
        }
    }

    /** Receives the entries of a snapshot in key order. */
    @FunctionalInterface
    interface EntrySink {
        void accept(byte[] key, byte[] value) throws Exception;
    }

    /**
     * Streams the write records of {@code pieces} one height at a time, in height order, one chunk in memory at a
     * time: each chunk is decoded and checked against its manifest identity first. The records must be in their
     * recorded order (heights ascending, every height of the piece present, keys strictly ascending, canonical CBOR);
     * otherwise the read is refused at that height. A height whose record encodes to more than {@code maxHeightBytes}
     * as capture counts it (header and framing included) is refused too: capture never admits such a record, and so is
     * one that fails D5's single-put check: exactly one write under the per-block entry prefix, a put of
     * {@code blockKey(H)} (ADR-071 D1 never changes or deletes an entry). Chunks whose manifest range lies outside the
     * piece are not read.
     */
    void readHeights(List<Piece> pieces, long maxHeightBytes, BooleanSupplier stopping, HeightSink sink)
            throws Exception {
        long maxChunk = StateHistoryChunks.maxChunkBytes(maxHeightBytes);
        for (Piece piece : pieces) {
            // Before each piece too: a range of segments that wrote few or no rows checks no row count.
            if (stopping.getAsBoolean()) {
                throw new InterruptedException("stopping");
            }
            String segment = piece.segment().name();
            long next = piece.from();
            long previous = Long.MIN_VALUE;
            for (StateHistorySegment.FileEntry file : piece.segment().files()) {
                if (next > piece.to()) {
                    break;
                }
                if (!file.changes() || file.last() < next || file.first() > piece.to()) {
                    continue;
                }
                byte[] chunk;
                try {
                    chunk = StateHistoryChunks.read(source.file(StateHistorySource.Kind.SEGMENT, segment,
                            file.name()), segment + "/" + file.name(), file.rawBytes(), file.rawSha256(), maxChunk);
                } catch (IllegalArgumentException damaged) {
                    throw new StateHistoryRefusal(next, "segment " + segment + " is damaged: "
                            + damaged.getMessage());
                }
                StateHistoryChunks.Records records = new StateHistoryChunks.Records(chunk);
                long seen = 0;
                while (records.hasNext() && next <= piece.to()) {
                    if ((++seen & 0xFFF) == 0 && stopping.getAsBoolean()) {
                        throw new InterruptedException("stopping");
                    }
                    StateHistoryChunks.WriteRecord record;
                    try {
                        record = records.nextWriteRecord(maxHeightBytes);
                    } catch (IllegalArgumentException malformed) {
                        throw new StateHistoryRefusal(next, "segment " + segment + " holds a malformed write record "
                                + "in " + file.name() + ": " + malformed.getMessage());
                    }
                    if (record.height() <= previous) {
                        throw new StateHistoryRefusal(record.height(), "segment " + segment
                                + " holds a record out of height order");
                    }
                    // Every record of a chunk lies in the range its manifest entry names, so a reader that picks
                    // chunks by those ranges never skips or misplaces a record.
                    if (record.height() < file.first() || record.height() > file.last()) {
                        throw new StateHistoryRefusal(record.height(), "segment " + segment + "'s " + file.name()
                                + " holds a record of height " + record.height() + ", outside the heights "
                                + file.first() + ".." + file.last() + " its manifest lists");
                    }
                    previous = record.height();
                    if (record.height() < next) {
                        continue;
                    }
                    if (record.height() > next) {
                        throw new StateHistoryRefusal(next, "segment " + segment + " holds no record of this height");
                    }
                    // D5's single-put check (r16a), wherever a write record is read: fold, verify, import's check.
                    String violation = StateHistorySnapshot.singlePutViolation(next, record.entries());
                    if (violation != null) {
                        throw new StateHistoryRefusal(next, "segment " + segment + "'s write record of height " + next
                                + " " + violation + " (ADR-071 D1: one put of blockKey(H) per height)");
                    }
                    sink.accept(next, record.entries());
                    next++;
                }
            }
            if (next <= piece.to()) {
                throw new StateHistoryRefusal(next, "segment " + segment + " holds no record of this height");
            }
        }
    }

    /**
     * Streams every entry of {@code snapshot} in key order (D5, r16): its state parts and the entry parts it references,
     * each stream checked before the merge, one decoded chunk per stream in memory at a time (H6). The state parts must
     * hold no key with the per-block entry prefix; the listed entry parts must cover heights {@code 1..S} in order, with
     * no gap or overlap, and each must be present at its manifest size and SHA-256, decode to its identity, and hold
     * exactly {@code blockKey(H)} for every {@code H} of its range, consecutively, with its manifest row count. The
     * merged keys must be strictly ascending. Anything else is refused at the snapshot's height; a missing or damaged
     * entry part is named ({@link StateHistoryRefusal#entryPart()}).
     */
    void readSnapshot(Snapshot snapshot, long maxRecordBytes, BooleanSupplier stopping, EntrySink sink)
            throws Exception {
        List<StateHistorySnapshot.EntryPart> entryParts = entryParts(snapshot);
        checkEntryCover(snapshot.name(), snapshot.height(), entryParts);
        long maxChunk = StateHistoryChunks.maxChunkBytes(maxRecordBytes);
        StateStream state = new StateStream(snapshot, maxChunk, stopping);
        EntryStream entries = new EntryStream(source, snapshot.name(), snapshot.height(), entryParts, maxChunk,
                stopping);
        byte[][] fromState = state.next();
        byte[][] fromEntries = entries.next();
        byte[] previous = null;
        long seen = 0;
        while (fromState != null || fromEntries != null) {
            if ((++seen & 0xFFF) == 0 && stopping.getAsBoolean()) {
                throw new InterruptedException("stopping");
            }
            byte[][] entry;
            if (fromEntries == null || fromState != null && Arrays.compareUnsigned(fromState[0], fromEntries[0]) < 0) {
                entry = fromState;
                fromState = state.next();
            } else {
                entry = fromEntries;
                fromEntries = entries.next();
            }
            if (previous != null && Arrays.compareUnsigned(previous, entry[0]) >= 0) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                        + " holds keys out of order");
            }
            previous = entry[0];
            sink.accept(entry[0], entry[1]);
        }
    }

    /**
     * Streams the entries of {@code snapshot}'s own state parts in key order, without the entry parts (the fold reuses
     * those by reference): the keys strictly ascending, none with the per-block entry prefix.
     */
    void readStateParts(Snapshot snapshot, long maxRecordBytes, BooleanSupplier stopping, EntrySink sink)
            throws Exception {
        StateStream state = new StateStream(snapshot, StateHistoryChunks.maxChunkBytes(maxRecordBytes), stopping);
        byte[] previous = null;
        for (byte[][] entry = state.next(); entry != null; entry = state.next()) {
            if (previous != null && Arrays.compareUnsigned(previous, entry[0]) >= 0) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                        + " holds keys out of order");
            }
            previous = entry[0];
            sink.accept(entry[0], entry[1]);
        }
    }

    /** The listed entry parts must cover heights {@code 1..height} in order, with no gap or overlap (D5, r16a). */
    static void checkEntryCover(String snapshot, long height, List<StateHistorySnapshot.EntryPart> parts)
            throws StateHistoryRefusal {
        long next = 1;
        for (StateHistorySnapshot.EntryPart part : parts) {
            if (part.from() != next) {
                throw new StateHistoryRefusal(height, "snapshot " + snapshot + " lists entry part " + part.path()
                        + " for heights " + part.from() + ".." + part.to() + " where height " + next + " is next");
            }
            next = part.to() + 1;
        }
        if (next != height + 1) {
            throw new StateHistoryRefusal(height, "snapshot " + snapshot + "'s entry parts cover heights 1.."
                    + (next - 1) + ", not 1.." + height);
        }
    }

    /** The entries of a snapshot's state parts, one decoded chunk at a time. */
    private final class StateStream {
        private final Snapshot snapshot;
        private final long maxChunk;
        private final BooleanSupplier stopping;
        private int nextPart;
        private StateHistoryChunks.Records records;
        private String partName;
        private long seen;

        StateStream(Snapshot snapshot, long maxChunk, BooleanSupplier stopping) {
            this.snapshot = snapshot;
            this.maxChunk = maxChunk;
            this.stopping = stopping;
        }

        /** The next entry; {@code null} after the last. */
        byte[][] next() throws Exception {
            while (records == null || !records.hasNext()) {
                if (nextPart >= snapshot.manifest().parts().size()) {
                    return null;
                }
                if (stopping.getAsBoolean()) {
                    throw new InterruptedException("stopping");
                }
                StateHistorySnapshot.Part part = snapshot.manifest().parts().get(nextPart++);
                partName = part.name();
                try {
                    records = new StateHistoryChunks.Records(StateHistoryChunks.read(source.file(
                            StateHistorySource.Kind.SNAPSHOT, snapshot.name(), part.name()), snapshot.name() + "/"
                            + part.name(), part.rawBytes(), part.rawSha256(), maxChunk));
                } catch (IllegalArgumentException damaged) {
                    throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name() + " is damaged: "
                            + damaged.getMessage());
                }
            }
            if ((++seen & 0xFFF) == 0 && stopping.getAsBoolean()) {
                throw new InterruptedException("stopping");
            }
            byte[][] entry;
            try {
                entry = records.nextEntry();
            } catch (IllegalArgumentException malformed) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                        + " holds a malformed entry in " + partName + ": " + malformed.getMessage());
            }
            if (StateHistorySnapshot.isEntryKey(entry[0])) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name() + " holds a key with "
                        + "the per-block entry prefix in its state part " + partName);
            }
            return entry;
        }
    }

    /**
     * The per-block entries of a snapshot's entry parts, one decoded chunk at a time: each part present at its manifest
     * size and SHA-256 and decoding to its identity (else a refusal naming the part), then exactly
     * {@code blockKey(from..to)}, one row per height, with its row count.
     */
    static final class EntryStream {
        private final StateHistorySource source;
        private final String snapshot;
        private final long height;
        private final List<StateHistorySnapshot.EntryPart> parts;
        private final long maxChunk;
        private final BooleanSupplier stopping;
        private int nextPart;
        private StateHistorySnapshot.EntryPart part;
        private StateHistoryChunks.Records records;
        private long expected;
        private long rows;

        EntryStream(StateHistorySource source, String snapshot, long height, List<StateHistorySnapshot.EntryPart> parts,
                    long maxChunk, BooleanSupplier stopping) {
            this.source = source;
            this.snapshot = snapshot;
            this.height = height;
            this.parts = parts;
            this.maxChunk = maxChunk;
            this.stopping = stopping;
        }

        /** The next per-block entry; {@code null} after the last. */
        byte[][] next() throws Exception {
            while (records == null || !records.hasNext()) {
                if (part != null) {
                    finishPart();
                }
                if (nextPart >= parts.size()) {
                    return null;
                }
                if (stopping.getAsBoolean()) {
                    throw new InterruptedException("stopping");
                }
                part = parts.get(nextPart++);
                records = new StateHistoryChunks.Records(readEntryPart(source, part, maxChunk, height,
                        "snapshot " + snapshot));
                expected = part.from();
                rows = 0;
            }
            byte[][] entry;
            try {
                entry = records.nextEntry();
            } catch (IllegalArgumentException malformed) {
                throw new StateHistoryRefusal(height, "entry part " + part.path() + " of snapshot " + snapshot
                        + " holds a malformed entry: " + malformed.getMessage());
            }
            if (expected > part.to() || !Arrays.equals(entry[0],
                    org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                            .blockKey(expected))) {
                throw new StateHistoryRefusal(height, "entry part " + part.path() + " of snapshot " + snapshot
                        + " holds another key where the per-block entry of height " + expected + " belongs");
            }
            expected++;
            rows++;
            return entry;
        }

        private void finishPart() throws StateHistoryRefusal {
            if (expected != part.to() + 1 || rows != part.rows()) {
                throw new StateHistoryRefusal(height, "entry part " + part.path() + " of snapshot " + snapshot
                        + " holds " + rows + " per-block entries through height " + (expected - 1) + ", not "
                        + part.rows() + " for heights " + part.from() + ".." + part.to());
            }
            part = null;
        }
    }

    /**
     * One entry part read and checked as a stored object and by its decoded identity: present at its manifest size,
     * its compressed SHA-256, then its decoded size and SHA-256. A failure is a refusal at {@code height} that names the
     * part ({@link StateHistoryRefusal#entryPart()}): a damaged file, not a bad snapshot (D5, r16a).
     */
    static byte[] readEntryPart(StateHistorySource source, StateHistorySnapshot.EntryPart part, long maxChunk,
                                long height, String owner) throws IOException, StateHistoryRefusal {
        String problem;
        try {
            java.nio.file.Path path = source.entryFile(part.name());
            long size = java.nio.file.Files.size(path);
            if (size != part.bytes()) {
                problem = "holds " + size + " bytes, not the " + part.bytes() + " its manifest lists";
            } else if (part.rawBytes() > maxChunk) {
                problem = "lists " + part.rawBytes() + " uncompressed bytes, above the " + maxChunk
                        + " a chunk may hold";
            } else {
                byte[] compressed = java.nio.file.Files.readAllBytes(path);
                if (!StateHistoryChunks.sha256Hex(compressed, 0, compressed.length).equals(part.sha256())) {
                    problem = "does not match its manifest's SHA-256";
                } else {
                    try {
                        return StateHistoryChunks.decode(compressed, part.path(), part.rawBytes(), part.rawSha256());
                    } catch (IllegalArgumentException damaged) {
                        problem = "is damaged: " + damaged.getMessage();
                    }
                }
            }
        } catch (java.nio.file.NoSuchFileException missing) {
            problem = "is missing";
        }
        throw new StateHistoryRefusal(height, "entry part " + part.path() + ", which " + owner + " references, "
                + problem, part.path());
    }

    static String describe(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + Objects.toString(failure.getMessage(), "");
    }
}
