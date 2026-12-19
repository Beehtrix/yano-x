package org.yanoproject.x.framework.api.appchain.codec;

import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockHeader;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 T2: scheme-0 and scheme-1 finality certificates, their blocks and commit digests against
 * vectors produced by an independent encoder ({@code scripts/appchain/generate_finality_cert_vectors.py}:
 * cbor2 + PyNaCl), never by the code under test.
 */
class FinalityCertVectorsTest {

    @Test
    void encodesDecodesAndDigestsEveryValidVectorByteForByte() throws IOException {
        JsonNode vectors = vectors().get("valid");
        int scheme0 = 0;
        int scheme1 = 0;
        for (JsonNode vector : vectors) {
            AppBlock unsigned = block(vector.get("block"));
            long certifyingView = vector.get("certifyingView").asLong();
            FinalityCert cert = FinalityCert.of(unsigned.view(), certifyingView, signatures(vector));
            AppBlock block = unsigned.withCert(cert);
            String name = vector.get("name").asText();

            assertThat(cert.scheme()).as(name).isEqualTo(vector.get("scheme").asInt());
            assertThat(hex(AppBlockCodec.serializeCert(cert))).as(name).isEqualTo(vector.get("certHex").asText());
            assertThat(hex(AppBlockCodec.serialize(block))).as(name).isEqualTo(vector.get("blockHex").asText());
            assertThat(hex(AppBlockCodec.blockHash(block))).as(name).isEqualTo(vector.get("blockHash").asText());
            assertThat(hex(AppBlockCodec.valueHash(block))).as(name).isEqualTo(vector.get("valueHash").asText());

            FinalityCert decodedCert = AppBlockCodec.deserializeCertCanonical(bytes(vector.get("certHex")));
            assertThat(decodedCert.scheme()).as(name).isEqualTo(cert.scheme());
            assertThat(decodedCert.view()).as(name).isEqualTo(cert.view());
            assertThat(decodedCert.certifyingView(unsigned.view())).as(name).isEqualTo(certifyingView);
            AppBlock decoded = AppBlockCodec.deserializeCanonical(bytes(vector.get("blockHex")),
                    1024 * 1024);
            assertThat(hex(AppBlockCodec.serialize(decoded))).as(name).isEqualTo(vector.get("blockHex").asText());

            byte[] digest = bytes(vector.get("commitDigest"));
            assertThat(ConsensusDigests.certifiedCommit(decoded)).as(name).isEqualTo(digest);
            assertThat(ConsensusDigests.commit(decoded, certifyingView)).as(name).isEqualTo(digest);
            assertThat(AppBlockHeader.from(decoded).commitDigest(certifyingView)).as(name).isEqualTo(digest);
            for (FinalityCert.Signature signature : decoded.cert().signatures()) {
                assertThat(verify(signature, digest)).as(name).isTrue();
                // A verifier that signs the header view (scheme 0 only) cannot accept a scheme-1 certificate.
                assertThat(verify(signature, ConsensusDigests.commit(decoded, decoded.view())))
                        .as(name).isEqualTo(cert.scheme() == FinalityCert.SCHEME_ED25519);
            }
            if (cert.scheme() == FinalityCert.SCHEME_ED25519) {
                scheme0++;
            } else {
                scheme1++;
            }
        }
        assertThat(scheme0).isEqualTo(2);
        assertThat(scheme1).isEqualTo(3);
    }

    @Test
    void rejectsEveryNonCanonicalCertificateAndBlockVector() throws IOException {
        int checked = 0;
        for (JsonNode vector : vectors().get("invalid")) {
            byte[] encoded = bytes(vector.get("hex"));
            String name = vector.get("name").asText();
            if (vector.get("kind").asText().equals("cert")) {
                assertThatThrownBy(() -> AppBlockCodec.deserializeCertCanonical(encoded)).as(name)
                        .isInstanceOf(IllegalArgumentException.class);
            } else {
                assertThatThrownBy(() -> AppBlockCodec.deserializeCanonical(encoded, 1024 * 1024)).as(name)
                        .isInstanceOf(IllegalArgumentException.class);
            }
            checked++;
        }
        assertThat(checked).isEqualTo(30);
    }

