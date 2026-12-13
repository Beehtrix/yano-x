package org.yanoproject.x.client;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceBundle;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceVerifier;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.proof.MessageProofPackageV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MessageProofVerifierCertificateTest {
    private static final String CHAIN = "certificate-chain";
    private static final byte[] SEED = filled(1);
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));
    private static final StateCommitmentIdentity IDENTITY = StateCommitmentIdentity.explicit(
            StateCommitmentProfiles.MPF, filled(3));

    @Test
    void acceptsCertificateEvidenceForTheProvenBlock() {
        AppMessage target = message(1);
        AppBlock block = signedBlock(5, filled(9), List.of(target));
        var result = MessageProofVerifier.verify(
                proofPackage(target, MessageInclusionProof.fromBlock(block, target.getMessageId()).orElseThrow(),
                        evidence(target, block)), trust());

        assertThat(result.accepted()).isTrue();
        assertThat(result.finalityEvidence()).isEqualTo(ProofLabVocabulary.FinalityEvidence.CERTIFICATE);
    }

    @Test
    void certificateEvidenceMustCoverTheProvenBlock() {
        AppMessage target = message(1);
        AppBlock proven = signedBlock(5, filled(9), List.of(target));
        MessageInclusionProof inclusion = MessageInclusionProof.fromBlock(proven, target.getMessageId())
                .orElseThrow();

        AppBlock otherHeight = signedBlock(6, filled(9), List.of(target));
        AppBlock otherMessages = signedBlock(5, filled(9), List.of(target, message(2)));
        AppBlock otherHash = signedBlock(5, filled(8), List.of(target));
        assertThat(otherHash.messagesRoot()).isEqualTo(proven.messagesRoot());
        assertThat(AppBlockCodec.blockHash(otherHash)).isNotEqualTo(inclusion.blockHash());
        for (AppBlock evidenceBlock : List.of(otherHeight, otherMessages, otherHash)) {
            EvidenceBundle evidence = evidence(target, evidenceBlock);
            assertThat(EvidenceVerifier.verify(evidence, CHAIN, Set.of(MEMBER), 1).valid()).isTrue();
            var result = MessageProofVerifier.verify(proofPackage(target, inclusion, evidence), trust());
            assertThat(result.accepted()).as("evidence block %d", evidenceBlock.height()).isFalse();
            assertThat(result.finalityEvidence()).isEqualTo(ProofLabVocabulary.FinalityEvidence.UNVERIFIED);
        }
    }

    private static MessageProofPackageV1 proofPackage(AppMessage target, MessageInclusionProof inclusion,
                                                      EvidenceBundle evidence) {
        return new MessageProofPackageV1(MessageProofPackageV1.SCHEMA, CHAIN, IDENTITY, target.getMessageId(),
                target, inclusion, evidence, null, null, null,
                MessageProofPackageV1.VerificationPolicy.FINALITY_ONLY,
                ProofLabVocabulary.Availability.LOCALLY_RETAINED, null);
    }

    private static MessageProofVerifier.TrustContext trust() {
        return new MessageProofVerifier.TrustContext(CHAIN, IDENTITY, 5, filled(7), null,
                ProofLabVocabulary.TrustLevel.CALLER_PINNED_ROOT,
                new EvidenceVerifier.TrustContext(CHAIN, Set.of(MEMBER), 1));
    }

    private static EvidenceBundle evidence(AppMessage target, AppBlock block) {
        return new EvidenceBundle(CHAIN, HexFormat.of().formatHex(target.getMessageId()), List.of(block),
                List.of(MEMBER), 1, null);
    }

    private static AppBlock signedBlock(long height, byte[] previousHash, List<AppMessage> messages) {
        byte[] proposer = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);
        AppBlock unsigned = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, previousHash, 0, new byte[0],
                1_000 + height, AppBlockCodec.messagesRoot(messages), filled(7), messages, proposer,
                FinalityCert.empty());
        byte[] signature = CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(ConsensusDigests.commit(unsigned, unsigned.view()), SEED);
        return unsigned.withCert(new FinalityCert(FinalityCert.SCHEME_ED25519,
                List.of(new FinalityCert.Signature(proposer, signature))));
    }

    private static AppMessage message(long sequence) {
        byte[] sender = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);
        byte[] body = ("certificate-" + sequence).getBytes(StandardCharsets.UTF_8);
        long expires = 2_000_000_000L;
        byte[] id = AppMessage.computeMessageId(CHAIN, "records", sender, sequence, expires, body);
        byte[] proof = CryptoConfiguration.INSTANCE.getSigningProvider().sign(
                AppMessage.signedBodyBytes(CHAIN, "records", sender, sequence, expires, body), SEED);
        return AppMessage.builder().version(AppMessage.ENVELOPE_VERSION).messageId(id).chainId(CHAIN)
                .topic("records").sender(sender).senderSeq(sequence).expiresAt(expires).body(body)
                .authScheme(0).authProof(proof).build();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
