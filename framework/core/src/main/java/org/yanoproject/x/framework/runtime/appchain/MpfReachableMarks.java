package org.yanoproject.x.framework.runtime.appchain;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.vds.core.nibbles.Nibbles;
import com.bloxbean.cardano.vds.rocksdb.namespace.KeyPrefixer;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.LRUCache;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.Snapshot;
import org.rocksdb.WriteOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Bounded-memory marking for MPF proof pruning: the set of node hashes reachable from the retained roots, kept in a
 * temporary column family ({@value #CF_PREFIX}{@code <nanoTime>}), which {@link #close} drops and
 * {@code AppLedgerStore} drops at open after a process death.
 *
 * <p>The walk is depth-first over a RocksDB snapshot, shared by a few workers (node reads are random and wait on
 * the disk, so several reads in flight mark faster than one). Each worker keeps a {@link PruningPace}: it rests as
 * long as it worked, so blocks keep most of the disk. A node is marked when it is claimed, and a worker
 * claims a child only if it is not marked yet, as one step under a striped lock, so every node is claimed, read and
 * expanded by one worker at most once, and each worker's pending stack never holds more than the trie depth times 16
 * entries. A root that is already marked costs one lookup. The total work (one read per reachable node, one batched
 * mark lookup per expanded node) does not depend on the order of the roots or the number of workers. A failure in
 * any worker stops them all and fails the pass before anything is deleted.</p>
 *
 * <p>Nodes are decoded strictly, as the trie's own codec reads them: a branch is 17 items whose first 16 are empty or
 * a 32-byte child hash; a two- or three-item node is a leaf (no children) or, by its hex-prefix flag, an extension of
 * exactly two items whose second is a 32-byte child hash. Every child found this way is a real reference, so a node
 * that is missing or has another shape aborts the pass before anything is deleted.</p>
 *
 * <p>Native memory: the marks' block cache is its own {@link #MARK_CACHE_BYTES} LRU cache, which also holds their
 * index and filter blocks.</p>
 */
final class MpfReachableMarks implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(MpfReachableMarks.class);
    /** Name prefix of the temporary column family; the full name adds decimal digits. */
    static final String CF_PREFIX = "yano_mpf_prune_marks_";
    /** The block cache of the marks, index and filter blocks included: 256 MiB of native memory at most. */
    static final long MARK_CACHE_BYTES = 256L * 1024 * 1024;
    private static final long PROGRESS_NANOS = TimeUnit.SECONDS.toNanos(60);
    static final String WORKER_PREFIX = "app-chain-prune-mark-";
    private static final AtomicLong WORKER_IDS = new AtomicLong();
    /** How long an idle worker waits before it looks at the shared queue again. */
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final int HASH_BYTES = 32;
    private static final byte[] ONE = {1};
    /** Lock stripes for claims: many, so two workers' claims (at most 16 hashes each) rarely share one. */
    private static final int CLAIM_STRIPES = 4096;

    private final RocksDB db;
    private final LRUCache cache;
    private final BloomFilter filter;
    private final ColumnFamilyOptions cfOptions;
    private final ColumnFamilyHandle marks;
    /** Marks are scratch: a process death drops the column family, so they need no write-ahead log. */
    private final WriteOptions markWrites = new WriteOptions().setDisableWAL(true);
    private final AtomicLong marked = new AtomicLong();
    private final AtomicInteger peakPending = new AtomicInteger();
    private final AtomicLong handoffs = new AtomicLong();
    private volatile ThreadFactory workerFactory = MpfReachableMarks::newWorker;
    /** Make the check-and-mark of a hash a single step across workers; a hash always maps to the same stripe. */
    private final ReentrantLock[] claimLocks = new ReentrantLock[CLAIM_STRIPES];

    private MpfReachableMarks(RocksDB db, LRUCache cache, BloomFilter filter, ColumnFamilyOptions cfOptions,
                              ColumnFamilyHandle marks) {
        Arrays.setAll(claimLocks, stripe -> new ReentrantLock());
        this.db = db;
        this.cache = cache;
        this.filter = filter;
        this.cfOptions = cfOptions;
        this.marks = marks;
    }

    /** An empty mark set in a new column family. */
    static MpfReachableMarks create(RocksDB db) throws RocksDBException {
        LRUCache cache = new LRUCache(MARK_CACHE_BYTES);
        // The Bloom filter answers a lookup for a hash not marked yet without reading every level.
        BloomFilter filter = new BloomFilter(10, false);
        ColumnFamilyOptions options = new ColumnFamilyOptions()
                .setTableFormatConfig(new BlockBasedTableConfig()
                        .setBlockCache(cache)
                        .setCacheIndexAndFilterBlocks(true)
                        .setPinL0FilterAndIndexBlocksInCache(true)
                        .setFilterPolicy(filter));
        try {
            String name = CF_PREFIX + Long.toUnsignedString(System.nanoTime());
            ColumnFamilyHandle handle = db.createColumnFamily(
                    new ColumnFamilyDescriptor(name.getBytes(StandardCharsets.UTF_8), options));
            return new MpfReachableMarks(db, cache, filter, options, handle);
        } catch (RocksDBException | RuntimeException failure) {
            options.close();
            filter.close();
            cache.close();
            throw failure;
        }
    }

    /**
     * Marks every node reachable from {@code roots}, reading the nodes of {@code prefixer}'s namespace in
     * {@code nodes} as of {@code snapshot}; returns how many hashes it marked by this call.
     *
     * <p>{@code threads} workers share the walk. Each runs the bounded depth-first walk with mark-on-push; a worker
     * whose own stack holds more than one entry while the shared queue runs short hands its oldest entry (the
     * largest subtree it has not started) to the queue, so a single large root is split among the workers. The
     * check-and-mark of a node's children is one step under their lock stripes ({@link #claim}), so a node is
     * claimed, and so read and expanded, by one worker only.</p>
     *
     * <p>A failure in any worker, a worker that cannot start, or an interrupt of the calling thread stops every
     * worker; the call returns or throws only after every started worker has ended, so none outlives the snapshot's
     * read options. An interrupt fails the call with the interrupt flag set again.</p>
     *
     * @throws IllegalStateException when a reachable node is missing or malformed, or the walk was interrupted;
     *                               nothing is deleted then
     */
    long markReachable(ColumnFamilyHandle nodes, KeyPrefixer prefixer, Snapshot snapshot, Collection<byte[]> roots,
                       int threads) throws RocksDBException {
        if (threads < 1) {
            throw new IllegalArgumentException("mark threads must be positive: " + threads);
        }
        long before = marked.get();
        long startedAt = System.nanoTime();
        // Each node is read once, so filling the block cache with it would only evict what live reads use.
        try (ReadOptions read = new ReadOptions().setSnapshot(snapshot).setFillCache(false)) {
            Walk walk = new Walk(nodes, prefixer.namespaceStart(), read, threads);
            // The roots are the first units of work; a worker splits off subtrees when the queue runs short.
            for (byte[] root : roots) {
                for (byte[] claimed : claim(List.of(root))) {
                    walk.offer(claimed);
                }
            }
            List<Thread> workers = new ArrayList<>(threads);
            boolean interrupted = false;
            try {
                for (int index = 0; index < threads; index++) {
                    Thread worker = Objects.requireNonNull(workerFactory.newThread(walk.new Worker()), "worker");
                    workers.add(worker);
                    worker.start();
                }
                long reportAt = startedAt + PROGRESS_NANOS;
                for (Thread worker : workers) {
                    while (worker.isAlive()) {
                        try {
                            worker.join(1_000);
                        } catch (InterruptedException interrupt) {
                            // The flag is clear now; the remaining joins wait for the workers to see the failure.
                            if (!interrupted) {
                                interrupted = true;
                                walk.fail(new IllegalStateException("MPF pruning mark interrupted", interrupt));
                            }
                        }
                        if (System.nanoTime() >= reportAt) {
                            reportAt = System.nanoTime() + PROGRESS_NANOS;
                            progress(before, startedAt);
                        }
                    }
                }
            } catch (Throwable abnormal) {
                walk.fail(abnormal);
                throw abnormal;
            } finally {
                // Indexed: entering cleanup allocates nothing, so it joins every started worker even after an OOM.
                for (int index = 0; index < workers.size(); index++) {
                    interrupted |= joinUninterruptibly(workers.get(index));
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            walk.rethrow();
        }
        return marked.get() - before;
    }

    /** Waits for {@code worker} to end, whatever interrupts arrive; returns whether one arrived. */
    private static boolean joinUninterruptibly(Thread worker) {
        boolean interrupted = false;
        while (true) {
            try {
                worker.join();
                return interrupted;
            } catch (InterruptedException interrupt) {
                interrupted = true;
            }
        }
    }

    /** The default worker threads: daemons named {@code app-chain-prune-mark-<n>}. */
    static Thread newWorker(Runnable walk) {
        Thread worker = new Thread(walk, WORKER_PREFIX + WORKER_IDS.incrementAndGet());
        worker.setDaemon(true);
        return worker;
    }

    /** Tests only: the factory of worker threads, to inject a worker that cannot start. */
    void workerFactory(ThreadFactory factory) {
        this.workerFactory = factory;
    }

    /** Subtrees workers handed to the shared queue so far. */
    long handoffs() {
        return handoffs.get();
    }

    private void progress(long before, long startedAt) {
        double seconds = (System.nanoTime() - startedAt) / 1e9;
        long count = marked.get() - before;
        log.info("MPF pruning mark in progress: {} nodes marked, {} nodes/s, peak pending {}",
                count, Math.round(count / seconds), peakPending.get());
    }

    /** The shared state of one marking walk. */
    private final class Walk {
        private final ColumnFamilyHandle nodes;
        private final byte[] namespace;
        private final ReadOptions read;
        private final int threads;
        private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger queued = new AtomicInteger();
        /** Entries queued or being walked from; the walk is done when it reaches zero. */
        private final AtomicInteger outstanding = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final BooleanSupplier failed = () -> failure.get() != null;

        private Walk(ColumnFamilyHandle nodes, byte[] namespace, ReadOptions read, int threads) {
            this.nodes = nodes;
            this.namespace = namespace;
            this.read = read;
            this.threads = threads;
        }

        private void offer(byte[] hash) {
            outstanding.incrementAndGet();
            queued.incrementAndGet();
            queue.offer(hash);
        }

        private void fail(Throwable thrown) {
            failure.compareAndSet(null, thrown);
        }

        private void rethrow() throws RocksDBException {
            Throwable thrown = failure.get();
            if (thrown instanceof RocksDBException rocks) {
                throw rocks;
            }
            if (thrown instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (thrown instanceof Error error) {
                throw error;
            }
            if (thrown != null) {
                throw new IllegalStateException("MPF pruning mark failed", thrown);
            }
        }

        /** One worker: walks queued entries depth-first, at its {@link PruningPace}, until the walk is done or failed. */
        private final class Worker implements Runnable {
            private final ArrayDeque<byte[]> stack = new ArrayDeque<>();
            private final PruningPace pace = new PruningPace();
            private final byte[] nodeKey = Arrays.copyOf(namespace, namespace.length + HASH_BYTES);

            @Override
            public void run() {
                try {
                    while (failure.get() == null) {
                        byte[] seed = queue.poll();
                        if (seed == null) {
                            if (outstanding.get() == 0) {
                                return;
                            }
                            LockSupport.parkNanos(IDLE_NANOS);
                            pace.idle();
                            continue;
                        }
                        queued.decrementAndGet();
                        try {
                            walk(seed);
                        } finally {
                            outstanding.decrementAndGet();
                        }
                    }
                } catch (Throwable thrown) {
                    fail(thrown);
                }
            }

            private void walk(byte[] seed) throws RocksDBException {
                stack.push(seed);
                while (!stack.isEmpty() && pace.pace(failed)) {
                    peakPending.accumulateAndGet(stack.size(), Math::max);
                    if (threads > 1 && stack.size() > 1 && queued.get() < threads) {
                        offer(stack.pollLast()); // the oldest entry: the largest subtree not started
                        handoffs.incrementAndGet();
                    }
                    byte[] hash = stack.pop();
                    if (hash.length != HASH_BYTES) {
                        throw missingOrMalformed(hash, null);
                    }
                    System.arraycopy(hash, 0, nodeKey, namespace.length, HASH_BYTES);
                    byte[] encoded = db.get(nodes, read, nodeKey);
                    if (encoded == null) {
                        throw missingOrMalformed(hash, null);
                    }
                    List<byte[]> children;
                    try {
                        children = children(encoded);
                    } catch (RuntimeException malformed) {
                        throw missingOrMalformed(hash, malformed);
                    }
                    claim(children).forEach(stack::push);
                }
            }
        }
    }

    /**
     * Claims the distinct {@code hashes} not marked yet and returns them: one batched lookup and the marks of the
     * absent ones, as one step under the lock stripes of those hashes (taken in ascending order, so two workers never
     * wait on each other in a cycle). A hash always maps to the same stripe, so no two workers claim the same hash.
     */
    private List<byte[]> claim(List<byte[]> hashes) throws RocksDBException {
        if (hashes.isEmpty()) {
            return List.of();
        }
        List<byte[]> distinct = new ArrayList<>(hashes.size());
        for (byte[] hash : hashes) {
            if (distinct.stream().noneMatch(seen -> Arrays.equals(seen, hash))) {
                distinct.add(hash);
            }
        }
        int[] stripes = distinct.stream()
                .mapToInt(hash -> Math.floorMod(Arrays.hashCode(hash), CLAIM_STRIPES))
                .distinct().sorted().toArray();
        List<byte[]> claimed = new ArrayList<>(distinct.size());
        int locked = 0;
        try {
            for (int stripe : stripes) {
                claimLocks[stripe].lock();
                locked++;
            }
            List<byte[]> found = db.multiGetAsList(Collections.nCopies(distinct.size(), marks), distinct);
            for (int index = 0; index < distinct.size(); index++) {
                if (found.get(index) == null) {
                    db.put(marks, markWrites, distinct.get(index), ONE);
                    claimed.add(distinct.get(index));
                }
            }
        } finally {
            while (locked > 0) {
                claimLocks[stripes[--locked]].unlock();
            }
        }
        marked.addAndGet(claimed.size());
        return claimed;
    }

    /**
     * The child hashes of one encoded node, decoded strictly.
     *
     * @throws IllegalArgumentException when the node has any other shape
     */
    static List<byte[]> children(byte[] encoded) {
        List<DataItem> items;
        try {
            items = new CborDecoder(new ByteArrayInputStream(encoded)).decode();
        } catch (Exception undecodable) {
            throw new IllegalArgumentException("not CBOR", undecodable);
        }
        if (items.size() != 1 || !(items.getFirst() instanceof Array array)) {
            throw new IllegalArgumentException("not one CBOR array");
        }
        List<DataItem> fields = array.getDataItems();
        if (fields.size() == 17) {
            List<byte[]> children = new ArrayList<>(16);
            for (int slot = 0; slot < 16; slot++) {
                byte[] child = bytes(fields.get(slot));
                if (child.length == HASH_BYTES) {
                    children.add(child);
                } else if (child.length != 0) {
                    throw new IllegalArgumentException("branch slot " + slot + " holds " + child.length + " bytes");
                }
            }
            bytes(fields.get(16));
            return children;
        }
        if (fields.size() == 2 || fields.size() == 3) {
            if (Nibbles.unpackHP(bytes(fields.get(0))).isLeaf) {
                fields.stream().skip(1).forEach(MpfReachableMarks::bytes);
                return List.of();
            }
            if (fields.size() != 2 || bytes(fields.get(1)).length != HASH_BYTES) {
                throw new IllegalArgumentException("extension without one 32-byte child");
            }
            return List.of(bytes(fields.get(1)));
        }
        throw new IllegalArgumentException("node of " + fields.size() + " items");
    }

    private static byte[] bytes(DataItem item) {
        if (!(item instanceof ByteString string)) {
            throw new IllegalArgumentException("item is not a byte string");
        }
        return string.getBytes();
    }

    private static IllegalStateException missingOrMalformed(byte[] hash, RuntimeException cause) {
        String message = "pruning pass aborted: node " + HexUtil.encodeHexString(hash)
                + " referenced by retained state is missing or malformed";
        log.error(message, cause);
        return new IllegalStateException(message, cause);
    }

    boolean contains(byte[] hash) throws RocksDBException {
        return db.get(marks, hash) != null;
    }

    /** Hashes marked so far. */
    long marked() {
        return marked.get();
    }

    /** The most entries one worker's pending stack held at once so far. */
    int peakPending() {
        return peakPending.get();
    }

    /** Drops the column family and releases its handle, options and cache; never throws. */
    @Override
    public void close() {
        try {
            db.dropColumnFamily(marks);
        } catch (RocksDBException | RuntimeException failure) {
            log.warn("Could not drop the temporary MPF mark column family; it is dropped at the next open", failure);
        } finally {
            db.destroyColumnFamilyHandle(marks);
            cfOptions.close();
            filter.close();
            cache.close();
            markWrites.close();
        }
    }
}
