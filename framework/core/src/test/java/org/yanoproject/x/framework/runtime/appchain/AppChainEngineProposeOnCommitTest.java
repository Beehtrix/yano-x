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
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.lang.reflect.Field;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Backlog-driven proposing: when a block commits while messages wait, the next height's view-0 leader proposes at
 * once instead of at the next fixed tick. The tests never run the fixed tick except where they call it, so a block
 * after the first can only come from the commit path.
 *
 * <p>Three engines share an in-memory network that delivers every broadcast to the other two in send order. A
 * (sorted first) is the fixed proposer; the block interval is far above every gap the tests accept.
 */
@Timeout(60)
class AppChainEngineProposeOnCommitTest {

    private static final String CHAIN = "propose-on-commit";
    private static final long BLOCK_INTERVAL_MS = 2_000;
    private static final long ROUND_TIMEOUT_MS = 10_000;
    private static final int MAX_BLOCK_MESSAGES = 10;
    private static final int A = 0;
    private static final int B = 1;
    private static final int C = 2;

    @TempDir
    Path directory;

    private final List<AppMessageSigner> signers = new ArrayList<>();
    private final List<AppLedgerStore> ledgers = new ArrayList<>();
    private final AppChainEngine[] engines = new AppChainEngine[3];
    private final AppMsgPool[] pools = new AppMsgPool[3];
    private final List<List<AppMessage>> outbox = List.of(
            new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    /** Per member: height → nanoTime at which the block finalized there. */
    private final List<Map<Long, Long>> finalizedAt = List.of(
            new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    /** Per member: height → nanoTime of its first prepare vote at that height. */
    private final List<Map<Long, Long>> preparedAt = List.of(
            new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    /** Per member: height → wall-clock ms at which the block finalized there (block time is wall-clock ms). */
    private final List<Map<Long, Long>> finalizedAtMs = List.of(
            new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    /** A's proposals: height → nanoTime. */
    private final Map<Long, Long> proposedAt = new ConcurrentHashMap<>();
    private final AtomicInteger mandatoryProviderCalls = new AtomicInteger();
    private final AtomicLong sequence = new AtomicLong(1_000);
    /** Deliveries matching {@link #holdRule}, kept until one matching {@link #releaseRule} has been delivered. */
    private final List<Runnable> held = new CopyOnWriteArrayList<>();
    private volatile Route holdRule = (from, to, envelope) -> false;
    private volatile Route releaseRule = (from, to, envelope) -> false;
    /** Deliveries matching this rule are lost. */
    private volatile Route dropRule = (from, to, envelope) -> false;
    /** Per member: added to the wall clock its engine stamps and judges block time with. */
    private final AtomicLong[] clockOffset = {new AtomicLong(), new AtomicLong(), new AtomicLong()};
    private long intervalMs = BLOCK_INTERVAL_MS;
    private long applySleepMs;
    /** Runs on A's engine thread while A gathers a fresh block's mandatory inputs. */
    private volatile Runnable duringInputGathering = () -> { };
    /** Runs on A's engine thread as A broadcasts each proposal, before any member can vote on it. */
    private volatile java.util.function.LongConsumer onLeaderProposal = height -> { };
    private Set<String> members;
    private long blockMaxBytes;

    @FunctionalInterface
    private interface Route {
        boolean test(int from, int to, AppMessage envelope);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
        for (AppLedgerStore ledger : ledgers) {
            ledger.close();
        }
    }

    @Test
    void explicitZeroMinIntervalProposesABacklogBackToBack() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        fill(A, 3 * MAX_BLOCK_MESSAGES);

        engines[A].proposeTick(); // the only tick in this test
        awaitAll("all three heights finalize on every member", 3);

        for (long height = 1; height < 3; height++) {
            long gapMs = TimeUnit.NANOSECONDS.toMillis(proposedAt.get(height + 1) - finalizedAt.get(A).get(height));
            assertThat(gapMs).as("A proposes height %d right after committing height %d", height + 1, height)
                    .isLessThan(BLOCK_INTERVAL_MS / 4);
        }
        assertThat(blockSizes(A)).containsExactly(MAX_BLOCK_MESSAGES, MAX_BLOCK_MESSAGES, MAX_BLOCK_MESSAGES);
        assertThat(pools[A].size()).isZero();
        sameChain();
    }

    @Test
    void idleChainKeepsTheTickCadence() throws Exception {
        startGroup(2, Map.of());
        fill(A, MAX_BLOCK_MESSAGES / 2);
        engines[A].proposeTick();
        awaitAll("the first block finalizes", 1);

        Thread.sleep(400);
        assertThat(proposedAt).as("an empty pool proposes nothing after the commit").containsOnlyKeys(1L);
        assertThat(mandatoryProviderCalls).as("no proposer pass ran after the commit").hasValue(1);

        pools[A].add(message(signers.get(A), "late", 500));
        Thread.sleep(400);
        assertThat(proposedAt).as("work that arrives after the commit waits for the tick").containsOnlyKeys(1L);
        engines[A].proposeTick();
        awaitAll("the tick proposes it", 2);
        sameChain();
    }

    @Test
    void disabledSettingKeepsTickOnlyProposing() throws Exception {
        startGroup(2, Map.of(AppChainEngine.PROPOSE_ON_COMMIT_SETTING, "false"));
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("the first block finalizes", 1);
        Thread.sleep(400);
        assertThat(proposedAt).containsOnlyKeys(1L);
        assertThat(pools[A].size()).isEqualTo(2 * MAX_BLOCK_MESSAGES);
    }

    @Test
    void minIntervalSpacesBacklogBlocksByTheirTimestamps() throws Exception {
        long minIntervalMs = 300;
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, Long.toString(minIntervalMs)));
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("all three heights finalize without another tick", 3);
        List<AppBlock> blocks = blocks(A);
        for (int index = 1; index < blocks.size(); index++) {
            // The scheduler runs on nanoTime and block time on the wall clock: allow a millisecond of rounding.
            assertThat(blocks.get(index).timestamp() - blocks.get(index - 1).timestamp())
                    .isGreaterThanOrEqualTo(minIntervalMs - 2);
        }
        sameChain();
    }

    /**
     * All-of-three, so C's prepare is needed at every height. The other members' commits and certificates for
     * height 1 reach C only after A's proposal for height 2, so C sees that proposal while height 1 is still open.
     * C holds it and prepares the moment height 1 commits, instead of at the deferral retry 500 ms after it first
     * arrived.
     */
    @Test
    void followerThatSeesTheNextProposalBeforeItCommitsPreparesAsSoonAsItCommits() throws Exception {
        startGroup(3, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        holdRule = (from, to, envelope) -> from != C && to == C && heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        releaseRule = (from, to, envelope) -> from == A && to == C && heightOf(envelope) == 2
                && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("both heights finalize on every member", 2);

        // In nanoseconds: on a fast host C can commit less than a millisecond after A sends the proposal.
        assertThat(finalizedAt.get(C).get(1L) - proposedAt.get(2L))
                .as("C saw the height-2 proposal before it committed height 1")
                .isPositive();
        long commitToPrepareMs = TimeUnit.NANOSECONDS.toMillis(preparedAt.get(C).get(2L) - finalizedAt.get(C).get(1L));
        // Below the 500 ms deferral retry, so the prepare comes from the held proposal released at the commit.
        assertThat(commitToPrepareMs).as("C prepares height 2 right after committing height 1")
                .isLessThan(400);
        sameChain();
    }

    /** Unset, the minimum is block.interval-ms: under light load a backlog still gets about one block per interval. */
    @Test
    void defaultMinIntervalKeepsAboutOneBlockPerIntervalUnderLightLoad() throws Exception {
        long interval = 300;
        startGroup(2, interval, 0, Map.of());
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick(); // the only tick: later blocks come from the commit path
        awaitAll("all three heights finalize without another tick", 3);
        List<AppBlock> blocks = blocks(A);
        for (int index = 1; index < blocks.size(); index++) {
            assertThat(blocks.get(index).timestamp() - blocks.get(index - 1).timestamp())
                    .as("block %d follows its parent by about one interval", index + 1)
                    .isBetween(interval - 2, interval + 250);
        }
        sameChain();
    }

    /** A cycle longer than the interval: the next block follows its parent's commit at once, not at a later tick. */
    @Test
    void defaultMinIntervalProposesAtOnceAfterACycleLongerThanTheInterval() throws Exception {
        long interval = 300;
        startGroup(2, interval, 400, Map.of()); // every member spends 400 ms applying a block
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("all three heights finalize without another tick", 3);
        for (long height = 1; height < 3; height++) {
            // Block time is stamped when A starts the block, before its 400 ms of execution.
            long startMs = ledgers.get(A).block(height + 1).orElseThrow().timestamp();
            assertThat(startMs - finalizedAtMs.get(A).get(height))
                    .as("A starts height %d right after committing height %d", height + 1, height)
                    .isLessThan(150);
        }
        sameChain();
    }

    /**
     * The parent's timestamp can lead this member's clock (another member's faster clock). The wait it implies is
     * clamped to one block interval.
     */
    @Test
    void waitAfterAParentStampedAheadIsClampedToOneInterval() throws Exception {
        long interval = 300;
        startGroup(2, interval, 0, Map.of());
        clockOffset[A].set(3_000); // within the 5 s forward-skew bound of the other members
        // A's clock is right again before height 1 can commit; the committed parent keeps the early stamp.
        onLeaderProposal = height -> clockOffset[A].set(0);
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("both heights finalize without another tick", 2);
        long gapMs = TimeUnit.NANOSECONDS.toMillis(proposedAt.get(2L) - finalizedAt.get(A).get(1L));
        assertThat(gapMs).as("the wait is at most one interval, not until the parent's stamp plus the interval")
                .isLessThan(interval + 250);
        sameChain();
    }

    /**
     * Codex's schedule: A finalizes height 1 with B's commit and proposes height 2, then fails. B and C never commit
     * height 1 themselves; they hold A's height-2 proposal and, once its deferral retry has given up, reach height 1
     * by certified catch-up only. With nothing pooled their timers stay idle, so releasing the held proposal on
     * catch-up is the only way they vote for it.
     */
    @Test
    void heldProposalIsReleasedWhenTheTipAdvancesByCatchUp() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        AtomicBoolean crashed = new AtomicBoolean();
        dropRule = (from, to, envelope) -> crashed.get() && from == A
                || from == A && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()))
                || to == C && !ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        await("A proposes height 2", () -> proposedAt.containsKey(2L));
        crashed.set(true);
        assertThat(engines[B].tipHeight()).isZero();
        assertThat(engines[C].tipHeight()).isZero();
        assertThat(heldProposals(B)).isEqualTo(1);
        assertThat(heldProposals(C)).isEqualTo(1);

