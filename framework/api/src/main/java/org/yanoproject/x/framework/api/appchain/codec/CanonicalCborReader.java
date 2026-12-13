package org.yanoproject.x.framework.api.appchain.codec;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Strict, streaming reader of deterministically encoded CBOR (RFC 8949 §4.2.1), the counterpart of
 * {@link CanonicalCborWriter}. The caller reads the items its format expects, in order; every read refuses
 * anything a canonical writer could not have produced:
 * <ul>
 *   <li>a head whose argument is not in its shortest form, and the reserved additional values 28-30;</li>
 *   <li>indefinite lengths, tags, floats and every simple value other than {@code null};</li>
 *   <li>a different major type than the one asked for, a length outside the caller's bounds, invalid UTF-8;</li>
 *   <li>more input than the byte budget given at construction, and (through {@link #requireEnd()}) trailing
 *       bytes.</li>
 * </ul>
 * Every refusal is an {@link IllegalArgumentException}. A truncated input is refused the same way. The reader never
 * allocates more than the bound the caller passes for one string.
 */
public final class CanonicalCborReader {
    private static final int BUFFER_BYTES = 64 * 1024;

    private final InputStream in;
    private final long maxBytes;
    private final byte[] buffer;
    private int bufferPosition;
    private int bufferLimit;
    private long consumed;

    /**
     * A reader over {@code in} that refuses to consume more than {@code maxBytes}. The caller owns the stream.
     */
    public CanonicalCborReader(InputStream in, long maxBytes) {
        this.in = Objects.requireNonNull(in, "in");
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must not be negative");
        }
        this.maxBytes = maxBytes;
        this.buffer = new byte[BUFFER_BYTES];
    }

    /** A reader over a complete encoding. */
    public static CanonicalCborReader of(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        return new CanonicalCborReader(new ByteArrayInputStream(encoded), encoded.length);
    }

    /** Bytes consumed so far. */
    public long position() {
        return consumed - (bufferLimit - bufferPosition);
    }

    /** The major type (0-7) of the next item, without consuming it. */
    public int peekMajorType() {
        return (peekByte() & 0xff) >>> 5;
    }

    /** True when the next item is {@code null}, without consuming it. */
    public boolean peekNull() {
        return (peekByte() & 0xff) == 0xf6;
    }

    /** Reads an unsigned integer. */
    public long readUint() {
        return readHead(0);
    }

    /** Reads an unsigned integer no larger than {@code max}. */
    public long readUint(long max) {
        long value = readUint();
        if (value > max) {
            throw malformed("integer " + value + " exceeds " + max);
        }
        return value;
    }

    /** Reads an unsigned integer that must fit an {@code int}. */
    public int readUintAsInt() {
        return (int) readUint(Integer.MAX_VALUE);
    }

    /** Reads a byte string of {@code minLength..maxLength} bytes. */
    public byte[] readBytes(int minLength, int maxLength) {
        long length = readHead(2);
        if (length < minLength || length > maxLength) {
            throw malformed("byte string of " + length + " bytes is outside " + minLength + ".." + maxLength);
        }
        return readRaw((int) length);
    }

    /** Reads a byte string of exactly {@code length} bytes. */
    public byte[] readBytesExact(int length) {
        return readBytes(length, length);
    }

    /** Reads a UTF-8 text string of {@code minBytes..maxBytes} encoded bytes. */
    public String readText(int minBytes, int maxBytes) {
        long length = readHead(3);
        if (length < minBytes || length > maxBytes) {
            throw malformed("text of " + length + " bytes is outside " + minBytes + ".." + maxBytes);
        }
        byte[] utf8 = readRaw((int) length);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8))
                    .toString();
        } catch (CharacterCodingException e) {
            throw malformed("text is not valid UTF-8");
        }
    }

    /** Reads the head of a definite-length array and returns its item count. */
    public long readArrayHeader() {
        return readHead(4);
    }

    /** Reads the head of an array that must hold exactly {@code count} items. */
    public void expectArray(long count) {
        long actual = readArrayHeader();
        if (actual != count) {
            throw malformed("array of " + actual + " items, expected " + count);
        }
    }

    /** Reads the head of a definite-length map and returns its pair count. */
    public long readMapHeader() {
        return readHead(5);
    }

    /** Reads {@code null}. */
    public void readNull() {
        int initial = nextByte() & 0xff;
        if (initial != 0xf6) {
            throw malformed("expected null");
        }
    }

    /** Refuses any input left after the last item. */
    public void requireEnd() {
        if (bufferPosition < bufferLimit) {
            throw malformed("trailing bytes after the last item");
        }
        // Probe the stream even when the budget is spent: bytes past the budget are trailing data too.
        try {
            if (in.read() != -1) {
                throw malformed("trailing bytes after the last item");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private long readHead(int expectedMajor) {
        int initial = nextByte() & 0xff;
        int major = initial >>> 5;
        int additional = initial & 0x1f;
        if (major != expectedMajor) {
            throw malformed("major type " + major + ", expected " + expectedMajor);
        }
        if (additional < 24) {
            return additional;
        }
        int width = switch (additional) {
            case 24 -> 1;
            case 25 -> 2;
            case 26 -> 4;
            case 27 -> 8;
            default -> throw malformed("indefinite or reserved length");
        };
        long value = 0;
        for (int i = 0; i < width; i++) {
            value = (value << 8) | (nextByte() & 0xff);
        }
        long minimum = switch (width) {
            case 1 -> 24;
            case 2 -> 0x100;
            case 4 -> 0x1_0000;
            default -> 0x1_0000_0000L;
        };
        if (width == 8 && value < 0) {
            throw malformed("argument exceeds 2^63 - 1");
        }
        if (value < minimum) {
            throw malformed("non-minimal argument encoding");
        }
        return value;
    }

    private byte[] readRaw(int length) {
        byte[] out = new byte[length];
        int filled = 0;
        while (filled < length) {
            if (bufferPosition == bufferLimit) {
                fill();
            }
            int copy = Math.min(length - filled, bufferLimit - bufferPosition);
            System.arraycopy(buffer, bufferPosition, out, filled, copy);
            bufferPosition += copy;
            filled += copy;
        }
        return out;
    }

    private byte peekByte() {
        if (bufferPosition == bufferLimit) {
            fill();
        }
        return buffer[bufferPosition];
    }

    private byte nextByte() {
        byte value = peekByte();
        bufferPosition++;
        return value;
    }

    private void fill() {
        long remaining = maxBytes - consumed;
        if (remaining <= 0) {
            throw malformed("input exceeds its byte budget or ends early");
        }
        try {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read <= 0) {
                throw malformed("input ends early");
            }
            bufferPosition = 0;
            bufferLimit = read;
            consumed += read;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static IllegalArgumentException malformed(String detail) {
        return new IllegalArgumentException("Non-canonical or malformed CBOR: " + detail);
    }
}
