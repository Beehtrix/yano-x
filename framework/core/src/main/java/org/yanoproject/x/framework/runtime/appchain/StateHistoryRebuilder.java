package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceVerifier;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Historical state rebuilt from a state history archive (ADR-076 D8), outside the validator: the engine of
 * {@code appchain history prove/state/verify/serve}.
 *
 * <p>For height {@code H} it picks the newest usable snapshot {@code S ≤ H} (not marked bad; the empty trie at height
 * 0 when the segments reach back to height 1), materializes it into a disk-backed CCL {@code MpfTrie} over a scratch
 * RocksDB node store (kept in a small LRU of materialized bases, each built from its snapshot and never advanced),
 * takes a hard-link checkpoint of it for this query alone, folds the net delta {@code S+1..H} (the last write per
 * key), applies it once, and compares the root with the trusted {@code stateRoot(H)}. Only an equal root is answered
 * (H3); anything else is a {@link StateHistoryRefusal} naming the height. A materialized base is also checked against
 * the trusted root of its height first; one that does not match is not used again by this instance, and the next
 * older base is tried. The proof is the trie's own proof wire, byte for byte what a node holding trie version
 * {@code H} serves (H4).</p>
 *
 * <p>Roots in archive files are hints; the only roots trusted are the ones {@link Trust} gives. Archive files are read
 * one decoded chunk at a time ({@link StateHistoryChunks}), each checked against its manifest identity; memory is
 * bounded by that chunk, the scratch stores' small caches and a fixed batch of trie mutations (H6).</p>
 */
public final class StateHistoryRebuilder implements AutoCloseable {
    /** Trie mutations applied per batch: bounds the heap a batch takes, with {@link #APPLY_BATCH_BYTES}. */
    static final int APPLY_BATCH = 16_384;
    /** Keys and values applied per batch, at most. */
    static final long APPLY_BATCH_BYTES = 32L * 1024 * 1024;
    /** The rows of one height the tool reads at most, unless told otherwise: the node's default largest record. */
    public static final long DEFAULT_MAX_HEIGHT_BYTES = 64L * 1024 * 1024;
    /** Verify writes the overlay's reachable nodes to disk once it holds this many bytes. */
    static final long OVERLAY_FLUSH_BYTES = 64L * 1024 * 1024;
    private static final byte[] EMPTY_ROOT = new byte[32];
    private static final HexFormat HEX = HexFormat.of();

    /**
     * The trust source gave no root for a height it should hold (a node restarting, or restored from a snapshot
     * without that block): the command cannot go on, and nothing about the archive is concluded from it.
     */
    public static final class TrustUnavailable extends IOException {
        public TrustUnavailable(String message) {
            super(message);
        }

        public TrustUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Where trusted state roots come from (ADR-076 §3): never the archive's own files. */
    public interface Trust {
        /**
         * The trusted state root of {@code height}; empty when the trust source has no block at that height. A
         * source that cannot answer throws {@link TrustUnavailable}.
         */
        Optional<byte[]> stateRoot(long height) throws IOException;

        /** The trust source's tip height. */
        long tipHeight() throws IOException;

        /**
         * The trusted messages of {@code height} in block order (ADR-076 D11): the node's committed messages, or the
         * stubs it keeps for them once their bodies were stripped. Only their stub fields are used (id, chain id,
         * topic, sender, sequence, expiry, auth scheme). Empty when the trust source has no block at that height; a
         * source that cannot answer throws {@link TrustUnavailable}.
         */
        default Optional<List<MessageStub>> messages(long height) throws IOException {
            throw new TrustUnavailable(describe() + " gives no message stubs");
        }

        /** What this trust source is, for markers and answers. */
        String describe();
    }

    /** How a query ended. */
    public enum Status {
        /** The rebuilt root equals the trusted root of the height; the answer is verified. */
        ANSWERED,
        /** The height is committed but not yet in a sealed segment (ADR-076 D4). */
        PENDING,
        /** The archive does not hold the height (above the trusted tip, or a gap, or before its start). */
        NOT_ARCHIVED
    }

    /** Where a rebuild spent its time (ADR-076 T4), in milliseconds, and how much it moved. */
    public record Timings(long materializeMs, long checkpointMs, long foldMs, long applyMs, long proveMs,
                          long baseEntries, long deltaRows, long deltaKeys) {
    }

    /**
     * The answer for one key at one height.
     *
     * @param value     the value at the height; {@code null} when the key is absent
     * @param proofWire the trie's proof of the key (inclusion or exclusion) under {@code stateRoot}
     * @param detail    why there is no answer, for {@link Status#PENDING} and {@link Status#NOT_ARCHIVED}
     */
    public record Answer(Status status, long height, byte[] stateRoot, byte[] key, byte[] value, byte[] proofWire,
                         long baseHeight, Timings timings, String detail) {
        public boolean present() {
            return value != null;
        }
    }

    /**
     * What {@code verify} found.
     *
     * @param snapshotsRefused snapshots refused for a file, not a root (D5, r16a): a missing or damaged entry part or
     *                         state part, each with the reason naming it; not marked bad, and their {@code verified}
     *                         marker removed
     * @param failedHeight the first height whose root differed from the trusted root; {@code -1} when none
     * @param gapAt        the first height in range the archive does not hold; {@code -1} when none
     * @param segmentsRefused segments in range refused for a file, each with the reason naming it: a segment left
     *                        out of the archive (incomplete or unreadable) that is local or whose manifest a store
     *                        lists (one a store lists without its manifest is not counted, its upload may be in
     *                        progress), or a present segment that did not pass by replay (another segment covered
     *                        its heights) whose files do not all match its manifest
     */
    public record VerifyReport(long from, long to, long heightsVerified, List<String> segmentsVerified,
                               List<String> snapshotsVerified, List<String> snapshotsBad,
                               List<String> snapshotsRefused, long failedHeight, long gapAt, String failure,
                               long bodyHeightsChecked, List<String> segmentsRefused) {
        public boolean passed() {
            return failedHeight < 0 && gapAt < 0 && snapshotsBad.isEmpty() && snapshotsRefused.isEmpty()
                    && segmentsRefused.isEmpty();
        }
    }

    private final StateHistorySource source;
    private final StateHistorySegment.ChainIdentity chain;
    private final Trust trust;
    private final Path workDir;
    private final long maxHeightBytes;
    private final int cachedBases;
    private final LinkedHashMap<String, Base> bases = new LinkedHashMap<>(16, 0.75f, true);
    private final Set<String> failedBases = ConcurrentHashMap.newKeySet();
    /** Manifests parsed by earlier queries: each query parses only new ones. */
    private final StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
    private final AtomicLong sequence = new AtomicLong();
    private final Object basesLock = new Object();

