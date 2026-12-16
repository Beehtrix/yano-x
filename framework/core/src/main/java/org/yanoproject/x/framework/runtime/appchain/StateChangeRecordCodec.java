package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * The write record of one block (ADR-076 D2, D3): every application state write of the block as the winning candidate
 * holds it at {@code prepare()}, one entry per key with its final value or a delete. Node-local storage format of the
 * {@code app_state_changes} queue, never consensus.
 *
 * <p>Format version 1, all integers unsigned big-endian:</p>
 * <pre>
 *   record = version:u8 (= 1) ‖ count:u32 ‖ entry{count}
 *   entry  = keyLength:u32 ‖ key ‖ tag:u8 ‖ [valueLength:u32 ‖ value]   ; tag 0 = delete (no value), 1 = put
 * </pre>
 *
 * <p>Entries are in the order the candidate's map yields them; the reader must not depend on it (the archiver sorts
 * by key). The record may hold no-ops: a put of an unchanged value, a delete of an absent key. The encoded record is
 * split into parts of at most {@link #PART_BYTES} bytes, stored under {@code u64be(height) ‖ u32be(part)}; a part
 * boundary may fall anywhere, inside an entry included, and every part but the last is exactly {@link #PART_BYTES}
 * long. The size is computed exactly before anything is encoded.</p>
 *
 * <p>The {@linkplain #digest digest} is D2's comparison aid: blake2b-256 over the canonical CBOR array of
 * {@code [key, value / null]} pairs in bytewise key order. It is neither a trust root nor consensus.</p>
 */
final class StateChangeRecordCodec {
    static final byte VERSION = 1;
    /** Largest part of an encoded record. */
    static final int PART_BYTES = 4 * 1024 * 1024;
    static final byte TAG_DELETE = 0;
    static final byte TAG_PUT = 1;
    private static final int HEADER_BYTES = 1 + 4;

    private StateChangeRecordCodec() {
    }

    /** A block's write set, visited without copying: a key and its final value, {@code null} for a delete. */
    interface Writes {
        void forEach(EntryVisitor visitor);
    }

    @FunctionalInterface
    interface EntryVisitor {
        void accept(byte[] key, byte[] valueOrNull);
    }

    /** Receives each encoded part; {@code bytes} is reused after the call returns. */
    @FunctionalInterface
    interface PartSink {
        void accept(int part, byte[] bytes, int length) throws Exception;
    }

    /** One decoded entry. */
    record Entry(byte[] key, byte[] value) {
        boolean delete() {
            return value == null;
        }
    }

    /** A record's exact encoded size, framing included, and its entry count. */
    record Size(long bytes, long entries) {
    }

    /** The encoded size of a record with no entries: its header. */
    static long headerBytes() {
        return HEADER_BYTES;
    }

    /** The encoded size of one entry, its framing included. */
    static long entryBytes(byte[] key, byte[] valueOrNull) {
        return 4L + key.length + 1 + (valueOrNull == null ? 0 : 4L + valueOrNull.length);
    }

    /** Measures {@code writes} in one pass: the exact encoded size and the entry count. */
    static Size measure(Writes writes) {
        long[] size = {HEADER_BYTES};
        long[] count = {0};
        writes.forEach((key, value) -> {
            size[0] += entryBytes(key, value);
            count[0]++;
        });
        if (count[0] > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException("write record holds more than 2^32 - 1 entries");
        }
        return new Size(size[0], count[0]);
    }

    /** The exact encoded size of {@code writes}, framing included. */
    static long encodedSize(Writes writes) {
        return measure(writes).bytes();
    }

    /** The number of parts a record of {@code size} bytes is stored in. */
    static int partCount(long size) {
        return (int) Math.max(1, (size + PART_BYTES - 1) / PART_BYTES);
    }

    /**
     * Encodes {@code writes}, {@linkplain #measure measured} as {@code size}, part by part through one buffer of at
     * most {@link #PART_BYTES}; returns the number of parts. Fails if the writes do not encode to exactly that size.
     */
    static int encode(Writes writes, Size size, PartSink sink) throws Exception {
        if (size.bytes() < HEADER_BYTES) {
            throw new IllegalArgumentException("write record size below its header");
        }
        PartWriter out = new PartWriter((int) Math.min(PART_BYTES, size.bytes()), sink);
        out.u8(VERSION);
        out.u32(size.entries());
        try {
            writes.forEach((key, value) -> {
                try {
                    out.u32(key.length);
                    out.bytes(key);
                    if (value == null) {
                        out.u8(TAG_DELETE);
                    } else {
                        out.u8(TAG_PUT);
                        out.u32(value.length);
                        out.bytes(value);
                    }
                } catch (Exception failure) {
                    throw new EncodingFailure(failure);
                }
            });
        } catch (EncodingFailure failure) {
            throw (Exception) failure.getCause();
        }
        out.finish();
        if (out.written != size.bytes()) {
            throw new IllegalStateException("write record encoded to " + out.written + " bytes, not " + size);
        }
        return out.part;
    }

    /** Decodes a record from its parts, in part order. */
    static List<Entry> decode(List<byte[]> parts) {
        int total = 0;
        for (byte[] part : parts) {
            total = Math.addExact(total, part.length);
        }
        ByteBuffer in = ByteBuffer.allocate(total);
        parts.forEach(in::put);
        in.flip();
        if (in.remaining() < HEADER_BYTES || in.get() != VERSION) {
            throw new IllegalArgumentException("not a version " + VERSION + " write record");
        }
        long count = Integer.toUnsignedLong(in.getInt());
        List<Entry> entries = new ArrayList<>((int) Math.min(count, 1 << 16));
        for (long index = 0; index < count; index++) {
            byte[] key = new byte[in.getInt()];
            in.get(key);
            byte tag = in.get();
            byte[] value = null;
            if (tag == TAG_PUT) {
                value = new byte[in.getInt()];
                in.get(value);
            } else if (tag != TAG_DELETE) {
                throw new IllegalArgumentException("unknown write record tag " + tag);
            }
            entries.add(new Entry(key, value));
        }
        if (in.hasRemaining()) {
            throw new IllegalArgumentException("trailing bytes after a write record");
        }
        return entries;
    }

    /**
     * D2's digest: blake2b-256 over the canonical CBOR array of {@code [key, value / null]} in bytewise key order. A key
     * appears once in a record.
     */
    static byte[] digest(List<Entry> entries) {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::key, Arrays::compareUnsigned));
        ByteArrayOutputStream cbor = new ByteArrayOutputStream();
        header(cbor, 4, sorted.size());
        for (Entry entry : sorted) {
            header(cbor, 4, 2);
            header(cbor, 2, entry.key().length);
            cbor.writeBytes(entry.key());
            if (entry.value() == null) {
                cbor.write(0xf6);
            } else {
                header(cbor, 2, entry.value().length);
                cbor.writeBytes(entry.value());
            }
        }
        return Blake2bUtil.blake2bHash256(cbor.toByteArray());
    }

    /** The queue key of part {@code part} of height {@code height}'s record. */
    static byte[] key(long height, int part) {
        return ByteBuffer.allocate(12).putLong(height).putInt(part).array();
    }

    static long height(byte[] key) {
        return ByteBuffer.wrap(key, 0, 8).getLong();
    }

    static int part(byte[] key) {
        return ByteBuffer.wrap(key, 8, 4).getInt();
    }

    private static void header(ByteArrayOutputStream out, int major, long length) {
        int type = major << 5;
        if (length < 24) {
            out.write(type | (int) length);
        } else if (length < 0x100) {
            out.write(type | 24);
            out.write((int) length);
        } else if (length < 0x10000) {
            out.write(type | 25);
            out.write((int) (length >>> 8));
            out.write((int) length);
        } else if (length < 0x1_0000_0000L) {
            out.write(type | 26);
            for (int shift = 24; shift >= 0; shift -= 8) {
                out.write((int) (length >>> shift));
            }
        } else {
            out.write(type | 27);
            for (int shift = 56; shift >= 0; shift -= 8) {
                out.write((int) (length >>> shift));
            }
        }
    }

    /** Fills one buffer and hands it to the sink each time it is full, then once for the rest. */
    private static final class PartWriter {
        private final byte[] buffer;
        private final PartSink sink;
        private int position;
        private int part;
        private long written;

        private PartWriter(int capacity, PartSink sink) {
            this.buffer = new byte[capacity];
            this.sink = Objects.requireNonNull(sink, "sink");
        }

        void u8(int value) throws Exception {
            room();
            buffer[position++] = (byte) value;
            written++;
        }

        void u32(long value) throws Exception {
            for (int shift = 24; shift >= 0; shift -= 8) {
                u8((int) (value >>> shift));
            }
        }

        void bytes(byte[] bytes) throws Exception {
            int offset = 0;
            while (offset < bytes.length) {
                room();
                int length = Math.min(bytes.length - offset, buffer.length - position);
                System.arraycopy(bytes, offset, buffer, position, length);
                position += length;
                offset += length;
                written += length;
            }
        }

        private void room() throws Exception {
            if (position == buffer.length) {
                sink.accept(part++, buffer, position);
                position = 0;
            }
        }

        void finish() throws Exception {
            if (position > 0 || part == 0) {
                sink.accept(part++, buffer, position);
                position = 0;
            }
        }
    }

    private static final class EncodingFailure extends RuntimeException {
        private EncodingFailure(Exception cause) {
            super(cause);
        }
    }
}
