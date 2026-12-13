package org.yanoproject.x.framework.api.appchain.effects;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** The lifted list commitment keeps the effects bytes and gives outcomes their own domain. */
class ListCommitmentTest {

    @Test
    void effectsRootIsByteIdenticalToTheOriginalMerkleizer() {
        Random random = new Random(11);
        for (int count = 0; count <= 40; count++) {
            List<byte[]> leaves = leaves(random, count);
            assertThat(FxKeys.effectsRoot(leaves)).isEqualTo(reference(leaves, "yano:fx:list-root:v1"));
        }
    }

    @Test
    void outcomesUseTheirOwnDomain() {
        List<byte[]> leaves = leaves(new Random(3), 5);
        assertThat(OutcomeKeys.outcomesRoot(leaves)).isEqualTo(reference(leaves, "yano:ox:list-root:v1"))
                .isNotEqualTo(FxKeys.effectsRoot(leaves));
    }

    @Test
    void everyProofVerifiesAndOnlyAtItsOwnShape() {
        Random random = new Random(5);
        for (int count = 1; count <= 33; count++) {
            List<byte[]> leaves = leaves(random, count);
            byte[] root = OutcomeKeys.outcomesRoot(leaves);
            for (int index = 0; index < count; index++) {
                List<EffectProofStep> path = OutcomeKeys.outcomeProof(leaves, index);
                assertThat(OutcomeKeys.verifyOutcomeProof(leaves.get(index), index, count, path, root)).isTrue();
                assertThat(OutcomeKeys.verifyOutcomeProof(leaves.get(index), index, count + 1, path, root))
                        .isFalse();
                if (count > 1) {
                    int other = (index + 1) % count;
                    assertThat(OutcomeKeys.verifyOutcomeProof(leaves.get(index), other, count, path, root))
                            .isFalse();
                }
                assertThat(FxKeys.verifyEffectsProof(leaves.get(index), index, count, path, root)).isFalse();
            }
        }
    }

    @Test
    void theStreamingBuilderMatchesTheListForEveryShape() {
        Random random = new Random(17);
        for (int count = 1; count <= 70; count++) {
            List<byte[]> leaves = leaves(random, count);
            for (int index = 0; index < count; index++) {
                ListCommitment.Streaming streaming = OutcomeKeys.streamingProof(count, index);
                leaves.forEach(streaming::add);
                assertThat(streaming.root()).isEqualTo(OutcomeKeys.outcomesRoot(leaves));
                assertThat(streaming.path()).usingRecursiveFieldByFieldElementComparator()
                        .isEqualTo(OutcomeKeys.outcomeProof(leaves, index));
            }
        }
    }

    @Test
    void emptyListCommitsToZeros() {
        assertThat(OutcomeKeys.outcomesRoot(List.of())).isEqualTo(new byte[32]);
    }

    private static List<byte[]> leaves(Random random, int count) {
        List<byte[]> leaves = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] leaf = new byte[32];
            random.nextBytes(leaf);
            leaves.add(leaf);
        }
        return leaves;
    }

    /** The pre-lift FxKeys algorithm, verbatim in behaviour. */
    private static byte[] reference(List<byte[]> hashes, String domain) {
        if (hashes.isEmpty()) {
            return new byte[32];
        }
        List<byte[]> level = new ArrayList<>(hashes);
        while (level.size() > 1) {
            List<byte[]> next = new ArrayList<>();
            for (int i = 0; i + 1 < level.size(); i += 2) {
                byte[] combined = new byte[64];
                System.arraycopy(level.get(i), 0, combined, 0, 32);
                System.arraycopy(level.get(i + 1), 0, combined, 32, 32);
                next.add(Blake2bUtil.blake2bHash256(combined));
            }
            if ((level.size() & 1) == 1) {
                next.add(level.getLast());
            }
            level = next;
        }
        byte[] tag = domain.getBytes(StandardCharsets.UTF_8);
        return Blake2bUtil.blake2bHash256(ByteBuffer.allocate(tag.length + 4 + 32)
                .put(tag).putInt(hashes.size()).put(level.getFirst()).array());
    }
}
