package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * The archive's file codec {@code cbor-zstd-v1} (ADR-076 D4): canonical CBOR records (RFC 8949 core deterministic
 * encoding) appended in order to chunks of at most {@link #CHUNK_MAX_BYTES} uncompressed, each chunk one ZSTD frame in
 * its own file. A chunk closes before a record that would take it past the bound; a record larger than the bound is a
 * chunk of its own, so a record is never split.
 *
 * <p>Records:</p>
 * <ul>
 *   <li>write record: {@code [height, entries]}, {@code entries} = {@code [[key, value / null], ...]} in bytewise key
 *       order, exactly D2's digest preimage;</li>
 *   <li>block row: {@code [height, blockHash, timestampMs, stateRoot, prevStateRoot / null, rowCount, digest]};</li>
 *   <li>body record (D11): {@code [height, ordinal, message]}, {@code message} the envelope's CBOR array exactly as
 *       the block carries it, in block order;</li>
 *   <li>snapshot entry: {@code [key, value]}, in bytewise key order.</li>
 * </ul>
 *
 * <p>Compression is aircompressor's pure-Java ZSTD only ({@link ZstdJavaCompressor} at its one level, 3, and
 * {@link ZstdJavaDecompressor}): no native library is loaded. The frames are standard ZSTD. A chunk's identity is the
 * SHA-256 of its uncompressed bytes; the stored object is checked by the compressed size and SHA-256.</p>
 */
final class StateHistoryChunks {
    static final String CODEC = "cbor-zstd-v1";
    /** The largest chunk, in uncompressed bytes, unless one record alone is larger (ADR-076 D4). */
    static final int CHUNK_MAX_BYTES = 16 * 1024 * 1024;
    static final String SUFFIX = ".zst";
    /** The most uncompressed bytes one chunk can have: what one Java array holds. */
    static final long MAX_RAW_BYTES = Integer.MAX_VALUE - 16;
    /**
     * The most uncompressed bytes a reader accepts for one body chunk (D11): the chunk bound, or one record of the
     * largest message a block can carry.
     */
    static final long MAX_BODY_CHUNK_BYTES = Math.max(CHUNK_MAX_BYTES,
            (long) org.yanoproject.x.framework.api.appchain.AppChainConfig.MAX_MESSAGE_BYTES + 64);
    /** Structural limits of one archived message: the envelope is a flat array of scalars and byte strings. */
    private static final org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight.Limits
            MESSAGE_LIMITS = new org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight.Limits(
            (int) org.yanoproject.x.framework.api.appchain.AppChainConfig.MAX_BLOCK_BYTES, 4, 64, 32,
            (int) org.yanoproject.x.framework.api.appchain.AppChainConfig.MAX_BLOCK_BYTES);
    private static final HexFormat HEX = HexFormat.of();

    private StateHistoryChunks() {
    }

    /**
     * One chunk as written.
     *
     * @param firstHeight the first record's height (write records and block rows); 0 for snapshot entries
     * @param lastHeight  the last record's height; 0 for snapshot entries
     * @param rawBytes    the uncompressed size
     * @param rawSha256   the SHA-256 of the uncompressed bytes: the chunk's identity
     * @param bytes       the compressed size: the stored object's
     * @param sha256      the SHA-256 of the compressed bytes: the stored object's
     */
    record Chunk(String name, long records, long firstHeight, long lastHeight, long rawBytes, String rawSha256,
                 long bytes, String sha256) {
        Chunk {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(rawSha256, "rawSha256");
            Objects.requireNonNull(sha256, "sha256");
        }
    }

    /** {@code <prefix>-<n>.zst}. */
    static String fileName(String prefix, int index) {
        return prefix + "-" + index + SUFFIX;
    }

    /** Whether {@code name} is {@code <prefix>-<n>.zst}. */
    static boolean isFile(String prefix, String name) {
        return name.matches(java.util.regex.Pattern.quote(prefix) + "-\\d+" + java.util.regex.Pattern.quote(SUFFIX));
    }

    /**
     * The most uncompressed bytes a reader accepts for one chunk: the chunk bound, or one record of at most
     * {@code maxRecordBytes} (a write record's size as capture counts it) in CBOR, whichever is larger. CBOR framing
     * of an entry exceeds capture's by at most two bytes, and an entry takes at least five capture bytes.
     */
    static long maxChunkBytes(long maxRecordBytes) {
        return Math.max(CHUNK_MAX_BYTES, maxRecordBytes + maxRecordBytes / 2 + 64);
    }

