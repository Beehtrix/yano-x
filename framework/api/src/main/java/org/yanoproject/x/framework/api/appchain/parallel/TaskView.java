package org.yanoproject.x.framework.api.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateReader;

/**
 * The state a {@link ParallelTask} reads (ADR-067 D3). Every value is a copy. {@link #stateRoot()} and reads of
 * commit-only keys are refused: they throw and latch a flag that aborts the attempt, however the task handles the
 * exception. {@link #committedHeight()} is the block candidate's base height on every path.
 */
public interface TaskView extends AppStateReader {

    /**
     * Marks this execution's result as one the executor must not use speculatively (ADR-067 D4): the task absorbed
     * a failure into its result (for example a verifier exception the authorization layer turns into a rejection)
     * that in-order execution might not see. The executor then executes the task again, in order, where the serial
     * rule applies. On an in-order execution it does nothing.
     */
    void invalidateSpeculation();
}
