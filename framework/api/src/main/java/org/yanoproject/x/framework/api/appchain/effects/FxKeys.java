package org.yanoproject.x.framework.api.appchain.effects;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Reserved effect-system trie keys and the effectsRoot merkleizer (ADR
 * app-layer/010 F4). The {@code ~fx/} first bytes are reserved in the trie
 * keyspace — {@code AppStateWriter} rejects application writes under this
 * prefix — mirroring the {@code ~} reserved-topic convention. Exposed in
 * core-api so external verifiers and clients can construct proof keys.
 */
public final class FxKeys {

    /** Reserved trie-key prefix: {@code "~fx/"} (bytes 7E 66 78 2F). */
    public static final byte[] RESERVED_PREFIX = "~fx/".getBytes(StandardCharsets.UTF_8);

    /** Consensus cap shared by the kernel, proof builder and verifier. */
    public static final int MAX_EFFECTS_PER_BLOCK = 1_048_576;

    private static final byte[] ROOT_PREFIX = "~fx/root/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RESULTS_PREFIX = "~fx/results/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] DONE_PREFIX = "~fx/done/".getBytes(StandardCharsets.UTF_8);
    private static final ListCommitment LIST = new ListCommitment("yano:fx:list-root:v1", MAX_EFFECTS_PER_BLOCK);

    private FxKeys() {
    }

    /** {@code ~fx/root/<height 8BE>} → effectsRoot(H). Written only when the block emitted ≥ 1 effect. */
    public static byte[] effectsRootKey(long height) {
        return withHeight(ROOT_PREFIX, height);
    }

    /** {@code ~fx/results/<height 8BE>} → resultsRoot(H) ({@code outcome-commitment: per-block} mode). */
    public static byte[] resultsRootKey(long height) {
        return withHeight(RESULTS_PREFIX, height);
    }

    /** {@code ~fx/done/<idHash 32>} → blake2b-256(outcome envelope) ({@code per-effect} mode). */
    public static byte[] doneKey(EffectId effectId) {
        return doneKey(effectId.hash());
    }

    public static byte[] doneKey(byte[] effectIdHash) {
        ByteBuffer buffer = ByteBuffer.allocate(DONE_PREFIX.length + effectIdHash.length);
        buffer.put(DONE_PREFIX).put(effectIdHash);
        return buffer.array();
    }

    /** True when an application-supplied key trespasses on the reserved namespace. */
    public static boolean isReserved(byte[] key) {
        if (key == null || key.length < RESERVED_PREFIX.length) {
            return false;
        }
        for (int i = 0; i < RESERVED_PREFIX.length; i++) {
            if (key[i] != RESERVED_PREFIX[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Count-bound binary Merkle commitment (blake2b-256) over ordered effect
     * hashes, with the domain {@code "yano:fx:list-root:v1"} ({@link ListCommitment}).
     * Empty list → 32 zero bytes; an odd node is promoted UNCHANGED to the next
     * level (pass-through) — never duplicated, so lists differing only by a
     * repeated trailing leaf produce different roots (the CVE-2012-2459
     * malleability class). This deliberately differs from the legacy
     * duplicate-promotion in {@code AppBlockCodec.messagesRoot}, which is
     * frozen by the shipped block format (ADR-010 F4).
     */
    public static byte[] effectsRoot(List<byte[]> effectHashes) {
        return LIST.root(effectHashes);
    }

    /**
     * Build the ordered Merkle path for one effect hash. The path has exactly
     * one step per tree level, including explicit pass-through steps for an
     * unpaired final node. This makes the proof shape unambiguous to clients.
     */
    public static List<EffectProofStep> effectsProof(List<byte[]> effectHashes, int index) {
        return LIST.proof(effectHashes, index);
    }

    /** Verify an ordered effect-list proof and its exact pass-through shape. */
    public static boolean verifyEffectsProof(byte[] effectHash, int index, int count,
                                             List<EffectProofStep> path, byte[] expectedRoot) {
        return LIST.verify(effectHash, index, count, path, expectedRoot);
    }

    private static byte[] withHeight(byte[] prefix, long height) {
        ByteBuffer buffer = ByteBuffer.allocate(prefix.length + 8);
        buffer.put(prefix).putLong(height);
        return buffer.array();
    }
}
