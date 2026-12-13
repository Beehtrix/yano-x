package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.effects.ListCommitment;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;

/**
 * Reserved outcome-commitment trie keys, limits and the outcome-list merkleizer (ADR-059 §7 framework addition 15).
 *
 * <p>A state machine emits outcome records during {@code apply} through
 * {@link AppBlockExecutionContext#outcomes()}. For a block with at least one
 * record, the framework writes {@code ~ox/root/<height 8BE>} → {@link OutcomeRootV1}. The record bodies stay out of
 * the trie, in a side store. A record is proved by its Merkle path to the block's list root, plus a state proof of
 * the root leaf under any later state root that still holds it.</p>
 *
 * <p>The {@code ~ox/} keyspace is reserved on every chain: the framework refuses application writes under it,
 * whatever the effects settings say. Exposed so that verifiers and clients can build the proof key.</p>
 */
public final class OutcomeKeys {

    private static final byte[] RESERVED_PREFIX = "~ox/".getBytes(StandardCharsets.UTF_8);

    /** Consensus cap on records per block, as for effects. */
    public static final int MAX_OUTCOMES_PER_BLOCK = 1_048_576;

    /** Largest lookup key, in bytes. */
    public static final int MAX_LOOKUP_KEY_BYTES = 64;

    /** Largest record body, in bytes. */
    public static final int MAX_BODY_BYTES = 16 * 1024;

    /** Largest source id (a machine or component id), in UTF-8 bytes. */
    public static final int MAX_SOURCE_BYTES = 128;

    /** At most this many expired root leaves are pruned in one block. */
    public static final int MAX_PRUNED_PER_BLOCK = 64;

    /** The retention value that keeps every outcome forever. */
    public static final long FOREVER = Long.MAX_VALUE;

    private static final byte[] ROOT_PREFIX = "~ox/root/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] QUEUE_PREFIX = "~ox/queue/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] QUEUE_META = "~ox/queue-meta".getBytes(StandardCharsets.UTF_8);
    private static final ListCommitment LIST = new ListCommitment("yano:ox:list-root:v1", MAX_OUTCOMES_PER_BLOCK);

    private OutcomeKeys() {
    }

    /** The reserved trie-key prefix {@code "~ox/"} (bytes 7E 6F 78 2F), as a fresh copy. */
    public static byte[] reservedPrefix() {
        return RESERVED_PREFIX.clone();
    }

    /** {@code ~ox/root/<height 8BE>} → {@link OutcomeRootV1}, written only for a block with outcomes. */
    public static byte[] rootKey(long height) {
        if (height < 1) {
            throw new IllegalArgumentException("outcome heights start at 1");
        }
        return ByteBuffer.allocate(ROOT_PREFIX.length + 8).put(ROOT_PREFIX).putLong(height).array();
    }

    /** The height named by a {@link #rootKey}, or empty when {@code key} is not a root key. */
    public static OptionalLong heightOfRootKey(byte[] key) {
        if (key == null || key.length != ROOT_PREFIX.length + 8
                || !Arrays.equals(key, 0, ROOT_PREFIX.length, ROOT_PREFIX, 0, ROOT_PREFIX.length)) {
            return OptionalLong.empty();
        }
        long height = ByteBuffer.wrap(key, ROOT_PREFIX.length, 8).getLong();
        return height >= 1 ? OptionalLong.of(height) : OptionalLong.empty();
    }

    /**
     * {@code ~ox/queue/<seq 8BE>} → the height of a root leaf, in expiry order. Written only when the chain's
     * outcome retention is finite.
     */
    public static byte[] queueKey(long sequence) {
        if (sequence < 0) {
            throw new IllegalArgumentException("queue sequence must not be negative");
        }
        return ByteBuffer.allocate(QUEUE_PREFIX.length + 8).put(QUEUE_PREFIX).putLong(sequence).array();
    }

    /** {@code ~ox/queue-meta} → {@code [head, tail]} of the expiry queue. */
    public static byte[] queueMetaKey() {
        return QUEUE_META.clone();
    }

    /** True when {@code key} lies in the reserved {@code ~ox/} keyspace. */
    public static boolean isReserved(byte[] key) {
        return key != null && key.length >= RESERVED_PREFIX.length
                && Arrays.equals(key, 0, RESERVED_PREFIX.length, RESERVED_PREFIX, 0, RESERVED_PREFIX.length);
    }

    /**
     * The block's outcome list root over the record hashes ({@link OutcomeRecordV1#hash()}) in ordinal order: the
     * effects list commitment with its own domain, {@code "yano:ox:list-root:v1"}.
     */
    public static byte[] outcomesRoot(List<byte[]> recordHashes) {
        return LIST.root(recordHashes);
    }

    /** The Merkle path of the record at {@code ordinal}. */
    public static List<EffectProofStep> outcomeProof(List<byte[]> recordHashes, int ordinal) {
        return LIST.proof(recordHashes, ordinal);
    }

    /**
     * A streaming root and path builder over a block's {@code count} record hashes, for the record at
     * {@code ordinal}: it holds one node per tree level instead of every hash.
     */
    public static ListCommitment.Streaming streamingProof(int count, int ordinal) {
        return LIST.streaming(count, ordinal);
    }

    /** True when the record hash at {@code ordinal} of {@code count} folds through {@code path} to {@code root}. */
    public static boolean verifyOutcomeProof(byte[] recordHash, int ordinal, int count,
                                             List<EffectProofStep> path, byte[] root) {
        return LIST.verify(recordHash, ordinal, count, path, root);
    }
}
