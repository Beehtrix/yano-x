package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T8 (compact proposals, need-full, the #155 hold, propose-on-commit) and T10 (adversarial proposals) with
 * {@code K = 8} and F = A down unless stated, so B is the sticky leader.
 */
@Timeout(300)
class StickyViewProposalTest extends StickyViewClusterSupport {

    private static final String NOT_THE_LEADER = "Proposal at height {} view {} is not from the deterministic "
            + "leader — rejecting";

    /**
     * T8: s's compact proposals are accepted; a compact view-0 proposal from F at a height that is not a hand-back
     * height is rejected. F is up and caught up but believes (through a different hand-back interval) that the height
     * is a hand-back height, so it really proposes there.
     */
    @Test
    void compactProposalsFromTheStickyLeaderAreAcceptedAndFromTheFixedProposerOffTheLatticeRejected()
            throws Exception {
        run(cluster(4, 3).handBackInterval(1 << 20)); // no real hand-back height while F is back, at any block rate
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        cluster.bringUp(A, B);
        awaitTip(tip() + 2);
        idle();
        long target = tip() + 1;
        assertThat(cluster.stickyOf(A)).isEqualTo(B);
        long rejectedBefore = rejectedAsNotLeader(C);
        int sentBefore = cluster.sent.size();
        cluster.engines[A].setHandBackIntervalForTesting(target); // A alone believes target is a hand-back height
        // A gets work first: once the others finalize the target, a late proposal is dropped as already finalized,
        // before the leader check this test is about.
        cluster.fillNextOnly(5, A);
        await("A's view-0 proposal at the target height is refused", 30_000,
                () -> rejectedAsNotLeader(C) > rejectedBefore);
        cluster.fillNext(5);
        awaitTip(target);
        cluster.engines[A].setHandBackIntervalForTesting(1 << 20);
        assertThat(cluster.sentSince(sentBefore)).anySatisfy(sent -> {
            assertThat(sent.from()).isEqualTo(A);
            assertThat(sent.envelope().getTopic()).isEqualTo(ConsensusCodec.TOPIC_PROPOSE_COMPACT);
            assertThat(cluster.proposedHeader(sent.envelope()).height()).isEqualTo(target);
            assertThat(cluster.proposedHeader(sent.envelope()).view()).isZero();
        });
        assertBlock(target, B, 0);
        assertThat(cluster.sentSince(sentBefore)).anySatisfy(sent -> {
            assertThat(sent.from()).isEqualTo(B);
            assertThat(sent.envelope().getTopic()).isEqualTo(ConsensusCodec.TOPIC_PROPOSE_COMPACT);
            assertThat(cluster.proposedHeader(sent.envelope()).height()).isEqualTo(target);
        });
    }

    /** T8: a member missing the bodies of s's compact proposal asks for the full block, and s answers. */
    @Test
    void theStickyLeaderAnswersNeedFull() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        idle();
        long height = tip() + 1;
        int sentBefore = cluster.sent.size();
        cluster.fillNextOnly(5, B, C);
        awaitTip(height);
        List<EngineCluster.Sent> since = cluster.sentSince(sentBefore);
        assertThat(since).anySatisfy(sent -> {
            assertThat(sent.from()).isEqualTo(D);
            assertThat(sent.envelope().getTopic()).isEqualTo(ConsensusCodec.TOPIC_NEED_FULL);
        });
        assertThat(since).anySatisfy(sent -> {
            assertThat(sent.from()).isEqualTo(B);
            assertThat(sent.envelope().getTopic()).isEqualTo(ConsensusCodec.TOPIC_PROPOSE);
            assertThat(cluster.heightOf(sent.envelope())).isEqualTo(height);
        });
        assertBlock(height, B, height % K == 0 ? 1 : 0);
    }

    /**
     * T8, D6: when F fails at height h, B wins view 1 there and leads h + 1 at view 0. D still has height h open (its
     * commits, certificates and prepared certificates are held back) and holds B's proposal for h + 1, judged against
     * its open round's block (proposer B); judged against D's committed tip (proposer A) it would not be held. E, which
     * has no round open at h, does not hold it.
     */
    @Test
    void theHoldJudgesTheNextHeightAgainstTheOpenRoundsHeader() throws Exception {
        run(cluster(5, 3), false); // D and E stay behind
        while (tip() < 3 || (tip() + 1) % K == 0 || (tip() + 2) % K == 0) {
            long now = tip();
            cluster.fillNext(5);
            awaitTip(now + 1);
            awaitDrained();
        }
        long open = tip() + 1;
        cluster.takeDown(A);
        cluster.holdRule = (from, to, envelope) -> to == D && cluster.heightOf(envelope) == open
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        cluster.isolated.add(E);
        cluster.fillNextOnly(5, B, C, D);
        await("B and C finalize the height F failed at", 60_000,
                () -> cluster.engines[B].tipHeight() >= open && cluster.engines[C].tipHeight() >= open);
        assertBlock(open, B, 1);
        cluster.isolated.remove(E);
        cluster.fillNextOnly(5, B, C, D, E);
        AppMessage next = awaitProposalFrom(B, open + 1);
        await("D holds B's proposal for the next height", 30_000,
                () -> cluster.engines[D].heldNextHeightProposalIds().contains(next.getMessageIdHex()));
        assertThat(cluster.engines[D].tipHeight()).isEqualTo(open - 1);
        assertThat(cluster.engines[E].tipHeight()).isEqualTo(open - 1);
        assertThat(cluster.engines[E].heldNextHeightProposalIds()).doesNotContain(next.getMessageIdHex());

        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("B, C and D commit the next height", 60_000, () -> java.util.stream.IntStream.of(B, C, D)
                .allMatch(member -> cluster.engines[member].tipHeight() >= open + 1));
        assertThat(cluster.memberOf(cluster.block(D, open + 1).proposer())).isEqualTo(B);
        assertThat(cluster.block(D, open + 1).view()).isZero();
    }

    /**
     * T8, D6: the hold also accepts the open compact round's header as the parent. D rebuilds the compact proposal at
     * h without its bodies (it lacks them and its need-full never leaves), so it has no full round, only the compact
     * round; it still holds B's proposal for h + 1.
     */
    @Test
    void theHoldAcceptsTheOpenCompactRoundAsTheParent() throws Exception {
        run(cluster(5, 3), false); // D stays behind
        while (tip() < 3 || (tip() + 1) % K == 0 || (tip() + 2) % K == 0) {
            long now = tip();
            cluster.fillNext(5);
            awaitTip(now + 1);
            awaitDrained();
        }
        long open = tip() + 1;
        cluster.takeDown(A);
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == open
                && (from == D && ConsensusCodec.TOPIC_NEED_FULL.equals(envelope.getTopic())
                || to == D && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic()));
        cluster.fillNextOnly(5, B, C, E);
        await("B, C and E finalize the height F failed at", 60_000, () -> cluster.engines[B].tipHeight() >= open
                && cluster.engines[C].tipHeight() >= open && cluster.engines[E].tipHeight() >= open);
        assertBlock(open, B, 1);
        cluster.fillNextOnly(5, B, C, E);
        AppMessage next = awaitProposalFrom(B, open + 1);
        await("D holds B's proposal for the next height", 30_000,
                () -> cluster.engines[D].heldNextHeightProposalIds().contains(next.getMessageIdHex()));
        assertThat(cluster.engines[D].tipHeight()).isEqualTo(open - 1);
    }

    /** T8, #155: with no ticks at all, s keeps proposing every next height on commit. */
    @Test
    void proposeOnCommitRunsOnTheStickyLeader() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        long handBack = nextHandBackAfter(tip());
        awaitTip(handBack);
        cluster.stopTicking(); // from here on, only propose-on-commit can start a height
        long start = tip();
        assertThat(start).isLessThan(handBack + 4);
        awaitTip(start + 4, 30_000);
        for (long height = start + 1; height <= start + 4; height++) {
            assertBlock(height, B, 0);
        }
    }

    /** T10: a full view-0 proposal from F at a height that is not a hand-back height, with s = B, is rejected. */
    @Test
    void aViewZeroProposalFromTheFixedProposerOffTheLatticeIsRejected() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        idle();
        long height = tip() + 1;
        if (height % K == 0) {
            cluster.fillNext(5);
            awaitTip(height);
            idle();
            height = tip() + 1;
        }
        cluster.engines[C].onConsensusMessage(forgedProposal(A, height, 0));
        verify(cluster.loggers[C], timeout(5_000)).warn(eq(NOT_THE_LEADER), eq(height), eq(0L));
    }

    /** T10: a full view-0 proposal from s at a hand-back height is rejected: F leads view 0 there (I5). */
    @Test
    void aViewZeroProposalFromTheStickyLeaderAtAHandBackHeightIsRejected() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        long handBack = idleJustBeforeAHandBack(2);
        cluster.engines[C].onConsensusMessage(forgedProposal(B, handBack, 0));
        verify(cluster.loggers[C], timeout(5_000)).warn(eq(NOT_THE_LEADER), eq(handBack), eq(0L));
    }

    /** A full proposal at {@code height}, view {@code view}, signed by {@code proposer}, on the current tip. */
    private AppMessage forgedProposal(int proposer, long height, long view) {
        AppMessage message = cluster.message(9_000_000 + (int) height);
        List<AppMessage> messages = List.of(message);
        AppBlock parent = block(height - 1);
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, EngineCluster.CHAIN, height, new byte[32], view,
                AppBlockCodec.blockHash(parent), 0, new byte[0], Math.max(parent.timestamp(),
                System.currentTimeMillis()), AppBlockCodec.messagesRoot(messages), new byte[32], messages,
                cluster.signers.get(proposer).publicKey(), new byte[0], FinalityCert.empty());
        return EngineCluster.signed(cluster.signers.get(proposer), ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(block), 800_000 + height);
    }

    private AppMessage awaitProposalFrom(int proposer, long height) throws InterruptedException {
        await("a proposal from " + proposer + " at " + height, 60_000, () -> cluster.sent.stream()
                .anyMatch(sent -> sent.from() == proposer && cluster.isFreshProposal(sent.envelope())
                        && cluster.heightOf(sent.envelope()) == height));
        return cluster.sent.stream().filter(sent -> sent.from() == proposer
                        && cluster.isFreshProposal(sent.envelope()) && cluster.heightOf(sent.envelope()) == height)
                .findFirst().orElseThrow().envelope();
    }

    @SuppressWarnings("unchecked")
    private long rejectedAsNotLeader(int member) {
        Map<String, Long> rejected = (Map<String, Long>) cluster.engines[member].compactMetrics()
                .snapshot("compact").get("rejected");
        return rejected.getOrDefault("leader", 0L);
    }

    private void idle() throws InterruptedException {
        cluster.stopLoad();
        awaitDrained();
    }


}
