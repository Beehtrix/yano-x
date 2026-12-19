package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T5 (cascades) and T7 (ADR-068 recovered values) with {@code K = 8}. Members are sorted, A is F. The
 * expected leaders are D2's permutation, written out by hand in each test.
 */
@Timeout(400)
class StickyViewCascadeTest extends StickyViewClusterSupport {

    /** T5: the sticky backup fails while F is down; the member after it is live: one view change, a new s. */
    @Test
    void aFailedStickyBackupCostsOneViewChange() throws Exception {
        run(cluster(5, 3));
        cluster.startLoad(40);
        awaitTip(3);
        long failed = failFixedProposer();
        assertBlock(failed, B, 1);
        long settled = tip();
        cluster.takeDown(B);
        awaitTip(settled + 4);
        long moved = firstHeightNotProposedBy(B, failed, tip());
        // P(moved) = R(B) = [B, C, D, E, A] (or [A, B, C, D, E] at a hand-back height): C leads view 1 or 2.
        assertBlock(moved, C, moved % K == 0 ? 2 : 1);
        for (long height = moved + 1; height <= tip(); height++) {
            assertBlock(height, C, height % K == 0 ? 1 : 0);
        }
        assertThat(cluster.stickyOf(D)).isEqualTo(C);
    }

    /**
     * T5: F and the two members after it fail at once (7 members at threshold 4): the first height pays views 0, 1
     * and 2 once and D proposes at view 3; every later height is D's at view 0. Bringing B and C back changes nothing,
     * and F takes its leadership back at the hand-back height once it is back.
     */
    @Test
    void consecutiveFailuresAfterTheFixedProposerArePaidOnce() throws Exception {
        EngineCluster created = cluster(7, 4);
        created.roundTimeoutMs = 3_000;
        run(created);
        cluster.startLoad(40);
        awaitTip(3);
        long before = tip();
        if ((before + 2) % K == 0 || (before + 3) % K == 0) {
            awaitTip(before + 4);
            before = tip();
        }
        cluster.takeDown(A);
        cluster.takeDown(B);
        cluster.takeDown(C);
        awaitTip(before + 4, 120_000);
        long failed = firstHeightNotProposedBy(A, before - 1, tip());
        assertBlock(failed, D, 3);
        for (long height = failed + 1; height <= tip(); height++) {
            assertBlock(height, D, height % K == 0 ? 1 : 0);
        }

        cluster.bringUp(B, D);
        cluster.bringUp(C, D);
        long back = tip();
        awaitTip(back + 3);
        for (long height = back + 1; height <= tip(); height++) {
            assertThat(cluster.memberOf(block(height).proposer())).as("proposer of %d", height).isEqualTo(D);
        }
        cluster.bringUp(A, D);
        long handBack = nextHandBackAfter(tip() + 2);
        awaitTip(handBack + 1, 120_000);
        assertBlock(handBack, A, 0);
        assertBlock(handBack + 1, A, 0);
    }

    /**
     * T5, the §7.2 example: 7 members at threshold 5, sorted [F, A, B, C, D, E, G] (indices 0..6 here), s = B and A
     * down. At a hand-back height h, P(h) = [F, B, C, D, E, G, A]: F proposes at view 0, a quorum prepares, and F dies
     * before commit. B leads view 1 and recovers the value, whose origin proposer is F. At h + 1, s = F and P(h + 1) =
     * [F, A, B, ...]: views 0 and 1 time out (T + 2T) and B proposes at view 2 and becomes s.
     */
    @Test
    void cascadeAfterAFailedHandBack() throws Exception {
        EngineCluster created = cluster(7, 5);
        created.roundTimeoutMs = 3_000;
        run(created);
        cluster.startLoad(40);
        awaitTip(3);
        long before = tip();
        if ((before + 2) % K == 0 || (before + 3) % K == 0) {
            awaitTip(before + 4);
            before = tip();
        }
        // F (index 0) and A (index 1) down: index 2 (the ADR's B) wins view 2 and becomes s.
        cluster.takeDown(A);
        cluster.takeDown(B);
        awaitTip(before + 3, 120_000);
        long failed = firstHeightNotProposedBy(A, before - 1, tip());
        assertBlock(failed, C, 2);
        cluster.bringUp(A, C);
        long handBack = nextHandBackAfter(tip() + 3);
        cluster.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                && cluster.heightOf(envelope) == handBack
                && CertifiedConsensusCodec.decodeVote(envelope.getBody()).view() == 0;
        await("the up members hold the prepared certificate of F's hand-back block", 120_000, () ->
                IntStream.of(C, D, E, F6, G).allMatch(member -> cluster.ledgers.get(member)
                        .metaBytes(ConsensusRecordKeys.highestPrepared(handBack)) != null));
        assertBlockProposalAt(handBack, A);
        cluster.takeDown(A);
        awaitTip(handBack + 2, 120_000);
        AppBlock recovered = block(handBack);
        assertBlock(handBack, A, 0);
        assertThat(recovered.cert().certifyingView(0)).as("recovered in a later view").isPositive();
        assertBlock(handBack + 1, C, 2);
        assertBlock(handBack + 2, C, 0);
    }

