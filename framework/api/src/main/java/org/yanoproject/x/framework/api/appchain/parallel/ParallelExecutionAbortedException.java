package org.yanoproject.x.framework.api.appchain.parallel;

/**
 * The executor's attempt at a block was abandoned (ADR-067 D7): a task or hook failed, a refused operation was
 * latched, a store read failed, or the run was interrupted. It says nothing about the block's validity: the runtime
 * discards the attempt and applies the block again with every parallel step off, and that serial attempt decides.
 * The abort is latched on the attempt, so catching this exception does not let a machine keep the attempt.
 */
public final class ParallelExecutionAbortedException extends RuntimeException {

    public ParallelExecutionAbortedException(String message) {
        super(message);
    }

    public ParallelExecutionAbortedException(String message, Throwable cause) {
        super(message, cause);
    }
}
