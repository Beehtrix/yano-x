package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

/**
 * The node's deterministic parallel block executor (ADR-067 M2): its settings, its self-tripping switch, its
 * counters, and the attempt rules the runtime applies around one block.
 *
 * <p>One instance per node, shared by every chain it hosts. With {@code mode = off} (the default) the runtime never
 * calls into this class beyond {@link #enabled()}, and every block runs exactly today's path. Nothing here is in any
 * digest; it changes how a node computes a block's result, never the result (ADR-067 I3).</p>
 *
 * <ul>
 *     <li><b>D7.</b> With {@code mode = on}, a block whose executor attempt fails in any way (other than a JVM-fatal
 *     error) is discarded and applied again on the explicit serial path, which decides.</li>
 *     <li><b>Shadow.</b> With {@code mode = shadow}, the block runs both ways; the serial attempt is the one kept and
 *     voted, and a differing root or verdict is counted.</li>
 *     <li><b>D8.</b> A root mismatch on a result the executor produced is rechecked on the serial path before the
 *     block is rejected; if the serial root matches, the node counts the divergence and trips to {@code threads = 0}
 *     (every later block on the serial path, no executor) until restart.</li>
 * </ul>
 */
public final class ParallelBlockExecution {
    private static final Logger log = LoggerFactory.getLogger(ParallelBlockExecution.class);

    /** A shorter run of eligible messages executes in order (ADR-067 D11). */
    public static final int DEFAULT_MIN_RUN = 64;

    /** {@code mode = off}: today's code paths. */
    public static final ParallelBlockExecution OFF = new ParallelBlockExecution(ParallelExecutionMode.OFF,
            DEFAULT_MIN_RUN);

    private final ParallelExecutionMode mode;
    private final int minRun;
    private final AtomicBoolean tripped = new AtomicBoolean();
    /** Numbers the node's executor attempts ({@code ParallelExecutor.attempt()}); node-local. */
    private final AtomicLong attempts = new AtomicLong();
    private final Counters counters = new Counters();

    private ParallelBlockExecution(ParallelExecutionMode mode, int minRun) {
        this.mode = Objects.requireNonNull(mode, "mode");
        if (minRun < 1) {
            throw new IllegalArgumentException("execution.parallel.min-run must be at least 1: " + minRun);
        }
        this.minRun = minRun;
    }

    /** The node's executor for a configured mode and minimum run length. */
    public static ParallelBlockExecution configured(ParallelExecutionMode mode, int minRun) {
        return mode == ParallelExecutionMode.OFF && minRun == DEFAULT_MIN_RUN
                ? OFF : new ParallelBlockExecution(mode, minRun);
    }

    public ParallelExecutionMode mode() {
        return mode;
    }

    public int minRun() {
        return minRun;
    }

    /** Whether the mode is {@code shadow} or {@code on}; when false the runtime runs today's path only. */
    public boolean enabled() {
        return mode != ParallelExecutionMode.OFF;
    }

    /** Whether a divergence tripped this node to the serial path (D8); stays true until restart. */
    public boolean tripped() {
        return tripped.get();
    }

    /**
     * Whether a block of {@code machine} gets an attempt with the executor: the mode is not off, the node has not
     * tripped, and the machine opted in (D2 conditions 1 and 2; the runtime checks the backend and the pool).
     */
    public boolean engages(AppStateMachine machine) {
        if (!enabled() || tripped()) {
            return false;
        }
        ParallelExecutionSupport support = machine.parallelExecution();
        return support != null && support.parallel();
    }

    /** The executor of one block attempt, bound to its candidate; {@code threads} counts the calling thread. */
    public BlockExecutor executor(CandidateState candidate, ParallelExecutionSupport support, Executor pool,
                                  int threads) {
        return new BlockExecutor(candidate, support, pool, threads, minRun, counters, BlockExecutor.Hooks.NONE,
                attempts.incrementAndGet());
    }

    BlockExecutor executor(CandidateState candidate, ParallelExecutionSupport support, Executor pool, int threads,
                           BlockExecutor.Hooks hooks) {
        return new BlockExecutor(candidate, support, pool, threads, minRun, counters, hooks,
                attempts.incrementAndGet());
    }

    /**
     * The kept attempt of a block, and whether the executor produced it (D8 applies only then). When it did, the caller
     * calls that attempt's {@link BlockExecutor#keep()} (ADR-067 D13, P1).
     */
    public record Attempt<A>(A applied, boolean executor) {
    }

    /**
     * Applies a block under the mode's rules. {@code attempt} applies the block once on a path and returns a
     * closeable result, closing everything it opened when it throws; {@code root} reads a result's state root. Only one
     * attempt is open at a time.
     */
    public <A extends AutoCloseable> Attempt<A> apply(long height, Function<ExecutionPath, A> attempt,
                                                      Function<A, byte[]> root) {
        Objects.requireNonNull(attempt, "attempt");
        Objects.requireNonNull(root, "root");
        return switch (mode) {
            case OFF -> new Attempt<>(attempt.apply(ExecutionPath.DEFAULT), false);
            case ON -> applyOn(height, attempt);
            case SHADOW -> applyShadow(height, attempt, root);
        };
    }

    private <A extends AutoCloseable> Attempt<A> applyOn(long height, Function<ExecutionPath, A> attempt) {
        try {
            return new Attempt<>(attempt.apply(ExecutionPath.EXECUTOR), true);
        } catch (RuntimeException | Error failure) {
            if (jvmFatal(failure)) {
                throw failure;
            }
            counters.serialRetries.increment();
            log.warn("Parallel attempt at height {} failed ({}); applying the block serially", height,
                    failure.getClass().getSimpleName(), failure);
        }
        return new Attempt<>(attempt.apply(ExecutionPath.SERIAL), false);
    }