    // ---- records ------------------------------------------------------------------------------------------------

    /** A record buffer that hands out its array, so a record is encoded once and copied at most once. */
    static final class RecordBuffer extends OutputStream {
        private byte[] bytes;
        private int length;

        RecordBuffer(int capacity) {
            this.bytes = new byte[Math.max(16, capacity)];
        }

        @Override
        public void write(int value) {
            room(1);
            bytes[length++] = (byte) value;
        }

        @Override
        public void write(byte[] source, int offset, int count) {
            room(count);
            System.arraycopy(source, offset, bytes, length, count);
            length += count;
        }

        private void room(int count) {
            long needed = (long) length + count;
            if (needed > Integer.MAX_VALUE - 16) {
                throw new IllegalArgumentException("a record of more than 2 GiB");
            }
            if (needed > bytes.length) {
                bytes = Arrays.copyOf(bytes, (int) Math.min(Integer.MAX_VALUE - 16,
                        Math.max(needed, (long) bytes.length * 2)));
            }
        }

        byte[] array() {
            return bytes;
        }

        int length() {
            return length;
        }

        void reset() {
            length = 0;
        }

        byte[] toByteArray() {
            return Arrays.copyOf(bytes, length);
        }
    }

    /**
     * Encodes the write record {@code [height, entries]} of {@code sorted} (keys strictly ascending, bytewise) into
     * {@code out}, which is reset first; returns D2's digest, blake2b-256 over the encoded {@code entries} array.
     */
    static byte[] encodeWriteRecord(long height, List<StateChangeRecordCodec.Entry> sorted, RecordBuffer out) {
        out.reset();
        CanonicalCborWriter cbor = new CanonicalCborWriter(out);
        cbor.writeArrayHeader(2).writeUint(height);
        int entriesStart = out.length();
        writeEntries(cbor, sorted);
        return Blake2bUtil.blake2bHash256(Arrays.copyOfRange(out.array(), entriesStart, out.length()));
    }

    /** The canonical CBOR array {@code [[key, value / null], ...]} of {@code sorted}, as D2's digest covers it. */
    static void writeEntries(CanonicalCborWriter cbor, List<StateChangeRecordCodec.Entry> sorted) {
        cbor.writeArrayHeader(sorted.size());
        byte[] previous = null;
        for (StateChangeRecordCodec.Entry entry : sorted) {
            if (previous != null && Arrays.compareUnsigned(previous, entry.key()) >= 0) {
                throw new IllegalArgumentException("write record entries must be in strictly ascending key order");
            }
            previous = entry.key();
            cbor.writeArrayHeader(2).writeBytes(entry.key());
            if (entry.value() == null) {
                cbor.writeNull();
            } else {
                cbor.writeBytes(entry.value());
            }
        }
    }

    /** A block row (ADR-076 D2): {@code prevStateRoot} is {@code null} at height 1. */
    record BlockRow(long height, byte[] blockHash, long timestamp, byte[] stateRoot, byte[] prevStateRoot, long rows,
                    byte[] digest) {
    }

    static void encodeBlockRow(BlockRow row, RecordBuffer out) {
        out.reset();
        CanonicalCborWriter cbor = new CanonicalCborWriter(out);
        cbor.writeArrayHeader(7).writeUint(row.height()).writeBytes(row.blockHash()).writeUint(row.timestamp())
                .writeBytes(row.stateRoot());
        if (row.prevStateRoot() == null) {
            cbor.writeNull();
        } else {
            cbor.writeBytes(row.prevStateRoot());
        }
        cbor.writeUint(row.rows()).writeBytes(row.digest());
    }

    /** Encodes the snapshot entry {@code [key, value]} into {@code out}, which is reset first. */
    static void encodeEntry(byte[] key, byte[] value, RecordBuffer out) {
        out.reset();
        new CanonicalCborWriter(out).writeArrayHeader(2).writeBytes(key).writeBytes(value);
    }

