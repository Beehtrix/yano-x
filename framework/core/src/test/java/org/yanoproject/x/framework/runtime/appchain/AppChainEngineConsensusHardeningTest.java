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
 * Regression tests for four consensus gaps around view changes, one per fix:
 *
 * <ol>
 *     <li>a member never commits in view v after durably timing out any higher view at that height, even when it
 *     restarts in an earlier view than the one it timed out;</li>
 *     <li>a view install is persisted before the member changes view, so a failed write leaves it in its old view;
 *     </li>
 *     <li>a prepared certificate and its value are persisted together or not at all;</li>
 *     <li>a member that installed a view answers a stale timeout with its NewView;</li>
 *     <li>a leader that lacks the prepared value its new view requires does not propose a fresh one.</li>
 * </ol>
 *
 * <p>And from the review of those fixes: a stored prepared value is matched to the certificate by value hash, by
 * leaders and followers; a store written before the high-water mark existed is upgraded at startup; a verified
 * NewView may move a member past the future-view lead limit; a failed install completed by the member's own vote
 * is retried; and a failed finalized-block write keeps the member's view.
 *
 * <p>And from the next review: a commit that fails after its durable write still moves the member to the next
 * height; a member re-sends its installed NewView with its own timeout; the startup timeout scan is paged; and a
 * leader re-proposes the certified value from its vote-locked proposal when it never received the prepared value.
 *
 * <p>And from the review of those: a member whose view state trails the durable tip finishes the height on its
 * next tick, and the finalized listener sees every height; an undecodable vote lock or one on another value counts
 * as not held; a prepared value that re-executes to another value is not proposed; and the timeout scan parses the
 * full target range. Finally: an undecodable lock or stored prepared value never stops a tick before its timeout.
 *
 * <p>Three engines share an in-memory network whose deliveries each test chooses. A (sorted first) is the fixed
 * view-0 proposer, so B leads view 1 and C leads view 2.
 */
@Timeout(60)
class AppChainEngineConsensusHardeningTest extends ThreeMemberEngineHarness {

