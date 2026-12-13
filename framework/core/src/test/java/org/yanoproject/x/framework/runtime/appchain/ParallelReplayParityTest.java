package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V4 (ADR-067 §11): a corpus applied with the executor on replays with every parallel setting off to identical roots
 * at every height, and the reverse, including across a restart that switches the settings; shadow mode commits the
 * same roots. The corpus has conflicting transfers, mid-block barriers and messages whose execution the executor
 * refuses (aborted to a serial attempt, D7).
 */
@Timeout(300)
class ParallelReplayParityTest {
    private static final String CHAIN = "parallel-replay";
    private static final int BLOCKS = 12;

    /** One configuration of a node: its pool threads and executor, before and after a restart. */
    private record Settings(int threads, ParallelExecutionMode mode) {
    }

    @Test
    void rootsAreIdenticalWithTheExecutorOnOffAndAcrossARestartThatSwitchesIt(@TempDir Path directory) {
        List<AppBlock> corpus = corpus(new Random(0x0670_0004L));
        Settings off = new Settings(0, ParallelExecutionMode.OFF);
        Settings on = new Settings(8, ParallelExecutionMode.ON);
        Settings onOneWorker = new Settings(2, ParallelExecutionMode.ON);
        Settings shadow = new Settings(4, ParallelExecutionMode.SHADOW);
        Map<String, Settings[]> runs = Map.of(
                "off", new Settings[]{off, off},
                "on", new Settings[]{on, on},
                "on-one-worker", new Settings[]{onOneWorker, onOneWorker},
                "on-then-off", new Settings[]{on, off},
                "off-then-on", new Settings[]{off, on},
                "shadow", new Settings[]{shadow, shadow});
        List<String> baseline = null;
        for (String name : List.of("off", "on", "on-one-worker", "on-then-off", "off-then-on", "shadow")) {
            Settings[] settings = runs.get(name);
            RunResult result = apply(directory.resolve(name), corpus, settings[0], settings[1]);
            if (baseline == null) {
                baseline = result.roots;
            } else {
                assertThat(result.roots).as(name + " roots per height").isEqualTo(baseline);
            }
            if (name.equals("on")) {
                assertThat(result.executor.get("speculativeCommits")).as("speculative commits").isNotEqualTo(0L);
                assertThat(result.executor.get("reexecutions")).as("conflicts re-executed").isNotEqualTo(0L);
                assertThat(result.executor.get("serialRetries")).as("refused runs retried").isNotEqualTo(0L);
            }
            if (name.equals("shadow")) {
                assertThat(result.executor.get("shadowMismatches")).isEqualTo(0L);
                assertThat(result.executor.get("shadowBlocks")).isEqualTo((long) BLOCKS);
            }
        }
    }

    /** With a one-thread pool the runtime binds no executor: mode on runs today's serial path, read-ahead included. */
    @Test
    void modeOnWithAOneThreadPoolBindsNoExecutor(@TempDir Path directory) {
        List<AppBlock> corpus = corpus(new Random(0x0670_0005L));
        Settings off = new Settings(0, ParallelExecutionMode.OFF);
        Settings onOneThread = new Settings(1, ParallelExecutionMode.ON);
        RunResult serial = apply(directory.resolve("off"), corpus, off, off);
        RunResult oneThread = apply(directory.resolve("on-one-thread"), corpus, onOneThread, onOneThread);
        assertThat(oneThread.roots).isEqualTo(serial.roots);
        assertThat(oneThread.executorRuns).as("executor runs at threads = 1").isZero();
        assertThat(oneThread.executor).containsEntry("runs", 0L).containsEntry("serialRetries", 0L);
    }

