package org.yanoproject.x.client;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 T8(b) and D8: a certified state proof whose certificate was signed in a later view than the
 * block header view (scheme 1, {@code view} present) verifies on that view; scheme-0 JSON is unchanged.
 */
class ProofVerifierCertifiedViewTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] SEED = filled(7);
    private static final String MEMBER = Hex.encode(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));

    @Test
    void certifiedProofOfASchemeOneCertificateVerifiesOnItsCertifyingView() throws Exception {
        ObjectNode envelope = recordedEnvelope();
        long headerView = envelope.path("block").path("view").asLong();
        long certifyingView = headerView + 1;
        ObjectNode certificate = certificate(1, certifyingView, sign(envelope, certifyingView));
        envelope.set("finalityCertificate", certificate);

        AppChainClient.Proof proof = AppChainClient.decodeProofEnvelope(JSON.writeValueAsString(envelope));

        assertThat(proof.finalityCertificate().scheme()).isEqualTo(1);
        assertThat(proof.finalityCertificate().view()).isEqualTo(certifyingView);
        assertThat(ProofVerifier.verifyCertified(proof, trust(envelope))).isTrue();
    }

    @Test
    void rejectsACertificateWhoseSignaturesSignAnotherView() throws Exception {
        ObjectNode envelope = recordedEnvelope();
        long headerView = envelope.path("block").path("view").asLong();

        // Scheme 0 (header view) over signatures of a later view.
        envelope.set("finalityCertificate", certificate(0, null, sign(envelope, headerView + 1)));
        assertThat(ProofVerifier.verifyCertified(decode(envelope), trust(envelope))).isFalse();
        // Scheme 1 claiming a later view over signatures of the header view.
        envelope.set("finalityCertificate", certificate(1, headerView + 1, sign(envelope, headerView)));
        assertThat(ProofVerifier.verifyCertified(decode(envelope), trust(envelope))).isFalse();
        // Scheme 1 over signatures of view + 2 while claiming view + 1.
        envelope.set("finalityCertificate", certificate(1, headerView + 1, sign(envelope, headerView + 2)));
        assertThat(ProofVerifier.verifyCertified(decode(envelope), trust(envelope))).isFalse();

        // Scheme 1 whose view equals the header view is not canonical, even over correct signatures.
        envelope.set("finalityCertificate", certificate(0, null, sign(envelope, headerView)));
        AppChainClient.Proof schemeZero = decode(envelope);
        assertThat(ProofVerifier.verifyCertified(schemeZero, trust(envelope))).isTrue();
        AppChainClient.Proof equalView = withCertificate(schemeZero, new AppChainClient.FinalityCertificate(
                1, headerView, schemeZero.finalityCertificate().signatures()));
        assertThat(ProofVerifier.verifyCertified(equalView, trust(envelope))).isFalse();
        AppChainClient.Proof schemeZeroWithView = withCertificate(schemeZero, new AppChainClient.FinalityCertificate(
                0, headerView, schemeZero.finalityCertificate().signatures()));
        assertThat(ProofVerifier.verifyCertified(schemeZeroWithView, trust(envelope))).isFalse();
        AppChainClient.Proof unsupported = withCertificate(schemeZero, new AppChainClient.FinalityCertificate(
                2, null, schemeZero.finalityCertificate().signatures()));
        assertThat(ProofVerifier.verifyCertified(unsupported, trust(envelope))).isFalse();
    }

    @Test
    void viewIsPresentExactlyForSchemeOne() throws Exception {
        ObjectNode envelope = recordedEnvelope();
        List<String[]> signatures = sign(envelope, 1);

        envelope.set("finalityCertificate", certificate(0, 1L, signatures));
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);
        envelope.set("finalityCertificate", certificate(1, null, signatures));
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);
        envelope.set("finalityCertificate", certificate(1, 0L, signatures));
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);
        ObjectNode textView = certificate(1, null, signatures);
        textView.put("view", "1");
        envelope.set("finalityCertificate", textView);
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);

        envelope.set("finalityCertificate", certificate(0, null, signatures));
        assertThat(decode(envelope).finalityCertificate().view()).isNull();
    }

    @Test
    void schemeOneAcceptsOnlyAscendingSignersAndOnlySchemesZeroAndOneParse() throws Exception {
        ObjectNode envelope = recordedEnvelope();
        long view = envelope.path("block").path("view").asLong() + 1;
        byte[] secondSeed = filled(8);
        String second = Hex.encode(KeyGenUtil.getPublicKeyFromPrivateKey(secondSeed));
        List<String[]> ascending = new java.util.ArrayList<>(List.of(sign(envelope, view).getFirst(),
                sign(envelope, view, secondSeed, second)));
        ascending.sort(java.util.Comparator.comparing(pair -> pair[0]));
        var trust = new ProofVerifier.FinalityTrustContext(envelope.path("chainId").asText(),
                envelope.path("profile").asText(), envelope.path("genesisId").asText(), Set.of(MEMBER, second), 2,
                envelope.path("block").path("consensusContextDigest").asText());

        envelope.set("finalityCertificate", certificate(1, view, ascending));
        AppChainClient.Proof sorted = decode(envelope);
        assertThat(ProofVerifier.verifyCertified(sorted, trust)).isTrue();

        envelope.set("finalityCertificate", certificate(1, view, ascending.reversed()));
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);
        AppChainClient.Proof descending = withCertificate(sorted, new AppChainClient.FinalityCertificate(1, view,
                sorted.finalityCertificate().signatures().reversed()));
        assertThat(ProofVerifier.verifyCertified(descending, trust)).isFalse();

        // Scheme 0 keeps the order its holder collected.
        long headerView = view - 1;
        List<String[]> headerViewSignatures = new java.util.ArrayList<>(List.of(sign(envelope, headerView).getFirst(),
                sign(envelope, headerView, secondSeed, second)));
        headerViewSignatures.sort(java.util.Comparator.comparing((String[] pair) -> pair[0]).reversed());
        envelope.set("finalityCertificate", certificate(0, null, headerViewSignatures));
        assertThat(ProofVerifier.verifyCertified(decode(envelope), trust)).isTrue();

        for (int scheme : List.of(2, 7)) {
            envelope.set("finalityCertificate", certificate(scheme, null, ascending));
            assertThatThrownBy(() -> decode(envelope)).as("scheme %d", scheme)
                    .isInstanceOf(AppChainClient.AppChainClientException.class);
        }
    }

    @Test
    void parserRefusesAnEqualOrLowerViewDuplicateSignersAndMoreSignaturesThanMembers() throws Exception {
        ObjectNode envelope = recordedEnvelope();
        // The parser binds the certificate to the header it arrives with (verification is separate).
        ((ObjectNode) envelope.get("block")).put("view", 3);
        String[] signature = sign(envelope, 4).getFirst();
        for (long view : List.of(1L, 2L, 3L)) {
            envelope.set("finalityCertificate", certificate(1, view, List.<String[]>of(signature)));
            assertThatThrownBy(() -> decode(envelope)).as("view %d", view)
                    .isInstanceOf(AppChainClient.AppChainClientException.class);
        }
        envelope.set("finalityCertificate", certificate(1, 4L, List.<String[]>of(signature)));
        assertThat(decode(envelope).finalityCertificate().view()).isEqualTo(4);

        envelope.set("finalityCertificate", certificate(1, 4L, List.of(signature, signature)));
        assertThatThrownBy(() -> decode(envelope)).isInstanceOf(AppChainClient.AppChainClientException.class);

        List<String[]> thirtyTwo = new java.util.ArrayList<>();
        for (int index = 1; index <= 32; index++) {
            thirtyTwo.add(new String[]{String.format("%02x", index).repeat(32), "00".repeat(64)});
        }
        envelope.set("finalityCertificate", certificate(0, null, thirtyTwo));
        assertThat(decode(envelope).finalityCertificate().signatures()).hasSize(32);
        List<String[]> thirtyThree = new java.util.ArrayList<>(thirtyTwo);
        thirtyThree.add(new String[]{"21".repeat(32), "00".repeat(64)});
        for (int scheme : List.of(0, 1)) {
            envelope.set("finalityCertificate", certificate(scheme, scheme == 1 ? 4L : null, thirtyThree));
            assertThatThrownBy(() -> decode(envelope)).as("scheme %d", scheme)
                    .isInstanceOf(AppChainClient.AppChainClientException.class);
        }
    }

    private static ObjectNode recordedEnvelope() throws Exception {
        try (var input = ProofVerifierCertifiedViewTest.class.getResourceAsStream(
                "/proofs/main-310b9f37b-certified-orders.json")) {
            return (ObjectNode) JSON.readTree(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static AppChainClient.Proof decode(ObjectNode envelope) throws Exception {
        return AppChainClient.decodeProofEnvelope(JSON.writeValueAsString(envelope));
    }

    private static List<String[]> sign(ObjectNode envelope, long view) throws Exception {
        return List.<String[]>of(sign(envelope, view, SEED, MEMBER));
    }

    private static String[] sign(ObjectNode envelope, long view, byte[] seed, String member) throws Exception {
        AppChainClient.Proof proof = decode(withSchemeZeroPlaceholder(envelope));
        byte[] digest = proof.block().canonicalHeader(proof.chainId()).commitDigest(view);
        return new String[]{member, Hex.encode(CryptoConfiguration.INSTANCE.getSigningProvider().sign(digest, seed))};
    }

    private static ObjectNode withSchemeZeroPlaceholder(ObjectNode envelope) {
        ObjectNode copy = envelope.deepCopy();
        copy.set("finalityCertificate", certificate(0, null, List.<String[]>of(
                new String[]{MEMBER, "00".repeat(64)})));
        return copy;
    }

    private static ObjectNode certificate(int scheme, Long view, List<String[]> signatures) {
        ObjectNode certificate = JSON.createObjectNode();
        certificate.put("scheme", scheme);
        if (view != null) {
            certificate.put("view", view);
        }
        var array = certificate.putArray("signatures");
        signatures.forEach(pair -> array.addObject().put("signer", pair[0]).put("signature", pair[1]));
        return certificate;
    }

    private static ProofVerifier.FinalityTrustContext trust(ObjectNode envelope) {
        return new ProofVerifier.FinalityTrustContext(envelope.path("chainId").asText(),
                envelope.path("profile").asText(), envelope.path("genesisId").asText(), Set.of(MEMBER), 1,
                envelope.path("block").path("consensusContextDigest").asText());
    }

    private static AppChainClient.Proof withCertificate(AppChainClient.Proof proof,
                                                       AppChainClient.FinalityCertificate certificate) {
        return new AppChainClient.Proof(proof.keyHex(), proof.chainId(), proof.stateRootHex(), proof.proofWireHex(),
                proof.valueHex(), proof.finalizedAtHeight(), proof.committedHeight(), proof.proofSchemaVersion(),
                proof.profile(), proof.backend(), proof.commitmentFormatId(), proof.formatFingerprintHex(),
                proof.genesisIdHex(), proof.proofEncodingId(), proof.nativeVersioning(), proof.physicalDelete(),
                proof.oldestProvableHeight(), proof.presence(), proof.block(), certificate);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
