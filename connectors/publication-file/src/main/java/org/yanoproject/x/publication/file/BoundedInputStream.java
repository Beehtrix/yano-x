package org.yanoproject.x.publication.file;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/**
 * Yields at most {@code limit} bytes of the wrapped stream and fails when the source holds more, when the body-read
 * deadline passes, or when the reading thread is interrupted (a cancelled publication job).
 */
final class BoundedInputStream extends FilterInputStream {
    private final long limit;
    private final long deadlineNanos;
    private long read;

    BoundedInputStream(InputStream in, long limit) {
        this(in, limit, Long.MAX_VALUE);
    }

    BoundedInputStream(InputStream in, long limit, long deadlineNanos) {
        super(in);
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
        this.limit = limit;
        this.deadlineNanos = deadlineNanos;
    }

    /** A deadline for reading {@code bytes}: one minute plus one millisecond per KiB. */
    static long deadlineFor(long bytes) {
        long millis = 60_000 + Math.min(bytes, Long.MAX_VALUE / 2) / 1024;
        return System.nanoTime() + Math.min(millis, Long.MAX_VALUE / 2_000_000) * 1_000_000;
    }

    @Override
    public int read() throws IOException {
        check();
        int value = super.read();
        if (value >= 0) {
            count(1);
        }
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        check();
        int n = super.read(buffer, offset, length);
        if (n > 0) {
            count(n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        check();
        long skipped = super.skip(n);
        count(skipped);
        return skipped;
    }

    private void check() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("the read was cancelled");
        }
        if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() - deadlineNanos > 0) {
            throw new InterruptedIOException("the read passed its deadline");
        }
    }

    private void count(long n) throws IOException {
        read += n;
        if (read > limit) {
            throw new IOException("the object exceeds the expected " + limit + " bytes");
        }
    }
}
