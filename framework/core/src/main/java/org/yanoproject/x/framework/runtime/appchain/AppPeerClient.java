package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.appchainsync.AppChainSyncClientAgent;
import com.bloxbean.cardano.yaci.core.protocol.appchainsync.AppChainSyncListener;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionListener;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.messages.MsgInitAck;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.messages.MsgRequestMessageIds;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.messages.MsgRequestMessages;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Outbound connection to one app-group peer, carrying the app message
 * submission protocol (100) plus keep-alive on a standard N2N handshake.
 * <p>
 * M1 note: this is a dedicated connection owned by the app-chain subsystem.
 * Unifying app diffusion with the L1 sync session (single connection per peer
 * pair) is planned once the upstream-selection work stabilizes — the handshake
 * and mux already support it.
 */
final class AppPeerClient implements AppPeerLink {
    /**
     * Recent messages re-offered after a reconnect (ADR-060 D1): sized for a short outage at the study's rates,
     * so a tunnel blip does not lose the backlog the per-connection Yaci queue held.
     */
    static final int REPLAY_QUEUE_LIMIT = 10_000;
    /** Byte bound for the replay queue: messages up to a whole block each must not pin unbounded heap per peer. */
    static final long REPLAY_QUEUE_MAX_BYTES = 64L * 1024 * 1024;
    private static final Runnable NOOP = () -> { };
    private static final long NEGOTIATION_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** Callback for catch-up replies fetched over protocol 103. */
    interface CatchUpHandler {
        void onBlocks(String peerId, List<byte[]> blocks, long serverTipHeight);
    }

    /** Small transport boundary used to make publication/start races deterministic in tests. */
    interface PeerTransport {
        void start();

        boolean isRunning();

        void shutdown();
    }

    @FunctionalInterface
    interface PeerTransportFactory {
        PeerTransport create(AppChainConfig.AppPeer peer,
                             HandshakeAgent handshakeAgent,
                             AppMsgSubmissionAgent appMsgAgent,
                             KeepAliveAgent keepAliveAgent,
                             AppChainSyncClientAgent syncAgent);
    }

    private final AppChainConfig.AppPeer peer;
    private final long protocolMagic;
    private final boolean appOnly;
    private final AppMsgSubmissionConfig appMsgConfig;
    private final CatchUpHandler catchUpHandler;
    private final Logger log;
    private final PeerTransportFactory transportFactory;
    private final Runnable beforeTransportStart;
    private final Runnable beforeDelegateStart;
    private final LongSupplier nanoTime;
    private volatile long transportPublishedAtNanos;
    private volatile long connectorStartedAtNanos;
    private volatile Thread connectorThread;

    /**
     * Bounded recent-message cache. Entries remain here after being offered so
     * an agent reset during TCP reconnect cannot lose an unacknowledged body.
     */
    private final LinkedHashSet<AppMessage> replayQueue = new LinkedHashSet<>();
    /** Sum of the replay queue's message sizes. Guarded by {@link #replayQueue}. */
    private long replayBytes;
    /**
     * Ordinary messages the ready agent has not accepted yet, oldest first; guarded by {@link #replayQueue}. The
     * head is offered again before anything newer, so a full agent queue delays later sender-seqs instead of
     * letting them overtake (ADR 008.1.1). Rebuilt from the replay cache on every negotiation. Consensus and
     * anchor envelopes never wait here: they go straight to the agent's priority lane (ADR-060 D2).
     */
    private final Deque<AppMessage> unoffered = new ArrayDeque<>();
    /** Whether {@link #unoffered} is non-empty; written under {@link #replayQueue}, read lock-free. */
    private volatile boolean hasUnoffered;
    private final AtomicBoolean retryScheduled = new AtomicBoolean();
    /**
     * Bound of the ordinary lane of the agents this link creates: the transport's sized
     * {@code maxPendingMessages} (ADR-060 D1); a test seam may lower it before the first connect.
     */
    int agentQueueLimit;

