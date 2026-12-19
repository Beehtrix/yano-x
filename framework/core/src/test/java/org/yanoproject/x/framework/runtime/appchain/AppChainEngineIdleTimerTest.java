package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationAnchorType;
import org.yanoproject.x.framework.api.appchain.observation.ObservationDefinition;
import org.yanoproject.x.framework.api.appchain.observation.ObservationHashes;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.observation.ObservationReporterMode;
import org.yanoproject.x.framework.api.appchain.observation.ObservationSourceConfiguration;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTick;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The non-leader pacemaker: the round timer runs only while the member knows of work the leader has not finalized.
 * Member roles come from the sorted member keys: {@code s0} is the fixed proposer (view 0 leader), {@code s1} leads
 * view 1, and the engine under test is {@code s2}, which leads neither view 0 nor view 1.
 */
@Timeout(60)
class AppChainEngineIdleTimerTest {

    private static final String CHAIN = "idle-timer-chain";
    private static final long ROUND_TIMEOUT_MS = 400;
    private static final long HEIGHT = 1;

    @TempDir
    Path directory;

    private final List<String> broadcastTopics = new CopyOnWriteArrayList<>();
    private final List<Long> timeoutTargetViews = new CopyOnWriteArrayList<>();
    private final AtomicInteger mandatoryProviderCalls = new AtomicInteger();
    private final AtomicInteger resultProviderCalls = new AtomicInteger();
    private final AtomicBoolean rejectAll = new AtomicBoolean();
    private final AtomicBoolean selectionThrows = new AtomicBoolean();
    private final AtomicReference<Runnable> onReject = new AtomicReference<>(() -> { });
    private AppChainConfig startedConfig;
    private long startedTimeoutMs;
    private final List<byte[]> timeoutBodies = new CopyOnWriteArrayList<>();
    private final List<Long> timeoutSentAt = new CopyOnWriteArrayList<>();

    private AppMessageSigner proposer;
    private AppMessageSigner viewOneLeader;
    private AppMessageSigner self;
    private Set<String> members;
    private AppLedgerStore ledger;
    private AppMsgPool pool;
    private MemberGroup group;
    private AppChainEngine engine;

