package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * One entry of published state, ordered by its 32-byte trie path ({@code blake2b-256(key)}).
 * <ul>
 *   <li>{@link Full} {@code [0, key, value]}: a disclosed entry;</li>
 *   <li>{@link Redacted} {@code [1, path, value-hash]}: an entry that is not disclosed, with
 *       {@code value-hash = blake2b-256(value)};</li>
 *   <li>{@link Delete} {@code [2, path]}: a removal, in change sets only.</li>
 * </ul>
 * A redacted entry has the same trie commitment as its full form, so only a byte check against L1 tells them apart.
 */
public sealed interface StateEntry permits StateEntry.Full, StateEntry.Redacted, StateEntry.Delete {

    /** The entry's trie path. */
    byte[] path();

    /** The {@code blake2b-256} of the value; empty for a delete. */
    byte[] valueHash();

    /** Canonical CBOR bytes of the entry. */
    default byte[] encode() {
        return CanonicalCborWriter.encode(this::write);
    }

    /** Writes the entry. */
    void write(CanonicalCborWriter writer);

    /** A disclosed entry. */
    record Full(byte[] key, byte[] value) implements StateEntry {
        public Full {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
            if (key.length < 1 || key.length > PublicationFormat.MAX_KEY_BYTES) {
                throw new IllegalArgumentException("full entry key must be 1.." + PublicationFormat.MAX_KEY_BYTES
                        + " bytes");
            }
            if (value.length > PublicationFormat.MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("full entry value exceeds our decode bounds");
            }
            key = key.clone();
            value = value.clone();
        }

        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
        /** {@code blake2b-256(key)}. */
        @Override public byte[] path() { return Blake2bUtil.blake2bHash256(key); }
        @Override public byte[] valueHash() { return Blake2bUtil.blake2bHash256(value); }

        @Override
        public void write(CanonicalCborWriter writer) {
            writer.writeArrayHeader(3).writeUint(0).writeBytes(key).writeBytes(value);
        }

        @Override public boolean equals(Object o) {
            return o instanceof Full f && Arrays.equals(key, f.key) && Arrays.equals(value, f.value);
        }
        @Override public int hashCode() { return 31 * Arrays.hashCode(key) + Arrays.hashCode(value); }
        @Override public String toString() {
            return "Full[" + HexFormat.of().formatHex(key) + ", " + value.length + " bytes]";
        }
    }

    /** A redacted entry. */
    record Redacted(byte[] path, byte[] valueHash) implements StateEntry {
        public Redacted {
            path = hash32(path, "path");
            valueHash = hash32(valueHash, "valueHash");
        }

        @Override public byte[] path() { return path.clone(); }
        @Override public byte[] valueHash() { return valueHash.clone(); }

        @Override
        public void write(CanonicalCborWriter writer) {
            writer.writeArrayHeader(3).writeUint(1).writeBytes(path).writeBytes(valueHash);
        }

        @Override public boolean equals(Object o) {
            return o instanceof Redacted r && Arrays.equals(path, r.path) && Arrays.equals(valueHash, r.valueHash);
        }
        @Override public int hashCode() { return 31 * Arrays.hashCode(path) + Arrays.hashCode(valueHash); }
        @Override public String toString() { return "Redacted[" + HexFormat.of().formatHex(path) + "]"; }
    }

    /** A removal. */
    record Delete(byte[] path) implements StateEntry {
        public Delete {
            path = hash32(path, "path");
        }

        @Override public byte[] path() { return path.clone(); }
        @Override public byte[] valueHash() { return new byte[0]; }

        @Override
        public void write(CanonicalCborWriter writer) {
            writer.writeArrayHeader(2).writeUint(2).writeBytes(path);
        }

        @Override public boolean equals(Object o) { return o instanceof Delete d && Arrays.equals(path, d.path); }
        @Override public int hashCode() { return Arrays.hashCode(path); }
        @Override public String toString() { return "Delete[" + HexFormat.of().formatHex(path) + "]"; }
    }

    /** Reads one entry; {@code allowDelete} is false in checkpoints. */
    static StateEntry read(CanonicalCborReader reader, boolean allowDelete) {
        long arity = reader.readArrayHeader();
        long kind = reader.readUint();
        if (kind == 0 && arity == 3) {
            byte[] key = reader.readBytes(1, PublicationFormat.MAX_KEY_BYTES);
            byte[] value = reader.readBytes(0, PublicationFormat.MAX_VALUE_BYTES);
            return new Full(key, value);
        }
        if (kind == 1 && arity == 3) {
            return new Redacted(reader.readBytesExact(32), reader.readBytesExact(32));
        }
        if (kind == 2 && arity == 2 && allowDelete) {
            return new Delete(reader.readBytesExact(32));
        }
        throw new IllegalArgumentException("invalid state entry kind " + kind + " of arity " + arity);
    }

    private static byte[] hash32(byte[] value, String field) {
        if (value == null || value.length != PublicationFormat.HASH_BYTES) {
            throw new IllegalArgumentException(field + " must be 32 bytes");
        }
        return value.clone();
    }
}
