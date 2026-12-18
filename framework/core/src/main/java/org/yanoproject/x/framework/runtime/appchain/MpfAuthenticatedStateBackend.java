package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.vds.rocksdb.namespace.KeyPrefixer;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.FlushOptions;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.Snapshot;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateIntegrityReport;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** CCL MPF adapter with side-effect-free candidates and external-batch preparation. */
final class MpfAuthenticatedStateBackend implements AuthenticatedStateBackend {
    private static final byte[] EMPTY_ROOT = new byte[32];
    private static final Logger log = LoggerFactory.getLogger(MpfAuthenticatedStateBackend.class);

    private final AppLedgerStore ledger;
    private final RocksDbNodeStore durableNodes;
    /**
     * Committed nodes across blocks, read through by every trie this backend opens over the durable store. Integrity
     * checks, retained-root verification after a prune, pruning itself and the exporter's walker read the store.
     */
    private final MpfNodeCache nodeCache;
    private final StateCommitmentIdentity identity;
    private final StateCommitFaultInjector faults;
    /**
     * Candidates, proofs and reads take the read side. Pruning takes the write side once per pass, briefly, to fix its
     * retained heights and start recording block writes; it marks and sweeps without it.
     */
    private final StampedLock access = new StampedLock();
    /** Serializes pruning passes. Held for a whole pass; never taken by a read or a block. */
    private final ReentrantLock pruning = new ReentrantLock();
    /** The node keys blocks stage while a pruning pass runs; {@code null} when none runs. */
    private volatile WrittenNodes writtenDuringPrune;
    /** Unmarked node keys one sweep step deletes in one write: a few milliseconds of work. */
    static final int SWEEP_STEP_KEYS = 2_048;
    /**
     * Tests only: called on the pruning thread with no lock held, with {@code "mark"} before the mark and
     * {@code "sweep"} before the sweep.
     */
    volatile Consumer<String> pruneHook;
    /** The last pass's mark: nodes marked and the largest pending stack, for its end-of-pass log. */
    private long lastMarkCount;
    private int lastMarkPeakPending;
    /** Export leases (ADR-059 addition 14, design A.2): heights a running export reads, which pruning keeps. */
    private final Set<ExportLease> leases = ConcurrentHashMap.newKeySet();
    /** The node's parallel-execution pool (ADR-067 D11); a candidate keeps the one it was opened with. */
    private volatile ParallelExecution parallel = ParallelExecution.SERIAL;
    /** Flushes applied as one batch, and batches that failed and were replayed by the per-key loop (D7). */
    private final AtomicLong batchFlushes = new AtomicLong();
    private final AtomicLong flushFallbacks = new AtomicLong();
    /** Read-ahead (ADR-067 D6): keys queued, keys read into a cache, and reads a cache answered. */
    private final LongAdder prefetchQueued = new LongAdder();
    private final LongAdder prefetchFilled = new LongAdder();
    private final LongAdder prefetchHits = new LongAdder();
    /** ADR-071 M0: hashes, time and keys of candidate flushes, and trie reads (node-local, no root changes). */
    private final MpfCostCounters cost = new MpfCostCounters();
    /**
     * Value bytes the frozen readers of one candidate may add to its read cache (ADR-067 D6, M2): node-local; past
     * it a trie read is answered but not cached, which costs only speed.
     */
    static final long FROZEN_READ_CACHE_BUDGET_BYTES = 64L * 1024 * 1024;
    private volatile long frozenReadCacheBudgetBytes = FROZEN_READ_CACHE_BUDGET_BYTES;