    /** Fix 1a: the commit gate covers every higher view this member timed out at the height. */
    @Test
    void memberRestartedInAnEarlierViewSignsNoCommitAfterTimingOutALaterView() throws Exception {
        startGroup();
        proposeAndPrepare();
        // C installs view 1 from A's and B's timeouts without timing out view 0 itself, then times out view 1.
        timeOutToward(A, 1);
        timeOutToward(B, 1);
        deliver(A, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C installs view 1", () -> currentView(C) == 1);
        timeOutToward(C, 2);
        assertThat(ledgers.get(C).metaBytes(ownTimeoutKey(C, 1))).as("C never timed out view 0").isNull();

        // C crashes and its view install is lost, as an unsynced install of an earlier build could be.
        crashLosingTheViewInstall(C);
        assertThat(currentView(C)).as("C restarts in view 0").isZero();
        int before = outbox.get(C).size();

        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE); // re-gossiped view-0 proposal: C re-enters that round
        await("C prepares again after the restart",
                () -> topicsSince(C, before).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        awaitCommitRefused(C);
        assertThat(topicsSince(C, before)).as("the durable view-2 timeout forbids a view-0 commit")
                .doesNotContain(ConsensusCodec.TOPIC_COMMIT);
    }

    /** Fix 1b: the view install is durable before the member leaves its old view. */
    @Test
    void failedViewInstallWriteLeavesTheMemberInItsOldViewUntilTheNextNewView() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        ledgers.get(C).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("consensus_current_view")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliver(B, C, ConsensusCodec.TOPIC_TIMEOUT); // C now holds a quorum for view 1
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_TIMEOUT), any());
        assertThat(currentView(C)).as("the failed install leaves C in view 0").isZero();
        assertThat(ledgers.get(C).metaBytes("consensus_current_view")).isNull();

        ledgers.get(C).injectMetaKeysWriteFault(null);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        deliverLast(B, C, ConsensusCodec.TOPIC_NEW_VIEW);
        await("C installs view 1 on the next NewView", () -> currentView(C) == 1);
        assertThat(ledgers.get(C).metaLong("consensus_current_view", 0)).isEqualTo(1L);
    }

    /**
     * ADR-073 D9: a member's vote lock and the envelope it voted for are one atomic record, so a store at tip 0 never
     * holds a height-1 lock without the envelope that carries its consensus context.
     */
    @Test
    void failedLockedEnvelopeWriteLeavesNeitherTheLockNorTheEnvelope() throws Exception {
        startGroup();
        engines[A].proposeTick();
        pools[A].add(message(signers.get(A), "x", 1));
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        ledgers.get(B).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("vote_lock_env_1")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        verify(loggers[B], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_PROPOSE), any());
        assertThat(ledgers.get(B).prepareVoteLock(1)).as("no lock without its envelope").isEmpty();
        assertThat(ledgers.get(B).voteLockEnvelope(1)).isEmpty();
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);

        ledgers.get(B).injectMetaKeysWriteFault(null);
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        await("B prepares once the record persists", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(ledgers.get(B).prepareVoteLock(1)).isPresent();
        assertThat(ledgers.get(B).voteLockEnvelope(1)).isPresent();
    }

    /** Fix 2: the prepared certificate and its value are one atomic record. */
    @Test
    void failedPreparedValueWriteLeavesNeitherRecordAndARetryCommits() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        ledgers.get(B).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("consensus_prepared_value_1")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        verify(loggers[B], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_PREPARED), any());
        assertThat(ledgers.get(B).metaBytes("consensus_highest_prepared_1"))
                .as("no prepared certificate without its value").isNull();
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1")).isNull();
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);

        ledgers.get(B).injectMetaKeysWriteFault(null);
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits once the record persists", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        assertThat(ledgers.get(B).metaBytes("consensus_highest_prepared_1")).isNotNull();
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1"))
                .isEqualTo(AppBlockCodec.serialize(x));
    }

    /** Fix 3: a stale timeout is answered with the installed NewView. */
    @Test
    void memberStuckInTheOldViewInstallsTheNewViewSentInReplyToItsStaleTimeout() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        // B's NewView and timeout never reach C; C stays in view 0 and keeps re-sending its timeout.
        int newViews = count(B, ConsensusCodec.TOPIC_NEW_VIEW);
        int timeoutsFromC = count(C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C re-sends its timeout", () -> {
            engines[C].proposeTick();
            return count(C, ConsensusCodec.TOPIC_TIMEOUT) > timeoutsFromC;
        });
        assertThat(currentView(C)).isZero();

        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B answers the stale timeout with its NewView",
                () -> count(B, ConsensusCodec.TOPIC_NEW_VIEW) > newViews);
        deliverLast(B, C, ConsensusCodec.TOPIC_NEW_VIEW);
        await("C installs view 1", () -> currentView(C) == 1);
    }

    /** Fix 4: a leader without the required prepared value times out instead of proposing a fresh one. */
    @Test
    void leaderWithoutThePreparedValueDoesNotProposeAndTheViewAdvances() throws Exception {
        startGroup();
        proposeAndPrepareWith(C); // only A holds the prepared certificate and its value; B never saw X
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(A, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 1", () -> currentView(B) == 1 && currentView(C) == 1);
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1"))
                .as("B, the view-1 leader, never received the prepared value").isNull();
        assertThat(ledgers.get(B).voteLockEnvelope(1)).as("nor voted for it").isEmpty();
        pools[B].add(message(signers.get(B), "a fresh value", 2));
        int sinceInstall = outbox.get(B).size();

        timeOutToward(B, 2);
        assertThat(topicsSince(B, sinceInstall)).as("B proposes nothing in view 1")
                .doesNotContain(ConsensusCodec.TOPIC_PROPOSE);
        timeOutToward(C, 2);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B moves on to view 2", () -> currentView(B) == 2);
    }

    /**
     * ADR-068 D3 (leader): a view-1 prepared QC certifies the origin bytes of X, so the view-2 leader re-proposes
     * exactly those bytes in view 2.
     */
    @Test
    void leaderReProposesTheOriginBytesThatAHigherViewCertificateNames() throws Exception {
        AppBlock x = reachViewTwoWithAViewOneCertificate();
        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(C);
        assertThat(reproposal.targetView()).isEqualTo(2);
        assertThat(reproposal.blockBytes()).isEqualTo(AppBlockCodec.serialize(x));
        assertThat(topics(C)).doesNotContain(ConsensusCodec.TOPIC_PROPOSE);
    }

    /** ADR-068 D3 (follower): a member that only prepared X in view 0 prepares its view-2 re-proposal. */
    @Test
    void followerHoldingTheViewZeroRoundPreparesTheReProposal() throws Exception {
        reachViewTwoWithAViewOneCertificate();
        awaitReproposal(C);
        int before = outbox.get(A).size();
        deliverLast(C, A, ConsensusCodec.TOPIC_REPROPOSE);
        await("A prepares the view-2 re-proposal",
                () -> topicsSince(A, before).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(currentView(A)).as("the re-proposal's NewView moved A to view 2").isEqualTo(2L);
        assertThat(ledgers.get(A).prepareVoteLock(1).orElseThrow().view()).isEqualTo(2L);
    }

    /** Value-hash match (leader): a stored body of another value counts as missing, so the leader times out. */
    @Test
    void leaderHoldingABodyOfAnotherValueDoesNotProposeAndTimesOut() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepareWith(C); // B holds no vote lock on X to fall back to
        AppBlock other = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, x.consensusContextDigest(), 0, x.prevHash(),
                x.l1Slot(), x.l1BlockHash(), x.timestamp() + 1, x.messagesRoot(), x.stateRoot(), x.messages(),
                x.proposer(), new byte[0], FinalityCert.empty());
        ledgers.get(B).metaPutBytesSync("consensus_prepared_value_1", AppBlockCodec.serialize(other));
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

    /** Upgraded store: a timeout written before the high-water mark existed still gates a lower-view commit. */
    @Test
    void timeoutWrittenWithoutAHighWaterMarkStillForbidsALowerViewCommitAfterRestart() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        stop(C);
        // As the earlier build left it: a timeout toward view 2 only, no record for view 1, no high-water mark.
        byte[] context = x.consensusContextDigest();
        CertifiedConsensusCodec.Timeout legacy = new CertifiedConsensusCodec.Timeout(1, 2, context, new byte[0],
                new byte[0], signers.get(C).sign(CertifiedConsensusCodec.timeoutSigningDigest(1, 2, context,
                new byte[0], new byte[0])));
        ledgers.get(C).metaPutBytesSync(ownTimeoutKey(C, 2), CertifiedConsensusCodec.encodeTimeout(legacy));
        assertThat(ledgers.get(C).metaBytes(ownHighWaterKey(C))).isNull();
        createEngine(C);
        assertThat(currentView(C)).isZero();
        int before = outbox.get(C).size();

        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares again after the restart",
                () -> topicsSince(C, before).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        awaitCommitRefused(C);
        assertThat(topicsSince(C, before)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);
    }

    /** A verified NewView may move a member past the future-view lead limit. */
    @Test
    void laggardInstallsAVerifiedNewViewBeyondTheLeadLimit() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        byte[] context = lastTimeout(B).contextDigest();
        long target = 9; // the default lead limit is 8
        CertifiedConsensusCodec.NewViewCertificate certificate = new CertifiedConsensusCodec.NewViewCertificate(
                1, target, context, List.of(signedTimeout(B, target, context), signedTimeout(C, target, context)));
        engines[C].onConsensusMessage(signed(signers.get(B), ConsensusCodec.TOPIC_NEW_VIEW,
                CertifiedConsensusCodec.encodeNewView(certificate), sequence.incrementAndGet()));
        await("C installs view 9 from view 0", () -> currentView(C) == target);
    }

    /** A failed install of a view whose quorum this member's own vote completed is retried on a later tick. */
    @Test
    void failedInstallCompletedByTheOwnVoteIsRetriedOnALaterTick() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT); // one vote of two
        ledgers.get(C).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("consensus_current_view")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        timeOutToward(C, 1); // C's own vote completes the quorum; the install write fails
        verify(loggers[C], timeout(5_000)).error(eq("App-chain propose tick failed (errorType={})"), (Object) any());
        assertThat(currentView(C)).isZero();

        ledgers.get(C).injectMetaKeysWriteFault(null);
        await("C installs view 1 on a later tick", () -> {
            engines[C].proposeTick();
            return currentView(C) == 1;
        });
    }

    /** A failed finalized-block write leaves the member in its view, from which it recovers the block. */
    @Test
    void failedFinalizeWriteKeepsTheViewAndTheMemberRecoversTheBlock() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 1", () -> currentView(B) == 1 && currentView(C) == 1);
        pools[B].add(message(signers.get(B), "y", 1));
        AppBlock y = awaitProposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the prepared certificate and commits", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_COMMIT));
        boolean[] failed = {false};
        engines[C].setBlockCommitHook((block, batch) -> {
            if (!failed[0]) {
                failed[0] = true;
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT); // C holds a commit quorum; its block write fails
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_COMMIT), any());
        assertThat(engines[C].tipHeight()).isZero();
        assertThat(currentView(C)).as("C keeps view 1 after the failed write").isEqualTo(1L);

        deliverLast(C, B, ConsensusCodec.TOPIC_COMMIT);
        await("B finalizes", () -> engines[B].tipHeight() == 1);
        timeOutToward(C, 2);
        int fromB = count(B, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B answers with the finality evidence", () -> count(B, ConsensusCodec.TOPIC_TIMEOUT) > fromB);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C finalizes the block", () -> engines[C].tipHeight() == 1);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(ledgers.get(B).tipHash());
        assertThat(ledgers.get(C).block(1).orElseThrow().messages()).isEqualTo(y.messages());
    }


    /** A commit that fails after its durable write still moves the member to the next height (finalize path). */
    @Test
    void commitFailingAfterItsDurableWriteStillMovesTheMemberToTheNextHeight() throws Exception {
        AppBlock y = reachViewOneWithACommitQuorumAtB();
        List<Long> finalized = finalizedHeights(C);
        failAfterDurableWrite.add(C);
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT); // C holds a commit quorum; the write lands, then fails
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_COMMIT), any());
        assertThat(engines[C].tipHeight()).isEqualTo(1);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(ledgers.get(B).block(1).orElseThrow()));
        assertThat(currentView(C)).as("C leaves height 1's view 1").isZero();
        assertThat(pools[C].size()).as("y left C's pool").isZero();
        finalizeHeightTwoWithBAndC();
        assertThat(ledgers.get(C).block(1).orElseThrow().messages()).isEqualTo(y.messages());
        assertThat(finalized).containsExactly(1L, 2L);
    }

    /** A commit that fails after its durable write still moves the member to the next height (catch-up path). */
    @Test
    void catchUpCommitFailingAfterItsDurableWriteStillMovesTheMemberToTheNextHeight() throws Exception {
        reachViewOneWithACommitQuorumAtB();
        List<Long> finalized = finalizedHeights(C);
        failAfterDurableWrite.add(C);
        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow())));
        await("C's durable tip is block 1", () -> engines[C].tipHeight() == 1);
        assertThat(failAfterDurableWrite).as("the fault fired").isEmpty();
        await("C leaves height 1's view 1", () -> currentView(C) == 0);
        finalizeHeightTwoWithBAndC();
        assertThat(finalized).containsExactly(1L, 2L);
    }

    /** A member re-sends its installed NewView with its own timeout, so an idle laggard past the lead catches up. */
    @Test
    void idleLaggardBeyondTheLeadInstallsTheNewViewResentWithATimeout() throws Exception {
        // All views time out after one base round timeout, and a member accepts a lone vote one view ahead only.
        pluginSettings = Map.of("consensus.max-future-view-lead", "1", "consensus.timeout-max-exponent", "0");
        startGroup();
        pools[A].add(message(signers.get(A), "a", 1)); // an idle leader never times out; A's view-0 round does
        installTogether(A, C, 1);
        installTogether(A, C, 2);
        stop(A);
        // B has no work and sends nothing; it never received a NewView. C leads view 2 and times out toward 3.
        pools[C].add(message(signers.get(C), "c", 1));
        awaitProposal(C);
        timeOutToward(C, 3);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(currentView(B)).as("B drops a lone vote beyond its lead").isZero();
        int newViews = count(C, ConsensusCodec.TOPIC_NEW_VIEW);
        await("C re-sends its view-2 NewView with its timeout", () -> {
            engines[C].proposeTick();
            return count(C, ConsensusCodec.TOPIC_NEW_VIEW) > newViews;
        });
        deliverLast(C, B, ConsensusCodec.TOPIC_NEW_VIEW);
        await("B installs view 2", () -> currentView(B) == 2);

        // C timed out view 2, so the height finalizes in view 4, which B leads (A leads view 3 and is down).
        timeOutToward(B, 3);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 3", () -> currentView(B) == 3 && currentView(C) == 3);
        installTogether(B, C, 4);
        pools[B].add(message(signers.get(B), "b", 1));
        AppBlock block = awaitProposal(B);
        assertThat(block.view()).isEqualTo(4);
        finalizeLeaderProposalWith(B, C);
        assertThat(ledgers.get(C).block(1).orElseThrow().messages()).isEqualTo(block.messages());
    }

    /** The startup scan of the own timeout records is paged and keeps the highest target across pages. */
    @Test
    void ownTimeoutScanPagesPastItsPageSize() throws Exception {
        startGroup();
        AppLedgerStore ledger = ledgers.get(C);
        for (long target = 1; target <= 7; target++) {
            ledger.metaPutBytesSync(ownTimeoutKey(C, target), new byte[] {1});
        }
        ledger.metaPutBytesSync(ownTimeoutKey(B, 9), new byte[] {1}); // another member's key is not counted
        ledger.metaPutBytesSync(ownHighWaterKey(C), new byte[Long.BYTES]);
        assertThat(AppChainEngine.highestOwnTimeoutTarget(ledger, 1, signers.get(C).publicKeyHex(), 2))
                .isEqualTo(7L);
        assertThat(AppChainEngine.highestOwnTimeoutTarget(ledger, 1, signers.get(C).publicKeyHex(), 1))
                .isEqualTo(7L);
        assertThat(AppChainEngine.highestOwnTimeoutTarget(ledger, 2, signers.get(C).publicKeyHex(), 2)).isZero();
    }

    /** A leader holding only its vote lock on the certified value re-proposes it while the value's holder is down. */
    @Test
    void leaderHoldingOnlyItsVoteLockReProposesTheCertifiedValue() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare(); // B and C voted for X; only A holds its prepared certificate and value
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(A, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 1", () -> currentView(B) == 1 && currentView(C) == 1);
        stop(A);
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1")).isNull();
        assertThat(ledgers.get(B).voteLockEnvelope(1)).isPresent();

        CertifiedConsensusCodec.Repropose proposed = awaitReproposal(B);
        assertThat(proposed.targetView()).isEqualTo(1);
        assertThat(proposed.blockBytes()).isEqualTo(AppBlockCodec.serialize(x));
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }


    /** Self-heal: when the check after a failed commit fails too, the member finishes the height on its next tick. */
    @Test
    void memberWhoseCommitAndTipCheckBothFailFinishesTheHeightOnItsNextTick() throws Exception {
        reachViewOneWithACommitQuorumAtB();
        List<Long> finalized = finalizedHeights(C);
        failAfterDurableWrite.add(C);
        failTipReadAfterDurableWrite.add(C);
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT); // the write lands, its verification and the tip read fail
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_COMMIT), any());
        assertThat(engines[C].tipHeight()).isEqualTo(1);
        assertThat(currentView(C)).as("the check right after the commit could not run").isEqualTo(1L);
        assertThat(finalized).isEmpty();

        engines[C].proposeTick();
        await("C finishes height 1 on its next tick", () -> currentView(C) == 0);
        assertThat(finalized).containsExactly(1L);
        finalizeHeightTwoWithBAndC();
        assertThat(finalized).containsExactly(1L, 2L);
    }

    /** The finalized listener sees h-1, h and h+1 when the commit of h fails after its durable write. */
    @Test
    void finalizedListenerSeesEveryHeightAcrossACommitFailingAfterItsWrite() throws Exception {
        startGroup();
        List<Long> finalized = finalizedHeights(C);
        finalizeNextHeightFromAWithC(1);
        failAfterDurableWrite.add(C);
        finalizeNextHeightFromAWithC(2);
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_COMMIT), any());
        finalizeNextHeightFromAWithC(3);
        assertThat(finalized).containsExactly(1L, 2L, 3L);
    }

    /** An undecodable vote-lock envelope counts as not held: the leader times out and its ticks do not fail. */
    @Test
    void leaderWithAnUndecodableVoteLockTimesOutWithoutFailingItsTicks() throws Exception {
        startGroup();
        proposeAndPrepareWith(C);
        ledgers.get(B).putVoteLockEnvelope(1, new byte[] {(byte) 0x8a, 0x01});
        assertLeaderBSkipsViewOne();
        verify(loggers[B], never()).error(eq("App-chain propose tick failed (errorType={})"), (Object) any());
    }

    /**
     * A vote lock on another value than the certificate's counts as not held, before any re-execution: the leader
     * times out.
     */
    @Test
    void leaderWhoseVoteLockHoldsAnotherValueDoesNotProposeAndTimesOut() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepareWith(C);
        AppBlock other = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, x.consensusContextDigest(), 0, x.prevHash(),
                x.l1Slot(), x.l1BlockHash(), x.timestamp() + 1, x.messagesRoot(), x.stateRoot(), x.messages(),
                x.proposer(), new byte[0], FinalityCert.empty());
        ledgers.get(B).putVoteLockEnvelope(1, ConsensusCodec.encodeEnvelope(signed(signers.get(A),
                ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(other), sequence.incrementAndGet())));
        assertLeaderBSkipsViewOne();
        verify(loggers[B]).warn("Not proposing at height {} view {}: the new view requires a prepared value this "
                + "member does not hold", 1L, 1L);
    }

    /**
     * Gap issue #152 acceptance: a state machine that writes {@code context.block().view()} into state finalizes a
     * value prepared in view 0 and re-proposed in view 1. The recovered value keeps its origin block, so it executes
     * to the same root in either view (ADR-068 D2).
     */
    @Test
    void stateWrittenFromTheBlockViewFinalizesAValueReProposedInALaterView() throws Exception {
        viewDependentState = true;
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(B);
        assertThat(reproposal.block().view()).isZero();
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        AppBlock finalized = ledgers.get(C).block(1).orElseThrow();
        assertThat(AppBlockCodec.blockHash(finalized)).isEqualTo(AppBlockCodec.blockHash(x));
        assertThat(finalized.stateRoot()).isEqualTo(x.stateRoot());
        assertThat(finalized.cert().view()).isEqualTo(1L);
    }

    /** The timeout scan parses every positive long target and skips one beyond the range. */
    @Test
    void ownTimeoutScanParsesTheFullTargetRange() throws Exception {
        startGroup();
        AppLedgerStore ledger = ledgers.get(C);
        ledger.metaPutBytesSync(ownTimeoutKey(C, 7), new byte[] {1});
        ledger.metaPutBytesSync(ownTimeoutKey(C, Long.MAX_VALUE), new byte[] {1});
        ledger.metaPutBytesSync("consensus_timeout_1_99999999999999999999_" + signers.get(C).publicKeyHex(),
                new byte[] {1});
        assertThat(AppChainEngine.highestOwnTimeoutTarget(ledger, 1, signers.get(C).publicKeyHex(), 2))
                .isEqualTo(Long.MAX_VALUE);
    }


    /** An undecodable vote lock in the current view skips the re-gossip, not the timeout: the view advances. */
    @Test
    void undecodableCurrentViewLockStillLetsTheMemberTimeOut() throws Exception {
        startGroup();
        pools[A].add(message(signers.get(A), "x", 1));
        awaitProposal(A); // A vote-locks X at view 0
        stop(A);
        ledgers.get(A).putVoteLockEnvelope(1, new byte[] {(byte) 0x8a, 0x01});
        createEngine(A);
        // Ticks further apart than the round timeout, so each one is due to re-gossip the lock.
        long deadline = System.currentTimeMillis() + 10_000;
        while (!sentTimeoutToward(A, 1)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("A never timed out toward view 1");
            }
            engines[A].proposeTick();
            Thread.sleep(ROUND_TIMEOUT_MS + 100);
        }
        assertThat(ledgers.get(A).prepareVoteLock(1)).as("the lock is kept").isPresent();
        timeOutToward(B, 1);
        deliverLast(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1 from A's and its own timeout", () -> currentView(B) == 1);
    }

    /** An undecodable stored prepared value counts as not held: the leader falls back to its vote lock. */
    @Test
    void undecodableStoredPreparedValueFallsBackToTheVoteLock() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare(); // B voted for X
        ledgers.get(B).metaPutBytesSync("consensus_prepared_value_1", new byte[] {(byte) 0x8a, 0x01});
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        CertifiedConsensusCodec.Repropose proposed = awaitReproposal(B);
        assertThat(proposed.blockBytes()).isEqualTo(AppBlockCodec.serialize(x));
        verify(loggers[B]).warn("The stored prepared value at height {} cannot be decoded; it is not used", 1L);
    }

}
