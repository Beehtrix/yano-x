package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine's executor hook (ADR-067 D7, D8, shadow) on real ledgers. A proposer running {@code mode = off} makes
 * and certifies a block; members under other settings then receive it as a catch-up block or as a proposal.
 */
@Timeout(120)
class ParallelExecutorEngineTest {
    private static final String CHAIN = "parallel-engine";
    private final AppMessageSigner proposer = new AppMessageSigner(HexUtil.encodeHexString(filled(61)));
    private final AppMessageSigner follower = new AppMessageSigner(HexUtil.encodeHexString(filled(62)));
    private final Set<String> members = Set.of(proposer.publicKeyHex(), follower.publicKeyHex());
    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (int i = open.size() - 1; i >= 0; i--) {
            AutoCloseable closeable = open.get(i);
            if (closeable instanceof AppChainEngine engine) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            } else {
                closeable.close();
            }
        }
    }

    private AppChainConfig config(AppMessageSigner self, int threshold) {
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(self == proposer ? filled(61) : filled(62)))
                .memberKeysHex(members).proposerKeyHex(proposer.publicKeyHex()).threshold(threshold)
                .maxBlockMessages(400).poolMaxMessages(400)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of("sequencer.mode", "parallel-engine-test")).build();
    }

    /** A node: its ledger (with a pool of {@code threads}), its engine and its executor settings. */
    private record Node(AppChainEngine engine, AppLedgerStore ledger, ParallelBlockExecution executor,
                        ParallelReferenceMachine machine, List<AppMessage> broadcasts) {
    }

    private Node node(Path directory, AppMessageSigner self, int threshold, int threads, ParallelExecutionMode mode,
                      ParallelReferenceMachine machine, AppMsgPool pool) {
        return node(directory, self, self, threshold, threads, mode, machine, pool);
    }

    private Node node(Path directory, AppMessageSigner self, SignerProvider engineSigner, int threshold, int threads,
                      ParallelExecutionMode mode, ParallelReferenceMachine machine, AppMsgPool pool) {
        AppLedgerStore ledger = new AppLedgerStore(directory.toString(), LoggerFactory.getLogger("parallel-engine"));
        open.add(ledger);
        ParallelExecution parallel = threads == 0 ? ParallelExecution.SERIAL : new ParallelExecution(threads);
        if (threads > 0) open.add(parallel);
        ledger.useParallelExecution(parallel);
        AppChainConfig config = config(self, threshold);
        List<AppMessage> broadcasts = new java.util.concurrent.CopyOnWriteArrayList<>();
        AppChainEngine engine = new AppChainEngine(config, ledger, pool, machine, engineSigner,
                new MemberGroup(members, threshold), new AlwaysSequencer(), 60_000, 400, config.blockMaxBytes(),
                (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, broadcasts.size() + 1_000_000L);
                    broadcasts.add(envelope);
                    return envelope;
                }, LoggerFactory.getLogger("parallel-engine-" + mode));
        open.add(engine);
        ParallelBlockExecution executor = ParallelBlockExecution.configured(mode, 4);
        engine.useParallelBlockExecution(executor);
        return new Node(engine, ledger, executor, machine, broadcasts);
    }

    /** A block made and certified by a proposer at {@code mode = off}, with {@code bodies} as transfers. */
    private AppBlock certifiedSerialBlock(Path directory, List<String> bodies) throws Exception {
        AppMsgPool pool = new AppMsgPool(400);
        long sequence = 1;
        for (String body : bodies) {
            assertThat(pool.add(signed(proposer, ParallelReferenceMachine.TRANSFER,
                    body.getBytes(StandardCharsets.UTF_8), sequence++))).isEqualTo(AppMsgPool.AddResult.ADDED);
        }
        Node serial = node(directory, proposer, 1, 0, ParallelExecutionMode.OFF, new ParallelReferenceMachine(),
                pool);
        AtomicReference<AppBlock> finalized = new AtomicReference<>();
        serial.engine.setOnBlockFinalized((block, hash) -> finalized.compareAndSet(null, block));
        serial.engine.proposeTick();
        await(() -> finalized.get() != null);
        assertThat(finalized.get().messages()).hasSize(bodies.size());
        assertThat(finalized.get().cert().signatures()).isNotEmpty();
        return finalized.get();
    }

    private static List<String> transfers(int count, long seed) {
        Random random = new Random(seed);
        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String from = random.nextInt(4) == 0 ? "hot" : "user" + random.nextInt(60);
            String to = random.nextInt(3) == 0 ? "merchant" : "user" + random.nextInt(60);
            bodies.add(from + ":" + to + ":" + (1 + random.nextInt(300)));
        }
        return bodies;
    }

    @Test
    void aCorrectMachineCatchesUpWithTheExecutorAndNoDivergence(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(120, 1));
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.ON,
                new ParallelReferenceMachine(), new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        assertThat(member.machine.executorRuns.get()).isPositive();
        assertThat(member.executor.status()).containsEntry("divergences", 0L).containsEntry("serialRetries", 0L)
                .containsEntry("tripped", false);
        assertThat((Long) member.executor.status().get("speculativeCommits")).isPositive();
        // D13 P1: the executor's attempt was kept, so its attempt-kept action ran exactly once.
        assertThat(member.machine.keptAttempts).hasSize(1);
    }

    @Test
    void aCatchUpMemberRechecksAParallelMismatchSeriallyAcceptsAndTrips(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(80, 2));
        ParallelReferenceMachine buggy = new ParallelReferenceMachine();
        buggy.divergentUnderExecutor = true;
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.ON, buggy,
                new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        assertThat(member.executor.tripped()).isTrue();
        assertThat(member.executor.status()).containsEntry("divergences", 1L);
        // D13 P1: the rechecked executor attempt was never kept; only the serial recheck counts.
        assertThat(buggy.keptAttempts).isEmpty();
        int runs = buggy.executorRuns.get();

        // Tripped: the next block runs serially, with no executor.
        AppBlock next = nextCertified(block, transfers(20, 3), directory.resolve("next"));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(next)));
        await(() -> member.ledger.tipHeight() == 2);
        assertThat(buggy.executorRuns.get()).isEqualTo(runs);
    }

    /** The certified successor of {@code parent}, made by a fresh serial proposer replaying {@code parent}. */
    private AppBlock nextCertified(AppBlock parent, List<String> bodies, Path directory) throws Exception {
        AppMsgPool pool = new AppMsgPool(400);
        long sequence = 1_000;
        for (String body : bodies) {
            pool.add(signed(proposer, ParallelReferenceMachine.TRANSFER, body.getBytes(StandardCharsets.UTF_8),
                    sequence++));
        }
        Node serial = node(directory, proposer, 1, 0, ParallelExecutionMode.OFF, new ParallelReferenceMachine(),
                pool);
        serial.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(parent)));
        await(() -> serial.ledger.tipHeight() == 1);
        AtomicReference<AppBlock> finalized = new AtomicReference<>();
        serial.engine.setOnBlockFinalized((block, hash) -> {
            if (block.height() == 2) finalized.compareAndSet(null, block);
        });
        serial.engine.proposeTick();
        await(() -> finalized.get() != null);
        return finalized.get();
    }

    @Test
    void aMemberRechecksAMismatchedProposalSeriallyVotesAndTrips(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(80, 4));
        ParallelReferenceMachine buggy = new ParallelReferenceMachine();
        buggy.divergentUnderExecutor = true;
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.ON, buggy,
                new AppMsgPool(10));
        member.engine.onConsensusMessage(signed(proposer, ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(block.withCert(FinalityCert.empty())), 500));
        await(() -> member.broadcasts.stream().anyMatch(message ->
                ConsensusCodec.TOPIC_PREPARE.equals(message.getTopic())));
        assertThat(buggy.executorRuns.get()).isPositive();
        assertThat(member.executor.tripped()).isTrue();
        assertThat(member.executor.status()).containsEntry("divergences", 1L);
        assertThat(buggy.keptAttempts).as("a rechecked attempt is never kept").isEmpty();
    }

    @Test
    void shadowVotesTheSerialResultAndCountsTheMismatch(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(80, 5));
        ParallelReferenceMachine buggy = new ParallelReferenceMachine();
        buggy.divergentUnderExecutor = true;
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.SHADOW, buggy,
                new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        assertThat(buggy.executorRuns.get()).isPositive();
        assertThat(buggy.serialRuns.get()).isPositive();
        assertThat(member.executor.status()).containsEntry("shadowMismatches", 1L).containsEntry("divergences", 0L)
                .containsEntry("tripped", false);
        assertThat(buggy.keptAttempts).as("shadow keeps only the serial attempt").isEmpty();
    }

    @Test
    void aRefusedRunAbortsToASerialAttemptThatDecides(@TempDir Path directory) throws Exception {
        List<String> bodies = new ArrayList<>(transfers(60, 6));
        bodies.set(30, "user1:user2:5:peek");
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), bodies);
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.ON,
                new ParallelReferenceMachine(), new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        assertThat(member.executor.status()).containsEntry("serialRetries", 1L).containsEntry("divergences", 0L)
                .containsEntry("tripped", false);
        assertThat(member.machine.keptAttempts).as("an aborted attempt is never kept").isEmpty();
    }

    @Test
    void aMachineThatSwallowsTheAbortCannotKeepTheAttempt(@TempDir Path directory) throws Exception {
        List<String> bodies = new ArrayList<>(transfers(60, 7));
        bodies.set(10, "user1:user2:5:peek");
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), bodies);
        ParallelReferenceMachine swallowing = new ParallelReferenceMachine();
        swallowing.swallowAborts = true;
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.ON, swallowing,
                new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        // Discarded by the latch and applied again serially: no mismatch ever reaches D8.
        assertThat(member.executor.status()).containsEntry("serialRetries", 1L).containsEntry("divergences", 0L);
    }

    /** A one-thread pool gives the executor no worker, so mode on binds none: the serial path, read-ahead included. */
    @Test
    void modeOnWithAOneThreadPoolNeverBindsTheExecutor(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(80, 9));
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        machine.divergentUnderExecutor = true;
        Node member = node(directory.resolve("member"), follower, 1, 1, ParallelExecutionMode.ON, machine,
                new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(member.ledger.stateRoot()).isEqualTo(block.stateRoot());
        assertThat(machine.executorRuns.get()).isZero();
        assertThat(member.executor.status()).containsEntry("runs", 0L).containsEntry("divergences", 0L);
    }

    @Test
    void modeOffNeverBindsTheExecutor(@TempDir Path directory) throws Exception {
        AppBlock block = certifiedSerialBlock(directory.resolve("proposer"), transfers(80, 8));
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        machine.divergentUnderExecutor = true;
        Node member = node(directory.resolve("member"), follower, 1, 4, ParallelExecutionMode.OFF, machine,
                new AppMsgPool(10));
        member.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        await(() -> member.ledger.tipHeight() == 1);
        assertThat(machine.executorRuns.get()).isZero();
        assertThat(member.executor.status()).containsEntry("runs", 0L);
    }

    @Test
    void aProposerWhoseParallelRoundFailsRechecksSeriallyAndTrips(@TempDir Path directory) throws Exception {
        for (boolean divergent : new boolean[]{true, false}) {
            AppMsgPool pool = new AppMsgPool(400);
            long sequence = 1;
            for (String body : transfers(80, divergent ? 9 : 10)) {
                pool.add(signed(proposer, ParallelReferenceMachine.TRANSFER, body.getBytes(StandardCharsets.UTF_8),
                        sequence++));
            }
            ParallelReferenceMachine machine = new ParallelReferenceMachine();
            machine.divergentUnderExecutor = divergent;
            // Threshold 2: the proposer's own vote cannot certify, so its round stays open.
            Node node = node(directory.resolve("proposer-" + divergent), proposer, 2, 4, ParallelExecutionMode.ON,
                    machine, pool);
            node.engine.proposeTick();
            await(() -> node.broadcasts.stream().anyMatch(message ->
                    isProposal(message.getTopic())));
            assertThat(machine.executorRuns.get()).isPositive();
            // The view changes without a certificate: discard the round and recheck, on the engine's own thread.
            onEngineThread(node.engine, () -> {
                Object round = field(node.engine, "pendingRound");
                assertThat(round).isNotNull();
                invoke(node.engine, "discardRound");
                Method recheck = AppChainEngine.class.getDeclaredMethod("recheckOwnParallelProposal",
                        round.getClass());
                recheck.setAccessible(true);
                int before = machine.replays.size();
                recheck.invoke(node.engine, round);
                // D13 P1: the recheck is a verification-only replay; the machine publishes nothing for it.
                assertThat(machine.replays.subList(before, machine.replays.size())).containsExactly(true);
                return null;
            });
            assertThat(node.executor.tripped()).as("divergent " + divergent).isEqualTo(divergent);
            assertThat(machine.keptAttempts).as("the proposer kept its own executor attempt").hasSize(1);
        }
    }

    @Test
    void aProposerRecheckThatFailsWithAnOrdinaryErrorIsSkipped(@TempDir Path directory) throws Exception {
        // Fable finding 6: a non-fatal Error in the serial recheck must not escape the view change.
        AppMsgPool pool = new AppMsgPool(400);
        long sequence = 1;
        for (String body : transfers(40, 11)) {
            pool.add(signed(proposer, ParallelReferenceMachine.TRANSFER, body.getBytes(StandardCharsets.UTF_8),
                    sequence++));
        }
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        Node node = node(directory, proposer, 2, 4, ParallelExecutionMode.ON, machine, pool);
        node.engine.proposeTick();
        await(() -> node.broadcasts.stream().anyMatch(message ->
                isProposal(message.getTopic())));
        machine.errorWithoutExecutor = true;
        onEngineThread(node.engine, () -> {
            Object round = field(node.engine, "pendingRound");
            invoke(node.engine, "discardRound");
            Method recheck = AppChainEngine.class.getDeclaredMethod("recheckOwnParallelProposal", round.getClass());
            recheck.setAccessible(true);
            recheck.invoke(node.engine, round);
            return null;
        });
        assertThat(node.executor.tripped()).isFalse();
    }

    @Test
    void aLocalFailureBeforeTheProposerRecheckNeverEscapes(@TempDir Path directory) throws Exception {
        // Codex follow-up 2: the recheck's own reads (signer, tip) fail locally; the view change must not see it.
        AppMsgPool pool = new AppMsgPool(400);
        long sequence = 1;
        for (String body : transfers(40, 12)) {
            pool.add(signed(proposer, ParallelReferenceMachine.TRANSFER, body.getBytes(StandardCharsets.UTF_8),
                    sequence++));
        }
        java.util.concurrent.atomic.AtomicBoolean failKey = new java.util.concurrent.atomic.AtomicBoolean();
        SignerProvider flaky = new SignerProvider() {
            @Override
            public byte[] sign(byte[] message) {
                return proposer.sign(message);
            }

            @Override
            public byte[] publicKey() {
                if (failKey.get()) {
                    throw new IllegalStateException("transient key-store failure");
                }
                return proposer.publicKey();
            }
        };
        Node node = node(directory, proposer, flaky, 2, 4, ParallelExecutionMode.ON, new ParallelReferenceMachine(),
                pool);
        node.engine.proposeTick();
        await(() -> node.broadcasts.stream().anyMatch(message ->
                isProposal(message.getTopic())));
        onEngineThread(node.engine, () -> {
            Object round = field(node.engine, "pendingRound");
            invoke(node.engine, "discardRound");
            failKey.set(true);
            try {
                Method recheck = AppChainEngine.class.getDeclaredMethod("recheckOwnParallelProposal",
                        round.getClass());
                recheck.setAccessible(true);
                recheck.invoke(node.engine, round);
            } finally {
                failKey.set(false);
            }
            return null;
        });
        assertThat(node.executor.tripped()).isFalse();
    }

    private interface EngineCall {
        Object call() throws Exception;
    }

    private static void onEngineThread(AppChainEngine engine, EngineCall call) throws Exception {
        ScheduledExecutorService executor = (ScheduledExecutorService) field(engine, "executor");
        executor.submit(() -> call.call()).get(30, TimeUnit.SECONDS);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void invoke(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(target);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("condition within 30 s").isTrue();
    }

    private static AppMessage signed(AppMessageSigner signer, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(signer.publicKey()).senderSeq(sequence).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(signer.sign(signedBody)).build();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class AlwaysSequencer implements SequencerMode {
        @Override
        public String id() {
            return "parallel-engine-test";
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return true;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }

    /** A fresh proposal: compact (ADR-070, the only format) or, when that is not smaller, the full block. */
    private static boolean isProposal(String topic) {
        return ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(topic) || ConsensusCodec.TOPIC_PROPOSE.equals(topic);
    }
}
