package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * ADR-067 M1 prefetch gate. The MPF candidate's read-ahead (D6) against an incremental reference trie and against a
 * candidate without read-ahead ({@code threads = 0}): random put, delete, get, prefetch and mid-block
 * {@code stateRoot()} sequences must give the same reads, mid-block roots, committed roots and proofs at every thread
 * count. Named cases cover a cached absence followed by a put and a cached presence followed by a delete across a
 * flush. A slow node store checks the stop-and-join: no read-ahead read overlaps a flush, and none runs after a flush,
 * prepare or discard returns.
 */
@Timeout(120)
class MpfCandidatePrefetchTest {
    private static final byte[] ZERO = new byte[32];
    private static final int[] THREADS = {0, 1, 2, 4, 8};

    // ------------------------------------------------------------------ the parity gate

    /** One ledger per thread count, plus the incremental reference; operations run on all in the same order. */
    private static final class Lockstep implements AutoCloseable {
        final List<AppLedgerStore> ledgers = new ArrayList<>();
        final List<ParallelExecution> pools = new ArrayList<>();
        final List<CandidateState> candidates = new ArrayList<>();
        final MapNodeStore referenceNodes = new MapNodeStore();
        MpfTrie reference = new MpfTrie(referenceNodes);

        Lockstep(Path directory) {
            for (int threads : THREADS) {
                AppLedgerStore ledger = new AppLedgerStore(directory.resolve("threads-" + threads).toString(),
                        LoggerFactory.getLogger("prefetch"));
                ParallelExecution pool = new ParallelExecution(threads);
                ledger.useParallelExecution(pool);
                ledgers.add(ledger);
                pools.add(pool);
            }
        }

        void begin() {
            candidates.clear();
            ledgers.forEach(ledger -> candidates.add(MpfCandidatePrefetchTest.begin(ledger)));
        }

        void put(byte[] key, byte[] value) {
            candidates.forEach(candidate -> candidate.put(key, value));
            reference.put(key, value);
        }

        void delete(byte[] key) {
            candidates.forEach(candidate -> candidate.delete(key));
            reference.delete(key);
        }

        void prefetch(List<byte[]> keys) {
            candidates.forEach(candidate -> candidate.prefetch(keys));
        }

        void sameGet(byte[] key, String what) {
            Optional<byte[]> expected = Optional.ofNullable(reference.get(key));
            for (int i = 0; i < candidates.size(); i++) {
                assertSame(candidates.get(i).get(key), expected, what + " at threads=" + THREADS[i]);
            }
        }

        void sameRoot(String what) {
            byte[] expected = root(reference);
            for (int i = 0; i < candidates.size(); i++) {
                assertThat(candidates.get(i).stateRoot()).as(what + " at threads=" + THREADS[i]).isEqualTo(expected);
            }
        }

        byte[] commit() {
            byte[] expected = root(reference);
            for (int i = 0; i < ledgers.size(); i++) {
                assertThat(MpfCandidatePrefetchTest.commit(ledgers.get(i), candidates.get(i)))
                        .as("committed root at threads=" + THREADS[i]).isEqualTo(expected);
            }
            candidates.clear();
            return expected;
        }

        void discard() {
            candidates.forEach(CandidateState::discard);
            candidates.clear();
            byte[] committed = ledgers.getFirst().stateRoot();
            reference = committed == null || Arrays.equals(committed, ZERO)
                    ? new MpfTrie(referenceNodes) : new MpfTrie(referenceNodes, committed);
        }

        @Override
        public void close() {
            candidates.forEach(CandidateState::discard);
            ledgers.forEach(AppLedgerStore::close);
            pools.forEach(ParallelExecution::close);
        }
    }

