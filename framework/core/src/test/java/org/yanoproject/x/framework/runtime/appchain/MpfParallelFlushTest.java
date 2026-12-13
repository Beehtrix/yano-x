package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-067 D14 parity gates for the parallel MPF flush. The same random blocks run in lockstep on ledgers with
 * {@code threads = 0} (the per-key loop) and {@code threads = 1, 2, 4, 8} (the trie's batch update). Every mid-block
 * root, committed root, read, proof and the key/value set walked from each root must agree with the per-key loop, as
 * must the reachable node bytes of every root. Between the batch ledgers the whole node store must be byte-identical:
 * the pool size and thread timing leave no trace.
 */
class MpfParallelFlushTest {
    private static final byte[] ZERO = new byte[32];
    private static final int[] THREADS = {0, 1, 2, 4, 8};

    /** One ledger per thread count; operations run on all of them in the same order. */
    private static final class Lockstep implements AutoCloseable {
        final List<AppLedgerStore> ledgers = new ArrayList<>();
        final List<ParallelExecution> pools = new ArrayList<>();
        final List<CandidateState> candidates = new ArrayList<>();

        Lockstep(Path directory) {
            for (int threads : THREADS) {
                AppLedgerStore ledger = new AppLedgerStore(directory.resolve("threads-" + threads).toString(),
                        LoggerFactory.getLogger("parallel-flush"));
                ParallelExecution pool = new ParallelExecution(threads);
                ledger.useParallelExecution(pool);
                ledgers.add(ledger);
                pools.add(pool);
            }
        }

        void begin() {
            candidates.clear();
            for (AppLedgerStore ledger : ledgers) {
                byte[] root = ledger.stateRoot();
                candidates.add(ledger.stateBackend().beginCandidate(ledger.tipHeight(),
                        root != null ? root : ZERO, ledger.tipHeight() + 1));
            }
        }

        void each(Consumer<CandidateState> step) {
            candidates.forEach(step);
        }

        byte[] sameRoot(String what) {
            byte[] expected = candidates.getFirst().stateRoot();
            for (int i = 1; i < candidates.size(); i++) {
                assertThat(candidates.get(i).stateRoot()).as(what + " at threads=" + THREADS[i]).isEqualTo(expected);
            }
            return expected;
        }

        void sameGet(byte[] key, String what) {
            Optional<byte[]> expected = candidates.getFirst().get(key);
            for (int i = 1; i < candidates.size(); i++) {
                assertSame(candidates.get(i).get(key), expected, what + " at threads=" + THREADS[i]);
            }
        }

        byte[] commit() {
            byte[] root = null;
            for (int i = 0; i < ledgers.size(); i++) {
                byte[] committed = MpfParallelFlushTest.commit(ledgers.get(i), candidates.get(i));
                if (root == null) root = committed;
                assertThat(committed).as("committed root at threads=" + THREADS[i]).isEqualTo(root);
            }
            candidates.clear();
            return root;
        }

        void discard() {
            candidates.forEach(CandidateState::discard);
            candidates.clear();
        }

        @Override
        public void close() {
            candidates.forEach(CandidateState::discard);
            ledgers.forEach(AppLedgerStore::close);
            pools.forEach(ParallelExecution::close);
        }
    }

    @Test
    void randomBlocksGiveTheSameRootsProofsAndNodesAtEveryThreadCount(@TempDir Path directory) throws Exception {
        SplittableRandom random = new SplittableRandom(67_14L);
        byte[][] keys = new byte[3000][];
        for (int i = 0; i < keys.length; i++) keys[i] = bytes("account-" + i);
        byte[][] oneNibble = keysUnderOneNibble(keys, 3);
        try (Lockstep lockstep = new Lockstep(directory)) {
            // A populated base: 2,000 keys under a branch root.
            lockstep.begin();
            for (int i = 0; i < 2000; i++) {
                byte[] key = keys[i];
                byte[] value = bytes("base-" + i);
                lockstep.each(candidate -> candidate.put(key, value));
            }
            checkCommitted(lockstep, lockstep.commit(), keys, random);

            for (int block = 0; block < 60; block++) {
                lockstep.begin();
                String what = "block " + block;
                switch (block % 10) {
                    case 3 -> collapse(lockstep, keys, random, 0); // every key deleted: the empty trie
                    case 4 -> collapse(lockstep, keys, random, 1); // one key left: a leaf root
                    case 7 -> collapse(lockstep, keys, random, 2 + random.nextInt(3)); // a few keys left
                    case 8 -> { // every write under one first nibble of the hashed path
                        for (int op = 0; op < 200; op++) {
                            byte[] key = oneNibble[random.nextInt(oneNibble.length)];
                            if (random.nextInt(4) == 0) {
                                lockstep.each(candidate -> candidate.delete(key));
                            } else {
                                byte[] value = bytes("nibble-" + random.nextInt(1000));
                                lockstep.each(candidate -> candidate.put(key, value));
                            }
                        }
                    }
                    case 9 -> { // no writes: an empty flush
                        lockstep.sameRoot(what + " empty");
                    }
                    default -> randomBlock(lockstep, keys, random, what);
                }
                if (random.nextInt(8) == 0) {
                    lockstep.discard();
                    continue;
                }
                checkCommitted(lockstep, lockstep.commit(), keys, random);
            }

            // The pooled ledgers really ran the batch on worker threads, and wrote fewer nodes than the loop.
            assertThat(lockstep.pools.getLast().workerTasks()).isPositive();
            Map<String, byte[]> serialNodes = allNodes(lockstep.ledgers.getFirst());
            Map<String, byte[]> batchNodes = allNodes(lockstep.ledgers.get(1));
            assertThat(batchNodes.size()).isLessThan(serialNodes.size());
        }
    }

    @Test
    void anEmptyBaseAndASingleWriteFlushLikeTheLoop(@TempDir Path directory) {
        try (Lockstep lockstep = new Lockstep(directory)) {
            lockstep.begin();
            lockstep.sameRoot("empty trie");
            lockstep.each(candidate -> candidate.put(bytes("only"), bytes("value")));
            lockstep.sameRoot("one leaf");
            byte[] root = lockstep.commit();
            lockstep.begin();
            lockstep.each(candidate -> candidate.put(bytes("second"), bytes("value")));
            lockstep.sameRoot("leaf to branch");
            lockstep.each(candidate -> candidate.delete(bytes("second")));
            assertThat(lockstep.sameRoot("back to the leaf")).isEqualTo(root);
            lockstep.each(candidate -> candidate.delete(bytes("only")));
            assertThat(lockstep.sameRoot("empty again")).isEqualTo(ZERO);
            lockstep.commit();
        }
    }

    @Test
    void aFailedBatchFallsBackToTheLoopFromTheSameRoot(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory);
             ParallelExecution pool = new ParallelExecution(4)) {
            MpfTrie reference = new MpfTrie(new MapNodeStore());
            CandidateState base = begin(ledger);
            for (int i = 0; i < 400; i++) {
                base.put(bytes("k" + i), bytes("v" + i));
                reference.put(bytes("k" + i), bytes("v" + i));
            }
            byte[] committedRoot = commit(ledger, base);

            // One read of a root child fails, on whichever thread updates that subtree: the batch fails, and the
            // per-key loop from the flush's starting root succeeds.
            FlakyStore store = new FlakyStore(ledger.mpfNodeStore());
            MpfAuthenticatedStateBackend backend = new MpfAuthenticatedStateBackend(ledger, store,
                    ledger.stateCommitmentIdentity(), StateCommitFaultInjector.NONE);
            // The store fails below the node cache: with the cache on, a cached node would never fail.
            backend.nodeCache().resize(0);
            backend.useParallelExecution(pool);
            CandidateState candidate = backend.beginCandidate(1, committedRoot, 2);
            for (int i = 0; i < 400; i += 3) {
                candidate.put(bytes("k" + i), bytes("w" + i));
                reference.put(bytes("k" + i), bytes("w" + i));
            }
            candidate.delete(bytes("k1"));
            reference.delete(bytes("k1"));
            store.failOnce(path(ledger, committedRoot, bytes("k3")).get(1)); // k3's root child
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            assertThat(store.failed.get()).as("the one-shot read failure fired").isTrue();
            assertThat(backend.flushFallbacks()).isEqualTo(1);
            candidate.discard();

            // A store that fails on every thread: the flush throws, keeps every write, and a retry agrees.
            CandidateState failing = backend.beginCandidate(1, committedRoot, 2);
            failing.put(bytes("k5"), bytes("x5"));
            failing.delete(bytes("k6"));
            store.readsLeft.set(3);
            assertThatThrownBy(failing::stateRoot).hasStackTraceContaining("node store unavailable");
            store.readsLeft.set(Integer.MAX_VALUE);
            assertThat(failing.get(bytes("k5"))).hasValue(bytes("x5"));
            assertThat(failing.get(bytes("k6"))).isEmpty();
            MpfTrie expected = new MpfTrie(new MapNodeStore());
            for (int i = 0; i < 400; i++) expected.put(bytes("k" + i), bytes(i == 5 ? "x5" : "v" + i));
            expected.delete(bytes("k6"));
            assertThat(failing.stateRoot()).isEqualTo(expected.getRootHash());
            failing.discard();
            assertThat(ledger.stateRoot()).isEqualTo(committedRoot);
        }
    }

    /**
     * Two keys whose hashed paths share their first nibble make an extension root, so the batch runs the per-key loop
     * itself. A read failure on the second key's leaf leaves that loop part way; the fallback restores the flush's
     * starting root and replays both final values.
     */
    @Test
    void aBatchFailingPartWayThroughItsOwnLoopFallsBackFromTheStartingRoot(@TempDir Path directory) {
        byte[] first = bytes("k0");
        byte[] second = bytes("k2");
        assertThat(firstNibble(first)).as("an extension root").isEqualTo(firstNibble(second));
        try (AppLedgerStore ledger = open(directory);
             ParallelExecution pool = new ParallelExecution(4)) {
            CandidateState base = begin(ledger);
            base.put(first, bytes("a"));
            base.put(second, bytes("b"));
            byte[] committedRoot = commit(ledger, base);

            FlakyStore store = new FlakyStore(ledger.mpfNodeStore());
            MpfAuthenticatedStateBackend backend = new MpfAuthenticatedStateBackend(ledger, store,
                    ledger.stateCommitmentIdentity(), StateCommitFaultInjector.NONE);
            // The store fails below the node cache: with the cache on, a cached node would never fail.
            backend.nodeCache().resize(0);
            backend.useParallelExecution(pool);
            CandidateState candidate = backend.beginCandidate(1, committedRoot, 2);
            candidate.put(first, bytes("a2"));
            candidate.put(second, bytes("b2"));
            List<byte[]> secondPath = path(ledger, committedRoot, second);
            store.failOnce(secondPath.getLast()); // the second key's durable leaf

            MpfTrie serial = new MpfTrie(new MapNodeStore());
            serial.put(first, bytes("a2"));
            serial.put(second, bytes("b2"));
            assertThat(candidate.stateRoot()).isEqualTo(serial.getRootHash());
            assertThat(store.failed.get()).isTrue();
            assertThat(backend.flushFallbacks()).isEqualTo(1);
            assertThat(candidate.get(first)).hasValue(bytes("a2"));
            assertThat(candidate.get(second)).hasValue(bytes("b2"));
            candidate.discard();
        }
    }

    @Test
    void threadsZeroWritesExactlyTheNodesOfThePerKeyLoop(@TempDir Path directory) {
        try (AppLedgerStore ledger = open(directory);
             ParallelExecution single = new ParallelExecution(1)) {
            CandidateState base = begin(ledger);
            for (int i = 0; i < 300; i++) base.put(bytes("k" + i), bytes("v" + i));
            byte[] committedRoot = commit(ledger, base);
            Consumer<CandidateState> writes = candidate -> {
                for (int i = 0; i < 300; i += 2) candidate.put(bytes("k" + i), bytes("w" + i));
                for (int i = 1; i < 300; i += 7) candidate.delete(bytes("k" + i));
            };

            // The per-key loop over an overlay, as the candidate flushed before ADR-067.
            Map<String, byte[]> loopWrites = new HashMap<>();
            RocksDbNodeStore durable = ledger.mpfNodeStore();
            MpfTrie loop = new MpfTrie(new NodeStore() {
                @Override public byte[] get(byte[] key) {
                    String hex = HexFormat.of().formatHex(key);
                    return loopWrites.containsKey(hex) ? loopWrites.get(hex) : durable.get(key);
                }
                @Override public void put(byte[] key, byte[] value) {
                    loopWrites.put(HexFormat.of().formatHex(key), value.clone());
                }
                @Override public void delete(byte[] key) { loopWrites.put(HexFormat.of().formatHex(key), null); }
            }, committedRoot);
            // The buffer keeps the last write per key at the key's first-write position.
            Map<String, byte[]> buffered = new java.util.LinkedHashMap<>();
            for (int i = 0; i < 300; i += 2) buffered.put("k" + i, bytes("w" + i));
            for (int i = 1; i < 300; i += 7) buffered.put("k" + i, null);
            buffered.forEach((key, value) -> {
                if (value == null) loop.delete(bytes(key)); else loop.put(bytes(key), value);
            });

            CandidateState serial = begin(ledger);
            writes.accept(serial);
            try (StagedStateCommit prepared = (StagedStateCommit) serial.prepare()) {
                assertThat(prepared.stateRoot()).isEqualTo(loop.getRootHash());
                assertThat(prepared.mutationCount()).isEqualTo(loopWrites.size());
            }

            ledger.useParallelExecution(single);
            CandidateState batch = begin(ledger);
            writes.accept(batch);
            try (StagedStateCommit prepared = (StagedStateCommit) batch.prepare()) {
                assertThat(prepared.stateRoot()).isEqualTo(loop.getRootHash());
                assertThat(prepared.mutationCount()).as("the batch skips replaced intermediate nodes")
                        .isLessThan(loopWrites.size());
            }
        }
    }

    // ------------------------------------------------------------------ block shapes

    private static void randomBlock(Lockstep lockstep, byte[][] keys, SplittableRandom random, String what) {
        int operations = 1 + random.nextInt(600);
        for (int op = 0; op < operations; op++) {
            byte[] key = keys[random.nextInt(keys.length)];
            int choice = random.nextInt(100);
            if (choice < 55) {
                byte[] value = random.nextInt(16) == 0 ? new byte[0] : bytes("v" + random.nextInt(100_000));
                lockstep.each(candidate -> candidate.put(key, value));
            } else if (choice < 85) {
                lockstep.each(candidate -> candidate.delete(key));
            } else if (choice < 98) {
                lockstep.sameGet(key, what + " get");
            } else {
                lockstep.sameRoot(what + " mid-block root");
            }
        }
    }

    /** Deletes every present key but {@code keep} (the first ones present), so the root collapses. */
    private static void collapse(Lockstep lockstep, byte[][] keys, SplittableRandom random, int keep) {
        AppLedgerStore serial = lockstep.ledgers.getFirst();
        int kept = 0;
        for (byte[] key : keys) {
            if (serial.stateGet(key).isEmpty()) continue;
            if (kept < keep) {
                kept++;
                continue;
            }
            lockstep.each(candidate -> candidate.delete(key));
        }
        if (random.nextBoolean()) lockstep.sameRoot("collapsed root");
        // Then grow again in the same block, so the next base is populated.
        for (int i = 0; i < 500; i++) {
            byte[] key = keys[random.nextInt(keys.length)];
            byte[] value = bytes("regrown-" + i);
            lockstep.each(candidate -> candidate.put(key, value));
        }
    }

    // ------------------------------------------------------------------ committed-state checks

    private static void checkCommitted(Lockstep lockstep, byte[] root, byte[][] keys, SplittableRandom random)
            throws Exception {
        AppLedgerStore serial = lockstep.ledgers.getFirst();
        for (int sample = 0; sample < 40; sample++) {
            byte[] key = sample % 10 == 9 ? bytes("never-written-" + sample) : keys[random.nextInt(keys.length)];
            Optional<byte[]> value = serial.stateGet(key);
            Optional<byte[]> proof = Arrays.equals(root, ZERO) ? Optional.empty() : serial.stateProofWire(key);
            for (int i = 1; i < lockstep.ledgers.size(); i++) {
                AppLedgerStore ledger = lockstep.ledgers.get(i);
                assertSame(ledger.stateGet(key), value, "committed value at threads=" + THREADS[i]);
                if (Arrays.equals(root, ZERO)) continue; // an empty trie has no proofs
                Optional<byte[]> other = ledger.stateProofWire(key);
                assertThat(other.isPresent()).isEqualTo(proof.isPresent());
                if (proof.isPresent()) {
                    assertThat(other.orElseThrow()).as("proof at threads=" + THREADS[i]).isEqualTo(proof.get());
                }
            }
        }
        if (Arrays.equals(root, ZERO)) return;
        // Against the loop: the same reachable node bytes and the same walked key/value set.
        Map<String, byte[]> reachable = reachable(serial, root);
        for (int i = 1; i < lockstep.ledgers.size(); i++) {
            assertSameNodes(reachable(lockstep.ledgers.get(i), root), reachable,
                    "reachable nodes at threads=" + THREADS[i]);
        }
        // Between the batch ledgers: byte-identical node stores, the overlay merge included.
        Map<String, byte[]> batchNodes = allNodes(lockstep.ledgers.get(1));
        for (int i = 2; i < lockstep.ledgers.size(); i++) {
            assertSameNodes(allNodes(lockstep.ledgers.get(i)), batchNodes, "node store at threads=" + THREADS[i]);
        }
    }

    /** The nodes reachable from {@code root}, recorded while walking every entry, and the walked entries. */
    private static Map<String, byte[]> reachable(AppLedgerStore ledger, byte[] root) {
        RocksDbNodeStore durable = ledger.mpfNodeStore();
        Map<String, byte[]> seen = new TreeMap<>();
        NodeStore recording = new NodeStore() {
            @Override public byte[] get(byte[] key) {
                byte[] value = durable.get(key);
                if (value != null) seen.put(HexFormat.of().formatHex(key), value.clone());
                return value;
            }
            @Override public void put(byte[] key, byte[] value) { throw new UnsupportedOperationException(); }
            @Override public void delete(byte[] key) { throw new UnsupportedOperationException(); }
        };
        for (MpfTrie.Entry entry : new MpfTrie(recording, root).getAllEntries()) {
            seen.put("entry:" + HexFormat.of().formatHex(entry.getKey()), entry.getValue());
        }
        return seen;
    }

    private static Map<String, byte[]> allNodes(AppLedgerStore ledger) {
        RocksDbNodeStore nodes = ledger.mpfNodeStore();
        Map<String, byte[]> all = new TreeMap<>();
        try (RocksIterator iterator = nodes.db().newIterator(nodes.nodesHandle())) {
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                all.put(HexFormat.of().formatHex(iterator.key()), iterator.value());
            }
        }
        return all;
    }

    private static void assertSameNodes(Map<String, byte[]> actual, Map<String, byte[]> expected, String what)
            throws Exception {
        assertThat(actual.keySet()).as(what + " keys").isEqualTo(expected.keySet());
        assertThat(digest(actual)).as(what + " bytes").isEqualTo(digest(expected));
    }

    private static String digest(Map<String, byte[]> nodes) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        nodes.forEach((key, value) -> {
            sha.update(key.getBytes(StandardCharsets.UTF_8));
            sha.update(value);
        });
        return HexFormat.of().formatHex(sha.digest());
    }

    // ------------------------------------------------------------------ helpers

    private static byte[][] keysUnderOneNibble(byte[][] keys, int nibble) {
        List<byte[]> out = new ArrayList<>();
        for (byte[] key : keys) {
            if (((Blake2bUtil.blake2bHash256(key)[0] >> 4) & 0x0f) == nibble) out.add(key);
        }
        assertThat(out).hasSizeGreaterThan(50);
        return out.toArray(new byte[0][]);
    }

    /** Fails reads: {@code readsLeft} counts down on every thread; {@link #failOnce} fails one node's next read. */
    private static final class FlakyStore extends RocksDbNodeStore {
        final AtomicInteger readsLeft = new AtomicInteger(Integer.MAX_VALUE);
        final AtomicReference<String> failNode = new AtomicReference<>();
        final AtomicBoolean failed = new AtomicBoolean();

        FlakyStore(RocksDbNodeStore durable) {
            super(durable.db(), durable.nodesHandle(), durable.keyPrefixer());
        }

        void failOnce(byte[] nodeHash) {
            failNode.set(HexFormat.of().formatHex(nodeHash));
        }

        @Override
        public byte[] get(byte[] key) {
            String target = failNode.get();
            if (target != null && target.equals(HexFormat.of().formatHex(key)) && failNode.compareAndSet(target, null)) {
                failed.set(true);
                throw new IllegalStateException("node read refused once");
            }
            if (readsLeft.getAndUpdate(n -> n == Integer.MAX_VALUE ? n : n - 1) <= 0) {
                throw new IllegalStateException("node store unavailable");
            }
            return super.get(key);
        }
    }

    /** The durable node hashes read, in order, to look {@code key} up from {@code root}: the root first. */
    private static List<byte[]> path(AppLedgerStore ledger, byte[] root, byte[] key) {
        RocksDbNodeStore durable = ledger.mpfNodeStore();
        List<byte[]> read = new ArrayList<>();
        NodeStore recording = new NodeStore() {
            @Override public byte[] get(byte[] hash) {
                read.add(hash.clone());
                return durable.get(hash);
            }
            @Override public void put(byte[] hash, byte[] value) { throw new UnsupportedOperationException(); }
            @Override public void delete(byte[] hash) { throw new UnsupportedOperationException(); }
        };
        assertThat(new MpfTrie(recording, root).get(key)).isNotNull();
        return read;
    }

    private static int firstNibble(byte[] key) {
        return (Blake2bUtil.blake2bHash256(key)[0] >> 4) & 0x0f;
    }

    private static AppLedgerStore open(Path directory) {
        return new AppLedgerStore(directory.resolve("ledger").toString(), LoggerFactory.getLogger("parallel-flush"));
    }

    private static CandidateState begin(AppLedgerStore ledger) {
        byte[] root = ledger.stateRoot();
        return ledger.stateBackend().beginCandidate(ledger.tipHeight(), root != null ? root : ZERO,
                ledger.tipHeight() + 1);
    }

    private static byte[] commit(AppLedgerStore ledger, CandidateState candidate) {
        StagedStateCommit prepared = (StagedStateCommit) candidate.prepare();
        long height = ledger.tipHeight() + 1;
        byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
        AppBlock block = block(height, previous, prepared.stateRoot());
        try (prepared; WriteBatch batch = new WriteBatch()) {
            ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        }
        return prepared.stateRoot();
    }

    private static void assertSame(Optional<byte[]> actual, Optional<byte[]> expected, String what) {
        assertThat(actual.isPresent()).as(what + " presence").isEqualTo(expected.isPresent());
        expected.ifPresent(value -> assertThat(actual.orElseThrow()).as(what).isEqualTo(value));
    }

    private static AppBlock block(long height, byte[] previousHash, byte[] root) {
        AppMessage message = AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(repeated((int) height, 32))
                .chainId("parallel-flush-chain")
                .topic("topic")
                .sender(repeated(8, 32))
                .senderSeq(height)
                .expiresAt(0)
                .body(bytes("body"))
                .authScheme(1)
                .authProof(repeated(9, 64))
                .build();
        List<AppMessage> messages = List.of(message);
        return new AppBlock(AppBlock.BLOCK_VERSION, "parallel-flush-chain", height, previousHash, 0, new byte[0],
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages), root, messages, repeated(8, 32),
                FinalityCert.empty());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] repeated(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] key) {
            byte[] value = nodes.get(HexFormat.of().formatHex(key));
            return value != null ? value.clone() : null;
        }

        @Override public void put(byte[] key, byte[] value) {
            nodes.put(HexFormat.of().formatHex(key), value.clone());
        }

        @Override public void delete(byte[] key) {
            nodes.remove(HexFormat.of().formatHex(key));
        }
    }
}