    /**
     * The envelope of {@code message} as a block carries it: {@code AppMsgSubmissionSerializers.serializeAppMessage}
     * in canonical CBOR, the bytes {@code AppBlockCodec.serialize} writes for it.
     */
    static byte[] encodeMessage(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message) {
        return com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.serialize(
                com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.serializers.AppMsgSubmissionSerializers
                        .serializeAppMessage(message));
    }

    /**
     * Decodes an archived envelope (D11), refusing ({@link IllegalArgumentException}) anything that is not one
     * envelope in exactly the canonical encoding a block carries.
     */
    static com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage decodeMessage(byte[] encoded) {
        if (!org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight.accepts(encoded,
                MESSAGE_LIMITS)) {
            throw new IllegalArgumentException("an archived message is not one bounded CBOR item");
        }
        com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message;
        try {
            message = com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.serializers.AppMsgSubmissionSerializers
                    .deserializeAppMessage((co.nstant.in.cbor.model.Array)
                            com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.deserializeOne(encoded));
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("an archived message is not an app message envelope", malformed);
        }
        if (!Arrays.equals(encoded, encodeMessage(message))) {
            throw new IllegalArgumentException("an archived message is not in its canonical encoding");
        }
        return message;
    }

    /** Encodes the body record {@code [height, ordinal, message]} into {@code out}, which is reset first. */
    static void encodeBodyRecord(long height, int ordinal, byte[] message, RecordBuffer out) {
        out.reset();
        new CanonicalCborWriter(out).writeArrayHeader(3).writeUint(height).writeUint(ordinal).writeRaw(message);
    }

    /** One body record (D11): the message's envelope bytes as the block carries them. */
    record BodyRecord(long height, int ordinal, byte[] message) {
    }

    /**
     * The body records of one decoded chunk, read one at a time. The header {@code [height, ordinal, …]} must be
     * canonical, and the message one bounded CBOR item; the message's own shape is checked by
     * {@link #decodeMessage} or by comparing its bytes. Anything else is an {@link IllegalArgumentException}.
     */
    static final class BodyRecords {
        private final byte[] chunk;
        private int at;

        BodyRecords(byte[] chunk) {
            this.chunk = chunk;
        }

        boolean hasNext() {
            return at < chunk.length;
        }

        BodyRecord next() {
            if ((chunk[at] & 0xff) != 0x83) {
                throw new IllegalArgumentException("a body record is not a three-element array");
            }
            at++;
            long height = readUint();
            long ordinal = readUint();
            if (ordinal >= org.yanoproject.x.framework.api.appchain.AppChainConfig.MAX_BLOCK_MESSAGES) {
                throw new IllegalArgumentException("a body record's ordinal " + ordinal + " is above any block's");
            }
            int start = at;
            at = itemEnd(chunk, start, chunk.length);
            return new BodyRecord(height, (int) ordinal, Arrays.copyOfRange(chunk, start, at));
        }

        /** A canonical (shortest form) unsigned integer. */
        private long readUint() {
            if (at >= chunk.length) {
                throw new IllegalArgumentException("a body record ends early");
            }
            int initial = chunk[at++] & 0xff;
            if (initial >>> 5 != 0) {
                throw new IllegalArgumentException("a body record's header is not an unsigned integer");
            }
            int info = initial & 0x1f;
            if (info < 24) {
                return info;
            }
            if (info > 27) {
                throw new IllegalArgumentException("a body record's header is malformed");
            }
            int length = 1 << (info - 24);
            if (at + length > chunk.length) {
                throw new IllegalArgumentException("a body record ends early");
            }
            long value = 0;
            for (int index = 0; index < length; index++) {
                value = value << 8 | chunk[at++] & 0xff;
            }
            long minimum = info == 24 ? 24 : 1L << (8 * (length / 2));
            if (value < minimum) {
                throw new IllegalArgumentException("a body record's header is not in its shortest form");
            }
            return value;
        }
    }

