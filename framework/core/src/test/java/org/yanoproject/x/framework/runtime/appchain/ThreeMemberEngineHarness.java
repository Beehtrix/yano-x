package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Three engines that share an in-memory network whose deliveries each test chooses. A (sorted first) is the fixed
 * view-0 proposer, so B leads view 1 and C leads view 2. Each member records every envelope it broadcast.
 */
abstract class ThreeMemberEngineHarness {

    protected static final String CHAIN = "consensus-hardening";
    protected static final long ROUND_TIMEOUT_MS = 300;
    protected static final int A = 0;
    protected static final int B = 1;
    protected static final int C = 2;
    protected static final String CONSUMED_ERROR = "Error handling consensus message on {} (errorType={})";

    @TempDir
    Path directory;

    protected final List<AppMessageSigner> signers = new ArrayList<>();
    protected final List<AppLedgerStore> ledgers = new ArrayList<>();
    protected final AppChainEngine[] engines = new AppChainEngine[3];
    protected final AppMsgPool[] pools = new AppMsgPool[3];
    protected final Logger[] loggers = new Logger[3];
    /** Every envelope each member broadcast, in order. */
    protected final List<List<AppMessage>> outbox = List.of(
            new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    protected final AtomicLong sequence = new AtomicLong(1_000);
    protected Set<String> members;
    protected long blockMaxBytes;
    /** Plugin settings every engine is created with. */
    protected Map<String, String> pluginSettings = Map.of();
    /** Members whose next block commit fails right after its durable write, as a failed verification would. */
    protected final Set<Integer> failAfterDurableWrite = ConcurrentHashMap.newKeySet();
    /**
     * Members whose system-work probe reports pending work (#145): a non-leader runs its round timer only while it
     * knows of work. {@link #timeOutToward} adds the member, as a member that times out has work by definition.
     */
    protected final Set<Integer> systemWorkPending = ConcurrentHashMap.newKeySet();
    /** Members whose failing commit (above) also fails the engine's next tip read. */
    protected final Set<Integer> failTipReadAfterDurableWrite = ConcurrentHashMap.newKeySet();
    /** Whether the state machine writes each block's view into state, so a value's root depends on its view. */
    protected boolean viewDependentState;
    /** Whether the state machine writes what it sees of the block's certificate into state (ADR-068 D2). */
    protected boolean certDependentState;
    /** Adjusts every member's configuration (block bytes, L1 depth). */
    protected java.util.function.UnaryOperator<AppChainConfig.Builder> configCustomizer = builder -> builder;
    /** Wires each engine as it is created (validators, governance). */
    protected java.util.function.BiConsumer<Integer, AppChainEngine> engineSetup = (member, engine) -> { };
    /** Members whose state machine fails while applying a block (a local execution fault). */
    protected final boolean[] applyFails = new boolean[3];
    /** Members whose state machine fails with an {@link AssertionError} (a non-fatal {@link Error}). */
    protected final boolean[] applyFailsWithError = new boolean[3];
    /** Called whenever a member's state machine applies a block. */
    protected final Runnable[] onApply = {() -> { }, () -> { }, () -> { }};
    /** The state-commitment identity every member's store is opened with. */
    protected org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity storeIdentity =
            TestStateCommitments.MPF;
    /** When set, the state machine each member's engine runs instead of {@link Machine}. */
    protected java.util.function.IntFunction<AppStateMachine> stateMachineFactory;
    /** Each member's membership group, created with its engine. */
    protected final MemberGroup[] groups = new MemberGroup[3];

    @AfterEach
    void tearDown() throws Exception {
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
        for (AppLedgerStore ledger : ledgers) {
            if (ledger != null) {
                ledger.close();
            }
        }
    }

    /** The directory of {@code member}'s store. */
    protected Path storeDir(int member) {
        return directory.resolve("ledger-" + member);
    }

    /** Stop {@code member}'s engine and close its store, as a stopped node leaves it. */
    protected void stopAndClose(int member) throws Exception {
        stop(member);
        ledgers.get(member).close();
        ledgers.set(member, null);
    }

    /** Open {@code member}'s store again and start a new engine on it (the new build after the cutover). */
    protected void reopen(int member) {
        ledgers.set(member, new AppLedgerStore(storeDir(member).toString(), mock(Logger.class), storeIdentity));
        createEngine(member);
    }

    // ------------------------------------------------------------------

    /**
     * A, B and C hold the view-0 value X. B re-proposes X in view 1 and forms its view-1 prepared certificate from
     * B and C; C never learns that certificate, so its stored body stays the view-0 one. B and C then move to view
     * 2, which C leads, with B's view-1 certificate as the highest.
     */
    protected AppBlock reachViewTwoWithAViewOneCertificate() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("B and C record X", () -> storedPreparedValue(B) != null && storedPreparedValue(C) != null);
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 1", () -> currentView(B) == 1 && currentView(C) == 1);
        int fromB = outbox.get(B).size();
        int fromC = outbox.get(C).size();
        awaitReproposal(B);
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares X in view 1", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the view-1 prepared certificate",
                () -> topicsSince(B, fromB).contains(ConsensusCodec.TOPIC_PREPARED));
        timeOutToward(B, 2);
        timeOutToward(C, 2);
        assertThat(CertifiedConsensusCodec.decodeQc(lastTimeout(B).preparedQc()).view()).isEqualTo(1L);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C installs view 2", () -> currentView(C) == 2);
        assertThat(AppBlockCodec.blockHash(storedPreparedValue(C))).as("C holds the origin bytes of X")
                .isEqualTo(AppBlockCodec.blockHash(x));
        return x;
    }

    /** The heights {@code member}'s finalized listener sees, in order. */
    protected List<Long> finalizedHeights(int member) {
        List<Long> heights = new CopyOnWriteArrayList<>();
        engines[member].setOnBlockFinalized((block, hash) -> heights.add(block.height()));
        return heights;
    }

    /** A proposes a new message to C alone, and both finalize height {@code height}. */
    protected void finalizeNextHeightFromAWithC(long height) throws Exception {
        pools[A].add(message(signers.get(A), "v" + height, height));
        AppBlock block = awaitProposal(A);
        assertThat(block.height()).isEqualTo(height);
        finalizeLeaderProposalWith(A, C);
    }

    /**
     * A's prepared certificate on X reaches B, the view-1 leader, through A's timeout. B installs view 1 with work
     * pooled, proposes nothing in it and times out toward view 2.
     */
    protected void assertLeaderBSkipsViewOne() throws Exception {
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        pools[B].add(message(signers.get(B), "a fresh value", 2));
        int sinceInstall = outbox.get(B).size();
        timeOutToward(B, 2);
        assertThat(topicsSince(B, sinceInstall)).as("B proposes nothing in view 1")
                .doesNotContain(ConsensusCodec.TOPIC_PROPOSE);
    }

    /**
     * B and C install view 1; B proposes y, both prepare and commit, and B finalizes height 1 from both commits. C
     * holds the prepared certificate and its own commit but not B's.
     */
    protected AppBlock reachViewOneWithACommitQuorumAtB() throws Exception {
        startGroup();
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "y", 1));
        pools[C].add(message(signers.get(B), "y", 1));
        AppBlock y = awaitProposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the prepared certificate and commits", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(C, B, ConsensusCodec.TOPIC_COMMIT);
        await("B finalizes", () -> engines[B].tipHeight() == 1);
        assertThat(currentView(C)).isEqualTo(1L);
        return y;
    }

    /**
     * B won view 1 at height 1, so it is the sticky leader of height 2 (ADR-073): it proposes height 2 to C alone,
     * and both finalize it. A catches up to height 1 meanwhile.
     */
    protected void finalizeHeightTwoWithBAndC() throws Exception {
        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow())));
        await("A catches up to height 1", () -> engines[A].tipHeight() == 1);
        pools[B].add(message(signers.get(B), "z", 2));
        AppBlock z = awaitProposal(B);
        assertThat(z.height()).isEqualTo(2);
        finalizeLeaderProposalWith(B, C);
        assertThat(engines[C].tipHeight()).isEqualTo(2);
    }

    /** {@code leader}'s last proposal reaches {@code follower} only; the two of them finalize it. */
    protected void finalizeLeaderProposalWith(int leader, int follower) throws Exception {
        finalizeLeaderProposalWith(leader, follower, ConsensusCodec.TOPIC_PROPOSE);
    }

    /** {@code leader}'s last proposal or re-proposal ({@code topic}) reaches {@code follower} only; both finalize. */
    protected void finalizeLeaderProposalWith(int leader, int follower, String topic) throws Exception {
        long height = engines[leader].tipHeight() + 1;
        int fromLeader = outbox.get(leader).size();
        int fromFollower = outbox.get(follower).size();
        deliverLast(leader, follower, topic);
        await("the follower prepares",
                () -> topicsSince(follower, fromFollower).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(follower, leader, ConsensusCodec.TOPIC_PREPARE);
        await("the leader forms the prepared certificate and commits",
                () -> topicsSince(leader, fromLeader).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(leader, follower, ConsensusCodec.TOPIC_PREPARED);
        await("the follower commits", () -> topicsSince(follower, fromFollower).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(follower, leader, ConsensusCodec.TOPIC_COMMIT);
        deliverLast(leader, follower, ConsensusCodec.TOPIC_COMMIT);
        await("both finalize height " + height,
                () -> engines[leader].tipHeight() == height && engines[follower].tipHeight() == height);
        assertThat(ledgers.get(follower).tipHash()).isEqualTo(ledgers.get(leader).tipHash());
    }

    /** {@code first} and {@code second} time out toward {@code view} and exchange their votes, installing it. */
    protected void installTogether(int first, int second, long view) throws InterruptedException {
        timeOutToward(first, view);
        timeOutToward(second, view);
        deliverLast(first, second, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(second, first, ConsensusCodec.TOPIC_TIMEOUT);
        await("view " + view + " installs", () -> currentView(first) == view && currentView(second) == view);
    }

    /**
     * Tick {@code member} with nothing pooled and return once its engine thread has run that tick. A tick is queued,
     * so a value pooled right after an unawaited one could be proposed by it; the next tick, meant to propose, would
     * then find a round in flight and time it out once {@link #ROUND_TIMEOUT_MS} has passed.
     */
    protected void idleTick(int member) {
        assertThat(pools[member].size()).as("nothing pooled at %d", member).isZero();
        engines[member].proposeTick();
        engines[member].heldNextHeightProposalIds(); // read on the engine thread, so after the tick
    }

    /**
     * Tick the leader {@code member} once and return the block it proposes. One tick suffices, and no further tick
     * is left queued that could time the new round out before the test delivers its votes.
     */
    protected AppBlock awaitProposal(int member) throws InterruptedException {
        int before = outbox.get(member).size();
        engines[member].proposeTick();
        await("a proposal from " + member, () -> topicsSince(member, before).contains(ConsensusCodec.TOPIC_PROPOSE));
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= before; index--) {
            if (ConsensusCodec.TOPIC_PROPOSE.equals(sent.get(index).getTopic())) {
                return AppBlockCodec.deserializeCanonical(sent.get(index).getBody(), blockMaxBytes);
            }
        }
        throw new AssertionError("no proposal from " + member);
    }

    /**
     * Tick the leader {@code member} once and return the re-proposal it sends (ADR-068 D3): the exact origin bytes of
     * the prepared value and the target view.
     */
    protected CertifiedConsensusCodec.Repropose awaitReproposal(int member) throws InterruptedException {
        int before = outbox.get(member).size();
        engines[member].proposeTick();
        await("a re-proposal from " + member,
                () -> topicsSince(member, before).contains(ConsensusCodec.TOPIC_REPROPOSE));
        return lastReproposal(member);
    }

    protected CertifiedConsensusCodec.Repropose lastReproposal(int member) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_REPROPOSE.equals(sent.get(index).getTopic())) {
                return CertifiedConsensusCodec.decodeRepropose(sent.get(index).getBody(), blockMaxBytes,
                        blockMaxBytes);
            }
        }
        throw new AssertionError("no re-proposal from " + member);
    }

    protected AppBlock storedPreparedValue(int member) {
        byte[] encoded = ledgers.get(member).metaBytes("consensus_prepared_value_1");
        return encoded == null ? null : AppBlockCodec.deserializeCanonical(encoded, blockMaxBytes);
    }

    protected CertifiedConsensusCodec.Timeout lastTimeout(int member) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_TIMEOUT.equals(sent.get(index).getTopic())) {
                return CertifiedConsensusCodec.decodeTimeout(sent.get(index).getBody());
            }
        }
        throw new AssertionError("no timeout from " + member);
    }

    protected CertifiedConsensusCodec.SignedTimeout signedTimeout(int member, long targetView, byte[] context) {
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(1, targetView, context, new byte[0], new byte[0]);
        return new CertifiedConsensusCodec.SignedTimeout(signers.get(member).publicKey(),
                new CertifiedConsensusCodec.Timeout(1, targetView, context, new byte[0], new byte[0],
                        signers.get(member).sign(digest)));
    }

    protected String ownHighWaterKey(int member) {
        return "consensus_timeout_1_high_" + signers.get(member).publicKeyHex();
    }

    protected void stop(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** A proposes X to {@code follower} only, which prepares; A forms the prepared certificate and commits. */
    protected AppBlock proposeAndPrepareWith(int follower) throws Exception {
        pools[A].add(message(signers.get(A), "x", 1));
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        deliver(A, follower, ConsensusCodec.TOPIC_PROPOSE);
        await("the follower prepares", () -> topics(follower).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(follower, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate and commits",
                () -> topics(A).contains(ConsensusCodec.TOPIC_PREPARED)
                        && topics(A).contains(ConsensusCodec.TOPIC_COMMIT));
        return AppBlockCodec.deserializeCanonical(outbox.get(A).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())).findFirst()
                .orElseThrow().getBody(), blockMaxBytes);
    }

    /** A proposes X; B and C prepare; A forms the prepared certificate from A and B and commits. */
    protected AppBlock proposeAndPrepare() throws Exception {
        idleTick(A);
        pools[A].add(message(signers.get(A), "x", 1));
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("B and C prepare", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE)
                && topics(C).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(B, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate and commits",
                () -> topics(A).contains(ConsensusCodec.TOPIC_PREPARED)
                        && topics(A).contains(ConsensusCodec.TOPIC_COMMIT));
        AppMessage proposal = outbox.get(A).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())).findFirst().orElseThrow();
        return AppBlockCodec.deserializeCanonical(proposal.getBody(), blockMaxBytes);
    }

    /**
     * Tick {@code member} until it has broadcast a timeout toward {@code targetView}. The member is given pending
     * system work first, so its round timer runs whether or not it leads or holds a lock (#145).
     */
    protected void timeOutToward(int member, long targetView) throws InterruptedException {
        systemWorkPending.add(member);
        await("timeout from " + member + " toward view " + targetView, () -> {
            if (sentTimeoutToward(member, targetView)) {
                return true;
            }
            engines[member].proposeTick();
            return false;
        });
    }

    /** Whether {@code member} sent its own timeout toward {@code targetView} at its open height. */
    protected boolean sentTimeoutToward(int member, long targetView) {
        long height = engines[member].tipHeight() + 1;
        return outbox.get(member).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_TIMEOUT.equals(envelope.getTopic()))
                .map(envelope -> CertifiedConsensusCodec.decodeTimeout(envelope.getBody()))
                .anyMatch(timeout -> timeout.targetView() == targetView && timeout.height() == height
                        && timeout.finalityCertificate().length == 0);
    }

    /** Stop the engine, drop its persisted view install, and start it again on the same ledger. */
    protected void crashLosingTheViewInstall(int member) throws Exception {
        stop(member);
        AppLedgerStore ledger = ledgers.get(member);
        ledger.metaDeleteSync("consensus_current_height");
        ledger.metaDeleteSync("consensus_current_view");
        ledger.metaDeleteSync("consensus_current_justification");
        createEngine(member);
    }

    /** The member recorded the prepared certificate and its commit gate refused to sign in view 0. */
    protected void awaitCommitRefused(int member) throws InterruptedException {
        await("prepared certificate recorded",
                () -> ledgers.get(member).metaBytes("consensus_highest_prepared_1") != null);
        verify(loggers[member], timeout(5_000)).info(
                "Not signing a commit at height {} view {}: this member has timed out that view", 1L, 0L);
    }

    protected String ownTimeoutKey(int member, long targetView) {
        return "consensus_timeout_1_" + targetView + "_" + signers.get(member).publicKeyHex();
    }

    protected long currentView(int member) {
        return (Long) engines[member].sequencerStatus().get("currentView");
    }

    protected void deliver(int from, int to, String topic) {
        for (AppMessage envelope : outbox.get(from)) {
            if (topic.equals(envelope.getTopic())) {
                engines[to].onConsensusMessage(envelope);
            }
        }
    }

    protected void deliverLast(int from, int to, String topic) {
        List<AppMessage> sent = outbox.get(from);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (topic.equals(sent.get(index).getTopic())) {
                engines[to].onConsensusMessage(sent.get(index));
                return;
            }
        }
        throw new AssertionError("no " + topic + " from " + from);
    }

    protected int count(int member, String topic) {
        return (int) outbox.get(member).stream().filter(envelope -> topic.equals(envelope.getTopic())).count();
    }

    protected List<String> topics(int member) {
        return outbox.get(member).stream().map(AppMessage::getTopic).toList();
    }

    protected List<String> topicsSince(int member, int from) {
        List<AppMessage> sent = outbox.get(member);
        return sent.subList(from, sent.size()).stream().map(AppMessage::getTopic).toList();
    }

    protected void startGroup() {
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex())).toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            int self = member;
            ledgers.add(new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class),
                    storeIdentity, point -> {
                        if (point == StateCommitFaultInjector.FaultPoint.AFTER_DURABLE_WRITE
                                && failAfterDurableWrite.remove(self)) {
                            if (failTipReadAfterDurableWrite.remove(self)) {
                                Thread engineThread = Thread.currentThread();
                                AtomicBoolean fired = new AtomicBoolean();
                                ledgers.get(self).injectTipReadFault(() -> {
                                    if (Thread.currentThread() == engineThread && fired.compareAndSet(false, true)) {
                                        throw new IllegalStateException("disk unavailable");
                                    }
                                });
                            }
                            throw new IllegalStateException("commit verification failed");
                        }
                    }));
            createEngine(member);
        }
    }

    protected void createEngine(int member) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = configCustomizer.apply(AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(signers.get(A).publicKeyHex())
                .threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(pluginSettings))
                .build();
        blockMaxBytes = config.blockMaxBytes();
        pools[member] = new AppMsgPool(100);
        loggers[member] = mock(Logger.class);
        groups[member] = new MemberGroup(members, 2);
        AppStateMachine machine = stateMachineFactory != null ? stateMachineFactory.apply(member)
                : new Machine(viewDependentState, certDependentState, () -> {
                    onApply[member].run();
                    if (applyFailsWithError[member]) {
                        throw new AssertionError("local execution fault");
                    }
                    return applyFails[member];
                });
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], machine, self,
                groups[member], new FixedMode(), ROUND_TIMEOUT_MS, 10, config.blockMaxBytes(),
                (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    outbox.get(member).add(envelope);
                    return envelope;
                }, loggers[member]);
        // These tests route proposals by topic and drive the full-proposal path, which the ADR-070 D2 fallback and
        // the need-full answer still use; members accept it unchanged.
        engines[member].forceFullFallbackForTesting(true);
        engines[member].setSystemWorkProbe(() -> systemWorkPending.contains(member));
        engineSetup.accept(member, engines[member]);
    }

    /** The state root {@code member}'s engine computes for {@code block} (re-execution only; nothing is stored). */
    protected AppBlock withStateRoot(AppBlock block, byte[] root) {
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(),
                block.view(), block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                block.messagesRoot(), root, block.messages(), block.proposer(), block.justification(), block.cert());
    }

    protected byte[] stateRootAt(int member, AppBlock block) throws Exception {
        java.lang.reflect.Method apply = AppChainEngine.class.getDeclaredMethod("applyBlock", AppBlock.class);
        apply.setAccessible(true);
        Object applied = apply.invoke(engines[member], block);
        try {
            java.lang.reflect.Field result = applied.getClass().getDeclaredField("block");
            result.setAccessible(true);
            return ((AppBlock) result.get(applied)).stateRoot();
        } finally {
            ((AutoCloseable) applied).close();
        }
    }

    /** Messages from A, in pool order, whose height-1 view-0 block from A serializes to exactly {@code size}. */
    protected List<AppMessage> messagesFillingBlock(long size) {
        return messagesFillingBlock(size, 63_000);
    }

    /** As {@link #messagesFillingBlock(long)}, with nine fixed bodies of about {@code body} bytes. */
    protected List<AppMessage> messagesFillingBlock(long size, int body) {
        // Ten messages at most (the engine's block message count), each within the 64 KiB message limit.
        List<AppMessage> fixed = new ArrayList<>();
        for (int index = 1; index <= 9; index++) {
            fixed.add(signed(signers.get(A), "orders", new byte[body + index], index));
        }
        int padding = 50_000;
        for (int attempt = 0; attempt < 8; attempt++) {
            List<AppMessage> all = new ArrayList<>(fixed);
            all.add(signed(signers.get(A), "orders", new byte[padding], 10));
            long actual = probeSize(all);
            if (actual == size) {
                return all;
            }
            padding += Math.toIntExact(size - actual);
        }
        throw new AssertionError("could not fill the block exactly");
    }

    protected long probeSize(List<AppMessage> messages) {
        AppBlock probe = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, new byte[32], 0, AppBlock.GENESIS_PREV_HASH,
                0, new byte[0], System.currentTimeMillis(), AppBlockCodec.messagesRoot(messages), new byte[32],
                messages, signers.get(A).publicKey(), new byte[0], FinalityCert.empty());
        return AppBlockCodec.serialize(probe).length;
    }

    protected static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    protected static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "orders", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    protected static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(sender.publicKey())
                .senderSeq(sequence)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(sender.sign(signedBody))
                .build();
    }

    protected static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    protected static int seedOf(AppMessageSigner signer) {
        for (int fill = 91; fill <= 93; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    protected static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    protected static final class Machine implements AppStateMachine {
        private final boolean viewDependent;
        private final boolean certDependent;
        private final BooleanSupplier fails;

        Machine(boolean viewDependent, boolean certDependent, BooleanSupplier fails) {
            this.viewDependent = viewDependent;
            this.certDependent = certDependent;
            this.fails = fails;
        }

        @Override
        public String id() {
            return "consensus-hardening";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            if (fails.getAsBoolean()) {
                throw new IllegalStateException("local execution fault");
            }
            if (viewDependent) {
                writer.put("view".getBytes(StandardCharsets.UTF_8),
                        Long.toString(context.block().view()).getBytes(StandardCharsets.UTF_8));
            }
            if (certDependent) {
                FinalityCert cert = context.block().cert();
                writer.put("cert".getBytes(StandardCharsets.UTF_8), (cert.scheme() + "/" + cert.view() + "/"
                        + cert.signatures().size()).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
    protected static final class FixedMode implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return false;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
