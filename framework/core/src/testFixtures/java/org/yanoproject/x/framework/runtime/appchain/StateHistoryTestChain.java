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
        return commit(writes, List.of());
    }

    /** The member key the fixture signs messages with (ADR-076 D11 tests). */
    static final AppMessageSigner SIGNER = new AppMessageSigner("1f".repeat(32));

    /**
     * {@code count} signed messages for the next block on {@code topic}, sequenced after {@code firstSeq}: real
     * envelopes, with ids and Ed25519 proofs that check.
     */
    static List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> signedMessages(String chainId,
            String topic, long firstSeq, int count, int bodyBytes) {
        byte[] sender = java.util.HexFormat.of().parseHex(SIGNER.publicKeyHex());
        List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long seq = firstSeq + i;
            long expiresAt = 4_000_000_000L;
            byte[] body = new byte[bodyBytes];
            Arrays.fill(body, (byte) (seq % 251));
            messages.add(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.builder()
                    .version(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.ENVELOPE_VERSION)
                    .messageId(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.computeMessageId(
                            chainId, topic, sender, seq, expiresAt, body))
                    .chainId(chainId)
                    .topic(topic)
                    .sender(sender)
                    .senderSeq(seq)
                    .expiresAt(expiresAt)
                    .body(body)
                    .authScheme(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme.ED25519.getValue())
                    .authProof(SIGNER.sign(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage
                            .signedBodyBytes(chainId, topic, sender, seq, expiresAt, body)))
                    .build());
        }
        return messages;
    }

    /**
     * Commits the next block with {@code writes} and {@code messages} in block order. Like every block of a chain
     * (ADR-071 D1), it also puts its per-block entry {@code blockKey(H)} unless {@code writes} already writes a key
     * with the entry prefix ({@link #commitExactly} commits a record as given).
     */
    long commit(Map<byte[], byte[]> writes,
                List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages) {
        long height = store.tipHeight() + 1;
        if (writes.keySet().stream().noneMatch(StateHistorySnapshot::isEntryKey)) {
            Map<byte[], byte[]> withEntry = new LinkedHashMap<>(writes);
            withEntry.put(org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                    .blockKey(height), String.format("entry-%012d", height).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            writes = withEntry;
        }
        return commitExactly(writes, messages);
    }

    /** Commits the next block with exactly {@code writes} as its write record, no per-block entry added. */
    long commitExactly(Map<byte[], byte[]> writes,
                       List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages) {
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
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages), root(height), messages,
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

    /** Every write record of the segment in {@code directory}, by height, in record order. */
    static Map<Long, List<StateChangeRecordCodec.Entry>> segmentRows(Path directory) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(directory).orElseThrow());
        Map<Long, List<StateChangeRecordCodec.Entry>> rows = new TreeMap<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            if (file.changes()) {
                StateHistoryChunks.Records records = new StateHistoryChunks.Records(readChunk(directory, file));
                while (records.hasNext()) {
                    StateHistoryChunks.WriteRecord record = records.nextWriteRecord(Long.MAX_VALUE);
                    if (rows.put(record.height(), record.entries()) != null) {
                        throw new AssertionError("two records of height " + record.height());
                    }
                }
            }
        }
        return rows;
    }

    /** Every block row of the segment in {@code directory}, in record order. */
    static List<StateHistoryChunks.BlockRow> blockRows(Path directory) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(directory).orElseThrow());
        List<StateHistoryChunks.BlockRow> rows = new ArrayList<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            if (StateHistoryChunks.isFile(StateHistorySegment.BLOCKS, file.name())) {
                StateHistoryChunks.Records records = new StateHistoryChunks.Records(readChunk(directory, file));
                while (records.hasNext()) {
                    rows.add(records.nextBlockRow());
                }
            }
        }
        return rows;
    }

    /**
     * Rewrites {@code segment} as an attacker could: these write records, encoded as given (keys in any order), and
     * these block rows, under a manifest whose files, sizes, digests and id match the new files and whose state root is
     * {@code stateRoot}. Returns the new segment directory.
     */
    static Path rewriteSegment(Path segment, Map<Long, List<StateChangeRecordCodec.Entry>> records,
                               List<StateHistoryChunks.BlockRow> blocks, byte[] stateRoot) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        Path temporary = segment.resolveSibling(StateHistorySegment.TEMP_PREFIX + "forged");
        java.nio.file.Files.createDirectories(temporary);
        StateHistoryChunks.Writer changes = new StateHistoryChunks.Writer(temporary, StateHistorySegment.CHANGES);
        StateHistoryChunks.Writer blockRows = new StateHistoryChunks.Writer(temporary, StateHistorySegment.BLOCKS);
        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(4096);
        for (Map.Entry<Long, List<StateChangeRecordCodec.Entry>> record : records.entrySet()) {
            encoded.reset();
            org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter cbor =
                    new org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter(encoded);
            cbor.writeArrayHeader(2).writeUint(record.getKey()).writeArrayHeader(record.getValue().size());
            for (StateChangeRecordCodec.Entry entry : record.getValue()) {
                cbor.writeArrayHeader(2).writeBytes(entry.key());
                if (entry.value() == null) {
                    cbor.writeNull();
                } else {
                    cbor.writeBytes(entry.value());
                }
            }
            changes.appendRecord(encoded.array(), encoded.length(), record.getKey());
        }
        for (StateHistoryChunks.BlockRow block : blocks) {
            StateHistoryChunks.encodeBlockRow(block, encoded);
            blockRows.appendRecord(encoded.array(), encoded.length(), block.height());
        }
        List<StateHistorySegment.FileEntry> files = new ArrayList<>();
        changes.finish().forEach(chunk -> files.add(StateHistorySegment.FileEntry.of(chunk)));
        blockRows.finish().forEach(chunk -> files.add(StateHistorySegment.FileEntry.of(chunk)));
        byte[] bytes = new StateHistorySegment.Manifest(manifest.chain(), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), stateRoot, manifest.rows(), manifest.gaps(), manifest.heights(), files)
                .encode();
        java.nio.file.Files.write(temporary.resolve(StateHistorySegment.MANIFEST), bytes);
        StateHistorySegment.deleteTree(segment);
        Path target = segment.resolveSibling(StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes));
        java.nio.file.Files.move(temporary, target);
        return target;
    }

    /** Every body record of the segment in {@code directory} (ADR-076 D11): height to messages, in block order. */
    static TreeMap<Long, List<byte[]>> bodyRecords(Path directory) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(directory).orElseThrow());
        TreeMap<Long, List<byte[]>> bodies = new TreeMap<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            if (file.bodies()) {
                StateHistoryChunks.BodyRecords records = new StateHistoryChunks.BodyRecords(readChunk(directory, file));
                while (records.hasNext()) {
                    StateHistoryChunks.BodyRecord record = records.next();
                    bodies.computeIfAbsent(record.height(), h -> new ArrayList<>()).add(record.message());
                }
            }
        }
        return bodies;
    }

    /**
     * Rewrites the body part of {@code segment} as an attacker or a bug could: these body records (height to
     * messages, written with ordinals 0, 1, ...), every other file kept, under a manifest whose files, sizes, digests
     * and id match. Returns the new segment directory.
     */
    static Path rewriteBodies(Path segment, Map<Long, List<byte[]>> bodies) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        Path temporary = segment.resolveSibling(StateHistorySegment.TEMP_PREFIX + "forged-bodies");
        java.nio.file.Files.createDirectories(temporary);
        List<StateHistorySegment.FileEntry> files = new ArrayList<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            if (!file.bodies()) {
                java.nio.file.Files.copy(segment.resolve(file.name()), temporary.resolve(file.name()));
                files.add(file);
            }
        }
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(temporary, StateHistorySegment.BODIES);
        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(4096);
        for (Map.Entry<Long, List<byte[]>> height : new TreeMap<>(bodies).entrySet()) {
            int ordinal = 0;
            for (byte[] message : height.getValue()) {
                StateHistoryChunks.encodeBodyRecord(height.getKey(), ordinal++, message, encoded);
                writer.appendRecord(encoded.array(), encoded.length(), height.getKey());
            }
        }
        writer.finish().forEach(chunk -> files.add(StateHistorySegment.FileEntry.of(chunk)));
        byte[] bytes = new StateHistorySegment.Manifest(manifest.chain(), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), manifest.stateRoot(), manifest.rows(), manifest.gaps(), manifest.heights(),
                files).encode();
        java.nio.file.Files.write(temporary.resolve(StateHistorySegment.MANIFEST), bytes);
        StateHistorySegment.deleteTree(segment);
        Path target = segment.resolveSibling(StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes));
        java.nio.file.Files.move(temporary, target);
        return target;
    }

    /** One chunk of a segment, decoded and checked against its manifest identity. */
    static byte[] readChunk(Path directory, StateHistorySegment.FileEntry file) throws Exception {
        return StateHistoryChunks.read(directory.resolve(file.name()), file.name(), file.rawBytes(),
                file.rawSha256(), Long.MAX_VALUE);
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
