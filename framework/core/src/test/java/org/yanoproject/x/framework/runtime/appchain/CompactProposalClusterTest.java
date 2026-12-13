package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-070's first release on three engines (A leads view 0, B view 1, C view 2): compact proposals, the byte-exact
 * rebuild, need-full and its single answer, the pacemaker rule, early votes, the vote-lock batch, re-proposals, the
 * size bounds and mixed formats.
 */
@Timeout(120)
class CompactProposalClusterTest {

    private static final String COMPACT = ConsensusCodec.TOPIC_PROPOSE_COMPACT;
    private static final String FULL = ConsensusCodec.TOPIC_PROPOSE;
    private static final String NEED_FULL = ConsensusCodec.TOPIC_NEED_FULL;

    @TempDir
    Path directory;

    private EngineCluster cluster;
    private final long expiresAt = System.currentTimeMillis() / 1_000 + 600;
    private final AtomicLong injectedSequence = new AtomicLong(900_000);

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
            cluster.assertOneExecutionAtATime();
        }
    }

    private EngineCluster compactCluster() {
        cluster = new EngineCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        return cluster;
    }

    // ------------------------------------------------------------------ the normal path, D10, D14

    /**
     * Every member rebuilds from its pool, so no body travels twice and nobody asks for a full proposal. Before a
     * member's prepare leaves, its vote lock, compact envelope and full bytes are durable; before the leader's compact
     * proposal leaves, its lock and full bytes are (D10). Stored blocks are byte-identical (I5), the full bytes go with
     * the vote lock two heights below the tip (#137), and every D14 counter is reported.
     */
    @Test
    void membersRebuildFromTheirPoolsAndStoreTheSameBlocks() throws Exception {
        compactCluster().start();
        List<String> violations = new CopyOnWriteArrayList<>();
        cluster.onSend = sent -> {
            String topic = sent.envelope().getTopic();
            AppLedgerStore ledger = cluster.ledgers.get(sent.from());
            if (COMPACT.equals(topic)) {
                long height = cluster.heightOf(sent.envelope());
                if (ledger.prepareVoteLock(height).isEmpty()
                        || ledger.metaBytes(AppLedgerStore.lockedValueKey(height)) == null) {
                    violations.add("leader " + sent.from() + " sent a compact proposal at " + height
                            + " before its lock and full bytes were durable");
                }
            } else if (ConsensusCodec.TOPIC_PREPARE.equals(topic) && sent.from() != A) {
                long height = cluster.heightOf(sent.envelope());
                boolean compactLock = ledger.voteLockEnvelope(height).map(ConsensusCodec::decodeEnvelope)
                        .map(envelope -> COMPACT.equals(envelope.getTopic())).orElse(false);
                if (!compactLock || ledger.prepareVoteLock(height).isEmpty()
                        || ledger.metaBytes(AppLedgerStore.lockedValueKey(height)) == null) {
                    violations.add("member " + sent.from() + " prepared at " + height
                            + " before its lock, compact envelope and full bytes were durable");
                }
            }
        };
        put(1, 30, A, B, C);
        cluster.startTicking(50);
        cluster.sameChain();
        assertThat(violations).isEmpty();
        long tip = cluster.ledgers.get(A).tipHeight();
        assertThat(tip).isGreaterThanOrEqualTo(3);
        assertThat(sentBy(A, COMPACT)).isNotEmpty();
        assertThat(sentBy(A, FULL)).as("no full proposal and no need-full answer").isEmpty();
        assertThat(sentBy(B, NEED_FULL)).isEmpty();
        assertThat(sentBy(C, NEED_FULL)).isEmpty();
        assertSameStoredBlocks();
        for (int member : new int[]{B, C}) {
            Map<String, Object> status = compactStatus(member);
            assertThat((Long) status.get("rebuilt")).isEqualTo(tip);
            assertThat(status.get("needFullSent")).isEqualTo(0L);
            assertThat(status.get("bodiesMissing")).isEqualTo(0L);
            assertThat((Long) status.get("prepares")).isEqualTo(tip);
        }
        Map<String, Object> leader = compactStatus(A);
        assertThat(leader.get("format")).isEqualTo("compact");
        assertThat((Long) leader.get("sent")).isEqualTo(tip);
        assertThat((Long) leader.get("egressCompactBytes")).isPositive();
        assertThat(leader).containsKeys("received", "rebuilt", "bodiesMissing", "bodiesMissingBytes",
                "bodiesArrivedDuringWait", "rebuildMs", "authDigestMismatches", "needFullSent", "completedByFull",
                "rejected", "prepares", "proposalToPrepareMs", "earlyVotes", "sent", "formatFallbacks",
                "egressCompactBytes", "egressPrefilledBytes", "egressNeedFullBytes", "needFullReceived",
                "needFullAnswered", "lastBlock");
        for (long height = 1; height <= tip; height++) {
            for (int member = 0; member < 3; member++) {
                AppLedgerStore ledger = cluster.ledgers.get(member);
                boolean retained = height > tip - ConsensusRecordKeys.RETAINED_HEIGHTS;
                assertThat(ledger.metaBytes(AppLedgerStore.lockedValueKey(height)) != null)
                        .as("member %d keeps the full bytes at %d with its lock", member, height).isEqualTo(retained);
                assertThat(ledger.prepareVoteLock(height).isPresent()).isEqualTo(retained);
            }
        }
        cluster.assertVotesAttestCommittedParents();
    }

    /**
     * A compact leader selects exactly as a full one does: within its node-local {@code block.proposer-max-messages}
     * (#182). The compact form only changes how the selected block travels.
     */
    @Test
    void aCompactLeaderSelectsWithinItsProposerCap() throws Exception {
        compactCluster();
        cluster.set(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "3", A);
        cluster.start();
        put(1, 8, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes", 1);
        CompactProposalCodec.Compact first = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        assertThat(first.messageCount()).as("the compact proposal carries the capped selection").isEqualTo(3);
        assertThat(cluster.ledgers.get(B).block(1).orElseThrow().messages()).hasSize(3);
        assertSameStoredBlocks();
    }

    // ------------------------------------------------------------------ D8, T20, I8, I10, I11

    /**
     * C misses one body. It waits W for gossip, then floods one need-full; A answers once with today's full proposal
     * over the same bytes, which completes C's rebuild. B, which rebuilt, drops the answer at the echo guard and votes
     * once. A second need-full for the same block is not answered again. A's bytes for the block stay within one full
     * and one compact proposal (I8).
     */
    @Test
    void aMissingBodyWaitsThenAsksOnceAndTheProposerAnswersOnce() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.roundTimeoutMs = 4_000;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "10");
        cluster.start();
        put(1, 5, A, B, C);
        put(6, 1, A, B); // C never receives this body
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes with C's vote", 1);

        long needFull = sentBy(C, NEED_FULL).size();
        assertThat(needFull).as("one need-full from C").isEqualTo(1);
        assertThat(sentBy(B, NEED_FULL)).isEmpty();
        List<AppMessage> answers = sentBy(A, FULL);
        assertThat(answers).as("one full answer").hasSize(1);
        byte[] compact = sentBy(A, COMPACT).getFirst().getBody();
        assertThat(answers.getFirst().getBody()).isEqualTo(AppBlockCodec.serialize(
                cluster.ledgers.get(A).block(1).orElseThrow().withCert(FinalityCert.empty())));
        assertThat((long) compact.length + answers.getFirst().getBody().length)
                .as("I8: at most one full and one compact proposal per block")
                .isLessThanOrEqualTo(compact.length + (long) answers.getFirst().getBody().length);
        assertThat(cluster.preparedHashes(B, 1, 0)).hasSize(1);
        assertThat(sentBy(B, ConsensusCodec.TOPIC_PREPARE)).as("B votes once").hasSize(1);
        Map<String, Object> c = compactStatus(C);
        assertThat(c.get("needFullSent")).isEqualTo(1L);
        assertThat(c.get("completedByFull")).isEqualTo(1L);
        assertThat(c.get("bodiesMissing")).isEqualTo(1L);
        assertThat(compactStatus(A).get("needFullAnswered")).isEqualTo(1L);
        assertSameStoredBlocks();
    }

    /** I10: a member whose need-full is never answered asks exactly once per block, however long it waits. */
    @Test
    void aMemberAsksOncePerBlock() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.roundTimeoutMs = 4_000;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "10");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B);
        cluster.dropRule = (from, to, envelope) -> to == C && FULL.equals(envelope.getTopic());
        cluster.engines[A].proposeTick();
        await("C asks", () -> sentBy(C, NEED_FULL).size() == 1);
        Thread.sleep(1_500); // about 30 more polls
        assertThat(sentBy(C, NEED_FULL)).as("exactly one need-full from C").hasSize(1);
        assertThat(sentBy(B, NEED_FULL)).isEmpty();
        assertThat(compactStatus(C).get("needFullSent")).isEqualTo(1L);
    }

    /**
     * D8: only a block sent compact is answered. A takes the full fallback (D2); a need-full naming its open round's
     * block is not answered, so the full proposal is never broadcast twice.
     */
    @Test
    void aFullProposalIsNeverRebroadcastForANeedFull() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.start();
        cluster.engines[A].forceFullFallbackForTesting(true);
        put(1, 3, A, B, C);
        cluster.dropRule = (from, to, envelope) -> from == C || to == C;
        cluster.engines[A].proposeTick();
        await("A proposed in full", () -> sentBy(A, FULL).size() == 1);
        byte[] blockHash = AppBlockCodec.blockHash(AppBlockCodec.deserializeCanonical(
                sentBy(A, FULL).getFirst().getBody(), cluster.blockMaxBytes));
        cluster.engines[A].onConsensusMessage(injected(B, NEED_FULL, CompactProposalCodec.encodeNeedFull(
                new CompactProposalCodec.NeedFull(1, 0, blockHash))));
        await("A saw the request", () -> compactStatus(A).get("needFullReceived").equals(1L));
        Thread.sleep(200);
        assertThat(sentBy(A, FULL)).as("no second full broadcast").hasSize(1);
        assertThat(compactStatus(A).get("needFullAnswered")).isEqualTo(0L);
    }

    /** I11: the proposer answers a second need-full for the same block (from another member) not again. */
    @Test
    void theProposerAnswersEachBlockOnce() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 4, A, B);
        put(5, 1, A); // neither B nor C holds it
        cluster.dropRule = (from, to, envelope) -> FULL.equals(envelope.getTopic()); // answers reach nobody
        cluster.engines[A].proposeTick();
        await("A proposed", () -> !sentBy(A, COMPACT).isEmpty());
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        byte[] request = CompactProposalCodec.encodeNeedFull(
                new CompactProposalCodec.NeedFull(1, 0, compact.blockHash()));
        cluster.engines[A].onConsensusMessage(injected(B, NEED_FULL, request));
        cluster.engines[A].onConsensusMessage(injected(C, NEED_FULL, request));
        cluster.engines[A].onConsensusMessage(injected(B, NEED_FULL, request));
        await("A answered", () -> compactStatus(A).get("needFullReceived").equals(3L));
        assertThat(sentBy(A, FULL)).as("one answer for three requests").hasSize(1);
        assertThat(compactStatus(A).get("needFullAnswered")).isEqualTo(1L);
    }

    /**
     * D4 step 4: a rebuilt block whose L1 reference is still ahead of C's L1 view is deferred, not rejected. The retry
     * of the same envelope judges the kept rebuild again once C's view catches up, and C votes (the threshold needs
     * every member).
     */
    @Test
    void aRebuiltBlockWithAnL1ReferenceAheadIsRetriedNotRejected() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.configCustomizer = builder -> builder.l1StabilityDepth(1);
        cluster.start();
        byte[] l1Hash = new byte[32];
        java.util.Arrays.fill(l1Hash, (byte) 5);
        java.util.concurrent.atomic.AtomicInteger aheadChecks = new java.util.concurrent.atomic.AtomicInteger();
        for (int member = 0; member < 3; member++) {
            int self = member;
            cluster.engines[member].setL1RefSupplier(() -> new AppChainEngine.L1Ref(100, l1Hash));
            cluster.engines[member].setL1RefValidator((slot, hash) -> self == C && aheadChecks.incrementAndGet() <= 2
                    ? AppChainEngine.L1RefVerdict.AHEAD : AppChainEngine.L1RefVerdict.OK);
        }
        put(1, 3, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes with C's vote", 1);
        assertThat(aheadChecks.get()).as("C deferred on its L1 view first").isGreaterThan(2);
        assertThat(rejected(C, "judged")).isZero();
        assertThat(compactStatus(C).get("rebuilt")).isEqualTo(1L);
        assertSameStoredBlocks();
    }

    /**
     * D8 after a restart: A proposed compact, restarted, and re-opened its round from the re-gossip of its own locked
     * compact envelope (a round not marked as sent compact). A need-full for that block is answered from A's durable
     * compact lock, and the block finalizes with C's vote.
     */
    @Test
    void aRestartedProposerAnswersNeedFullFromItsDurableLock() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B); // C never receives this body
        cluster.engines[A].proposeTick();
        await("C waits for a body", () -> compactStatus(C).get("received").equals(1L));
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        cluster.restart(A);
        cluster.startTicking(50);
        await("A re-opens its round from its own locked envelope", () ->
                compactStatus(A).get("rebuilt").equals(1L));
        assertThat(sentBy(A, FULL)).isEmpty();
        byte[] locked = cluster.ledgers.get(A).metaBytes(AppLedgerStore.lockedValueKey(1));
        assertThat(locked).isNotNull();
        cluster.engines[A].onConsensusMessage(injected(C, NEED_FULL, CompactProposalCodec.encodeNeedFull(
                new CompactProposalCodec.NeedFull(1, 0, compact.blockHash()))));
        await("A answers from its durable lock", () -> sentBy(A, FULL).size() == 1);
        assertThat(sentBy(A, FULL).getFirst().getBody()).isEqualTo(locked);
        cluster.awaitAll("height 1 finalizes with C's vote", 1);
        assertThat(compactStatus(C).get("completedByFull")).isEqualTo(1L);
        assertSameStoredBlocks();
    }

    /**
     * D10 with #137: a start deletes the full bytes at or below the tip minus RETAINED_HEIGHTS, where the vote lock and
     * its envelope go, and keeps those of the two newest committed heights and above the tip.
     */
    @Test
    void aStartSweepsCommittedLockedValues() throws Exception {
        compactCluster().start();
        for (int height = 1; height <= 3; height++) {
            put(height * 10, 1, A, B, C);
            cluster.engines[A].proposeTick();
            cluster.awaitAll("height " + height + " finalizes", height);
        }
        cluster.stop(B);
        AppLedgerStore ledger = cluster.ledgers.get(B);
        long tip = ledger.tipHeight();
        ledger.metaPutBytesSync(AppLedgerStore.lockedValueKey(tip - 2), new byte[]{1});
        ledger.metaPutBytesSync(AppLedgerStore.lockedValueKey(tip - 1), new byte[]{2});
        ledger.metaPutBytesSync(AppLedgerStore.lockedValueKey(tip + 2), new byte[]{5});
        ledger.close();
        cluster.openLedger(B);
        cluster.createEngine(B);
        assertThat(cluster.ledgers.get(B).metaBytes(AppLedgerStore.lockedValueKey(tip - 2))).isNull();
        assertThat(cluster.ledgers.get(B).metaBytes(AppLedgerStore.lockedValueKey(tip - 1))).isEqualTo(new byte[]{2});
        assertThat(cluster.ledgers.get(B).metaBytes(AppLedgerStore.lockedValueKey(tip + 2))).isEqualTo(new byte[]{5});
    }

    /**
     * Codex/Fable triage: the full bytes are not deleted when their height commits. Locked at h and committed, they
     * are still there with the vote lock when the tip is h + 1 (so a resync sidecar exported from that store carries
     * the lock with its bytes), and both go in the batch that commits h + 2.
     */
    @Test
    void theFullBytesOfALockStayWithTheLockUntilItsHeightIsTwoBelowTheTip() throws Exception {
        compactCluster().start();
        put(10, 1, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes", 1);
        put(20, 1, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 2 finalizes", 2);
        for (int member = 0; member < 3; member++) {
            AppLedgerStore ledger = cluster.ledgers.get(member);
            assertThat(ledger.prepareVoteLock(1)).as("member %d's lock at 1", member).isPresent();
            assertThat(ledger.metaBytes(AppLedgerStore.lockedValueKey(1))).as("member %d's full bytes at 1", member)
                    .isNotNull();
        }
        put(30, 1, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 3 finalizes", 3);
        for (int member = 0; member < 3; member++) {
            int self = member;
            await("lock and bytes at 1 go together", () -> cluster.ledgers.get(self).prepareVoteLock(1).isEmpty()
                    && cluster.ledgers.get(self).metaBytes(AppLedgerStore.lockedValueKey(1)) == null);
        }
    }

    /**
     * D8 after a crash between the leader's lock batch (lock and full bytes) and its envelope write: after the restart
     * A holds no envelope to re-gossip, yet a need-full for its block is answered from its locked full bytes.
     */
    @Test
    void aLeaderThatCrashedBeforeItsEnvelopeWriteStillAnswersNeedFull() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B); // C never receives this body
        cluster.engines[A].proposeTick();
        await("C waits for a body", () -> compactStatus(C).get("received").equals(1L));
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        cluster.stop(A);
        AppLedgerStore ledger = cluster.ledgers.get(A);
        ledger.metaDeleteSync("vote_lock_env_1"); // the crash came before the envelope write
        assertThat(ledger.voteLockEnvelope(1)).isEmpty();
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(1));
        assertThat(locked).isNotNull();
        ledger.close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.engines[A].onConsensusMessage(injected(C, NEED_FULL, CompactProposalCodec.encodeNeedFull(
                new CompactProposalCodec.NeedFull(1, 0, compact.blockHash()))));
        await("A answers from its locked full bytes", () -> sentBy(A, FULL).size() == 1);
        assertThat(sentBy(A, FULL).getFirst().getBody()).isEqualTo(locked);
        await("C prepares the answered block", () -> !cluster.preparedHashes(C, 1, 0).isEmpty());
        assertThat(cluster.preparedHashes(C, 1, 0)).containsExactly(HexUtil.encodeHexString(compact.blockHash()));
        assertThat(compactStatus(C).get("completedByFull")).isEqualTo(1L);
    }

    /**
     * Codex/Fable triage: a leader's compact lock is written without an envelope (its envelope follows the broadcast).
     * The lock batch deletes the envelope key, so a full envelope left from an earlier round at the height never marks
     * the new compact lock as sent in full: after a crash before the envelope write and a restart, need-full is
     * answered.
     */
    @Test
    void aStaleFullEnvelopeNeverHidesACompactLockFromNeedFull() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B); // C never receives this body
        cluster.engines[A].proposeTick();
        await("C waits for a body", () -> compactStatus(C).get("received").equals(1L));
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        cluster.stop(A);
        AppLedgerStore ledger = cluster.ledgers.get(A);
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(1));
        AppLedgerStore.PrepareVoteLock lock = ledger.prepareVoteLock(1).orElseThrow();
        // A full envelope locked at this height in an earlier round, then the compact lock batch (no envelope) and a
        // crash before its envelope write.
        ledger.putVoteLockEnvelope(1, ConsensusCodec.encodeEnvelope(EngineCluster.signed(cluster.signers.get(A),
                ConsensusCodec.TOPIC_PROPOSE, new byte[]{1, 2, 3}, 777)));
        ledger.putVoteLockWithValue(1, lock.view(), lock.blockHash(), null, locked);
        assertThat(ledger.voteLockEnvelope(1)).as("the lock batch removed the stale envelope").isEmpty();
        ledger.close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.engines[A].onConsensusMessage(injected(C, NEED_FULL, CompactProposalCodec.encodeNeedFull(
                new CompactProposalCodec.NeedFull(1, 0, compact.blockHash()))));
        await("A answers from its locked full bytes", () -> sentBy(A, FULL).size() == 1);
        assertThat(sentBy(A, FULL).getFirst().getBody()).isEqualTo(locked);
    }

    /**
     * A member's mandatory L1 observation prefix is still being produced when the proposal arrives (AHEAD): the
     * rebuilt block is retried, not rejected, and the member votes once its observation is ready.
     */
    @Test
    void aRebuiltBlockWhoseObservationPrefixIsAheadIsRetriedNotRejected() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.configCustomizer = builder -> builder.l1StabilityDepth(1);
        cluster.start();
        java.util.concurrent.atomic.AtomicInteger aheadChecks = new java.util.concurrent.atomic.AtomicInteger();
        for (int member = 0; member < 3; member++) {
            int self = member;
            withL1(member);
            cluster.engines[member].setObservationPrefixValidator((context, certified) ->
                    self == C && !certified && aheadChecks.incrementAndGet() <= 2
                            ? AppChainEngine.L1RefVerdict.AHEAD : AppChainEngine.L1RefVerdict.OK);
        }
        put(1, 3, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes with C's vote", 1);
        assertThat(aheadChecks.get()).as("C waited for its observation first").isGreaterThan(2);
        assertThat(rejected(C, "judged")).isZero();
        assertSameStoredBlocks();
    }

    /**
     * D2 with the seam off: a block of one L1 observation, which only the leader holds, goes inline, so its compact
     * form is larger than the block. The leader sends the full proposal and counts a format fallback.
     */
    @Test
    void aBlockOfInlineObservationsGoesFullBecauseCompactIsLarger() throws Exception {
        compactCluster();
        cluster.configCustomizer = builder -> builder.l1StabilityDepth(1);
        cluster.start();
        org.yanoproject.x.framework.api.appchain.l1view.L1Observation observation =
                org.yanoproject.x.framework.api.appchain.l1view.L1Observation.transaction("observer",
                        EngineCluster.seed(61), 0, 50, EngineCluster.seed(62), new byte[]{7});
        java.util.concurrent.atomic.AtomicBoolean offered = new java.util.concurrent.atomic.AtomicBoolean();
        for (int member = 0; member < 3; member++) {
            withL1(member);
        }
        cluster.engines[A].setMandatoryInputProvider(reference -> offered.compareAndSet(false, true)
                ? List.of(EngineCluster.signed(signer(A), observation.topic(), observation.encode(), 0))
                : List.of());
        cluster.engines[A].proposeTick();
        await("A proposes", () -> !sentBy(A, FULL).isEmpty());
        assertThat(sentBy(A, COMPACT)).as("compact is not smaller").isEmpty();
        assertThat(compactStatus(A).get("formatFallbacks")).isEqualTo(1L);
        assertThat(AppBlockCodec.deserializeCanonical(sentBy(A, FULL).getFirst().getBody(), cluster.blockMaxBytes)
                .messages()).hasSize(1);
    }

    /** A stable L1 reference at slot 100 that every check accepts, on {@code member}. */
    private void withL1(int member) {
        cluster.engines[member].setL1RefSupplier(() -> new AppChainEngine.L1Ref(100, EngineCluster.seed(63)));
        cluster.engines[member].setL1RefValidator((slot, hash) -> AppChainEngine.L1RefVerdict.OK);
        cluster.engines[member].setObservationValidator((sequenced, history) -> AppChainEngine.L1RefVerdict.OK);
        cluster.engines[member].setObservationPrefixValidator((context, certified) -> AppChainEngine.L1RefVerdict.OK);
    }

    // ------------------------------------------------------------------ D3: the auth digest

    /**
     * C's pool holds a copy of one block message with the same id and size but other (valid) signature bytes. The
     * auth digest does not match, so C asks for the full proposal at once, without the gossip wait, and votes on the
     * proposal's exact bytes: every member stores the same block (I1, I5).
     */
    @Test
    void anAuthDigestMismatchAsksForTheFullProposalAtOnce() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        AppMessage original = message(1);
        cluster.pools[A].add(original);
        cluster.pools[B].add(original);
        cluster.pools[C].add(CompactProposalCodecTest.resigned(original, EngineCluster.seed(
                EngineCluster.seedOf(cluster.signers.get(A)))));
        put(2, 3, A, B, C);
        long start = System.currentTimeMillis();
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 finalizes with C's vote", 1);
        assertThat(System.currentTimeMillis() - start).as("no gossip wait (W is the whole round)")
                .isLessThan(cluster.roundTimeoutMs / 2);
        assertThat(compactStatus(C).get("authDigestMismatches")).isEqualTo(1L);
        assertThat(sentBy(C, NEED_FULL)).hasSize(1);
        assertSameStoredBlocks();
        AppMessage stored = cluster.ledgers.get(C).block(1).orElseThrow().messages().stream()
                .filter(m -> m.getMessageIdHex().equals(original.getMessageIdHex())).findFirst().orElseThrow();
        assertThat(stored.getAuthProof()).isEqualTo(original.getAuthProof());
    }

    // ------------------------------------------------------------------ D4 step 3

    /** A full proposal for the block being rebuilt completes the rebuild; nothing is asked for. */
    @Test
    void aFullProposalMidRebuildCompletesIt() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B);
        cluster.engines[A].proposeTick();
        await("C waits for a body", () -> compactStatus(C).get("received").equals(1L));
        byte[] full = cluster.ledgers.get(A).metaBytes(AppLedgerStore.lockedValueKey(1));
        assertThat(full).isNotNull();
        cluster.engines[C].onConsensusMessage(injected(A, FULL, full));
        cluster.awaitAll("height 1 finalizes", 1);
        assertThat(compactStatus(C).get("completedByFull")).isEqualTo(1L);
        assertThat(sentBy(C, NEED_FULL)).isEmpty();
        assertSameStoredBlocks();
    }

    /** I10: while one compact proposal at (height, view) is being rebuilt, another for the same pair is ignored. */
    @Test
    void oneRebuildPerHeightAndView() throws Exception {
        compactCluster();
        cluster.threshold = 3;
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B);
        cluster.engines[A].proposeTick();
        await("C rebuilds", () -> compactStatus(C).get("received").equals(1L));
        CompactProposalCodec.Compact first = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(),
                cluster.blockMaxBytes);
        AppBlock header = first.header();
        AppBlock other = new AppBlock(header.version(), header.chainId(), header.height(),
                header.consensusContextDigest(), header.view(), header.prevHash(), header.l1Slot(),
                header.l1BlockHash(), header.timestamp() + 1, header.messagesRoot(), header.stateRoot(),
                cluster.pools[C].drainCandidates(3, 1 << 20, m -> true), header.proposer(), header.justification(),
                FinalityCert.empty());
        other = new AppBlock(other.version(), other.chainId(), other.height(), other.consensusContextDigest(),
                other.view(), other.prevHash(), other.l1Slot(), other.l1BlockHash(), other.timestamp(),
                AppBlockCodec.messagesRoot(other.messages()), other.stateRoot(), other.messages(), other.proposer(),
                other.justification(), FinalityCert.empty());
        cluster.engines[C].onConsensusMessage(injected(A, COMPACT, CompactProposalCodec.encode(other, m -> false)));
        Thread.sleep(300);
        assertThat(compactStatus(C).get("received")).as("the second compact proposal was not rebuilt").isEqualTo(1L);
        cluster.pools[C].add(message(4));
        cluster.awaitAll("the first proposal finalizes", 1);
        assertThat(cluster.preparedHashes(C, 1, 0)).containsExactly(HexUtil.encodeHexString(first.blockHash()));
    }

    // ------------------------------------------------------------------ I6, T17, T8

    /**
     * Empty pools at B and C, and a leader that withholds every body, its full answer and its own timeout votes. The
     * eligible compact proposal is the members' only work: they time it out, install view 1, and B leads it.
     */
    @Test
    void anEligibleCompactProposalIsPacemakerWork() throws Exception {
        compactCluster();
        cluster.roundTimeoutMs = 1_500;
        cluster.start();
        put(1, 3, A);
        cluster.dropRule = (from, to, envelope) -> from == A && (FULL.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_TIMEOUT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_NEW_VIEW.equals(envelope.getTopic()));
        cluster.startTicking(50);
        await("B and C install view 1", 10_000, () -> cluster.currentView(B) >= 1 && cluster.currentView(C) >= 1);
        assertThat(sentBy(B, NEED_FULL)).hasSize(1);
        assertThat(cluster.preparedHashes(B, 1, 0)).isEmpty();
        assertThat(cluster.preparedHashes(C, 1, 0)).isEmpty();
        // The next view proceeds: B leads it with work of its own.
        cluster.dropRule = (from, to, envelope) -> false;
        put(10, 2, B, C);
        await("view 1 finalizes a block", 15_000, () -> cluster.engines[B].tipHeight() >= 1
                && cluster.engines[C].tipHeight() >= 1);
        AppBlock first = cluster.ledgers.get(B).block(1).orElseThrow();
        assertThat(first.view() > 0 || first.cert().certifyingView(first.view()) > 0).isTrue();
    }

    /**
     * T8, D9 and D10: B and C vote-lock A's compact block, C forms the prepared certificate, nothing commits, and A
     * stops. B leads view 1 holding only its vote lock's full bytes (no stored prepared value): it re-proposes them in
     * full on {@code ~consensus/repropose}, and the value finalizes.
     */
    @Test
    void aPreparedCompactValueIsReproposedInFullFromTheLockedBytes() throws Exception {
        compactCluster();
        cluster.roundTimeoutMs = 1_500;
        cluster.start();
        put(1, 3, A, B, C);
        cluster.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || to == B && (ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        cluster.engines[A].proposeTick();
        await("C records the prepared certificate", () ->
                cluster.ledgers.get(C).metaBytes("consensus_prepared_value_1") != null);
        await("B is vote-locked with the full bytes", () ->
                cluster.ledgers.get(B).metaBytes(AppLedgerStore.lockedValueKey(1)) != null);
        assertThat(cluster.ledgers.get(B).metaBytes("consensus_prepared_value_1")).isNull();
        byte[] proposed = CompactProposalCodec.decode(sentBy(A, COMPACT).getFirst().getBody(), cluster.blockMaxBytes)
                .blockHash();
        cluster.stop(A);
        cluster.dropRule = (from, to, envelope) -> to == A;
        cluster.startTicking(50);
        await("B and C finalize the value", 20_000, () -> cluster.engines[B].tipHeight() >= 1
                && cluster.engines[C].tipHeight() >= 1);
        List<AppMessage> reproposals = sentBy(B, ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(reproposals).as("B re-proposed in full").isNotEmpty();
        assertThat(sentBy(B, COMPACT)).as("a re-proposal is never compact").isEmpty();
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(B).block(1).orElseThrow())).isEqualTo(proposed);
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(C).block(1).orElseThrow())).isEqualTo(proposed);
    }

    /**
     * T19: B never rebuilt A's block (it misses a body and the answer never reaches it) and leads view 1, whose NewView
     * requires the value C prepared. B holds neither the prepared value nor a vote-locked block, so it proposes nothing
     * and times out as today; C re-proposes in view 2.
     */
    @Test
    void aViewLeaderWithoutThePreparedBytesTimesOut() throws Exception {
        compactCluster();
        cluster.roundTimeoutMs = 1_500;
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, C);
        cluster.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || to == B && (FULL.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        cluster.engines[A].proposeTick();
        await("C records the prepared certificate", () ->
                cluster.ledgers.get(C).metaBytes("consensus_prepared_value_1") != null);
        assertThat(cluster.ledgers.get(B).prepareVoteLock(1)).isEmpty();
        cluster.stop(A);
        cluster.dropRule = (from, to, envelope) -> to == A;
        cluster.startTicking(50);
        await("B and C finalize the value", 30_000, () -> cluster.engines[B].tipHeight() >= 1
                && cluster.engines[C].tipHeight() >= 1);
        assertThat(cluster.sent.stream().filter(sent -> sent.from() == B && (FULL.equals(sent.envelope().getTopic())
                || COMPACT.equals(sent.envelope().getTopic())
                || ConsensusCodec.TOPIC_REPROPOSE.equals(sent.envelope().getTopic())))).isEmpty();
        assertThat(sentBy(C, ConsensusCodec.TOPIC_REPROPOSE)).isNotEmpty();
        AppBlock finalized = cluster.ledgers.get(B).block(1).orElseThrow();
        assertThat(finalized.cert().certifyingView(finalized.view())).isEqualTo(2);
    }

    // ------------------------------------------------------------------ D4: early votes

    /**
     * T18: A and B prepare, certify and commit while C is still rebuilding (and receives no certificate notice). C
     * keeps their prepares, the prepared certificate and their commits; once its rebuild completes and its round opens
     * they go through the unchanged handlers, and C finalizes without a view change.
     */
    @Test
    void earlyVotesDuringARebuildAreReplayedWhenTheRoundOpens() throws Exception {
        compactCluster();
        cluster.set(AppChainEngine.GOSSIP_WAIT_PERCENT_SETTING, "100");
        cluster.start();
        put(1, 3, A, B, C);
        put(4, 1, A, B);
        cluster.dropRule = (from, to, envelope) -> to == C && ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic());
        cluster.engines[A].proposeTick();
        await("A and B finalize height 1", () -> cluster.engines[A].tipHeight() >= 1
                && cluster.engines[B].tipHeight() >= 1);
        await("C buffered their votes", () -> nested(compactStatus(C), "earlyVotes", "buffered") >= 3);
        assertThat(cluster.engines[C].tipHeight()).isZero();
        cluster.pools[C].add(message(4));
        long released = System.currentTimeMillis();
        await("C finalizes from the replayed votes", 3_000, () -> cluster.engines[C].tipHeight() >= 1);
        assertThat(System.currentTimeMillis() - released).isLessThan(cluster.roundTimeoutMs);
        assertThat(nested(compactStatus(C), "earlyVotes", "replayed")).isPositive();
        assertThat(cluster.currentView(C)).isZero();
        assertSameStoredBlocks();
    }

    // ------------------------------------------------------------------ D11 reserve, I9

    /**
     * T14: A's own bounds are larger. Its block fits A's fresh-value limit, and its compact form is far below the
     * members' limit, but the rebuilt block is above the members' fresh-value limit {@code P - R(n)} (though within
     * {@code P}). B and C reject it without voting: the limit is judged on the rebuilt size.
     */
    @Test
    void aRebuiltBlockAboveTheFreshLimitIsRejectedThoughItsCompactFormFits() throws Exception {
        compactCluster();
        cluster.maxBlockMessages = 40;
        List<AppMessage> messages = new ArrayList<>();
        for (int index = 1; index <= 24; index++) {
            messages.add(EngineCluster.signed(signer(A), "orders",
                    ("big-" + index + "-" + "x".repeat(2_000)).getBytes(StandardCharsets.UTF_8), index, expiresAt));
        }
        long full = AppBlockCodec.serialize(new AppBlock(AppBlock.BLOCK_VERSION, EngineCluster.CHAIN, 1,
                new byte[32], 0, new byte[32], 0, new byte[0], System.currentTimeMillis(),
                AppBlockCodec.messagesRoot(messages), new byte[32], messages, signer(A).publicKey(), new byte[0],
                FinalityCert.empty())).length;
        long reserve = AppChainEngine.newViewReserve(3);
        long membersMax = full + 4_096 + reserve / 2; // P = full + R/2, so P - R < full <= P
        cluster.memberConfig = (member, builder) -> builder.maxMessageBytes(4_096)
                .blockMaxBytes(member == A ? 1L << 20 : membersMax);
        cluster.start();
        for (AppMessage message : messages) {
            for (AppMsgPool pool : cluster.pools) {
                pool.add(message);
            }
        }
        cluster.engines[A].proposeTick();
        await("A proposes", () -> !sentBy(A, COMPACT).isEmpty());
        byte[] compact = sentBy(A, COMPACT).getFirst().getBody();
        assertThat((long) compact.length).isLessThan(AppChainEngine.freshProposalMaxBytes(membersMax - 4_096, 3));
        await("B and C reject the rebuilt block", () -> rejected(B, "fresh-limit") == 1
                && rejected(C, "fresh-limit") == 1);
        Thread.sleep(200);
        assertThat(cluster.preparedHashes(B, 1, 0)).isEmpty();
        assertThat(cluster.preparedHashes(C, 1, 0)).isEmpty();
    }

    // ------------------------------------------------------------------ T21, D5 step 1

    /**
     * A member that prepared a compact block restarts with an empty pool: re-gossip of its locked compact envelope
     * rebuilds the round from its own durable full bytes, checked against that envelope, and it votes again.
     */
    @Test
    void aRestartedMemberRebuildsFromItsLockedBytes() throws Exception {
        compactCluster();
        cluster.start();
        put(1, 3, A, B, C);
        // C takes no part; B's first prepare never reaches A, so nothing finalizes before B restarts.
        cluster.dropRule = (from, to, envelope) -> from == C || to == C
                || from == B && ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic());
        cluster.engines[A].proposeTick();
        await("B prepared", () -> !cluster.preparedHashes(B, 1, 0).isEmpty());
        cluster.restart(B);
        assertThat(cluster.pools[B].size()).isZero();
        int before = cluster.sent.size();
        cluster.dropRule = (from, to, envelope) -> from == C || to == C;
        cluster.startTicking(50);
        await("B votes again from its durable bytes", () -> cluster.sentSince(before).stream().anyMatch(sent ->
                sent.from() == B && ConsensusCodec.TOPIC_PREPARE.equals(sent.envelope().getTopic())));
        assertThat(compactStatus(B).get("rebuilt")).isEqualTo(1L);
        assertThat(compactStatus(B).get("needFullSent")).isEqualTo(0L);
        awaitAandB(1);
        assertSameStoredBlocks(A, B);
    }

    /**
     * T21: the durable copy is a candidate only. B's stored full bytes carry another valid signature on one message;
     * after a restart the rebuild against the re-gossiped envelope does not use them (auth digest), asks for the full
     * proposal, and B stores the proposal's exact block.
     */
    @Test
    void aDurableCopyThatDoesNotMatchTheEnvelopeIsNotUsed() throws Exception {
        compactCluster();
        cluster.start();
        put(1, 3, A, B, C);
        cluster.dropRule = (from, to, envelope) -> from == C || to == C
                || from == B && ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic());
        cluster.engines[A].proposeTick();
        await("B prepared", () -> !cluster.preparedHashes(B, 1, 0).isEmpty());
        cluster.stop(B);
        AppLedgerStore ledger = cluster.ledgers.get(B);
        AppBlock locked = AppBlockCodec.deserializeCanonical(ledger.metaBytes(AppLedgerStore.lockedValueKey(1)),
                cluster.blockMaxBytes);
        List<AppMessage> altered = new ArrayList<>(locked.messages());
        altered.set(0, CompactProposalCodecTest.resigned(altered.getFirst(), EngineCluster.seed(
                EngineCluster.seedOf(cluster.signers.get(A)))));
        AppBlock tampered = new AppBlock(locked.version(), locked.chainId(), locked.height(),
                locked.consensusContextDigest(), locked.view(), locked.prevHash(), locked.l1Slot(),
                locked.l1BlockHash(), locked.timestamp(), locked.messagesRoot(), locked.stateRoot(), altered,
                locked.proposer(), locked.justification(), FinalityCert.empty());
        assertThat(AppBlockCodec.blockHash(tampered)).isEqualTo(AppBlockCodec.blockHash(locked));
        ledger.metaPutBytesSync(AppLedgerStore.lockedValueKey(1), AppBlockCodec.serialize(tampered));
        ledger.close();
        cluster.openLedger(B);
        cluster.createEngine(B);
        cluster.dropRule = (from, to, envelope) -> from == C || to == C;
        cluster.startTicking(50);
        await("B asks for the full proposal", () -> compactStatus(B).get("needFullSent").equals(1L));
        assertThat(compactStatus(B).get("authDigestMismatches")).isEqualTo(1L);
        awaitAandB(1);
        assertSameStoredBlocks(A, B);
    }

    // ------------------------------------------------------------------ I12, §9: mixed formats

    /**
     * A sends compact and B takes the full fallback (D2); every member accepts both. When A's view-0 proposal at
     * height 2 is lost, B leads view 1 with a full proposal and the chain goes on; A's next proposal is compact again.
     */
    @Test
    void fullAndCompactLeadersMix() throws Exception {
        compactCluster();
        cluster.roundTimeoutMs = 1_500;
        cluster.start();
        cluster.engines[B].forceFullFallbackForTesting(true);
        put(1, 2, A, B, C);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1 (compact)", 1);
        cluster.dropRule = (from, to, envelope) -> from == A && COMPACT.equals(envelope.getTopic())
                && cluster.heightOf(envelope) == 2;
        put(3, 2, A, B, C);
        cluster.startTicking(50);
        cluster.awaitAll("height 2 (full, view 1)", 2);
        cluster.dropRule = (from, to, envelope) -> false;
        put(5, 2, A, B, C);
        cluster.awaitAll("height 3", 3);
        cluster.sameChain();
        AppBlock second = cluster.ledgers.get(A).block(2).orElseThrow();
        assertThat(HexUtil.encodeHexString(second.proposer())).isEqualTo(cluster.signers.get(B).publicKeyHex());
        assertThat(sentBy(B, FULL).stream().map(cluster::heightOf)).as("B, sticky after view 1 (ADR-073)")
                .contains(2L, 3L);
        assertThat(sentBy(B, COMPACT)).isEmpty();
        assertThat(sentBy(A, COMPACT).stream().map(cluster::heightOf)).contains(1L);
        assertThat(HexUtil.encodeHexString(cluster.ledgers.get(A).block(3).orElseThrow().proposer()))
                .isEqualTo(cluster.signers.get(B).publicKeyHex());
        assertSameStoredBlocks();
    }

    // ------------------------------------------------------------------ helpers

    /** Adds messages {@code first..first+count-1} (signed by A, fixed per index) to the named members' pools. */
    private void put(int first, int count, int... members) {
        for (int index = first; index < first + count; index++) {
            AppMessage message = message(index);
            for (int member : members) {
                cluster.pools[member].add(message);
            }
        }
    }

    private AppMessage message(int index) {
        return EngineCluster.signed(signer(A), "orders", ("c" + index).getBytes(StandardCharsets.UTF_8), index,
                expiresAt);
    }

    private AppMessageSigner signer(int member) {
        return cluster.signers.get(member);
    }

    private AppMessage injected(int from, String topic, byte[] body) {
        return EngineCluster.signed(signer(from), topic, body, injectedSequence.incrementAndGet());
    }

    private List<AppMessage> sentBy(int member, String topic) {
        return cluster.sent.stream().filter(sent -> sent.from() == member && topic.equals(sent.envelope().getTopic()))
                .map(EngineCluster.Sent::envelope).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> compactStatus(int member) {
        return (Map<String, Object>) cluster.engines[member].sequencerStatus().get("compactProposals");
    }

    private long rejected(int member, String reason) {
        Object rejected = compactStatus(member).get("rejected");
        return rejected instanceof Map<?, ?> reasons && reasons.get(reason) instanceof Long count ? count : 0L;
    }

    private static long nested(Map<String, Object> status, String group, String key) {
        return status.get(group) instanceof Map<?, ?> values && values.get(key) instanceof Number number
                ? number.longValue() : 0L;
    }

    private void awaitAandB(long height) throws InterruptedException {
        await("A and B finalize height " + height, () -> cluster.engines[A].tipHeight() >= height
                && cluster.engines[B].tipHeight() >= height);
    }

    /** I5 for two members. */
    private void assertSameStoredBlocks(int left, int right) {
        long tip = Math.min(cluster.ledgers.get(left).tipHeight(), cluster.ledgers.get(right).tipHeight());
        assertThat(tip).isPositive();
        for (long height = 1; height <= tip; height++) {
            assertThat(AppBlockCodec.serialize(cluster.ledgers.get(right).block(height).orElseThrow()
                    .withCert(FinalityCert.empty()))).as("block %d", height).isEqualTo(AppBlockCodec.serialize(
                    cluster.ledgers.get(left).block(height).orElseThrow().withCert(FinalityCert.empty())));
        }
    }

    /** I5: every member that committed a height stored the same block bytes (certificates aside). */
    private void assertSameStoredBlocks() {
        long tip = Math.min(cluster.ledgers.get(A).tipHeight(), Math.min(cluster.ledgers.get(B).tipHeight(),
                cluster.ledgers.get(C).tipHeight()));
        for (long height = 1; height <= tip; height++) {
            byte[] reference = AppBlockCodec.serialize(
                    cluster.ledgers.get(A).block(height).orElseThrow().withCert(FinalityCert.empty()));
            for (int member = 1; member < 3; member++) {
                assertThat(AppBlockCodec.serialize(cluster.ledgers.get(member).block(height).orElseThrow()
                        .withCert(FinalityCert.empty()))).as("block %d at member %d", height, member)
                        .isEqualTo(reference);
            }
        }
    }
}
