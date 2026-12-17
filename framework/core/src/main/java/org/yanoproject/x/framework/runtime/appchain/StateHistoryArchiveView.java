package org.yanoproject.x.framework.runtime.appchain;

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
 * chain, and each of its files is there at its manifest size; anything else is listed in {@link #problems()} and
 * ignored. Overlapping segments are allowed; each height is read from one of them.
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
    }

    /** A present snapshot of this chain, with its local markers. */
    record Snapshot(String name, StateHistorySnapshot.Manifest manifest, boolean bad, boolean verified) {
        long height() {
            return manifest.height();
        }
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

    private StateHistoryArchiveView(StateHistorySource source, List<Segment> segments, List<Snapshot> snapshots,
                                    List<String> problems) {
        this.source = source;
        this.segments = List.copyOf(segments);
        this.snapshots = List.copyOf(snapshots);
        this.problems = List.copyOf(problems);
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
                    if (present(source, StateHistorySource.Kind.SEGMENT, name,
                            segment.files().stream().map(StateHistorySegment.FileEntry::name).toList(),
                            segment.files().stream().map(StateHistorySegment.FileEntry::bytes).toList())) {
                        segments.add(segment);
                    } else {
                        problems.add("segment " + name + " is incomplete");
                    }
                } catch (IOException | RuntimeException unreadable) {
                    problems.add("segment " + name + " is unreadable: " + unreadable.getMessage());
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
                        manifest = StateHistorySnapshot.readManifest(name, bytes);
                        if (!manifest.chain().equals(chain)) {
                            problems.add("snapshot " + name + " belongs to chain " + manifest.chain().chainId());
                            continue;
                        }
                        manifestBytes = bytes.length;
                    } else {
                        manifestBytes = known.snapshots.get(name).manifestBytes();
                    }
                    snapshotsSeen.put(name, new Manifests.Cached<>(manifest, manifestBytes));
                    if (present(source, StateHistorySource.Kind.SNAPSHOT, name,
                            manifest.parts().stream().map(StateHistorySnapshot.Part::name).toList(),
                            manifest.parts().stream().map(StateHistorySnapshot.Part::bytes).toList())) {
                        snapshots.add(new Snapshot(name, manifest,
                                source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, name),
                                source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, name)));
                    } else {
                        problems.add("snapshot " + name + " is incomplete");
                    }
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
        return new StateHistoryArchiveView(source, segments, snapshots, problems);
    }

    /** A view of these segments alone, sorted as a scan sorts them (tests). */
    static StateHistoryArchiveView ofSegments(StateHistorySource source, List<Segment> segments) {
        List<Segment> sorted = new ArrayList<>(segments);
        sorted.sort(Comparator.comparingLong(Segment::from).thenComparingLong(Segment::to)
                .thenComparing(Segment::name));
        return new StateHistoryArchiveView(source, sorted, List.of(), List.of());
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
        return new StateHistoryArchiveView(source, sorted, snapshots, problems);
    }

    private static boolean present(StateHistorySource source, StateHistorySource.Kind kind, String name,
                                   List<String> files, List<Long> sizes) throws IOException {
        for (int index = 0; index < files.size(); index++) {
            if (source.size(kind, name, files.get(index)) != sizes.get(index)) {
                return false;
            }
        }
        return true;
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
     * as capture counts it (header and framing included) is refused too: capture never admits such a record. Chunks
     * whose manifest range lies outside the piece are not read.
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
                long chunkLast = Long.MIN_VALUE;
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
                    // The chunk's records must span exactly the range its manifest entry names.
                    if (chunkLast == Long.MIN_VALUE && record.height() != file.first()) {
                        throw new StateHistoryRefusal(Math.min(record.height(), file.first()), "segment " + segment
                                + "'s " + file.name() + " starts at height " + record.height() + ", not at "
                                + file.first() + " as its manifest lists");
                    }
                    previous = record.height();
                    chunkLast = record.height();
                    if (record.height() < next) {
                        continue;
                    }
                    if (record.height() > next) {
                        throw new StateHistoryRefusal(next, "segment " + segment + " holds no record of this height");
                    }
                    sink.accept(next, record.entries());
                    next++;
                }
                if (!records.hasNext() && chunkLast != file.last()) {
                    long at = chunkLast == Long.MIN_VALUE ? file.first() : Math.min(chunkLast + 1, file.last());
                    throw new StateHistoryRefusal(at, "segment " + segment + "'s " + file.name() + " ends at height "
                            + (chunkLast == Long.MIN_VALUE ? "none" : Long.toString(chunkLast)) + ", not at "
                            + file.last() + " as its manifest lists");
                }
            }
            if (next <= piece.to()) {
                throw new StateHistoryRefusal(next, "segment " + segment + " holds no record of this height");
            }
        }
    }

    /**
     * Streams the entries of {@code snapshot}, part by part, one decoded chunk in memory at a time. Keys must be
     * strictly ascending across the parts, and every part must decode to its manifest identity; otherwise the read
     * is refused at the snapshot's height.
     */
    void readSnapshot(Snapshot snapshot, long maxRecordBytes, BooleanSupplier stopping, EntrySink sink)
            throws Exception {
        long maxChunk = StateHistoryChunks.maxChunkBytes(maxRecordBytes);
        byte[] previous = null;
        long seen = 0;
        for (StateHistorySnapshot.Part part : snapshot.manifest().parts()) {
            if (stopping.getAsBoolean()) {
                throw new InterruptedException("stopping");
            }
            byte[] chunk;
            try {
                chunk = StateHistoryChunks.read(source.file(StateHistorySource.Kind.SNAPSHOT, snapshot.name(),
                        part.name()), snapshot.name() + "/" + part.name(), part.rawBytes(), part.rawSha256(), maxChunk);
            } catch (IllegalArgumentException damaged) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name() + " is damaged: "
                        + damaged.getMessage());
            }
            StateHistoryChunks.Records records = new StateHistoryChunks.Records(chunk);
            while (records.hasNext()) {
                if ((++seen & 0xFFF) == 0 && stopping.getAsBoolean()) {
                    throw new InterruptedException("stopping");
                }
                byte[][] entry;
                try {
                    entry = records.nextEntry();
                } catch (IllegalArgumentException malformed) {
                    throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                            + " holds a malformed entry in " + part.name() + ": " + malformed.getMessage());
                }
                if (previous != null && Arrays.compareUnsigned(previous, entry[0]) >= 0) {
                    throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                            + " holds keys out of order");
                }
                previous = entry[0];
                sink.accept(entry[0], entry[1]);
            }
        }
    }

    static String describe(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + Objects.toString(failure.getMessage(), "");
    }
}
