package org.yanoproject.x.framework.publication;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The IPFS CID of a byte string, computed in-house with the fixed UnixFS parameters of published state (ADR-059
 * D8g §7, R4): CIDv1, a balanced DAG, raw leaves, 1 MiB chunks, at most 174 links per node, sha2-256. That is what
 * Kubo computes for {@code ipfs add --cid-version=1 --raw-leaves --chunker=size-1048576 --hash=sha2-256}.
 *
 * <p>The result is a pure function of the bytes, so every member computes the same CID and objects stay
 * byte-comparable. Golden vectors pin it against Kubo. A CID that a node's Kubo reports differently only makes that
 * IPFS target unavailable; it never decides an advance.</p>
 *
 * <p>Use it as an {@link OutputStream}: write the bytes, then call {@link #cid()}. Memory is bounded by one chunk
 * plus 44 bytes per chunk.</p>
 */
public final class UnixFsCid extends OutputStream {
    /** Chunk size, 1 MiB. */
    public static final int CHUNK_BYTES = 1024 * 1024;
    /** Links per internal node. */
    public static final int MAX_LINKS = 174;

    private static final byte CID_V1 = 0x01;
    private static final byte RAW = 0x55;
    private static final byte DAG_PB = 0x70;
    private static final byte SHA2_256 = 0x12;
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

    private final byte[] chunk = new byte[CHUNK_BYTES];
    private final List<Node> leaves = new ArrayList<>();
    private int filled;
    private byte[] result;

    /** The CID of {@code bytes}. */
    public static byte[] of(byte[] bytes) {
        UnixFsCid cid = new UnixFsCid();
        cid.write(bytes, 0, bytes.length);
        return cid.cid();
    }

    /** The CID of everything {@code in} yields; the caller closes the stream. */
    public static byte[] of(InputStream in) throws IOException {
        UnixFsCid cid = new UnixFsCid();
        in.transferTo(cid);
        return cid.cid();
    }

    @Override
    public void write(int b) {
        write(new byte[]{(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (result != null) {
            throw new IllegalStateException("CID already computed");
        }
        while (length > 0) {
            int copy = Math.min(length, CHUNK_BYTES - filled);
            System.arraycopy(bytes, offset, chunk, filled, copy);
            filled += copy;
            offset += copy;
            length -= copy;
            if (filled == CHUNK_BYTES) {
                flushChunk();
            }
        }
    }

    /** The binary CID of the bytes written. Further writes are refused. */
    public byte[] cid() {
        if (result == null) {
            if (filled > 0 || leaves.isEmpty()) {
                flushChunk();
            }
            result = layout().cid;
        }
        return result.clone();
    }

    /** The CID in its multibase base32 text form ({@code b...}), as IPFS tools print it. */
    public static String toText(byte[] cid) {
        StringBuilder text = new StringBuilder("b");
        int buffer = 0;
        int bits = 0;
        for (byte value : cid) {
            buffer = (buffer << 8) | (value & 0xff);
            bits += 8;
            while (bits >= 5) {
                text.append(BASE32[(buffer >>> (bits - 5)) & 31]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            text.append(BASE32[(buffer << (5 - bits)) & 31]);
        }
        return text.toString();
    }

    private void flushChunk() {
        byte[] data = Arrays.copyOf(chunk, filled);
        leaves.add(new Node(cidOf(RAW, data), filled, filled));
        filled = 0;
    }

    /** go-unixfs balanced layout over the leaves. */
    private Node layout() {
        Cursor cursor = new Cursor();
        Node root = leaves.get(cursor.next++);
        for (int depth = 1; cursor.next < leaves.size(); depth++) {
            List<Node> children = new ArrayList<>();
            children.add(root);
            root = fill(children, depth, cursor);
        }
        return root;
    }

    private Node fill(List<Node> children, int depth, Cursor cursor) {
        while (children.size() < MAX_LINKS && cursor.next < leaves.size()) {
            children.add(depth == 1 ? leaves.get(cursor.next++) : fill(new ArrayList<>(), depth - 1, cursor));
        }
        return internal(children);
    }

    private static Node internal(List<Node> children) {
        long fileSize = 0;
        long linkSizes = 0;
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.write(0x08);
        data.write(0x02); // Type = File
        for (Node child : children) {
            fileSize += child.fileSize;
            linkSizes += child.cumulativeSize;
        }
        data.write(0x18);
        varint(data, fileSize);
        for (Node child : children) {
            data.write(0x20);
            varint(data, child.fileSize);
        }
        ByteArrayOutputStream node = new ByteArrayOutputStream();
        for (Node child : children) {
            ByteArrayOutputStream link = new ByteArrayOutputStream();
            link.write(0x0a);
            varint(link, child.cid.length);
            link.writeBytes(child.cid);
            link.write(0x12);
            link.write(0x00); // Name = ""
            link.write(0x18);
            varint(link, child.cumulativeSize);
            node.write(0x12);
            varint(node, link.size());
            node.writeBytes(link.toByteArray());
        }
        byte[] unixfs = data.toByteArray();
        node.write(0x0a);
        varint(node, unixfs.length);
        node.writeBytes(unixfs);
        byte[] encoded = node.toByteArray();
        return new Node(cidOf(DAG_PB, encoded), fileSize, encoded.length + linkSizes);
    }

    private static void varint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) ((value & 0x7f) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static byte[] cidOf(byte codec, byte[] block) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(block);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        byte[] cid = new byte[4 + digest.length];
        cid[0] = CID_V1;
        cid[1] = codec;
        cid[2] = SHA2_256;
        cid[3] = (byte) digest.length;
        System.arraycopy(digest, 0, cid, 4, digest.length);
        return cid;
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }

    private record Node(byte[] cid, long fileSize, long cumulativeSize) {
    }

    private static final class Cursor {
        private int next;
    }
}
