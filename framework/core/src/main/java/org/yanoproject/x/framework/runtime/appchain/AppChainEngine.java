package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.SequencedL1Observation;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusContext;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusQuorum;
import org.yanoproject.x.framework.api.appchain.effects.FxResultBody;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotPage;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorV1;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.topics.TopicChainSettings;
import org.yanoproject.x.framework.api.appchain.topics.TopicKeys;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.topics.TopicWireCodec;
import org.yanoproject.x.framework.runtime.appchain.parallel.BlockExecutor;
import org.yanoproject.x.framework.runtime.appchain.parallel.ExecutionPath;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * ADR-036 two-phase app-chain consensus engine. Members independently execute
 * proposals, persist per-view prepare locks, form PreparedQC and commit quorums,
 * and recover through quorum-certified higher views. The engine is a serial
 * event loop and commits each finalized block, state root, and framework
 * cursor update in one RocksDB batch.
 *
 * <p>Public for the optional Cardano module within this framework release.
 * This is an implementation collaboration surface, not the Yano Host API
 * or a plugin extension contract.</p>
 */
public final class AppChainEngine implements AutoCloseable {

    /** Bound plugin-controlled exception metadata before it reaches operator logs. */
    private static final int MAX_CALLBACK_FAILURE_TYPE_CHARS = 256;

    private final AppChainConfig config;
    private final AppLedgerStore ledger;
    private final AppMsgPool pool;
    private final AppStateMachine stateMachine;
    private final SignerProvider signer;
    private final MemberGroup group;
    private final SequencerMode sequencerMode;
    /** ADR-073: the {@code fixed} mode's leader rule applies (the sticky view). */
    private final boolean fixedMode;
    /** ADR-073 D9: F, from the committed consensus profile (lowercase hex; empty outside the fixed mode). */
    private final String fixedProposerHex;
    /** ADR-073 D3: K. The protocol constant, except in tests that reach hand-back heights quickly. */
    private volatile long handBackInterval = FixedLeaderRule.HAND_BACK_INTERVAL;
    /** The committed tip's hash and proposer, refreshed when the tip changes (the leader rule reads them often). */
    private volatile ParentHeader tipParentCache;
    private final long roundTimeoutMs;
    private final int timeoutMaxExponent;
    private final long maxFutureViewLead;
    /** Page size of the startup scan of this member's own timeout records at the open height. */
    private static final int TIMEOUT_SCAN_PAGE_SIZE = 1_024;
    /** ADR app-layer/039 D12: how far a fresh proposal's timestamp may lead the voter's clock. */
    private final long maxForwardSkewMs;
    /** ADR-059 framework addition 8: how far a fresh proposal's timestamp may trail the clock; 0 = off. */
    private final long maxBackwardSkewMs;
    /** ADR-071 D5: the consensus profile's {@code max-ttl-seconds}, E1's upper bound. */
    private final long maxTtlSeconds;
    /** Wall clock for block timestamps and the D12 forward bound (replaceable in tests). */
    private volatile LongSupplier wallClock = System::currentTimeMillis;
    /** Node-local: start the next block as soon as one commits while messages wait in the pool. */
    static final String PROPOSE_ON_COMMIT_SETTING = "block.propose-on-commit";
    /**
     * Node-local: earliest a block proposed on commit may follow its parent's timestamp. Unset means
     * {@code block.interval-ms}; 0 proposes at once. The fixed tick does not read it.
     */
    static final String MIN_INTERVAL_SETTING = "block.min-interval-ms";
    /**
     * Node-local cap on the messages this node selects as proposer for one block (run-7 diagnosis). At most
     * {@code block.max-messages}, which stays the consensus validity bound for every block a member accepts.
     */
    static final String PROPOSER_MAX_MESSAGES_SETTING = "block.proposer-max-messages";
    static final long MAX_MIN_INTERVAL_MS = 600_000;
    /** Proposals for the height after the round in flight that one member holds at most. */
    private static final int MAX_NEXT_HEIGHT_PROPOSALS = 8;
    /** ADR-070 D8, node-local, member side: the gossip wait W, in percent of the round timeout (default 25). */
    static final String GOSSIP_WAIT_PERCENT_SETTING = "block.compact.gossip-wait-percent";
    static final int DEFAULT_GOSSIP_WAIT_PERCENT = 25;
    /** ADR-070: how often a member looks again for the bodies a rebuild still misses. */
    private static final long REBUILD_POLL_MS = 50;
    /** ADR-070 I11: need-full answers remembered, so each (height, view, block) is answered at most once. */
    private static final int MAX_NEED_FULL_ANSWERS = 64;
    /**
     * Tests only: the leader takes the full fallback (D2) for every fresh proposal, as when the compact form is not
     * smaller than the block.
     */
    private volatile boolean fullFallbackForTesting;
    /** ADR-070 D8: the gossip wait W in percent of the round timeout. */
    private final int gossipWaitPercent;
    /** ADR-070 D14: compact-proposal counters, read from any thread. */
    private final CompactProposalMetrics compactMetrics = new CompactProposalMetrics();
    /**
     * ADR-070 D4, engine thread: the open height's compact proposal this member is rebuilding or has rebuilt; at most
     * one per {@code (height, view)}. Null when none.
     */
    private CompactRound compactRound;
    /** ADR-070 D8 and I10, engine thread: the {@code (height, view, block)} keys this member sent need-full for. */
    private final Set<String> needFullSent = new LinkedHashSet<>();
    /** ADR-070 D8 and I11, engine thread: the {@code (height, view, block)} keys this proposer answered. */
    private final Set<String> needFullAnswered = new LinkedHashSet<>();
    /** Live proposal deferrals so far (engine thread): a rebuilt compact proposal that was deferred is not rejected. */
    private long proposalDeferrals;
    private final boolean proposeOnCommit;
    private final long minIntervalMs;
    /** Height at which this proposer last logged that its own clock trails a fresh block's stamp; -1 = none. */
    private long clockBehindLoggedHeight = -1;
    /** Partial rounds observed competing with our lock (008.2 §0 residual case). */
    private final java.util.concurrent.atomic.AtomicLong splitVotesObserved =
            new java.util.concurrent.atomic.AtomicLong();
    /** Proposals rejected for exceeding block.max-bytes (block-bytes fix). */
    private final java.util.concurrent.atomic.AtomicLong oversizedProposalsRejected =
            new java.util.concurrent.atomic.AtomicLong();
    private final int maxBlockMessages;
    /** {@link #PROPOSER_MAX_MESSAGES_SETTING}: what this node selects as proposer, at most {@link #maxBlockMessages}. */
    private final int proposerMaxMessages;
    private final long maxBlockBytes;
    private final long proposalMaxBytes;
    private final EffectsSettings effectsSettings;
    private final ConsensusProfileGuard consensusProfileGuard;
    private final StateCommitmentGuard stateCommitmentGuard;
    private final AuthenticatedStateBackend stateBackend;
    private final SystemInputKernel systemInputKernel;
    private final java.util.Optional<AuthenticatedSnapshotRuntime> authenticatedSnapshots;
    private final FxKernel.FxReader fxReader;
    private final ObservationKernel.Reader observationReader;
    private final int maxObservationTicks;
    private final Supplier<WriteBatch> writeBatchFactory;
    /** ADR-067 M2: the node's parallel block executor; {@code mode = off} unless the host selects one. */
    private volatile ParallelBlockExecution parallelBlocks = ParallelBlockExecution.OFF;
    /** Sends a body on a system topic to the group (via the subsystem's diffusion). */
    private final BiFunction<String, byte[], AppMessage> broadcast;
    private final Logger log;

    private final ScheduledExecutorService executor;
    /**
     * Run-7 diagnosis: one engine task running longer than this is logged at WARN with its type, the open height and
     * the view, and counted ({@link #slowTasks}). Node-local; it changes nothing the engine does.
     */
    static final long SLOW_TASK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private final java.util.concurrent.atomic.AtomicLong slowTasks = new java.util.concurrent.atomic.AtomicLong();
    private volatile long slowestTaskMs;
    /**
     * What intake uses to drop echoed proposals early (ProposalEcho): the tip and the pending round as of the end of
     * the last engine task. A stale read only lets an echo through to full validation.
     */
    private volatile ProposalEcho.Snapshot echoSnapshot = ProposalEcho.Snapshot.NONE;
    /** Engine thread only: the round {@link #echoSnapshot} describes, and its block's canonical bytes. */
    private PendingRound echoRound;
    private byte[] echoRoundBytes;
    /** ADR-070: the header, proposer and justification bytes a compact proposal of {@link #echoRound} carries. */
    private byte[] echoRoundCompactKey;
    /** Engine thread only: when the running task started, and the type it named itself (null: unnamed). */
    private long taskStartedNanos;
    private String taskLabel;
    /**
     * Terminal engine-lifetime signal. Unlike {@link #close()}, this does not
     * complete until the serial event loop has stopped and its staged round
     * has been discarded. Callers that own the ledger/plugin classloader use
     * this as the safe teardown fence.
     */
    private final CompletableFuture<Void> closeCompletion = new CompletableFuture<>();
    private final Object closeLock = new Object();
    private boolean closeStarted;

    /** In-flight round at height tip+1 (proposer and follower views). */
    private PendingRound pendingRound;

    private volatile BiConsumer<AppBlock, byte[]> onBlockFinalized;
    /** Mutations that must share the exact finalized-block RocksDB batch. */
    private volatile BiConsumer<AppBlock, WriteBatch> blockCommitHook = (block, batch) -> { };
    private volatile Consumer<AppBlock> blockInFlightHook = block -> { };
    /** Called once a round's prepared QC is durable, with whether the round re-proposes a recovered value. */
    private volatile BiConsumer<AppBlock, Boolean> blockPreparedHook = (block, recoveredValue) -> { };
    private volatile BiConsumer<AppBlock, AppStateWriter> frameworkStateHook =
            (block, state) -> { };
    /** Stable L1 reference for proposals; null supplier or null value = no L1 ref (zeros). */
    private volatile Supplier<L1Ref> l1RefSupplier;
    /** Follower-side check of a proposed L1 ref against this node's own L1 view (I1.3). */
    private volatile L1RefValidator l1RefValidator;
    /** Follower-side check of proposed ~l1/* observations (008.4 I3.2); null = accept. */
    private volatile ObservationValidator observationValidator;
    /** Durable system inputs selected ahead of the ordinary, expiring message pool. */
    private volatile MandatoryInputProvider mandatoryInputProvider = reference -> List.of();
    /** Locally ready certified results; optional and never a follower completeness rule. */
    private volatile ObservationResultInputProvider observationResultInputProvider =
            (height, limit) -> List.of();
    /** Complete-prefix check; unlike per-item validation this detects omission. */
    private volatile ObservationPrefixValidator observationPrefixValidator;
    private volatile Consumer<AppMessage> unencodableMandatoryInputHandler = ignored -> { };
    /** Height-specific identity committed by every v3 proposal. */
    private volatile LongFunction<byte[]> consensusContextProvider = height -> new byte[32];
    private long currentView;
    private byte[] currentJustification = new byte[0];
    private long heightStartedAt = System.currentTimeMillis();
    /** When this non-leader first saw non-pool work (a lock, a peer's timeout, system inputs); -1 while none. */
    private long otherWorkObservedAt = -1;
    /** When this non-leader first saw pooled messages; -1 while its pool is empty. */
    private long poolWorkObservedAt = -1;
    /** When this member last sent its own timeout vote, for re-gossip until the view installs. */
    private long ownTimeoutSentAt;
    /** When this member last re-sent its installed NewView in reply to a stale timeout. */
    private long newViewResentAt;
    /** The (height, view) whose missing prepared value was last logged, so the leader logs it once per view. */
    private String missingPreparedValueLogged = "";
    /**
     * The (height, view) whose recovered value failed locally at this leader (re-execution to another state root, or
     * an execution failure). The leader does not retry it every tick; it times out like a follower.
     */
    private String faultedRecoveredValue = "";
    /** The height whose undecodable vote-lock envelope was last logged. */
    private long undecodableLockLogged = -1;
    /** The height whose undecodable stored prepared value was last logged. */
    private long undecodablePreparedValueLogged = -1;
    /**
     * The height the view state above (view, justification, timeout votes, deferrals, round start) belongs to.
     * It trails the durable tip only when a commit failed after its durable write; see reconcileWithDurableTip.
     */
    private long viewHeight;
    private boolean ownTimeoutVoteRestoreChecked;
    private final Map<Long, Map<String, CertifiedConsensusCodec.SignedTimeout>> timeoutVotes =
            new HashMap<>();
    private final Set<String> finalityResponses = new HashSet<>();
    /** Fail-closed readiness gate for deterministic external inputs used while voting. */
    private volatile BooleanSupplier votingHealth = () -> true;
    /**
     * ADR-068 D7 cutover target tip {@code T} and its block hash. Until its own tip reaches {@code T}, this member
     * sends no proposal, re-proposal, vote, prepared certificate, timeout or NewView; it reaches {@code T} by
     * certified catch-up only. Zero for a chain created on this version.
     */
    private volatile long cutoverTargetHeight;
    private volatile byte[] cutoverTargetHash = new byte[0];
    /** ADR-068 D7: the one legacy height above {@code T}, and its re-proposal body bound {@code P + R(n) + 64}. */
    private volatile long legacyHeight;
    private volatile long legacyReproposeMaxBytes;
    /** ADR-068 D7: the membership after {@code T} the cutover checked; empty for a chain created on this version. */
    private volatile Set<String> membersAfterTarget = Set.of();
    private volatile int thresholdAfterTarget;
    /** Engine thread: the cutover gate has opened (tip at or above T, on T's hash, D11 floor holds). */
    private boolean cutoverGateOpen = true;
    /** Engine thread: why the gate stays closed at or above T, logged once; null while it can still open. */
    private String cutoverHalt;
    /**
     * True while ready system inputs (stable L1 observations, certified observation results) await a block. Reads
     * only: it must never build, sign or sequence an input. Consulted by a non-leader's round timer.
     */
    private volatile BooleanSupplier systemWorkProbe = () -> false;
    /** The proposer's admission of its candidates, serial until the node's parallel pool is selected (ADR-067 D9.1). */
    private volatile ProposalAdmission admission = new ProposalAdmission(ParallelExecution.SERIAL);
    /** The serial admission a node uses once a D8 divergence tripped it to {@code threads = 0} (ADR-067 D8, D9.1). */
    private final ProposalAdmission serialAdmission = new ProposalAdmission(ParallelExecution.SERIAL);
    /** Proposals deferred because their l1-ref is ahead of the local L1 view: id → first deferral time. */
    private final Map<String, Long> deferredProposals = new HashMap<>();
    /**
     * Proposals for the height after the one this member has not committed yet, handled again as soon as it commits
     * (the bounded deferral retry stays the fallback). Holds at most {@link #MAX_NEXT_HEIGHT_PROPOSALS}.
     */
    private final Map<String, HeldProposal> nextHeightProposals = new LinkedHashMap<>();

    private record HeldProposal(long height, AppMessage envelope) {
    }

    public record L1Ref(long slot, byte[] blockHash) {
    }

    /** Verdict of checking a proposed (slot, hash) against the local L1 view. */
    public enum L1RefVerdict {
        /** Present in the local stable window with the same hash. */
        OK,
        /** Slot known locally with a DIFFERENT hash, or in-window slot absent — fabricated/rolled-back ref. */
        MISMATCH,
        /** Beyond the local view (or not yet deep enough) — retry after the local L1 advances. */
        AHEAD,
        /** Older than the local window (restart) — fall back to monotonicity only. */
        UNKNOWN
    }

    interface L1RefValidator {
        L1RefVerdict check(long slot, byte[] blockHash);
    }

    /**
     * Follower-side check of one proposed {@code ~l1/*} observation message
     * against this node's own recomputed observations (008.4 I3.2). Same
     * verdict semantics as {@link L1RefValidator}.
     */
    public interface ObservationValidator {
        L1RefVerdict check(SequencedL1Observation observation, boolean historicalCatchUp);
    }

    public interface MandatoryInputProvider {
        List<AppMessage> inputs(L1Ref reference);
    }

    interface ObservationResultInputProvider {
        List<AppMessage> inputs(long candidateHeight, int limit);
    }

    public interface ObservationPrefixValidator {
        /**
         * @param certifiedValue true for a re-proposal of exact QC-certified bytes (ADR-068 D3): completeness is not
         *                       re-run, included observations are judged at the block's own L1 reference, and
         *                       UNKNOWN is acceptable
         */
        L1RefVerdict check(AppBlockExecutionContext executionContext, boolean certifiedValue);
    }

    void setL1RefSupplier(Supplier<L1Ref> supplier) {
        this.l1RefSupplier = supplier;
    }

    void setL1RefValidator(L1RefValidator validator) {
        this.l1RefValidator = validator;
    }

    public void setObservationValidator(ObservationValidator validator) {
        this.observationValidator = validator;
    }

    public void setMandatoryInputProvider(MandatoryInputProvider provider) {
        this.mandatoryInputProvider = Objects.requireNonNull(provider, "provider");
    }

    void setObservationResultInputProvider(ObservationResultInputProvider provider) {
        this.observationResultInputProvider = Objects.requireNonNull(provider, "provider");
    }

    public void setObservationPrefixValidator(ObservationPrefixValidator validator) {
        this.observationPrefixValidator = validator;
    }

    public void setUnencodableMandatoryInputHandler(Consumer<AppMessage> handler) {
        this.unencodableMandatoryInputHandler = Objects.requireNonNull(handler, "handler");
    }

    public void setConsensusContextProvider(LongFunction<byte[]> provider) {
        this.consensusContextProvider = Objects.requireNonNull(provider, "provider");
    }

    public byte[] configuredConsensusContextDigest(long height, byte[] observerProfileDigest) {
        return consensusContextDigest(config, group, stateBackend.identity().genesisId(),
                consensusProfileGuard.profile(), observerProfileDigest,
                systemInputKernel.observationProfileDigest(), height);
    }

    /**
     * The consensus context digest of {@code height}: the membership epoch and threshold in effect at
     * that height, the genesis id and the consensus, observer and observation profiles. The engine and
     * the startup tip check both use this one computation, so a header is judged by the same rule live,
     * in catch-up and at startup.
     */
    static byte[] consensusContextDigest(AppChainConfig config, MemberGroup group, byte[] genesisId,
                                         AppChainConsensusProfile consensusProfile,
                                         byte[] observerProfileDigest, byte[] observationProfileDigest,
                                         long height) {
        MemberGroup.Epoch epoch = group.epochAt(height);
        List<byte[]> members = epoch.members().stream()
                .sorted()
                .map(HexUtil::decodeHexString)
                .toList();
        ConsensusQuorum quorum = new ConsensusQuorum(epoch.members().size(),
                epoch.threshold(), MemberGroup.maxByzantineMembers(config));
        return AppLedgerOperatingProfile.from(config.pluginSettings()).bindContext(new ConsensusContext(3,
                config.chainId(), genesisId, height, quorum, members,
                AppChainConsensusProfileCommitment.digest(consensusProfile),
                observerProfileDigest, observationProfileDigest).digest());
    }

    public void setVotingHealth(BooleanSupplier votingHealth) {
        this.votingHealth = Objects.requireNonNull(votingHealth, "votingHealth");
    }

    /**
     * ADR-068 D7: bind this engine to the cutover marker beside its store, before the first tick or message. With a
     * target {@code T > 0}, voting stays disabled until the member's own tip is {@code T} and the block there has
     * the agreed hash, and the D11 floor holds for the membership in effect after it. A legacy height (the one
     * prepared value the old build left at {@code T + 1}) admits its re-proposal up to {@code legacyMaxBytes}.
     */
    void setCutover(long targetHeight, byte[] targetHash, long legacyHeight, long legacyMaxBytes) {
        setCutover(targetHeight, targetHash, legacyHeight, legacyMaxBytes, Set.of(), 0);
    }

    /**
     * As {@link #setCutover(long, byte[], long, long)}, with the membership after {@code T} the cutover checked. The
     * gate does not open while the membership in effect after {@code T} differs from it.
     */
    void setCutover(long targetHeight, byte[] targetHash, long legacyHeight, long legacyMaxBytes,
                    Set<String> membersAfter, int thresholdAfter) {
        if (targetHeight < 0 || legacyHeight < 0 || legacyMaxBytes < 0
                || legacyHeight > 0 && legacyHeight != targetHeight + 1) {
            throw new IllegalArgumentException("Invalid cutover target");
        }
        Set<String> expectedMembers = Set.copyOf(membersAfter);
        executor.execute(() -> {
            cutoverTargetHeight = targetHeight;
            cutoverTargetHash = targetHash == null ? new byte[0] : targetHash.clone();
            this.legacyHeight = legacyHeight;
            legacyReproposeMaxBytes = legacyMaxBytes;
            membersAfterTarget = expectedMembers;
            thresholdAfterTarget = thresholdAfter;
            cutoverGateOpen = targetHeight == 0;
            cutoverHalt = null;
        });
    }

    /**
     * Whether this node's key is a member at the next height or in an epoch scheduled after it. A node in neither (a
     * follower, such as a replay archive node, ADR-076 D9) never proposes, votes, times out or answers for finality:
     * it follows the chain only by certified catch-up. A scheduled joiner keeps taking part, and its votes count only
     * from its epoch's first height. Engine thread only.
     */
    private boolean memberNowOrScheduled() {
        return group.containsFrom(signer.publicKeyHex(), ledger.tipHeight() + 1);
    }

    /**
     * ADR-068 D7/D11 gate on every vote this member could send: open once its tip has reached the cutover target
     * {@code T}, the block at {@code T} carries the agreed hash, and the reserve floor holds for the membership in
     * effect after the tip and for every scheduled epoch. Engine thread only.
     */
    private boolean votingAllowed() {
        if (cutoverGateOpen) {
            return true;
        }
        long tip = ledger.tipHeight();
        if (tip < cutoverTargetHeight || cutoverHalt != null) {
            return false;
        }
        byte[] atTarget = ledger.block(cutoverTargetHeight).map(AppBlockCodec::blockHash).orElse(null);
        String halt = null;
        if (!Arrays.equals(atTarget, cutoverTargetHash)) {
            halt = "the block at the cutover target height " + cutoverTargetHeight
                    + " is not the agreed target block";
        } else if (!membersAfterTarget.isEmpty()
                && (!membersAfterTarget.equals(group.membersAt(cutoverTargetHeight + 1))
                || thresholdAfterTarget != group.thresholdAt(cutoverTargetHeight + 1))) {
            halt = "the membership in effect after the cutover target height " + cutoverTargetHeight
                    + " is not the one the cutover checked";
        } else {
            halt = floorViolationFrom(config, group, tip + 1);
            if (halt == null) {
                halt = pendingHandoffFloorViolation(config, governance);
            }
        }
        if (halt != null) {
            cutoverHalt = halt;
            log.error("App-chain '{}': voting stays disabled at the cutover target: {}", config.chainId(), halt);
            return false;
        }
        cutoverGateOpen = true;
        log.info("App-chain '{}': reached the cutover target height {}; voting enabled", config.chainId(),
                cutoverTargetHeight);
        return true;
    }

    /**
     * ADR-068 D11 floor for the membership of a pending anchor handoff (ADR-059 D8b), or null when it holds or none is
     * pending. A handoff committed before the cutover activates later without a floor check, so the cutover plan
     * halts on it and the voting gate stays closed: the operator withdraws it with a governed handoff cancel first.
     */
    static String pendingHandoffFloorViolation(AppChainConfig config, GovernedMembership governance) {
        MembershipHandoff handoff = governance != null ? governance.pendingHandoff().orElse(null) : null;
        if (handoff == null) {
            return null;
        }
        String violation = reserveFloorViolation(config, handoff.members().size());
        return violation == null ? null : pendingHandoffHalt(violation, handoff.committedHeight());
    }

    /** The halt for a pending anchor handoff whose membership breaks the D11 floor. */
    static String pendingHandoffHalt(String violation, long committedHeight) {
        return violation + " (the membership of the anchor handoff committed at height " + committedHeight
                + " and still pending, which would activate without a floor check): withdraw it with a governed "
                + "handoff cancel before the cutover";
    }

    /**
     * ADR-068 D11 floor for the membership in effect at {@code height} and every epoch scheduled after it, or null
     * when it holds for all of them.
     */
    static String floorViolationFrom(AppChainConfig config, MemberGroup group, long height) {
        MemberGroup.Epoch inEffect = group.epochAt(height);
        for (MemberGroup.Epoch epoch : group.history()) {
            if (epoch == inEffect || epoch.fromHeight() > height) {
                String violation = reserveFloorViolation(config, epoch.members().size());
                if (violation != null) {
                    return violation + " (membership from height " + Math.max(epoch.fromHeight(), height) + ")";
                }
            }
        }
        return null;
    }

    public void setSystemWorkProbe(BooleanSupplier probe) {
        this.systemWorkProbe = Objects.requireNonNull(probe, "probe");
    }

    public void setBlockCommitHook(BiConsumer<AppBlock, WriteBatch> hook) {
        this.blockCommitHook = Objects.requireNonNull(hook, "hook");
    }

    public void setBlockInFlightHook(Consumer<AppBlock> hook) {
        this.blockInFlightHook = Objects.requireNonNull(hook, "hook");
    }

    public void setBlockPreparedHook(BiConsumer<AppBlock, Boolean> hook) {
        this.blockPreparedHook = Objects.requireNonNull(hook, "hook");
    }

    public void setFrameworkStateHook(BiConsumer<AppBlock, AppStateWriter> hook) {
        this.frameworkStateHook = Objects.requireNonNull(hook, "hook");
    }

    /**
     * Selects the node's parallel-execution pool for proposal admission (ADR-067 D9.1, D11). With {@code threads = 0}
     * the candidates are judged one by one in block order, as before.
     */
    void useParallelExecution(ParallelExecution parallel) {
        this.admission = new ProposalAdmission(parallel);
    }

    /** The proposer's admission, for its counters. */
    ProposalAdmission proposalAdmission() {
        return admission;
    }

