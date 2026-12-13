package org.yanoproject.x.framework.api.appchain.transition;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The per-block entry (ADR-071 D1–D3): one immutable MPF record per finalized block of every chain, written by the
 * core kernel after the block's outcome step, never changed or deleted.
 *
 * <pre>
 *   entryKey(H) = "~yano/finalized-block-messages/v1/block/" || uint64-be(H)
 *   entry(H)    = cbor[1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]
 * </pre>
 *
 * <p>The key binds the height, so the value does not carry it: every verifier derives the key from the height it
 * checks. {@code messagesRoot} and {@code messageCount} are header H's message tree; {@code outcomesRoot} and
 * {@code outcomeCount} are the block's outcome list commitment ({@link OutcomeKeys#outcomesRoot}, 32 zero bytes and
 * {@code 0} for a block without outcomes); {@code timestampMs} is header H's timestamp; {@code parentStateRoot} is
 * header H−1's state root, the root block H's execution starts from (the genesis state root for H = 1).</p>
 */
public final class FinalizedBlockMessageRootIndex {
    public static final int SCHEMA_VERSION = 1;
    public static final String SUBJECT_ID = "finalized-block-messages-v1";
    public static final String LOGICAL_NAMESPACE = "~yano/finalized-block-messages/v1/";
    /** The literal key prefix every entry key starts with; the height's eight big-endian bytes follow. */
    public static final String KEY_PREFIX = LOGICAL_NAMESPACE + "block/";
    private static final byte[] PREFIX = KEY_PREFIX.getBytes(StandardCharsets.US_ASCII);
    private static final int FIELDS = 7;
    private static final byte[] FORMAT_DIGEST = formatDescriptorDigest();

    /**
     * One block's entry.
     *
     * @param messagesRoot    header H's message tree root
     * @param messageCount    header H's message count
     * @param outcomesRoot    the list root over H's outcome records, 32 zero bytes when it has none
     * @param outcomeCount    H's outcome record count
     * @param timestampMs     header H's timestamp
     * @param parentStateRoot header H−1's state root
     */
    public record BlockRecord(byte[] messagesRoot, int messageCount, byte[] outcomesRoot, int outcomeCount,
                              long timestampMs, byte[] parentStateRoot) {
        public BlockRecord {
            if (messagesRoot == null || messagesRoot.length != 32
                    || messageCount < 0 || messageCount > AppChainConfig.MAX_BLOCK_MESSAGES
                    || outcomesRoot == null || outcomesRoot.length != 32
                    || outcomeCount < 0 || outcomeCount > OutcomeKeys.MAX_OUTCOMES_PER_BLOCK
                    || (outcomeCount == 0 && !Arrays.equals(outcomesRoot, new byte[32]))
                    || timestampMs < 0
                    || parentStateRoot == null || parentStateRoot.length != 32) {
                throw invalid();
            }
            messagesRoot = messagesRoot.clone();
            outcomesRoot = outcomesRoot.clone();
            parentStateRoot = parentStateRoot.clone();
        }

        @Override public byte[] messagesRoot() { return messagesRoot.clone(); }
        @Override public byte[] outcomesRoot() { return outcomesRoot.clone(); }
        @Override public byte[] parentStateRoot() { return parentStateRoot.clone(); }

        public byte[] canonicalBytes() {
            Array value = new Array();
            value.add(new UnsignedInteger(SCHEMA_VERSION));
            value.add(new ByteString(messagesRoot));
            value.add(new UnsignedInteger(messageCount));
            value.add(new ByteString(outcomesRoot));
            value.add(new UnsignedInteger(outcomeCount));
            value.add(new UnsignedInteger(timestampMs));
            value.add(new ByteString(parentStateRoot));
            return CborSerializationUtil.serialize(value);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof BlockRecord that && messageCount == that.messageCount
                    && outcomeCount == that.outcomeCount && timestampMs == that.timestampMs
                    && Arrays.equals(messagesRoot, that.messagesRoot) && Arrays.equals(outcomesRoot, that.outcomesRoot)
                    && Arrays.equals(parentStateRoot, that.parentStateRoot);
        }

        @Override
        public int hashCode() {
            return Objects.hash(messageCount, outcomeCount, timestampMs, Arrays.hashCode(messagesRoot),
                    Arrays.hashCode(outcomesRoot), Arrays.hashCode(parentStateRoot));
        }

        @Override
        public String toString() {
            return "BlockRecord[messageCount=" + messageCount + ", outcomeCount=" + outcomeCount + ", timestampMs="
                    + timestampMs + "]";
        }
    }

    private FinalizedBlockMessageRootIndex() {
    }

    /** {@code entryKey(H)}: the literal reserved key {@value #KEY_PREFIX} || uint64-be height. */
    public static byte[] blockKey(long height) {
        if (height < 1) throw new IllegalArgumentException("block height must be positive");
        return ByteBuffer.allocate(PREFIX.length + Long.BYTES).put(PREFIX).putLong(height).array();
    }

    /** The literal key prefix, as bytes; a fresh copy. */
    public static byte[] keyPrefix() {
        return PREFIX.clone();
    }

    /**
     * The digest of this entry format (namespace, key rule and value fields). The runtime binds it into the chain's
     * state commitment identity and declares it in the capability manifest, so a store written with another entry
     * format is refused at start.
     */
    public static byte[] formatDigest() {
        return FORMAT_DIGEST.clone();
    }

    /** Decodes a strict canonical entry value. */
    public static BlockRecord decode(byte[] encoded) {
        try {
            byte[] bytes = Objects.requireNonNull(encoded, "encoded");
            DataItem item = CborSerializationUtil.deserializeOne(bytes);
            if (!(item instanceof Array array)) throw invalid();
            List<DataItem> fields = array.getDataItems();
            if (fields.size() != FIELDS
                    || !(fields.get(0) instanceof UnsignedInteger version)
                    || version.getValue().intValueExact() != SCHEMA_VERSION
                    || !(fields.get(1) instanceof ByteString messagesRoot)
                    || !(fields.get(2) instanceof UnsignedInteger messageCount)
                    || !(fields.get(3) instanceof ByteString outcomesRoot)
                    || !(fields.get(4) instanceof UnsignedInteger outcomeCount)
                    || !(fields.get(5) instanceof UnsignedInteger timestamp)
                    || !(fields.get(6) instanceof ByteString parentStateRoot)) throw invalid();
            BlockRecord record = new BlockRecord(messagesRoot.getBytes(), messageCount.getValue().intValueExact(),
                    outcomesRoot.getBytes(), outcomeCount.getValue().intValueExact(),
                    timestamp.getValue().longValueExact(), parentStateRoot.getBytes());
            if (!Arrays.equals(record.canonicalBytes(), bytes)) throw invalid();
            return record;
        } catch (RuntimeException malformed) {
            if (malformed instanceof IllegalArgumentException
                    && "invalid finalized block-message record".equals(malformed.getMessage())) {
                throw malformed;
            }
            throw invalid(malformed);
        }
    }

    private static byte[] formatDescriptorDigest() {
        Array descriptor = new Array();
        descriptor.add(new UnsignedInteger(SCHEMA_VERSION));
        descriptor.add(new UnicodeString(SUBJECT_ID));
        descriptor.add(new UnicodeString(KEY_PREFIX + " || uint64-be height"));
        descriptor.add(new UnicodeString(
                "[1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]"));
        return Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(descriptor));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid finalized block-message record");
    }

    private static IllegalArgumentException invalid(Throwable cause) {
        return new IllegalArgumentException("invalid finalized block-message record", cause);
    }
}