        Thread.sleep(15_600); // the bounded deferral retry (15 s) gives up
        assertThat(preparedAt.get(B)).doesNotContainKey(2L);
        byte[] first = AppBlockCodec.serialize(ledgers.get(A).block(1).orElseThrow());
        engines[B].onCertifiedBlocks(List.of(first));
        engines[C].onCertifiedBlocks(List.of(first));
        await("B and C prepare A's height-2 proposal after catching up",
                () -> preparedAt.get(B).containsKey(2L) && preparedAt.get(C).containsKey(2L));
        assertThat(heldProposals(B)).isZero();
        assertThat(heldProposals(C)).isZero();
    }

    /**
     * The leader misses live finality for height 1: B and C finalize it, but no height-1 traffic ever reaches A, so
     * a late certificate cannot commit A's own round. A reaches height 1 by certified catch-up with a backlog still
     * pooled, and must propose height 2 at once, as after a live commit, instead of waiting for the fixed tick
     * (never run here).
     */
    @Test
    void leaderThatCatchesUpACertifiedBlockProposesTheNextHeightAtOnce() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        dropRule = (from, to, envelope) -> to == A && heightOf(envelope) == 1;
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick(); // the only tick in this test
        await("B and C finalize height 1", () -> engines[B].tipHeight() == 1 && engines[C].tipHeight() == 1);
        assertThat(engines[A].tipHeight()).as("A missed live finality").isZero();
        assertThat(proposedAt).containsOnlyKeys(1L);

        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow())));
        await("A proposes height 2 after catching up height 1, without a tick", () -> proposedAt.containsKey(2L));
        long gapMs = TimeUnit.NANOSECONDS.toMillis(proposedAt.get(2L) - finalizedAt.get(A).get(1L));
        assertThat(gapMs).as("A proposes height 2 right after its catch-up commit").isLessThan(BLOCK_INTERVAL_MS / 4);
        awaitAll("height 2 finalizes on every member", 2);
        // The finalization callback runs after the finalized messages leave the pool.
        await("A finalizes height 2", () -> finalizedAt.get(A).containsKey(2L));
        assertThat(pools[A].size()).isZero();
        sameChain();
    }

    /**
     * A restarts on an empty ledger, two heights behind the others, with a backlog. One catch-up batch applies both
     * heights. Only the last applied height proposes: the task queued after height 1 finds the tip moved on.
     */
    @Test
    void leaderThatCatchesUpSeveralBlocksProposesOnlyAfterTheLast() throws Exception {
        Map<String, String> settings = Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        startGroup(2, settings);
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("two heights finalize live", 2);
        await("A finalizes height 2", () -> finalizedAt.get(A).containsKey(2L));
        assertThat(pools[A].size()).isZero();

        engines[A].close();
        engines[A].closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ledgers.get(A).close();
        ledgers.set(A, new AppLedgerStore(directory.resolve("ledger-a-restarted").toString(), mock(Logger.class)));
        createEngine(A, 2, settings);
        proposedAt.clear();
        finalizedAt.get(A).clear();
        int sentBefore = outbox.get(A).size();
        for (int index = 0; index < MAX_BLOCK_MESSAGES / 2; index++) {
            assertThat(pools[A].add(message(signers.get(A), "after-restart" + index, 100 + index)))
                    .isEqualTo(AppMsgPool.AddResult.ADDED);
        }

        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow()),
                AppBlockCodec.serialize(ledgers.get(B).block(2).orElseThrow())));
        awaitAll("height 3 finalizes on every member without a tick", 3);
        await("A finalizes height 3", () -> finalizedAt.get(A).containsKey(3L));
        assertThat(finalizedAt.get(A)).containsOnlyKeys(1L, 2L, 3L);
        assertThat(proposedAt).as("only the last caught-up height proposes").containsOnlyKeys(3L);
        assertThat(outbox.get(A).subList(sentBefore, outbox.get(A).size()).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic()))
                .map(this::heightOf).toList())
                .as("one proposal, for height 3").containsExactly(3L);
        assertThat(pools[A].size()).isZero();
        sameChain();
    }

    /** Certified catch-up clears deferral clocks, as a committed round does; nothing is left behind. */
    @Test
    void catchUpClearsDeferredProposals() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        dropRule = (from, to, envelope) -> to == C && !ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        await("A and B finalize two heights", () -> engines[A].tipHeight() == 2 && engines[B].tipHeight() == 2);
        await("C deferred the height-2 proposal", () -> deferredProposals(C) == 1);

        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(1).orElseThrow()),
                AppBlockCodec.serialize(ledgers.get(A).block(2).orElseThrow())));
        await("C catches up", () -> engines[C].tipHeight() == 2);
        Thread.sleep(700); // past the next deferral retry, which finds the proposal finalized
        assertThat(deferredProposals(C)).isZero();
        sameChain();
    }

    /**
     * A's immediate next block carries its parent's early stamp. C's clock trails by more than the forward-skew
     * bound for a moment: C must not vote yet, and must vote once its clock is within the bound, on the bounded
     * retry, instead of dropping the proposal for good. All-of-three, so the chain needs C's vote.
     */
    @Test
    void proposalAheadOfTheForwardSkewBoundIsRetriedUntilItPasses() throws Exception {
        startGroup(3, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        clockOffset[C].set(-5_300); // 5 s bound: A's stamp is 300 ms past C's limit
        fill(A, MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        await("A proposes height 1", () -> proposedAt.containsKey(1L));
        Thread.sleep(300);
        assertThat(preparedAt.get(C)).as("no vote while the stamp is past the bound").doesNotContainKey(1L);
        clockOffset[C].set(0);
        awaitAll("C votes on a retry and the height finalizes", 1);
        sameChain();
    }

    /**
     * Only a proposal whose envelope sender is its proposer is held; another member cannot fill the hold. C has height
     * 1's round open (it got A's proposal and nothing after it), the parent the hold judges height 2 against (ADR-073
     * D6).
     */
    @Test
    void onlyTheProposersOwnEnvelopeIsHeld() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        dropRule = (from, to, envelope) -> to == C
                && !(heightOf(envelope) == 1 && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic()));
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        await("A and B finalize two heights", () -> engines[A].tipHeight() == 2 && engines[B].tipHeight() == 2);
        AppMessage genuine = outbox.get(A).stream().filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(
                envelope.getTopic()) && heightOf(envelope) == 2).findFirst().orElseThrow();
        AppMessage relabelled = signed(signers.get(B), ConsensusCodec.TOPIC_PROPOSE, genuine.getBody(), 9_999);

        engines[C].onConsensusMessage(relabelled);
        await("C deferred the relabelled proposal", () -> deferredProposals(C) == 1);
        assertThat(heldProposals(C)).as("B's envelope for A's block").isZero();
        engines[C].onConsensusMessage(genuine);
        await("C deferred the genuine proposal", () -> deferredProposals(C) == 2);
        assertThat(heldProposals(C)).isEqualTo(1);
    }

    /** The derived minimum follows any block interval; only an explicit minimum is bounded by 600,000 ms. */
    @Test
    void unsetMinIntervalFollowsABlockIntervalAboveTenMinutes() {
        startGroup(2, 900_000, 0, Map.of());
        assertThat(engines).doesNotContainNull();
        assertThatThrownBy(() -> createEngine(A, 2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "600001")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(AppChainEngine.MIN_INTERVAL_SETTING);
    }

    /**
     * A leader stamps height 1 with a clock 3 s fast, then its clock steps back 6 s. The next block would carry the
     * parent's stamp, more than the 5 s forward-skew bound ahead of the leader's own clock. The leader must not
     * propose it, on the commit path or on a tick, until its clock is back within the bound.
     */
    @Test
    void leaderWhoseClockSteppedBackDoesNotProposePastItsOwnForwardSkewBound() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        clockOffset[A].set(3_000);
        onLeaderProposal = height -> {
            if (height == 1) {
                clockOffset[A].set(-3_000);
            }
        };
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("height 1 finalizes", 1);
        engines[A].proposeTick();
        Thread.sleep(500);
        assertThat(proposedAt).as("no proposal while the parent's stamp is past the leader's own bound")
                .containsOnlyKeys(1L);

        clockOffset[A].set(0);
        engines[A].proposeTick();
        awaitAll("the leader proposes once its clock is within the bound", 2);
        sameChain();
    }

    /**
     * Time spent gathering inputs must not age a fresh block: A stamps it from a clock sample taken after the
     * inputs, so voters with a backward-skew bound judge the time it is actually proposed. A's clock advances 1 s
     * while its input provider runs.
     */
    @Test
    void freshBlockIsStampedAfterItsInputsAreGathered() throws Exception {
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, "0"));
        duringInputGathering = () -> clockOffset[A].addAndGet(1_000);
        fill(A, MAX_BLOCK_MESSAGES);
        long beforeTick = System.currentTimeMillis();
        engines[A].proposeTick();
        awaitAll("height 1 finalizes", 1);
        assertThat(ledgers.get(A).block(1).orElseThrow().timestamp())
                .as("stamped from the clock sampled after input gathering")
                .isGreaterThanOrEqualTo(beforeTick + 1_000);
        sameChain();
    }

    private int heldProposals(int member) {
        return engineMapSize(member, "nextHeightProposals");
    }

    private int deferredProposals(int member) {
        return engineMapSize(member, "deferredProposals");
    }

    /** Reads an event-loop map's size on the engine's own thread. */
    private int engineMapSize(int member, String name) {
        try {
            Field field = AppChainEngine.class.getDeclaredField(name);
            field.setAccessible(true);
            Field executor = AppChainEngine.class.getDeclaredField("executor");
            executor.setAccessible(true);
            return ((ScheduledExecutorService) executor.get(engines[member]))
                    .submit(() -> ((Map<?, ?>) field.get(engines[member])).size()).get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void awaitAll(String what, long height) throws InterruptedException {
        await(what, () -> Arrays.stream(engines).allMatch(engine -> engine.tipHeight() >= height));
    }

    private void sameChain() {
        long tip = ledgers.get(A).tipHeight();
        for (int member = 1; member < 3; member++) {
            assertThat(ledgers.get(member).tipHeight()).isEqualTo(tip);
            assertThat(ledgers.get(member).tipHash()).isEqualTo(ledgers.get(A).tipHash());
        }
    }

    private List<AppBlock> blocks(int member) {
        List<AppBlock> blocks = new ArrayList<>();
        for (long height = 1; height <= ledgers.get(member).tipHeight(); height++) {
            blocks.add(ledgers.get(member).block(height).orElseThrow());
        }
        return blocks;
    }

    private List<Integer> blockSizes(int member) {
        return blocks(member).stream().map(block -> block.messages().size()).toList();
    }

    private void fill(int member, int count) {
        for (int index = 0; index < count; index++) {
            assertThat(pools[member].add(message(signers.get(member), "m" + index, index + 1)))
                    .isEqualTo(AppMsgPool.AddResult.ADDED);
        }
    }

    private long heightOf(AppMessage envelope) {
        return switch (envelope.getTopic()) {
            case ConsensusCodec.TOPIC_PROPOSE ->
                    AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes).height();
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.decodeVote(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_CERT -> ConsensusCodec.decodeCertNotice(envelope.getBody()).height();
            default -> -1;
        };
    }

    private void startGroup(int threshold, long blockIntervalMs, long applySleep, Map<String, String> settings) {
        intervalMs = blockIntervalMs;
        applySleepMs = applySleep;
        startGroup(threshold, settings);
    }

    private void startGroup(int threshold, Map<String, String> settings) {
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex())).toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            ledgers.add(new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class)));
            createEngine(member, threshold, settings);
        }
    }

    private void createEngine(int member, int threshold, Map<String, String> settings) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(signers.get(A).publicKeyHex())
                .threshold(threshold)
                .blockIntervalMs(intervalMs)
                .pluginSettings(settings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        blockMaxBytes = config.blockMaxBytes();
        pools[member] = new AppMsgPool(100);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], new Machine(applySleepMs),
                self,
                new MemberGroup(members, threshold), new FixedMode(), ROUND_TIMEOUT_MS, MAX_BLOCK_MESSAGES,
                config.blockMaxBytes(), (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    sent(member, envelope);
                    return envelope;
                }, mock(Logger.class));
        // Proposals are routed and decoded as full blocks: the full-proposal path the ADR-070 D2 fallback still uses.
        engines[member].forceFullFallbackForTesting(true);
        engines[member].setWallClock(() -> System.currentTimeMillis() + clockOffset[member].get());
        engines[member].setOnBlockFinalized(
                (block, hash) -> {
                    finalizedAt.get(member).putIfAbsent(block.height(), System.nanoTime());
                    finalizedAtMs.get(member).putIfAbsent(block.height(), System.currentTimeMillis());
                });
        if (member == A) {
            engines[member].setMandatoryInputProvider(reference -> {
                mandatoryProviderCalls.incrementAndGet();
                duringInputGathering.run();
                return List.of();
            });
        }
    }

    /** Records and delivers one broadcast to the other members, in send order unless the hold rule keeps it. */
    private void sent(int from, AppMessage envelope) {
        outbox.get(from).add(envelope);
        long now = System.nanoTime();
        long height = heightOf(envelope);
        if (from == A && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
            proposedAt.putIfAbsent(height, now);
            onLeaderProposal.accept(height);
        }
        if (ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())) {
            preparedAt.get(from).putIfAbsent(height, now);
        }
        for (int to = 0; to < 3; to++) {
            if (to == from) {
                continue;
            }
            AppChainEngine target = engines[to];
            if (dropRule.test(from, to, envelope)) {
                continue;
            }
            if (holdRule.test(from, to, envelope)) {
                held.add(() -> target.onConsensusMessage(envelope));
                continue;
            }
            target.onConsensusMessage(envelope);
            if (releaseRule.test(from, to, envelope)) {
                held.forEach(Runnable::run); // queued behind the release message on the target's event loop
                held.clear();
            }
        }
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(5);
        }
    }

    private static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "orders", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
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

    private static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    private static int seedOf(AppMessageSigner signer) {
        for (int fill = 91; fill <= 93; fill++) {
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

    /** Applies nothing, after {@code sleepMs} of simulated execution per block. */
    private record Machine(long sleepMs) implements AppStateMachine {
        @Override
        public String id() {
            return "propose-on-commit";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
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
