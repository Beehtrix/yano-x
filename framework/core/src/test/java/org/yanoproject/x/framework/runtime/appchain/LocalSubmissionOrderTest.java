package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.ReceivedAppMessage;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A node pools and relays its own messages in sender-seq order (ADR 008.1.1 I1.2a). Local admission runs for an
 * uneven time per message, so with the seq taken before admission a later seq reached the pool first, was
 * finalized first, and the replay floor (I1.2) then dropped the earlier message whose submitter already had
 * its id: the DevKit throughput pilot's "dropped: stale sender-seq" for payments answered 202.
 */
@Timeout(180)
class LocalSubmissionOrderTest {
    private static final int THREADS = 16;
    private static final int PER_THREAD = 40;
    private static final String TOPIC = "orders";

    @TempDir
    Path directory;

    @AfterEach
    void clearHook() {
        SlowAdmissionLog.hook = message -> { };
    }

    @Test
    void everyAcceptedSubmissionIsFinalizedDespiteUnevenAdmission() throws Exception {
        try (Fixture fixture = proposer("seq-order-finalized", 73)) {
            List<String> accepted = submitConcurrently(fixture.runtime);
            assertThat(accepted).hasSize(THREADS * PER_THREAD);

            List<String> missing = awaitFinalized(fixture.runtime, accepted);
            assertThat(missing).as("accepted submissions never finalized (dropped as stale sender-seq)").isEmpty();

            // The finalized history carries this sender's seqs strictly increasing, in block order.
            List<Long> finalizedSeqs = new ArrayList<>();
            for (long height = 1; height <= fixture.runtime.tipHeight(); height++) {
                AppBlock block = fixture.runtime.block(height).orElseThrow();
                for (AppMessage message : block.messages()) {
                    if (TOPIC.equals(message.getTopic())) {
                        finalizedSeqs.add(message.getSenderSeq());
                    }
                }
            }
            assertThat(finalizedSeqs).hasSize(accepted.size()).isSorted().doesNotHaveDuplicates();
        }
    }

    /**
     * The race itself, deterministically: A is held inside admission while B is admitted, pooled and finalized.
     * Released, A must still finalize, so its seq must be above B's. It also fails if admission were serialized,
     * since B could then not pass A.
     */
    @Test
    void messageHeldInAdmissionIsNumberedAfterOneThatOvertookIt() throws Exception {
        try (Fixture fixture = proposer("seq-order-race", 76)) {
            byte[] bodyA = {'A'};
            CountDownLatch aInAdmission = new CountDownLatch(1);
            CountDownLatch releaseA = new CountDownLatch(1);
            SlowAdmissionLog.hook = message -> {
                if (Arrays.equals(message.getBody(), bodyA)) {
                    aInAdmission.countDown();
                    await(releaseA);
                }
            };
            CompletableFuture<String> a = CompletableFuture.supplyAsync(() -> submitAsSubmitter(fixture, bodyA));
            assertThat(aInAdmission.await(10, TimeUnit.SECONDS)).isTrue();

            SlowAdmissionLog.SUBMITTER.set(true);
            try {
                String b = fixture.runtime.submit(TOPIC, new byte[] {'B'});
                assertThat(awaitFinalized(fixture.runtime, List.of(b))).isEmpty();
                assertThat(a).isNotDone();
                releaseA.countDown();
                String idA = a.get(10, TimeUnit.SECONDS);
                assertThat(awaitFinalized(fixture.runtime, List.of(idA))).as("A finalized after B").isEmpty();
                assertThat(finalizedSeq(fixture.runtime, b)).isLessThan(finalizedSeq(fixture.runtime, idA));
            } finally {
                SlowAdmissionLog.SUBMITTER.remove();
                releaseA.countDown();
            }
        }
    }

    @Test
    void poolAndPeerQueueReceiveOwnMessagesInSeqOrderUnderContention() throws Exception {
        try (Fixture fixture = follower("seq-order-pool", 74)) {
            List<String> accepted = submitConcurrently(fixture.runtime);

            List<AppMessage> pooled = fixture.runtime.pendingMessagesForTesting();
            assertThat(ids(pooled)).containsExactlyInAnyOrderElementsOf(accepted);
            assertThat(seqs(pooled)).as("pool order is sender-seq order").isSorted().doesNotHaveDuplicates();

            // The peer queue also carries this follower's consensus traffic; compare the submissions only.
            List<AppMessage> relayed;
            synchronized (fixture.transport.enqueued) {
                relayed = fixture.transport.enqueued.stream().filter(m -> TOPIC.equals(m.getTopic())).toList();
            }
            assertThat(ids(relayed)).as("peer queue order is pool order").isEqualTo(ids(pooled));
        }
    }

