package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.internal.NodeRefParser;
import com.bloxbean.cardano.vds.rocksdb.namespace.KeyPrefixer;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.Snapshot;
import org.rocksdb.WriteOptions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Bounded-memory marking for MPF proof pruning: the set of node hashes reachable from the retained roots, kept in a
 * temporary column family ({@value #CF_PREFIX}{@code <nanoTime>}), which {@link #close} drops and
 * {@code AppLedgerStore} drops at open after a process death.
 *
 * <p>The walk is depth-first, one root at a time, over a RocksDB snapshot. A node is marked when it is pushed, and a
 * child is pushed only if it is not marked yet, so every node is pushed, read and expanded at most once, and the
 * pending stack never holds more than the trie depth times 16 entries. A root that is already marked costs one
 * lookup. The total work (one read per reachable node, one mark lookup per child reference) does not depend on the
 * order of the roots.</p>
 *
 * <p>Children are read with CCL's public node-reference parser, the one its own reachability marking uses: the
 * 16 child slots of a branch, and the second item of a two-item node when it is 32 bytes (an extension's child; a
 * leaf whose value happens to be 32 bytes adds a hash that is marked but usually not stored, which only keeps more).
 * </p>
 */
final class MpfReachableMarks implements AutoCloseable {
    /** Name prefix of the temporary column family. */
    static final String CF_PREFIX = "yano_mpf_prune_marks_";
    private static final byte[] ONE = {1};

    private final RocksDB db;
    private final BloomFilter filter;
    private final ColumnFamilyOptions cfOptions;
    private final ColumnFamilyHandle marks;
    /** Marks are scratch: a process death drops the column family, so they need no write-ahead log. */
    private final WriteOptions markWrites = new WriteOptions().setDisableWAL(true);
    private long marked;
    private int peakPending;

    private MpfReachableMarks(RocksDB db, BloomFilter filter, ColumnFamilyOptions cfOptions,
                              ColumnFamilyHandle marks) {
        this.db = db;
        this.filter = filter;
        this.cfOptions = cfOptions;
        this.marks = marks;
    }

    /** An empty mark set in a new column family. */
    static MpfReachableMarks create(RocksDB db) throws RocksDBException {
        // Most mark lookups are for hashes not marked yet: a Bloom filter answers them without reading every level.
        BloomFilter filter = new BloomFilter(10, false);
        ColumnFamilyOptions options = new ColumnFamilyOptions()
                .setTableFormatConfig(new BlockBasedTableConfig().setFilterPolicy(filter));
        try {
            String name = CF_PREFIX + Long.toUnsignedString(System.nanoTime());
            ColumnFamilyHandle handle = db.createColumnFamily(
                    new ColumnFamilyDescriptor(name.getBytes(StandardCharsets.UTF_8), options));
            return new MpfReachableMarks(db, filter, options, handle);
        } catch (RocksDBException | RuntimeException failure) {
            options.close();
            filter.close();
            throw failure;
        }
    }

    /**
     * Marks every node reachable from {@code roots}, reading the nodes of {@code prefixer}'s namespace in
     * {@code nodes} as of {@code snapshot}; returns how many hashes it marked by this call.
     */
    long markReachable(ColumnFamilyHandle nodes, KeyPrefixer prefixer, Snapshot snapshot, Collection<byte[]> roots)
            throws RocksDBException {
        long before = marked;
        byte[] namespace = prefixer.namespaceStart();
        List<byte[]> pending = new ArrayList<>();
        // Each node is read once, so filling the block cache with it would only evict what live reads use.
        try (ReadOptions read = new ReadOptions().setSnapshot(snapshot).setFillCache(false)) {
            byte[] nodeKey = null;
            for (byte[] root : roots) {
                if (contains(root)) {
                    continue;
                }
                mark(root);
                pending.add(root);
                while (!pending.isEmpty()) {
                    peakPending = Math.max(peakPending, pending.size());
                    byte[] hash = pending.removeLast();
                    if (nodeKey == null || nodeKey.length != namespace.length + hash.length) {
                        nodeKey = new byte[namespace.length + hash.length];
                        System.arraycopy(namespace, 0, nodeKey, 0, namespace.length);
                    }
                    System.arraycopy(hash, 0, nodeKey, namespace.length, hash.length);
                    byte[] encoded = db.get(nodes, read, nodeKey);
                    if (encoded == null) {
                        continue;
                    }
                    for (byte[] child : NodeRefParser.childRefs(encoded)) {
                        if (!contains(child)) {
                            mark(child);
                            pending.add(child);
                        }
                    }
                }
            }
        }
        return marked - before;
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

    /** Drops the column family and releases its handle and options. */
    @Override
    public void close() {
        try {
            db.dropColumnFamily(marks);
        } catch (RocksDBException ignored) {
            // A leftover is dropped at the next open.
        } finally {
            marks.close();
            cfOptions.close();
            filter.close();
            markWrites.close();
        }
    }
}