    /**
     * T7: s (B, with F down) prepares a value at view 0 and crashes; it is re-proposed at view 1 by leader(h, 1) = C
     * and finalizes; s(h + 1) is the origin proposer B, so h + 1 pays one extra view change and C becomes s. A
     * re-proposal of the same value from a member that is not leader(h, 1) is rejected.
     */
    @Test
    void aRecoveredValueKeepsItsOriginProposerSticky() throws Exception {
        run(cluster(5, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        long height = nonHandBackHeightAhead();
        prepareThenCrash(height, B, C, D, E);
        AtomicBoolean forged = new AtomicBoolean();
        cluster.onSend = sent -> {
            if (sent.from() == C && ConsensusCodec.TOPIC_REPROPOSE.equals(sent.envelope().getTopic())
                    && forged.compareAndSet(false, true)) {
                cluster.engines[E].onConsensusMessage(EngineCluster.signed(cluster.signers.get(D),
                        ConsensusCodec.TOPIC_REPROPOSE, sent.envelope().getBody(), 900_000));
            }
        };
        awaitTip(height + 2, 120_000);
        assertBlock(height, B, 0);
        assertThat(block(height).cert().certifyingView(0)).isEqualTo(1);
        assertBlock(height + 1, C, 1);
        assertBlock(height + 2, C, 0);
        assertThat(forged).isTrue();
        verify(cluster.loggers[E], timeout(5_000)).warn(eq("Re-proposal at height {} for view {} is not from that "
                + "view's leader or not within the view lead — rejecting"), eq(height), eq(1L));
    }

    /**
     * T7: as above with the member after the origin proposer also down (7 members at threshold 4, F and C down): the
     * value is recovered at view 2 by D, and h + 1 pays views 0 and 1 (T + 2T) before D proposes at view 2.
     */
    @Test
    void aRecoveredValueWithTheNextMemberAlsoDownCostsTwoViewsAtTheNextHeight() throws Exception {
        EngineCluster created = cluster(7, 4);
        created.roundTimeoutMs = 3_000;
        run(created);
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        cluster.takeDown(C);
        long height = nonHandBackHeightAhead();
        prepareThenCrash(height, B, D, E, F6, G);
        awaitTip(height + 2, 120_000);
        assertBlock(height, B, 0);
        assertThat(block(height).cert().certifyingView(0)).isEqualTo(2);
        assertBlock(height + 1, D, 2);
        assertBlock(height + 2, D, 0);
    }

    /** A height a few blocks ahead, neither it nor the next one a hand-back height. */
    private long nonHandBackHeightAhead() {
        long height = tip() + 3;
        while (height % K == 0 || (height + 1) % K == 0 || (height + 2) % K == 0) {
            height++;
        }
        return height;
    }

    /**
     * The view-0 commits at {@code height} never arrive; once {@code holders} (the proposer first) all hold the
     * prepared certificate, the proposer goes down.
     */
    private void prepareThenCrash(long height, int proposer, int... holders) throws Exception {
        cluster.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                && cluster.heightOf(envelope) == height
                && CertifiedConsensusCodec.decodeVote(envelope.getBody()).view() == 0;
        await("the members hold the prepared certificate at height " + height, 120_000, () ->
                Arrays.stream(holders).allMatch(member -> cluster.ledgers.get(member)
                        .metaBytes(ConsensusRecordKeys.highestPrepared(height)) != null));
        assertBlockProposalAt(height, proposer);
        cluster.takeDown(proposer);
    }

    /** {@code proposer} sent the fresh view-0 proposal at {@code height}. */
    private void assertBlockProposalAt(long height, int proposer) {
        assertThat(cluster.sent).anySatisfy(sent -> {
            assertThat(sent.from()).isEqualTo(proposer);
            assertThat(cluster.isFreshProposal(sent.envelope())).isTrue();
            AppBlock header = cluster.proposedHeader(sent.envelope());
            assertThat(header.height()).isEqualTo(height);
            assertThat(header.view()).isZero();
        });
    }
}
