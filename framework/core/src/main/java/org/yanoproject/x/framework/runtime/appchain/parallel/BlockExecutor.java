package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppStateCapabilities;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The executor of one block attempt (ADR-067 D4): snapshot speculation, ordered validation and in-order
 * re-execution.
 *
 * <p>For a run of tasks {@code t[0..n)} starting from the candidate's state {@code B}:</p>
 * <ol>
 *     <li><b>Freeze.</b> {@link CandidateState#concurrentReader()} gives a read-only view of {@code B}. Each task's
 *     predicted keys are computed against it; a task that predicts a key an earlier task of the run also predicts
 *     is <em>predicted dependent</em>, and its keys are read ahead by the run's workers (through the frozen
 *     reader) for its in-order execution.</li>
 *     <li><b>Speculate.</b> Up to {@code threads - 1} workers claim the other tasks and execute each against a
 *     recording view over the frozen reader.</li>
 *     <li><b>Commit</b>, on the calling thread, in index order. A latched refusal aborts first. A speculative result
 *     is used only when it is valid and none of its read keys was written since the freeze
 *     ({@link CandidateState#writtenSinceFreeze}, so a write by any path counts); otherwise the task is executed in
 *     order against the live writer. The hook then merges the writes through the machine's writer.</li>
 *     <li><b>Bound.</b> Each task executes at most twice: once speculatively, once in order.</li>
 *     <li><b>Exit.</b> On every exit the run stops new claims and joins its workers before it returns or throws, so
 *     no worker reads the candidate once the runtime discards or prepares it.</li>
 * </ol>
 *
 * <p>Any failure aborts the attempt: the run throws {@link ParallelExecutionAbortedException}, and {@link #aborted()}
 * stays true for the rest of the attempt, so the runtime discards it even when the machine catches the exception.
 * JVM-fatal errors propagate as they are.</p>
 */
public final class BlockExecutor implements ParallelExecutor {
    private static final Logger log = LoggerFactory.getLogger(BlockExecutor.class);
    private static final int UNCLAIMED = 0;
    private static final int SPECULATING = 1;
    private static final int COORDINATOR = 2;

    private final CandidateState candidate;
    private final ParallelExecutionSupport support;
    private final Executor pool;
    private final int workers;
    private final int minRun;
    private final ParallelBlockExecution.Counters counters;
    private final Hooks hooks;
    private final Thread coordinator;
    private final long attempt;
    /** {@link #onAttemptKept} actions, run once by {@link #keep()}; null once kept. */
    private List<Runnable> keptActions = new ArrayList<>();
    private volatile boolean aborted;
    private boolean running;

    BlockExecutor(CandidateState candidate, ParallelExecutionSupport support, Executor pool, int threads, int minRun,
                  ParallelBlockExecution.Counters counters, Hooks hooks) {
        this(candidate, support, pool, threads, minRun, counters, hooks, 0);
    }

    BlockExecutor(CandidateState candidate, ParallelExecutionSupport support, Executor pool, int threads, int minRun,
                  ParallelBlockExecution.Counters counters, Hooks hooks, long attempt) {
        this.candidate = Objects.requireNonNull(candidate, "candidate");
        this.support = Objects.requireNonNull(support, "support");
        this.pool = Objects.requireNonNull(pool, "pool");
        if (threads < 1) {
            throw new IllegalArgumentException("the executor needs at least the calling thread: " + threads);
        }
        this.workers = threads - 1;
        this.minRun = Math.max(1, minRun);
        this.counters = Objects.requireNonNull(counters, "counters");
        this.hooks = Objects.requireNonNull(hooks, "hooks");
        this.coordinator = Thread.currentThread();
        this.attempt = attempt;
    }

    @Override
    public long attempt() {
        return attempt;
    }

    @Override
    public synchronized void onAttemptKept(Runnable action) {
        Objects.requireNonNull(action, "action");
        if (keptActions == null) {
            throw new IllegalStateException("the attempt was already kept");
        }
        keptActions.add(action);
    }

    /**
     * Runtime only: the runtime keeps this attempt as the block's result (ADR-067 D13, P1). Runs the
     * {@link #onAttemptKept} actions once, in order, on the calling thread. An action that fails with anything but a
     * JVM-fatal error (a checked exception included) is logged by its class name and skipped, and the rest still run;
     * a JVM-fatal error propagates at once, and the caller closes the attempt's prepared result. Nothing runs for an
     * aborted attempt.
     */
    public void keep() {
        List<Runnable> actions;
        synchronized (this) {
            actions = keptActions;
            keptActions = null;
        }
        if (actions == null || aborted) {
            return;
        }
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (Throwable failure) { // a plugin may throw anything, a checked exception included
                Error fatal = ParallelBlockExecution.fatalCause(failure);
                if (fatal != null) {
                    throw fatal;
                }
                // The class name only: the plugin's message or toString() may itself throw.
                log.warn("An attempt-kept action of block attempt {} failed ({}); ignored", attempt,
                        failure.getClass().getName());
            }
        }
    }

    /** Whether a run of this attempt aborted; the runtime then discards the attempt whatever the machine did. */
    public boolean aborted() {
        return aborted;
    }

    @Override
    public <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks, CommitHook<R> onCommit) {
        if (Thread.currentThread() != coordinator) {
            throw abort("run() called off the thread that applies the block", null);
        }
        if (aborted) {
            throw new ParallelExecutionAbortedException("an earlier run of this block attempt aborted");
        }
        if (running) {
            throw abort("run() called from inside a run", null);
        }
        if (writer == null || tasks == null || onCommit == null || tasks.stream().anyMatch(Objects::isNull)) {
            throw abort("run() needs a writer, tasks and a commit hook", null);
        }
        running = true;
        try {
            new Run<>(writer, List.copyOf(tasks), onCommit).execute();
        } catch (ParallelExecutionAbortedException abort) {
            aborted = true;
            throw abort;
        } catch (Error error) {
            aborted = true;
            throw error;
        } catch (RuntimeException unexpected) {
            throw abort("executor failure", unexpected);
        } finally {
            running = false;
        }
    }

    private ParallelExecutionAbortedException abort(String message, Throwable cause) {
        aborted = true;
        counters.aborts.increment();
        return new ParallelExecutionAbortedException(message, cause);
    }

    /** A task view was used after its task returned (D3): the attempt aborts, whatever catches the exception. */
    private void latchLateAccess() {
        if (!aborted) {
            aborted = true;
            counters.aborts.increment();
        }
    }

    /** One {@link #run} call. */
    private final class Run<R> {
        private final AppStateWriter writer;
        private final List<? extends ParallelTask<R>> tasks;
        private final CommitHook<R> hook;
        private final int size;
        private final long height;
        /** A slot per task that may be speculated; null for predicted-dependent tasks and runs below min-run. */
        private Slot<R>[] slots;
        private int[] claimOrder = new int[0];
        private final AtomicInteger cursor = new AtomicInteger();
        private volatile boolean stopped;
        private final AtomicInteger activeWorkers = new AtomicInteger();
        private final Object joinLock = new Object();
        private final AtomicReference<Error> fatal = new AtomicReference<>();
        /** Keys of the predicted-dependent tasks, read ahead by the workers once nothing is left to speculate. */
        private final List<byte[]> readAhead = new ArrayList<>();
        private final AtomicInteger readAheadCursor = new AtomicInteger();
        private AppStateReader frozen;

        private Run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks, CommitHook<R> hook) {
            this.writer = writer;
            this.tasks = tasks;
            this.hook = hook;
            this.size = tasks.size();
            this.height = writer.committedHeight();
        }

        void execute() {
            counters.runs.increment();
            counters.tasks.add(size);
            Throwable primary = null;
            try {
                if (size >= minRun) {
                    freezeAndSpeculate();
                }
                for (int index = 0; index < size; index++) {
                    commit(index);
                }
            } catch (Throwable failure) {
                primary = failure;
            }
            stopAndJoin();
            Error workerFatal = fatal.get();
            if (workerFatal != null) {
                if (primary != null && primary != workerFatal) {
                    workerFatal.addSuppressed(primary);
                }
                throw workerFatal;
            }
            Error primaryFatal = ParallelBlockExecution.fatalCause(primary);
            if (primaryFatal != null) {
                throw primaryFatal;
            }
            if (primary instanceof ParallelExecutionAbortedException abort) {
                throw abort;
            }
            if (primary != null) {
                throw abort("executor failure", primary);
            }
            if (aborted) {
                throw new ParallelExecutionAbortedException("a task view was used after its task returned");
            }
        }

        // ------------------------------------------------------------------ freeze

        @SuppressWarnings("unchecked")
        private void freezeAndSpeculate() {
            Optional<AppStateReader> reader;
            try {
                reader = candidate.concurrentReader();
            } catch (RuntimeException failure) {
                throw abort("the candidate could not be frozen", failure);
            }
            if (reader.isEmpty()) {
                return; // every task executes in order
            }
            frozen = reader.get();
            AppStateReader base = new PredictionView(frozen);
            Set<Key> predicted = new HashSet<>();
            Set<Key> queued = new HashSet<>();
            boolean[] dependent = new boolean[size];
            for (int index = 0; index < size; index++) {
                Collection<byte[]> keys = predictedKeys(tasks.get(index), base);
                List<Key> own = new ArrayList<>(keys.size());
                for (byte[] key : keys) {
                    if (key != null && key.length > 0) {
                        own.add(new Key(key.clone()));
                    }
                }
                for (Key key : own) {
                    if (predicted.contains(key)) {
                        dependent[index] = true;
                        break;
                    }
                }
                predicted.addAll(own);
                if (dependent[index]) {
                    for (Key key : own) {
                        if (queued.add(key)) {
                            readAhead.add(key.bytes);
                        }
                    }
                }
            }
            slots = new Slot[size];
            List<Integer> eligible = new ArrayList<>();
            for (int index = 0; index < size; index++) {
                if (!dependent[index]) {
                    slots[index] = new Slot<>();
                    eligible.add(index);
                }
            }
            claimOrder = hooks.claimOrder(List.copyOf(eligible)).stream().mapToInt(Integer::intValue).toArray();
            int started = Math.min(workers, claimOrder.length);
            for (int worker = 0; worker < started && !stopped; worker++) {
                AtomicBoolean released = new AtomicBoolean();
                activeWorkers.incrementAndGet();
                try {
                    pool.execute(() -> speculateLoop(released));
                } catch (RuntimeException rejected) {
                    // No idle worker (or the pool is closing): the calling thread executes the rest in order.
                    release(released);
                    break;
                } catch (Error failure) {
                    release(released);
                    throw failure;
                }
            }
        }

        private Collection<byte[]> predictedKeys(ParallelTask<R> task, AppStateReader base) {
            try {
                Collection<byte[]> keys = task.predictedKeys(base);
                return keys != null ? keys : List.of();
            } catch (Throwable advisory) {
                Error fatalError = ParallelBlockExecution.fatalCause(advisory);
                if (fatalError != null) {
                    throw fatalError;
                }
                return List.of(); // advice only: a failed prediction predicts nothing
            }
        }

        // ------------------------------------------------------------------ speculate (workers)

        private void speculateLoop(AtomicBoolean released) {
            try {
                int position;
                while (!stopped && (position = cursor.getAndIncrement()) < claimOrder.length) {
                    int index = claimOrder[position];
                    Slot<R> slot = slots[index];
                    if (!slot.state.compareAndSet(UNCLAIMED, SPECULATING)) {
                        continue;
                    }
                    try {
                        slot.result = speculate(index);
                    } finally {
                        slot.done.countDown();
                    }
                }
                // Read ahead the keys the in-order tasks will read: the frozen reader warms the backend's read cache.
                // Owned by the run, so stopped and joined on every exit like speculation.
                while (!stopped && (position = readAheadCursor.getAndIncrement()) < readAhead.size()) {
                    frozen.get(readAhead.get(position));
                }
            } catch (Throwable unexpected) {
                Error fatalError = ParallelBlockExecution.fatalCause(unexpected);
                if (fatalError != null) {
                    fatal.compareAndSet(null, fatalError);
                }
                // Anything else ends this worker's read-ahead, which is advisory.
            } finally {
                release(released);
            }
        }

        private Speculation<R> speculate(int index) {
            SpeculativeView view = new SpeculativeView(frozen, support, height, BlockExecutor.this::latchLateAccess);
            TaskOutput<R> output = null;
            Throwable failure = null;
            try {
                hooks.beforeSpeculation(index);
                output = tasks.get(index).execute(view);
                if (output == null) {
                    failure = new NullPointerException("task " + index + " returned no output");
                }
            } catch (Throwable thrown) {
                failure = thrown;
                Error fatalError = ParallelBlockExecution.fatalCause(thrown);
                if (fatalError != null) {
                    fatal.compareAndSet(null, fatalError);
                }
            } finally {
                view.expire();
            }
            hooks.executed(index, true);
            return new Speculation<>(output, failure, view.reads(), view.poisoned(), view.invalid());
        }

        // ------------------------------------------------------------------ commit (calling thread)

        private void commit(int index) {
            TaskOutput<R> output = null;
            Slot<R> slot = slots != null ? slots[index] : null;
            if (slot != null && !slot.state.compareAndSet(UNCLAIMED, COORDINATOR)) {
                Speculation<R> speculation = await(slot, index);
                if (speculation.poisoned()) {
                    throw abort("task " + index + " made a refused read or called stateRoot()", speculation.failure());
                }
                Error fatalError = ParallelBlockExecution.fatalCause(speculation.failure());
                if (fatalError != null) {
                    throw fatalError;
                }
                if (!speculation.invalid() && !anyWrittenSinceFreeze(speculation.reads())) {
                    if (speculation.failure() != null) {
                        // It read exactly what in-order execution would read, so in order it fails the same way.
                        throw abort("task " + index + " failed", speculation.failure());
                    }
                    output = speculation.output();
                    counters.speculativeCommits.increment();
                } else {
                    counters.reexecutions.increment();
                }
            }
            if (output == null) {
                output = executeInOrder(index);
            }
            merge(index, output);
        }

        private Speculation<R> await(Slot<R> slot, int index) {
            try {
                slot.done.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw abort("interrupted while waiting for task " + index, interrupted);
            }
            return slot.result;
        }

        private boolean anyWrittenSinceFreeze(List<byte[]> reads) {
            try {
                for (byte[] key : reads) {
                    if (candidate.writtenSinceFreeze(key)) {
                        return true;
                    }
                }
                return false;
            } catch (RuntimeException failure) {
                throw abort("the candidate could not validate a speculative read", failure);
            }
        }

        private TaskOutput<R> executeInOrder(int index) {
            InOrderView view = new InOrderView(writer, support, height, BlockExecutor.this::latchLateAccess);
            TaskOutput<R> output;
            try {
                output = tasks.get(index).execute(view);
            } catch (Throwable failure) {
                Error fatalError = ParallelBlockExecution.fatalCause(failure);
                if (fatalError != null) {
                    throw fatalError;
                }
                if (view.poisoned()) {
                    throw abort("task " + index + " made a refused read or called stateRoot()", failure);
                }
                throw abort("task " + index + " failed", failure);
            } finally {
                view.expire();
                hooks.executed(index, false);
            }
            counters.inOrderExecutions.increment();
            if (view.poisoned()) {
                throw abort("task " + index + " made a refused read or called stateRoot()", null);
            }
            if (view.readFailed()) {
                // A local store failure the task absorbed is not an outcome: the serial attempt decides (D7).
                throw abort("task " + index + " absorbed a store read failure", null);
            }
            if (output == null) {
                throw abort("task " + index + " returned no output", null);
            }
            return output;
        }

        private void merge(int index, TaskOutput<R> output) {
            HookWriter hookWriter = new HookWriter(writer);
            try {
                hook.committed(index, output.writes(), output.result(), hookWriter);
            } catch (Throwable failure) {
                Error fatalError = ParallelBlockExecution.fatalCause(failure);
                if (fatalError != null) {
                    throw fatalError;
                }
                throw abort("commit hook failed at task " + index, failure);
            }
            if (hookWriter.refused) {
                throw abort("commit hook called stateRoot() during a run at task " + index, null);
            }
            if (aborted) {
                // A task view was used after its task returned (a deferred read); latched, so not catchable away.
                throw new ParallelExecutionAbortedException("a task view was used after its task returned, at task "
                        + index);
            }
        }

        // ------------------------------------------------------------------ exit

        private void release(AtomicBoolean released) {
            if (released.compareAndSet(false, true) && activeWorkers.decrementAndGet() == 0) {
                synchronized (joinLock) {
                    joinLock.notifyAll();
                }
            }
        }

        /** Stops new claims and waits, uninterruptibly, until no worker of this run is running. */
        private void stopAndJoin() {
            stopped = true;
            boolean interrupted = false;
            synchronized (joinLock) {
                while (activeWorkers.get() > 0) {
                    try {
                        joinLock.wait();
                    } catch (InterruptedException interruption) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A task slot: claimed once, by a worker or by the calling thread. */
    private static final class Slot<R> {
        private final AtomicInteger state = new AtomicInteger(UNCLAIMED);
        private final CountDownLatch done = new CountDownLatch(1);
        /** Written by the worker before {@code done} counts down, read after awaiting it. */
        private Speculation<R> result;
    }

    private record Speculation<R>(TaskOutput<R> output, Throwable failure, List<byte[]> reads, boolean poisoned,
                                  boolean invalid) {
    }

    // ---------------------------------------------------------------------- views

    /** Shared refusal rules of both task views (D3 rules 5 and 6, and the latch). */
    private abstract static class LatchingView implements TaskView {
        private final ParallelExecutionSupport support;
        private final long height;
        private final Runnable lateAccess;
        private boolean poisoned;
        /** Set when the task returns: a deferred read through this view would see another path's state. */
        private volatile boolean expired;

        LatchingView(ParallelExecutionSupport support, long height, Runnable lateAccess) {
            this.support = support;
            this.height = height;
            this.lateAccess = lateAccess;
        }

        final void expire() {
            expired = true;
        }

        private void requireLive() {
            if (expired) {
                lateAccess.run();
                throw new IllegalStateException("a task view was used after its task returned (ADR-067 D3)");
            }
        }

        @Override
        public final Optional<byte[]> get(byte[] key) {
            requireLive();
            Objects.requireNonNull(key, "key");
            if (support.commitOnly(key)) {
                poisoned = true;
                throw new IllegalStateException("a parallel task must not read a commit-only key (ADR-067 D3.6)");
            }
            return read(key.clone()).map(byte[]::clone);
        }

        abstract Optional<byte[]> read(byte[] key);

        @Override
        public final byte[] stateRoot() {
            requireLive();
            poisoned = true;
            throw new IllegalStateException("a parallel task must not read the state root (ADR-067 D3.5)");
        }

        @Override
        public final long committedHeight() {
            return height;
        }

        final boolean poisoned() {
            return poisoned;
        }
    }

    /** A worker's view: the frozen reader, recording every key read (absence included). */
    private static final class SpeculativeView extends LatchingView {
        private final AppStateReader frozen;
        private final Set<Key> seen = new HashSet<>();
        private final List<byte[]> reads = new ArrayList<>();
        private boolean invalid;

        SpeculativeView(AppStateReader frozen, ParallelExecutionSupport support, long height, Runnable lateAccess) {
            super(support, height, lateAccess);
            this.frozen = frozen;
        }

        @Override
        Optional<byte[]> read(byte[] key) {
            if (seen.add(new Key(key))) {
                reads.add(key);
            }
            try {
                Optional<byte[]> value = frozen.get(key);
                return value != null ? value : Optional.empty();
            } catch (RuntimeException failure) {
                // The machine may absorb it into its result; in order, the serial rule decides.
                invalid = true;
                throw failure;
            }
        }

        @Override
        public void invalidateSpeculation() {
            invalid = true;
        }

        List<byte[]> reads() {
            return reads;
        }

        boolean invalid() {
            return invalid;
        }
    }

    /** The calling thread's view: the live writer, which holds exactly the serial state before this task. */
    private static final class InOrderView extends LatchingView {
        private final AppStateWriter writer;
        private boolean readFailed;

        InOrderView(AppStateWriter writer, ParallelExecutionSupport support, long height, Runnable lateAccess) {
            super(support, height, lateAccess);
            this.writer = writer;
        }

        @Override
        Optional<byte[]> read(byte[] key) {
            try {
                Optional<byte[]> value = writer.get(key);
                return value != null ? value : Optional.empty();
            } catch (RuntimeException failure) {
                readFailed = true; // latched: the task may absorb it, the attempt may not
                throw failure;
            }
        }

        boolean readFailed() {
            return readFailed;
        }

        @Override
        public void invalidateSpeculation() {
            // In order, the serial rule already applies.
        }
    }

    /** The base reader handed to {@code predictedKeys}: advice only, so refusals simply throw. */
    private final class PredictionView implements AppStateReader {
        private final AppStateReader frozen;

        PredictionView(AppStateReader frozen) {
            this.frozen = frozen;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            if (support.commitOnly(Objects.requireNonNull(key, "key"))) {
                throw new IllegalStateException("a prediction must not read a commit-only key");
            }
            return frozen.get(key);
        }

        @Override
        public byte[] stateRoot() {
            throw new IllegalStateException("a prediction must not read the state root");
        }

        @Override
        public long committedHeight() {
            return frozen.committedHeight();
        }
    }

    /** The writer a hook merges through: the machine's writer, with {@code stateRoot()} refused during a run. */
    private static final class HookWriter implements AppStateWriter {
        private final AppStateWriter delegate;
        private boolean refused;

        HookWriter(AppStateWriter delegate) {
            this.delegate = delegate;
        }

        @Override
        public AppStateCapabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public void put(byte[] key, byte[] value) {
            delegate.put(key, value);
        }

        @Override
        public void delete(byte[] key) {
            delegate.delete(key);
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            return delegate.get(key);
        }

        @Override
        public byte[] stateRoot() {
            refused = true;
            throw new IllegalStateException("stateRoot() is refused inside a parallel run (ADR-067 D4)");
        }

        @Override
        public long committedHeight() {
            return delegate.committedHeight();
        }
    }

    /** A key compared by content. */
    private static final class Key {
        private final byte[] bytes;
        private final int hash;

        Key(byte[] bytes) {
            this.bytes = bytes;
            this.hash = Arrays.hashCode(bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Arrays.equals(bytes, key.bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** Test seams; production uses {@link #NONE}. */
    interface Hooks {
        Hooks NONE = new Hooks() {
        };

        /** The order in which workers claim the eligible task indexes (index order in production). */
        default List<Integer> claimOrder(List<Integer> eligible) {
            return eligible;
        }

        /** Called on a worker just before it executes a task speculatively. */
        default void beforeSpeculation(int index) {
        }

        /** Called after every execution of a task. */
        default void executed(int index, boolean speculative) {
        }
    }
}
