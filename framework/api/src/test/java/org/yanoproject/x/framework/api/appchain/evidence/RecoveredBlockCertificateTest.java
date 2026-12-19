package org.yanoproject.x.framework.api.appchain.evidence;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-068 T8 (a) and (b): a block certified in a later view than its header view (scheme 1) is
 * verified on the certifying view, and gives the same message proof as a scheme-0 holder of it.
 */
class RecoveredBlockCertificateTest {
    private static final String CHAIN = "recovered-chain";
    private static final byte[] SEED_A = filled(1);
    private static final byte[] SEED_B = filled(2);
    private static final Set<String> MEMBERS = Set.of(publicKey(SEED_A), publicKey(SEED_B));
    private static final long ORIGIN_VIEW = 0;
    private static final long RECOVERY_VIEW = 1;

    @Test
    void messageInclusionProofOverASchemeOneBlockIsTheSchemeZeroProof() {
        AppBlock unsigned = unsignedBlock(3, AppBlock.GENESIS_PREV_HASH, 3);
        AppBlock schemeZero = certify(unsigned, ORIGIN_VIEW);
        AppBlock schemeOne = certify(unsigned, RECOVERY_VIEW);
        assertThat(schemeOne.cert().scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
        assertThat(AppBlockCodec.blockHash(schemeOne)).isEqualTo(AppBlockCodec.blockHash(schemeZero));

        for (AppMessage message : schemeOne.messages()) {
            MessageInclusionProof proof = MessageInclusionProof.fromBlock(
                    schemeOne, message.getMessageId()).orElseThrow();
            // The proof binds the block hash and messages root only, never the certificate, so the
            // unchanged verifier accepts it exactly as for the scheme-0 holder of the same block.
            assertThat(proof).usingRecursiveComparison().isEqualTo(MessageInclusionProof.fromBlock(
                    schemeZero, message.getMessageId()).orElseThrow());
            assertThat(proof.verifiesRoot()).isTrue();
            assertThat(proof.verifies(CHAIN, schemeOne.height(), AppBlockCodec.blockHash(schemeZero),
                    schemeOne.messagesRoot(), message.getMessageId())).isTrue();
        }
    }

    @Test
    void evidenceOverASchemeOneBlockVerifiesOnTheCertifyingView() {
        AppBlock first = certify(unsignedBlock(3, filled(9), 1), RECOVERY_VIEW);
        AppBlock last = certify(unsignedBlock(4, AppBlockCodec.blockHash(first), 0), ORIGIN_VIEW);
        EvidenceBundle bundle = bundle(first, last);

        assertThat(EvidenceVerifier.verify(bundle, CHAIN, MEMBERS, 2).valid()).isTrue();
        EvidenceBundle transported = EvidenceBundleCodec.fromJson(EvidenceBundleCodec.toJson(bundle));
        assertThat(transported.blocks().getFirst().cert().view()).isEqualTo(RECOVERY_VIEW);
        assertThat(EvidenceVerifier.verify(transported, CHAIN, MEMBERS, 2).valid()).isTrue();

        // The same block as held by a scheme-0 member verifies too, under the same block hash.
        AppBlock schemeZeroFirst = certify(unsignedBlock(3, filled(9), 1), ORIGIN_VIEW);
        assertThat(EvidenceVerifier.verify(bundle(schemeZeroFirst, last), CHAIN, MEMBERS, 2).valid()).isTrue();
    }

    @Test
    void rejectsACertificateWhoseSignaturesSignAnotherViewThanItCertifies() {
        AppBlock unsigned = unsignedBlock(3, filled(9), 1);
        AppBlock last = certify(unsignedBlock(4, AppBlockCodec.blockHash(unsigned), 0), ORIGIN_VIEW);

        // Scheme 1 claiming view 1 over signatures of the header view.
        AppBlock claimsLaterView = unsigned.withCert(FinalityCert.of(ORIGIN_VIEW, RECOVERY_VIEW,
                signatures(ConsensusDigests.commit(unsigned, ORIGIN_VIEW))));
        assertThat(EvidenceVerifier.verify(bundle(claimsLaterView, last), CHAIN, MEMBERS, 2).valid()).isFalse();
        // Scheme 0 over signatures of view 1: a header-view verifier must not accept a later view's votes.
        AppBlock claimsHeaderView = unsigned.withCert(new FinalityCert(FinalityCert.SCHEME_ED25519,
                signatures(ConsensusDigests.commit(unsigned, RECOVERY_VIEW))));
        assertThat(EvidenceVerifier.verify(bundle(claimsHeaderView, last), CHAIN, MEMBERS, 2).valid()).isFalse();
        // Scheme 1 over signatures of view 2 while claiming view 1.
        AppBlock wrongLaterView = unsigned.withCert(FinalityCert.of(ORIGIN_VIEW, RECOVERY_VIEW,
                signatures(ConsensusDigests.commit(unsigned, RECOVERY_VIEW + 1))));
        assertThat(EvidenceVerifier.verify(bundle(wrongLaterView, last), CHAIN, MEMBERS, 2).valid()).isFalse();
        // An unsupported scheme is never verified.
        AppBlock unsupported = unsigned.withCert(new FinalityCert(2,
                signatures(ConsensusDigests.commit(unsigned, ORIGIN_VIEW))));
        assertThat(EvidenceVerifier.verify(bundle(unsupported, last), CHAIN, MEMBERS, 2).valid()).isFalse();
    }

    private static EvidenceBundle bundle(AppBlock first, AppBlock last) {
        return new EvidenceBundle(CHAIN, first.messages().getFirst().getMessageIdHex(), List.of(first, last),
                MEMBERS.stream().sorted().toList(), 2, new EvidenceBundle.AnchorRef(last.height(),
                HexUtil.encodeHexString(AppBlockCodec.blockHash(last)), "ab".repeat(32), 42));
    }

    private static AppBlock certify(AppBlock unsigned, long certifyingView) {
        return unsigned.withCert(FinalityCert.of(unsigned.view(), certifyingView,
                signatures(ConsensusDigests.commit(unsigned, certifyingView))));
    }

    private static List<FinalityCert.Signature> signatures(byte[] digest) {
        return List.of(SEED_A, SEED_B).stream().map(seed -> new FinalityCert.Signature(
                KeyGenUtil.getPublicKeyFromPrivateKey(seed),
                CryptoConfiguration.INSTANCE.getSigningProvider().sign(digest, seed))).toList();
    }

    private static AppBlock unsignedBlock(long height, byte[] prevHash, int messages) {
        List<AppMessage> body = java.util.stream.LongStream.rangeClosed(height * 10, height * 10 + messages - 1)
                .mapToObj(RecoveredBlockCertificateTest::message).toList();
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, filled(5), ORIGIN_VIEW, prevHash, 0,
                new byte[0], 1_000 + height, AppBlockCodec.messagesRoot(body), filled(7), body,
                KeyGenUtil.getPublicKeyFromPrivateKey(SEED_A), new byte[0], FinalityCert.empty());
    }

    private static AppMessage message(long sequence) {
        byte[] sender = KeyGenUtil.getPublicKeyFromPrivateKey(SEED_A);
        byte[] body = ("recovered-" + sequence).getBytes(StandardCharsets.UTF_8);
        long expires = 2_000_000_000L;
        return AppMessage.builder().version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, "evidence", sender, sequence, expires, body))
                .chainId(CHAIN).topic("evidence").sender(sender).senderSeq(sequence).expiresAt(expires)
                .body(body).authScheme(0).authProof(CryptoConfiguration.INSTANCE.getSigningProvider().sign(
                        AppMessage.signedBodyBytes(CHAIN, "evidence", sender, sequence, expires, body), SEED_A))
                .build();
    }

    private static String publicKey(byte[] seed) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