    private volatile PeerTransport client;
    private volatile AppMsgSubmissionAgent agent;
    /**
     * The agent whose protocol-100 negotiation and replay hand-off have
     * completed. Keeping the identity (rather than a boolean) prevents a late
     * callback from an old client from making its replacement appear ready.
     */
    private volatile AppMsgSubmissionAgent readyAgent;
    private volatile KeepAliveAgent keepAliveAgent;
    private volatile AppChainSyncClientAgent syncAgent;
    private volatile boolean shutdown;
    /** Guarded by {@link #replayQueue}; distinguishes internal reconnects that reuse an agent. */
    private long connectionEpoch;
    /** Epoch whose protocol-100 MsgInitAck is currently expected. Guarded by replayQueue. */
    private long awaitingInitAckEpoch = -1;

    AppPeerClient(AppChainConfig.AppPeer peer,
                  long protocolMagic,
                  AppMsgSubmissionConfig appMsgConfig,
                  Logger log) {
        this(peer, protocolMagic, appMsgConfig, null, log,
                AppPeerClient::createTcpTransport, NOOP, NOOP);
    }

    AppPeerClient(AppChainConfig.AppPeer peer,
                  long protocolMagic,
                  AppMsgSubmissionConfig appMsgConfig,
                  CatchUpHandler catchUpHandler,
                  Logger log) {
        this(peer, protocolMagic, appMsgConfig, catchUpHandler, log,
                AppPeerClient::createTcpTransport, NOOP, NOOP);
    }

    AppPeerClient(AppChainConfig.AppPeer peer,
                  long protocolMagic,
                  AppMsgSubmissionConfig appMsgConfig,
                  CatchUpHandler catchUpHandler,
                  Logger log,
                  PeerTransportFactory transportFactory,
                  Runnable beforeTransportStart,
                  Runnable beforeDelegateStart) {
        this(peer, protocolMagic, appMsgConfig, catchUpHandler, log, transportFactory,
                beforeTransportStart, beforeDelegateStart, System::nanoTime);
    }

    AppPeerClient(AppChainConfig.AppPeer peer,
                  long protocolMagic,
                  AppMsgSubmissionConfig appMsgConfig,
                  CatchUpHandler catchUpHandler,
                  Logger log,
                  PeerTransportFactory transportFactory,
                  Runnable beforeTransportStart,
                  Runnable beforeDelegateStart,
                  LongSupplier nanoTime) {
        this(peer, protocolMagic, appMsgConfig, catchUpHandler, log, transportFactory,
                beforeTransportStart, beforeDelegateStart, nanoTime, false);
    }

    private AppPeerClient(AppChainConfig.AppPeer peer, long protocolMagic,
                          AppMsgSubmissionConfig appMsgConfig, CatchUpHandler catchUpHandler,
                          Logger log, PeerTransportFactory transportFactory, Runnable beforeTransportStart,
                          Runnable beforeDelegateStart, LongSupplier nanoTime, boolean appOnly) {
        this.appOnly = appOnly;
        this.peer = Objects.requireNonNull(peer, "peer");
        this.protocolMagic = protocolMagic;
        this.appMsgConfig = Objects.requireNonNull(appMsgConfig, "appMsgConfig");
        this.catchUpHandler = catchUpHandler;
        this.log = Objects.requireNonNull(log, "log");
        this.transportFactory = Objects.requireNonNull(transportFactory, "transportFactory");
        this.beforeTransportStart = Objects.requireNonNull(beforeTransportStart, "beforeTransportStart");
        this.beforeDelegateStart = Objects.requireNonNull(beforeDelegateStart, "beforeDelegateStart");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.agentQueueLimit = appMsgConfig.getMaxPendingMessages();
    }

    AppPeerClient(AppChainConfig.AppPeer peer, long protocolMagic,
                  AppMsgSubmissionConfig appMsgConfig, CatchUpHandler catchUpHandler,
                  Logger log, boolean appOnly) {
        this(peer, protocolMagic, appMsgConfig, catchUpHandler, log, AppPeerClient::createTcpTransport,
                NOOP, NOOP, System::nanoTime, appOnly);
    }

