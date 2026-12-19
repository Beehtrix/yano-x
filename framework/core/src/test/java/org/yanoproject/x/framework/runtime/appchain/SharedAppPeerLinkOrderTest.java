package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** A shared link is one FIFO (ADR 008.1.1): no hand-off lets a newer message pass an older one. */
@Timeout(30)
class SharedAppPeerLinkOrderTest {
    private static final String KEY = "apphost:13337";

    @Test
    void graceFlushAndNewEnqueueReachTheSharedSessionInOrder() throws Exception {
        BlockingTransport transport = new BlockingTransport();
        AppMessage queued = SharedTransportTestFakes.message("q1");
        AppMessage next = SharedTransportTestFakes.message("m2");
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        transport.up = false;
        link.enqueue(queued);                       // grace queue
        transport.up = true;
        transport.blockOn = queued;

        CompletableFuture<Void> flush = CompletableFuture.runAsync(link::ensureConnectedAsync);
        assertThat(transport.entered.await(5, TimeUnit.SECONDS)).isTrue();  // q1 is being handed over
        CompletableFuture<Void> enqueue = CompletableFuture.runAsync(() -> link.enqueue(next));
        Thread.sleep(100);
        assertThat(enqueue).as("a newer message waits for the hand-off in progress").isNotDone();

        transport.release.countDown();
        flush.get(5, TimeUnit.SECONDS);
        enqueue.get(5, TimeUnit.SECONDS);
        assertThat(transport.accepted()).containsExactly(queued, next);
    }

    @Test
    void fullSharedQueueHoldsNewerMessagesBehindTheHead() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        AppMessage first = SharedTransportTestFakes.message("m1");
        AppMessage second = SharedTransportTestFakes.message("m2");
        AppMessage third = SharedTransportTestFakes.message("m3");

        transport.full = true;
        link.enqueue(first);
        link.enqueue(second);
        assertThat(transport.accepted()).isEmpty();

