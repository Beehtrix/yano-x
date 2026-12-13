package org.yanoproject.x.framework.api.appchain.codec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Streaming writer of deterministically encoded CBOR (RFC 8949 §4.2.1): definite lengths only and the shortest
 * argument encoding for every head. It writes exactly the items the caller asks for, in order, so a format that
 * fixes its item order and map key order gets one canonical byte string. Map keys are written by the caller; a
 * caller that writes a map must emit its keys in bytewise lexicographic order of their encodings.
 *
 * <p>It never buffers more than one head, so it can write objects of several GiB to a file or a digest stream.
 * {@link CanonicalCborReader} is its strict counterpart.</p>
 */
public final class CanonicalCborWriter {
    private final OutputStream out;
    private final byte[] head = new byte[9];
    private long written;

    /** A writer over {@code out}; the caller owns and closes the stream. */
    public CanonicalCborWriter(OutputStream out) {
        this.out = Objects.requireNonNull(out, "out");
    }

    /** Encodes one value into a fresh byte array. */
    public static byte[] encode(Consumer<CanonicalCborWriter> body) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Objects.requireNonNull(body, "body").accept(new CanonicalCborWriter(bytes));
        return bytes.toByteArray();
    }

    /** Bytes written so far. */
    public long bytesWritten() {
        return written;
    }

    /** An unsigned integer, {@code value >= 0}. */
    public CanonicalCborWriter writeUint(long value) {
        if (value < 0) {
            throw new IllegalArgumentException("CBOR uint must not be negative: " + value);
        }
        return head(0, value);
    }

    /** A byte string. */
    public CanonicalCborWriter writeBytes(byte[] value) {
        Objects.requireNonNull(value, "value");
        head(2, value.length);
        return raw(value, 0, value.length);
    }

    /** A UTF-8 text string. Text that is not valid Unicode (an unpaired surrogate) is refused. */
    public CanonicalCborWriter writeText(String value) {
        Objects.requireNonNull(value, "value");
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("CBOR text must be valid Unicode");
        }
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        head(3, utf8.length);
        return raw(utf8, 0, utf8.length);
    }

    /** The head of a definite-length array of {@code count} items. */
    public CanonicalCborWriter writeArrayHeader(long count) {
        if (count < 0) {
            throw new IllegalArgumentException("CBOR array length must not be negative");
        }
        return head(4, count);
    }

    /** The head of a definite-length map of {@code count} pairs. */
    public CanonicalCborWriter writeMapHeader(long count) {
        if (count < 0) {
            throw new IllegalArgumentException("CBOR map length must not be negative");
        }
        return head(5, count);
    }

    /** The simple value {@code null} (0xf6). */
    public CanonicalCborWriter writeNull() {
        head[0] = (byte) 0xf6;
        return raw(head, 0, 1);
    }

    /** Already canonical CBOR, written verbatim (for example a nested object encoded by its own codec). */
    public CanonicalCborWriter writeRaw(byte[] encodedItem) {
        Objects.requireNonNull(encodedItem, "encodedItem");
        return raw(encodedItem, 0, encodedItem.length);
    }

    private CanonicalCborWriter head(int major, long argument) {
        int length;
        int prefix = major << 5;
        if (argument < 24) {
            head[0] = (byte) (prefix | (int) argument);
            length = 1;
        } else if (argument <= 0xffL) {
            head[0] = (byte) (prefix | 24);
            head[1] = (byte) argument;
            length = 2;
        } else if (argument <= 0xffffL) {
            head[0] = (byte) (prefix | 25);
            head[1] = (byte) (argument >>> 8);
            head[2] = (byte) argument;
            length = 3;
        } else if (argument <= 0xffff_ffffL) {
            head[0] = (byte) (prefix | 26);
            for (int i = 0; i < 4; i++) {
                head[1 + i] = (byte) (argument >>> (24 - 8 * i));
            }
            length = 5;
        } else {
            head[0] = (byte) (prefix | 27);
            for (int i = 0; i < 8; i++) {
                head[1 + i] = (byte) (argument >>> (56 - 8 * i));
            }
            length = 9;
        }
        return raw(head, 0, length);
    }

    private CanonicalCborWriter raw(byte[] bytes, int offset, int length) {
        try {
            out.write(bytes, offset, length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        written += length;
        return this;
    }
}
