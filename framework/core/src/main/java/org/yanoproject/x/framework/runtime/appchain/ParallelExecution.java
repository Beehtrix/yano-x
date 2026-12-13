package org.yanoproject.x.framework.runtime.appchain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The node's one bounded pool for deterministic parallel block work (ADR-067 D11). Today it serves the parallel MPF
 * flush (D14) of every app chain the node hosts.
 *
 * <p>{@code threads} counts the calling thread: the pool has {@code threads - 1} daemon workers, and the calling
 * thread works on the same step while it waits. A task offered when no worker is idle is rejected with
 * {@link RejectedExecutionException}, so the caller keeps that work and a busy node never queues more. With
 * {@code threads = 0} nothing changes: the flush runs the per-key loop. With {@code threads = 1} the new code path runs
 * on the calling thread alone.</p>
 *
 * <p>The setting is node-local. It is in no digest, and the state root does not depend on it.</p>
 */
public final class ParallelExecution implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ParallelExecution.class);
    private static final AtomicInteger POOL_IDS = new AtomicInteger();
    private static final long WORKER_KEEP_ALIVE_SECONDS = 60;

    /** Today's serial code paths ({@code threads = 0}). */
    public static final ParallelExecution SERIAL = new ParallelExecution(0);

    private final int threads;
    /** Tests only: the executor every parallel step uses instead of the pool. */
    private final Executor executorOverride;
    private final int poolId = POOL_IDS.incrementAndGet();
    private final AtomicLong workerTasks = new AtomicLong();
    private final AtomicLong callerTasks = new AtomicLong();
    private final AtomicLong rejectedTasks = new AtomicLong();
    private ThreadPoolExecutor workers;
    private boolean closed;

    ParallelExecution(int threads) {
        this(threads, null);
    }

    /** Tests only: {@code threads} with every parallel step handed to {@code executor} instead of the pool. */
    ParallelExecution(int threads, Executor executor) {
        if (threads < 0) {
            throw new IllegalArgumentException("parallel execution threads must not be negative: " + threads);
        }
        this.threads = threads;
        this.executorOverride = executor;
    }

    /**
     * The node's pool for a configured thread count: {@code 0} is serial; above that, at most the number of available
     * processors.
     */
    public static ParallelExecution configured(int configuredThreads) {
        int threads = effectiveThreads(configuredThreads, Runtime.getRuntime().availableProcessors());
        return threads == 0 ? SERIAL : new ParallelExecution(threads);
    }

    static int effectiveThreads(int configuredThreads, int processors) {
        if (configuredThreads < 0) {
            throw new IllegalArgumentException(
                    "parallel execution threads must not be negative: " + configuredThreads);
        }
        return configuredThreads == 0 ? 0 : Math.min(configuredThreads, Math.max(1, processors));
    }

    /** Threads per parallel step, the calling thread included; {@code 0} means serial. */
    public int threads() {
        return threads;
    }

    /** Whether the parallel code paths run ({@code threads > 0}). */
    public boolean enabled() {
        return threads > 0;
    }

    /**
     * Runs a task on an idle worker, and rejects it with {@link RejectedExecutionException} when none is idle. With
     * {@code threads = 1}, and after {@link #close()}, it runs the task on the calling thread.
     */
    Executor executor() {
        if (executorOverride != null) {
            return executorOverride;
        }
        if (threads <= 1) {
            return this::runOnCaller;
        }
        ThreadPoolExecutor pool = workers();
        return pool == null ? this::runOnCaller : pool::execute;
    }

    private synchronized ThreadPoolExecutor workers() {
        if (closed) {
            return null;
        }
        if (workers == null) {
            int size = threads - 1;
            ThreadPoolExecutor pool = new ThreadPoolExecutor(size, size, WORKER_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), threadFactory(), (task, executor) -> {
                        rejectedTasks.incrementAndGet();
                        throw new RejectedExecutionException("no idle parallel-execution worker");
                    }) {
                @Override
                protected void beforeExecute(Thread thread, Runnable task) {
                    workerTasks.incrementAndGet();
                }
            };
            pool.allowCoreThreadTimeOut(true);
            workers = pool;
            log.info("App-chain parallel execution pool {} started: {} threads ({} workers and the caller)",
                    poolId, threads, size);
        }
        return workers;
    }

    private void runOnCaller(Runnable task) {
        callerTasks.incrementAndGet();
        task.run();
    }

    /**
     * Workers are created lazily, sometimes from inside a plugin's callback (a plugin machine's {@code apply}), so they
     * must not inherit that thread's context class loader or inheritable thread locals: each worker starts with the
     * host's class loader and none of the creating thread's inheritable values. A plugin task enters its own loader
     * through its facade, which restores the worker's host loader afterwards.
     */
    private ThreadFactory threadFactory() {
        AtomicInteger next = new AtomicInteger();
        ClassLoader host = ParallelExecution.class.getClassLoader();
        return task -> {
            Thread thread = new Thread(null, task, "appchain-parallel-" + poolId + "-" + next.incrementAndGet(), 0,
                    false);
            thread.setContextClassLoader(host);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Tasks run by a pool worker so far. */
    long workerTasks() {
        return workerTasks.get();
    }

    /** Tasks run on the submitting thread so far ({@code threads = 1}, or after close). */
    long callerTasks() {
        return callerTasks.get();
    }

    /** Tasks rejected because no worker was idle; the submitting thread kept that work. */
    long rejectedTasks() {
        return rejectedTasks.get();
    }

    /** Stops the workers. Later tasks run on the calling thread. Repeated close is a no-op. */
    @Override
    public void close() {
        ThreadPoolExecutor pool;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            pool = workers;
            workers = null;
        }
        if (pool != null) {
            pool.shutdown();
        }
    }

    @Override
    public String toString() {
        return "ParallelExecution[threads=" + threads + "]";
    }
}
