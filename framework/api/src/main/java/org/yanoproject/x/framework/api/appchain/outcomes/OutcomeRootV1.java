package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * The value of a block's {@code ~ox/root/<height>} leaf: {@code [root, count, block-time-ms]} in canonical CBOR.
 *
 * @param root        the count-bound list root over the block's record hashes ({@link OutcomeKeys#outcomesRoot})
 * @param count       how many records the block emitted, at least 1
 * @param blockTimeMs the block's timestamp, which retention measures from
 */
public record OutcomeRootV1(byte[] root, int count, long blockTimeMs) {

    public OutcomeRootV1 {
        Objects.requireNonNull(root, "root");
        if (root.length != 32) {
            throw new IllegalArgumentException("outcome root must be 32 bytes");
        }
        if (count < 1 || count > OutcomeKeys.MAX_OUTCOMES_PER_BLOCK) {
            throw new IllegalArgumentException("outcome count out of range: " + count);
        }
        if (blockTimeMs < 0) {
            throw new IllegalArgumentException("block time must not be negative");
        }
        root = root.clone();
    }

    @Override
    public byte[] root() {
        return root.clone();
    }

    /** Canonical CBOR bytes: the exact leaf value. */
    public byte[] encode() {
        return CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(3)
                .writeBytes(root)
                .writeUint(count)
                .writeUint(blockTimeMs));
    }

    /** Strict decode of a leaf value. */
    public static OutcomeRootV1 decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > 64) {
            throw new IllegalArgumentException("outcome root exceeds our decode bounds");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(3);
        byte[] root = reader.readBytesExact(32);
        int count = (int) reader.readUint(OutcomeKeys.MAX_OUTCOMES_PER_BLOCK);
        long blockTimeMs = reader.readUint();
        reader.requireEnd();
        return new OutcomeRootV1(root, count, blockTimeMs);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OutcomeRootV1 that && count == that.count && blockTimeMs == that.blockTimeMs
                && Arrays.equals(root, that.root);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(root), count, blockTimeMs);
    }

    @Override
    public String toString() {
        return "OutcomeRootV1[root=" + HexFormat.of().formatHex(root) + ", count=" + count
                + ", blockTimeMs=" + blockTimeMs + "]";
    }
}
