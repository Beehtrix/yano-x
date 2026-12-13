package org.yanoproject.x.proofs.onchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.julclang.core.PlutusData;
import org.julclang.core.types.JulcList;
import org.julclang.testkit.ContractTest;
import org.julclang.testkit.JulcEval;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BlockMessageRootOnChainVerifierTest extends ContractTest {
    private static final HexFormat HEX = HexFormat.of();

    @BeforeAll
    static void crypto() {
        initCrypto();
    }

    @Test
    void verifiesNestedSingleMessageVectorAndRejectsEveryBindingMutation() {
        byte[] messageId = filled(7);
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(9);
        byte[] value = entry(messageId, 1);
        byte[] root = singleLeafRoot(key, value);
        var proof = new BlockMessageRootOnChainVerifier.EntryProof(value, leafSuffix(key), JulcList.empty());
        var claim = new BlockMessageRootOnChainVerifier.Claim(proof, BigInteger.valueOf(9), messageId,
                BigInteger.ZERO, JulcList.empty());

        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(claim, root)).isTrue();
        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(claim, filled(8))).isFalse();
        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(new BlockMessageRootOnChainVerifier.Claim(proof,
                BigInteger.valueOf(10), messageId, BigInteger.ZERO, JulcList.empty()), root)).isFalse();
        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(new BlockMessageRootOnChainVerifier.Claim(proof,
                BigInteger.ZERO, messageId, BigInteger.ZERO, JulcList.empty()), root)).isFalse();
        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(new BlockMessageRootOnChainVerifier.Claim(proof,
                BigInteger.valueOf(9), filled(6), BigInteger.ZERO, JulcList.empty()), root)).isFalse();
        assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(new BlockMessageRootOnChainVerifier.Claim(proof,
                BigInteger.valueOf(9), messageId, BigInteger.ONE, JulcList.empty()), root))
                .as("an index past the entry's message count").isFalse();
    }

    /** T4: {@code prefix || u64be(H)} in Plutus equals the Java key, the Python vectors' key, for every height. */
    @Test
    void blockKeyMatchesTheOffChainIndexKey() throws IOException {
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        for (long height : new long[] {1, 9, 255, 256, 65536, 4294967296L, Long.MAX_VALUE}) {
            byte[] expected = FinalizedBlockMessageRootIndex.blockKey(height);
            assertThat(BlockMessageRootOnChainVerifier.blockKey(BigInteger.valueOf(height)))
                    .as("height %d", height).isEqualTo(expected);
            assertThat(eval.call("blockKey", BigInteger.valueOf(height)).asByteString())
                    .as("compiled, height %d", height).isEqualTo(expected);
        }
        JsonNode keys = vectors().path("keys");
        assertThat(keys).hasSize(4);
        for (JsonNode key : keys) {
            BigInteger height = new BigInteger(key.path("height").asText());
            assertThat(HEX.formatHex(eval.call("blockKey", height).asByteString()))
                    .as("compiled, vector height %s", height).isEqualTo(key.path("entryKey").asText());
        }
    }

    /**
     * T2 (julc half): every independent vector's entry, under its single-leaf state root, proves its last message
     * through the compiled verifier, and a claim at another height (T4: a record at any other key) fails.
     */
    @Test
    void theCompiledVerifierAcceptsEveryIndependentVectorAtItsHeightOnly() throws IOException {
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        JsonNode vectors = vectors().path("vectors");
        assertThat(vectors).hasSize(8);
        for (JsonNode vector : vectors) {
            long height = vector.path("height").asLong();
            byte[] value = HEX.parseHex(vector.path("entry").asText());
            byte[] key = HEX.parseHex(vector.path("entryKey").asText());
            byte[] root = HEX.parseHex(vector.path("singleLeafStateRoot").asText());
            assertThat(singleLeafRoot(key, value)).isEqualTo(root);
            List<PlutusData> siblings = new ArrayList<>();
            for (JsonNode sibling : vector.path("provenSiblings")) {
                siblings.add(PlutusData.bytes(HEX.parseHex(sibling.asText())));
            }
            byte[] messageId = HEX.parseHex(vector.path("provenMessageId").asText());
            long index = vector.path("provenIndex").asLong();
            String name = vector.path("name").asText();
            assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), height, messageId, index,
                    siblings), root).asBoolean()).as(name).isTrue();
            for (long other : new long[] {height - 1, height + 1}) {
                assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), other, messageId, index,
                        siblings), root).asBoolean()).as("%s claimed at %d", name, other).isFalse();
            }
        }
    }

    @Test
    void compiledVerifierRejectsHeightsOutsideTheKeyRange() {
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        byte[] messageId = filled(7);
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(9);
        byte[] value = entry(messageId, 1);
        byte[] root = singleLeafRoot(key, value);
        for (BigInteger height : List.of(BigInteger.ZERO, BigInteger.ONE.shiftLeft(63))) {
            assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), height, messageId,
                    0, List.of()), root).asBoolean()).as("height %s", height).isFalse();
        }
    }

    /** T4: an entry at any other key fails for the claimed height; the claim cannot name a key. */
    @Test
    void theEntryMustSitAtTheHeightKey() {
        byte[] messageId = filled(7);
        byte[] value = entry(messageId, 1);
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        for (byte[] key : List.of(FinalizedBlockMessageRootIndex.blockKey(10), filled(8),
                "~ox/root/".getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            byte[] root = singleLeafRoot(key, value);
            var proof = new BlockMessageRootOnChainVerifier.EntryProof(value, leafSuffix(key), JulcList.empty());
            var claim = new BlockMessageRootOnChainVerifier.Claim(proof, BigInteger.valueOf(9), messageId,
                    BigInteger.ZERO, JulcList.empty());
            assertThat(BlockMessageRootOnChainVerifier.verifyAtRoot(claim, root)).isFalse();
            assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), 9, messageId,
                    0, List.of()), root).asBoolean()).isFalse();
        }
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(9);
        assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), 9, messageId,
                0, List.of()), singleLeafRoot(key, value)).asBoolean()).isTrue();
    }

    /** The decoder reads only a canonical seven-field entry: the four-field record with a height is refused. */
    @Test
    void theCompiledVerifierRefusesAnythingButTheEntryShape() {
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        byte[] messageId = filled(7);
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(9);
        byte[] legacy = HEX.parseHex("8401095820" + HEX.formatHex(messageId) + "01");
        byte[] entry = entry(messageId, 1);
        byte[] trailing = java.util.Arrays.copyOf(entry, entry.length + 1);
        for (byte[] value : List.of(legacy, trailing)) {
            assertThat(eval.call("verifyAtRoot", claimData(value, leafSuffix(key), 9, messageId, 0, List.of()),
                    singleLeafRoot(key, value)).asBoolean()).isFalse();
        }
    }

    /**
     * Julc 0.1.0-pre16 lowered {@code index /= 2} and {@code result += 1} in the compiled loops as plain assignments,
     * so the script rejected every block of three or more messages although the Java method accepted them.
     */
    @Test
    void compiledVerifierAcceptsEveryMessageAndRejectsASwappedIndex() {
        JulcEval eval = JulcEval.forClass(BlockMessageRootOnChainVerifier.class);
        for (int count = 2; count <= 5; count++) {
            for (int index = 0; index < count; index++) {
                assertThat(verifyCompiled(eval, count, index, index))
                        .as("count %d, index %d", count, index).isTrue();
            }
        }
        for (int real = 0; real < 4; real++) {
            for (int claimed = 0; claimed < 4; claimed++) {
                if (claimed != real) {
                    assertThat(verifyCompiled(eval, 4, real, claimed))
                            .as("message %d claimed at index %d", real, claimed).isFalse();
                }
            }
        }
    }

    @Test
    void referenceValidatorCompilesToTheOnChainTarget() {
        assertThat(compileValidator(BlockMessageRootAnchorValidator.class).program()).isNotNull();
    }

    /** Prove message {@code real} of {@code count} with its own siblings, but claim it at {@code claimed}. */
    private static boolean verifyCompiled(JulcEval eval, int count, int real, int claimed) {
        List<byte[]> level = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            level.add(filled(0x10 + i));
        }
        byte[] messageId = level.get(real);
        List<PlutusData> siblings = new ArrayList<>();
        for (int index = real; level.size() > 1; index /= 2) {
            int width = level.size();
            siblings.add(PlutusData.bytes(level.get(index % 2 == 1 ? index - 1 : Math.min(index + 1, width - 1))));
            List<byte[]> parents = new ArrayList<>();
            for (int i = 0; i < width; i += 2) {
                parents.add(Blake2bUtil.blake2bHash256(concat(level.get(i), level.get(Math.min(i + 1, width - 1)))));
            }
            level = parents;
        }
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(9);
        byte[] value = entry(level.get(0), count);
        PlutusData claim = claimData(value, leafSuffix(key), 9, messageId, claimed, siblings);
        return eval.call("verifyAtRoot", claim, singleLeafRoot(key, value)).asBoolean();
    }

    private static PlutusData claimData(byte[] value, byte[] suffix, long height, byte[] messageId, long index,
                                        List<PlutusData> siblings) {
        return claimData(value, suffix, BigInteger.valueOf(height), messageId, index, siblings);
    }

    private static PlutusData claimData(byte[] value, byte[] suffix, BigInteger height, byte[] messageId,
                                        long index, List<PlutusData> siblings) {
        PlutusData proof = PlutusData.constr(0, PlutusData.bytes(value), PlutusData.bytes(suffix), PlutusData.list());
        return PlutusData.constr(0, proof, PlutusData.integer(height), PlutusData.bytes(messageId),
                PlutusData.integer(index), PlutusData.list(siblings.toArray(PlutusData[]::new)));
    }

    /** An entry for {@code count} messages under {@code messagesRoot}, with three outcomes. */
    private static byte[] entry(byte[] messagesRoot, int count) {
        return new FinalizedBlockMessageRootIndex.BlockRecord(messagesRoot, count, filled(0x0c), 3,
                1_700_000_009_000L, filled(0x0d)).canonicalBytes();
    }

    private static JsonNode vectors() throws IOException {
        return new ObjectMapper().readTree(Path.of("../../framework/api/src/test/resources/adr071/"
                + "entry-vectors-v1.json").toFile());
    }

    private static byte[] leafSuffix(byte[] key) {
        return encodeLeafSuffix(nibbles(Blake2bUtil.blake2bHash256(key)));
    }

    private static byte[] singleLeafRoot(byte[] key, byte[] value) {
        return Blake2bUtil.blake2bHash256(concat(leafSuffix(key), Blake2bUtil.blake2bHash256(value)));
    }

    private static byte[] nibbles(byte[] path) {
        byte[] result = new byte[path.length * 2];
        for (int index = 0; index < path.length; index++) {
            result[index * 2] = (byte) ((path[index] >>> 4) & 15);
            result[index * 2 + 1] = (byte) (path[index] & 15);
        }
        return result;
    }
    private static byte[] encodeLeafSuffix(byte[] suffix) {
        byte[] encoded = new byte[1 + suffix.length / 2];
        encoded[0] = (byte) 0xff;
        for (int index = 0; index < suffix.length; index += 2) {
            encoded[1 + index / 2] = (byte) ((suffix[index] << 4) | suffix[index + 1]);
        }
        return encoded;
    }
    private static byte[] concat(byte[] left, byte[] right) {
        byte[] result = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }
    private static byte[] filled(int value) {
        byte[] result = new byte[32];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