    /**
     * The offset just past the one CBOR data item at {@code offset}, which must end by {@code end}. Definite lengths
     * only; every length is checked against the bytes left before anything is skipped.
     */
    static int itemEnd(byte[] bytes, int offset, int end) {
        long pending = 1;
        int at = offset;
        while (pending > 0) {
            if (at >= end) {
                throw new IllegalArgumentException("a CBOR item ends early");
            }
            int initial = bytes[at++] & 0xff;
            int major = initial >>> 5;
            int info = initial & 0x1f;
            long argument;
            if (info < 24) {
                argument = info;
            } else if (info <= 27) {
                int length = 1 << (info - 24);
                if (at + length > end) {
                    throw new IllegalArgumentException("a CBOR item ends early");
                }
                argument = 0;
                for (int index = 0; index < length; index++) {
                    argument = argument << 8 | bytes[at++] & 0xff;
                }
                if (argument < 0) {
                    throw new IllegalArgumentException("a CBOR length is out of range");
                }
            } else {
                throw new IllegalArgumentException("an indefinite or reserved CBOR item");
            }
            pending--;
            long left = end - at;
            switch (major) {
                case 2, 3 -> {
                    if (argument > left) {
                        throw new IllegalArgumentException("a CBOR string is longer than its record");
                    }
                    at += (int) argument;
                }
                case 4, 5 -> {
                    long items = major == 4 ? argument : argument * 2;
                    if (items > left || argument > left) {
                        throw new IllegalArgumentException("a CBOR container is longer than its record");
                    }
                    pending += items;
                }
                case 6 -> pending++;
                default -> {
                    // Integers and simple values: the argument was their whole content.
                }
            }
        }
        return at;
    }

    /** A decoded write record and D2's digest of it. */
    record WriteRecord(long height, List<StateChangeRecordCodec.Entry> entries, byte[] digest, long captureBytes) {
    }

    /**
     * The records of one decoded chunk, read one at a time. Every read is strict canonical CBOR; anything else is an
     * {@link IllegalArgumentException}.
     */
    static final class Records {
        private final byte[] chunk;
        private final CanonicalCborReader cbor;

        Records(byte[] chunk) {
            this.chunk = chunk;
            this.cbor = new CanonicalCborReader(new ByteArrayInputStream(chunk), chunk.length);
        }

        boolean hasNext() {
            return cbor.position() < chunk.length;
        }

        /**
         * The bytes left in the chunk: no byte string can be longer, so a length head claiming more is refused before
         * anything is allocated for it.
         */
        private int remaining() {
            return chunk.length - (int) cbor.position();
        }

        /**
         * The next write record. Keys must be strictly ascending; its size as capture counts it (header and framing)
         * must stay within {@code maxCaptureBytes}.
         */
        WriteRecord nextWriteRecord(long maxCaptureBytes) {
            cbor.expectArray(2);
            long height = cbor.readUint();
            int entriesStart = (int) cbor.position();
            long count = cbor.readArrayHeader();
            long capture = StateChangeRecordCodec.headerBytes();
            List<StateChangeRecordCodec.Entry> entries = new ArrayList<>((int) Math.min(count, 1 << 12));
            byte[] previous = null;
            for (long index = 0; index < count; index++) {
                cbor.expectArray(2);
                byte[] key = cbor.readBytes(0, remaining());
                byte[] value = null;
                if (cbor.peekNull()) {
                    cbor.readNull();
                } else {
                    value = cbor.readBytes(0, remaining());
                }
                if (previous != null && Arrays.compareUnsigned(previous, key) >= 0) {
                    throw new IllegalArgumentException("the write record of height " + height
                            + " holds keys out of order");
                }
                previous = key;
                capture += StateChangeRecordCodec.entryBytes(key, value);
                if (capture > maxCaptureBytes) {
                    throw new IllegalArgumentException("the write record of height " + height + " holds rows that "
                            + "encode to more than " + maxCaptureBytes + " bytes, above the largest write record "
                            + "capture admits");
                }
                entries.add(new StateChangeRecordCodec.Entry(key, value));
            }
            byte[] digest = Blake2bUtil.blake2bHash256(Arrays.copyOfRange(chunk, entriesStart, (int) cbor.position()));
            return new WriteRecord(height, entries, digest, capture);
        }

        BlockRow nextBlockRow() {
            cbor.expectArray(7);
            long height = cbor.readUint();
            byte[] hash = cbor.readBytes(0, 64);
            long timestamp = cbor.readUint();
            byte[] root = cbor.readBytes(0, 64);
            byte[] prev = null;
            if (cbor.peekNull()) {
                cbor.readNull();
            } else {
                prev = cbor.readBytes(0, 64);
            }
            return new BlockRow(height, hash, timestamp, root, prev, cbor.readUint(), cbor.readBytes(0, 64));
        }