        transport.full = false;
        link.enqueue(third);
        assertThat(transport.accepted()).containsExactly(first, second, third);
    }

    /** ADR-060 D2: a consensus envelope never waits behind ordinary messages a full shared queue holds back. */
    @Test
    void aConsensusEnvelopeBypassesTheHeldBackFifo() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        AppMessage first = SharedTransportTestFakes.message("m1");
        AppMessage second = SharedTransportTestFakes.message("m2");
        AppMessage vote = AppMessage.builder().messageId(new byte[32]).chainId("c1").topic("~consensus/prepare")
                .sender(new byte[32]).senderSeq(2).expiresAt(System.currentTimeMillis() / 1000 + 600)
                .body(new byte[]{1}).build();

        transport.full = true;
        link.enqueue(first);
        link.enqueue(vote);
        assertThat(transport.accepted()).as("the vote passes the held-back ordinary message").containsExactly(vote);

        transport.full = false;
        link.enqueue(second);
        assertThat(transport.accepted()).containsExactly(vote, first, second);
    }

    /**
     * Run 7 (restored from run 6): a priority envelope queued while the shared session was down is offered first
     * when it returns, ahead of the ordinary backlog, even while the ordinary lane is full.
     */
    @Test
    void aPriorityEnvelopeQueuedWhileDownGoesFirstWhenTheSessionReturns() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        AppMessage first = SharedTransportTestFakes.message("m1");
        AppMessage vote = priority("~consensus/commit");
        AppMessage second = SharedTransportTestFakes.message("m2");
        transport.up = false;
        link.enqueue(first);
        link.enqueue(vote);
        link.enqueue(second);
        assertThat(transport.accepted()).isEmpty();

        transport.up = true;
        transport.full = true;
        link.ensureConnectedAsync();
        assertThat(transport.accepted()).as("the vote goes first; the ordinary lane is full").containsExactly(vote);

        transport.full = false;
        link.ensureConnectedAsync();
        assertThat(transport.accepted()).containsExactly(vote, first, second);
    }

    /**
     * Codex/Fable triage: a proposal queued while the session was down, then a prepare once it is back (before any
     * pump drained the queue). The prepare is appended behind the queued proposal, so they reach the agent in order.
     */
    @Test
    void aPriorityEnvelopeAfterReconnectNeverPassesOneQueuedWhileDown() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        AppMessage proposal = priority("~consensus/propose");
        AppMessage prepare = priority("~consensus/prepare");
        transport.up = false;
        link.enqueue(proposal);
        assertThat(transport.accepted()).isEmpty();

        transport.up = true;
        link.enqueue(prepare);
        assertThat(transport.accepted()).as("oldest first").containsExactly(proposal, prepare);
    }

    /** Run 7: the shared FIFO is bounded by bytes (64 MiB) as well as by count. */
    @Test
    void theSharedFifoIsBoundedByBytes() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        transport.up = false;
        AppMessage sample = large(0);
        int fit = (int) (AppPeerClient.REPLAY_QUEUE_MAX_BYTES / sample.getSize());
        for (int i = 0; i < fit + 40; i++) {
            link.enqueue(large(i));
        }
        assertThat(link.queueStatus().heldBack()).isEqualTo(fit);
    }

    private static AppMessage priority(String topic) {
        return AppMessage.builder().messageId(new byte[32]).chainId("c1").topic(topic).sender(new byte[32])
                .senderSeq(9).expiresAt(System.currentTimeMillis() / 1000 + 600).body(new byte[]{9}).build();
    }

    private static AppMessage large(int index) {
        byte[] id = new byte[32];
        id[0] = (byte) index;
        id[1] = (byte) (index >> 8);
        return AppMessage.builder().messageId(id).chainId("c1").topic("t").sender(new byte[32]).senderSeq(index + 1)
                .expiresAt(System.currentTimeMillis() / 1000 + 600).body(new byte[60_000]).build();
    }

    @Test
    void fallbackReceivesTheGraceQueueBeforeAnyNewerMessage() throws Exception {
        BlockingTransport transport = new BlockingTransport();
        transport.up = false;
        AppMessage queued = SharedTransportTestFakes.message("q1");
        AppMessage next = SharedTransportTestFakes.message("m2");
        RecordingLink fallback = new RecordingLink(queued);
        SharedAppPeerLink link = link(transport, () -> fallback);
        link.enqueue(queued);
        link.ensureConnectedAsync();                // the grace window starts

        CompletableFuture<Void> activation = CompletableFuture.runAsync(link::ensureConnectedAsync);
        assertThat(fallback.entered.await(5, TimeUnit.SECONDS)).isTrue();  // q1 is being drained
        CompletableFuture<Void> enqueue = CompletableFuture.runAsync(() -> link.enqueue(next));
        Thread.sleep(100);
        assertThat(enqueue).as("a newer message waits for the drain").isNotDone();

        fallback.release.countDown();
        activation.get(5, TimeUnit.SECONDS);
        enqueue.get(5, TimeUnit.SECONDS);
        assertThat(fallback.received()).containsExactly(queued, next);
    }

    private static SharedAppPeerLink link(SharedAppTransport transport,
                                          Supplier<AppPeerLink> fallback) {
        return new SharedAppPeerLink(transport, KEY, KEY, fallback, 0, LoggerFactory.getLogger("test"));
    }

    /** Shared session that can be full, and can hold one hand-off until released. */
    private static final class BlockingTransport extends SharedAppTransport {
        volatile boolean up = true;
        volatile boolean full;
        volatile AppMessage blockOn;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final List<AppMessage> accepted = new ArrayList<>();

        BlockingTransport() {
            super(AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).build(), Set.of(KEY),
                    LoggerFactory.getLogger("blocking-transport"));
        }

        @Override
        boolean isUp(String endpointKey) {
            return up;
        }

        @Override
        AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            // As the shared agent: a full ordinary lane takes no ordinary message, its priority lane still takes a
            // consensus or anchor envelope (ADR-060 D2).
            if (!up || full && !AppChainSystemTopics.isPriorityDiffusion(message.getTopic())) {
                return AgentOffer.Result.RETRY;
            }
            if (message == blockOn) {
                entered.countDown();
                awaitQuietly(release);
            }
            synchronized (accepted) {
                accepted.add(message);
            }
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }

        List<AppMessage> accepted() {
            synchronized (accepted) {
                return List.copyOf(accepted);
            }
        }
    }

    /** Fallback link that can hold one enqueue until released. */
    private static final class RecordingLink implements AppPeerLink {
        private final AppMessage blockOn;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final List<AppMessage> received = new ArrayList<>();

        RecordingLink(AppMessage blockOn) {
            this.blockOn = blockOn;
        }

        @Override
        public String peerId() {
            return "fallback";
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void enqueue(AppMessage message) {
            if (message == blockOn) {
                entered.countDown();
                awaitQuietly(release);
            }
            synchronized (received) {
                received.add(message);
            }
        }

        @Override
        public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
            return false;
        }

        @Override
        public void ensureConnectedAsync() {
        }

        @Override
        public void keepAliveTick() {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public String transport() {
            return "dedicated";
        }

        List<AppMessage> received() {
            synchronized (received) {
                return List.copyOf(received);
            }
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
