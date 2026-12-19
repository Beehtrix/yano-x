package org.yanoproject.x.framework.runtime.appchain.parallel;

/** How one attempt at a block runs (ADR-067 D7, D8). */
public enum ExecutionPath {
    /** Today's path at the node's {@code execution.parallel.threads}: no executor. Used whenever the mode is off. */
    DEFAULT,
    /** The explicit serial path ({@code threads = 0}): per-key flush, no read-ahead, no executor. */
    SERIAL,
    /** The node's {@code threads}, with the block's executor bound for a machine that opts in. */
    EXECUTOR
}
