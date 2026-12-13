package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The attempt rules around one block: D7 abort to serial, shadow mode, the D8 recheck and trip. */
class ParallelBlockExecutionTest {

    /** One block attempt; at most one is open at a time. */
    private static final class Attempt implements AutoCloseable {
        static final AtomicInteger OPEN = new AtomicInteger();
        final ExecutionPath path;
        final byte[] root;
        boolean closed;

        Attempt(ExecutionPath path, byte[] root) {
            this.path = path;
            this.root = root;
            assertThat(OPEN.incrementAndGet()).as("one open attempt at a time").isEqualTo(1);
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                OPEN.decrementAndGet();
            }
        }
    }

    /** Attempts that return {@code roots[path]}, or throw {@code failures[path]}. */
    private static Function<ExecutionPath, Attempt> attempts(List<ExecutionPath> calls, Map<ExecutionPath, byte[]> roots,
                                                             Map<ExecutionPath, RuntimeException> failures) {
        return path -> {
            calls.add(path);
            if (failures.containsKey(path)) {
                throw failures.get(path);
            }
            return new Attempt(path, roots.get(path));
        };
    }

    private static ParallelBlockExecution node(ParallelExecutionMode mode) {
        return ParallelBlockExecution.configured(mode, 2);
    }

    @Test
    void offRunsTheDefaultPathOnlyAndTheDefaultInstanceIsOff() {
        assertThat(ParallelBlockExecution.OFF.enabled()).isFalse();
        assertThat(ParallelBlockExecution.configured(ParallelExecutionMode.OFF, 64)).isSameAs(
                ParallelBlockExecution.OFF);
        List<ExecutionPath> calls = new ArrayList<>();
        var kept = ParallelBlockExecution.OFF.apply(1, attempts(calls, Map.of(ExecutionPath.DEFAULT, new byte[]{1}),
                Map.of()), attempt -> attempt.root);
        assertThat(calls).containsExactly(ExecutionPath.DEFAULT);
        assertThat(kept.executor()).isFalse();
        kept.applied().close();
    }

    @Test
    void onKeepsTheExecutorResultAndAppliesSeriallyAfterAnyFailure() {
        ParallelBlockExecution node = node(ParallelExecutionMode.ON);
        List<ExecutionPath> calls = new ArrayList<>();
        var kept = node.apply(1, attempts(calls, Map.of(ExecutionPath.EXECUTOR, new byte[]{1}), Map.of()),
                attempt -> attempt.root);
        assertThat(kept.executor()).isTrue();
        assertThat(calls).containsExactly(ExecutionPath.EXECUTOR);
        kept.applied().close();

        calls.clear();
        kept = node.apply(2, attempts(calls, Map.of(ExecutionPath.SERIAL, new byte[]{2}),
                Map.of(ExecutionPath.EXECUTOR, new ParallelExecutionAbortedException("abort"))), attempt -> attempt.root);
        assertThat(calls).containsExactly(ExecutionPath.EXECUTOR, ExecutionPath.SERIAL);
        assertThat(kept.executor()).isFalse();
        assertThat(kept.applied().root).containsExactly(2);
        kept.applied().close();
        assertThat(node.status()).containsEntry("serialRetries", 1L);

        // A deterministic failure in both: the serial attempt's failure is the verdict.
        calls.clear();
        IllegalArgumentException invalid = new IllegalArgumentException("invalid block");
        assertThatThrownBy(() -> node.apply(3, attempts(calls, Map.of(), Map.of(
                ExecutionPath.EXECUTOR, new IllegalStateException("local"), ExecutionPath.SERIAL, invalid)),
                attempt -> attempt.root)).isSameAs(invalid);
    }

    @Test
    void jvmFatalErrorsAreNeverRetried() {
        ParallelBlockExecution node = node(ParallelExecutionMode.ON);
        List<ExecutionPath> calls = new ArrayList<>();
        StackOverflowError fatal = new StackOverflowError();
        Function<ExecutionPath, Attempt> throwing = path -> {
            calls.add(path);
            throw fatal;
        };
        assertThatThrownBy(() -> node.apply(1, throwing, attempt -> attempt.root)).isSameAs(fatal);
        assertThat(calls).containsExactly(ExecutionPath.EXECUTOR);
        RuntimeException wrapped = new RuntimeException("Failed to apply", new OutOfMemoryError());
        calls.clear();
        Function<ExecutionPath, Attempt> wrapping = path -> {
            calls.add(path);
            throw wrapped;
        };
        assertThatThrownBy(() -> node.apply(1, wrapping, attempt -> attempt.root)).isSameAs(wrapped);
        assertThat(calls).containsExactly(ExecutionPath.EXECUTOR);
        assertThat(ParallelBlockExecution.jvmFatal(new AssertionError())).isFalse();

        // Codex follow-up 3: the whole cause chain is searched, and a cycle ends the search.
        OutOfMemoryError deep = new OutOfMemoryError();
        Throwable chain = deep;
        for (int i = 0; i < 200; i++) chain = new RuntimeException("wrapper " + i, chain);
        assertThat(ParallelBlockExecution.fatalCause(chain)).isSameAs(deep);
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);
        assertThat(ParallelBlockExecution.fatalCause(second)).isNull();
    }

    @Test
    void shadowVotesTheSerialResultAndCountsMismatches() {
        ParallelBlockExecution node = node(ParallelExecutionMode.SHADOW);
        List<ExecutionPath> calls = new ArrayList<>();
        var kept = node.apply(1, attempts(calls, Map.of(ExecutionPath.EXECUTOR, new byte[]{1},
                ExecutionPath.SERIAL, new byte[]{1}), Map.of()), attempt -> attempt.root);
        assertThat(calls).containsExactly(ExecutionPath.EXECUTOR, ExecutionPath.SERIAL);
        assertThat(kept.executor()).isFalse();
        assertThat(kept.applied().path).isEqualTo(ExecutionPath.SERIAL);
        kept.applied().close();
        assertThat(node.status()).containsEntry("shadowMismatches", 0L);

        kept = node.apply(2, attempts(calls, Map.of(ExecutionPath.EXECUTOR, new byte[]{1},
                ExecutionPath.SERIAL, new byte[]{9}), Map.of()), attempt -> attempt.root);
        assertThat(kept.applied().root).containsExactly(9);
        kept.applied().close();
        assertThat(node.status()).containsEntry("shadowMismatches", 1L).containsEntry("shadowBlocks", 2L);
        assertThat(node.tripped()).as("shadow counts, it does not trip").isFalse();

        // A parallel failure is a retry, not a mismatch; a parallel success with a serial failure is a mismatch.
        kept = node.apply(3, attempts(calls, Map.of(ExecutionPath.SERIAL, new byte[]{3}),
                Map.of(ExecutionPath.EXECUTOR, new IllegalStateException("local"))), attempt -> attempt.root);
        kept.applied().close();
        assertThat(node.status()).containsEntry("shadowMismatches", 1L).containsEntry("serialRetries", 1L);
        assertThatThrownBy(() -> node.apply(4, attempts(calls, Map.of(ExecutionPath.EXECUTOR, new byte[]{4}),
                Map.of(ExecutionPath.SERIAL, new IllegalArgumentException("invalid"))), attempt -> attempt.root))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(node.status()).containsEntry("shadowMismatches", 2L);
        assertThat(Attempt.OPEN).hasValue(0);
    }

    @Test
    void aSerialRecheckThatMatchesTripsTheNode() {
        ParallelBlockExecution node = node(ParallelExecutionMode.ON);
        Attempt parallel = new Attempt(ExecutionPath.EXECUTOR, new byte[]{1});
        List<ExecutionPath> calls = new ArrayList<>();
        Attempt serial = node.recheckSerially(5, parallel, new byte[]{7},
                attempts(calls, Map.of(ExecutionPath.SERIAL, new byte[]{7}), Map.of()), attempt -> attempt.root);
        assertThat(parallel.closed).isTrue();
        assertThat(calls).containsExactly(ExecutionPath.SERIAL);
        assertThat(serial.root).containsExactly(7);
        serial.close();
        assertThat(node.tripped()).isTrue();
        assertThat(node.status()).containsEntry("divergences", 1L).containsEntry("tripped", true);

        MachineOptingIn machine = new MachineOptingIn();
        assertThat(node.engages(machine)).as("a tripped node never engages").isFalse();

        // Fable finding 5: the executor differs from serial execution even when the block is rejected anyway.
        ParallelBlockExecution other = node(ParallelExecutionMode.ON);
        Attempt wrong = new Attempt(ExecutionPath.EXECUTOR, new byte[]{1});
        Attempt alsoWrong = other.recheckSerially(5, wrong, new byte[]{7},
                attempts(new ArrayList<>(), Map.of(ExecutionPath.SERIAL, new byte[]{8}), Map.of()),
                attempt -> attempt.root);
        alsoWrong.close();
        assertThat(other.tripped()).as("serial 8 differs from the executor's 1").isTrue();

        // An executor that agrees with serial execution on a block both reject is no divergence.
        ParallelBlockExecution agreeing = node(ParallelExecutionMode.ON);
        Attempt invalid = new Attempt(ExecutionPath.EXECUTOR, new byte[]{8});
        agreeing.recheckSerially(5, invalid, new byte[]{7},
                attempts(new ArrayList<>(), Map.of(ExecutionPath.SERIAL, new byte[]{8}), Map.of()),
                attempt -> attempt.root).close();
        assertThat(agreeing.tripped()).isFalse();
    }

    @Test
    void onlyAMachineThatOptsInEngages() {
        ParallelBlockExecution node = node(ParallelExecutionMode.ON);
        assertThat(node.engages(new MachineOptingIn())).isTrue();
        AppStateMachine serial = new MachineOptingIn() {
            @Override
            public ParallelExecutionSupport parallelExecution() {
                return ParallelExecutionSupport.SERIAL;
            }
        };
        assertThat(node.engages(serial)).isFalse();
        assertThat(ParallelBlockExecution.OFF.engages(new MachineOptingIn())).isFalse();
    }

    @Test
    void modeAndMinRunParse() {
        assertThat(ParallelExecutionMode.parse(null)).isEqualTo(ParallelExecutionMode.OFF);
        assertThat(ParallelExecutionMode.parse(" Shadow ")).isEqualTo(ParallelExecutionMode.SHADOW);
        assertThat(ParallelExecutionMode.parse("on")).isEqualTo(ParallelExecutionMode.ON);
        assertThatThrownBy(() -> ParallelExecutionMode.parse("fast")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParallelBlockExecution.configured(ParallelExecutionMode.ON, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static class MachineOptingIn implements AppStateMachine {
        @Override
        public String id() {
            return "opting-in";
        }

        @Override
        public ParallelExecutionSupport parallelExecution() {
            return ParallelExecutionSupport.optimistic();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }
}
