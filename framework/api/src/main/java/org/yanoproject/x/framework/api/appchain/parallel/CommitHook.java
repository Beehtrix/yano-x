package org.yanoproject.x.framework.api.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Merges one task's final output, on the thread that applies the block, in block order (ADR-067 D2, D4). The hook is
 * where ordered outputs belong: outcome records, effects, observations, diagnostics. It may read and write
 * commit-only keys. {@code writer.stateRoot()} is refused inside a run and aborts the attempt.
 */
@FunctionalInterface
public interface CommitHook<R> {

    void committed(int index, List<StateMutation> writes, R result, AppStateWriter writer);

    /** A hook that only merges the writes, in key order ({@link #merge}). */
    static <R> CommitHook<R> mergeWrites() {
        return (index, writes, result, writer) -> merge(writes, writer);
    }

    /**
     * The default merge: applies {@code writes} through {@code writer} in unsigned key order; writes to the same key
     * keep their list order, so the last one wins as it would in list order.
     */
    static void merge(List<StateMutation> writes, AppStateWriter writer) {
        Objects.requireNonNull(writer, "writer");
        List<StateMutation> ordered = new ArrayList<>(Objects.requireNonNull(writes, "writes"));
        ordered.sort(Comparator.comparing(StateMutation::key, Arrays::compareUnsigned)); // stable
        for (StateMutation write : ordered) {
            if (write.kind() == StateMutation.Kind.PUT) {
                writer.put(write.key(), write.value());
            } else {
                writer.delete(write.key());
            }
        }
    }
}