    MpfAuthenticatedStateBackend(
            AppLedgerStore ledger,
            RocksDbNodeStore durableNodes,
            StateCommitmentIdentity identity,
            StateCommitFaultInjector faults
    ) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.durableNodes = Objects.requireNonNull(durableNodes, "durableNodes");
        this.nodeCache = MpfNodeCache.overCommitted(durableNodes, MpfNodeCache.defaultMaxBytes());
        this.identity = Objects.requireNonNull(identity, "identity");
        this.faults = Objects.requireNonNull(faults, "faults");
        if (!StateCommitmentProfiles.MPF.equals(identity.profile())) {
            throw new IllegalArgumentException("MPF backend requires mpf-blake2b256-v1");
        }
        long watermark = ledger.mpfProofPruneWatermark();
        long completed = ledger.mpfProofGcCompletedWatermark();
        if (watermark < 1 || completed < 0 || completed > watermark
                || (ledger.tipHeight() > 0 && watermark > ledger.tipHeight())) {
            throw new IllegalStateException("Invalid retained MPF proof watermark " + watermark);
        }
    }

    @Override
    public StateCommitmentIdentity identity() {
        return identity;
    }

    /**
     * Selects how later candidates flush their writes (ADR-067 D14): with {@code threads = 0} the per-key loop, as
     * before; above that the trie's batch update over the node's pool. The root is the same either way.
     */
    void useParallelExecution(ParallelExecution parallel) {
        this.parallel = Objects.requireNonNull(parallel, "parallel");
    }

    /** Flushes applied as one batch so far. */
    long batchFlushes() {
        return batchFlushes.get();
    }

    /** Batch flushes that failed and were replayed by the per-key loop so far. */
    long flushFallbacks() {
        return flushFallbacks.get();
    }

    /** Tests only: the per-candidate byte budget of frozen-reader cache fills. */
    void frozenReadCacheBudgetBytes(long bytes) {
        this.frozenReadCacheBudgetBytes = bytes;
    }

    /** Whether later candidates read ahead on {@link CandidateState#prefetch} ({@code threads > 0}). */
    boolean prefetches() {
        return parallel.enabled();
    }

    /** The MPF cost counters of every candidate so far (ADR-071 M0). */
    MpfCostCounters cost() {
        return cost;
    }

    /** {@code [keys queued, keys read ahead, reads answered by a read cache]} of every candidate so far. */
    long[] prefetchCounts() {
        return new long[]{prefetchQueued.sum(), prefetchFilled.sum(), prefetchHits.sum()};
    }

    @Override
    public CandidateState beginCandidate(long baseHeight, byte[] baseRoot, long targetHeight) {
        return beginCandidate(baseHeight, baseRoot, targetHeight, parallel);
    }

    /**
     * A candidate that flushes and reads ahead with {@code parallel} instead of the backend's pool: the explicit
     * serial path ({@link ParallelExecution#SERIAL}) of an ADR-067 D7 retry or a D8 recheck.
     */
    CandidateState beginCandidate(long baseHeight, byte[] baseRoot, long targetHeight, ParallelExecution parallel) {
        Objects.requireNonNull(parallel, "parallel");
        long stamp = access.readLock();
        try {
            byte[] expectedRoot = committedRoot();
            if (baseHeight != ledger.tipHeight() || !Arrays.equals(expectedRoot, baseRoot)) {
                throw new IllegalArgumentException(
                        "candidate base differs from the finalized MPF head");
            }
            if (targetHeight != Math.addExact(baseHeight, 1)) {
                throw new IllegalArgumentException(
                        "candidate target height must immediately follow its base");
            }
            MpfCandidate candidate = new MpfCandidate(
                    baseHeight, expectedRoot, targetHeight, stamp, parallel);
            faults.at(StateCommitFaultInjector.FaultPoint.AFTER_CANDIDATE_OPEN);
            return candidate;
        } catch (RuntimeException | Error failure) {
            access.unlockRead(stamp);
            throw failure;
        }
    }

    @Override
    public Optional<StateSnapshot> snapshot(long height) {
        if (height < 0) {
            return Optional.empty();
        }
        if (height > 0 && !retained(height)) {
            return Optional.empty();
        }
        if (height == 0) {
            return Optional.of(new StateSnapshot(identity, 0, EMPTY_ROOT));
        }
        return ledger.committedStateRoot(height)
                .map(root -> new StateSnapshot(identity, height, root));
    }

    @Override
    public Optional<byte[]> get(long height, byte[] canonicalKey) {
        Objects.requireNonNull(canonicalKey, "canonicalKey");
        long stamp = access.readLock();
        try {
            return snapshot(height).flatMap(snapshot -> {
                if (height == 0) {
                    return Optional.empty();
                }
                return Optional.ofNullable(new MpfTrie(nodeCache, snapshot.stateRoot())
                        .get(canonicalKey));
            });
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public Optional<StateProof> prove(long height, byte[] canonicalKey) {
        Objects.requireNonNull(canonicalKey, "canonicalKey");
        long stamp = access.readLock();
        try {
            return snapshot(height).flatMap(snapshot -> {
                if (height == 0) {
                    return Optional.empty();
                }
                MpfTrie trie = new MpfTrie(nodeCache, snapshot.stateRoot());
                Optional<byte[]> proof = trie.getProofWire(canonicalKey);
                if (proof.isEmpty()) {
                    return Optional.empty();
                }
                byte[] value = trie.get(canonicalKey);
                return Optional.of(new StateProof(
                        snapshot,
                        canonicalKey,
                        value,
                        value != null ? StateProof.Presence.PRESENT : StateProof.Presence.ABSENT,
                        identity.profile().proofEncodingId(),
                        proof.orElseThrow()));
            });
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public StateIntegrityReport verifyIntegrity() {
        long stamp = access.readLock();
        try {
            long height = ledger.tipHeight();
            byte[] root = committedRoot();
            boolean rootPresent = Arrays.equals(root, EMPTY_ROOT) || durableNodes.get(root) != null;
            boolean valid = ledger.verifyIntegrity() && rootPresent;
            return new StateIntegrityReport(identity, height, root, valid,
                    valid
                            ? "tip block, committed MPF root, and root node agree"
                            : "tip block, committed MPF root, or root node differ");
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public long oldestProvableHeight() {
        return ledger.tipHeight() == 0 ? 0 : ledger.mpfProofPruneWatermark();
    }

    /**
     * Whether the trie version of {@code height} is stored: inside the window (at or above the prune watermark), or
     * an anchored height pruning pinned below it (ADR-071 D9, I14).
     */
    boolean retained(long height) {
        return height >= oldestProvableHeight() || ledger.mpfProofPinned(height);
    }

    /**
     * {@link #retained(long)} read under the state read lock: a pruning pass that already started has recorded its
     * watermark and pins, and one that starts later reads its pins after this returns. For a caller that registers a
     * pin and then needs to know whether the version is still stored.
     */
    boolean retainedNow(long height) {
        long stamp = access.readLock();
        try {
            return retained(height);
        } finally {
            access.unlockRead(stamp);
        }
    }

    /**
     * Recomputes, under the backend's write lock (no candidate open, so no block can commit meanwhile), the height to
     * prune below from the committed state at the locked tip: a retention decision read before the lock may predate a
     * block that changed it.
     */
    @FunctionalInterface
    interface LockedRetention {
        long retainFrom(long tip, AppStateReader committed);
    }

    @Override
    public int pruneBefore(long retainFromHeight) {
        return pruneBefore(retainFromHeight, null, () -> new long[0], StorageTierSettings.DEFAULT_MARK_THREADS);
    }

    /**
     * {@link #pruneBefore(long)}, with {@code recheck} applied under the write lock: the prune goes no further than it
     * allows, and prunes nothing when it allows nothing or only heights already pruned. Below the retained height it
     * keeps the versions of {@code pinned} (ADR-071 D9, I14: the anchored heights from the latest L1-stable anchor on)
     * that are still stored, and drops every earlier pin. {@code pinned} is read under the write lock, so a pin
     * registered before the pass takes the lock is honoured. The mark uses {@code markThreads} workers.
     *
     * <p>A pass holds the exclusive state lock only for its start: it decides the retained heights at the locked tip,
     * durably advances the watermark and the pins, starts recording the node keys later blocks stage, and takes a
     * RocksDB snapshot. It then marks every node reachable from the retained roots and sweeps the snapshot's unmarked
     * nodes with no state lock held, so blocks, candidates, reads and proofs carry on meanwhile. Admission reads and
     * proofs never wait on a sweep step. A block's {@code stage} waits at most for the one step in progress (one
     * write of up to {@link #SWEEP_STEP_KEYS} deletes, milliseconds): the record lock is fair, so a waiting block
     * goes before the sweep's next step. Why that is safe:</p>
     * <ul>
     *   <li>A block's new root references only nodes it writes and nodes reachable from its base root, the tip; by
     *   induction from the locked tip, whose root is retained, every node a later root reaches is marked or was staged
     *   by a later block. Each sweep step skips every staged key, so a node a later block wrote again (nodes are
     *   content-addressed, so an identical subtree has the same keys) stays. A key recorded after a step checked it is
     *   written by its block after that step's delete, because the record precedes the block's write and the check
     *   and the delete are one step under the record lock; the block's write then stores it again.</li>
     *   <li>The trie writes every node it creates (it never skips a node because a copy is stored), and a block's
     *   overlay stages them all, so every such key is recorded.</li>
     *   <li>A node created after the snapshot is not visible to the sweep. Reads of a pruned height are refused by
     *   the watermark, which moves before any delete; every other read reaches only kept nodes.</li>
     *   <li>Each step drops exactly the nodes it deleted from the node cache, so every cached node is also stored.</li>
     *   <li>A process death or a stop mid-pass leaves deleted nodes that no retained root reaches, a watermark that
     *   can only under-claim, and a mark column family that the next open drops; the next pass completes the sweep.
     *   The sweep's deletes skip the write-ahead log, so a process death can undo the latest of them: that only
     *   leaves more unreachable nodes for the next pass, which scans every node again. A pass flushes its deletes
     *   before it records its completion.</li>
     * </ul>
     */
    int pruneBefore(long requestedHeight, LockedRetention recheck, Supplier<long[]> pinned, int markThreads) {
        pruning.lock();
        try {
            return prunePass(requestedHeight, recheck, pinned, markThreads);
        } finally {
            pruning.unlock();
        }
    }

    private int prunePass(long requestedHeight, LockedRetention recheck, Supplier<long[]> pinned,
                          int markThreads) {
        RocksDB db = durableNodes.db();
        long tip;
        long retainFromHeight = requestedHeight;
        long[] pins;
        WrittenNodes written;
        Snapshot snapshot;
        long stamp = access.writeLock();
        try {
            tip = ledger.tipHeight();
            long current = oldestProvableHeight();
            if (recheck != null) {
                long allowed = recheck.retainFrom(tip, lockedReader(tip));
                if (allowed < retainFromHeight) {
                    if (allowed <= 0 || allowed <= current) {
                        return 0;
                    }
                    retainFromHeight = allowed;
                }
            }
            // Export leases, honored under the write lock: no export loses the roots it is walking.
            long leased = lowestActiveLease(tip);
            if (leased < retainFromHeight) {
                if (leased <= current) {
                    return 0;
                }
                retainFromHeight = leased;
            }
            if (retainFromHeight < current) {
                throw new IllegalArgumentException(
                        "MPF proof pruning cannot restore an older proof height");
            }
            if (retainFromHeight < 1 || retainFromHeight > tip) {
                throw new IllegalArgumentException(
                        "MPF proof retain height must be between 1 and the finalized tip");
            }
            // The pins are read here, under the write lock, so they include every pin registered before this point.
            // A pin can only keep a version that is still stored: one inside the current window, or one kept before.
            long[] requestedPins = Objects.requireNonNull(pinned.get(), "pinned heights");
            long[] previousPins = ledger.mpfProofPinnedHeights();
            long finalRetainFrom = retainFromHeight;
            pins = Arrays.stream(requestedPins)
                    .filter(height -> height >= 1 && height < finalRetainFrom
                            && (height >= current || Arrays.binarySearch(previousPins, height) >= 0))
                    .sorted().distinct().toArray();
            if (retainFromHeight == current && Arrays.equals(pins, previousPins)
                    && ledger.mpfProofGcCompletedWatermark() >= retainFromHeight) {
                return 0;
            }
            if (retainFromHeight == 1) {
                // No version lies below height 1 (so no pin either): nothing to sweep, the range is complete.
                ledger.completeMpfProofGc(1);
                return 0;
            }

            // Advance the visible boundary and the pinned set first. A process death can under-claim retained
            // roots, but can never advertise a root that a partly completed sweep removed.
            ledger.replaceMpfProofPinnedHeights(pins);
            if (retainFromHeight > current) {
                ledger.advanceMpfProofPruneWatermark(retainFromHeight);
            }
            // Only a pass that sweeps allocates the filter. No block is between staging and its write here, so every
            // later write is recorded or postdates the snapshot.
            written = new WrittenNodes();
            writtenDuringPrune = written;
            snapshot = db.getSnapshot();
        } finally {
            access.unlockWrite(stamp);
        }

        long passStartedAt = System.nanoTime();
        List<StateSnapshot> retained;
        long deleted;
        try {
            retained = retainedVersions(pins, retainFromHeight, tip);
            deleted = markAndSweep(db, snapshot, retained, written, markThreads);
        } finally {
            writtenDuringPrune = null;
            db.releaseSnapshot(snapshot);
        }
        verifyRetainedRoots(retained);
        verifyTip();
        // No manual compaction: the deletes are complete and durable. Their space comes back as automatic compaction
        // processes them, later than the pass (on an idle node, once writes resume). A pass that waited on a
        // full-range manual compaction could keep every later pass waiting with it.
        ledger.completeMpfProofGc(retainFromHeight);
        log.info("MPF proof pruning pass below height {}: {} retained versions, {} nodes marked (peak pending {}), "
                        + "{} nodes deleted in {} ms", retainFromHeight, retained.size(), lastMarkCount,
                lastMarkPeakPending, deleted, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - passStartedAt));
        return deleted > Integer.MAX_VALUE ? Integer.MAX_VALUE : Math.toIntExact(deleted);
    }

    /** The versions a pass keeps: the pins, then every height from {@code retainFrom} to the locked tip. */
    private List<StateSnapshot> retainedVersions(long[] pins, long retainFrom, long tip) {
        List<StateSnapshot> retained = new ArrayList<>();
        for (long height : pins) {
            retained.add(ledger.block(height)
                    .map(AppBlock::stateRoot)
                    .map(root -> new StateSnapshot(identity, height, root))
                    .orElseThrow(() -> new IllegalStateException(
                            "Missing finalized app block while pinning MPF root at height " + height)));
        }
        for (long height = retainFrom; height <= tip; height++) {
            long retainedHeight = height;
            retained.add(ledger.block(retainedHeight)
                    .map(AppBlock::stateRoot)
                    .map(root -> new StateSnapshot(identity, retainedHeight, root))
                    .orElseThrow(() -> new IllegalStateException(
                            "Missing finalized app block while retaining MPF root at height " + retainedHeight)));
        }
        return retained;
    }

    /**
     * Marks every node reachable from {@code retained} into a temporary column family, then deletes the snapshot's
     * unmarked nodes in steps of {@link #SWEEP_STEP_KEYS}; returns how many it deleted. No state lock is held. The mark
     * workers and the sweep each keep a {@link PruningPace}. An interrupt of the calling thread stops the pass, mark or
     * sweep, within a step, with an {@link IllegalStateException} and the interrupt flag set.
     *
     * <p>Marking is bounded-memory ({@link MpfReachableMarks}). It walks the newest version first: the total work
     * does not depend on the order, but the tip's nodes are the ones live reads also touch, and every older version
     * then mostly reaches nodes already marked.</p>
     */
    private long markAndSweep(RocksDB db, Snapshot snapshot, List<StateSnapshot> retained, WrittenNodes written,
                              int markThreads) {
        ColumnFamilyHandle nodes = durableNodes.nodesHandle();
        KeyPrefixer prefixer = durableNodes.keyPrefixer();
        List<byte[]> roots = retained.stream()
                .map(StateSnapshot::stateRoot)
                .filter(root -> !Arrays.equals(root, EMPTY_ROOT))
                .toList();
        try {
            for (byte[] root : roots) {
                // A retained root without its node would mark nothing below it; refuse before anything is deleted.
                if (db.get(nodes, prefixer.prefix(root)) == null) {
                    throw new IllegalStateException("Retained MPF root has no stored node");
                }
            }
            hook("mark");
            long deleted = 0;
            try (MpfReachableMarks marks = MpfReachableMarks.create(db)) {
                marks.markReachable(nodes, prefixer, snapshot, roots.reversed(), markThreads);
                lastMarkCount = marks.marked();
                lastMarkPeakPending = marks.peakPending();
                hook("sweep");
                int nodeKeyLength = prefixer.namespaceStart().length + EMPTY_ROOT.length;
                List<byte[]> step = new ArrayList<>(SWEEP_STEP_KEYS);
                PruningPace pace = new PruningPace();
                Thread sweeper = Thread.currentThread();
                BooleanSupplier stopped = sweeper::isInterrupted;
                // The scan reads every node once: filling the block cache with them would only evict what blocks read.
                try (ReadOptions options = prefixer.createNamespaceScanReadOptions();
                     RocksIterator iterator = db.newIterator(nodes,
                             options.setSnapshot(snapshot).setFillCache(false))) {
                    for (iterator.seek(prefixer.namespaceStart()); iterator.isValid(); iterator.next()) {
                        if (!pace.pace(stopped)) {
                            // A stop (the runtime shutting down): what is deleted so far is unreachable; the next
                            // pass completes the sweep. The interrupt flag stays set for the caller.
                            throw new IllegalStateException("MPF pruning pass stopped by an interrupt");
                        }
                        byte[] key = iterator.key();
                        if (!prefixer.hasCorrectPrefix(key)) {
                            break;
                        }
                        if (key.length != nodeKeyLength) {
                            continue;
                        }
                        byte[] hash = prefixer.unprefix(key);
                        if (!marks.contains(hash)) {
                            step.add(hash);
                            if (step.size() == SWEEP_STEP_KEYS) {
                                deleted += deleteStep(db, step, written);
                                step.clear();
                            }
                        }
                    }
                    iterator.status();
                }
                deleted += deleteStep(db, step, written);
            }
            // The deletes skip the write-ahead log: flush them, so a completed pass is also durable.
            try (FlushOptions flush = new FlushOptions().setWaitForFlush(true)) {
                db.flush(flush, nodes);
            }
            return deleted;
        } catch (RocksDBException failure) {
            throw new RuntimeException("MPF reachability pruning failed", failure);
        }
    }

    /**
     * One sweep step: under {@code written}'s record lock, deletes every key of {@code hashes} no block staged since
     * the pass began, and drops each deleted key from the node cache (also after a failed write).
     *
     * <p>The write skips the write-ahead log: a block's synced commit then never writes the sweep's deletes to disk
     * with its own, and a process death that loses some of them only leaves unreachable nodes for the next pass.</p>
     */
    private long deleteStep(RocksDB db, List<byte[]> hashes, WrittenNodes written) throws RocksDBException {
        if (hashes.isEmpty()) {
            return 0;
        }
        ColumnFamilyHandle nodes = durableNodes.nodesHandle();
        KeyPrefixer prefixer = durableNodes.keyPrefixer();
        List<byte[]> deleting = new ArrayList<>(hashes.size());
        written.lock.lock();
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setDisableWAL(true)) {
            for (byte[] hash : hashes) {
                if (!written.contains(hash)) {
                    batch.delete(nodes, prefixer.prefix(hash));
                    deleting.add(hash);
                }
            }
            db.write(options, batch);
            return deleting.size();
        } finally {
            try {
                deleting.forEach(nodeCache::invalidate);
            } finally {
                written.lock.unlock();
            }
        }
    }

    private void hook(String phase) {
        Consumer<String> hook = pruneHook;
        if (hook != null) {
            hook.accept(phase);
        }
    }

    /** Verifies the committed tip's root after a pass, under a read lock so the tip and its root agree. */
    private void verifyTip() {
        long stamp = access.readLock();
        try {
            long tip = ledger.tipHeight();
            if (tip > 0) {
                verifyRetainedRoots(List.of(new StateSnapshot(identity, tip, committedRoot())));
            }
        } finally {
            access.unlockRead(stamp);
        }
    }

    /**
     * The node keys blocks stage while a pruning pass runs, in a fixed Bloom filter of {@link #BITS} bits and
     * {@link #PROBES} probes. It is allocated once, by a pass that will sweep, and preallocated: recording never grows
     * or rehashes it. A node key is a Blake2b-256 output: its four 8-byte words are
     * the four probes, masked to the filter's size; a key of another length is first hashed with SHA-256. There is no
     * false negative; a false positive only keeps an unreachable node until a later pass (about 3 in 100,000 at 10
     * million recorded keys). Its fair {@link #lock} orders a block's record before its write against a sweep step's
     * check-and-delete, and lets a waiting block in before the sweep's next step.
     */
    static final class WrittenNodes {
        /** 2^29 bits: a 64 MiB {@code long[]}. */
        static final int BITS_LOG2 = 29;
        static final long BITS = 1L << BITS_LOG2;
        static final int PROBES = 4;
        private static final long MASK = BITS - 1;
        private final long[] words = new long[(int) (BITS / Long.SIZE)];
        /** Fair: a block waiting to record gets the lock before the sweep's next step does. */
        final ReentrantLock lock = new ReentrantLock(true);

        void record(Collection<byte[]> hashes) {
            lock.lock();
            try {
                for (byte[] hash : hashes) {
                    byte[] key = digest(hash);
                    for (int probe = 0; probe < PROBES; probe++) {
                        long bit = bit(key, probe);
                        words[(int) (bit >>> 6)] |= 1L << bit;
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        boolean contains(byte[] hash) {
            lock.lock();
            try {
                return mayContain(hash);
            } finally {
                lock.unlock();
            }
        }

        private boolean mayContain(byte[] hash) {
            byte[] key = digest(hash);
            for (int probe = 0; probe < PROBES; probe++) {
                long bit = bit(key, probe);
                if ((words[(int) (bit >>> 6)] & (1L << bit)) == 0) {
                    return false;
                }
            }
            return true;
        }

        /** Probe {@code probe}: the {@code probe}-th 8-byte word of the 32-byte key, masked to the filter's size. */
        private static long bit(byte[] key, int probe) {
            long value = 0;
            for (int index = probe * Long.BYTES; index < (probe + 1) * Long.BYTES; index++) {
                value = (value << 8) | (key[index] & 0xFF);
            }
            return value & MASK;
        }

        /** The key itself when it is a 32-byte hash; otherwise its SHA-256, so every key gives four probe words. */
        private static byte[] digest(byte[] hash) {
            if (hash.length == PROBES * Long.BYTES) {
                return hash;
            }
            try {
                return MessageDigest.getInstance("SHA-256").digest(hash);
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("SHA-256 is unavailable", unavailable);
            }
        }
    }

    /**
     * Registers an export lease on {@code height} under a brief read lock, after checking that its proofs are still
     * retained (design A.2). Pruning then keeps every height from the lowest active lease on, until the lease is
     * closed or the tip passes {@code tipAtAcquire + maxAgeBlocks}, when it expires and pruning ignores it.
     *
     * @throws IllegalStateException when {@code height} is no longer provable: the export must restart at a newer
     *                               height
     */
    ExportLease acquireExportLease(long height, long maxAgeBlocks) {
        if (maxAgeBlocks < 1) {
            throw new IllegalArgumentException("lease age must be positive");
        }
        long stamp = access.readLock();
        try {
            long tip = ledger.tipHeight();
            if (height < 1 || height > tip || !retained(height)) {
                throw new IllegalStateException("state at height " + height + " is not retained (provable "
                        + oldestProvableHeight() + ".." + tip + ")");
            }
            long expiresAfterTip = tip > Long.MAX_VALUE - maxAgeBlocks ? Long.MAX_VALUE : tip + maxAgeBlocks;
            ExportLease lease = new ExportLease(height, expiresAfterTip);
            leases.add(lease);
            return lease;
        } finally {
            access.unlockRead(stamp);
        }
    }

    /** The lowest height an active lease holds, dropping expired leases; {@code Long.MAX_VALUE} without one. */
    private long lowestActiveLease(long tip) {
        long lowest = Long.MAX_VALUE;
        for (ExportLease lease : leases) {
            if (tip > lease.expiresAfterTip) {
                lease.expired = true;
                leases.remove(lease);
            } else {
                lowest = Math.min(lowest, lease.height);
            }
        }
        return lowest;
    }

    /** One export lease: the height it keeps, until it is closed or expires. */
    final class ExportLease implements AutoCloseable {
        private final long height;
        private final long expiresAfterTip;
        private volatile boolean expired;

        private ExportLease(long height, long expiresAfterTip) {
            this.height = height;
            this.expiresAfterTip = expiresAfterTip;
        }

        long height() {
            return height;
        }

        /**
         * True while pruning still honors the lease: not closed, and the committed tip not past its deadline. Expiry
         * is visible from the tip at once, before any prune drops the lease.
         */
        boolean active() {
            return !expired && leases.contains(this) && ledger.tipHeight() <= expiresAfterTip;
        }

        /** The last committed tip at which the lease still holds. */
        long expiresAfterTip() {
            return expiresAfterTip;
        }

        @Override
        public void close() {
            leases.remove(this);
        }
    }

    /** The node store the walker reads; nodes are immutable by hash. */
    RocksDbNodeStore nodes() {
        return durableNodes;
    }

    /** The cross-block node cache (node-local; never part of a root, proof or digest). */
    MpfNodeCache nodeCache() {
        return nodeCache;
    }

    /** The committed state at {@code tip}, read without the lock: only for a caller that holds it. */
    private AppStateReader lockedReader(long tip) {
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                Objects.requireNonNull(key, "key");
                return tip == 0 ? Optional.empty() : snapshot(tip).flatMap(snapshot -> Optional.ofNullable(
                        new MpfTrie(nodeCache, snapshot.stateRoot()).get(key)));
            }

            @Override
            public byte[] stateRoot() {
                return committedRoot();
            }

            @Override
            public long committedHeight() {
                return tip;
            }
        };
    }

    private void verifyRetainedRoots(List<StateSnapshot> retained) {
        byte[] markerKey = StateCommitmentIdentity.markerKey();
        byte[] markerValue = identity.canonicalBytes();
        for (StateSnapshot snapshot : retained) {
            MpfTrie trie = new MpfTrie(durableNodes, snapshot.stateRoot());
            byte[] value = trie.get(markerKey);
            Optional<byte[]> proof = trie.getProofWire(markerKey);
            if (!Arrays.equals(value, markerValue) || proof.isEmpty()
                    || !trie.verifyProofWire(snapshot.stateRoot(), markerKey, markerValue,
                    true, proof.orElseThrow())) {
                throw new IllegalStateException(
                        "Retained MPF root failed verification at height " + snapshot.height());
            }
        }
    }

    private byte[] committedRoot() {
        byte[] root = ledger.stateRoot();
        return root != null ? root : EMPTY_ROOT.clone();
    }

    /**
     * A candidate's writes are kept in a buffer, last write per key, and reach the trie only when the root is needed
     * ({@link #stateRoot()} or {@link #prepare()}). A key written many times in a block then costs one trie update
     * instead of one per write. The root depends only on the final key set, so it is the same as applying every write
     * as it comes; nothing about the commitment, its encoding or the genesis-selected configuration changes.
     *
     * <p>Read-ahead (ADR-067 D6, M1). {@link #prefetch} reads base values into a concurrent, block-scoped read cache on
     * the node's pool while the machine runs. A read answers from, in order: the write buffer; the flushed-value layer,
     * which keeps the final value (or deletion) of every key flushed earlier in the block for the rest of it; the read
     * cache; and the trie. Every key the block changed is therefore answered above the cache, before or after a flush,
     * so a cached base value is only ever returned for a key the block has not changed, whose value is still the base
     * value. Read-ahead is stopped and joined before every flush and before the candidate is prepared or discarded: no
     * new key is claimed and every in-flight read has ended, so no pool thread reads the node overlay while the flush
     * writes it, or after the candidate is released. Reads and roots are the same with read-ahead on or off.</p>
     *
     * <p>A fill reads at the trie's root when {@link #prefetch} was called, which after a mid-block flush is not the
     * block's base root. That is equivalent: a key the block changed before the call is skipped, and one it changes
     * later is answered above the cache; a key the block has not changed holds its base value at every intermediate
     * root. Like every candidate method but the fills themselves, {@link #prefetch} runs on the engine thread: the
     * write buffer, the flushed-value layer and the list of runs are plain fields.</p>
     */
    private final class MpfCandidate implements CandidateState {
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        private final OverlayNodeStore overlay;
        private final MpfTrie trie;
        /** Blake2b-256 calls of {@link #trie}; read around a flush, when no other thread uses this trie. */
        private final LongAdder hashes = new LongAdder();
        private final ParallelExecution parallel;
        /** Pending writes in first-write order: a value, or {@code null} for a delete. */
        private final LinkedHashMap<ByteKey, byte[]> pending = new LinkedHashMap<>();
        /**
         * The final value of every key flushed in this block, {@code null} for a delete; it shadows the read cache. At
         * {@link #prepare()} it is the block's write set, which the prepared commit takes over when the ledger captures
         * write records (ADR-076 D3).
         */
        private HashMap<ByteKey, byte[]> flushed = new HashMap<>();
        /** Base values read ahead by pool threads (ADR-067 D6), empty for a key the base does not hold. */
        private final ConcurrentHashMap<ByteKey, Optional<byte[]>> readCache = new ConcurrentHashMap<>();
        /** Read-ahead runs started since the last stop; engine thread only. */
        private final List<Prefetch> prefetches = new ArrayList<>();
        /** Value bytes frozen readers have added to the read cache; bounded by the backend's budget. */
        private final AtomicLong frozenCacheBytes = new AtomicLong();
        private final long frozenCacheBudget = frozenReadCacheBudgetBytes;
        /** ADR-067 D6 (M2): keys put or deleted since the last {@link #concurrentReader()}; null until one opens. */
        private Set<ByteKey> sinceFreeze;
        /** The reader opened last; retired before the trie, the node overlay or the flushed-value layer changes. */
        private FrozenReader frozen;
        private long accessStamp;
        private boolean closed;

        private MpfCandidate(long baseHeight, byte[] baseRoot, long targetHeight,
                             long accessStamp, ParallelExecution parallel) {
            this.baseHeight = baseHeight;
            this.baseRoot = baseRoot.clone();
            this.targetHeight = targetHeight;
            this.accessStamp = accessStamp;
            this.overlay = new OverlayNodeStore(nodeCache);
            // The same Blake2b-256 trie as MpfTrie(store[, root]), with its hash calls counted (ADR-071 M0).
            this.trie = new MpfTrie(overlay, MpfCostCounters.counting(hashes),
                    baseHeight == 0 && Arrays.equals(baseRoot, EMPTY_ROOT) ? null : baseRoot);
            this.parallel = parallel;
            this.trie.setParallelBatch(parallel.enabled());
        }

        @Override
        public long baseHeight() {
            return baseHeight;
        }

        @Override
        public byte[] baseRoot() {
            return baseRoot.clone();
        }

        @Override
        public long targetHeight() {
            return targetHeight;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            ensureOpen();
            ByteKey canonical = new ByteKey(requireKey(key));
            if (pending.containsKey(canonical)) {
                byte[] value = pending.get(canonical);
                return value == null ? Optional.empty() : Optional.of(value.clone());
            }
            if (flushed.containsKey(canonical)) {
                byte[] value = flushed.get(canonical);
                return value == null ? Optional.empty() : Optional.of(value.clone());
            }
            Optional<byte[]> cached = readCache.get(canonical);
            if (cached != null) {
                prefetchHits.increment();
                return cached.map(byte[]::clone);
            }
            long startedAt = System.nanoTime();
            byte[] value = trie.get(canonical.bytes());
            cost.stateRead(System.nanoTime() - startedAt);
            return Optional.ofNullable(value);
        }

        /**
         * Starts reading the base values of {@code keys} on the node's pool and returns at once. Keys the block already
         * changed or already read ahead are skipped. Each pool thread claims keys one at a time and reads them through
         * its own trie handle at the trie's current root, over the node overlay and, below it, the node cache; the
         * overlay receives no write until the read-ahead is stopped, and every fill runs under the candidate's read
         * stamp, which it cannot outlive. With {@code threads = 0} it does nothing; with
         * {@code threads = 1} the calling thread reads the keys before it returns. Advisory: a failure only leaves keys
         * unread, which the trie then answers.
         */
        @Override
        public void prefetch(Collection<byte[]> keys) {
            if (closed || !parallel.enabled() || keys == null || keys.isEmpty()) {
                return;
            }
            try {
                // A calling thread inside a store batch session must keep its reads; then nothing is read ahead.
                if (!overlay.supportsConcurrentReads()) {
                    return;
                }
                List<ByteKey> wanted = new ArrayList<>(keys.size());
                Set<ByteKey> seen = new HashSet<>();
                for (byte[] key : keys) {
                    if (key == null || key.length == 0) continue;
                    ByteKey canonical = new ByteKey(key);
                    if (pending.containsKey(canonical) || flushed.containsKey(canonical)
                            || readCache.containsKey(canonical) || !seen.add(canonical)) {
                        continue;
                    }
                    wanted.add(canonical);
                }
                if (wanted.isEmpty()) {
                    return;
                }
                prefetchQueued.add(wanted.size());
                Prefetch run = new Prefetch(wanted, trie.getRootHash());
                prefetches.add(run); // before any fill starts, so every stop joins it
                run.start(parallel.executor(), Math.max(1, parallel.threads() - 1));
            } catch (RuntimeException failure) {
                log.debug("Read-ahead of {} keys at height {} not started", keys.size(), targetHeight, failure);
            }
        }

        /**
         * Stops every read-ahead run and waits until none of its reads is in flight. Only then may the trie and the
         * node overlay change, or the candidate be released.
         */
        private void stopPrefetch() {
            if (prefetches.isEmpty()) {
                return;
            }
            prefetches.forEach(Prefetch::stop);
            prefetches.forEach(Prefetch::join);
            prefetches.clear();
        }

        /** One read-ahead run: keys claimed one at a time by up to {@code workers} pool threads. */
        private final class Prefetch {
            private final List<ByteKey> keys;
            private final byte[] root;
            private final AtomicInteger next = new AtomicInteger();
            private final AtomicInteger running = new AtomicInteger();
            private volatile boolean stopped;

            private Prefetch(List<ByteKey> keys, byte[] root) {
                this.keys = keys;
                this.root = root;
            }

            /**
             * Submits up to {@code workers} fills. Each submission is counted before it is handed over and released
             * exactly once, by the fill's own {@code finally} or, when the hand-over fails, here: an executor may run
             * the fill inline and still throw. A rejection leaves the rest to the fills already started; an
             * {@link Error} (a worker thread that cannot be created) is rethrown once its count is released, so a
             * later stop never waits for a fill that was never started.
             */
            private void start(Executor executor, int workers) {
                int tasks = Math.min(workers, keys.size());
                for (int i = 0; i < tasks && !stopped; i++) {
                    AtomicBoolean released = new AtomicBoolean();
                    running.incrementAndGet();
                    try {
                        executor.execute(() -> fill(released));
                    } catch (RuntimeException rejected) {
                        // No idle worker (or the pool is closing): the threads already started read the rest.
                        release(released);
                        return;
                    } catch (Error failure) {
                        release(released);
                        throw failure;
                    }
                }
            }

            private void fill(AtomicBoolean released) {
                try {
                    // A trie handle per thread: the candidate's own trie is the engine thread's.
                    MpfTrie reader = new MpfTrie(overlay, root);
                    int index;
                    while (!stopped && (index = next.getAndIncrement()) < keys.size()) {
                        ByteKey key = keys.get(index);
                        if (readCache.putIfAbsent(key, Optional.ofNullable(reader.get(key.bytes()))) == null) {
                            prefetchFilled.increment();
                        }
                    }
                } catch (RuntimeException failure) {
                    // Advisory: the keys left unread are read from the trie when the block asks for them.
                    log.debug("Read-ahead at height {} stopped early", targetHeight, failure);
                } finally {
                    release(released);
                }
            }

            private void release(AtomicBoolean released) {
                if (released.compareAndSet(false, true) && running.decrementAndGet() == 0) {
                    synchronized (this) {
                        notifyAll();
                    }
                }
            }

            private void stop() {
                stopped = true;
            }

            /** Waits, uninterruptibly, until no read of this run is in flight. */
            private void join() {
                boolean interrupted = false;
                synchronized (this) {
                    while (running.get() > 0) {
                        try {
                            wait();
                        } catch (InterruptedException interruption) {
                            interrupted = true;
                        }
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void put(byte[] key, byte[] value) {
            ensureOpen();
            ByteKey canonical = new ByteKey(requireKey(key));
            pending.put(canonical, Objects.requireNonNull(value, "value").clone());
            if (sinceFreeze != null) {
                sinceFreeze.add(canonical);
            }
        }

        @Override
        public void delete(byte[] key) {
            ensureOpen();
            ByteKey canonical = new ByteKey(requireKey(key));
            pending.put(canonical, null);
            if (sinceFreeze != null) {
                sinceFreeze.add(canonical);
            }
        }

        /**
         * ADR-067 D6 (M2). Seals the write buffer as it stands now into the reader (a copy of its entries; the values
         * are never mutated) and starts tracking the keys written after it, which {@link #writtenSinceFreeze} answers.
         * The reader answers from the sealed writes, the flushed-value layer, the read cache and the trie at the root
         * of the last flush, through a trie handle per reading thread over the node overlay and, below it, the node
         * cache, under the candidate's read stamp. The sealed writes and the read cache stay above the node cache,
         * which holds committed nodes only.
         * Nothing writes the overlay, the trie or the flushed-value layer while the reader is live: every root
         * computation, prepare and discard retires it first, waiting for reads in flight; a later read throws.
         */
        @Override
        public Optional<AppStateReader> concurrentReader() {
            ensureOpen();
            // A calling thread inside a store batch session must keep its reads; then there is no concurrent reader.
            if (!overlay.supportsConcurrentReads()) {
                return Optional.empty();
            }
            retireFrozen();
            FrozenReader reader = new FrozenReader(new HashMap<>(pending), trie.getRootHash());
            frozen = reader;
            sinceFreeze = new HashSet<>();
            return Optional.of(reader);
        }

        @Override
        public boolean writtenSinceFreeze(byte[] key) {
            ensureOpen();
            if (sinceFreeze == null) {
                throw new IllegalStateException("no concurrent reader was opened on this candidate");
            }
            return sinceFreeze.contains(new ByteKey(requireKey(key)));
        }

        private void retireFrozen() {
            FrozenReader reader = frozen;
            if (reader != null) {
                frozen = null;
                reader.retire();
            }
        }

        /** A read-only view of the candidate at one moment, for concurrent reads (ADR-067 D6). */
        private final class FrozenReader implements AppStateReader {
            private final Map<ByteKey, byte[]> sealed;
            private final byte[] root;
            /** Trie handles not in use; a handle is used by one thread at a time. */
            private final ConcurrentLinkedQueue<MpfTrie> handles = new ConcurrentLinkedQueue<>();
            private final AtomicInteger inFlight = new AtomicInteger();
            private volatile boolean retired;

            private FrozenReader(Map<ByteKey, byte[]> sealed, byte[] root) {
                this.sealed = sealed;
                this.root = root;
            }

            @Override
            public Optional<byte[]> get(byte[] key) {
                ByteKey canonical = new ByteKey(requireKey(key));
                inFlight.incrementAndGet();
                try {
                    if (retired) {
                        throw new IllegalStateException("concurrent reader retired: the candidate has moved on");
                    }
                    if (sealed.containsKey(canonical)) {
                        byte[] value = sealed.get(canonical);
                        return value == null ? Optional.empty() : Optional.of(value.clone());
                    }
                    if (flushed.containsKey(canonical)) {
                        byte[] value = flushed.get(canonical);
                        return value == null ? Optional.empty() : Optional.of(value.clone());
                    }
                    Optional<byte[]> cached = readCache.get(canonical);
                    if (cached != null) {
                        prefetchHits.increment();
                        return cached.map(byte[]::clone);
                    }
                    MpfTrie handle = handles.poll();
                    if (handle == null) {
                        handle = new MpfTrie(overlay, root);
                    }
                    long startedAt = System.nanoTime();
                    byte[] value = handle.get(canonical.bytes());
                    cost.stateRead(System.nanoTime() - startedAt);
                    handles.offer(handle);
                    // Not in the block's writes when frozen, so this is still the key's base value: it warms the
                    // read cache the calling thread consults below them, as a read-ahead fill would. A later write
                    // shadows it there; a flush retires this reader before anything moves.
                    if (admitToReadCache(value) && readCache.putIfAbsent(canonical, Optional.ofNullable(value)) == null) {
                        prefetchFilled.increment();
                    }
                    return value == null ? Optional.empty() : Optional.of(value.clone());
                } finally {
                    inFlight.decrementAndGet();
                }
            }

            @Override
            public byte[] stateRoot() {
                throw new UnsupportedOperationException("a concurrent candidate reader has no state root");
            }

            @Override
            public long committedHeight() {
                return baseHeight;
            }

            /** Reserves room for one value in the block's read cache, or refuses when the budget is spent. */
            private boolean admitToReadCache(byte[] value) {
                long size = 64L + (value != null ? value.length : 0);
                long used;
                do {
                    used = frozenCacheBytes.get();
                    if (used + size > frozenCacheBudget) {
                        return false;
                    }
                } while (!frozenCacheBytes.compareAndSet(used, used + size));
                return true;
            }

            /** Refuses later reads and waits until no read is in flight. */
            private void retire() {
                retired = true;
                while (inFlight.get() > 0) {
                    Thread.onSpinWait();
                }
                handles.clear();
            }
        }

        @Override
        public byte[] stateRoot() {
            ensureOpen();
            stopPrefetch();
            retireFrozen();
            flush();
            byte[] root = trie.getRootHash();
            return root != null ? root : EMPTY_ROOT.clone();
        }

        /**
         * Applies every pending write to the trie, in first-write order, and only then forgets them: a failure part way
         * leaves them all pending, and applying them again gives the same trie. A delete is always applied, whatever the
         * key's current presence.
         *
         * <p>With parallel execution on (ADR-067 D14) the writes go to the trie as one batch: the subtrees under the
         * root's children are updated on the node's pool, the calling thread included, and their new nodes are written
         * to the overlay in nibble order. The overlay declares concurrent reads (it receives no writes while the
         * subtrees are updated, and holds no thread-bound store session). When the batch fails, the fallback restores
         * the root this flush started from and replays the buffered final values with the per-key loop (D7); applying
         * final values again is idempotent, so the result is the same root.</p>
         */
        private void flush() {
            if (pending.isEmpty()) {
                return;
            }
            long startedAt = System.nanoTime();
            long hashesBefore = hashes.sum();
            if (!parallel.enabled() || !applyBatch()) {
                for (Map.Entry<ByteKey, byte[]> write : pending.entrySet()) {
                    if (write.getValue() == null) {
                        trie.delete(write.getKey().bytes());
                    } else {
                        trie.put(write.getKey().bytes(), write.getValue().clone());
                    }
                }
            }
            cost.flushed(pending.size(), hashes.sum() - hashesBefore, System.nanoTime() - startedAt);
            // The flushed keys stay shadowed above the read cache for the rest of the block.
            flushed.putAll(pending);
            pending.clear();
        }

        private boolean applyBatch() {
            List<MpfTrie.Mutation> batch = new ArrayList<>(pending.size());
            for (Map.Entry<ByteKey, byte[]> write : pending.entrySet()) {
                byte[] key = write.getKey().bytes();
                batch.add(write.getValue() == null
                        ? MpfTrie.Mutation.delete(key)
                        : MpfTrie.Mutation.put(key, write.getValue().clone()));
            }
            byte[] startRoot = trie.getRootHash();
            try {
                trie.applyBatch(batch, parallel.executor());
                batchFlushes.incrementAndGet();
                return true;
            } catch (RuntimeException failure) {
                flushFallbacks.incrementAndGet();
                log.warn("Parallel MPF flush of {} writes at height {} failed; applying them one by one",
                        batch.size(), targetHeight, failure);
                trie.setRootHash(startRoot);
                return false;
            }
        }

        @Override
        public StagedStateCommit prepare() {
            ensureOpen();
            stopPrefetch();
            faults.at(StateCommitFaultInjector.FaultPoint.BEFORE_PREPARE);
            byte[] root = stateRoot();
            Map<ByteKey, Mutation> mutations = overlay.freeze();
            closed = true;
            // ADR-076 D3: the write record is the flushed map itself, taken over after the root and before the reads
            // are released: no copy, no sort. A discarded or rechecked candidate drops it with its prepared commit.
            HashMap<ByteKey, byte[]> writes = null;
            if (ledger.stateHistory().isPresent()) {
                writes = flushed;
                flushed = new HashMap<>();
            }
            releaseReads();
            StagedStateCommit prepared = new MpfPreparedCommit(
                    baseHeight, baseRoot, targetHeight, root, mutations, writes, takeAccessStamp());
            try {
                faults.at(StateCommitFaultInjector.FaultPoint.AFTER_PREPARE);
                return prepared;
            } catch (RuntimeException failure) {
                prepared.close();
                throw failure;
            }
        }

        @Override
        public void discard() {
            if (!closed) {
                // Joined first: no read of the overlay may outlive the candidate or its read lock.
                stopPrefetch();
                retireFrozen();
                closed = true;
                pending.clear();
                releaseReads();
                overlay.clear();
                releaseAccess();
            }
        }

        private void releaseReads() {
            flushed.clear();
            readCache.clear();
        }

        @Override
        public boolean closed() {
            return closed;
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException("MPF candidate is closed");
            }
        }

        private long takeAccessStamp() {
            long stamp = accessStamp;
            accessStamp = 0;
            return stamp;
        }

        private void releaseAccess() {
            long stamp = takeAccessStamp();
            if (stamp != 0) {
                access.unlockRead(stamp);
            }
        }
    }

    private final class MpfPreparedCommit implements StagedStateCommit {
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        private final byte[] stateRoot;
        private Map<ByteKey, Mutation> mutations;
        private final int mutationCount;
        /** The block's write set (ADR-076 D3) when the ledger captures write records; {@code null} otherwise. */
        private HashMap<ByteKey, byte[]> writes;
        private StateHistoryQueue history;
        private StateHistoryQueue.Ticket historyTicket;
        private long accessStamp;
        private boolean staged;
        private boolean closed;

        private MpfPreparedCommit(long baseHeight, byte[] baseRoot, long targetHeight,
                                  byte[] stateRoot, Map<ByteKey, Mutation> mutations,
                                  HashMap<ByteKey, byte[]> writes, long accessStamp) {
            this.baseHeight = baseHeight;
            this.baseRoot = baseRoot.clone();
            this.targetHeight = targetHeight;
            this.stateRoot = stateRoot.clone();
            this.mutations = mutations;
            this.mutationCount = mutations.size();
            this.writes = writes;
            this.accessStamp = accessStamp;
        }

        @Override public StateCommitmentIdentity identity() { return identity; }
        @Override public long baseHeight() { return baseHeight; }
        @Override public byte[] baseRoot() { return baseRoot.clone(); }
        @Override public long targetHeight() { return targetHeight; }
        @Override public byte[] stateRoot() { return stateRoot.clone(); }
        @Override public int mutationCount() { return mutationCount; }
        @Override public boolean staged() { return staged; }

        @Override
        public void stage(WriteBatch batch) {
            Objects.requireNonNull(batch, "batch");
            if (closed || staged) {
                throw new IllegalStateException("prepared MPF commit is already consumed");
            }
            faults.at(StateCommitFaultInjector.FaultPoint.BEFORE_BACKEND_STAGE);
            WrittenNodes written = writtenDuringPrune;
            if (written != null) {
                // Before the block's write: a running prune's sweep never deletes a node this block stores. The
                // filter is preallocated; recording never grows or rehashes it.
                written.record(mutations.entrySet().stream()
                        .filter(entry -> !entry.getValue().delete())
                        .map(entry -> entry.getKey().bytes)
                        .toList());
            }
            try {
                for (Map.Entry<ByteKey, Mutation> entry : mutations.entrySet()) {
                    byte[] durableKey = durableNodes.keyPrefixer().prefix(entry.getKey().bytes());
                    Mutation mutation = entry.getValue();
                    if (mutation.delete()) {
                        batch.delete(durableNodes.nodesHandle(), durableKey);
                    } else {
                        batch.put(durableNodes.nodesHandle(), durableKey, mutation.value());
                    }
                }
            } catch (RocksDBException failure) {
                throw new RuntimeException("Failed to stage prepared MPF nodes", failure);
            }
            staged = true;
            // ADR-076 D3: only the winning commit serializes its write record, into the block's own batch.
            StateHistoryQueue queue = ledger.stateHistory().orElse(null);
            if (queue != null) {
                HashMap<ByteKey, byte[]> captured = writes;
                writes = null;
                history = queue;
                historyTicket = queue.stage(batch, targetHeight, captured == null ? null
                        : visitor -> captured.forEach((key, value) -> visitor.accept(key.bytes, value)));
            }
            faults.at(StateCommitFaultInjector.FaultPoint.AFTER_BACKEND_STAGE);
        }

        @Override
        public void commitFailed() {
            if (historyTicket != null) {
                history.commitFailed(historyTicket);
                historyTicket = null;
            }
        }

        /** The block's batch is durable: its nodes are now stored with exactly these bytes, so the cache may hold them. */
        @Override
        public void durable() {
            if (historyTicket != null) {
                history.durable(historyTicket);
                historyTicket = null;
            }
            if (!staged || closed || mutations == null) {
                return;
            }
            boolean deleted = false;
            for (Map.Entry<ByteKey, Mutation> entry : mutations.entrySet()) {
                Mutation mutation = entry.getValue();
                if (mutation.delete()) {
                    deleted = true;
                } else {
                    nodeCache.admitCommitted(entry.getKey().bytes, mutation.value);
                }
            }
            if (deleted) {
                // CCL's trie never deletes a node; should one be deleted, no cached copy may outlive it.
                nodeCache.clear();
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                if (mutations != null) {
                    mutations.clear();
                    mutations = null;
                }
                writes = null;
                if (accessStamp != 0) {
                    access.unlockRead(accessStamp);
                    accessStamp = 0;
                }
            }
        }
    }

    private static final class OverlayNodeStore implements NodeStore {
        private final MpfNodeCache durable;
        private final LinkedHashMap<ByteKey, Mutation> mutations = new LinkedHashMap<>();

        private OverlayNodeStore(MpfNodeCache durable) {
            this.durable = durable;
        }

        @Override
        public byte[] get(byte[] key) {
            Mutation mutation = mutations.get(new ByteKey(key));
            if (mutation != null) {
                return mutation.delete() ? null : mutation.value();
            }
            // The node cache returns a fresh array: a copy of a cached node, or the store's own read.
            return durable.get(key);
        }

        @Override
        public void put(byte[] key, byte[] value) {
            mutations.put(new ByteKey(key), new Mutation(false, value));
        }

        @Override
        public void delete(byte[] key) {
            mutations.put(new ByteKey(key), new Mutation(true, null));
        }

        /**
         * Concurrent reads are safe while the overlay receives no writes: its map is only read, and the durable store
         * answers every thread alike unless the calling thread holds a {@code withBatch} session, which it then
         * reports (ADR-067 D14). Without this the batch update would run every subtree on the calling thread.
         */
        @Override
        public boolean supportsConcurrentReads() {
            return durable.supportsConcurrentReads();
        }

        private Map<ByteKey, Mutation> freeze() {
            LinkedHashMap<ByteKey, Mutation> frozen = new LinkedHashMap<>();
            mutations.forEach((key, value) -> frozen.put(key.copy(), value.copy()));
            mutations.clear();
            return frozen;
        }

        private void clear() {
            mutations.clear();
        }
    }

    private record Mutation(boolean delete, byte[] value) {
        private Mutation {
            value = value != null ? value.clone() : null;
            if (delete == (value != null)) {
                throw new IllegalArgumentException("node mutation delete/value differ");
            }
        }

        @Override public byte[] value() { return value != null ? value.clone() : null; }
        private Mutation copy() { return new Mutation(delete, value); }
    }

    private static final class ByteKey {
        private final byte[] bytes;
        private final int hashCode;

        private ByteKey(byte[] bytes) {
            this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
            this.hashCode = Arrays.hashCode(this.bytes);
        }

        private byte[] bytes() { return bytes.clone(); }
        private ByteKey copy() { return new ByteKey(bytes); }

        @Override
        public boolean equals(Object other) {
            return other instanceof ByteKey key && Arrays.equals(bytes, key.bytes);
        }

        @Override public int hashCode() { return hashCode; }
    }

    private static byte[] requireKey(byte[] key) {
        byte[] copy = Objects.requireNonNull(key, "key").clone();
        if (copy.length == 0) {
            throw new IllegalArgumentException("authenticated-state key must not be empty");
        }
        return copy;
    }
}
