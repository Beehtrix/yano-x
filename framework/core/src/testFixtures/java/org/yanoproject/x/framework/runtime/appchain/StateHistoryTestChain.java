package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * A ledger with state history capture on whose blocks carry chosen write records and synthetic state roots, committed
 * through the one commit point without building a trie: for sealing tests, where the records and the header roots are
 * what matters, not the trie behind them. The roots are derived from a seed and the height, so two chains with the same
 * seed have the same roots.
 */
final class StateHistoryTestChain implements AutoCloseable {
    static final long GIB = 1L << 30;

    final Path ledgerPath;
    final AppLedgerStore store;
    final StateHistoryQueue queue;
    final StateHistorySettings settings;
    final AtomicLong clock;
    final AtomicLong free;
    private final String rootSeed;
    /** With trie roots: the trie the committed writes are applied to, and its root after each height. */
    private final com.bloxbean.cardano.vds.mpf.MpfTrie trie;
    private final MemoryNodes trieNodes = new MemoryNodes();
    private final TreeMap<Long, byte[]> trieRoots;
    /** What was committed and captured, by height (tests compare segments against it). */
    final TreeMap<Long, List<StateChangeRecordCodec.Entry>> records = new TreeMap<>();

    private StateHistoryTestChain(Path ledgerPath, StateHistorySettings settings, AtomicLong clock, AtomicLong free,
                                  String rootSeed) {
        this.ledgerPath = ledgerPath;
        this.settings = settings;
        this.clock = clock;
        this.free = free;
        this.rootSeed = rootSeed;
        this.trie = rootSeed == null ? new com.bloxbean.cardano.vds.mpf.MpfTrie(trieNodes) : null;
        this.trieRoots = new TreeMap<>();
        this.store = new AppLedgerStore(ledgerPath.toString(), LoggerFactory.getLogger("state-history-chain"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, new byte[32]));
        this.queue = store.enableStateHistoryForTesting(settings, free::get, clock::get);
    }

    static StateHistoryTestChain open(Path ledgerPath, StateHistorySettings settings) {
        return open(ledgerPath, settings, new AtomicLong(1_000_000), "roots");
    }

    static StateHistoryTestChain open(Path ledgerPath, StateHistorySettings settings, AtomicLong clock,
                                      String rootSeed) {
        return new StateHistoryTestChain(ledgerPath, settings, clock, new AtomicLong(100 * GIB), rootSeed);
    }

    /**
     * A chain whose header roots are the real MPF roots of its committed writes (an in-memory trie), for rebuild
     * tests; it cannot be reopened.
     */
    static StateHistoryTestChain withTrieRoots(Path ledgerPath, StateHistorySettings settings) {
        return new StateHistoryTestChain(ledgerPath, settings, new AtomicLong(1_000_000), new AtomicLong(100 * GIB),
                null);
    }

    /** The trie of a chain {@link #withTrieRoots with trie roots} at {@code height} (every version is kept). */
    com.bloxbean.cardano.vds.mpf.MpfTrie trieAt(long height) {
        byte[] root = root(height);
        return Arrays.equals(root, new byte[32]) ? new com.bloxbean.cardano.vds.mpf.MpfTrie(trieNodes)
                : new com.bloxbean.cardano.vds.mpf.MpfTrie(trieNodes, root);
    }

    /** The state at {@code height}, replayed from the committed records: key to value, ordered by key. */
    TreeMap<byte[], byte[]> stateAt(long height) {
        TreeMap<byte[], byte[]> state = new TreeMap<>(Arrays::compareUnsigned);
        records.headMap(height, true).values().forEach(entries -> entries.forEach(entry -> {
            if (entry.value() == null) {
                state.remove(entry.key());
            } else {
                state.put(entry.key(), entry.value());
            }
        }));
        return state;
    }

    /** Closes this chain's store and opens it again over the same files and settings: a restart. */
    StateHistoryTestChain reopen() {
        store.close();
        StateHistoryTestChain reopened = new StateHistoryTestChain(ledgerPath, settings, clock, free, rootSeed);
        reopened.records.putAll(records);
        return reopened;
    }

    StateHistorySealer sealer(String chainId, StateHistorySealer.Faults faults) {
        return store.stateHistorySealer(settings, chainId, clock::get, faults);
    }

