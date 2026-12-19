package org.yanoproject.x.proofs.onchain;

import com.fasterxml.jackson.databind.JsonNode;
import org.julclang.core.PlutusData;
import org.julclang.testkit.ContractTest;
import org.julclang.testkit.JulcEval;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.math.BigInteger;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.entryProof;

/**
 * The julc entry decoder ({@link BlockEntryOnChainLib#decode}) accepts exactly the entries the Java
 * {@code BlockRecord} and the payments client accept: a message count of at most 10,000, an outcome count of at most
 * 1,048,576, and an outcome count of zero only with 32 zero bytes as the outcomes root. Each independent Python vector
 * ({@code entries} in {@code onchain-vectors-v1.json}) goes through the Java decoder and two compiled readers: the
 * historical-state verifier (which reads only {@code parentStateRoot}, so only the decoder can refuse) and, for
 * one-message entries, the message-root verifier.
 */
class EntryDecodingVectorsTest extends ContractTest {
    private static final HexFormat HEX = HexFormat.of();

    private static JulcEval historical;
    private static JulcEval messages;

    @BeforeAll
    static void compile() {
        initCrypto();
        historical = JulcEval.forClass(HistoricalStateOnChainVerifier.class);
        messages = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
    }

    @Test
    void everyReaderAcceptsAndRefusesTheSameEntries() {
        JsonNode vectors = EntryOnChainFixtures.vectors().path("entries");
        assertThat(vectors).hasSize(7);
        int accepted = 0;
        for (JsonNode vector : vectors) {
            String name = vector.path("name").asText();
            boolean accept = vector.path("accept").asBoolean();
            long height = vector.path("height").asLong();
            byte[] key = HEX.parseHex(vector.path("entryKey").asText());
            byte[] value = HEX.parseHex(vector.path("entry").asText());
            byte[] suffix = HEX.parseHex(vector.path("leafSuffix").asText());
            byte[] root = HEX.parseHex(vector.path("anchoredRoot").asText());
            assertThat(FinalizedBlockMessageRootIndex.blockKey(height)).as(name).isEqualTo(key);

            if (accept) {
                assertThat(FinalizedBlockMessageRootIndex.decode(value).canonicalBytes()).as(name).isEqualTo(value);
                accepted++;
            } else {
                assertThatThrownBy(() -> FinalizedBlockMessageRootIndex.decode(value)).as(name)
                        .isInstanceOf(IllegalArgumentException.class);
            }

            PlutusData proof = entryProof(value, suffix, PlutusData.list());
            byte[] parent = historical.call("stateRootAt", proof, BigInteger.valueOf(height - 1), root)
                    .asByteString();
            assertThat(parent).as("historical reader, %s", name)
                    .isEqualTo(accept ? HEX.parseHex(vector.path("parentStateRoot").asText()) : new byte[0]);

            if (vector.path("messageCount").asLong() == 1) {
                byte[] messageId = HEX.parseHex(vector.path("messagesRoot").asText());
                PlutusData claim = PlutusData.constr(0, proof, PlutusData.integer(height),
                        PlutusData.bytes(messageId), PlutusData.integer(0), PlutusData.list());
                assertThat(messages.call("verifyAtRoot", claim, root).asBoolean()).as("message reader, %s", name)
                        .isEqualTo(accept);
            }
        }
        assertThat(accepted).isEqualTo(3);
    }
}