    @Test
    void randomSequencesWithPrefetchGiveTheReferenceReadsRootsAndProofs(@TempDir Path directory) {
        SplittableRandom random = new SplittableRandom(67_06L);
        byte[][] keys = new byte[400][];
        for (int i = 0; i < keys.length; i++) keys[i] = bytes("account-" + i);
        try (Lockstep lockstep = new Lockstep(directory)) {
            lockstep.begin();
            for (int i = 0; i < 250; i++) lockstep.put(keys[i], bytes("base-" + i));
            lockstep.commit();

            for (int block = 0; block < 50; block++) {
                lockstep.begin();
                String what = "block " + block;
                // Read-ahead first, as a driver does after its prologue: present and absent keys alike.
                lockstep.prefetch(sample(keys, random, 120));
                int operations = 40 + random.nextInt(120);
                for (int op = 0; op < operations; op++) {
                    byte[] key = keys[random.nextInt(keys.length)];
                    switch (random.nextInt(14)) {
                        case 0, 1, 2, 3 -> lockstep.put(key, random.nextInt(10) == 0
                                ? new byte[0] : bytes("v" + block + "-" + random.nextInt(4)));
                        case 4, 5 -> lockstep.delete(key);
                        case 6, 7, 8, 9, 10 -> lockstep.sameGet(key, what);
                        case 11 -> lockstep.prefetch(sample(keys, random, 1 + random.nextInt(60)));
                        default -> lockstep.sameRoot("mid-block root, " + what);
                    }
                }
                for (byte[] key : sample(keys, random, 40)) lockstep.sameGet(key, "end of " + what);
                if (random.nextInt(6) == 0) {
                    lockstep.discard();
                    continue;
                }
                byte[] root = lockstep.commit();
                checkCommitted(lockstep, root, keys, random);
            }
            // The read caches answered reads at every thread count above 0, and nothing was read ahead at 0.
            assertThat(lockstep.ledgers.getFirst().prefetchCounts()).containsExactly(0, 0, 0);
            for (int i = 1; i < THREADS.length; i++) {
                assertThat(lockstep.ledgers.get(i).prefetchCounts()[2]).as("cache hits at threads=" + THREADS[i])
                        .isPositive();
            }
        }
    }

    private static void checkCommitted(Lockstep lockstep, byte[] root, byte[][] keys, SplittableRandom random) {
        if (Arrays.equals(root, ZERO)) return;
        for (byte[] key : sample(keys, random, 30)) {
            Optional<byte[]> expected = Optional.ofNullable(lockstep.reference.get(key));
            Optional<byte[]> expectedProof = lockstep.reference.getProofWire(key);
            for (int i = 0; i < lockstep.ledgers.size(); i++) {
                AppLedgerStore ledger = lockstep.ledgers.get(i);
                assertSame(ledger.stateGet(key), expected, "committed value at threads=" + THREADS[i]);
                Optional<byte[]> proof = ledger.stateProofWire(key);
                assertThat(proof.isPresent()).isEqualTo(expectedProof.isPresent());
                String at = "proof at threads=" + THREADS[i];
                proof.ifPresent(wire -> assertThat(wire).as(at).isEqualTo(expectedProof.orElseThrow()));
            }
        }
    }

    // ------------------------------------------------------------------ named cases (threads = 1: filled at once)

    private interface Steps {
        void run(CandidateState candidate, MpfTrie reference, AppLedgerStore ledger);
    }