    AuthenticatedSnapshotPage
    authenticatedSnapshots(String seriesId, String cursor, int limit) {
        return authenticatedSnapshots.map(runtime -> runtime.list(
                seriesId, cursor, limit, ledger.tipHeight())).orElseThrow(() ->
                new UnsupportedOperationException("Authenticated snapshot catalog is unavailable"));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshot(String seriesId, long sequence) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.descriptor(
                seriesId, sequence, ledger.tipHeight()));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshotForAdmin(String seriesId, long sequence) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.descriptorForAdmin(
                seriesId, sequence, ledger.tipHeight()));
    }

    Optional<StateProof>
    authenticatedSnapshotStateProof(
            SnapshotDescriptorV1 descriptor,
            byte[] key) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.stateProof(descriptor, key));
    }

    <T> T withAuthenticatedSnapshotProofPermit(Supplier<T> operation) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).withProofPermit(operation);
    }

    Optional<StateProof>
    authenticatedSnapshotStateProofAdmitted(
            SnapshotDescriptorV1 descriptor,
            byte[] key) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.stateProofAdmitted(descriptor, key));
    }

    Map<String, Object> authenticatedSnapshotStatus() {
        return authenticatedSnapshots.map(runtime -> runtime.status(ledger.tipHeight()))
                .orElse(Map.of("enabled", false));
    }

    public void markAuthenticatedSnapshotsDisputed(String reason) {
        authenticatedSnapshots.ifPresent(runtime -> runtime.markDisputed(reason));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshotRetentionCandidate() {
        return authenticatedSnapshots.flatMap(runtime -> runtime.retentionCandidate(ledger.tipHeight()));
    }

    AuthenticatedSnapshotRuntime authenticatedSnapshotRuntime() {
        return authenticatedSnapshots.orElse(null);
    }

    java.nio.file.Path archiveAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor,
            String archivePath) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).archive(descriptor, archivePath);
    }

    void restoreAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor,
            String archivePath) {
        authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).restore(descriptor, archivePath);
    }

    int evictAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).evict(descriptor);
    }

    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                WriteBatch::new, resolveConsensus(config));
    }

    /** Normal runtime path verifies the provider context and kernel use one effective profile. */
    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   EffectsSettings providerEffectsSettings,
                   AppChainConsensusProfile providerProfile) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                WriteBatch::new, resolveConsensus(
                        config, providerEffectsSettings, providerProfile));
    }

    private static ResolvedConsensus resolveConsensus(AppChainConfig config) {
        EffectsSettings settings = EffectsSettings.from(config);
        return new ResolvedConsensus(settings, settings.consensusProfile(config));
    }

    private static ResolvedConsensus resolveConsensus(
            AppChainConfig config,
            EffectsSettings providerEffectsSettings,
            AppChainConsensusProfile providerProfile) {
        Objects.requireNonNull(providerEffectsSettings, "providerEffectsSettings");
        AppChainConsensusProfile normalized = providerEffectsSettings.consensusProfile(config);
        if (!normalized.equals(providerProfile)) {
            throw new IllegalArgumentException(
                    "state-machine context and kernel consensus profiles differ");
        }
        return new ResolvedConsensus(providerEffectsSettings, providerProfile);
    }

    private record ResolvedConsensus(
            EffectsSettings settings, AppChainConsensusProfile profile) {
    }

    /** Package-private batch factory seam for native-resource ownership regressions. */
    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   Supplier<WriteBatch> writeBatchFactory) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                writeBatchFactory, resolveConsensus(config));
    }

    private AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   Supplier<WriteBatch> writeBatchFactory,
                   ResolvedConsensus resolvedConsensus) {
        this.config = config;
        this.ledger = ledger;
        this.pool = pool;
        this.stateMachine = stateMachine;
        this.signer = signer;
        this.group = group;
        this.sequencerMode = sequencerMode;
        AppChainConsensusProfile consensusProfile = resolvedConsensus.profile();
        if (!consensusProfile.sequencerMode().equals(sequencerMode.id())) {
            throw new IllegalArgumentException("Sequencer mode '" + sequencerMode.id()
                    + "' differs from the consensus profile's mode '" + consensusProfile.sequencerMode()
                    + "' (ADR-073 D9)");
        }
        this.fixedMode = consensusProfile.fixedSequencer();
        this.fixedProposerHex = consensusProfile.fixedProposer();
        this.roundTimeoutMs = roundTimeoutMs;
        this.timeoutMaxExponent = Integer.parseInt(config.pluginSettings().getOrDefault(
                "consensus.timeout-max-exponent", "5"));
        this.maxFutureViewLead = Long.parseLong(config.pluginSettings().getOrDefault(
                "consensus.max-future-view-lead", "8"));
        if (roundTimeoutMs <= 0 || timeoutMaxExponent < 0 || timeoutMaxExponent > 20
                || maxFutureViewLead < 1 || maxFutureViewLead > 64) {
            throw new IllegalArgumentException("Invalid certified-consensus timeout bounds");
        }
        this.proposeOnCommit = parseBooleanSetting(config, PROPOSE_ON_COMMIT_SETTING, true);
        this.gossipWaitPercent = parseGossipWaitPercent(config);
        String minInterval = config.pluginSettings().get(MIN_INTERVAL_SETTING);
        if (minInterval == null || minInterval.isBlank()) {
            this.minIntervalMs = config.blockIntervalMs(); // the derived default follows the interval, however long
        } else {
            this.minIntervalMs = Long.parseLong(minInterval.trim());
            if (minIntervalMs < 0 || minIntervalMs > MAX_MIN_INTERVAL_MS) {
                throw new IllegalArgumentException(MIN_INTERVAL_SETTING + " must be 0.." + MAX_MIN_INTERVAL_MS);
            }
        }
        this.maxBlockMessages = maxBlockMessages;
        this.proposerMaxMessages = proposerMaxMessages(config.pluginSettings(), maxBlockMessages);
        this.maxBlockBytes = maxBlockBytes;
        this.proposalMaxBytes = maxBlockBytes - config.finalityCertHeadroomBytes();
        if (proposalMaxBytes <= 0) {
            throw new IllegalArgumentException("block.max-bytes leaves no room for a v1 finality cert");
        }
        this.broadcast = broadcast;
        this.log = log;
        this.writeBatchFactory = Objects.requireNonNull(writeBatchFactory, "writeBatchFactory");
        this.effectsSettings = resolvedConsensus.settings();
        this.maxForwardSkewMs = resolvedConsensus.profile().blockMaxForwardSkewMs();
        this.maxBackwardSkewMs = resolvedConsensus.profile().blockMaxBackwardSkewMs();
        this.maxTtlSeconds = resolvedConsensus.profile().maxTtlSeconds();
        this.consensusProfileGuard = new ConsensusProfileGuard(
                resolvedConsensus.profile());
        this.consensusProfileGuard.verifyRetained(ledger, config.chainId());
        sweepCommittedLockedValues(ledger, log);
        this.stateBackend = ledger.stateBackend();
        this.stateCommitmentGuard = new StateCommitmentGuard(stateBackend.identity());
        this.stateCommitmentGuard.verifyRetained(ledger, config.chainId());
        ObservationSettings observationSettings = ObservationSettings.from(config, group);
        ledger.requireObservationLedgerRunnable();
        this.maxObservationTicks = observationSettings.profile().logicalTimeVersion() == 2
                ? observationSettings.profile().maxTicksPerBlock() : 0;
        ObservationProfileGuard observationProfileGuard = new ObservationProfileGuard(
                observationSettings.profile());
        observationProfileGuard.verifyRetained(ledger, config.chainId());
        if (observationSettings.profile().enabled()) {
            ObservationKernel observationKernel = new ObservationKernel(
                    observationSettings.profile(), stateBackend.identity().genesisId(),
                    config.chainId(), AppChainConsensusProfileCommitment.digest(
                    consensusProfileGuard.profile()), MemberGroup.maxByzantineMembers(config),
                    height -> {
                        MemberGroup.Epoch epoch = group.epochAt(height);
                        return new AppChainMembershipEpoch(
                                epoch.fromHeight(), new ArrayList<>(epoch.members()),
                                epoch.threshold());
                    }, observationSettings.verifierRegistry());
            this.systemInputKernel = new SystemInputKernel(effectsSettings,
                    consensusProfileGuard, observationProfileGuard, observationKernel,
                    topicKernel(resolvedConsensus.profile()));
        } else {
            this.systemInputKernel = new SystemInputKernel(effectsSettings,
                    consensusProfileGuard, observationProfileGuard, null,
                    topicKernel(resolvedConsensus.profile()));
        }
        AuthenticatedSnapshotSettings snapshotSettings = AuthenticatedSnapshotSettings.from(config);
        this.authenticatedSnapshots = AuthenticatedSnapshotRuntime.create(
                ledger, stateBackend.identity(), snapshotSettings,
                stateMachine.authenticatedSnapshotSeries(),
                stateMachine.authenticatedSnapshotSourceCommitments(),
                Boolean.parseBoolean(config.pluginSettings().getOrDefault(
                        StateCommitmentIdentity
                                .L1_PROOF_REQUIRED_SETTING, "false")), config.chainId());
        this.fxReader = ledger.fxReader();
        this.observationReader = ledger.observationReader();
        if (!effectsSettings.enabled() && ledger.fxOpenCount() > 0) {
            // One-way switch (ADR-010 F12): the expiry sweep only runs while
            // effects are enabled, so disabling with open effects would strand
            // their buckets forever (sweep reads only bucket(height)).
            throw new IllegalStateException("App-chain '" + config.chainId() + "' has "
                    + ledger.fxOpenCount() + " open effect(s) but effects.enabled=false — "
                    + "effects cannot be disabled once in use");
        }
        stateMachine.init(new CommittedStateReader(), new AppChainInfo(
                config.chainId(), signer.publicKeyHex(), group.size()));
        // Initialize the configured state-machine before acquiring the engine
        // executor. A failed plugin init must not leak an unpublished engine
        // thread from this constructor.
        this.executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "app-chain-engine-" + config.chainId());
            t.setDaemon(true);
            return t;
        }) {
            @Override
            protected void beforeExecute(Thread thread, Runnable task) {
                super.beforeExecute(thread, task);
                taskStartedNanos = System.nanoTime();
                taskLabel = null;
            }

            @Override
            protected void afterExecute(Runnable task, Throwable failure) {
                super.afterExecute(task, failure);
                noteTaskDuration(System.nanoTime() - taskStartedNanos);
                publishEchoSnapshot();
                // ScheduledThreadPoolExecutor wraps even execute(Runnable) in a
                // FutureTask. Without inspecting it, a VM-fatal plugin failure
                // is retained by a discarded Future and never reaches the
                // worker's uncaught-exception path.
                rethrowIfJvmFatal(completedTaskFailure(task, failure));
            }

            @Override
            protected void terminated() {
                try {
                    AppChainEngine.this.finishCloseAfterExecutorTermination();
                } finally {
                    super.terminated();
                }
            }
        };
        long retainedHeight = ledger.metaLong("consensus_current_height", 0);
        if (retainedHeight == ledger.tipHeight() + 1) {
            currentView = ledger.metaLong("consensus_current_view", 0);
            byte[] justification = ledger.metaBytes("consensus_current_justification");
            currentJustification = justification != null ? justification : new byte[0];
        }
        viewHeight = ledger.tipHeight() + 1;
        restoreTimeoutHighWater(viewHeight);
        if (effectsSettings.enabled()) {
            log.info("App-chain '{}': effects enabled (max-per-block={}, max-payload-bytes={}, "
                    + "default-gate={}, outcome-commitment={})", config.chainId(),
                    effectsSettings.maxPerBlock(), effectsSettings.maxPayloadBytes(),
                    effectsSettings.defaultGate(), effectsSettings.outcomeCommitment());
        }
    }

    void setOnBlockFinalized(BiConsumer<AppBlock, byte[]> callback) {
        this.onBlockFinalized = callback;
    }

    /** Selects the node's parallel block executor (ADR-067 M2); before the first block, like the pool. */
    void useParallelBlockExecution(ParallelBlockExecution parallel) {
        this.parallelBlocks = Objects.requireNonNull(parallel, "parallel");
    }

    /** Mode-specific observability (window/proposer/etc.). */
    Map<String, Object> sequencerStatus() {
        Map<String, Object> status = new java.util.LinkedHashMap<>(sequencerMode.status());
        // Platform-owned canonical identity. A plugin cannot omit or spoof the
        // selected mode in operational status with its auxiliary status map.
        status.put("mode", sequencerMode.id());
        status.put("consensusProtocol", "certified-v2");
        status.put("currentView", currentView);
        status.put("roundTimeoutMs", currentRoundTimeoutMs());
        long openHeight = ledger.tipHeight() + 1;
        status.put("leader", leaderFor(openHeight, currentView));
        if (fixedMode) {
            // ADR-073 D7: F, the sticky leader s of the open height, and F's next scheduled view-0 hand-back.
            ParentHeader parent = tipParent();
            status.put("configuredProposer", fixedProposerHex);
            status.put("stickyLeader", FixedLeaderRule.stickyLeader(sortedMembersAt(openHeight), fixedProposerHex,
                    parent == null ? null : parent.proposerHex()));
            status.put("nextHandBackHeight", FixedLeaderRule.nextHandBackHeight(openHeight, handBackInterval));
        }
        status.put("cutoverTargetHeight", cutoverTargetHeight);
        status.put("proposerMaxMessages", proposerMaxMessages);
        status.put("slowTasks", slowTasks.get());
        status.put("slowestTaskMs", slowestTaskMs);
        status.put("compactProposals", compactMetrics.snapshot("compact"));
        return status;
    }

    /** ADR-070 D14: the compact-proposal counters. */
    CompactProposalMetrics compactMetrics() {
        return compactMetrics;
    }

    /**
     * Engine thread, after each task: a task longer than {@link #SLOW_TASK_NANOS} is counted and logged with the type
     * it named ({@link #taskLabel}), the open height and the view. Diagnostics only: a failure here is swallowed.
     */
    private void noteTaskDuration(long nanos) {
        if (nanos <= SLOW_TASK_NANOS) {
            return;
        }
        try {
            long millis = TimeUnit.NANOSECONDS.toMillis(nanos);
            slowTasks.incrementAndGet();
            if (millis > slowestTaskMs) {
                slowestTaskMs = millis;
            }
            log.warn("App-chain '{}': slow engine task: type={}, height={}, view={}, durationMs={}", config.chainId(),
                    taskLabel != null ? taskLabel : "engine-task", ledger.tipHeight() + 1, currentView, millis);
        } catch (RuntimeException ignored) {
            // Diagnostics never fail the engine thread.
        }
    }

    /**
     * Engine thread, after each task: publishes the tip and the pending round (height, round view, canonical block
     * bytes, serialized once per round) for intake's early echo drop. Diagnostics-grade: a failure publishes nothing.
     */
    private void publishEchoSnapshot() {
        // A round discarded mid-task can drop one echo until the task ends: harmless, as locked proposals are
        // re-gossiped every tick.
        try {
            PendingRound round = pendingRound;
            if (round != echoRound) {
                echoRound = round;
                echoRoundBytes = round == null ? null : AppBlockCodec.serialize(round.block);
                echoRoundCompactKey = round == null ? null : CompactProposalCodec.echoKey(round.block);
            }
            echoSnapshot = round == null
                    ? new ProposalEcho.Snapshot(ledger.tipHeight(), -1, -1, null, null)
                    : new ProposalEcho.Snapshot(ledger.tipHeight(), round.block.height(), round.view, echoRoundBytes,
                    echoRoundCompactKey);
        } catch (RuntimeException ignored) {
            echoSnapshot = ProposalEcho.Snapshot.NONE;
        }
    }

    /** The snapshot intake judges echoed proposals against (any thread). */
    ProposalEcho.Snapshot echoSnapshot() {
        return echoSnapshot;
    }

    /** Engine tasks that ran longer than {@link #SLOW_TASK_NANOS}, since start. */
    long slowTasks() {
        return slowTasks.get();
    }

    long splitVotesObserved() {
        return splitVotesObserved.get();
    }

    long oversizedProposalsRejected() {
        return oversizedProposalsRejected.get();
    }

    long tipHeight() {
        return ledger.tipHeight();
    }

    // ------------------------------------------------------------------
    // Entry points (thread-safe: hop onto the engine loop)
    // ------------------------------------------------------------------

    /** Proposer tick: propose the next block if messages are pending and no round is open. */
    void proposeTick() {
        executor.execute(this::doProposeTick);
    }

    /** Inbound consensus message (already envelope-verified + membership-checked). */
    void onConsensusMessage(AppMessage message) {
        executor.execute(() -> doHandleConsensusMessage(message));
    }

    /**
     * Catch-up path (protocol 103): apply already-finalized blocks fetched from
     * a peer. Each block is fully verified — hash chain, proposer, message
     * envelopes, re-executed state root, and the finality certificate — before
     * committing. Invalid blocks stop the batch (fail closed).
     */
    void onCertifiedBlocks(List<byte[]> blockCbors) {
        executor.execute(() -> applyCertifiedBatch(blockCbors));
    }

    /**
     * The catch-up path for an archive replay (ADR-071 D9): the same verification as {@link #onCertifiedBlocks}, on
     * the engine thread, completing with the batch's outcome once it has run.
     */
    CompletableFuture<CertifiedBatch> replayCertifiedBlocks(List<byte[]> blockCbors) {
        CompletableFuture<CertifiedBatch> outcome = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                outcome.complete(applyCertifiedBatch(blockCbors));
            } catch (Throwable failure) {
                outcome.completeExceptionally(failure);
                rethrowIfJvmFatal(failure);
            }
        });
        return outcome;
    }

    /**
     * What a catch-up batch did: {@code applied} blocks committed, {@code held} blocks skipped because this node
     * already holds their height, and the height whose block stopped the batch ({@code 0} when none did).
     */
    record CertifiedBatch(int applied, int held, long stoppedAt) {
        boolean complete() {
            return stoppedAt == 0;
        }
    }

    private CertifiedBatch applyCertifiedBatch(List<byte[]> blockCbors) {
        taskLabel = "catch-up " + blockCbors.size() + " block(s)";
        int applied = 0;
        int held = 0;
        for (byte[] blockCbor : blockCbors) {
            try {
                reconcileWithDurableTip();
                if (blockCbor == null || blockCbor.length == 0
                        || blockCbor.length > config.blockMaxBytes()) {
                    log.warn("Catch-up block exceeds the configured v3 byte profile — "
                            + "stopping batch");
                    return new CertifiedBatch(applied, held, ledger.tipHeight() + 1);
                }
                AppBlock block = AppBlockCodec.deserializeCanonical(
                        blockCbor, config.blockMaxBytes());
                if (block.height() <= ledger.tipHeight()) {
                    held++;
                    continue; // already have it
                }
                if (!applyCertifiedBlock(block)) {
                    return new CertifiedBatch(applied, held, block.height());
                }
                applied++;
            } catch (Throwable e) {
                log.warn("Catch-up block rejected (errorType={})",
                        callbackFailureType(e));
                rethrowIfJvmFatal(e);
                return new CertifiedBatch(applied, held, ledger.tipHeight() + 1);
            }
        }
        return new CertifiedBatch(applied, held, 0);
    }

    private boolean applyCertifiedBlock(AppBlock block) {
        if (!validBlockProfile(block, "Catch-up block", false)) {
            return false;
        }
        long expectedHeight = ledger.tipHeight() + 1;
        if (block.height() != expectedHeight) {
            log.warn("Catch-up block height {} but expected {} — stopping batch",
                    block.height(), expectedHeight);
            return false;
        }
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())) {
            log.warn("Catch-up block prev-hash mismatch at height {} — rejecting", block.height());
            return false;
        }
        AppBlock parent = tipBlock();
        if (block.timestamp() < timestampOf(parent)) {
            log.warn("Catch-up block timestamp precedes its parent at height {} — rejecting",
                    block.height());
            return false;
        }
        // Certified history is mode-independent (ADR 008.2 §2.4): the threshold
        // cert is the legitimacy proof; the proposer just has to be a member at
        // that height. Live window rules were enforced by the voters back then.
        String catchUpProposerHex = HexUtil.encodeHexString(block.proposer()).toLowerCase(Locale.ROOT);
        if (!group.containsAt(catchUpProposerHex, block.height())) {
            log.warn("Catch-up block proposer is not a member at height {} — rejecting", block.height());
            return false;
        }
        if (!Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))) {
            log.warn("Catch-up block messages-root mismatch — rejecting");
            return false;
        }
        if (!Arrays.equals(block.consensusContextDigest(),
                consensusContextProvider.apply(block.height()))) {
            log.warn("Catch-up consensus context mismatch at height {} — rejecting",
                    block.height());
            return false;
        }
        if (!validHistoricalJustification(block)) {
            log.warn("Catch-up consensus justification is invalid at height {} — rejecting",
                    block.height());
            return false;
        }
        if (!verifyCatchUpL1Ref(block, parent)) {
            return false;
        }
        // ADR-068 D2: execution never sees the certificate; holders of different certificates for the same block
        // execute it alike.
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Catch-up block");
        if (executionContext == null || !verifyCatchUpObservations(executionContext)) {
            return false;
        }
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            // No wall-clock TTL check here: E1 (validBlockProfile) judged every envelope at the block's own time
            if (!validFinalizedMessageProfile(message)
                    || !message.hasValidMessageId()
                    || !verifyMemberSignature(message, block.height(), signed.contains(message))
                    || !authorizedResultMessage(message)) {
                log.warn("Catch-up block contains an invalid message at height {} — rejecting",
                        block.height());
                return false;
            }
        }
        if (!verifySenderSeqs(block, "Catch-up block")) {
            return false;
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        if (!verifyCert(block.cert(), block)) {
            log.warn("Catch-up block cert verification FAILED at height {} — rejecting", block.height());
            return false;
        }

        // A certified block supersedes any local in-flight round at this height
        if (pendingRound != null && pendingRound.block.height() == block.height()) {
            discardRound();
        }

        try (AppliedBlock applied = recheckParallelMismatch(
                applyBlock(executionBlock, executionContext), executionBlock, executionContext, block.stateRoot())) {
            if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
                log.warn("Catch-up block state-root mismatch at height {} — rejecting", block.height());
                return false;
            }
            ledger.stageFx(applied.batch, block.height(), applied.systemInputs.effects());
            ledger.stageObservations(applied.batch, block.height(), applied.systemInputs.observations());
            ledger.stageOutcomes(applied.batch, block.height(), applied.systemInputs.outcomes());
            blockCommitHook.accept(block, applied.batch);
            ledger.commitBlock(block, blockHash, applied.stateCommit, applied.batch,
                    governanceWrites(block));
        } catch (RuntimeException | Error failure) {
            reconcileAfterFailedCommit(failure);
            throw failure;
        }
        finishHeight(block, blockHash);
        log.info("Catch-up: applied certified block at height {}", block.height());
        return true;
    }

    // ------------------------------------------------------------------
    // Proposer side
    // ------------------------------------------------------------------

    private void doProposeTick() {
        if (taskLabel == null) {
            taskLabel = "propose-tick";
        }
        try {
            reconcileWithDurableTip();
            if (!memberNowOrScheduled() || !votingAllowed()) {
                return;
            }
            restoreOwnTimeoutVoteOnce();
            if (!votingHealthy()) {
                return;
            }
            if (pendingRound != null) {
                if (System.currentTimeMillis() - pendingRound.startedAt > currentRoundTimeoutMs()) {
                    log.warn("App-chain round at height {} view {} timed out ({} of {} prepares)",
                            pendingRound.block.height(), currentView,
                            pendingRound.prepares.size(), group.threshold());
                    broadcastTimeout(pendingRound.block.height(), currentView + 1);
                    return;
                } else {
                    return; // round in flight
                }
            }

            long height = ledger.tipHeight() + 1;

            // Partial-round recovery (ANY member, any mode — ADR 008.2 §2.3):
            // once we voted at this height our one vote is spent; keep
            // re-gossiping the locked original proposal (+ our vote) until it
            // finalizes, and never VOTE for a competing block.
            Optional<AppLedgerStore.PrepareVoteLock> existingLock =
                    ledger.prepareVoteLock(height);
            if (existingLock.isPresent() && existingLock.get().view() > currentView) {
                // This member already voted in a later view at this height (its view install was lost, or a resync
                // restored the lock without it). It never leads a fresh value below that view: it times out like a
                // follower until the view catches up, as the follower and re-proposal paths refuse.
                if (System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }
            if (existingLock.isPresent() && existingLock.get().view() == currentView) {
                regossipLockedProposal(height, existingLock.get().blockHash());
                if (System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }

            boolean localLeader = currentView == 0 && usesCustomSequencerMode()
                    ? sequencerMode.shouldProposeNow(height)
                    : signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, currentView));
            AppBlock reproposal = null;
            CertifiedConsensusCodec.QuorumCertificate requiredValue = localLeader ? installedPreparedQc() : null;
            if (requiredValue != null && faultedRecoveredValue.equals(height + ":" + currentView)) {
                localLeader = false; // logged when the fault occurred
            } else if (requiredValue != null) {
                // ADR-068 D3: the new view requires the prepared value, re-proposed with its exact origin bytes. A
                // leader that holds neither the stored value nor its vote-locked proposal never builds a fresh value
                // (every follower would reject it); it times out like a follower instead.
                reproposal = preparedBytes(height, requiredValue);
                if (reproposal == null) {
                    String logged = height + ":" + currentView;
                    if (!logged.equals(missingPreparedValueLogged)) {
                        missingPreparedValueLogged = logged;
                        log.warn("Not proposing at height {} view {}: the new view requires a prepared value this "
                                + "member does not hold", height, currentView);
                    }
                    localLeader = false;
                }
            }
            if (!localLeader) {
                // A leader whose view requires a prepared value it does not hold has work: a quorum prepared that
                // value, so the height is not idle; it times out like a follower and never builds a fresh value.
                followerTimeoutTick(height, existingLock.isPresent() || requiredValue != null);
                return;
            }
            if (reproposal != null) {
                if (!repropose(height, reproposal)
                        && System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }

            Supplier<L1Ref> refSupplier = l1RefSupplier;
            L1Ref l1Ref = refSupplier != null ? refSupplier.get() : null;
            // A proposer must satisfy the same mandatory L1-reference rule as
            // its followers before it applies or vote-locks a candidate. A
            // freshly restored node may have app messages ready before its
            // process-local stable-L1 window has refilled. Publishing such a
            // candidate creates a permanently invalid partial-round lock that
            // continues to re-gossip after the L1 window becomes available.
            if (config.l1StabilityDepth() > 0 && l1Ref == null) {
                return;
            }
            byte[] prevHash = ledger.tipHash();
            // The voters' fresh-value forward-skew rule, against this proposer's own clock: a clock that
            // stepped back after stamping the parent must not sign a block its own vote rule would refuse.
            // Checked first, before any input is gathered; the next tick or commit tries again.
            // The parent's timestamp is read once, from ledger metadata, and reused below.
            long parentTimestamp = ledger.tipTimestamp();
            if (parentAheadOfOwnClock(height, wallClock.getAsLong(), parentTimestamp)) {
                return;
            }
            List<AppMessage> mandatoryInputs = List.copyOf(mandatoryInputProvider.inputs(l1Ref));
            // The mandatory L1 prefix is always included; the proposer-local cap bounds what is selected after it.
            int available = Math.max(0, proposerMaxMessages - mandatoryInputs.size());
            List<AppMessage> observationResults = List.copyOf(
                    observationResultInputProvider.inputs(height, available));
            if (observationResults.size() > available || observationResults.stream()
                    .anyMatch(message -> !ObservationTopics.RESULT.equals(message.getTopic()))) {
                throw new IllegalStateException(
                        "Observation result provider returned invalid system inputs");
            }
            // D12: never stamp below the parent, or a proposer whose clock
            // trails the parent's would build an invalid block. Stamped after the
            // inputs are gathered (time spent there must not age the block against
            // the voters' backward-skew bound) and before selection, so topic
            // admission judges with the block's own time. The forward rule is
            // checked again with the same sample.
            long now = wallClock.getAsLong();
            if (parentAheadOfOwnClock(height, now, parentTimestamp)) {
                return;
            }
            long timestamp = Math.max(now, parentTimestamp);
            L1Ref ref = l1Ref;
            List<AppMessage> candidates = withoutFloorBreakingApprovals(height,
                    selectMessages(height, timestamp, mandatoryInputs, observationResults,
                            freshProposalMaxBytes(height)),
                    messages -> buildCandidateBlock(height, prevHash, ref, timestamp, messages));
            if (candidates.isEmpty()) {
                return;
            }
            AppBlock candidate = buildCandidateBlock(height, prevHash, l1Ref, timestamp, candidates);
            // Trim so the serialized block fits the fresh-value limit P - R(n) (ADR-068 D11): its re-proposal,
            // with a NewView of up to R(n) bytes, must still fit the transport. Deferred messages stay pooled for
            // the next block (block-bytes fix).
            long freshLimit = freshProposalMaxBytes(height);
            if (AppBlockCodec.serialize(candidate).length > freshLimit) {
                candidates = fitToBlockBytes(height, prevHash, l1Ref, timestamp,
                        candidates, mandatoryInputs.size(), freshLimit);
                if (candidates.isEmpty()) {
                    log.warn("App-chain '{}': cannot fit even one message under the fresh proposal limit ({}) "
                            + "at height {} — skipping this round", config.chainId(),
                            freshLimit, height);
                    return;
                }
                candidate = buildCandidateBlock(height, prevHash, l1Ref, timestamp, candidates);
            }
            if (AppBlockCodec.serialize(candidate).length > freshLimit) {
                log.error("App-chain '{}' produced a proposal above its v3 byte budget at height {}",
                        config.chainId(), height);
                return;
            }

            AppliedBlock applied = keep(applyBlock(candidate));
            AppBlock block = applied.block;
            byte[] blockHash;
            try {
                blockHash = AppBlockCodec.blockHash(block);
            } catch (Throwable failure) {
                throw closeAppliedAfterFailure(applied, failure);
            }

            PendingRound round = publishPendingRound(block, blockHash, applied, currentView);
            blockInFlightHook.accept(block);
            byte[] bytes = AppBlockCodec.serialize(block);
            // Persist before signing: at most one prepare for this height/view. ADR-070 D10: the leader writes its
            // lock and the full bytes in one synced batch before the broadcast, so it can answer need-full after a
            // restart.
            ledger.putVoteLockWithValue(height, round.view, blockHash, null, bytes);
            byte[] signature = signer.sign(certifiedVoteDigest(
                    CertifiedConsensusCodec.Phase.PREPARE, round));
            round.prepares.put(signer.publicKeyHex(), signature);

            AppMessage proposalEnvelope = sendProposal(block, bytes);
            round.sentCompact = proposalEnvelope != null
                    && ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(proposalEnvelope.getTopic());
            if (proposalEnvelope != null) {
                // Enables re-gossip of the partial round across timeouts/restarts.
                ledger.putVoteLockEnvelope(height, ConsensusCodec.encodeEnvelope(proposalEnvelope));
            }
            log.info("Proposed app block: height={}, view={}, msgs={}, hash={}",
                    height, currentView, block.messages().size(),
                    HexUtil.encodeHexString(blockHash));
            broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
            maybePrepare();
        } catch (Throwable e) {
            Throwable outcome = discardRoundAfterFailure(e);
            log.error("App-chain propose tick failed (errorType={})",
                    callbackFailureType(outcome));
            rethrowIfJvmFatal(outcome);
        }
    }

    /**
     * True when a fresh block at {@code height}, stamped at least at its parent's time, would lead {@code now} by
     * more than the forward-skew bound; logged once per height.
     */
    private boolean parentAheadOfOwnClock(long height, long now, long parentTimestamp) {
        if (parentTimestamp <= now + maxForwardSkewMs) {
            return false;
        }
        if (clockBehindLoggedHeight != height) {
            clockBehindLoggedHeight = height;
            log.warn("Not proposing height {}: the parent's timestamp is more than {} ms ahead of this node's clock",
                    height, maxForwardSkewMs);
        }
        return true;
    }

    /** True when this member proposes at {@code height} in the current view (the proposer tick's rule). */
    private boolean localLeader(long height) {
        return currentView == 0 && usesCustomSequencerMode()
                ? sequencerMode.shouldProposeNow(height)
                : signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, currentView));
    }

    /**
     * Backlog path of the proposer cadence. When a block commits while messages wait in the pool, the view-0 leader
     * of the next height starts it {@code block.min-interval-ms} after the committed block's timestamp (by default
     * {@code block.interval-ms}; 0 = at once), or at once if that time has passed, instead of at the next fixed
     * tick. The delay never exceeds {@code block.interval-ms}: the parent's timestamp may come from another member's
     * clock and run ahead of this one. The fixed tick stays the idle path and the safety net and does not read the
     * minimum, and an empty pool schedules nothing. Block size still self-limits through {@code block.max-messages}
     * and the byte cap. Timing is node-local: members judge the proposal by the same rules whenever it arrives.
     */
    private void scheduleProposalAfterCommit(AppBlock committed) {
        if (!proposeOnCommit || pool.size() == 0) {
            return;
        }
        long height = committed.height() + 1;
        long delayMs = minIntervalMs == 0 ? 0 : Math.clamp(
                committed.timestamp() + minIntervalMs - wallClock.getAsLong(), 0, config.blockIntervalMs());
        Runnable task = () -> proposeAfterCommit(height);
        try {
            if (delayMs == 0) {
                executor.execute(task);
            } else {
                executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The engine is stopping; nothing to propose.
        }
    }

    /** Runs the proposer tick for {@code height} if nothing has moved since the commit and this member leads. */
    private void proposeAfterCommit(long height) {
        taskLabel = "propose-after-commit";
        try {
            if (ledger.tipHeight() + 1 != height || pendingRound != null || currentView != 0
                    || pool.size() == 0 || !localLeader(height)) {
                return; // another path already moved on, or this member is not the next leader
            }
        } catch (Throwable failure) {
            log.warn("Proposal after commit at height {} skipped (errorType={})", height,
                    callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return;
        }
        doProposeTick();
    }

    /**
     * Pacemaker of a member that is not the current leader. The round timer runs only while this member knows of
     * work the leader has not finalized: a prepare lock at this height (any view), a prepared value its view
     * requires (passed as {@code lockedAtHeight}), a peer's timeout for a higher view, ready system inputs, or
     * pooled messages. Pooled and non-pool work each start their own timer when first
     * seen (never before the round began), so an idle chain never times out its view and the first block after an
     * idle gap comes from the view-0 leader. Once this member has voted, it re-sends that vote every round
     * timeout until the view installs, whether or not its own work has drained since.
     *
     * <p>With pooled messages as the only work, an expired timer is not yet a vote: on every tick the member runs
     * the leader's own selection (which drops what no leader would propose) and votes only once the oldest
     * proposable message has been pooled for a full round timeout. Messages the leader rightly refuses never
     * delay a vote on valid work for long, and a message that only just arrived never counts against a live
     * leader. A selection that fails leaves the pool as unresolved work, and the expired timer votes.
     */
    private void followerTimeoutTick(long height, boolean lockedAtHeight) {
        long now = System.currentTimeMillis();
        boolean otherWork = lockedAtHeight || peerTimeoutAboveCurrentView() || systemWorkPending()
                || compactWorkPending(height);
        otherWorkObservedAt = otherWork ? (otherWorkObservedAt < 0 ? now : otherWorkObservedAt) : -1;
        boolean poolWork = pool.size() > 0;
        poolWorkObservedAt = poolWork ? (poolWorkObservedAt < 0 ? now : poolWorkObservedAt) : -1;
        if (timeoutVotes.getOrDefault(currentView + 1, Map.of()).containsKey(signer.publicKeyHex())) {
            // Already voted at this height: keep re-sending the same vote until the view installs, even if the
            // work that prompted it has drained from this member since.
            broadcastTimeout(height, currentView + 1);
            return;
        }
        if (!otherWork && !poolWork) {
            return; // idle: nothing for the leader to propose
        }
        long timeoutMs = currentRoundTimeoutMs();
        // Each kind of work has its own clock: pooled messages that no leader can propose yet must not leave an
        // expired timer that later system work or a peer's vote would act on at once.
        boolean overdue = (otherWork && now - Math.max(heightStartedAt, otherWorkObservedAt) > timeoutMs)
                || (poolWork && now - Math.max(heightStartedAt, poolWorkObservedAt) > timeoutMs
                && pooledWorkOverdue(height, timeoutMs));
        if (!overdue) {
            return; // still the leader's turn
        }
        log.info("App-chain round at height {} view {}: no block after {} ms with work pending — voting for view {}",
                height, currentView, timeoutMs, currentView + 1);
        broadcastTimeout(height, currentView + 1);
    }

    /**
     * True when the leader's own selection, run here, leaves a message pooled for at least {@code timeoutMs}, or
     * cannot be run. Within one call the selection is repeated while it only prunes (the batch limit stopped at
     * refused messages), at most once per message pooled at the start, so valid work behind many refused messages
     * is reached in one tick. Pruning the pool empty makes the member idle again.
     */
    private boolean pooledWorkOverdue(long height, long timeoutMs) {
        int budget = pool.size();
        List<AppMessage> proposable = List.of();
        for (int attempt = 0; attempt < budget; attempt++) {
            try {
                long timestamp = Math.max(wallClock.getAsLong(), timestampOf(tipBlock()));
                proposable = withoutFloorBreakingApprovals(height,
                        selectMessages(height, timestamp, List.of(), List.of(), freshProposalMaxBytes(height)),
                        messages -> buildCandidateBlock(height, ledger.tipHash(), null, timestamp, messages));
            } catch (Throwable failure) {
                rethrowIfJvmFatal(failure);
                log.warn("Follower selection at height {} failed — pooled messages count as unresolved work "
                        + "(errorType={})", height, callbackFailureType(failure));
                return true;
            }
            if (!proposable.isEmpty() || pool.size() == 0 || selectionPrunes == 0) {
                break; // something to judge, nothing left, or nothing pruned this pass
            }
        }
        if (proposable.isEmpty()) {
            if (pool.size() == 0) {
                poolWorkObservedAt = -1;
            }
            return false;
        }
        return pool.oldestAgeMillis(proposable) >= timeoutMs;
    }

    /**
     * After a restart, put this member's own persisted timeout vote for the current height and next view back
     * among the collected votes, so it is re-sent until that view installs even when nothing else here is pending
     * any more. Only a vote this member signed for exactly this height, view and consensus context is restored.
     */
    private void restoreOwnTimeoutVoteOnce() {
        if (ownTimeoutVoteRestoreChecked) {
            return;
        }
        long height = ledger.tipHeight() + 1;
        long targetView = currentView + 1;
        try {
            byte[] stored = ledger.metaBytes("consensus_timeout_" + height + "_" + targetView
                    + "_" + signer.publicKeyHex());
            if (stored == null) {
                ownTimeoutVoteRestoreChecked = true; // nothing to restore
                return;
            }
            CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(stored);
            byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(), timeout.targetView(),
                    timeout.contextDigest(), timeout.preparedQc(), timeout.finalityCertificate());
            if (timeout.height() != height || timeout.targetView() != targetView
                    || !Arrays.equals(timeout.contextDigest(), consensusContextProvider.apply(height))
                    || !AppMessageSigner.verify(timeout.signature(), digest, signer.publicKey())) {
                ownTimeoutVoteRestoreChecked = true; // decided: not this height, view or context
                log.warn("Persisted own timeout vote at height {} for view {} does not match — not restored",
                        height, targetView);
                return;
            }
            timeoutVotes.computeIfAbsent(targetView, ignored -> new LinkedHashMap<>())
                    .putIfAbsent(signer.publicKeyHex(), new CertifiedConsensusCodec.SignedTimeout(
                            signer.publicKey(), timeout));
            ownTimeoutVoteRestoreChecked = true;
            ownTimeoutSentAt = 0; // re-sent on the next tick
            log.info("Restored own timeout vote at height {} for view {}", height, targetView);
        } catch (Throwable failure) {
            rethrowIfJvmFatal(failure);
            log.warn("Could not restore own timeout vote at height {} for view {} yet (errorType={})",
                    height, targetView, callbackFailureType(failure));
            return;
        }
        try {
            // Peer votes received before the restore may already complete the quorum with this one.
            maybeInstallNewView(height, targetView);
        } catch (Throwable failure) {
            rethrowIfJvmFatal(failure);
            log.warn("Restored own timeout vote at height {} for view {}, but the quorum check failed "
                    + "(errorType={})", height, targetView, callbackFailureType(failure));
        }
    }

    /** A valid timeout from another member for a view above the current one (join rule). */
    private boolean peerTimeoutAboveCurrentView() {
        String self = signer.publicKeyHex();
        for (Map.Entry<Long, Map<String, CertifiedConsensusCodec.SignedTimeout>> votes : timeoutVotes.entrySet()) {
            if (votes.getKey() > currentView) {
                for (String voter : votes.getValue().keySet()) {
                    if (!voter.equalsIgnoreCase(self)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean systemWorkPending() {
        try {
            return systemWorkProbe.getAsBoolean();
        } catch (Throwable failure) {
            // Fail toward liveness: an unreadable probe keeps the round timer running.
            log.warn("System-work probe failed (errorType={})", callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return true;
        }
    }

    /**
     * {@code selected} without the approvals of each governed membership command whose activation in the block would
     * break the reserve floor: every follower refuses such a block (ADR-068 D11). Other governance commands stay, and
     * the dropped approvals leave the pool. The leader's proposal and a follower judging the leader's selection
     * (#145) both run it, so a follower never times out a leader for approvals no leader may propose.
     *
     * @param blockOf the block {@code selected} would form at this height (only its messages are judged)
     */
    private List<AppMessage> withoutFloorBreakingApprovals(long height, List<AppMessage> selected,
                                                           java.util.function.Function<List<AppMessage>, AppBlock>
                                                                   blockOf) {
        List<AppMessage> kept = selected;
        while (!kept.isEmpty()) {
            Set<String> breaking = floorBreakingCommands(kept, blockOf);
            if (breaking.isEmpty()) {
                break;
            }
            List<AppMessage> dropped = kept.stream().filter(message ->
                    GovernedMembership.TOPIC.equals(message.getTopic())
                            && breaking.contains(HexUtil.encodeHexString(message.getBody()))).toList();
            prunePooled(dropped);
            log.warn("Dropping {} approval(s) of {} governed membership command(s) at height {}: the change "
                    + "would break the reserve floor", dropped.size(), breaking.size(), height);
            List<AppMessage> current = kept;
            kept = current.stream().filter(message -> !dropped.contains(message)).toList();
        }
        return kept;
    }

    /** {@link #floorBreakingCommands(AppBlock)} of the block {@code messages} form, built only if they hold governance. */
    private Set<String> floorBreakingCommands(List<AppMessage> messages,
                                              java.util.function.Function<List<AppMessage>, AppBlock> blockOf) {
        if (governance == null || messages.stream()
                .noneMatch(message -> GovernedMembership.TOPIC.equals(message.getTopic()))) {
            return Set.of();
        }
        return floorBreakingCommands(blockOf.apply(messages));
    }

    /** Messages the last {@link #selectMessages} call actually removed from the pool. */
    private int selectionPrunes;

    private void prunePooled(List<AppMessage> messages) {
        selectionPrunes += pool.remove(messages);
    }

    /** Drop an already-finalized copy; always true, to filter in place. */
    private boolean prunePooledFinalized(AppMessage message) {
        selectionPrunes += pool.remove(List.of(message));
        return true;
    }

    private List<AppMessage> selectMessages(long candidateHeight,
                                            long blockTime,
                                            List<AppMessage> mandatoryInputs,
                                            List<AppMessage> observationResults,
                                            long blockBytes) {
        if (mandatoryInputs.size() > maxBlockMessages) {
            throw new IllegalStateException("OBSERVATION_PREFIX_EXCEEDS_BLOCK_COUNT");
        }
        selectionPrunes = 0;
        // A sender whose membership epoch is scheduled but not yet active at
        // this height stays pooled (and does not crowd out others) until it is.
        // So does an envelope stamped further ahead than max-ttl-seconds at the
        // candidate's time (E1, ADR-071 D5): it takes no count or bytes until a
        // later block can carry it.
        List<AppMessage> candidates = pool.drainCandidates(
                Math.max(0, proposerMaxMessages - mandatoryInputs.size() - observationResults.size()),
                blockBytes, message -> !awaitsMembership(message, candidateHeight)
                        && EnvelopeExpiry.judge(message, blockTime, maxTtlSeconds) != EnvelopeExpiry.Verdict.TOO_FAR);
        // L1 observations have one framework-owned durable ingress. Stale
        // preview-era copies in the ordinary pool may never compete with or
        // duplicate the mandatory prefix.
        candidates.removeIf(message -> {
            if (message.getTopic() == null
                    || !message.getTopic().startsWith(L1Observation.TOPIC_PREFIX)) {
                return false;
            }
            prunePooled(List.of(message));
            return true;
        });
        // Generic results have a separate durable ready journal. They never
        // fall through the ordinary TTL-bound pool.
        candidates.removeIf(message -> {
            if (!ObservationTopics.RESULT.equals(message.getTopic())) {
                return false;
            }
            prunePooled(List.of(message));
            return true;
        });
        // Exclude anything already finalized (re-gossip after restart), and drop it from the pool: a seq-0 copy is
        // never purged by a floor and would otherwise hold the head of the pool. E2 (ADR-071 D5): the dedupe set the
        // followers check; an id it no longer holds is expired at this block's time, which E1 below drops.
        candidates.removeIf(m -> ledger.envelopeIdRetained(m.getMessageId()) && prunePooledFinalized(m));
        // Apply the follower's per-message checks (consensus guide §4.2 item 10)
        // at the candidate height, so an honest leader never proposes a block
        // every follower must reject. What can never pass is dropped.
        Set<AppMessage> signed = signedEnvelopes(candidates);
        candidates.removeIf(m -> {
            if (awaitsMembership(m, candidateHeight)) {
                return true; // stays pooled until the sender's epoch is active
            }
            // E1 (ADR-071 D5) against the candidate's own timestamp, which may lead this node's clock (it is never
            // below the parent's): an expired envelope can never be carried again and is dropped; one stamped further
            // ahead than max-ttl-seconds stays pooled for a later block.
            EnvelopeExpiry.Verdict expiry = EnvelopeExpiry.judge(m, blockTime, maxTtlSeconds);
            if (expiry == EnvelopeExpiry.Verdict.TOO_FAR && validFinalizedMessageProfile(m)) {
                return true;
            }
            if (validFinalizedMessageProfile(m) && m.hasValidMessageId()
                    && expiry == EnvelopeExpiry.Verdict.ADMITTED
                    && verifyMemberSignature(m, candidateHeight, signed.contains(m))) {
                return false;
            }
            AppMessageLog.LOG.info("Message {} dropped: invalid, expired or not member-signed for height {}",
                    m.getMessageIdHex(), candidateHeight);
            prunePooled(List.of(m));
            return true;
        });
        int ticks = 0;
        for (var iterator = candidates.iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next();
            if (ObservationTopics.TICK.equals(message.getTopic()) && ++ticks > maxObservationTicks) {
                iterator.remove();
            }
        }
        // Sender-seq replay floor (I1.2): drop stale seqs; with enforcement on,
        // also keep per-sender seqs strictly increasing WITHIN the block so an
        // honest proposer never builds a block enforcing followers would reject.
        // Only the committed floor makes a message stale. A seq at or below a
        // floor raised earlier in THIS block is merely deferred: it stays pooled,
        // because the message that raised the floor may still be refused below.
        Map<String, Long> committedFloor = new HashMap<>();
        Map<String, Long> senderFloor = new HashMap<>();
        candidates.removeIf(m -> {
            if (m.getSenderSeq() <= 0) {
                return false;
            }
            String senderHex = AppLedgerStore.senderSeqDomain(m);
            long committed = committedFloor.computeIfAbsent(senderHex,
                    h -> ledger.senderSeq(m));
            if (m.getSenderSeq() <= committed) {
                AppMessageLog.LOG.info("Message {} dropped: stale sender-seq {} (floor {})",
                        m.getMessageIdHex(), m.getSenderSeq(), committed);
                prunePooled(List.of(m));
                return true;
            }
            long inBlockFloor = senderFloor.getOrDefault(senderHex, committed);
            if (m.getSenderSeq() <= inBlockFloor) {
                AppMessageLog.LOG.debug("Message {} deferred: sender-seq {} at or below in-block floor {}",
                        m.getMessageIdHex().substring(0, 16), m.getSenderSeq(), inBlockFloor);
                return true; // deferred to a later block; not pruned from the pool
            }
            if (config.enforceSenderSeq()) {
                senderFloor.put(senderHex, m.getSenderSeq());
            }
            return false;
        });
        // Designated result signers are a consensus-affecting chain policy.
        // Drop unauthorized results before an honest proposer spends block
        // capacity on a message the kernel will deterministically ignore.
        candidates.removeIf(m -> {
            if (authorizedResultMessage(m)) {
                return false;
            }
            AppMessageLog.LOG.info("Effect result {} dropped: sender is not designated by effects.result.signers",
                    m.getMessageIdHex());
            prunePooled(List.of(m));
            return true;
        });
        // Application-level admission — framework system topics (~governance/*)
        // bypass it: state machines must not veto governance commands (008.3);
        // they skip these opaque bodies deterministically in apply(). Topic
        // registry commands get the framework's own admission (ADR-039 I19):
        // a block carrying an inadmissible one is invalid.
        TopicState parentTopics = new TopicState(new CommittedStateReader(),
                consensusProfileGuard.profile().maxMessageBytes());
        String generation = generationId();
        // ADR-059 addition 16: proposal selection admits against the parent block's timestamp.
        long parentTimestamp = ledger.tipTimestamp();
        // ADR-067 D9.1: with parallel execution on, the verdicts are computed on the node's pool first; the
        // ordered loop keeps the serial order, rules and refusals. A node a D8 divergence tripped to threads = 0
        // judges them in order only.
        (parallelBlocks.tripped() ? serialAdmission : admission).admit(candidates,
                (m, earlierStatements) -> TopicRegistryKernel.judge(m, config.chainId(), generation, blockTime,
                        parentTopics, earlierStatements),
                machineMessage -> stateMachine.validateForBlock(machineMessage, new AdmissionContext(
                        candidateHeight, new CommittedStateReader(), parentTimestamp)),
                new ProposalAdmission.Refusals() {
                    @Override
                    public void topic(AppMessage m, TopicRegistryKernel.Verdict verdict) {
                        AppMessageLog.LOG.info("Topic message {} refused ({}) — dropped", m.getMessageIdHex(),
                                verdict.refusal());
                        prunePooled(List.of(m));
                    }

                    @Override
                    public void machine(AppMessage m, AppStateMachine.AdmissionResult result) {
                        // INFO names the message and the symbolic rejection code only. The reason is plugin text
                        // that may carry application data (a credential id, say): it goes to DEBUG, escaped and
                        // bounded to one line (run-7 review).
                        AppMessageLog.LOG.info("Message {} rejected by state machine (code={})",
                                m.getMessageIdHex(), rejectionCode(result.reason()));
                        if (AppMessageLog.LOG.isDebugEnabled()) {
                            AppMessageLog.LOG.debug("Message {} rejection reason: {}", m.getMessageIdHex(),
                                    escapedReason(result.reason()));
                        }
                        prunePooled(List.of(m));
                    }
                });
        List<AppMessage> selected = new ArrayList<>(mandatoryInputs.size()
                + observationResults.size() + candidates.size());
        selected.addAll(mandatoryInputs);
        selected.addAll(observationResults);
        selected.addAll(candidates);
        return selected;
    }

    /** Build an unapplied candidate block (state-root placeholder) for the given messages. */
    private AppBlock buildCandidateBlock(long height, byte[] prevHash, L1Ref l1Ref,
                                         long timestamp, List<AppMessage> messages) {
        return new AppBlock(
                AppBlock.BLOCK_VERSION,
                config.chainId(),
                height,
                consensusContextProvider.apply(height),
                currentView,
                prevHash,
                l1Ref != null ? l1Ref.slot() : 0L,
                l1Ref != null ? l1Ref.blockHash() : new byte[0],
                timestamp,
                AppBlockCodec.messagesRoot(messages),
                new byte[32],                    // placeholder until applied
                messages,
                signer.publicKey(),
                currentJustification,
                FinalityCert.empty());
    }

    /** The highest prepared QC of the installed NewView, or null when the view admits a fresh value. */
    private CertifiedConsensusCodec.QuorumCertificate installedPreparedQc() {
        if (currentView == 0 || currentJustification.length == 0) {
            return null;
        }
        return highestPrepared(CertifiedConsensusCodec.decodeNewView(currentJustification));
    }

    /**
     * The exact origin bytes of the value {@code qc} certifies, else null (ADR-068 D3): the stored prepared value, or
     * else the proposal or re-proposal this member vote-locked. Both must carry the QC's block hash and value hash. The
     * vote-lock envelope's TTL does not matter here: the QC certifies the bytes, not the envelope. An undecodable
     * record counts as not held, so the leader times out instead of failing on it every tick.
     */
    private AppBlock preparedBytes(long height, CertifiedConsensusCodec.QuorumCertificate qc) {
        byte[] encoded = ledger.metaBytes("consensus_prepared_value_" + height);
        if (encoded != null) {
            AppBlock prepared = null;
            try {
                prepared = AppBlockCodec.deserializeCanonical(encoded, proposalMaxBytes);
            } catch (RuntimeException undecodable) {
                if (undecodablePreparedValueLogged != height) {
                    undecodablePreparedValueLogged = height;
                    log.warn("The stored prepared value at height {} cannot be decoded; it is not used", height);
                }
            }
            if (prepared != null && certifiedBy(prepared, height, qc)) {
                return prepared;
            }
        }
        Optional<byte[]> locked = ledger.voteLockEnvelope(height);
        if (locked.isEmpty()) {
            return null;
        }
        AppBlock proposal;
        try {
            AppMessage envelope = ConsensusCodec.decodeEnvelope(locked.get());
            if (ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
                proposal = AppBlockCodec.deserializeCanonical(envelope.getBody(), proposalMaxBytes);
            } else if (ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())) {
                // ADR-070 D10: a compact vote lock keeps the full bytes it voted for, checked against its envelope.
                byte[] value = ledger.metaBytes(AppLedgerStore.lockedValueKey(height));
                if (value == null || !CompactProposalCodec.describes(envelope.getBody(), value, proposalMaxBytes)) {
                    return null;
                }
                proposal = AppBlockCodec.deserializeCanonical(value, proposalMaxBytes);
            } else if (ConsensusCodec.TOPIC_REPROPOSE.equals(envelope.getTopic())) {
                proposal = CertifiedConsensusCodec.decodeRepropose(envelope.getBody(), reproposeMaxBytes(height),
                        proposalMaxBytes).block();
            } else {
                return null;
            }
        } catch (RuntimeException undecodable) {
            if (undecodableLockLogged != height) {
                undecodableLockLogged = height;
                log.warn("The vote-locked proposal at height {} cannot be decoded; it is not used as the "
                        + "prepared value", height);
            }
            return null;
        }
        return certifiedBy(proposal, height, qc) ? proposal : null;
    }

    private static boolean certifiedBy(AppBlock block, long height, CertifiedConsensusCodec.QuorumCertificate qc) {
        return block.height() == height && block.cert().signatures().isEmpty()
                && Arrays.equals(AppBlockCodec.blockHash(block), qc.blockHash())
                && Arrays.equals(AppBlockCodec.valueHash(block), qc.valueHash());
    }

    /**
     * ADR-068 D11 live membership rule: the governed membership commands (hex of their bodies) whose activation in
     * {@code block} would break the reserve floor. Every member decides alike from the committed governance state and
     * membership.
     */
    private Set<String> floorBreakingCommands(AppBlock block) {
        GovernedMembership current = governance;
        if (current == null || block.messages().stream()
                .noneMatch(message -> GovernedMembership.TOPIC.equals(message.getTopic()))) {
            return Set.of();
        }
        Set<String> breaking = new java.util.LinkedHashSet<>();
        for (GovernedMembership.Activation activation : current.simulateActivations(block)) {
            if (reserveFloorViolation(config, activation.effect().members().size()) != null) {
                breaking.add(activation.commandHex());
            }
        }
        return breaking;
    }

    /**
     * ADR-068 D11: the largest re-proposal body at {@code height}, the origin block bound plus the framing {@code W};
     * at the one legacy height of a cutover (D7) the old build's value may need its full NewView on top,
     * {@code P + R(n) + 64}.
     */
    private long reproposeMaxBytes(long height) {
        long bound = proposalMaxBytes + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES;
        return height == legacyHeight ? Math.max(bound, legacyReproposeMaxBytes) : bound;
    }

    /** ADR-068 D11: the fresh-value limit at {@code height}, {@code P - R(n)} for its membership. */
    public long freshProposalMaxBytes(long height) {
        return freshProposalMaxBytes(proposalMaxBytes, group.membersAt(height).size());
    }

    /**
     * ADR-068 D11 {@code R(n) = n * (MAX_TIMEOUT_BYTES + 48) + 64}: the normative upper bound of a canonical NewView
     * certificate for {@code members} members. {@code R(32)} is 296,512 bytes.
     */
    public static long newViewReserve(int members) {
        return (long) members * (CertifiedConsensusCodec.MAX_TIMEOUT_BYTES + 48L) + 64L;
    }

    /** ADR-068 D11: {@code P - R(n)}, the largest fresh proposal for {@code members} members. */
    public static long freshProposalMaxBytes(long proposalMaxBytes, int members) {
        return proposalMaxBytes - newViewReserve(members);
    }

    /** ADR-068 D11: the QC-less NewView a fresh view &gt; 0 block carries, bounded by 192 bytes per timeout. */
    static long qcLessNewViewBound(int members) {
        return (long) members * 192L + 64L;
    }

    /**
     * ADR-068 D11 floor, or null when it holds: {@code P - R(n) >= maxMessageBytes + BLOCK_ENVELOPE_HEADROOM_BYTES
     * + (n * 192 + 64)}, so a fresh block at any view keeps room for one maximal message.
     */
    public static String reserveFloorViolation(AppChainConfig config, int members) {
        return reserveFloorViolation(config.proposalMaxBytes(), config.maxMessageBytes(), members);
    }

    /** {@link #reserveFloorViolation(AppChainConfig, int)} from the two sizes it depends on. */
    static String reserveFloorViolation(long proposalMaxBytes, int maxMessageBytes, int members) {
        long fresh = freshProposalMaxBytes(proposalMaxBytes, members);
        long required = (long) maxMessageBytes + AppChainConfig.BLOCK_ENVELOPE_HEADROOM_BYTES
                + qcLessNewViewBound(members);
        return fresh >= required ? null : "REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET: with " + members
                + " member(s) a fresh proposal may use " + fresh + " bytes, below the " + required
                + " needed for one maximal message and its NewView";
    }

    /**
     * Leader side of ADR-068 D3: re-propose the exact origin bytes of the prepared value in the current view, with
     * the installed NewView. The round votes in the current view; the block keeps its origin view, proposer and
     * justification, so the value keeps its one block hash.
     */
    /**
     * @return true when the re-proposal went out; false when this leader does not re-propose this tick (its own
     *         lock, its L1 view or a local fault), in which case it times out like a follower at the view deadline
     */
    private boolean repropose(long height, AppBlock block) {
        byte[] blockHash = AppBlockCodec.blockHash(block);
        Optional<AppLedgerStore.PrepareVoteLock> lock = ledger.prepareVoteLock(height);
        if (lock.isPresent() && (lock.get().view() > currentView || lock.get().view() == currentView
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            splitVotesObserved.incrementAndGet();
            log.warn("Not re-proposing at height {} view {}: durable lock at view {}", height, currentView,
                    lock.get().view());
            return false;
        }
        // E1 and E2 as every follower judges the value (ADR-071 D5): its envelopes at its own timestamp.
        if (!validBlockProfile(block, "Re-proposal", true)) {
            return false;
        }
        // The leader runs the exact-value L1 rules its followers run (ADR-068 D3) before it locks or signs:
        // MISMATCH means it does not re-propose; AHEAD means it waits for its L1 view.
        AppBlockExecutionContext executionContext = executionContext(block, "Re-proposal");
        L1RefVerdict l1 = executionContext == null ? L1RefVerdict.MISMATCH
                : recoveredValueL1Verdict(block, tipBlock(), executionContext);
        if (l1 == L1RefVerdict.AHEAD) {
            log.debug("Not re-proposing at height {} view {} yet: its L1 evidence is ahead of the local L1 view",
                    height, currentView);
            return false;
        }
        if (l1 == L1RefVerdict.MISMATCH) {
            String logged = height + ":" + currentView;
            if (!logged.equals(missingPreparedValueLogged)) {
                missingPreparedValueLogged = logged;
                log.warn("Not re-proposing at height {} view {}: the prepared value contradicts this member's L1 "
                        + "view", height, currentView);
            }
            return false;
        }
        AppliedBlock applied;
        try {
            // ADR-067 D8 as on a fresh proposal: an executor result whose root differs is applied again serially
            // (counting the divergence and tripping the node to serial), and the kept attempt publishes once.
            applied = recheckParallelMismatch(applyBlock(block, executionContext), block, executionContext,
                    block.stateRoot());
        } catch (RuntimeException | Error failure) {
            rethrowIfJvmFatal(failure);
            faultedRecoveredValue = height + ":" + currentView;
            log.error("Not re-proposing at height {} view {}: re-executing the prepared value failed here "
                    + "(errorType={})", height, currentView, callbackFailureType(failure));
            return false;
        }
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            // Execution never sees view, proposer or certificate of the recovered block, so this is a local fault.
            applied.close();
            faultedRecoveredValue = height + ":" + currentView;
            log.error("Not re-proposing at height {} view {}: the prepared value re-executes to another state root "
                    + "here", height, currentView);
            return false;
        }
        if (!votingHealthy()) {
            // An external observation source became unhealthy during re-execution: do not lock, sign or publish.
            applied.close();
            return false;
        }
        PendingRound round = publishPendingRound(block, blockHash, applied, currentView);
        blockInFlightHook.accept(block);
        // Persist before signing: at most one prepare for this height/view.
        ledger.putVoteLock(height, round.view, blockHash);
        round.prepares.put(signer.publicKeyHex(),
                signer.sign(certifiedVoteDigest(CertifiedConsensusCodec.Phase.PREPARE, round)));
        AppMessage envelope = broadcast.apply(ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(currentView, currentJustification,
                        AppBlockCodec.serialize(block)));
        if (envelope != null) {
            ledger.putVoteLockEnvelope(height, ConsensusCodec.encodeEnvelope(envelope));
        }
        log.info("Re-proposed prepared app block: height={}, view={}, origin view={}, hash={}",
                height, currentView, block.view(), HexUtil.encodeHexString(blockHash));
        broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
        maybePrepare();
        return true;
    }

    /**
     * Drop trailing messages until the serialized block fits {@code maxBlockBytes}.
     * Drops proportionally to the overflow so it converges in a couple of passes;
     * the removed messages remain in the pool for the next block.
     */
    private List<AppMessage> fitToBlockBytes(long height, byte[] prevHash, L1Ref l1Ref,
                                             long timestamp, List<AppMessage> candidates,
                                             int mandatoryCount, long limit) {
        List<AppMessage> list = new ArrayList<>(candidates);
        while (list.size() > Math.max(mandatoryCount, 1)) {
            int size = AppBlockCodec.serialize(
                    buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length;
            if (size <= limit) {
                break;
            }
            int drop = Math.max(1, (int) ((long) list.size()
                    * (size - limit) / size));
            drop = Math.min(drop, list.size() - mandatoryCount);
            list = new ArrayList<>(list.subList(0, list.size() - drop));
        }
        while (mandatoryCount > 1 && AppBlockCodec.serialize(
                buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length
                > limit) {
            mandatoryCount--;
            list = new ArrayList<>(list.subList(0, mandatoryCount));
        }
        if (!list.isEmpty() && AppBlockCodec.serialize(
                buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length
                > limit) {
            if (mandatoryCount > 0) {
                unencodableMandatoryInputHandler.accept(list.getFirst());
                throw new IllegalStateException("OBSERVATION_UNENCODABLE");
            }
            AppMessage impossible = list.getFirst();
            pool.remove(List.of(impossible));
            log.warn("App-chain '{}': message {} cannot fit in an otherwise empty v1 block "
                            + "under the proposal byte budget ({}) — dropping it",
                    config.chainId(), impossible.getMessageIdHex(), limit);
            return List.of();
        }
        if (list.size() < candidates.size()) {
            log.info("App-chain '{}': proposal trimmed to fit block.max-bytes — {} of {} messages "
                    + "(the rest stay pooled for the next block)",
                    config.chainId(), list.size(), candidates.size());
        }
        return list;
    }

    // ------------------------------------------------------------------
    // Message handling (proposer + follower)
    // ------------------------------------------------------------------

    private void doHandleConsensusMessage(AppMessage message) {
        taskLabel = "consensus " + message.getTopic();
        try {
            reconcileWithDurableTip();
            if (!memberNowOrScheduled()) {
                return; // a follower takes no part in consensus: certified catch-up brings it every block
            }
            if (!votingAllowed()) {
                // ADR-068 D7: below the cutover target this member only answers for heights it has finalized.
                if (ConsensusCodec.TOPIC_TIMEOUT.equals(message.getTopic())) {
                    CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(message.getBody());
                    if (timeout.height() <= ledger.tipHeight()) {
                        respondWithKnownFinality(message, timeout);
                    }
                }
                return;
            }
            switch (message.getTopic()) {
                case ConsensusCodec.TOPIC_PROPOSE -> handleProposal(message, message.getBody());
                case ConsensusCodec.TOPIC_PROPOSE_COMPACT -> handleCompactProposal(message);
                case ConsensusCodec.TOPIC_NEED_FULL -> handleNeedFull(message);
                case ConsensusCodec.TOPIC_REPROPOSE -> handleRepropose(message);
                case ConsensusCodec.TOPIC_PREPARE -> handlePrepare(message);
                case ConsensusCodec.TOPIC_PREPARED -> handlePrepared(message);
                case ConsensusCodec.TOPIC_COMMIT -> handleCommit(message);
                case ConsensusCodec.TOPIC_TIMEOUT -> handleTimeout(message);
                case ConsensusCodec.TOPIC_NEW_VIEW -> handleNewView(message);
                case ConsensusCodec.TOPIC_CERT -> handleCertNotice(message);
                default -> log.debug("Ignoring unknown consensus topic: {}", message.getTopic());
            }
        } catch (Throwable e) {
            log.error("Error handling consensus message on {} (errorType={})",
                    message.getTopic(), callbackFailureType(e));
            rethrowIfJvmFatal(e);
        }
    }

    /**
     * Today's proposal path. {@code blockBytes} is the full block: the envelope's body for {@code ~consensus/propose},
     * or the block rebuilt from a compact envelope (ADR-070 D4 step 4), which is then the proposer's envelope: the
     * one deferred, persisted with the vote lock and re-gossiped.
     */
    private void handleProposal(AppMessage envelope, byte[] blockBytes) {
        boolean compact = ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic());
        // ADR-070 I9: for a compact envelope these limits apply to the rebuilt block, not to the compact body.
        if (blockBytes == null || blockBytes.length == 0 || blockBytes.length > proposalMaxBytes) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Proposal exceeds the v3 proposal byte budget ({} > {}) — rejecting",
                    blockBytes == null ? 0 : blockBytes.length, proposalMaxBytes);
            if (compact) {
                compactMetrics.rejected("size");
            }
            return;
        }
        AppBlock block = AppBlockCodec.deserializeCanonical(blockBytes, proposalMaxBytes);
        // Before the per-message profile (run-7): a finalized height and the round already tracked are discarded
        // whatever their messages, so they never cost a per-message lookup.
        if (block.height() <= ledger.tipHeight()) {
            return; // already finalized
        }
        if (pendingRound != null && pendingRound.block.height() == block.height()
                && pendingRound.view == block.view()
                && Arrays.equals(pendingRound.blockHash, AppBlockCodec.blockHash(block))) {
            return; // already tracking this exact round (own proposal / re-gossip echo), ADR-068 D3 step 4
        }
        if (!validBlockProfile(block, "Proposal", true)) {
            return;
        }
        long expectedHeight = ledger.tipHeight() + 1;
        if (block.height() != expectedHeight && compact) {
            return; // ADR-070: only the open height is rebuilt; the compact handler holds and defers the envelope
        }
        if (block.height() != expectedHeight) {
            // Ahead of our tip: our commit of height-1 may simply be in flight.
            // Nothing sends this envelope again until the locked-proposal
            // re-gossip a round timeout later (catch-up cannot fetch unfinalized
            // heights), so dropping it would stall the height until then —
            // defer and retry instead.
            if (block.height() == expectedHeight + 1 && Arrays.equals(block.proposer(), envelope.getSender())
                    && leadsHeldHeight(block)) {
                holdNextHeightProposal(block.height(), envelope);
            }
            deferProposal(envelope, block, "ahead of local tip (expected " + expectedHeight + ")");
            return;
        }
        // ADR-068 D11: followers enforce the fresh-value limit P - R(n) in place of P, so every value a quorum can
        // prepare still fits its later re-proposal. Judged only at the open height: the membership of a later height
        // is final only once its parent commits (a governed change can take effect there).
        long freshLimit = freshProposalMaxBytes(block.height());
        if (blockBytes.length > freshLimit) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Proposal exceeds the fresh proposal limit ({} > {}) at height {} — rejecting",
                    blockBytes.length, freshLimit, block.height());
            if (compact) {
                compactMetrics.rejected("fresh-limit");
            }
            return;
        }
        if (!votingHealthy()) {
            deferProposal(envelope, block, "external observation source is unhealthy");
            return;
        }
        // Authenticity: the envelope must be signed by the block's claimed
        // proposer — nobody can inject a block in another member's name
        if (!Arrays.equals(block.proposer(), envelope.getSender())) {
            log.warn("Proposal envelope sender does not match the block proposer — rejecting");
            return;
        }
        if (block.view() > currentView + maxFutureViewLead) {
            log.warn("Proposal at height {} is too far ahead of view {} — rejecting",
                    block.height(), currentView);
            return;
        }
        if (block.view() == 0 && usesCustomSequencerMode()) {
            SequencerMode.ProposalEligibility eligibility =
                    sequencerMode.checkProposal(block.proposer(), block.height());
            if (eligibility == SequencerMode.ProposalEligibility.DEFER) {
                deferProposal(envelope, block, "custom sequencer is not ready");
                return;
            }
            if (eligibility == SequencerMode.ProposalEligibility.REJECT) {
                log.warn("Proposal at height {} is not eligible under custom sequencer mode '{}' "
                        + "— rejecting", block.height(), sequencerMode.id());
                return;
            }
        } else if (!HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(
                leaderFor(block.height(), block.view()))) {
            log.warn("Proposal at height {} view {} is not from the deterministic leader — "
                    + "rejecting", block.height(), block.view());
            return;
        }
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())) {
            log.warn("Proposal prev-hash mismatch at height {} — rejecting", block.height());
            return;
        }
        if (!Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))) {
            log.warn("Proposal messages-root mismatch — rejecting");
            return;
        }
        if (!Arrays.equals(block.consensusContextDigest(),
                consensusContextProvider.apply(block.height()))) {
            log.warn("Proposal consensus context mismatch at height {} — rejecting",
                    block.height());
            return;
        }
        if (block.view() > currentView && block.justification().length > 0) {
            try {
                CertifiedConsensusCodec.NewViewCertificate certificate =
                        CertifiedConsensusCodec.decodeNewView(block.justification());
                if (validateNewView(certificate)) {
                    installNewView(certificate, block.justification());
                }
            } catch (RuntimeException malformedOrConflicting) {
                log.warn("Proposal carries invalid new-view evidence at height {} — rejecting",
                        block.height());
                return;
            }
        }
        if (block.view() != currentView
                || block.view() == 0 && block.justification().length != 0
                || block.view() > 0 && block.justification().length == 0) {
            log.warn("Proposal view or justification mismatch at height {} — rejecting",
                    block.height());
            return;
        }
        // ADR-068 D3: a propose is a fresh value only. At view > 0 its NewView must carry no prepared QC; a prepared
        // value is re-proposed with its origin bytes on ~consensus/repropose.
        if (block.view() > 0 && !freshValueAdmitted(block)) {
            log.warn("Proposal at height {} view {} violates the prepared-value rule — rejecting",
                    block.height(), block.view());
            return;
        }
        AppBlock parent = tipBlock();
        if (block.timestamp() < timestampOf(parent)) {
            log.warn("Proposal timestamp precedes its parent at height {} — rejecting", block.height());
            return;
        }
        // D12 vote rule: a fresh value may lead this voter's clock by at most the profile skew.
        // A fresh value only ahead of that bound goes to the bounded proposal retry: a parent stamped by a faster
        // clock can put an immediate next block just past a slower voter's bound, which a moment later it is not.
        // The bound itself is unchanged and is checked again on every retry, before any vote.
        if (block.timestamp() > wallClock.getAsLong() + maxForwardSkewMs) {
            log.warn("Proposal timestamp is more than {} ms ahead of the local clock at height {} "
                    + "— not voting yet", maxForwardSkewMs, block.height());
            deferProposal(envelope, block, "timestamp ahead of the local clock");
            return;
        }
        // ADR-059 framework addition 8 (opt-in): a fresh value may trail this voter's
        // clock by at most the profile's backward skew, so an idle chain's proposer
        // cannot backdate block time. A re-proposed prepared value is exempt: it arrives on
        // ~consensus/repropose (ADR-068 D3), which applies neither clock bound.
        if (maxBackwardSkewMs > 0
                && block.timestamp() < wallClock.getAsLong() - maxBackwardSkewMs) {
            log.warn("Proposal timestamp is more than {} ms behind the local clock at height {} "
                    + "— rejecting", maxBackwardSkewMs, block.height());
            return;
        }
        if (!verifyProposalL1Ref(envelope, block, parent)) {
            return;
        }
        // Every message inside the block must be a valid, member-signed envelope
        // whose body is within the per-message limit (the DoS guard now lives
        // here so the transport frame limit can be relaxed for whole-block
        // proposals — block-bytes fix). A propose is a fresh value only (ADR-068 D3), so every message must also be
        // unexpired on this voter's clock, an extra vote filter; E1 (validBlockProfile) is the safety rule, and a
        // re-proposed prepared value is judged by E1 alone on ~consensus/repropose.
        long now = System.currentTimeMillis() / 1000;
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            if (!validFinalizedMessageProfile(message)
                    || !message.hasValidMessageId() || message.isExpired(now)
                    || !verifyMemberSignature(message, block.height(), signed.contains(message))) {
                log.warn("Proposal contains an invalid message at height {} — rejecting block",
                        block.height());
                return;
            }
            if (!authorizedResultMessage(message)) {
                log.warn("Proposal contains effect result {} from a non-designated signer — "
                        + "rejecting block", message.getMessageIdHex());
                return;
            }
        }
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Proposal");
        if (executionContext == null || !verifyProposalObservations(envelope, executionContext)) {
            return;
        }
        if (!verifySenderSeqs(block, "Proposal")) {
            return;
        }
        Set<String> floorBreaking = floorBreakingCommands(block);
        if (!floorBreaking.isEmpty()) {
            log.warn("Proposal at height {} activates a governed membership change that breaks the reserve floor "
                    + "— not voting ({} command(s))", block.height(), floorBreaking.size());
            return;
        }

        byte[] blockHash = AppBlockCodec.blockHash(block);
        Optional<AppLedgerStore.PrepareVoteLock> lock =
                ledger.prepareVoteLock(block.height());
        if (lock.isPresent() && (lock.get().view() > block.view()
                || lock.get().view() == block.view()
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            // Never prepare two values in one view or move a durable lock
            // backwards. A certified higher view may replace an unprepared
            // lower-view value under the NewView safe-value rule.
            splitVotesObserved.incrementAndGet();
            log.warn("Refusing prepare at height {} view {} due to durable lock at view {}",
                    block.height(), block.view(), lock.get().view());
            return;
        }

        // Independent re-execution: state root must match byte-for-byte
        if (pendingRound != null) {
            discardRound();
        }
        AppliedBlock applied;
        try {
            applied = recheckParallelMismatch(applyBlock(executionBlock, executionContext), executionBlock,
                    executionContext, block.stateRoot());
        } catch (RuntimeException failure) {
            // D11: a proposal carrying a refused topic message is invalid, like an unauthorized result message
            TopicRefusedException refused = TopicRefusedException.causeOf(failure).orElseThrow(() -> failure);
            log.warn("Proposal at height {} carries a refused topic message ({}) — rejecting",
                    block.height(), refused.refusal());
            return;
        }
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            try (applied) {
                log.warn("Proposal state-root mismatch at height {} (local {} vs proposed {}) — rejecting",
                        block.height(),
                        HexUtil.encodeHexString(applied.block.stateRoot()),
                        HexUtil.encodeHexString(block.stateRoot()));
            }
            return;
        }

        if (!votingHealthy()) {
            applied.close();
            deferProposal(envelope, block, "external observation source became unhealthy");
            return;
        }

        CompactRound rebuilt = compact ? compactRound : null;
        PendingRound round = publishPendingRound(block, blockHash, applied, block.view());
        try {
            blockInFlightHook.accept(block);
            if (compact) {
                // ADR-070 D10: the lock, the compact envelope and the full bytes in one synced batch, before the
                // prepare leaves.
                ledger.putVoteLockWithValue(block.height(), round.view, blockHash,
                        ConsensusCodec.encodeEnvelope(envelope), blockBytes);
            } else {
                // The lock and the original proposer-signed envelope (partial-round re-gossip, ADR 008.2 §2.3) in
                // one synced batch: at tip 0 the envelope carries the lock's consensus context (ADR-073 D9).
                ledger.putVoteLockWithEnvelope(block.height(), round.view, blockHash,
                        ConsensusCodec.encodeEnvelope(envelope));
            }

            byte[] signature = signer.sign(certifiedVoteDigest(
                    CertifiedConsensusCodec.Phase.PREPARE, round));
            round.prepares.put(signer.publicKeyHex(), signature);
            broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
            log.info("Prepared app block: height={}, view={}, hash={}", block.height(),
                    block.view(),
                    HexUtil.encodeHexString(blockHash));
            if (rebuilt != null && rebuilt.height == block.height() && Arrays.equals(rebuilt.blockHash, blockHash)) {
                compactMetrics.prepared(block.height(), System.nanoTime() - rebuilt.arrivedNanos);
            }
            replayEarlyVotes(blockHash);
            maybePrepare();
        } catch (Throwable failure) {
            if (pendingRound == round) {
                failure = discardRoundAfterFailure(failure);
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Failed to handle app-chain proposal", failure);
        }
    }

    // ------------------------------------------------------------------
    // ADR-070: compact proposals (D2–D11)
    // ------------------------------------------------------------------

    /** ADR-070 D4: a member's rebuild of one compact proposal at the open height. */
    private enum CompactState {
        /** Bodies are missing; the member looks again as gossip delivers them, then asks for the full proposal. */
        WAITING,
        /** Only a full proposal can complete it (an auth-digest mismatch): no more lookups. */
        WAITING_FULL,
        /** Rebuilt; the unchanged proposal path runs on the bytes (or deferred them, and runs again on the retry). */
        REBUILT,
        /** The compact proposal or its rebuilt block was rejected: no vote on it. */
        REJECTED
    }

    /**
     * ADR-070 D4: the open height's compact proposal this member is rebuilding. Bound to one signed envelope: the
     * rebuilt bytes are the block that envelope describes (I1), and they are judged only with that envelope.
     *
     * <p>It also keeps the votes other members send for exactly this block while it is rebuilt and this member has no
     * round yet: the first prepare and the first commit of each member, and the first prepared certificate. When the
     * round opens on this block they go through the unchanged handlers, signature checks included, so a quorum that
     * formed during the rebuild is not lost to this member. Bounded by the members.</p>
     */
    private static final class CompactRound {
        final AppMessage envelope;
        final String envelopeId;
        final long height;
        final long view;
        final byte[] blockHash;
        /** ADR-073 D6: the header's proposer (lowercase hex), for the #155 hold of the next height. */
        final String proposerHex;
        final CompactRebuilder rebuilder;
        /** D5 step 1: this member's durable locked bytes at the height, read once per rebuild. */
        final Function<byte[], AppMessage> durable;
        final long arrivedAtMs = System.currentTimeMillis();
        final long arrivedNanos = System.nanoTime();
        /** D4: early votes for this block, by voter (lower-case hex), in arrival order. */
        final Map<String, AppMessage> earlyPrepares = new LinkedHashMap<>();
        final Map<String, AppMessage> earlyCommits = new LinkedHashMap<>();
        AppMessage earlyPrepared;
        CompactState state = CompactState.WAITING;
        byte[] rebuiltBytes;
        boolean needFullSent;
        boolean polling;
        boolean firstLookupRecorded;

        CompactRound(AppMessage envelope, CompactProposalCodec.Compact compact, byte[] blockHash,
                     Function<byte[], AppMessage> durable) {
            this.durable = durable;
            this.envelope = envelope;
            this.envelopeId = envelope.getMessageIdHex();
            this.height = compact.header().height();
            this.view = compact.header().view();
            this.blockHash = blockHash;
            this.proposerHex = HexUtil.encodeHexString(compact.header().proposer()).toLowerCase(Locale.ROOT);
            this.rebuilder = new CompactRebuilder(compact);
        }
    }

    /**
     * ADR-070 D4 on {@code ~consensus/propose-compact}: the checks that need no bodies (step 1, read-only but for
     * today's certified-view install), the messages root over the ids (step 2), then the rebuild (step 3), and on the
     * rebuilt bytes today's unchanged proposal path (step 4). A compact proposal for {@code tip + 2} goes to the #155
     * hold as a full one does.
     */
    private void handleCompactProposal(AppMessage envelope) {
        byte[] body = envelope.getBody();
        if (body == null || body.length == 0 || body.length > proposalMaxBytes) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Compact proposal exceeds the v3 proposal byte budget — rejecting");
            compactMetrics.rejected("size");
            return;
        }
        CompactProposalCodec.Compact compact;
        try {
            compact = CompactProposalCodec.decode(body, proposalMaxBytes);
        } catch (IllegalArgumentException malformed) {
            log.warn("Compact proposal is not a bounded canonical encoding — rejecting");
            compactMetrics.rejected("decode");
            return;
        }
        AppBlock header = compact.header();
        long expected = ledger.tipHeight() + 1;
        if (header.height() < expected) {
            return; // already finalized
        }
        byte[] blockHash = AppBlockCodec.blockHash(header);
        if (pendingRound != null && pendingRound.block.height() == header.height()
                && pendingRound.view == header.view() && Arrays.equals(pendingRound.blockHash, blockHash)) {
            return; // the echo guard: already tracking this exact round
        }
        if (!validBlockProfile(header, "Compact proposal", true)
                || compact.messageCount() > config.maxBlockMessages()) {
            compactMetrics.rejected("profile");
            return;
        }
        if (header.height() != expected) {
            if (header.height() == expected + 1 && Arrays.equals(header.proposer(), envelope.getSender())
                    && leadsHeldHeight(header)) {
                holdNextHeightProposal(header.height(), envelope); // #155, as for a full proposal (D11)
            }
            deferProposal(envelope, header, "ahead of local tip (expected " + expected + ")");
            return;
        }
        CompactRound current = compactRound;
        if (current != null && current.height == header.height() && current.view == header.view()) {
            // D4: one rebuild per (height, view). The same envelope again (a deferral's retry, a re-gossip) resumes it.
            if (current.envelopeId.equals(envelope.getMessageIdHex())) {
                if (current.state == CompactState.REBUILT) {
                    judgeRebuilt(current);
                } else if (current.state == CompactState.WAITING) {
                    attemptRebuild(current);
                }
            }
            return;
        }
        long deferrals = proposalDeferrals;
        String refused = compactHeaderRefusal(envelope, header);
        if (refused != null) {
            if (proposalDeferrals == deferrals) {
                compactMetrics.rejected(refused);
            }
            return;
        }
        if (!compact.rootMatchesIds()) {
            log.warn("Compact proposal messages-root mismatch at height {} — rejecting", header.height());
            compactMetrics.rejected("messages-root");
            return;
        }
        if (current != null) {
            endCompactRound(current); // another height or view: that rebuild has ended
        }
        CompactRound round = new CompactRound(envelope, compact, blockHash, durableSource(header.height()));
        compactRound = round;
        compactMetrics.received();
        attemptRebuild(round);
    }

    /**
     * D4 step 1: the checks of today's proposal path that need no bodies, in its order. Null when the compact proposal
     * is eligible at the open height in the current view; otherwise a fixed reason (a deferral is {@code "deferred"}).
     * Running them again in step 4 is harmless.
     */
    private String compactHeaderRefusal(AppMessage envelope, AppBlock header) {
        if (!Arrays.equals(header.proposer(), envelope.getSender())) {
            log.warn("Compact proposal envelope sender does not match the block proposer — rejecting");
            return "sender";
        }
        if (header.view() > currentView + maxFutureViewLead) {
            return "view";
        }
        if (header.view() == 0 && usesCustomSequencerMode()) {
            SequencerMode.ProposalEligibility eligibility =
                    sequencerMode.checkProposal(header.proposer(), header.height());
            if (eligibility == SequencerMode.ProposalEligibility.DEFER) {
                deferProposal(envelope, header, "custom sequencer is not ready");
                return "deferred";
            }
            if (eligibility == SequencerMode.ProposalEligibility.REJECT) {
                return "leader";
            }
        } else if (!HexUtil.encodeHexString(header.proposer()).equalsIgnoreCase(
                leaderFor(header.height(), header.view()))) {
            log.warn("Compact proposal at height {} view {} is not from the deterministic leader — rejecting",
                    header.height(), header.view());
            return "leader";
        }
        if (!Arrays.equals(header.prevHash(), ledger.tipHash())) {
            return "prev-hash";
        }
        if (!Arrays.equals(header.consensusContextDigest(), consensusContextProvider.apply(header.height()))) {
            return "context";
        }
        if (header.view() > currentView && header.justification().length > 0) {
            try {
                CertifiedConsensusCodec.NewViewCertificate certificate =
                        CertifiedConsensusCodec.decodeNewView(header.justification());
                if (validateNewView(certificate)) {
                    installNewView(certificate, header.justification()); // unchanged certified-view install
                }
            } catch (RuntimeException malformedOrConflicting) {
                return "justification";
            }
        }
        if (header.view() != currentView
                || header.view() == 0 && header.justification().length != 0
                || header.view() > 0 && header.justification().length == 0) {
            return "view";
        }
        if (header.view() > 0 && !freshValueAdmitted(header)) {
            return "prepared-value";
        }
        if (header.timestamp() < timestampOf(tipBlock())) {
            return "timestamp";
        }
        if (header.timestamp() > wallClock.getAsLong() + maxForwardSkewMs) {
            deferProposal(envelope, header, "timestamp ahead of the local clock");
            return "deferred";
        }
        return null;
    }

    /** D5: the member's own durable copy of the block it locked at {@code height}, by message id; a candidate only. */
    private Function<byte[], AppMessage> durableSource(long height) {
        Map<String, AppMessage> byId = new HashMap<>();
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(height));
        if (locked != null) {
            try {
                for (AppMessage message : AppBlockCodec.deserializeCanonical(locked, proposalMaxBytes).messages()) {
                    byId.put(message.getMessageIdHex(), message);
                }
            } catch (RuntimeException undecodable) {
                // Not a source: the rebuild looks elsewhere.
            }
        }
        return id -> byId.isEmpty() ? null : byId.get(HexUtil.encodeHexString(id));
    }

    /** D5 steps 1–3: durable copies, then the pool (read only); inline envelopes are held from the start. */
    private void attemptRebuild(CompactRound round) {
        CompactRebuilder.Result result = round.rebuilder.attempt(List.of(round.durable,
                id -> pool.get(HexUtil.encodeHexString(id))));
        if (!round.firstLookupRecorded && result.outcome() != CompactRebuilder.Outcome.INVALID) {
            round.firstLookupRecorded = true;
            compactMetrics.firstLookup(round.height, round.view, round.rebuilder.compact().messageCount(),
                    round.rebuilder.missingAtFirstLookup(), round.rebuilder.missingBytesAtFirstLookup());
        }
        switch (result.outcome()) {
            case COMPLETE -> {
                round.state = CompactState.REBUILT;
                round.rebuiltBytes = result.bytes();
                compactMetrics.rebuilt(round.height, round.rebuilder.missingAtFirstLookup(),
                        System.nanoTime() - round.arrivedNanos);
                judgeRebuilt(round);
            }
            case MISSING -> pollRebuild(round);
            case AUTH_MISMATCH -> {
                // D3: some held body's signature bytes differ from the proposal's: only the full proposal will do.
                round.state = CompactState.WAITING_FULL;
                compactMetrics.authDigestMismatch();
                log.info("Compact proposal at height {} view {}: auth digest differs from the held bodies — asking "
                        + "for the full proposal", round.height, round.view);
                sendNeedFull(round);
                pollRebuild(round);
            }
            case INVALID -> {
                round.state = CompactState.REJECTED;
                compactMetrics.rejected(result.reason());
                dropEarlyVotes(round);
                log.warn("Compact proposal at height {} view {} is inconsistent ({}) — not voting", round.height,
                        round.view, result.reason());
            }
        }
    }

    /**
     * D4 step 4: today's {@code handleProposal} on the rebuilt bytes, with the compact envelope as the proposer's. A
     * deferral keeps the bytes for its retry; a rejection ends the rebuild without a vote.
     */
    private void judgeRebuilt(CompactRound round) {
        long deferrals = proposalDeferrals;
        handleProposal(round.envelope, round.rebuiltBytes);
        if (compactRound == round && proposalDeferrals == deferrals) {
            round.state = CompactState.REJECTED;
            compactMetrics.rejected("judged");
            dropEarlyVotes(round);
        }
    }

    /** D8: looks for the missing bodies every {@link #REBUILD_POLL_MS}; after W, asks for the full proposal once. */
    private void pollRebuild(CompactRound round) {
        if (round.polling) {
            return;
        }
        round.polling = true;
        scheduleRebuildPoll(round);
    }

    private void scheduleRebuildPoll(CompactRound round) {
        try {
            executor.schedule(() -> {
                taskLabel = "compact-rebuild-poll";
                try {
                    rebuildPoll(round);
                } catch (Throwable failure) {
                    rethrowIfJvmFatal(failure);
                    log.warn("Compact rebuild at height {} failed (errorType={})", round.height,
                            callbackFailureType(failure));
                }
            }, REBUILD_POLL_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopping) {
            // The engine is stopping.
        }
    }

    private void rebuildPoll(CompactRound round) {
        reconcileWithDurableTip();
        if (!memberNowOrScheduled()) {
            endCompactRound(round); // no longer a member (retired): it sends nothing, need-full included
            return;
        }
        if (compactRound != round || round.state != CompactState.WAITING
                && round.state != CompactState.WAITING_FULL) {
            return;
        }
        if (ledger.tipHeight() + 1 != round.height || currentView != round.view) {
            endCompactRound(round); // its view or height ended: no vote on it (I6)
            return;
        }
        if (round.state == CompactState.WAITING) {
            attemptRebuild(round);
        }
        if (compactRound == round && !round.needFullSent && (round.state == CompactState.WAITING_FULL
                || round.state == CompactState.WAITING
                && System.currentTimeMillis() - round.arrivedAtMs >= gossipWaitMs())) {
            sendNeedFull(round);
        }
        if (compactRound == round && (round.state == CompactState.WAITING
                || round.state == CompactState.WAITING_FULL)) {
            scheduleRebuildPoll(round);
        }
    }

    /** D8: W, a fixed fraction of the current round timeout, counted from the compact proposal's arrival. */
    private long gossipWaitMs() {
        long timeout = currentRoundTimeoutMs();
        return timeout > Long.MAX_VALUE / 100 ? timeout / 100 * gossipWaitPercent : timeout * gossipWaitPercent / 100;
    }

    /** D8 and I10: one flooded {@code ~consensus/need-full} per {@code (height, view, blockHash)}. */
    private void sendNeedFull(CompactRound round) {
        if (!votingAllowed()) {
            return; // nothing is consumed: the poll asks again once the gate opens
        }
        round.needFullSent = true;
        CompactProposalCodec.NeedFull request =
                new CompactProposalCodec.NeedFull(round.height, round.view, round.blockHash);
        if (!needFullSent.add(request.key())) {
            return;
        }
        broadcast.apply(ConsensusCodec.TOPIC_NEED_FULL, CompactProposalCodec.encodeNeedFull(request));
        compactMetrics.needFullSent(round.height);
        log.info("Compact proposal at height {} view {}: {} bodies still missing — asked for the full proposal",
                round.height, round.view, round.rebuilder.compact().messageCount() - round.rebuilder.held());
    }

    /** The rebuild ended without a round: its early votes go, and the pacemaker no longer counts it. */
    private void endCompactRound(CompactRound round) {
        if (compactRound == round) {
            compactRound = null;
        }
        dropEarlyVotes(round);
    }

    private static void dropEarlyVotes(CompactRound round) {
        round.earlyPrepares.clear();
        round.earlyCommits.clear();
        round.earlyPrepared = null;
    }

    /**
     * A round opened at {@code height}: the rebuild there has ended. When the round is for the rebuild's block, its
     * early votes go through the unchanged handlers once this round's own steps are done (D4); when it opened before
     * the rebuild completed, a full proposal completed it (D4 step 3, the fallback).
     */
    private void compactRoundOpened(long height, byte[] blockHash) {
        CompactRound round = compactRound;
        if (round == null || round.height != height) {
            return;
        }
        compactRound = null;
        if (!Arrays.equals(round.blockHash, blockHash)) {
            dropEarlyVotes(round);
            return;
        }
        if (round.state == CompactState.WAITING || round.state == CompactState.WAITING_FULL) {
            compactMetrics.completedByFull(height);
        }
        List<AppMessage> early = new ArrayList<>(round.earlyPrepares.values());
        if (round.earlyPrepared != null) {
            early.add(round.earlyPrepared);
        }
        early.addAll(round.earlyCommits.values());
        dropEarlyVotes(round);
        earlyVoteReplay = early.isEmpty() ? null : new EarlyVoteReplay(blockHash, early);
    }

    /** ADR-070 D4: early votes for the round that just opened, drained once its own prepare is durable. */
    private record EarlyVoteReplay(byte[] blockHash, List<AppMessage> votes) {
    }

    /** Engine thread: set when a round opens on a rebuilt block; drained by {@link #replayEarlyVotes}. */
    private EarlyVoteReplay earlyVoteReplay;

    /**
     * D4: right after this member's prepare for {@code blockHash} is durable and sent, its buffered early votes go
     * through the unchanged handlers synchronously, in order (prepares, the prepared certificate, commits), so a live
     * commit can never overtake a buffered certificate.
     */
    private void replayEarlyVotes(byte[] blockHash) {
        EarlyVoteReplay replay = earlyVoteReplay;
        earlyVoteReplay = null;
        if (replay == null || !Arrays.equals(replay.blockHash(), blockHash)) {
            return;
        }
        for (AppMessage vote : replay.votes()) {
            // Counted before its handler runs: the last replayed commit can finalize the block inside the handler.
            compactMetrics.earlyVotesReplayed(1);
            try {
                switch (vote.getTopic()) {
                    case ConsensusCodec.TOPIC_PREPARE -> handlePrepare(vote);
                    case ConsensusCodec.TOPIC_PREPARED -> handlePrepared(vote);
                    case ConsensusCodec.TOPIC_COMMIT -> handleCommit(vote);
                    default -> {
                        // Only those three are buffered.
                    }
                }
            } catch (RuntimeException failure) {
                log.warn("Replaying an early {} at height {} failed (errorType={})", vote.getTopic(),
                        ledger.tipHeight() + 1, callbackFailureType(failure));
            }
        }
    }

    /**
     * ADR-070 D4: a prepare or commit that arrives while this member has no round, for the block it is rebuilding at
     * the open height, is kept (the first per member and phase); nothing is verified here, the replay runs the
     * unchanged checks.
     */
    private void bufferEarlyVote(AppMessage envelope, CertifiedConsensusCodec.Vote vote) {
        CompactRound round = compactRound;
        if (round == null || round.state == CompactState.REJECTED || envelope.getSender() == null
                || vote.height() != round.height || vote.view() != round.view
                || vote.height() != ledger.tipHeight() + 1 || !Arrays.equals(vote.blockHash(), round.blockHash)) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        if (voter.equals(signer.publicKeyHex().toLowerCase(Locale.ROOT)) || !group.containsAt(voter, vote.height())) {
            return;
        }
        Map<String, AppMessage> votes = switch (vote.phase()) {
            case PREPARE -> round.earlyPrepares;
            case COMMIT -> round.earlyCommits;
            default -> null;
        };
        if (votes != null && votes.putIfAbsent(voter, envelope) == null) {
            compactMetrics.earlyVoteBuffered();
        }
    }

    /** ADR-070 D4: as {@link #bufferEarlyVote}, for the first prepared certificate of the block being rebuilt. */
    private void bufferEarlyPrepared(AppMessage envelope) {
        CompactRound round = compactRound;
        if (round == null || round.state == CompactState.REJECTED || round.earlyPrepared != null) {
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate qc = CertifiedConsensusCodec.decodeQc(envelope.getBody());
        if (qc.phase() == CertifiedConsensusCodec.Phase.PREPARE && qc.height() == round.height
                && qc.view() == round.view && qc.height() == ledger.tipHeight() + 1 && Arrays.equals(qc.blockHash(), round.blockHash)) {
            round.earlyPrepared = envelope;
            compactMetrics.earlyVoteBuffered();
        }
    }

    /** D8 and I6: an eligible compact proposal not yet rebuilt is pacemaker work until its view ends. */
    private boolean compactWorkPending(long height) {
        CompactRound round = compactRound;
        return round != null && round.height == height && round.view == currentView
                && (round.state == CompactState.WAITING || round.state == CompactState.WAITING_FULL);
    }

    /**
     * D8 and I11, the proposer: the first valid need-full for a block this node proposed compact and still holds in
     * full (its open round, or its vote lock's full bytes) is answered with today's full {@code ~consensus/propose}
     * over the same bytes, once per {@code (height, view, blockHash)}.
     */
    private void handleNeedFull(AppMessage envelope) {
        CompactProposalCodec.NeedFull request = CompactProposalCodec.decodeNeedFull(envelope.getBody());
        if (Arrays.equals(envelope.getSender(), signer.publicKey())) {
            return;
        }
        long tip = ledger.tipHeight();
        if (request.height() <= tip || request.height() > tip + 2) {
            return;
        }
        compactMetrics.needFullReceived();
        String key = request.key();
        if (needFullAnswered.contains(key)) {
            return; // answered once already (Q10)
        }
        byte[] bytes = fullBytesProposedHere(request);
        if (bytes == null) {
            return;
        }
        needFullAnswered.add(key);
        while (needFullAnswered.size() > MAX_NEED_FULL_ANSWERS) {
            needFullAnswered.remove(needFullAnswered.iterator().next());
        }
        broadcast.apply(ConsensusCodec.TOPIC_PROPOSE, bytes);
        compactMetrics.needFullAnswered(request.height(), bytes.length);
        log.info("Answered need-full at height {} view {} with the full proposal ({} bytes)", request.height(),
                request.view(), bytes.length);
    }

    /**
     * The full bytes of the block {@code request} names, when this node sent it compact and still holds it. A full
     * proposal (or the full fallback) already went out whole and is never broadcast again.
     */
    private byte[] fullBytesProposedHere(CompactProposalCodec.NeedFull request) {
        PendingRound round = pendingRound;
        if (round != null && round.block.height() == request.height() && round.block.view() == request.view()
                && Arrays.equals(round.blockHash, request.blockHash())) {
            if (round.sentCompact && Arrays.equals(round.block.proposer(), signer.publicKey())) {
                return AppBlockCodec.serialize(round.block);
            }
            // Not marked compact: a round re-opened from re-gossip after a restart. Its durable lock decides.
        }
        // Compact is the only format a leader chooses, so its own locked bytes are answered unless the block went out
        // in full (the D2 fallback, whose envelope is stored after the broadcast). No stored envelope means a crash
        // between the lock batch and the envelope write; a duplicate full proposal is dropped by the echo guard.
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(request.height()));
        return ownBlock(locked, request) && !lockedEnvelopeIsFull(request.height()) ? locked : null;
    }

    /** The envelope vote-locked at {@code height} is a full proposal. */
    private boolean lockedEnvelopeIsFull(long height) {
        try {
            return ledger.voteLockEnvelope(height).map(ConsensusCodec::decodeEnvelope)
                    .map(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())).orElse(false);
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    private boolean ownBlock(byte[] bytes, CompactProposalCodec.NeedFull request) {
        if (bytes == null) {
            return false;
        }
        try {
            AppBlock block = AppBlockCodec.deserializeCanonical(bytes, proposalMaxBytes);
            return block.height() == request.height() && block.view() == request.view()
                    && block.cert().signatures().isEmpty() && Arrays.equals(block.proposer(), signer.publicKey())
                    && Arrays.equals(AppBlockCodec.blockHash(block), request.blockHash());
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    /**
     * Sends a fresh proposal of {@code block} ({@code bytes} its canonical form): the compact form, the only proposal
     * format, unless it is not smaller than the block (D2), when today's full proposal goes instead. The leader
     * prefills every message its own pool does not hold: the L1 inputs and observation results it built for this
     * block, and anything else members cannot have from gossip (D12).
     */
    private AppMessage sendProposal(AppBlock block, byte[] bytes) {
        long[] prefilledBytes = {0};
        byte[] compactBody = CompactProposalCodec.encode(block, message -> {
            boolean inline = !pool.contains(message.getMessageIdHex());
            if (inline) {
                prefilledBytes[0] += CompactProposalCodec.envelopeSize(message);
            }
            return inline;
        });
        if (compactBody.length >= bytes.length || fullFallbackForTesting) {
            compactMetrics.formatFallback();
            return broadcast.apply(ConsensusCodec.TOPIC_PROPOSE, bytes);
        }
        AppMessage envelope = broadcast.apply(ConsensusCodec.TOPIC_PROPOSE_COMPACT, compactBody);
        compactMetrics.sent(block.height(), block.view(), block.messages().size(), compactBody.length,
                prefilledBytes[0], bytes.length);
        return envelope;
    }

    /**
     * ADR-070 D10, at start: the full bytes of vote locks at or below the committed tip minus
     * {@link ConsensusRecordKeys#RETAINED_HEIGHTS} are deleted, the bound at which #137 deletes the vote lock and its
     * envelope, so the two always go together.
     */
    private static void sweepCommittedLockedValues(AppLedgerStore ledger, Logger log) {
        long tip = ledger.tipHeight();
        int swept = 0;
        for (String key : ledger.metaKeys(AppLedgerStore.LOCKED_VALUE_PREFIX)) {
            try {
                if (Long.parseLong(key.substring(AppLedgerStore.LOCKED_VALUE_PREFIX.length()))
                        <= tip - ConsensusRecordKeys.RETAINED_HEIGHTS) {
                    ledger.metaDelete(key);
                    swept++;
                }
            } catch (NumberFormatException foreign) {
                // Not a locked-value key: left alone.
            }
        }
        if (swept > 0) {
            log.info("Deleted {} committed compact vote-lock value(s) at or below height {}", swept,
                    tip - ConsensusRecordKeys.RETAINED_HEIGHTS);
        }
    }

    /** ADR-070: the committed height's rebuild and need-full keys are done with. */
    private void finishCompactHeight(long height) {
        CompactRound round = compactRound;
        if (round != null && round.height <= height) {
            endCompactRound(round);
        }
        needFullSent.removeIf(key -> Long.parseLong(key.substring(0, key.indexOf(':'))) <= height);
        needFullAnswered.removeIf(key -> Long.parseLong(key.substring(0, key.indexOf(':'))) <= height);
        // The locked full bytes stay: #137 deletes them with the vote lock and its envelope, in the batch that commits
        // height + RETAINED_HEIGHTS, so a lock is never kept (or exported in a resync sidecar) without its bytes.
    }

    /**
     * Follower side of ADR-068 D3. Steps 1 to 8 are read-only: they change no view, round, lock or pool state, so a
     * non-leader, stale or invalid re-proposal leaves the previous round intact. Step 9 installs the NewView (if it is
     * new), replaces a lower-view round, re-executes the origin block and votes in the target view.
     */
    private void handleRepropose(AppMessage envelope) {
        // 1. Bounded canonical decode (D11: P + W; at the cutover's legacy height P + R(n) + 64, D7).
        long bodyLimit = reproposeMaxBytes(ledger.tipHeight() + 1);
        if (envelope.getBody() == null || envelope.getBody().length == 0
                || envelope.getBody().length > bodyLimit) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Re-proposal exceeds its byte budget ({} > {}) — rejecting",
                    envelope.getBody() == null ? 0 : envelope.getBody().length, bodyLimit);
            return;
        }
        CertifiedConsensusCodec.Repropose reproposal = CertifiedConsensusCodec.decodeRepropose(
                envelope.getBody(), bodyLimit, proposalMaxBytes);
        AppBlock block = reproposal.block();
        long targetView = reproposal.targetView();
        if (!validBlockProfile(block, "Re-proposal", true)) {
            return;
        }
        long height = ledger.tipHeight() + 1;
        if (block.height() < height) {
            return; // already finalized
        }
        if (block.height() != height) {
            deferProposal(envelope, block, "ahead of local tip (expected " + height + ")");
            return;
        }
        if (!votingHealthy()) {
            deferProposal(envelope, block, "external observation source is unhealthy");
            return;
        }
        // 2. The sender leads the target view, which is current or ahead within the lead.
        if (!HexUtil.encodeHexString(envelope.getSender()).equalsIgnoreCase(leaderFor(height, targetView))
                || targetView < currentView || targetView > currentView + maxFutureViewLead) {
            log.warn("Re-proposal at height {} for view {} is not from that view's leader or not within the view "
                    + "lead — rejecting", height, targetView);
            return;
        }
        // 3. A valid NewView for exactly (height, context, target view), with no finality and a prepared QC. It is
        // not installed yet.
        CertifiedConsensusCodec.NewViewCertificate certificate;
        CertifiedConsensusCodec.QuorumCertificate prepared;
        try {
            certificate = CertifiedConsensusCodec.decodeNewView(reproposal.justification());
            prepared = certificate.height() == height && certificate.targetView() == targetView
                    && validateNewViewEvidence(certificate) && highestFinality(certificate) == null
                    ? highestPrepared(certificate) : null;
        } catch (RuntimeException malformedOrConflicting) {
            prepared = null;
            certificate = null;
        }
        if (prepared == null) {
            log.warn("Re-proposal at height {} view {} carries no valid NewView with a prepared certificate "
                    + "— rejecting", height, targetView);
            return;
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        // 4. An echo of the round already held.
        if (pendingRound != null && pendingRound.block.height() == height && pendingRound.view == targetView
                && Arrays.equals(pendingRound.blockHash, blockHash)) {
            return;
        }
        // 5. The exact bytes the prepared QC certifies.
        if (!Arrays.equals(blockHash, prepared.blockHash())
                || !Arrays.equals(AppBlockCodec.valueHash(block), prepared.valueHash())) {
            log.warn("Re-proposal at height {} view {} is not the block its prepared certificate names "
                    + "— rejecting", height, targetView);
            return;
        }
        // 6. Linkage, roots, context and messages, as for any proposal.
        AppBlock parent = tipBlock();
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())
                || block.timestamp() < timestampOf(parent)
                || !Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))
                || !Arrays.equals(block.consensusContextDigest(), consensusContextProvider.apply(height))) {
            log.warn("Re-proposal at height {} does not extend the local tip under this height's context "
                    + "— rejecting", height);
            return;
        }
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            // No wall-clock expiry check: the value keeps its origin timestamp, and E1 (validBlockProfile) judged
            // every envelope against it.
            if (!validFinalizedMessageProfile(message) || !message.hasValidMessageId()
                    || !verifyMemberSignature(message, height, signed.contains(message))
                    || !authorizedResultMessage(message)) {
                log.warn("Re-proposal contains an invalid message at height {} — rejecting block", height);
                return;
            }
        }
        if (!verifySenderSeqs(block, "Re-proposal")) {
            return;
        }
        // 7. The origin header is legitimate: its own view's leader and evidence, a member at this height.
        if (!validHistoricalJustification(block)
                || !group.containsAt(HexUtil.encodeHexString(block.proposer()), height)) {
            log.warn("Re-proposal at height {} carries an illegitimate origin header (view {}) — rejecting",
                    height, block.view());
            return;
        }
        // 8. L1 reference and observations, under the exact-value rules (no forward skew or expiry; UNKNOWN is
        // accepted on the strength of the prepared QC, AHEAD defers, MISMATCH rejects).
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Re-proposal");
        if (executionContext == null) {
            return;
        }
        L1RefVerdict l1 = recoveredValueL1Verdict(block, parent, executionContext);
        if (l1 == L1RefVerdict.AHEAD) {
            deferAheadOfL1(envelope, block, "L1 evidence");
            return;
        }
        if (l1 == L1RefVerdict.MISMATCH) {
            deferredProposals.remove(envelope.getMessageIdHex());
            log.warn("Re-proposal at height {} contradicts this member's L1 view — rejecting", height);
            return;
        }
        Optional<AppLedgerStore.PrepareVoteLock> lock = ledger.prepareVoteLock(height);
        if (lock.isPresent() && (lock.get().view() > targetView || lock.get().view() == targetView
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            splitVotesObserved.incrementAndGet();
            log.warn("Refusing prepare at height {} view {} due to durable lock at view {}",
                    height, targetView, lock.get().view());
            return;
        }
        // 9. Only now: install the NewView, replace a lower-view round, re-execute and vote in the target view. A
        // failure from here leaves the member in the new view with no round, as a standalone NewView would.
        if (targetView > currentView) {
            installNewView(certificate, reproposal.justification());
        }
        if (pendingRound != null) {
            discardRound();
        }
        AppliedBlock applied;
        try {
            // ADR-067 D8 as on a fresh proposal: the serial recheck, the trip and keep.
            applied = recheckParallelMismatch(applyBlock(executionBlock, executionContext), executionBlock,
                    executionContext, block.stateRoot());
        } catch (RuntimeException failure) {
            TopicRefusedException refused = TopicRefusedException.causeOf(failure).orElseThrow(() -> failure);
            log.warn("Re-proposal at height {} carries a refused topic message ({}) — rejecting",
                    height, refused.refusal());
            return;
        }
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            try (applied) {
                log.warn("Re-proposal state-root mismatch at height {} (local {} vs proposed {}) — rejecting",
                        height, HexUtil.encodeHexString(applied.block.stateRoot()),
                        HexUtil.encodeHexString(block.stateRoot()));
            }
            return;
        }
        if (!votingHealthy()) {
            applied.close();
            deferProposal(envelope, block, "external observation source became unhealthy");
            return;
        }
        PendingRound round = publishPendingRound(block, blockHash, applied, targetView);
        try {
            blockInFlightHook.accept(block);
            ledger.putVoteLockWithEnvelope(height, round.view, blockHash, ConsensusCodec.encodeEnvelope(envelope));
            round.prepares.put(signer.publicKeyHex(),
                    signer.sign(certifiedVoteDigest(CertifiedConsensusCodec.Phase.PREPARE, round)));
            broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
            log.info("Prepared re-proposed app block: height={}, view={}, origin view={}, hash={}", height,
                    targetView, block.view(), HexUtil.encodeHexString(blockHash));
            maybePrepare();
        } catch (Throwable failure) {
            if (pendingRound == round) {
                failure = discardRoundAfterFailure(failure);
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Failed to handle app-chain re-proposal", failure);
        }
    }

    private boolean votingHealthy() {
        try {
            return votingHealth.getAsBoolean();
        } catch (Throwable failure) {
            log.warn("Voting health check failed closed (errorType={})",
                    callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return false;
        }
    }

    /**
     * Re-gossip the locked original proposal while it remains valid. Once it
     * expires, quorum timeouts move the height through certified view change.
     */
    private long lastRegossipAt;

    private void regossipLockedProposal(long height, byte[] lockedHash) {
        if (System.currentTimeMillis() - lastRegossipAt < currentRoundTimeoutMs()) {
            return;
        }
        lastRegossipAt = System.currentTimeMillis();
        Optional<byte[]> stored = ledger.voteLockEnvelope(height);
        if (stored.isEmpty()) {
            return; // pre-008.2 lock — nothing to re-gossip (legacy restart artifact)
        }
        AppMessage envelope;
        try {
            envelope = ConsensusCodec.decodeEnvelope(stored.get());
        } catch (RuntimeException undecodable) {
            // Skip the re-gossip but keep the lock; the caller's timeout check still runs, so the view can advance.
            if (undecodableLockLogged != height) {
                undecodableLockLogged = height;
                log.warn("The vote-locked proposal at height {} cannot be decoded; it is not re-gossiped", height);
            }
            return;
        }
        if (envelope.isExpired(System.currentTimeMillis() / 1000)) {
            log.warn("Locked proposal at height {} has expired — partial round cannot be "
                    + "re-gossiped (see the rotation runbook)", height);
            return;
        }
        Consumer<AppMessage> relay = envelopeRelay;
        if (relay != null) {
            relay.accept(envelope);
        }
        // Rebuild the pending round; proposal handling re-broadcasts our
        // domain-separated prepare after restoring the persisted lock.
        doHandleConsensusMessage(envelope);
        log.info("Re-gossiped locked proposal at height {} (partial-round recovery)", height);
    }

    private volatile Consumer<AppMessage> envelopeRelay;

    void setEnvelopeRelay(Consumer<AppMessage> relay) {
        this.envelopeRelay = relay;
    }

    /** Chain-governed membership handler (ADR 008.3); null = static mode. */
    private volatile GovernedMembership governance;

    void setGovernance(GovernedMembership governance) {
        this.governance = governance;
    }

    /** Deterministic governance processing, atomic with the block commit. */
    private List<GovernedMembership.MetaWrite> governanceWrites(AppBlock block) {
        GovernedMembership current = governance;
        if (current == null) {
            return List.of();
        }
        GovernedMembership.Result result = current.processBlock(block);
        for (GovernedMembership.EpochEffect effect : result.effects()) {
            log.info("Governed membership epoch: from height {}, {} member(s), threshold {}",
                    effect.fromHeight(), effect.members().size(), effect.threshold());
        }
        return result.writes();
    }

    private void broadcastTimeout(long height, long targetView) {
        if (targetView > currentView + maxFutureViewLead || !group.containsAt(signer.publicKeyHex(), height)) {
            return; // a scheduled joiner signs no timeout, nor counts one of its own, before its epoch starts
        }
        Map<String, CertifiedConsensusCodec.SignedTimeout> collected =
                timeoutVotes.computeIfAbsent(targetView, ignored -> new LinkedHashMap<>());
        CertifiedConsensusCodec.SignedTimeout own = collected.get(signer.publicKeyHex());
        if (own != null) {
            // Until the view installs, re-send the same signed vote in a fresh envelope every round timeout:
            // a peer that was away when it was first sent (its envelope since expired) still learns of it.
            // Receivers keep one vote per member and target view, so a repeat never counts twice.
            long now = System.currentTimeMillis();
            if (now - ownTimeoutSentAt >= currentRoundTimeoutMs()) {
                ownTimeoutSentAt = now;
                broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(own.timeout()));
                // If the collected votes already form a quorum, an earlier install of this view failed (its write
                // did not persist). Retry it here: no further vote may arrive when this member's own vote completed
                // the quorum.
                maybeInstallNewView(height, targetView);
                // Also re-send the installed view's NewView. A member still in a view far behind drops this
                // timeout beyond its future-view lead and, with no work of its own, sends no stale timeout that
                // would draw the NewView in reply. The NewView itself may move it past the lead.
                resendInstalledNewView();
            }
            return;
        }
        CertifiedConsensusCodec.Timeout durable = durableOwnTimeout(height, targetView);
        if (durable != null) {
            // Signed before a restart or a resync: send those exact bytes again; never sign a second timeout for
            // this height and target view.
            collected.put(signer.publicKeyHex(),
                    new CertifiedConsensusCodec.SignedTimeout(signer.publicKey(), durable));
            broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(durable));
            ownTimeoutSentAt = System.currentTimeMillis();
            maybeInstallNewView(height, targetView);
            return;
        }
        byte[] prepared = highestPreparedEvidence(height);
        byte[] context = consensusContextProvider.apply(height);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(
                height, targetView, context, prepared, new byte[0]);
        CertifiedConsensusCodec.Timeout timeout = new CertifiedConsensusCodec.Timeout(
                height, targetView, context, prepared, new byte[0], signer.sign(digest));
        CertifiedConsensusCodec.SignedTimeout signed =
                new CertifiedConsensusCodec.SignedTimeout(signer.publicKey(), timeout);
        // Durable first: the commit gate reads these records, so the in-memory vote must never exist without them.
        // The high-water mark of this member's timeout targets at this height is written in the same batch.
        Map<String, byte[]> records = new LinkedHashMap<>();
        records.put(timeoutKey(height, targetView), CertifiedConsensusCodec.encodeTimeout(timeout));
        if (targetView > timeoutHighWater(height)) {
            records.put(timeoutHighWaterKey(height), ByteBuffer.allocate(Long.BYTES).putLong(targetView).array());
        }
        ledger.metaPutBytesAllSync(records);
        collected.put(signer.publicKeyHex(), signed);
        broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT,
                CertifiedConsensusCodec.encodeTimeout(timeout));
        ownTimeoutSentAt = System.currentTimeMillis();
        maybeInstallNewView(height, targetView);
    }

    /** This member's durable signed timeout for {@code (height, targetView)}, or null when it has none. */
    private CertifiedConsensusCodec.Timeout durableOwnTimeout(long height, long targetView) {
        byte[] stored = ledger.metaBytes(timeoutKey(height, targetView));
        if (stored == null) {
            return null;
        }
        try {
            CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(stored);
            // Signed under another consensus context (membership at this height changed since): peers would
            // reject it, so a fresh one is signed.
            return timeout.height() == height && timeout.targetView() == targetView
                    && Arrays.equals(timeout.contextDigest(), consensusContextProvider.apply(height)) ? timeout : null;
        } catch (RuntimeException undecodable) {
            return null; // only a record that is not one; a valid one is never replaced
        }
    }

    private byte[] highestPreparedEvidence(long height) {
        if (pendingRound != null && pendingRound.block.height() == height
                && pendingRound.preparedQc != null) {
            return CertifiedConsensusCodec.encodeQc(pendingRound.preparedQc);
        }
        byte[] retained = ledger.metaBytes(ConsensusRecordKeys.highestPrepared(height));
        if (retained == null) {
            return new byte[0];
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(retained);
        if (qc.phase() != CertifiedConsensusCodec.Phase.PREPARE
                || qc.height() != height
                || !Arrays.equals(qc.contextDigest(),
                consensusContextProvider.apply(height))
                || !verifyQc(qc)) {
            throw new IllegalStateException("Invalid persisted prepared certificate");
        }
        return retained;
    }

    private void handleTimeout(AppMessage envelope) {
        CertifiedConsensusCodec.Timeout timeout =
                CertifiedConsensusCodec.decodeTimeout(envelope.getBody());
        long expectedHeight = ledger.tipHeight() + 1;
        if (timeout.height() <= ledger.tipHeight()) {
            respondWithKnownFinality(envelope, timeout);
            return;
        }
        if (timeout.height() != expectedHeight
                || timeout.targetView() > currentView + maxFutureViewLead
                || !Arrays.equals(timeout.contextDigest(),
                consensusContextProvider.apply(expectedHeight))) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                timeout.finalityCertificate());
        if (!group.containsAt(voter, timeout.height())
                || !AppMessageSigner.verify(timeout.signature(), digest, envelope.getSender())
                || !validReferencedPreparedQc(timeout)
                || !validReferencedFinality(timeout)) {
            return;
        }
        if (timeout.targetView() <= currentView) {
            // The sender has not installed a view this member already has. Members stop re-sending their timeouts
            // once their view installs, so without a reply it could stay behind for good.
            resendInstalledNewView();
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate finality = referencedFinality(timeout);
        if (finality != null && adoptFinality(finality)) {
            return;
        }
        timeoutVotes.computeIfAbsent(timeout.targetView(), ignored -> new LinkedHashMap<>())
                .putIfAbsent(voter,
                        new CertifiedConsensusCodec.SignedTimeout(envelope.getSender(), timeout));
        maybeInstallNewView(timeout.height(), timeout.targetView());
    }

    /** Re-broadcast the installed view's NewView certificate in a fresh envelope, at most once per round timeout. */
    private void resendInstalledNewView() {
        if (currentJustification.length == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - newViewResentAt < currentRoundTimeoutMs()) {
            return;
        }
        newViewResentAt = now;
        broadcast.apply(ConsensusCodec.TOPIC_NEW_VIEW, currentJustification.clone());
    }

    private void respondWithKnownFinality(AppMessage envelope,
                                          CertifiedConsensusCodec.Timeout timeout) {
        if (!group.containsAt(signer.publicKeyHex(), timeout.height())) {
            return; // only a member at that height can answer for its finality
        }
        AppBlock block = ledger.block(timeout.height()).orElse(null);
        if (block == null || !block.cert().supportedScheme()) {
            return;
        }
        // ADR-068 D6: compare with the view the stored certificate was signed in, not the origin header view.
        long certifiedView = block.cert().certifyingView(block.view());
        if (timeout.targetView() <= certifiedView
                || timeout.targetView() > certifiedView + maxFutureViewLead
                || !Arrays.equals(timeout.contextDigest(), block.consensusContextDigest())) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                timeout.finalityCertificate());
        if (!group.containsAt(voter, timeout.height())
                || !AppMessageSigner.verify(timeout.signature(), digest, envelope.getSender())
                || !validReferencedPreparedQc(timeout)
                || !validReferencedFinality(timeout)) {
            return;
        }
        String responseKey = timeout.height() + ":" + timeout.targetView();
        if (!finalityResponses.add(responseKey)) {
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate finality = finalityQc(block);
        byte[] encodedFinality = CertifiedConsensusCodec.encodeQc(finality);
        byte[] responseDigest = CertifiedConsensusCodec.timeoutSigningDigest(
                timeout.height(), timeout.targetView(), block.consensusContextDigest(),
                new byte[0], encodedFinality);
        CertifiedConsensusCodec.Timeout response = new CertifiedConsensusCodec.Timeout(
                timeout.height(), timeout.targetView(), block.consensusContextDigest(),
                new byte[0], encodedFinality, signer.sign(responseDigest));
        broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT,
                CertifiedConsensusCodec.encodeTimeout(response));
    }

    private boolean validReferencedPreparedQc(CertifiedConsensusCodec.Timeout timeout) {
        if (timeout.preparedQc().length == 0) {
            return true;
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(timeout.preparedQc());
        return qc.phase() == CertifiedConsensusCodec.Phase.PREPARE
                && qc.height() == timeout.height()
                && qc.view() < timeout.targetView()
                && Arrays.equals(qc.contextDigest(), timeout.contextDigest())
                && verifyQc(qc);
    }

    private boolean validReferencedFinality(CertifiedConsensusCodec.Timeout timeout) {
        CertifiedConsensusCodec.QuorumCertificate qc = referencedFinality(timeout);
        return qc == null || qc.phase() == CertifiedConsensusCodec.Phase.COMMIT
                && qc.height() == timeout.height()
                && qc.view() < timeout.targetView()
                && Arrays.equals(qc.contextDigest(), timeout.contextDigest())
                && verifyQc(qc);
    }

    private CertifiedConsensusCodec.QuorumCertificate referencedFinality(
            CertifiedConsensusCodec.Timeout timeout) {
        return timeout.finalityCertificate().length == 0 ? null
                : CertifiedConsensusCodec.decodeQc(timeout.finalityCertificate());
    }

    /** The commit QC a finalized block's certificate represents, at its certifying view (ADR-068 D6). */
    private CertifiedConsensusCodec.QuorumCertificate finalityQc(AppBlock block) {
        return new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.COMMIT, block.height(), block.cert().certifyingView(block.view()),
                block.consensusContextDigest(), AppBlockCodec.blockHash(block),
                AppBlockCodec.valueHash(block), block.cert().signatures());
    }

    /**
     * Finalize the pending round or the stored prepared value with a finality QC. The match is on (height, block hash,
     * value hash), not on the view: a QC from another view for the same block is the same finality (ADR-068 D6). The
     * certificate's scheme comes from the QC: scheme 0 at the header view, scheme 1 with the QC's view otherwise.
     */
    private boolean adoptFinality(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        if (round != null && qc.height() == round.block.height()
                && Arrays.equals(qc.contextDigest(), round.block.consensusContextDigest())
                && Arrays.equals(qc.blockHash(), round.blockHash)
                && Arrays.equals(qc.valueHash(), AppBlockCodec.valueHash(round.block))) {
            if (qc.view() < round.block.view()) {
                return false;
            }
            commitRound(FinalityCert.of(round.block.view(), qc.view(), qc.signatures()));
            return true;
        }
        byte[] encoded = ledger.metaBytes(ConsensusRecordKeys.preparedValue(qc.height()));
        if (encoded == null) {
            return false;
        }
        AppBlock prepared = AppBlockCodec.deserializeCanonical(encoded, proposalMaxBytes);
        if (!Arrays.equals(AppBlockCodec.blockHash(prepared), qc.blockHash())
                || !Arrays.equals(AppBlockCodec.valueHash(prepared), qc.valueHash())
                || qc.view() < prepared.view()) {
            return false;
        }
        return applyCertifiedBlock(prepared.withCert(
                FinalityCert.of(prepared.view(), qc.view(), qc.signatures())));
    }

    private void maybeInstallNewView(long height, long targetView) {
        Map<String, CertifiedConsensusCodec.SignedTimeout> collected =
                timeoutVotes.getOrDefault(targetView, Map.of());
        if (collected.size() < group.thresholdAt(height)) {
            return;
        }
        CertifiedConsensusCodec.NewViewCertificate certificate =
                new CertifiedConsensusCodec.NewViewCertificate(height, targetView,
                        consensusContextProvider.apply(height),
                        new ArrayList<>(collected.values()));
        byte[] encoded = CertifiedConsensusCodec.encodeNewView(certificate);
        broadcast.apply(ConsensusCodec.TOPIC_NEW_VIEW, encoded);
        CertifiedConsensusCodec.QuorumCertificate finality = highestFinality(certificate);
        if (finality != null) {
            adoptFinality(finality);
            return;
        }
        installNewView(certificate, encoded);
    }

    private void handleNewView(AppMessage envelope) {
        CertifiedConsensusCodec.NewViewCertificate certificate =
                CertifiedConsensusCodec.decodeNewView(envelope.getBody());
        // A full NewView quorum certificate may advance this member past the future-view lead limit: a member that
        // fell behind by more than the lead can only catch up this way. The limit still bounds single timeout votes
        // and proposals, which no quorum vouches for.
        if (certificate.height() == ledger.tipHeight() + 1 && certificate.targetView() >= currentView
                && validateNewViewEvidence(certificate)) {
            CertifiedConsensusCodec.QuorumCertificate finality = highestFinality(certificate);
            if (finality != null) {
                adoptFinality(finality);
                return;
            }
            installNewView(certificate, envelope.getBody());
        }
    }

    private boolean validateNewView(CertifiedConsensusCodec.NewViewCertificate certificate) {
        if (certificate.height() != ledger.tipHeight() + 1
                || certificate.targetView() < currentView
                || certificate.targetView() > currentView + maxFutureViewLead) {
            return false;
        }
        return validateNewViewEvidence(certificate);
    }

    private boolean validateNewViewEvidence(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        if (certificate.timeouts().size() < group.thresholdAt(certificate.height())
                || !Arrays.equals(certificate.contextDigest(),
                consensusContextProvider.apply(certificate.height()))) {
            return false;
        }
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            CertifiedConsensusCodec.Timeout timeout = signed.timeout();
            String key = HexUtil.encodeHexString(signed.signer()).toLowerCase(Locale.ROOT);
            byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                    timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                    timeout.finalityCertificate());
            if (!group.containsAt(key, certificate.height())
                    || timeout.height() != certificate.height()
                    || timeout.targetView() != certificate.targetView()
                    || !Arrays.equals(timeout.contextDigest(), certificate.contextDigest())
                    || !AppMessageSigner.verify(timeout.signature(), digest, signed.signer())
                    || !validReferencedPreparedQc(timeout)
                    || !validReferencedFinality(timeout)) {
                return false;
            }
        }
        return highestFinality(certificate) != null
                || highestPrepared(certificate) != null
                || certificate.timeouts().stream().allMatch(timeout ->
                timeout.timeout().preparedQc().length == 0
                        && timeout.timeout().finalityCertificate().length == 0);
    }

    /**
     * ADR-073 D5: a historical block (catch-up, or a re-proposal's origin header) is judged by its evidence, never by
     * the leader rule, in every mode: a view-0 block has no justification, and a block above view 0 carries a valid
     * NewView for exactly its height, view and context. Its certificate (or prepared QC) is the legitimacy proof, and
     * both callers also require the proposer to be a member at the height.
     */
    private boolean validHistoricalJustification(AppBlock block) {
        if (block.view() == 0) {
            return block.justification().length == 0;
        }
        if (block.justification().length == 0) {
            return false;
        }
        try {
            CertifiedConsensusCodec.NewViewCertificate certificate =
                    CertifiedConsensusCodec.decodeNewView(block.justification());
            if (certificate.height() != block.height()
                    || certificate.targetView() != block.view()
                    || !Arrays.equals(certificate.contextDigest(),
                    block.consensusContextDigest())
                    || !validateNewViewEvidence(certificate)
                    || highestFinality(certificate) != null) {
                return false;
            }
            CertifiedConsensusCodec.QuorumCertificate highest = highestPrepared(certificate);
            return highest == null
                    || Arrays.equals(highest.valueHash(), AppBlockCodec.valueHash(block));
        } catch (RuntimeException malformedOrConflicting) {
            return false;
        }
    }

    /**
     * Whether a {@code propose} at view &gt; 0 carries a valid NewView for its own height and view that admits a fresh
     * value: no finality reference and no prepared QC (ADR-068 D3).
     */
    private boolean freshValueAdmitted(AppBlock block) {
        CertifiedConsensusCodec.NewViewCertificate certificate;
        try {
            certificate = CertifiedConsensusCodec.decodeNewView(block.justification());
            return certificate.height() == block.height()
                    && certificate.targetView() == block.view()
                    && validateNewView(certificate)
                    && highestFinality(certificate) == null
                    && highestPrepared(certificate) == null;
        } catch (RuntimeException malformedOrConflicting) {
            return false;
        }
    }

    /** The chain generation id every topic statement binds (ADR app-layer/039 D7), lowercase hex. */
    private String generationId() {
        return HexUtil.encodeHexString(stateBackend.identity().digest());
    }

    /**
     * The topic registry runs on governed-membership chains (ADR app-layer/039 D1, OQ11): they can enable
     * topics at genesis (YAML seed) or later by governance. Static chains cannot enable topics.
     */
    private TopicRegistryKernel topicKernel(AppChainConsensusProfile profile) {
        TopicRegistryKernel kernel = TopicRegistryKernel.forChain(config.chainId(), config.pluginSettings(),
                this::generationId, group, profile.maxMessageBytes(),
                maxBlockMessages);
        Optional<TopicWire.Settings> seed = TopicChainSettings.genesisSeed(config.pluginSettings());
        if (kernel != null && seed.isPresent() && ledger.tipHeight() >= 1) {
            // D1: the YAML seed is read only while applying block 1; compare it with what block 1 wrote.
            Optional<TopicWire.Settings> genesis = ledger.stateGet(TopicKeys.config())
                    .map(TopicWireCodec::decodeConfig)
                    .flatMap(current -> current.revision() == 1 ? Optional.of(current)
                            : ledger.stateGet(TopicKeys.history(TopicKeys.CONFIG_HISTORY_NAME, 1))
                                    .map(TopicWireCodec::decodeConfig))
                    .map(TopicWire.Config::settings);
            if (!genesis.equals(seed)) {
                log.warn("App-chain '{}': the topics seed in YAML differs from the chain's genesis topic "
                        + "configuration; it is ignored after block 1 (ADR app-layer/039 D1)", config.chainId());
            }
        }
        return kernel;
    }

    /** The committed tip, which is the parent of the next block; null before height 1. */
    private AppBlock tipBlock() {
        long tip = ledger.tipHeight();
        if (tip == 0) {
            return null;
        }
        return ledger.block(tip).orElseThrow(() ->
                new IllegalStateException("Committed app-chain tip block is unavailable at height " + tip));
    }

    /**
     * {@link #PROPOSER_MAX_MESSAGES_SETTING}: unset, {@code block.max-messages} (no node-local cap: on a WAN, larger
     * blocks spread each consensus round trip over more messages); set, 1..{@code block.max-messages}, refused above it.
     */
    static int proposerMaxMessages(Map<String, String> settings, int blockMaxMessages) {
        String configured = settings.get(PROPOSER_MAX_MESSAGES_SETTING);
        if (configured == null || configured.isBlank()) {
            return blockMaxMessages;
        }
        long value;
        try {
            value = Long.parseLong(configured.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException(PROPOSER_MAX_MESSAGES_SETTING + " must be a whole number: "
                    + configured);
        }
        if (value < 1 || value > blockMaxMessages) {
            throw new IllegalArgumentException(PROPOSER_MAX_MESSAGES_SETTING + " must be 1.." + blockMaxMessages
                    + " (block.max-messages): " + configured);
        }
        return (int) value;
    }

    /** The messages this node selects as proposer for one block ({@link #PROPOSER_MAX_MESSAGES_SETTING}). */
    int proposerMaxMessages() {
        return proposerMaxMessages;
    }

    /** Tests only: every fresh proposal this node leads takes the full fallback (D2). */
    void forceFullFallbackForTesting(boolean full) {
        this.fullFallbackForTesting = full;
    }

    /** ADR-070 D8: {@code block.compact.gossip-wait-percent}, 0 to 100 of the round timeout (default 25). */
    static int parseGossipWaitPercent(AppChainConfig config) {
        String value = config.pluginSettings().get(GOSSIP_WAIT_PERCENT_SETTING);
        if (value == null || value.isBlank()) {
            return DEFAULT_GOSSIP_WAIT_PERCENT;
        }
        int percent = Integer.parseInt(value.trim());
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException(GOSSIP_WAIT_PERCENT_SETTING + " must be 0..100");
        }
        return percent;
    }

    private static boolean parseBooleanSetting(AppChainConfig config, String key, boolean defaultValue) {
        String value = config.pluginSettings().get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    /** D12 parent timestamp: genesis (no parent) is 0. */
    private static long timestampOf(AppBlock parent) {
        return parent != null ? parent.timestamp() : 0L;
    }

    void setWallClock(LongSupplier wallClock) {
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
    }

    private CertifiedConsensusCodec.QuorumCertificate highestPrepared(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        CertifiedConsensusCodec.QuorumCertificate selected = null;
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            if (signed.timeout().preparedQc().length == 0) continue;
            CertifiedConsensusCodec.QuorumCertificate candidate =
                    CertifiedConsensusCodec.decodeQc(signed.timeout().preparedQc());
            if (selected == null || candidate.view() > selected.view()) {
                selected = candidate;
            } else if (candidate.view() == selected.view()
                    && (!Arrays.equals(candidate.blockHash(), selected.blockHash())
                    || !Arrays.equals(candidate.valueHash(), selected.valueHash()))) {
                throw new IllegalStateException("CONFLICTING_PREPARED_CERTIFICATES");
            }
        }
        return selected;
    }

    private CertifiedConsensusCodec.QuorumCertificate highestFinality(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        CertifiedConsensusCodec.QuorumCertificate selected = null;
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            CertifiedConsensusCodec.QuorumCertificate candidate =
                    referencedFinality(signed.timeout());
            if (candidate == null) {
                continue;
            }
            if (selected == null) {
                selected = candidate;
            } else if (!Arrays.equals(candidate.blockHash(), selected.blockHash())
                    || !Arrays.equals(candidate.valueHash(), selected.valueHash())) {
                throw new IllegalStateException("CONFLICTING_FINALITY_CERTIFICATES");
            }
        }
        return selected;
    }

    private void installNewView(CertifiedConsensusCodec.NewViewCertificate certificate,
                                byte[] encoded) {
        if (certificate.targetView() <= currentView) {
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate highest = highestPrepared(certificate);
        // Durable first: if the write fails, this member keeps its old view and round, and retries on the next
        // timeout or NewView. It never runs in a view that a restart would not restore.
        ledger.metaPutAllSync(Map.of("consensus_current_height", certificate.height(),
                        "consensus_current_view", certificate.targetView()),
                Map.of("consensus_current_justification", encoded));
        PendingRound failedRound = pendingRound;
        discardRound();
        CompactRound rebuilding = compactRound;
        if (rebuilding != null && rebuilding.view < certificate.targetView()) {
            endCompactRound(rebuilding); // ADR-070 I6: its view ended without it; no vote on it
        }
        currentView = certificate.targetView();
        currentJustification = encoded.clone();
        heightStartedAt = System.currentTimeMillis();
        log.info("Installed certified app-chain view {} at height {}; leader={}",
                currentView, certificate.height(), leaderFor(certificate.height(), currentView));
        // ADR-067 D8 (proposer): after the view is installed and persisted, so the check never delays it.
        recheckOwnParallelProposal(failedRound);
    }

    private long currentRoundTimeoutMs() {
        int exponent = Math.toIntExact(Math.min(currentView, timeoutMaxExponent));
        long multiplier = 1L << exponent;
        return roundTimeoutMs > Long.MAX_VALUE / multiplier
                ? Long.MAX_VALUE : roundTimeoutMs * multiplier;
    }

    private String leaderFor(long height, long view) {
        return leaderFor(height, view, tipParent());
    }

    /** A parent block's hash and the proposer recorded in its header (lowercase hex). */
    private record ParentHeader(byte[] hash, String proposerHex) {
    }

    /** The committed tip as the parent of the open height; null before height 1. */
    private ParentHeader tipParent() {
        if (ledger.tipHeight() == 0) {
            return null;
        }
        ParentHeader cached = tipParentCache;
        if (cached != null && Arrays.equals(cached.hash(), ledger.tipHash())) {
            return cached;
        }
        AppBlock tip = tipBlock();
        ParentHeader fresh = new ParentHeader(AppBlockCodec.blockHash(tip),
                HexUtil.encodeHexString(tip.proposer()).toLowerCase(Locale.ROOT));
        tipParentCache = fresh;
        return fresh;
    }

    private List<String> sortedMembersAt(long height) {
        return group.membersAt(height).stream().sorted().toList();
    }

    /**
     * The leader of {@code (height, view)}, whose parent is {@code parent} (null at height 1). The fixed mode uses the
     * sticky view (ADR-073): the parent's recorded proposer, F and the hand-back lattice. The rotating mode seeds its
     * view-0 leader with the consensus context and the parent's block hash. The #155 hold asks it for the child of a
     * block that has not committed here yet.
     */
    private String leaderFor(long height, long view, ParentHeader parent) {
        List<String> members = sortedMembersAt(height);
        if (fixedMode) {
            return FixedLeaderRule.leader(members, fixedProposerHex, parent == null ? null : parent.proposerHex(),
                    height, view, handBackInterval);
        }
        byte[] context = consensusContextProvider.apply(height);
        byte[] parentHash = parent == null ? AppBlock.GENESIS_PREV_HASH : parent.hash();
        ByteBuffer seed = ByteBuffer.allocate(context.length + parentHash.length);
        seed.put(context).put(parentHash);
        byte[] digest = Blake2bUtil.blake2bHash256(seed.array());
        int initial = Math.floorMod(ByteBuffer.wrap(digest).getLong(), members.size());
        int viewOffset = (int) (view % members.size());
        return members.get((initial + viewOffset) % members.size());
    }

    /** Test seam (ADR-073 tests): a smaller hand-back interval K, so a test reaches hand-back heights quickly. */
    void setHandBackIntervalForTesting(long interval) {
        if (interval < 2) {
            throw new IllegalArgumentException("hand-back interval must be at least 2");
        }
        this.handBackInterval = interval;
    }

    private boolean usesCustomSequencerMode() {
        return !"fixed".equals(sequencerMode.id()) && !"rotating".equals(sequencerMode.id());
    }

    /**
     * The #155 hold keeps a proposal for the height after the open one only from the member that leads that height
     * and view. ADR-073 D6: the leader of that height depends on its parent's header, so the proposal is judged
     * against a parent this member holds for the open height whose block hash is the proposal's parent hash: its open
     * round's block, or its open compact round's header. With neither, the fixed mode does not hold it (the envelope
     * is still deferred, and the leader re-gossips its locked proposal); the rotating mode, whose rule needs only the
     * parent hash, judges it with the proposal's own parent hash unless a round (full or compact) on another parent is
     * open. A faulty member can then not push the leader's held proposal out of the bounded hold. Custom sequencer
     * modes at view 0 are judged by their mode only once the height opens, so they are held as before.
     */
    private boolean leadsHeldHeight(AppBlock block) {
        if (block.view() == 0 && usesCustomSequencerMode()) {
            return true;
        }
        ParentHeader parent = heldParent(block.height() - 1, block.prevHash());
        if (parent == null) {
            if (fixedMode || pendingRound != null && pendingRound.block.height() + 1 == block.height()
                    || compactRound != null && compactRound.height + 1 == block.height()) {
                return false;
            }
            parent = new ParentHeader(block.prevHash(), null);
        }
        try {
            return HexUtil.encodeHexString(block.proposer())
                    .equalsIgnoreCase(leaderFor(block.height(), block.view(), parent));
        } catch (RuntimeException unknownMembership) {
            return false;
        }
    }

    /** ADR-073 D6: the header of the block at {@code height} with {@code hash} an open round of this member holds. */
    private ParentHeader heldParent(long height, byte[] hash) {
        PendingRound round = pendingRound;
        if (round != null && round.block.height() == height && Arrays.equals(round.blockHash, hash)) {
            return new ParentHeader(round.blockHash, HexUtil.encodeHexString(round.block.proposer())
                    .toLowerCase(Locale.ROOT));
        }
        CompactRound compact = compactRound;
        if (compact != null && compact.height == height && Arrays.equals(compact.blockHash, hash)) {
            return new ParentHeader(compact.blockHash, compact.proposerHex);
        }
        return null;
    }

    /** Test seam: the ids of the proposals the #155 hold keeps (read on the engine thread). */
    List<String> heldNextHeightProposalIds() {
        try {
            return executor.submit(() -> List.copyOf(nextHeightProposals.keySet())).get(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("The engine did not answer", failure);
        }
    }

    /** Keep a proposal for the height after the open one, to handle it again the moment that height commits. */
    private void holdNextHeightProposal(long height, AppMessage envelope) {
        if (!nextHeightProposals.containsKey(envelope.getMessageIdHex())
                && nextHeightProposals.size() >= MAX_NEXT_HEIGHT_PROPOSALS) {
            nextHeightProposals.remove(nextHeightProposals.keySet().iterator().next());
        }
        nextHeightProposals.put(envelope.getMessageIdHex(), new HeldProposal(height, envelope));
    }

    /**
     * After the tip advances (a committed round or a certified catch-up block), hand held proposals for the new
     * next height back to the event loop, and drop every held entry, including those the tip has passed.
     */
    private void releaseNextHeightProposals() {
        if (nextHeightProposals.isEmpty()) {
            return;
        }
        long next = ledger.tipHeight() + 1;
        List<AppMessage> ready = nextHeightProposals.values().stream()
                .filter(held -> held.height() == next).map(HeldProposal::envelope).toList();
        nextHeightProposals.clear();
        try {
            for (AppMessage envelope : ready) {
                executor.execute(() -> doHandleConsensusMessage(envelope));
            }
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The engine is stopping.
        }
    }

    /**
     * A live deferral: the proposal is handled again in 500 ms. Every retry path goes through here, so a rebuilt
     * compact proposal that was deferred (not rejected) keeps its rebuild for the retry (ADR-070 D4 step 4).
     */
    private void retryProposal(AppMessage envelope) {
        proposalDeferrals++;
        executor.schedule(() -> doHandleConsensusMessage(envelope), 500, TimeUnit.MILLISECONDS);
    }

    /** Bounded retry for proposals we cannot judge yet (tip/clock/l1 not ready). */
    private void deferProposal(AppMessage envelope, AppBlock block, String reason) {
        long waitMs = Math.max(config.blockIntervalMs() * 4, 15_000);
        long firstDeferred = deferredProposals.computeIfAbsent(
                envelope.getMessageIdHex(), id -> System.currentTimeMillis());
        if (System.currentTimeMillis() - firstDeferred < waitMs) {
            log.debug("Proposal at height {} deferred: {}", block.height(), reason);
            retryProposal(envelope);
        } else {
            log.warn("Proposal at height {} still undecidable after {} ms ({}) — dropping",
                    block.height(), waitMs, reason);
            deferredProposals.remove(envelope.getMessageIdHex());
        }
    }

    private void handlePrepare(AppMessage envelope) {
        CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
        if (!acceptCertifiedVote(envelope, vote, CertifiedConsensusCodec.Phase.PREPARE)) {
            if (pendingRound == null) {
                bufferEarlyVote(envelope, vote);
            }
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        pendingRound.prepares.put(voter, vote.signature());
        maybePrepare();
    }

    private void maybePrepare() {
        if (pendingRound == null) {
            return;
        }
        long height = pendingRound.block.height();
        pendingRound.prepares.keySet().removeIf(voter -> !group.containsAt(voter, height));
        if (pendingRound.preparedQc != null
                || pendingRound.prepares.size() < group.thresholdAt(height)) {
            return;
        }
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (Map.Entry<String, byte[]> vote : pendingRound.prepares.entrySet()) {
            signatures.add(new FinalityCert.Signature(
                    HexUtil.decodeHexString(vote.getKey()), vote.getValue()));
        }
        CertifiedConsensusCodec.QuorumCertificate qc = new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, height, pendingRound.view,
                pendingRound.block.consensusContextDigest(), pendingRound.blockHash,
                AppBlockCodec.valueHash(pendingRound.block), signatures);
        recordPrepared(qc);
        broadcast.apply(ConsensusCodec.TOPIC_PREPARED, CertifiedConsensusCodec.encodeQc(qc));
        enterCommit(qc);
    }

    private void handlePrepared(AppMessage envelope) {
        if (pendingRound == null) {
            bufferEarlyPrepared(envelope);
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(envelope.getBody());
        if (!matchesPending(qc) || qc.phase() != CertifiedConsensusCodec.Phase.PREPARE
                || !verifyQc(qc)) {
            return;
        }
        recordPrepared(qc);
        enterCommit(qc);
    }

    /**
     * Persist the prepared certificate and its value in one synchronous batch, then record the certificate in the
     * round. A failed write leaves neither: a certificate whose value is missing could not be re-proposed later.
     */
    private void recordPrepared(CertifiedConsensusCodec.QuorumCertificate qc) {
        ledger.metaPutBytesAllSync(Map.of(
                "consensus_highest_prepared_" + qc.height(), CertifiedConsensusCodec.encodeQc(qc),
                "consensus_prepared_value_" + qc.height(), AppBlockCodec.serialize(pendingRound.block)));
        pendingRound.preparedQc = qc;
        blockPreparedHook.accept(pendingRound.block, pendingRound.view > pendingRound.block.view());
    }

    private void enterCommit(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        if (round == null || round.commits.containsKey(signer.publicKeyHex())) {
            return;
        }
        // ADR-068 D10: the gate binds the round view, not the block's origin view.
        if (timedOutView(round.block.height(), round.view)) {
            // A timeout already signed for this view or a later one may carry no prepared certificate, so a NewView
            // built on it can admit a fresh value. Committing here as well could finalize this value alongside it.
            // The prepared certificate stays recorded; the round still finalizes from the other members' commits.
            log.info("Not signing a commit at height {} view {}: this member has timed out that view",
                    round.block.height(), round.view);
            return;
        }
        byte[] signature = signer.sign(certifiedVoteDigest(
                CertifiedConsensusCodec.Phase.COMMIT, round));
        ledger.metaPutBytesSync("consensus_commit_vote_" + round.block.height()
                + "_" + round.view, round.blockHash);
        round.commits.put(signer.publicKeyHex(), signature);
        broadcastCertifiedVote(CertifiedConsensusCodec.Phase.COMMIT, round);
        maybeFinalize();
    }

    /**
     * Whether this member has durably signed a timeout at {@code height} for any view above {@code view}. A member
     * whose view install was lost restarts in an earlier view, so checking only {@code view + 1} is not enough. The
     * exact {@code view + 1} record also covers timeouts written before the high-water mark existed.
     */
    private boolean timedOutView(long height, long view) {
        return timeoutHighWater(height) > view || ledger.metaBytes(timeoutKey(height, view + 1)) != null;
    }

    private String timeoutKey(long height, long targetView) {
        return "consensus_timeout_" + height + "_" + targetView + "_" + signer.publicKeyHex();
    }

    /** Kept under the {@code consensus_timeout_<height>_} prefix, so a cleanup of that height's timeouts removes it. */
    private String timeoutHighWaterKey(long height) {
        return "consensus_timeout_" + height + "_high_" + signer.publicKeyHex();
    }

    /**
     * Raise the high-water mark to the highest target among this member's own timeout records at the open height.
     * A store written before the mark existed may hold a timeout toward a higher view with no record for
     * {@code view + 1}; the commit gate would miss it. Runs whenever a height becomes open (at construction, and
     * when a commit, a catch-up block or a reconciled height opens the next one), before this member votes there.
     */
    private void restoreTimeoutHighWater(long height) {
        long highest = highestOwnTimeoutTarget(ledger, height, signer.publicKeyHex(), TIMEOUT_SCAN_PAGE_SIZE);
        if (highest > timeoutHighWater(height)) {
            ledger.metaPutBytesSync(timeoutHighWaterKey(height),
                    ByteBuffer.allocate(Long.BYTES).putLong(highest).array());
            log.info("Restored the timeout high-water mark at height {} to view {}", height, highest);
        }
    }

    /**
     * The highest target among {@code signerHex}'s timeout records at {@code height}, 0 when none. The records are
     * scanned a page at a time, so no number of them at one open height can fail a restart.
     */
    static long highestOwnTimeoutTarget(AppLedgerStore ledger, long height, String signerHex, int pageSize) {
        String prefix = "consensus_timeout_" + height + "_";
        String suffix = "_" + signerHex;
        long highest = 0;
        String after = null;
        Map<String, byte[]> page;
        do {
            page = ledger.metaEntriesAfter(prefix, after, pageSize);
            for (String key : page.keySet()) {
                after = key;
                if (!key.endsWith(suffix)) {
                    continue;
                }
                String target = key.substring(prefix.length(), key.length() - suffix.length());
                if (!target.isEmpty() && target.chars().allMatch(Character::isDigit)) {
                    try {
                        highest = Math.max(highest, Long.parseLong(target));
                    } catch (NumberFormatException outOfRange) {
                        // Above Long.MAX_VALUE: not a view this member could have timed out toward.
                    }
                }
            }
        } while (page.size() == pageSize);
        return highest;
    }

    /** The highest view this member has durably timed out toward at {@code height}; 0 when none. */
    private long timeoutHighWater(long height) {
        byte[] stored = ledger.metaBytes(timeoutHighWaterKey(height));
        if (stored == null) {
            return 0;
        }
        if (stored.length != Long.BYTES) {
            throw new IllegalStateException("Invalid persisted timeout high-water mark at height " + height);
        }
        return ByteBuffer.wrap(stored).getLong();
    }

    private void handleCommit(AppMessage envelope) {
        CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
        if (pendingRound == null) {
            bufferEarlyVote(envelope, vote);
            return;
        }
        if (!acceptCertifiedVote(envelope, vote, CertifiedConsensusCodec.Phase.COMMIT)
                || pendingRound.preparedQc == null) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        pendingRound.commits.put(voter, vote.signature());
        maybeFinalize();
    }

    private void maybeFinalize() {
        if (pendingRound == null || pendingRound.preparedQc == null) {
            return;
        }
        long height = pendingRound.block.height();
        pendingRound.commits.keySet().removeIf(voter -> !group.containsAt(voter, height));
        if (pendingRound.commits.size() < group.thresholdAt(height)) {
            return;
        }
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (Map.Entry<String, byte[]> vote : pendingRound.commits.entrySet()) {
            signatures.add(new FinalityCert.Signature(
                    HexUtil.decodeHexString(vote.getKey()), vote.getValue()));
        }
        // ADR-068 D5: scheme 0 when the round view is the header view, scheme 1 with the round view otherwise.
        FinalityCert cert = FinalityCert.of(pendingRound.block.view(), pendingRound.view, signatures);
        commitRound(cert);
        AppBlock committed = ledger.block(ledger.tipHeight()).orElseThrow();
        broadcast.apply(ConsensusCodec.TOPIC_CERT,
                ConsensusCodec.encodeCertNotice(committed.height(),
                        AppBlockCodec.blockHash(committed),
                        AppBlockCodec.serializeCert(cert)));
    }

    private boolean acceptCertifiedVote(AppMessage envelope,
                                        CertifiedConsensusCodec.Vote vote,
                                        CertifiedConsensusCodec.Phase phase) {
        PendingRound round = pendingRound;
        if (round == null || vote.phase() != phase
                || vote.height() != round.block.height()
                || vote.view() != round.view
                || !Arrays.equals(vote.contextDigest(), round.block.consensusContextDigest())
                || !Arrays.equals(vote.blockHash(), round.blockHash)
                || !Arrays.equals(vote.valueHash(), AppBlockCodec.valueHash(round.block))) {
            return false;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        return group.containsAt(voter, vote.height())
                && AppMessageSigner.verify(vote.signature(),
                certifiedVoteDigest(phase, round), envelope.getSender());
    }

    private boolean matchesPending(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        return round != null && qc.height() == round.block.height()
                && qc.view() == round.view
                && Arrays.equals(qc.contextDigest(), round.block.consensusContextDigest())
                && Arrays.equals(qc.blockHash(), round.blockHash)
                && Arrays.equals(qc.valueHash(), AppBlockCodec.valueHash(round.block));
    }

    private boolean verifyQc(CertifiedConsensusCodec.QuorumCertificate qc) {
        if (qc.signatures().size() < group.thresholdAt(qc.height())) {
            return false;
        }
        byte[] digest = CertifiedConsensusCodec.signingDigest(qc.phase(), qc.height(),
                qc.view(), qc.contextDigest(), qc.blockHash(), qc.valueHash());
        return qc.signatures().stream().allMatch(signature -> {
            String key = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            return group.containsAt(key, qc.height())
                    && AppMessageSigner.verify(signature.signature(), digest, signature.signer());
        });
    }

    /** The digest a vote of {@code round} signs: the round view, never the block's origin view (ADR-068 D4). */
    private static byte[] certifiedVoteDigest(CertifiedConsensusCodec.Phase phase, PendingRound round) {
        return CertifiedConsensusCodec.signingDigest(phase, round.block.height(), round.view,
                round.block.consensusContextDigest(), round.blockHash, AppBlockCodec.valueHash(round.block));
    }

    private void broadcastCertifiedVote(CertifiedConsensusCodec.Phase phase, PendingRound round) {
        AppBlock block = round.block;
        byte[] digest = certifiedVoteDigest(phase, round);
        byte[] body = CertifiedConsensusCodec.encodeVote(new CertifiedConsensusCodec.Vote(
                phase, block.height(), round.view, block.consensusContextDigest(),
                round.blockHash, AppBlockCodec.valueHash(block),
                signer.sign(digest)));
        broadcast.apply(phase == CertifiedConsensusCodec.Phase.PREPARE
                ? ConsensusCodec.TOPIC_PREPARE : ConsensusCodec.TOPIC_COMMIT, body);
    }

    private void handleCertNotice(AppMessage envelope) {
        ConsensusCodec.CertNotice notice = ConsensusCodec.decodeCertNotice(envelope.getBody());
        long tip = ledger.tipHeight();
        if (notice.height() <= tip) {
            return; // already committed
        }
        if (notice.height() > tip + 1) {
            // This member is behind: every live notice ahead of its next height lands here until certified catch-up
            // (protocol 103) brings it to the group's tip. Expected, and frequent while catching up.
            log.debug("Cert notice for height {} ahead of local tip {}; certified catch-up applies it",
                    notice.height(), tip);
            return;
        }
        if (pendingRound == null || notice.height() != pendingRound.block.height()
                || !Arrays.equals(notice.blockHash(), pendingRound.blockHash)) {
            // At the next height: this member missed the proposal, or holds a value from an earlier view that the
            // group did not commit. One notice per peer that commits the height; certified catch-up fetches the block.
            log.info("Cert notice for next height {} does not match this member's pending round; "
                    + "certified catch-up applies it", notice.height());
            return;
        }
        FinalityCert cert = AppBlockCodec.deserializeCertCanonical(notice.certBytes());
        if (!verifyCert(cert, pendingRound.block)) {
            log.warn("Cert verification FAILED for height {} — rejecting", notice.height());
            return;
        }
        commitRound(cert);
    }

    /**
     * Verifies threshold, member uniqueness and every signature at the certificate's certifying view (ADR-068 D6:
     * the header view for scheme 0, the certificate's view for scheme 1). Never trust-by-mode.
     */
    private boolean verifyCert(FinalityCert cert, AppBlock block) {
        if (cert == null || !cert.supportedScheme() || !cert.canonicalFor(block.view())
                || cert.signatures().isEmpty()
                || cert.signatures().size() > AppChainConfig.MAX_MEMBERS) {
            return false;
        }
        byte[] commitDigest = ConsensusDigests.commit(block, cert.certifyingView(block.view()));
        Set<String> seen = new HashSet<>();
        int valid = 0;
        for (FinalityCert.Signature signature : cert.signatures()) {
            if (signature == null || signature.signer() == null
                    || signature.signer().length != 32
                    || signature.signature() == null
                    || signature.signature().length
                    != AppChainConfig.ED25519_SIGNATURE_BYTES) {
                return false;
            }
            String signerHex = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            if (!group.containsAt(signerHex, block.height()) || !seen.add(signerHex)) {
                return false;
            }
            if (!AppMessageSigner.verify(signature.signature(), commitDigest, signature.signer())) {
                return false;
            }
            valid++;
        }
        return valid >= group.thresholdAt(block.height());
    }

    private void commitRound(FinalityCert cert) {
        PendingRound round = pendingRound;
        AppBlock finalBlock = round.block.withCert(cert);
        if (AppBlockCodec.serialize(finalBlock).length > maxBlockBytes) {
            throw new IllegalStateException("Finalized app block exceeds block.max-bytes after cert");
        }
        pendingRound = null;
        try (AppliedBlock applied = round.applied) {
            ledger.stageFx(applied.batch, finalBlock.height(), applied.systemInputs.effects());
            ledger.stageObservations(applied.batch, finalBlock.height(), applied.systemInputs.observations());
            ledger.stageOutcomes(applied.batch, finalBlock.height(), applied.systemInputs.outcomes());
            blockCommitHook.accept(finalBlock, applied.batch);
            ledger.commitBlock(finalBlock, round.blockHash, applied.stateCommit, applied.batch,
                    governanceWrites(finalBlock));
        } catch (RuntimeException | Error failure) {
            reconcileAfterFailedCommit(failure);
            throw failure;
        }
        // Only once the block is durable, as on the catch-up path: a failed write leaves this member in its view
        // with its timeout votes, so it can still time out toward a view a peer answers with the finality evidence.
        finishHeight(finalBlock, round.blockHash);
    }

    /**
     * Finish {@code block}'s height once it is the durable tip: start the next height in view 0, with no
     * justification, timeout votes or deferred proposals and without the block's messages in the pool, then tell
     * the finalized listener, release the proposals held for the new next height and schedule the propose-on-commit
     * task. {@link #viewHeight} passes each height once, so the listener sees each block once.
     */
    private void finishHeight(AppBlock block, byte[] blockHash) {
        // Before the next height opens, and so before any vote there: a store written by an earlier build (or
        // resynced by one) may hold a timeout toward a higher view at that height without the mark. If the repair
        // fails, viewHeight has not moved, so reconcileWithDurableTip finishes this height again first.
        restoreTimeoutHighWater(block.height() + 1);
        deferredProposals.clear(); // height advances — held l1-ref deferrals are moot
        currentView = 0;
        currentJustification = new byte[0];
        heightStartedAt = System.currentTimeMillis();
        timeoutVotes.clear();
        pool.removeFinalized(block.messages());
        viewHeight = block.height() + 1;
        BiConsumer<AppBlock, byte[]> callback = onBlockFinalized;
        if (callback != null) {
            try {
                callback.accept(block, blockHash);
            } catch (Throwable e) {
                log.warn("onBlockFinalized callback failed (errorType={})",
                        callbackFailureType(e));
                rethrowIfJvmFatal(e);
            }
        }
        // After the finalized listener, which releases the block's own messages: the compact cleanup writes to the
        // store, and nothing waiting on the new tip should wait for it.
        finishCompactHeight(block.height());
        // Held proposals for the new next height go back to the event loop, and the next leader may propose at
        // once (#155), after a live commit, a certified catch-up block and a reconciled height alike. A multi-block
        // catch-up batch queues one task per height; each runs only if its height is still tip + 1, so only the
        // last one can propose.
        releaseNextHeightProposals();
        scheduleProposalAfterCommit(block);
    }

    /**
     * Self-heal: finish every durable height the view state still belongs to. A commit can fail after its durable
     * write (in its verification, say) and the check after it can fail too; left in the old height's view, this
     * member would answer peers for a height it has finished and never join the next, and a redelivered block is
     * skipped as already held. Runs before each tick, consensus message and catch-up block, and right after a
     * failed commit.
     */
    private void reconcileWithDurableTip() {
        long tip = ledger.tipHeight();
        // No hash comparison is needed: commitBlockWrites is the only writer of the tip, so a height at or below it
        // is durable, and its stored block is the one finalized there.
        if (viewHeight > tip) {
            return;
        }
        if (pendingRound != null && pendingRound.block.height() <= tip) {
            discardRound();
        }
        while (viewHeight <= tip) {
            long height = viewHeight;
            AppBlock block = ledger.block(height).orElseThrow(() ->
                    new IllegalStateException("Finalized app block is unavailable at height " + height));
            log.warn("Finishing height {}: its block is durable although its commit reported a failure", height);
            finishHeight(block, AppBlockCodec.blockHash(block));
        }
    }

    /** Reconcile right after a failed commit; the caller rethrows {@code failure}, which keeps any new failure. */
    private void reconcileAfterFailedCommit(Throwable failure) {
        try {
            reconcileWithDurableTip();
        } catch (RuntimeException unreadable) {
            failure.addSuppressed(unreadable);
        }
    }

    private void discardRound() {
        PendingRound round = pendingRound;
        // Relinquish ownership before cleanup so a failing native close cannot
        // make a later error path close the same WriteBatch twice.
        pendingRound = null;
        if (round != null) {
            round.applied.close();
        }
    }

    /** Transfer the staged batch to {@link #pendingRound} or close it on publication failure. */
    private PendingRound publishPendingRound(AppBlock block, byte[] blockHash, AppliedBlock applied, long view) {
        try {
            PendingRound round = new PendingRound(block, blockHash, applied, view);
            pendingRound = round;
            compactRoundOpened(block.height(), blockHash);
            return round;
        } catch (Throwable failure) {
            throw closeAppliedAfterFailure(applied, failure);
        }
    }

    /** Preserve the primary failure while guaranteeing native batch release. */
    private static RuntimeException closeAppliedAfterFailure(
            AppliedBlock applied,
            Throwable primary
    ) {
        Throwable outcome = primary;
        try {
            applied.close();
        } catch (Throwable cleanupFailure) {
            outcome = mergeCleanupFailure(outcome, cleanupFailure);
        }
        if (outcome instanceof Error error) {
            throw error;
        }
        if (outcome instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException("Failed to release staged app-chain block", outcome);
    }

    /** Close an already-published round after a failed event-loop operation. */
    private Throwable discardRoundAfterFailure(Throwable primary) {
        try {
            discardRound();
            return primary;
        } catch (Throwable cleanupFailure) {
            return mergeCleanupFailure(primary, cleanupFailure);
        }
    }

    // ------------------------------------------------------------------
    // Deterministic apply (shared by proposer and followers)
    // ------------------------------------------------------------------

    /**
     * Runs the state machine over a side-effect-free backend candidate and
     * returns a frozen prepared commit plus the block's post-state root.
     * Nothing enters the shared WriteBatch until finality; discarding the
     * prepared commit leaves the database unchanged.
     */
    private AppliedBlock applyBlock(AppBlock block) {
        return applyBlock(block, AppBlockExecutionContext.fromValidatedBlock(block));
    }

    private AppliedBlock applyBlock(AppBlock block, AppBlockExecutionContext executionContext) {
        ParallelBlockExecution parallel = parallelBlocks;
        if (!parallel.enabled()) {
            return applyBlock(block, executionContext, ExecutionPath.DEFAULT); // mode = off: today's path
        }
        // ADR-067 M2 (D2, D7, D8, shadow): the executor's attempt rules, isolated in ParallelBlockExecution.
        if (parallel.tripped()) {
            return applyBlock(block, executionContext, ExecutionPath.SERIAL);
        }
        if (!parallel.engages(stateMachine) || !ledger.supportsParallelExecutor()) {
            return applyBlock(block, executionContext, ExecutionPath.DEFAULT);
        }
        ParallelBlockExecution.Attempt<AppliedBlock> attempt = parallel.apply(block.height(),
                path -> applyBlock(block, executionContext, path), applied -> applied.block.stateRoot());
        attempt.applied().producedByExecutor = attempt.executor();
        // D13 P1: an executor result is kept (its diagnostics published) only once its caller has picked it: a
        // member's or a catch-up's after the D8 recheck (recheckParallelMismatch), a proposer's at once (keep).
        return attempt.applied();
    }

    /**
     * ADR-067 D8 (member and catch-up): a result the executor produced whose root differs from the block's is applied
     * again on the explicit serial path before the block is judged; a serial match counts the divergence and trips
     * the node to serial execution. Any other result is returned as it is.
     */
    private AppliedBlock recheckParallelMismatch(AppliedBlock applied, AppBlock block,
                                                 AppBlockExecutionContext executionContext, byte[] expectedRoot) {
        if (!applied.producedByExecutor || Arrays.equals(applied.block.stateRoot(), expectedRoot)) {
            return keep(applied);
        }
        log.warn("Parallel state root differs from the block at height {}; re-executing it serially",
                block.height());
        return parallelBlocks.recheckSerially(block.height(), applied, expectedRoot,
                path -> applyBlock(block, executionContext, ExecutionPath.SERIAL),
                serial -> serial.block.stateRoot());
    }

    /**
     * ADR-067 D13 P1: the runtime keeps {@code applied}, so an executor attempt's machine publishes its diagnostics
     * now. Whatever escapes {@code keep()} (a JVM-fatal error from an attempt-kept action) propagates once the prepared
     * result is closed, so it never leaks the write batch or the store's read lock.
     */
    private static AppliedBlock keep(AppliedBlock applied) {
        if (applied.producedByExecutor && applied.executor != null) {
            try {
                applied.executor.keep();
            } catch (Throwable failure) { // whatever escapes, the prepared result is closed first
                throw closeAppliedAfterFailure(applied, failure); // an Error is rethrown as it is
            }
        }
        return applied;
    }

    /**
     * ADR-067 D8 (proposer): a round this node proposed with the executor ended without a certificate. Re-applies the
     * proposed block on the explicit serial path; a different root counts the divergence and trips the node to serial
     * execution, so a faulty proposer costs at most one view change. Local failures only skip the check.
     */
    private void recheckOwnParallelProposal(PendingRound failedRound) {
        if (failedRound == null || !failedRound.applied.producedByExecutor) {
            return;
        }
        // Everything below is local and advisory: no failure here may reach the caller, which is judging a proposal
        // or a new-view certificate.
        try {
            if (!Arrays.equals(failedRound.block.proposer(), signer.publicKey())
                    || ledger.tipHeight() != failedRound.block.height() - 1) {
                return;
            }
            // Verification only: the machine publishes no diagnostics for it (D13 P1).
            try (AppliedBlock serial = applyBlock(failedRound.block,
                    AppBlockExecutionContext.fromValidatedBlock(failedRound.block).withVerificationReplay(),
                    ExecutionPath.SERIAL)) {
                if (!Arrays.equals(serial.block.stateRoot(), failedRound.block.stateRoot())) {
                    parallelBlocks.recordDivergence(failedRound.block.height(),
                            "the serial root differs from the root this node proposed");
                }
            }
        } catch (RuntimeException | Error failure) {
            if (ParallelBlockExecution.jvmFatal(failure)) {
                throw failure;
            }
            log.warn("Serial recheck of the failed proposal at height {} did not complete ({})",
                    failedRound.block.height(), failure.getClass().getSimpleName());
        }
    }

    private AppliedBlock applyBlock(AppBlock block, AppBlockExecutionContext executionContext, ExecutionPath path) {
        WriteBatch batch = Objects.requireNonNull(
                writeBatchFactory.get(), "writeBatchFactory returned null");
        CandidateState candidate = null;
        StagedStateCommit stateCommit = null;
        try {
            long committedHeight = ledger.tipHeight();
            byte[] committedRoot = ledger.stateRoot();
            byte[] baseRoot = committedRoot != null ? committedRoot : new byte[32];
            candidate = path == ExecutionPath.SERIAL
                    ? ledger.beginSerialCandidate(committedHeight, baseRoot, block.height())
                    : stateBackend.beginCandidate(committedHeight, baseRoot, block.height());
            stateCommitmentGuard.apply(block.height(), candidate);
            SystemInputKernel.Result[] systemInputs = new SystemInputKernel.Result[1];
            AuthenticatedSnapshotRuntime.BlockSession snapshotSession = authenticatedSnapshots.isPresent()
                    ? authenticatedSnapshots.orElseThrow().beginBlock(candidate) : null;
            AppStateWriter machineState = snapshotSession != null ? snapshotSession.writer() : candidate;
            // ADR-067 D6: the machine's read-ahead reaches this block's candidate (advisory; threads > 0 only).
            AppBlockExecutionContext machineContext = path != ExecutionPath.SERIAL && ledger.prefetches()
                    ? executionContext.withPrefetch(candidate::prefetch) : executionContext;
            BlockExecutor parallelExecutor = null;
            if (path == ExecutionPath.EXECUTOR) {
                ParallelExecution pool = ledger.parallelExecution();
                parallelExecutor = parallelBlocks.executor(candidate, stateMachine.parallelExecution(),
                        pool.executor(), pool.threads());
                machineContext = machineContext.withParallelExecutor(parallelExecutor);
            }
            systemInputs[0] = systemInputKernel.apply(
                    stateMachine, machineContext, machineState, fxReader, observationReader, baseRoot);
            if (parallelExecutor != null && parallelExecutor.aborted()) {
                // D7: latched, so a machine that caught the abort cannot keep this attempt.
                throw new ParallelExecutionAbortedException("a parallel run of block " + block.height() + " aborted");
            }
            if (snapshotSession != null) {
                snapshotSession.execute(batch, block.height());
            }
            frameworkStateHook.accept(block, candidate);
            var prepared = candidate.prepare();
            if (!(prepared instanceof StagedStateCommit staged)) {
                prepared.close();
                throw new IllegalStateException(
                        "authenticated-state backend cannot join the ledger WriteBatch");
            }
            stateCommit = staged;
            byte[] effectiveRoot = stateCommit.stateRoot();
            AppBlock applied = new AppBlock(block.version(), block.chainId(), block.height(),
                    block.consensusContextDigest(), block.view(), block.prevHash(),
                    block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                    block.messagesRoot(), effectiveRoot, block.messages(), block.proposer(),
                    block.justification(), block.cert());
            AppliedBlock result = new AppliedBlock(applied, stateCommit, batch, systemInputs[0]);
            result.executor = parallelExecutor;
            return result;
        } catch (Throwable failure) {
            Throwable outcome = failure;
            if (stateCommit != null) {
                try {
                    stateCommit.close();
                } catch (Throwable cleanupFailure) {
                    outcome = mergeCleanupFailure(outcome, cleanupFailure);
                }
            } else if (candidate != null) {
                try {
                    candidate.discard();
                } catch (Throwable cleanupFailure) {
                    outcome = mergeCleanupFailure(outcome, cleanupFailure);
                }
            }
            try {
                batch.close();
            } catch (Throwable cleanupFailure) {
                outcome = mergeCleanupFailure(outcome, cleanupFailure);
            }
            if (outcome instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to apply app block " + block.height(), outcome);
        }
    }


    /** The sender is not a member at {@code height} but is in an epoch scheduled after it. */
    private boolean awaitsMembership(AppMessage message, long height) {
        if (message == null || message.getSender() == null || message.getSender().length != 32) {
            return false;
        }
        String senderHex = HexUtil.encodeHexString(message.getSender());
        return !group.containsAt(senderHex, height) && group.containsFrom(senderHex, height);
    }

    /** Below this many envelopes the signatures are checked on the engine thread. */
    private static final int PARALLEL_SIGNATURE_THRESHOLD = 64;

    /**
     * The envelopes (by identity) whose Ed25519 signature verifies. A block's signatures are independent and the
     * check has no side effects, so they are verified in parallel ahead of the ordered per-message rules, which
     * still decide in order; the block outcome is the same as checking one by one. Envelopes this node already
     * verified at admission are cache hits (ADR-060 D3).
     */
    static Set<AppMessage> signedEnvelopes(List<AppMessage> messages) {
        Set<AppMessage> signed = Collections.newSetFromMap(new IdentityHashMap<>(messages.size() * 2));
        boolean[] valid = new boolean[messages.size()];
        IntStream range = IntStream.range(0, messages.size());
        (messages.size() >= PARALLEL_SIGNATURE_THRESHOLD ? range.parallel() : range).forEach(i -> {
            AppMessage message = messages.get(i);
            valid[i] = AppMessageSigner.verifyEnvelope(message);
        });
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                signed.add(messages.get(i));
            }
        }
        return signed;
    }

    private boolean verifyMemberSignature(AppMessage message, long height, boolean signatureVerified) {
        if (message == null || !config.chainId().equals(message.getChainId())
                || message.getSender() == null || message.getSender().length != 32) {
            return false;
        }
        String senderHex = HexUtil.encodeHexString(message.getSender()).toLowerCase(Locale.ROOT);
        return group.containsAt(senderHex, height)
                && message.getAuthProof() != null
                && signatureVerified;
    }

    /** The symbolic code a client would receive for a machine's admission refusal (AppSubmissionRejectedException). */
    static String rejectionCode(String reason) {
        try {
            return new org.yanoproject.x.framework.api.appchain.AppSubmissionRejectedException(
                    reason == null ? "" : reason).code();
        } catch (RuntimeException unparseable) {
            return "APPLICATION_REJECTED";
        }
    }

    /** A refusal reason for the DEBUG log: escaped (controls, non-ASCII, quotes) and bounded to 256 characters. */
    static String escapedReason(String reason) {
        return AdmissionDiagnostics.escaped(reason, 256);
    }

    private boolean validBlockProfile(AppBlock block, String source, boolean proposal) {
        if (block == null || block.version() != AppBlock.BLOCK_VERSION) {
            log.warn("{} has unsupported app-block version — rejecting", source);
            return false;
        }
        if (!config.chainId().equals(block.chainId())) {
            log.warn("{} chain identity does not match local app chain '{}' — rejecting",
                    source, config.chainId());
            return false;
        }
        if (block.height() < 1 || block.l1Slot() < 0 || block.timestamp() < 0
                || block.prevHash() == null || block.prevHash().length != 32
                || block.consensusContextDigest() == null
                || block.consensusContextDigest().length != 32
                || block.view() < 0
                || block.l1BlockHash() == null
                || block.l1Slot() == 0 && block.l1BlockHash().length != 0
                || block.l1Slot() > 0 && block.l1BlockHash().length != 32
                || block.messagesRoot() == null || block.messagesRoot().length != 32
                || block.stateRoot() == null || block.stateRoot().length != 32
                || block.proposer() == null || block.proposer().length != 32
                || block.justification() == null
                || block.justification().length > CertifiedConsensusCodec.MAX_NEW_VIEW_BYTES
                || block.messages() == null
                || block.messages().size() > config.maxBlockMessages()
                || block.messages().size() > AppChainConfig.MAX_BLOCK_MESSAGES
                || block.cert() == null
                || proposal && (block.cert().scheme() != FinalityCert.SCHEME_ED25519
                || !block.cert().signatures().isEmpty())) {
            log.warn("{} is outside the app-block v3 structural profile — rejecting", source);
            return false;
        }
        Set<String> messageIds = new HashSet<>();
        for (AppMessage message : block.messages()) {
            if (message == null || message.getMessageId() == null
                    || message.getMessageId().length != 32
                    || !messageIds.add(HexUtil.encodeHexString(message.getMessageId()))) {
                log.warn("{} has duplicate or malformed message identities — rejecting", source);
                return false;
            }
            // E1 (ADR-071 D5): against this block's own timestamp, in every path that builds or accepts it.
            if (!EnvelopeExpiry.admits(message, block.timestamp(), maxTtlSeconds)) {
                log.warn("{} carries an envelope outside its expiry window at its own time — rejecting", source);
                return false;
            }
            // E2: the bounded dedupe set, not the id → height index.
            if (ledger.envelopeIdRetained(message.getMessageId())) {
                log.warn("{} replays an already-finalized message identity — rejecting", source);
                return false;
            }
        }
        return true;
    }

    private boolean validFinalizedMessageProfile(AppMessage message) {
        if (message == null || message.getVersion() != AppMessage.ENVELOPE_VERSION
                || message.getMessageId() == null || message.getMessageId().length != 32
                || !config.chainId().equals(message.getChainId())
                || message.getTopic() == null || message.getTopic().indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(message.getTopic())
                || message.getTopic().getBytes(StandardCharsets.UTF_8).length
                > AppChainConfig.MAX_TOPIC_BYTES
                || AppChainSystemTopics.isUnknownObservationTopic(message.getTopic())
                || AppChainSystemTopics.isDiffusionOnly(message.getTopic())
                || message.getSender() == null || message.getSender().length != 32
                || message.getSenderSeq() < 0 || message.getExpiresAt() < 0
                || message.getBody() == null
                || message.getBody().length > config.maxMessageBytes()
                || message.getBody().length > AppChainConfig.MAX_MESSAGE_BYTES
                || message.getAuthScheme() != FinalityCert.SCHEME_ED25519
                || message.getAuthProof() == null
                || message.getAuthProof().length
                != AppChainConfig.ED25519_SIGNATURE_BYTES) {
            return false;
        }
        return true;
    }

    private boolean authorizedResultMessage(AppMessage message) {
        return !FxResultBody.TOPIC
                .equals(message.getTopic())
                || effectsSettings.resultSignerAllowed(message.getSender());
    }

    /**
     * Catch-up variant of the L1 ref check: certified blocks are already final,
     * so only monotonicity (always) and local hash consistency (when the slot
     * is within our observed window) are enforced. A ref ahead of the local L1
     * view stops the batch — the next catch-up tick retries after L1 advances.
     */
    private boolean verifyCatchUpL1Ref(AppBlock block, AppBlock parent) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) return false;
        if (config.l1StabilityDepth() <= 0 || block.l1Slot() <= 0) {
            return true; // refs unused, or a block from a pre-l1-ref era
        }
        long prevSlot = parent != null ? parent.l1Slot() : 0L;
        if (block.l1Slot() < prevSlot) {
            log.warn("Catch-up block L1 ref moves backwards ({} < {}) at height {} — rejecting",
                    block.l1Slot(), prevSlot, block.height());
            return false;
        }
        L1RefValidator validator = l1RefValidator;
        if (validator == null) {
            return true;
        }
        L1RefVerdict verdict = validator.check(block.l1Slot(), block.l1BlockHash());
        if (verdict == L1RefVerdict.MISMATCH) {
            log.warn("Catch-up block L1 ref (slot {}) does not match our own L1 view at height {} — rejecting",
                    block.l1Slot(), block.height());
            return false;
        }
        if (verdict == L1RefVerdict.AHEAD) {
            log.info("Catch-up block L1 ref (slot {}) ahead of local L1 view — pausing catch-up at height {}",
                    block.l1Slot(), block.height());
            return false;
        }
        return true;
    }

    /**
     * Follower-side verification of proposed {@code ~l1/*} observation
     * messages (008.4 I3.2), consensus-critical and fail-closed: each
     * observation must match this node's OWN recomputation from its L1
     * stream. MISMATCH rejects the proposal; an observation ahead of the
     * local L1 view defers it (same machinery as l1-refs); observations
     * older than the local window are accepted (the certified chain
     * vouches). Without a validator (no observers configured) any {@code
     * ~l1/*} message is rejected — a chain that doesn't observe cannot
     * verify, so it must not finalize observations.
     *
     * @return true to continue proposal processing; false = rejected or deferred
     */
    private boolean verifyProposalObservations(
            AppMessage envelope,
            AppBlockExecutionContext executionContext
    ) {
        AppBlock block = executionContext.block();
        ObservationValidator validator = observationValidator;
        List<SequencedL1Observation> observations = executionContext.l1Observations();
        for (int index = 0; index < observations.size(); index++) {
            if (observations.get(index).originalMessageIndex() != index) {
                log.warn("Proposal at height {} does not place all L1 observations in the "
                        + "mandatory leading prefix — rejecting", block.height());
                return false;
            }
        }
        ObservationPrefixValidator prefixValidator = observationPrefixValidator;
        if (prefixValidator != null) {
            L1RefVerdict prefixVerdict = prefixValidator.check(executionContext, false);
            if (prefixVerdict == L1RefVerdict.AHEAD) {
                // An observation the prefix needs is still being produced here: a bounded retry, not a rejection.
                return deferAheadOfL1(envelope, block, "mandatory L1 observation prefix");
            }
            if (prefixVerdict != L1RefVerdict.OK) {
                log.warn("Proposal at height {} has an incomplete or unverifiable mandatory "
                                + "L1 observation prefix ({}) — not voting",
                        block.height(), prefixVerdict);
                return false;
            }
        }
        Set<String> observationIdentities = new HashSet<>();
        for (SequencedL1Observation sequenced : observations) {
            AppMessage message = block.messages().get(sequenced.originalMessageIndex());
            if (validator == null) {
                log.warn("Proposal at height {} contains observation {} but this node has no "
                        + "observers configured — rejecting (configure the same observers on "
                        + "every member)", block.height(), message.getMessageIdHex());
                return false;
            }
            // ADR 008.4 §3.1 REQUIRED: observation slot <= the block's stable
            // l1-ref slot — a fact may only finalize once it is stability-deep
            // (the app chain never rolls back). Fail-closed on undecodable.
            var observation = sequenced.observation();
            String observationIdentity = HexUtil.encodeHexString(
                    com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                            observation.encode()));
            if (!observationIdentities.add(observationIdentity)) {
                log.warn("Proposal at height {} repeats the same L1 observation — rejecting",
                        block.height());
                return false;
            }
            if (observation.slot() > block.l1Slot()) {
                log.warn("Proposal observation {} at height {} is undecodable or not yet "
                        + "stability-deep (obs slot {} > block l1-ref {}) — rejecting",
                        message.getMessageIdHex(), block.height(),
                        observation != null ? observation.slot() : -1, block.l1Slot());
                deferredProposals.remove(envelope.getMessageIdHex());
                return false;
            }
            L1RefVerdict verdict = validator.check(sequenced, false);
            switch (verdict) {
                case OK -> { /* independently verified */ }
                case UNKNOWN -> {
                    log.warn("Proposal observation {} is outside the independently verified "
                                    + "live window at height {} — not voting",
                            message.getMessageIdHex(), block.height());
                    return false;
                }
                case MISMATCH -> {
                    log.warn("Proposal observation {} does not match our own L1 recomputation at "
                            + "height {} — rejecting (fail-closed)",
                            message.getMessageIdHex(), block.height());
                    deferredProposals.remove(envelope.getMessageIdHex());
                    return false;
                }
                case AHEAD -> {
                    return deferAheadOfL1(envelope, block, "observation");
                }
            }
        }
        return true;
    }

    /**
     * ADR-068 D3 exact-value L1 rules for a re-proposed prepared value, shared by its leader and followers. The bytes
     * are QC-certified, so forward skew and expiry do not apply and prefix completeness is not re-run; the L1
     * reference and every included observation are checked against local evidence in certified-history mode, where a
     * fact outside the local window (or a missing historical job) is UNKNOWN and accepted. AHEAD means the local L1
     * view must advance; MISMATCH means local evidence contradicts the bytes.
     *
     * @return OK (UNKNOWN included), AHEAD or MISMATCH
     */
    private L1RefVerdict recoveredValueL1Verdict(AppBlock block, AppBlock parent,
                                                 AppBlockExecutionContext executionContext) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) {
            return L1RefVerdict.MISMATCH;
        }
        if (config.l1StabilityDepth() > 0) {
            long prevSlot = parent != null ? parent.l1Slot() : 0L;
            if (block.l1Slot() <= 0 || block.l1Slot() < prevSlot) {
                return L1RefVerdict.MISMATCH;
            }
            L1RefValidator referenceValidator = l1RefValidator;
            L1RefVerdict reference = referenceValidator != null
                    ? referenceValidator.check(block.l1Slot(), block.l1BlockHash()) : L1RefVerdict.UNKNOWN;
            if (reference == L1RefVerdict.MISMATCH || reference == L1RefVerdict.AHEAD) {
                return reference;
            }
        }
        List<SequencedL1Observation> observations = executionContext.l1Observations();
        for (int index = 0; index < observations.size(); index++) {
            if (observations.get(index).originalMessageIndex() != index) {
                return L1RefVerdict.MISMATCH;
            }
        }
        ObservationPrefixValidator prefixValidator = observationPrefixValidator;
        if (prefixValidator != null) {
            L1RefVerdict prefix = prefixValidator.check(executionContext, true);
            if (prefix == L1RefVerdict.MISMATCH || prefix == L1RefVerdict.AHEAD) {
                return prefix;
            }
        }
        ObservationValidator validator = observationValidator;
        Set<String> identities = new HashSet<>();
        for (SequencedL1Observation sequenced : observations) {
            var observation = sequenced.observation();
            if (validator == null || observation.slot() > block.l1Slot()
                    || !identities.add(HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(observation.encode())))) {
                return L1RefVerdict.MISMATCH;
            }
            // Certified-history mode: a missing historical job is UNKNOWN; only contradicting evidence is MISMATCH.
            L1RefVerdict verdict = validator.check(sequenced, true);
            if (verdict == L1RefVerdict.MISMATCH || verdict == L1RefVerdict.AHEAD) {
                return verdict;
            }
        }
        return L1RefVerdict.OK;
    }

    /** Bounded retry of a proposal whose L1 evidence is ahead of the local L1 view; always returns false. */
    private boolean deferAheadOfL1(AppMessage envelope, AppBlock block, String what) {
        long waitMs = Math.max(config.blockIntervalMs() * 2, 5_000);
        long firstDeferred = deferredProposals.computeIfAbsent(
                envelope.getMessageIdHex(), id -> System.currentTimeMillis());
        if (System.currentTimeMillis() - firstDeferred < waitMs) {
            log.debug("Proposal {} ahead of local L1 view — deferring height {}", what, block.height());
            retryProposal(envelope);
        } else {
            log.warn("Proposal {} still ahead of local L1 view after {} ms — "
                    + "giving up at height {} (proposer will re-propose)", what, waitMs, block.height());
            deferredProposals.remove(envelope.getMessageIdHex());
        }
        return false;
    }

    /**
     * Catch-up variant of the observation check: MISMATCH still rejects
     * (fail-closed); AHEAD pauses the batch until the local L1 advances;
     * UNKNOWN (older than the window — the common case during catch-up)
     * accepts on the certificate.
     */
    private boolean verifyCatchUpObservations(AppBlockExecutionContext executionContext) {
        AppBlock block = executionContext.block();
        ObservationValidator validator = observationValidator;
        for (SequencedL1Observation sequenced : executionContext.l1Observations()) {
            AppMessage message = block.messages().get(sequenced.originalMessageIndex());
            if (validator == null) {
                log.warn("Catch-up block at height {} contains observation {} but this node has no "
                        + "observers configured — rejecting", block.height(), message.getMessageIdHex());
                return false;
            }
            var observation = sequenced.observation();
            if (observation.slot() > block.l1Slot()) {
                log.warn("Catch-up observation {} at height {} is undecodable or exceeds the block "
                        + "l1-ref — rejecting", message.getMessageIdHex(), block.height());
                return false;
            }
            L1RefVerdict verdict = validator.check(sequenced, true);
            if (verdict == L1RefVerdict.MISMATCH) {
                log.warn("Catch-up observation {} does not match our own L1 recomputation at height {} "
                        + "— rejecting", message.getMessageIdHex(), block.height());
                return false;
            }
            if (verdict == L1RefVerdict.AHEAD) {
                log.info("Catch-up observation ahead of local L1 view — pausing catch-up at height {}",
                        block.height());
                return false;
            }
        }
        return true;
    }

    private AppBlockExecutionContext executionContext(AppBlock block, String source) {
        try {
            return AppBlockExecutionContext.fromValidatedBlock(block);
        } catch (IllegalArgumentException failure) {
            log.warn("{} at height {} contains an invalid L1 observation — rejecting: {}",
                    source, block.height(), failure.getMessage());
            return null;
        }
    }

    /**
     * Follower-side L1 reference verification (ADR 008.1 I1.3), active when
     * {@code l1.stability-depth > 0}: the proposed {@code (l1Slot, l1BlockHash)}
     * must be monotonic vs the previous block and present in this node's OWN
     * stable L1 window. A ref ahead of the local view defers the proposal
     * (bounded retry — the proposer may be slightly ahead); a hash mismatch or
     * an in-window absent slot is a fabricated/rolled-back ref and is rejected.
     *
     * @return true to continue proposal processing; false = rejected or deferred
     */
    private boolean verifyProposalL1Ref(AppMessage envelope, AppBlock block, AppBlock parent) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) return false;
        if (config.l1StabilityDepth() <= 0) {
            return true; // chain runs without L1 refs
        }
        if (block.l1Slot() <= 0) {
            log.warn("Proposal at height {} carries no L1 ref while l1.stability-depth={} — rejecting",
                    block.height(), config.l1StabilityDepth());
            return false;
        }
        long prevSlot = parent != null ? parent.l1Slot() : 0L;
        if (block.l1Slot() < prevSlot) {
            log.warn("Proposal L1 ref moves backwards ({} < {}) at height {} — rejecting",
                    block.l1Slot(), prevSlot, block.height());
            return false;
        }
        L1RefValidator validator = l1RefValidator;
        L1RefVerdict verdict = validator != null
                ? validator.check(block.l1Slot(), block.l1BlockHash())
                : L1RefVerdict.UNKNOWN;
        switch (verdict) {
            case OK -> deferredProposals.remove(envelope.getMessageIdHex());
            case MISMATCH -> {
                log.warn("Proposal L1 ref (slot {}) does not match our own L1 view at height {} — "
                        + "rejecting (fabricated or rolled-back reference)", block.l1Slot(), block.height());
                deferredProposals.remove(envelope.getMessageIdHex());
                return false;
            }
            case AHEAD -> {
                long waitMs = Math.max(config.blockIntervalMs() * 2, 5_000);
                long firstDeferred = deferredProposals.computeIfAbsent(
                        envelope.getMessageIdHex(), id -> System.currentTimeMillis());
                if (System.currentTimeMillis() - firstDeferred < waitMs) {
                    log.debug("Proposal L1 ref (slot {}) ahead of local L1 view — deferring height {}",
                            block.l1Slot(), block.height());
                    retryProposal(envelope);
                } else {
                    log.warn("Proposal L1 ref (slot {}) still ahead of local L1 view after {} ms — "
                            + "giving up at height {} (proposer will re-propose)",
                            block.l1Slot(), waitMs, block.height());
                    deferredProposals.remove(envelope.getMessageIdHex());
                }
                return false;
            }
            case UNKNOWN -> {
                // ADR-068 D3: a fresh value at any view gets the view-0 rule; only a re-proposal of exact
                // QC-certified bytes is exempt (recoveredValueL1Verdict).
                log.warn("Proposal L1 ref (slot {}) is outside our independently verified "
                        + "live window — not voting", block.l1Slot());
                return false;
            }
        }
        return true;
    }

    /**
     * Consensus-visible sender-seq rule (ADR 008.1 I1.2, behind
     * {@code message.enforce-sender-seq}): within a block, each sender's seqs
     * must be strictly increasing and stay above the sender's finalized floor
     * as of the parent block. Deterministic — every honest member re-derives
     * the same floors from its own ledger.
     */
    boolean verifySenderSeqs(AppBlock block, String context) {
        if (!config.enforceSenderSeq()) {
            return true;
        }
        Map<String, Long> senderFloor = new HashMap<>();
        for (AppMessage message : block.messages()) {
            // The mandatory ~l1/* prefix is framework-owned and derives its
            // identity from the canonical observation bytes. It never enters
            // the user message pool or advances a member's replay floor.
            if (message.getTopic() != null
                    && message.getTopic().startsWith(L1Observation.TOPIC_PREFIX)) {
                continue;
            }
            if (message.getSenderSeq() <= 0) {
                log.warn("{} contains message {} without a sender-seq — rejecting (enforcement on)",
                        context, message.getMessageIdHex());
                return false;
            }
            String senderHex = AppLedgerStore.senderSeqDomain(message);
            long floor = senderFloor.computeIfAbsent(senderHex,
                    h -> ledger.senderSeq(message));
            if (message.getSenderSeq() <= floor) {
                log.warn("{} contains stale/duplicate sender-seq {} from {} (floor {}) — rejecting",
                        context, message.getSenderSeq(), senderHex, floor);
                return false;
            }
            senderFloor.put(senderHex, message.getSenderSeq());
        }
        return true;
    }

    @Override
    public void close() {
        // shutdownNow only closes admission/interrupts the loop; it never
        // waits for interrupt-resistant plugin code. Concurrent callers are
        // serialized so every returning caller has observed the one shutdown
        // request, while the call itself remains bounded.
        ShutdownRequest shutdownRequest;
        synchronized (closeLock) {
            if (closeStarted) {
                return;
            }
            closeStarted = true;
            shutdownRequest = requestExecutorShutdown(executor);
            if (!shutdownRequest.accepted()) {
                // No shutdown request reached the executor. Permit a later
                // owner to retry instead of publishing a false closed state.
                closeStarted = false;
            }
        }
        if (shutdownRequest.failure() != null) {
            log.warn("App-chain engine '{}' shutdown request failed (errorType={})",
                    config.chainId(), callbackFailureType(shutdownRequest.failure()));
            throw propagateLifecycleFailure(
                    shutdownRequest.failure(), "App-chain engine shutdown failed");
        }
    }

    /**
     * Request event-loop shutdown without losing ownership when the preferred
     * interrupting path fails. A successful graceful fallback still fences
     * admission and lets {@link #closeCompletion()} reflect real termination.
     */
    static ShutdownRequest requestExecutorShutdown(ScheduledExecutorService executor) {
        Objects.requireNonNull(executor, "executor");
        try {
            executor.shutdownNow();
            return new ShutdownRequest(true, null);
        } catch (Throwable forceFailure) {
            try {
                executor.shutdown();
                return new ShutdownRequest(true, forceFailure);
            } catch (Throwable gracefulFailure) {
                return new ShutdownRequest(false,
                        LifecycleFailures.merge(forceFailure, gracefulFailure));
            }
        }
    }

    record ShutdownRequest(boolean accepted, Throwable failure) {
    }

    private static RuntimeException propagateLifecycleFailure(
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

    /**
     * Completes after every admitted engine task has ended and the final
     * in-flight round has been discarded. It may remain pending after bounded
     * {@link #close()} returns when a plugin callback ignores interruption.
     */
    CompletionStage<Void> closeCompletion() {
        return closeCompletion.minimalCompletionStage();
    }

    private void finishCloseAfterExecutorTermination() {
        Throwable failure = null;
        try {
            // ScheduledThreadPoolExecutor invokes terminated() only after no
            // worker can still touch pendingRound, so cleanup cannot overlap
            // state-machine/sequencer/broadcast callbacks on the event loop.
            discardRound();
        } catch (Throwable cleanupFailure) {
            failure = cleanupFailure;
            log.error("App-chain engine '{}' cleanup failed (errorType={})",
                    config.chainId(), callbackFailureType(cleanupFailure));
        }

        if (failure == null) {
            closeCompletion.complete(null);
            return;
        }

        closeCompletion.completeExceptionally(failure);
        // Preserve process-fatal semantics after publishing the terminal
        // signal. Ordinary cleanup failures are reported through the stage.
        if (failure instanceof VirtualMachineError virtualMachineError) {
            throw virtualMachineError;
        }
        if (failure instanceof ThreadDeath threadDeath) {
            throw threadDeath;
        }
    }

    private static String callbackFailureType(Throwable failure) {
        Throwable diagnostic = failure;
        for (int depth = 0; depth < 16; depth++) {
            Throwable cause = diagnostic.getCause();
            if (cause == null || cause == diagnostic) {
                break;
            }
            diagnostic = cause;
        }
        String type = diagnostic.getClass().getName();
        return type.length() <= MAX_CALLBACK_FAILURE_TYPE_CHARS
                ? type : type.substring(0, MAX_CALLBACK_FAILURE_TYPE_CHARS);
    }

    /**
     * Merge a cleanup failure without allowing a containable {@link Error}
     * (for example an assertion or linkage failure from plugin code) to mask
     * an actual JVM termination signal raised while releasing native state.
     */
    private static Throwable mergeCleanupFailure(Throwable current, Throwable next) {
        return LifecycleFailures.merge(current, next);
    }

    /** Extract the failure retained by ScheduledThreadPoolExecutor's Future wrapper. */
    static Throwable completedTaskFailure(Runnable task, Throwable directFailure) {
        if (directFailure != null) {
            return directFailure;
        }
        if (!(task instanceof Future<?> future) || !future.isDone()) {
            return null;
        }
        try {
            future.get();
            return null;
        } catch (CancellationException ignored) {
            return null;
        } catch (ExecutionException failure) {
            return failure.getCause();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Preserve actual JVM termination signals after publishing a class-only diagnostic. */
    @SuppressWarnings("removal")
    private static void rethrowIfJvmFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError fatal) {
            throw fatal;
        }
        if (failure instanceof ThreadDeath fatal) {
            throw fatal;
        }
    }

    // ------------------------------------------------------------------
    // Helper types
    // ------------------------------------------------------------------

    private static final class PendingRound {
        final AppBlock block;
        final byte[] blockHash;
        final AppliedBlock applied;
        /**
         * The view this round votes in (ADR-068 D4). It equals the header view for a fresh value and is a later view
         * for a recovered value, whose block keeps its origin view. Every vote, QC, lock and record uses it.
         */
        final long view;
        final Map<String, byte[]> prepares = new LinkedHashMap<>();
        final Map<String, byte[]> commits = new LinkedHashMap<>();
        CertifiedConsensusCodec.QuorumCertificate preparedQc;
        final long startedAt = System.currentTimeMillis();
        /** ADR-070 D8: this node sent the round's block as a compact proposal, so a need-full may be answered. */
        boolean sentCompact;

        PendingRound(AppBlock block, byte[] blockHash, AppliedBlock applied, long view) {
            if (view < block.view()) {
                throw new IllegalArgumentException("A round cannot vote before its block's origin view");
            }
            this.block = block;
            this.blockHash = blockHash;
            this.applied = applied;
            this.view = view;
        }
    }

    private static final class AppliedBlock implements AutoCloseable {
        final AppBlock block;
        final StagedStateCommit stateCommit;
        final WriteBatch batch;
        final SystemInputKernel.Result systemInputs;
        /** ADR-067 D8: whether the parallel executor produced this result (mode = on). */
        boolean producedByExecutor;
        /** The executor of this attempt, or null on a serial path; kept once the attempt rules choose it (D13 P1). */
        BlockExecutor executor;
        private boolean closed;

        AppliedBlock(AppBlock block, StagedStateCommit stateCommit,
                     WriteBatch batch, SystemInputKernel.Result systemInputs) {
            this.block = block;
            this.stateCommit = stateCommit;
            this.batch = batch;
            this.systemInputs = systemInputs;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                Throwable failure = null;
                try {
                    stateCommit.close();
                } catch (Throwable closeFailure) {
                    failure = closeFailure;
                }
                try {
                    batch.close();
                } catch (Throwable closeFailure) {
                    failure = mergeCleanupFailure(failure, closeFailure);
                }
                if (failure instanceof Error error) {
                    throw error;
                }
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failure != null) {
                    throw new IllegalStateException("Failed to close applied app block", failure);
                }
            }
        }
    }

    /** Reader over the committed ledger state, handed to the state machine at init. */
    private final class CommittedStateReader implements AppStateReader {
        @Override
        public Optional<byte[]> get(byte[] key) {
            return ledger.stateGet(key);
        }

        @Override
        public byte[] stateRoot() {
            byte[] root = ledger.stateRoot();
            return root != null ? root : new byte[32];
        }

        @Override
        public long committedHeight() {
            return ledger.tipHeight();
        }
    }
}
