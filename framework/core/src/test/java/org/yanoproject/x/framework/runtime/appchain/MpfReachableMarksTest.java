package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.vds.mpf.rocksdb.gc.internal.DiskMarkSet;
import com.bloxbean.cardano.vds.rocksdb.namespace.KeyPrefixer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import org.rocksdb.Snapshot;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Bounded-memory marking: a small pending stack over many versions that share nodes, and the same reachable set. */
class MpfReachableMarksTest {

    /**
     * 2,000 versions of a 5,000-key trie, each changing three keys: almost every node is shared. The pending stack
     * stays within the trie depth times 16 however many roots are walked.
     */
    @Test
    void thePendingStackStaysSmallAcrossManyVersionsThatShareNodes(@TempDir Path directory) throws Exception {
        try (RocksDbNodeStore store = new RocksDbNodeStore(directory.resolve("nodes").toString())) {
            MpfTrie trie = new MpfTrie(store);
            SplittableRandom random = new SplittableRandom(2026);
            for (int key = 0; key < 5_000; key++) {
                trie.put(bytes("account-" + key), bytes("balance-" + random.nextInt(1_000)));
            }
            List<byte[]> roots = new ArrayList<>();
            roots.add(trie.getRootHash());
            for (int version = 1; version < 2_000; version++) {
                for (int change = 0; change < 3; change++) {
                    trie.put(bytes("account-" + random.nextInt(5_000)), bytes("balance-" + random.nextInt(1_000)));
                }
                roots.add(trie.getRootHash());
            }

            RocksDB db = store.db();
            Snapshot snapshot = db.getSnapshot();
            try (MpfReachableMarks marks = MpfReachableMarks.create(db)) {
                long started = System.nanoTime();
                long marked = marks.markReachable(store.nodesHandle(), store.keyPrefixer(), snapshot, roots.reversed());
                double seconds = (System.nanoTime() - started) / 1e9;
                System.out.printf("MARK versions=%d marked=%d peakPending=%d seconds=%.2f nodesPerSecond=%.0f%n",
                        roots.size(), marked, marks.peakPending(), seconds, marked / seconds);

                // Nodes a version superseded within its own three writes are stored but reach no root.
                assertThat(marked).isGreaterThan(5_000).isLessThanOrEqualTo(storedNodes(store).size());
                assertThat(marks.peakPending()).as("depth times 16 at most").isLessThanOrEqualTo(16 * 16);
                for (byte[] root : roots) {
                    assertThat(marks.contains(root)).isTrue();
                }
            } finally {
                db.releaseSnapshot(snapshot);
            }
        }
    }

    /**
     * On a randomized store (puts, deletes, 32-byte values, a random subset of retained roots) the walk marks every
     * stored node exactly as CCL's on-disk marking does. (That marking also records a leaf's 32-byte value as if it
     * were a child hash; such a value names no stored node, so the counts may differ but no stored node does.)
     */
    @Test
    void marksExactlyTheSameSetAsTheLibraryMarking(@TempDir Path directory) throws Exception {
        try (RocksDbNodeStore store = new RocksDbNodeStore(directory.resolve("nodes").toString())) {
            MpfTrie trie = new MpfTrie(store);
            SplittableRandom random = new SplittableRandom(71);
            List<byte[]> versions = new ArrayList<>();
            for (int version = 0; version < 300; version++) {
                int writes = 1 + random.nextInt(40);
                for (int write = 0; write < writes; write++) {
                    byte[] key = bytes("key-" + random.nextInt(1_500));
                    switch (random.nextInt(4)) {
                        case 0 -> trie.delete(key);
                        case 1 -> {
                            byte[] value = new byte[32]; // the size of a hash
                            random.nextBytes(value);
                            trie.put(key, value);
                        }
                        default -> trie.put(key, bytes("v-" + random.nextInt(100)));
                    }
                }
                if (trie.getRootHash() != null) {
                    versions.add(trie.getRootHash());
                }
            }
            List<byte[]> retained = new ArrayList<>();
            for (byte[] root : versions) {
                if (random.nextInt(8) == 0) retained.add(root);
            }
            retained.add(versions.getLast());

            RocksDB db = store.db();
            Snapshot snapshot = db.getSnapshot();
            try (DiskMarkSet library = DiskMarkSet.create(db)) {
                long libraryCount = library.markReachable(store.nodesHandle(), store.keyPrefixer(), retained);
                // Every worker count marks the same set.
                for (int threads : new int[]{1, 2, 4, 8}) {
                    try (MpfReachableMarks ours = MpfReachableMarks.create(db)) {
                        long ourCount = ours.markReachable(store.nodesHandle(), store.keyPrefixer(), snapshot,
                                retained, threads);

                        assertThat(ourCount).isPositive().isLessThanOrEqualTo(libraryCount);
                        int reachable = 0;
                        for (byte[] hash : storedNodes(store)) {
                            boolean marked = ours.contains(hash);
                            assertThat(marked).as(threads + " threads").isEqualTo(library.contains(hash));
                            if (marked) reachable++;
                        }
                        assertThat(reachable).isEqualTo(ourCount).isLessThan(storedNodes(store).size());
                    }
                }
            } finally {
                db.releaseSnapshot(snapshot);
            }
        }
    }

