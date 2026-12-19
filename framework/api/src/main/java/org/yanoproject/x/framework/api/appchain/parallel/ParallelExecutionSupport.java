package org.yanoproject.x.framework.api.appchain.parallel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Whether a state machine's {@code apply} may use the block's {@link ParallelExecutor} (ADR-067 D2), and which keys
 * are commit-only (D3.6). A machine declares it through {@code AppStateMachine.parallelExecution()}; the default,
 * {@link #SERIAL}, keeps the machine on today's serial path.
 *
 * <p>A <b>commit-only key</b> is one that only {@link CommitHook}s read and write. A task that reads one is refused
 * (D3.6), and the refusal aborts the executor's attempt. A commit-only key's value may affect only its hook's own
 * merge (its own writes, or dropping the message whole as the serial driver would), never a task's computed writes or
 * result. Keys are declared by prefix.</p>
 *
 * <p>The declaration is node-local behavior, not consensus: it is in no manifest or digest (ADR-067 D2, I3).</p>
 */
public final class ParallelExecutionSupport {
    /** Serial only: {@code apply} never receives an executor. */
    public static final ParallelExecutionSupport SERIAL = new ParallelExecutionSupport(false, List.of());

    private final boolean parallel;
    private final List<byte[]> commitOnlyPrefixes;

    private ParallelExecutionSupport(boolean parallel, List<byte[]> commitOnlyPrefixes) {
        this.parallel = parallel;
        this.commitOnlyPrefixes = commitOnlyPrefixes;
    }

    /** Opts in to the executor with no commit-only keys. */
    public static ParallelExecutionSupport optimistic() {
        return new ParallelExecutionSupport(true, List.of());
    }

    /**
     * Opts in to the executor; every key that starts with one of {@code commitOnlyKeyPrefixes} is commit-only.
     *
     * @throws IllegalArgumentException when a prefix is empty
     */
    public static ParallelExecutionSupport optimistic(Collection<byte[]> commitOnlyKeyPrefixes) {
        List<byte[]> prefixes = new ArrayList<>();
        for (byte[] prefix : Objects.requireNonNull(commitOnlyKeyPrefixes, "commitOnlyKeyPrefixes")) {
            if (Objects.requireNonNull(prefix, "commit-only key prefix").length == 0) {
                throw new IllegalArgumentException("a commit-only key prefix must not be empty");
            }
            prefixes.add(prefix.clone());
        }
        return new ParallelExecutionSupport(true, List.copyOf(prefixes));
    }

    /** Whether the machine opted in to the executor. */
    public boolean parallel() {
        return parallel;
    }

    /** Whether {@code key} is commit-only: only commit hooks may read or write it. */
    public boolean commitOnly(byte[] key) {
        Objects.requireNonNull(key, "key");
        for (byte[] prefix : commitOnlyPrefixes) {
            if (key.length >= prefix.length && Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length)) {
                return true;
            }
        }
        return false;
    }

    /** The declared commit-only key prefixes, copied. */
    public List<byte[]> commitOnlyKeyPrefixes() {
        return commitOnlyPrefixes.stream().map(byte[]::clone).toList();
    }

    @Override
    public String toString() {
        return parallel ? "ParallelExecutionSupport[optimistic, " + commitOnlyPrefixes.size() + " commit-only prefixes]"
                : "ParallelExecutionSupport[serial]";
    }
}
