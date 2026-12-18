package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.appchainsync.AppChainSyncClientAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.messages.MsgInitAck;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class AppPeerClientLifecycleTest {
    private static final Logger LOG = LoggerFactory.getLogger(AppPeerClientLifecycleTest.class);

    @Test
    void closedChannelIsNotRunningEvenWhenTheDelegateRetainsItsSession() {
        var agent = new AppMsgSubmissionAgent(AppMsgSubmissionConfig.createDefault());
        var handshake = new HandshakeAgent(
                N2NVersionTableConstant.v11AndAboveWithAppLayer(42, false, 0, false), true);
        TCPNodeClient delegate = new TCPNodeClient("127.0.0.1", 3001, handshake, agent) {
            @Override public boolean isRunning() { return true; }
            @Override protected EventLoopGroup configureEventLoopGroup() { return new NioEventLoopGroup(1); }
        };
        var transport = new AppPeerClient.YaciPeerTransport(delegate, agent);
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            assertThat(transport.isRunning()).isFalse();
            agent.setChannel(channel);
            assertThat(transport.isRunning()).isTrue();
            channel.close();
            assertThat(transport.isRunning()).isFalse();
        } finally {
            channel.finishAndReleaseAll();
            delegate.shutdown();
        }
    }

    @Test
    void protocolNegotiationHasABoundButHealthyConnectionsDoNotExpire() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AtomicLong clock = new AtomicLong();
        AppPeerClient client = new AppPeerClient(new AppChainConfig.AppPeer("127.0.0.1", 3001), 42,
                AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).build(), null, LOG, factory,
                () -> { }, () -> { }, clock::get);
        try {
            client.ensureConnected();
            var oldAgent = factory.appMsgAgent;
            client.enqueue(message(1));
            client.ensureConnected();
            assertThat(factory.transport.startCalls).isEqualTo(1);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
            client.ensureConnected();
            assertThat(factory.transport.startCalls).isEqualTo(2);
            assertThat(factory.transport.shutdownCalls).isEqualTo(1);
            oldAgent.processResponse(new MsgInitAck(List.of("c1")));
            assertThat(client.isConnected()).isFalse();
            negotiate(factory);
            assertThat(client.isConnected()).isTrue();
            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(1);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
            client.ensureConnected();
            assertThat(factory.transport.startCalls).isEqualTo(2);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void supervisorInterruptsOneStalledConnectorWithoutBlockingItsOwnThread() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AtomicLong clock = new AtomicLong();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AppPeerClient client = new AppPeerClient(new AppChainConfig.AppPeer("127.0.0.1", 3001), 42,
                AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).build(), null, LOG, factory,
                () -> { }, () -> {
                    entered.countDown();
                    awaitUninterruptibly(release, interrupted);
                }, clock::get);
        try {
            client.ensureConnectedAsync();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
            client.ensureConnectedAsync();
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            client.shutdown();
        }
        assertThat(factory.transport.startCalls).isEqualTo(1);
        assertThat(factory.transport.startObservedInterrupted).isTrue();
        assertThat(factory.transport.shutdownCalls).isEqualTo(1);
        assertThat(client.isConnected()).isFalse();
    }

    @Test
    void shutdownInFinalPublicationToStartGapMakesLateStartANoOp() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        CountDownLatch beforeStart = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        AppPeerClient client = client(factory, () -> {
            beforeStart.countDown();
            awaitUninterruptibly(releaseStart);
        });
        AtomicReference<Throwable> connectorFailure = new AtomicReference<>();

        Thread connector = new Thread(() -> {
            try {
                client.ensureConnected();
            } catch (Throwable failure) {
                connectorFailure.set(failure);
            }
        }, "app-peer-publication-race-test");
        connector.start();

        assertThat(beforeStart.await(5, TimeUnit.SECONDS)).isTrue();
        client.shutdown();
        releaseStart.countDown();
        connector.join(5_000);

        assertThat(connector.isAlive()).isFalse();
        assertThat(connectorFailure.get()).isNull();
        assertThat(factory.transport.startCalls).isZero();
        assertThat(factory.transport.shutdownCalls).isEqualTo(1);
        assertThat(client.isConnected()).isFalse();
    }

    @Test
    void shutdownAfterStartAdmissionInterruptsStarterAndStarterOwnsCleanup() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        CountDownLatch startAdmitted = new CountDownLatch(1);
        CountDownLatch interruptionObserved = new CountDownLatch(1);
        CountDownLatch releaseDelegateStart = new CountDownLatch(1);
        AppPeerClient client = client(factory, () -> { }, () -> {
            startAdmitted.countDown();
            awaitUninterruptibly(releaseDelegateStart, interruptionObserved);
        });
        AtomicReference<Throwable> connectorFailure = new AtomicReference<>();
        AtomicReference<Throwable> shutdownFailure = new AtomicReference<>();

        Thread connector = new Thread(() -> {
            try {
                client.ensureConnected();
            } catch (Throwable failure) {
                connectorFailure.set(failure);
            }
        }, "app-peer-admitted-start-test");
        connector.start();
        assertThat(startAdmitted.await(5, TimeUnit.SECONDS)).isTrue();

        Thread stopper = new Thread(() -> {
            try {
                client.shutdown();
            } catch (Throwable failure) {
                shutdownFailure.set(failure);
            }
        }, "app-peer-admitted-start-shutdown-test");
        stopper.start();
        try {
            assertThat(interruptionObserved.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(stopper.isAlive()).isTrue();
            assertThat(factory.transport.startCalls).isZero();
            assertThat(factory.transport.shutdownCalls).isZero();
        } finally {
            releaseDelegateStart.countDown();
        }

        connector.join(5_000);
        stopper.join(5_000);
        assertThat(connector.isAlive()).isFalse();
        assertThat(stopper.isAlive()).isFalse();
        assertThat(connectorFailure.get()).isNull();
        assertThat(shutdownFailure.get()).isNull();
        assertThat(factory.transport.startCalls).isEqualTo(1);
        assertThat(factory.transport.startObservedInterrupted).isTrue();
        assertThat(factory.transport.shutdownCalls).isEqualTo(1);
        assertThat(client.isConnected()).isFalse();
    }

    @Test
    void reconnectReoffersMessageEnqueuedAfterNegotiationAndDeduplicatesIt() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        try {
            client.ensureConnected();
            negotiate(factory);
            assertThat(client.isConnected()).isTrue();

            AppMessage message = message(1);
            client.enqueue(message);
            client.enqueue(message);
            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(1);

            reconnect(factory);

            assertThat(client.isConnected()).isTrue();
            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(1);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void reconnectCacheRemainsBounded() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        try {
            client.ensureConnected();
            negotiate(factory);
            int limit = AppPeerClient.REPLAY_QUEUE_LIMIT;
            for (int i = 0; i < limit + 5; i++) {
                client.enqueue(message(i));
            }
            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(limit + 5);

            reconnect(factory);

            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(limit);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void reconnectCacheIsBoundedByBytes() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        try {
            client.ensureConnected();
            negotiate(factory);
            int size = message(0, 60_000).getSize();
            int fit = (int) (AppPeerClient.REPLAY_QUEUE_MAX_BYTES / size);
            for (int i = 0; i < fit + 50; i++) {
                client.enqueue(message(i, 60_000));
            }

            reconnect(factory);

            assertThat(factory.appMsgAgent.getQueueSize()).isEqualTo(fit);
        } finally {
            client.shutdown();
        }
    }

    /** ADR 008.1.1: a full agent queue delays newer messages; it never lets them overtake older ones. */
    @Test
    void fullAgentQueueKeepsLaterMessagesBehindEarlierOnes() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        client.agentQueueLimit = 3;
        try {
            client.ensureConnected();
            negotiate(factory);
            for (int i = 1; i <= 5; i++) {
                client.enqueue(message(i));
            }
            assertThat(queuedSeqs(factory.appMsgAgent)).containsExactly(1L, 2L, 3L);

            acknowledge(factory.appMsgAgent, 2);       // the peer took two
            client.enqueue(message(6));
            assertThat(queuedSeqs(factory.appMsgAgent)).containsExactly(3L, 4L, 5L);

            acknowledge(factory.appMsgAgent, 3);
            client.keepAliveTick();                    // periodic retry of what was held back
            assertThat(queuedSeqs(factory.appMsgAgent)).containsExactly(6L);
        } finally {
            client.shutdown();
        }
    }

    /**
     * ADR 008.1.1 re-offer: a cached message offered again while others are held back behind a full agent queue is
     * neither skipped nor let ahead of them: it queues behind the backlog and is offered once that drains.
     */
    @Test
    void reofferOfACachedMessageQueuesBehindTheHeldBackBacklog() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        client.agentQueueLimit = 3;
        try {
            client.ensureConnected();
            negotiate(factory);
            for (int i = 1; i <= 5; i++) {
                client.enqueue(message(i));
            }
            acknowledge(factory.appMsgAgent, 1);       // the peer took 1; it stays cached
            client.enqueue(message(6));
            assertThat(queuedSeqs(factory.appMsgAgent)).as("5 and 6 are held back").containsExactly(2L, 3L, 4L);

            client.enqueue(message(1));                // the re-offer of a cached, delivered message
            assertThat(queuedSeqs(factory.appMsgAgent)).as("not ahead of the backlog").containsExactly(2L, 3L, 4L);

            acknowledge(factory.appMsgAgent, 3);
            client.keepAliveTick();
            assertThat(queuedSeqs(factory.appMsgAgent)).as("offered after the backlog").containsExactly(5L, 6L, 1L);
        } finally {
            client.shutdown();
        }
    }

    /**
     * ADR-060 D2 with ADR 008.1.1: while ordinary messages are held back behind a full ordinary lane, a consensus
     * envelope is accepted at once into the agent's priority lane; after a reconnect the replay offers it again,
     * beside the ordinary messages in their order.
     */
    @Test
    void aConsensusEnvelopeBypassesTheHeldBackOrdinaryLaneAndSurvivesReconnectReplay() throws Exception {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = new AppPeerClient(new AppChainConfig.AppPeer("127.0.0.1", 3001), 42,
                AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).maxPendingMessages(100)
                        .maxPendingPriorityMessages(100).maxPendingPriorityBytes(1 << 20)
                        .priority(message -> AppChainSystemTopics.isPriorityDiffusion(message.getTopic())).build(),
                null, LOG, factory, () -> { }, () -> { });
        client.agentQueueLimit = 3;
        try {
            client.ensureConnected();
            negotiate(factory);
            for (int i = 1; i <= 5; i++) {
                client.enqueue(message(i));
            }
            assertThat(queuedSeqs(factory.appMsgAgent)).as("4 and 5 are held back").containsExactly(1L, 2L, 3L);

            AppMessage prepare = message(100, "~consensus/prepare", "vote".getBytes(StandardCharsets.UTF_8));
            client.enqueue(prepare);
            assertThat(factory.appMsgAgent.getPriorityQueueSize()).as("accepted at once, not held back").isOne();
            assertThat(queuedSeqs(factory.appMsgAgent)).containsExactly(1L, 2L, 3L);
            assertThat(AgentOffer.ordinaryQueueSize(factory.appMsgAgent)).isEqualTo(3);
            AppPeerLink.QueueStatus queues = client.queueStatus();
            assertThat(queues.agentQueue()).isEqualTo(3);
            assertThat(queues.priorityLane()).isOne();
            assertThat(queues.heldBack()).isEqualTo(2);
            assertThat(queues.replayQueue()).isEqualTo(6);

            reconnect(factory);

            assertThat(factory.appMsgAgent.getPriorityQueueSize()).as("the replay re-offers the envelope").isOne();
            assertThat(queuedSeqs(factory.appMsgAgent)).as("and the ordinary messages in order")
                    .containsExactly(1L, 2L, 3L);
        } finally {
            client.shutdown();
        }
    }

    /**
     * Reconnect replay (Fable/Codex, run 7): the newest priority envelopes that fit the count and the lane's byte
     * budget are re-offered oldest first, so a round's proposal reaches the peer ahead of its prepare and commit.
     */
    @Test
    void reconnectReplaysPriorityEnvelopesOldestFirstWithinTheLanesByteBudget() throws Exception {
        AppMessage propose = message(201, "~consensus/propose", new byte[2_000]);
        AppMessage prepare = message(202, "~consensus/prepare", new byte[100]);
        AppMessage commit = message(203, "~consensus/commit", new byte[100]);
        for (long budget : new long[]{1 << 20, prepare.getSize() + commit.getSize() + 10L}) {
            CapturingTransportFactory factory = new CapturingTransportFactory();
            AppPeerClient client = new AppPeerClient(new AppChainConfig.AppPeer("127.0.0.1", 3001), 42,
                    AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).maxPendingMessages(100)
                            .maxPendingPriorityMessages(100).maxPendingPriorityBytes(budget)
                            .priority(message -> AppChainSystemTopics.isPriorityDiffusion(message.getTopic()))
                            .build(),
                    null, LOG, factory, () -> { }, () -> { });
            try {
                client.ensureConnected();
                negotiate(factory);
                client.enqueue(propose);
                client.enqueue(prepare);
                client.enqueue(commit);

                reconnect(factory);

                List<String> replayed = priorityTopics(factory.appMsgAgent);
                if (budget > (1 << 19)) {
                    assertThat(replayed).as("the proposal precedes its votes")
                            .containsExactly("~consensus/propose", "~consensus/prepare", "~consensus/commit");
                } else {
                    assertThat(replayed).as("the newest that fit the byte budget, oldest first")
                            .containsExactly("~consensus/prepare", "~consensus/commit");
                }
            } finally {
                client.shutdown();
            }
        }
        assertThat(AppPeerClient.replayedPriority(List.of(propose, prepare, commit), 0))
                .containsExactly(propose, prepare, commit);
    }

    /** Run 7: the dedicated hold-back shares the replay cache's byte bound (64 MiB), as in run 6. */
    @Test
    void theHoldBackSharesTheReplayCachesByteBound() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        client.agentQueueLimit = 1;
        try {
            client.ensureConnected();
            negotiate(factory);
            int size = message(0, 60_000).getSize();
            int fit = (int) (AppPeerClient.REPLAY_QUEUE_MAX_BYTES / size);
            for (int i = 0; i < fit + 50; i++) {
                client.enqueue(message(i, 60_000));
            }
            AppPeerLink.QueueStatus queues = client.queueStatus();
            assertThat(queues.replayQueue()).isEqualTo(fit);
            assertThat(queues.heldBack()).as("held-back messages are cached messages: the same 64 MiB")
                    .isLessThanOrEqualTo(fit).isGreaterThan(fit - 2);
            assertThat(queues.agentQueue()).isOne();
        } finally {
            client.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> priorityTopics(AppMsgSubmissionAgent agent) throws Exception {
        var field = AppMsgSubmissionAgent.class.getDeclaredField("pendingPriority");
        field.setAccessible(true);
        synchronized (agent) {
            return ((java.util.Map<Object, AppMessage>) field.get(agent)).values().stream()
                    .map(AppMessage::getTopic).toList();
        }
    }

    /** The agent's ordinary lane (the gossip Yaci keeps priority and ordinary lanes apart). */
    @SuppressWarnings("unchecked")
    private static java.util.Map<Object, AppMessage> agentQueue(AppMsgSubmissionAgent agent) throws Exception {
        var field = AppMsgSubmissionAgent.class.getDeclaredField("pendingOrdinary");
        field.setAccessible(true);
        return (java.util.Map<Object, AppMessage>) field.get(agent);
    }

    private static List<Long> queuedSeqs(AppMsgSubmissionAgent agent) throws Exception {
        synchronized (agent) {
            return agentQueue(agent).values().stream().map(AppMessage::getSenderSeq).toList();
        }
    }

    private static void acknowledge(AppMsgSubmissionAgent agent, int count) throws Exception {
        synchronized (agent) {
            var iterator = agentQueue(agent).values().iterator();
            for (int i = 0; i < count && iterator.hasNext(); i++) {
                iterator.next();
                iterator.remove();
            }
        }
    }

    @Test
    void shutdownPropagatesTransportCleanupFailureAfterClearingOwnership() {
        CapturingTransportFactory factory = new CapturingTransportFactory();
        AppPeerClient client = client(factory, () -> { });
        client.ensureConnected();
        IllegalStateException cleanupFailure = new IllegalStateException("cleanup failed");
        factory.transport.shutdownFailure = cleanupFailure;

        assertThatThrownBy(client::shutdown).isSameAs(cleanupFailure);
        assertThat(factory.transport.shutdownCalls).isEqualTo(1);
        assertThat(client.isConnected()).isFalse();
    }

    private static AppPeerClient client(CapturingTransportFactory factory, Runnable beforeStart) {
        return client(factory, beforeStart, () -> { });
    }

    private static AppPeerClient client(CapturingTransportFactory factory,
                                        Runnable beforeStart,
                                        Runnable beforeDelegateStart) {
        return new AppPeerClient(
                new AppChainConfig.AppPeer("127.0.0.1", 3001),
                42,
                AppMsgSubmissionConfig.builder().chainIds(Set.of("c1"))
                        .maxPendingMessages(AppPeerClient.REPLAY_QUEUE_LIMIT * 2).build(),
                null,
                LOG,
                factory,
                beforeStart,
                beforeDelegateStart);
    }

    private static void reconnect(CapturingTransportFactory factory) {
        factory.appMsgAgent.disconnected();
        factory.appMsgAgent.reset();
        assertThat(factory.appMsgAgent.getQueueSize()).isZero();
        negotiate(factory);
    }

    private static void negotiate(CapturingTransportFactory factory) {
        factory.handshakeAgent.processResponse(new AcceptVersion(
                11, new N2NVersionData(42, false, 0, false)));
        factory.appMsgAgent.processResponse(new MsgInitAck(List.of("c1")));
    }

    private static AppMessage message(int sequence) {
        return message(sequence, ("message-" + sequence).getBytes(StandardCharsets.UTF_8));
    }

    private static AppMessage message(int sequence, int bodyBytes) {
        return message(sequence, new byte[bodyBytes]);
    }

    private static AppMessage message(int sequence, byte[] body) {
        return message(sequence, "test", body);
    }

    private static AppMessage message(int sequence, String topic, byte[] body) {
        byte[] id = new byte[32];
        ByteBuffer.wrap(id).putInt(28, sequence);
        return AppMessage.builder()
                .messageId(id)
                .chainId("c1")
                .topic(topic)
                .sender(new byte[32])
                .senderSeq(sequence)
                .expiresAt(System.currentTimeMillis() / 1000 + 600)
                .body(body)
                .build();
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        awaitUninterruptibly(latch, null);
    }

    private static void awaitUninterruptibly(CountDownLatch latch, CountDownLatch interruptionObserved) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
                if (interruptionObserved != null) {
                    interruptionObserved.countDown();
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class CapturingTransportFactory implements AppPeerClient.PeerTransportFactory {
        private final FakeTransport transport = new FakeTransport();
        private HandshakeAgent handshakeAgent;
        private AppMsgSubmissionAgent appMsgAgent;

        @Override
        public AppPeerClient.PeerTransport create(AppChainConfig.AppPeer peer,
                                                  HandshakeAgent handshakeAgent,
                                                  AppMsgSubmissionAgent appMsgAgent,
                                                  KeepAliveAgent keepAliveAgent,
                                                  AppChainSyncClientAgent syncAgent) {
            this.handshakeAgent = handshakeAgent;
            this.appMsgAgent = appMsgAgent;
            return transport;
        }
    }

    private static final class FakeTransport implements AppPeerClient.PeerTransport {
        private int startCalls;
        private int shutdownCalls;
        private boolean running;
        private boolean startObservedInterrupted;
        private RuntimeException shutdownFailure;

        @Override
        public void start() {
            startCalls++;
            startObservedInterrupted = Thread.currentThread().isInterrupted();
            if (startObservedInterrupted) {
                return;
            }
            running = true;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public void shutdown() {
            shutdownCalls++;
            running = false;
            if (shutdownFailure != null) {
                throw shutdownFailure;
            }
        }
    }
}