    @Test
    void submissionAdmittedAcrossStopIsRefusedAndNothingIsPooled() throws Exception {
        try (Fixture fixture = follower("seq-order-stop", 77)) {
            CountDownLatch inAdmission = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            SlowAdmissionLog.hook = message -> {
                inAdmission.countDown();
                await(release);
            };
            CompletableFuture<String> held = CompletableFuture.supplyAsync(
                    () -> submitAsSubmitter(fixture, new byte[] {1}));
            assertThat(inAdmission.await(10, TimeUnit.SECONDS)).isTrue();
            SlowAdmissionLog.hook = message -> { };
            CompletableFuture<Void> stop = CompletableFuture.runAsync(fixture.runtime::stop);
            awaitSealed(fixture.runtime);
            release.countDown();

            assertThatThrownBy(() -> held.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stopping or restarting");
            stop.get(10, TimeUnit.SECONDS);
            assertThat(fixture.runtime.pendingMessagesForTesting()).isEmpty();
            synchronized (fixture.transport.enqueued) {
                assertThat(fixture.transport.enqueued).noneMatch(m -> TOPIC.equals(m.getTopic()));
            }
        }
    }

    @Test
    void messageThatExpiresDuringAdmissionIsRefusedAndNotPooled() throws Exception {
        try (Fixture fixture = follower("seq-order-expiry", 78, builder -> builder.defaultTtlSeconds(1))) {
            SlowAdmissionLog.hook = message -> sleep(2_100);
            SlowAdmissionLog.SUBMITTER.set(true);
            try {
                assertThatThrownBy(() -> fixture.runtime.submit(TOPIC, new byte[] {1}))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("expired before it could be pooled");
            } finally {
                SlowAdmissionLog.SUBMITTER.remove();
            }
            assertThat(fixture.runtime.pendingMessagesForTesting()).isEmpty();
        }
    }

    @Test
    void callerArrayChangesCannotReachThePooledMessageOrItsEvent() throws Exception {
        try (Fixture fixture = follower("seq-order-body", 79)) {
            byte[] body = {1, 2, 3};
            SlowAdmissionLog.hook = message -> body[0] = 9; // the caller changes its array mid-submission
            SlowAdmissionLog.SUBMITTER.set(true);
            String id;
            try {
                id = fixture.runtime.submit(TOPIC, body);
            } finally {
                SlowAdmissionLog.SUBMITTER.remove();
            }
            body[1] = 9;
            AppMessage pooled = fixture.runtime.pendingMessagesForTesting().getFirst();
            assertThat(pooled.getMessageIdHex()).isEqualTo(id);
            assertThat(pooled.getBody()).containsExactly(1, 2, 3);
            assertThat(pooled.hasValidMessageId()).isTrue();

            ReceivedAppMessage recorded = fixture.runtime.recentMessages(10).stream()
                    .filter(m -> m.messageIdHex().equals(id)).findFirst().orElseThrow();
            recorded.body()[2] = 9;
            assertThat(pooled.getBody()).containsExactly(1, 2, 3);
        }
    }

    /** ADR 008.1.1: a seq above every previously reserved one even when the clock is far behind it. */
    @Test
    void restartNumbersAboveTheDurableAllocationMark() throws Exception {
        byte[] seed = seed(80);
        String markKey = "own_seq_mark_" + publicKeyHex(seed);
        String storage = directory.resolve("mark").toString();
        String ledgerPath = storage + "/seq-order-mark"; // the runtime keeps each chain under its id
        long first;
        try (Fixture fixture = follower("seq-order-mark", 80, builder -> { }, storage)) {
            first = seqOf(fixture.runtime, fixture.runtime.submit(TOPIC, new byte[] {1}));
        }
        long future = System.currentTimeMillis() + 1_000_000_000_000L; // a clock that later moved far back
        try (AppLedgerStore store = AppLedgerTestFixtures.openStore(ledgerPath, LoggerFactory.getLogger(getClass()),
                TestStateCommitments.MPF)) {
            // One reserved range covers the first seq (a consensus message may have opened it).
            assertThat(store.metaLong(markKey, 0L)).isBetween(first, first + AppLedgerRuntime.OWN_SEQ_RESERVATION - 1);
            store.metaPutLongSync(markKey, future);
        }
        try (Fixture fixture = follower("seq-order-mark", 80, builder -> { }, storage)) {
            long next = seqOf(fixture.runtime, fixture.runtime.submit(TOPIC, new byte[] {2}));
            // A consensus timeout on a slow runner may take the first seq of the range.
            assertThat(next).isBetween(future + 1, future + AppLedgerRuntime.OWN_SEQ_RESERVATION);
        }
        try (AppLedgerStore store = AppLedgerTestFixtures.openStore(ledgerPath, LoggerFactory.getLogger(getClass()),
                TestStateCommitments.MPF)) {
            assertThat(store.metaLong(markKey, 0L)).isEqualTo(future + AppLedgerRuntime.OWN_SEQ_RESERVATION);
        }
    }

    private static String submitAsSubmitter(Fixture fixture, byte[] body) {
        SlowAdmissionLog.SUBMITTER.set(true);
        try {
            return fixture.runtime.submit(TOPIC, body);
        } finally {
            SlowAdmissionLog.SUBMITTER.remove();
        }
    }

    private static long seqOf(AppLedgerRuntime runtime, String id) {
        return runtime.pendingMessagesForTesting().stream().filter(m -> m.getMessageIdHex().equals(id))
                .findFirst().orElseThrow().getSenderSeq();
    }

    private static long finalizedSeq(AppLedgerRuntime runtime, String id) {
        AppBlock block = runtime.block(runtime.messageHeight(HexFormat.of().parseHex(id)).orElseThrow())
                .orElseThrow();
        return block.messages().stream().filter(m -> m.getMessageIdHex().equals(id)).findFirst().orElseThrow()
                .getSenderSeq();
    }

    private static List<String> submitConcurrently(AppLedgerRuntime runtime) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<List<String>>> futures = new ArrayList<>();
            for (int thread = 0; thread < THREADS; thread++) {
                int index = thread;
                futures.add(workers.submit(() -> {
                    Random random = new Random(index);
                    List<String> ids = new ArrayList<>();
                    start.await();
                    SlowAdmissionLog.SUBMITTER.set(true);
                    for (int sequence = 0; sequence < PER_THREAD; sequence++) {
                        // Uneven admission: most messages are quick, some wait up to 12 ms.
                        SlowAdmissionLog.DELAY_MS.set(random.nextInt(4) == 0 ? 2 + random.nextInt(11) : 0);
                        byte[] body = ByteBuffer.allocate(8).putInt(index).putInt(sequence).array();
                        ids.add(runtime.submit(TOPIC, body));
                    }
                    return ids;
                }));
            }
            start.countDown();
            List<String> accepted = Collections.synchronizedList(new ArrayList<>());
            for (Future<List<String>> future : futures) {
                accepted.addAll(future.get(60, TimeUnit.SECONDS));
            }
            return accepted;
        } finally {
            workers.shutdownNow();
        }
    }

    /** Polls until every id is finalized or the deadline passes; returns the ids still missing. */
    private static List<String> awaitFinalized(AppLedgerRuntime runtime, List<String> ids)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        List<String> missing = new ArrayList<>(ids);
        while (true) {
            missing.removeIf(id -> runtime.messageHeight(HexFormat.of().parseHex(id)).isPresent());
            if (missing.isEmpty() || System.nanoTime() >= deadline) {
                return missing;
            }
            Thread.sleep(20);
        }
    }

    /** Stop has sealed the generation once a new submission is refused before its own checks run. */
    private static void awaitSealed(AppLedgerRuntime runtime) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try {
                runtime.submit(TOPIC, new byte[0]); // never accepted: an empty body is refused when running
            } catch (IllegalStateException sealed) {
                return;
            } catch (IllegalArgumentException stillRunning) {
                Thread.sleep(5);
            }
        }
        throw new AssertionError("stop did not seal the generation");
    }

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    private static List<Long> seqs(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getSenderSeq).toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /** A single member that proposes: accepted messages finalize. */
    private Fixture proposer(String chainId, int fill) {
        byte[] seed = seed(fill);
        String self = publicKeyHex(seed);
        AppChainConfig config = baseConfig(chainId, seed).memberKeysHex(Set.of(self)).proposerKeyHex(self)
                .threshold(1).build();
        return new Fixture(config, directory.resolve(chainId).toString(), null);
    }

    private Fixture follower(String chainId, int fill) {
        return follower(chainId, fill, builder -> { });
    }

    private Fixture follower(String chainId, int fill, Consumer<AppChainConfig.Builder> customize) {
        return follower(chainId, fill, customize, directory.resolve(chainId).toString());
    }

    /** Another member proposes, so nothing leaves the pool: its order is what this node would propose. */
    private static Fixture follower(String chainId, int fill, Consumer<AppChainConfig.Builder> customize,
                                    String storage) {
        byte[] seed = seed(fill);
        AppChainConfig.Builder builder = baseConfig(chainId, seed)
                .memberKeysHex(Set.of(publicKeyHex(seed), publicKeyHex(seed(fill + 100))))
                .proposerKeyHex(publicKeyHex(seed(fill + 100)))
                .threshold(2)
                .peers(List.of(new AppChainConfig.AppPeer("apphost", 13337)));
        customize.accept(builder);
        return new Fixture(builder.build(), storage, new RecordingTransport(chainId));
    }

    private static AppChainConfig.Builder baseConfig(String chainId, byte[] seed) {
        return AppChainConfig.builder(chainId)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .blockIntervalMs(20)
                .poolMaxMessages(10_000)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()));
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String publicKeyHex(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    /** A started runtime over {@link SlowAdmissionLog}, with a recording peer for a follower. */
    private static final class Fixture implements AutoCloseable {
        final AppLedgerRuntime runtime;
        final RecordingTransport transport;
        private final SimpleEventBus events = new SimpleEventBus();

        Fixture(AppChainConfig config, String storage, RecordingTransport transport) {
            this.transport = transport;
            this.runtime = new AppLedgerRuntime(config, 424242, events, new SlowAdmissionLog(), storage,
                    PluginProviderRegistry.empty(), LoggerFactory.getLogger(LocalSubmissionOrderTest.class));
            if (transport != null) {
                runtime.wireSharedTransport(transport, Set.of("apphost:13337"));
            }
            runtime.start();
        }

        @Override
        public void close() {
            try {
                runtime.close();
            } finally {
                events.close();
            }
        }
    }

    /** Thread-safe peer session that records the order messages are put on it. */
    private static final class RecordingTransport extends SharedAppTransport {
        final List<AppMessage> enqueued = new ArrayList<>();

        RecordingTransport(String chainId) {
            super(AppMsgSubmissionConfig.builder().chainIds(Set.of(chainId)).build(),
                    Set.of("apphost:13337"), LoggerFactory.getLogger("recording-transport"));
        }

        @Override
        boolean isUp(String endpointKey) {
            return true;
        }

        @Override
        AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            synchronized (enqueued) {
                enqueued.add(message);
            }
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }
    }

    /** The ordered log with local admission that takes as long as the submitting thread asks. */
    private static final class SlowAdmissionLog implements AppStateMachine {
        static final ThreadLocal<Boolean> SUBMITTER = ThreadLocal.withInitial(() -> false);
        static final ThreadLocal<Integer> DELAY_MS = ThreadLocal.withInitial(() -> 0);
        static volatile Consumer<AppMessage> hook = message -> { };
        private final OrderedLogStateMachine delegate = new OrderedLogStateMachine();

        @Override
        public String id() { return delegate.id(); }

        @Override
        public AppCapabilityManifest capabilityManifest() { return delegate.capabilityManifest(); }

        @Override
        public Optional<TransitionKernel<?, ?>> transitionKernel() { return delegate.transitionKernel(); }

        @Override
        public List<ProofSubjectProvider> proofSubjectProviders() { return delegate.proofSubjectProviders(); }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            if (SUBMITTER.get()) {
                if (DELAY_MS.get() > 0) {
                    sleep(DELAY_MS.get());
                }
                hook.accept(message);
            }
            return delegate.validateForBlock(message, context);
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            delegate.apply(context, writer, effects);
        }
    }
}