        /** The next snapshot entry as {@code {key, value}}. */
        byte[][] nextEntry() {
            cbor.expectArray(2);
            byte[] key = cbor.readBytes(0, remaining());
            return new byte[][]{key, cbor.readBytes(0, remaining())};
        }
    }

    // ---- writing ------------------------------------------------------------------------------------------------

    /**
     * Appends records of one kind to {@code <prefix>-<n>.zst} files in a directory, one ZSTD frame per chunk. Holds
     * one chunk at a time (at most {@link #CHUNK_MAX_BYTES}, more only for one larger record) and its compressed form.
     */
    static final class Writer {
        private final Path directory;
        private final String prefix;
        private final int chunkMaxBytes;
        private final ZstdJavaCompressor compressor = new ZstdJavaCompressor();
        private final List<Chunk> chunks = new ArrayList<>();
        private final RecordBuffer buffer = new RecordBuffer(64 * 1024);
        private byte[] compressed = new byte[0];
        private long records;
        private long firstHeight;
        private long lastHeight;

        Writer(Path directory, String prefix) {
            this(directory, prefix, CHUNK_MAX_BYTES);
        }

        /** As {@link #Writer(Path, String)} with another chunk bound (tests). */
        Writer(Path directory, String prefix, int chunkMaxBytes) {
            this.directory = Objects.requireNonNull(directory, "directory");
            this.prefix = Objects.requireNonNull(prefix, "prefix");
            if (chunkMaxBytes < 1) {
                throw new IllegalArgumentException("chunk bound must be positive");
            }
            this.chunkMaxBytes = chunkMaxBytes;
        }

        /** Appends a record of {@code height} (a write record or block row). */
        void appendRecord(byte[] bytes, int length, long height) throws IOException {
            append(bytes, length, height);
        }

        /** Appends a snapshot entry record. */
        void appendEntry(byte[] bytes, int length) throws IOException {
            append(bytes, length, 0);
        }

        private void append(byte[] bytes, int length, long height) throws IOException {
            if (records > 0 && (long) buffer.length() + length > chunkMaxBytes) {
                flush();
            }
            if (records == 0) {
                firstHeight = height;
            }
            lastHeight = height;
            records++;
            if (buffer.length() == 0 && length >= chunkMaxBytes) {
                // A record at or above the bound is a chunk of its own, compressed from its own array.
                writeChunk(bytes, length);
                return;
            }
            buffer.write(bytes, 0, length);
        }

        private void flush() throws IOException {
            writeChunk(buffer.array(), buffer.length());
            buffer.reset();
        }

        private void writeChunk(byte[] raw, int length) throws IOException {
            int bound = compressor.maxCompressedLength(length);
            if (compressed.length < bound) {
                compressed = new byte[bound];
            }
            int size = compressor.compress(raw, 0, length, compressed, 0, compressed.length);
            String name = fileName(prefix, chunks.size());
            try (FileChannel channel = FileChannel.open(directory.resolve(name), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer out = ByteBuffer.wrap(compressed, 0, size);
                while (out.hasRemaining()) {
                    channel.write(out);
                }
            }
            chunks.add(new Chunk(name, records, firstHeight, lastHeight, length,
                    sha256Hex(raw, 0, length), size, sha256Hex(compressed, 0, size)));
            records = 0;
            if (compressed.length > 2 * CHUNK_MAX_BYTES) {
                // Not kept after an oversized record.
                compressed = new byte[0];
            }
        }

        /** Writes the open chunk; returns every chunk written, in order. With no record at all, one empty chunk. */
        List<Chunk> finish() throws IOException {
            if (records > 0 || chunks.isEmpty()) {
                flush();
            }
            compressed = new byte[0];
            return List.copyOf(chunks);
        }
    }

    // ---- reading and checking -----------------------------------------------------------------------------------