    @Test
    void everyCertificateHasExactlyOneEncoding() throws IOException {
        AppBlock block = block(vectors().get("valid").get(0).get("block"));
        List<FinalityCert.Signature> signatures = List.of(new FinalityCert.Signature(new byte[32], new byte[64]));

        assertThat(FinalityCert.of(0, 0, signatures).scheme()).isEqualTo(FinalityCert.SCHEME_ED25519);
        assertThat(FinalityCert.of(0, 3, signatures))
                .satisfies(cert -> {
                    assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
                    assertThat(cert.view()).isEqualTo(3);
                });
        assertThatThrownBy(() -> FinalityCert.of(2, 1, signatures)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalityCert(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW, 0, signatures))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalityCert(FinalityCert.SCHEME_ED25519, 1, signatures))
                .isInstanceOf(IllegalArgumentException.class);
        FinalityCert equalView = new FinalityCert(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW, 2, signatures);
        assertThatThrownBy(() -> equalView.certifyingView(2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalityCert(7, signatures).certifyingView(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppBlockCodec.deserializeCertCanonical(
                AppBlockCodec.serializeCert(new FinalityCert(2, signatures))))
                .isInstanceOf(IllegalArgumentException.class);

        // Scheme 1 has one signature order (ascending unsigned signer bytes); scheme 0 keeps its order.
        byte[] high = new byte[32];
        high[0] = (byte) 0x80;
        byte[] low = new byte[32];
        low[0] = 0x7f;
        List<FinalityCert.Signature> descending = List.of(new FinalityCert.Signature(high, new byte[64]),
                new FinalityCert.Signature(low, new byte[64]));
        assertThat(FinalityCert.of(0, 1, descending).signatures()).extracting(FinalityCert.Signature::signer)
                .containsExactly(low, high);
        assertThat(FinalityCert.of(0, 1, descending.reversed()).signatures())
                .extracting(FinalityCert.Signature::signer).containsExactly(low, high);
        assertThat(FinalityCert.of(0, 0, descending).signatures()).extracting(FinalityCert.Signature::signer)
                .containsExactly(high, low);
        List<FinalityCert.Signature> duplicate = List.of(new FinalityCert.Signature(low, new byte[64]),
                new FinalityCert.Signature(high, new byte[64]), new FinalityCert.Signature(low.clone(), new byte[64]));
        assertThatThrownBy(() -> FinalityCert.of(0, 1, duplicate)).isInstanceOf(IllegalArgumentException.class);
        assertThat(AppBlockCodec.deserializeCertCanonical(AppBlockCodec.serializeCert(
                FinalityCert.of(0, 0, descending))).signatures()).extracting(FinalityCert.Signature::signer)
                .containsExactly(high, low);
        AppBlock viewTwo = new AppBlock(block.version(), block.chainId(), block.height(),
                block.consensusContextDigest(), 2, block.prevHash(), block.l1Slot(), block.l1BlockHash(),
                block.timestamp(), block.messagesRoot(), block.stateRoot(), List.of(), block.proposer(),
                new byte[]{1}, FinalityCert.empty());
        assertThatThrownBy(() -> viewTwo.withCert(equalView)).isInstanceOf(IllegalArgumentException.class);
    }

    private static AppBlock block(JsonNode block) {
        return new AppBlock(AppBlock.BLOCK_VERSION, block.get("chainId").asText(), block.get("height").asLong(),
                bytes(block.get("context")), block.get("view").asLong(), bytes(block.get("prevHash")),
                block.get("l1Slot").asLong(), bytes(block.get("l1BlockHash")), block.get("timestamp").asLong(),
                bytes(block.get("messagesRoot")), bytes(block.get("stateRoot")), List.of(),
                bytes(block.get("proposer")), bytes(block.get("justification")), FinalityCert.empty());
    }

    private static List<FinalityCert.Signature> signatures(JsonNode vector) {
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (JsonNode signature : vector.get("signatures")) {
            signatures.add(new FinalityCert.Signature(bytes(signature.get("signer")),
                    bytes(signature.get("signature"))));
        }
        return signatures;
    }

    private static boolean verify(FinalityCert.Signature signature, byte[] digest) {
        return CryptoConfiguration.INSTANCE.getSigningProvider()
                .verify(signature.signature(), digest, signature.signer());
    }

    private static JsonNode vectors() throws IOException {
        try (InputStream input = FinalityCertVectorsTest.class.getResourceAsStream(
                "/appchain/finality-cert/v1/vectors.json")) {
            return new ObjectMapper().readTree(input);
        }
    }

    private static byte[] bytes(JsonNode hex) {
        return HexUtil.decodeHexString(hex.asText());
    }

    private static String hex(byte[] bytes) {
        return HexUtil.encodeHexString(bytes);
    }
}