    /**
     * Request finalized app blocks [from..to] over protocol 103.
     * @return false when disconnected or a request is already in flight
     */
    @Override
    public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
        var currentSyncAgent = syncAgent;
        return currentSyncAgent != null && isConnected()
                && currentSyncAgent.requestRange(chainId, fromHeight, toHeight);
    }

    @Override
    public String peerId() {
        return peer.toString();
    }

    @Override
    public String transport() {
        return "dedicated";
    }

    @Override
    public boolean isConnected() {
        PeerTransport c = client;
        AppMsgSubmissionAgent currentAgent = agent;
        return c != null && c.isRunning()
                && currentAgent != null && readyAgent == currentAgent;
    }

    /** A running transport may still be negotiating its app protocols. */
    private boolean isTransportRunning() {
        PeerTransport c = client;
        AppMsgSubmissionAgent currentAgent = agent;
        return c != null && c.isRunning()
                && (currentAgent != null && readyAgent == currentAgent
                || nanoTime.getAsLong() - transportPublishedAtNanos < NEGOTIATION_TIMEOUT_NANOS);
    }

    /**
     * Queue a message for diffusion to this peer. Deliberately NOT on the
     * object monitor: {@link #ensureConnected()} holds that through a blocking
     * connect/negotiation attempt, and a dead peer must never stall
     * submitters/relayers (ADR 008.2 delivery note — found by the rotation
     * partial-round test).
     */
    @Override
    public void enqueue(AppMessage message) {
        Objects.requireNonNull(message, "message");
        if (shutdown)
            return;
        synchronized (replayQueue) {
            // Close the admission race with shutdown(), whose final queue
            // clear uses this same monitor.
            if (shutdown) {
                return;
            }
            long now = System.currentTimeMillis() / 1000;
            if (message.isExpired(now)
                    || message.getSize() > appMsgConfig.getMaxMessageSize()
                    || (!appMsgConfig.getChainIds().isEmpty()
                    && !appMsgConfig.getChainIds().contains(message.getChainId()))) {
                return;
            }
            // AppMessage equality is its 32-byte id, so membership is O(1). A message already queued here may
            // still go to the live agent below: proposal re-gossip and observation re-diffusion re-send on purpose,
            // and the agent may have refused the first copy; its own duplicate check is O(1).
            boolean added = replayQueue.add(message);
            if (added) {
                replayBytes += message.getSize();
                // The oldest entries make room, by count and by bytes: O(1) amortized. Expired entries are dropped
                // when the queue is replayed. The hold-back shares this bound: unoffered is a subsequence of this
                // cache in the same order, so an evicted entry still held back can only be its head; eviction only
                // loses, never reorders.
                Iterator<AppMessage> oldest = replayQueue.iterator();
                while (replayQueue.size() > REPLAY_QUEUE_LIMIT || replayBytes > REPLAY_QUEUE_MAX_BYTES) {
                    AppMessage evicted = oldest.next();
                    replayBytes -= evicted.getSize();
                    oldest.remove();
                    if (evicted.equals(unoffered.peekFirst())) {
                        unoffered.pollFirst();
                    }
                }
                hasUnoffered = !unoffered.isEmpty();
            }

            AppMsgSubmissionAgent currentAgent = agent;
            PeerTransport currentClient = client;
            if (currentAgent != null && readyAgent == currentAgent
                    && currentClient != null && currentClient.isRunning()) {
                if (AppChainSystemTopics.isPriorityDiffusion(message.getTopic())) {
                    // ADR-060 D2: consensus and anchor envelopes bypass the ordinary hold-back into the agent's
                    // priority lane. A full lane drops this copy; the replay cache and re-gossip recover it.
                    currentAgent.enqueueMessage(message);
                } else if (added) {
                    unoffered.addLast(message);
                    offerPendingLocked(currentAgent);
                } else if (!unoffered.contains(message)) {
                    // A deliberate re-send of a cached message (a re-offer): it queues behind what is held back,
                    // never ahead of it. Moving it to the cache's end keeps unoffered an in-order subsequence of
                    // the cache, which eviction relies on; the cached bytes are unchanged.
                    replayQueue.remove(message);
                    replayQueue.add(message);
                    unoffered.addLast(message);
                    offerPendingLocked(currentAgent);
                }
            }
        }
    }

    /** Offer the not-yet-accepted messages in order, stopping at the first the agent cannot take yet. */
    private void offerPendingLocked(AppMsgSubmissionAgent target) {
        AppMessage head;
        while ((head = unoffered.peekFirst()) != null) {
            if (AgentOffer.offer(target, head, agentQueueLimit) == AgentOffer.Result.RETRY) {
                break;
            }
            unoffered.pollFirst();
        }
        hasUnoffered = !unoffered.isEmpty();
    }

    /**
     * Called from the agent's listener, which runs while the event loop holds the agent's monitor: taking
     * {@link #replayQueue} there would invert the submitters' order (queue, then agent) and deadlock. The
     * retry therefore runs on another thread.
     */
    private void scheduleRetry(AppMsgSubmissionAgent target) {
        if (!hasUnoffered || !retryScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            CompletableFuture.runAsync(() -> {
                retryScheduled.set(false);
                retryPending(target);
            });
        } catch (RejectedExecutionException rejected) {
            retryScheduled.set(false); // the keep-alive tick and the next enqueue still retry
        }
    }

    /** Offer what a full agent queue held back, now that the peer has drained some of it. */
    private void retryPending(AppMsgSubmissionAgent target) {
        synchronized (replayQueue) {
            if (!shutdown && readyAgent == target && agent == target) {
                offerPendingLocked(target);
            }
        }
    }

    private final AtomicBoolean connecting = new AtomicBoolean();

    /**
     * Non-blocking connect: the underlying client can wait for a handshake,
     * which must never run on the shared subsystem
     * scheduler — with one dead peer it wedged proposer/anchor/catch-up ticks
     * entirely (found by the 008.2 partial-round test). Attempts run on their
     * own daemon thread, one at a time.
     */
    @Override
    public void ensureConnectedAsync() {
        if (shutdown) return;
        Thread owner = connectorThread;
        if (owner != null
                && nanoTime.getAsLong() - connectorStartedAtNanos >= NEGOTIATION_TIMEOUT_NANOS) {
            // Never block the shared scheduler or a networking event loop on cleanup.
            // The single registered connector owns its interrupted start/cleanup path.
            owner.interrupt();
            return;
        }
        if (isTransportRunning() || !connecting.compareAndSet(false, true)) {
            return;
        }
        Thread connector = new Thread(() -> {
            try {
                ensureConnected();
            } finally {
                connectorThread = null;
                connecting.set(false);
            }
        }, "app-peer-connect-" + peer);
        connector.setDaemon(true);
        connectorStartedAtNanos = nanoTime.getAsLong();
        connectorThread = connector;
        try {
            connector.start();
        } catch (RuntimeException | Error failure) {
            connectorThread = null;
            connecting.set(false);
            throw failure;
        }
    }

    /** Connect if not connected; blocking — use {@link #ensureConnectedAsync()}. */
    synchronized void ensureConnected() {
        if (shutdown || isTransportRunning())
            return;

        disposeClient();

        AppMsgSubmissionAgent newAgent = new AppMsgSubmissionAgent(appMsgConfig, agentQueueLimit);
        newAgent.addListener(new AppMsgSubmissionListener() {
            @Override
            public void onDisconnect() {
                synchronized (replayQueue) {
                    if (agent == newAgent) {
                        readyAgent = null;
                        awaitingInitAckEpoch = -1;
                        connectionEpoch++;
                        unoffered.clear(); // the next negotiation re-offers the whole replay cache
                        hasUnoffered = false;
                    }
                }
            }

            @Override
            public void handleInitAck(MsgInitAck ack) {
                // MsgInitAck, rather than the outer N2N handshake, is the
                // readiness boundary for protocol 100.  The replay offer and
                // publication are one atomic hand-off with enqueue(): a
                // submitter either joins the replay queue or uses this fully
                // negotiated agent, never a transport that is merely retrying
                // or an app protocol still in Init/InitAck.
                synchronized (replayQueue) {
                    if (shutdown || agent != newAgent
                            || awaitingInitAckEpoch != connectionEpoch) {
                        return;
                    }
                    offerReplayQueueLocked(newAgent);
                    readyAgent = newAgent;
                    awaitingInitAckEpoch = -1;
                }
            }

            @Override
            public void handleRequestMessageIds(MsgRequestMessageIds request) {
                scheduleRetry(newAgent); // the request acknowledged earlier ids, freeing queue space
                newAgent.sendNextMessage();
            }

            @Override
            public void handleRequestMessages(MsgRequestMessages request) {
                scheduleRetry(newAgent);
                newAgent.sendNextMessage();
            }
        });

        KeepAliveAgent newKeepAlive = new KeepAliveAgent(true);

        AppChainSyncClientAgent newSyncAgent = null;
        if (catchUpHandler != null) {
            var createdSyncAgent = new AppChainSyncClientAgent();
            createdSyncAgent.addListener(
                    new AppChainSyncListener() {
                        @Override
                        public void blocksReceived(List<byte[]> blocks, long serverTipHeight) {
                            catchUpHandler.onBlocks(peerId(), blocks, serverTipHeight);
                        }
                    });
            newSyncAgent = createdSyncAgent;
        }

        HandshakeAgent handshakeAgent = new HandshakeAgent(
                appOnly ? N2NVersionTableConstant.appOnly(protocolMagic, true)
                        : N2NVersionTableConstant.v11AndAboveWithAppLayer(protocolMagic, false, 0, false), true);
        handshakeAgent.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                log.info("App-peer handshake OK: {} — activating app message protocol", peer);
                synchronized (replayQueue) {
                    if (shutdown || agent != newAgent) {
                        return;
                    }
                    awaitingInitAckEpoch = connectionEpoch;
                }
                newAgent.sendNextMessage(); // MsgInit with our chain-ids
            }

            @Override
            public void handshakeError(Reason reason) {
                log.warn("App-peer handshake failed for {}: {}. Check operating mode and network magic (app-only={}).",
                        peer, reason, appOnly);
            }
        });

        PeerTransport newClient = new TerminalPeerTransport(
                Objects.requireNonNull(
                        transportFactory.create(peer, handshakeAgent, newAgent, newKeepAlive, newSyncAgent),
                        "transportFactory result"),
                beforeDelegateStart);
        boolean published = false;
        try {
            // Publish the complete transport tuple BEFORE start().  start()
            // can wait for peer negotiation, so shutdown() must be
            // able to reach the in-progress client.  Publish under the same
            // lock as queue hand-off/disposal so enqueue never observes a
            // partially installed connection tuple.
            boolean aborted;
            synchronized (replayQueue) {
                aborted = shutdown;
                if (!aborted) {
                    this.client = newClient;
                    this.agent = newAgent;
                    this.readyAgent = null;
                    this.keepAliveAgent = newKeepAlive;
                    this.syncAgent = newSyncAgent;
                    this.transportPublishedAtNanos = nanoTime.getAsLong();
                    this.connectionEpoch++;
                    this.awaitingInitAckEpoch = -1;
                    published = true;
                }
            }
            if (aborted) {
                shutdownClient(newClient);
                return;
            }

            synchronized (replayQueue) {
                if (shutdown || client != newClient || agent != newAgent) {
                    return;
                }
            }

            // Deliberate deterministic seam in the final publication-to-start
            // gap. TerminalPeerTransport makes this late start a no-op if
            // shutdown wins while the hook is running.
            beforeTransportStart.run();
            newClient.start();
            if (shutdown) {
                if (clearConnectionIfCurrent(newAgent)) {
                    shutdownClient(newClient);
                }
                return;
            }
            log.info("App-peer connection started: {}", peer);
        } catch (Throwable startFailure) {
            boolean cleanupOwnedHere = !published || clearConnectionIfCurrent(newAgent);
            Throwable cleanupFailure = null;
            if (cleanupOwnedHere) {
                try {
                    shutdownClient(newClient);
                } catch (Throwable failure) {
                    cleanupFailure = failure;
                }
            }

            Throwable failure = cleanupFailure == null
                    ? startFailure
                    : LifecycleFailures.merge(startFailure, cleanupFailure);
            if (cleanupFailure != null || startFailure instanceof Error) {
                throwUnchecked(failure);
            }
            log.warn("App-peer connection to {} failed: {}", peer, startFailure.toString());
        }
    }

    /**
     * Consensus and anchor envelopes replayed after a reconnect: only the most recent ones matter, since older rounds
     * are finalized or re-gossiped, and stale proposals (whole blocks) would crowd the priority lane (ADR-060 D1).
     */
    private static final int REPLAY_PRIORITY_LIMIT = 256;

    /**
     * Caller owns {@link #replayQueue}'s monitor. Re-offers the replay cache: ordinary messages in arrival order
     * through {@link #unoffered}, then the newest consensus and anchor envelopes, oldest first, to the priority lane.
     */
    private void offerReplayQueueLocked(AppMsgSubmissionAgent target) {
        long now = System.currentTimeMillis() / 1000;
        List<AppMessage> priority = new ArrayList<>();
        unoffered.clear();
        Iterator<AppMessage> it = replayQueue.iterator();
        while (it.hasNext()) {
            AppMessage queued = it.next();
            if (queued.isExpired(now)) {
                replayBytes -= queued.getSize();
                it.remove();
            } else if (AppChainSystemTopics.isPriorityDiffusion(queued.getTopic())) {
                priority.add(queued);
            } else {
                // Ordinary messages keep arrival order, so a sender's seqs are re-offered in order.
                unoffered.addLast(queued);
            }
        }
        offerPendingLocked(target);
        for (AppMessage queued : replayedPriority(priority, appMsgConfig.getMaxPendingPriorityBytes())) {
            target.enqueueMessage(queued);
        }
    }

    @Override
    public QueueStatus queueStatus() {
        AppMsgSubmissionAgent current = agent;
        int heldBack;
        int replay;
        synchronized (replayQueue) {
            heldBack = unoffered.size();
            replay = replayQueue.size();
        }
        return QueueStatus.ofAgent(current, heldBack, replay);
    }

    /**
     * The priority envelopes a reconnect re-offers, from {@code priority} in arrival order: the newest ones that fit
     * {@link #REPLAY_PRIORITY_LIMIT} and the lane's byte budget ({@code maxBytes}; none when not positive), so the
     * bounded lane keeps the current round rather than stale proposals. Returned oldest first, so a round's proposal
     * reaches the peer ahead of its votes (ADR-060 D1).
     */
    static List<AppMessage> replayedPriority(List<AppMessage> priority, long maxBytes) {
        List<AppMessage> chosen = new ArrayList<>();
        long bytes = 0;
        for (int i = priority.size() - 1; i >= 0 && chosen.size() < REPLAY_PRIORITY_LIMIT; i--) {
            AppMessage queued = priority.get(i);
            if (maxBytes > 0 && bytes + queued.getSize() > maxBytes) {
                break; // the newest suffix that fits; older envelopes are older rounds
            }
            bytes += queued.getSize();
            chosen.add(queued);
        }
        java.util.Collections.reverse(chosen);
        return chosen;
    }

    /** Periodic keep-alive heartbeat; no-op when disconnected. */
    @Override
    public void keepAliveTick() {
        AppMsgSubmissionAgent currentAgent = agent;
        if (currentAgent != null) {
            retryPending(currentAgent);
        }
        KeepAliveAgent ka = keepAliveAgent;
        if (ka != null && isConnected()) {
            try {
                ka.sendNextMessage();
            } catch (Exception e) {
                log.debug("Keep-alive to app peer {} failed: {}", peer, e.toString());
            }
        }
    }

    /**
     * Deliberately NOT on the object monitor: a connector thread can hold that
     * monitor while negotiating with a dead peer inside
     * {@link #ensureConnected()} — shutdown must still proceed (it closes the
     * published in-progress client, which breaks the retry loop).
     */
    @Override
    public void shutdown() {
        shutdown = true;
        Throwable failure = null;
        try {
            disposeClient();
        } catch (Throwable shutdownFailure) {
            failure = shutdownFailure;
        } finally {
            synchronized (replayQueue) {
                replayQueue.clear();
                replayBytes = 0;
                unoffered.clear();
                hasUnoffered = false;
            }
        }
        if (failure != null) {
            throwUnchecked(failure);
        }
    }

    private void disposeClient() {
        PeerTransport c;
        synchronized (replayQueue) {
            c = client;
            client = null;
            agent = null;
            readyAgent = null;
            keepAliveAgent = null;
            syncAgent = null;
            awaitingInitAckEpoch = -1;
            connectionEpoch++;
        }
        shutdownClient(c);
    }

    private boolean clearConnectionIfCurrent(AppMsgSubmissionAgent expectedAgent) {
        synchronized (replayQueue) {
            if (agent == expectedAgent) {
                client = null;
                agent = null;
                readyAgent = null;
                keepAliveAgent = null;
                syncAgent = null;
                awaitingInitAckEpoch = -1;
                connectionEpoch++;
                return true;
            }
            return false;
        }
    }

    private void shutdownClient(PeerTransport target) {
        if (target != null) {
            target.shutdown();
        }
    }

    private static PeerTransport createTcpTransport(AppChainConfig.AppPeer peer,
                                                    HandshakeAgent handshakeAgent,
                                                    AppMsgSubmissionAgent appMsgAgent,
                                                    KeepAliveAgent keepAliveAgent,
                                                    AppChainSyncClientAgent syncAgent) {
        Agent[] agents = syncAgent == null
                ? new Agent[] {appMsgAgent, keepAliveAgent}
                : new Agent[] {appMsgAgent, keepAliveAgent, syncAgent};
        // Only dedicated app links use this policy. Library auto-reconnect calls
        // blocking start() from its Netty close callback and can exhaust those
        // event loops during accepted-then-reset connections. Our periodic app
        // supervisor owns one bounded off-loop attempt instead. L1 clients are unchanged.
        NodeClientConfig transportConfig = NodeClientConfig.builder()
                .autoReconnect(false).propagateStartupFailure(true).build();
        return new YaciPeerTransport(new TCPNodeClient(
                peer.host(), peer.port(), transportConfig, handshakeAgent, agents), appMsgAgent);
    }

    /** Thin adapter; terminal lifecycle semantics are supplied by {@link TerminalPeerTransport}. */
    record YaciPeerTransport(TCPNodeClient delegate, AppMsgSubmissionAgent agent) implements PeerTransport {
        @Override
        public void start() {
            delegate.start();
        }

        @Override
        public boolean isRunning() {
            // NodeClient.isRunning() only means that a Session object exists,
            // including a disconnected session with auto-reconnect disabled.
            var channel = agent.getChannel();
            return delegate.isRunning() && channel != null && channel.isActive();
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }
    }

    /**
     * Gives an otherwise restartable transport a terminal shutdown state.
     * In particular, shutdown-before-start cannot be undone by a late caller,
     * and shutdown racing an in-progress start interrupts that blocking start
     * before performing a final cleanup pass.
     */
    private static final class TerminalPeerTransport implements PeerTransport {
        private final PeerTransport delegate;
        private final Runnable beforeDelegateStart;
        private final Object lifecycleMonitor = new Object();

        private boolean terminal;
        private Thread starter;
        private Thread cleanupOwner;
        private boolean cleanupFinished;
        private Throwable terminalCleanupFailure;

        private TerminalPeerTransport(PeerTransport delegate, Runnable beforeDelegateStart) {
            this.delegate = delegate;
            this.beforeDelegateStart = beforeDelegateStart;
        }

        @Override
        public void start() {
            synchronized (lifecycleMonitor) {
                if (terminal) {
                    return;
                }
                starter = Thread.currentThread();
            }

            Throwable failure = null;
            try {
                boolean startAllowed;
                synchronized (lifecycleMonitor) {
                    startAllowed = !terminal;
                }
                // Deterministic seam for the final cancellation race: a
                // shutdown here interrupts this registered owner. The Yaci
                // Session.start path observes interruption in connect/sleep,
                // and this owner's finally is the sole delegate cleaner.
                beforeDelegateStart.run();
                if (startAllowed) {
                    delegate.start();
                }
            } catch (Throwable startFailure) {
                failure = startFailure;
            } finally {
                boolean ownsCleanup;
                synchronized (lifecycleMonitor) {
                    ownsCleanup = cleanupOwner == Thread.currentThread() && !cleanupFinished;
                }
                Throwable cleanupFailure = null;
                if (ownsCleanup) {
                    try {
                        delegate.shutdown();
                    } catch (Throwable caught) {
                        cleanupFailure = caught;
                    }
                }
                synchronized (lifecycleMonitor) {
                    if (ownsCleanup) {
                        terminalCleanupFailure = cleanupFailure;
                        cleanupFinished = true;
                    }
                    starter = null;
                    lifecycleMonitor.notifyAll();
                }
                if (cleanupFailure != null) {
                    failure = LifecycleFailures.merge(failure, cleanupFailure);
                }
            }
            if (failure != null) {
                throwUnchecked(failure);
            }
        }

        @Override
        public boolean isRunning() {
            synchronized (lifecycleMonitor) {
                return !terminal && delegate.isRunning();
            }
        }

        @Override
        public void shutdown() {
            Thread startThread;
            boolean cleanupHere;
            synchronized (lifecycleMonitor) {
                terminal = true;
                startThread = starter;
                if (cleanupOwner == null) {
                    cleanupOwner = startThread != null ? startThread : Thread.currentThread();
                }
                cleanupHere = cleanupOwner == Thread.currentThread()
                        && startThread == null && !cleanupFinished;
            }
            if (startThread != null && startThread != Thread.currentThread()) {
                startThread.interrupt();
            } else if (startThread == Thread.currentThread()) {
                Thread.currentThread().interrupt();
            }

            if (cleanupHere) {
                Throwable cleanupFailure = null;
                try {
                    delegate.shutdown();
                } catch (Throwable failure) {
                    cleanupFailure = failure;
                }
                synchronized (lifecycleMonitor) {
                    terminalCleanupFailure = cleanupFailure;
                    cleanupFinished = true;
                    lifecycleMonitor.notifyAll();
                }
                if (cleanupFailure != null) {
                    throwUnchecked(cleanupFailure);
                }
                return;
            }

            // A re-entrant shutdown from the starter cannot wait for its own
            // finally; that finally remains responsible for cleanup.
            if (startThread == Thread.currentThread()) {
                return;
            }

            boolean interrupted = false;
            Throwable cleanupFailure;
            synchronized (lifecycleMonitor) {
                while (!cleanupFinished) {
                    try {
                        lifecycleMonitor.wait();
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
                cleanupFailure = terminalCleanupFailure;
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            if (cleanupFailure != null) {
                throwUnchecked(cleanupFailure);
            }
        }
    }

    private static void throwUnchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException(failure);
    }
}
