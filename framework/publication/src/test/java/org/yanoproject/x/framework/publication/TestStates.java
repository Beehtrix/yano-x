package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.mpf.MpfTrie;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Plain-map model of a state, its normal MPF root, and the change sets and checkpoints between states. */
final class TestStates {
    static final PublicationIdentity IDENTITY = new PublicationIdentity("chain-a", filled(1), "asset-payments",
            "mpf-blake2b256-v1", filled(2));

    private TestStates() {
    }

    /** path → (key, value), ordered by unsigned path. */
    static TreeMap<ByteBuffer, byte[][]> state() {
        return new TreeMap<>((a, b) -> Arrays.compareUnsigned(a.array(), b.array()));
    }

    static void put(TreeMap<ByteBuffer, byte[][]> state, String key, byte[] value) {
        byte[] k = key.getBytes();
        state.put(ByteBuffer.wrap(Blake2bUtil.blake2bHash256(k)), new byte[][]{k, value});
    }

    static void remove(TreeMap<ByteBuffer, byte[][]> state, String key) {
        state.remove(ByteBuffer.wrap(Blake2bUtil.blake2bHash256(key.getBytes())));
    }

    static byte[] normalRoot(TreeMap<ByteBuffer, byte[][]> state) {
        MpfTrie trie = new MpfTrie(new PrehashedTrie.MemoryNodeStore());
        state.values().forEach(kv -> trie.put(kv[0], kv[1]));
        byte[] root = trie.getRootHash();
        return root != null ? root : new byte[32];
    }

    static StateEntry entry(byte[][] kv, DisclosureRules rules) {
        return rules.discloses(kv[0]) ? new StateEntry.Full(kv[0], kv[1])
                : new StateEntry.Redacted(Blake2bUtil.blake2bHash256(kv[0]), Blake2bUtil.blake2bHash256(kv[1]));
    }

    static List<StateEntry> checkpointEntries(TreeMap<ByteBuffer, byte[][]> state, DisclosureRules rules) {
        return state.values().stream().map(kv -> entry(kv, rules)).toList();
    }

    static List<StateEntry> diff(TreeMap<ByteBuffer, byte[][]> base, TreeMap<ByteBuffer, byte[][]> target,
                                 DisclosureRules rules) {
        TreeMap<ByteBuffer, StateEntry> changes = new TreeMap<>((a, b) -> Arrays.compareUnsigned(a.array(),
                b.array()));
        for (Map.Entry<ByteBuffer, byte[][]> entry : target.entrySet()) {
            byte[][] before = base.get(entry.getKey());
            if (before == null || !Arrays.equals(before[1], entry.getValue()[1])) {
                changes.put(entry.getKey(), entry(entry.getValue(), rules));
            }
        }
        for (ByteBuffer path : base.keySet()) {
            if (!target.containsKey(path)) {
                changes.put(path, new StateEntry.Delete(path.array()));
            }
        }
        return new ArrayList<>(changes.values());
    }

    static ChangeSetHeader header(byte[] base, byte[] root, DisclosureRules rules, int count) {
        return new ChangeSetHeader(IDENTITY, base, root, rules, count);
    }

    static TreeMap<ByteBuffer, byte[][]> random(Random random, int size) {
        TreeMap<ByteBuffer, byte[][]> state = state();
        for (int i = 0; i < size; i++) {
            byte[] value = new byte[1 + random.nextInt(40)];
            random.nextBytes(value);
            put(state, (random.nextBoolean() ? "ap/claim/" : "ap/used/") + random.nextInt(size * 4), value);
        }
        return state;
    }

    static TreeMap<ByteBuffer, byte[][]> copy(TreeMap<ByteBuffer, byte[][]> state) {
        TreeMap<ByteBuffer, byte[][]> copy = state();
        copy.putAll(state);
        return copy;
    }

    static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
