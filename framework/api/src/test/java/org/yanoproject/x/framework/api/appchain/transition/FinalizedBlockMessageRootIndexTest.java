package org.yanoproject.x.framework.api.appchain.transition;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 D1–D3: the per-block entry's key and value. T2: the Java encoder reproduces the independent vectors
 * ({@code adr071/entry_vectors.py}, Python {@code hashlib.blake2b} and a hand-written CBOR encoder) byte for byte;
 * T4 (off-chain half): the literal key of heights 1, 2, 2^32 and 2^63 - 1.
 */
class FinalizedBlockMessageRootIndexTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theJavaEncoderReproducesEveryIndependentVector() throws IOException {
        JsonNode vectors = vectors();
        assertThat(vectors.path("vectors")).hasSize(8);
        for (JsonNode vector : vectors.path("vectors")) {
            String name = vector.path("name").asText();
            long height = vector.path("height").asLong();
            int count = vector.path("messageCount").asInt();
            List<AppMessage> messages = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                messages.add(message(Blake2bUtil.blake2bHash256(("adr071-message-" + height + "-" + i)
                        .getBytes(StandardCharsets.US_ASCII))));
            }
            byte[] messagesRoot = AppBlockCodec.messagesRoot(messages);
            assertThat(HEX.formatHex(messagesRoot)).as(name).isEqualTo(vector.path("messagesRoot").asText());

            List<byte[]> hashes = new ArrayList<>();
            for (JsonNode record : vector.path("outcomeRecords")) {
                hashes.add(OutcomeRecordV1.decode(HEX.parseHex(record.asText())).hash());
            }
            byte[] outcomesRoot = OutcomeKeys.outcomesRoot(hashes);
            assertThat(HEX.formatHex(outcomesRoot)).as(name).isEqualTo(vector.path("outcomesRoot").asText());

            var entry = new FinalizedBlockMessageRootIndex.BlockRecord(messagesRoot, count, outcomesRoot,
                    hashes.size(), vector.path("timestampMs").asLong(),
                    HEX.parseHex(vector.path("parentStateRoot").asText()));
            assertThat(HEX.formatHex(entry.canonicalBytes())).as(name).isEqualTo(vector.path("entry").asText());
            assertThat(FinalizedBlockMessageRootIndex.decode(entry.canonicalBytes())).isEqualTo(entry);
            assertThat(HEX.formatHex(FinalizedBlockMessageRootIndex.blockKey(height))).as(name)
                    .isEqualTo(vector.path("entryKey").asText());
        }
    }

    @Test
    void theLiteralKeyOfEveryVectorHeight() throws IOException {
        for (JsonNode key : vectors().path("keys")) {
            long height = Long.parseUnsignedLong(key.path("height").asText());
            assertThat(HEX.formatHex(FinalizedBlockMessageRootIndex.blockKey(height)))
                    .as("height %s", key.path("height").asText()).isEqualTo(key.path("entryKey").asText());
        }
        assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.blockKey(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theKeyIsTheLiteralPrefixAndTheHeightUnderTheReservedPrefix() {
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(258);
        byte[] prefix = "~yano/finalized-block-messages/v1/block/".getBytes(StandardCharsets.US_ASCII);
        assertThat(Arrays.copyOf(key, prefix.length)).isEqualTo(prefix)
                .isEqualTo(FinalizedBlockMessageRootIndex.keyPrefix());
        assertThat(Arrays.copyOfRange(key, prefix.length, key.length))
                .isEqualTo(new byte[] {0, 0, 0, 0, 0, 0, 1, 2});
        assertThat(AppChainConsensusProfileCommitment.isReserved(key)).isTrue();
    }

    @Test
    void decodingRefusesEveryOtherShape() {
        byte[] root = new byte[32];
        Array legacy = new Array();
        legacy.add(new UnsignedInteger(1));
        legacy.add(new UnsignedInteger(9));
        legacy.add(new ByteString(root));
        legacy.add(new UnsignedInteger(1));
        assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.decode(CborSerializationUtil.serialize(legacy)))
                .as("the four-field record with a height").isInstanceOf(IllegalArgumentException.class);

        var entry = new FinalizedBlockMessageRootIndex.BlockRecord(filled(1), 1, root, 0, 10, filled(2));
        byte[] bytes = entry.canonicalBytes();
        byte[] trailing = Arrays.copyOf(bytes, bytes.length + 1);
        assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.decode(trailing))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] version = bytes.clone();
        version[1] = 2;
        assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.decode(version))
                .isInstanceOf(IllegalArgumentException.class);
        // A non-minimal timestamp head (uint8 head for the value 10) is not the canonical entry.
        byte[] nonCanonical = HEX.parseHex(HEX.formatHex(bytes).replace("000a5820", "00180a5820"));
        assertThat(nonCanonical).isNotEqualTo(bytes);
        assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.decode(nonCanonical))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalizedBlockMessageRootIndex.BlockRecord(filled(1), 1, filled(3), 0, 10,
                filled(2))).as("no outcomes, but a root").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalizedBlockMessageRootIndex.BlockRecord(filled(1), 1, root, 0, 10,
                new byte[31])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFormatDigestIsFixed() {
        assertThat(FinalizedBlockMessageRootIndex.formatDigest()).hasSize(32)
                .isEqualTo(FinalizedBlockMessageRootIndex.formatDigest());
    }

    static JsonNode vectors() throws IOException {
        try (InputStream in = FinalizedBlockMessageRootIndexTest.class.getResourceAsStream(
                "/adr071/entry-vectors-v1.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    private static AppMessage message(byte[] id) {
        return AppMessage.builder().version(1).messageId(id).chainId("chain").topic("records")
                .sender(new byte[32]).body(new byte[]{1}).authProof(new byte[0]).build();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
