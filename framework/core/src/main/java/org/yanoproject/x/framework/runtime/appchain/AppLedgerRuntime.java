package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.network.server.AgentFactory;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionListener;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgValidator;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.messages.MsgReplyMessages;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.api.plugin.PluginActivationException;
import org.yanoproject.runtime.kernel.Subsystem;
import org.yanoproject.runtime.kernel.SubsystemHealth;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityIds;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryPath;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.AppStateMachineResolver;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.AppSubmissionRejectedException;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.MembershipChangeRejectedException;
import org.yanoproject.x.framework.api.appchain.MessageRef;
import org.yanoproject.x.framework.api.appchain.PendingMessageStatus;
import org.yanoproject.x.framework.api.appchain.PoolFullException;
import org.yanoproject.x.framework.api.appchain.ReceivedAppMessage;
import org.yanoproject.x.framework.api.appchain.authmap.AuthenticatedMapValidatorResolver;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectExecutor;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecution;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutorOperationalSnapshot;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcome;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofLookup;
import org.yanoproject.x.framework.api.appchain.effects.EffectResult;
import org.yanoproject.x.framework.api.appchain.effects.EffectView;
import org.yanoproject.x.framework.api.appchain.effects.FxResultBody;
import org.yanoproject.x.framework.api.appchain.effects.PendingEffect;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceBundle;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.l1view.BridgeDiffusionHandler;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoffGate;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoffGateProvider;
import org.yanoproject.x.framework.api.appchain.observation.AppObservationEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationHashes;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.observation.ObservationResult;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTick;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.proof.MessageProofPackageV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectDescriptorV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectRegistry;
import org.yanoproject.x.framework.api.appchain.proof.TypedProofResultV1;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerModeProvider;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.sink.FinalizedStreamSink;
import org.yanoproject.x.framework.api.appchain.sink.FinalizedStreamSinkFactory;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotDisputedException;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotPage;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotProofBundleV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotCanonicalCodec;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorV1;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.genesis.EffectiveStateIdentity;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationProvider;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivations;
import org.yanoproject.x.framework.api.appchain.state.StateIntegrityReport;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;
import org.yanoproject.x.framework.api.appchain.topics.TopicCommandRules;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.topics.TopicWireCodec;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessagesProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.events.AppBlockFinalizedEvent;
import org.yanoproject.x.framework.api.events.AppChainStalledEvent;
import org.yanoproject.x.framework.api.events.AppMessageReceivedEvent;
import org.yanoproject.x.framework.config.AppChainConfigSemantics;
import org.yanoproject.x.framework.config.AppChainStoragePaths;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.plugins.CatalogAuthenticatedMapValidatorResolver;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * App-chain subsystem: authenticated diffusion (M1) + sequenced durable ledger
 * with a genesis-selected authenticated-state commitment (M2) per ADR-005/025.
 * <p>
 * Message routing: verified inbound envelopes on system topics
 * ({@code ~consensus/...}) feed the sequencer engine; ordinary topics feed the
 * message pool for inclusion in the next app block. Everything verified is
 * relayed onward so consensus and app traffic both reach non-adjacent members.
 */
public class AppLedgerRuntime implements Subsystem, AppChainGateway {
    private static final int RECENT_MESSAGES_LIMIT = 1000;
    private static final int SEEN_IDS_HARD_CAP = 200_000;
    private static final long CONNECT_INTERVAL_SECONDS = 5;
    private static final long KEEPALIVE_INTERVAL_SECONDS = 20;
    /** Bounds of one step of the startup sweep of committed consensus records (see AppLedgerStore). */
    private static final int CONSENSUS_RECORD_SWEEP_HEIGHTS_PER_STEP = 1_000;
    private static final int CONSENSUS_RECORD_SWEEP_KEYS_PER_STEP = 10_000;
    private static final long CONSENSUS_RECORD_SWEEP_DELAY_MS = 100;
    /** Delay of the first sweep step after the scheduler starts, and of a retry while startup is still running. */
    volatile long consensusRecordSweepStartDelayMs = 5_000;
    private static final int QUERY_QUEUE_CAPACITY = 16;
    private static final long QUERY_TIMEOUT_SECONDS = 2;
    private static final int MAX_QUERY_PATH_CHARACTERS = AppQueryPath.MAX_LENGTH;
    private static final int MAX_QUERY_REQUEST_BYTES = 64 * 1024;
    private static final int MAX_QUERY_RESULT_BYTES = 1024 * 1024;
    private static final String SYSTEM_TOPIC_PREFIX = "~";
    private static final String SNAPSHOT_JOB_META_PREFIX = "snapshot_admin_job_v1/";
    private static final String SNAPSHOT_IDEMPOTENCY_META_PREFIX = "snapshot_admin_idempotency_v1/";
    private static final int SNAPSHOT_COMPLETED_JOB_RETENTION = 4_096;

    protected final AppChainConfig config;
    private final EffectsSettings effectsSettings;
    private final AppChainConsensusProfile consensusProfile;
    private final ObservationSettings observationSettings;
    private final StateCommitmentIdentity stateCommitmentIdentity;
    private final StorageTierSettings storageTier;
    /** Node-local bound of the MPF backend's cross-block node cache ({@code state.mpf-node-cache.max-bytes}). */
    private final long mpfNodeCacheMaxBytes;
    private final ProofSubjectRegistry proofSubjectRegistry;
    protected final long protocolMagic;
    protected final EventBus eventBus;
    protected final Logger log;
    protected final PluginProviderRegistry pluginProviders;
    /** Non-null only for the compatibility constructor that created the registry. */
    private final AutoCloseable ownedPluginProviders;
    private final AtomicBoolean permanentlyClosed = new AtomicBoolean(false);
    private final CompletableFuture<Void> permanentCloseCompletion = new CompletableFuture<>();

    protected final SignerProvider signer;
    protected final MemberGroup group;
    /** The configured member keys; trusted to sign a restored snapshot's manifest. */
    private final Set<String> configuredMembers;
    /**
     * Own envelope sequence. Seeded from the wall clock so a restart never
     * reuses a lower seq (ADR 008.1 I1.2 — replay floor would reject it);
     * additionally floored by the persisted last-finalized value at start()
     * on ledger nodes. Gaps are meaningless by design.
     */
    protected final AtomicLong senderSeq = new AtomicLong(System.currentTimeMillis());
    /**
     * Held while one {@link #senderSeq} value is taken, signed, pooled and put on every peer queue (ADR
     * 008.1.1 I1.2a), so the local pool and each gossip queue receive this node's messages in sender-seq order. Without
     * it a later seq could be pooled and finalized first, and the replay floor (I1.2) would then drop the
     * earlier message after its submitter was given its id. Under it run one signature (local by contract,
     * see {@link SignerProvider#sign}; a remote signer would put its I/O here), a pool insert, per-peer
     * enqueues with no network I/O, and once per {@link #OWN_SEQ_RESERVATION} seqs one synced allocation-mark
     * write. Slow admission stays outside.
     */
    private final ReentrantLock ownSequenceOrder = new ReentrantLock();
    /** Own seqs are reserved durably in ranges of this size, so the hot path rarely writes. */
    static final long OWN_SEQ_RESERVATION = 10_000;
    /**
     * Highest own seq covered by the durable allocation mark ({@link #ownSeqMarkKey()}); guarded by
     * {@link #ownSequenceOrder}. A seq above it is never exposed before the mark is raised and synced.
     */
    private long ownSeqReservedThrough;
    private final AtomicLong observationDiffusionSeq = new AtomicLong(System.currentTimeMillis());
    private final Map<String, AppMessage> observationEnvelopeCache = new LinkedHashMap<>();
    private long observationEnvelopeBytes;

    private final SeenMessageIds seenMessageIds;
    private final ConcurrentLinkedDeque<ReceivedAppMessage> recentMessages = new ConcurrentLinkedDeque<>();
    // Engine callbacks and admitted API calls can still be iterating while
    // stop retires the generation. Peer links themselves reject work after
    // shutdown; snapshot iteration prevents teardown from invalidating an
    // in-flight relay/status traversal.
    private final List<AppPeerLink> peerClients =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Shared L1-session transport (ADR 005 M1 unification); null = dedicated dials. */
    private volatile SharedAppTransport sharedTransport;
    private volatile java.util.Set<String> sharedEndpoints = java.util.Set.of();

    // M2: sequenced ledger (present when sequencing is enabled)
    private final AppMsgPool pool;

    /**
     * Local submissions (REST and SDK) are refused with 429 once the pool holds this share of its capacity; relayed
     * copies, governance, privileged commands and effect results may still fill it (ADR 008.1.1, I1.2b).
     */
    static final String LOCAL_SUBMIT_LIMIT_PERCENT_SETTING = "pool.local-submit-limit-percent";
    static final long DEFAULT_LOCAL_SUBMIT_LIMIT_PERCENT = 75;
    /** Own orphans sequenced again per finalized block at most; the rest wait for the next block (I1.2b). */
    static final String RESEQUENCE_MAX_PER_COMMIT_SETTING = "message.resequence.max-per-commit";
    static final long DEFAULT_RESEQUENCE_MAX_PER_COMMIT = 256;
    /** Re-sequencings of one accepted message before it is dropped as stale; 0 disables, at most 16 (I1.2b). */
    static final String RESEQUENCE_MAX_ATTEMPTS_SETTING = "message.resequence.max-attempts";
    static final long DEFAULT_RESEQUENCE_MAX_ATTEMPTS = 3;
    private final int localSubmitLimit;
    private final int resequenceMaxPerCommit;
    private final int resequenceMaxAttempts;
    /** Own accepted messages until final or expired, with old-to-new id aliases (I1.2b). In memory only. */
    private final OwnPendingMessages ownPending;
    private final AtomicLong resequencedCount = new AtomicLong();
    /** A re-sequencing pass is queued on {@link #scheduler}; commits meanwhile do not queue another. */
    private final AtomicBoolean resequencingQueued = new AtomicBoolean();
    /**
     * Inbound first-sighting order (ADR 008.1.1, I1.2c). A pooled message is marked seen, pooled and relayed under
     * its sender's stripe, so a sender's messages are pooled and relayed in the order this node first saw them: a
     * thread that skips N as a duplicate cannot pool N+1 while another thread is still between marking N seen and
     * pooling it.
     *
     * <p>Lock order: a sender stripe or {@link #ownSequenceOrder} (a thread never holds both), then the pool
     * monitor, then a peer link's queue monitor, then its agent. Neither is held across network I/O or event
     * publication. The re-sequencing pass (I1.2b) runs on {@link #scheduler} and takes {@link #ownSequenceOrder}
     * once per message; the commit thread only purges the pool and updates {@link #ownPending}.
     */
    private final ReentrantLock[] inboundSenderOrder = newStripes(64);
    /** Test seam: runs on an inbound thread after first sighting, under the sender stripe. */
    volatile Consumer<AppMessage> afterInboundSightingForTesting = ignored -> { };
    /** Runs between the first membership check of an own-message pass and its snapshot of the tracker (tests). */
    volatile Runnable afterOwnMembershipCheckForTesting = () -> { };
    /** Tests only (ADR-070): inbound ordinary messages this selects never reach this node's pool or its relay. */
    private volatile java.util.function.Predicate<AppMessage> droppedInboundForTesting = ignored -> false;
    /** Tests only (ADR-070): inbound consensus messages this selects are kept back from the engine (never released). */
    private volatile java.util.function.Predicate<AppMessage> withheldConsensusForTesting = ignored -> false;
    protected volatile AppLedgerStore ledger;
    protected volatile AppChainEngine engine;
    private final AppStateMachine stateMachine;
    /** Consensus mode (008.2): fixed | rotating | plugin-provided; null = diffusion-only. */
    private final SequencerMode sequencerMode;
    private final String ledgerPath;
    /** ADR-068 D7: the cutover marker this generation started on. */
    private volatile CutoverMarker cutoverMarker;
    /** Node-local readiness threshold for L1 delivery lag (ADR-038, D10); readiness only, never safety. */
    protected final long l1ReadinessMaxLagBlocks;

    /** ADR-UTXO-009: registered ~bridge/* diffusion receiver (settlement co-sign). */
    private volatile BridgeDiffusionHandler bridgeDiffusionHandler;

    /**
     * Register the {@code ~bridge/*} diffusion handler for this chain (one
     * per chain; last registration wins). Host wiring calls this when the
     * settlement executor stack is built.
     */
    public void registerBridgeDiffusionHandler(
            BridgeDiffusionHandler handler) {
        this.bridgeDiffusionHandler = handler;
    }
    private volatile ObservationRuntime genericObservationRuntime;

    private final AtomicLong receivedCount = new AtomicLong();
    private final AtomicLong relayedCount = new AtomicLong();
    private final AtomicLong submittedCount = new AtomicLong();
    private final AtomicLong duplicateCount = new AtomicLong();

    /** Host-owned local admission totals; plugin reasons never become metric keys. */
    private final AtomicLong admissionRejectedCount = new AtomicLong();
    private final AtomicLong admissionFailedCount = new AtomicLong();
    private final AtomicLong admissionUnavailableCount = new AtomicLong();

    // Drop accounting by reason (ADR 008.1 I1.1) — surfaced in status() and metrics
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> dropCounters =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void countDrop(String reason) {
        dropCounters.computeIfAbsent(reason, r -> new AtomicLong()).incrementAndGet();
    }

    // M4: catch-up + stall detection
    private static final long STALL_WINDOW_MS = 60_000;
    private volatile long bestPeerTip;
    private volatile long lastProgressAt = System.currentTimeMillis();
    private volatile long lastStallEventAt;

    private final AtomicBoolean running = new AtomicBoolean(false);
    /**
     * Host lifecycle calls are serialized through an explicit transition
     * protocol. The short lock only claims/publishes state; plugin callbacks,
     * scheduler shutdown, RocksDB work and completion callbacks always run
     * after it has been released.
     */
    private final Object lifecycleTransitionLock = new Object();
    private volatile LifecycleState lifecycleState = LifecycleState.STOPPED;
    private Thread lifecycleTransitionOwner;
    private CompletableFuture<Void> lifecycleTransitionCompletion =
            CompletableFuture.completedFuture(null);
    /**
     * Threads created by a lifecycle callback inherit this marker. They must
     * never synchronously re-enter host lifecycle and wait for the transition
     * that created them. Read-only status/state access remains allowed.
     */
    private final InheritableThreadLocal<Boolean> lifecycleTransitionLineage =
            new InheritableThreadLocal<>();
    private volatile ScheduledExecutorService scheduler;
    private volatile ScheduledExecutorService sinkScheduler;
    private volatile ScheduledExecutorService fxScheduler;
    private volatile ScheduledExecutorService proofPruningScheduler;
    private volatile java.util.concurrent.ExecutorService snapshotAdminExecutor;
    private final Map<String, String> snapshotJobIdsByIdempotency = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, SnapshotAdminJob> snapshotJobs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Object snapshotAdminJobLock = new Object();
    private final AtomicBoolean proofPruningDegraded = new AtomicBoolean();
    private volatile String proofPruningFailure;
    private volatile long proofPruningLastStartedAt;
    private volatile long proofPruningLastCompletedAt;
    private volatile long proofPruningLastRetainFrom;
    private volatile long proofPruningLastStableAnchorHeight;
    /** Why the last read of the pins failed, which deferred its pass; null once a read succeeds. */
    private volatile String proofPruningDeferred;
    /** The anchored heights the last prune asked to keep below its window (ADR-071 D9, I14). */
    private volatile long[] proofPruningLastPins = new long[0];
    /** The state machine's proof-retention floor at the last prune; empty when it named none. */
    private volatile OptionalLong proofPruningLastRetentionFloor = OptionalLong.empty();
    /** Governed-membership handler of the running generation; null in static mode. */
    private volatile GovernedMembership governedMembership;
    private volatile long proofPruningLastDeleted;
    private volatile QueryLane queryLane;
    private volatile EffectRuntime effectRuntime;
    /**
     * Per-start admission fence for callers that may retain any resource owned
     * by the current app-chain generation.  stop() seals the fence before it
     * starts dismantling that generation; ledger and plugin-provider cleanup
     * are deferred until every operation admitted before the seal has left.
     *
     * <p>The fence is deliberately re-entrant per thread.  An admitted public
     * operation may call another fenced helper after stop has sealed new root
     * admissions and must still be allowed to finish against its generation.</p>
     */
    private final GenerationUseGate generationUseGate = new GenerationUseGate();
    /**
     * A stop may return while an interrupt-ignoring sink or engine callback
     * drains. A same-instance restart is rejected until callbacks, ledger and
     * product shutdown have all completed.
     */
    private volatile CompletableFuture<Void> deferredRuntimeShutdown =
            CompletableFuture.completedFuture(null);

    private enum LifecycleState {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING
    }

    private record OpenedGeneration(
            long token,
            CompletableFuture<Void> quiescence
    ) {
    }

    private final class GenerationUseGate {
        private final ThreadLocal<UseDepth> localUse = new ThreadLocal<>();
        private boolean generationOpen;
        private boolean accepting;
        private int activeRoots;
        private long generationSequence;
        private long generationToken;
        private CompletableFuture<Void> quiescence = CompletableFuture.completedFuture(null);

        synchronized OpenedGeneration open() {
            if (generationOpen || accepting || activeRoots != 0 || !quiescence.isDone()) {
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "' cannot open a new resource generation while the previous one drains");
            }
            if (quiescence.isCompletedExceptionally()) {
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "' cannot open a new resource generation after failed cleanup");
            }
            if (generationSequence == Long.MAX_VALUE) {
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "' exhausted its resource-generation identity space");
            }
            generationOpen = true;
            accepting = false;
            generationToken = ++generationSequence;
            quiescence = new CompletableFuture<>();
            return new OpenedGeneration(generationToken, quiescence);
        }

        synchronized void activate() {
            // Roots admitted while starting (committed-state queries, tryAcquireQuery) carry this generation's
            // token, so activation does not wait for them; a seal still does.
            if (!generationOpen || accepting || quiescence.isDone()) {
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "' cannot activate an invalid resource generation");
            }
            accepting = true;
        }

        GenerationUse tryAcquire() {
            UseDepth nested = localUse.get();
            if (nested != null) {
                nested.depth++;
                return new GenerationUse(nested, true);
            }
            synchronized (this) {
                if (!accepting || lifecycleState != LifecycleState.RUNNING) {
                    return new GenerationUse(null, false);
                }
                activeRoots++;
                UseDepth root = new UseDepth(generationToken);
                localUse.set(root);
                return new GenerationUse(root, true);
            }
        }

        GenerationUse tryAcquire(long expectedGenerationToken) {
            UseDepth nested = localUse.get();
            if (nested != null) {
                if (nested.generationToken != expectedGenerationToken) {
                    return new GenerationUse(null, false);
                }
                nested.depth++;
                return new GenerationUse(nested, true);
            }
            synchronized (this) {
                if (!accepting || lifecycleState != LifecycleState.RUNNING
                        || generationToken != expectedGenerationToken) {
                    return new GenerationUse(null, false);
                }
                activeRoots++;
                UseDepth root = new UseDepth(generationToken);
                localUse.set(root);
                return new GenerationUse(root, true);
            }
        }

        /**
         * {@link #tryAcquire(long)} for a committed-state query, which is also admitted while the generation is still
         * starting (opened, not yet accepting), so a startup check run during construction can read committed state.
         * A failed start seals the generation and waits for such a use like any other.
         */
        GenerationUse tryAcquireQuery(long expectedGenerationToken) {
            if (localUse.get() != null) return tryAcquire(expectedGenerationToken);
            synchronized (this) {
                boolean starting = generationOpen && !accepting && lifecycleState == LifecycleState.STARTING;
                if (!starting) return tryAcquire(expectedGenerationToken);
                if (generationToken != expectedGenerationToken) return new GenerationUse(null, false);
                activeRoots++;
                UseDepth root = new UseDepth(generationToken);
                localUse.set(root);
                return new GenerationUse(root, true);
            }
        }

        CompletableFuture<Void> seal() {
            CompletableFuture<Void> result;
            CompletableFuture<Void> completion;
            synchronized (this) {
                accepting = false;
                generationOpen = false;
                result = quiescence;
                completion = completionIfQuiescent();
            }
            // CompletableFuture dependents may run inline and may include
            // untrusted provider cleanup. Never run them under the gate lock.
            if (completion != null) {
                completion.complete(null);
            }
            return result;
        }

        boolean inUseByCurrentThread() {
            return localUse.get() != null;
        }

        /**
         * Whether the generation the current thread was admitted to (or, without an admission, the current
         * one) still accepts work. A sealed generation answers false even though its admitted callers finish.
         */
        synchronized boolean liveForCurrentThread() {
            UseDepth use = localUse.get();
            return accepting && lifecycleState == LifecycleState.RUNNING
                    && (use == null || use.generationToken == generationToken);
        }

        private void release(UseDepth use) {
            if (localUse.get() != use) {
                throw new IllegalStateException("App-chain generation use closed on another thread");
            }
            use.depth--;
            if (use.depth > 0) {
                return;
            }
            localUse.remove();
            CompletableFuture<Void> completion;
            synchronized (this) {
                activeRoots--;
                completion = completionIfQuiescent();
            }
            if (completion != null) {
                completion.complete(null);
            }
        }

        private CompletableFuture<Void> completionIfQuiescent() {
            // Only a sealed generation completes its quiescence: a query admitted while the generation is still
            // starting (open, not yet accepting) releases without ending it.
            return !accepting && !generationOpen && activeRoots == 0 ? quiescence : null;
        }

        private final class UseDepth {
            private final long generationToken;
            private int depth = 1;

            private UseDepth(long generationToken) {
                this.generationToken = generationToken;
            }
        }

        final class GenerationUse implements AutoCloseable {
            private final UseDepth use;
            private final boolean admitted;
            private boolean closed;

            private GenerationUse(UseDepth use, boolean admitted) {
                this.use = use;
                this.admitted = admitted;
            }

            boolean admitted() {
                return admitted;
            }

            long generationToken() {
                if (!admitted || use == null) {
                    throw new IllegalStateException("generation use was not admitted");
                }
                return use.generationToken;
            }

            @Override
            public void close() {
                if (!closed && admitted) {
                    closed = true;
                    release(use);
                }
            }
        }
    }

    protected final <T> T generationUseOr(T unavailable, java.util.function.Supplier<T> action) {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            return generationUse.admitted() ? action.get() : unavailable;
        }
    }

    protected final <T> T requireGenerationUse(java.util.function.Supplier<T> action) {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            if (!generationUse.admitted()) {
                throw new IllegalStateException("App chain is not running or is stopping");
            }
            return action.get();
        }
    }

    protected final void generationUseOrNoop(Runnable action) {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            if (generationUse.admitted()) {
                action.run();
            }
        }
    }

    protected final void generationUseOrNoop(long expectedGenerationToken, Runnable action) {
        var generationUse = generationUseGate.tryAcquire(expectedGenerationToken);
        try (generationUse) {
            if (generationUse.admitted()) {
                action.run();
            }
        }
    }






    /** Build one outbound link per configured peer (shared where wired, else dedicated). */
    protected AppLedgerRuntime(AppChainConfig config, long protocolMagic, EventBus eventBus,
                              AppStateMachine stateMachine, String ledgerPath,
                              ClassLoader pluginClassLoader,
                              PluginProviderRegistry pluginProviders,
                              boolean ownsPluginProviders,
                              java.util.function.Function<String, SequencerMode> builtinSequencers,
                              Logger log) {
        this.builtinSequencers = Objects.requireNonNull(builtinSequencers, "builtinSequencers");
        this.pluginProviders = Objects.requireNonNull(pluginProviders, "pluginProviders");
        this.ownedPluginProviders = ownsPluginProviders
                ? (AutoCloseable) pluginProviders
                : null;
        try {
            this.config = Objects.requireNonNull(config, "config");
            AppLedgerOperatingProfile.from(config.pluginSettings()).validate(config);
            Set<String> normalizedMembers = AppChainConfigSemantics.validate(config);
            this.effectsSettings = EffectsSettings.from(config);
            this.consensusProfile = effectsSettings.consensusProfile(config);
            if (stateMachine != null) {
                Objects.requireNonNull(stateMachine.id(), "AppStateMachine.id returned null");
            }
            // ADR-071 D1, ADR-072 D3: the settings-only fold (the per-block entry's format on every chain), shared
            // with seal and join.
            StateCommitmentIdentity applicationStateIdentity = EffectiveStateIdentity.of(config.pluginSettings());
            AuthenticatedSnapshotSettings snapshotSettings =
                    AuthenticatedSnapshotSettings.from(config);
            StateCommitmentIdentity provisionalStateIdentity = snapshotSettings.enabled()
                    ? applicationStateIdentity.withApplicationProfile(snapshotSettings.identityDigest())
                    : applicationStateIdentity;
            AtomicReference<StateCommitmentIdentity> stateIdentityRef =
                    new AtomicReference<>(provisionalStateIdentity);
            this.storageTier = StorageTierSettings.from(config);
            this.mpfNodeCacheMaxBytes = MpfNodeCache.maxBytes(config.pluginSettings());
            AnchorPublicationConfig.from(config, protocolMagic, false); // fail fast on a malformed setting
            this.protocolMagic = protocolMagic;
            this.eventBus = eventBus;
            this.log = Objects.requireNonNull(log, "log");
            this.signer = SignerProviders.resolveFromRegistry(
                    config.signingKeyHex(), pluginProviders, log);
            this.configuredMembers = Set.copyOf(normalizedMembers);
            this.group = new MemberGroup(configuredMembers, config.threshold());
            this.observationSettings = ObservationSettings.from(config, group);
            this.seenMessageIds = new SeenMessageIds(SEEN_IDS_HARD_CAP);
            this.pool = new AppMsgPool(config.poolMaxMessages(), observationSettings.profile().maxTicksInPool());
            this.localSubmitLimit = localSubmitLimit(pool.capacity(),
                    parseLongSetting(LOCAL_SUBMIT_LIMIT_PERCENT_SETTING, DEFAULT_LOCAL_SUBMIT_LIMIT_PERCENT));
            this.resequenceMaxPerCommit = (int) Math.clamp(
                    parseLongSetting(RESEQUENCE_MAX_PER_COMMIT_SETTING, DEFAULT_RESEQUENCE_MAX_PER_COMMIT),
                    1, Integer.MAX_VALUE);
            // At most one hop per re-sequencing, so the alias chain a lookup follows stays within its bound.
            this.resequenceMaxAttempts = (int) Math.clamp(
                    parseLongSetting(RESEQUENCE_MAX_ATTEMPTS_SETTING, DEFAULT_RESEQUENCE_MAX_ATTEMPTS),
                    0, OwnPendingMessages.MAX_ALIAS_HOPS);
            this.ownPending = new OwnPendingMessages(pool.capacity(), resequenceMaxAttempts);
            AppStateMachineContext stateMachineContext =
                    new AppStateMachineContext() {
                                @Override public String chainId() { return config.chainId(); }
                                @Override public java.util.Map<String, String> settings() {
                                    return config.pluginSettings();
                                }
                                @Override
                                public Optional<AppStateMachineResolver> stateMachineResolver() {
                                    return Optional.of((id, childContext) -> resolveStateMachine(
                                            id, pluginProviders, childContext, log));
                                }
                                @Override
                                public Optional<AppChainConsensusProfile> consensusProfile() {
                                    return Optional.of(AppLedgerRuntime.this.consensusProfile);
                                }
                                @Override
                                public Optional<ObservationProfileV1> observationProfile() {
                                    return Optional.of(observationSettings.profile());
                                }
                                @Override
                                public java.util.OptionalLong anchorMaxIntervalMs() {
                                    return config.anchorMaxIntervalMs();
                                }
                                @Override
                                public Optional<AnchorPublicationSettings> anchorPublication() {
                                    // co-signing is known once L1 is wired: read it at call time (from init on)
                                    return Optional.of(AnchorPublicationConfig.from(config, protocolMagic,
                                            scriptCoSigning()));
                                }
                                @Override
                                public Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
                                    return Optional.of(stateIdentityRef.get());
                                }
                                @Override
                                public Optional<AuthenticatedMapValidatorResolver>
                                authenticatedMapValidatorResolver() {
                                    return Optional.of(
                                            new CatalogAuthenticatedMapValidatorResolver(
                                                    pluginProviders));
                                }
                                @Override
                                public Optional<AppChainMembershipView>
                                membershipView() {
                                    return Optional.of(height -> {
                                        MemberGroup.Epoch epoch = group.epochAt(height);
                                        return new AppChainMembershipEpoch(
                                                epoch.fromHeight(), new ArrayList<>(epoch.members()),
                                                epoch.threshold());
                                    });
                                }
                            };
            AppStateMachine resolvedStateMachine = stateMachine != null
                    ? stateMachine
                    : resolveStateMachine(config.stateMachineId(), pluginProviders,
                            stateMachineContext, log);
            AppStateMachine effectiveStateMachine = resolvedStateMachine;
            if (snapshotSettings.enabled()) {
                boolean l1ProofRequired = Boolean.parseBoolean(config.pluginSettings().getOrDefault(
                        StateCommitmentIdentity.L1_PROOF_REQUIRED_SETTING, "false"));
                var selected = snapshotSettings.select(
                        effectiveStateMachine.authenticatedSnapshotSeries(),
                        applicationStateIdentity.profile(), l1ProofRequired);
                StateCommitmentIdentity finalIdentity = applicationStateIdentity.withApplicationProfile(
                        snapshotSettings.capabilityIdentityDigest(selected));
                stateIdentityRef.set(finalIdentity);
                if (stateMachine == null && !Arrays.equals(
                        provisionalStateIdentity.digest(), finalIdentity.digest())) {
                    resolvedStateMachine = resolveStateMachine(config.stateMachineId(), pluginProviders,
                            stateMachineContext, log);
                    effectiveStateMachine = resolvedStateMachine;
                    var recreatedSelected = snapshotSettings.select(
                            effectiveStateMachine.authenticatedSnapshotSeries(),
                            applicationStateIdentity.profile(), l1ProofRequired);
                    if (!Arrays.equals(snapshotSettings.capabilityIdentityDigest(selected),
                            snapshotSettings.capabilityIdentityDigest(recreatedSelected))) {
                        throw new IllegalStateException("authenticated snapshot declarations changed "
                                + "while resolving the final application identity");
                    }
                }
                this.stateCommitmentIdentity = finalIdentity;
            } else {
                this.stateCommitmentIdentity = applicationStateIdentity;
            }
            requireGenesisDerivations();
            this.stateMachine = effectiveStateMachine;
            // ADR-071 D1: the framework's per-block entry subject joins the machine's own.
            List<ProofSubjectProvider> proofSubjectProviders = new ArrayList<>(
                    effectiveStateMachine.proofSubjectProviders());
            proofSubjectProviders.add(new FinalizedBlockMessagesProofSubjectProvider());
            this.proofSubjectRegistry = ProofSubjectRegistry.bind(FinalizedBlockMessagesProofSubjectProvider.declare(
                    effectiveStateMachine.capabilityManifest()), List.copyOf(proofSubjectProviders));
            this.ledgerPath = (ledgerPath != null
                    ? ledgerPath : AppChainStoragePaths.DEFAULT_STORAGE_PATH)
                    + "/" + config.chainId();
            this.l1ReadinessMaxLagBlocks = parseLongSetting("l1.delivery.readiness-max-lag-blocks", 100);

            if (!group.contains(signer.publicKeyHex())) {
                // A node whose key is in no member epoch follows the chain by certified catch-up: it never
                // proposes, votes or submits, and peers refuse its envelopes (a replay archive node, ADR-076 D9).
                // Governed bootstrap (008.3): a late-added member starts with the chain's ORIGINAL genesis list
                // (which predates it) and becomes a member via the derived governance epochs.
                log.warn("App-chain '{}': this node's key {} is not in the genesis member list (yano.app-chain."
                                + "members) — it follows the chain by certified catch-up and never proposes or "
                                + "votes{}. If this node is meant to be a member, its signing key or the member list "
                                + "is wrong", config.chainId(), signer.publicKeyHex(),
                        governedMode() ? " until chain-governed epochs include it" : "");
            }
            if (config.sequencingEnabled()) {
                // Fail fast on an unknown/misconfigured sequencer mode (008.2)
                this.sequencerMode = resolveSequencerMode();
            } else {
                this.sequencerMode = null;
            }
            createPeerLinks();
        } catch (Throwable constructionFailure) {
            Throwable outcome = constructionFailure;
            if (ownedPluginProviders != null) {
                try {
                    ownedPluginProviders.close();
                } catch (Throwable registryFailure) {
                    outcome = LifecycleFailures.merge(outcome, registryFailure);
                }
            }
            throw propagateLifecycleFailure(outcome,
                    "App-chain construction failed");
        }
    }


    /** Standalone runtime without Cardano services or SDK dependencies. */
    public AppLedgerRuntime(AppChainConfig config, long protocolMagic, EventBus eventBus,
                            AppStateMachine stateMachine, String ledgerPath,
                            PluginProviderRegistry providers, Logger log) {
        this(requireStandalone(config), protocolMagic, eventBus, stateMachine, ledgerPath,
                null, providers, false, id -> null, log);
    }

    protected static AppChainConfig requireStandalone(AppChainConfig config) {
        if (AppLedgerOperatingProfile.from(config.pluginSettings()) != AppLedgerOperatingProfile.STANDALONE) {
            throw new IllegalArgumentException("AppLedgerRuntime requires the standalone operating profile; "
                    + "use the optional Cardano runtime for Cardano-linked chains");
        }
        return config;
    }

    private final java.util.function.Function<String, SequencerMode>
            builtinSequencers;

    /** The node's parallel-execution pool (ADR-067 D11); serial unless the host selects one before {@link #start()}. */
    private volatile ParallelExecution parallelExecution = ParallelExecution.SERIAL;

    /**
     * Selects the node's parallel-execution pool. The host calls this before {@link #start()}; the pool is node-owned,
     * shared by every chain the node hosts, and closed by the host.
     */
    public void useParallelExecution(ParallelExecution parallel) {
        this.parallelExecution = Objects.requireNonNull(parallel, "parallel");
    }

    /** The node's parallel block executor (ADR-067 M2); {@code mode = off} unless the host selects one. */
    private volatile ParallelBlockExecution parallelBlockExecution = ParallelBlockExecution.OFF;

    /**
     * Selects the node's parallel block executor (ADR-067 M2). The host calls this before {@link #start()}; one
     * instance is shared by every chain the node hosts, so a divergence trips them all (D8).
     */
    public void useParallelBlockExecution(ParallelBlockExecution parallel) {
        this.parallelBlockExecution = Objects.requireNonNull(parallel, "parallel");
    }

    /**
     * ADR-067 D11/D14 counters: this chain's batch flushes and fallbacks, and the node-wide pool's helper tasks run by
     * a worker or rejected because none was idle. A node whose fallbacks grow with every block is visible here.
     */
    private Map<String, Object> parallelExecutionStatus() {
        ParallelExecution parallel = parallelExecution;
        AppLedgerStore store = ledger;
        long[] flushes = store != null ? store.parallelFlushCounts() : new long[2];
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("threads", parallel.threads());
        status.put("batchFlushes", flushes[0]);
        status.put("flushFallbacks", flushes[1]);
        AppChainEngine chainEngine = engine;
        ProposalAdmission admission = chainEngine != null ? chainEngine.proposalAdmission() : null;
        status.put("admissionPrePasses", admission != null ? admission.prePasses() : 0L);
        status.put("admissionPrePassFailures", admission != null ? admission.prePassFailures() : 0L);
        status.put("admissionReused", admission != null ? admission.reused() : 0L);
        status.put("workerTasks", parallel.workerTasks());
        status.put("rejectedTasks", parallel.rejectedTasks());
        ParallelBlockExecution executor = parallelBlockExecution;
        if (executor.enabled()) {
            status.put("executor", executor.status());
        }
        return status;
    }

    private void createPeerLinks() {
        AppPeerClient.CatchUpHandler catchUpHandler =
                config.sequencingEnabled() ? this::onCatchUpBlocks : null;
        SharedAppTransport currentShared = sharedTransport;
        for (AppChainConfig.AppPeer peer : config.peers()) {
            String endpointKey = SharedAppTransport.key(peer.host(), peer.port());
            if (currentShared != null && sharedEndpoints.contains(endpointKey)) {
                // Ride the node's L1 session to this peer (one connection per
                // peer pair); a dedicated dial is kept as automatic fallback.
                SharedAppPeerLink link = new SharedAppPeerLink(currentShared, endpointKey,
                        peer.toString(),
                        () -> new AppPeerClient(peer, protocolMagic, transportConfig(),
                                catchUpHandler, log),
                        log);
                link.wireCatchUpHandler(catchUpHandler);
                peerClients.add(link);
                log.info("App chain '{}' peer {} uses the SHARED L1 transport", config.chainId(), peer);
            } else {
                peerClients.add(new AppPeerClient(peer, protocolMagic, transportConfig(),
                        catchUpHandler, log, AppLedgerOperatingProfile.from(config.pluginSettings())
                                == AppLedgerOperatingProfile.STANDALONE));
            }
        }
    }

    /**
     * Use the shared L1-session transport for peers whose endpoint is in
     * {@code endpoints} (ADR 005 M1 unification). Must be called before
     * {@link #start()}. The constructor already built dedicated links (it runs
     * before this wiring can), so the links are REBUILT here — they are inert
     * until the first connect tick, which only happens after start().
     */
    void wireSharedTransport(SharedAppTransport transport, java.util.Set<String> endpoints) {
        this.sharedTransport = transport;
        this.sharedEndpoints = endpoints != null ? java.util.Set.copyOf(endpoints) : java.util.Set.of();
        for (AppPeerLink link : peerClients) {
            link.shutdown(); // pre-start: nothing connected; marks the link dead
        }
        peerClients.clear();
        createPeerLinks();
    }

    /** Chain-governed membership selected (ADR 008.3)? Default: static. */
    private boolean governedMode() {
        return GovernedMembership.selected(config.pluginSettings());
    }

    protected final long parseLongSetting(String key, long defaultValue) {
        String value = config.pluginSettings().get(key);
        return value != null && !value.isBlank() ? Long.parseLong(value.trim()) : defaultValue;
    }

    /**
     * Submit a membership governance command as this member (008.3). Internal
     * path — the public submit() rejects reserved {@code ~} topics. Callers
     * screen the command first; activation re-applies every guard rail.
     */
    String submitGovernance(String topic, byte[] commandBody) {
        if (!running.get())
            throw new IllegalStateException("App chain is not running");
        requireActiveMember();
        if (commandBody.length == 0 || commandBody.length > config.maxMessageBytes())
            throw new IllegalArgumentException("Governance command is outside the message limit");
        commandBody = commandBody.clone(); // the caller's array can no longer change the pooled message
        requireOwnEnvelopeProfile(topic, commandBody);
        OwnEnvelope sequenced = sequenceOwn(topic, commandBody, expiresAt(config.defaultTtlSeconds()), true);
        if (sequenced.added() == AppMsgPool.AddResult.FULL) {
            countDrop("pool_full");
            throw new PoolFullException("App-chain '" + config.chainId()
                    + "' pending pool is full — governance command not submitted");
        }
        AppMessage message = sequenced.message();
        record(message, ReceivedAppMessage.Source.LOCAL);
        log.info("Governance command submitted: id={}, chain={} — activates once {} distinct "
                + "member(s) submit the identical command", message.getMessageIdHex(),
                config.chainId(), group.threshold());
        return message.getMessageIdHex();
    }

    /**
     * Resolve the sequencer mode (ADR 008.2 §2.7): built-ins {@code fixed} /
     * {@code rotating}, then catalog-selected {@link SequencerModeProvider}
     * plugins. Selected by {@code sequencer.mode}; a bare
     * {@code sequencer.proposer} keeps meaning {@code fixed} (v1 compat).
     */
    private SequencerMode resolveSequencerMode() {
        Map<String, String> settings = new LinkedHashMap<>(config.pluginSettings());
        if (!config.proposerKeyHex().isEmpty()) {
            settings.putIfAbsent("sequencer.proposer", config.proposerKeyHex());
        }
        String modeId = config.sequencerModeId();
        if (modeId.isEmpty()) {
            throw new IllegalArgumentException("App-chain '" + config.chainId()
                    + "': sequencing requires sequencer.proposer (fixed) or sequencer.mode");
        }

        var context = new SequencerContext() {
            @Override public String chainId() { return config.chainId(); }
            @Override public String selfKeyHex() {
                return signer.publicKeyHex().toLowerCase(Locale.ROOT);
            }
            @Override public List<String> membersAt(long height) {
                List<String> sorted = new ArrayList<>(group.membersAt(height));
                java.util.Collections.sort(sorted);
                return sorted;
            }
            @Override public long currentL1Slot() {
                if (AppLedgerOperatingProfile.from(config.pluginSettings()) == AppLedgerOperatingProfile.STANDALONE) {
                    throw new UnsupportedOperationException("Sequencer L1 slot clock requires Cardano L1; "
                            + "it is unavailable in standalone-v1");
                }
                AppChainEngine.L1Ref tip = l1TipPoint();
                return tip != null ? tip.slot() : 0L;
            }
            @Override public Map<String, String> settings() { return settings; }
        };

        SequencerMode mode;
        if (FixedSequencerMode.ID.equals(modeId)) {
            mode = new FixedSequencerMode();
        } else if ((mode = builtinSequencers.apply(modeId)) != null) {
            // Optional built-ins use a constructor-supplied resolver, never subclass state.
        } else {
            SequencerModeProvider provider = pluginProviders.find(
                    SequencerModeProvider.class, modeId).orElse(null);
            if (provider == null) {
                throw new PluginActivationException("App-chain '" + config.chainId()
                        + "': configured plugin sequencer mode '" + modeId
                        + "' is not selected (built-ins: fixed, rotating; selected custom modes: "
                        + pluginProviders.names(SequencerModeProvider.class) + ")", null);
            }
            try {
                mode = Objects.requireNonNull(provider.create(context),
                        "SequencerModeProvider.create returned null");
                String productId = Objects.requireNonNull(
                        mode.id(), "SequencerMode.id returned null");
                if (!modeId.equals(productId)) {
                    throw new IllegalStateException("SequencerModeProvider '" + modeId
                            + "' returned product id '" + productId + "'");
                }
                mode = stableSequencerIdentity(mode, modeId);
                mode.init(context);
                return mode;
            } catch (RuntimeException failure) {
                throw pluginActivationFailure("sequencer mode '" + modeId + "'", failure);
            }
        }
        mode.init(context);
        return mode;
    }

    /**
     * Resolve a state machine by id: built-ins first, then
     * catalog-selected {@link AppStateMachineProvider} implementations.
     */
    private static AppStateMachine resolveStateMachine(String id,
                                                       PluginProviderRegistry pluginProviders,
                                                       AppStateMachineContext ctx,
                                                       Logger log) {
        if (OrderedLogStateMachine.ID.equals(id)) {
            return new OrderedLogStateMachine();
        }
        AppStateMachineProvider provider = pluginProviders.find(
                AppStateMachineProvider.class, id).orElse(null);
        if (provider != null) {
            log.info("App-chain state machine '{}' loaded via provider {}",
                    id, provider.getClass().getName());
            try {
                AppStateMachine machine = Objects.requireNonNull(provider.create(ctx),
                        "AppStateMachineProvider.create returned null");
                String productId = Objects.requireNonNull(
                        machine.id(), "AppStateMachine.id returned null");
                if (!id.equals(productId)) {
                    throw new IllegalStateException("AppStateMachineProvider '" + id
                            + "' returned product id '" + productId + "'");
                }
                return startupMarkedStateMachine(machine, id);
            } catch (RuntimeException failure) {
                throw pluginActivationFailure("state machine '" + id + "'", failure);
            }
        }
        List<String> available = new ArrayList<>();
        available.add(OrderedLogStateMachine.ID);
        available.addAll(pluginProviders.names(AppStateMachineProvider.class));
        throw new PluginActivationException("Configured plugin app-chain state machine '" + id
                + "' is not selected (available: " + available + ")", null);
    }

    static AppStateMachine startupMarkedStateMachine(AppStateMachine delegate, String id) {
        return new AppStateMachine() {
            @Override
            public Optional<TransitionKernel<?, ?>> transitionKernel() {
                return delegate.transitionKernel();
            }

            @Override
            public String id() {
                return id;
            }

            @Override
            public void init(AppStateReader state, AppChainInfo info) {
                try {
                    delegate.init(state, info);
                } catch (RuntimeException failure) {
                    throw pluginActivationFailure("state machine '" + id + "'", failure);
                }
            }

            @Override
            public AdmissionResult validate(AppMessage message) {
                return delegate.validate(message);
            }

            @Override
            public AdmissionResult validateForBlock(
                    AppMessage message,
                    long candidateHeight,
                    AppStateReader committedState
            ) {
                return delegate.validateForBlock(message, candidateHeight, committedState);
            }

            @Override
            public AdmissionResult validatePrivilegedSystemSubmission(String topic, byte[] body) {
                return delegate.validatePrivilegedSystemSubmission(topic, body);
            }

            @Override
            public Map<String, Object> operationalStatus() {
                return delegate.operationalStatus();
            }

            @Override
            public OptionalLong proofRetentionFloor(AppStateReader committedState) {
                return delegate.proofRetentionFloor(committedState);
            }

            @Override
            public AdmissionResult validateForBlock(AppMessage message,
                    AdmissionContext context) {
                return delegate.validateForBlock(message, context);
            }

            @Override
            public List<DisclosureRule> publicStatePrefixes() {
                return delegate.publicStatePrefixes();
            }

            @Override
            public OptionalLong publicationCheckpointIntervalBlocks() {
                return delegate.publicationCheckpointIntervalBlocks();
            }

            @Override
            public OptionalLong anchorTargetHint(AppStateReader committedState, AppStateReader anchoredState,
                                                 long anchoredHeight) {
                return delegate.anchorTargetHint(committedState, anchoredState, anchoredHeight);
            }

            @Override
            public boolean retainsCustody() {
                return delegate.retainsCustody();
            }

            @Override
            public int requiredEffectsPerBlock() {
                return delegate.requiredEffectsPerBlock();
            }

            @Override
            public AppCapabilityManifest capabilityManifest() {
                return delegate.capabilityManifest();
            }

            /** ADR-067 M3: the machine's parallel-executor opt-in and commit-only prefixes reach the engine. */
            @Override
            public ParallelExecutionSupport parallelExecution() {
                return delegate.parallelExecution();
            }

            @Override
            public List<ProofSubjectProvider>
            proofSubjectProviders() {
                return delegate.proofSubjectProviders();
            }

            @Override
            public List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
                return delegate.authenticatedSnapshotSeries();
            }

            @Override
            public List<AuthenticatedSnapshotSourceCommitmentV1>
                    authenticatedSnapshotSourceCommitments() {
                return delegate.authenticatedSnapshotSourceCommitments();
            }

            @Override
            public void apply(
                    AppBlockExecutionContext context,
                    AppStateWriter writer,
                    AppEffectEmitter effects
            ) {
                delegate.apply(context, writer, effects);
            }

            @Override
            public void onEffectResult(
                    AppBlockExecutionContext context,
                    EffectResult result,
                    AppStateWriter writer,
                    AppEffectEmitter effects
            ) {
                delegate.onEffectResult(context, result, writer, effects);
            }

            @Override
            public byte[] query(String path, byte[] params, AppQueryContext state) {
                return delegate.query(path, params, state);
            }

            @Override
            public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                              AppEffectEmitter effects, AppObservationEmitter observations) {
                delegate.apply(context, writer, effects, observations);
            }

            @Override
            public void onEffectResult(AppBlockExecutionContext context, EffectResult result,
                                       AppStateWriter writer, AppEffectEmitter effects,
                                       AppObservationEmitter observations) {
                delegate.onEffectResult(context, result, writer, effects, observations);
            }

            @Override
            public void onObservationResult(AppBlockExecutionContext context, ObservationResult result,
                                            AppStateWriter writer, AppEffectEmitter effects,
                                            AppObservationEmitter observations) {
                delegate.onObservationResult(context, result, writer, effects, observations);
            }
        };
    }

    private static SequencerMode
    stableSequencerIdentity(
            SequencerMode delegate,
            String id
    ) {
        return new SequencerMode() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public void init(
                    SequencerContext context) {
                delegate.init(context);
            }

            @Override
            public boolean shouldProposeNow(long height) {
                return delegate.shouldProposeNow(height);
            }

            @Override
            public SequencerMode.ProposalEligibility
            checkProposal(byte[] proposerKey, long height) {
                return delegate.checkProposal(proposerKey, height);
            }

            @Override
            public Map<String, Object> status() {
                return delegate.status();
            }
        };
    }

    private static PluginActivationException pluginActivationFailure(
            String component,
            Throwable failure
    ) {
        if (failure instanceof PluginActivationException activationFailure) {
            return activationFailure;
        }
        return new PluginActivationException(
                "Configured plugin " + component + " failed to activate", failure);
    }

    private static Set<String> normalizeMemberKeys(Set<String> keys) {
        return AppChainConfigSemantics.normalizeMemberKeys(keys);
    }

    /**
     * Transport frame limit: a consensus proposal carries a whole block, so the
     * transport must accept messages up to {@code block.max-bytes} plus a small
     * envelope margin (single source of truth with the engine's block-bytes cap;
     * block-bytes fix). Ordinary user messages stay capped at
     * {@code maxMessageBytes} by the submit() gate and the follower's
     * per-message verify, so relaxing the frame limit only benefits proposals.
     */
    private static final int TRANSPORT_ENVELOPE_MARGIN = 65536;

    /** Transport config shared by inbound (server) and outbound (client) agents. */
    private AppMsgSubmissionConfig transportConfig() {
        // ADR-068 D7: until a cutover's legacy height finalizes, its re-proposal body may reach P + R(n) + 64.
        long limit = Math.max(config.blockMaxBytes() + TRANSPORT_ENVELOPE_MARGIN, legacyReproposeBound());
        int maxSize = (int) Math.min(Integer.MAX_VALUE, Math.max(config.maxMessageBytes(), limit));
        return AppGossipTransport.sized(config)
                .chainIds(Set.of(config.chainId()))
                .maxMessageSize(maxSize)
                .maxTtlSeconds(config.maxTtlSeconds())
                .validator(AppGossipTransport.parallel(this::verifyEnvelope))
                .build();
    }

    /**
     * Envelope authentication: Ed25519 signature by a registered group member.
     * Structural checks (id recompute, size, TTL, chain) already ran in the agent.
     */
    AppMsgValidator.Result verifyEnvelope(AppMessage message) {
        String topic = message == null ? null : message.getTopic();
        if (message == null || message.getVersion() != AppMessage.ENVELOPE_VERSION
                || !config.chainId().equals(message.getChainId())
                || message.getMessageId() == null || message.getMessageId().length != 32
                || !validTopic(topic)
                || message.getSender() == null || message.getSender().length != 32
                || message.getSenderSeq() < 0 || message.getExpiresAt() < 0
                || (ObservationTopics.isReserved(topic) && message.getSenderSeq() == 0)
                || !validEnvelopeBodyProfile(topic, message.getBody())
                || message.getAuthProof() == null
                || message.getAuthProof().length != AppChainConfig.ED25519_SIGNATURE_BYTES
                || !message.hasValidMessageId()) {
            countDrop("bad_profile");
            return AppMsgValidator.Result.reject("invalid app-message v1 profile");
        }
        if (message.getAuthScheme() != AuthScheme.ED25519.getValue()) {
            countDrop("bad_auth");
            return AppMsgValidator.Result.reject("unsupported auth scheme: " + message.getAuthScheme());
        }
        String expiryRefusal = expiryRefusal(message);
        if (expiryRefusal != null) {
            countDrop("bad_expiry");
            return AppMsgValidator.Result.reject(expiryRefusal);
        }

        byte[] sender = message.getSender();
        if (sender == null || sender.length != 32) {
            countDrop("bad_auth");
            return AppMsgValidator.Result.reject("invalid sender key length");
        }

        String senderHex = HexUtil.encodeHexString(sender).toLowerCase(Locale.ROOT);
        // Members now or in a scheduled epoch: a joiner's early message stays
        // pooled until it can be included, and a member scheduled for removal
        // keeps voting until it leaves. Engine checks membership per height.
        if (!group.containsFrom(senderHex, tipHeight() + 1)) {
            countDrop("not_member");
            return AppMsgValidator.Result.reject("sender not in app-chain member list: " + senderHex);
        }

        byte[] proof = message.getAuthProof();
        if (proof == null || proof.length == 0) {
            countDrop("bad_auth");
            return AppMsgValidator.Result.reject("missing signature");
        }

        if (!AppMessageSigner.verifyEnvelope(message)) {
            countDrop("bad_auth");
            return AppMsgValidator.Result.reject("signature verification failed");
        }

        return AppMsgValidator.Result.accept();
    }

    /**
     * ADR-071 D5 at ingress, so a sender learns at submission what E1 would refuse in a block: {@code expiresAt = 0}
     * on a non-durable topic, and a block-bound envelope that expires before the committed tip's time (every later
     * block is stamped no earlier). Null when neither applies.
     */
    private String expiryRefusal(AppMessage message) {
        String topic = message.getTopic();
        if (EnvelopeExpiry.durable(topic)) {
            return null;
        }
        if (message.getExpiresAt() == 0) {
            return "expiresAt 0 is refused on a non-durable topic";
        }
        if (!AppChainSystemTopics.isDiffusionOnly(topic) && message.getExpiresAt() < committedTipSeconds()) {
            return "envelope expired before the chain tip's time";
        }
        return null;
    }

    /** The committed tip's timestamp in whole seconds, read under the generation lease; 0 when not running. */
    private long committedTipSeconds() {
        return generationUseOr(0L, this::committedTipSecondsWithinGeneration);
    }

    /** {@link #committedTipSeconds()} for a caller already inside the generation; 0 without a ledger. */
    private long committedTipSecondsWithinGeneration() {
        AppLedgerStore currentLedger = ledger;
        return currentLedger != null ? EnvelopeExpiry.blockSeconds(currentLedger.tipTimestamp()) : 0L;
    }

    protected final boolean validEnvelopeBodyProfile(String topic, byte[] body) {
        if (body == null) {
            return false;
        }
        if (ObservationTopics.isReserved(topic) && (!observationSettings.profile().enabled() || body.length == 0)) {
            return false;
        }
        if (ObservationTopics.TICK.equals(topic)) {
            try {
                ObservationTick.decode(body);
            } catch (IllegalArgumentException malformed) {
                return false;
            }
        }
        long bodyLimit = switch (topic == null ? "" : topic) {
            // ADR-070 D2: a compact proposal is never larger than its block; a need-full request is three fields.
            case ConsensusCodec.TOPIC_PROPOSE, ConsensusCodec.TOPIC_PROPOSE_COMPACT -> config.proposalMaxBytes();
            case ConsensusCodec.TOPIC_NEED_FULL -> CompactProposalCodec.MAX_NEED_FULL_BYTES;
            // ADR-068 D11: a re-proposal is the origin block (at most P) plus its NewView and framing, within P + 64
            // because fresh blocks leave the NewView reserve.
            case ConsensusCodec.TOPIC_REPROPOSE -> Math.max(
                    config.proposalMaxBytes() + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES,
                    legacyReproposeBound());
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.MAX_VOTE_BYTES;
            case ConsensusCodec.TOPIC_PREPARED -> CertifiedConsensusCodec.MAX_QC_BYTES;
            case ConsensusCodec.TOPIC_TIMEOUT -> CertifiedConsensusCodec.MAX_TIMEOUT_BYTES;
            case ConsensusCodec.TOPIC_NEW_VIEW -> CertifiedConsensusCodec.MAX_NEW_VIEW_BYTES;
            case ConsensusCodec.TOPIC_CERT -> ConsensusCodec.MAX_CERT_NOTICE_BYTES;
            case ObservationTopics.REPORT -> observationSettings.profile().enabled()
                    ? observationSettings.profile().maxReportBytes() : 0;
            case ObservationTopics.CERTIFICATE, ObservationTopics.RESULT ->
                    observationSettings.profile().enabled()
                            ? observationSettings.profile().maxCertificateBytes() : 0;
            case ObservationTopics.TICK -> observationSettings.profile().logicalTimeVersion() == 2
                    ? ObservationTick.MAX_ENCODED_BYTES : 0;
            default -> config.maxMessageBytes();
        };
        return body.length <= bodyLimit;
    }

    /**
     * Wire node-level L1 access (tx submission for anchoring, UTXO queries for
     * anchor input selection). Called by the runtime before start; optional —
     * without it, anchoring is unavailable even when configured.
     */










    /**
     * Server-side agent factory for inbound peer sessions; install into the
     * NodeServer via {@code ServeSubsystem.enableAppLayer(...)}.
     */
    public List<AgentFactory> serverAgentFactories() {
        AgentFactory gossipFactory = () -> {
            AppMsgSubmissionServerAgent serverAgent = new AppMsgSubmissionServerAgent(transportConfig());
            serverAgent.addListener(new AppMsgSubmissionListener() {
                @Override
                public void handleReplyMessages(MsgReplyMessages reply) {
                    onInboundMessages(reply.getMessages());
                }
            });
            return serverAgent;
        };
        if (!config.sequencingEnabled()) {
            return List.of(gossipFactory);
        }
        AgentFactory catchUpFactory = () ->
                new com.bloxbean.cardano.yaci.core.protocol.appchainsync.AppChainSyncServerAgent(
                        this::catchUpRange);
        return List.of(gossipFactory, catchUpFactory);
    }

    com.bloxbean.cardano.yaci.core.protocol.appchainsync.AppChainSyncServerAgent
            .BlockRangeProvider.Range catchUpRange(String chainId, long fromHeight, long toHeight) {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            AppLedgerStore currentLedger = ledger;
            if (!generationUse.admitted() || currentLedger == null
                    || !config.chainId().equals(chainId)) {
                return new com.bloxbean.cardano.yaci.core.protocol.appchainsync
                        .AppChainSyncServerAgent.BlockRangeProvider.Range(List.of(), 0);
            }
            return new com.bloxbean.cardano.yaci.core.protocol.appchainsync
                    .AppChainSyncServerAgent.BlockRangeProvider.Range(
                    currentLedger.blockBytesRange(fromHeight, toHeight),
                    currentLedger.tipHeight());
        }
    }

    /** Test seam for retention policy without leaking a ledger past its generation lease. */
    /** Tests only (ADR-070): inbound ordinary messages {@code which} selects are dropped before the pool. */
    protected final void dropInboundForTesting(java.util.function.Predicate<AppMessage> which) {
        droppedInboundForTesting = which;
    }

    /** Tests only (ADR-070): inbound consensus messages on {@code topics} no longer reach this node's engine. */
    protected final void withholdConsensusForTesting(Set<String> topics) {
        Set<String> withheld = Set.copyOf(topics);
        withheldConsensusForTesting = message -> withheld.contains(message.getTopic());
    }

    int pruneBodiesBelowForTesting(long horizon) {
        return requireGenerationUse(() -> {
            AppLedgerStore currentLedger = ledger;
            if (currentLedger == null) {
                throw new IllegalStateException("App chain has no ledger (sequencing disabled)");
            }
            return currentLedger.pruneBodiesBelow(cutoverPruningCap(horizon));
        });
    }

    /** Test seam: the pending pool in the order a proposer would select it (oldest first). */
    List<AppMessage> pendingMessagesForTesting() {
        return pool.drainCandidates(Integer.MAX_VALUE, Long.MAX_VALUE, message -> true);
    }

    /** Test seam: the pending pool itself (its floor cache, I1.2c). */
    AppMsgPool poolForTesting() {
        return pool;
    }

    /** Test seam: this node's own accepted messages, aliases and tombstones (I1.2b). */
    OwnPendingMessages ownPendingForTesting() {
        return ownPending;
    }

    AppChainConfig chainConfig() {
        return config;
    }

    /** Transport config for this chain (manager builds shared multi-chain agents). */
    AppMsgSubmissionConfig chainTransportConfig() {
        return transportConfig();
    }

    /** Catch-up replies from a peer (protocol 103). */
    private void onCatchUpBlocks(String peerId, List<byte[]> blocks, long serverTipHeight) {
        generationUseOrNoop(() -> onCatchUpBlocksWithinGeneration(peerId, blocks, serverTipHeight));
    }

    private void onCatchUpBlocksWithinGeneration(
            String peerId, List<byte[]> blocks, long serverTipHeight) {
        // The request this reply answers: its completion clears only that one, not a newer request sent meanwhile or
        // one to another peer.
        long request = catchUpSelection.inFlight(peerId);
        bestPeerTip = Math.max(bestPeerTip, serverTipHeight);
        lastCatchUpReply = new CatchUpReply(peerId, blocks.size());
        if (blocks.isEmpty()) {
            emptyCatchUpReplies.incrementAndGet();
        }
        AppChainEngine currentEngine = engine;
        if (currentEngine == null || blocks.isEmpty()) {
            catchUpSelection.replied(request);
            return;
        }
        log.info("Catch-up: received {} block(s) from {} (peer tip: {})",
                blocks.size(), peerId, serverTipHeight);
        // Pipelined: once the batch is applied, the next request may go; if it moved the tip and the peer is still
        // ahead, ask for the next range at once instead of at the next tick. One request is in flight at a time.
        currentEngine.replayCertifiedBlocks(blocks).whenComplete((batch, failure) -> {
            catchUpSelection.replied(request);
            if (failure == null && batch.applied() > 0 && serverTipHeight > currentEngine.tipHeight()) {
                requestCatchUpNow();
            }
        });
    }

    private void requestCatchUpNow() {
        ScheduledExecutorService exec = scheduler;
        if (exec == null) {
            return;
        }
        try {
            exec.execute(this::catchUpTick);
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            // The runtime is stopping.
        }
    }

    /** Catch-up replies, for status: the last replying peer, its block count, and how many replies held nothing. */
    private volatile CatchUpReply lastCatchUpReply = new CatchUpReply("", 0);
    private final java.util.concurrent.atomic.AtomicLong emptyCatchUpReplies =
            new java.util.concurrent.atomic.AtomicLong();

    /** One catch-up reply: the peer and how many blocks it held. Read and written as one value. */
    record CatchUpReply(String peer, int blocks) {
    }

    private final CatchUpSelection catchUpSelection = new CatchUpSelection();

    /**
     * Which peer the catch-up tick asks. One in-flight catch-up request at a time: none is sent until the last one
     * was answered, or {@link #REPLY_WAIT_MS} passed without an answer. When the last request did not move the tip
     * (its peer had nothing to serve, or is behind), start from the next peer, so one connected peer that cannot
     * serve never holds catch-up up. Requests are made on the runtime's scheduler thread; replies arrive on a
     * transport thread.
     */
    static final class CatchUpSelection {
        /** How long an unanswered request holds the next one back. */
        static final long REPLY_WAIT_MS = 10_000;
        private final java.util.function.LongSupplier clock;
        private int startPeer;
        private long lastRequestTip = -1;
        private long inFlightSince = -1;
        /** The id of the last request sent; ids start at 1. */
        private long lastRequest;
        /** The peer the last request went to. */
        private String lastRequestPeer;

        CatchUpSelection() {
            this(() -> System.nanoTime() / 1_000_000); // monotonic: a wall-clock step never holds a request back
        }

        CatchUpSelection(java.util.function.LongSupplier clock) {
            this.clock = clock;
        }

        /** The id of the request in flight to {@code peerId}, or -1 when none is (a late reply from another peer). */
        synchronized long inFlight(String peerId) {
            return inFlightSince >= 0 && lastRequestPeer.equals(peerId) ? lastRequest : -1;
        }

        /**
         * The reply to request {@code request} (from {@link #inFlight(String)} when it arrived) was handled: the next request
         * may go, unless a newer one was sent meanwhile (the reply wait passed), which stays in flight.
         */
        synchronized void replied(long request) {
            if (request == lastRequest) {
                inFlightSince = -1;
            }
        }

        /** Ask one connected peer for the heights above {@code tip}; returns the peer asked, or null. */
        synchronized AppPeerLink request(List<AppPeerLink> links, long tip, String chainId) {
            long now = clock.getAsLong();
            if (links.isEmpty() || inFlightSince >= 0 && now - inFlightSince < REPLY_WAIT_MS) {
                return null;
            }
            if (tip == lastRequestTip) {
                startPeer = (startPeer + 1) % links.size();
            }
            lastRequestTip = tip;
            for (int offset = 0; offset < links.size(); offset++) {
                int index = (startPeer + offset) % links.size();
                AppPeerLink peerClient = links.get(index);
                if (peerClient.isConnected() && peerClient.requestCatchUp(chainId, tip + 1, tip + 50)) {
                    startPeer = index;
                    inFlightSince = now;
                    lastRequest++;
                    lastRequestPeer = peerClient.peerId();
                    return peerClient;
                }
            }
            return null;
        }
    }

    private void catchUpTick() {
        generationUseOrNoop(this::catchUpTickWithinGeneration);
    }

    private void catchUpTickWithinGeneration() {
        AppChainEngine currentEngine = engine;
        if (!running.get() || currentEngine == null) {
            return;
        }
        long tip = currentEngine.tipHeight();
        catchUpSelection.request(List.copyOf(peerClients), tip, config.chainId());
        // Stall detection: a peer is ahead but we've made no progress in a while
        long now = System.currentTimeMillis();
        if (bestPeerTip > tip && now - lastProgressAt > STALL_WINDOW_MS
                && now - lastStallEventAt > STALL_WINDOW_MS) {
            lastStallEventAt = now;
            log.warn("App chain '{}' appears stalled: local tip {}, best peer tip {}",
                    config.chainId(), tip, bestPeerTip);
            if (eventBus != null) {
                try {
                    eventBus.publish(new AppChainStalledEvent(
                                    config.chainId(), tip, bestPeerTip),
                            EventMetadata.builder().build(), PublishOptions.builder().build());
                } catch (Exception e) {
                    log.warn("Failed to publish AppChainStalledEvent (errorType={})",
                            e.getClass().getName());
                }
            }
        }
    }

    /** Verified messages arriving from a peer: dedup, route, relay. */
    void onInboundMessages(List<AppMessage> messages) {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            if (generationUse.admitted()) {
                onInboundMessagesWithinGeneration(messages);
                return;
            }
        }

        // A NodeServer may accept protocol-100 traffic before start() has
        // activated this subsystem's resource generation. Keep only bounded
        // consensus traffic across that lifecycle gap; ordinary application
        // messages still require an active generation. The engine validates
        // height, membership, signatures and expiry when start drains this
        // queue, so stale traffic cannot become a finalized round.
        queueEarlyConsensus(messages);
        // Close the race with start() publishing RUNNING between the failed
        // admission above and this enqueue. If start already won, this caller
        // drains the queue itself; otherwise start drains it after publication.
        generationUseOrNoop(this::drainEarlyConsensus);
    }

    private void queueEarlyConsensus(List<AppMessage> messages) {
        for (AppMessage message : messages) {
            String topic = message.getTopic() != null ? message.getTopic() : "";
            if (!topic.startsWith(AppChainSystemTopics.CONSENSUS_DIFFUSION_PREFIX)
                    && !ObservationTopics.isDiffusionOnly(topic)) {
                continue;
            }
            if (!offerEarlyConsensus(message)) {
                return;
            }
        }
    }

    private void onInboundMessagesWithinGeneration(List<AppMessage> messages) {
        for (AppMessage message : messages) {
            String topic = message.getTopic() != null ? message.getTopic() : "";
            if (pooledOnArrival(topic)) {
                onInboundPooledMessage(message);
                continue;
            }
            boolean firstSighting =
                    seenMessageIds.markSeen(message.getMessageIdHex(), message.getExpiresAt());
            // Only ~consensus/* gets the engine fast-path; other system topics
            // (~governance/*) are SEQUENCED like ordinary messages (008.3)
            if (topic.startsWith(AppChainSystemTopics.CONSENSUS_DIFFUSION_PREFIX)) {
                // Consensus/system messages: relay only on first sighting (loop
                // control) but ALWAYS route — the engine is idempotent (round
                // guards, vote locks), and partial-round re-gossip (008.2) must
                // reach it even when the first copy raced engine wiring; wire
                // dedup once dropped such a proposal permanently.
                if (firstSighting) {
                    receivedCount.incrementAndGet();
                    relay(message);
                } else {
                    duplicateCount.incrementAndGet();
                }
                // Run-7: an echoed proposal the engine would discard (a finalized height, or the exact round it
                // tracks) is recognised from its header and not delivered, so the engine never validates its
                // messages. Relay above is unchanged.
                if (echoedProposal(message)) {
                    continue;
                }
                route(message, ReceivedAppMessage.Source.PEER);
                continue;
            }
            if (!firstSighting) {
                duplicateCount.incrementAndGet();
                continue;
            }
            receivedCount.incrementAndGet();
            // Generic reports and certificates have a dedicated durable
            // journal and are never admitted to the ordinary message pool.
            if (ObservationTopics.isDiffusionOnly(topic)) {
                relay(message);
                ObservationRuntime runtime = genericObservationRuntime;
                if (runtime != null) {
                    if (ObservationTopics.REPORT.equals(topic)) {
                        runtime.onReport(message.getBody());
                    } else {
                        runtime.onCertificate(message.getBody());
                    }
                }
                continue;
            }
            // ~anchor/* (008.4): diffusion-only co-signing traffic — relayed
            // but never pooled/sequenced; the leader re-diffuses each tick, so
            // first-sighting delivery is enough
            if (topic.startsWith(AppChainSystemTopics.ANCHOR_DIFFUSION_PREFIX)) {
                relay(message);
                acceptAnchorMessage(message);
                continue;
            }
            // ~bridge/* (ADR-UTXO-009): diffusion-only settlement co-signing
            // traffic — same contract as ~anchor/*: relayed, never
            // pooled/sequenced; first-sighting delivery to the registered
            // extension handler.
            if (topic.startsWith(AppChainSystemTopics.BRIDGE_DIFFUSION_PREFIX)) {
                relay(message);
                var handler = bridgeDiffusionHandler;
                if (handler != null) {
                    try {
                        handler.onBridgeMessage(message);
                    } catch (Throwable failure) {
                        LifecycleFailures.rethrowIfProcessFatal(failure);
                        log.warn("Bridge diffusion handler failed (errorType={})",
                                failure.getClass().getName());
                    }
                }
                continue;
            }
            // Every other topic was pooled above (pooledOnArrival).
        }
    }

    /**
     * Whether {@code message} is a {@code ~consensus/propose}, {@code ~consensus/repropose} or
     * {@code ~consensus/propose-compact} the engine would discard anyway, judged from its header against the engine's
     * published snapshot (ProposalEcho); counted by kind.
     */
    boolean echoedProposal(AppMessage message) {
        AppChainEngine currentEngine = engine;
        if (currentEngine == null) {
            return false;
        }
        ProposalEcho.Verdict verdict = ProposalEcho.judge(message.getTopic(), message.getBody(),
                currentEngine.echoSnapshot());
        if (verdict == ProposalEcho.Verdict.PASS) {
            return false;
        }
        countDrop(verdict == ProposalEcho.Verdict.FINALIZED ? "proposal_echo_finalized" : "proposal_echo_pending");
        return true;
    }

    /** Topics an inbound copy may be pooled for sequencing: all but consensus and diffusion-only traffic. */
    private static boolean pooledOnArrival(String topic) {
        return !topic.startsWith(AppChainSystemTopics.CONSENSUS_DIFFUSION_PREFIX)
                && !ObservationTopics.isDiffusionOnly(topic)
                && !topic.startsWith(AppChainSystemTopics.ANCHOR_DIFFUSION_PREFIX)
                && !topic.startsWith(AppChainSystemTopics.BRIDGE_DIFFUSION_PREFIX);
    }

    /**
     * Mark seen, pool and relay one inbound message that may be pooled, in first-sighting order per sender
     * (ADR 008.1.1, I1.2c): from {@link SeenMessageIds#markSeen} through the pool insert and the relay this runs
     * under the sender's stripe of {@link #inboundSenderOrder}. The duplicate pre-check and the topic-policy check
     * stay outside it; neither pools nor relays anything. The received event is published after the stripe is
     * released.
     */
    private void onInboundPooledMessage(AppMessage message) {
        if (droppedInboundForTesting.test(message)) {
            return;
        }
        String messageIdHex = message.getMessageIdHex();
        if (seenMessageIds.contains(messageIdHex)) {
            duplicateCount.incrementAndGet();
            return;
        }
        if (topicRefusedOnArrival(message)) {
            if (seenMessageIds.markSeen(messageIdHex, message.getExpiresAt())) {
                receivedCount.incrementAndGet();
                countDrop("topic_refused");
            } else {
                duplicateCount.incrementAndGet();
            }
            return;
        }
        // Ledger reads stay outside the stripe: the finalized-id index, and the sender's floor on a cache miss.
        AppLedgerStore currentLedger = ledger;
        if (currentLedger != null && currentLedger.finalizedId(message.getMessageId())) {
            if (seenMessageIds.markSeen(messageIdHex, message.getExpiresAt())) {
                receivedCount.incrementAndGet();
            }
            duplicateCount.incrementAndGet(); // already finalized in a block
            return;
        }
        long knownFloor = knownFloor(message, currentLedger);
        boolean pooled;
        ReentrantLock order = inboundSenderOrder[stripe(message.getSender(), inboundSenderOrder.length)];
        order.lock();
        try {
            if (!seenMessageIds.markSeen(messageIdHex, message.getExpiresAt())) {
                duplicateCount.incrementAndGet();
                return;
            }
            receivedCount.incrementAndGet();
            afterInboundSightingForTesting.accept(message);
            // A copy of a message an earlier full pool dropped is re-admitted but not relayed again: this node
            // relayed the first copy already (ADR-060 D5).
            boolean retry = seenMessageIds.consumeRetry(messageIdHex);
            pooled = admitToPool(message, knownFloor);
            if (!retry) {
                relay(message);
            }
        } finally {
            order.unlock();
        }
        if (pooled) {
            record(message, ReceivedAppMessage.Source.PEER);
        }
    }

    /**
     * The sender's finalized floor for an inbound copy, read before the sender stripe is taken (I1.2c): the pool's
     * cached ordinary-domain floor, or one ledger read that fills the cache. Results and ticks keep their own replay
     * domains and are read directly. 0 means no floor applies.
     */
    private long knownFloor(AppMessage message, AppLedgerStore currentLedger) {
        if (currentLedger == null || message.getSenderSeq() <= 0) {
            return 0;
        }
        if (!AppLedgerStore.ordinarySeqDomain(message.getTopic())) {
            return currentLedger.senderSeq(message);
        }
        OptionalLong cached = pool.cachedFloor(message.getSender());
        if (cached.isPresent()) {
            return cached.getAsLong();
        }
        long floor = currentLedger.senderSeq(message.getSender());
        pool.rememberFloor(message.getSender(), floor);
        return floor;
    }

    private static ReentrantLock[] newStripes(int count) {
        ReentrantLock[] stripes = new ReentrantLock[count];
        for (int index = 0; index < count; index++) {
            stripes[index] = new ReentrantLock();
        }
        return stripes;
    }

    static int stripe(byte[] sender, int stripes) {
        return Math.floorMod(Arrays.hashCode(sender), stripes);
    }

    /**
     * Consensus messages that arrived before the engine finished wiring
     * (peers connect to the server the moment it binds, while start() is
     * still opening the ledger) — drained into the engine at start. Without
     * this, a proposal delivered during the race is dropped, and nothing sends
     * it again until the locked-proposal re-gossip a round timeout later, so the
     * height would stall until then (008.2).
     */
    private static final int EARLY_CONSENSUS_LIMIT = 256;
    private final java.util.concurrent.ConcurrentLinkedQueue<AppMessage> earlyConsensus =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.Semaphore earlyConsensusSlots =
            new java.util.concurrent.Semaphore(EARLY_CONSENSUS_LIMIT);

    private boolean offerEarlyConsensus(AppMessage message) {
        if (!earlyConsensusSlots.tryAcquire()) {
            return false;
        }
        boolean added = false;
        try {
            added = earlyConsensus.add(message);
            return added;
        } finally {
            if (!added) {
                earlyConsensusSlots.release();
            }
        }
    }

    private AppMessage pollEarlyConsensus() {
        AppMessage message = earlyConsensus.poll();
        if (message != null) {
            earlyConsensusSlots.release();
        }
        return message;
    }

    private void drainEarlyConsensus() {
        AppChainEngine currentEngine = engine;
        if (currentEngine == null) {
            return;
        }
        AppMessage early;
        while ((early = pollEarlyConsensus()) != null) {
            // Re-enter the ordinary admitted path so first-sighting tracking,
            // counters and relay semantics stay identical to messages that
            // arrived after startup. Consensus duplicates are always routed.
            onInboundMessagesWithinGeneration(List.of(early));
        }
    }

    private void route(AppMessage message, ReceivedAppMessage.Source source) {
        String topic = message.getTopic() != null ? message.getTopic() : "";
        if (topic.startsWith(AppChainSystemTopics.CONSENSUS_DIFFUSION_PREFIX)) {
            if (withheldConsensusForTesting.test(message)) {
                return;
            }
            AppChainEngine currentEngine = engine;
            if (currentEngine != null) {
                currentEngine.onConsensusMessage(message);
            } else {
                offerEarlyConsensus(message);
            }
            return;
        }
        // ~governance/* and ordinary messages continue to the pool below —
        // governance commands are finalized chain transactions (008.3)
        // Ordinary app message: pool for sequencing + observability surface
        AppLedgerStore currentLedger = ledger;
        if (currentLedger != null && currentLedger.finalizedId(message.getMessageId())) {
            duplicateCount.incrementAndGet();
            return; // already finalized in a block
        }
        if (admitToPool(message, knownFloor(message, currentLedger))) {
            record(message, source);
        }
    }

    /**
     * Pool an inbound copy for sequencing; true when it was added. Counters record every other outcome. The floor
     * check and the insert are one step under the pool monitor (I1.2c), with no ledger read.
     */
    private boolean admitToPool(AppMessage message, long knownFloor) {
        AppMsgPool.AddResult added = pool.addAboveFloor(message, knownFloor);
        // Replay floor (I1.2): a seq at or below the sender's last finalized
        // seq is a replay — reject at admission (node-local, always on)
        if (added == AppMsgPool.AddResult.STALE) {
            countDrop("stale_seq");
            AppMessageLog.LOG.debug("App-chain '{}': stale sender-seq {} from {} — dropped",
                    config.chainId(), message.getSenderSeq(), message.getMessageIdHex());
            return false;
        }
        if (added == AppMsgPool.AddResult.FULL) {
            // Gossip is best-effort; the drop is surfaced via counters, not errors. Forget the sighting so a copy
            // relayed by another peer or re-offered after a reconnect is admitted once there is room (ADR-060 D5).
            seenMessageIds.forgetForRetry(message.getMessageIdHex(), message.getExpiresAt());
            countDrop("pool_full");
            AppMessageLog.LOG.debug("App-chain '{}' pool full ({}): dropped inbound message {}",
                    config.chainId(), pool.capacity(), message.getMessageIdHex());
            return false;
        }
        if (added == AppMsgPool.AddResult.DUPLICATE) {
            duplicateCount.incrementAndGet();
            return false;
        }
        return true;
    }

    private void relay(AppMessage message) {
        for (AppPeerLink peerClient : peerClients) {
            try {
                peerClient.enqueue(message);
            } catch (RuntimeException failure) {
                // Gossip is best-effort: one broken link must not keep the message from the others, nor turn
                // an already pooled local submission into an error reply.
                log.warn("App-chain '{}': enqueue to peer {} failed (errorType={})", config.chainId(),
                        peerClient.peerId(), failure.getClass().getName());
            }
        }
        if (!peerClients.isEmpty()) {
            relayedCount.incrementAndGet();
        }
    }

    private void record(AppMessage message, ReceivedAppMessage.Source source) {
        ReceivedAppMessage received = new ReceivedAppMessage(
                message.getMessageIdHex(),
                message.getChainId(),
                message.getTopic(),
                HexUtil.encodeHexString(message.getSender()),
                message.getSenderSeq(),
                message.getExpiresAt(),
                message.getBody().clone(), // listeners must not reach the pooled envelope's array
                System.currentTimeMillis(),
                source);
        recentMessages.addLast(received);
        while (recentMessages.size() > RECENT_MESSAGES_LIMIT) {
            recentMessages.pollFirst();
        }
        if (eventBus != null) {
            try {
                eventBus.publish(new AppMessageReceivedEvent(received),
                        EventMetadata.builder().build(), PublishOptions.builder().build());
            } catch (Exception e) {
                log.warn("Failed to publish AppMessageReceivedEvent (errorType={})",
                        e.getClass().getName());
            }
        }
    }


    /** The internal envelope profile every locally built message must meet. */
    private void requireOwnEnvelopeProfile(String topic, byte[] body) {
        if (!validTopic(topic) || !validEnvelopeBodyProfile(topic, body)) {
            throw new IllegalArgumentException(
                    "Internal app message is outside the v1 topic/body profile");
        }
    }

    /**
     * The expiry this node stamps on its own envelopes: {@code now + min(ttlSeconds, localTtlCapSeconds())}. Every
     * local producer (submissions, consensus, observations, anchors) stamps through here.
     */
    private long expiresAt(long ttlSeconds) {
        return stampingClock.getAsLong() / 1000 + Math.min(ttlSeconds, localTtlCapSeconds());
    }

    /** The clock {@link #expiresAt(long)} stamps from (replaceable in tests). */
    private volatile LongSupplier stampingClock = System::currentTimeMillis;

    void setStampingClockForTesting(LongSupplier clock) {
        this.stampingClock = clock != null ? clock : System::currentTimeMillis;
    }

    /**
     * ADR-071 D5: the longest TTL this node stamps, {@code max-ttl-seconds} less the profile's forward block-time
     * skew in whole seconds (rounded up), and at least 1 s. A peer whose clock trails ours by up to that skew, or a
     * block stamped up to that skew behind our clock, still finds the envelope within {@code max-ttl-seconds}.
     */
    long localTtlCapSeconds() {
        long skewSeconds = Math.ceilDiv(consensusProfile.blockMaxForwardSkewMs(), 1_000L);
        return Math.max(1L, config.maxTtlSeconds() - skewSeconds);
    }

    /**
     * ADR-071 D5: no internal producer emits {@code expiresAt = 0} (in the envelope format, "never expires") on a
     * non-durable topic, where E1 would make every block carrying it invalid.
     */
    static void requireExpiry(String topic, long expiresAt) {
        if (expiresAt == 0 && !EnvelopeExpiry.durable(topic)) {
            throw new IllegalArgumentException("expiresAt 0 is refused on non-durable topic " + topic);
        }
    }

    /** Sign an envelope with the given seq and expiry. Pure: it neither marks, pools nor diffuses. */
    private AppMessage signEnvelope(String topic, byte[] body, long seq, long expiresAt) {
        requireExpiry(topic, expiresAt);
        byte[] signedBody = AppMessage.signedBodyBytes(config.chainId(), topic,
                signer.publicKey(), seq, expiresAt, body);
        byte[] signature = signer.sign(signedBody);
        byte[] messageId = AppMessage.computeMessageId(config.chainId(), topic,
                signer.publicKey(), seq, expiresAt, body);
        return AppMessage.builder()
                .messageId(messageId)
                .chainId(config.chainId())
                .topic(topic)
                .sender(signer.publicKey())
                .senderSeq(seq)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(signature)
                .build();
    }

    /**
     * The envelope local admission judges before a seq is taken (ADR 008.1.1 I1.2a): the final chain, topic,
     * sender, expiry and body, with seq 0, the id computed over seq 0 and an all-zero signature. Admission
     * reads only those final fields, so the expensive check can run outside {@link #ownSequenceOrder}; the
     * proposer judges the signed envelope again before it is included.
     */
    private AppMessage provisionalEnvelope(String topic, byte[] body, long expiresAt) {
        requireExpiry(topic, expiresAt);
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(config.chainId(), topic, signer.publicKey(), 0L,
                        expiresAt, body))
                .chainId(config.chainId())
                .topic(topic)
                .sender(signer.publicKey())
                .senderSeq(0L)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(new byte[64])
                .build();
    }

    /** A locally sequenced envelope and its pool outcome ({@code null} when it was only diffused). */
    private record OwnEnvelope(AppMessage message, AppMsgPool.AddResult added) { }

    /**
     * Take the next own seq, sign, pool (when {@code pooled}) and relay in one section of
     * {@link #ownSequenceOrder} (I1.2a). A full pool leaves a seq gap and nothing pooled or relayed; gaps are
     * harmless because the floor only rises.
     */
    private OwnEnvelope sequenceOwn(String topic, byte[] body, long expiresAt, boolean pooled) {
        return sequenceOwn(topic, body, expiresAt, pooled, pool.capacity(), null, false);
    }

    /**
     * {@link #sequenceOwn(String, byte[], long, boolean)} with a pool limit (local submissions pass the soft limit,
     * I1.2b) and, when re-sequencing an orphan, the envelope it replaces: that envelope leaves the pool in the same
     * section, before the new one is pooled, so the two are never pooled together. A pooled message is tracked in
     * {@link #ownPending} until it is finalized or expires. A full tracker refuses only a local client submission
     * ({@code localSubmission}, answered 429); governance, privileged commands and effect results are then pooled
     * untracked and are not sequenced again.
     */
    private OwnEnvelope sequenceOwn(String topic, byte[] body, long expiresAt, boolean pooled, int poolLimit,
                                    AppMessage replaces, boolean localSubmission) {
        ownSequenceOrder.lock();
        try {
            if (pooled && !generationUseGate.liveForCurrentThread()) {
                // Admission ran while stop sealed this generation: its peer links may already be gone.
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "' is stopping or restarting; the message was not accepted — retry");
            }
            if (replaces != null && !ownPending.isPending(replaces.getMessageIdHex())) {
                return null; // drained, finalized or replaced meanwhile: nothing to sequence again
            }
            boolean trackable = pooled && ledger != null; // diffusion-only nodes track nothing
            boolean tracked = trackable && (replaces != null || ownPending.hasRoom());
            if (localSubmission && trackable && !tracked) {
                return new OwnEnvelope(null, AppMsgPool.AddResult.FULL); // never evict a tracked 202; no seq taken
            }
            // ADR-071 D5: E1 refuses this envelope in every block after the committed tip; nothing is pooled,
            // acknowledged or relayed, and no seq is taken.
            if (pooled && !EnvelopeExpiry.durable(topic) && !AppChainSystemTopics.isDiffusionOnly(topic)
                    && expiresAt < committedTipSecondsWithinGeneration()) {
                throw new IllegalStateException("App message would expire before the chain tip's time; it was not "
                        + "accepted — retry");
            }
            AppMessage message = signEnvelope(topic, body, nextOwnSeqLocked(), expiresAt);
            if (message.isExpired(System.currentTimeMillis() / 1000)) {
                throw new IllegalStateException("App message expired before it could be pooled "
                        + "(admission outlasted its TTL); it was not accepted — retry");
            }
            seenMessageIds.markSeen(message.getMessageIdHex(), expiresAt);
            if (replaces != null) {
                pool.remove(List.of(replaces));
            }
            AppMsgPool.AddResult added = pooled ? pool.add(message, poolLimit) : null;
            if (added == AppMsgPool.AddResult.ADDED && tracked) {
                ownPending.track(message, replaces);
            }
            if (added == null || added == AppMsgPool.AddResult.ADDED) {
                relay(message);
            }
            return new OwnEnvelope(message, added);
        } finally {
            ownSequenceOrder.unlock();
        }
    }

    /**
     * The next own seq; the caller holds {@link #ownSequenceOrder}. Crossing the reserved range first raises
     * and syncs the durable allocation mark, so a restart (even after the clock moved back) never reuses a seq
     * this node may have exposed. Nodes without a ledger keep the clock-seeded counter.
     */
    private long nextOwnSeqLocked() {
        long seq = senderSeq.incrementAndGet();
        if (seq > ownSeqReservedThrough) {
            long through = Math.addExact(seq, OWN_SEQ_RESERVATION - 1);
            AppLedgerStore currentLedger = ledger;
            if (currentLedger != null) {
                currentLedger.metaPutLongSync(ownSeqMarkKey(), through);
            }
            ownSeqReservedThrough = through;
        }
        return seq;
    }

    private String ownSeqMarkKey() {
        return "own_seq_mark_" + signer.publicKeyHex();
    }

    /**
     * Durable generic result envelope with the normal positive member sequence. Only the seq is taken under
     * {@link #ownSequenceOrder}: results and ticks are judged against their own replay domains
     * ({@link AppLedgerStore#senderSeqDomain}), and each has one producer thread (the engine's proposal for
     * results, the heartbeat for ticks), so their order against ordinary messages cannot strand anything.
     */
    private AppMessage buildDurableGenericObservationInput(String topic, byte[] body) {
        if ((!ObservationTopics.RESULT.equals(topic) && !ObservationTopics.TICK.equals(topic))
                || !validEnvelopeBodyProfile(topic, body)) {
            throw new IllegalArgumentException("Invalid generic observation result input");
        }
        long sequence;
        ownSequenceOrder.lock();
        try {
            sequence = nextOwnSeqLocked();
        } finally {
            ownSequenceOrder.unlock();
        }
        long expiresAt = Long.MAX_VALUE;
        byte[] signedBody = AppMessage.signedBodyBytes(config.chainId(), topic,
                signer.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(config.chainId(), topic,
                        signer.publicKey(), sequence, expiresAt, body))
                .chainId(config.chainId()).topic(topic).sender(signer.publicKey())
                .senderSeq(sequence).expiresAt(expiresAt).body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(signer.sign(signedBody)).build();
    }






    /**
     * Build, sign and diffuse an envelope (consensus/system topics). These are not pooled here, but they take
     * own seqs, and a diffused topic a peer does pool must reach each peer queue in seq order (I1.2a), so the
     * relay happens in the same ordered section. Observation diffusion has its own counter and no floor.
     */
    protected final AppMessage buildAndDiffuse(String topic, byte[] body, long ttlSeconds) {
        body = body.clone();
        requireOwnEnvelopeProfile(topic, body);
        if (ObservationTopics.isDiffusionOnly(topic)) {
            AppMessage message = observationDiffusionEnvelope(topic, body, ttlSeconds);
            relay(message);
            return message;
        }
        return sequenceOwn(topic, body, expiresAt(ttlSeconds), false).message();
    }

    private synchronized AppMessage observationDiffusionEnvelope(String topic, byte[] body, long ttlSeconds) {
        String key = topic + HexUtil.encodeHexString(
                ObservationHashes.digest(body));
        AppMessage cached = observationEnvelopeCache.get(key);
        if (cached != null && !cached.isExpired(System.currentTimeMillis() / 1000 + 1)) return cached;
        if (cached != null) {
            observationEnvelopeCache.remove(key);
            observationEnvelopeBytes -= cached.getBody().length + AppMsgPool.ENVELOPE_OVERHEAD_BYTES;
        }
        long expiresAt = expiresAt(ttlSeconds);
        AppMessage message = signEnvelope(topic, body, observationDiffusionSeq.incrementAndGet(), expiresAt);
        seenMessageIds.markSeen(message.getMessageIdHex(), expiresAt);
        observationEnvelopeCache.put(key, message);
        observationEnvelopeBytes += body.length + AppMsgPool.ENVELOPE_OVERHEAD_BYTES;
        while (observationEnvelopeCache.size() > 4096 || observationEnvelopeBytes > 16L * 1024 * 1024) {
            String oldest = observationEnvelopeCache.keySet().iterator().next();
            observationEnvelopeBytes -= observationEnvelopeCache.remove(oldest).getBody().length
                    + AppMsgPool.ENVELOPE_OVERHEAD_BYTES;
        }
        return message;
    }

    /** Is this node the proposer of the open height in the current view? */
    protected final boolean isScheduledProposer() {
        AppChainEngine currentEngine = engine;
        if (currentEngine == null) {
            return false;
        }
        return signer.publicKeyHex().equalsIgnoreCase(scheduledProposer(currentEngine.sequencerStatus()));
    }

    /**
     * The proposer of the open height in the current view: the engine's {@code leader} (ADR-073 D7), unless a custom
     * sequencer mode, which decides view 0 itself, names its own {@code currentProposer}.
     */
    private static String scheduledProposer(Map<String, Object> sequencer) {
        return String.valueOf(sequencer.getOrDefault("currentProposer", sequencer.get("leader")));
    }

    // ------------------------------------------------------------------
    // AppChainGateway
    // ------------------------------------------------------------------

    @Override
    public String chainId() {
        return config.chainId();
    }

    @Override
    public String submit(String topic, byte[] body) {
        return requireGenerationUse(() -> submitWithinGeneration(topic, body));
    }

    @Override
    public String submitObservationReport(byte[] body) {
        return requireGenerationUse(() -> {
            ObservationRuntime runtime = genericObservationRuntime;
            if (runtime == null || !group.containsAt(signer.publicKeyHex(), tipHeight() + 1)) {
                throw new IllegalStateException("An active member observation gateway is required");
            }
            return runtime.submitExternalReport(body);
        });
    }

    @Override
    public void wakeObservation(byte[] subscriptionId) {
        requireGenerationUse(() -> {
            ObservationRuntime runtime = genericObservationRuntime;
            if (runtime == null || !group.containsAt(signer.publicKeyHex(), tipHeight() + 1)) {
                throw new IllegalStateException("An active member observation gateway is required");
            }
            runtime.wake(subscriptionId);
            return null;
        });
    }

    @Override
    public String submitPrivilegedSystemMessage(String topic, byte[] body) {
        return requireGenerationUse(() -> submitPrivilegedSystemMessageWithinGeneration(topic, body));
    }

    @Override
    public void validatePrivilegedSystemMessage(String topic, byte[] body) {
        requireGenerationUse(() -> {
            validatePrivilegedSystemMessageWithinGeneration(topic, body);
            return null;
        });
    }

    @Override
    public Map<String, Object> stateMachineStatus() {
        return generationUseOr(Map.of(), () -> Map.copyOf(stateMachine.operationalStatus()));
    }

    private String submitPrivilegedSystemMessageWithinGeneration(String topic, byte[] body) {
        if (!running.get()) throw new IllegalStateException("App chain is not running");
        if (submissionsPaused.get()) throw new IllegalStateException("Submissions are paused (admin)");
        requireActiveMember();
        body = Objects.requireNonNull(body, "body").clone();
        validatePrivilegedSystemMessageWithinGeneration(topic, body);
        requireOwnEnvelopeProfile(topic, body);
        OwnEnvelope sequenced = sequenceOwn(topic, body, expiresAt(config.defaultTtlSeconds()), true);
        if (sequenced.added() == AppMsgPool.AddResult.FULL) {
            countDrop("pool_full");
            throw new PoolFullException("App-chain '" + config.chainId()
                    + "' pending pool is full — privileged command not submitted");
        }
        AppMessage message = sequenced.message();
        submittedCount.incrementAndGet();
        record(message, ReceivedAppMessage.Source.LOCAL);
        log.info("Privileged state-machine command submitted: id={}, chain={}, topic={}",
                message.getMessageIdHex(), config.chainId(), topic);
        return message.getMessageIdHex();
    }

    private void validatePrivilegedSystemMessageWithinGeneration(String topic, byte[] body) {
        Objects.requireNonNull(body, "body");
        if (topic == null || !topic.startsWith("~governance/") || !validTopic(topic)) {
            throw new IllegalArgumentException("Only state-machine governance topics are allowed");
        }
        if (body.length == 0 || body.length > config.maxMessageBytes()) {
            throw new IllegalArgumentException("Privileged command body is outside the message limit");
        }
        AppStateMachine.AdmissionResult result =
                stateMachine.validatePrivilegedSystemSubmission(topic, body.clone());
        if (result == null || !result.isAccepted()) {
            String reason = result != null && result.reason() != null
                    ? result.reason() : "State machine rejected privileged command";
            throw new IllegalArgumentException(reason);
        }
    }

    private String submitWithinGeneration(String topic, byte[] body) {
        if (!running.get())
            throw new IllegalStateException("App chain is not running");
        if (submissionsPaused.get())
            throw new IllegalStateException("Submissions are paused (admin)");
        Objects.requireNonNull(body, "body");
        body = body.clone(); // the caller's array can no longer change what is admitted, signed and pooled
        if (body.length == 0)
            throw new IllegalArgumentException("body must not be empty");
        if (body.length > config.maxMessageBytes())
            throw new IllegalArgumentException("body exceeds max message size ("
                    + body.length + " > " + config.maxMessageBytes() + ")");
        String effectiveTopic = topic != null ? topic : "";
        // ~topics/registry is the one user-submittable system topic: the framework verifies the
        // owner signatures inside the command, not the relaying member (ADR-039 D5).
        if (effectiveTopic.startsWith(SYSTEM_TOPIC_PREFIX) && !TopicCommandRules.TOPIC.equals(effectiveTopic))
            throw new IllegalArgumentException("Topics starting with '~' are reserved for the framework");
        if (!validTopic(effectiveTopic))
            throw new IllegalArgumentException("topic must be at most "
                    + AppChainConfig.MAX_TOPIC_BYTES + " valid UTF-8 bytes without NUL");
        requireActiveMember();

        // Admit locally BEFORE diffusing — a message this node cannot hold must
        // not be half-way into the network with an "accepted" id (ADR 008.1 I1.1).
        // Admission judges a provisional envelope, concurrently; the seq is taken
        // only afterwards, together with pooling and relaying (I1.2a).
        requireOwnEnvelopeProfile(effectiveTopic, body);
        requireBelowLocalSubmitLimit(); // cheap, before admission; the pool insert checks again exactly
        long expiresAt = expiresAt(config.defaultTtlSeconds());
        validateLocalSubmission(provisionalEnvelope(effectiveTopic, body, expiresAt));
        OwnEnvelope sequenced = sequenceOwn(effectiveTopic, body, expiresAt, true, localSubmitLimit, null, true);
        if (sequenced.added() == AppMsgPool.AddResult.FULL) {
            throw localSubmitLimitReached();
        }
        AppMessage message = sequenced.message();
        submittedCount.incrementAndGet();
        record(message, ReceivedAppMessage.Source.LOCAL);
        AppMessageLog.LOG.debug("App message submitted: id={}, chain={}, topic={}, seq={}",
                message.getMessageIdHex(), config.chainId(), effectiveTopic, message.getSenderSeq());
        return message.getMessageIdHex();
    }

    /**
     * Refuse a local submission while the pool holds {@link #localSubmitLimit} messages (I1.2b): the remaining room
     * is for relayed copies of other members' messages, so this node answers 429 before gossip has to drop them.
     */
    private void requireBelowLocalSubmitLimit() {
        if (pool.size() >= localSubmitLimit) {
            throw localSubmitLimitReached();
        }
    }

    private PoolFullException localSubmitLimitReached() {
        boolean soft = localSubmitLimit < pool.capacity();
        countDrop(soft ? "pool_soft_limit" : "pool_full");
        return new PoolFullException("App-chain '" + config.chainId() + "' pending pool is "
                + (soft ? "at its local submission limit (" + localSubmitLimit + " of " + pool.capacity()
                        + " messages)" : "full (" + pool.capacity() + " messages)")
                + " — retry later");
    }

    static int localSubmitLimit(int capacity, long percent) {
        long clamped = Math.clamp(percent, 1, 100);
        return (int) Math.max(1, Math.min(capacity, (capacity * clamped + 99) / 100));
    }

    /**
     * A sequencing node submits only as a member of the next block's epoch.
     * A joiner whose epoch is scheduled but not active, or a non-member, gets
     * a clear refusal (REST 503) rather than an id for a message no block can
     * include yet. Diffusion-only nodes keep their configured membership.
     */
    private void requireActiveMember() {
        long nextHeight = nextHeightOrNone(); // one read of the tip for both checks
        requireNotFollower(nextHeight);
        if (!config.sequencingEnabled() || nextHeight < 0) {
            return;
        }
        if (group.containsAt(signer.publicKeyHex(), nextHeight)) {
            return;
        }
        // requireNotFollower passed at this height, so this node's epoch is scheduled after it
        throw new IllegalStateException("This node is not an active member at height " + nextHeight + " yet: its "
                + "membership epoch is scheduled. Retry once status memberActiveForNextBlock is true");
    }

    /** The height after this node's tip, or -1 when it has no ledger. */
    private long nextHeightOrNone() {
        AppLedgerStore currentLedger = ledger;
        return currentLedger == null ? -1 : currentLedger.tipHeight() + 1;
    }

    private void requireNotFollower() {
        requireNotFollower(nextHeightOrNone());
    }

    /**
     * Refuses an operation that signs as a member on a follower: a node whose key is in no member epoch current at
     * {@code nextHeight} or scheduled after it (in the configured membership when there is no ledger, -1). A member
     * added by governance is refused the same way until this node has caught up to the block that schedules its epoch.
     */
    private void requireNotFollower(long nextHeight) {
        String self = signer.publicKeyHex();
        if (nextHeight >= 0 ? group.containsFrom(self, nextHeight) : group.contains(self)) {
            return;
        }
        throw new IllegalStateException("This node is not an active member of app-chain '" + config.chainId()
                + "'; it follows the chain and cannot submit, govern, cancel effects or sign snapshots");
    }

    /**
     * Check the next candidate against one coherent finalized height/root pair.
     * Historical root reads remain stable if another block commits meanwhile;
     * proposal selection must still revalidate against its actual predecessor.
     * The caller holds a generation lease for the complete callback lifetime.
     */
    private void validateLocalSubmission(AppMessage message) {
        // The supported diffusion-only mode has no ledger, candidate block, or
        // application execution. Do not invent a genesis snapshot for that mode.
        if (!config.sequencingEnabled()) {
            return;
        }
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            admissionUnavailableCount.incrementAndGet();
            throw new IllegalStateException("App-chain application admission is unavailable");
        }
        AppLedgerStore.CommittedStateSnapshot snapshot = currentLedger.captureCommittedState();
        ExpiringQueryContext context = new ExpiringQueryContext(
                currentLedger, snapshot.height(), snapshot.stateRoot(), null);
        TopicRegistryKernel.Verdict verdict;
        try {
            verdict = topicVerdict(message, context);
        } catch (RuntimeException failure) {
            context.expire();
            throw failure;
        }
        if (verdict.refusal() != null) {
            context.expire();
            admissionRejectedCount.incrementAndGet();
            throw new AppSubmissionRejectedException(verdict.refusal().name()); // the code is the reason (#153)
        }
        if (TopicCommandRules.TOPIC.equals(message.getTopic())) {
            context.expire();
            return; // registry commands are the framework's, not the machine's
        }
        AppStateMachine.AdmissionResult result;
        try {
            // ADR-059 addition 16: admission also sees the committed tip block's timestamp.
            result = stateMachine.validateForBlock(verdict.machineMessage(),
                    new AdmissionContext(Math.addExact(snapshot.height(), 1L), context, snapshot.tipTimestampMs()));
            if (result == null) {
                throw new IllegalStateException("Invalid admission result");
            }
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatalReachable(failure);
            admissionFailedCount.incrementAndGet();
            // Never forward an arbitrary plugin exception or its message to REST.
            AdmissionDiagnostics.INSTANCE.failed(snapshot.height() + 1L, failure);
            throw new IllegalStateException("App-chain application admission is unavailable");
        } finally {
            context.expire();
        }
        if (!result.isAccepted()) {
            // Count only here: proposal validation and REST exception mapping
            // must not count the same local admission decision again.
            admissionRejectedCount.incrementAndGet();
            AdmissionDiagnostics.INSTANCE.rejected(snapshot.height() + 1L, result.reason(), result.details());
            throw new AppSubmissionRejectedException(result.reason(), result.details());
        }
    }

    /** ADR-039 ingress check (D11) at the committed tip with the local clock as provisional block time. */
    private TopicRegistryKernel.Verdict topicVerdict(AppMessage message, AppQueryContext committed) {
        return TopicRegistryKernel.judge(message, config.chainId(),
                HexUtil.encodeHexString(stateCommitmentIdentity.digest()), System.currentTimeMillis(),
                new TopicState(committed, consensusProfile.maxMessageBytes()), Set.of());
    }

    /** Gossip ingress: a message the registry refuses is neither pooled nor relayed. */
    private boolean topicRefusedOnArrival(AppMessage message) {
        AppLedgerStore currentLedger = ledger;
        if (!config.sequencingEnabled() || currentLedger == null) {
            return false; // diffusion-only nodes hold no state to check against
        }
        AppLedgerStore.CommittedStateSnapshot snapshot = currentLedger.captureCommittedState();
        ExpiringQueryContext context = new ExpiringQueryContext(
                currentLedger, snapshot.height(), snapshot.stateRoot(), null);
        try {
            TopicRegistryKernel.Verdict verdict = topicVerdict(message, context);
            if (verdict.refusal() != null) {
                log.debug("Peer topic message {} refused ({}) — dropped", message.getMessageIdHex(),
                        verdict.refusal());
                return true;
            }
            return false;
        } finally {
            context.expire();
        }
    }

    protected static boolean validTopic(String topic) {
        return topic != null && topic.indexOf('\0') < 0
                && !AppChainSystemTopics.isUnknownObservationTopic(topic)
                && StandardCharsets.UTF_8.newEncoder().canEncode(topic)
                && topic.getBytes(StandardCharsets.UTF_8).length
                <= AppChainConfig.MAX_TOPIC_BYTES;
    }

    @Override
    public List<ReceivedAppMessage> recentMessages(int limit) {
        int effectiveLimit = limit <= 0 ? RECENT_MESSAGES_LIMIT : Math.min(limit, RECENT_MESSAGES_LIMIT);
        List<ReceivedAppMessage> all = new ArrayList<>(recentMessages);
        if (all.size() <= effectiveLimit)
            return all;
        return all.subList(all.size() - effectiveLimit, all.size());
    }

    @Override
    public long tipHeight() {
        return generationUseOr(0L, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.tipHeight() : 0L;
        });
    }

    @Override
    public Optional<AppBlock> block(long height) {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.block(height) : Optional.empty();
        });
    }

    @Override
    public Optional<AppBlockCodec.MessageLookup> blockMessage(long height, byte[] messageId) {
        Objects.requireNonNull(messageId, "messageId");
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.blockMessage(height, messageId) : Optional.empty();
        });
    }

    @Override
    public byte[] stateRoot() {
        return generationUseOr(new byte[32], () -> {
            AppLedgerStore currentLedger = ledger;
            byte[] root = currentLedger != null ? currentLedger.stateRoot() : null;
            return root != null ? root : new byte[32];
        });
    }

    @Override
    public Optional<byte[]> stateValue(byte[] key) {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.stateGet(key) : Optional.empty();
        });
    }

    @Override
    public Optional<byte[]> stateProof(byte[] key) {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.stateProofWire(key) : Optional.empty();
        });
    }

    @Override
    public Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
        return Optional.of(stateCommitmentIdentity);
    }

    @Override
    public Optional<StateProofEnvelope>
    stateProofEnvelope(byte[] key) {
        byte[] keySnapshot = Objects.requireNonNull(key, "key").clone();
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.stateProofEnvelope(config.chainId(), keySnapshot)
                    : Optional.empty();
        });
    }

    @Override
    public String submitTopicGovernance(byte[] command) {
        byte[] body = Objects.requireNonNull(command, "command").clone();
        return requireGenerationUse(() -> {
            if (!governedMode()) {
                throw new IllegalStateException("Topic governance requires membership.mode=governed");
            }
            TopicWire.GovernanceCommand decoded = TopicWireCodec.decodeGovernanceCommand(body);
            if (!config.chainId().equals(decoded.chainId()) || !HexUtil.encodeHexString(
                    stateCommitmentIdentity.digest()).equals(decoded.generationId())) {
                throw new IllegalArgumentException("Governance command is for another chain generation");
            }
            return submitGovernance(TopicCommandRules.GOVERNANCE_TOPIC, body);
        });
    }

    @Override
    public <T> T readTopics(java.util.function.Function<TopicState, T> read) {
        Objects.requireNonNull(read, "read");
        return requireGenerationUse(() -> {
            AppLedgerStore currentLedger = ledger;
            if (currentLedger == null) {
                throw new UnsupportedOperationException("App-chain state is unavailable on this node");
            }
            AppLedgerStore.CommittedStateSnapshot snapshot = currentLedger.captureCommittedState();
            ExpiringQueryContext context = new ExpiringQueryContext(
                    currentLedger, snapshot.height(), snapshot.stateRoot(), null);
            try {
                return read.apply(new TopicState(context, consensusProfile.maxMessageBytes()));
            } finally {
                context.expire();
            }
        });
    }

    @Override
    public AuthenticatedSnapshotPage
    authenticatedSnapshots(String seriesId, String cursor, int limit) {
        return requireGenerationUse(() -> {
            if (engine == null) throw new UnsupportedOperationException(
                    "Authenticated snapshot catalog is unavailable");
            return engine.authenticatedSnapshots(seriesId, cursor, limit);
        });
    }

    @Override
    public Optional<SnapshotDescriptorV1>
    authenticatedSnapshot(String seriesId, long sequence) {
        return generationUseOr(Optional.empty(), () -> engine != null
                ? engine.authenticatedSnapshot(seriesId, sequence) : Optional.empty());
    }

    @Override
    public Optional<AuthenticatedSnapshotProofBundleV1>
    authenticatedSnapshotProof(String seriesId, long sequence, byte[] canonicalKey) {
        return authenticatedSnapshotProof(seriesId, sequence, canonicalKey, null);
    }

    @Override
    public Optional<AuthenticatedSnapshotProofBundleV1>
    authenticatedSnapshotProof(String seriesId, long sequence, byte[] canonicalKey, Long anchorHeight) {
        byte[] key = Objects.requireNonNull(canonicalKey, "canonicalKey").clone();
        return generationUseOr(Optional.empty(), () -> {
            AppChainEngine currentEngine = engine;
            if (currentEngine == null) return Optional.empty();
            var descriptor = currentEngine.authenticatedSnapshot(seriesId, sequence).orElse(null);
            if (descriptor == null) return Optional.empty();
            var anchor = anchorHeight == null ? latestAnchorCommitmentWithinGeneration().orElse(null)
                    : anchorCommitmentWithinGeneration(anchorHeight).orElse(null);
            if (anchor == null || anchor.anchoredHeight() < descriptor.completedAppChainHeight()) {
                return Optional.empty();
            }
            return currentEngine.withAuthenticatedSnapshotProofPermit(() -> {
                byte[] descriptorKey = AuthenticatedSnapshotRuntime.descriptorKey(seriesId, sequence);
                var primaryProof = stateProofEnvelopeAtHeight(anchor.anchoredHeight(), descriptorKey)
                        .orElse(null);
                var secondaryProof = currentEngine
                        .authenticatedSnapshotStateProofAdmitted(descriptor, key).orElse(null);
                if (primaryProof == null || secondaryProof == null) return Optional.empty();
                return Optional.of(new AuthenticatedSnapshotProofBundleV1(1,
                        SnapshotCanonicalCodec
                                .encodeDescriptor(descriptor), primaryProof, secondaryProof, anchor));
            });
        });
    }

    @Override
    public Map<String, Object> authenticatedSnapshotStatus() {
        return generationUseOr(Map.of("enabled", false), () -> engine != null
                ? engine.authenticatedSnapshotStatus() : Map.of("enabled", false));
    }

    @Override
    public <T> T withAuthenticatedSnapshotVerificationPermit(
            java.util.function.Supplier<T> operation) {
        return requireGenerationUse(() -> {
            AppChainEngine current = engine;
            if (current == null) throw new UnsupportedOperationException(
                    "Authenticated snapshot verification is unavailable");
            return current.withAuthenticatedSnapshotProofPermit(operation);
        });
    }

    @Override
    public String authenticatedSnapshotAdmin(
            String operation, String seriesId, long sequence,
            String idempotencyKey, boolean evictAfterArchive) {
        return authenticatedSnapshotAdmin(operation, seriesId, sequence,
                idempotencyKey, evictAfterArchive, "internal");
    }

    @Override
    public String authenticatedSnapshotAdmin(
            String operation, String seriesId, long sequence,
            String idempotencyKey, boolean evictAfterArchive, String principalId) {
        var submissionUse = generationUseGate.tryAcquire();
        try (submissionUse) {
            if (!submissionUse.admitted()) {
                throw new IllegalStateException("App chain is not running or is stopping");
            }
            return authenticatedSnapshotAdminAdmitted(operation, seriesId, sequence,
                    idempotencyKey, evictAfterArchive, principalId,
                    submissionUse.generationToken());
        }
    }

    private String authenticatedSnapshotAdminAdmitted(
            String operation, String seriesId, long sequence,
            String idempotencyKey, boolean evictAfterArchive, String principalId,
            long expectedGenerationToken) {
        if (Boolean.TRUE.equals(authenticatedSnapshotStatus().get("disputed"))) {
            throw new AuthenticatedSnapshotDisputedException(
                    "authenticated snapshot lineage is DISPUTED");
        }
        String normalized = Objects.requireNonNull(operation, "operation").toLowerCase(Locale.ROOT);
        if (!Set.of("archive", "restore", "evict").contains(normalized)) {
            throw new IllegalArgumentException("snapshot operation must be archive, restore, or evict");
        }
        Optional<SnapshotDescriptorV1>
                descriptorLookup = generationUseOr(Optional.empty(), () -> engine != null
                ? engine.authenticatedSnapshotForAdmin(seriesId, sequence) : Optional.empty())
                ;
        SnapshotDescriptorV1 descriptor =
                descriptorLookup.orElseThrow(() -> new IllegalArgumentException(
                        "snapshot descriptor was not found"));
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("a canonical snapshot idempotency key is required");
        }
        java.util.concurrent.ExecutorService executor = snapshotAdminExecutor;
        if (executor == null) {
            throw new UnsupportedOperationException("Authenticated snapshot administration is unavailable");
        }
        String operationIdentity = HexUtil.encodeHexString(descriptor.commitment()) + ":"
                + normalized + ":" + idempotencyKey;
        String auditPrincipal = requireSnapshotAdminPrincipal(principalId);
        SnapshotAdminJob job;
        synchronized (snapshotAdminJobLock) {
            String existingJobId = snapshotJobIdsByIdempotency.get(operationIdentity);
            if (existingJobId == null) {
                AppLedgerStore currentLedger = ledger;
                String persisted = currentLedger != null
                        ? currentLedger.metaString(snapshotIdempotencyMetaKey(operationIdentity)) : null;
                if (persisted != null && snapshotJobs.containsKey(persisted)) {
                    snapshotJobIdsByIdempotency.put(operationIdentity, persisted);
                    existingJobId = persisted;
                }
            }
            if (existingJobId != null) {
                SnapshotAdminJob existing = snapshotJobs.get(existingJobId);
                if (!retryableSnapshotJob(existing)) return existingJobId;
                snapshotJobIdsByIdempotency.remove(operationIdentity, existingJobId);
            }
            String jobId = java.util.UUID.randomUUID().toString();
            snapshotJobIdsByIdempotency.put(operationIdentity, jobId);
            job = new SnapshotAdminJob(jobId, normalized, seriesId, sequence,
                    System.currentTimeMillis(), operationIdentity, auditPrincipal);
            snapshotJobs.put(jobId, job);
            persistNewSnapshotAdminJob(job);
        }
        Runnable task = () -> {
            var generationUse = generationUseGate.tryAcquire(expectedGenerationToken);
            try (generationUse) {
                if (!generationUse.admitted()) {
                    return;
                }
                job.state = "RUNNING";
                persistSnapshotAdminJob(job);
                try {
                    AppChainEngine current = engine;
                    if (current == null) throw new IllegalStateException("app-chain engine is unavailable");
                    switch (normalized) {
                        case "archive" -> {
                            current.archiveAuthenticatedSnapshot(descriptor, null);
                            if (evictAfterArchive) {
                                requireSnapshotEvictionEligible(descriptor);
                                current.evictAuthenticatedSnapshot(descriptor);
                                job.result = "ARCHIVED_ONLY";
                            } else {
                                job.result = "ARCHIVED_VERIFIED";
                            }
                        }
                        case "restore" -> {
                            current.restoreAuthenticatedSnapshot(descriptor, null);
                            job.result = "ONLINE";
                        }
                        case "evict" -> {
                            requireSnapshotEvictionEligible(descriptor);
                            job.result = Integer.toString(current.evictAuthenticatedSnapshot(descriptor));
                        }
                        default -> throw new IllegalStateException("unreachable snapshot operation");
                    }
                    job.state = "SUCCEEDED";
                } catch (Throwable failure) {
                    LifecycleFailures.rethrowIfProcessFatal(failure);
                    job.state = "FAILED";
                    job.errorType = snapshotJobErrorType(failure);
                } finally {
                    job.completedAt = System.currentTimeMillis();
                    persistSnapshotAdminJob(job);
                    pruneCompletedSnapshotAdminJobs();
                }
            } catch (Throwable failure) {
                LifecycleFailures.rethrowIfProcessFatal(failure);
                // Never touch the mutable ledger field after the exact generation lease
                // closes. The durable QUEUED record is recovered as PROCESS_INTERRUPTED.
            }
        };
        try {
            executor.execute(task);
        } catch (RejectedExecutionException saturated) {
            job.state = "FAILED";
            job.errorType = "QUEUE_SATURATED";
            job.completedAt = System.currentTimeMillis();
            persistSnapshotAdminJob(job);
            pruneCompletedSnapshotAdminJobs();
            throw saturated;
        }
        return job.id;
    }

    @Override
    public List<Map<String, Object>> authenticatedSnapshotJobs(int limit) {
        if (limit <= 0 || limit > 1000) throw new IllegalArgumentException("invalid snapshot job limit");
        return snapshotJobs.values().stream()
                .sorted(java.util.Comparator.comparingLong((SnapshotAdminJob job) -> job.startedAt)
                        .reversed()).limit(limit).map(SnapshotAdminJob::view).toList();
    }

    @Override
    public Optional<Map<String, Object>> authenticatedSnapshotJob(String jobId) {
        if (jobId == null) return Optional.empty();
        SnapshotAdminJob job = snapshotJobs.get(jobId);
        return job != null ? Optional.of(job.view()) : Optional.empty();
    }

    private void requireSnapshotEvictionEligible(
            SnapshotDescriptorV1 descriptor) {
        var anchor = latestAnchorCommitmentWithinGeneration().orElseThrow(() ->
                new IllegalStateException("snapshot eviction requires an L1-confirmed anchor"));
        if (anchor.anchoredHeight() < descriptor.completedAppChainHeight()) {
            throw new IllegalStateException("snapshot eviction requires an anchor covering the descriptor");
        }
        long rollbackMargin = Math.max(1, config.retentionKeepBlocks());
        if (tipHeight() - descriptor.completedAppChainHeight() < rollbackMargin) {
            throw new IllegalStateException("snapshot is inside the configured rollback/retention margin");
        }
    }

    private void snapshotRetentionTick() {
        try {
            AuthenticatedSnapshotSettings settings = AuthenticatedSnapshotSettings.from(config);
            if (!settings.enabled() || !settings.retentionEnabled()) return;
            Optional<SnapshotDescriptorV1> candidate =
                    generationUseOr(Optional.empty(), () -> engine != null
                    ? engine.authenticatedSnapshotRetentionCandidate() : Optional.empty());
            if (candidate.isEmpty()) return;
            var descriptor = candidate.orElseThrow();
            if (settings.evictAfterArchive()) requireSnapshotEvictionEligible(descriptor);
            String key = "retention-" + descriptor.sequence() + "-"
                    + HexUtil.encodeHexString(descriptor.commitment()).substring(0, 16);
            authenticatedSnapshotAdmin("archive", descriptor.seriesId(), descriptor.sequence(),
                    key, settings.evictAfterArchive());
        } catch (RejectedExecutionException saturated) {
            log.debug("Authenticated snapshot retention queue is busy for chain '{}'", config.chainId());
        } catch (IllegalStateException notEligible) {
            log.debug("Authenticated snapshot retention is waiting for safety gates on chain '{}'",
                    config.chainId());
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            log.warn("Authenticated snapshot retention tick failed for chain '{}' (errorType={})",
                    config.chainId(), failure.getClass().getSimpleName());
        }
    }

    private static final class SnapshotAdminJob {
        private final String id;
        private final String operation;
        private final String seriesId;
        private final long sequence;
        private final long startedAt;
        private volatile long completedAt;
        private volatile String state = "QUEUED";
        private volatile String result;
        private volatile String errorType;
        private final String operationIdentity;
        private final String principalId;

        private SnapshotAdminJob(String id, String operation, String seriesId,
                                 long sequence, long startedAt, String operationIdentity,
                                 String principalId) {
            this.id = id; this.operation = operation; this.seriesId = seriesId;
            this.sequence = sequence; this.startedAt = startedAt;
            this.operationIdentity = operationIdentity;
            this.principalId = principalId;
        }

        private Map<String, Object> view() {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("jobId", id); value.put("operation", operation);
            value.put("seriesId", seriesId); value.put("sequence", sequence);
            value.put("state", state); value.put("startedAt", startedAt);
            value.put("principalId", principalId);
            if (completedAt > 0) value.put("completedAt", completedAt);
            if (result != null) value.put("result", result);
            if (errorType != null) value.put("errorType", errorType);
            return Map.copyOf(value);
        }
    }

    private static boolean retryableSnapshotJob(SnapshotAdminJob job) {
        return job != null && "FAILED".equals(job.state)
                && !Set.of("DISPUTED", "INVALID_REQUEST", "INVALID_DESCRIPTOR",
                "NOT_EVICTABLE", "INCOMPLETE", "NOT_LOCAL").contains(job.errorType);
    }

    private static String snapshotJobErrorType(Throwable failure) {
        if (failure instanceof AuthenticatedSnapshotDisputedException) return "DISPUTED";
        String message = failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
        if (failure instanceof IllegalArgumentException) {
            return message.contains("descriptor") ? "INVALID_DESCRIPTOR" : "INVALID_REQUEST";
        }
        if (failure instanceof IllegalStateException) {
            if (message.contains("incomplete")) return "INCOMPLETE";
            if (message.contains("retention margin") || message.contains("eviction requires")) {
                return "NOT_EVICTABLE";
            }
            if (message.contains("not local") || message.contains("not online")) return "NOT_LOCAL";
        }
        return failure instanceof RejectedExecutionException ? "QUEUE_SATURATED"
                : failure.getClass().getSimpleName();
    }

    private static String requireSnapshotAdminPrincipal(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._:-]{1,160}")) {
            throw new IllegalArgumentException("a canonical snapshot-admin principal is required");
        }
        return value;
    }

    private void recoverSnapshotAdminJobs() {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) return;
        snapshotJobs.clear();
        snapshotJobIdsByIdempotency.clear();
        String cursor = null;
        while (true) {
            Map<String, byte[]> page = currentLedger.metaEntriesAfter(
                    SNAPSHOT_JOB_META_PREFIX, cursor, 512);
            if (page.isEmpty()) break;
            for (var entry : page.entrySet()) {
                SnapshotAdminJob job = decodeSnapshotAdminJob(entry.getValue());
                if ("QUEUED".equals(job.state) || "RUNNING".equals(job.state)) {
                    job.state = "FAILED";
                    job.errorType = "PROCESS_INTERRUPTED";
                    job.completedAt = System.currentTimeMillis();
                    persistSnapshotAdminJob(job);
                }
                snapshotJobs.put(job.id, job);
                snapshotJobIdsByIdempotency.compute(job.operationIdentity, (ignored, existingId) -> {
                    SnapshotAdminJob existing = existingId == null ? null : snapshotJobs.get(existingId);
                    return existing == null || job.startedAt > existing.startedAt ? job.id : existingId;
                });
                cursor = entry.getKey();
            }
            pruneCompletedSnapshotAdminJobs();
            if (page.size() < 512) break;
        }
        cursor = null;
        while (true) {
            Map<String, byte[]> pointers = currentLedger.metaEntriesAfter(
                    SNAPSHOT_IDEMPOTENCY_META_PREFIX, cursor, 512);
            if (pointers.isEmpty()) break;
            for (var entry : pointers.entrySet()) {
                String jobId = new String(entry.getValue(), StandardCharsets.US_ASCII);
                SnapshotAdminJob owner = snapshotJobs.get(jobId);
                if (owner != null) {
                    snapshotJobIdsByIdempotency.put(owner.operationIdentity, owner.id);
                }
                cursor = entry.getKey();
            }
            if (pointers.size() < 512) break;
        }
        snapshotJobIdsByIdempotency.forEach((identity, jobId) ->
                currentLedger.metaPutBytesSync(snapshotIdempotencyMetaKey(identity),
                        jobId.getBytes(StandardCharsets.US_ASCII)));
    }

    private void pruneCompletedSnapshotAdminJobs() {
        synchronized (snapshotAdminJobLock) {
            List<SnapshotAdminJob> completed = snapshotJobs.values().stream()
                    .filter(job -> "SUCCEEDED".equals(job.state) || "FAILED".equals(job.state))
                    .sorted(java.util.Comparator.comparingLong((SnapshotAdminJob job) -> job.completedAt)
                            .reversed())
                    .toList();
            if (completed.size() <= SNAPSHOT_COMPLETED_JOB_RETENTION) return;
            AppLedgerStore currentLedger = ledger;
            for (SnapshotAdminJob job : completed.subList(
                    SNAPSHOT_COMPLETED_JOB_RETENTION, completed.size())) {
                if (!snapshotJobs.remove(job.id, job)) continue;
                boolean removedCurrentIdentity = snapshotJobIdsByIdempotency.remove(
                        job.operationIdentity, job.id);
                if (currentLedger != null) {
                    currentLedger.metaDeleteSync(SNAPSHOT_JOB_META_PREFIX + job.id);
                    if (removedCurrentIdentity) {
                        currentLedger.metaDeleteSync(
                                snapshotIdempotencyMetaKey(job.operationIdentity));
                    }
                }
            }
        }
    }

    private void persistNewSnapshotAdminJob(SnapshotAdminJob job) {
        AppLedgerStore currentLedger = Objects.requireNonNull(ledger, "app-chain ledger");
        currentLedger.metaPutBytesAllSync(Map.of(
                SNAPSHOT_JOB_META_PREFIX + job.id, encodeSnapshotAdminJob(job),
                snapshotIdempotencyMetaKey(job.operationIdentity),
                job.id.getBytes(StandardCharsets.US_ASCII)));
    }

    private void persistSnapshotAdminJob(SnapshotAdminJob job) {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger != null) {
            currentLedger.metaPutBytesSync(SNAPSHOT_JOB_META_PREFIX + job.id,
                    encodeSnapshotAdminJob(job));
        }
    }

    private static byte[] encodeSnapshotAdminJob(SnapshotAdminJob job) {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
                out.writeInt(2); out.writeUTF(job.id); out.writeUTF(job.operation);
                out.writeUTF(job.seriesId); out.writeLong(job.sequence); out.writeLong(job.startedAt);
                out.writeLong(job.completedAt); out.writeUTF(job.state);
                writeOptionalUtf(out, job.result); writeOptionalUtf(out, job.errorType);
                out.writeUTF(job.operationIdentity);
                out.writeUTF(job.principalId);
            }
            return bytes.toByteArray();
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static SnapshotAdminJob decodeSnapshotAdminJob(byte[] bytes) {
        try (java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.ByteArrayInputStream(bytes))) {
            int version = in.readInt();
            if (version != 1 && version != 2) {
                throw new IllegalArgumentException("unsupported snapshot job version");
            }
            String id = in.readUTF(); String operation = in.readUTF(); String series = in.readUTF();
            long sequence = in.readLong(); long startedAt = in.readLong();
            long completedAt = in.readLong(); String state = in.readUTF();
            String result = readOptionalUtf(in); String errorType = readOptionalUtf(in);
            String identity = in.readUTF();
            String principal = version == 2 ? in.readUTF() : "legacy-unknown";
            if (in.read() != -1 || identity.isBlank() || principal.isBlank()) {
                throw new IllegalArgumentException("malformed persisted snapshot job");
            }
            SnapshotAdminJob job = new SnapshotAdminJob(
                    id, operation, series, sequence, startedAt, identity, principal);
            job.completedAt = completedAt; job.state = state;
            job.result = result; job.errorType = errorType;
            return job;
        } catch (java.io.IOException malformed) {
            throw new IllegalStateException("Malformed persisted authenticated snapshot job", malformed);
        }
    }

    private static void writeOptionalUtf(java.io.DataOutputStream out, String value)
            throws java.io.IOException {
        out.writeBoolean(value != null);
        if (value != null) out.writeUTF(value);
    }

    private static String readOptionalUtf(java.io.DataInputStream in) throws java.io.IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static String snapshotIdempotencyMetaKey(String identity) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8));
            return SNAPSHOT_IDEMPOTENCY_META_PREFIX + HexUtil.encodeHexString(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public Optional<StateProofEnvelope>
    stateProofEnvelopeAtHeight(long height, byte[] key) {
        byte[] keySnapshot = Objects.requireNonNull(key, "key").clone();
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.stateProofEnvelopeAtHeight(
                    config.chainId(), height, keySnapshot)
                    : Optional.empty();
        });
    }

    @Override
    public Optional<MessageInclusionProof>
    messageInclusionProof(byte[] messageId) {
        byte[] id = Objects.requireNonNull(messageId, "messageId").clone();
        if (id.length != 32) return Optional.empty();
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.messageInclusionProof(id) : Optional.empty();
        });
    }

    @Override
    public Optional<MessageProofPackageV1>
    messageProofPackage(byte[] messageId) {
        byte[] id = Objects.requireNonNull(messageId, "messageId").clone();
        if (id.length != 32) return Optional.empty();
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            if (currentLedger == null) return Optional.empty();
            // One read of the block: the inclusion path and the message come from the same bytes, so a history
            // prune between two reads cannot mix them.
            Long height = currentLedger.messageHeight(id).orElse(null);
            if (height == null) return Optional.empty();
            var target = currentLedger.blockMessage(height, id).orElse(null);
            if (target == null || !target.held()) return Optional.empty();
            var inclusion = MessageInclusionProof.fromLookup(target, id).orElse(null);
            if (inclusion == null) return Optional.empty();
            AppMessage supplied = target.message();

            var anchor = latestAnchorCommitmentWithinGeneration().orElse(null);
            long proofHeight = anchor != null && anchor.anchoredHeight() >= inclusion.blockHeight()
                    ? anchor.anchoredHeight() : currentLedger.tipHeight();
            byte[] blockRecordKey = FinalizedBlockMessageRootIndex.blockKey(
                    inclusion.blockHeight());
            var blockRootProof = currentLedger.stateProofEnvelopeAtHeight(
                    config.chainId(), proofHeight, blockRecordKey).orElse(null);
            if (blockRootProof == null && proofHeight != currentLedger.tipHeight()) {
                proofHeight = currentLedger.tipHeight();
                blockRootProof = currentLedger.stateProofEnvelopeAtHeight(
                        config.chainId(), proofHeight, blockRecordKey).orElse(null);
            }
            if (blockRootProof != null && blockRootProof.proof().presence()
                    == StateProof.Presence.ABSENT) {
                blockRootProof = null;
            }

            var evidence = evidenceWithinGeneration(id, anchor).orElse(null);
            var availability = supplied != null && supplied.getAuthProof() != null
                    && supplied.getAuthProof().length == AppChainConfig.ED25519_SIGNATURE_BYTES
                    ? ProofLabVocabulary.Availability
                    .LOCALLY_RETAINED
                    : ProofLabVocabulary.Availability
                    .NOT_PROVEN;
            Map<String, Object> explanatory = Map.of(
                    "messageLocated", supplied != null,
                    "messageIncluded", inclusion.verifiesRoot(),
                    "availability", availability.name(),
                    "authoritative", false);
            return Optional.of(new MessageProofPackageV1(
                    MessageProofPackageV1.SCHEMA,
                    config.chainId(), stateCommitmentIdentity, id, supplied, inclusion,
                    evidence, blockRootProof, anchor,
                    MessageProofPackageV1
                            .VerificationPolicy.NODE_CONFIRMED_ANCHOR_LINKAGE,
                    availability, explanatory));
        });
    }

    @Override
    public List<ProofSubjectDescriptorV1>
    proofSubjects() {
        return proofSubjectRegistry.descriptors();
    }

    @Override
    public TypedProofResultV1 proofSubjectProof(
            String subjectId,
            Map<String, String> coordinates,
            ProofSubjectProvider.ProofView view,
            ProofSubjectProvider.ClaimRequest claim
    ) {
        return requireGenerationUse(() -> {
            var descriptor = proofSubjectRegistry.descriptor(subjectId);
            var provider = proofSubjectRegistry.provider(subjectId);
            var selectedView = view == null
                    ? ProofSubjectProvider
                    .ProofView.latest() : view;
            if (descriptor.storageScope()
                    != ProofLabVocabulary
                    .StorageScope.PRIMARY_STATE) {
                throw new UnsupportedOperationException(
                        "Typed authenticated-snapshot proof resolution is not available here");
            }
            var resolved = provider.resolve(subjectId,
                    coordinates == null ? Map.of() : Map.copyOf(coordinates), selectedView);
            if (!subjectId.equals(resolved.subjectId())) {
                throw new IllegalArgumentException("proof subject provider returned another subject");
            }
            int coordinateBytes = resolved.normalizedCoordinates().entrySet().stream()
                    .mapToInt(entry -> entry.getKey().getBytes(StandardCharsets.UTF_8).length
                            + entry.getValue().getBytes(StandardCharsets.UTF_8).length).sum();
            if (coordinateBytes > descriptor.limits().maxCoordinateBytes()) {
                throw new IllegalArgumentException("proof subject coordinates exceed descriptor limit");
            }
            StateProofEnvelope envelope;
            var trust = ProofLabVocabulary
                    .TrustLevel.INTERNAL_CONSISTENCY_ONLY;
            switch (selectedView.kind()) {
                case LATEST -> envelope = stateProofEnvelope(resolved.physicalKey())
                        .orElseThrow(() -> new IllegalArgumentException("typed proof is unavailable"));
                case HEIGHT -> {
                    if (selectedView.height() == null || selectedView.height() < 1) {
                        throw new IllegalArgumentException("typed proof height must be positive");
                    }
                    envelope = stateProofEnvelopeAtHeight(
                            selectedView.height(), resolved.physicalKey()).orElseThrow(() ->
                            new IllegalArgumentException("typed historical proof is unavailable"));
                }
                case LATEST_CONFIRMED_ANCHOR -> {
                    var anchor = latestAnchorCommitmentWithinGeneration().orElseThrow(() ->
                            new IllegalArgumentException("confirmed anchor is unavailable"));
                    envelope = stateProofEnvelopeAtHeight(
                            anchor.anchoredHeight(), resolved.physicalKey()).orElseThrow(() ->
                            new IllegalArgumentException("typed anchored proof is unavailable"));
                    trust = ProofLabVocabulary
                            .TrustLevel.NODE_CONFIRMED_L1_REFERENCE;
                }
                case SNAPSHOT -> throw new UnsupportedOperationException(
                        "Use an authenticated-snapshot subject for snapshot views");
                default -> throw new IllegalArgumentException("unsupported typed proof view");
            }
            if (!Arrays.equals(envelope.proof().canonicalKey(), resolved.physicalKey())) {
                throw new IllegalStateException("typed proof key differs from resolved key");
            }
            var fact = envelope.proof().presence()
                    == StateProof.Presence.PRESENT
                    ? provider.decode(subjectId, envelope.proof().value()) : null;
            if (envelope.proof().value() != null
                    && envelope.proof().value().length > descriptor.limits().maxValueBytes()) {
                throw new IllegalArgumentException("typed proof value exceeds descriptor limit");
            }
            ProofSubjectProvider.ClaimResult result = null;
            if (claim != null) {
                boolean declared = descriptor.claims().stream()
                        .anyMatch(value -> value.claimId().equals(claim.claimId()));
                int operandBytes = claim.operands().entrySet().stream().mapToInt(entry ->
                        entry.getKey().getBytes(StandardCharsets.UTF_8).length
                                + entry.getValue().getBytes(StandardCharsets.UTF_8).length).sum();
                if (!declared || operandBytes > descriptor.limits().maxClaimOperandBytes()) {
                    throw new IllegalArgumentException("typed proof claim is undeclared or too large");
                }
                if (fact == null) {
                    result = ProofSubjectProvider
                            .ClaimResult.unsupported("No authenticated value is present");
                } else {
                    result = provider.evaluate(subjectId, fact, claim);
                }
            }
            return new TypedProofResultV1(
                    1, descriptor, resolved.normalizedCoordinates(),
                    resolved.canonicalLogicalKey(), resolved.physicalKey(), envelope,
                    fact, claim, result, trust);
        });
    }

    @Override
    public Optional<StateIntegrityReport>
    stateIntegrity() {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? Optional.of(currentLedger.stateBackend().verifyIntegrity())
                    : Optional.empty();
        });
    }

    @Override
    public long oldestProvableHeight() {
        return generationUseOr(0L, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.stateBackend().oldestProvableHeight() : 0L;
        });
    }

    /**
     * Operator pruning through the gateway: the same rule as the scheduled pass, in every tier (ADR-076 D1). Below the
     * requested height it keeps the trie version of every anchored height from the latest L1-stable anchor on (ADR-071
     * D9, I14), and it never
     * passes the state machine's retention floor. A request that lands at or below the already pruned height prunes
     * nothing ({@code 0}), never a failure. A request whose pins cannot be read is deferred: it prunes nothing and
     * fails with an {@link IllegalStateException} that says so.
     */
    @Override
    public int pruneStateProofsBefore(long retainFromHeight) {
        return requireGenerationUse(() -> {
            AppLedgerStore currentLedger = ledger;
            if (currentLedger == null) {
                throw new IllegalStateException("App-chain ledger is unavailable");
            }
            if (!storageTier.trieVersionsPrunable()) {
                throw new IllegalStateException("this chain's state backend keeps every trie version: it cannot "
                        + "keep anchored versions through a prune");
            }
            long requested = StorageTierSettings.clampToRetentionFloor(retainFromHeight,
                    applicationRetentionFloor(currentLedger));
            if (requested < retainFromHeight) {
                log.info("App-chain '{}' proof pruning request below height {} clamped to the "
                                + "state machine's retention floor {}", config.chainId(), retainFromHeight,
                        requested);
                if (requested == 0
                        || requested <= currentLedger.stateBackend().oldestProvableHeight()) {
                    return 0;
                }
            }
            // The pins are read under the backend's write lock, as in the scheduled pass.
            AtomicReference<String> deferral = new AtomicReference<>();
            int deleted = currentLedger.pruneStateProofsBefore(requested, retentionRecheck(),
                    () -> pinsForPruning(deferral), storageTier.markThreads());
            if (deferral.get() != null) {
                throw new IllegalStateException("MPF proof pruning deferred, nothing was pruned: "
                        + deferral.get());
            }
            return deleted;
        });
    }

    /**
     * The anchored heights whose trie versions every prune keeps (ADR-071 D9, I14): those from the latest L1-stable
     * anchor on, and the pins already held from it on. Recorded for the status. The caller holds a generation lease;
     * a prune pass calls it under the MPF backend's write lock, so it reads memory, ledger meta and the L1 chain
     * store, never the state backend. When they cannot be read (a failed read, or a journal that cannot account for
     * them), it records why in {@code deferral} and in the status and returns null, which defers the pass: the backend
     * then changes nothing. The next pass reads them again; a successful read clears the status.
     */
    private long[] pinsForPruning(AtomicReference<String> deferral) {
        long stable;
        long[] anchored;
        try {
            stable = stableAnchoredHeight();
            anchored = anchoredHeights(stable);
        } catch (RuntimeException unreadable) {
            String reason = unreadable.getClass().getSimpleName() + ": " + unreadable.getMessage();
            deferral.set(reason);
            proofPruningDeferred = reason;
            log.warn("App-chain '{}' MPF proof pruning pass deferred: the anchored heights could not be read ({})",
                    config.chainId(), reason);
            return null;
        }
        proofPruningDeferred = null;
        proofPruningLastStableAnchorHeight = stable;
        AppLedgerStore currentLedger = ledger;
        long[] held = currentLedger == null ? new long[0] : currentLedger.mpfProofPinnedHeights();
        long[] pins = StorageTierSettings.pinnedAnchorHeights(anchored, stable, held);
        proofPruningLastPins = pins;
        return pins;
    }

    /**
     * The heights of the anchors this node has recorded as confirmed on L1, stable or not, and the target of an anchor
     * it has in flight; an L1 rollback removes the rolled-back ones. {@code stableAnchorHeight} is the
     * {@link #stableAnchoredHeight()} the pass read just before. Throws when they cannot all be read, which defers the
     * pass. The framework core has no L1 anchor; the Cardano runtime overrides it.
     */
    protected long[] anchoredHeights(long stableAnchorHeight) {
        return new long[0];
    }

    /**
     * Whether this node holds the trie version of {@code height} (ADR-071 D9): inside its window, or an anchored
     * height pinned below it. Node-local; the history routes answer {@code STATE_PRUNED} when it does not.
     */
    @Override
    public boolean stateRetained(long height) {
        return generationUseOr(false, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null && height >= 1 && height <= currentLedger.tipHeight()
                    && currentLedger.stateRetained(height);
        });
    }

    /**
     * The first height whose message ids and outcome records this node still holds (ADR-071 D9: the
     * {@code prune-history} tier drops them below the anchor horizon); {@code 1} when it has dropped none.
     */
    @Override
    public long historyRetainedFrom() {
        return generationUseOr(1L, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.historyPruneCursor() + 1 : 1L;
        });
    }

    /** ADR-076 D8, Q8: {@code storage.history.public-url}, advertised with {@code STATE_PRUNED}. */
    @Override
    public Optional<String> stateHistoryPublicUrl() {
        return storageTier.history().publicUrl();
    }

    @Override
    public long bodiesRetainedFrom() {
        return generationUseOr(1L, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? Math.max(currentLedger.pruneCursor(), currentLedger.historyPruneCursor()) + 1 : 1L;
        });
    }

    @Override
    public AppQueryResult query(String path, byte[] request) {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(QUERY_TIMEOUT_SECONDS);
        String validatedPath = validateQueryPath(path);
        if (request != null && request.length > MAX_QUERY_REQUEST_BYTES) {
            throw queryFailure(AppQueryException.Code.REQUEST_TOO_LARGE,
                    "App-chain query request exceeds the size limit");
        }
        byte[] requestCopy = request != null ? request.clone() : new byte[0];

        QueryLane currentLane = queryLane;
        if (currentLane == null) {
            throw queryUnavailable();
        }
        if (deadline - System.nanoTime() <= 0) {
            throw queryFailure(AppQueryException.Code.TIMEOUT,
                    "App-chain query deadline exceeded");
        }
        QueryTask task = currentLane.admit(validatedPath, requestCopy);
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException("query admission exceeded deadline");
            }
            return task.completion().get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            AppQueryException timeout = queryFailure(AppQueryException.Code.TIMEOUT,
                    "App-chain query deadline exceeded");
            task.cancel(timeout);
            throw timeout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AppQueryException interrupted = queryFailure(AppQueryException.Code.UNAVAILABLE,
                    "App-chain query wait was interrupted");
            task.cancel(interrupted);
            throw interrupted;
        } catch (ExecutionException e) {
            Throwable failure = e.getCause();
            LifecycleFailures.rethrowIfProcessFatalReachable(failure);
            if (failure instanceof AppQueryException queryException) {
                throw queryException;
            }
            throw queryFailure(AppQueryException.Code.FAILED,
                    "App-chain query failed", failure);
        }
    }

    private static String validateQueryPath(String path) {
        if (path != null && path.length() > MAX_QUERY_PATH_CHARACTERS) {
            throw queryFailure(AppQueryException.Code.REQUEST_TOO_LARGE,
                    "App-chain query path exceeds the size limit");
        }
        try {
            return AppQueryPath.validate(path);
        } catch (IllegalArgumentException invalidPath) {
            throw queryFailure(AppQueryException.Code.INVALID_REQUEST,
                    "App-chain query path is invalid", invalidPath);
        }
    }

    private static AppQueryException queryUnavailable() {
        return queryFailure(AppQueryException.Code.UNAVAILABLE,
                "App-chain query service is unavailable");
    }

    private static AppQueryException queryFailure(
            AppQueryException.Code code,
            String message
    ) {
        return new AppQueryException(code, message);
    }

    private static AppQueryException queryFailure(
            AppQueryException.Code code,
            String message,
            Throwable cause
    ) {
        return new AppQueryException(code, message, cause);
    }

    /** One generation-scoped, single-worker bounded query lane. */
    private final class QueryLane {
        private final long generationToken;
        private final AppLedgerStore generationLedger;
        private final AuthenticatedSnapshotRuntime authenticatedSnapshots;
        private final ThreadPoolExecutor executor;
        private final Set<QueryTask> accepted = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean accepting = new AtomicBoolean(true);

        private QueryLane(long generationToken, AppLedgerStore generationLedger,
                          AuthenticatedSnapshotRuntime authenticatedSnapshots) {
            this.generationToken = generationToken;
            this.generationLedger = Objects.requireNonNull(generationLedger, "generationLedger");
            this.authenticatedSnapshots = authenticatedSnapshots;
            this.executor = new ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(QUERY_QUEUE_CAPACITY),
                    runnable -> {
                        Thread thread = new Thread(
                                runnable, "app-chain-query-" + config.chainId());
                        thread.setDaemon(true);
                        thread.setContextClassLoader(AppLedgerRuntime.class.getClassLoader());
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
        }

        private QueryTask admit(String path, byte[] request) {
            if (!accepting.get()) {
                throw queryUnavailable();
            }
            QueryTask task = new QueryTask(this, path, request);
            accepted.add(task);
            if (!accepting.get()) {
                AppQueryException unavailable = queryUnavailable();
                task.cancel(unavailable);
                throw unavailable;
            }
            try {
                executor.execute(task);
                return task;
            } catch (RejectedExecutionException e) {
                boolean busy = accepting.get() && !executor.isShutdown();
                AppQueryException rejection = busy
                        ? queryFailure(AppQueryException.Code.BUSY,
                                "App-chain query queue is full")
                        : queryUnavailable();
                task.cancel(rejection);
                throw rejection;
            }
        }

        private AppQueryResult execute(String path, byte[] request, QueryTask task) {
            var generationUse = generationUseGate.tryAcquireQuery(generationToken);
            try (generationUse) {
                if (!generationUse.admitted()) {
                    throw queryUnavailable();
                }
                task.throwIfCancelled();

                final String machineId;
                try {
                    machineId = stateMachine.id();
                } catch (Throwable failure) {
                    LifecycleFailures.rethrowIfProcessFatalReachable(failure);
                    logQueryPluginFailure("identity", failure);
                    throw queryFailure(AppQueryException.Code.FAILED,
                            "App-chain state-machine identity failed");
                }
                if (machineId == null || machineId.isBlank()) {
                    throw queryFailure(AppQueryException.Code.FAILED,
                            "App-chain state-machine identity is invalid");
                }

                final AppLedgerStore.CommittedStateSnapshot snapshot;
                try {
                    snapshot = generationLedger.captureCommittedState();
                } catch (Throwable failure) {
                    LifecycleFailures.rethrowIfProcessFatalReachable(failure);
                    throw queryFailure(AppQueryException.Code.UNAVAILABLE,
                            "Committed app-chain state is unavailable", failure);
                }

                ExpiringQueryContext context = new ExpiringQueryContext(
                        generationLedger, snapshot.height(), snapshot.stateRoot(),
                        authenticatedSnapshots);
                byte[] result;
                try {
                    // A queued request whose caller timed out must never begin
                    // plugin execution merely because it raced dequeue. An
                    // already-started callback is interrupted and remains
                    // generation-fenced until it exits.
                    task.throwIfCancelled();
                    result = observationSettings.profile().enabled()
                            && path.startsWith(ObservationQueries.PREFIX)
                            ? ObservationQueries.query(path, request, context)
                            : stateMachine.query(path, request.clone(), context);
                } catch (AppQueryException declared) {
                    LifecycleFailures.rethrowIfProcessFatalReachable(declared);
                    if (declared.code() == AppQueryException.Code.UNSUPPORTED) {
                        throw queryFailure(AppQueryException.Code.UNSUPPORTED,
                                "App-chain query path is unsupported");
                    }
                    if (declared.code() == AppQueryException.Code.INVALID_REQUEST) {
                        throw queryFailure(AppQueryException.Code.INVALID_REQUEST,
                                "App-chain query parameters are invalid");
                    }
                    if (declared.code() == AppQueryException.Code.UNAVAILABLE) {
                        throw queryFailure(AppQueryException.Code.UNAVAILABLE,
                                "App-chain query data is unavailable");
                    }
                    logQueryPluginFailure("callback", declared);
                    throw queryFailure(AppQueryException.Code.FAILED,
                            "App-chain state-machine query failed");
                } catch (Throwable failure) {
                    LifecycleFailures.rethrowIfProcessFatalReachable(failure);
                    logQueryPluginFailure("callback", failure);
                    throw queryFailure(AppQueryException.Code.FAILED,
                            "App-chain state-machine query failed");
                } finally {
                    context.expire();
                }

                if (result == null) {
                    throw queryFailure(AppQueryException.Code.FAILED,
                            "App-chain state-machine query returned no result");
                }
                if (result.length > MAX_QUERY_RESULT_BYTES) {
                    throw queryFailure(AppQueryException.Code.RESULT_TOO_LARGE,
                            "App-chain query result exceeds the size limit");
                }
                // ADR-071 D9: a prune during the callback may have swept the captured root's version, and a read
                // of a swept version finds nothing; such an answer is not reported against that root.
                if (!generationLedger.stateRetained(snapshot.height())) {
                    throw queryFailure(AppQueryException.Code.UNAVAILABLE,
                            "App-chain state at the query's height was pruned during the query; retry");
                }
                return new AppQueryResult(
                        config.chainId(), machineId, snapshot.height(),
                        snapshot.stateRoot(), result);
            }
        }

        private void requestShutdown() {
            if (!accepting.compareAndSet(true, false)) {
                return;
            }
            AppQueryException unavailable = queryUnavailable();
            for (QueryTask task : List.copyOf(accepted)) {
                task.cancel(unavailable);
            }
            for (Runnable queued : executor.shutdownNow()) {
                if (queued instanceof QueryTask task) {
                    task.cancel(unavailable);
                }
            }
        }

        private void finished(QueryTask task) {
            accepted.remove(task);
        }

        private void logQueryPluginFailure(String stage, Throwable failure) {
            try {
                log.warn("App-chain '{}' query {} failed (errorType={})",
                        config.chainId(), stage, failure.getClass().getName());
            } catch (Throwable diagnosticFailure) {
                LifecycleFailures.rethrowIfProcessFatalReachable(diagnosticFailure);
            }
        }
    }

    /**
     * Direct executor task rather than FutureTask: process-fatal plugin errors
     * must still reach the worker's uncaught-error path after a caller timeout.
     */
    private static final class QueryTask implements Runnable {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int FINISHED = 2;

        private final QueryLane owner;
        private final String path;
        private final byte[] request;
        private final CompletableFuture<AppQueryResult> completion = new CompletableFuture<>();
        private final AtomicInteger state = new AtomicInteger(QUEUED);
        private final AtomicReference<AppQueryException> cancellation = new AtomicReference<>();
        private volatile Thread runner;

        private QueryTask(QueryLane owner, String path, byte[] request) {
            this.owner = owner;
            this.path = path;
            this.request = request.clone();
        }

        private CompletableFuture<AppQueryResult> completion() {
            return completion;
        }

        private void cancel(AppQueryException reason) {
            cancellation.compareAndSet(null, Objects.requireNonNull(reason, "reason"));
            if (state.compareAndSet(QUEUED, FINISHED)) {
                owner.executor.remove(this);
                completion.completeExceptionally(cancellation.get());
                owner.finished(this);
                return;
            }
            Thread activeRunner = runner;
            if (state.get() == RUNNING && activeRunner != null) {
                activeRunner.interrupt();
            }
        }

        @Override
        public void run() {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                return;
            }
            runner = Thread.currentThread();
            Throwable processFatal = null;
            try {
                AppQueryException cancellationFailure = cancellation.get();
                if (cancellationFailure != null) {
                    throw cancellationFailure;
                }
                AppQueryResult result = owner.execute(path, request, this);
                cancellationFailure = cancellation.get();
                if (cancellationFailure != null) {
                    throw cancellationFailure;
                }
                completion.complete(result);
            } catch (Throwable failure) {
                try {
                    LifecycleFailures.rethrowIfProcessFatalReachable(failure);
                } catch (Throwable fatal) {
                    processFatal = fatal;
                    completion.completeExceptionally(fatal);
                }
                if (processFatal == null) {
                    AppQueryException cancellationFailure = cancellation.get();
                    Throwable exposedFailure = cancellationFailure != null
                            ? cancellationFailure : failure;
                    AppQueryException exposed = exposedFailure instanceof AppQueryException queryException
                            ? queryException
                            : queryFailure(AppQueryException.Code.FAILED,
                                    "App-chain query failed", exposedFailure);
                    completion.completeExceptionally(exposed);
                }
            } finally {
                runner = null;
                state.set(FINISHED);
                owner.finished(this);
            }
            if (processFatal != null) {
                LifecycleFailures.rethrowIfProcessFatal(processFatal);
            }
        }

        private void throwIfCancelled() {
            AppQueryException cancellationFailure = cancellation.get();
            if (cancellationFailure != null) {
                throw cancellationFailure;
            }
        }
    }

    /** Root-fixed reader that fences retained access after callback return. */
    private static final class ExpiringQueryContext implements AppQueryContext {
        private final AppLedgerStore ledger;
        private final long committedHeight;
        private final byte[] stateRoot;
        private final AuthenticatedSnapshotRuntime authenticatedSnapshots;
        private boolean active = true;
        private int activeReads;

        private ExpiringQueryContext(
                AppLedgerStore ledger,
                long committedHeight,
                byte[] stateRoot,
                AuthenticatedSnapshotRuntime authenticatedSnapshots
        ) {
            this.ledger = Objects.requireNonNull(ledger, "ledger");
            this.committedHeight = committedHeight;
            this.stateRoot = Objects.requireNonNull(stateRoot, "stateRoot").clone();
            this.authenticatedSnapshots = authenticatedSnapshots;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            beginRead();
            try {
                byte[] keyCopy = Objects.requireNonNull(key, "key").clone();
                return ledger.stateGetAtHeight(committedHeight, stateRoot, keyCopy)
                        .map(byte[]::clone);
            } finally {
                endRead();
            }
        }

        @Override
        public byte[] stateRoot() {
            beginRead();
            try {
                return stateRoot.clone();
            } finally {
                endRead();
            }
        }

        @Override
        public long committedHeight() {
            beginRead();
            try {
                return committedHeight;
            } finally {
                endRead();
            }
        }

        @Override
        public java.util.OptionalLong committedBlockTimestampMs() {
            beginRead();
            try {
                return ledger.block(committedHeight)
                        .map(block -> java.util.OptionalLong.of(block.timestamp()))
                        .orElse(java.util.OptionalLong.empty());
            } finally {
                endRead();
            }
        }

        @Override
        public boolean authenticatedSnapshotOnline(String seriesId, long sequence) {
            beginRead();
            try {
                return authenticatedSnapshots != null
                        && authenticatedSnapshots.online(seriesId, sequence, committedHeight);
            } finally {
                endRead();
            }
        }

        @Override
        public Optional<byte[]> authenticatedSnapshotValue(
                String seriesId, long sequence, byte[] canonicalKey) {
            beginRead();
            try {
                if (authenticatedSnapshots == null) return Optional.empty();
                try {
                    return authenticatedSnapshots.value(seriesId, sequence,
                            Objects.requireNonNull(canonicalKey, "canonicalKey").clone(), committedHeight)
                            .map(byte[]::clone);
                } catch (AuthenticatedSnapshotDisputedException disputed) {
                    throw queryUnavailable();
                } catch (IllegalStateException availabilityChanged) {
                    throw queryUnavailable();
                }
            } finally {
                endRead();
            }
        }

        private synchronized void beginRead() {
            if (!active) {
                throw queryUnavailable();
            }
            activeReads++;
        }

        private void endRead() {
            synchronized (this) {
                activeReads--;
                if (!active && activeReads == 0) {
                    notifyAll();
                }
            }
        }

        private void expire() {
            boolean interrupted = false;
            synchronized (this) {
                active = false;
                while (activeReads != 0) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public Optional<Long> messageHeight(byte[] messageId) {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null ? currentLedger.messageHeight(messageId) : Optional.empty();
        });
    }

    // ------------------------------------------------------------------
    // Query surface (ADR 006 E3.3)
    // ------------------------------------------------------------------

    @Override
    public List<MessageRef> messagesByTopic(
            String topic, long fromHeight, int limit) {
        return generationUseOr(List.of(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.messagesByTopic(topic, fromHeight, Math.max(1, Math.min(limit, 1000)))
                    : List.of();
        });
    }

    @Override
    public List<MessageRef> messagesBySender(
            byte[] sender, long fromHeight, int limit) {
        if (sender == null || sender.length != 32)
            throw new IllegalArgumentException("sender must be a 32-byte Ed25519 public key");
        return generationUseOr(List.of(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.messagesBySender(sender, fromHeight, Math.max(1, Math.min(limit, 1000)))
                    : List.of();
        });
    }

    // ------------------------------------------------------------------
    // Effects (ADR app-layer/010 F12): consensus-tier read surface
    // ------------------------------------------------------------------

    @Override
    public List<EffectView> effects(long fromHeight, int limit) {
        return generationUseOr(List.of(), () -> {
            AppLedgerStore currentLedger = ledger;
            if (currentLedger == null) {
                return List.of();
            }
            return currentLedger.fxRecordsFrom(fromHeight, Math.max(1, Math.min(limit, 1000))).stream()
                    .map(EffectView::of)
                    .toList();
        });
    }

    @Override
    public Optional<EffectView> effect(long height, int ordinal) {
        return generationUseOr(Optional.empty(), () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.fxRecord(height, ordinal).map(EffectView::of)
                    : Optional.empty();
        });
    }

    @Override
    public EffectProofLookup effectProof(
            long height, int ordinal) {
        var unavailable = EffectProofLookup.notFound(0);
        return generationUseOr(unavailable, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.fxEffectProof(height, ordinal)
                    : unavailable;
        });
    }

    /** ADR-072 D8: the public document an effect executor product on this node serves under {@code name}. */
    @Override
    public Optional<String> effectDocument(String name) {
        EffectRuntime current = effectRuntime;
        return current == null ? Optional.empty() : current.publicDocument(name);
    }

    /** ADR-059 addition 12: the settings the state machine sees, co-signing as wired now. */
    @Override
    public Optional<AnchorPublicationSettings> anchorPublication() {
        return Optional.of(AnchorPublicationConfig.from(config, protocolMagic, scriptCoSigning()));
    }

    /** ADR-059 addition 14: this node's publication status, from the Cardano integration's publication worker. */
    @Override
    public Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus>
    anchorPublicationStatus() {
        return generationUseOr(Optional.empty(), this::anchorPublicationStatusWithinGeneration);
    }

    @Override
    public void setPublicationOverride(long untilMs, String reason) {
        requireGenerationUse(() -> {
            setPublicationOverrideWithinGeneration(untilMs, reason);
            return null;
        });
    }

    @Override
    public boolean clearPublicationOverride() {
        return requireGenerationUse(this::clearPublicationOverrideWithinGeneration);
    }

    protected Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus>
    anchorPublicationStatusWithinGeneration() {
        return Optional.empty();
    }

    protected void setPublicationOverrideWithinGeneration(long untilMs, String reason) {
        throw new UnsupportedOperationException("App-chain '" + config.chainId()
                + "' runs no state-publication check");
    }

    protected boolean clearPublicationOverrideWithinGeneration() {
        throw new UnsupportedOperationException("App-chain '" + config.chainId()
                + "' runs no state-publication check");
    }

    /** The ledger's directory; node-local caches (such as the publication spool) live next to it. */
    protected final Path ledgerDirectory() {
        return Path.of(ledgerPath);
    }

    /** ADR-059 addition 13: the outer machine's disclosure rules, for the anchor publication worker. */
    protected final List<DisclosureRule> publicationDisclosureRules() {
        return List.copyOf(Objects.requireNonNull(stateMachine.publicStatePrefixes(),
                "AppStateMachine.publicStatePrefixes returned null"));
    }

    /** ADR-059 addition 14: the outer machine's genesis checkpoint interval, empty when it publishes none. */
    protected final OptionalLong publicationCheckpointIntervalBlocks() {
        return Objects.requireNonNull(stateMachine.publicationCheckpointIntervalBlocks(),
                "AppStateMachine.publicationCheckpointIntervalBlocks returned null");
    }

    /**
     * ADR-059 D8g §7 (trigger c): the outer machine's preferred next anchor height above {@code anchoredHeight},
     * read from committed state and the state at {@code anchoredHeight}; empty for none or when it cannot be read.
     */
    protected final OptionalLong anchorTargetHint(long anchoredHeight) {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            return OptionalLong.empty();
        }
        AppLedgerStore.CommittedStateSnapshot snapshot = currentLedger.captureCommittedState();
        if (anchoredHeight < 1 || anchoredHeight > snapshot.height()) {
            return OptionalLong.empty();
        }
        byte[] anchoredRoot = currentLedger.block(anchoredHeight).map(AppBlock::stateRoot).orElse(null);
        if (anchoredRoot == null) {
            return OptionalLong.empty();
        }
        ExpiringQueryContext committed = new ExpiringQueryContext(
                currentLedger, snapshot.height(), snapshot.stateRoot(), null);
        ExpiringQueryContext anchored = new ExpiringQueryContext(currentLedger, anchoredHeight, anchoredRoot, null);
        try {
            OptionalLong hint = Objects.requireNonNull(stateMachine.anchorTargetHint(committed, anchored,
                    anchoredHeight), "AppStateMachine.anchorTargetHint returned null");
            return hint.isPresent() && hint.getAsLong() > anchoredHeight && hint.getAsLong() <= snapshot.height()
                    ? hint : OptionalLong.empty();
        } catch (RuntimeException failure) {
            log.warn("App-chain '{}' anchor target hint unreadable (errorType={})", config.chainId(),
                    failure.getClass().getName());
            return OptionalLong.empty();
        } finally {
            committed.expire();
            anchored.expire();
        }
    }

    @Override
    public OutcomeProofLookup outcomeProof(
            String source, byte[] lookupKey, OptionalLong recordHeight, OptionalInt ordinal,
            long rootHeight) {
        var unavailable = OutcomeProofLookup.of(
                OutcomeProofLookup.Status.NOT_INDEXED);
        return generationUseOr(unavailable, () -> {
            AppLedgerStore currentLedger = ledger;
            return currentLedger != null
                    ? currentLedger.outcomeProof(source, lookupKey, recordHeight, ordinal, rootHeight)
                    : unavailable;
        });
    }

    @Override
    public Map<String, Object> effectStats() {
        return generationUseOr(inactiveEffectStats(null), () -> {
            EffectRuntime currentFx = effectRuntime;
            AppLedgerStore currentLedger = ledger;
            return currentFx != null ? currentFx.stats() : inactiveEffectStats(currentLedger);
        });
    }

    private Map<String, Object> inactiveEffectStats(AppLedgerStore currentLedger) {
        Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("enabled", Boolean.parseBoolean(
                config.pluginSettings().getOrDefault("effects.enabled", "false")));
        stats.put("runtimeEnabled", false);
        stats.put("metricsGeneration", "inactive");
        stats.put("openOnChain", currentLedger != null ? currentLedger.fxOpenCount() : 0L);
        stats.put("expiredTotal", currentLedger != null ? currentLedger.fxExpiredCount() : 0L);
        stats.put("queueDepth", 0L);
        stats.put("inFlight", 0L);
        stats.put("statusCounts", Map.of());
        stats.put("resultBacklog", 0L);
        Map<String, Long> emptyBacklogByType = new java.util.LinkedHashMap<>();
        Map<String, Map<String, Number>> emptyLatencyByType = new java.util.LinkedHashMap<>();
        for (String type : effectMetricBuckets()) {
            emptyBacklogByType.put(type, 0L);
            emptyLatencyByType.put(type, Map.of("count", 0L, "totalMillis", 0L));
        }
        stats.put("resultBacklogByType", java.util.Collections.unmodifiableMap(emptyBacklogByType));
        stats.put("oldestPending", Map.of("height", 0L, "ageBlocks", 0L, "ageSeconds", 0d));
        stats.put("executionTotals", Map.of("confirmed", 0L, "failed", 0L, "parked", 0L));
        stats.put("latencyByType", java.util.Collections.unmodifiableMap(emptyLatencyByType));
        return java.util.Collections.unmodifiableMap(stats);
    }

    /** Stable metric buckets are available even before the local executor starts. */
    private List<String> effectMetricBuckets() {
        java.util.Set<String> configured = EffectRuntime.Settings.metricsTypesFrom(
                config.pluginSettings());
        if (configured.isEmpty()) {
            return List.of("all");
        }
        List<String> buckets = new ArrayList<>(new java.util.TreeSet<>(configured));
        buckets.add("other");
        return List.copyOf(buckets);
    }

    @Override
    public Optional<Map<String, Object>> effectRuntimeStatus(long height, int ordinal) {
        return generationUseOr(Optional.empty(), () -> {
            EffectRuntime currentFx = effectRuntime;
            return currentFx != null ? currentFx.statusOf(height, ordinal) : Optional.empty();
        });
    }

    @Override
    public boolean requeueEffect(long height, int ordinal) {
        return generationUseOr(false, () -> {
            EffectRuntime currentFx = effectRuntime;
            return currentFx != null && currentFx.requeue(height, ordinal);
        });
    }

    private boolean externalEffectsEnabled() {
        return Boolean.parseBoolean(
                config.pluginSettings().getOrDefault("effects.external.enabled", "false"));
    }

    @Override
    public List<PendingEffect> claimEffects(
            String executorId, java.util.Set<String> types, int max, long leaseSeconds) {
        return generationUseOr(List.of(), () -> {
            EffectRuntime currentFx = effectRuntime;
            if (currentFx == null || !externalEffectsEnabled()) {
                return List.of();
            }
            return currentFx.claim(executorId, types, max, leaseSeconds);
        });
    }

    @Override
    public boolean reportEffect(String executorId, long height, int ordinal, boolean success,
                                byte[] externalRef, String reason) {
        return generationUseOr(false, () -> {
            EffectRuntime currentFx = effectRuntime;
            return currentFx != null && externalEffectsEnabled()
                    && currentFx.report(executorId, height, ordinal, success, externalRef, reason);
        });
    }

    @Override
    public boolean cancelEffect(long height, int ordinal, String reason) {
        return generationUseOr(false, () -> cancelEffectWithinGeneration(height, ordinal, reason));
    }

    private boolean cancelEffectWithinGeneration(long height, int ordinal, String reason) {
        AppLedgerStore currentLedger = ledger;
        if (!running.get() || currentLedger == null || !config.sequencingEnabled()) {
            return false;
        }
        requireActiveMember();
        var record = currentLedger.fxRecord(height, ordinal).orElse(null);
        if (record == null || currentLedger.fxClosed(height, ordinal)
                || record.result() != ResultPolicy.CHAIN) {
            return false;
        }
        AppMsgPool.AddResult added = injectFxResult(new FxResultBody(
                FxResultBody.BODY_VERSION,
                height, ordinal,
                EffectOutcome.CANCELLED,
                truncateReason(reason), null));
        if (added == AppMsgPool.AddResult.FULL) {
            throw new PoolFullException("App-chain '" + config.chainId()
                    + "' pending pool is full — the cancellation was not submitted; retry later");
        }
        log.info("App-chain '{}' effect {}/{} CANCELLED by operator ({})",
                config.chainId(), height, ordinal, reason);
        return true;
    }

    // ------------------------------------------------------------------
    // Key rotation (ADR 006 E4.5): staged member add / re-threshold / retire.
    // Height-versioned: each change starts a NEW membership epoch effective
    // from tip+1, so historical blocks always verify against the epoch that
    // finalized them. Requires the app ledger (rotation state persists there);
    // gossip-only nodes must rotate via config. Operator-coordinated runbook
    // in the user guide.
    // ------------------------------------------------------------------

    private static final String META_MEMBER_EPOCHS = "member_epochs";
    private final Object rotationLock = new Object();

    private void loadMemberOverride(AppLedgerStore ledgerStore) {
        String encoded = ledgerStore.metaString(META_MEMBER_EPOCHS);
        if (encoded == null || encoded.isBlank()) {
            // No stored override: the configured membership, even if an earlier
            // start on this runtime loaded another ledger's membership
            group.load(List.of(new MemberGroup.Epoch(0, configuredMembers, config.threshold())));
            return;
        }
        group.load(MemberGroup.decode(encoded));
        log.info("App-chain '{}' membership epochs loaded: {} epoch(s), current {} member(s) @ threshold {}",
                config.chainId(), group.history().size(), group.size(), group.threshold());
        if (!group.contains(signer.publicKeyHex())) {
            log.warn("This node's key {} is NOT in the current member epoch — it can observe but "
                    + "its submissions/votes will be rejected by peers", signer.publicKeyHex());
        }
    }

    private AppLedgerStore requireLedgerForRotation() {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            throw new IllegalStateException("Member rotation requires the app ledger (sequencing "
                    + "node); on a gossip-only node update yano.app-chain.members config instead");
        }
        return currentLedger;
    }

    private void applyEpoch(AppLedgerStore ledgerStore, Set<String> members, int threshold) {
        CutoverMarker marker = cutoverMarker;
        if (marker != null && !CutoverMarker.ORIGIN_GENESIS.equals(marker.origin)
                && ledgerStore.tipHeight() <= marker.targetHeight) {
            // ADR-068 D7: the membership after the target is the one every member's cutover checked.
            throw new MembershipChangeRejectedException(MembershipChangeRejectedException.CUTOVER_TARGET_NOT_PASSED,
                    "This chain is at its cutover target height " + marker.targetHeight + "; finalize one block "
                            + "past the cutover target first");
        }
        requireCertifiable(members.size(), threshold);
        if (!observationSettings.admitsMembership(members, threshold)) {
            throw new IllegalArgumentException("Membership violates observation quorum or report bounds");
        }
        group.appendEpoch(ledgerStore.tipHeight() + 1, members, threshold);
        ledgerStore.metaPutString(META_MEMBER_EPOCHS, group.encode());
    }

    /**
     * The epochs a governed command can activate against: the one for the next
     * block and, when different, the newest scheduled one. Activation evaluates
     * the epoch in effect at its own height, which may be either.
     */
    private List<MemberGroup.Epoch> governedBaseEpochs() {
        MemberGroup.Epoch newest = group.history().getLast();
        AppLedgerStore currentLedger = ledger;
        MemberGroup.Epoch next = currentLedger != null
                ? group.epochAt(currentLedger.tipHeight() + 1) : newest;
        return next == newest ? List.of(newest) : List.of(next, newest);
    }

    /**
     * Refuse a governed membership command whose result could never certify a
     * block under {@code consensus.max-byzantine-members} (bloxbean/yano#163).
     * Activation applies the same rule deterministically; this check only
     * spares operators a command that would activate void.
     */
    /** ADR-068 D11: a membership change that would break the floor is refused before it persists or is submitted. */
    private void requireReserveFloor(int members) {
        String violation = AppChainEngine.reserveFloorViolation(config, members);
        if (violation != null) {
            throw new MembershipChangeRejectedException(
                    MembershipChangeRejectedException.REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET, violation);
        }
    }

    private void requireCertifiable(int members, int threshold) {
        requireReserveFloor(members);
        int faults = MemberGroup.maxByzantineMembers(config);
        String violation = MemberGroup.quorumViolation(members, threshold, faults);
        if (violation != null) {
            throw new MembershipChangeRejectedException(MembershipChangeRejectedException.QUORUM_INVALID,
                    "A " + threshold + "-of-" + members + " membership breaks the consensus quorum rules for "
                            + "consensus.max-byzantine-members=" + faults + " (" + violation + "); thresholds "
                            + "that certify " + members + " member(s): "
                            + MemberGroup.certifiableThresholds(members, faults)
                            + (governedMode() ? ". Change the threshold first and wait until it is active."
                                    : ". Pass the threshold with the member change, or change it first."));
        }
    }

    @Override
    public Set<String> members() {
        return group.members();
    }

    @Override
    public int effectiveThreshold() {
        return group.threshold();
    }

    @Override
    public void addMember(String publicKeyHex, int threshold) {
        requireGenerationUse(() -> {
            addMemberWithinGeneration(publicKeyHex, threshold);
            return null;
        });
    }

    private void addMemberWithinGeneration(String publicKeyHex, int threshold) {
        if (governedMode()) {
            requireNoGovernedThreshold(threshold);
            // Governed mode (008.3): this call SUBMITS a governance command —
            // the change activates once threshold-many members do the same
            String normalized = normalizeMemberKeys(Set.of(publicKeyHex)).iterator().next();
            for (MemberGroup.Epoch base : governedBaseEpochs()) {
                if (!base.members().contains(normalized)) {
                    requireCertifiable(base.members().size() + 1, base.threshold());
                }
            }
            submitGovernance(GovernedMembership.TOPIC,
                    GovernedMembership.encodeCommand(GovernedMembership.OP_ADD,
                    HexUtil.decodeHexString(normalized), 0, GovernedMembership.DEFAULT_ACTIVATION_LAG));
            return;
        }
        synchronized (rotationLock) {
            AppLedgerStore ledgerStore = requireLedgerForRotation();
            String normalized = normalizeMemberKeys(Set.of(publicKeyHex)).iterator().next();
            Set<String> updated = new HashSet<>(group.members());
            int newThreshold = staticThreshold(threshold);
            if (!updated.add(normalized)) {
                if (newThreshold == group.threshold()) {
                    return; // already a member — idempotent
                }
                throw new MembershipChangeRejectedException(MembershipChangeRejectedException.ALREADY_MEMBER,
                        normalized + " is already a member; change the threshold with admin/threshold");
            }
            applyEpoch(ledgerStore, updated, newThreshold);
            log.info("App-chain '{}' member ADDED: {} (epoch from height {}, {} member(s), threshold {})",
                    config.chainId(), normalized, ledgerStore.tipHeight() + 1, group.size(), group.threshold());
        }
    }

    @Override
    public void removeMember(String publicKeyHex, int threshold) {
        requireGenerationUse(() -> {
            removeMemberWithinGeneration(publicKeyHex, threshold);
            return null;
        });
    }

    private void removeMemberWithinGeneration(String publicKeyHex, int threshold) {
        if (governedMode()) {
            requireNoGovernedThreshold(threshold);
            String normalized = normalizeMemberKeys(Set.of(publicKeyHex)).iterator().next();
            for (MemberGroup.Epoch base : governedBaseEpochs()) {
                if (base.members().contains(normalized)) {
                    requireCertifiable(base.members().size() - 1, base.threshold());
                }
            }
            submitGovernance(GovernedMembership.TOPIC,
                    GovernedMembership.encodeCommand(GovernedMembership.OP_REMOVE,
                    HexUtil.decodeHexString(normalized), 0, GovernedMembership.DEFAULT_ACTIVATION_LAG));
            return;
        }
        synchronized (rotationLock) {
            AppLedgerStore ledgerStore = requireLedgerForRotation();
            String normalized = normalizeMemberKeys(Set.of(publicKeyHex)).iterator().next();
            if (normalized.equals(consensusProfile.fixedProposer())) {
                throw new IllegalArgumentException("Cannot remove the fixed proposer: it is part of the chain's "
                        + "consensus profile (ADR-073 D9) and is fixed for the chain's life");
            }
            Set<String> updated = new HashSet<>(group.members());
            if (!updated.remove(normalized)) {
                throw new IllegalArgumentException("Not a member: " + normalized);
            }
            applyEpoch(ledgerStore, updated, staticThreshold(threshold));
            log.info("App-chain '{}' member RETIRED: {} (epoch from height {}, {} member(s), threshold {})",
                    config.chainId(), normalized, ledgerStore.tipHeight() + 1, group.size(), group.threshold());
        }
    }

    /** A static member change's threshold: {@code 0} keeps the current one; applyEpoch checks the result. */
    private int staticThreshold(int threshold) {
        return threshold == 0 ? group.threshold() : threshold;
    }

    /** Governed membership changes the threshold by its own command: a member change carries none. */
    private static void requireNoGovernedThreshold(int threshold) {
        if (threshold != 0) {
            throw new IllegalArgumentException("In governed mode a member change carries no threshold; "
                    + "change it with admin/threshold");
        }
    }

    @Override
    public void setThreshold(int threshold) {
        requireGenerationUse(() -> {
            setThresholdWithinGeneration(threshold);
            return null;
        });
    }

    private void setThresholdWithinGeneration(int threshold) {
        if (governedMode()) {
            if (threshold < 1) {
                throw new IllegalArgumentException("Threshold must be >= 1");
            }
            for (MemberGroup.Epoch base : governedBaseEpochs()) {
                requireCertifiable(base.members().size(), threshold);
            }
            submitGovernance(GovernedMembership.TOPIC,
                    GovernedMembership.encodeCommand(GovernedMembership.OP_SET_THRESHOLD,
                    null, threshold, GovernedMembership.DEFAULT_ACTIVATION_LAG));
            return;
        }
        synchronized (rotationLock) {
            AppLedgerStore ledgerStore = requireLedgerForRotation();
            if (threshold < 1 || threshold > group.size()) {
                throw new IllegalArgumentException("Threshold must be in [1, " + group.size() + "]");
            }
            applyEpoch(ledgerStore, group.members(), threshold);
            log.info("App-chain '{}' threshold set to {} (epoch from height {}, {} member(s))",
                    config.chainId(), threshold, ledgerStore.tipHeight() + 1, group.size());
        }
    }

    /**
     * Submit this member's approval to cancel the pending {@code membership.anchor-handoff}
     * change (ADR-059 D8b). The cancel names the pending change's committed height and takes
     * effect once the current threshold of members approves the identical command; it then
     * clears exactly that pending change. Returns the committed height being cancelled.
     *
     * @throws IllegalStateException when no handoff is pending on this node
     */
    @Override
    public long cancelPendingMembershipHandoff() {
        return requireGenerationUse(() -> {
            GovernedMembership governed = governedMembership;
            MembershipHandoff handoff = governed == null ? null : governed.pendingHandoff().orElse(null);
            if (handoff == null) {
                throw new IllegalStateException("No membership anchor handoff is pending");
            }
            submitGovernance(GovernedMembership.TOPIC,
                    GovernedMembership.encodeCancelHandoff(handoff.committedHeight()));
            return handoff.committedHeight();
        });
    }

    @Override
    public void resetMembers() {
        requireGenerationUse(() -> {
            resetMembersWithinGeneration();
            return null;
        });
    }

    private void resetMembersWithinGeneration() {
        if ("governed".equalsIgnoreCase(config.pluginSettings().getOrDefault(
                "machines.composite.profile-mode", "fixed"))) {
            throw new IllegalStateException(
                    "membership reset is disabled while composite profile governance is active");
        }
        if (governedMode()) {
            log.warn("App-chain '{}': BREAK-GLASS membership reset on a GOVERNED chain — this "
                    + "node-local override deviates from chain-derived membership until the next "
                    + "governed change (ADR 008.3 §2.4)", config.chainId());
        }
        synchronized (rotationLock) {
            AppLedgerStore ledgerStore = requireLedgerForRotation();
            // Re-adopt the static config as a NEW epoch (history preserved so
            // pre-reset blocks still verify) — the escape hatch when a persisted
            // rotation must yield to a config change (e.g. proposer rotation).
            applyEpoch(ledgerStore, normalizeMemberKeys(config.memberKeysHex()), config.threshold());
            log.info("App-chain '{}' membership RESET to config (epoch from height {}, {} member(s), threshold {})",
                    config.chainId(), ledgerStore.tipHeight() + 1, group.size(), group.threshold());
        }
    }

    // ------------------------------------------------------------------
    // Admin operations (ADR 006 E5.4) — node-local, no consensus change
    // ------------------------------------------------------------------

    private final java.util.concurrent.atomic.AtomicBoolean submissionsPaused =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override
    public void pauseSubmissions() {
        if (submissionsPaused.compareAndSet(false, true)) {
            log.info("App-chain '{}' local submissions PAUSED (admin)", config.chainId());
        }
    }

    @Override
    public void resumeSubmissions() {
        if (submissionsPaused.compareAndSet(true, false)) {
            log.info("App-chain '{}' local submissions RESUMED (admin)", config.chainId());
        }
    }

    @Override
    public boolean submissionsPaused() {
        return submissionsPaused.get();
    }

    @Override
    public int drainPool() {
        return requireGenerationUse(() -> {
            int dropped;
            ownSequenceOrder.lock(); // serializes with own-message pooling and re-sequencing (lock order: own, pool)
            try {
                dropped = pool.clear();
                ownPending.clearPending(); // drained on purpose: nothing drained is sequenced again
            } finally {
                ownSequenceOrder.unlock();
            }
            log.info("App-chain '{}' pool drained: {} pending message(s) dropped (admin)",
                    config.chainId(), dropped);
            return dropped;
        });
    }

    @Override
    public boolean forceAnchor() {
        return generationUseOr(false, this::forceAnchorWithinGeneration);
    }





    @Override
    public Map<String, Object> dropUnreadableHistory(long from, long to) {
        return requireGenerationUse(() -> {
            AppLedgerStore currentLedger = ledger;
            StateHistoryQueue queue = currentLedger == null ? null : currentLedger.stateHistory().orElse(null);
            if (queue == null) {
                throw new UnsupportedOperationException("App-chain '" + config.chainId() + "' keeps no state "
                        + "history archive");
            }
            StateHistoryQueue.SkipNote note;
            try {
                note = queue.dropUnreadable(from, to);
            } catch (org.rocksdb.RocksDBException failure) {
                throw new IllegalStateException("reading the state history queue failed: " + failure.getMessage(),
                        failure);
            }
            currentLedger.stateHistorySealer().ifPresent(StateHistorySealer::checkSoon);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("from", note.from());
            result.put("to", note.to());
            result.put("reason", note.reason());
            return result;
        });
    }

    @Override
    public long snapshot(String snapshotPath) {
        return requireGenerationUse(() -> snapshotWithinGeneration(snapshotPath));
    }

    private long snapshotWithinGeneration(String snapshotPath) {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            throw new IllegalStateException("App chain has no ledger (sequencing disabled)");
        }
        requireNotFollower();
        // Signed manifest binds the checkpoint to its certified tip (008.1 I1.7).
        // Tip, root, membership and anchor are read from the checkpoint itself:
        // the live ledger may already have committed past it.
        AppLedgerStore.CheckpointTip tip = currentLedger.createSnapshot(snapshotPath,
                List.of(META_MEMBER_EPOCHS, AnchorConfirmations.META_KEY));
        SnapshotManifest.write(java.nio.file.Path.of(snapshotPath),
                config.chainId(), tip.height(), tip.blockHash(), tip.stateRoot(),
                tip.metaBytes(META_MEMBER_EPOCHS),
                tip.metaBytes(AnchorConfirmations.META_KEY),
                tip.columnFamilies(),
                stateCommitmentIdentity,
                signer);
        return tip.height();
    }

    /** Blocks handed to the catch-up path per step of an archive replay. */
    static final int ARCHIVE_REPLAY_BATCH = 64;
    /** An archive replay fails when one batch does not finish in this long. */
    static final long ARCHIVE_REPLAY_STALL_MS = 30_000;

    @Override
    public ArchiveReplay replayFromArchive(String sourcePath, long toHeight) {
        if (sourcePath == null || sourcePath.isBlank()) {
            throw new IllegalArgumentException("An archive ledger path is required");
        }
        if (toHeight < 0) {
            throw new IllegalArgumentException("toHeight must be 0 (the archive's tip) or a height");
        }
        return requireGenerationUse(() -> replayFromArchiveWithinGeneration(sourcePath, toHeight));
    }

    private ArchiveReplay replayFromArchiveWithinGeneration(String sourcePath, long toHeight) {
        AppLedgerStore currentLedger = ledger;
        AppChainEngine currentEngine = engine;
        if (currentLedger == null || currentEngine == null) {
            throw new IllegalStateException("App chain has no ledger or sequencer (sequencing disabled)");
        }
        long started = System.nanoTime();
        long from = currentLedger.tipHeight() + 1;
        try (AppLedgerStore.ArchiveBlocks source = AppLedgerStore.ArchiveBlocks.open(sourcePath)) {
            long sourceTip = source.tipHeight();
            if (toHeight > sourceTip) {
                throw new IllegalArgumentException("toHeight " + toHeight + " is above the archive ledger's tip "
                        + sourceTip);
            }
            long target = toHeight == 0 ? sourceTip : toHeight;
            // The archive must continue this node's chain: the same block where the replay resumes (or at the
            // target, when this node already holds it, for a retried replay).
            requireArchiveBlock(currentLedger, source, Math.min(currentLedger.tipHeight(), target));
            while (true) {
                // One tip read per batch: catch-up may finalize the target meanwhile, and then the final check
                // below decides.
                long next = currentLedger.tipHeight() + 1;
                if (next > target) {
                    break;
                }
                List<byte[]> blocks = source.blockBytesRange(next,
                        Math.min(target, next + ARCHIVE_REPLAY_BATCH - 1));
                if (blocks.isEmpty()) {
                    throw new IllegalStateException("The archive ledger has no replayable block at height " + next
                            + " (it replays from height " + source.firstReplayableHeight() + " to "
                            + sourceTip + ")");
                }
                long last = next + blocks.size() - 1;
                AppChainEngine.CertifiedBatch batch = awaitReplayedBatch(currentEngine.replayCertifiedBlocks(blocks),
                        next, currentLedger::tipHeight, ARCHIVE_REPLAY_STALL_MS);
                if (!batch.complete()) {
                    throw new IllegalStateException("Archive replay stopped at height " + batch.stoppedAt()
                            + ": the catch-up path did not apply the block (see the catch-up log)");
                }
                // A block this node already held (finalized meanwhile by its own members) must be the archive's.
                requireArchiveBlock(currentLedger, source, last);
            }
            requireArchiveBlock(currentLedger, source, target);
            // The result names the last block compared with the archive, not a tip that moved on since.
            long blocks = Math.max(0, target - from + 1);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            log.info("App-chain '{}' replayed {} block(s) from the archive ledger, heights {}..{} in {} ms",
                    config.chainId(), blocks, from, target, elapsed);
            return new ArchiveReplay(from, target, blocks, elapsed);
        }
    }

    /** This node's block at {@code height} is the archive's; height 0 (genesis) always is. */
    private static void requireArchiveBlock(AppLedgerStore currentLedger, AppLedgerStore.ArchiveBlocks source,
                                            long height) {
        if (height <= 0) {
            return;
        }
        byte[] local = currentLedger.block(height).map(AppBlockCodec::blockHash).orElse(null);
        byte[] archived = source.blockHash(height).orElse(null);
        if (local == null || archived == null) {
            throw new IllegalStateException("Archive replay cannot compare the block at height " + height
                    + " (" + (local == null ? "this node" : "the archive ledger") + " does not hold it)");
        }
        if (!Arrays.equals(local, archived)) {
            throw new IllegalStateException("The archive ledger's block at height " + height
                    + " differs from this node's: it is not this chain's history");
        }
    }

    /**
     * Waits for a replayed batch. A slow batch is fine while it makes progress: the wait fails only when the local
     * tip did not move during a whole {@code stallMs}.
     */
    static AppChainEngine.CertifiedBatch awaitReplayedBatch(
            java.util.concurrent.CompletableFuture<AppChainEngine.CertifiedBatch> batch, long next,
            java.util.function.LongSupplier tip, long stallMs) {
        long seen = tip.getAsLong();
        while (true) {
            try {
                return batch.get(stallMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Archive replay interrupted at height " + next, e);
            } catch (java.util.concurrent.TimeoutException e) {
                long now = tip.getAsLong();
                if (now <= seen) {
                    throw new IllegalStateException("Archive replay made no progress for " + stallMs
                            + " ms in the batch from height " + next + " (local tip " + now + ")", e);
                }
                seen = now;
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IllegalStateException("Archive replay failed at height " + next, e.getCause());
            }
        }
    }

    @Override
    public Optional<EvidenceBundle> evidence(byte[] messageId) {
        return generationUseOr(Optional.empty(), () -> evidenceWithinGeneration(messageId,
                latestAnchorCommitmentWithinGeneration().orElse(null)));
    }

    /**
     * The evidence bundle of a message, L1-linked to {@code anchor} (the newest confirmed anchor, as
     * {@link #latestAnchorCommitmentWithinGeneration} reports it; {@code null} for none) when it covers the message.
     * The proof package passes the anchor it names itself, so both name the same confirmation.
     */
    private Optional<EvidenceBundle>
            evidenceWithinGeneration(byte[] messageId, AppAnchorCommitment anchor) {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            return Optional.empty();
        }
        Optional<Long> heightOpt = currentLedger.messageHeight(messageId);
        if (heightOpt.isEmpty()) {
            return Optional.empty();
        }
        long messageHeight = heightOpt.get();

        // Evidence verifies against the epoch in effect at the message's height
        MemberGroup.Epoch epoch = group.epochAt(messageHeight);
        List<String> members = new ArrayList<>(epoch.members());
        long anchoredHeight = anchor == null ? 0L : anchor.anchoredHeight();
        byte[] anchoredBlockHash = anchor == null ? null : anchor.blockHash();
        String anchorTx = anchor == null ? null : anchor.transactionHash();
        long anchorSlot = anchor == null ? 0L : anchor.l1Slot();

        List<AppBlock> blocks = new ArrayList<>();
        EvidenceBundle.AnchorRef anchorRef = null;

        // Include the anchor's prev-hash chain only when the anchor covers this
        // message AND the chain is bounded — an old message under a far-advanced
        // anchor would otherwise materialize a huge bundle (guard against OOM).
        // The record still verifies as finalized; it just isn't L1-linked here.
        boolean haveAnchor = anchoredHeight >= messageHeight
                && anchoredBlockHash != null && anchoredBlockHash.length > 0
                && anchorTx != null && !anchorTx.isBlank();
        // The anchor chain must stay within ONE membership epoch — a rotation
        // inside the range would need per-block member sets in the bundle.
        boolean sameEpoch = haveAnchor && group.epochAt(anchoredHeight) == epoch;
        boolean anchored = haveAnchor && sameEpoch
                && evidenceChainFits(messageHeight, anchoredHeight);
        if (haveAnchor && !anchored) {
            log.debug("Evidence for message at height {} omits anchor chain: gap {} reaches/exceeds {}",
                    messageHeight, anchoredHeight - messageHeight, MAX_EVIDENCE_CHAIN_BLOCKS);
        }
        long evidenceByteLimit = Math.min(config.blockMaxBytes(),
                EvidenceBundle.MAX_TOTAL_BLOCK_CBOR_BYTES);
        if (anchored) {
            long accumulatedBytes = 0;
            for (long h = messageHeight; ; h++) {
                Optional<AppBlock> block = currentLedger.block(h);
                if (block.isEmpty()) {
                    return Optional.empty();
                }
                int encodedBytes;
                try {
                    encodedBytes = AppBlockCodec.serialize(block.get()).length;
                } catch (RuntimeException malformed) {
                    return Optional.empty();
                }
                if (!evidenceBytesFit(accumulatedBytes, encodedBytes,
                        evidenceByteLimit)) {
                    log.debug("Evidence for message at height {} omits anchor chain: "
                                    + "canonical segment exceeds {} bytes",
                            messageHeight, evidenceByteLimit);
                    anchored = false;
                    blocks.clear();
                    break;
                }
                accumulatedBytes += encodedBytes;
                blocks.add(block.get());
                if (h == anchoredHeight) {
                    break;
                }
            }
        }
        if (!anchored) {
            Optional<AppBlock> block = currentLedger.block(messageHeight);
            if (block.isEmpty()) {
                return Optional.empty();
            }
            int encodedBytes;
            try {
                encodedBytes = AppBlockCodec.serialize(block.get()).length;
            } catch (RuntimeException malformed) {
                return Optional.empty();
            }
            if (!evidenceBytesFit(0, encodedBytes, evidenceByteLimit)) {
                return Optional.empty();
            }
            blocks.add(block.get());
        }
        // A history prune during the reads may have dropped the target block's message ids (ADR-071 D9): answer as
        // pruned, which the history routes turn into 410, rather than a bundle that cannot prove the message. A
        // stripped body is fine: the block still lists the id, and the evidence verifies without the content.
        if (messageHeight <= currentLedger.historyPruneCursor()) {
            return Optional.empty();
        }
        String requested = HexUtil.encodeHexString(messageId);
        if (blocks.getFirst().messages().stream()
                .noneMatch(message -> message.getMessageIdHex().equalsIgnoreCase(requested))) {
            throw new IllegalStateException("the block at height " + messageHeight + " does not hold message "
                    + requested + " that the id index places there");
        }
        if (anchored) {
            anchorRef = new EvidenceBundle.AnchorRef(
                    anchoredHeight, HexUtil.encodeHexString(anchoredBlockHash), anchorTx, anchorSlot);
        }

        return Optional.of(new EvidenceBundle(
                config.chainId(), HexUtil.encodeHexString(messageId), blocks, members,
                epoch.threshold(), anchorRef,
                new StateSnapshot(stateCommitmentIdentity,
                        blocks.getLast().height(), blocks.getLast().stateRoot())));
    }

    private static final long MAX_EVIDENCE_CHAIN_BLOCKS = 4096;

    static boolean evidenceChainFits(long messageHeight, long anchoredHeight) {
        return messageHeight >= 1 && anchoredHeight >= messageHeight
                && anchoredHeight - messageHeight < MAX_EVIDENCE_CHAIN_BLOCKS;
    }

    static boolean evidenceBytesFit(long accumulated, long next, long limit) {
        return accumulated >= 0 && next >= 0 && limit >= 0
                && next <= limit && accumulated <= limit - next;
    }

    @Override
    public Map<String, Object> status() {
        var generationUse = generationUseGate.tryAcquire();
        try (generationUse) {
            if (!generationUse.admitted()) {
                return stoppedStatus();
            }
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("chainId", config.chainId());
        status.put("consensusProfile", consensusProfileStatus());
        status.put("stateCommitment", stateCommitmentStatus());
        status.put("storage", storageStatus());
        status.put("memberKey", signer.publicKeyHex());
        status.put("members", group.size());
        status.put("threshold", group.threshold());
        status.put("membershipMode", governedMode() ? "governed" : "static");
        GovernedMembership governedStatus = governedMembership;
        if (governedStatus != null && governedStatus.handoffGated()) {
            Map<String, Object> handoff = new LinkedHashMap<>();
            handoff.put("gate", "l1-stable-anchor");
            governedStatus.pendingHandoff().ifPresent(pendingChange -> {
                handoff.put("pendingCommittedHeight", pendingChange.committedHeight());
                handoff.put("pendingThreshold", pendingChange.threshold());
                handoff.put("pendingMembers", List.copyOf(new java.util.TreeSet<>(pendingChange.members())));
            });
            status.put("membershipHandoff", Map.copyOf(handoff));
        }
        status.put("membershipEpochFromHeight", group.currentFromHeight());
        long nextHeight = tipHeight() + 1;
        status.put("membershipEpochActive", group.currentFromHeight() <= nextHeight);
        status.put("membershipActiveMembers", group.membersAt(nextHeight).size());
        status.put("membershipActiveThreshold", group.thresholdAt(nextHeight));
        status.put("memberActiveForNextBlock", group.containsAt(signer.publicKeyHex(), nextHeight));
        status.put("running", running.get());
        status.put("sequencing", config.sequencingEnabled());
        status.put("configuredBlockIntervalMs", config.blockIntervalMs());
        ObservationRuntime observationsRuntime = genericObservationRuntime;
        if (observationsRuntime != null) {
            Map<String, Object> observations = new LinkedHashMap<>(observationsRuntime.status());
            observations.put("ready", observationsRuntime.ready());
            observations.put("preview", true);
            status.put("genericObservations", observations);
        }
        if (config.sequencingEnabled()) {
            AppChainEngine currentEngine = engine;
            Map<String, Object> sequencer = currentEngine != null
                    ? new LinkedHashMap<>(currentEngine.sequencerStatus()) : new LinkedHashMap<>();
            status.put("role", signer.publicKeyHex().equalsIgnoreCase(scheduledProposer(sequencer))
                    ? "proposer" : group.containsFrom(signer.publicKeyHex(), nextHeight) ? "member" : "follower");
            if (currentEngine != null) {
                sequencer.put("splitVotesObserved", currentEngine.splitVotesObserved());
            }
            status.put("sequencer", sequencer);
            status.put("tipHeight", tipHeight());
            status.put("stateRoot", HexUtil.encodeHexString(stateRoot()));
            status.put("stateMachine", stateMachine.id());
            status.put("capabilityManifest", capabilityManifest());
            Map<String, Object> machineStatus = stateMachine.operationalStatus();
            if (machineStatus != null && !machineStatus.isEmpty()) {
                status.put("stateMachineStatus", Map.copyOf(machineStatus));
            }
        }
        appendIntegrationStatus(status);
        Map<String, String> activations = transitionActivationSettings(config.pluginSettings());
        if (!activations.isEmpty()) {
            // Transition activations apply to all state-machine/kernel logic,
            // not only effects. Keep this top-level so operators can compare
            // members even while effects.enabled=false (ADR-010.1 §2.3).
            status.put("activations", activations);
        }
        // Effects (ADR-010 F12 / 010.1 §2.3): the PARSED consensus-affecting
        // settings (single source of truth: EffectsSettings) and activation
        // entries, so operators can eyeball-compare members before an
        // activation height arrives.
        if (effectsSettings.enabled()) {
            Map<String, Object> effectsStatus = new LinkedHashMap<>();
            effectsStatus.put("enabled", true);
            effectsStatus.put("maxPerBlock", effectsSettings.maxPerBlock());
            effectsStatus.put("maxPayloadBytes", effectsSettings.maxPayloadBytes());
            effectsStatus.put("maxExpiryBlocks", effectsSettings.maxExpiryBlocks());
            effectsStatus.put("defaultGate", effectsSettings.defaultGate().name());
            effectsStatus.put("outcomeCommitment", effectsSettings.outcomeCommitment().name());
            effectsStatus.put("strictReservedPrefix", effectsSettings.strictReservedPrefix());
            AppLedgerStore currentLedger = ledger;
            if (currentLedger != null) {
                effectsStatus.put("openCount", currentLedger.fxOpenCount());
            }
            // Preserve the nested field for existing effects-status consumers.
            if (!activations.isEmpty()) {
                effectsStatus.put("activations", activations);
            }
            EffectRuntime currentFx = effectRuntime;
            if (currentFx != null) {
                effectsStatus.put("executor", currentFx.stats());
            }
            status.put("effects", effectsStatus);
        }
        AuthenticatedSnapshotSettings snapshots = AuthenticatedSnapshotSettings.from(config);
        if (snapshots.enabled()) {
            status.put("authenticatedSnapshots", authenticatedSnapshotStatus());
        }
        if (!sinkRunners.isEmpty()) {
            Map<String, Object> sinks = new LinkedHashMap<>();
            Map<String, Object> webhooks = new LinkedHashMap<>(); // back-compat (keyed by URL)
            for (SinkRunner runner : sinkRunners) {
                Map<String, Object> sinkStatus = new LinkedHashMap<>();
                sinkStatus.put("cursor", runner.cursor());
                sinkStatus.put("delivered", runner.deliveredCount());
                sinkStatus.put("lagBlocks", Math.max(0, tipHeight() - runner.cursor()));
                sinkStatus.put("failureCount", runner.failureCount());
                String errorType = runner.lastErrorType();
                sinkStatus.put("state", errorType == null ? "ACTIVE" : "DEGRADED");
                if (errorType != null) {
                    // Retain the legacy key but expose only the exception class;
                    // plugin messages may contain credentials/config values.
                    sinkStatus.put("lastError", errorType);
                    sinkStatus.put("lastErrorType", errorType);
                }
                sinks.put(runner.id(), sinkStatus);
                if (runner.id().startsWith("webhook:")) {
                    webhooks.put(runner.id().substring("webhook:".length()), sinkStatus);
                }
            }
            status.put("sinks", sinks);
            if (!webhooks.isEmpty()) {
                status.put("webhooks", webhooks); // pre-Wave-2 consumers
            }
        }
        if (!sinkActivationFailures.isEmpty()) {
            Map<String, Object> failures = new java.util.TreeMap<>();
            sinkActivationFailures.forEach((scheme, errorType) -> failures.put(
                    scheme, Map.of("state", "FAILED", "errorType", errorType)));
            status.put("sinkActivationFailures", Map.copyOf(failures));
        }
        status.put("poolSize", pool.size());
        status.put("poolCapacity", pool.capacity());
        status.put("poolLocalSubmitLimit", localSubmitLimit);
        status.put("parallelExecution", parallelExecutionStatus());
        status.put("ownMessages", Map.of(
                "pending", ownPending.pendingCount(),
                "aliases", ownPending.aliasCount(),
                "resequenced", resequencedCount.get()));
        status.put("submissionsPaused", submissionsPaused.get());
        status.put("submitted", submittedCount.get());
        status.put("received", receivedCount.get());
        status.put("relayed", relayedCount.get());
        status.put("duplicates", duplicateCount.get());
        status.put("seenIds", seenMessageIds.size());
        Map<String, Long> drops = new LinkedHashMap<>();
        for (var dropEntry : dropCounters.entrySet()) {
            drops.put(dropEntry.getKey(), dropEntry.getValue().get());
        }
        status.put("drops", drops);
        status.put("admissionRejections", Map.of(
                "APPLICATION_REJECTED", admissionRejectedCount.get()));
        status.put("admissionUnavailable", Map.of(
                "CALLBACK_FAILED", admissionFailedCount.get(),
                "STATE_UNAVAILABLE", admissionUnavailableCount.get()));
        if (config.l1StabilityDepth() > 0) {
            status.put("l1RefDeferrals", l1RefDeferralsCount());
        }
        // Block timing + stall flag (008.1 I1.8)
        long lastBlockAt = lastBlockAtMillis;
        if (lastBlockAt > 0) {
            status.put("lastBlockAtMillis", lastBlockAt);
        }
        synchronized (recentBlockIntervals) {
            if (!recentBlockIntervals.isEmpty()) {
                status.put("blockIntervalMs", Math.round(recentBlockIntervals.stream()
                        .mapToLong(Long::longValue).average().orElse(0)));
            }
        }
        status.put("stalled", bestPeerTip > tipHeight()
                && System.currentTimeMillis() - lastProgressAt > STALL_WINDOW_MS);
        status.put("storedMessages", recentMessages.size());
        Map<String, Boolean> peers = new LinkedHashMap<>();
        Map<String, String> peerTransports = new LinkedHashMap<>();
        for (AppPeerLink peerClient : peerClients) {
            peers.put(peerClient.peerId(), peerClient.isConnected());
            peerTransports.put(peerClient.peerId(), peerClient.transport());
        }
        status.put("peers", peers);
        status.put("peerTransports", peerTransports);
        // ADR-060: per-peer outbound queue depths (agent ordinary lane, priority lane, held back, replay cache).
        Map<String, Object> peerQueues = new LinkedHashMap<>();
        for (AppPeerLink peerClient : peerClients) {
            try {
                peerQueues.put(peerClient.peerId(), peerClient.queueStatus().toStatus());
            } catch (RuntimeException failure) {
                peerQueues.put(peerClient.peerId(), AppPeerLink.QueueStatus.EMPTY.toStatus());
            }
        }
        status.put("peerQueues", peerQueues);
        CatchUpReply reply = lastCatchUpReply;
        status.put("catchUp", Map.of("lastReplyPeer", reply.peer(), "lastReplyBlocks", reply.blocks(),
                "emptyReplies", emptyCatchUpReplies.get()));
        return status;
        }
    }

    private Map<String, Object> stoppedStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("chainId", config.chainId());
        status.put("consensusProfile", consensusProfileStatus());
        status.put("stateCommitment", stateCommitmentStatus());
        status.put("storage", storageStatus());
        status.put("memberKey", signer.publicKeyHex());
        status.put("members", group.size());
        status.put("threshold", group.threshold());
        status.put("running", false);
        status.put("sequencing", config.sequencingEnabled());
        status.put("configuredBlockIntervalMs", config.blockIntervalMs());
        status.put("tipHeight", 0L);
        status.put("stateRoot", HexUtil.encodeHexString(new byte[32]));
        status.put("stateMachine", stateMachine.id());
        status.put("capabilityManifest", capabilityManifest());
        Map<String, Object> machineStatus = stateMachine.operationalStatus();
        if (machineStatus != null && !machineStatus.isEmpty()) {
            status.put("stateMachineStatus", Map.copyOf(machineStatus));
        }
        status.put("poolSize", pool.size());
        status.put("poolCapacity", pool.capacity());
        status.put("submissionsPaused", submissionsPaused.get());
        status.put("peers", Map.of());
        status.put("peerTransports", Map.of());
        status.put("peerQueues", Map.of());
        // Consensus-affecting configuration remains observable before the
        // first start and between generations. This branch must stay
        // resource-free because the ledger and plugin products may already be
        // closed, but operators still need the same transition/effect values
        // when comparing members prior to activation.
        Map<String, String> activations = transitionActivationSettings(
                config.pluginSettings());
        if (!activations.isEmpty()) {
            status.put("activations", activations);
        }
        if (effectsSettings.enabled()) {
            Map<String, Object> effectsStatus = new LinkedHashMap<>();
            effectsStatus.put("enabled", true);
            effectsStatus.put("maxPerBlock", effectsSettings.maxPerBlock());
            effectsStatus.put("maxPayloadBytes", effectsSettings.maxPayloadBytes());
            effectsStatus.put("maxExpiryBlocks", effectsSettings.maxExpiryBlocks());
            effectsStatus.put("defaultGate", effectsSettings.defaultGate().name());
            effectsStatus.put("outcomeCommitment", effectsSettings.outcomeCommitment().name());
            effectsStatus.put("strictReservedPrefix", effectsSettings.strictReservedPrefix());
            if (!activations.isEmpty()) {
                effectsStatus.put("activations", activations);
            }
            status.put("effects", effectsStatus);
        }
        return status;
    }

    private Map<String, Object> consensusProfileStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("schemaVersion", consensusProfile.schemaVersion());
        status.put("digest", HexUtil.encodeHexString(
                AppChainConsensusProfileCommitment.digest(consensusProfile)));
        status.put("maxMessageBytes", consensusProfile.maxMessageBytes());
        status.put("maxBlockMessages", consensusProfile.maxBlockMessages());
        status.put("maxBlockBytes", consensusProfile.maxBlockBytes());
        status.put("l1StabilityDepth", consensusProfile.l1StabilityDepth());
        status.put("blockMaxForwardSkewMs", consensusProfile.blockMaxForwardSkewMs());
        if (consensusProfile.blockBackwardSkewBounded()) {
            status.put("blockMaxBackwardSkewMs", consensusProfile.blockMaxBackwardSkewMs());
        }
        status.put("enforceSenderSeq", consensusProfile.enforceSenderSeq());
        status.put("effectsEnabled", consensusProfile.effectsEnabled());
        status.put("sequencerMode", consensusProfile.sequencerMode());
        if (consensusProfile.fixedSequencer()) {
            status.put("fixedProposer", consensusProfile.fixedProposer());
        }
        return status;
    }

    /**
     * The storage tier (ADR-071 D9): what this node keeps, where its windows start, and the archive warning (Q8).
     * Node-local, never consensus.
     */
    private Map<String, Object> storageStatus() {
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("tier", storageTier.tier().wire());
        storage.put("trieVersions", storageTier.trieVersionsPrunable()
                ? "window and anchored versions from the latest L1-stable anchor"
                : "all (the state backend does not prune)");
        storage.put("retainHeights", storageTier.retainHeights());
        storage.put("keepBlocks", config.retentionKeepBlocks());
        storage.put("archivePeers", storageTier.archivePeers());
        AppLedgerStore currentLedger = ledger;
        if (currentLedger != null) {
            storage.put("oldestProvableHeight", currentLedger.stateBackend().oldestProvableHeight());
            storage.put("pinnedHeights", Arrays.stream(currentLedger.mpfProofPinnedHeights()).boxed().toList());
            storage.put("bodiesPrunedThrough", currentLedger.pruneCursor());
            storage.put("historyPrunedThrough", currentLedger.historyPruneCursor());
        }
        if (storageTier.needsArchivePeer() && storageTier.archivePeers().isEmpty()) {
            storage.put("warnings", List.of(noArchivePeerWarning()));
        } else {
            storage.put("warnings", List.of());
        }
        storage.put("history", stateHistoryStatus(currentLedger));
        return storage;
    }

    /**
     * The namespace of this chain's objects in a store (ADR-076 D7): the blake2b-256 of its publication identity, as
     * the state publication uses (ADR-059). The archive's keys are {@code v1/<namespace>/history/…}.
     */
    private String historyNamespaceHex() {
        return new org.yanoproject.x.framework.publication.PublicationIdentity(config.chainId(),
                stateCommitmentIdentity.genesisId(), config.stateMachineId(), stateCommitmentIdentity.profile().id(),
                stateCommitmentIdentity.profile().formatFingerprint()).namespaceHex();
    }

    /**
     * {@code storage.history} (ADR-076 D6): the state history archive's capture, queue and coverage of
     * {@code [start, tip]}, or {@code OFF} with the reason on a node that keeps none.
     */
    private Map<String, Object> stateHistoryStatus(AppLedgerStore currentLedger) {
        Optional<StateHistoryQueue> queue = currentLedger == null ? Optional.empty() : currentLedger.stateHistory();
        Map<String, Object> history = new LinkedHashMap<>();
        if (queue.isPresent()) {
            long tip = currentLedger.tipHeight();
            history.putAll(queue.get().status(tip));
            currentLedger.stateHistorySealer().ifPresent(sealer -> sealer.addStatus(history, tip));
            currentLedger.stateHistoryFolder().ifPresent(folder -> folder.addStatus(history));
            Optional<StateHistoryUploader> uploader = currentLedger.stateHistoryUploader();
            if (uploader.isPresent()) {
                uploader.get().addStatus(history);
            } else {
                history.put("stores", List.of());
            }
            try {
                history.put("storeNamespace", historyNamespaceHex());
            } catch (RuntimeException noIdentity) {
                // A chain without a publication identity has no store namespace; nothing else changes.
            }
            history.put("dir", storageTier.history().directory(ledgerPath).toString());
            currentLedger.stateHistorySealer().flatMap(StateHistorySealer::bodies)
                    .ifPresent(bodies -> {
                        String held = stripHeldBy(currentLedger, bodies);
                        history.put("stripHeld", held != null);
                        if (held != null) {
                            history.put("stripHeldBy", held);
                        }
                    });
            return history;
        }
        history.put("state", "OFF");
        if (storageTier.tier() == StorageTierSettings.Tier.ARCHIVE && !storageTier.trieVersionsPrunable()) {
            history.put("reason", "a classic-jmt chain keeps every trie version in the archive tier; the state "
                    + "history archive is MPF-only");
        } else if (storageTier.tier() != StorageTierSettings.Tier.ARCHIVE) {
            history.put("reason", "storage tier " + storageTier.tier().wire() + " keeps no state history archive");
        } else {
            history.put("reason", "the ledger is not open");
        }
        return history;
    }

    /**
     * Why the body archive strips nothing more now (ADR-076 D11): rules 1 and 2 (no anchor, a sink, the cutover cap),
     * else rule 3 (no store, a store not yet checked, a gap, a segment without a body part, a check that failed, a
     * stale value); {@code null} while bodies above the cursor are strippable.
     */
    private String stripHeldBy(AppLedgerStore currentLedger, StateHistoryBodyArchive bodies) {
        long cursor = currentLedger.pruneCursor();
        BodyHorizon rules = bodyHorizon(currentLedger);
        if (rules.height() <= cursor) {
            return rules.heldBy();
        }
        Optional<StateHistoryBodyArchive.Published> published = bodies.published();
        if (published.isEmpty()) {
            return "archived-through is not computed yet in this run";
        }
        if (bodies.strippableThrough() == Long.MIN_VALUE) {
            return "archived-through is stale (the last coverage pass is older than two passes)";
        }
        if (published.get().through() <= cursor) {
            return published.get().heldBy() == null ? "nothing above the body cursor is archived yet"
                    : published.get().heldBy();
        }
        return null;
    }

    private Map<String, Object> stateCommitmentStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("schemaVersion", stateCommitmentIdentity.schemaVersion());
        status.put("profile", stateCommitmentIdentity.profile().id());
        status.put("backend", stateCommitmentIdentity.profile().backendFamily().name().toLowerCase(
                Locale.ROOT));
        status.put("commitmentFormatId",
                stateCommitmentIdentity.profile().commitmentFormatId());
        status.put("proofEncodingId",
                stateCommitmentIdentity.profile().proofEncodingId());
        status.put("nativeVersioning", stateCommitmentIdentity.profile().nativeVersioning());
        status.put("physicalDelete", stateCommitmentIdentity.profile().physicalDelete());
        status.put("formatFingerprint", HexUtil.encodeHexString(
                stateCommitmentIdentity.profile().formatFingerprint()));
        status.put("genesisId", HexUtil.encodeHexString(stateCommitmentIdentity.genesisId()));
        AppLedgerStore currentLedger = ledger;
        if (currentLedger != null) {
            status.put("latestVersion", currentLedger.tipHeight());
            status.put("oldestProvableHeight", currentLedger.stateBackend().oldestProvableHeight());
            currentLedger.mpfNodeCache().ifPresent(cache -> status.put("mpfNodeCache",
                    Collections.unmodifiableMap(cache.stats().toStatus())));
            currentLedger.mpfCost().ifPresent(cost -> status.put("mpfCost",
                    Collections.unmodifiableMap(cost.snapshot().toStatus())));
        }
        Map<String, Object> pruning = new LinkedHashMap<>();
        pruning.put("enabled", storageTier.prunesTrieVersions());
        pruning.put("retainHeights", storageTier.retainHeights());
        pruning.put("intervalSeconds", storageTier.intervalSeconds());
        pruning.put("markThreads", storageTier.markThreads());
        // ADR-071 D9, I14: the anchored versions kept below the window, from the latest L1-stable anchor on.
        pruning.put("stableAnchorHeight", proofPruningLastStableAnchorHeight);
        pruning.put("requestedPins", Arrays.stream(proofPruningLastPins).boxed().toList());
        if (currentLedger != null) {
            pruning.put("pinnedHeights", Arrays.stream(currentLedger.mpfProofPinnedHeights()).boxed().toList());
        }
        OptionalLong retentionFloor = proofPruningLastRetentionFloor;
        if (retentionFloor.isPresent()) {
            // The state machine's retention floor at the last prune: proofs from it on are kept.
            pruning.put("retentionFloor", retentionFloor.getAsLong());
        }
        pruning.put("degraded", proofPruningDegraded.get());
        if (proofPruningFailure != null) {
            pruning.put("failure", proofPruningFailure);
        }
        String deferred = proofPruningDeferred;
        if (deferred != null) {
            pruning.put("deferred", deferred);
        }
        pruning.put("lastStartedAt", proofPruningLastStartedAt);
        pruning.put("lastCompletedAt", proofPruningLastCompletedAt);
        pruning.put("lastRetainFrom", proofPruningLastRetainFrom);
        pruning.put("lastDeleted", proofPruningLastDeleted);
        status.put("proofPruning", Map.copyOf(pruning));
        return Map.copyOf(status);
    }

    /** Test seam: one scheduled trie-version pass now, on the caller's thread (ADR-071 D9). */
    void proofPruningTickForTesting() {
        proofPruningTick();
    }

    private void proofPruningTick() {
        if (!storageTier.prunesTrieVersions() || proofPruningDegraded.get()) {
            return;
        }
        proofPruningLastStartedAt = System.currentTimeMillis();
        AtomicReference<String> deferral = new AtomicReference<>();
        try {
            long[] outcome = requireGenerationUse(() -> {
                AppLedgerStore currentLedger = ledger;
                if (currentLedger == null) {
                    throw new IllegalStateException("App-chain ledger is unavailable");
                }
                // The window first, the pins second: an anchor that starts before the pass takes the backend's write
                // lock is in the pins, which the pass reads under that lock (I14).
                long retainFrom = StorageTierSettings.clampToRetentionFloor(
                        storageTier.retainFrom(currentLedger.tipHeight()), applicationRetentionFloor(currentLedger));
                if (retainFrom == 0) {
                    pinsForPruning(deferral);
                    return new long[]{retainFrom, 0};
                }
                // The state machine's retention floor can sit below the watermark (it appeared later). The watermark
                // never moves back, so such a pass only refreshes the pins.
                retainFrom = Math.max(retainFrom, currentLedger.mpfProofPruneWatermark());
                return new long[]{retainFrom,
                        currentLedger.pruneStateProofsBefore(retainFrom, retentionRecheck(),
                                () -> pinsForPruning(deferral),
                                storageTier.markThreads())};
            });
            if (proofPruningDeferred != null) {
                // This pass deferred, or returned before it read the pins while the last read failed: nothing
                // changed, and it is not a completed pass. The next scheduled pass tries again.
                return;
            }
            proofPruningLastRetainFrom = outcome[0];
            proofPruningLastDeleted = outcome[1];
            proofPruningLastCompletedAt = System.currentTimeMillis();
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            if (Thread.currentThread().isInterrupted() || !running.get()) {
                // A stop interrupts a running pass (mark or sweep) within a step, or a pass meets a chain that is not
                // running. What it deleted is unreachable; the next start runs a pass soon, as this one did not
                // complete (StorageTierSettings#firstPassDelaySeconds).
                log.info("App-chain '{}' MPF proof pruning pass stopped: the chain is stopping or not running; "
                        + "the next start runs a pass again ({}: {})", config.chainId(),
                        failure.getClass().getSimpleName(), failure.getMessage());
                return;
            }
            proofPruningFailure = failure.getClass().getSimpleName() + ": "
                    + String.valueOf(failure.getMessage());
            proofPruningDegraded.set(true);
            log.error("App-chain '{}' MPF proof pruning degraded and disabled for this "
                            + "runtime generation (errorType={})",
                    config.chainId(), failure.getClass().getName(), failure);
        }
    }

    /**
     * The state machine's proof-retention floor, read from the committed state before every prune (node-local, never
     * consensus). A read that fails keeps every proof this pass (floor 0). The caller holds a generation lease.
     */
    private OptionalLong applicationRetentionFloor(AppLedgerStore currentLedger) {
        AppLedgerStore.CommittedStateSnapshot snapshot = currentLedger.captureCommittedState();
        ExpiringQueryContext context = new ExpiringQueryContext(
                currentLedger, snapshot.height(), snapshot.stateRoot(), null);
        try {
            return machineRetentionFloor(context);
        } finally {
            context.expire();
        }
    }

    private OptionalLong machineRetentionFloor(AppStateReader committed) {
        OptionalLong floor;
        try {
            floor = Objects.requireNonNull(stateMachine.proofRetentionFloor(committed),
                    "AppStateMachine.proofRetentionFloor returned null");
        } catch (RuntimeException failure) {
            log.warn("App-chain '{}' proof-retention floor unreadable; this prune keeps every proof "
                    + "(errorType={})", config.chainId(), failure.getClass().getName(), failure);
            floor = OptionalLong.of(0);
        }
        proofPruningLastRetentionFloor = floor;
        return floor;
    }

    /**
     * The floor read again under the MPF backend's write lock, at the tip no block can move meanwhile: a prune whose
     * first read predates a block that recorded a floor (for example exit mode) still stops at it.
     */
    private MpfAuthenticatedStateBackend.LockedRetention retentionRecheck() {
        return (tip, committed) -> StorageTierSettings.clampToRetentionFloor(Long.MAX_VALUE,
                machineRetentionFloor(committed));
    }

    private AppCapabilityManifest capabilityManifest() {
        AppCapabilityManifest manifest = FinalizedBlockMessagesProofSubjectProvider.declare(Objects.requireNonNull(
                stateMachine.capabilityManifest(), "state-machine capability manifest"));
        String profile = stateCommitmentIdentity.profile().id();
        String capabilityId = profile.startsWith("jmt-")
                ? AppCapabilityIds.JMT : AppCapabilityIds.MPF;
        manifest = appendCapability(manifest, new AppCapabilityManifest.CrossCutting(
                capabilityId, "1.0.0", true,
                HexUtil.encodeHexString(stateCommitmentIdentity.profile().formatFingerprint()),
                Map.of("backend", stateCommitmentIdentity.profile().backendFamily().name()
                                .toLowerCase(Locale.ROOT),
                        "verificationTarget", profile.startsWith("jmt-")
                                ? "off-chain" : "off-chain,on-chain"),
                AppCapabilityManifest.Origin.RUNTIME_CONFIGURED));
        if (effectsSettings.enabled()) {
            manifest = appendCapability(manifest, new AppCapabilityManifest.CrossCutting(
                    AppCapabilityIds.OUTBOX_EFFECTS, "1.0.0", true,
                    HexUtil.encodeHexString(
                            AppChainConsensusProfileCommitment.digest(consensusProfile)),
                    Map.of("maxPerBlock", Integer.toString(effectsSettings.maxPerBlock())),
                    AppCapabilityManifest.Origin.RUNTIME_CONFIGURED));
        }
        AuthenticatedSnapshotSettings snapshots = AuthenticatedSnapshotSettings.from(config);
        if (snapshots.enabled()) {
            boolean l1ProofRequired = Boolean.parseBoolean(config.pluginSettings().getOrDefault(
                    StateCommitmentIdentity.L1_PROOF_REQUIRED_SETTING, "false"));
            var selectedSnapshots = snapshots.select(stateMachine.authenticatedSnapshotSeries(),
                    stateCommitmentIdentity.profile(), l1ProofRequired);
            List<String> series = selectedSnapshots.stream()
                    .map(AuthenticatedSnapshotSeriesDescriptorV1::seriesId)
                    .sorted().toList();
            manifest = appendCapability(manifest, new AppCapabilityManifest.CrossCutting(
                    AppCapabilityIds.AUTHENTICATED_SNAPSHOTS, "1.0.0", true,
                    HexUtil.encodeHexString(snapshots.capabilityIdentityDigest(selectedSnapshots)),
                    Map.of("series", String.join(",", series),
                            "storage", "shared-online-rocksdb",
                            "archive", "node-local"),
                    AppCapabilityManifest.Origin.RUNTIME_CONFIGURED));
        }
        Set<String> observerTypes = new TreeSet<>();
        config.pluginSettings().forEach((key, value) -> {
            if (key.startsWith("observers.") && key.endsWith(".type")) {
                observerTypes.add(value);
            }
        });
        for (String observerType : observerTypes) {
            String id = switch (observerType) {
                case "eutxo-vault-deposit-v1" -> AppCapabilityIds.L1_VAULT_DEPOSIT;
                case "eutxo-batch-withdrawal-confirmation-v1" ->
                        AppCapabilityIds.L1_WITHDRAWAL_CONFIRMATION;
                default -> "l1-observer:" + observerType;
            };
            manifest = appendCapability(manifest, new AppCapabilityManifest.CrossCutting(
                    id, "1.0.0", true, "observer-type:" + observerType,
                    Map.of("observerType", observerType),
                    AppCapabilityManifest.Origin.RUNTIME_CONFIGURED));
        }
        return manifest;
    }

    private static AppCapabilityManifest appendCapability(
            AppCapabilityManifest manifest,
            AppCapabilityManifest.CrossCutting capability
    ) {
        boolean present = manifest.crossCutting().stream().anyMatch(
                value -> value.capabilityId().equals(capability.capabilityId()));
        return present ? manifest : manifest.withCrossCutting(capability);
    }

    // ------------------------------------------------------------------
    // Subsystem lifecycle
    // ------------------------------------------------------------------

    @Override
    public String name() {
        return "app-chain";
    }

    @Override
    public void start() {
        if (permanentlyClosed.get()) {
            throw new IllegalStateException("Cannot start a closed app-chain subsystem");
        }
        if (!claimLifecycleTransition(LifecycleState.STARTING, "start")) {
            return;
        }

        Throwable failure = null;
        try {
            lifecycleTransitionLineage.set(Boolean.TRUE);
            startTransition();
        } catch (Throwable transitionFailure) {
            failure = transitionFailure;
        } finally {
            try {
                failure = finishLifecycleTransition(
                        LifecycleState.STARTING,
                        failure == null ? LifecycleState.RUNNING : LifecycleState.STOPPED,
                        failure);
            } finally {
                lifecycleTransitionLineage.remove();
            }
        }
        if (failure == null) {
            // Inbound protocol traffic can precede lifecycle publication.
            // Drain only after RUNNING is visible so no message can fall into
            // the gap between the construction-time drain and activation.
            generationUseOrNoop(this::drainEarlyConsensus);
        }
        if (failure != null) {
            throw propagateLifecycleFailure(failure, "App-chain startup failed");
        }
    }

    // The host serializes stop/restart; capture the cleanup barrier installed by
    // the completed stop without changing direct start/stop behavior.
    CompletableFuture<Void> runtimeShutdownCompletion() {
        return deferredRuntimeShutdown;
    }

    /**
     * Wait for the cleanup that a preceding {@link #stop()} or failed {@link #start()} left running; this chain's
     * counterpart of {@link AppLedgerManager#awaitStopped(java.time.Duration)}. It does not stop or start anything.
     *
     * @return false only when cleanup is still pending at the deadline
     * @throws IllegalStateException if interrupted (the interrupt flag is retained)
     * @throws RuntimeException if the cleanup failed
     */
    public boolean awaitStopped(java.time.Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) throw new IllegalArgumentException("timeout must not be negative");
        try {
            deferredRuntimeShutdown.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return true;
        } catch (TimeoutException pending) {
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting app-chain cleanup", interrupted);
        } catch (ExecutionException failed) {
            throw propagateLifecycleFailure(failed.getCause(), "App-chain cleanup failed");
        }
    }

    private void startTransition() {
        if (!deferredRuntimeShutdown.isDone()) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "' is still draining a previous runtime callback; "
                    + "retry start after shutdown completes");
        }
        try {
            deferredRuntimeShutdown.join();
        } catch (java.util.concurrent.CompletionException previousShutdownFailure) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "' cannot restart because previous runtime cleanup failed",
                    previousShutdownFailure.getCause());
        }

        boolean generationOpened = false;
        try {
            OpenedGeneration openedGeneration = generationUseGate.open();
            generationOpened = true;
            // A provider product can be retained by any admitted subsystem
            // operation (for example sequencerStatus()).  Keep the selected
            // providers and their classloader alive until that whole operation,
            // not merely the immediately visible callback, has returned.
            pluginProviders.registerContributionCleanup(openedGeneration.quiescence());
            startOwnedResources(openedGeneration.token());
            running.set(true);
            // Admission is published only after every resource and scheduler
            // has been constructed. lifecycleState remains STARTING until the
            // outer finally publishes RUNNING, so workers cannot observe a
            // partially initialized generation. The one exception is a
            // committed-state query (tryAcquireQuery): it may run while the
            // generation starts, reading only committed ledger state, and may
            // still be in flight here.
            generationUseGate.activate();
        } catch (Throwable startupFailure) {
            // NodeKernel cannot stop a subsystem whose start() failed because
            // it is never added to the kernel's started list. Unwind here,
            // including resources acquired before running became true.
            running.set(false);
            Throwable outcome = startupFailure;
            if (generationOpened) {
                log.warn("Rolling back failed startup of app chain '{}' (errorType={})",
                        config.chainId(), startupFailure.getClass().getName());
                try {
                    releaseOwnedResources(startupFailure);
                } catch (Throwable cleanupFailure) {
                    outcome = LifecycleFailures.merge(outcome, cleanupFailure);
                }
            }
            throw propagateLifecycleFailure(outcome, "App-chain startup failed");
        }
    }

    /**
     * Claim one host lifecycle transition, waiting outside the transition lock
     * for an already-running host operation. Calls originating in plugin/
     * resource callbacks fail immediately: waiting there can self-deadlock a
     * start/stop transition that is waiting for that callback to return.
     */
    private boolean claimLifecycleTransition(LifecycleState requested, String action) {
        requireLifecycleHostCaller(action);
        while (true) {
            CompletableFuture<Void> waitFor;
            synchronized (lifecycleTransitionLock) {
                if (lifecycleTransitionOwner == Thread.currentThread()) {
                    throw lifecycleReentryFailure(action);
                }
                if (requested == LifecycleState.STARTING) {
                    if (lifecycleState == LifecycleState.RUNNING) {
                        return false;
                    }
                    if (lifecycleState == LifecycleState.STOPPED) {
                        beginLifecycleTransition(LifecycleState.STARTING);
                        return true;
                    }
                } else if (requested == LifecycleState.STOPPING) {
                    if (lifecycleState == LifecycleState.STOPPED && !hasOwnedResources()) {
                        return false;
                    }
                    if (lifecycleState == LifecycleState.RUNNING
                            || lifecycleState == LifecycleState.STOPPED) {
                        beginLifecycleTransition(LifecycleState.STOPPING);
                        return true;
                    }
                } else {
                    throw new IllegalArgumentException(
                            "Unsupported lifecycle transition: " + requested);
                }
                waitFor = lifecycleTransitionCompletion;
            }
            // Completion dependents and lifecycle work run outside the lock.
            // A failed operation still publishes a terminal state; re-check it
            // so this concurrent host call can perform its own requested action.
            try {
                waitFor.join();
            } catch (java.util.concurrent.CompletionException ignored) {
                // State publication, not the prior caller's result, governs us.
            }
        }
    }

    private void requireLifecycleHostCaller(String action) {
        pluginProviders.requireContributionTeardownAllowed(
                action + " app-chain '" + config.chainId() + "'");
        if (generationUseGate.inUseByCurrentThread()
                || Boolean.TRUE.equals(lifecycleTransitionLineage.get())) {
            throw lifecycleReentryFailure(action);
        }
    }

    private IllegalStateException lifecycleReentryFailure(String action) {
        return new IllegalStateException("Cannot " + action + " app-chain '"
                + config.chainId() + "' from an app-chain callback/lifecycle transition");
    }

    private void beginLifecycleTransition(LifecycleState transition) {
        lifecycleState = transition;
        lifecycleTransitionOwner = Thread.currentThread();
        lifecycleTransitionCompletion = new CompletableFuture<>();
    }

    private Throwable finishLifecycleTransition(
            LifecycleState expected,
            LifecycleState terminal,
            Throwable failure
    ) {
        CompletableFuture<Void> completion;
        synchronized (lifecycleTransitionLock) {
            // Only the claiming thread writes terminal state. Avoid throwing
            // from this publication path: every Error must still wake waiters.
            if (lifecycleState != expected
                    || lifecycleTransitionOwner != Thread.currentThread()) {
                failure = LifecycleFailures.merge(failure,
                        new IllegalStateException("App-chain lifecycle transition ownership lost"));
                terminal = LifecycleState.STOPPED;
                running.set(false);
            }
            lifecycleState = terminal;
            lifecycleTransitionOwner = null;
            completion = lifecycleTransitionCompletion;
        }
        if (failure == null) {
            completion.complete(null);
        } else {
            completion.completeExceptionally(failure);
        }
        return failure;
    }

    private void verifyOperatingProfile(AppLedgerStore store, boolean existingStore) {
        AppLedgerOperatingProfile expected = AppLedgerOperatingProfile.from(config.pluginSettings());
        String key = "app-ledger-operating-profile-v1";
        String retained = store.metaString(key);
        if (retained == null) {
            if (expected == AppLedgerOperatingProfile.STANDALONE && existingStore) {
                throw new IllegalStateException("Existing app history has no standalone profile; use a fresh genesis");
            }
            if (expected == AppLedgerOperatingProfile.STANDALONE) {
                store.metaPutBytesSync(key, expected.id().getBytes(StandardCharsets.US_ASCII));
            }
        } else if (!retained.equals(expected.id())) {
            throw new IllegalStateException("App-ledger operating profile differs from retained chain identity");
        }
    }

    private void startOwnedResources(long generationToken) {
        // stop() retires peer-link instances. Rebuild them for a supported
        // stop/start cycle (and after a failed start rollback).
        if (peerClients.isEmpty() && !config.peers().isEmpty()) {
            createPeerLinks();
        }

        log.info("Starting app chain '{}' (member: {}, members: {}, peers: {}, sequencing: {})",
                config.chainId(), signer.publicKeyHex(), group.size(), config.peers(),
                config.sequencingEnabled());
        logTransitionActivations();

        if (config.sequencingEnabled()) {
            boolean existingStore = Files.exists(Path.of(ledgerPath, "CURRENT"));
            // ADR-068 D7: an existing store starts only with the cutover marker beside it; a new store gets the
            // genesis marker before it is created. Read and bound to this node's configuration before RocksDB opens.
            CutoverMarker marker = requireCutoverMarker(existingStore);
            this.cutoverMarker = marker;
            // Pre-open manifest verification (008.1 I1.7): a freshly restored
            // snapshot must carry a valid member-signed manifest and intact file
            // hashes BEFORE RocksDB mutates the files. No manifest = legacy
            // snapshot/normal dir; verified marker = already checked.
            SnapshotManifest.PreOpen restored =
                    SnapshotManifest.verifyPreOpen(java.nio.file.Path.of(ledgerPath),
                            configuredMembers, config.chainId(), log);
            AppLedgerStore ledgerStore = new AppLedgerStore(
                    ledgerPath, log, stateCommitmentIdentity);
            ledgerStore.useParallelExecution(parallelExecution);
            ledgerStore.mpfNodeCacheMaxBytes(mpfNodeCacheMaxBytes);
            pool.clearFloors(); // floors cached from a previous (or restored-over) ledger must not be reused
            this.ledger = ledgerStore;
            verifyOperatingProfile(ledgerStore, existingStore);
            storageTier.requireStoreHolds(config.chainId(), ledgerStore.pruneCursor(),
                    ledgerStore.historyPruneCursor());
            if (storageTier.capturesStateHistory()) {
                // ADR-076 D7: the stores are opened first, so a store the archive cannot use refuses the start
                // before anything else of the archive runs.
                StateHistoryStores historyStores = storageTier.history().upload().stores().isEmpty() ? null
                        : StateHistoryStores.open(config.chainId(), storageTier.history().upload(),
                        config.pluginSettings(), pluginProviders, historyNamespaceHex(),
                        storageTier.history().directory(ledgerPath));
                try {
                    // ADR-076 D3: this ledger's winning commits capture their write records from now on.
                    ledgerStore.enableStateHistory(storageTier.history(), config.chainId());
                    // ADR-076 D4, D6: one sealer thread per runtime generation, joined when the ledger closes.
                    ledgerStore.startStateHistorySealer(storageTier.history(), config.chainId());
                    // ADR-076 D5, D6: one folder thread per runtime generation, joined when the ledger closes.
                    ledgerStore.startStateHistoryFolder(storageTier.history(), config.chainId());
                    if (historyStores != null) {
                        // ADR-076 D6, D7: one uploader thread per runtime generation, stopped before the ledger
                        // closes; it owns the stores from here on.
                        ledgerStore.startStateHistoryUploader(storageTier.history(), config.chainId(),
                                historyStores);
                    }
                    // ADR-076 D11: the fresh store check runs as a segment enters the horizon of rules 1 and 2.
                    ledgerStore.stateHistorySealer().flatMap(StateHistorySealer::bodies)
                            .ifPresent(bodies -> bodies.horizon(() -> bodyHorizon(ledgerStore).height()));
                } catch (RuntimeException failure) {
                    if (historyStores != null && ledgerStore.stateHistoryUploader().isEmpty()) {
                        historyStores.close();
                    }
                    throw failure;
                }
            }
            // Integrity check catches a corrupt/partial restore (E5.3) at startup.
            if (!ledgerStore.stateBackend().verifyIntegrity().valid()) {
                throw new IllegalStateException("App-chain ledger integrity check failed for '"
                        + config.chainId() + "' — tip state-root does not match the committed backend root "
                        + "(corrupt or partial snapshot?)");
            }
            // Apply a persisted member-rotation override (E4.5) before wiring
            // the engine — rotated membership survives restarts and wins over
            // the static config.
            loadMemberOverride(ledgerStore);
            boolean advancedSinceRestore = restored != null && restored.legacyMarker()
                    && advancedPastLegacyRestore(restored, ledgerStore.tipHeight());
            if (restored != null && !advancedSinceRestore) {
                String epochsEncoded = ledgerStore.metaString(META_MEMBER_EPOCHS);
                long tipH = ledgerStore.tipHeight();
                Optional<AppBlock> tipBlock = tipH > 0 ? ledgerStore.block(tipH) : Optional.empty();
                SnapshotManifest.verifyPostOpen(restored.manifest(), tipH,
                        tipBlock.map(AppBlockCodec::blockHash).orElse(null),
                        tipBlock.map(AppBlock::chainId).orElse(null),
                        ledgerStore.stateRoot(),
                        epochsEncoded != null
                                ? epochsEncoded.getBytes(java.nio.charset.StandardCharsets.UTF_8) : null,
                        ledgerStore.metaBytes(AnchorConfirmations.META_KEY),
                        stateCommitmentIdentity);
            }
            // L1 observer identity is consensus-critical: it is part of every block's consensus context.
            byte[] l1NetworkGenesisId = l1NetworkGenesisId();
            byte[] observerProfileDigest = observerProfileDigest(l1NetworkGenesisId);
            // Strengthened integrity (I1.7): the tip block's recomputed hash, its consensus context
            // and its finality cert must hold against membership-at-height. Checked before the engine
            // is built: engine construction can reconcile snapshot state and write consensus records,
            // and a refused ledger must be left exactly as it was.
            byte[] genesisId = ledgerStore.stateBackend().identity().genesisId();
            byte[] observationProfileDigest = observationSettings.profile().digest();
            // A changed consensus or observation profile also changes the tip's context; report it as the profile
            // change it is, before the tip check would call the ledger corrupt. Both checks only read.
            ConsensusProfileGuard profileGuard = new ConsensusProfileGuard(consensusProfile);
            profileGuard.verifyRetained(ledgerStore, config.chainId());
            new ObservationProfileGuard(observationSettings.profile()).verifyRetained(ledgerStore, config.chainId());
            // ADR-073 D9: before height 1 commits there is no marker; the retained height-1 consensus records must
            // have been written under this profile.
            profileGuard.verifyRetainedPreFinality(ledgerStore, config.chainId(),
                    () -> AppChainEngine.consensusContextDigest(config, group, genesisId, consensusProfile,
                            observerProfileDigest, observationProfileDigest, 1), config.blockMaxBytes());
            verifyTipCert(ledgerStore, height -> AppChainEngine.consensusContextDigest(config, group, genesisId,
                    consensusProfile, observerProfileDigest, observationProfileDigest, height));
            verifyCutoverMarker(ledgerStore, marker);
            boolean sidecarPresent = Files.exists(ResyncSidecar.pathFor(Path.of(ledgerPath)));
            if (restored != null && !restored.legacyMarker()) {
                // ADR-068 §8 first start, after verify and bind: discard the donor's records and import this
                // member's own from its sidecar, in one batch, before the verified marker.
                importResyncSidecar(ledgerStore, restored);
            } else if (restored != null && sidecarPresent) {
                throw new IllegalStateException("App-chain '" + config.chainId() + "': a resync sidecar "
                        + ResyncSidecar.pathFor(Path.of(ledgerPath)) + " sits beside a store that an earlier build "
                        + "restored without importing sidecars; this start would ignore it. If this member is "
                        + "stranded, resync it again: a fresh snapshot, the sidecar exported against that snapshot, "
                        + "then this start. If the sidecar belongs to an earlier resync, move it to an archive path");
            } else if (sidecarPresent) {
                log.warn("App-chain '{}': a resync sidecar {} sits beside a store that is not being restored; it is "
                        + "ignored", config.chainId(), ResyncSidecar.pathFor(Path.of(ledgerPath)));
            }
            if (restored != null) {
                // Only a ledger that passed its checks is marked; a refused one is checked again on every start
                SnapshotManifest.markVerified(java.nio.file.Path.of(ledgerPath));
                if (advancedSinceRestore) {
                    log.info("App-chain '{}' ledger restored by an earlier build has advanced from snapshot "
                                    + "height {} to {}; marked verified",
                            config.chainId(), SnapshotManifest.height(restored.manifest()),
                            ledgerStore.tipHeight());
                } else {
                    log.info("Restored snapshot bound to manifest: height {}, chain '{}'",
                            ledgerStore.tipHeight(), config.chainId());
                }
            }
            // Own seq must stay above the finalized floor across restarts (I1.2)
            senderSeq.updateAndGet(v -> Math.max(v, ledgerStore.senderSeq(signer.publicKey())));
            senderSeq.updateAndGet(v -> Math.max(v, Math.max(
                    ledgerStore.observationSenderSeq(signer.publicKey(), ObservationTopics.RESULT),
                    ledgerStore.observationSenderSeq(signer.publicKey(), ObservationTopics.TICK))));
            // ...and above every seq this signer may have exposed (ADR 008.1.1): the durable allocation mark
            // covers a clock that moved back across a restart. Every value from here on is reserved anew.
            senderSeq.updateAndGet(v -> Math.max(Math.max(v, System.currentTimeMillis()),
                    ledgerStore.metaLong(ownSeqMarkKey(), 0L)));
            ownSequenceOrder.lock();
            try {
                ownSeqReservedThrough = senderSeq.get();
            } finally {
                ownSequenceOrder.unlock();
            }
            AppChainEngine chainEngine = new AppChainEngine(
                    config,
                    ledgerStore,
                    pool,
                    stateMachine,
                    signer,
                    group,
                    sequencerMode,
                    parseLongSetting("consensus.round-timeout-ms",
                            Math.max(config.blockIntervalMs() * 5, 10_000)),
                    config.maxBlockMessages(),
                    config.blockMaxBytes(),
                    (topic, body) -> buildAndDiffuse(topic, body, Math.max(60, config.maxTtlSeconds() / 6)),
                    log,
                    effectsSettings,
                    consensusProfile);
            // Publish ownership immediately: AppChainEngine creates its own
            // executor in the constructor, and later configuration may fail.
            // Startup rollback must therefore be able to close it.
            // Bound to the marker before anything can reach it through this.engine.
            boolean legacyPending = marker.legacyHeight > 0 && ledgerStore.tipHeight() < marker.legacyHeight;
            // The membership-after-T check binds only a start at or below T (as at start, above): a node that
            // crosses T by catch-up checks it there; a restart above T does not re-check history.
            boolean atOrBelowTarget = ledgerStore.tipHeight() <= marker.targetHeight;
            try {
                chainEngine.setCutover(marker.targetHeight, marker.targetHash,
                        legacyPending ? marker.legacyHeight : 0, legacyPending ? marker.legacyReproposeMaxBytes : 0,
                        atOrBelowTarget ? marker.membersAfterTarget : Set.of(),
                        atOrBelowTarget ? marker.thresholdAfterTarget : 0);
            } catch (RuntimeException | Error failure) {
                chainEngine.close();
                throw failure;
            }
            this.engine = chainEngine;
            chainEngine.useParallelBlockExecution(parallelBlockExecution);
            chainEngine.useParallelExecution(parallelExecution);
            pluginProviders.registerContributionCleanup(
                    chainEngine.closeCompletion().toCompletableFuture());
            chainEngine.setOnBlockFinalized(this::onBlockFinalized);
            chainEngine.setL1RefSupplier(this::stableL1Ref);
            chainEngine.setSystemWorkProbe(this::systemWorkPending);
            chainEngine.setL1RefValidator(this::checkL1Ref);
            OptionalLong clockOffset = DevnetClockOffset.from(config.pluginSettings(), protocolMagic);
            if (clockOffset.isPresent()) {
                chainEngine.setWallClock(DevnetClockOffset.clock(clockOffset.getAsLong(), System::currentTimeMillis));
                log.warn("App-chain '{}': devnet test clock offset {} ms on app-block timestamps"
                        + " (yano.app-chain.{}); every member must run the same offset", config.chainId(),
                        clockOffset.getAsLong(), DevnetClockOffset.SETTING);
            }
            if (observationSettings.profile().enabled()) {
                ledgerStore.verifyObservationIndexes();
                ObservationProviders providers = ObservationProviders.from(
                        observationSettings.profile(), config.pluginSettings(), pluginProviders);
                ObservationRuntime runtime;
                try {
                    runtime = new ObservationRuntime(
                        observationSettings, providers, ledgerStore, signer, group,
                        config.chainId(), ledgerStore.stateCommitmentIdentity().genesisId(),
                        AppChainConsensusProfileCommitment.digest(consensusProfile),
                        (topic, body) -> buildAndDiffuse(topic, body, 120),
                        Math.toIntExact(parseLongSetting("observations.workers", 4)),
                        Math.toIntExact(parseLongSetting("observations.journal.max-entries",
                                ObservationJournal.DEFAULT_MAX_ENTRIES)),
                        parseLongSetting("observations.journal.max-bytes",
                                ObservationJournal.DEFAULT_MAX_BYTES), log);
                } catch (Throwable failure) {
                    try {
                        providers.close();
                    } catch (Throwable cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                    throw failure;
                }
                this.genericObservationRuntime = runtime;
                chainEngine.setObservationResultInputProvider((height, limit) -> {
                    List<AppMessage> inputs = new ArrayList<>();
                    for (byte[] body : proposableResultBodies(runtime, observationSettings.profile(), limit)) {
                        inputs.add(buildDurableGenericObservationInput(ObservationTopics.RESULT, body));
                    }
                    return List.copyOf(inputs);
                });
                runtime.start();
            }
            // L1 observations (008.4 I3.2) — misconfiguration fails start:
            // observers are consensus-critical and must match on all members
            byte[] observationIdentityContext = observationIdentityContext(
                    observerProfileDigest,
                    ledgerStore.stateCommitmentIdentity().genesisId(),
                    l1NetworkGenesisId);
            // Validate the fresh-chain fault assumptions before persisting any
            // observer-journal identity. A rejected consensus configuration
            // must leave the ledger reusable after startup rollback.
            chainEngine.configuredConsensusContextDigest(
                    ledgerStore.tipHeight() + 1, observerProfileDigest);
            configureLedgerIntegration(ledgerStore, chainEngine, observerProfileDigest, observationIdentityContext);
            chainEngine.setEnvelopeRelay(this::relay);
            // ADR-059 D8b: consensus-committed (profile flag), never a node-local switch.
            boolean anchorHandoff = consensusProfile.membershipAnchorHandoff();
            MembershipHandoffGate handoffGate = null;
            if (anchorHandoff) {
                if (!governedMode()) {
                    throw new IllegalArgumentException(GovernedMembership.HANDOFF_SETTING
                            + "=true requires membership.mode=governed");
                }
                // Without a script anchor to carry the set, or a gate to finalize it, every
                // committed change would stay pending forever and freeze membership.
                String unsupported = membershipHandoffUnsupportedReason();
                if (unsupported != null) {
                    throw new IllegalStateException("App-chain '" + config.chainId() + "': "
                            + GovernedMembership.HANDOFF_SETTING + "=true " + unsupported);
                }
                handoffGate = membershipHandoffGate();
                if (handoffGate == null || handoffGate == MembershipHandoffGate.NONE) {
                    throw new IllegalStateException("App-chain '" + config.chainId() + "': "
                            + GovernedMembership.HANDOFF_SETTING + "=true needs a membership handoff gate "
                            + "that observes L1-stable anchor outputs, and none is installed (the "
                            + "framework ships none). Without one every governed change would stay "
                            + "pending forever; create the chain without the setting or run it with a "
                            + "capability that provides the gate");
                }
            }
            if (governedMode()) {
                GovernedMembership governed = new GovernedMembership(
                        group,
                        consensusProfile.fixedProposer(),
                        GovernedMembership.approvalWindowBlocks(config),
                        MemberGroup.maxByzantineMembers(config),
                        anchorHandoff,
                        log);
                governed.restore(ledgerStore);
                governed.setEpochGuard(effect -> observationSettings.admitsMembership(
                        effect.members(), effect.threshold()));
                if (anchorHandoff) {
                    governed.setHandoffGate(handoffGate);
                    log.warn("App-chain '{}' governed membership changes wait for an L1-stable anchor "
                            + "handoff ({}=true)", config.chainId(), GovernedMembership.HANDOFF_SETTING);
                }
                this.governedMembership = governed;
                chainEngine.setGovernance(governed);
                log.info("App-chain '{}' membership mode: governed (approval = {} identical "
                        + "member commands on {})", config.chainId(), group.threshold(),
                        GovernedMembership.TOPIC);
            }
            createAnchorServices(ledgerStore);
            buildSinks(ledgerStore);
            // Committed state is readable while effect executors start (a startup check may read it); the lane
            // depends only on the ledger store and the engine, both built above.
            this.queryLane = new QueryLane(generationToken, ledgerStore,
                    this.engine != null ? this.engine.authenticatedSnapshotRuntime() : null);
            buildEffectRuntime(ledgerStore);
            startIntegrationInputs(generationToken, ledgerStore);
        }

        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-chain-" + config.chainId());
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;
        resequencingQueued.set(false); // a pass queued on a previous generation's scheduler never ran

        AuthenticatedSnapshotSettings snapshotSettings = AuthenticatedSnapshotSettings.from(config);
        if (snapshotSettings.enabled()) {
            this.snapshotAdminExecutor = new ThreadPoolExecutor(1, 1,
                    0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
                Thread thread = new Thread(r, "app-chain-snapshot-admin-" + config.chainId());
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
            recoverSnapshotAdminJobs();
            if (snapshotSettings.retentionEnabled()) {
                exec.scheduleWithFixedDelay(this::snapshotRetentionTick,
                        snapshotSettings.retentionIntervalSeconds(),
                        snapshotSettings.retentionIntervalSeconds(), TimeUnit.SECONDS);
            }
        }

        exec.scheduleWithFixedDelay(this::connectTick, 0, CONNECT_INTERVAL_SECONDS, TimeUnit.SECONDS);
        exec.scheduleWithFixedDelay(this::keepAliveTick,
                KEEPALIVE_INTERVAL_SECONDS, KEEPALIVE_INTERVAL_SECONDS, TimeUnit.SECONDS);
        // A diffusion-only node opens no ledger, so it has no trie versions to prune.
        if (storageTier.prunesTrieVersions() && ledger != null) {
            proofPruningDegraded.set(false);
            proofPruningFailure = null;
            ScheduledExecutorService pruneExec =
                    Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread thread = new Thread(r,
                                "app-chain-proof-pruning-" + config.chainId());
                        thread.setDaemon(true);
                        return thread;
                    });
            this.proofPruningScheduler = pruneExec;
            AppLedgerStore currentLedger = ledger;
            long firstPassDelay = storageTier.firstPassDelaySeconds(
                    currentLedger == null ? 0 : currentLedger.mpfProofGcCompletedAtMillis(),
                    System.currentTimeMillis());
            pruneExec.scheduleWithFixedDelay(this::proofPruningTick,
                    firstPassDelay,
                    storageTier.intervalSeconds(), TimeUnit.SECONDS);
            log.info("App-chain '{}' storage tier {}: trie versions pruned below a window of {} heights, keeping "
                            + "anchored versions from the latest L1-stable anchor on (intervalSeconds={}, "
                            + "first pass in {} s)",
                    config.chainId(), storageTier.tier().wire(), storageTier.retainHeights(),
                    storageTier.intervalSeconds(), firstPassDelay);
        }
        exec.scheduleWithFixedDelay(() -> {
            pool.sweepExpired();
            sweepOwnPending(System.currentTimeMillis() / 1000);
            generationUseOrNoop(this::reofferOwnPending);
            int capEvicted = seenMessageIds.sweep(System.currentTimeMillis() / 1000);
            if (capEvicted > 0) {
                log.warn("App-chain '{}' seen-ids hard cap hit — evicted {} unexpired entries "
                        + "(dedup degraded to best-effort under this load)", config.chainId(), capEvicted);
            }
        }, 30, 30, TimeUnit.SECONDS);
        scheduleConsensusRecordSweep(exec, generationToken, consensusRecordSweepStartDelayMs);
        AppChainEngine currentEngine = engine;
        if (currentEngine != null) {
            // EVERY member ticks (008.2): the tick self-gates through the
            // sequencer mode (fixed = configured proposer only; rotating = the
            // member scheduled for the current window) and drives partial-round
            // re-gossip for locked heights on all members.
            exec.scheduleWithFixedDelay(currentEngine::proposeTick,
                    config.blockIntervalMs(), config.blockIntervalMs(), TimeUnit.MILLISECONDS);
            log.info("App-chain '{}' sequencer mode: {}", config.chainId(), sequencerMode.id());
            exec.scheduleWithFixedDelay(this::catchUpTick, 5, 5, TimeUnit.SECONDS);
        }
        if (genericObservationRuntime != null && observationSettings.profile().logicalTimeVersion() == 2) {
            exec.scheduleWithFixedDelay(() -> generationUseOrNoop(generationToken, () -> {
                try {
                    AppChainEngine.L1Ref stable = stableL1Ref();
                    if (stable == null || !group.containsAt(signer.publicKeyHex(), tipHeight() + 1)) return;
                    genericObservationRuntime.heartbeat(stable.slot(), body ->
                            buildDurableGenericObservationInput(ObservationTopics.TICK, body))
                            .ifPresent(message -> {
                                AppMsgPool.AddResult added = pool.add(message);
                                if (added != AppMsgPool.AddResult.FULL && added != AppMsgPool.AddResult.STALE) {
                                    relay(message);
                                }
                            });
                } catch (RuntimeException failure) {
                    log.warn("Observation heartbeat deferred (errorType={})", failure.getClass().getName());
                }
            }), 1, 1, TimeUnit.SECONDS);
        }
        if (!sinkRunners.isEmpty()) {
            // Sinks run on their OWN thread — a slow/blocked sink (e.g. an
            // unreachable Kafka broker) must never stall proposeTick / catch-up
            // / anchoring on the main scheduler.
            ScheduledExecutorService sinkExec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "app-chain-sinks-" + config.chainId());
                t.setDaemon(true);
                return t;
            });
            this.sinkScheduler = sinkExec;
            sinkExec.scheduleWithFixedDelay(this::sinkTick, 5, 5, TimeUnit.SECONDS);
            log.info("App-chain finalized-stream sinks enabled: {}",
                    sinkRunners.stream().map(SinkRunner::id).toList());
        }
        scheduleIntegration(exec);
        if (storageTier.prunesHistory()) {
            exec.scheduleWithFixedDelay(this::retentionTick, 30, 30, TimeUnit.SECONDS);
            log.info("App-chain '{}' storage tier {}: block bodies, message ids and outcome records pruned below the "
                            + "anchored height less {} block(s)", config.chainId(), storageTier.tier().wire(),
                    config.retentionKeepBlocks());
        } else if (storageTier.archivesBodies()) {
            // ADR-076 D11: the same tick on the same executor, stripping only bodies the archive holds checked.
            exec.scheduleWithFixedDelay(this::retentionTick, 30, 30, TimeUnit.SECONDS);
            log.info("App-chain '{}' body archive: message bodies stripped below the anchored height less {} block(s)"
                    + " once every history store holds a checked copy", config.chainId(),
                    config.retentionKeepBlocks());
        }
        if (storageTier.needsArchivePeer() && storageTier.archivePeers().isEmpty()) {
            log.warn("App-chain '{}': {}", config.chainId(), noArchivePeerWarning());
        }
        EffectRuntime currentFx = effectRuntime;
        if (currentFx != null) {
            // Own thread, like sinks: a slow external system must never stall
            // proposeTick / catch-up / anchoring (ADR-010 F5)
            long tickMs = currentFx.settings().tickMs();
            ScheduledExecutorService fxExec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "app-chain-fx-" + config.chainId());
                t.setDaemon(true);
                return t;
            });
            this.fxScheduler = fxExec;
            fxExec.scheduleWithFixedDelay(
                    () -> generationUseOrNoop(currentFx::tick), tickMs, tickMs,
                    TimeUnit.MILLISECONDS);
            if (config.sequencingEnabled()) {
                // Result loop (ADR-010 F8): locally-terminal CHAIN outcomes are
                // injected as member-signed ~fx/result messages until the chain
                // records the closure (first result wins; re-injection throttled)
                fxExec.scheduleWithFixedDelay(this::fxResultInjectionTick, 5, 5, TimeUnit.SECONDS);
            }
        }
        if (Boolean.parseBoolean(config.pluginSettings().getOrDefault("effects.enabled", "false"))) {
            exec.scheduleWithFixedDelay(this::fxRetentionTick, 60, 60, TimeUnit.SECONDS);
        }
    }

    /** Consensus-affecting activation entries, sorted for stable status/log comparison. */
    static Map<String, String> transitionActivationSettings(Map<String, String> settings) {
        Map<String, String> activations = new TreeMap<>();
        for (var entry : settings.entrySet()) {
            String key = entry.getKey();
            boolean effectActivation = key.startsWith("effects.activations.")
                    && key.length() > "effects.activations.".length();
            int machineMarker = key.indexOf(".activations.", "machines.".length());
            boolean machineActivation = key.startsWith("machines.")
                    && machineMarker > "machines.".length()
                    && machineMarker + ".activations.".length() < key.length();
            if (effectActivation || machineActivation) {
                activations.put(key, entry.getValue());
            }
        }
        return Collections.unmodifiableMap(activations);
    }

    /** Fail fast and make the activation schedule visible on every startup. */
    private void logTransitionActivations() {
        for (var entry : transitionActivationSettings(config.pluginSettings()).entrySet()) {
            long height;
            try {
                height = Long.parseLong(entry.getValue().trim());
            } catch (RuntimeException e) {
                throw invalidActivation(entry.getKey(), entry.getValue(), e);
            }
            if (height <= 0) {
                throw invalidActivation(entry.getKey(), entry.getValue(), null);
            }
            log.info("App-chain '{}' transition activation {}={}",
                    config.chainId(), entry.getKey(), height);
        }
    }

    private IllegalArgumentException invalidActivation(String key, String value, Throwable cause) {
        String message = "App-chain '" + config.chainId() + "': transition activation '" + key
                + "' must be a positive block height, got '" + value + "'";
        return cause != null ? new IllegalArgumentException(message, cause)
                : new IllegalArgumentException(message);
    }

    /**
     * Remove, in bounded background steps on the main scheduler, the per-height consensus records of committed
     * heights that a ledger still holds from before commit-time removal (one pass per start; see
     * {@link AppLedgerStore#sweepConsensusRecords(int, int)}). Each step runs inside a use of this generation, so the
     * ledger cannot close under it. A step that fires while startup has not yet published RUNNING tries again later;
     * a scheduler that is shutting down, or a later lifecycle state, ends the pass.
     */
    private void scheduleConsensusRecordSweep(ScheduledExecutorService exec, long generationToken, long delayMs) {
        try {
            exec.schedule(() -> {
                int[] outcome = {-1}; // -1 not admitted, 0 done or failed, 1 more to do
                generationUseOrNoop(generationToken, () -> {
                    outcome[0] = 0;
                    AppLedgerStore currentLedger = ledger;
                    if (currentLedger == null) {
                        return;
                    }
                    try {
                        outcome[0] = currentLedger.sweepConsensusRecords(CONSENSUS_RECORD_SWEEP_HEIGHTS_PER_STEP,
                                CONSENSUS_RECORD_SWEEP_KEYS_PER_STEP) ? 1 : 0;
                    } catch (RuntimeException failure) {
                        log.warn("App-chain '{}' consensus-record sweep stopped (errorType={})",
                                config.chainId(), failure.getClass().getName());
                    }
                });
                if (outcome[0] == 1) {
                    scheduleConsensusRecordSweep(exec, generationToken, CONSENSUS_RECORD_SWEEP_DELAY_MS);
                } else if (outcome[0] == -1 && (lifecycleState == LifecycleState.STARTING
                        || lifecycleState == LifecycleState.RUNNING)) {
                    // Refused while starting, or RUNNING was published just after the refusal: try again. A stopped
                    // or replaced generation's scheduler is shut down, so this reschedule is rejected and ends the pass.
                    scheduleConsensusRecordSweep(exec, generationToken, consensusRecordSweepStartDelayMs);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopping) {
            // The runtime is stopping; the next start sweeps again.
        }
    }

    /**
     * The {@code prune-history} tier's history pruning (ADR-071 D9, E4.4): block bodies, message ids, the id index
     * and the outcome records below the anchored height less {@code retention.keep-blocks}. The anchored height is
     * the newest confirmation still on L1's canonical chain as this node knows it ({@link AnchorConfirmations}), so an
     * anchor rolled back on L1 never lets the node prune what only that anchor covered.
     */
    private void retentionTick() {
        generationUseOrNoop(this::retentionTickWithinGeneration);
    }

    /** Test seam: one retention pass now (ADR-071 D9), as the 30-second schedule would run it. */
    void retentionTickForTesting() {
        retentionTick();
    }

    static final String NO_ARCHIVE_PEER_WARNING = "no archive peer is configured for this chain ("
            + StorageTierSettings.ARCHIVE_PEERS + "); this prune-history node serves no catch-up below its history"
            + " window, and the block bodies, message ids and outcome records it prunes are recoverable only from an"
            + " archive";

    /** ADR-076 D11 rule 4: a body-archive tick strips at most this many blocks. */
    static final long BODY_STRIP_MAX_BLOCKS = 1_000;
    /** ADR-076 D11 rule 4: and stops after about this long, checked between blocks. */
    static final long BODY_STRIP_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    static final String NO_ARCHIVE_PEER_BODIES_WARNING = "no archive peer is configured for this chain ("
            + StorageTierSettings.ARCHIVE_PEERS + "); with " + StateHistorySettings.ARCHIVE_BODIES + " this node "
            + "serves no catch-up below its body cursor, so a node replaying from genesis, or a replay archive node "
            + "filling a gap, needs a peer that keeps every body (plain archive or prune-proofs)";

    private String noArchivePeerWarning() {
        return storageTier.archivesBodies() ? NO_ARCHIVE_PEER_BODIES_WARNING : NO_ARCHIVE_PEER_WARNING;
    }

    /**
     * Rules 1 and 2 of the body strip horizon (ADR-076 D11), as {@code prune-history} computes its horizon: the
     * newest anchor confirmation still on L1's canonical chain less {@code retention.keep-blocks} (no anchor: nothing),
     * every sink cursor, and the cutover cap; with what bounds it.
     */
    record BodyHorizon(long height, String heldBy) {
    }

    BodyHorizon bodyHorizon(AppLedgerStore currentLedger) {
        long anchored = AnchorConfirmations.newestConfirmedHeight(
                currentLedger.metaBytes(AnchorConfirmations.META_KEY));
        if (anchored <= 0) {
            return new BodyHorizon(Long.MIN_VALUE, "no L1-confirmed anchor yet");
        }
        long horizon = anchored - config.retentionKeepBlocks();
        String heldBy = "the anchored height " + anchored + " less retention.keep-blocks "
                + config.retentionKeepBlocks();
        for (SinkRunner runner : sinkRunners) {
            long cursor = runner.cursor();
            if (cursor < horizon) {
                horizon = cursor;
                heldBy = "sink '" + runner.id() + "' has delivered only through height " + cursor;
            }
        }
        long capped = cutoverPruningCap(horizon);
        if (capped < horizon) {
            horizon = capped;
            heldBy = "the cutover marker holds pruning";
        }
        return new BodyHorizon(horizon, heldBy);
    }

    /**
     * ADR-076 D11: one bounded strip on the retention tick. The horizon is the minimum of rules 1 and 2 and
     * archived-through (rule 3, ignored when stale), recomputed on every pass; the strip stops after
     * {@link #BODY_STRIP_MAX_BLOCKS} blocks or {@link #BODY_STRIP_BUDGET_NANOS}. Only bodies go: message ids, outcome
     * records and indexes stay.
     */
    private void bodyArchiveTick(AppLedgerStore currentLedger) {
        Optional<StateHistoryBodyArchive> bodies = currentLedger.stateHistorySealer()
                .flatMap(StateHistorySealer::bodies);
        if (bodies.isEmpty()) {
            return;
        }
        long horizon = Math.min(bodyHorizon(currentLedger).height(),
                bodies.get().strippableThrough());
        if (horizon > currentLedger.pruneCursor()) {
            try {
                currentLedger.pruneBodiesBelow(horizon, BODY_STRIP_MAX_BLOCKS, BODY_STRIP_BUDGET_NANOS);
            } catch (Exception e) {
                log.warn("App-chain body archive strip failed (errorType={})", e.getClass().getName());
            }
        }
    }

    private void retentionTickWithinGeneration() {
        AppLedgerStore currentLedger = ledger;
        if (!running.get() || currentLedger == null) {
            return;
        }
        if (storageTier.archivesBodies()) {
            bodyArchiveTick(currentLedger);
            return;
        }
        if (!storageTier.prunesHistory()) {
            return;
        }
        long anchored = AnchorConfirmations.newestConfirmedHeight(
                currentLedger.metaBytes(AnchorConfirmations.META_KEY));
        long horizon = anchored - config.retentionKeepBlocks();
        // Never prune ahead of a sink that hasn't delivered those blocks yet —
        // otherwise the sink would later deliver bodies already stripped (data
        // loss). Cap the horizon at the slowest sink cursor.
        for (SinkRunner runner : sinkRunners) {
            horizon = Math.min(horizon, runner.cursor());
        }
        horizon = cutoverPruningCap(horizon);
        if (horizon > currentLedger.pruneCursor()) {
            try {
                currentLedger.pruneBodiesBelow(horizon);
            } catch (Exception e) {
                log.warn("App-chain retention tick failed (errorType={})",
                        e.getClass().getName());
            }
        }
        if (horizon > currentLedger.historyPruneCursor()) {
            try {
                currentLedger.pruneHistoryBelow(horizon);
            } catch (Exception e) {
                log.warn("App-chain history retention tick failed (errorType={})",
                        e.getClass().getName());
            }
        }
    }

    /**
     * Inject {@code ~fx/result} messages for locally-terminal CHAIN outcomes
     * (ADR-010 F8) — the same internal member-signed path as governance and
     * L1 observations; external submit() rejects {@code ~} topics. Repeats
     * (throttled) until the interpreter's closure is observed; duplicates are
     * deterministic no-ops (first result wins).
     */
    private void fxResultInjectionTick() {
        generationUseOrNoop(this::fxResultInjectionTickWithinGeneration);
    }

    private void fxResultInjectionTickWithinGeneration() {
        EffectRuntime currentFx = effectRuntime;
        if (!running.get() || currentFx == null || !group.containsAt(signer.publicKeyHex(), tipHeight() + 1)) {
            return; // only a member active at the next height signs ~fx/result
        }
        for (EffectRuntime.Injection injection : currentFx.pendingInjections(32, 60_000)) {
            // Per-iteration guard: one poisoned entry must never starve the batch
            try {
                FxResultBody body =
                        new FxResultBody(
                                FxResultBody.BODY_VERSION,
                                injection.height(), injection.ordinal(),
                                injection.confirmed()
                                        ? EffectOutcome.CONFIRMED
                                        : EffectOutcome.FAILED,
                                injection.confirmed()
                                        ? truncateRef(injection.externalRef())
                                        : truncateReason(injection.reason()),
                                injection.confirmed() ? injection.detailHash() : null);
                injectFxResult(body);
            } catch (Exception e) {
                log.warn("App-chain '{}' result injection for {}/{} failed (errorType={})",
                        config.chainId(), injection.height(), injection.ordinal(),
                        e.getClass().getName());
            }
        }
    }

    private static byte[] truncateReason(String reason) {
        return truncateRef((reason != null ? reason : "")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static byte[] truncateRef(byte[] ref) {
        int max = FxResultBody.MAX_EXTERNAL_REF_BYTES;
        return ref == null ? new byte[0]
                : ref.length <= max ? ref : java.util.Arrays.copyOf(ref, max);
    }

    /** Pool + relay a member-signed ~fx/result through its dedicated internal path; returns the pool outcome. */
    private AppMsgPool.AddResult injectFxResult(FxResultBody body) {
        byte[] encoded = body.encode();
        requireOwnEnvelopeProfile(FxResultBody.TOPIC, encoded);
        OwnEnvelope sequenced = sequenceOwn(FxResultBody.TOPIC, encoded,
                expiresAt(config.defaultTtlSeconds()), true);
        if (sequenced.added() == AppMsgPool.AddResult.FULL) {
            countDrop("pool_full");
            return sequenced.added(); // the injection tick retries; an operator cancel answers 429
        }
        if (sequenced.added() == AppMsgPool.AddResult.ADDED) {
            record(sequenced.message(), ReceivedAppMessage.Source.LOCAL);
        }
        return sequenced.added();
    }

    /**
     * Effect outbox retention (ADR-010 F3) — independent of body retention
     * and of anchoring: resolved records prune once older than
     * {@code effects.retention.keep-blocks} behind the tip, capped at the
     * executor's intake cursor. The ledger enforces the safety rules (live
     * obligations and future-expiry records never prune).
     */
    private void fxRetentionTick() {
        generationUseOrNoop(this::fxRetentionTickWithinGeneration);
    }

    private void fxRetentionTickWithinGeneration() {
        AppLedgerStore currentLedger = ledger;
        if (!running.get() || currentLedger == null) {
            return;
        }
        long keepBlocks = parseLongSetting("effects.retention.keep-blocks", 100_000);
        // NEVER prune inside the consensus result window: the interpreter
        // consults the fx CF there, and CF contents must be identical on
        // every node or incorporation forks (ADR-010 F8)
        long resultWindow = parseLongSetting("effects.result-window-blocks", 100_000);
        long fxHorizon = currentLedger.tipHeight() - Math.max(keepBlocks, resultWindow);
        long intakeCursor = currentLedger.fxIntakeCursor(-1);
        if (intakeCursor >= 0) {
            fxHorizon = Math.min(fxHorizon, intakeCursor);
        }
        if (fxHorizon > 0) {
            try {
                int pruned = currentLedger.fxPruneBelow(fxHorizon);
                if (pruned > 0) {
                    log.info("App-chain '{}' pruned {} resolved effect record(s) below height {}",
                            config.chainId(), pruned, fxHorizon);
                }
            } catch (Exception e) {
                log.warn("App-chain effect retention failed (errorType={})",
                        e.getClass().getName());
            }
        }
    }

    // ------------------------------------------------------------------
    // ADR-068 D7 cutover marker
    // ------------------------------------------------------------------

    /**
     * The cutover marker beside this chain's store. An existing store without one is refused: this build starts on
     * retained state only after the stop-all cutover (D7), which writes it. A store this build creates gets the genesis
     * marker first, so a later start never mistakes it for a store of the old build.
     */
    private CutoverMarker requireCutoverMarker(boolean existingStore) {
        Path storeDir = Path.of(ledgerPath);
        CutoverMarker marker;
        try {
            marker = CutoverMarker.read(storeDir);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("App-chain '" + config.chainId() + "': the cutover marker "
                    + CutoverMarker.pathFor(storeDir) + " is invalid (" + invalid.getMessage() + ")", invalid);
        }
        if (marker == null) {
            if (existingStore) {
                throw new IllegalStateException("App-chain '" + config.chainId() + "': the store at " + storeDir
                        + " has no cutover marker beside it (" + CutoverMarker.pathFor(storeDir) + "). This build "
                        + "starts an existing store only after the stop-all cutover (ADR-068 D7): with every member "
                        + "stopped, run 'yano.sh appchain cutover report', 'plan' and 'mark' on the stopped stores. For "
                        + "a store restored from a snapshot, write its marker from the donor's with 'yano.sh appchain "
                        + "cutover adopt'.");
            }
            marker = CutoverMarker.genesis(config.chainId());
            marker.write(storeDir);
            log.info("App-chain '{}': new store; wrote the genesis cutover marker {}", config.chainId(),
                    CutoverMarker.pathFor(storeDir));
        }
        String refusal = null;
        if (!marker.chainId.equals(config.chainId())) {
            refusal = "it was written for chain '" + marker.chainId + "'";
        } else if (marker.blockMaxBytes > 0 && (marker.blockMaxBytes != config.blockMaxBytes()
                || marker.maxMessageBytes != config.maxMessageBytes())) {
            refusal = "the cutover checked block.max-bytes=" + marker.blockMaxBytes + " and max-message-bytes="
                    + marker.maxMessageBytes + ", but this node is configured with " + config.blockMaxBytes()
                    + " and " + config.maxMessageBytes();
        }
        if (refusal != null) {
            throw new IllegalStateException("App-chain '" + config.chainId() + "': refusing the cutover marker "
                    + CutoverMarker.pathFor(storeDir) + ": " + refusal);
        }
        return marker;
    }

    /**
     * Bind the opened store to its cutover marker (ADR-068 D7, D11). Until the tip passes the target {@code T}, a
     * member that took part in the cutover runs the build the cutover planned with. At or above {@code T}: the block at {@code T} has the target
     * hash, the membership after {@code T} is the one the plan checked, and the reserve floor holds for the
     * membership after the tip and every scheduled epoch. Below {@code T} the engine checks the last two when it
     * gets there, and votes only then.
     */
    private void verifyCutoverMarker(AppLedgerStore ledgerStore, CutoverMarker marker) {
        long tip = ledgerStore.tipHeight();
        long target = marker.targetHeight;
        String refusal = null;
        // The build binds the members that take part in the cutover; a node that joins later (a join marker) may
        // run a later release.
        if (!marker.member.isEmpty() && tip <= target && !marker.member.equalsIgnoreCase(signer.publicKeyHex())) {
            // Until the chain passes the target, the marker belongs to the member it was written for. After it,
            // the documented key rotation changes this node's key.
            refusal = "it was written for member " + marker.member + ", not this node's key " + signer.publicKeyHex();
        } else if (CutoverMarker.ORIGIN_CUTOVER.equals(marker.origin) && tip <= target
                && !marker.build.equals(BuildIdentity.current())) {
            refusal = "this build (" + BuildIdentity.current() + ") is not the build the cutover was planned with ("
                    + marker.build + ")";
        } else if (tip >= target && target > 0 && !java.util.Arrays.equals(marker.targetHash,
                ledgerStore.block(target).map(AppBlockCodec::blockHash).orElse(null))) {
            refusal = "the block at the target height " + target + " is not the target block "
                    + HexUtil.encodeHexString(marker.targetHash);
        } else if (tip == target && !marker.membersAfterTarget.isEmpty()
                && (!marker.membersAfterTarget.equals(group.membersAt(target + 1))
                || marker.thresholdAfterTarget != group.thresholdAt(target + 1))) {
            refusal = "the membership after the target height " + target + " is not the one the cutover checked";
        }
        if (refusal != null) {
            throw new IllegalStateException("App-chain '" + config.chainId() + "': refusing to start on the "
                    + "cutover marker " + CutoverMarker.pathFor(Path.of(ledgerPath)) + ": " + refusal);
        }
        if (tip >= target) {
            // ADR-068 D11: a fresh proposal, after the NewView reserve, must keep room for one maximal message.
            // Creating a chain and starting at or above the cutover target refuse here; an existing chain below
            // the floor would otherwise trim pooled messages away one per tick.
            String violation = AppChainEngine.floorViolationFrom(config, group, tip + 1);
            if (violation != null) {
                throw new IllegalStateException("App-chain '" + config.chainId() + "': " + violation
                        + ". block.max-bytes and max-message-bytes are part of a chain's consensus profile: for a new "
                        + "chain raise the first or lower the second on every member; an existing chain needs a "
                        + "membership within the floor.");
            }
        }
        log.info("App-chain '{}': cutover marker {} (target height {}, tip {}{}{})", config.chainId(),
                marker.origin, target, tip, marker.legacyHeight > 0 ? ", legacy height " + marker.legacyHeight : "",
                marker.pruningHeld() ? ", body pruning held at " + marker.pruningFloor : "");
    }

    /** Test hook between the sidecar import and the verified marker, inert in production. */
    private volatile Runnable afterResyncImport = () -> { };

    void injectAfterResyncImport(Runnable hook) {
        this.afterResyncImport = hook != null ? hook : () -> { };
    }

    /**
     * ADR-068 §8: the restored store holds the donor's promises (its consensus and vote-lock records above the tip,
     * its observation journal) and its delivery progress. Replace them with this member's own records from the
     * sidecar beside the store, when there is one. A sidecar for another chain or member, or one exported against
     * another snapshot (another tip height or hash), refuses the start. A restore of this member's own snapshot keeps
     * its records: nothing is discarded or imported.
     */
    private void importResyncSidecar(AppLedgerStore ledgerStore, SnapshotManifest.PreOpen restored) {
        Path storeDir = Path.of(ledgerPath);
        if (restored.manifest().path("signerKey").asText("").equalsIgnoreCase(signer.publicKeyHex())) {
            // This member's own snapshot: its records are its own promises. Keep them; nothing to discard.
            if (Files.exists(ResyncSidecar.pathFor(storeDir))) {
                throw new IllegalStateException("App-chain '" + config.chainId() + "': this is a restore of this "
                        + "member's own snapshot, which keeps its records; the resync sidecar "
                        + ResyncSidecar.pathFor(storeDir) + " would be ignored. A sidecar goes with a donor's "
                        + "snapshot: place the donor's snapshot it was exported against");
            }
            log.info("App-chain '{}': restored this member's own snapshot at height {}; its records are kept",
                    config.chainId(), ledgerStore.tipHeight());
            return;
        }
        ResyncSidecar sidecar;
        try {
            sidecar = ResyncSidecar.read(storeDir);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("App-chain '" + config.chainId() + "': the resync sidecar "
                    + ResyncSidecar.pathFor(storeDir) + " is invalid (" + invalid.getMessage() + ")", invalid);
        }
        long tip = ledgerStore.tipHeight();
        if (sidecar != null) {
            String refusal = !sidecar.chainId.equals(config.chainId())
                    ? "it was exported for chain '" + sidecar.chainId + "'"
                    : !sidecar.member.equalsIgnoreCase(signer.publicKeyHex())
                    ? "it holds member " + sidecar.member + "'s records, not this node's (" + signer.publicKeyHex() + ")"
                    : sidecar.aboveHeight != tip || !java.util.Arrays.equals(sidecar.aboveHash,
                    tip == 0 ? new byte[0] : ledgerStore.tipHash())
                    ? "it was exported against another snapshot (height " + sidecar.aboveHeight + "), not this one "
                    + "(height " + tip + "); export it again against this snapshot"
                    : null;
            if (refusal != null) {
                throw new IllegalStateException("App-chain '" + config.chainId() + "': refusing the resync sidecar "
                        + ResyncSidecar.pathFor(storeDir) + ": " + refusal);
            }
        }
        ResyncSidecar.apply(ledgerStore, tip, sidecar);
        afterResyncImport.run();
        if (sidecar == null) {
            log.warn("App-chain '{}': restored a donor's snapshot at height {} with no resync sidecar at {}: the "
                    + "donor's records above it were discarded and none of this member's were imported. A member "
                    + "that was stranded must export its sidecar before its store is replaced", config.chainId(),
                    tip, ResyncSidecar.pathFor(storeDir));
        } else {
            log.info("App-chain '{}': restored store at height {}: the donor's records above it discarded; this "
                            + "member's own imported ({} consensus records, {} observation journal entries, {} sink "
                            + "cursors)", config.chainId(), tip, sidecar.meta.size(), sidecar.observations.size(),
                    sidecar.sinkCursors.size());
        }
    }

    /** The marker as last read: the startup copy, or a fresh read for limits needed before start. */
    private CutoverMarker currentCutoverMarker() {
        CutoverMarker marker = cutoverMarker;
        if (marker != null) {
            return marker;
        }
        try {
            return CutoverMarker.read(Path.of(ledgerPath));
        } catch (RuntimeException invalid) {
            return null; // start refuses it with the reason
        }
    }

    /** ADR-068 D7: {@code P + R(n) + 64} until the cutover's legacy height finalizes, else 0. */
    long legacyReproposeBound() {
        CutoverMarker marker = currentCutoverMarker();
        if (marker == null || marker.legacyHeight == 0) {
            return 0;
        }
        AppLedgerStore currentLedger = ledger;
        return currentLedger != null && currentLedger.tipHeight() >= marker.legacyHeight
                ? 0 : marker.legacyReproposeMaxBytes;
    }

    /** The largest body admitted on a reserved {@code ~} topic before its per-topic check. */
    long systemTopicMaxBytes() {
        return Math.max(config.blockMaxBytes(), legacyReproposeBound());
    }

    /**
     * ADR-068 D7 body-pruning hold: while a member is below the cutover target, keep every body above the lowest
     * laggard tip so certified catch-up can serve it. Re-read on each pass, so the operator's release takes effect
     * without a restart; an unreadable marker prunes nothing.
     */
    private long cutoverPruningCap(long horizon) {
        CutoverMarker marker;
        try {
            marker = CutoverMarker.read(Path.of(ledgerPath));
        } catch (RuntimeException unreadable) {
            log.warn("App-chain '{}': cutover marker unreadable; holding body pruning", config.chainId());
            return Long.MIN_VALUE;
        }
        return marker != null && marker.pruningHeld() ? Math.min(horizon, marker.pruningFloor) : horizon;
    }

    /**
     * Tip binding check on every start (008.1 I1.7): the stored tip block must
     * re-hash to the stored tip hash, and its finality cert must reach the
     * threshold of valid member signatures at that height. Catches snapshots
     * whose stored roots merely agree with each other.
     */
    /**
     * An earlier build marked this ledger before binding it. One that has
     * committed past the snapshot has run since its restore and is accepted
     * without binding; one at the snapshot height is bound in full; one below
     * it is a restore that build refused.
     */
    private boolean advancedPastLegacyRestore(SnapshotManifest.PreOpen restored, long tipHeight) {
        long manifestHeight = SnapshotManifest.height(restored.manifest());
        if (tipHeight < manifestHeight) {
            throw new IllegalStateException("Restored ledger tip " + tipHeight
                    + " is below manifest height " + manifestHeight
                    + " — a restore an earlier build refused; re-copy the snapshot");
        }
        return tipHeight > manifestHeight;
    }

    private void verifyTipCert(AppLedgerStore ledgerStore, LongFunction<byte[]> consensusContextAt) {
        long tipH = ledgerStore.tipHeight();
        if (tipH == 0) {
            return;
        }
        AppBlock tipBlock = ledgerStore.block(tipH).orElseThrow(() -> new IllegalStateException(
                "App-chain '" + config.chainId() + "': tip block " + tipH + " missing from the ledger"));
        byte[] recomputed = AppBlockCodec.blockHash(tipBlock);
        if (!java.util.Arrays.equals(recomputed, ledgerStore.tipHash())) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "': tip block hash does not recompute — corrupt or tampered ledger");
        }
        // The header must carry the consensus context of its height (membership epoch, threshold,
        // profiles), as catch-up requires; otherwise the members counted below are not the ones the
        // header commits to.
        byte[] expectedContext;
        try {
            expectedContext = consensusContextAt.apply(tipH);
        } catch (RuntimeException invalidContext) {
            // For example a retained membership epoch whose quorum is invalid.
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "': the consensus context at the tip height cannot be computed ("
                    + invalidContext.getClass().getSimpleName() + ") — corrupt or tampered ledger",
                    invalidContext);
        }
        if (!java.util.Arrays.equals(tipBlock.consensusContextDigest(), expectedContext)) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "': tip block consensus context differs from the context at its height (the membership, "
                    + "its epochs or the observer settings differ from the chain's) — corrupt or tampered ledger");
        }
        byte[] commitDigest;
        try {
            // ADR-068 D6: the signatures sign the certificate's certifying view.
            commitDigest = ConsensusDigests.certifiedCommit(tipBlock);
        } catch (IllegalArgumentException unsupported) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "': tip finality cert has an unsupported scheme — corrupt or tampered ledger");
        }
        // Same rule as every other certificate verifier: one invalid, duplicate or non-member
        // signature rejects the certificate. Membership is the epoch in effect at the tip's height
        // (persisted epoch history, loaded above), so a signer removed later still counts here.
        int valid = 0;
        Set<String> seen = new HashSet<>();
        for (FinalityCert.Signature sig : tipBlock.cert().signatures()) {
            String signerHex = HexUtil.encodeHexString(sig.signer()).toLowerCase(Locale.ROOT);
            if (sig.signer().length != 32 || sig.signature().length != AppChainConfig.ED25519_SIGNATURE_BYTES
                    || !group.containsAt(signerHex, tipH) || !seen.add(signerHex)
                    || !AppMessageSigner.verify(sig.signature(), commitDigest, sig.signer())) {
                throw new IllegalStateException("App-chain '" + config.chainId()
                        + "': tip finality cert has an invalid, duplicate or non-member signature "
                        + "— corrupt or tampered ledger");
            }
            valid++;
        }
        if (valid < group.thresholdAt(tipH)) {
            throw new IllegalStateException("App-chain '" + config.chainId()
                    + "': tip finality cert has " + valid + " valid member signature(s), below threshold "
                    + group.thresholdAt(tipH) + " — corrupt or tampered ledger");
        }
    }










    protected static RuntimeException propagateLifecycleFailure(
            Throwable failure,
            String message
    ) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException(message, failure);
    }













    private byte[] observationIdentityContext(byte[] observerProfileDigest,
                                              byte[] chainGenesisId,
                                              byte[] l1NetworkGenesisId) {
        byte[] chain = config.chainId().getBytes(StandardCharsets.UTF_8);
        byte[] identity = new byte[chain.length + chainGenesisId.length
                + l1NetworkGenesisId.length + observerProfileDigest.length];
        System.arraycopy(chain, 0, identity, 0, chain.length);
        System.arraycopy(chainGenesisId, 0, identity, chain.length, chainGenesisId.length);
        System.arraycopy(l1NetworkGenesisId, 0, identity,
                chain.length + chainGenesisId.length, l1NetworkGenesisId.length);
        System.arraycopy(observerProfileDigest, 0, identity, chain.length
                + chainGenesisId.length + l1NetworkGenesisId.length,
                observerProfileDigest.length);
        return Blake2bUtil.blake2bHash256(identity);
    }

    private byte[] l1NetworkGenesisId() {
        return ObserverConsensusProfile.networkGenesisId(config.pluginSettings(), protocolMagic);
    }

    private final List<FinalizedBlockListener> finalizedListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<SinkRunner> sinkRunners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /**
     * Auxiliary activation diagnostics retained for health/ADR-011.4. Values
     * deliberately contain only exception class names: plugin-supplied error
     * messages may contain configuration or secret material.
     */
    private final java.util.concurrent.ConcurrentMap<String, String> sinkActivationFailures =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Build finalized-stream sinks: built-in webhooks + selected plugin factories (E3.2). */
    private void buildSinks(AppLedgerStore ledgerStore) {
        sinkActivationFailures.clear();
        Set<String> claimedIds = new HashSet<>();
        Set<FinalizedStreamSink> claimedInstances =
                Collections.newSetFromMap(new IdentityHashMap<>());
        for (String url : config.webhookUrls()) {
            var sink = new WebhookSink(url, config.chainId(), log);
            String id = requireSinkId(sink);
            if (!claimedIds.add(id)) {
                throw new IllegalArgumentException("Duplicate finalized-stream sink id '" + id + "'");
            }
            claimedInstances.add(sink);
            SinkRunner runner = new SinkRunner(sink, id, ledgerStore, log);
            SinkRunner.initializeCursors(ledgerStore, List.of(runner));
            sinkRunners.add(runner);
        }
        // Auxiliary sinks are intentionally isolated: a filtered, broken or
        // misconfigured sink is diagnosed but cannot take down consensus.
        for (String scheme : configuredSchemes("sinks.")) {
            java.util.Map<String, String> sinkConfig = sinkConfigFor(scheme);
            List<FinalizedStreamSink> stagedSinks =
                    new ArrayList<>();
            List<SinkRunner> stagedRunners = new ArrayList<>();
            try {
                FinalizedStreamSinkFactory factory = pluginProviders.find(
                                FinalizedStreamSinkFactory.class, scheme)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "No selected FinalizedStreamSinkFactory for scheme '" + scheme
                                        + "' (available: "
                                        + pluginProviders.names(FinalizedStreamSinkFactory.class) + ")"));
                List<FinalizedStreamSink> sinks =
                        Objects.requireNonNull(factory.create(config.chainId(), sinkConfig),
                                "FinalizedStreamSinkFactory.create returned null");
                // Take ownership of every fresh non-null product in the
                // complete batch before invoking any product callback. If a
                // malformed/null/duplicate entry appears in the middle, a
                // valid tail product must still be rolled back.
                RuntimeException ownershipFailure = null;
                for (var sink : sinks) {
                    if (sink == null) {
                        if (ownershipFailure == null) {
                            ownershipFailure = new NullPointerException(
                                    "FinalizedStreamSinkFactory.create returned a null sink");
                        }
                        continue;
                    }
                    if (!claimedInstances.add(sink)) {
                        if (ownershipFailure == null) {
                            ownershipFailure = new IllegalArgumentException(
                                    "FinalizedStreamSinkFactory '" + scheme
                                            + "' returned the same sink instance more than once");
                        }
                        continue;
                    }
                    stagedSinks.add(sink);
                }
                if (ownershipFailure != null) {
                    throw ownershipFailure;
                }
                Set<String> stagedIds = new HashSet<>();
                for (var sink : stagedSinks) {
                    String id = requireSinkId(sink);
                    if (claimedIds.contains(id) || !stagedIds.add(id)) {
                        throw new IllegalArgumentException(
                                "Duplicate finalized-stream sink id '" + id + "'");
                    }
                    // Snapshot the validated identity exactly once. The
                    // runner never re-enters a stateful plugin id() callback.
                    stagedRunners.add(new SinkRunner(sink, id, ledgerStore, log));
                }
                for (var runner : stagedRunners) {
                    log.info("App-chain sink '{}' validated via {} plugin", runner.id(), scheme);
                }
                // Cursor migration is a two-phase operation: all remaining
                // plugin callbacks prepare first, then one atomic RocksDB
                // batch commits only after the whole sink batch validates.
                SinkRunner.initializeCursors(ledgerStore, stagedRunners);
                claimedIds.addAll(stagedIds);
                sinkActivationFailures.remove(scheme);
                // Final publication step. A malformed or stateful callback
                // above cannot leave a closed runner live or an inactive
                // persisted cursor.
                sinkRunners.addAll(stagedRunners);
            } catch (Throwable e) {
                closeUnownedSinks(stagedSinks, e);
                if (e instanceof Error fatal) {
                    throw fatal;
                }
                sinkActivationFailures.put(scheme, e.getClass().getName());
                // Plugin messages may include credentials from sink config.
                log.error("Failed to build '{}' sink(s) (errorType={})",
                        scheme, e.getClass().getName());
            }
        }
        if (!sinkRunners.isEmpty()) {
            // One registry-owned lifetime signal covers the complete sink set
            // published by this start cycle. It remains pending through an
            // interrupt-resistant delivery and through every product close,
            // keeping bundle providers/lifecycle/class-loader resources alive.
            pluginProviders.registerContributionCleanup(CompletableFuture.allOf(
                    sinkRunners.stream()
                            .map(SinkRunner::closeCompletion)
                            .toArray(CompletableFuture[]::new)));
        }
    }

    private static String requireSinkId(
            FinalizedStreamSink sink) {
        return requireOperationalProductId(
                sink.id(), "FinalizedStreamSink.id");
    }

    private void closeUnownedSinks(
            List<FinalizedStreamSink> sinks,
            Throwable failure) {
        Throwable outcome = failure;
        Set<FinalizedStreamSink> closed =
                Collections.newSetFromMap(new IdentityHashMap<>());
        ListIterator<FinalizedStreamSink> iterator =
                sinks.listIterator(sinks.size());
        while (iterator.hasPrevious()) {
            var sink = iterator.previous();
            if (!closed.add(sink)) {
                continue;
            }
            try {
                sink.close();
            } catch (Throwable closeFailure) {
                outcome = LifecycleFailures.merge(outcome, closeFailure);
            }
        }
        sinks.clear();
        if (outcome != failure) {
            throw propagateLifecycleFailure(outcome, "Finalized sink cleanup failed");
        }
    }

    /** Config sub-map for a sink scheme: yano.app-chain.sinks.<scheme>.* → stripped keys. */
    private java.util.Map<String, String> sinkConfigFor(String scheme) {
        return strippedSubMap("sinks." + scheme + ".");
    }

    /** Config sub-map for an executor scheme: yano.app-chain.effects.executors.<scheme>.* → stripped. */
    private java.util.Map<String, String> executorConfigFor(String scheme) {
        return strippedSubMap("effects.executors." + scheme + ".");
    }

    private java.util.Map<String, String> strippedSubMap(String prefix) {
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        for (var entry : config.pluginSettings().entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                result.put(entry.getKey().substring(prefix.length()), entry.getValue());
            }
        }
        return result;
    }

    /** Configured factory selectors below a namespace, in deterministic order. */
    private SortedSet<String> configuredSchemes(String prefix) {
        SortedSet<String> schemes = new TreeSet<>();
        for (String key : config.pluginSettings().keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String remainder = key.substring(prefix.length());
            int dot = remainder.indexOf('.');
            if (dot > 0) {
                schemes.add(remainder.substring(0, dot));
            }
        }
        return schemes;
    }

    /**
     * Build the Effect Runtime (ADR-010 F5) when this node is an executor:
     * built-in webhook executor when configured, plus selected
     * {@code AppEffectExecutorFactory} plugins — mirroring buildSinks. OFF by default; at
     * most one executor node per effect-type partition is the operator's
     * responsibility (ADR-010 F6), with idempotency as the safety net.
     */
    private void buildEffectRuntime(AppLedgerStore ledgerStore) {
        final boolean executorEnabled;
        try {
            executorEnabled = strictBooleanPluginSetting("effects.executor.enabled", false);
        } catch (RuntimeException e) {
            throw pluginActivationFailure("effect runtime settings for chain '"
                    + config.chainId() + "'", e);
        }
        if (!executorEnabled) {
            return;
        }
        EffectRuntime.Settings runtimeSettings;
        try {
            runtimeSettings = EffectRuntime.Settings.fromSettings(config.pluginSettings());
        } catch (RuntimeException e) {
            throw new PluginActivationException(
                    "Invalid effects.executor.* settings for app-chain '"
                            + config.chainId() + "'", e);
        }
        final boolean effectsEnabled;
        try {
            effectsEnabled = strictBooleanPluginSetting("effects.enabled", false);
        } catch (RuntimeException e) {
            throw pluginActivationFailure("effect runtime settings for chain '"
                    + config.chainId() + "'", e);
        }
        if (!effectsEnabled) {
            throw new PluginActivationException("App-chain '" + config.chainId()
                    + "': effects.executor.enabled=true requires effects.enabled=true", null);
        }
        java.util.List<AppEffectExecutor> executors =
                new java.util.ArrayList<>();
        Set<AppEffectExecutor> executorInstances =
                Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> executorIds = new HashSet<>();
        java.util.Map<String, java.util.Map<String, String>> executorConfigs =
                new java.util.LinkedHashMap<>();
        java.util.Map<String, EffectRuntime.ExecutorSource> executorSources =
                new java.util.LinkedHashMap<>();
        java.util.Map<String, String> webhookConfig = executorConfigFor("webhook");
        if (!webhookConfig.isEmpty()) {
            var webhookExecutor = new WebhookEffectExecutor(webhookConfig, log);
            String id = requireExecutorId(webhookExecutor);
            executors.add(stableExecutorIdentity(webhookExecutor, id));
            executorInstances.add(webhookExecutor);
            executorIds.add(id);
            executorConfigs.put(id, webhookConfig);
            executorSources.put(id, new EffectRuntime.ExecutorSource("system", "webhook"));
        }
        SortedSet<String> configuredExecutorSchemes = configuredSchemes("effects.executors.");
        configuredExecutorSchemes.remove("webhook"); // explicit SYSTEM built-in above wins
        for (String scheme : configuredExecutorSchemes) {
            java.util.Map<String, String> executorConfig = executorConfigFor(scheme);
            try {
                List<AppEffectExecutor> created =
                        createEffectExecutors(scheme, executorConfig);
                // Pre-own the complete fresh batch before invoking id() on
                // any product. This guarantees exact rollback even when a
                // null/duplicate/malformed middle entry precedes valid tail
                // products returned by the same factory.
                List<AppEffectExecutor>
                        stagedExecutors = new ArrayList<>();
                RuntimeException ownershipFailure = null;
                for (var executor : created) {
                    if (executor == null) {
                        if (ownershipFailure == null) {
                            ownershipFailure = new NullPointerException(
                                    "AppEffectExecutorFactory.create returned a null executor");
                        }
                        continue;
                    }
                    if (!executorInstances.add(executor)) {
                        if (ownershipFailure == null) {
                            ownershipFailure = new IllegalArgumentException(
                                    "AppEffectExecutorFactory '" + scheme
                                            + "' returned the same executor instance more than once");
                        }
                        continue;
                    }
                    stagedExecutors.add(executor);
                    executors.add(executor);
                }
                if (ownershipFailure != null) {
                    throw ownershipFailure;
                }
                int ownedIndex = executors.size() - stagedExecutors.size();
                for (var executor : stagedExecutors) {
                    String id = requireExecutorId(executor);
                    if (!executorIds.add(id)) {
                        throw new IllegalArgumentException(
                                "Duplicate app-chain effect executor id '" + id + "'");
                    }
                    // The validated identity is immutable for this product's
                    // lifetime. EffectRuntime must not re-enter a stateful
                    // plugin id() callback when binding config or reporting.
                    executors.set(ownedIndex, stableExecutorIdentity(executor, id));
                    ownedIndex++;
                    executorConfigs.put(id, executorConfig);
                    String bundleId = effectExecutorOwner(scheme);
                    executorSources.put(id,
                            new EffectRuntime.ExecutorSource(bundleId, scheme));
                    log.info("App-chain effect executor '{}' registered via {} plugin",
                            id, scheme);
                }
            } catch (Throwable e) {
                closeUnownedEffectExecutors(executors, e);
                if (e instanceof Error fatal) {
                    throw fatal;
                }
                throw pluginActivationFailure("effect executor factory '" + scheme
                        + "' for chain '" + config.chainId() + "'", e);
            }
        }
        if (executors.isEmpty() && !externalEffectsEnabled()) {
            throw new PluginActivationException("App-chain '" + config.chainId()
                    + "': effects.executor.enabled=true but no executors are configured "
                    + "(set effects.executors.<scheme>.* or enable effects.external.enabled)", null);
        }
        // Security posture (ADR-010 F12 / final review): operator effect
        // actions and external claim/report move real funds. If the REST
        // surface has no full key, it fails closed. The subsystem cannot see
        // app-module API-key config, so retain a best-effort operator banner.
        if (externalEffectsEnabled()) {
            log.warn("App-chain '{}': effects.external.enabled=true exposes claim/report over "
                    + "REST — configure an unscoped yano.app-chain.api.keys full key and restrict network "
                    + "access to the executor/operator network (ADR-010 F12)", config.chainId());
        }
        EffectRuntime createdRuntime = null;
        try {
            String executorIdentity = resolveEffectExecutorIdentity();
            String runtimeOwner = effectRuntimeOwner(executorIdentity, runtimeSettings.types());
            createdRuntime = new EffectRuntime(ledgerStore, config.chainId(), runtimeSettings,
                    executors, executorConfigs, executorSources, runtimeOwner, log);
            createdRuntime.setStableAnchorFrontier(this::stableAnchoredHeight);
            String unreachable = l1AnchoredGateUnreachableReason();
            if (unreachable != null) {
                createdRuntime.markL1AnchoredGateUnreachable(unreachable);
            }
            // Publish ownership before registering the lifetime signal. If a
            // custom registry rejects registration, startup rollback sees and
            // closes the runtime instead of directly double-closing products.
            this.effectRuntime = createdRuntime;
            pluginProviders.registerContributionCleanup(
                    createdRuntime.closeCompletion().toCompletableFuture());
        } catch (Throwable e) {
            if (createdRuntime == null) {
                closeUnownedEffectExecutors(executors, e);
            }
            if (e instanceof Error fatal) {
                throw fatal;
            }
            throw pluginActivationFailure("effect runtime for chain '"
                    + config.chainId() + "'", e);
        }
        log.info("App-chain '{}' effect runtime enabled: executors={}, tick={}ms, maxParallel={}",
                config.chainId(), executors.stream()
                        .map(AppEffectExecutor::id).toList(),
                runtimeSettings.tickMs(), runtimeSettings.maxParallel());
    }

    private void closeUnownedEffectExecutors(
            List<AppEffectExecutor> executors,
            Throwable failure) {
        Throwable outcome = failure;
        ListIterator<AppEffectExecutor> iterator =
                executors.listIterator(executors.size());
        Set<AppEffectExecutor> closed =
                Collections.newSetFromMap(new IdentityHashMap<>());
        while (iterator.hasPrevious()) {
            var executor = iterator.previous();
            if (!closed.add(executor)) {
                continue;
            }
            try {
                executor.close();
            } catch (Throwable closeFailure) {
                outcome = LifecycleFailures.merge(outcome, closeFailure);
            }
        }
        executors.clear();
        if (outcome != failure) {
            throw propagateLifecycleFailure(outcome, "Effect executor cleanup failed");
        }
    }

    private static String requireExecutorId(
            AppEffectExecutor executor) {
        return requireOperationalProductId(
                executor.id(), "AppEffectExecutor.id");
    }

    private static String requireOperationalProductId(String value, String source) {
        String id = Objects.requireNonNull(value, source + " returned null");
        if (id.isEmpty() || id.length() > 128
                || !isAsciiIdentifierStart(id.charAt(0))) {
            throw new IllegalArgumentException(source
                    + " must be 1-128 ASCII identifier characters");
        }
        for (int index = 1; index < id.length(); index++) {
            char character = id.charAt(index);
            if (!isAsciiIdentifierStart(character)
                    && character != '.' && character != '_' && character != '-'
                    && character != ':' && character != '+') {
                throw new IllegalArgumentException(source
                        + " must be 1-128 ASCII identifier characters");
            }
        }
        return id;
    }

    private static boolean isAsciiIdentifierStart(char value) {
        return value >= 'A' && value <= 'Z'
                || value >= 'a' && value <= 'z'
                || value >= '0' && value <= '9';
    }

    private static AppEffectExecutor
    stableExecutorIdentity(
            AppEffectExecutor delegate,
            String id
    ) {
        return new AppEffectExecutor() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public boolean supports(String effectType) {
                return delegate.supports(effectType);
            }

            @Override
            public Set<String> effectTypes() {
                Set<String> declared = delegate.effectTypes();
                return declared != null ? Set.copyOf(declared) : null;
            }

            @Override
            public EffectExecutorOperationalSnapshot
                    operationalSnapshot() {
                return delegate.operationalSnapshot();
            }

            @Override
            public Optional<String> publicDocument(String name) {
                return delegate.publicDocument(name);
            }

            @Override
            public EffectExecution execute(
                    EffectExecutionContext context,
                    PendingEffect effect
            ) throws Exception {
                return delegate.execute(context, effect);
            }

            @Override
            public void close() {
                delegate.close();
            }
        };
    }

    private boolean strictBooleanPluginSetting(String key, boolean defaultValue) {
        String raw = config.pluginSettings().get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!normalized.equals("true") && !normalized.equals("false")) {
            throw new IllegalStateException("Invalid boolean value for " + key + ": '" + raw + "'");
        }
        return Boolean.parseBoolean(normalized);
    }

    /**
     * Stable physical-executor identity. The generated sidecar deliberately
     * lives beside the checkpointed chain directory: member-key rotation on
     * this node preserves pending results, while restoring another node's
     * checkpoint does not import that node's leases/status/cursors.
     */
    private String resolveEffectExecutorIdentity() throws java.io.IOException {
        String configured = config.pluginSettings()
                .getOrDefault("effects.executor.identity", "").trim();
        if (!configured.isEmpty()) {
            if (configured.length() > 512) {
                throw new IllegalArgumentException(
                        "effects.executor.identity must be at most 512 characters");
            }
            return configured;
        }

        java.nio.file.Path chainPath = java.nio.file.Path.of(ledgerPath).toAbsolutePath();
        java.nio.file.Path identityPath = chainPath.resolveSibling(
                chainPath.getFileName() + ".effect-executor-id");
        java.nio.file.Path parent = identityPath.getParent();
        if (parent != null) {
            java.nio.file.Files.createDirectories(parent);
        }
        if (!java.nio.file.Files.exists(identityPath)) {
            String candidate = "local:" + java.util.UUID.randomUUID();
            try {
                java.nio.file.Files.writeString(identityPath, candidate,
                        java.nio.charset.StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE);
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
                // A concurrent startup won creation; read its identity below.
            }
        }
        String identity = java.nio.file.Files.readString(identityPath,
                java.nio.charset.StandardCharsets.UTF_8).trim();
        if (identity.isEmpty() || identity.length() > 512) {
            throw new IllegalStateException("Malformed effect executor identity sidecar: "
                    + identityPath);
        }
        return identity;
    }

    /**
     * Fixed-size, collision-resistant binding of a physical executor identity
     * and its exact type partition. Length-prefixing avoids delimiter
     * ambiguities; hashing keeps the stored owner inside the runtime-CF bound
     * even when the configured identity is at its documented maximum.
     */
    static String effectRuntimeOwner(String executorIdentity, Set<String> types) {
        return EffectRuntime.effectRuntimeOwner(executorIdentity, types);
    }

    @Override
    public AutoCloseable subscribeFinalized(FinalizedBlockListener listener) {
        Objects.requireNonNull(listener, "listener");
        finalizedListeners.add(listener);
        return () -> finalizedListeners.remove(listener);
    }

    // Block timing for status/metrics (008.1 I1.8)
    private volatile long lastBlockAtMillis;
    private final java.util.ArrayDeque<Long> recentBlockIntervals = new java.util.ArrayDeque<>();

    private void onBlockFinalized(AppBlock block, byte[] blockHash) {
        generationUseOrNoop(() -> onBlockFinalizedWithinGeneration(block, blockHash));
    }

    /**
     * After a commit (ADR 008.1.1, I1.2b), on every node: drop pooled messages at or below the floors the block
     * raised, since no honest proposer can include them any more, then sequence this node's own orphans again.
     */
    private void reconcilePoolAfterCommit(AppBlock block) {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            return;
        }
        // The block's own highest seq per sender, as the ledger computes the new floor; no ledger read.
        Map<ByteBuffer, Long> blockMax = new HashMap<>();
        for (AppMessage message : block.messages()) {
            byte[] sender = message.getSender();
            if (sender == null || sender.length == 0 || message.getSenderSeq() <= 0
                    || !AppLedgerStore.ordinarySeqDomain(message.getTopic())) {
                continue;
            }
            blockMax.merge(ByteBuffer.wrap(sender), message.getSenderSeq(), Math::max);
        }
        List<AppMessage> purged = pool.commitFloors(blockMax);
        for (int index = 0; index < purged.size(); index++) {
            countDrop("stale_purged");
        }
        ownPending.finalized(block.messages());
        if (ownPending.pendingCount() > 0) {
            queueResequencing();
        }
    }

    /**
     * Run {@link #resequenceOwnOrphans} on the runtime scheduler, off the commit thread: the pass takes
     * {@link #ownSequenceOrder} and the peer links, so the engine or a catch-up thread never waits on them, and the
     * pass itself starts holding no lock.
     */
    private void queueResequencing() {
        ScheduledExecutorService exec = scheduler;
        if (exec == null || !resequencingQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            exec.execute(() -> {
                resequencingQueued.set(false);
                generationUseOrNoop(this::resequenceOwnOrphans);
            });
        } catch (RejectedExecutionException stopping) {
            resequencingQueued.set(false); // stopping: pending messages do not survive a restart anyway
        }
    }

    /**
     * Sequence this node's orphans again (I1.2b): own messages it accepted whose seq is now at or below its
     * finalized floor without being finalized. No honest proposer can include them, and enforcing followers reject
     * them. Each is signed again with the same topic, body and expiry under a new seq, pooled and relayed, and its
     * old id is aliased to the new one (kept past expiry, bounded; gone on a restart). Bounded per commit; a message
     * already finalized under its id is never sequenced again, and one sequenced {@link #resequenceMaxAttempts} times
     * is dropped as stale.
     */
    void resequenceOwnOrphans() {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            return;
        }
        try {
            if (dropOwnPendingUnlessActiveMember(currentLedger)) {
                return;
            }
            long floor = currentLedger.senderSeq(signer.publicKey());
            long now = System.currentTimeMillis() / 1000;
            int actioned = 0; // entries skipped for unavailable admission do not count
            for (OwnPendingMessages.Pending orphan : ownPending.atOrBelow(floor, Integer.MAX_VALUE)) {
                if (actioned >= resequenceMaxPerCommit) {
                    break;
                }
                actioned++;
                AppMessage old = orphan.message();
                String oldId = old.getMessageIdHex();
                if (currentLedger.finalizedId(old.getMessageId())) {
                    ownPending.forget(oldId); // finalized meanwhile: never sequence it again
                    continue;
                }
                if (old.isExpired(now)) {
                    ownPending.forget(oldId);
                    countDrop("own_expired");
                    continue;
                }
                if (orphan.resequenced() >= resequenceMaxAttempts) {
                    pool.remove(List.of(old));
                    ownPending.dropStale(old);
                    countDrop("own_orphaned");
                    countDrop("own_dropped_stale");
                    AppMessageLog.LOG.info("App-chain '{}': own message {} seq {} orphaned at floor {} — dropped as "
                            + "stale after {} re-sequencing(s)", config.chainId(), oldId, old.getSenderSeq(), floor,
                            orphan.resequenced());
                    continue;
                }
                Admission admission = admitAgain(old, floor);
                if (admission != Admission.ADMITTED) {
                    if (admission == Admission.UNAVAILABLE) {
                        actioned--; // retried at the next commit; not an attempt
                    }
                    continue;
                }
                OwnEnvelope again;
                try {
                    again = sequenceOwn(old.getTopic(), old.getBody().clone(), old.getExpiresAt(), true,
                            pool.capacity(), old, false);
                } catch (IllegalStateException stoppingOrExpired) {
                    if (!old.isExpired(System.currentTimeMillis() / 1000)) {
                        return; // stopping: pending messages do not survive a restart anyway
                    }
                    ownPending.forget(oldId); // expired while waiting for the lock; the rest still get their turn
                    countDrop("own_expired");
                    continue;
                }
                if (again == null) {
                    continue; // drained or replaced meanwhile
                }
                if (again.added() != AppMsgPool.AddResult.ADDED) {
                    return; // pool full even for accepted work: retry at the next commit
                }
                countDrop("own_orphaned");
                resequencedCount.incrementAndGet();
                AppMessageLog.LOG.info("App-chain '{}': own message {} seq {} orphaned at floor {} — re-sequenced as "
                        + "{} seq {}", config.chainId(), oldId, old.getSenderSeq(), floor,
                        again.message().getMessageIdHex(), again.message().getSenderSeq());
                record(again.message(), ReceivedAppMessage.Source.LOCAL);
            }
        } catch (RuntimeException failure) {
            // Best-effort: entries stay tracked and the next commit tries again. A scheduler task must not throw.
            log.warn("App-chain '{}' re-sequencing pass failed (errorType={})", config.chainId(),
                    failure.getClass().getName());
        }
    }

    /**
     * Peers refuse a sender that is not a member at the next height or in an epoch scheduled after it, so a node
     * retired from the member set can no longer get its own messages finalized: each one it still tracks ends as
     * dropped-stale (the client resubmits through a member), and nothing is sequenced or offered again. One finalized
     * meanwhile is only forgotten. Membership is checked again after the tracker is read: a node that became active
     * meanwhile (an epoch activated by catch-up, a static add) may have accepted messages that must not be dropped.
     *
     * @return true when this node is not an active member and the pass stops
     */
    private boolean dropOwnPendingUnlessActiveMember(AppLedgerStore currentLedger) {
        String self = signer.publicKeyHex();
        if (group.containsFrom(self, currentLedger.tipHeight() + 1)) {
            return false;
        }
        afterOwnMembershipCheckForTesting.run();
        List<OwnPendingMessages.Pending> snapshot = ownPending.atOrBelow(Long.MAX_VALUE, Integer.MAX_VALUE);
        long nextHeight = currentLedger.tipHeight() + 1;
        if (group.containsFrom(self, nextHeight)) {
            return false;
        }
        int dropped = 0;
        for (OwnPendingMessages.Pending tracked : snapshot) {
            AppMessage message = tracked.message();
            if (currentLedger.finalizedId(message.getMessageId())) {
                ownPending.forget(message.getMessageIdHex());
                continue;
            }
            pool.remove(List.of(message));
            ownPending.dropStale(message);
            countDrop("own_dropped_stale");
            dropped++;
        }
        if (dropped > 0) {
            AppMessageLog.LOG.info("App-chain '{}': this node is not an active member at height {} — {} own pending "
                    + "message(s) dropped as stale", config.chainId(), nextHeight, dropped);
        }
        return true;
    }

    private enum Admission { ADMITTED, REFUSED, UNAVAILABLE }

    /**
     * Local admission again, for a message a client submitted, before it is sequenced again: one the state now
     * refuses (for example one the proposer dropped on state grounds) ends as dropped-stale at once instead of being
     * gossiped again. When admission is unavailable the message waits for the next commit.
     */
    private Admission admitAgain(AppMessage old, long floor) {
        String topic = old.getTopic() == null ? "" : old.getTopic();
        if (topic.startsWith(SYSTEM_TOPIC_PREFIX) && !TopicCommandRules.TOPIC.equals(topic)) {
            return Admission.ADMITTED; // governance, privileged and effect results have their own checks at proposal
        }
        try {
            validateLocalSubmission(provisionalEnvelope(topic, old.getBody().clone(), old.getExpiresAt()));
            return Admission.ADMITTED;
        } catch (AppSubmissionRejectedException refused) {
            pool.remove(List.of(old));
            ownPending.dropStale(old);
            countDrop("own_orphaned");
            countDrop("own_dropped_stale");
            AppMessageLog.LOG.info("App-chain '{}': own message {} seq {} orphaned at floor {} — dropped as stale, "
                    + "admission now refuses it ({})", config.chainId(), old.getMessageIdHex(), old.getSenderSeq(),
                    floor, refused.code());
            return Admission.REFUSED;
        } catch (RuntimeException unavailable) {
            return Admission.UNAVAILABLE;
        }
    }

    /**
     * Offer this node's own unfinalized messages to its peers again, the same envelopes under the same ids (I1.2b):
     * each one still above the floor and pending for at least one full sweep interval, lowest seq first, bounded like
     * a re-sequencing pass. A peer whose full pool dropped the first copy admits this one; a peer that holds it counts
     * a duplicate. Nothing is signed again here, so one body never has two valid ids.
     */
    void reofferOwnPending() {
        AppLedgerStore currentLedger = ledger;
        if (currentLedger == null) {
            return;
        }
        try {
            if (dropOwnPendingUnlessActiveMember(currentLedger)) {
                return;
            }
            long floor = currentLedger.senderSeq(signer.publicKey());
            for (AppMessage message : ownPending.reofferable(floor, resequenceMaxPerCommit)) {
                relay(message);
            }
        } catch (RuntimeException failure) {
            // Best-effort: the next sweep offers them again. A scheduler task must not throw.
            log.warn("App-chain '{}' re-offer pass failed (errorType={})", config.chainId(),
                    failure.getClass().getName());
        }
    }

    private void sweepOwnPending(long nowSeconds) {
        int expired = ownPending.sweepExpired(nowSeconds);
        for (int index = 0; index < expired; index++) {
            countDrop("own_expired");
        }
    }

    @Override
    public Optional<PendingMessageStatus> pendingMessageStatus(byte[] messageId) {
        return generationUseOr(Optional.empty(), () -> {
            String requested = HexUtil.encodeHexString(messageId);
            OwnPendingMessages.Lookup own = ownPending.lookup(requested);
            if (own != null) {
                return Optional.of(new PendingMessageStatus(requested,
                        PendingMessageStatus.State.valueOf(own.state().name()), own.currentIdHex()));
            }
            if (pool.contains(requested)) {
                return Optional.of(new PendingMessageStatus(requested, PendingMessageStatus.State.PENDING,
                        requested));
            }
            return Optional.empty();
        });
    }

    private void onBlockFinalizedWithinGeneration(AppBlock block, byte[] blockHash) {
        long now = System.currentTimeMillis();
        lastProgressAt = now;
        try {
            reconcilePoolAfterCommit(block);
        } catch (RuntimeException failure) {
            // Pool hygiene is best-effort; the next commit retries it. It must not stop the listeners below.
            log.warn("App-chain '{}' post-commit pool reconciliation failed (errorType={})", config.chainId(),
                    failure.getClass().getName());
        }
        synchronized (recentBlockIntervals) {
            if (lastBlockAtMillis > 0) {
                recentBlockIntervals.addLast(now - lastBlockAtMillis);
                while (recentBlockIntervals.size() > 20) {
                    recentBlockIntervals.pollFirst();
                }
            }
            lastBlockAtMillis = now;
        }
        acknowledgeIntegratedObservations(block);
        ObservationRuntime genericObservations = genericObservationRuntime;
        if (genericObservations != null) {
            genericObservations.onFinalized();
        }
        for (FinalizedBlockListener listener : finalizedListeners) {
            try {
                listener.onFinalized(block, blockHash);
            } catch (Exception e) {
                log.warn("Finalized-block listener failed (errorType={})",
                        e.getClass().getName());
            }
        }
        if (eventBus != null) {
            try {
                eventBus.publish(new AppBlockFinalizedEvent(block, blockHash),
                        EventMetadata.builder().build(), PublishOptions.builder().build());
            } catch (Exception e) {
                log.warn("Failed to publish AppBlockFinalizedEvent (errorType={})",
                        e.getClass().getName());
            }
        }
    }

    private void connectTick() {
        generationUseOrNoop(this::connectTickWithinGeneration);
    }

    private void connectTickWithinGeneration() {
        if (!running.get())
            return;
        for (AppPeerLink peerClient : peerClients) {
            try {
                // Async: an unreachable peer must never wedge this scheduler
                // (proposer/anchor/catch-up ticks share it) — 008.2 fix
                peerClient.ensureConnectedAsync();
            } catch (Exception e) {
                log.debug("App-peer connect attempt failed for {} (errorType={})",
                        peerClient.peerId(), e.getClass().getName());
            }
        }
    }

    private void keepAliveTick() {
        generationUseOrNoop(this::keepAliveTickWithinGeneration);
    }

    private void keepAliveTickWithinGeneration() {
        if (!running.get())
            return;
        for (AppPeerLink peerClient : peerClients) {
            peerClient.keepAliveTick();
        }
    }

    private void sinkTick() {
        generationUseOrNoop(this::sinkTickWithinGeneration);
    }

    private void sinkTickWithinGeneration() {
        if (!running.get())
            return;
        runSinkDeliveryTicks(sinkRunners);
    }

    /** One periodic-task body, package-visible for deterministic policy tests. */
    static void runSinkDeliveryTicks(Iterable<SinkRunner> runners) {
        for (SinkRunner runner : runners) {
            try {
                runner.deliveryTick();
            } catch (Throwable failure) {
                // ScheduledExecutorService suppresses every later invocation
                // when a periodic task lets a Throwable escape. Keep one bad
                // sink isolated and retain a secret-safe health signal.
                runner.recordTickFailure(failure);
                SinkRunner.rethrowIfFatal(failure);
            }
        }
    }

    @Override
    public void stop() {
        if (!claimLifecycleTransition(LifecycleState.STOPPING, "stop")) {
            return;
        }

        Throwable failure = null;
        try {
            lifecycleTransitionLineage.set(Boolean.TRUE);
            running.set(false);
            log.info("Stopping app chain '{}'", config.chainId());
            releaseOwnedResources();
        } catch (Throwable transitionFailure) {
            failure = transitionFailure;
        } finally {
            // STOPPED is terminal even when teardown reports Error. If an
            // unexpected early failure retained a resource, a later host stop
            // can claim STOPPING again because hasOwnedResources() remains true.
            running.set(false);
            try {
                failure = finishLifecycleTransition(
                        LifecycleState.STOPPING, LifecycleState.STOPPED, failure);
            } finally {
                lifecycleTransitionLineage.remove();
            }
        }
        if (failure != null) {
            throw propagateLifecycleFailure(failure, "App-chain stop failed");
        }
    }

    /**
     * Terminal subsystem release. Ordinary {@link #stop()} remains restartable;
     * close additionally releases the legacy provider registry created by the
     * direct compatibility constructor. Catalog registries stay owned by their
     * enclosing {@code PluginRuntimeEnvironment} and are never closed here.
     */
    @Override
    public void close() {
        // Fail before publishing terminal ownership when invoked from a
        // contribution/resource callback. Otherwise close could strand a
        // still-running subsystem after stop correctly rejects self-teardown.
        requireLifecycleHostCaller("close");
        if (!permanentlyClosed.compareAndSet(false, true)) {
            try {
                permanentCloseCompletion.join();
                return;
            } catch (java.util.concurrent.CompletionException closeFailure) {
                throw propagateLifecycleFailure(
                        unwrapCompletionFailure(closeFailure),
                        "App-chain close failed");
            }
        }

        Throwable failure = null;
        try {
            stop();
        } catch (Throwable stopFailure) {
            failure = LifecycleFailures.merge(failure, stopFailure);
        }
        try {
            deferredRuntimeShutdown.join();
        } catch (Throwable drainFailure) {
            failure = LifecycleFailures.merge(
                    failure, unwrapCompletionFailure(drainFailure));
        }
        if (ownedPluginProviders != null) {
            try {
                ownedPluginProviders.close();
            } catch (Throwable providerFailure) {
                failure = LifecycleFailures.merge(failure, providerFailure);
            }
        }
        try {
            // Optional integration cleanup is an owned lifecycle callback too:
            // reject self-close before it can wait on our completion future.
            lifecycleTransitionLineage.set(Boolean.TRUE);
            closeIntegrationOwnership();
        } catch (Throwable integrationFailure) {
            failure = LifecycleFailures.merge(failure, integrationFailure);
        } finally {
            lifecycleTransitionLineage.remove();
        }

        if (failure == null) {
            permanentCloseCompletion.complete(null);
            return;
        }
        permanentCloseCompletion.completeExceptionally(failure);
        throw propagateLifecycleFailure(failure, "App-chain close failed");
    }

    /**
     * Release every resource acquired by {@link #startOwnedResources(long)}.
     * This method deliberately does not consult {@link #running}: failed
     * startup happens before that flag is set, but still owns a RocksDB handle
     * and (once the engine is constructed) an executor.
     */
    private void releaseOwnedResources() {
        releaseOwnedResources(null);
    }

    private void releaseOwnedResources(Throwable primaryFailure) {
        SynchronousCleanupFailures cleanupFailures =
                new SynchronousCleanupFailures(primaryFailure);
        // FIRST: reject every new root operation. Already-admitted operations
        // remain re-entrant and ledger/provider cleanup waits on this future.
        CompletableFuture<Void> generationQuiescent = generationUseGate.seal();
        running.set(false);
        // Barrier (ADR 008.1.1): an ordered section already past its generation check finishes pooling and
        // queueing to the live peer links before they shut down below; every later one sees the seal.
        ownSequenceOrder.lock();
        ownSequenceOrder.unlock();
        QueryLane retiringQueries = queryLane;
        queryLane = null;
        if (retiringQueries != null) {
            try {
                retiringQueries.requestShutdown();
            } catch (Throwable cleanupFailure) {
                recordCleanupFailure("query lane", cleanupFailure, cleanupFailures);
            }
        }
        // Close sink admission before stopping any scheduler. An already
        // admitted delivery may ignore interruption, so ledger/product close
        // is fenced on the runner's terminal signals below.
        List<SinkRunner> retiringSinks = List.copyOf(sinkRunners);
        for (SinkRunner runner : retiringSinks) {
            try {
                runner.requestShutdown();
            } catch (Throwable cleanupFailure) {
                recordCleanupFailure("sink admission " + runner.id(), cleanupFailure,
                        cleanupFailures);
            }
        }

        closeResource("integration inputs", () -> stopIntegrationInputs(cleanupFailures), cleanupFailures);
        ObservationRuntime retiringGenericObservations = genericObservationRuntime;
        genericObservationRuntime = null;
        if (retiringGenericObservations != null) {
            closeResource("generic observation runtime",
                    retiringGenericObservations::close, cleanupFailures);
        }

        // Shutdown ORDER matters (ADR-010 F5 review): stop the tick source and
        // WAIT for it, then close the runtime (waits for workers), and only
        // then may the ledger close — nothing may touch RocksDB afterwards.
        ScheduledExecutorService fxExec = fxScheduler;
        fxScheduler = null;
        if (fxExec != null) {
            try {
                fxExec.shutdown();
                if (!fxExec.awaitTermination(3, TimeUnit.SECONDS)) {
                    fxExec.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fxExec.shutdownNow();
            } catch (Throwable cleanupFailure) {
                recordCleanupFailure("effect scheduler", cleanupFailure, cleanupFailures);
            }
        }
        EffectRuntime currentFx = effectRuntime;
        effectRuntime = null;
        CompletableFuture<Void> effectsClosed = CompletableFuture.completedFuture(null);
        if (currentFx != null) {
            closeResource("effect runtime", currentFx::close, cleanupFailures);
            effectsClosed = currentFx.closeCompletion().toCompletableFuture();
        }

        ScheduledExecutorService exec = scheduler;
        scheduler = null;
        if (exec != null) {
            closeResource("main scheduler", () -> shutdownScheduler(exec, "main"),
                    cleanupFailures);
        }
        resequencingQueued.set(false); // a queued pass dropped by the shutdown must not block the next generation
        ScheduledExecutorService pruneExec = proofPruningScheduler;
        proofPruningScheduler = null;
        if (pruneExec != null) {
            closeResource("proof-pruning scheduler",
                    () -> shutdownScheduler(pruneExec, "proof-pruning"), cleanupFailures);
        }
        java.util.concurrent.ExecutorService snapshotExec = snapshotAdminExecutor;
        snapshotAdminExecutor = null;
        if (snapshotExec != null) {
            closeResource("snapshot-admin scheduler",
                    () -> shutdownExecutor(snapshotExec, "snapshot-admin"), cleanupFailures);
        }
        ScheduledExecutorService sinkExec = sinkScheduler;
        sinkScheduler = null;
        if (sinkExec != null) {
            closeResource("sink scheduler", () -> shutdownScheduler(sinkExec, "sink"),
                    cleanupFailures);
        }

        // Sink runners hold the ledger that is about to close and are re-created
        // by start(); close + drop them so a restart doesn't tick stale sinks
        // against a closed RocksDB handle (or double-deliver). External
        // finalizedListeners (SSE, metrics) are NOT cleared — they survive a restart.
        for (SinkRunner runner : retiringSinks) {
            if (primaryFailure != null) {
                // Startup rollback has no admitted delivery in normal
                // operation. Keep synchronous failure suppression semantics.
                closeSinkResource(runner, cleanupFailures);
            } else {
                try {
                    runner.closeAsync();
                } catch (Throwable cleanupFailure) {
                    recordSinkCleanupFailure(runner, cleanupFailure, cleanupFailures);
                }
            }
        }
        sinkRunners.clear();

        for (AppPeerLink peerClient : peerClients) {
            closeResource("peer " + peerClient.peerId(), peerClient::shutdown, cleanupFailures);
        }
        peerClients.clear();

        closeResource("integration references", this::clearIntegrationReferences, cleanupFailures);
        genericObservationRuntime = null;

        AppChainEngine currentEngine = engine;
        engine = null;
        governedMembership = null;
        CompletableFuture<Void> engineQuiescent = CompletableFuture.completedFuture(null);
        if (currentEngine != null) {
            closeResource("engine", currentEngine::close, cleanupFailures);
            engineQuiescent = currentEngine.closeCompletion().toCompletableFuture();
        }
        AppLedgerStore currentLedger = ledger;
        ledger = null;
        CompletableFuture<Void> productsClosed = awaitAllCleanupStages(
                awaitAllCleanupStages(retiringSinks.stream()
                        .map(SinkRunner::closeCompletion)
                        .toArray(CompletableFuture[]::new)),
                effectsClosed);
        Throwable synchronousCleanupFailure = cleanupFailures.cleanupOutcome();
        CompletableFuture<Void> synchronousCleanup = synchronousCleanupFailure == null
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.failedFuture(synchronousCleanupFailure);
        Throwable deferredPrimary = cleanupFailures.outcome();
        if (currentLedger != null) {
            CompletableFuture<Void> deliveriesQuiescent = awaitAllCleanupStages(
                    retiringSinks.stream()
                            .map(SinkRunner::deliveryQuiescence)
                            .toArray(CompletableFuture[]::new));
            CompletableFuture<Void> ledgerUsersQuiescent = awaitAllCleanupStages(
                    deliveriesQuiescent, engineQuiescent, generationQuiescent);
            // CompletableFuture runs this inline when already quiescent (the
            // normal fast path), or on the last delivery/engine thread
            // otherwise. The close must run even when an engine cleanup stage
            // completes exceptionally: a failed WriteBatch cleanup may poison
            // restart, but it must never strand the RocksDB lock as well.
            CompletableFuture<Void> ledgerClosed = closeRestartCriticalResourceAfter(
                    ledgerUsersQuiescent, "ledger", currentLedger::close, deferredPrimary);
            deferredRuntimeShutdown = awaitAllCleanupStages(
                    ledgerClosed, productsClosed, engineQuiescent, generationQuiescent,
                    synchronousCleanup);
        } else {
            deferredRuntimeShutdown = awaitAllCleanupStages(
                    productsClosed, engineQuiescent, generationQuiescent, synchronousCleanup);
        }
        // Every remaining close has now run or has an explicit lifetime
        // barrier. A process-fatal signal must escape. During failed startup,
        // a non-process Error from cleanup also replaces an ordinary startup
        // failure so the synchronous caller observes the strongest outcome.
        // Ordinary stop-time failures remain on deferredRuntimeShutdown: stop
        // has released every resource it can and the same instance fails its
        // next restart closed.
        cleanupFailures.rethrowImmediateWinner();
    }

    private boolean hasOwnedResources() {
        return ledger != null
                || engine != null
                || scheduler != null
                || sinkScheduler != null
                || fxScheduler != null
                || proofPruningScheduler != null
                || queryLane != null
                || effectRuntime != null
                || hasIntegrationResources()
                || !sinkRunners.isEmpty();
    }

    protected final void closeResource(
            String resource,
            Runnable close,
            SynchronousCleanupFailures cleanupFailures
    ) {
        try {
            close.run();
        } catch (Throwable cleanupFailure) {
            recordCleanupFailure(resource, cleanupFailure, cleanupFailures);
        }
    }

    /**
     * Close a resource whose successful release is a prerequisite for opening
     * the next generation. Throwing from the completion callback makes
     * {@code deferredRuntimeShutdown} exceptional, so restart fails closed.
     */
    private void closeRestartCriticalResource(
            String resource,
            Runnable close,
            Throwable primaryFailure
    ) {
        try {
            close.run();
        } catch (Throwable cleanupFailure) {
            Throwable outcome = LifecycleFailures.merge(primaryFailure, cleanupFailure);
            try {
                log.warn("Error closing restart-critical app-chain {} for '{}' (errorType={})",
                        resource, config.chainId(), cleanupFailure.getClass().getName());
            } catch (Throwable diagnosticFailure) {
                outcome = LifecycleFailures.merge(outcome, diagnosticFailure);
            }
            throw propagateLifecycleFailure(
                    outcome, "Restart-critical app-chain resource close failed");
        }
    }

    /** Package-private for the exceptional-quiescence lifecycle regression. */
    CompletableFuture<Void> closeRestartCriticalResourceAfter(
            CompletableFuture<Void> quiescence,
            String resource,
            Runnable close,
            Throwable primaryFailure
    ) {
        return quiescence.handle((ignored, quiescenceFailure) -> {
            Throwable failure = quiescenceFailure;
            try {
                failure = unwrapCompletionFailure(quiescenceFailure);
            } catch (Throwable inspectionFailure) {
                failure = mergeAsyncCleanupFailure(failure, inspectionFailure);
            }
            try {
                closeRestartCriticalResource(resource, close, primaryFailure);
            } catch (Throwable closeFailure) {
                failure = mergeAsyncCleanupFailure(failure, closeFailure);
            }
            rethrowAsyncCleanupFailure(failure);
            return null;
        });
    }

    private static Throwable unwrapCompletionFailure(Throwable failure) {
        Throwable current = failure;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int inspected = 0;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)) {
            if (!visited.add(current) || ++inspected > 256) {
                return failure;
            }
            Throwable cause = current.getCause();
            if (cause == null) {
                return current;
            }
            current = cause;
        }
        return current;
    }

    private static Throwable mergeAsyncCleanupFailure(Throwable current, Throwable next) {
        return LifecycleFailures.merge(current, next);
    }

    /**
     * Wait for every cleanup stage and publish their strongest merged failure.
     * {@link CompletableFuture#allOf(CompletableFuture[])} waits for all inputs
     * but exposes only one implementation-selected exception; that can hide a
     * later {@link Error}. This wrapper retains the barrier semantics and then
     * deterministically folds every terminal failure in declaration order.
     */
    private static CompletableFuture<Void> awaitAllCleanupStages(
            CompletableFuture<?>... stages
    ) {
        if (stages.length == 0) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<?>[] observed = Arrays.stream(stages)
                .map(stage -> stage.handle((ignored, failure) -> {
                    try {
                        return unwrapCompletionFailure(failure);
                    } catch (Throwable inspectionFailure) {
                        return mergeAsyncCleanupFailure(failure, inspectionFailure);
                    }
                }))
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(observed).thenApply(ignored -> {
            Throwable outcome = null;
            for (CompletableFuture<?> stage : observed) {
                Throwable failure = (Throwable) stage.join();
                if (failure != null) {
                    outcome = mergeAsyncCleanupFailure(outcome, failure);
                }
            }
            rethrowAsyncCleanupFailure(outcome);
            return null;
        });
    }

    private static boolean isJvmFatalCleanup(Throwable failure) {
        return LifecycleFailures.isProcessFatal(failure);
    }

    private static void rethrowAsyncCleanupFailure(Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure != null) {
            throw new java.util.concurrent.CompletionException(failure);
        }
    }

    private void closeSinkResource(
            SinkRunner runner,
            SynchronousCleanupFailures cleanupFailures
    ) {
        try {
            runner.close();
        } catch (Throwable cleanupFailure) {
            recordSinkCleanupFailure(runner, cleanupFailure, cleanupFailures);
        }
    }

    private void recordSinkCleanupFailure(
            SinkRunner runner,
            Throwable cleanupFailure,
            SynchronousCleanupFailures cleanupFailures
    ) {
        cleanupFailures.record(cleanupFailure);
        // Unlike platform resources, this Throwable originates in plugin code
        // and its message can contain sink credentials/configuration.
        try {
            log.warn("Error closing app-chain sink '{}' for '{}' (errorType={})",
                    runner.id(), config.chainId(), cleanupFailure.getClass().getName());
        } catch (Throwable diagnosticFailure) {
            cleanupFailures.record(diagnosticFailure);
        }
    }

    protected final void recordCleanupFailure(
            String resource,
            Throwable cleanupFailure,
            SynchronousCleanupFailures cleanupFailures
    ) {
        // Continue unwinding: one faulty plugin/resource must not retain the
        // RocksDB lock or mask an actual JVM termination signal. The collector
        // preserves ranked suppression semantics and delays any required
        // process-fatal (or stronger startup-cleanup) rethrow until every
        // lifetime barrier has been installed.
        cleanupFailures.record(cleanupFailure);
        try {
            log.warn("Error closing app-chain {} for '{}' (errorType={})",
                    resource, config.chainId(), cleanupFailure.getClass().getName());
        } catch (Throwable diagnosticFailure) {
            cleanupFailures.record(diagnosticFailure);
        }
    }

    protected static final class SynchronousCleanupFailures {
        private final Throwable primaryFailure;
        private Throwable outcome;
        private boolean cleanupFailed;

        private SynchronousCleanupFailures(Throwable primaryFailure) {
            this.primaryFailure = primaryFailure;
            this.outcome = primaryFailure;
        }

        private void record(Throwable cleanupFailure) {
            cleanupFailed = true;
            if (outcome == null) {
                outcome = cleanupFailure;
            } else {
                outcome = mergeCleanupFailure(outcome, cleanupFailure);
            }
        }

        private Throwable outcome() {
            return outcome;
        }

        /**
         * The failure contributed by cleanup, merged with the startup primary
         * when present so deferred restart diagnostics retain full context.
         */
        private Throwable cleanupOutcome() {
            return cleanupFailed ? outcome : null;
        }

        private void rethrowImmediateWinner() {
            if (isJvmFatal(outcome)) {
                LifecycleFailures.rethrowIfProcessFatal(outcome);
            }
            if (primaryFailure != null && outcome != primaryFailure) {
                rethrowAsyncCleanupFailure(outcome);
            }
        }

        private static Throwable mergeCleanupFailure(Throwable current, Throwable next) {
            return LifecycleFailures.merge(current, next);
        }

        @SuppressWarnings("removal")
        private static boolean isJvmFatal(Throwable failure) {
            return isJvmFatalCleanup(failure);
        }
    }

    private void shutdownScheduler(ScheduledExecutorService executor, String schedulerName) {
        shutdownExecutor(executor, schedulerName);
    }

    private void shutdownExecutor(java.util.concurrent.ExecutorService executor, String schedulerName) {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                log.warn("App-chain '{}' {} scheduler did not terminate within 3 seconds",
                        config.chainId(), schedulerName);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while stopping app-chain '{}' {} scheduler",
                    config.chainId(), schedulerName);
        }
    }

    @Override
    public SubsystemHealth health() {
        // Peer connectivity is intentionally NOT a readiness gate: in a two-node
        // group the first node would never become ready while waiting for the
        // second (bootstrap deadlock). Connectivity is reported via status().
        if (!running.get()) {
            return SubsystemHealth.down(name(), "stopped");
        }
        String l1Readiness = integrationReadinessProblem();
        return l1Readiness == null ? SubsystemHealth.up(name()) : SubsystemHealth.degraded(name(), l1Readiness);
    }


    // Optional integration hooks follow the existing startup/teardown ordering.
    // They are framework implementation seams, not additions to the Yano Host API.
    protected void configureLedgerIntegration(AppLedgerStore ledgerStore, AppChainEngine chainEngine,
            byte[] observerProfileDigest, byte[] observationIdentityContext) {
        chainEngine.setVotingHealth(() -> true);
        chainEngine.setConsensusContextProvider(height ->
                chainEngine.configuredConsensusContextDigest(height, observerProfileDigest));
    }
    protected void createAnchorServices(AppLedgerStore ledgerStore) { }

    /**
     * True when this node runs the script-anchor co-sign verifier: the same decision that wires it
     * ({@code AppChainSubsystem}). Known once L1 access is wired, so a machine reads it from {@code init} on.
     */
    protected boolean scriptCoSigning() {
        return false;
    }
    protected void startIntegrationInputs(long generationToken, AppLedgerStore ledgerStore) { }
    protected void scheduleIntegration(ScheduledExecutorService exec) { }
    protected void appendIntegrationStatus(Map<String, Object> status) { }
    protected void acknowledgeIntegratedObservations(AppBlock block) { }
    protected void stopIntegrationInputs(SynchronousCleanupFailures cleanupFailures) { }
    protected void clearIntegrationReferences() { }
    protected void closeIntegrationOwnership() { }
    protected void acceptAnchorMessage(AppMessage message) { }
    protected long l1RefDeferralsCount() { return 0; }
    protected boolean hasIntegrationResources() { return false; }
    protected String integrationReadinessProblem() { return null; }
    protected AppChainEngine.L1RefVerdict checkL1Ref(long slot, byte[] blockHash) {
        return AppChainEngine.L1RefVerdict.UNKNOWN;
    }
    protected AppChainEngine.L1Ref stableL1Ref() { return null; }
    protected AppChainEngine.L1Ref l1TipPoint() { return null; }

    /**
     * True while ready system inputs await a block: certified generic observation results, or slot-anchored
     * observation work due at the stable L1 slot. A read only, run on
     * the engine thread by a non-leader's round timer; it must never build, sign or sequence an input (the result
     * input provider takes an own sequence number). Integrations add their own durable inputs.
     */
    protected boolean systemWorkPending() {
        ObservationRuntime runtime = genericObservationRuntime;
        if (runtime == null) {
            return false;
        }
        if (!proposableResultBodies(runtime, observationSettings.profile(), config.maxBlockMessages()).isEmpty()) {
            return true;
        }
        // Due slot-anchored work needs a block carrying a tick. Pooled ticks can be evicted and re-sent fresh
        // while a backed-off round timeout runs, so the due work itself keeps the timer going.
        AppChainEngine.L1Ref stable = stableL1Ref();
        return stable != null && runtime.tickWorkDue(stable.slot());
    }

    /**
     * The encoded certificates a proposer includes as observation results in a block with room for {@code limit}
     * system inputs: the ready certificates within the profile's per-block count, cut at its per-block byte
     * budget. Pure selection, shared by the proposer and by a follower's round timer: it signs nothing and takes
     * no sequence number.
     */
    static List<byte[]> proposableResultBodies(ObservationRuntime runtime, ObservationProfileV1 profile,
                                               int limit) {
        int bounded = Math.min(limit, profile.maxResultsPerBlock());
        int bytes = 0;
        List<byte[]> bodies = new ArrayList<>();
        for (var certificate : runtime.readyCertificates(bounded)) {
            byte[] body = certificate.encode();
            if (bytes + body.length > profile.maxResultBytesPerBlock()) {
                break;
            }
            bodies.add(body);
            bytes += body.length;
        }
        return bodies;
    }
    protected long stableAnchoredHeight() { return 0; }

    /**
     * The deterministic finalizer for {@code membership.anchor-handoff} (ADR-059 D8b): the
     * {@code membership-handoff-gate} contribution named by the consensus-committed
     * {@code membership.anchor-handoff-gate}, created for this chain. Fails startup when
     * that gate is not registered; the framework ships none.
     */
    protected MembershipHandoffGate membershipHandoffGate() {
        String gateId = consensusProfile.membershipHandoffGate();
        if (gateId.isEmpty()) {
            return MembershipHandoffGate.NONE;
        }
        MembershipHandoffGateProvider provider = pluginProviders.find(
                MembershipHandoffGateProvider.class, gateId).orElse(null);
        if (provider == null) {
            throw new PluginActivationException("App-chain '" + config.chainId() + "': "
                    + AppChainConsensusProfile.MEMBERSHIP_HANDOFF_GATE_SETTING + "=" + gateId
                    + " names no registered membership handoff gate (registered: "
                    + pluginProviders.names(MembershipHandoffGateProvider.class) + "). Without it every "
                    + "governed change would stay pending forever", null);
        }
        return Objects.requireNonNull(provider.create(config.chainId(), config.pluginSettings()),
                "MembershipHandoffGateProvider.create returned null");
    }

    /**
     * ADR-072 D4 (node start): a chain whose settings carry a genesis-derivation plan starts only when every derived
     * setting equals the plugin's derivation from this runtime's effective genesis id, and that id is the settings-only
     * fold of the settings without the derived namespaces. A plan no registered contribution reads is refused too.
     */
    private void requireGenesisDerivations() {
        // A chain without a plan has nothing derived; its providers are not resolved.
        if (!GenesisDerivations.hasPlan(config.pluginSettings())) return;
        List<GenesisDerivationProvider> providers = pluginProviders.names(GenesisDerivationProvider.class).stream()
                .map(name -> pluginProviders.require(GenesisDerivationProvider.class, name)).toList();
        GenesisDerivations.requireDerived(providers, config.chainId(), protocolMagic, stateCommitmentIdentity,
                GenesisDerivations.chainSettings(config.pluginSettings(), config.stateMachineId()));
    }

    /**
     * Why this runtime cannot carry a {@code membership.anchor-handoff} change on a script
     * anchor (completing "{@code membership.anchor-handoff=true ...}"), or null when it can.
     * The framework core has no L1 anchor; the Cardano runtime overrides it.
     */
    protected String membershipHandoffUnsupportedReason() {
        return "requires the Cardano script-anchor runtime (anchor.mode=script with L1 access)";
    }

    /**
     * The committed governed change awaiting its L1 anchor handoff, read by the script-anchor
     * service as the anchor's next member set (ADR-059 D8h §2). Empty unless
     * {@code membership.anchor-handoff=true} and a change is pending.
     */
    protected final Optional<MembershipHandoff> pendingMembershipHandoff() {
        GovernedMembership governed = governedMembership;
        return governed == null ? Optional.empty() : governed.pendingHandoff();
    }
    protected String l1AnchoredGateUnreachableReason() {
        return "l1.stability-depth is 0, so no anchor ever becomes stability-deep";
    }
    protected byte[] observerProfileDigest(byte[] networkIdentity) {
        return ObserverConsensusProfile.digest(config.pluginSettings(), (id, settings) -> {
            throw new UnsupportedOperationException("L1 observers require the optional Cardano runtime");
        }, networkIdentity);
    }
    protected Optional<AppAnchorCommitment> latestAnchorCommitmentWithinGeneration() { return Optional.empty(); }
    protected Optional<AppAnchorCommitment> anchorCommitmentWithinGeneration(long height) { return Optional.empty(); }
    protected boolean forceAnchorWithinGeneration() { return false; }
    @Override public boolean rebaselineL1Delivery() {
        return generationUseOr(false, () -> {
            throw new UnsupportedOperationException("App-chain '" + config.chainId() + "' runs no L1 delivery");
        });
    }
    protected List<AppEffectExecutor> createEffectExecutors(
            String scheme, Map<String, String> executorConfig) {
        throw new UnsupportedOperationException("Legacy effect factory '" + scheme
                + "' requires the optional Cardano API/runtime compatibility module");
    }
    protected String effectExecutorOwner(String scheme) { return "legacy"; }
}