    /**
     * @param chainId          the chain whose archive this is
     * @param genesisIdHex     its genesis id, from the trust source
     * @param stateProfile     its state commitment profile id, from the trust source
     * @param workParent       where this instance makes its own scratch directory, {@code yano-history-<pid>-<n>};
     *                         only that directory is written and deleted (on close)
     * @param cachedBases      materialized bases kept at once (at least 1)
     * @param maxHeightBytes   the most bytes one height's write record may hold (the node's {@code max-record-mb})
     */
    public StateHistoryRebuilder(StateHistorySource source, String chainId, String genesisIdHex, String stateProfile,
                                 Trust trust, Path workParent, int cachedBases, long maxHeightBytes)
            throws IOException {
        this.source = Objects.requireNonNull(source, "source");
        this.chain = new StateHistorySegment.ChainIdentity(chainId, genesisIdHex, stateProfile);
        this.trust = Objects.requireNonNull(trust, "trust");
        if (cachedBases < 1 || maxHeightBytes < 1) {
            throw new IllegalArgumentException("at least one base must be cached and the height budget positive");
        }
        this.cachedBases = cachedBases;
        this.maxHeightBytes = maxHeightBytes;
        Files.createDirectories(workParent);
        this.workDir = Files.createDirectory(workParent.resolve("yano-history-" + ProcessHandle.current().pid()
                + "-" + System.nanoTime()));
    }


    /** Manifests parsed so far (tests). */
    long manifestParses() {
        return manifests.parses();
    }

    /** This instance's own scratch directory. */
    public Path workDirectory() {
        return workDir;
    }

    /** What the last reading of the archive ignored: unreadable, incomplete or other-chain objects. */
    public List<String> problems() throws IOException {
        return view().problems();
    }

    /** The newest height a present segment holds; 0 when none. */
    public long newestSealedHeight() throws IOException {
        return view().newestSealed();
    }

    /**
     * The value and proof of {@code key} at {@code height}, rebuilt and checked against the trusted root of that
     * height. Safe to call from several threads: each query has its own checkpoint.
     */
    public Answer state(long height, byte[] key) throws StateHistoryRefusal, IOException {
        Objects.requireNonNull(key, "key");
        if (height < 1) {
            throw new IllegalArgumentException("height must be positive");
        }
        long tip = trust.tipHeight();
        if (height > tip) {
            return notAnswered(Status.NOT_ARCHIVED, height, key, "height " + height + " is above the trusted tip "
                    + tip);
        }
        StateHistoryArchiveView view = view();
        Optional<Acquired> acquired = acquire(view, height);
        if (acquired.isEmpty()) {
            long sealed = view.newestSealed();
            long after = view.newestUsable(height, List.copyOf(failedBases))
                    .map(StateHistoryArchiveView.Snapshot::height).orElse(0L);
            long gap = view.cover(after, height).gapAt();
            if (height > sealed) {
                return notAnswered(Status.PENDING, height, key, "height " + height
                        + " is committed but not sealed yet; the archive is sealed through height " + sealed);
            }
            return notAnswered(Status.NOT_ARCHIVED, height, key, "height " + gap
                    + " is in no present segment of the archive");
        }
        return query(view, acquired.get().base(), acquired.get().candidate(), height, key,
                acquired.get().materializeMs());
    }

    // ---- choosing and materializing a base ----------------------------------------------------------------------

    /** A base for a height and the segment pieces from it to the height. */
    private record Candidate(StateHistoryArchiveView.Snapshot snapshot, long height,
                             List<StateHistoryArchiveView.Piece> pieces) {
        String name() {
            return snapshot == null ? "empty" : snapshot.name();
        }
    }

    /** A base acquired for a query (released by it) and the time its materialization took, if it was made now. */
    private record Acquired(Base base, Candidate candidate, long materializeMs) {
    }

    /**
     * The newest usable base for {@code height} and the pieces from it, materialized or reused; empty when the archive
     * cannot reach the height. A snapshot base that does not match its trusted root is never used again by this
     * instance, and the next older one is tried. A snapshot refused for a missing or damaged entry part is skipped by
     * this query only: the part can be restored while the instance runs ({@code appchain history import}).
     */
    private Optional<Acquired> acquire(StateHistoryArchiveView view, long height)
            throws StateHistoryRefusal, IOException {
        StateHistoryRefusal refusedHere = null;
        List<String> skipped = new ArrayList<>();
        while (true) {
            Optional<Candidate> candidate = candidate(view, height, skipped);
            if (candidate.isEmpty()) {
                if (refusedHere != null) {
                    // Every base this query tried was refused: the refusal names why (a damaged entry part, say).
                    throw refusedHere;
                }
                return Optional.empty();
            }
            Candidate chosen = candidate.get();
            Base base;
            long materializeStarted = System.nanoTime();
            try {
                base = base(view, chosen);
            } catch (StateHistoryRefusal refused) {
                if (chosen.snapshot() != null) {
                    (refused.entryPart() != null ? skipped : failedBases).add(chosen.snapshot().name());
                    refusedHere = refusedHere == null ? refused : refusedHere;
                    continue;
                }
                throw refused;
            }
            long materializeMs = base.fresh ? (System.nanoTime() - materializeStarted) / 1_000_000 : 0;
            base.fresh = false;
            return Optional.of(new Acquired(base, chosen, materializeMs));
        }
    }

    private Optional<Candidate> candidate(StateHistoryArchiveView view, long height, List<String> skipped) {
        List<String> excluded = new ArrayList<>(failedBases);
        excluded.addAll(skipped);
        Optional<StateHistoryArchiveView.Snapshot> snapshot = view.newestUsable(height, excluded);
        if (snapshot.isPresent()) {
            StateHistoryArchiveView.Cover cover = view.cover(snapshot.get().height(), height);
            // A gap above this base is a gap for every older base too.
            return cover.complete()
                    ? Optional.of(new Candidate(snapshot.get(), snapshot.get().height(), cover.pieces()))
                    : Optional.empty();
        }
        StateHistoryArchiveView.Cover cover = view.cover(0, height);
        return cover.complete() ? Optional.of(new Candidate(null, 0, cover.pieces())) : Optional.empty();
    }

    /** A materialized base: its scratch store, kept open for checkpoints, and its root. */
    private static final class Base {
        final String name;
        final long height;
        final byte[] root;
        final StateHistoryScratch store;
        final long entries;
        volatile boolean fresh = true;
        int users;
        boolean evicted;

        Base(String name, long height, byte[] root, StateHistoryScratch store, long entries) {
            this.name = name;
            this.height = height;
            this.root = root;
            this.store = store;
            this.entries = entries;
        }
    }

