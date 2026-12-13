package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.effects.ListCommitment;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * The reserved outcome keyspace, limits and the outcome-list merkleizer (ADR-059 §7 framework addition 15, ADR-071 D2).
 *
 * <p>A state machine emits outcome records during {@code apply} through
 * {@link AppBlockExecutionContext#outcomes()}. The record bodies stay out of the trie, in a side store; the block's
 * list root and record count are fields of the block's permanent entry
 * ({@code FinalizedBlockMessageRootIndex}, {@code ~yano/finalized-block-messages/v1/block/<height>}). A record is
 * proved by its Merkle path to that root, plus a state proof of the entry under any later trusted state root.</p>
 *
 * <p>The {@code ~ox/} keyspace stays reserved on every chain: the framework refuses application writes under it,
 * whatever the effects settings say.</p>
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

    private static final ListCommitment LIST = new ListCommitment("yano:ox:list-root:v1", MAX_OUTCOMES_PER_BLOCK);

    private OutcomeKeys() {
    }

    /** The reserved trie-key prefix {@code "~ox/"} (bytes 7E 6F 78 2F), as a fresh copy. */
    public static byte[] reservedPrefix() {
        return RESERVED_PREFIX.clone();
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
