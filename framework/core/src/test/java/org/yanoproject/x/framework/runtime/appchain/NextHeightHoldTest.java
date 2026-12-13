package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/** The #155 hold keeps a next-height proposal only from the member that leads that height and view. */
@Timeout(60)
class NextHeightHoldTest {

    @TempDir
    Path directory;

    private EngineCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
        }
    }

    /**
     * B still has height 1 open (its commits, certificate and prepared certificate are held back) when A, which leads
     * height 2, proposes it. B holds that proposal. C, which does not lead height 2, then sends ten height-2
     * proposals on B's open round: none is held, so they cannot push the leader's proposal out of the bounded hold,
     * and height 2 finalizes (C takes no part there) with B's vote for the leader's block.
     */
    @Test
    void aNextHeightProposalFromANonLeaderIsNotHeld() throws Exception {
        cluster = new EngineCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.start();
        cluster.holdRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        cluster.fill(1, 3);
        cluster.engines[A].proposeTick();
        await("A and C finalize height 1", () -> cluster.engines[A].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        // C takes no part at height 2: it finalizes with A's and B's votes once B commits height 1.
        cluster.dropRule = (from, to, envelope) -> (from == C || to == C) && cluster.heightOf(envelope) >= 2;
        cluster.fill(4, 3);
        cluster.engines[A].proposeTick();
        await("A proposes height 2", () -> cluster.proposals(A).size() == 2);
        AppMessage leadersEnvelope = cluster.sent.stream().filter(sent -> sent.from() == A
                        && cluster.isFreshProposal(sent.envelope())).toList().getLast().envelope();
        String leadersId = leadersEnvelope.getMessageIdHex();
        // The leader's full bytes, kept with its vote lock (ADR-070 D10): a compact proposal carries only the ids.
        AppBlock leaders = AppBlockCodec.deserializeCanonical(
                cluster.ledgers.get(A).metaBytes(AppLedgerStore.lockedValueKey(2)), cluster.blockMaxBytes);
        assertThat(leaders.height()).isEqualTo(2);
        await("B holds the leader's proposal", () -> cluster.engines[B].heldNextHeightProposalIds()
                .contains(leadersId));
        assertThat(cluster.engines[B].tipHeight()).isZero();

        for (int index = 0; index < 10; index++) {
            AppBlock forged = new AppBlock(leaders.version(), leaders.chainId(), 2,
                    leaders.consensusContextDigest(), 0, leaders.prevHash(), leaders.l1Slot(),
                    leaders.l1BlockHash(), leaders.timestamp() + index + 1, leaders.messagesRoot(),
                    leaders.stateRoot(), leaders.messages(), cluster.signers.get(C).publicKey(), new byte[0],
                    leaders.cert());
            AppMessage envelope = EngineCluster.signed(cluster.signers.get(C), ConsensusCodec.TOPIC_PROPOSE,
                    AppBlockCodec.serialize(forged), 5_000 + index);
            cluster.engines[B].onConsensusMessage(envelope);
        }
        assertThat(cluster.engines[B].heldNextHeightProposalIds()).as("only the leader's proposal is held")
                .containsExactly(leadersId);

        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("A and B finalize height 2", () -> cluster.engines[A].tipHeight() == 2
                && cluster.engines[B].tipHeight() == 2);
        assertThat(cluster.preparedHashes(B, 2, 0))
                .containsExactly(HexUtil.encodeHexString(AppBlockCodec.blockHash(leaders)));
        assertThat(cluster.ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(leaders));
    }
}
