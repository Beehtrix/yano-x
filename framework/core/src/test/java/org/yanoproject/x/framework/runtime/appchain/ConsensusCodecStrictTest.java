package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsensusCodecStrictTest {

    @Test
    void certificateNoticeRoundTripRequiresBoundedCanonicalWrapper() {
        byte[] hash = fill(32, 0x33);
        byte[] certificate = new byte[]{(byte) 0x80};
        byte[] encoded = ConsensusCodec.encodeCertNotice(9, hash, certificate);

        ConsensusCodec.CertNotice notice = ConsensusCodec.decodeCertNotice(encoded);

        assertThat(notice.height()).isEqualTo(9);
        assertThat(notice.blockHash()).isEqualTo(hash);
        assertThat(notice.certBytes()).isEqualTo(certificate);
        assertThatThrownBy(() -> ConsensusCodec.decodeCertNotice(
                ConsensusCodec.encodeCertNotice(9, new byte[31], certificate)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConsensusCodec.decodeCertNotice(
                ConsensusCodec.encodeCertNotice(9, hash, new byte[0])))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConsensusCodec.decodeCertNotice(
                ConsensusCodec.encodeCertNotice(9, hash,
                        new byte[AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES + 1])))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConsensusCodec.decodeCertNotice(
                withNonMinimalFirstUnsigned(encoded)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * ADR-068 D7: the persisted bound covers the re-proposal of a cutover's legacy value at the largest profile,
     * a maximal block plus a 32-member NewView and the framing ({@code P + R(32) + 64}), so a restart re-gossips it.
     */
    @Test
    void persistedEnvelopeBoundCoversALegacyReproposalAtTheLargestProfile() {
        long largest = AppChainConfig.MAX_BLOCK_BYTES - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES
                + AppChainEngine.newViewReserve(AppChainConfig.MAX_MEMBERS)
                + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES;
        assertThat((long) ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES).isEqualTo(largest);
        AppMessage envelope = new AppMessage(AppMessage.ENVELOPE_VERSION, fill(32, 0x11), "chain",
                ConsensusCodec.TOPIC_REPROPOSE, fill(32, 0x22), 1, 2, new byte[Math.toIntExact(largest)], 1,
                fill(64, 0x44));

        assertThat(ConsensusCodec.decodeEnvelope(ConsensusCodec.encodeEnvelope(envelope)).getBody())
                .hasSize(Math.toIntExact(largest));
    }

    @Test
    void persistedEnvelopeCarriesAMaximalProposal() {
        byte[] body = new byte[ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES];
        assertThat(body.length).as("a maximal proposal exceeds the per-message limit")
                .isGreaterThan(AppChainConfig.MAX_MESSAGE_BYTES);
        AppMessage envelope = new AppMessage(AppMessage.ENVELOPE_VERSION, fill(32, 0x11), "chain",
                ConsensusCodec.TOPIC_PROPOSE, fill(32, 0x22), 1, 2, body, 1, fill(64, 0x44));

        AppMessage decoded = ConsensusCodec.decodeEnvelope(ConsensusCodec.encodeEnvelope(envelope));

        assertThat(decoded.getBody()).hasSize(body.length);
        AppMessage oversized = new AppMessage(AppMessage.ENVELOPE_VERSION, fill(32, 0x11), "chain",
                ConsensusCodec.TOPIC_PROPOSE, fill(32, 0x22), 1, 2, new byte[body.length + 1], 1, fill(64, 0x44));
        assertThatThrownBy(() -> ConsensusCodec.decodeEnvelope(ConsensusCodec.encodeEnvelope(oversized)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hostileNestingIsRejectedBeforeRecursiveDecode() {
        byte[] nested = new byte[66];
        Arrays.fill(nested, 0, 33, (byte) 0x9f);
        Arrays.fill(nested, 33, 66, (byte) 0xff);

        assertThatThrownBy(() -> ConsensusCodec.decodeCertNotice(nested))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] fill(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    /** Re-encodes the array's small first unsigned item using non-minimal uint8. */
    private static byte[] withNonMinimalFirstUnsigned(byte[] canonical) {
        assertThat(canonical[0]).isEqualTo((byte) 0x83);
        assertThat(canonical[1] & 0xff).isLessThan(24);
        byte[] nonCanonical = new byte[canonical.length + 1];
        nonCanonical[0] = canonical[0];
        nonCanonical[1] = 0x18;
        nonCanonical[2] = canonical[1];
        System.arraycopy(canonical, 2, nonCanonical, 3, canonical.length - 2);
        return nonCanonical;
    }
}
