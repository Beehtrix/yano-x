package org.yanoproject.x.framework.api.appchain.outcomes;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * One outcome record: {@code [height, ordinal, source, lookup-key, body]} in canonical CBOR.
 *
 * @param height    the block that emitted it
 * @param ordinal   its emission order in that block, from 0
 * @param source    the emitting machine id, or the component id inside a composite
 * @param lookupKey the emitter's key, unique per source (for example an intent id), 1..64 bytes
 * @param body      the emitter's opaque record body, at most 16 KiB
 */
public record OutcomeRecordV1(long height, int ordinal, String source, byte[] lookupKey, byte[] body) {

    public OutcomeRecordV1 {
        if (height < 1) {
            throw new IllegalArgumentException("outcome height must be at least 1");
        }
        if (ordinal < 0 || ordinal >= OutcomeKeys.MAX_OUTCOMES_PER_BLOCK) {
            throw new IllegalArgumentException("outcome ordinal out of range: " + ordinal);
        }
        requireSource(source);
        lookupKey = requireLookupKey(lookupKey).clone();
        Objects.requireNonNull(body, "body");
        if (body.length > OutcomeKeys.MAX_BODY_BYTES) {
            throw new IllegalArgumentException("outcome body of " + body.length + " bytes exceeds "
                    + OutcomeKeys.MAX_BODY_BYTES);
        }
        body = body.clone();
    }

    @Override
    public byte[] lookupKey() {
        return lookupKey.clone();
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    /** Canonical CBOR bytes. */
    public byte[] encode() {
        return CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(5)
                .writeUint(height)
                .writeUint(ordinal)
                .writeText(source)
                .writeBytes(lookupKey)
                .writeBytes(body));
    }

    /** The Merkle leaf: {@code blake2b-256} of the encoded record. */
    public byte[] hash() {
        return Blake2bUtil.blake2bHash256(encode());
    }

    /** Strict decode: refuses non-canonical bytes, out-of-range fields and trailing bytes. */
    public static OutcomeRecordV1 decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > OutcomeKeys.MAX_BODY_BYTES + 512) {
            throw new IllegalArgumentException("outcome record exceeds our decode bounds");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(5);
        long height = reader.readUint();
        int ordinal = (int) reader.readUint(OutcomeKeys.MAX_OUTCOMES_PER_BLOCK - 1L);
        String source = reader.readText(1, OutcomeKeys.MAX_SOURCE_BYTES);
        byte[] lookupKey = reader.readBytes(1, OutcomeKeys.MAX_LOOKUP_KEY_BYTES);
        byte[] body = reader.readBytes(0, OutcomeKeys.MAX_BODY_BYTES);
        reader.requireEnd();
        return new OutcomeRecordV1(height, ordinal, source, lookupKey, body);
    }

    /** Validates a source id: 1..128 UTF-8 bytes, no NUL. */
    public static String requireSource(String source) {
        Objects.requireNonNull(source, "source");
        int bytes = source.getBytes(StandardCharsets.UTF_8).length;
        if (source.isEmpty() || bytes > OutcomeKeys.MAX_SOURCE_BYTES || source.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(source)) {
            throw new IllegalArgumentException("outcome source must be 1.." + OutcomeKeys.MAX_SOURCE_BYTES
                    + " UTF-8 bytes without NUL");
        }
        return source;
    }

    /** Validates a lookup key: 1..64 bytes (an empty key could never be looked up). */
    public static byte[] requireLookupKey(byte[] lookupKey) {
        Objects.requireNonNull(lookupKey, "lookupKey");
        if (lookupKey.length < 1 || lookupKey.length > OutcomeKeys.MAX_LOOKUP_KEY_BYTES) {
            throw new IllegalArgumentException("outcome lookup key must be 1.." + OutcomeKeys.MAX_LOOKUP_KEY_BYTES
                    + " bytes, got " + lookupKey.length);
        }
        return lookupKey;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OutcomeRecordV1 that && height == that.height && ordinal == that.ordinal
                && source.equals(that.source) && Arrays.equals(lookupKey, that.lookupKey)
                && Arrays.equals(body, that.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(height, ordinal, source, Arrays.hashCode(lookupKey), Arrays.hashCode(body));
    }

    @Override
    public String toString() {
        return "OutcomeRecordV1[height=" + height + ", ordinal=" + ordinal + ", source=" + source
                + ", lookupKey=" + HexFormat.of().formatHex(lookupKey) + ", body=" + body.length + " bytes]";
    }
}