    /**
     * Reads the chunk file {@code file}, decompresses it and checks it against its manifest entry: the decompressed
     * size and SHA-256 must be {@code rawBytes} and {@code rawSha256}. Refuses ({@link IllegalArgumentException},
     * naming {@code name}) a damaged frame, a different identity, a manifest size above {@code maxRawBytes}, or a
     * file larger than any frame of {@code rawBytes} can be (checked before the file is read).
     */
    static byte[] read(Path file, String name, long rawBytes, String rawSha256, long maxRawBytes) throws IOException {
        if (rawBytes < 0 || rawBytes > maxRawBytes || rawBytes > MAX_RAW_BYTES) {
            throw new IllegalArgumentException("chunk " + name + " lists " + rawBytes + " uncompressed bytes, above "
                    + "the " + maxRawBytes + " a chunk may hold");
        }
        long size = Files.size(file);
        long bound = maxFrameBytes(rawBytes);
        if (size > bound) {
            throw new IllegalArgumentException("chunk " + name + " holds " + size + " bytes, more than a frame of "
                    + rawBytes + " uncompressed bytes can take");
        }
        byte[] compressed = Files.readAllBytes(file);
        return decode(compressed, name, rawBytes, rawSha256);
    }

    /** The largest frame of {@code rawBytes} uncompressed bytes; -1 when no chunk can hold that many. */
    static long maxFrameBytes(long rawBytes) {
        if (rawBytes < 0 || rawBytes > MAX_RAW_BYTES) {
            return -1;
        }
        int bound = new ZstdJavaCompressor().maxCompressedLength((int) rawBytes);
        return bound < 0 ? -1 : bound;
    }

    /**
     * Refuses a manifest's chunk entry whose sizes no chunk can have: an uncompressed size above what one array holds,
     * or a compressed size above the largest frame of that uncompressed size. Such a manifest is unreadable, and its
     * object counts as absent.
     */
    static void checkListedSizes(String name, long rawBytes, long bytes) {
        long bound = maxFrameBytes(rawBytes);
        if (bound < 0) {
            throw new IllegalArgumentException("manifest lists " + rawBytes + " uncompressed bytes for " + name
                    + ", more than a chunk can hold");
        }
        if (bytes < 0 || bytes > bound) {
            throw new IllegalArgumentException("manifest lists " + bytes + " bytes for " + name + ", more than a frame"
                    + " of " + rawBytes + " uncompressed bytes can take");
        }
    }

    /** Decompresses {@code compressed} and checks its identity, as {@link #read} does. */
    static byte[] decode(byte[] compressed, String name, long rawBytes, String rawSha256) {
        byte[] raw = new byte[(int) rawBytes];
        int length;
        try {
            // A frame that decodes to more than its listed size overflows the output and is refused here.
            length = new ZstdJavaDecompressor().decompress(compressed, 0, compressed.length, raw, 0, raw.length);
        } catch (RuntimeException damaged) {
            throw new IllegalArgumentException("chunk " + name + " is not a valid ZSTD frame: "
                    + damaged.getMessage(), damaged);
        }
        if (length != rawBytes) {
            throw new IllegalArgumentException("chunk " + name + " decodes to " + length + " bytes, not "
                    + rawBytes);
        }
        if (!sha256Hex(raw, 0, raw.length).equals(rawSha256)) {
            throw new IllegalArgumentException("chunk " + name + " does not decode to its uncompressed SHA-256");
        }
        return raw;
    }

    /**
     * The decode check before a rename (ADR-076 D4, T7): each chunk file just written is read back; its compressed
     * size and SHA-256, and then its decoded size and SHA-256, must be the recorded ones. Holds one chunk at a time.
     */
    static void checkWritten(Path directory, List<Chunk> chunks) throws IOException {
        for (Chunk chunk : chunks) {
            byte[] compressed = Files.readAllBytes(directory.resolve(chunk.name()));
            if (compressed.length != chunk.bytes() || !sha256Hex(compressed, 0, compressed.length)
                    .equals(chunk.sha256())) {
                throw new IOException("chunk " + chunk.name() + " was damaged after it was written: its stored "
                        + "bytes differ from the ones compressed");
            }
            try {
                decode(compressed, chunk.name(), chunk.rawBytes(), chunk.rawSha256());
            } catch (IllegalArgumentException damaged) {
                throw new IOException("chunk " + chunk.name() + " failed its decode check: " + damaged.getMessage(),
                        damaged);
            }
        }
    }

    static String sha256Hex(byte[] bytes, int offset, int length) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        digest.update(bytes, offset, length);
        return HEX.formatHex(digest.digest());
    }
}