    /**
     * A node missing deep in one version fails the whole walk, whichever worker reaches it: every worker stops and
     * the call throws, so the pass deletes nothing.
     */
    @Test
    void aMissingNodeStopsEveryWorker(@TempDir Path directory) throws Exception {
        try (RocksDbNodeStore store = new RocksDbNodeStore(directory.resolve("nodes").toString())) {
            MpfTrie trie = new MpfTrie(store);
            SplittableRandom random = new SplittableRandom(7);
            List<byte[]> roots = new ArrayList<>();
            for (int version = 0; version < 200; version++) {
                for (int change = 0; change < 20; change++) {
                    trie.put(bytes("account-" + random.nextInt(2_000)), bytes("balance-" + random.nextInt(1_000)));
                }
                roots.add(trie.getRootHash());
            }
            RocksDB db = store.db();
            KeyPrefixer prefixer = store.keyPrefixer();
            byte[] victim = null;
            Snapshot snapshot = db.getSnapshot();
            try (MpfReachableMarks marks = MpfReachableMarks.create(db)) {
                marks.markReachable(store.nodesHandle(), prefixer, snapshot, roots, 8);
                List<byte[]> stored = storedNodes(store);
                for (int index = stored.size() / 2; victim == null; index++) {
                    byte[] hash = stored.get(index % stored.size());
                    if (marks.contains(hash) && roots.stream().noneMatch(root -> java.util.Arrays.equals(root, hash))) {
                        victim = hash; // reachable, and not a root
                    }
                }
            } finally {
                db.releaseSnapshot(snapshot);
            }
            byte[] key = java.util.Arrays.copyOf(prefixer.namespaceStart(), prefixer.namespaceStart().length + 32);
            System.arraycopy(victim, 0, key, prefixer.namespaceStart().length, 32);
            db.delete(store.nodesHandle(), key);
            Snapshot without = db.getSnapshot();
            try (MpfReachableMarks marks = MpfReachableMarks.create(db)) {
                assertThatThrownBy(() -> marks.markReachable(store.nodesHandle(), prefixer, without, roots, 8))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("missing or malformed");
            } finally {
                db.releaseSnapshot(without);
            }
        }
    }

    /** Nodes decode strictly: a branch's child slots, no child for a leaf, and any other shape is refused. */
    @Test
    void decodesNodesStrictly() throws Exception {
        for (int seed = 0; seed < 50; seed++) {
            assertThat(MpfReachableMarks.children(MpfNodeCacheTest.leaf(seed))).isEmpty();
            List<byte[]> children = MpfReachableMarks.children(MpfNodeCacheTest.branch(seed));
            assertThat(children).isNotEmpty().allSatisfy(child -> assertThat(child).hasSize(32));
        }
        co.nstant.in.cbor.model.Array badBranch = new co.nstant.in.cbor.model.Array();
        for (int slot = 0; slot < 17; slot++) {
            badBranch.add(new co.nstant.in.cbor.model.ByteString(slot == 3 ? new byte[5] : new byte[0]));
        }
        co.nstant.in.cbor.model.Array badExtension = new co.nstant.in.cbor.model.Array();
        badExtension.add(new co.nstant.in.cbor.model.ByteString(new byte[]{0x00, 0x12})); // HP: even extension
        badExtension.add(new co.nstant.in.cbor.model.ByteString(new byte[31]));
        for (byte[] malformed : List.of(cbor(badBranch), cbor(badExtension), bytes("not a node"), new byte[0])) {
            assertThatThrownBy(() -> MpfReachableMarks.children(malformed))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static byte[] cbor(co.nstant.in.cbor.model.DataItem item) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        new co.nstant.in.cbor.CborEncoder(out).encode(item);
        return out.toByteArray();
    }

    private static List<byte[]> storedNodes(RocksDbNodeStore store) {
        KeyPrefixer prefixer = store.keyPrefixer();
        List<byte[]> hashes = new ArrayList<>();
        try (ReadOptions options = prefixer.createNamespaceScanReadOptions();
             RocksIterator iterator = store.db().newIterator(store.nodesHandle(), options)) {
            for (iterator.seek(prefixer.namespaceStart()); iterator.isValid(); iterator.next()) {
                if (!prefixer.hasCorrectPrefix(iterator.key())) break;
                if (iterator.key().length == 33) hashes.add(prefixer.unprefix(iterator.key()));
            }
        }
        return hashes;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
