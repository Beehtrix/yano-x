package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.runtime.appchain.parallel.BlockExecutor;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;
import org.yanoproject.x.framework.runtime.appchain.parallel.SyntheticRun;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-067 D6 (M2): the MPF candidate's concurrent reader and {@code writtenSinceFreeze}, and the V1 executor
 * property over real MPF candidates.
 */
@Timeout(180)
class MpfConcurrentReaderTest {
    private static final byte[] ZERO = new byte[32];

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static AppLedgerStore ledger(Path directory, int threads) {
        AppLedgerStore ledger = new AppLedgerStore(directory.toString(), LoggerFactory.getLogger("concurrent-reader"));
        ledger.useParallelExecution(threads == 0 ? ParallelExecution.SERIAL : new ParallelExecution(threads));
        return ledger;
    }

    private static CandidateState begin(AppLedgerStore ledger) {
        byte[] root = ledger.stateRoot();
        return ledger.stateBackend().beginCandidate(ledger.tipHeight(), root != null ? root : ZERO,
                ledger.tipHeight() + 1);
    }

    private static void commit(AppLedgerStore ledger, CandidateState candidate) {
        StagedStateCommit prepared = (StagedStateCommit) candidate.prepare();
        long height = ledger.tipHeight() + 1;
        byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
        AppMessage message = AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION).messageId(repeated((int) height, 32))
                .chainId("reader-chain").topic("topic").sender(repeated(8, 32)).senderSeq(height).expiresAt(0)
                .body(bytes("body")).authScheme(1).authProof(repeated(9, 64)).build();
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "reader-chain", height, previous, 0, new byte[0],
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(List.of(message)), prepared.stateRoot(),
                List.of(message), repeated(8, 32), FinalityCert.empty());
        try (prepared; WriteBatch batch = new WriteBatch()) {
            ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        }
    }

    private static byte[] repeated(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static void seed(AppLedgerStore ledger, Map<String, byte[]> values) {
        CandidateState candidate = begin(ledger);
        values.forEach((key, value) -> candidate.put(bytes(key), value));
        commit(ledger, candidate);
    }

    /**
     * Read-ahead fills and the frozen reader read through the MPF node cache, under the candidate's read stamp: they
     * hit committed nodes there, their own layers (sealed writes, flushed values, read cache) answer above it, and no
     * node the candidate wrote reaches it.
     */
    @Test
    void readAheadAndTheFrozenReaderReadThroughTheNodeCacheAndNeverFillItWithUncommittedNodes(
            @TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory, 4)) {
            MpfNodeCache cache = ledger.mpfNodeCache().orElseThrow();
            assertThat(cache.maxBytes()).isPositive();
            Map<String, byte[]> seeded = new TreeMap<>();
            for (int i = 0; i < 400; i++) seeded.put("k" + i, bytes("v" + i));
            seed(ledger, seeded);
            long hitsBefore = cache.stats().hits();

            CandidateState candidate = begin(ledger);
            List<byte[]> wanted = new ArrayList<>();
            for (int i = 0; i < 400; i += 2) wanted.add(bytes("k" + i));
            candidate.prefetch(wanted);
            for (int i = 0; i < 400; i += 5) candidate.put(bytes("k" + i), bytes("w" + i));
            candidate.stateRoot(); // stops and joins the read-ahead, then flushes into the overlay
            candidate.put(bytes("k1"), bytes("sealed"));
            AppStateReader reader = candidate.concurrentReader().orElseThrow();
            for (int i = 0; i < 400; i++) {
                String expected = i == 1 ? "sealed" : i % 5 == 0 ? "w" + i : "v" + i;
                assertThat(reader.get(bytes("k" + i))).as("k" + i).contains(bytes(expected));
            }
            assertThat(reader.get(bytes("absent"))).isEmpty();
            assertThat(cache.stats().hits()).as("reads hit committed nodes in the cache").isGreaterThan(hitsBefore);
            candidate.discard();

            Map<byte[], byte[]> cached = cache.entries();
            assertThat(cached).isNotEmpty();
            cached.forEach((key, value) -> assertThat(ledger.mpfNodeStore().get(key))
                    .as("every cached node is a stored node").isEqualTo(value));
        }
    }

    @Test
    void theReaderSeesTheCandidateAsItStoodAndNoLaterWrite(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory, 4)) {
            seed(ledger, Map.of("a", bytes("a0"), "b", bytes("b0"), "c", bytes("c0"), "e", bytes("e0")));
            CandidateState candidate = begin(ledger);
            assertThatThrownBy(() -> candidate.writtenSinceFreeze(bytes("a")))
                    .isInstanceOf(IllegalStateException.class);
            candidate.put(bytes("a"), bytes("a1"));
            candidate.delete(bytes("b"));
            candidate.stateRoot(); // flushed: a and b now answer from the flushed-value layer
            candidate.put(bytes("c"), bytes("c1"));
            AppStateReader reader = candidate.concurrentReader().orElseThrow();
            candidate.put(bytes("a"), bytes("a2"));
            candidate.delete(bytes("c"));
            candidate.put(bytes("d"), bytes("d2"));
            candidate.put(bytes("b"), bytes("b2"));

            assertThat(reader.get(bytes("a"))).contains(bytes("a1"));
            assertThat(reader.get(bytes("b"))).isEmpty();
            assertThat(reader.get(bytes("c"))).contains(bytes("c1"));
            assertThat(reader.get(bytes("d"))).isEmpty();
            assertThat(reader.get(bytes("e"))).contains(bytes("e0"));
            assertThat(reader.committedHeight()).isEqualTo(1);
            assertThatThrownBy(reader::stateRoot).isInstanceOf(UnsupportedOperationException.class);
            // Values are copies.
            reader.get(bytes("a")).orElseThrow()[0] = 'X';
            assertThat(reader.get(bytes("a"))).contains(bytes("a1"));

            for (String written : List.of("a", "b", "c", "d")) {
                assertThat(candidate.writtenSinceFreeze(bytes(written))).as(written).isTrue();
            }
            assertThat(candidate.writtenSinceFreeze(bytes("e"))).isFalse();
            assertThat(candidate.writtenSinceFreeze(bytes("zz"))).isFalse();

            // A new reader retires the old one and opens a new layer.
            AppStateReader second = candidate.concurrentReader().orElseThrow();
            assertThatThrownBy(() -> reader.get(bytes("a"))).isInstanceOf(IllegalStateException.class);
            assertThat(candidate.writtenSinceFreeze(bytes("a"))).isFalse();
            assertThat(second.get(bytes("a"))).contains(bytes("a2"));
            assertThat(second.get(bytes("c"))).isEmpty();

            // A root computation retires it before the trie or the overlay moves.
            candidate.stateRoot();
            assertThatThrownBy(() -> second.get(bytes("e"))).isInstanceOf(IllegalStateException.class);
            AppStateReader third = candidate.concurrentReader().orElseThrow();
            candidate.discard();
            assertThatThrownBy(() -> third.get(bytes("e"))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void frozenReadsFillTheReadCacheOnlyWithinTheirByteBudget(@TempDir Path directory) {
        // Codex follow-up 1: trie misses read by frozen readers are cached, but never past a byte budget.
        try (AppLedgerStore ledger = ledger(directory, 4)) {
            Map<String, byte[]> base = new TreeMap<>();
            for (int i = 0; i < 50; i++) base.put("big-" + i, new byte[1_000]);
            seed(ledger, base);
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledger.stateBackend();
            backend.frozenReadCacheBudgetBytes(5_000);
            CandidateState candidate = begin(ledger);
            AppStateReader reader = candidate.concurrentReader().orElseThrow();
            long filled = ledger.prefetchCounts()[1];
            for (int i = 0; i < 50; i++) {
                assertThat(reader.get(bytes("big-" + i))).as("answered past the budget too").isPresent();
            }
            long cached = ledger.prefetchCounts()[1] - filled;
            assertThat(cached).as("values cached within 5,000 bytes").isBetween(1L, 4L);
            for (int i = 0; i < 50; i++) {
                assertThat(candidate.get(bytes("big-" + i))).isPresent();
            }
            candidate.discard();
        }
    }

    @Test
    void concurrentReadsFromManyThreadsAnswerTheFrozenState(@TempDir Path directory) throws Exception {
        try (AppLedgerStore ledger = ledger(directory, 4)) {
            Map<String, byte[]> base = new TreeMap<>();
            for (int i = 0; i < 2_000; i++) base.put("key-" + i, bytes("v" + i));
            seed(ledger, base);
            CandidateState candidate = begin(ledger);
            Map<String, Optional<byte[]>> expected = new TreeMap<>();
            Random random = new Random(7);
            for (int i = 0; i < 2_500; i++) {
                String key = "key-" + random.nextInt(2_400);
                if (random.nextBoolean()) {
                    candidate.put(bytes(key), bytes("w" + i));
                } else {
                    candidate.delete(bytes(key));
                }
                if (i == 1_000) candidate.stateRoot();
            }
            for (int i = 0; i < 2_400; i++) expected.put("key-" + i, candidate.get(bytes("key-" + i)));
            AppStateReader reader = candidate.concurrentReader().orElseThrow();
            for (int i = 0; i < 500; i++) candidate.put(bytes("key-" + i), bytes("later"));
            ExecutorService threads = Executors.newFixedThreadPool(8);
            try {
                List<Future<Integer>> checks = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    int offset = t;
                    checks.add(threads.submit(() -> {
                        int checked = 0;
                        for (int i = offset; i < 2_400; i += 3) {
                            String key = "key-" + i;
                            Optional<byte[]> value = reader.get(bytes(key));
                            assertThat(value.map(HexFormat.of()::formatHex))
                                    .as(key).isEqualTo(expected.get(key).map(HexFormat.of()::formatHex));
                            checked++;
                        }
                        return checked;
                    }));
                }
                for (Future<Integer> check : checks) assertThat(check.get()).isPositive();
            } finally {
                threads.shutdownNow();
            }
            candidate.discard();
        }
    }

    @Test
    void theSerialCandidateNeverReadsAheadAndGivesTheSameRoot(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory, 4)) {
            seed(ledger, Map.of("a", bytes("a0"), "b", bytes("b0")));
            long queued = ledger.prefetchCounts()[0];
            CandidateState serial = ledger.beginSerialCandidate(ledger.tipHeight(), ledger.stateRoot(),
                    ledger.tipHeight() + 1);
            serial.prefetch(List.of(bytes("a"), bytes("b")));
            serial.put(bytes("c"), bytes("c0"));
            byte[] serialRoot = serial.stateRoot();
            serial.discard();
            assertThat(ledger.prefetchCounts()[0]).isEqualTo(queued);
            CandidateState parallel = begin(ledger);
            parallel.put(bytes("c"), bytes("c0"));
            assertThat(parallel.stateRoot()).isEqualTo(serialRoot);
            parallel.discard();
            assertThat(ledger.supportsParallelExecutor()).isTrue();
        }
        try (AppLedgerStore serialLedger = ledger(directory.resolve("serial"), 0)) {
            assertThat(serialLedger.supportsParallelExecutor()).as("threads = 0 runs no executor").isFalse();
        }
        try (AppLedgerStore callerOnly = ledger(directory.resolve("caller-only"), 1)) {
            assertThat(callerOnly.supportsParallelExecutor()).as("threads = 1 runs no executor").isFalse();
        }
    }

    /** V1 over real MPF candidates: the executor against the serial reference, 1–16 threads. */
    @Test
    void parallelRunsOverMpfCandidatesEqualTheSerialReference(@TempDir Path directory) {
        ParallelExecutionSupport support = ParallelExecutionSupport.optimistic(
                List.of(bytes(SyntheticRun.COMMIT_ONLY_PREFIX)));
        int completed = 0;
        for (int scenario = 0; scenario < 48; scenario++) {
            Random random = new Random(0x0670_00ffL + scenario);
            SyntheticRun run = SyntheticRun.random(random, random.nextInt(5) < 2);
            int threads = 1 + random.nextInt(16);
            ParallelExecution pool = new ParallelExecution(threads);
            try (AppLedgerStore ledger = ledger(directory.resolve("s" + scenario), threads)) {
                ledger.useParallelExecution(pool);
                seed(ledger, run.base);
                CandidateState candidate = begin(ledger);
                List<String> calls = new ArrayList<>();
                BlockExecutor executor = ParallelBlockExecution.configured(ParallelExecutionMode.ON,
                        1 + random.nextInt(4)).executor(candidate, support, pool.executor(), threads);
                boolean ok;
                try {
                    executor.run(candidate, run.tasks(), run.hook(calls));
                    ok = true;
                } catch (ParallelExecutionAbortedException abort) {
                    ok = false;
                }
                assertThat(run.activeTasks).hasValue(0);
                SyntheticRun.Outcome expected = run.serialReference();
                String context = "scenario " + scenario + ", threads " + threads;
                assertThat(ok).as(context).isEqualTo(expected.completed());
                assertThat(calls).as(context).isEqualTo(expected.hookCalls());
                Map<String, String> state = new TreeMap<>();
                for (int k = 0; k < 24; k++) {
                    String key = "k/" + k;
                    candidate.get(bytes(key)).ifPresent(value -> state.put(key, HexFormat.of().formatHex(value)));
                }
                candidate.get(SyntheticRun.COUNTER).ifPresent(value -> state.put("c/count",
                        HexFormat.of().formatHex(value)));
                assertThat(state).as(context).isEqualTo(expected.state());
                if (ok) completed++;
                candidate.discard();
            } finally {
                pool.close();
            }
        }
        assertThat(completed).isGreaterThan(10);
    }
}
