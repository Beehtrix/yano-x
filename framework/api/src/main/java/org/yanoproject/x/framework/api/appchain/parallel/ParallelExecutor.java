package org.yanoproject.x.framework.api.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;

import java.util.List;

/**
 * The block's deterministic parallel executor (ADR-067 D2, D4), handed to a machine that opts in through
 * {@code AppBlockExecutionContext.parallelExecutor()}.
 *
 * <p>{@link #run} executes {@code tasks} <em>as if one after another in list order</em>: the writes it merges and the
 * hook calls it makes are exactly those of executing each task in order against the live state and then calling
 * {@code onCommit} for it. Tasks may run speculatively on other threads against the state as it was when the run
 * started; a speculative result is used only when nothing it read was written since, and otherwise the task is
 * executed again, in order, on the calling thread. Each task executes at most twice.</p>
 *
 * <p>The machine keeps its {@code apply} and splits the block itself: serial segments run as today, and a run of
 * consecutive eligible messages is handed to {@link #run}. A machine must produce the same result with and without
 * the executor (the parity contract the conformance harness checks).</p>
 *
 * <p>Rules for the caller:</p>
 * <ul>
 *     <li>Call it from {@code apply}, on the thread that applies the block, never from a task or a hook.</li>
 *     <li>Pass the writer {@code apply} received (or one that forwards reads and writes to it unchanged); the
 *     machine must hold no buffered writes of its own across the call, since tasks read the block's state
 *     directly.</li>
 *     <li>Tasks follow {@link ParallelTask}'s contract; ordered outputs (outcome records, effects, observations,
 *     diagnostics, dropped-transition logs) belong in the hook.</li>
 * </ul>
 *
 * <p>When a run cannot be completed equal to serial execution (an exception escaping a task or a hook, a refused
 * read, a store failure, an interrupt), it throws {@link ParallelExecutionAbortedException}. The runtime then
 * discards the block's attempt and applies the block again with every parallel step off; the abort is latched, so a
 * machine that catches the exception cannot keep the attempt.</p>
 */
public interface ParallelExecutor {

    /**
     * Executes {@code tasks} as if one after another in list order, and calls {@code onCommit} once per task, in
     * order, with the writes and result of its final execution. A hook merges the writes (and any commit-only writes)
     * through the writer it is given.
     *
     * @throws ParallelExecutionAbortedException when the attempt aborted (D7)
     */
    <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks, CommitHook<R> onCommit);

    /**
     * The node-local number of this block attempt (ADR-067 D13, P1): the same for every callback of the attempt (its
     * effect-result callbacks and {@code apply}) and different from every other attempt on the node. It is in no
     * digest and must never change a machine's outputs.
     */
    long attempt();

    /**
     * Runs {@code action} on the thread that applies the block once the runtime keeps this attempt as the block's
     * result, and never when it discards the attempt: an attempt that aborted and is applied again serially, or the
     * parallel attempt of {@code shadow} mode, which only the serial attempt follows (ADR-067 D13, P1). For node-local
     * diagnostics only: a machine buffers the counters and log events of an attempt and publishes them here, so a
     * discarded attempt is never counted. A kept attempt whose root a member later rechecks serially (D8) is followed
     * by that serial attempt, which runs the height again. Actions run once, in registration order; one that throws is
     * logged and does not stop the others or the block.
     */
    void onAttemptKept(Runnable action);
}
