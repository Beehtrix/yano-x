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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Bounded-memory marking for MPF proof pruning: the set of node hashes reachable from the retained roots, kept in a
 * temporary column family ({@value #CF_PREFIX}{@code <nanoTime>}), which {@link #close} drops and
 * {@code AppLedgerStore} drops at open after a process death.
 *
 * <p>The walk is depth-first, one root at a time, over a RocksDB snapshot. A node is marked when it is pushed, and a
 * child is pushed only if it is not marked yet, so every node is pushed, read and expanded at most once, and the
 * pending stack never holds more than the trie depth times 16 entries. A root that is already marked costs one
 * lookup. The total work (one read per reachable node, one batched mark lookup per expanded node) does not depend on
 * the order of the roots.</p>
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
    private static final int HASH_BYTES = 32;
    private static final byte[] ONE = {1};

    private final RocksDB db;
    private final LRUCache cache;
    private final BloomFilter filter;
    private final ColumnFamilyOptions cfOptions;
    private final ColumnFamilyHandle marks;
    /** Marks are scratch: a process death drops the column family, so they need no write-ahead log. */
    private final WriteOptions markWrites = new WriteOptions().setDisableWAL(true);
    private long marked;
    private int peakPending;

    private MpfReachableMarks(RocksDB db, LRUCache cache, BloomFilter filter, ColumnFamilyOptions cfOptions,
                              ColumnFamilyHandle marks) {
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
     * @throws IllegalStateException when a reachable node is missing or malformed; nothing is deleted then
     */
    long markReachable(ColumnFamilyHandle nodes, KeyPrefixer prefixer, Snapshot snapshot, Collection<byte[]> roots)
            throws RocksDBException {
        long before = marked;
        long startedAt = System.nanoTime();
        long reportAt = startedAt + PROGRESS_NANOS;
        byte[] namespace = prefixer.namespaceStart();
        byte[] nodeKey = new byte[namespace.length + HASH_BYTES];
        System.arraycopy(namespace, 0, nodeKey, 0, namespace.length);
        List<byte[]> pending = new ArrayList<>();
        long expanded = 0;
        // Each node is read once, so filling the block cache with it would only evict what live reads use.
        try (ReadOptions read = new ReadOptions().setSnapshot(snapshot).setFillCache(false)) {
            for (byte[] root : roots) {
                if (contains(root)) {
                    continue;
                }
                mark(root);
                pending.add(root);
                while (!pending.isEmpty()) {
                    peakPending = Math.max(peakPending, pending.size());
                    byte[] hash = pending.removeLast();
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
                    pushUnmarked(children, pending);
                    if (++expanded % 4096 == 0 && System.nanoTime() >= reportAt) {
                        reportAt = System.nanoTime() + PROGRESS_NANOS;
                        double seconds = (System.nanoTime() - startedAt) / 1e9;
                        log.info("MPF pruning mark in progress: {} nodes marked, {} nodes/s, peak pending {}",
                                marked - before, Math.round((marked - before) / seconds), peakPending);
                    }
                }
            }
        }
        return marked - before;
    }

    /** Looks up the distinct {@code children} in one batch; marks and pushes each one not marked yet. */
    private void pushUnmarked(List<byte[]> children, List<byte[]> pending) throws RocksDBException {
        if (children.isEmpty()) {
            return;
        }
        List<byte[]> distinct = new ArrayList<>(children.size());
        for (byte[] child : children) {
            if (distinct.stream().noneMatch(seen -> Arrays.equals(seen, child))) {
                distinct.add(child);
            }
        }
        List<byte[]> found = db.multiGetAsList(Collections.nCopies(distinct.size(), marks), distinct);
        for (int index = 0; index < distinct.size(); index++) {
            if (found.get(index) == null) {
                mark(distinct.get(index));
                pending.add(distinct.get(index));
            }
        }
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
        return marked;
    }

    /** The most entries the pending stack held at once so far. */
    int peakPending() {
        return peakPending;
    }

    private void mark(byte[] hash) throws RocksDBException {
        db.put(marks, markWrites, hash, ONE);
        marked++;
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
