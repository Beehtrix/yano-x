package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T9: governed membership and the sticky view on a governed 4-member chain at threshold 3, plus the D6
 * latency case. Approvals come from B, C and D (A, the fixed proposer F, signs the ordinary load). The hand-back
 * interval is large here, so the activations land between hand-back heights.
 */
@Timeout(300)
class StickyViewGovernanceTest extends StickyViewClusterSupport {

    private static final long WIDE_K = 1 << 20;
    private static final long LAG = 3;

    /** A governed removal of s taking effect at h gives s(h) = F (D4): F leads view 0 at h. */
    @Test
    void removingTheStickyLeaderHandsViewZeroToTheFixedProposer() throws Exception {
        start();
        failFixedProposer();
        cluster.bringUp(A, B);
        long activation = approve(GovernedMembership.OP_REMOVE, B);
        assertThat(activation % WIDE_K).isNotZero();
        awaitTip(activation + 1);
        assertThat(cluster.groups[C].membersAt(activation)).doesNotContain(key(B));
        assertBlock(activation - 1, B, 0);
        assertBlock(activation, A, 0);
        assertBlock(activation + 1, A, 0);
    }

    /**
     * A governed add of a key that sorts before every member shifts every index of M(h), but s is a key and stays the
     * same member (D4).
     */
    @Test
    void addingAMemberKeepsTheStickyLeader() throws Exception {
        start();
        failFixedProposer();
        String addedKey = null;
        for (int fill = 100; addedKey == null; fill++) {
            String candidate = EngineCluster.signer(fill).publicKeyHex();
            if (candidate.compareTo(cluster.signers.get(A).publicKeyHex()) < 0) {
                addedKey = candidate;
            }
        }
        long activation = approve(GovernedMembership.OP_ADD,
                HexUtil.decodeHexString(addedKey));
        awaitTip(activation + 1);
        assertThat(cluster.groups[C].membersAt(activation)).hasSize(5).contains(addedKey);
        assertBlock(activation, B, activation % WIDE_K == 0 ? 1 : 0);
        assertBlock(activation + 1, B, (activation + 1) % WIDE_K == 0 ? 1 : 0);
    }

    /**
     * A node outside the genesis members follows until a governed add of its key activates, then votes: it signs no
     * timeout before its epoch starts, and prepares and commits from its first height on.
     */
    @Test
    void aLateJoinerVotesOnceItsEpochActivates() throws Exception {
        EngineCluster created = cluster(5, 3);
        created.handBackInterval(WIDE_K);
        created.governed = true;
        int joiner = 4;
        created.members.remove(created.signers.get(joiner).publicKeyHex());
        run(created);
        cluster.startLoad(40);
        awaitTip(3);
        long activation = approve(GovernedMembership.OP_ADD, joiner);
        awaitTip(activation);
        assertThat(cluster.groups[C].membersAt(activation)).contains(key(joiner));

        // It follows by catch-up until then, so its first votes come once it holds the live tip.
        EngineCluster.await("the joiner prepares and commits from its epoch on", 60_000, () -> {
            List<EngineCluster.Sent> sends = joinerSends(joiner);
            return sends.stream().anyMatch(sent -> sent.tipAtSend() + 1 >= activation
                    && ConsensusCodec.TOPIC_PREPARE.equals(sent.envelope().getTopic()))
                    && sends.stream().anyMatch(sent -> sent.tipAtSend() + 1 >= activation
                    && ConsensusCodec.TOPIC_COMMIT.equals(sent.envelope().getTopic()));
        });
        // A guard, not proof: no timeout was due before activation in this scenario, so this holds without the
        // broadcastTimeout membership check too.
        assertThat(joinerSends(joiner)).as("no timeout before its epoch").noneMatch(sent ->
                sent.tipAtSend() + 1 < activation && ConsensusCodec.TOPIC_TIMEOUT.equals(sent.envelope().getTopic()));
    }

    private List<EngineCluster.Sent> joinerSends(int joiner) {
        return cluster.sentSince(0).stream().filter(sent -> sent.from() == joiner).toList();
    }

    /** A governed removal of F stays void, judged against the committed F (D9). */
    @Test
    void removingTheFixedProposerStaysVoid() throws Exception {
        start();
        long activation = approve(GovernedMembership.OP_REMOVE, A);
        awaitTip(activation + 1);
        assertThat(cluster.groups[C].membersAt(activation)).hasSize(4).contains(key(A));
        assertBlock(activation, A, 0);
    }

