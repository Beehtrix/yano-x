package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.core.nibbles.Nibbles;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import org.rocksdb.RocksDBException;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * A node-local, byte-bounded cache of committed MPF trie nodes that lives across blocks, read through by every trie the
 * MPF backend opens over its durable node store.
 *
 * <p>CCL stores an MPF node under its hash and never deletes a node it wrote; only the backend's reachability pruning
 * deletes nodes. The cache mirrors the store's current bytes for every key it holds:</p>
 * <ul>
 *   <li>only branch and extension nodes are cached; leaf nodes are not cached, so the cache always mirrors the store's
 *   current bytes for every key;</li>
 *   <li>it is filled only with what the store holds, committed, for the exact key asked for (never bytes staged in
 *   a batch session), or, through
 *   {@link #admitCommitted}, with nodes a block wrote, after the block's batch is durable;</li>
 *   <li>it never caches an absence, so a node written later is always seen;</li>
 *   <li>it is read-only: a candidate's new nodes stay in the candidate's overlay above it and never reach it;</li>
 *   <li>every read returns a copy, so no caller can change a cached node;</li>
 *   <li>{@link #invalidate} drops exactly the nodes a prune deletes, in the same exclusive step as the delete;
 *   {@link #clear} drops everything, and also any fill whose durable read started before it.</li>
 * </ul>
 * <p>Thread-safe, and a read takes no lock: every lookup visits the root and the top levels, so a lock per read made
 * the hottest segments a point of contention for the read-ahead and executor workers. Entries live in a
 * {@link ConcurrentHashMap} per segment; a hit only sets the entry's referenced bit. Eviction is CLOCK (second chance),
 * run under the segment's lock by the thread that admits an entry: a referenced entry has its bit cleared and goes to
 * the back, an unreferenced one is evicted. An entry evicted while a reader holds it is still the right node: values
 * are never changed. The bound counts each entry's key and value bytes plus {@link #ENTRY_OVERHEAD_BYTES}; {@code 0}
 * disables the cache and every read goes to the store.</p>
 * <p>Every reader through the cache holds the backend's read stamp or runs under a candidate's stamp, and opens only
 * a retained root, which the watermark checks first: a running prune deletes only nodes no such root reaches, so no
 * reader asks for, or fills, a node a prune deletes. A candidate's read-ahead fills and frozen readers (ADR-067 D6)
 * are stopped or retired before the candidate is prepared or discarded and its stamp released. The candidate's write
 * buffer, flushed-value layer, read cache and node overlay all sit above this cache, so a candidate's uncommitted
 * nodes never reach it.</p>
 */
final class MpfNodeCache implements NodeStore {
    /** Largest default bound, node-local ({@code state.mpf-node-cache.max-bytes}); see {@link #defaultMaxBytes()}. */
    static final long DEFAULT_MAX_BYTES = 256L * 1024 * 1024;
    /**
     * Estimated heap per entry beyond its key and value bytes: the map node, the entry and key objects, two array
     * headers and the clock slot.
     */
    static final int ENTRY_OVERHEAD_BYTES = 136;
    private static final int SEGMENTS = 64;

    private final NodeStore durable;
    /** Reads committed nodes only: what a miss reads and admits. */
    private final NodeStore committed;
    private final Segment[] segments = new Segment[SEGMENTS];
    private volatile long maxBytes;
    /** Bumped by {@link #clear}; a fill admits its node only if no clear happened since its durable read began. */
    private final AtomicLong epoch = new AtomicLong();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    /** Wall time of the store reads that misses made (ADR-071 M0: read latency). */
    private final LongAdder missNanos = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder admitted = new LongAdder();
    private final LongAdder clears = new LongAdder();

    /** The node-local chain setting that bounds the cache, in bytes. */
    static final String MAX_BYTES_SETTING = "state.mpf-node-cache.max-bytes";

    /** The bound when the setting is unset: {@link #DEFAULT_MAX_BYTES}, or an eighth of the heap if that is less. */
    static long defaultMaxBytes() {
        return defaultMaxBytes(Runtime.getRuntime().maxMemory());
    }

    static long defaultMaxBytes(long maxHeapBytes) {
        return Math.min(DEFAULT_MAX_BYTES, Math.max(0, maxHeapBytes / 8));
    }

    /**
     * The configured bound, per chain: {@link #defaultMaxBytes()} when unset, an explicit value as given; a malformed
     * or negative value fails startup.
     */
    static long maxBytes(Map<String, String> settings) {
        String configured = settings.get(MAX_BYTES_SETTING);
        if (configured == null || configured.isBlank()) {
            return defaultMaxBytes();
        }
        long value;
        try {
            value = Long.parseLong(configured.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException(MAX_BYTES_SETTING + " must be a whole number of bytes: " + configured);
        }
        if (value < 0) {
            throw new IllegalArgumentException(MAX_BYTES_SETTING + " must not be negative: " + configured);
        }
        return value;
    }

    /**
     * A cache over a RocksDB node store whose misses read the node column family directly: committed state only,
     * never a thread's open {@code withBatch} session, so bytes staged in a batch that may still be discarded never
     * enter the cache.
     */
    static MpfNodeCache overCommitted(RocksDbNodeStore store, long maxBytes) {
        NodeStore committed = new NodeStore() {
            @Override
            public byte[] get(byte[] hash) {
                try {
                    return store.db().get(store.nodesHandle(), store.keyPrefixer().prefix(hash));
                } catch (RocksDBException failure) {
                    throw new RuntimeException("Failed to read committed MPF node", failure);
                }
            }

            @Override
            public void put(byte[] hash, byte[] nodeBytes) {
                throw new UnsupportedOperationException("committed reads only");
            }

            @Override
            public void delete(byte[] hash) {
                throw new UnsupportedOperationException("committed reads only");
            }
        };
        return new MpfNodeCache(store, committed, maxBytes);
    }

    /** A cache whose misses read {@code durable}; tests over a store without batch sessions. */
    MpfNodeCache(NodeStore durable, long maxBytes) {
        this(durable, durable, maxBytes);
    }

    private MpfNodeCache(NodeStore durable, NodeStore committed, long maxBytes) {
        this.durable = Objects.requireNonNull(durable, "durable");
        this.committed = Objects.requireNonNull(committed, "committed");
        for (int i = 0; i < SEGMENTS; i++) {
            segments[i] = new Segment();
        }
        resize(maxBytes);
    }

    /** Changes the bound, evicting at once down to it; {@code 0} disables and empties the cache. */
    void resize(long maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("MPF node cache bound must not be negative: " + maxBytes);
        }
        this.maxBytes = maxBytes;
        long budget = segmentBudget();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.evictTo(budget);
            }
        }
    }

    long maxBytes() {
        return maxBytes;
    }

    @Override
    public byte[] get(byte[] hash) {
        Objects.requireNonNull(hash, "hash");
        if (maxBytes == 0) {
            misses.increment(); // disabled: exactly the store read the backend did before this cache existed
            long readAt = System.nanoTime();
            byte[] value = durable.get(hash);
            missNanos.add(System.nanoTime() - readAt);
            return value;
        }
        Key key = new Key(hash);
        Entry cached = segment(key).map.get(key);
        if (cached != null) {
            if (!cached.referenced) {
                cached.referenced = true; // written only when clear: hot entries stay read-only for other cores
            }
            hits.increment();
            return cached.value.clone();
        }
        misses.increment();
        long startedAt = epoch.get();
        long readAt = System.nanoTime();
        byte[] value = committed.get(key.bytes); // the key's own copy: what is read is what is admitted under it
        missNanos.add(System.nanoTime() - readAt);
        if (value != null && cacheable(value)) {
            admit(key, value, startedAt);
        }
        return value;
    }

    /**
     * Admits the nodes a block wrote, once its batch is durable: the exact bytes now stored under each key. Called by
     * the committing thread while it still holds the backend's read lock, so no prune deletes in between.
     */
    void admitCommitted(byte[] hash, byte[] value) {
        if (maxBytes == 0 || !cacheable(value)) {
            return;
        }
        admit(new Key(hash), value, epoch.get());
    }

    /** Tests only: runs between an admission's copy and its segment lock. */
    volatile Runnable beforeAdmitLock;

    /** Admits a copy of {@code source}: an oversized node is refused before it is copied. */
    private void admit(Key key, byte[] source, long startedAt) {
        if (weight(key.bytes.length, source.length) > segmentBudget()) {
            return;
        }
        Entry entry = new Entry(key, source.clone());
        Runnable hook = beforeAdmitLock;
        if (hook != null) {
            hook.run();
        }
        Segment segment = segment(key);
        synchronized (segment) {
            // Under the segment lock: a clear takes every segment lock after bumping the epoch, so either it sees
            // this entry and drops it, or this check sees its epoch. The budget is read here too, so a resize that
            // has passed this segment is seen and a completed resize(0) leaves nothing behind.
            long budget = segmentBudget();
            if (epoch.get() != startedAt || entry.weight > budget) {
                return;
            }
            Entry present = segment.map.putIfAbsent(key, entry);
            if (present != null) {
                // Already cached from the store under this key: keep it.
                present.referenced = true;
                return;
            }
            segment.clock.addLast(entry);
            segment.bytes += entry.weight;
            admitted.increment();
            segment.evictTo(budget);
        }
    }

    /**
     * Whether {@code node} is a branch or an extension node, the only kinds cached; its kind is read the way CCL's
     * {@code TrieEncoding.decode} reads it. Anything else, leaf nodes and anything unrecognised included, is not cached.
     */
    static boolean cacheable(byte[] node) {
        if (node.length < 3) {
            return false;
        }
        int head = node[0] & 0xFF;
        if (head == 0x91) {
            return true; // a 17-item array: a branch
        }
        if (head != 0x82) {
            return false;
        }
        int item = node[1] & 0xFF;
        if ((item & 0xE0) != 0x40) {
            return false;
        }
        int length = item & 0x1F;
        int offset = 2;
        if (length == 24) {
            length = node[2] & 0xFF;
            offset = 3;
        } else if (length > 24) {
            return false;
        }
        if (length == 0 || offset + length > node.length) {
            return false;
        }
        try {
            return !Nibbles.unpackHP(Arrays.copyOfRange(node, offset, offset + length)).isLeaf;
        } catch (RuntimeException unrecognised) {
            return false;
        }
    }

    /** Drops every entry, and every fill whose durable read began before this call. */
    void clear() {
        epoch.incrementAndGet();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.map.clear();
                segment.clock.clear();
                segment.bytes = 0;
                segment.dead = 0;
            }
        }
        clears.increment();
    }

    /**
     * Drops the entry of {@code hash}, if cached: a prune deleted the node from the store. No reader fills it again,
     * since no root a reader opens reaches it. The entry leaves the map at once; its clock slot is skipped by the
     * hand, and the clock is compacted once half of it is such slots.
     */
    void invalidate(byte[] hash) {
        Key key = new Key(Objects.requireNonNull(hash, "hash"));
        Segment segment = segment(key);
        synchronized (segment) {
            Entry entry = segment.map.remove(key);
            if (entry == null) {
                return;
            }
            entry.dead = true;
            segment.bytes -= entry.weight;
            if (++segment.dead > segment.clock.size() / 2) {
                segment.clock.removeIf(slot -> slot.dead);
                segment.dead = 0;
            }
        }
    }

    /** The cache is read-only: a trie over it must never write, and a candidate writes into its own overlay. */
    @Override
    public void put(byte[] hash, byte[] nodeBytes) {
        throw new UnsupportedOperationException("the MPF node cache is read-only");
    }

    @Override
    public void delete(byte[] hash) {
        throw new UnsupportedOperationException("the MPF node cache is read-only");
    }

    /**
     * CCL's concurrent-read capability, answered by the durable store: the cache itself is safe for concurrent reads,
     * and the store reports {@code false} to a calling thread inside a {@code withBatch} session.
     */
    @Override
    public boolean supportsConcurrentReads() {
        return durable.supportsConcurrentReads();
    }

    /** Whether {@code hash} is cached now; tests and diagnostics only. */
    boolean contains(byte[] hash) {
        Key key = new Key(hash);
        return segment(key).map.containsKey(key);
    }

    /** Every cached entry, copied; tests only. */
    Map<byte[], byte[]> entries() {
        Map<byte[], byte[]> copy = new LinkedHashMap<>();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.map.forEach((key, entry) -> copy.put(key.bytes.clone(), entry.value.clone()));
            }
        }
        return copy;
    }

    Stats stats() {
        long bytes = 0;
        long entries = 0;
        for (Segment segment : segments) {
            synchronized (segment) {
                bytes += segment.bytes;
                entries += segment.map.size();
            }
        }
        return new Stats(maxBytes, bytes, entries, hits.sum(), misses.sum(), evictions.sum(), admitted.sum(),
                clears.sum(), missNanos.sum());
    }

    /**
     * Counters since the store opened: reads answered and missed, entries admitted and evicted, clears, and the wall
     * time of the store reads the misses made.
     */
    record Stats(long maxBytes, long bytes, long entries, long hits, long misses, long evictions, long admitted,
                 long clears, long missNanos) {
        double hitRate() {
            long reads = hits + misses;
            return reads == 0 ? 0 : (double) hits / reads;
        }

        /** Mean wall time of one store read on a miss, in nanoseconds. */
        double nanosPerMiss() {
            return misses == 0 ? 0 : (double) missNanos / misses;
        }

        Map<String, Object> toStatus() {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("enabled", maxBytes > 0);
            status.put("maxBytes", maxBytes);
            status.put("bytes", bytes);
            status.put("entries", entries);
            status.put("hits", hits);
            status.put("misses", misses);
            status.put("hitRate", Math.round(hitRate() * 10_000) / 10_000.0);
            status.put("evictions", evictions);
            status.put("admitted", admitted);
            status.put("clears", clears);
            status.put("missNanos", missNanos);
            status.put("nanosPerMiss", Math.round(nanosPerMiss()));
            return status;
        }
    }

    private static long weight(int keyLength, int valueLength) {
        return (long) keyLength + valueLength + ENTRY_OVERHEAD_BYTES;
    }

    private long segmentBudget() {
        return maxBytes / SEGMENTS;
    }

    private Segment segment(Key key) {
        return segments[Math.floorMod(key.hashCode, SEGMENTS)];
    }

    /** One cached node; its value is never changed. */
    private static final class Entry {
        private final Key key;
        private final byte[] value;
        private final long weight;
        /** Set by a hit, cleared by the clock hand: one more pass before eviction. */
        private volatile boolean referenced;
        /** Invalidated: no longer in the map or the byte count; the hand drops its clock slot. Segment lock only. */
        private boolean dead;

        private Entry(Key key, byte[] value) {
            this.key = key;
            this.value = value;
            this.weight = weight(key.bytes.length, value.length);
        }
    }

    /** One segment: a lock-free map for reads, and a clock whose hand and byte count its monitor guards. */
    private final class Segment {
        private final ConcurrentHashMap<Key, Entry> map = new ConcurrentHashMap<>(256);
        private final ArrayDeque<Entry> clock = new ArrayDeque<>();
        private long bytes;
        /** Clock slots of invalidated entries not yet dropped. */
        private int dead;

        /** CLOCK: second chance for a referenced entry; after two full turns the hand evicts regardless. */
        private void evictTo(long budget) {
            long turns = 2L * clock.size() + 1;
            while (bytes > budget && !clock.isEmpty()) {
                Entry entry = clock.pollFirst();
                if (entry.dead) {
                    dead--;
                    continue;
                }
                if (entry.referenced && turns-- > 0) {
                    entry.referenced = false;
                    clock.addLast(entry);
                    continue;
                }
                map.remove(entry.key, entry);
                bytes -= entry.weight;
                evictions.increment();
            }
        }
    }

    /** A node hash, compared by every byte. */
    private static final class Key {
        private final byte[] bytes;
        private final int hashCode;

        private Key(byte[] bytes) {
            this.bytes = bytes.clone();
            this.hashCode = Arrays.hashCode(this.bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Arrays.equals(bytes, key.bytes);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
