package org.yanoproject.x.framework.api.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateReader;

import java.util.Collection;
import java.util.List;

/**
 * One message's execution inside a {@link ParallelExecutor} run (ADR-067 D3). A task must:
 *
 * <ol>
 *     <li>read state only through the {@code view} it is given, and through nothing else: no fields, caches or
 *     statics that carry state between messages or blocks;</li>
 *     <li>write nothing: its writes are its {@link TaskOutput}, merged later by its {@link CommitHook} in block
 *     order;</li>
 *     <li>produce no ordered output: no outcome, effect or observation emission, no dropped-transition log and no
 *     diagnostic count. Those belong in the hook, which runs once, for the final execution only;</li>
 *     <li>be deterministic in (message, block, original index, values read);</li>
 *     <li>not call {@code view.stateRoot()};</li>
 *     <li>not read a commit-only key ({@link ParallelExecutionSupport}).</li>
 * </ol>
 *
 * <p>A refused operation (rules 5 and 6) throws, and also latches a flag on this execution that the executor checks
 * before anything else: catching the exception cannot hide the refusal, and the attempt aborts.</p>
 *
 * <p>An ordinary exception the machine treats as an outcome is caught inside the task and becomes its result, as in
 * serial execution. Anything that escapes the task aborts the run.</p>
 */
@FunctionalInterface
public interface ParallelTask<R> {

    /** Executes the task against {@code view}; see the class contract. */
    TaskOutput<R> execute(TaskView view);

    /**
     * Advisory: the keys this task is expected to read, computed from {@code base} (the state when the run started).
     * The executor reads them ahead and sends a task that shares a predicted key with an earlier task of the run
     * straight to in-order execution. A wrong prediction costs time, never correctness. Must be pure, like the task.
     */
    default Collection<byte[]> predictedKeys(AppStateReader base) {
        return List.of();
    }
}