    private <A extends AutoCloseable> Attempt<A> applyShadow(long height, Function<ExecutionPath, A> attempt,
                                                             Function<A, byte[]> root) {
        counters.shadowBlocks.increment();
        byte[] parallelRoot = null;
        A parallel = null;
        try {
            parallel = attempt.apply(ExecutionPath.EXECUTOR);
            parallelRoot = root.apply(parallel).clone();
        } catch (RuntimeException | Error failure) {
            if (jvmFatal(failure)) {
                throw failure;
            }
            counters.serialRetries.increment();
            log.warn("Shadow parallel attempt at height {} failed ({}); voting the serial result", height,
                    failure.getClass().getSimpleName(), failure);
        } finally {
            if (parallel != null) {
                close(parallel); // before the serial attempt: one open candidate at a time
            }
        }
        A serial;
        try {
            serial = attempt.apply(ExecutionPath.SERIAL);
        } catch (RuntimeException | Error failure) {
            if (parallelRoot != null) {
                shadowMismatch(height, "the parallel attempt applied, the serial attempt failed");
            }
            throw failure;
        }
        if (parallelRoot != null && !Arrays.equals(parallelRoot, root.apply(serial))) {
            shadowMismatch(height, "parallel root " + HexFormat.of().formatHex(parallelRoot) + ", serial root "
                    + HexFormat.of().formatHex(root.apply(serial)));
        }
        return new Attempt<>(serial, false);
    }

    private static void close(AutoCloseable applied) {
        try {
            applied.close();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Failed to close a block attempt", failure);
        }
    }

    private void shadowMismatch(long height, String detail) {
        counters.shadowMismatches.increment();
        log.error("execution.parallel.shadow-mismatch at height {}: {}; the node votes the serial result", height,
                detail);
    }

    /**
     * D8: {@code applied}, produced by the executor, has a root other than {@code expectedRoot}. Closes it and applies
     * the block again on the serial path. Whenever the serial root differs from the executor's, the executor
     * diverged from serial execution: the divergence is counted and the node trips to the serial path, whether or not
     * the serial root matches the block's. Returns the serial result, which the caller judges as before.
     */
    public <A extends AutoCloseable> A recheckSerially(long height, A applied, byte[] expectedRoot,
                                                       Function<ExecutionPath, A> attempt,
                                                       Function<A, byte[]> root) {
        byte[] executorRoot = root.apply(applied).clone();
        close(applied);
        A serial = attempt.apply(ExecutionPath.SERIAL);
        byte[] serialRoot = root.apply(serial);
        if (!Arrays.equals(serialRoot, executorRoot)) {
            recordDivergence(height, Arrays.equals(serialRoot, expectedRoot)
                    ? "the serial root matches the block" : "the serial root differs from the block too");
        }
        return serial;
    }

    /** D8: counts a divergence of the executor from serial execution and trips the node to the serial path. */
    public void recordDivergence(long height, String detail) {
        counters.divergences.increment();
        boolean first = tripped.compareAndSet(false, true);
        log.error("execution.parallel.divergence at height {} ({}); {}", height, detail,
                first ? "this node now applies every block serially (threads=0) until restart"
                        : "already tripped to serial");
    }

    /** JVM-fatal errors propagate and are never retried (ADR-067 D7). */
    public static boolean jvmFatal(Throwable failure) {
        return fatalCause(failure) != null;
    }

    /** The JVM-fatal error in {@code failure}'s cause chain ({@code failure} itself included), or null. */
    @SuppressWarnings("removal")
    public static Error fatalCause(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof VirtualMachineError || cause instanceof ThreadDeath) {
                return (Error) cause;
            }
        }
        return null;
    }

    /** Node-local counters for status and metrics. */
    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("mode", mode.settingValue());
        status.put("minRun", minRun);
        status.put("tripped", tripped());
        status.put("runs", counters.runs.sum());
        status.put("tasks", counters.tasks.sum());
        status.put("speculativeCommits", counters.speculativeCommits.sum());
        status.put("reexecutions", counters.reexecutions.sum());
        status.put("inOrderExecutions", counters.inOrderExecutions.sum());
        status.put("aborts", counters.aborts.sum());
        status.put("serialRetries", counters.serialRetries.sum());
        status.put("shadowBlocks", counters.shadowBlocks.sum());
        status.put("shadowMismatches", counters.shadowMismatches.sum());
        status.put("divergences", counters.divergences.sum());
        return status;
    }

    long count(String name) {
        Object value = status().get(name);
        return value instanceof Long number ? number : -1;
    }

    @Override
    public String toString() {
        return "ParallelBlockExecution[mode=" + mode.settingValue() + ", minRun=" + minRun + ", tripped=" + tripped()
                + "]";
    }

    /** Counters shared by every block attempt of the node. */
    static final class Counters {
        final LongAdder runs = new LongAdder();
        final LongAdder tasks = new LongAdder();
        final LongAdder speculativeCommits = new LongAdder();
        final LongAdder reexecutions = new LongAdder();
        final LongAdder inOrderExecutions = new LongAdder();
        final LongAdder aborts = new LongAdder();
        final LongAdder serialRetries = new LongAdder();
        final LongAdder shadowBlocks = new LongAdder();
        final LongAdder shadowMismatches = new LongAdder();
        final LongAdder divergences = new LongAdder();
    }
}
