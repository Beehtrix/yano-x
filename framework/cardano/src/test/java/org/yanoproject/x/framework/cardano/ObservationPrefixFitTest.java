package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The follower's mandatory-observation size check sees the execution context's block, which carries only
 * signed message fields. Its fit decision must still equal the proposer's, which measures the signed wire
 * form.
 */
class ObservationPrefixFitTest {

    private static final String CHAIN = "prefix-fit";
    private static final byte[] PROPOSER = fill(32, 9);

    @Test
    void theFollowerAgreesWhenTheNextObservationMissesTheLimitByTwentyBytes() {
        List<AppMessage> signed = List.of(
                observationMessage(1, fill(64, 0x11)),
                observationMessage(2, fill(64, 0x22)),
                observationMessage(3, fill(64, 0x33)));
        long withAllThree = AppBlockCodec.serialize(block(signed)).length;
        long limit = withAllThree - 20;

        // The proposer measures the signed wire form: the third observation does not fit, the first two do.
        AppBlock proposal = block(signed.subList(0, 2));
        assertThat((long) AppBlockCodec.serialize(proposal).length).isLessThanOrEqualTo(limit);
        assertThat(withAllThree).isGreaterThan(limit);

        // The follower checks the execution context's block and an unsigned input for the next observation.
        AppBlock followerView = AppBlockExecutionContext.fromValidatedBlock(proposal).block();
        assertThat(followerView.messages()).hasSize(2)
                .allSatisfy(message -> assertThat(message.getAuthProof()).isEmpty());
        AppMessage next = observationMessage(3, new byte[AppChainConfig.ED25519_SIGNATURE_BYTES]);

        assertThat(AppChainSubsystem.proposalFitsWith(followerView, next, limit)).isFalse();
        assertThat(AppChainSubsystem.proposalFitsWith(followerView, next, withAllThree)).isTrue();
    }

    private static AppMessage observationMessage(int index, byte[] authProof) {
        L1Observation observation = L1Observation.transaction(
                "block", fill(32, index), 0, 10 + index, fill(32, 100 + index), fill(200, index));
        String topic = observation.topic();
        byte[] body = observation.encode();
        long expiresAt = Long.MAX_VALUE;
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(CHAIN, topic, PROPOSER, 0, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(PROPOSER).senderSeq(0).expiresAt(expiresAt).body(body)
                .authScheme(AuthScheme.ED25519.getValue()).authProof(authProof)
                .build();
    }

    private static AppBlock block(List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 5, fill(32, 7), 100, fill(32, 8),
                1_700_000_000_000L, AppBlockCodec.messagesRoot(messages), new byte[32], messages, PROPOSER,
                FinalityCert.empty());
    }

    private static byte[] fill(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
