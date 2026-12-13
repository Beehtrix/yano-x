package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.PreparedStateCommit;

import java.util.HashSet;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * ADR-067 M3: a block candidate over {@link PaymentsHarness}'s writer, so a harness block can run under the framework's
 * real parallel executor ({@code BlockExecutor}). Reads and writes go to the harness's (tracing) writer; a freeze
 * copies the harness's state, which the frozen reader serves (failing the keys the harness fails, as a store would),
 * and every key written after the freeze is reported by {@link #writtenSinceFreeze}.
 */
final class HarnessCandidate implements CandidateState {
    /** A pool like the node's: a task is rejected, and the calling thread keeps it, when no worker is idle. */
    static final ExecutorService POOL = new ThreadPoolExecutor(0, 15, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            runnable -> {
                Thread thread = new Thread(runnable, "payments-harness-executor");
                thread.setDaemon(true);
                return thread;
            });

    private final AppStateWriter writer;
    private final Supplier<TreeMap<String, byte[]>> snapshot;
    private final Predicate<byte[]> failRead;
    private final Supplier<RuntimeException> readFailure;
    private final long height;
    private Set<String> sinceFreeze;

    HarnessCandidate(AppStateWriter writer, Supplier<TreeMap<String, byte[]>> snapshot, Predicate<byte[]> failRead,
                     Supplier<RuntimeException> readFailure, long height) {
        this.writer = writer;
        this.snapshot = snapshot;
        this.failRead = failRead;
        this.readFailure = readFailure;
        this.height = height;
    }

    @Override
    public Optional<byte[]> get(byte[] key) {
        return writer.get(key);
    }

    @Override
    public synchronized void put(byte[] key, byte[] value) {
        writer.put(key, value);
        if (sinceFreeze != null) sinceFreeze.add(HexFormat.of().formatHex(key));
    }

    @Override
    public synchronized void delete(byte[] key) {
        writer.delete(key);
        if (sinceFreeze != null) sinceFreeze.add(HexFormat.of().formatHex(key));
    }

    @Override
    public synchronized Optional<AppStateReader> concurrentReader() {
        TreeMap<String, byte[]> frozen = new TreeMap<>(snapshot.get());
        sinceFreeze = new HashSet<>();
        return Optional.of(new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                if (failRead.test(key)) throw readFailure.get();
                return Optional.ofNullable(frozen.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
            }

            @Override
            public byte[] stateRoot() {
                throw new UnsupportedOperationException("frozen");
            }

            @Override
            public long committedHeight() {
                return height - 1;
            }
        });
    }

    @Override
    public synchronized boolean writtenSinceFreeze(byte[] key) {
        return sinceFreeze.contains(HexFormat.of().formatHex(key));
    }

    @Override
    public byte[] stateRoot() {
        return writer.stateRoot();
    }

    @Override
    public long baseHeight() {
        return height - 1;
    }

    @Override
    public byte[] baseRoot() {
        return new byte[32];
    }

    @Override
    public long targetHeight() {
        return height;
    }

    @Override
    public PreparedStateCommit prepare() {
        throw new UnsupportedOperationException("the harness commits its own state");
    }

    @Override
    public void discard() {
    }

    @Override
    public boolean closed() {
        return false;
    }
}