    private Base base(StateHistoryArchiveView view, Candidate candidate) throws StateHistoryRefusal, IOException {
        synchronized (basesLock) {
            Base cached = bases.get(candidate.name());
            if (cached != null) {
                cached.users++;
                return cached;
            }
            Base made = materialize(view, candidate.snapshot());
            bases.put(made.name, made);
            made.users++;
            while (bases.size() > cachedBases) {
                Map.Entry<String, Base> eldest = bases.entrySet().iterator().next();
                bases.remove(eldest.getKey());
                Base old = eldest.getValue();
                old.evicted = true;
                if (old.users == 0) {
                    old.store.close();
                }
            }
            return made;
        }
    }

    private void release(Base base) {
        synchronized (basesLock) {
            base.users--;
            if (base.evicted && base.users == 0) {
                base.store.close();
            }
        }
    }

    /** Builds a base's trie from its snapshot (or the empty trie) and checks its root against the trusted one. */
    private Base materialize(StateHistoryArchiveView view, StateHistoryArchiveView.Snapshot snapshot)
            throws StateHistoryRefusal, IOException {
        long id = sequence.incrementAndGet();
        Path directory = workDir.resolve("base-" + id);
        StateHistoryScratch store = scratch(directory);
        try {
            if (snapshot == null) {
                return new Base("empty", 0, EMPTY_ROOT, store, 0);
            }
            MaterializeSink sink = new MaterializeSink(store);
            view.readSnapshot(snapshot, maxHeightBytes, () -> Thread.currentThread().isInterrupted(), sink::accept);
            byte[] root = sink.finish();
            long entries = sink.entries;
            byte[] trusted = trustedRoot(snapshot.height());
            if (!Arrays.equals(root, trusted)) {
                throw new StateHistoryRefusal(snapshot.height(), "snapshot " + snapshot.name()
                        + " does not rebuild the trusted state root of its height");
            }
            return new Base(snapshot.name(), snapshot.height(), root, store, entries);
        } catch (StateHistoryRefusal | IOException | RuntimeException failure) {
            store.close();
            throw failure;
        } catch (Exception failure) {
            store.close();
            throw new IOException("materializing " + snapshot.name() + " failed: " + failure.getMessage(), failure);
        }
    }

    /** Applies a snapshot's entries (the reader checks their order) in fixed-size batches. */
    private static final class MaterializeSink {
        private final TrieWriter writer;
        private long entries;

        MaterializeSink(StateHistoryScratch store) {
            this.writer = new TrieWriter(store, EMPTY_ROOT);
        }

        void accept(byte[] key, byte[] value) throws Exception {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("stopping");
            }
            writer.add(key, value);
            entries++;
        }

        byte[] finish() throws Exception {
            return writer.finish();
        }
    }

    // ---- one query ----------------------------------------------------------------------------------------------

    private Answer query(StateHistoryArchiveView view, Base base, Candidate candidate, long height, byte[] key,
                         long materializeMs) throws StateHistoryRefusal, IOException {
        long id = sequence.incrementAndGet();
        Path checkpoint = workDir.resolve("query-" + id);
        try {
            long checkpointStarted = System.nanoTime();
            synchronized (base) {
                base.store.checkpoint(checkpoint);
            }
            long checkpointMs = (System.nanoTime() - checkpointStarted) / 1_000_000;
            try (StateHistoryScratch store = StateHistoryScratch.open(checkpoint, true)) {
                long foldStarted = System.nanoTime();
                TrieWriter writer = new TrieWriter(store, base.root);
                long deltaRows;
                long deltaKeys;
                long applyNanos;
                try (StateHistoryDelta delta = StateHistoryDelta.build(view, candidate.pieces(), maxHeightBytes,
                        workDir.resolve("delta-" + id), () -> Thread.currentThread().isInterrupted())) {
                    deltaRows = delta.rows();
                    long applyStarted = System.nanoTime();
                    deltaKeys = delta.forEach(writer::add);
                    writer.flush();
                    applyNanos = System.nanoTime() - applyStarted;
                }
                long foldMs = (System.nanoTime() - foldStarted - applyNanos) / 1_000_000;
                byte[] root = writer.finish();
                byte[] trusted = trustedRoot(height);
                if (!Arrays.equals(root, trusted)) {
                    throw new StateHistoryRefusal(height, "the rebuilt state root differs from the trusted state "
                            + "root (rebuilt from " + candidate.name() + ")");
                }
                long proveStarted = System.nanoTime();
                MpfTrie trie = writer.trie();
                byte[] value = trie.get(key);
                byte[] proof = trie.getProofWire(key).orElseThrow(() ->
                        new IllegalStateException("the trie gave no proof of the key"));
                long proveMs = (System.nanoTime() - proveStarted) / 1_000_000;
                return new Answer(Status.ANSWERED, height, root, key.clone(), value, proof, base.height,
                        new Timings(materializeMs, checkpointMs, foldMs, applyNanos / 1_000_000, proveMs,
                                base.entries, deltaRows, deltaKeys), null);
            }
        } catch (StateHistoryRefusal | IOException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("the rebuild of height " + height + " failed: " + failure.getMessage(), failure);
        } finally {
            release(base);
            StateHistorySegment.deleteTree(checkpoint);
        }
    }

    // ---- verify (D5, D8) ----------------------------------------------------------------------------------------