    @BeforeEach
    void setUp() {
        List<AppMessageSigner> sorted = List.of(signer(41), signer(42), signer(43)).stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex()))
                .toList();
        proposer = sorted.get(0);
        viewOneLeader = sorted.get(1);
        self = sorted.get(2);
        members = new HashSet<>(sorted.stream().map(AppMessageSigner::publicKeyHex).toList());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (engine != null) {
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        if (ledger != null) {
            ledger.close();
        }
    }

    @Test
    void idleChainNeverTimesOutItsView() throws Exception {
        start();
        tickFor(4 * ROUND_TIMEOUT_MS);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(0L);
    }

    @Test
    void pooledWorkTimesOutOnlyOneFullTimeoutAfterItArrives() throws Exception {
        start();
        tickFor(3 * ROUND_TIMEOUT_MS);
        pool.add(message(proposer, "work", 1));
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(broadcastTopics)
                .as("a leader that has not acted for half a round is not replaced, however long the chain idled")
                .doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(pool.size()).as("the selection keeps a proposable message").isEqualTo(1);
    }

    @Test
    void nonLeaderNeverCallsTheSigningInputProviders() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        pool.add(message(proposer, "work", 1));
        engine.setSystemWorkProbe(() -> true);
        tickFor(2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(mandatoryProviderCalls).hasValue(0);
        assertThat(resultProviderCalls).hasValue(0);
    }

    @Test
    void systemWorkAloneStartsTheTimer() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        engine.setSystemWorkProbe(() -> true);
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
    }

    @Test
    void oneStrayPeerTimeoutOnAnIdleChainGivesExactlyOneViewChange() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1));
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(timeoutTargetViews).as("joining waits for a full timeout").isEmpty();
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(broadcastTopics).contains(ConsensusCodec.TOPIC_NEW_VIEW);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);

        tickFor(3 * 2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).as("idle at view 1: no escalation").containsExactly(1L);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);
    }

    @Test
    void idleViewOneDoesNotEscalateButWorkWithADeadViewOneLeaderReachesViewTwo() throws Exception {
        start();
        installViewOneFromPeers();
        tickFor(3 * 2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).isEmpty();
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);

        pool.add(message(proposer, "work", 1));
        tickUntilATimeoutIsSent();
        assertThat(timeoutTargetViews).containsOnly(2L);
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 2));
        awaitView(2);
    }

    @Test
    void memberWithAnOlderViewLockAndAnEmptyPoolStillTimesOut() throws Exception {
        start();
        ledger.putVoteLock(HEIGHT, 0, new byte[32]);
        installViewOneFromPeers();
        assertThat(pool.size()).isZero();
        tickUntilATimeoutIsSent();
        assertThat(timeoutTargetViews).containsOnly(2L);
    }

    @Test
    void poolOfRejectedMessagesIsPrunedWithoutATimeout() throws Exception {
        start();
        rejectAll.set(true);
        pool.add(message(proposer, "rejected-at-block-time", 1));
        tickFor(2 * ROUND_TIMEOUT_MS + 600);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(pool.size()).as("dropped exactly as the leader drops it").isZero();
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(0L);
    }

    @Test
    void poolHoldingOnlyMessagesAwaitingMembershipSendsNoTimeout() throws Exception {
        start();
        AppMessageSigner joining = signer(44);
        Set<String> later = new HashSet<>(members);
        later.add(joining.publicKeyHex());
        group.appendEpoch(5, later, 2);
        pool.add(message(joining, "early", 1));
        tickFor(2 * ROUND_TIMEOUT_MS + 600);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(pool.size()).as("a message awaiting its sender's epoch stays pooled").isEqualTo(1);
    }

    @Test
    void validMessageArrivingBehindARefusedOneWaitsAFullTimeoutOfItsOwn() throws Exception {
        start();
        pool.add(message(proposer, "bad-refused", 1));
        tickFor(ROUND_TIMEOUT_MS * 95 / 100);
        long validArrived = System.currentTimeMillis();
        pool.add(message(proposer, "valid", 2));
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(pool.size()).as("the refused message was pruned when the timer expired").isEqualTo(1);
        assertThat(timeoutTargetViews).as("the valid message is too young to blame the leader").isEmpty();
        tickFor(ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(timeoutSentAt.getFirst() - validArrived).isGreaterThanOrEqualTo(ROUND_TIMEOUT_MS);
    }

    @Test
    void probeThatThrowsCountsAsWork() throws Exception {
        start();
        engine.setSystemWorkProbe(() -> {
            throw new IllegalStateException("journal unreadable");
        });
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
    }

    @Test
    void selectionFailureLeavesThePoolAsWorkAndTheExpiredTimerVotes() throws Exception {
        start();
        selectionThrows.set(true);
        pool.add(message(proposer, "unjudgeable", 1));
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(pool.size()).as("the message is kept").isEqualTo(1);
    }

    @Test
    void refusedBatchAheadOfValidWorkWithBlockLimitOneDoesNotDelayTheVote() throws Exception {
        start(1);
        for (int index = 1; index <= 8; index++) {
            pool.add(message(proposer, "bad-" + index, index));
        }
        long expiresAt = System.currentTimeMillis() / 1_000 + 3;
        pool.add(signed(proposer, "idle-timer", "valid".getBytes(StandardCharsets.UTF_8), 9, expiresAt));
        tickFor(ROUND_TIMEOUT_MS + 800);
        assertThat(timeoutTargetViews).as("voted before the valid message expires").containsOnly(1L);
        assertThat(timeoutSentAt.getFirst()).isLessThan(expiresAt * 1_000);
        assertThat(pool.size()).as("only the valid message is left").isEqualTo(1);
    }

    @Test
    void ownTimeoutIsResentUnchangedEveryRoundTimeoutUntilTheViewInstalls() throws Exception {
        start();
        engine.setSystemWorkProbe(() -> true);
        tickFor(ROUND_TIMEOUT_MS * 3 + 600);
        assertThat(timeoutTargetViews).hasSizeGreaterThanOrEqualTo(3).containsOnly(1L);
        assertThat(timeoutBodies).allSatisfy(body -> assertThat(body).isEqualTo(timeoutBodies.getFirst()));
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1));
        awaitView(1);
        int sent = timeoutTargetViews.size();
        engine.setSystemWorkProbe(() -> false);
        tickFor(ROUND_TIMEOUT_MS * 3);
        assertThat(timeoutTargetViews).as("no re-gossip once the view is installed").hasSize(sent);
    }

    @Test
    void twoOfTwoLeaderWithALockReachesAPeerThatMissedItsFirstTimeout() throws Exception {
        // B (this engine's peer here) was away when A first voted; the network lost that envelope for good.
        List<AppMessageSigner> pair = List.of(proposer, self);
        Set<String> two = new HashSet<>(pair.stream().map(AppMessageSigner::publicKeyHex).toList());
        AtomicBoolean connected = new AtomicBoolean();
        List<AppChainEngine> engines = new CopyOnWriteArrayList<>();
        AtomicInteger sequence = new AtomicInteger(100);
        List<AppLedgerStore> stores = new ArrayList<>();
        try {
            for (AppMessageSigner member : pair) {
                AppChainConfig config = AppChainConfig.builder(CHAIN)
                        .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(member))))
                        .memberKeysHex(two).proposerKeyHex(proposer.publicKeyHex()).threshold(2)
                        .stateCommitmentIdentity(TestStateCommitments.MPF).build();
                AppLedgerStore store = new AppLedgerStore(
                        directory.resolve("pair-" + seedOf(member)).toString(), mock(Logger.class));
                stores.add(store);
                int index = stores.size() - 1;
                engines.add(new AppChainEngine(config, store, new AppMsgPool(10),
                        new Machine(rejectAll, selectionThrows, onReject), member, new MemberGroup(two, 2),
                        new FixedMode(),
                        ROUND_TIMEOUT_MS, 10, config.blockMaxBytes(), (topic, body) -> {
                            AppMessage envelope = signed(member, topic, body, sequence.incrementAndGet(),
                                    System.currentTimeMillis() / 1_000 + 600);
                            if (connected.get()) {
                                engines.get(1 - index).onConsensusMessage(envelope);
                            }
                            if (member == proposer && ConsensusCodec.TOPIC_TIMEOUT.equals(topic)) {
                                timeoutTargetViews.add(CertifiedConsensusCodec.decodeTimeout(body).targetView());
                            }
                            return envelope;
                        }, mock(Logger.class)));
            }
            stores.getFirst().putVoteLock(HEIGHT, 0, new byte[32]); // A restarted holding its view-0 lock
            long deadline = System.currentTimeMillis() + ROUND_TIMEOUT_MS + 400;
            while (System.currentTimeMillis() < deadline) {
                engines.forEach(AppChainEngine::proposeTick);
                Thread.sleep(25);
            }
            assertThat(timeoutTargetViews).as("A voted while B was away").containsOnly(1L);
            connected.set(true);
            deadline = System.currentTimeMillis() + 4 * ROUND_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline
                    && !engines.stream().allMatch(e -> Long.valueOf(1).equals(
                            e.sequencerStatus().get("currentView")))) {
                engines.forEach(AppChainEngine::proposeTick);
                Thread.sleep(25);
            }
            assertThat(engines).allSatisfy(e -> assertThat(e.sequencerStatus().get("currentView")).isEqualTo(1L));
        } finally {
            for (AppChainEngine pairEngine : engines) {
                pairEngine.close();
                pairEngine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            for (AppLedgerStore store : stores) {
                store.close();
            }
        }
    }

    @Test
    void poolWorkNoLeaderCanProposeYetLeavesNoExpiredTimerForLaterSystemWork() throws Exception {
        start();
        AppMessageSigner joining = signer(44);
        Set<String> later = new HashSet<>(members);
        later.add(joining.publicKeyHex());
        group.appendEpoch(5, later, 2);
        pool.add(message(joining, "early", 1));
        tickFor(2 * ROUND_TIMEOUT_MS);
        engine.setSystemWorkProbe(() -> true);
        long probeOn = System.currentTimeMillis();
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(timeoutTargetViews).as("system work gets a full timeout of its own").isEmpty();
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(timeoutSentAt.getFirst() - probeOn).isGreaterThanOrEqualTo(ROUND_TIMEOUT_MS);
    }

    @Test
    void followerWhosePoolDrainedAfterItsVoteKeepsResendingIt() throws Exception {
        start();
        AppMessage work = message(proposer, "work", 1);
        pool.add(work);
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        pool.remove(List.of(work)); // e.g. expired: this member now holds no work of its own
        int sent = timeoutTargetViews.size();
        tickFor(3 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).as("re-sent while view 1 is not installed")
                .hasSizeGreaterThanOrEqualTo(sent + 2).containsOnly(1L);
        assertThat(timeoutBodies).allSatisfy(body -> assertThat(body).isEqualTo(timeoutBodies.getFirst()));
    }

    @Test
    void validMessageBehindManyRefusedOnesIsReachedInOneTickBeforeItExpires() throws Exception {
        // One-second ticks against a ten-second timeout, scaled down: limit 1, 200 ms ticks, 2 s timeout.
        long timeoutMs = 2_000;
        start(1, timeoutMs, new AppMsgPool(100), Map.of());
        for (int index = 1; index <= 20; index++) {
            pool.add(message(proposer, "bad-" + index, index));
        }
        // Pruning one refused message per 200 ms tick would reach the valid one only ~6 s in, after it expired.
        long expiresAt = System.currentTimeMillis() / 1_000 + 5;
        pool.add(signed(proposer, "idle-timer", "valid".getBytes(StandardCharsets.UTF_8), 21, expiresAt));
        long deadline = System.currentTimeMillis() + timeoutMs + 2_500;
        while (System.currentTimeMillis() < deadline && timeoutTargetViews.isEmpty()) {
            engine.proposeTick();
            Thread.sleep(200);
        }
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(timeoutSentAt.getFirst()).isLessThan(expiresAt * 1_000);
        assertThat(pool.size()).isEqualTo(1);
    }

    @Test
    void tickLeftBehindByACommittedNewerTickHandsNoAgeToItsReplacement() throws Exception {
        startWithObservationTicks(ROUND_TIMEOUT_MS);
        pool.add(tick(viewOneLeader, 10));
        Thread.sleep(ROUND_TIMEOUT_MS + 200); // seq 10 waits, unticked, longer than a round timeout
        // A block commits the sender's seq 11 (the leader saw the newer hint); the engine purges seq 10 with it.
        pool.removeFinalized(List.of(tick(viewOneLeader, 11)));
        tickFor(ROUND_TIMEOUT_MS * 6 / 10);
        pool.add(tick(viewOneLeader, 12));
        tickFor(ROUND_TIMEOUT_MS * 7 / 10);
        assertThat(timeoutTargetViews).as("seq 12 is new work, not seq 10's").isEmpty();
        tickFor(ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).as("a dead leader is still replaced once seq 12 aged").containsOnly(1L);
    }

    @Test
    void dueObservationWorkKeepsTheTimerAcrossPooledTickEviction() throws Exception {
        // Above ~60 s backed-off timeouts, a heartbeat tick at an unchanged slot is evicted and re-sent fresh, so
        // no tick ever ages a full timeout. The due work itself (the read-only heartbeat predicate) keeps the timer.
        startWithObservationTicks(ROUND_TIMEOUT_MS);
        engine.setSystemWorkProbe(() -> true);
        long due = System.currentTimeMillis();
        long deadline = due + 3 * ROUND_TIMEOUT_MS;
        long sequence = 1;
        while (System.currentTimeMillis() < deadline && timeoutTargetViews.isEmpty()) {
            AppMessage fresh = tick(viewOneLeader, sequence++);
            pool.add(fresh);
            for (int tick = 0; tick < ROUND_TIMEOUT_MS / 3 / 25; tick++) {
                engine.proposeTick();
                Thread.sleep(25);
            }
            pool.remove(List.of(fresh)); // evicted after its retention, then re-sent as a fresh tick
        }
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(timeoutSentAt.getFirst() - due).isLessThan(ROUND_TIMEOUT_MS + 600);
    }

    @Test
    void selectionThatPrunesWhileNewMessagesArriveKeepsGoingWithinTheTick() throws Exception {
        long timeoutMs = 2_000;
        start(1, timeoutMs, new AppMsgPool(200), Map.of());
        for (int index = 1; index <= 20; index++) {
            pool.add(message(proposer, "bad-" + index, index));
        }
        long expiresAt = System.currentTimeMillis() / 1_000 + 5;
        pool.add(signed(proposer, "idle-timer", "valid".getBytes(StandardCharsets.UTF_8), 21, expiresAt));
        // Every refusal coincides with a newly relayed (also refused) message: the pool size never drops.
        AtomicInteger relayed = new AtomicInteger(100);
        onReject.set(() -> {
            if (relayed.get() < 140) {
                pool.add(message(viewOneLeader, "bad-late-" + relayed.get(), relayed.getAndIncrement()));
            }
        });
        long deadline = System.currentTimeMillis() + timeoutMs + 2_500;
        while (System.currentTimeMillis() < deadline && timeoutTargetViews.isEmpty()) {
            engine.proposeTick();
            Thread.sleep(200);
        }
        assertThat(timeoutTargetViews).containsOnly(1L);
        assertThat(timeoutSentAt.getFirst()).isLessThan(expiresAt * 1_000);
    }

    @Test
    void unlockedFollowerRestartedWithAnEmptyPoolKeepsResendingItsVote() throws Exception {
        start();
        pool.add(message(proposer, "work", 1));
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        byte[] vote = timeoutBodies.getFirst();
        restartEngine(new AppMsgPool(100));
        timeoutBodies.clear();
        timeoutTargetViews.clear();
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(timeoutBodies).as("re-sent promptly after the restart").isNotEmpty();
        tickFor(2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutBodies).hasSizeGreaterThanOrEqualTo(3)
                .allSatisfy(body -> assertThat(body).isEqualTo(vote));
    }

    @Test
    void restoredOwnVoteCompletesAQuorumWithAPeerVoteThatArrivedFirst() throws Exception {
        start();
        pool.add(message(proposer, "work", 1));
        tickFor(ROUND_TIMEOUT_MS + 600);
        assertThat(timeoutTargetViews).containsOnly(1L);
        restartEngine(new AppMsgPool(100));
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1)); // before the restored engine's first tick
        Thread.sleep(100);
        assertThat(engine.sequencerStatus().get("currentView")).as("one vote is no quorum").isEqualTo(0L);
        engine.proposeTick(); // restores the own vote; no further inbound message
        long deadline = System.currentTimeMillis() + ROUND_TIMEOUT_MS / 2;
        while (!Long.valueOf(1).equals(engine.sequencerStatus().get("currentView"))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);
    }

    @Test
    void ownVoteRestoreRetriesAfterAFailedAttempt() throws Exception {
        start();
        pool.add(message(proposer, "work", 1));
        tickFor(ROUND_TIMEOUT_MS + 600);
        byte[] vote = timeoutBodies.getFirst();
        restartEngine(new AppMsgPool(100));
        AtomicInteger contextReads = new AtomicInteger();
        engine.setConsensusContextProvider(height -> {
            if (contextReads.getAndIncrement() == 0) {
                throw new IllegalStateException("context not ready yet");
            }
            return new byte[32];
        });
        timeoutBodies.clear();
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(contextReads.get()).isGreaterThanOrEqualTo(2);
        assertThat(timeoutBodies).as("restored on a later tick and re-sent").isNotEmpty()
                .allSatisfy(body -> assertThat(body).isEqualTo(vote));
    }

    @Test
    void deadLeaderWithOnlyReplacingObservationTicksIsReplacedWithinAboutTwoTimeouts() throws Exception {
        // The pool ages messages by the test's clock, so the hints replace each other every half timeout of it however
        // late this thread runs. The engine's own work clock is real time; it is waited out first.
        AtomicLong poolNanos = new AtomicLong();
        startWithObservationTicks(ROUND_TIMEOUT_MS, new AppMsgPool(100, 4, poolNanos::get));
        long halfTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(ROUND_TIMEOUT_MS / 2);
        long sentAtPoolMillis = -1;
        for (long anchor = 1; anchor <= 8 && sentAtPoolMillis < 0; anchor++) {
            poolNanos.set((anchor - 1) * halfTimeoutNanos);
            // Healthy members keep emitting newer hints; each replaces its sender's previous one.
            for (AppMessageSigner member : List.of(viewOneLeader, self)) {
                assertThat(pool.add(signed(member, ObservationTopics.TICK,
                        new ObservationTick(1, ObservationAnchorType.VERIFIED_L1_SLOT, anchor).encode(), anchor)))
                        .isEqualTo(AppMsgPool.AddResult.ADDED);
            }
            tickOnce();
            if (anchor == 1) {
                Thread.sleep(ROUND_TIMEOUT_MS + 100); // past the engine's real-time clock for the work it now sees
                tickOnce();
            }
            if (!timeoutTargetViews.isEmpty()) {
                sentAtPoolMillis = TimeUnit.NANOSECONDS.toMillis(poolNanos.get());
            }
        }
        assertThat(timeoutTargetViews).containsOnly(1L);
        // The first hint inherited its arrival to every replacement: the vote goes out at the first tick at which it is
        // one round timeout old (the third hint), well within two timeouts. Without the inheritance it never goes out.
        assertThat(sentAtPoolMillis).isEqualTo(ROUND_TIMEOUT_MS);
    }

    // ------------------------------------------------------------------

    private void start() {
        start(10);
    }

    private void start(int maxBlockMessages) {
        start(maxBlockMessages, ROUND_TIMEOUT_MS, new AppMsgPool(100), Map.of());
    }

    private void start(int maxBlockMessages, long roundTimeoutMs, AppMsgPool messages,
                       Map<String, String> settings) {
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(proposer.publicKeyHex())
                .threshold(2)
                .maxBlockMessages(maxBlockMessages)
                .pluginSettings(settings)
                .l1StabilityDepth(settings.isEmpty() ? 0 : 2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        Logger logger = mock(Logger.class);
        ledger = new AppLedgerStore(directory.resolve("ledger").toString(), logger);
        group = new MemberGroup(members, 2);
        startedConfig = config;
        startedTimeoutMs = roundTimeoutMs;
        createEngine(messages);
    }

    /** A fresh engine on the same ledger, as after a process restart. */
    private void restartEngine(AppMsgPool messages) throws Exception {
        engine.close();
        engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        createEngine(messages);
    }

    private void createEngine(AppMsgPool messages) {
        AppChainConfig config = startedConfig;
        pool = messages;
        engine = new AppChainEngine(config, ledger, pool, new Machine(rejectAll, selectionThrows, onReject), self,
                group, new FixedMode(), startedTimeoutMs, config.maxBlockMessages(), config.blockMaxBytes(),
                (topic, body) -> {
                    broadcastTopics.add(topic);
                    if (ConsensusCodec.TOPIC_TIMEOUT.equals(topic)) {
                        timeoutTargetViews.add(CertifiedConsensusCodec.decodeTimeout(body).targetView());
                        timeoutBodies.add(body.clone());
                        timeoutSentAt.add(System.currentTimeMillis());
                    }
                    return null;
                }, mock(Logger.class));
        engine.setMandatoryInputProvider(reference -> {
            mandatoryProviderCalls.incrementAndGet();
            return List.of();
        });
        engine.setObservationResultInputProvider((height, limit) -> {
            resultProviderCalls.incrementAndGet();
            return List.of();
        });
    }

    /** A member of a chain whose observation profile carries slot ticks (logical time v2). */
    private void startWithObservationTicks(long roundTimeoutMs) {
        startWithObservationTicks(roundTimeoutMs, new AppMsgPool(100, 4));
    }

    private void startWithObservationTicks(long roundTimeoutMs, AppMsgPool messages) {
        AppMessageSigner attestor = signer(45);
        ObservationDefinition definition = new ObservationDefinition(1, "delivery", 1, seed(1), seed(2),
                seed(3), seed(4), ObservationReporterMode.ACTIVE_MEMBERS,
                ObservationHashes.activeMemberRuleDigest(), 0, 2, 1, false, "fixture-attested-v1",
                ObservationSourceConfiguration.attestedSourceDigest("source", List.of(attestor.publicKey())),
                "identity-v1", ObservationSettings.ATTESTATION_EVIDENCE, ObservationSettings.EXACT_POLICY,
                seed(6), seed(7), "one-source-v1", "source-version-v1", "digest-v1", 1, 1024, 1024, 1024, 3, 1);
        ObservationProfileV1 profile = new ObservationProfileV1(1, true, 1, 2, 1, 2, 2, 1, 1,
                List.of(definition), 100, 10, 100, 10, 100, 3, 1, 4096, 1024, 8192, 10, 16_384, 2, 20, 3);
        start(10, roundTimeoutMs, messages, Map.of(
                "observations.profile-cbor-hex", HexUtil.encodeHexString(profile.encode()),
                "observations.attestors.delivery", attestor.publicKeyHex(),
                "observations.providers.delivery.source-id", "source"));
    }

    private static AppMessage tick(AppMessageSigner sender, long sequence) {
        return signed(sender, ObservationTopics.TICK,
                new ObservationTick(1, ObservationAnchorType.VERIFIED_L1_SLOT, sequence).encode(), sequence);
    }

    private void installViewOneFromPeers() throws Exception {
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1));
        engine.onConsensusMessage(timeoutFrom(viewOneLeader, 2, 1));
        awaitView(1);
        assertThat(timeoutTargetViews).isEmpty();
    }

    private void awaitView(long view) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!Long.valueOf(view).equals(engine.sequencerStatus().get("currentView"))) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("view " + view + " not installed");
            }
            Thread.sleep(20);
        }
    }

    /**
     * Ticks until the member has sent a timeout, for at most ten seconds: where a test only asks whether the member
     * times out at all, a slow runner must not turn a late timeout into a missing one.
     */
    private void tickUntilATimeoutIsSent() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (timeoutTargetViews.isEmpty() && System.currentTimeMillis() < deadline) {
            engine.proposeTick();
            Thread.sleep(25);
        }
        Thread.sleep(50); // let the engine loop drain the queued ticks
    }

    /** One tick, returning once the engine thread has run it. */
    private void tickOnce() {
        engine.proposeTick();
        engine.heldNextHeightProposalIds(); // read on the engine thread, so after the tick
    }

    private void tickFor(long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            engine.proposeTick();
            Thread.sleep(25);
        }
        Thread.sleep(50); // let the engine loop drain the queued ticks
    }

    private AppMessage timeoutFrom(AppMessageSigner peer, long sequence, long targetView) {
        byte[] context = new byte[32];
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(HEIGHT, targetView, context,
                new byte[0], new byte[0]);
        CertifiedConsensusCodec.Timeout timeout = new CertifiedConsensusCodec.Timeout(HEIGHT, targetView, context,
                new byte[0], new byte[0], peer.sign(digest));
        return signed(peer, ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(timeout), sequence);
    }

    private static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "idle-timer", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        return signed(sender, topic, body, sequence, System.currentTimeMillis() / 1_000 + 600);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence,
                                     long expiresAt) {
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

    private static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    private int seedOf(AppMessageSigner signer) {
        for (int fill = 41; fill <= 43; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    private static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static final class Machine implements AppStateMachine {
        private final AtomicBoolean rejectAll;
        private final AtomicBoolean throwing;
        private final AtomicReference<Runnable> onReject;

        Machine(AtomicBoolean rejectAll, AtomicBoolean throwing, AtomicReference<Runnable> onReject) {
            this.rejectAll = rejectAll;
            this.throwing = throwing;
            this.onReject = onReject;
        }

        @Override
        public String id() {
            return "idle-timer";
        }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            if (throwing.get()) {
                throw new IllegalStateException("admission backend unavailable");
            }
            boolean refused = rejectAll.get()
                    || new String(message.getBody(), StandardCharsets.UTF_8).startsWith("bad");
            if (refused) {
                onReject.get().run();
                return AdmissionResult.reject("rejected at block time");
            }
            return AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer, view v the next v-th member. */
    private static final class FixedMode implements SequencerMode {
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
