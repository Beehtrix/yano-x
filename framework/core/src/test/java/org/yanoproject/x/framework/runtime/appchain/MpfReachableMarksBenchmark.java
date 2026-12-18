package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.Snapshot;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ForkJoinPool;

/**
 * Mark throughput of {@link MpfReachableMarks} on a store much larger than its caches. Not a unit test.
 *
 * <pre>
 * build DIR KEYS VERSIONS CHANGES      writes VERSIONS versions of a KEYS-key trie, CHANGES updates each; roots to
 *                                      DIR/roots
 * mark DIR ROOTS THREADS...            marks the newest ROOTS versions once per THREADS (worker count), with direct
 *                                      reads (no OS page cache; -Dbench.pageCache=true reads through it) and the
 *                                      default 32 MiB block cache
 * </pre>
 *
 * <p>Run it with {@code build/classes/java/main} ahead of the core jar on the class path: the test runtime class path
 * holds the jar, which {@code testClasses} does not rebuild.</p>
 */
public final class MpfReachableMarksBenchmark {
    private MpfReachableMarksBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        RocksDB.loadLibrary();
        Path dir = Path.of(args[1]);
        switch (args[0]) {
            case "build" -> build(dir, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]));
            case "mark" -> mark(dir, Integer.parseInt(args[2]), List.of(args).subList(3, args.length));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void build(Path dir, int keys, int versions, int changes) throws Exception {
        Files.createDirectories(dir);
        try (Store store = Store.open(dir.resolve("db"), false)) {
            MpfTrie trie = new MpfTrie(store.nodes);
            trie.setParallelBatch(true);
            SplittableRandom random = new SplittableRandom(20261215);
            List<MpfTrie.Mutation> initial = new ArrayList<>(keys);
            for (int key = 0; key < keys; key++) {
                initial.add(MpfTrie.Mutation.put(bytes("account-" + key), bytes("balance-" + random.nextInt(1 << 20))));
            }
            trie.applyBatch(initial, ForkJoinPool.commonPool());
            List<String> roots = new ArrayList<>();
            long started = System.nanoTime();
            for (int version = 0; version < versions; version++) {
                List<MpfTrie.Mutation> batch = new ArrayList<>(changes);
                for (int change = 0; change < changes; change++) {
                    batch.add(MpfTrie.Mutation.put(bytes("account-" + random.nextInt(keys)),
                            bytes("balance-" + random.nextInt(1 << 20))));
                }
                trie.applyBatch(batch, ForkJoinPool.commonPool());
                roots.add(java.util.HexFormat.of().formatHex(trie.getRootHash()));
                if (version % 100 == 0) {
                    System.out.printf("built %d versions in %.0f s%n", version, (System.nanoTime() - started) / 1e9);
                }
            }
            Files.write(dir.resolve("roots"), roots);
            store.db.flushWal(true);
        }
    }

    private static void mark(Path dir, int newest, List<String> configs) throws Exception {
        List<String> lines = Files.readAllLines(dir.resolve("roots"));
        List<byte[]> roots = new ArrayList<>();
        for (int index = lines.size() - 1; index >= 0 && roots.size() < newest; index--) {
            roots.add(java.util.HexFormat.of().parseHex(lines.get(index)));
        }
        try (Store store = Store.open(dir.resolve("db"), !Boolean.getBoolean("bench.pageCache"))) {
            long expected = -1;
            for (String config : configs) {
                int threads = Integer.parseInt(config);
                Snapshot snapshot = store.db.getSnapshot();
                try (MpfReachableMarks marks = MpfReachableMarks.create(store.db)) {
                    long started = System.nanoTime();
                    long marked = marks.markReachable(store.nodes.nodesHandle(), store.nodes.keyPrefixer(),
                            snapshot, roots, threads);
                    double seconds = (System.nanoTime() - started) / 1e9;
                    System.out.printf("RESULT threads=%d marked=%d seconds=%.1f nodesPerSecond=%.0f peakPending=%d%n",
                            threads, marked, seconds, marked / seconds, marks.peakPending());
                    if (expected >= 0 && marked != expected) {
                        throw new IllegalStateException("marked " + marked + ", expected " + expected);
                    }
                    expected = marked;
                } finally {
                    store.db.releaseSnapshot(snapshot);
                }
            }
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** A RocksDB with the app ledger's MPF node column family options. */
    private record Store(RocksDB db, DBOptions options, ColumnFamilyOptions cfOptions, List<ColumnFamilyHandle> handles,
                         RocksDbNodeStore nodes) implements AutoCloseable {
        static Store open(Path path, boolean directReads) throws Exception {
            DBOptions options = new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
                    .setUseDirectReads(directReads);
            ColumnFamilyOptions cfOptions = new ColumnFamilyOptions().useFixedLengthPrefixExtractor(1);
            List<ColumnFamilyHandle> handles = new ArrayList<>();
            List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(List.of(
                    new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions),
                    new ColumnFamilyDescriptor(bytes("mpf_nodes"), cfOptions)));
            if (Files.exists(path.resolve("CURRENT"))) {
                try (org.rocksdb.Options listing = new org.rocksdb.Options()) {
                    for (byte[] name : RocksDB.listColumnFamilies(listing, path.toString())) {
                        if (new String(name, StandardCharsets.UTF_8).startsWith(MpfReachableMarks.CF_PREFIX)) {
                            descriptors.add(new ColumnFamilyDescriptor(name, cfOptions)); // left by a killed run
                        }
                    }
                }
            }
            RocksDB db = RocksDB.open(options, path.toString(), descriptors, handles);
            while (handles.size() > 2) {
                ColumnFamilyHandle leftover = handles.removeLast();
                db.dropColumnFamily(leftover);
                db.destroyColumnFamilyHandle(leftover);
            }
            return new Store(db, options, cfOptions, handles, new RocksDbNodeStore(db, handles.get(1)));
        }

        @Override
        public void close() {
            handles.forEach(ColumnFamilyHandle::close);
            db.close();
            cfOptions.close();
            options.close();
        }
    }
}