    StateHistorySealer sealer() {
        return sealer("state-history", StateHistorySealer.Faults.NONE);
    }

    /** The header root of {@code height}: synthetic, or the trie's root with trie roots. */
    byte[] root(long height) {
        if (trie != null) {
            return height == 0 ? new byte[32] : trieRoots.get(height).clone();
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(rootSeed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update(ByteBuffer.allocate(8).putLong(height).array());
            return digest.digest();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Commits the next block with {@code writes} (key to value, {@code null} for a delete) as its write record. */
    long commit(Map<byte[], byte[]> writes) {
        long height = store.tipHeight() + 1;
        byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : store.tipHash();
        if (trie != null) {
            List<com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation> mutations = new ArrayList<>();
            writes.forEach((key, value) -> mutations.add(value == null
                    ? com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation.delete(key)
                    : com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation.put(key, value)));
            if (!mutations.isEmpty()) {
                trie.applyBatch(mutations);
            }
            byte[] root = trie.getRootHash();
            trieRoots.put(height, root == null ? new byte[32] : root);
        }
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "state-history", height, previous, 0, new byte[0],
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(List.of()), root(height), List.of(),
                new byte[32], FinalityCert.empty());
        RecordedCommit commit = new RecordedCommit(store, queue, height, root(height), writes);
        try (WriteBatch batch = new WriteBatch()) {
            store.commitBlock(block, AppBlockCodec.blockHash(block), commit, batch, List.of());
        }
        if (commit.ticket != null && commit.ticket.captured()) {
            List<StateChangeRecordCodec.Entry> entries = new ArrayList<>();
            writes.forEach((key, value) -> entries.add(new StateChangeRecordCodec.Entry(key, value)));
            records.put(height, entries);
        }
        return height;
    }

    /** Commits {@code count} blocks of {@code payments} payment-shaped writes each (see {@link #payments}). */
    void commitPayments(int count, int payments, java.util.Random random) {
        for (int block = 0; block < count; block++) {
            commit(payments(store.tipHeight() + 1, payments, random));
        }
    }

    /**
     * The writes of a block of {@code payments} payments: per payment two balance puts (36-byte key, 100-byte value),
     * a replay marker put (43-byte key, 48-byte value) and a delete of an expired marker, as in the ADR-076 T1 shape.
     */
    static Map<byte[], byte[]> payments(long height, int payments, java.util.Random random) {
        Map<byte[], byte[]> unique = new TreeMap<>(Arrays::compareUnsigned);
        for (int payment = 0; payment < payments; payment++) {
            unique.put(key("bal:", 36, random.nextInt(10_000)), bytes(100, random));
            unique.put(key("bal:", 36, random.nextInt(10_000)), bytes(100, random));
            unique.put(key("seen:", 43, height * 100_000 + payment), bytes(48, random));
            unique.put(key("seen:", 43, Math.max(0, height - 50) * 100_000 + payment), null);
        }
        // Unordered, as a candidate's write set is.
        List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(unique.entrySet());
        java.util.Collections.shuffle(entries, random);
        Map<byte[], byte[]> writes = new LinkedHashMap<>();
        entries.forEach(entry -> writes.put(entry.getKey(), entry.getValue()));
        return writes;
    }

    private static byte[] key(String prefix, int length, long id) {
        byte[] key = new byte[length];
        byte[] head = prefix.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(head, 0, key, 0, head.length);
        ByteBuffer.wrap(key, length - 8, 8).putLong(id);
        return key;
    }

    private static byte[] bytes(int length, java.util.Random random) {
        byte[] value = new byte[length];
        random.nextBytes(value);
        return value;
    }

    /** The records of {@code [from, to]} as sorted entries, by height. */
    Map<Long, List<StateChangeRecordCodec.Entry>> sortedRecords(long from, long to) {
        Map<Long, List<StateChangeRecordCodec.Entry>> sorted = new TreeMap<>();
        records.subMap(from, true, to, true).forEach((height, entries) -> sorted.put(height, sorted(entries)));
        return sorted;
    }

    static List<StateChangeRecordCodec.Entry> sorted(List<StateChangeRecordCodec.Entry> entries) {
        List<StateChangeRecordCodec.Entry> sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> Arrays.compareUnsigned(a.key(), b.key()));
        return sorted;
    }

    /** Every change row of the segment in {@code directory}, by height, in row order. */
    static Map<Long, List<StateChangeRecordCodec.Entry>> segmentRows(Path directory) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(directory).orElseThrow());
        Map<Long, List<StateChangeRecordCodec.Entry>> rows = new TreeMap<>();
        for (long height = manifest.from(); height <= manifest.to(); height++) {
            rows.put(height, new ArrayList<>());
        }
        try (StateHistoryParquet parquet = StateHistoryParquet.open(directory, StateHistorySettings.DEFAULTS.memoryLimitBytes(),
                directory.getParent().resolve(".test-duckdb-tmp"))) {
            for (StateHistorySegment.FileEntry file : manifest.files()) {
                if (!file.name().equals(StateHistorySegment.BLOCKS)) {
                    parquet.readChanges(file.name(), row -> {
                        List<StateChangeRecordCodec.Entry> height = rows.get(row.height());
                        if (row.ordinal() != height.size()) {
                            throw new AssertionError("row out of order at height " + row.height());
                        }
                        height.add(new StateChangeRecordCodec.Entry(row.key(), row.value()));
                    });
                }
            }
        }
        return rows;
    }

    static List<StateHistoryParquet.BlockRow> blockRows(Path directory) throws Exception {
        try (StateHistoryParquet parquet = StateHistoryParquet.open(directory, StateHistorySettings.DEFAULTS.memoryLimitBytes(),
                directory.getParent().resolve(".test-duckdb-tmp"))) {
            return parquet.readBlocks();
        }
    }

    /** The queued heights now, read from the column family. */
    List<Long> queuedHeights() {
        List<Long> heights = new ArrayList<>();
        for (long height = 1; height <= store.tipHeight(); height++) {
            if (!store.stateChangeRecordParts(height).isEmpty()) {
                heights.add(height);
            }
        }
        return heights;
    }

    @Override
    public void close() {
        store.close();
    }

    /** A prepared commit that reports a synthetic root and stages {@code writes} as the height's write record. */
    private static final class RecordedCommit implements StagedStateCommit {
        private final StateCommitmentIdentity identity;
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        private final byte[] root;
        private final StateHistoryQueue queue;
        private final Map<byte[], byte[]> writes;
        private StateHistoryQueue.Ticket ticket;
        private boolean staged;

        private RecordedCommit(AppLedgerStore store, StateHistoryQueue queue, long targetHeight, byte[] root,
                               Map<byte[], byte[]> writes) {
            this.identity = store.stateCommitmentIdentity();
            this.baseHeight = store.tipHeight();
            byte[] committed = store.stateRoot();
            this.baseRoot = committed != null ? committed : new byte[32];
            this.targetHeight = targetHeight;
            this.root = root.clone();
            this.queue = queue;
            this.writes = writes;
        }

        @Override public StateCommitmentIdentity identity() { return identity; }
        @Override public long baseHeight() { return baseHeight; }
        @Override public byte[] baseRoot() { return baseRoot.clone(); }
        @Override public long targetHeight() { return targetHeight; }
        @Override public byte[] stateRoot() { return root.clone(); }
        @Override public int mutationCount() { return writes.size(); }
        @Override public boolean staged() { return staged; }

        @Override
        public void stage(WriteBatch batch) {
            staged = true;
            ticket = queue.stage(batch, targetHeight, visitor -> writes.forEach(visitor::accept));
        }

        @Override
        public void durable() {
            queue.durable(ticket);
        }

        @Override
        public void commitFailed() {
            if (ticket != null) {
                queue.commitFailed(ticket);
            }
        }

        @Override public void close() { }
    }

    /** Trie nodes in memory, never deleted. */
    static final class MemoryNodes implements com.bloxbean.cardano.vds.core.api.NodeStore {
        private final Map<ByteBuffer, byte[]> nodes = new java.util.HashMap<>();

        @Override
        public byte[] get(byte[] key) {
            byte[] node = nodes.get(ByteBuffer.wrap(key));
            return node == null ? null : node.clone();
        }

        @Override
        public void put(byte[] key, byte[] value) {
            nodes.put(ByteBuffer.wrap(key.clone()), value.clone());
        }

        @Override
        public void delete(byte[] key) {
            // Content-addressed: kept, so every version stays readable.
        }
    }

    /** A clock for sealer tests. */
    static LongSupplier clockOf(AtomicLong clock) {
        return clock::get;
    }
}