    /**
     * Checks every height {@code from..to} against its trusted root, replaying the archive height by height from a
     * base at or below {@code from - 1}, and every snapshot in range by materializing it. Writes a {@code verified}
     * marker for each segment whose every height passed and each snapshot that matched (removing a stale {@code bad}
     * marker), and a {@code bad} marker for each snapshot that did not. Stops at the first height whose root differs
     * or whose rows are refused. A trust source that cannot give a root throws {@link TrustUnavailable}: nothing is
     * marked for it.
     */
    public VerifyReport verify(long from, long to, Consumer<String> progress) throws IOException {
        StateHistoryArchiveView view = view();
        long last = Math.min(to, Math.min(view.newestSealed(), trust.tipHeight()));
        long first = Math.max(1, from);
        List<String> segmentsVerified = new ArrayList<>();
        List<String> snapshotsVerified = new ArrayList<>();
        List<String> snapshotsBad = new ArrayList<>();
        List<String> snapshotsRefused = new ArrayList<>();
        List<String> segmentsRefused = new ArrayList<>();
        // A local segment is complete once it has its name. A store is written files first, manifest last: a segment
        // whose manifest it lists is complete there too, and one without is an upload in progress (ignored). A store
        // listing in pages, or a local copy renamed away during a layered scan, can leave a whole segment out: only
        // what a fresh scan still leaves out is refused.
        List<StateHistoryArchiveView.LeftOutSegment> refusable = refusableLeftOut(view, first, to);
        if (!refusable.isEmpty()) {
            List<StateHistoryArchiveView.LeftOutSegment> fresh = refusableLeftOut(view(), first, to);
            for (StateHistoryArchiveView.LeftOutSegment segment : fresh) {
                if (refusable.stream().anyMatch(earlier -> earlier.name().equals(segment.name()))) {
                    source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment.name());
                    segmentsRefused.add(segment.name() + ": " + segment.reason());
                }
            }
        }
        if (last < first) {
            return new VerifyReport(first, last, 0, segmentsVerified, snapshotsVerified, snapshotsBad,
                    snapshotsRefused, -1, -1, "nothing sealed in range", 0, segmentsRefused);
        }
        // r16a: every readable manifest in range, also one whose own files are not all there.
        for (StateHistoryArchiveView.IncompleteSnapshot incomplete : view.incompleteSnapshots()) {
            if (incomplete.height() >= first && incomplete.height() <= last) {
                refuse(incomplete.name(), "its file " + incomplete.missing() + " is missing or of another size",
                        snapshotsRefused);
            }
        }
        // Snapshots in range: each is materialized and checked on its own.
        for (StateHistoryArchiveView.Snapshot snapshot : view.snapshots()) {
            if (snapshot.height() < first || snapshot.height() > last) {
                continue;
            }
            progress.accept("checking snapshot " + snapshot.name());
            checkSnapshot(view, snapshot, snapshotsVerified, snapshotsBad, snapshotsRefused);
        }
        view = view();
        // A base at or below first - 1 whose root matches; bad ones are marked and skipped.
        Candidate start = null;
        Base base = null;
        while (base == null) {
            Optional<StateHistoryArchiveView.Snapshot> snapshot = view.newestUsable(first - 1,
                    List.copyOf(failedBases));
            Candidate candidate = snapshot.map(s -> new Candidate(s, s.height(), List.of()))
                    .orElse(new Candidate(null, 0, List.of()));
            try {
                progress.accept("materializing the base " + candidate.name());
                base = base(view, candidate);
                start = candidate;
            } catch (StateHistoryRefusal refused) {
                failedBases.add(candidate.name());
                if (refused.entryPart() != null) {
                    // A damaged shared part, not a bad snapshot: the next older base is tried.
                    if (candidate.snapshot() != null && !snapshotsRefused.contains(candidate.name() + ": "
                            + refused.getMessage())) {
                        refuse(candidate.name(), refused.getMessage(), snapshotsRefused);
                    }
                } else {
                    markBad(candidate.snapshot(), snapshotsBad, refused.getMessage());
                }
            }
        }
        StateHistoryArchiveView.Cover cover = view.cover(start.height(), last);
        java.util.Set<Long> segmentEnds = new java.util.HashSet<>();
        view.segments().forEach(segment -> segmentEnds.add(segment.to()));
        Map<Long, byte[]> trustedAtEnds = new HashMap<>();
        long id = sequence.incrementAndGet();
        Path checkpoint = workDir.resolve("verify-" + id);
        long[] verified = {0};
        long[] failed = {-1};
        String[] failure = {null};
        try {
            synchronized (base) {
                base.store.checkpoint(checkpoint);
            }
            try (StateHistoryScratch store = StateHistoryScratch.open(checkpoint, true)) {
                replayChecked(view, store, base.root, cover.pieces(), start.height(), progress, (height, trusted) -> {
                    if (segmentEnds.contains(height)) {
                        trustedAtEnds.put(height, trusted);
                    }
                    verified[0]++;
                });
            }
        } catch (StateHistoryRefusal refused) {
            // The first refusal stops the replay; nothing later is read, so nothing overwrites it.
            failed[0] = refused.height();
            failure[0] = refused.getMessage();
        } catch (IOException | RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("verify failed: " + error.getMessage(), error);
        } finally {
            release(base);
            StateHistorySegment.deleteTree(checkpoint);
        }
        // D11: the body parts of the heights whose roots passed, against the trusted stubs, then by id and signature.
        long[] bodyHeights = {0};
        try {
            checkBodyParts(view, start.height() + 1, failed[0] >= 0 ? failed[0] - 1 : last, progress, bodyHeights);
        } catch (StateHistoryRefusal refused) {
            failed[0] = refused.height();
            failure[0] = refused.getMessage();
        }
        Map<String, long[]> passedBySegment = new HashMap<>();
        for (StateHistoryArchiveView.Piece piece : cover.pieces()) {
            long[] range = passedBySegment.computeIfAbsent(piece.segment().name(), name -> new long[]{
                    Long.MAX_VALUE, Long.MIN_VALUE});
            long passedTo = failed[0] >= 0 ? Math.min(piece.to(), failed[0] - 1) : piece.to();
            if (passedTo >= piece.from()) {
                range[0] = Math.min(range[0], piece.from());
                range[1] = Math.max(range[1], passedTo);
            }
        }
        for (StateHistoryArchiveView.Segment segment : view.segments()) {
            long[] range = passedBySegment.get(segment.name());
            byte[] trusted = trustedAtEnds.get(segment.to());
            if (failed[0] >= segment.from() && failed[0] <= segment.to()) {
                // A segment that failed this check keeps no verified marker from an earlier one.
                source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment.name());
            }
            boolean passed = range != null && range[0] <= segment.from() && range[1] >= segment.to()
                    && trusted != null;
            // Every segment in range has its files checked, also one the cover passed over (an overlapping segment
            // reaches further) or used only in part: a damaged file never hides behind another segment. The range
            // ends below a failed height, as for the body parts.
            long checkedTo = failed[0] >= 0 ? Math.min(last, failed[0] - 1) : last;
            if (!passed && (segment.to() < first || segment.from() > checkedTo)) {
                continue;
            }
            String stored = storedProblem(segment);
            if (!passed) {
                if (stored != null && stored.endsWith(MISSING)) {
                    if (!manifestPresent(segment.name())
                            && !source.local(StateHistorySource.Kind.SEGMENT, segment.name())) {
                        // Removed during the run (retention renames a whole directory away): nothing is left to refuse.
                        progress.accept("segment " + segment.name() + " was removed during the run; not checked");
                        continue;
                    }
                    // Its manifest is still there. A store listing taken while its upload was in progress may lack
                    // the file: list again and check once more.
                    source.names(StateHistorySource.Kind.SEGMENT);
                    stored = storedProblem(segment);
                }
                if (stored != null) {
                    source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment.name());
                    segmentsRefused.add(segment.name() + ": " + stored);
                }
                continue;
            }
            if (stored != null) {
                // Its records rebuilt the trusted roots, but a stored file (a block chunk, say) is not the one its
                // manifest lists: it is not marked verified (an earlier marker goes), and the run does not pass.
                source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment.name());
                if (failed[0] < 0) {
                    failed[0] = segment.from();
                    failure[0] = "segment " + segment.name() + ": " + stored;
                }
                continue;
            }
            // The root recorded is the trusted root the segment's last height was compared with.
            mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment.name(), segment.to(),
                    trusted);
            segmentsVerified.add(segment.name());
        }
        long gapAt = cover.complete() ? -1 : cover.gapAt();
        if (failure[0] == null && gapAt >= 0) {
            failure[0] = "height " + gapAt + " is in no present segment";
        }
        return new VerifyReport(first, last, verified[0], segmentsVerified, snapshotsVerified, snapshotsBad,
                snapshotsRefused, failed[0], gapAt, failure[0], bodyHeights[0], segmentsRefused);
    }

    /**
     * The archived messages of one height (ADR-076 D11) and the segment they came from.
     *
     * @param messages the checked messages in block order, bodies and {@code authProof} included
     * @param detail   why there is no answer, for {@link Status#PENDING} and {@link Status#NOT_ARCHIVED}
     */
    public record BlockAnswer(Status status, long height, String segment, List<ArchivedMessage> messages,
                              String detail) {
    }

    /**
     * A message as the trusted node keeps it, without its body (ADR-076 D11): what {@code stripBodies} leaves of it.
     */
    public record MessageStub(byte[] messageId, String chainId, String topic, byte[] sender, long senderSeq,
                              long expiresAt, int authScheme) {
        static MessageStub of(AppMessage message) {
            return new MessageStub(message.getMessageId(), message.getChainId(), message.getTopic(),
                    message.getSender(), message.getSenderSeq(), message.getExpiresAt(), message.getAuthScheme());
        }
    }

    /**
     * An archived message that passed the checks of {@link #block}: its stub fields, body, {@code authProof} and its
     * envelope's CBOR as the block carried it.
     */
    public record ArchivedMessage(MessageStub stub, byte[] body, byte[] authProof, byte[] envelope) {
    }

    /**
     * Block {@code height}'s messages from the archive's body part (ADR-076 D11), accepted only if they match the
     * trusted node's messages of that height exactly (count, order, id, chain id, topic, sender, sequence, expiry and
     * auth scheme), and then each id recomputes from its fields and each {@code authProof} passes Ed25519 under its
     * sender ({@link EvidenceVerifier#validMessageContent}). With several segments holding the height, the first that
     * passes answers; if none does, the first refusal is thrown, naming the height.
     */
    public BlockAnswer block(long height) throws StateHistoryRefusal, IOException {
        if (height < 1) {
            throw new IllegalArgumentException("height must be positive");
        }
        long tip = trust.tipHeight();
        if (height > tip) {
            return new BlockAnswer(Status.NOT_ARCHIVED, height, null, List.of(), "height " + height
                    + " is above the trusted tip " + tip);
        }
        StateHistoryArchiveView view = view();
        List<StateHistoryArchiveView.Segment> holding = new ArrayList<>();
        boolean sealed = false;
        for (StateHistoryArchiveView.Segment segment : view.segments()) {
            if (segment.from() <= height && segment.to() >= height) {
                sealed = true;
                if (segment.hasBodies()) {
                    holding.add(segment);
                }
            }
        }
        if (holding.isEmpty()) {
            if (!sealed && height > view.newestSealed()) {
                return new BlockAnswer(Status.PENDING, height, null, List.of(), "height " + height
                        + " is committed but not sealed yet");
            }
            return new BlockAnswer(Status.NOT_ARCHIVED, height, null, List.of(), sealed
                    ? "no segment holding height " + height + " has a body part"
                    : "height " + height + " is in no present segment");
        }
        holding.sort(java.util.Comparator.comparingLong(StateHistoryArchiveView.Segment::to).reversed());
        List<MessageStub> stubs = trustedMessages(height);
        StateHistoryRefusal first = null;
        for (StateHistoryArchiveView.Segment segment : holding) {
            List<List<ArchivedMessage>> answer = new ArrayList<>();
            try {
                view.readBodies(segment, height, height, () -> Thread.currentThread().isInterrupted(),
                        (at, messages) -> answer.add(checkArchived(at, chain.chainId(), stubs, messages)));
                return new BlockAnswer(Status.ANSWERED, height, segment.name(), answer.get(0), null);
            } catch (StateHistoryRefusal refused) {
                first = first == null ? refused : first;
            } catch (IOException | RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IOException("reading the body part of " + segment.name() + " failed: "
                        + failure.getMessage(), failure);
            }
        }
        throw first;
    }

    /**
     * D11 in {@code verify}: the body part of every segment that has one, for its heights in {@code from..through},
     * checked as {@link #block} checks one height. Every such segment is read, also one the cover passes over, so an
     * overlapping segment cannot hide a damaged body chunk. A segment without a body part is skipped: the body part
     * is optional. {@code checked} counts each height once.
     */
    private void checkBodyParts(StateHistoryArchiveView view, long from, long through, Consumer<String> progress,
                                long[] checked) throws StateHistoryRefusal, IOException {
        // The view's segments are sorted by their first height: one that reaches countedThrough covers every height
        // of a later segment up to it, so a height above it is new.
        long[] countedThrough = {from - 1};
        for (StateHistoryArchiveView.Segment segment : view.segments()) {
            long first = Math.max(segment.from(), from);
            long end = Math.min(segment.to(), through);
            if (first > end || !segment.hasBodies()) {
                continue;
            }
            progress.accept("checking the body part of " + segment.name());
            try {
                view.readBodies(segment, first, end, () -> Thread.currentThread().isInterrupted(),
                        (height, messages) -> {
                            checkArchived(height, chain.chainId(), trustedMessages(height), messages);
                            if (height > countedThrough[0]) {
                                checked[0]++;
                                countedThrough[0] = height;
                            }
                        });
            } catch (StateHistoryRefusal | IOException | RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IOException("checking the body part of " + segment.name() + " failed: "
                        + failure.getMessage(), failure);
            }
        }
    }

    private List<MessageStub> trustedMessages(long height) throws IOException {
        return trust.messages(height).orElseThrow(() -> new TrustUnavailable(trust.describe()
                + " has no block at height " + height + "; try again once it serves that height"));
    }

    /**
     * One height's archived messages against the trusted messages of that height: the same count and order, each
     * decoding to one canonical envelope equal to its trusted stub in id, chain id, topic, sender, sequence, expiry and
     * auth scheme, and then valid in itself (id recomputed, {@code authProof} verified). A difference refuses the
     * height.
     */
    static List<ArchivedMessage> checkArchived(long height, String chainId, List<MessageStub> trusted,
                                               List<byte[]> archived) throws StateHistoryRefusal {
        if (archived.size() != trusted.size()) {
            throw new StateHistoryRefusal(height, "the archive holds " + archived.size() + " messages of height "
                    + height + ", the trusted block " + trusted.size());
        }
        List<ArchivedMessage> checked = new ArrayList<>(archived.size());
        for (int ordinal = 0; ordinal < archived.size(); ordinal++) {
            AppMessage message;
            try {
                message = StateHistoryChunks.decodeMessage(archived.get(ordinal));
            } catch (IllegalArgumentException malformed) {
                throw new StateHistoryRefusal(height, "the archived message at ordinal " + ordinal + " of height "
                        + height + " is malformed: " + malformed.getMessage());
            }
            MessageStub stub = trusted.get(ordinal);
            if (!Arrays.equals(message.getMessageId(), stub.messageId())
                    || !Objects.equals(message.getChainId(), stub.chainId())
                    || !Objects.equals(message.getTopic(), stub.topic())
                    || !Arrays.equals(message.getSender(), stub.sender())
                    || message.getSenderSeq() != stub.senderSeq()
                    || message.getExpiresAt() != stub.expiresAt()
                    || message.getAuthScheme() != stub.authScheme()) {
                throw new StateHistoryRefusal(height, "the archived message at ordinal " + ordinal + " of height "
                        + height + " does not match the trusted block's");
            }
            if (!EvidenceVerifier.validMessageContent(message, chainId)) {
                throw new StateHistoryRefusal(height, "the archived message at ordinal " + ordinal + " of height "
                        + height + " fails its id or signature check");
            }
            checked.add(new ArchivedMessage(MessageStub.of(message), message.getBody(), message.getAuthProof(),
                    archived.get(ordinal)));
        }
        return checked;
    }

    /** Receives each height whose rebuilt root equalled its trusted root. */
    @FunctionalInterface
    private interface Checked {
        void accept(long height, byte[] trustedRoot);
    }

    /**
     * Applies the write records of {@code pieces} one height at a time to the trie at {@code root} over {@code store}
     * (a checkpoint of this query alone), comparing each height's root with its trusted root. The first height that
     * differs is a refusal naming it. Nodes each height replaces do not accumulate ({@link OverlayNodes}).
     */
    private void replayChecked(StateHistoryArchiveView view, StateHistoryScratch store, byte[] root,
                               List<StateHistoryArchiveView.Piece> pieces, long startHeight,
                               Consumer<String> progress, Checked checked) throws Exception {
        RocksDbNodeStore durable = new RocksDbNodeStore(store.db(), store.db().getDefaultColumnFamily());
        OverlayNodes overlay = new OverlayNodes(durable, store);
        MpfTrie trie = trie(overlay, root);
        view.readHeights(pieces, maxHeightBytes, () -> Thread.currentThread().isInterrupted(), (height, rows) -> {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("stopping");
            }
            List<MpfTrie.Mutation> mutations = new ArrayList<>(rows.size());
            for (StateChangeRecordCodec.Entry row : rows) {
                mutations.add(row.value() == null ? MpfTrie.Mutation.delete(row.key())
                        : MpfTrie.Mutation.put(row.key(), row.value()));
            }
            if (!mutations.isEmpty()) {
                trie.applyBatch(mutations);
            }
            byte[] rebuilt = rootOf(trie);
            byte[] trusted = trustedRoot(height);
            if (!Arrays.equals(rebuilt, trusted)) {
                throw new StateHistoryRefusal(height, "the state root rebuilt at height " + height
                        + " differs from the trusted state root");
            }
            checked.accept(height, trusted);
            if (overlay.bytes() >= OVERLAY_FLUSH_BYTES) {
                overlay.flush(rebuilt);
            }
            if ((height - startHeight) % 10_000 == 0) {
                progress.accept("verified through height " + height);
            }
        });
    }

    // ---- check before an import (D9) ----------------------------------------------------------------------------

    /** Bases acquired by {@link #check}: one per contiguous run of segments (tests). */
    private final AtomicLong checkBases = new AtomicLong();

    long checkBasesForTesting() {
        return checkBases.get();
    }

    /**
     * D9: checks archive objects before {@code appchain history import} copies them in, marking nothing. Each named
     * snapshot must rebuild the trusted root of its height. The named segments, in height order, are taken in
     * contiguous runs (each starting one above the last one's end): a run is replayed from its own records, height
     * by height, on top of the state at its first height − 1 (rebuilt once from the archive and checked against that
     * height's trusted root), and every height's root must equal its trusted root, so the cost grows with the heights
     * imported, not with their square. Each segment's manifest state roots must equal the trusted roots of
     * {@code from − 1} and {@code to} too: they are hints for readers, but the node's start check compares the
     * newest manifest's root with its header root (D6), so a wrong hint would stop sealing. The first failure is a
     * refusal naming its height; a trust source without a root throws {@link TrustUnavailable}.
     *
     * @return the heights checked
     */
    public long check(java.util.Collection<String> segmentNames, java.util.Collection<String> snapshotNames,
                      Consumer<String> progress) throws StateHistoryRefusal, IOException {
        StateHistoryArchiveView view = view();
        for (String name : snapshotNames) {
            StateHistoryArchiveView.Snapshot snapshot = view.snapshots().stream()
                    .filter(candidate -> candidate.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IOException("snapshot " + name + " is not readable: " + view.problems()));
            progress.accept("checking snapshot " + name);
            materialize(view, snapshot).store.close();
        }
        List<StateHistoryArchiveView.Segment> segments = new ArrayList<>();
        for (String name : segmentNames) {
            StateHistoryArchiveView.Segment segment = view.segments().stream()
                    .filter(candidate -> candidate.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IOException("segment " + name + " is not readable: " + view.problems()));
            checkManifestRoots(segment);
            segments.add(segment);
        }
        segments.sort(java.util.Comparator.comparingLong(StateHistoryArchiveView.Segment::from)
                .thenComparingLong(StateHistoryArchiveView.Segment::to));
        long checked = 0;
        List<StateHistoryArchiveView.Segment> run = new ArrayList<>();
        for (StateHistoryArchiveView.Segment segment : segments) {
            if (!run.isEmpty() && segment.from() != run.getLast().to() + 1) {
                checked += checkRun(view, run, progress);
                run = new ArrayList<>();
            }
            run.add(segment);
        }
        if (!run.isEmpty()) {
            checked += checkRun(view, run, progress);
        }
        return checked;
    }

    /** The segment's manifest root hints against the trusted roots of {@code from − 1} and {@code to}. */
    private void checkManifestRoots(StateHistoryArchiveView.Segment segment) throws StateHistoryRefusal, IOException {
        StateHistorySegment.Manifest manifest;
        try {
            manifest = StateHistorySegment.readManifest(segment.name(),
                    source.manifest(StateHistorySource.Kind.SEGMENT, segment.name()));
        } catch (IllegalArgumentException unreadable) {
            throw new StateHistoryRefusal(segment.from(), "segment " + segment.name() + " has an unreadable "
                    + "manifest: " + unreadable.getMessage());
        }
        long before = segment.from() - 1;
        if (!Arrays.equals(manifest.prevStateRoot(), before == 0 ? null : trustedRoot(before))) {
            throw new StateHistoryRefusal(segment.from(), "segment " + segment.name() + "'s manifest gives a state "
                    + "root of height " + before + " that differs from the trusted one");
        }
        if (!Arrays.equals(manifest.stateRoot(), trustedRoot(segment.to()))) {
            throw new StateHistoryRefusal(segment.to(), "segment " + segment.name() + "'s manifest gives a state "
                    + "root of height " + segment.to() + " that differs from the trusted one");
        }
    }

    /** Replays one contiguous run of segments from one base at its first height − 1, checking every height. */
    private long checkRun(StateHistoryArchiveView view, List<StateHistoryArchiveView.Segment> run,
                          Consumer<String> progress) throws StateHistoryRefusal, IOException {
        long from = run.getFirst().from();
        long to = run.getLast().to();
        progress.accept("checking heights " + from + ".." + to + " (" + run.size() + " segment(s))");
        long before = from - 1;
        Optional<Acquired> acquired = acquire(view, before);
        if (acquired.isEmpty()) {
            long after = view.newestUsable(before, List.copyOf(failedBases))
                    .map(StateHistoryArchiveView.Snapshot::height).orElse(0L);
            throw new StateHistoryRefusal(from, "segment " + run.getFirst().name() + " cannot be checked: the "
                    + "state at height " + before + " is not in the archive (height "
                    + view.cover(after, before).gapAt() + " is in no present segment)");
        }
        checkBases.incrementAndGet();
        Base base = acquired.get().base();
        long id = sequence.incrementAndGet();
        Path checkpoint = workDir.resolve("check-" + id);
        long[] checked = {0};
        try {
            synchronized (base) {
                base.store.checkpoint(checkpoint);
            }
            try (StateHistoryScratch store = StateHistoryScratch.open(checkpoint, true)) {
                TrieWriter writer = new TrieWriter(store, base.root);
                try (StateHistoryDelta delta = StateHistoryDelta.build(view, acquired.get().candidate().pieces(),
                        maxHeightBytes, workDir.resolve("delta-" + id), () -> Thread.currentThread().isInterrupted())) {
                    delta.forEach(writer::add);
                }
                byte[] root = writer.finish();
                if (before > 0 && !Arrays.equals(root, trustedRoot(before))) {
                    throw new StateHistoryRefusal(before, "the state rebuilt at height " + before + ", below segment "
                            + run.getFirst().name() + ", differs from the trusted state root");
                }
                List<StateHistoryArchiveView.Piece> pieces = new ArrayList<>(run.size());
                for (StateHistoryArchiveView.Segment segment : run) {
                    pieces.add(new StateHistoryArchiveView.Piece(segment, segment.from(), segment.to()));
                }
                replayChecked(view, store, root, pieces, before, progress, (height, trusted) -> checked[0]++);
            }
        } catch (StateHistoryRefusal | IOException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("the check of heights " + from + ".." + to + " failed: " + failure.getMessage(),
                    failure);
        } finally {
            release(base);
            StateHistorySegment.deleteTree(checkpoint);
        }
        return checked[0];
    }

    /**
     * Checks one snapshot (D5): materialized from its state parts and the entry parts it references (each read
     * checked by size and SHA-256, compressed and decoded) and compared with the trusted root, then its own files by
     * compressed size and SHA-256. A root that differs, or a state part that does not match, marks it bad. A missing
     * or damaged entry part refuses it and names the part, without a bad marker (r16a): its {@code verified} marker
     * goes, and the next successful check writes it again.
     */
    private void checkSnapshot(StateHistoryArchiveView view, StateHistoryArchiveView.Snapshot snapshot,
                               List<String> verified, List<String> bad, List<String> refusedSnapshots)
            throws IOException {
        Base base;
        try {
            base = materialize(view, snapshot);
        } catch (StateHistoryRefusal refused) {
            failedBases.add(snapshot.name());
            if (refused.entryPart() != null) {
                refuse(snapshot.name(), refused.getMessage(), refusedSnapshots);
            } else {
                markBad(snapshot, bad, refused.getMessage());
            }
            return;
        }
        try {
            String stored = null;
            for (StateHistorySnapshot.Part part : snapshot.manifest().parts()) {
                stored = stored != null ? stored : storedDiffers(StateHistorySource.Kind.SNAPSHOT, snapshot.name(),
                        part.name(), part.bytes(), part.sha256());
            }
            if (stored != null) {
                failedBases.add(snapshot.name());
                markBad(snapshot, bad, stored);
                return;
            }
            mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, snapshot.name(), snapshot.height(),
                    base.root);
            if (snapshot.bad()) {
                // A bad marker left from an earlier check (for example against another trust source) goes.
                source.unmark(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, snapshot.name());
            }
            failedBases.remove(snapshot.name());
            verified.add(snapshot.name());
        } finally {
            base.store.close();
        }
    }

    /** The left-out segments of {@code view} in range that are local or whose manifest a store lists. */
    private List<StateHistoryArchiveView.LeftOutSegment> refusableLeftOut(StateHistoryArchiveView view, long first,
                                                                         long to) throws IOException {
        List<StateHistoryArchiveView.LeftOutSegment> refusable = new ArrayList<>();
        for (StateHistoryArchiveView.LeftOutSegment segment : view.leftOutSegments()) {
            if (segment.to() >= first && segment.from() <= to
                    && (source.local(StateHistorySource.Kind.SEGMENT, segment.name()) || source.size(
                            StateHistorySource.Kind.SEGMENT, segment.name(), StateHistorySegment.MANIFEST) >= 0)) {
                refusable.add(segment);
            }
        }
        return refusable;
    }

    /** Whether the source still holds the manifest of segment {@code name}: a live read on every source. */
    private boolean manifestPresent(String name) throws IOException {
        try {
            source.manifest(StateHistorySource.Kind.SEGMENT, name);
            return true;
        } catch (java.nio.file.NoSuchFileException gone) {
            return false;
        }
    }

    /** The ending of a stored problem that is a missing file. */
    private static final String MISSING = " is missing";

    /** The first file of {@code segment} that is missing, unreadable or differs from its manifest; null when none. */
    private String storedProblem(StateHistoryArchiveView.Segment segment) {
        for (StateHistorySegment.FileEntry file : segment.files()) {
            try {
                String differs = storedDiffers(StateHistorySource.Kind.SEGMENT, segment.name(), file.name(),
                        file.bytes(), file.sha256());
                if (differs != null) {
                    return differs;
                }
            } catch (java.nio.file.NoSuchFileException missing) {
                return file.name() + MISSING;
            } catch (IOException unreadable) {
                return file.name() + " cannot be read: " + unreadable.getMessage();
            }
        }
        return null;
    }

    /**
     * D4, D7: whether a stored file differs from its manifest entry by compressed size or SHA-256 (the bytes a store
     * holds and coverage counts); {@code null} when it matches.
     */
    private String storedDiffers(StateHistorySource.Kind kind, String name, String file, long bytes, String sha256)
            throws IOException {
        Path path;
        long size;
        try {
            path = source.file(kind, name, file);
            size = Files.size(path);
        } catch (java.nio.file.NoSuchFileException missing) {
            return file + MISSING;
        }
        if (size != bytes) {
            return file + " has " + size + " bytes, not the " + bytes + " its manifest lists";
        }
        if (!StateHistorySegment.sha256Hex(path).equals(sha256)) {
            return file + " does not match its manifest's SHA-256";
        }
        return null;
    }

    /** A snapshot refused for a file (r16a): its {@code verified} marker goes; it is not marked bad. */
    private void refuse(String snapshot, String reason, List<String> refused) throws IOException {
        source.unmark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, snapshot);
        refused.add(snapshot + ": " + reason);
    }

    private void markBad(StateHistoryArchiveView.Snapshot snapshot, List<String> bad, String reason)
            throws IOException {
        if (snapshot == null) {
            return;
        }
        source.mark(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, snapshot.name(),
                ("{\"height\":" + snapshot.height() + ",\"reason\":\"" + reason.replace("\"", "'")
                        + "\",\"trust\":\"" + trust.describe().replace("\"", "'") + "\",\"atMs\":"
                        + System.currentTimeMillis() + "}\n").getBytes(StandardCharsets.UTF_8));
        bad.add(snapshot.name());
    }

    private void mark(String marker, StateHistorySource.Kind kind, String name, long height, byte[] root)
            throws IOException {
        source.mark(marker, kind, name, ("{\"height\":" + height + ",\"stateRoot\":\"" + HEX.formatHex(root)
                + "\",\"trust\":\"" + trust.describe().replace("\"", "'") + "\",\"atMs\":"
                + System.currentTimeMillis() + "}\n").getBytes(StandardCharsets.UTF_8));
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryArchiveView view() throws IOException {
        return StateHistoryArchiveView.scan(source, chain, manifests);
    }

    private byte[] trustedRoot(long height) throws IOException {
        return trust.stateRoot(height).orElseThrow(() -> new TrustUnavailable(trust.describe()
                + " has no block at height " + height + "; try again once it serves that height"));
    }

    private StateHistoryScratch scratch(Path directory) throws IOException {
        try {
            return StateHistoryScratch.create(directory);
        } catch (RocksDBException failure) {
            throw new IOException("cannot open a scratch store at " + directory + ": " + failure.getMessage(),
                    failure);
        }
    }

    private static Answer notAnswered(Status status, long height, byte[] key, String detail) {
        return new Answer(status, height, null, key.clone(), null, null, -1, null, detail);
    }

    static MpfTrie trie(NodeStore store, byte[] root) {
        return Arrays.equals(root, EMPTY_ROOT) ? new MpfTrie(store) : new MpfTrie(store, root);
    }

    static byte[] rootOf(MpfTrie trie) {
        byte[] root = trie.getRootHash();
        return root == null ? EMPTY_ROOT.clone() : root;
    }

    @Override
    public void close() throws IOException {
        synchronized (basesLock) {
            for (Base base : bases.values()) {
                base.store.close();
            }
            bases.clear();
        }
        StateHistorySegment.deleteTree(workDir);
    }

    /** Applies mutations to a trie over a scratch store in fixed-size batches, each written as one RocksDB batch. */
    static final class TrieWriter {
        private final StateHistoryScratch store;
        private final RocksDbNodeStore nodes;
        private final MpfTrie trie;
        private final List<MpfTrie.Mutation> pending = new ArrayList<>(APPLY_BATCH);
        private long pendingBytes;
        private int flushes;

        TrieWriter(StateHistoryScratch store, byte[] root) {
            this.store = store;
            this.nodes = new RocksDbNodeStore(store.db(), store.db().getDefaultColumnFamily());
            this.trie = StateHistoryRebuilder.trie(nodes, root);
        }

        void add(byte[] key, byte[] value) throws Exception {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("stopping");
            }
            pending.add(value == null ? MpfTrie.Mutation.delete(key) : MpfTrie.Mutation.put(key, value));
            pendingBytes += key.length + (value == null ? 0 : value.length);
            if (pending.size() >= APPLY_BATCH || pendingBytes >= APPLY_BATCH_BYTES) {
                flush();
            }
        }

        void flush() throws Exception {
            if (pending.isEmpty()) {
                return;
            }
            try (WriteBatch batch = new WriteBatch()) {
                nodes.withBatch(batch, () -> {
                    trie.applyBatch(pending);
                    return null;
                });
                store.write(batch);
            }
            pending.clear();
            pendingBytes = 0;
            flushes++;
        }

        /** Batches applied so far (tests). */
        int flushes() {
            return flushes;
        }

        byte[] finish() throws Exception {
            flush();
            return rootOf(trie);
        }

        MpfTrie trie() {
            return trie;
        }
    }

    /**
     * Nodes written while verifying stay in memory until they reach {@link #OVERLAY_FLUSH_BYTES}; then only the nodes
     * reachable from the current root are written to disk, so the nodes each height replaces do not accumulate.
     */
    static final class OverlayNodes implements NodeStore {
        private final RocksDbNodeStore durable;
        private final StateHistoryScratch store;
        private final Map<ByteBuffer, byte[]> nodes = new HashMap<>();
        private long bytes;

        OverlayNodes(RocksDbNodeStore durable, StateHistoryScratch store) {
            this.durable = durable;
            this.store = store;
        }

        @Override
        public byte[] get(byte[] key) {
            byte[] node = nodes.get(ByteBuffer.wrap(key));
            return node != null ? node.clone() : durable.get(key);
        }

        @Override
        public void put(byte[] key, byte[] value) {
            if (nodes.put(ByteBuffer.wrap(key.clone()), value.clone()) == null) {
                bytes += key.length + value.length;
            }
        }

        @Override
        public void delete(byte[] key) {
            // Nodes are content-addressed and never deleted while verifying.
        }

        long bytes() {
            return bytes;
        }

        /** Writes the in-memory nodes reachable from {@code root} to disk and forgets every in-memory node. */
        void flush(byte[] root) throws RocksDBException {
            try (WriteBatch batch = new WriteBatch()) {
                ArrayDeque<byte[]> stack = new ArrayDeque<>();
                stack.push(root);
                while (!stack.isEmpty()) {
                    byte[] hash = stack.pop();
                    byte[] node = nodes.remove(ByteBuffer.wrap(hash));
                    if (node == null) {
                        continue;
                    }
                    batch.put(durable.nodesHandle(), durable.keyPrefixer().prefix(hash), node);
                    for (byte[] child : MpfReachableMarks.children(node)) {
                        stack.push(child);
                    }
                    if (batch.getDataSize() >= StateHistoryScratch.BATCH_BYTES) {
                        store.write(batch);
                    }
                }
                store.write(batch);
            }
            nodes.clear();
            bytes = 0;
        }
    }
}
