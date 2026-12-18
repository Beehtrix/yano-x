package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * App-peer link that rides the node's L1 peer session ({@link
 * SharedAppTransport}) and falls back to a dedicated {@link AppPeerClient}
 * dial when the shared session stays down beyond a grace period.
 * <p>
 * States (evaluated on the subsystem's periodic ticks — no extra threads):
 * <ul>
 *   <li><b>shared</b> — the L1 session to this peer is up and app-layer
 *       negotiated; messages go to the shared agents.</li>
 *   <li><b>grace</b> — shared just went down; messages queue locally
 *       (bounded) while we wait for the supervisor to bring it back.</li>
 *   <li><b>fallback</b> — shared stayed down past the grace period (or the
 *       upstream moved to a different peer); a dedicated {@link
 *       AppPeerClient} is dialed and carries the traffic until the shared
 *       session returns, at which point the fallback is shut down.</li>
 * </ul>
 * Messages buffered in a just-abandoned transport follow the same
 * best-effort gossip semantics as a dedicated reconnect: the partial-round
 * re-gossip and catch-up paths recover anything that mattered.
 * <p>
 * Order (ADR 008.1.1): the link is one FIFO. New messages, the grace-queue
 * flush, the hand-off to the shared agent and the drain into a new fallback
 * all happen under the {@link #replayQueue} monitor, and a message waits behind
 * every older one still queued, so a later sender-seq never overtakes an
 * earlier one on this link. Only loss (queue bound, expiry) remains possible. Consensus and anchor envelopes are
 * the exception (ADR-060 D2): while the shared session is up they go straight to its priority lane and never wait
 * behind ordinary messages; they carry no sender-seq order.
 */
final class SharedAppPeerLink implements AppPeerLink {

    /** Shared-session outage before a dedicated fallback connection is dialed. */
    static final long DEFAULT_FALLBACK_GRACE_MS = 15_000;
    /** As a dedicated link's replay cache (ADR-060 D1): a short outage must not lose the backlog. */
    private static final int REPLAY_QUEUE_LIMIT = AppPeerClient.REPLAY_QUEUE_LIMIT;
    /** And its byte bound: messages up to a whole block each must not pin unbounded heap per peer. */
    private static final long REPLAY_QUEUE_MAX_BYTES = AppPeerClient.REPLAY_QUEUE_MAX_BYTES;

    private final SharedAppTransport transport;
    private final String endpointKey;
    private final String peerId;
    private final Supplier<? extends AppPeerLink> fallbackFactory;
    private final long fallbackGraceMs;
    private final Logger log;

    /**
     * The link's FIFO of messages not yet handed to a transport: the grace window, or a full shared queue.
     * Its monitor also guards every hand-off and {@link #fallback} installation.
     */
    private final Deque<AppMessage> replayQueue = new ArrayDeque<>();
    /** Priority-topic entries in {@link #replayQueue}; guarded by its monitor. */
    private int queuedPriority;
    /** Sum of {@link #replayQueue}'s message sizes, bounded by {@link #REPLAY_QUEUE_MAX_BYTES}; guarded by it. */
    private long queuedBytes;

    private volatile long sharedDownSince;
    private volatile AppPeerLink fallback;
    private volatile boolean shutdown;

    SharedAppPeerLink(SharedAppTransport transport,
                      String endpointKey,
                      String peerId,
                      Supplier<? extends AppPeerLink> fallbackFactory,
                      Logger log) {
        this(transport, endpointKey, peerId, fallbackFactory, DEFAULT_FALLBACK_GRACE_MS, log);
    }

    /** Test seam: grace period injectable. */
    SharedAppPeerLink(SharedAppTransport transport,
                      String endpointKey,
                      String peerId,
                      Supplier<? extends AppPeerLink> fallbackFactory,
                      long fallbackGraceMs,
                      Logger log) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.endpointKey = Objects.requireNonNull(endpointKey, "endpointKey");
        this.peerId = Objects.requireNonNull(peerId, "peerId");
        this.fallbackFactory = Objects.requireNonNull(fallbackFactory, "fallbackFactory");
        this.fallbackGraceMs = fallbackGraceMs;
        this.log = Objects.requireNonNull(log, "log");
    }

    @Override
    public String peerId() {
        return peerId;
    }

    @Override
    public boolean isConnected() {
        if (transport.isUp(endpointKey)) {
            return true;
        }
        AppPeerLink current = fallback;
        return current != null && current.isConnected();
    }

    @Override
    public void enqueue(AppMessage message) {
        if (shutdown) {
            return;
        }
        synchronized (replayQueue) {
            if (shutdown) {
                return;
            }
            // ADR-060 D2: a consensus or anchor envelope bypasses the FIFO into the shared agent's priority lane while
            // the session is up; it waits in the FIFO only for the grace window or the fallback. With priority
            // envelopes still queued (from a down session), it is appended instead, so the pump keeps them oldest
            // first.
            if (AppChainSystemTopics.isPriorityDiffusion(message.getTopic()) && queuedPriority == 0
                    && transport.isUp(endpointKey)
                    && transport.enqueue(endpointKey, message) != AgentOffer.Result.RETRY) {
                return;
            }
            replayQueue.addLast(message);
            queuedBytes += message.getSize();
            if (isPriority(message)) {
                queuedPriority++;
            }
            while (replayQueue.size() > REPLAY_QUEUE_LIMIT || queuedBytes > REPLAY_QUEUE_MAX_BYTES) {
                pollHeadLocked(); // the oldest make room, by count and by bytes
            }
            pumpLocked();
        }
    }

    /**
     * Hand queued messages, oldest first, to the shared session while it takes them, else to the fallback.
     * A message the shared agent cannot take yet stays at the head, so nothing newer passes it. Caller owns
     * the {@link #replayQueue} monitor.
     */
    private void pumpLocked() {
        long now = System.currentTimeMillis() / 1000;
        if (transport.isUp(endpointKey)) {
            // Priority envelopes queued while the session was down go first, ahead of the ordinary backlog.
            offerQueuedPriorityLocked();
        }
        while (!replayQueue.isEmpty()) {
            AppMessage head = replayQueue.peekFirst();
            if (head.isExpired(now)) {
                pollHeadLocked();
                continue;
            }
            if (!transport.isUp(endpointKey)) {
                break;
            }
            AgentOffer.Result offered = transport.enqueue(endpointKey, head);
            if (offered == AgentOffer.Result.RETRY) {
                if (transport.isUp(endpointKey)) {
                    // Full ordinary lane: the head is retried, in order, on the next enqueue or tick.
                    offerQueuedPriorityLocked();
                    return;
                }
                break; // the session died between the check and the hand-off
            }
            pollHeadLocked(); // accepted, or refused for good
        }
        AppPeerLink current = fallback;
        if (current != null) {
            AppMessage queued;
            while ((queued = pollHeadLocked()) != null) {
                current.enqueue(queued);
            }
        }
    }

    /**
     * Priority topics in the FIFO are never held back behind ordinary entries (ADR-060 D1): they go to the shared
     * agent now, in queue order, leaving the ordinary entries in place. Caller owns the {@link #replayQueue} monitor.
     */
    private void offerQueuedPriorityLocked() {
        long now = System.currentTimeMillis() / 1000;
        Iterator<AppMessage> it = replayQueue.iterator();
        while (queuedPriority > 0 && it.hasNext()) {
            AppMessage queued = it.next();
            if (!isPriority(queued)) {
                continue;
            }
            if (!queued.isExpired(now) && transport.enqueue(endpointKey, queued) == AgentOffer.Result.RETRY) {
                return; // the session went down: the rest waits for the fallback or the next pump
            }
            it.remove();
            queuedPriority--;
            queuedBytes -= queued.getSize();
        }
    }

    /** Caller owns the {@link #replayQueue} monitor. */
    private AppMessage pollHeadLocked() {
        AppMessage head = replayQueue.pollFirst();
        if (head != null) {
            queuedBytes -= head.getSize();
            if (isPriority(head)) {
                queuedPriority--;
            }
        }
        return head;
    }

    private static boolean isPriority(AppMessage message) {
        return AppChainSystemTopics.isPriorityDiffusion(message.getTopic());
    }

    @Override
    public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
        if (shutdown) {
            return false;
        }
        if (transport.isUp(endpointKey)) {
            // Replies name this link's peer, as the fallback client's do, so the runtime can tell whose reply it is.
            AppPeerClient.CatchUpHandler handler = catchUpHandler();
            return transport.requestCatchUp(endpointKey, chainId, fromHeight, toHeight, handler == null ? null
                    : (endpoint, blocks, serverTipHeight) -> handler.onBlocks(peerId, blocks, serverTipHeight));
        }
        AppPeerLink current = fallback;
        return current != null && current.requestCatchUp(chainId, fromHeight, toHeight);
    }

    /** The catch-up handler is owned by the subsystem; injected at creation. */
    private volatile AppPeerClient.CatchUpHandler catchUpHandler;

    void wireCatchUpHandler(AppPeerClient.CatchUpHandler handler) {
        this.catchUpHandler = handler;
    }

    private AppPeerClient.CatchUpHandler catchUpHandler() {
        return catchUpHandler;
    }

    /**
     * Periodic state evaluation (subsystem connect tick): flush the grace
     * queue when shared is back, engage/retire the dedicated fallback.
     */
    @Override
    public void ensureConnectedAsync() {
        if (shutdown) {
            return;
        }
        if (transport.isUp(endpointKey)) {
            sharedDownSince = 0;
            retireFallback();
            synchronized (replayQueue) {
                pumpLocked();
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (sharedDownSince == 0) {
            sharedDownSince = now;
            return; // grace window starts
        }
        if (fallback == null && now - sharedDownSince >= fallbackGraceMs) {
            AppPeerLink created = fallbackFactory.get();
            boolean installed;
            synchronized (replayQueue) {
                // Installed and drained in one step: the queued messages reach the fallback before any newer
                // enqueue can see it.
                installed = !shutdown && fallback == null;
                if (installed) {
                    fallback = created;
                    pumpLocked();
                }
            }
            if (!installed) {
                created.shutdown();
                return;
            }
            log.info("App peer {}: shared L1 session down for {}s — dialing a dedicated "
                    + "fallback connection", peerId, (now - sharedDownSince) / 1000);
        }
        AppPeerLink current = fallback;
        if (current != null) {
            current.ensureConnectedAsync();
        }
    }

    @Override
    public void keepAliveTick() {
        AppPeerLink current = fallback;
        if (current != null) {
            current.keepAliveTick();
        }
    }

    @Override
    public void shutdown() {
        shutdown = true;
        retireFallback();
        synchronized (replayQueue) {
            replayQueue.clear();
            queuedPriority = 0;
            queuedBytes = 0;
        }
    }

    @Override
    public QueueStatus queueStatus() {
        int heldBack;
        synchronized (replayQueue) {
            heldBack = replayQueue.size();
        }
        AppPeerLink current = fallback;
        if (!transport.isUp(endpointKey) && current != null) {
            QueueStatus dedicated = current.queueStatus();
            return new QueueStatus(dedicated.agentQueue(), dedicated.priorityLane(), heldBack + dedicated.heldBack(),
                    dedicated.replayQueue(), dedicated.rejectedQueueFull());
        }
        // The shared agent carries every chain on the session: its depths are the session's, not this chain's.
        return QueueStatus.ofAgent(transport.isUp(endpointKey) ? transport.agent(endpointKey) : null, heldBack, 0);
    }

    @Override
    public String transport() {
        if (transport.isUp(endpointKey)) {
            return "shared";
        }
        return fallback != null ? "dedicated-fallback" : "shared-down";
    }

    private void retireFallback() {
        AppPeerLink current;
        synchronized (replayQueue) {
            current = fallback;
            fallback = null;
        }
        if (current != null) {
            log.info("App peer {}: shared L1 session restored — retiring the dedicated "
                    + "fallback connection", peerId);
            try {
                current.shutdown();
            } catch (Exception e) {
                log.debug("Fallback shutdown for {} failed: {}", peerId, e.toString());
            }
        }
    }
}
