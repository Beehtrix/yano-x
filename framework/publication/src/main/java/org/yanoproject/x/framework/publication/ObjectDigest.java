package org.yanoproject.x.framework.publication;

import org.bouncycastle.crypto.digests.Blake2bDigest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * What identifies a published object's bytes: its {@code blake2b-256} content hash (what L1 pins), its size, and
 * its in-house CID ({@link UnixFsCid}).
 *
 * @param contentHash blake2b-256 of the bytes
 * @param size        the byte length
 * @param cid         the binary CIDv1
 */
public record ObjectDigest(byte[] contentHash, long size, byte[] cid) {

    public ObjectDigest {
        if (contentHash == null || contentHash.length != PublicationFormat.HASH_BYTES || size < 0
                || cid == null || cid.length < 1 || cid.length > PublicationFormat.MAX_CID_BYTES) {
            throw new IllegalArgumentException("invalid object digest");
        }
        contentHash = contentHash.clone();
        cid = cid.clone();
    }

    @Override public byte[] contentHash() { return contentHash.clone(); }
    @Override public byte[] cid() { return cid.clone(); }

    /** The digest of {@code bytes}. */
    public static ObjectDigest of(byte[] bytes) {
        Digester digester = new Digester(OutputStream.nullOutputStream());
        digester.write(bytes, 0, bytes.length);
        return digester.digest();
    }

    /** The digest of everything {@code in} yields, refusing more than {@code maxBytes}. */
    public static ObjectDigest of(InputStream in, long maxBytes) throws IOException {
        Digester digester = new Digester(OutputStream.nullOutputStream());
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            if (digester.size() + read > maxBytes) {
                throw new IllegalArgumentException("object exceeds " + maxBytes + " bytes");
            }
            digester.write(buffer, 0, read);
        }
        return digester.digest();
    }

    /** True when {@code other} names the same hash and size (CIDs are locators, compared separately). */
    public boolean sameBytes(ObjectDigest other) {
        return other != null && size == other.size && Arrays.equals(contentHash, other.contentHash);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ObjectDigest that && size == that.size
                && Arrays.equals(contentHash, that.contentHash) && Arrays.equals(cid, that.cid);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(contentHash), size, Arrays.hashCode(cid));
    }

    @Override
    public String toString() {
        return "ObjectDigest[hash=" + HexFormat.of().formatHex(contentHash) + ", size=" + size
                + ", cid=" + UnixFsCid.toText(cid) + "]";
    }

    /** An output stream that forwards to a target and digests what passes through. */
    public static final class Digester extends OutputStream {
        private final OutputStream target;
        private final Blake2bDigest blake = new Blake2bDigest(256);
        private final UnixFsCid cid = new UnixFsCid();
        private long size;

        public Digester(OutputStream target) {
            this.target = Objects.requireNonNull(target, "target");
        }

        public long size() {
            return size;
        }

        @Override
        public void write(int b) {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            try {
                target.write(bytes, offset, length);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            blake.update(bytes, offset, length);
            cid.write(bytes, offset, length);
            size += length;
        }

        @Override
        public void flush() throws IOException {
            target.flush();
        }

        /** The digest of everything written; call once, after the last write. */
        public ObjectDigest digest() {
            byte[] hash = new byte[32];
            blake.doFinal(hash, 0);
            return new ObjectDigest(hash, size, cid.cid());
        }
    }
}