    /** A committed base, then {@code steps} at {@code threads = 1}, where read-ahead fills before it returns. */
    private static void sameAsReference(Path directory, Steps steps) {
        try (ParallelExecution pool = new ParallelExecution(1);
             AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                     LoggerFactory.getLogger("prefetch"))) {
            ledger.useParallelExecution(pool);
            MpfTrie reference = new MpfTrie(new MapNodeStore());
            CandidateState base = begin(ledger);
            for (String key : List.of("present", "other")) {
                base.put(bytes(key), bytes("base"));
                reference.put(bytes(key), bytes("base"));
            }
            assertThat(commit(ledger, base)).isEqualTo(root(reference));
            CandidateState candidate = begin(ledger);
            steps.run(candidate, reference, ledger);
            for (String name : List.of("present", "other", "absent")) {
                assertSame(candidate.get(bytes(name)), Optional.ofNullable(reference.get(bytes(name))), name);
            }
            byte[] root = commit(ledger, candidate);
            assertThat(root).isEqualTo(root(reference));
            for (String name : List.of("present", "other", "absent")) {
                assertSame(ledger.stateGet(bytes(name)), Optional.ofNullable(reference.get(bytes(name))), name);
                assertSame(ledger.stateProofWire(bytes(name)), reference.getProofWire(bytes(name)), name + " proof");
            }
        }
    }

    @Test
    void aCachedAbsenceThenAPutReadsThePutBeforeAndAfterAFlush(@TempDir Path directory) {
        sameAsReference(directory, (candidate, reference, ledger) -> {
            candidate.prefetch(List.of(bytes("absent")));
            assertThat(ledger.prefetchCounts()).containsExactly(1, 1, 0);
            assertThat(candidate.get(bytes("absent"))).isEmpty(); // the cached absence
            assertThat(ledger.prefetchCounts()[2]).isEqualTo(1);

            candidate.put(bytes("absent"), bytes("new"));
            reference.put(bytes("absent"), bytes("new"));
            assertThat(candidate.get(bytes("absent"))).hasValue(bytes("new"));
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            assertThat(candidate.get(bytes("absent"))).hasValue(bytes("new")); // the flushed value, not the cache
            // A changed key is not read ahead again, and its reads never reach the cache.
            candidate.prefetch(List.of(bytes("absent")));
            assertThat(candidate.get(bytes("absent"))).hasValue(bytes("new"));
            assertThat(ledger.prefetchCounts()).containsExactly(1, 1, 1);
        });
    }

    @Test
    void aCachedPresenceThenADeleteAcrossAFlushStaysDeleted(@TempDir Path directory) {
        sameAsReference(directory, (candidate, reference, ledger) -> {
            candidate.prefetch(List.of(bytes("present"), bytes("other")));
            assertThat(candidate.get(bytes("present"))).hasValue(bytes("base"));

            candidate.delete(bytes("present"));
            reference.delete(bytes("present"));
            assertThat(candidate.get(bytes("present"))).isEmpty();
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            assertThat(candidate.get(bytes("present"))).isEmpty(); // the flushed tombstone shadows the cache

            // A second flush keeps the earlier one's keys shadowed; an unchanged cached key still reads its base.
            candidate.put(bytes("absent"), bytes("x"));
            reference.put(bytes("absent"), bytes("x"));
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            assertThat(candidate.get(bytes("present"))).isEmpty();
            assertThat(candidate.get(bytes("other"))).hasValue(bytes("base"));

            candidate.put(bytes("present"), bytes("again"));
            reference.put(bytes("present"), bytes("again"));
            assertThat(candidate.get(bytes("present"))).hasValue(bytes("again"));
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            assertThat(candidate.get(bytes("present"))).hasValue(bytes("again"));
        });
    }

    @Test
    void aCachedPresenceThenAnOverwriteAndAReadAheadAfterTheFlush(@TempDir Path directory) {
        sameAsReference(directory, (candidate, reference, ledger) -> {
            candidate.prefetch(List.of(bytes("other")));
            candidate.put(bytes("other"), bytes("changed"));
            reference.put(bytes("other"), bytes("changed"));
            assertThat(candidate.stateRoot()).isEqualTo(reference.getRootHash());
            // Read ahead at the flushed root: only keys the block has not changed are read.
            candidate.prefetch(List.of(bytes("present"), bytes("other"), bytes("absent")));
            assertThat(candidate.get(bytes("other"))).hasValue(bytes("changed"));
            assertThat(candidate.get(bytes("present"))).hasValue(bytes("base"));
            assertThat(candidate.get(bytes("absent"))).isEmpty();
        });
    }

    @Test
    void aReturnedValueIsACopy(@TempDir Path directory) {
        sameAsReference(directory, (candidate, reference, ledger) -> {
            candidate.prefetch(List.of(bytes("present")));
            byte[] read = candidate.get(bytes("present")).orElseThrow();
            read[0] = 'X';
            assertThat(candidate.get(bytes("present"))).hasValue(bytes("base"));
        });
    }

    @Test
    void threadsZeroReadsNothingAhead(@TempDir Path directory) {
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("prefetch"))) {
            assertThat(ledger.prefetches()).isFalse();
            CandidateState candidate = begin(ledger);
            candidate.prefetch(List.of(bytes("a"), bytes("b")));
            assertThat(candidate.get(bytes("a"))).isEmpty();
            candidate.discard();
            assertThat(ledger.prefetchCounts()).containsExactly(0, 0, 0);
        }
    }

    // ------------------------------------------------------------------ stop and join

    /**
     * A node store that slows every read-ahead read and records, for each read, whether a flush or an exited
     * candidate overlapped a read-ahead read.
     */
    private static final class WatchedStore extends RocksDbNodeStore {
        final AtomicInteger fillsInFlight = new AtomicInteger();
        final AtomicInteger maxFillsInFlight = new AtomicInteger();
        final AtomicLong fillReads = new AtomicLong();
        final AtomicLong flushReadsDuringFills = new AtomicLong();
        final AtomicLong fillReadsAfterExit = new AtomicLong();
        volatile boolean exited;

        WatchedStore(RocksDbNodeStore durable) {
            super(durable.db(), durable.nodesHandle(), durable.keyPrefixer());
        }

        @Override
        public boolean supportsConcurrentReads() {
            return !isBatchSessionOpen();
        }

        @Override
        public byte[] get(byte[] key) {
            boolean fill = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().endsWith("$Prefetch")));
            if (!fill) {
                if (fillsInFlight.get() > 0 && flushing()) flushReadsDuringFills.incrementAndGet();
                return super.get(key);
            }
            if (exited) fillReadsAfterExit.incrementAndGet();
            int inFlight = fillsInFlight.incrementAndGet();
            maxFillsInFlight.accumulateAndGet(inFlight, Math::max);
            try {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(150));
                return super.get(key);
            } finally {
                fillReads.incrementAndGet();
                fillsInFlight.decrementAndGet();
            }
        }

        private static boolean flushing() {
            return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    List.of("flush", "applyBatch", "updateSubtree").contains(frame.getMethodName())
                            || frame.getClassName().contains("Subtree")));
        }
    }

    private interface Exit {
        void run(CandidateState candidate);
    }

    private void stopsAndJoins(Path directory, Exit exit) {
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("prefetch"));
             ParallelExecution pool = new ParallelExecution(8)) {
            List<byte[]> keys = new ArrayList<>();
            CandidateState base = begin(ledger);
            for (int i = 0; i < 3000; i++) {
                keys.add(bytes("account-" + i));
                base.put(keys.getLast(), bytes("base-" + i));
            }
            byte[] committed = commit(ledger, base);
            WatchedStore store = new WatchedStore(ledger.mpfNodeStore());
            MpfAuthenticatedStateBackend backend = new MpfAuthenticatedStateBackend(ledger, store,
                    ledger.stateCommitmentIdentity(), StateCommitFaultInjector.NONE);
            // The store watches reads below the node cache: with the cache on, a cached node would never reach it.
            backend.nodeCache().resize(0);
            backend.useParallelExecution(pool);

            CandidateState candidate = backend.beginCandidate(1, committed, 2);
            try {
                candidate.prefetch(keys);
                // The engine thread reads and writes while the pool reads ahead.
                for (int i = 0; i < 200; i++) {
                    int read = 2 * i + 1;
                    int written = 2 * i;
                    assertThat(candidate.get(keys.get(read))).hasValue(bytes("base-" + read));
                    candidate.put(keys.get(written), bytes("new-" + i));
                    assertThat(candidate.get(keys.get(written))).hasValue(bytes("new-" + i));
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (store.fillReads.get() < 50 && System.nanoTime() < deadline) Thread.onSpinWait();
                assertThat(store.fillReads.get()).as("reads ahead started").isPositive();
                assertThat(backend.prefetchCounts()[1]).as("still reading ahead").isLessThan(keys.size());

                exit.run(candidate);
                assertThat(store.fillsInFlight.get()).as("read-ahead reads in flight after the exit").isZero();
                store.exited = true;
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                assertThat(store.fillReadsAfterExit.get()).as("read-ahead reads after the exit").isZero();
                assertThat(store.flushReadsDuringFills.get()).as("flush reads during read-ahead").isZero();
                assertThat(store.maxFillsInFlight.get()).as("parallel read-ahead").isGreaterThan(1);
            } finally {
                // As the engine does: a candidate is always released, so no read outlives the store.
                if (!candidate.closed()) candidate.discard();
            }
        }
    }

    @Test
    void aFlushStopsAndJoinsReadAheadFirst(@TempDir Path directory) {
        stopsAndJoins(directory, CandidateState::stateRoot);
    }

    @Test
    void prepareStopsAndJoinsReadAheadFirst(@TempDir Path directory) {
        stopsAndJoins(directory, candidate -> candidate.prepare().close());
    }

    @Test
    void discardStopsAndJoinsReadAheadEvenWhenInterrupted(@TempDir Path directory) {
        stopsAndJoins(directory, candidate -> {
            Thread.currentThread().interrupt();
            candidate.discard();
            assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
        });
    }

    // ------------------------------------------------------------------ a fill held mid-read

    /** A node store that holds every read-ahead read until {@link #release} (other reads pass straight through). */
    private static final class HeldStore extends RocksDbNodeStore {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger fillsInFlight = new AtomicInteger();
        final AtomicBoolean fillExited = new AtomicBoolean();

        HeldStore(RocksDbNodeStore durable) {
            super(durable.db(), durable.nodesHandle(), durable.keyPrefixer());
        }

        @Override
        public boolean supportsConcurrentReads() {
            return !isBatchSessionOpen();
        }

        @Override
        public byte[] get(byte[] key) {
            boolean fill = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().endsWith("$Prefetch")));
            if (!fill) return super.get(key);
            fillsInFlight.incrementAndGet();
            try {
                entered.countDown();
                release.await();
                return super.get(key);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            } finally {
                fillsInFlight.decrementAndGet();
                fillExited.set(true);
            }
        }
    }

    private interface Held {
        void run(MpfAuthenticatedStateBackend backend, HeldStore store, byte[] committed) throws Exception;
    }

    /** A base of {@code present} and {@code other}, read ahead by one worker ({@code threads = 2}), held. */
    private static void withHeldStore(Path directory, Held body) throws Exception {
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("prefetch"));
             ParallelExecution pool = new ParallelExecution(2)) {
            CandidateState base = begin(ledger);
            base.put(bytes("present"), bytes("base"));
            base.put(bytes("other"), bytes("base"));
            byte[] committed = commit(ledger, base);
            HeldStore store = new HeldStore(ledger.mpfNodeStore());
            MpfAuthenticatedStateBackend backend = new MpfAuthenticatedStateBackend(ledger, store,
                    ledger.stateCommitmentIdentity(), StateCommitFaultInjector.NONE);
            // The store watches reads below the node cache: with the cache on, a cached node would never reach it.
            backend.nodeCache().resize(0);
            backend.useParallelExecution(pool);
            try {
                body.run(backend, store, committed);
            } finally {
                store.release.countDown();
            }
        }
    }

    private static void awaitFilled(MpfAuthenticatedStateBackend backend, long filled) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (backend.prefetchCounts()[1] < filled && System.nanoTime() < deadline) Thread.onSpinWait();
        assertThat(backend.prefetchCounts()[1]).as("fills published").isEqualTo(filled);
    }

    @Test
    void aFillPublishedAfterTheBlockChangedItsKeyIsNeverRead(@TempDir Path directory) throws Exception {
        withHeldStore(directory, (backend, store, committed) -> {
            MpfTrie reference = new MpfTrie(new MapNodeStore());
            reference.put(bytes("present"), bytes("base"));
            reference.put(bytes("other"), bytes("base"));
            CandidateState candidate = backend.beginCandidate(1, committed, 2);
            try {
                candidate.prefetch(List.of(bytes("present"), bytes("other"), bytes("absent")));
                assertThat(store.entered.await(10, TimeUnit.SECONDS)).as("a fill is held").isTrue();
                // The block overwrites, deletes and creates the keys whose base values are being read.
                candidate.put(bytes("present"), bytes("mine"));
                reference.put(bytes("present"), bytes("mine"));
                candidate.delete(bytes("other"));
                reference.delete(bytes("other"));
                candidate.put(bytes("absent"), bytes("new"));
                reference.put(bytes("absent"), bytes("new"));
                store.release.countDown();
                awaitFilled(backend, 3); // the stale base values are now in the cache
                for (int pass = 0; pass < 2; pass++) {
                    assertThat(candidate.get(bytes("present"))).hasValue(bytes("mine"));
                    assertThat(candidate.get(bytes("other"))).isEmpty();
                    assertThat(candidate.get(bytes("absent"))).hasValue(bytes("new"));
                    // The second pass reads after a flush, from the flushed-value layer.
                    assertThat(candidate.stateRoot()).isEqualTo(root(reference));
                }
                assertThat(backend.prefetchCounts()[2]).as("cache hits").isZero();
            } finally {
                if (!candidate.closed()) candidate.discard();
            }
        });
    }

    @Test
    void anInterruptedDiscardWaitsForTheHeldFill(@TempDir Path directory) throws Exception {
        withHeldStore(directory, (backend, store, committed) -> {
            CandidateState candidate = backend.beginCandidate(1, committed, 2);
            candidate.prefetch(List.of(bytes("present")));
            assertThat(store.entered.await(10, TimeUnit.SECONDS)).as("a fill is held").isTrue();
            AtomicBoolean fillExitedFirst = new AtomicBoolean();
            AtomicBoolean interruptKept = new AtomicBoolean();
            AtomicInteger inFlightAtReturn = new AtomicInteger(-1);
            Thread engine = new Thread(() -> {
                Thread.currentThread().interrupt();
                candidate.discard();
                fillExitedFirst.set(store.fillExited.get());
                inFlightAtReturn.set(store.fillsInFlight.get());
                interruptKept.set(Thread.currentThread().isInterrupted());
            }, "engine");
            engine.start();
            engine.join(300);
            assertThat(engine.isAlive()).as("discard still waits for the held fill").isTrue();
            assertThat(engine.getState()).isEqualTo(Thread.State.WAITING);
            store.release.countDown();
            engine.join(TimeUnit.SECONDS.toMillis(10));
            assertThat(engine.isAlive()).isFalse();
            assertThat(fillExitedFirst).as("the fill ended before discard returned").isTrue();
            assertThat(inFlightAtReturn).hasValue(0);
            assertThat(interruptKept).as("the interrupt is kept").isTrue();
            assertThat(candidate.closed()).isTrue();
        });
    }

    // ------------------------------------------------------------------ a fill that cannot start

    private interface Cleanup {
        void run(CandidateState candidate);
    }

    /**
     * An executor that cannot start a worker throws an {@link Error}: before running the fill, after running it inline,
     * or for the second fill after the first started on its own thread. The Error reaches the caller, and every later
     * flush, prepare or discard returns: no count is left for a fill that never ran, and none is released twice.
     */
    @Test
    void aWorkerThatCannotStartLeavesNothingToWaitFor(@TempDir Path directory) {
        List<java.util.function.Supplier<java.util.concurrent.Executor>> executors = List.of(
                () -> task -> {
                    throw new OutOfMemoryError("unable to create native thread");
                },
                () -> task -> {
                    task.run();
                    throw new OutOfMemoryError("unable to create native thread");
                },
                () -> {
                    AtomicInteger calls = new AtomicInteger();
                    return task -> {
                        if (calls.getAndIncrement() > 0) throw new OutOfMemoryError("unable to create native thread");
                        Thread.ofPlatform().daemon().start(task);
                    };
                });
        List<Cleanup> cleanups = List.of(CandidateState::stateRoot, c -> c.prepare().close(), CandidateState::discard);
        int run = 0;
        for (var executor : executors) {
            for (Cleanup cleanup : cleanups) {
                String what = "cleanup after a failed fill start, case " + run;
                Path at = directory.resolve("run-" + run++);
                try (AppLedgerStore ledger = new AppLedgerStore(at.toString(), LoggerFactory.getLogger("prefetch"));
                     ParallelExecution pool = new ParallelExecution(8, executor.get())) {
                    List<byte[]> keys = new ArrayList<>();
                    CandidateState base = begin(ledger);
                    for (int i = 0; i < 200; i++) {
                        keys.add(bytes("account-" + i));
                        base.put(keys.getLast(), bytes("base-" + i));
                    }
                    commit(ledger, base);
                    ledger.useParallelExecution(pool);
                    // Bounded: a leaked fill count would block the cleanup forever.
                    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                        CandidateState candidate = begin(ledger);
                        try {
                            assertThatThrownBy(() -> candidate.prefetch(keys)).isInstanceOf(OutOfMemoryError.class);
                            assertThat(candidate.get(keys.get(7))).hasValue(bytes("base-7"));
                            candidate.put(keys.get(7), bytes("changed"));
                            cleanup.run(candidate);
                        } finally {
                            if (!candidate.closed()) candidate.discard();
                        }
                    }, what);
                }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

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

    private static byte[] root(MpfTrie trie) {
        byte[] root = trie.getRootHash();
        return root != null ? root : ZERO.clone();
    }

    private static List<byte[]> sample(byte[][] keys, SplittableRandom random, int count) {
        List<byte[]> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) out.add(keys[random.nextInt(keys.length)]);
        return out;
    }

    private static void assertSame(Optional<byte[]> actual, Optional<byte[]> expected, String what) {
        assertThat(actual.isPresent()).as(what + " presence").isEqualTo(expected.isPresent());
        expected.ifPresent(value -> assertThat(actual.orElseThrow()).as(what).isEqualTo(value));
    }

    private static AppBlock block(long height, byte[] previousHash, byte[] root) {
        AppMessage message = AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(repeated((int) height, 32))
                .chainId("prefetch-chain")
                .topic("topic")
                .sender(repeated(8, 32))
                .senderSeq(height)
                .expiresAt(0)
                .body(bytes("body"))
                .authScheme(1)
                .authProof(repeated(9, 64))
                .build();
        List<AppMessage> messages = List.of(message);
        return new AppBlock(AppBlock.BLOCK_VERSION, "prefetch-chain", height, previousHash, 0, new byte[0],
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
