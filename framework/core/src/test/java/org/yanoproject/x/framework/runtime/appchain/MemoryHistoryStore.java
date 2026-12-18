package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-memory store for the state history archive's tests (ADR-076 D7): create-only puts, listing and reads, with
 * faults: an outage, bytes altered as they are stored, a confirmed checksum that is wrong, and a put that blocks.
 */
class MemoryHistoryStore implements StatePublicationStore {
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicBoolean down = new AtomicBoolean();
    /** Stores the bytes with their last byte flipped. */
    final AtomicBoolean corrupting = new AtomicBoolean();
    /** Reports the SHA-256 of what it holds (as S3 does) instead of nothing (as a file store does). */
    final AtomicBoolean confirming = new AtomicBoolean();
    /** Reports a wrong SHA-256. */
    final AtomicBoolean lying = new AtomicBoolean();
    final AtomicInteger puts = new AtomicInteger();
    /** Every key put, in order, an outage's refused puts left out. */
    final List<String> putKeys = java.util.Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger created = new AtomicInteger();
    final AtomicInteger gets = new AtomicInteger();
    /** Every get, including those an outage refuses. */
    final AtomicInteger getCalls = new AtomicInteger();
    volatile CountDownLatch putEntered;
    volatile CountDownLatch putRelease;

    @Override
    public boolean canWrite() {
        return true;
    }

    @Override
    public boolean canList() {
        return true;
    }

    @Override
    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
        StatePublicationStore.requireKey(key);
        CountDownLatch entered = putEntered;
        CountDownLatch release = putRelease;
        if (entered != null) {
            entered.countDown();
        }
        if (release != null) {
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("the put was cancelled");
            }
        }
        outage();
        puts.incrementAndGet();
        putKeys.add(key);
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length != size) {
            throw new IOException("size mismatch");
        }
        byte[] stored = bytes.clone();
        if (corrupting.get() && stored.length > 0) {
            stored[stored.length - 1] ^= 1;
        }
        byte[] previous = objects.putIfAbsent(key, stored);
        if (previous != null && !Arrays.equals(previous, bytes)) {
            throw new IOException("the object already exists with different bytes");
        }
        if (previous == null) {
            created.incrementAndGet();
        }
        PutResult.Outcome outcome = previous == null ? PutResult.Outcome.CREATED : PutResult.Outcome.ALREADY_PRESENT;
        if (!confirming.get()) {
            return new PutResult(outcome, Optional.empty(), Optional.empty());
        }
        byte[] sha = sha256(objects.get(key));
        if (lying.get()) {
            sha[0] ^= 1;
        }
        return new PutResult(outcome, Optional.empty(), Optional.of(sha));
    }

    @Override
    public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
        return get(key, maxBytes);
    }

    @Override
    public List<Listed> list(String prefix) throws IOException {
        StatePublicationStore.requirePrefix(prefix);
        outage();
        List<Listed> listed = new ArrayList<>();
        objects.forEach((key, bytes) -> {
            if (key.startsWith(prefix)) {
                listed.add(new Listed(key, bytes.length));
            }
        });
        return listed;
    }

    @Override
    public Optional<InputStream> get(String key, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        getCalls.incrementAndGet();
        outage();
        gets.incrementAndGet();
        byte[] bytes = objects.get(key);
        if (bytes == null) {
            return Optional.empty();
        }
        if (bytes.length > maxBytes) {
            throw new IOException("the object exceeds the expected " + maxBytes + " bytes");
        }
        return Optional.of(new ByteArrayInputStream(bytes));
    }

    /** Keys under {@code prefix}. */
    List<String> keys(String prefix) {
        return objects.keySet().stream().filter(key -> key.startsWith(prefix)).sorted().toList();
    }

    private void outage() throws IOException {
        if (down.get()) {
            throw new IOException("the store answered HTTP 503");
        }
    }

    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
    }
}