    /**
     * D13 P1 (Codex review): an attempt-kept action that fails with an ordinary {@link Error} is skipped and the later
     * actions still run; a JVM-fatal one propagates, and the prepared result is closed first, so the next block of the
     * same store applies (a leaked prepared commit would hold the store's read lock and block it).
     */
    @Test
    @Timeout(60)
    void aFailingAttemptKeptActionNeverLeaksThePreparedResult(@TempDir Path directory) {
        List<AppBlock> corpus = corpus(new Random(0x0670_0006L));
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        FxKernel kernel = new FxKernel(EffectsSettings.fromSettings(Map.of()));
        try (ParallelExecution pool = new ParallelExecution(4);
             AppLedgerStore store = new AppLedgerStore(directory.toString(), LoggerFactory.getLogger("kept"))) {
            store.useParallelExecution(pool);
            ParallelBlockExecution executor = ParallelBlockExecution.configured(ParallelExecutionMode.ON, 8);
            machine.keptFailure = new AssertionError("an ordinary error in a diagnostics action");
            FxBlockApplier.Applied first = FxBlockApplier.applyAndCommit(store, kernel, machine,
                    withPrev(corpus.get(0), AppBlock.GENESIS_PREV_HASH), executor);
            assertThat(machine.keptAttempts).as("the later action still ran").hasSize(1);
            machine.keptFailure = new FatalForTest();
            AppBlock second = withPrev(corpus.get(1), first.blockHash());
            assertThatThrownBy(() -> FxBlockApplier.applyAndCommit(store, kernel, machine, second, executor))
                    .isInstanceOf(FatalForTest.class);
            // A leaked prepared commit would still hold the backend's read lock: a prune (its write lock) would block.
            java.util.concurrent.CompletableFuture<Integer> prune = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> store.pruneStateProofsBefore(1));
            assertThat(prune).succeedsWithin(java.time.Duration.ofSeconds(10));
            machine.keptFailure = null;
            FxBlockApplier.Applied retried = FxBlockApplier.applyAndCommit(store, kernel, machine, second, executor);
            assertThat(retried.block().height()).isEqualTo(2);
            assertThat(store.tipHeight()).isEqualTo(2);
        }
    }

    /** A JVM-fatal error for the test. */
    private static final class FatalForTest extends VirtualMachineError {
        FatalForTest() {
            super("fatal for the test");
        }
    }

    private record RunResult(List<String> roots, Map<String, Object> executor, int executorRuns) {
    }

    private static RunResult apply(Path directory, List<AppBlock> corpus, Settings before, Settings after) {
        List<String> roots = new ArrayList<>();
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        FxKernel kernel = new FxKernel(EffectsSettings.fromSettings(Map.of()));
        Map<String, Object> status = Map.of();
        AppLedgerStore store = null;
        ParallelExecution pool = null;
        try {
            byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
            Settings current = null;
            ParallelBlockExecution executor = null;
            for (AppBlock template : corpus) {
                Settings wanted = template.height() <= BLOCKS / 2 ? before : after;
                if (wanted != current) {
                    // A restart: close the store and the pool, reopen under the other settings.
                    if (store != null) store.close();
                    if (pool != null) pool.close();
                    current = wanted;
                    pool = wanted.threads == 0 ? ParallelExecution.SERIAL : new ParallelExecution(wanted.threads);
                    store = new AppLedgerStore(directory.toString(), LoggerFactory.getLogger("replay"));
                    store.useParallelExecution(pool);
                    executor = ParallelBlockExecution.configured(wanted.mode, 8);
                }
                AppBlock block = withPrev(template, prevHash);
                FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(store, kernel, machine, block,
                        executor);
                prevHash = applied.blockHash();
                roots.add(HexUtil.encodeHexString(applied.block().stateRoot()));
                status = executor.status();
            }
            if ((after.mode == ParallelExecutionMode.ON && after.threads >= 2)
                    || (before.mode == ParallelExecutionMode.ON && before.threads >= 2)) {
                assertThat(machine.executorRuns.get()).isPositive();
            }
        } finally {
            if (store != null) store.close();
            if (pool != null) pool.close();
        }
        return new RunResult(roots, status, machine.executorRuns.get());
    }

    private static AppBlock withPrev(AppBlock block, byte[] prevHash) {
        return new AppBlock(block.version(), block.chainId(), block.height(), prevHash, block.l1Slot(),
                block.l1BlockHash(), block.timestamp(), block.messagesRoot(), block.stateRoot(), block.messages(),
                block.proposer(), block.cert());
    }

    static List<AppBlock> corpus(Random random) {
        List<AppBlock> blocks = new ArrayList<>();
        long sequence = 0;
        byte[] sender = new byte[32];
        for (int height = 1; height <= BLOCKS; height++) {
            List<AppMessage> messages = new ArrayList<>();
            int size = 40 + random.nextInt(120);
            for (int i = 0; i < size; i++) {
                String topic;
                String body;
                if (random.nextInt(60) == 0) {
                    topic = ParallelReferenceMachine.FEE;
                    body = Integer.toString(random.nextInt(3));
                } else {
                    topic = ParallelReferenceMachine.TRANSFER;
                    // A few hot accounts and many cold ones: conflicts and independent transfers.
                    String from = account(random);
                    String to = account(random);
                    body = from + ":" + to + ":" + (1 + random.nextInt(400))
                            + (height % 4 == 0 && random.nextInt(50) == 0 ? ":peek" : "");
                }
                messages.add(message(topic, body, ++sequence, sender));
            }
            blocks.add(new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, AppBlock.GENESIS_PREV_HASH, 0,
                    new byte[0], 1_700_000_000_000L + height * 1_000, AppBlockCodec.messagesRoot(messages),
                    new byte[32], messages, sender, FinalityCert.empty()));
        }
        return blocks;
    }

    private static String account(Random random) {
        return random.nextInt(4) == 0 ? "hot" + random.nextInt(3) : "user" + random.nextInt(200);
    }

    static AppMessage message(String topic, String body, long sequence, byte[] sender) {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        long expiresAt = 4_000_000_000L;
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(CHAIN, topic, sender, sequence, expiresAt, payload))
                .chainId(CHAIN).topic(topic).sender(sender).senderSeq(sequence).expiresAt(expiresAt).body(payload)
                .authScheme(0).authProof(new byte[64]).build();
    }
}