    /**
     * D6 latency case: the block at h, proposed by s = B, activates B's own removal at h + 1 (lag 1). C still has h
     * open when F proposes h + 1, so its hold judges that proposal with the membership it knows (B still a member,
     * s = B) and does not keep it. Once C commits h, F's proposal is handled again and h + 1 finalizes at view 0 with
     * C's vote (required: three members at threshold 3), with no view change.
     */
    @Test
    void aParentThatRemovesItsOwnProposerCostsNoViewChange() throws Exception {
        start();
        failFixedProposer();
        cluster.bringUp(A, B);
        cluster.stopLoad();
        await("the pools drain", 60_000, () -> Arrays.stream(cluster.upMembers())
                .allMatch(member -> cluster.pools[member].size() == 0));
        long parent = tip() + 1;
        assertThat(parent % WIDE_K).isNotZero();
        assertThat((parent + 1) % WIDE_K).isNotZero();
        cluster.holdRule = (from, to, envelope) -> to == C && cluster.heightOf(envelope) == parent
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        submitApprovals(GovernedMembership.OP_REMOVE, cluster.signers.get(B).publicKey(), 1);
        await("A, B and D commit the parent", 60_000, () -> cluster.engines[A].tipHeight() >= parent
                && cluster.engines[D].tipHeight() >= parent);
        AppBlock removing = cluster.block(A, parent);
        assertThat(cluster.memberOf(removing.proposer())).isEqualTo(B);
        assertThat(cluster.groups[A].membersAt(parent + 1)).doesNotContain(key(B));
        int sentBefore = cluster.sent.size();
        cluster.fillNext(5);
        await("F proposes the next height", 30_000, () -> cluster.sentSince(sentBefore).stream()
                .anyMatch(sent -> sent.from() == A && cluster.isFreshProposal(sent.envelope())
                        && cluster.heightOf(sent.envelope()) == parent + 1));
        Thread.sleep(200);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("C commits the next height", 30_000, () -> cluster.engines[C].tipHeight() >= parent + 1);
        assertThat(cluster.block(C, parent + 1).view()).isZero();
        assertThat(cluster.memberOf(cluster.block(C, parent + 1).proposer())).isEqualTo(A);
        assertThat(cluster.sentSince(sentBefore)).as("no view change")
                .noneMatch(sent -> ConsensusCodec.TOPIC_TIMEOUT.equals(sent.envelope().getTopic()));
    }

    private void start() throws InterruptedException {
        EngineCluster created = cluster(4, 3);
        created.handBackInterval(WIDE_K);
        created.governed = true;
        run(created);
        cluster.startLoad(40);
        awaitTip(3);
    }

    /**
     * B, C and D approve {@code op} on {@code member}'s key; returns the height at which it takes effect (the height
     * of the block that finalizes the third approval plus the lag).
     */
    private long approve(int op, int member) throws InterruptedException {
        return approve(op, cluster.signers.get(member).publicKey());
    }

    private long approve(int op, byte[] subject) throws InterruptedException {
        List<AppMessage> approvals = submitApprovals(op, subject, LAG);
        long[] included = new long[1];
        await("the approvals finalize", 60_000, () -> {
            long tip = cluster.engines[C].tipHeight();
            long found = 0;
            int seen = 0;
            for (long height = 1; height <= tip; height++) {
                for (AppMessage message : cluster.block(C, height).messages()) {
                    if (approvals.stream().anyMatch(approval -> Arrays.equals(approval.getMessageId(),
                            message.getMessageId()))) {
                        seen++;
                        found = height;
                    }
                }
            }
            included[0] = found;
            return seen == approvals.size();
        });
        return included[0] + LAG;
    }

    private int nextApproval = 1;

    private List<AppMessage> submitApprovals(int op, byte[] subject, long lag) {
        byte[] command = GovernedMembership.encodeCommand(op, subject, 0, lag);
        int sequence = nextApproval++;
        List<AppMessage> approvals = List.of(
                EngineCluster.signed(cluster.signers.get(B), GovernedMembership.TOPIC, command, sequence),
                EngineCluster.signed(cluster.signers.get(C), GovernedMembership.TOPIC, command, sequence),
                EngineCluster.signed(cluster.signers.get(D), GovernedMembership.TOPIC, command, sequence));
        for (int member : cluster.upMembers()) {
            approvals.forEach(cluster.pools[member]::add);
        }
        return approvals;
    }

    private String key(int member) {
        return cluster.signers.get(member).publicKeyHex();
    }
}
