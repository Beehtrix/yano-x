package org.yanoproject.x.framework.api.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.util.List;
import java.util.Objects;

/**
 * A task's output (ADR-067 D2): the writes its {@link CommitHook} merges, in order, and the result the hook receives
 * (receipts, a verdict, anything the hook needs to produce ordered outputs). The result must not be mutated after the
 * task returns it.
 */
public record TaskOutput<R>(List<StateMutation> writes, R result) {

    public TaskOutput {
        writes = List.copyOf(Objects.requireNonNull(writes, "writes"));
    }

    /** An output with no writes. */
    public static <R> TaskOutput<R> of(R result) {
        return new TaskOutput<>(List.of(), result);
    }
}
