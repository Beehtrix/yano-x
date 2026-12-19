package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T4 (hand-back), T12 (idle) and T13 (idle hand-back with a peer timeout), on in-process clusters with
 * {@code K = 8}. Expected leaders follow D2 by hand: with F = A down, the member after A (B) wins view 1 once and
 * then leads view 0 of every height, except at hand-back heights, where A leads view 0 and B view 1.
 *
 * <p>These scenarios assert view 0 at named heights, which holds only while no member stalls past the round timeout.
 * A member's synced ledger writes were measured stalling 2 to 4 s on a loaded runner, so the class runs at
 * {@link #ROUND_TIMEOUT}, not the shared {@link #T}.</p>
 */
@Timeout(300)
class StickyViewHandBackTest extends StickyViewClusterSupport {

    /** The round timeout of these scenarios: above the measured write stalls, with margin. */
    static final long ROUND_TIMEOUT = 6_000;

    @Override
    long roundTimeoutMs() {
        return ROUND_TIMEOUT;
    }

    /**
     * T3/T4 core: with F down, one view change at the failure and one per hand-back height, none elsewhere (I5, I6);
     * then F restarts, catches up, follows B, and proposes at view 0 at the next hand-back height with no view change
     * there, and is the sticky leader afterwards.
     */
    @Test
    void theFixedProposerTakesItsLeadershipBackAtTheNextHandBackHeight() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        long failed = failFixedProposer();
        assertBlock(failed, B, 1);
        long through = nextHandBackAfter(failed) + 2;
        awaitTip(through);
        for (long height = failed + 1; height <= through; height++) {
            assertBlock(height, B, height % K == 0 ? 1 : 0);
        }
        assertThat(cluster.stickyOf(B)).isEqualTo(B);
        assertThat(cluster.leaderOf(C)).isIn(A, B);

        cluster.bringUp(A, B);
        awaitFixedProposerCaughtUp();
        long handBack = nextHandBackAfter(tip() + 2);
        awaitTip(handBack + 2);
        assertBlock(handBack, A, 0);
        assertBlock(handBack + 1, A, 0);
        assertBlock(handBack + 2, A, 0);
        for (long height = tip() - 2; height <= tip(); height++) {
            assertThat(cluster.memberOf(block(height).proposer())).isEqualTo(A);
        }
        assertThat(cluster.stickyOf(C)).isEqualTo(A);
        assertSameBlocks(handBack + 2);
    }

    /** T4 variant: F runs but is still behind at the hand-back height; the height pays one view change (§7.5). */
    @Test
    void aFixedProposerStillBehindAtTheHandBackHeightCostsOneViewChange() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        long failed = failFixedProposer();
        cluster.isolated.add(A);
        cluster.bringUp(A, B); // running again, but cut off: it stays behind
        long missed = nextHandBackAfter(tip() + 1);
        awaitTip(missed + 1);
        assertThat(cluster.engines[A].tipHeight()).isLessThan(missed);
        assertBlock(missed, B, 1);
        assertBlock(missed + 1, B, 0);

        cluster.isolated.remove(A); // it catches up and takes the next opportunity
        awaitFixedProposerCaughtUp();
        long next = nextHandBackAfter(tip() + 2);
        awaitTip(next + 1);
        assertBlock(next, A, 0);
        assertBlock(next + 1, A, 0);
        assertThat(failed).isLessThan(missed);
    }

    /**
     * T4 variant (§7.2): F proposes at a hand-back height, a quorum prepares, and F dies before any commit. The member
     * after F in P(h) (B) recovers the value at view 1 with origin proposer F, so s(h + 1) = F: with F down and B
     * live, height h + 1 pays one extra view change and B becomes s.
     */
    @Test
    void aFixedProposerThatPreparesAtTheHandBackHeightAndDiesCostsOneExtraViewChange() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        cluster.bringUp(A, B);
        awaitFixedProposerCaughtUp();
        long handBack = nextHandBackAfter(tip() + 3);
        // No view-0 commit at the hand-back height is delivered: the value prepares but does not finalize at view 0.
        cluster.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                && cluster.heightOf(envelope) == handBack
                && CertifiedConsensusCodec.decodeVote(envelope.getBody()).view() == 0;
        await("B, C and D hold the prepared certificate of A's hand-back block", 60_000, () ->
                List.of(B, C, D).stream().allMatch(member -> cluster.ledgers.get(member)
                        .metaBytes(ConsensusRecordKeys.highestPrepared(handBack)) != null));
        cluster.takeDown(A);
        awaitTip(handBack + 2);
        AppBlock recovered = block(handBack);
        assertBlock(handBack, A, 0);
        assertThat(recovered.cert().certifyingView(recovered.view())).as("finalized in the round of view 1")
                .isEqualTo(1);
        assertBlock(handBack + 1, B, 1);
        assertBlock(handBack + 2, B, 0);
        assertThat(cluster.stickyOf(C)).isEqualTo(B);
    }

    /**
     * T4 variant (D3): F wins a view {@code >= 1} at a non-hand-back height after the members before it in P(h) fail
     * to propose, and becomes s there, earlier than the next lattice height.
     */
    @Test
    void aFixedProposerThatWinsALaterViewBecomesStickyAtOnce() throws Exception {
        run(cluster(3, 2).handBackInterval(1 << 20)); // no hand-back height while F is back, at any block rate

        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        cluster.bringUp(A, B);
        // With the load stopped and the pools drained nobody proposes the target before the drop rule is in place.
        cluster.stopLoad();
        awaitDrained();
        long target = tip() + 1;
        assertThat(cluster.stickyOf(A)).isEqualTo(B);
        // P(target) = [B, C, A]: B's and C's proposals there never arrive, so A leads view 2.
        cluster.dropRule = (from, to, envelope) -> (from == B || from == C) && cluster.isFreshProposal(envelope)
                && cluster.heightOf(envelope) == target;
        cluster.startLoad(40);
        awaitTip(target + 1);
        assertBlock(target, A, 2);
        assertBlock(target + 1, A, 0);
        assertThat(cluster.stickyOf(B)).isEqualTo(A);
    }

    /** T12: with F down and the chain idle, no member times out; the first work after the gap is proposed by s. */
    @Test
    void anIdleChainNeverTimesOutAndTheStickyLeaderProposesTheNextWork() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        long settled = tip() + 1;
        if (settled % K == 0 || (settled + 1) % K == 0) {
            awaitTip(settled + 2);
        }
        cluster.stopLoad();
        await("the pools drain", 60_000, () -> List.of(B, C, D).stream()
                .allMatch(member -> cluster.pools[member].size() == 0));
        long idleTip = tip();
        if ((idleTip + 1) % K == 0) {
            cluster.fillNext(5);
            awaitTip(idleTip + 1);
            idleTip = tip();
            await("the pools drain", 60_000, () -> List.of(B, C, D).stream()
                    .allMatch(member -> cluster.pools[member].size() == 0));
        }
        int sentBefore = cluster.sent.size();
        // Longer than a round timeout, with a full one as margin.
        Thread.sleep(2 * ROUND_TIMEOUT);
        assertThat(cluster.sentSince(sentBefore)).as("no timeout while idle")
                .noneMatch(sent -> ConsensusCodec.TOPIC_TIMEOUT.equals(sent.envelope().getTopic()));
        assertThat(tip()).isEqualTo(idleTip);

        cluster.fillNext(5);
        awaitTip(idleTip + 1);
        assertBlock(idleTip + 1, B, 0);
    }

    /** T12 variant: F stopped while idle, and the first height with work is a hand-back height: s leads view 1. */
    @Test
    void theFirstWorkAtAHandBackHeightWithTheFixedProposerDownIsProposedAtViewOne() throws Exception {
        run(cluster(4, 3));
        long lastBeforeHandBack = K - 1;
        while (tip() < lastBeforeHandBack) {
            long now = tip();
            // One message, drained: a larger batch can split across two blocks, and its remainder would let F
            // propose the hand-back height before it is taken down.
            cluster.fillNext(1);
            awaitTip(now + 1);
            awaitDrained();
        }
        assertThat(tip()).isEqualTo(lastBeforeHandBack);
        cluster.takeDown(A);
        long started = System.currentTimeMillis();
        cluster.fillNext(5);
        awaitTip(K);
        assertThat(System.currentTimeMillis() - started).as("one round timeout").isGreaterThanOrEqualTo(ROUND_TIMEOUT);
        assertBlock(K, B, 1);
    }

    /**
     * T13 (§7.5): 4 members at threshold 3, F back and caught up. At a hand-back height only the two members other
     * than F and the sticky leader s have work: they time out view 0, the idle s times out on their timeouts, and its
     * vote is required to install view 1 (F, the idle view-0 leader, never times out). s then proposes at view 1 and
     * stays s; F leads view 0 at the next hand-back height once it has the work. s is B unless a member's stalled
     * durable writes cost one of the setup blocks a view change; the scenario holds for any s other than F.
     */
    @Test
    void theIdleThirdFollowersTimeoutCompletesTheQuorumThatSkipsAnIdleFixedProposer() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        // Idle while F is still down: with work in its pool, a caught-up F would correctly take a hand-back height
        // crossed while idling and become s. It returns to an idle chain with empty pools.
        long handBack = idleJustBeforeAHandBack(2);
        cluster.bringUp(A, B);
        assertThat(cluster.engines[A].tipHeight()).isEqualTo(handBack - 1);
        int sticky = cluster.stickyOf(A);
        assertThat(sticky).isNotEqualTo(A);
        for (int member : new int[]{B, C, D}) {
            assertThat(cluster.stickyOf(member)).isEqualTo(sticky);
        }
        assertThat(cluster.leaderOf(sticky)).isEqualTo(A);
        int[] busy = java.util.stream.IntStream.of(B, C, D).filter(member -> member != sticky).toArray();

        int first = cluster.fillNextOnly(5, busy);
        await("view 1 is installed on s", 60_000, () -> cluster.currentView(sticky) == 1);
        for (int member : new int[]{A, sticky}) {
            cluster.fillOnly(first, 5, member);
        }
        awaitTip(handBack);
        AppBlock skipped = block(handBack);
        assertBlock(handBack, sticky, 1);
        CertifiedConsensusCodec.NewViewCertificate newView =
                CertifiedConsensusCodec.decodeNewView(skipped.justification());
        Set<String> signers = newView.timeouts().stream()
                .map(timeout -> HexUtil.encodeHexString(timeout.signer())).collect(Collectors.toSet());
        assertThat(signers).as("the NewView's timeouts").hasSize(3)
                .contains(cluster.signers.get(B).publicKeyHex(), cluster.signers.get(C).publicKeyHex(),
                        cluster.signers.get(D).publicKeyHex())
                .doesNotContain(cluster.signers.get(A).publicKeyHex());

        cluster.fillNext(5);
        awaitTip(handBack + 1);
        assertBlock(handBack + 1, sticky, 0);

        cluster.startLoad(40);
        long next = handBack + K;
        awaitTip(next + 1);
        assertBlock(next, A, 0);
        assertBlock(next + 1, A, 0);
    }

    /**
     * F (A) holds every block B holds. Under load the chain moves on while F catches up, and the runtime's catch-up
     * of a member still behind waits a second and a half: the hand-back height a test picks must come after it.
     */
    private void awaitFixedProposerCaughtUp() throws InterruptedException {
        await("A caught up", 60_000, () -> cluster.engines[A].tipHeight() >= cluster.engines[B].tipHeight());
    }
}
