package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T11, D5: historical blocks (catch-up, a re-proposal's origin header) are judged by their certificates and
 * justification evidence, never by the leader rule (I8). To get certified blocks whose proposer is a member but not the
 * leader the receiving member's rule names, the receiver runs with another hand-back interval than the members that
 * certified them, or the origin header is certified by a crafted quorum.
 */
@Timeout(300)
class StickyViewHistoryTest extends StickyViewClusterSupport {

    /**
     * B, C and D certify a chain with K = 4 while F is down: the hand-back heights 4 and 8 are B's at view 1. E, with
     * K = 1024, catches up across them: by its own rule view 1 of height 4 is C's, so judging history by the rule would
     * strand it; judged by the certificates it catches up.
     */
    @Test
    void certifiedBlocksAreCaughtUpWhateverTheReceiversLeaderRuleNames() throws Exception {
        EngineCluster created = cluster(5, 3);
        created.handBackInterval(4);
        created.handBackIntervals[E] = 0; // the protocol constant
        run(created);
        cluster.takeDown(E);
        cluster.startLoad(40);
        awaitTip(2);
        long failed = failFixedProposer();
        long handBack = (failed / 4 + 1) * 4;
        // Up to four heights above the failure: a later failure (under load) must not leave it uncommitted.
        awaitTip(Math.max(handBack, 8) + 2);
        assertThat(block(handBack).view()).isEqualTo(1);
        assertThat(cluster.memberOf(block(handBack).proposer())).isEqualTo(B);

        cluster.bringUp(E, B);
        assertThat(cluster.engines[E].tipHeight()).isGreaterThanOrEqualTo(handBack + 1);
        for (long height = 1; height <= handBack + 1; height++) {
            assertThat(AppBlockCodec.blockHash(cluster.block(E, height)))
                    .isEqualTo(AppBlockCodec.blockHash(cluster.block(B, height)));
        }
    }

    /**
     * A re-proposal whose origin header is certified (a prepared QC of B, C and D) but proposed at view 0 by C, which
     * is not leader(h, 0) = A, is accepted: D prepares it at view 1 from leader(h, 1) = B.
     */
    @Test
    void aCertifiedReproposalOriginIsAcceptedWhateverTheLeaderRuleNames() throws Exception {
        run(cluster(4, 3));
        // One message per block: with min-interval 0 a larger batch can split across two blocks and take height 3.
        cluster.fillNext(1);
        awaitTip(1);
        cluster.fillNext(1);
        awaitTip(2);
        await("the pools drain", 30_000, () -> Arrays.stream(cluster.pools).allMatch(pool -> pool.size() == 0));
        long height = 3;
        assertThat(tip()).isEqualTo(height - 1);
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == height
                && (cluster.isFreshProposal(envelope) || ConsensusCodec.TOPIC_TIMEOUT.equals(envelope.getTopic()));
        cluster.fillNext(5);
        await("A locks its own proposal at height 3", 30_000,
                () -> cluster.ledgers.get(A).metaBytes(AppLedgerStore.lockedValueKey(height)) != null);
        AppBlock leaders = AppBlockCodec.deserializeCanonical(
                cluster.ledgers.get(A).metaBytes(AppLedgerStore.lockedValueKey(height)), cluster.blockMaxBytes);
        AppBlock origin = new AppBlock(leaders.version(), leaders.chainId(), height,
                leaders.consensusContextDigest(), 0, leaders.prevHash(), leaders.l1Slot(), leaders.l1BlockHash(),
                leaders.timestamp(), leaders.messagesRoot(), leaders.stateRoot(), leaders.messages(),
                cluster.signers.get(C).publicKey(), new byte[0], FinalityCert.empty());
        byte[] context = new byte[32];
        byte[] blockHash = AppBlockCodec.blockHash(origin);
        byte[] valueHash = AppBlockCodec.valueHash(origin);
        List<FinalityCert.Signature> prepares = new ArrayList<>();
        for (int member : new int[]{B, C, D}) {
            prepares.add(new FinalityCert.Signature(cluster.signers.get(member).publicKey(),
                    cluster.signers.get(member).sign(CertifiedConsensusCodec.signingDigest(
                            CertifiedConsensusCodec.Phase.PREPARE, height, 0, context, blockHash, valueHash))));
        }
        byte[] qc = CertifiedConsensusCodec.encodeQc(new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, height, 0, context, blockHash, valueHash, prepares));
        List<CertifiedConsensusCodec.SignedTimeout> timeouts = new ArrayList<>();
        for (int member : new int[]{B, C, D}) {
            byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(height, 1, context, qc, new byte[0]);
            timeouts.add(new CertifiedConsensusCodec.SignedTimeout(cluster.signers.get(member).publicKey(),
                    new CertifiedConsensusCodec.Timeout(height, 1, context, qc, new byte[0],
                            cluster.signers.get(member).sign(digest))));
        }
        byte[] newView = CertifiedConsensusCodec.encodeNewView(
                new CertifiedConsensusCodec.NewViewCertificate(height, 1, context, timeouts));
        AppMessage reproposal = EngineCluster.signed(cluster.signers.get(B), ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(1, newView, AppBlockCodec.serialize(origin)), 700_000);

        cluster.engines[D].onConsensusMessage(reproposal);
        String expected = HexUtil.encodeHexString(blockHash);
        await("D prepares the re-proposed origin at view 1", 15_000,
                () -> cluster.preparedHashes(D, height, 1).contains(expected));
    }
}
