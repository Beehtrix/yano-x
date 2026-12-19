package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.PreparedStateCommit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * An in-memory {@link CandidateState} with the ADR-067 D6 contract: a frozen reader is a copy of the state at the
 * freeze, and {@link #writtenSinceFreeze} reports every key put or deleted after it. Fault seams for V3.
 */
final class MapCandidate implements CandidateState {
    final TreeMap<byte[], byte[]> state = new TreeMap<>(Arrays::compareUnsigned);
    private Set<String> sinceFreeze;
    final AtomicInteger freezes = new AtomicInteger();
    final AtomicInteger prefetches = new AtomicInteger();
    final AtomicInteger frozenReads = new AtomicInteger();
    /** Reads of a frozen reader that started after {@link #runFinished} was set: a worker outlived its run. */
    final AtomicInteger lateReads = new AtomicInteger();
    final AtomicBoolean runFinished = new AtomicBoolean();
    /** Keys whose frozen read throws (a store failure seen only by speculation). */
    volatile Predicate<byte[]> failFrozenRead = key -> false;
    /** Keys whose live read throws (a store failure the in-order path sees). */
    volatile Predicate<byte[]> failLiveRead = key -> false;
    volatile boolean failFreeze;
    volatile boolean noReader;
    /** Like a backend whose read-ahead fills run on their own threads: each prefetch reads the frozen state later. */
    volatile boolean asynchronousPrefetch;
    private volatile AppStateReader lastReader;
    volatile boolean failValidation;

    MapCandidate(Map<String, byte[]> base) {
        base.forEach((key, value) -> state.put(utf8(key), value.clone()));
    }

    static byte[] utf8(String key) {
        return key.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Optional<byte[]> get(byte[] key) {
        if (failLiveRead.test(key)) {
            throw new IllegalStateException("injected live store failure");
        }
        byte[] value = state.get(key);
        return value == null ? Optional.empty() : Optional.of(value.clone());
    }

    @Override
    public void put(byte[] key, byte[] value) {
        state.put(key.clone(), value.clone());
        if (sinceFreeze != null) {
            sinceFreeze.add(Arrays.toString(key));
        }
    }

    @Override
    public void delete(byte[] key) {
        state.remove(key);
        if (sinceFreeze != null) {
            sinceFreeze.add(Arrays.toString(key));
        }
    }

    @Override
    public Optional<AppStateReader> concurrentReader() {
        freezes.incrementAndGet();
        if (failFreeze) {
            throw new IllegalStateException("injected freeze failure");
        }
        if (noReader) {
            return Optional.empty();
        }
        TreeMap<byte[], byte[]> copy = new TreeMap<>(Arrays::compareUnsigned);
        state.forEach((key, value) -> copy.put(key.clone(), value.clone()));
        sinceFreeze = new HashSet<>();
        AtomicInteger frozenReadCount = frozenReads;
        AppStateReader reader = new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                frozenReadCount.incrementAndGet();
                if (runFinished.get()) {
                    lateReads.incrementAndGet();
                }
                if (failFrozenRead.test(key)) {
                    throw new IllegalStateException("injected frozen store failure");
                }
                byte[] value = copy.get(key);
                return value == null ? Optional.empty() : Optional.of(value.clone());
            }

            @Override
            public byte[] stateRoot() {
                throw new UnsupportedOperationException("frozen");
            }

            @Override
            public long committedHeight() {
                return 7;
            }
        };
        lastReader = reader;
        return Optional.of(reader);
    }

    @Override
    public boolean writtenSinceFreeze(byte[] key) {
        if (failValidation) {
            throw new IllegalStateException("injected validation failure");
        }
        return sinceFreeze.contains(Arrays.toString(key));
    }

    @Override
    public void prefetch(Collection<byte[]> keys) {
        prefetches.incrementAndGet();
        AppStateReader reader = lastReader;
        if (asynchronousPrefetch && reader != null) {
            List<byte[]> copy = keys.stream().map(byte[]::clone).toList();
            Thread fill = new Thread(() -> {
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000);
                copy.forEach(reader::get);
            });
            fill.setDaemon(true);
            fill.start();
        }
    }

    @Override
    public byte[] stateRoot() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            state.forEach((key, value) -> {
                digest.update(key);
                digest.update((byte) 0);
                digest.update(value);
            });
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public long committedHeight() {
        return 7;
    }

    @Override
    public long baseHeight() {
        return 7;
    }

    @Override
    public byte[] baseRoot() {
        return new byte[32];
    }

    @Override
    public long targetHeight() {
        return 8;
    }

    @Override
    public PreparedStateCommit prepare() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void discard() {
    }

    @Override
    public boolean closed() {
        return false;
    }
}
