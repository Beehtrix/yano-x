package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Design A.1: the pre-hashed trie has the roots and proof wires of the normal trie, byte for byte. */
class PrehashedTrieTest {

    @Test
    void rootsAndProofWiresEqualTheNormalTrie() {
        Random random = new Random(42);
        for (int round = 0; round < 25; round++) {
            TreeMap<ByteBuffer, byte[][]> state = TestStates.state();
            int size = 1 + random.nextInt(200);
            List<byte[]> keys = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                byte[] key = new byte[1 + random.nextInt(80)];
                byte[] value = new byte[random.nextInt(3) == 0 ? 32 : random.nextInt(100)];
                random.nextBytes(key);
                random.nextBytes(value);
                keys.add(key);
                state.put(ByteBuffer.wrap(Blake2bUtil.blake2bHash256(key)), new byte[][]{key, value});
            }
            MpfTrie normal = new MpfTrie(new PrehashedTrie.MemoryNodeStore());
            PrehashedTrie prehashed = PrehashedTrie.inMemory();
            for (byte[][] kv : state.values()) {
                normal.put(kv[0], kv[1]);
                prehashed.load(random.nextBoolean() ? new StateEntry.Full(kv[0], kv[1])
                        : new StateEntry.Redacted(Blake2bUtil.blake2bHash256(kv[0]),
                        Blake2bUtil.blake2bHash256(kv[1])));
            }
            byte[] root = normal.getRootHash();
            assertThat(prehashed.rootHash()).isEqualTo(root);
            for (int probe = 0; probe < 10; probe++) {
                byte[] key = keys.get(random.nextInt(keys.size()));
                byte[] value = state.get(ByteBuffer.wrap(Blake2bUtil.blake2bHash256(key)))[1];
                byte[] wire = prehashed.proofWireForKey(key).orElseThrow();
                assertThat(wire).isEqualTo(normal.getProofWire(key).orElseThrow());
                assertThat(normal.verifyProofWire(root, key, value, true, wire)).isTrue();
                byte[] absent = ("absent-" + probe + "-" + round).getBytes();
                byte[] absence = prehashed.proofWireForKey(absent).orElseThrow();
                assertThat(absence).isEqualTo(normal.getProofWire(absent).orElseThrow());
                assertThat(normal.verifyProofWire(root, absent, null, false, absence)).isTrue();
            }
        }
    }

    @Test
    void applyRefusesNoOpsAndLoadRefusesRepeats() {
        PrehashedTrie trie = PrehashedTrie.inMemory();
        StateEntry.Full entry = new StateEntry.Full("k".getBytes(), new byte[]{1});
        trie.apply(entry);
        assertThatThrownBy(() -> trie.apply(entry)).hasMessageContaining("unchanged");
        assertThatThrownBy(() -> trie.load(entry)).hasMessageContaining("repeats");
        assertThatThrownBy(() -> trie.apply(new StateEntry.Delete(new byte[32]))).hasMessageContaining("absent");
        trie.apply(new StateEntry.Delete(entry.path()));
        assertThat(trie.rootHash()).isEqualTo(new byte[32]);
    }
}
