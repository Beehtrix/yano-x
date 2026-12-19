package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * V3 (ADR-067 §11) at the executor: store failures, pool rejection, interrupts, aborts mid-commit and JVM-fatal
 * errors. The verdict and, when the run completes, the outputs equal serial execution; no worker is left running
 * after any exit.
 */
@Timeout(60)
class BlockExecutorFaultTest {
    private static final ParallelExecutionSupport SUPPORT = ParallelExecutionSupport.optimistic(
            List.of(SyntheticRun.COMMIT_ONLY_PREFIX.getBytes(StandardCharsets.UTF_8)));

    /** Pools of this test only, so a failing test cannot leave a blocked worker to the next one. */
    private final List<java.util.concurrent.ExecutorService> pools = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void shutDownPools() {
        pools.forEach(java.util.concurrent.ExecutorService::shutdownNow);
    }

    /** {@code threads - 1} workers with a queue: a task is never rejected, only delayed. */
    private Executor pool(int threads) {
        if (threads <= 1) {
            return Runnable::run;
        }
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(threads - 1,
                threads - 1, 30, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        pool.prestartAllCoreThreads();
        pools.add(pool);
        return pool;
    }

    private static byte[] key(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static BlockExecutor executor(MapCandidate candidate, Executor pool, int threads, int minRun,
                                          BlockExecutor.Hooks hooks) {
        return ParallelBlockExecution.configured(ParallelExecutionMode.ON, minRun)
                .executor(candidate, SUPPORT, pool, threads, hooks);
    }

    private static MapCandidate candidate(int keys) {
        java.util.LinkedHashMap<String, byte[]> base = new java.util.LinkedHashMap<>();
        for (int k = 0; k < keys; k++) {
            base.put("k/" + k, new byte[]{(byte) k});
        }
        return new MapCandidate(base);
    }

    /** A task that reads {@code read}, absorbs any read failure into a "dropped" result, and copies the value. */
    private record CopyTask(String read, String write, Function<TaskView, String> extra)
            implements ParallelTask<String> {
        @Override
        public TaskOutput<String> execute(TaskView view) {
            byte[] value;
            try {
                value = view.get(key(read)).orElse(new byte[0]);
            } catch (RuntimeException failure) {
                return TaskOutput.of("dropped"); // like a machine that drops a failed message
            }
            String note = extra != null ? extra.apply(view) : "";
            return new TaskOutput<>(List.of(StateMutation.put(key(write), value)), "ok:" + Arrays.toString(value)
                    + note);
        }

        @Override
        public Collection<byte[]> predictedKeys(AppStateReader base) {
            return List.of(key(read));
        }
    }

    private static List<String> serialResults(MapCandidate candidate, List<? extends ParallelTask<String>> tasks,
                                              CommitHook<String> hook) {
        List<String> results = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            TaskOutput<String> output = tasks.get(i).execute(new PlainView(candidate));
            results.add(output.result());
            hook.committed(i, output.writes(), output.result(), candidate);
        }
        return results;
    }

    private record PlainView(AppStateWriter state) implements TaskView {
        @Override public java.util.Optional<byte[]> get(byte[] key) { return state.get(key); }
        @Override public byte[] stateRoot() { throw new IllegalStateException(); }
        @Override public void invalidateSpeculation() { }
    }

    private static CommitHook<String> recording(List<String> results) {
        return (index, writes, result, writer) -> {
            results.add(result);
            CommitHook.merge(writes, writer);
        };
    }

    private static List<CopyTask> copies(int size) {
        List<CopyTask> tasks = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            tasks.add(new CopyTask("k/" + i, "w/" + i, null));
        }
        return tasks;
    }

    /** A task that waits until task {@code index} has been executed speculatively, then does nothing. */
    private static ParallelTask<String> gate(CountDownLatch speculated) {
        return view -> {
            awaitQuietly(speculated);
            return TaskOutput.of("gate");
        };
    }

    /** Workers claim {@code first} before anything else; counts speculative executions of {@code watched}. */
    private static BlockExecutor.Hooks speculateFirst(int first, CountDownLatch speculated,
                                                      AtomicIntegerArray executions) {
        return new BlockExecutor.Hooks() {
            @Override
            public List<Integer> claimOrder(List<Integer> eligible) {
                List<Integer> order = new ArrayList<>(eligible);
                order.remove(Integer.valueOf(first));
                order.addFirst(first);
                return order;
            }

            @Override
            public void executed(int index, boolean spec) {
                executions.incrementAndGet(index);
                if (spec && index == first) speculated.countDown();
            }
        };
    }

    @Test
    void aSpeculativeStoreFailureTheTaskAbsorbsIsExecutedAgainInOrder() {
        MapCandidate candidate = candidate(8);
        candidate.failFrozenRead = k -> new String(k, StandardCharsets.UTF_8).equals("k/3");
        CountDownLatch speculated = new CountDownLatch(1);
        AtomicIntegerArray executions = new AtomicIntegerArray(4);
        List<ParallelTask<String>> tasks = List.of(gate(speculated), new CopyTask("k/1", "w/1", null),
                new CopyTask("k/2", "w/2", null), new CopyTask("k/3", "w/3", null));
        List<String> results = new ArrayList<>();
        executor(candidate, pool(3), 3, 1, speculateFirst(3, speculated, executions))
                .run(candidate, tasks, recording(results));
        // Speculation absorbed the injected failure ("dropped"); in order the read succeeds, as in serial execution.
        assertThat(executions.get(3)).isEqualTo(2);
        assertThat(results).containsExactly("gate", "ok:[1]", "ok:[2]", "ok:[3]");
    }

    @Test
    void anInOrderStoreFailureAborts() {
        MapCandidate candidate = candidate(4);
        candidate.failLiveRead = k -> new String(k, StandardCharsets.UTF_8).equals("k/2");
        List<ParallelTask<String>> tasks = new ArrayList<>(copies(4));
        tasks.set(2, view -> TaskOutput.of(Arrays.toString(view.get(key("k/2")).orElseThrow())));
        BlockExecutor executor = executor(candidate, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE);
        assertThat(catchThrowable(() -> executor.run(candidate, tasks, recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasMessageContaining("task 2 failed");
        assertThat(executor.aborted()).isTrue();
    }

    @Test
    void freezeAndValidationFailuresAbortAndAMissingReaderRunsInOrder() {
        MapCandidate failing = candidate(4);
        failing.failFreeze = true;
        assertThat(catchThrowable(() -> executor(failing, Runnable::run, 2, 1, BlockExecutor.Hooks.NONE)
                .run(failing, copies(4), recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasMessageContaining("frozen");

        MapCandidate invalidating = candidate(4);
        invalidating.failValidation = true;
        // An inline pool runs the worker at submission, so every task has a speculative result to validate: with a
        // real pool the applying thread may claim every task before a worker starts, and then nothing is validated.
        assertThat(catchThrowable(() -> executor(invalidating, Runnable::run, 3, 1,
                BlockExecutor.Hooks.NONE).run(invalidating, copies(4), recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasMessageContaining("validate");

        MapCandidate noReader = candidate(4);
        noReader.noReader = true;
        List<String> results = new ArrayList<>();
        AtomicInteger speculations = new AtomicInteger();
        executor(noReader, pool(3), 3, 1, new BlockExecutor.Hooks() {
            @Override
            public void executed(int index, boolean spec) {
                if (spec) speculations.incrementAndGet();
            }
        }).run(noReader, copies(4), recording(results));
        assertThat(speculations).hasValue(0);
        assertThat(results).isEqualTo(serialResults(candidate(4), copies(4), recording(new ArrayList<>())));
    }

    @Test
    void aPoolThatRejectsOrRunsInlineGivesTheSerialResult() {
        Executor rejecting = task -> {
            throw new RejectedExecutionException("no idle worker");
        };
        for (Executor pool : List.<Executor>of(rejecting, Runnable::run)) {
            MapCandidate candidate = candidate(10);
            List<String> results = new ArrayList<>();
            executor(candidate, pool, 6, 1, BlockExecutor.Hooks.NONE).run(candidate, copies(10), recording(results));
            assertThat(results).isEqualTo(serialResults(candidate(10), copies(10), recording(new ArrayList<>())));
            assertThat(SyntheticRun.snapshot(candidate)).isEqualTo(SyntheticRun.snapshot(serialState(10)));
        }
    }

    private static MapCandidate serialState(int size) {
        MapCandidate state = candidate(size);
        serialResults(state, copies(size), recording(new ArrayList<>()));
        return state;
    }

    @Test
    void anInterruptWhileWaitingAbortsAndStillJoinsTheWorker() throws Exception {
        MapCandidate candidate = candidate(2);
        CountDownLatch speculating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean workerDone = new AtomicBoolean();
        Thread[] coordinator = new Thread[1];
        List<ParallelTask<String>> tasks = List.of(
                view -> {
                    awaitQuietly(speculating); // in order on the calling thread, once task 1 is speculating
                    return TaskOutput.of("zero");
                },
                view -> {
                    speculating.countDown();
                    awaitQuietly(release);
                    workerDone.set(true);
                    return TaskOutput.of("one");
                });
        BlockExecutor.Hooks hooks = new BlockExecutor.Hooks() {
            @Override
            public List<Integer> claimOrder(List<Integer> eligible) {
                return List.of(1, 0);
            }
        };
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interruptedAfter = new AtomicBoolean();
        AtomicBoolean workerDoneAtExit = new AtomicBoolean();
        Thread runner = new Thread(() -> {
            coordinator[0] = Thread.currentThread();
            BlockExecutor executor = executor(candidate, pool(2), 2, 1, hooks);
            try {
                executor.run(candidate, tasks, recording(new ArrayList<>()));
            } catch (Throwable failure) {
                thrown.set(failure);
            }
            workerDoneAtExit.set(workerDone.get());
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });
        runner.start();
        assertThat(speculating.await(10, TimeUnit.SECONDS)).isTrue();
        // Task 0 is done once the calling thread waits for task 1's speculation.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (runner.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        runner.interrupt();
        Thread.sleep(100);
        assertThat(runner.isAlive()).as("the run waits for its worker").isTrue();
        release.countDown();
        runner.join(10_000);
        assertThat(thrown.get()).isInstanceOf(ParallelExecutionAbortedException.class)
                .hasMessageContaining("interrupted");
        assertThat(workerDoneAtExit).as("the worker finished before the run returned").isTrue();
        assertThat(interruptedAfter).as("the interrupt is kept").isTrue();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test
    void anAbortMidCommitLeavesNoWorkerRunning() {
        for (int threads : new int[]{2, 8, 16}) {
            SyntheticRun run = BlockExecutorPropertyTest.fixed(40, 3, SyntheticRun.Behavior.HOOK_THROWS);
            MapCandidate candidate = new MapCandidate(run.base);
            BlockExecutor.Hooks slow = new BlockExecutor.Hooks() {
                @Override
                public void beforeSpeculation(int index) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
                }
            };
            Throwable thrown = catchThrowable(() -> executor(candidate,
                    pool(threads), threads, 1, slow)
                    .run(candidate, run.tasks(), run.hook(new ArrayList<>())));
            assertThat(run.activeTasks).as("tasks running after exit").hasValue(0);
            candidate.runFinished.set(true);
            assertThat(thrown).isInstanceOf(ParallelExecutionAbortedException.class)
                    .hasMessageContaining("commit hook failed at task 3");
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
            assertThat(candidate.lateReads).as("frozen reads after exit").hasValue(0);
        }
    }

    @Test
    void jvmFatalErrorsPropagateAsTheyAreAndOtherErrorsAbort() {
        for (boolean speculative : new boolean[]{true, false}) {
            MapCandidate candidate = candidate(3);
            List<ParallelTask<String>> tasks = new ArrayList<>(copies(3));
            tasks.set(1, view -> {
                throw new TestFatalError();
            });
            int threads = speculative ? 3 : 1;
            Throwable thrown = catchThrowable(() -> executor(candidate, pool(threads),
                    threads, 1, BlockExecutor.Hooks.NONE).run(candidate, tasks, recording(new ArrayList<>())));
            assertThat(thrown).as("speculative " + speculative).isInstanceOf(TestFatalError.class);
        }
        MapCandidate candidate = candidate(3);
        List<ParallelTask<String>> tasks = new ArrayList<>(copies(3));
        tasks.set(2, view -> {
            throw new AssertionError("not fatal");
        });
        assertThat(catchThrowable(() -> executor(candidate, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE)
                .run(candidate, tasks, recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasCauseInstanceOf(AssertionError.class);
    }

    @Test
    void aHookThatCallsStateRootAbortsEvenIfItCatchesTheRefusal() {
        MapCandidate candidate = candidate(3);
        CommitHook<String> hook = (index, writes, result, writer) -> {
            if (index == 1) {
                try {
                    writer.stateRoot();
                } catch (RuntimeException swallowed) {
                    // refused, and latched
                }
            }
            CommitHook.merge(writes, writer);
        };
        BlockExecutor executor = executor(candidate, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE);
        assertThat(catchThrowable(() -> executor.run(candidate, copies(3), hook)))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasMessageContaining("stateRoot()");
    }

    @Test
    void runIsConfinedToTheApplyingThreadAndNotReentrantAndAnAbortIsLatched() throws Exception {
        MapCandidate candidate = candidate(3);
        BlockExecutor executor = executor(candidate, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE);
        AtomicReference<Throwable> offThread = new AtomicReference<>();
        Thread other = new Thread(() -> offThread.set(catchThrowable(
                () -> executor.run(candidate, copies(1), recording(new ArrayList<>())))));
        other.start();
        other.join();
        assertThat(offThread.get()).isInstanceOf(ParallelExecutionAbortedException.class);
        assertThat(executor.aborted()).isTrue();
        assertThat(catchThrowable(() -> executor.run(candidate, copies(1), recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class).hasMessageContaining("earlier run");

        MapCandidate nested = candidate(3);
        BlockExecutor outer = executor(nested, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE);
        CommitHook<String> reentering = (index, writes, result, writer) ->
                outer.run(writer, copies(1), recording(new ArrayList<>()));
        assertThat(catchThrowable(() -> outer.run(nested, copies(2), reentering)))
                .isInstanceOf(ParallelExecutionAbortedException.class);
        assertThat(outer.aborted()).isTrue();
    }

    /** ADR-067 D13 P1: the attempt-kept signal runs once, in order, past a failing action, never for an abort. */
    @Test
    void aKeptAttemptRunsItsActionsOnceAndAnAbortedOneNever() {
        ParallelBlockExecution node = ParallelBlockExecution.configured(ParallelExecutionMode.ON, 1);
        MapCandidate state = candidate(3);
        BlockExecutor kept = node.executor(state, SUPPORT, Runnable::run, 1);
        BlockExecutor other = node.executor(candidate(3), SUPPORT, Runnable::run, 1);
        assertThat(kept.attempt()).isPositive().isNotEqualTo(other.attempt());
        List<String> ran = new ArrayList<>();
        kept.onAttemptKept(() -> ran.add("first"));
        kept.onAttemptKept(() -> {
            throw new IllegalStateException("a diagnostics action fails");
        });
        kept.onAttemptKept(() -> {
            throw new AssertionError("an ordinary error in a diagnostics action");
        });
        // A checked exception (a Kotlin plugin can throw one) and an exception whose toString() throws as it is logged.
        kept.onAttemptKept(() -> sneakyThrow(new java.io.IOException("checked")));
        kept.onAttemptKept(() -> {
            throw new IllegalStateException() {
                @Override
                public String toString() {
                    throw new IllegalArgumentException("toString fails");
                }

                @Override
                public String getMessage() {
                    throw new IllegalArgumentException("getMessage fails");
                }
            };
        });
        kept.onAttemptKept(() -> ran.add("third"));
        kept.run(state, copies(2), recording(new ArrayList<>()));
        kept.keep();
        kept.keep();
        assertThat(ran).containsExactly("first", "third");
        assertThatThrownBy(() -> kept.onAttemptKept(() -> { })).isInstanceOf(IllegalStateException.class);

        MapCandidate failing = candidate(3);
        failing.failLiveRead = key -> true;
        BlockExecutor aborted = node.executor(failing, SUPPORT, Runnable::run, 1);
        aborted.onAttemptKept(() -> ran.add("aborted"));
        assertThat(catchThrowable(() -> aborted.run(failing, copies(2), recording(new ArrayList<>()))))
                .isInstanceOf(ParallelExecutionAbortedException.class);
        aborted.keep();
        assertThat(ran).doesNotContain("aborted");

        // A JVM-fatal error propagates at once (the runtime then closes the prepared result).
        MapCandidate fatalState = candidate(3);
        BlockExecutor fatal = node.executor(fatalState, SUPPORT, Runnable::run, 1);
        fatal.onAttemptKept(() -> {
            throw new TestFatalError();
        });
        fatal.onAttemptKept(() -> ran.add("after fatal"));
        fatal.run(fatalState, copies(2), recording(new ArrayList<>()));
        assertThat(catchThrowable(fatal::keep)).isInstanceOf(TestFatalError.class);
        assertThat(ran).doesNotContain("after fatal");
    }

    @Test
    void aRunBelowMinRunExecutesInOrderWithoutFreezing() {
        MapCandidate candidate = candidate(5);
        List<String> results = new ArrayList<>();
        executor(candidate, pool(4), 4, 6, BlockExecutor.Hooks.NONE)
                .run(candidate, copies(5), recording(results));
        assertThat(candidate.freezes).hasValue(0);
        assertThat(results).isEqualTo(serialResults(candidate(5), copies(5), recording(new ArrayList<>())));
    }

    @Test
    void aPredictedDependentTaskIsNeverSpeculated() {
        MapCandidate candidate = candidate(4);
        List<CopyTask> tasks = List.of(new CopyTask("k/0", "k/1", null), new CopyTask("k/0", "w/1", null),
                new CopyTask("k/2", "w/2", null));
        AtomicIntegerArray speculative = new AtomicIntegerArray(3);
        executor(candidate, pool(4), 4, 1, new BlockExecutor.Hooks() {
            @Override
            public void executed(int index, boolean spec) {
                if (spec) speculative.incrementAndGet(index);
            }
        }).run(candidate, tasks, recording(new ArrayList<>()));
        assertThat(speculative.get(1)).isZero();
    }

    @Test
    void readAheadBelongsToTheRunAndNothingReadsAfterItReturns() {
        // Codex finding 4: a backend fill started by the run must not outlive it. The run reads ahead itself, on its
        // own joined workers, and never hands keys to an unjoinable backend read-ahead.
        for (int round = 0; round < 5; round++) {
            MapCandidate candidate = candidate(8);
            candidate.asynchronousPrefetch = true;
            List<CopyTask> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(new CopyTask("k/" + (i % 2), "w/" + i, null)); // all but two predicted dependent
            }
            List<String> results = new ArrayList<>();
            executor(candidate, pool(4), 4, 1, BlockExecutor.Hooks.NONE).run(candidate, tasks, recording(results));
            candidate.runFinished.set(true);
            java.util.concurrent.locks.LockSupport.parkNanos(120_000_000);
            assertThat(candidate.lateReads).as("frozen reads after the run returned").hasValue(0);
            assertThat(results).isEqualTo(serialResults(candidate(8), tasks, recording(new ArrayList<>())));
        }
    }

    @Test
    void aDeferredReadThroughAnExpiredViewAbortsEvenIfTheHookCatchesIt() {
        // Codex finding 1: a lazy result reading its view after execute() returned would see frozen state on the
        // speculative path and live state in order. The view expires when the task returns.
        for (int threads : new int[]{1, 3}) {
            MapCandidate candidate = candidate(4);
            List<ParallelTask<java.util.function.Supplier<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String read = "k/" + i;
                tasks.add(view -> TaskOutput.of(() -> Arrays.toString(view.get(key(read)).orElseThrow())));
            }
            List<String> seen = new ArrayList<>();
            CommitHook<java.util.function.Supplier<String>> hook = (index, writes, result, writer) -> {
                try {
                    seen.add(result.get());
                } catch (RuntimeException swallowed) {
                    seen.add("refused");
                }
            };
            BlockExecutor executor = executor(candidate, pool(threads), threads, 1, BlockExecutor.Hooks.NONE);
            assertThat(catchThrowable(() -> executor.run(candidate, tasks, hook))).as("threads " + threads)
                    .isInstanceOf(ParallelExecutionAbortedException.class)
                    .hasMessageContaining("used after its task returned");
            assertThat(seen).containsExactly("refused");
            assertThat(executor.aborted()).isTrue();
        }
    }

    @Test
    void anInOrderStoreFailureTheTaskAbsorbsAborts() {
        // Codex finding 2: a coordinator-executed task that turns a transient read failure into "dropped" must not
        // commit it; the attempt aborts and the serial attempt decides (D7).
        MapCandidate candidate = candidate(4);
        candidate.failLiveRead = k -> new String(k, StandardCharsets.UTF_8).equals("k/2");
        List<String> results = new ArrayList<>();
        BlockExecutor executor = executor(candidate, Runnable::run, 1, 1, BlockExecutor.Hooks.NONE);
        assertThat(catchThrowable(() -> executor.run(candidate, copies(4), recording(results))))
                .isInstanceOf(ParallelExecutionAbortedException.class)
                .hasMessageContaining("absorbed a store read failure");
        assertThat(results).containsExactly("ok:[0]", "ok:[1]");
    }

    @Test
    void aJvmFatalErrorWrappedInAnExceptionPropagatesUnwrapped() {
        // Codex finding 3: CompletionException(fatal) must surface the fatal error itself, never a cast failure.
        for (int threads : new int[]{1, 3}) {
            MapCandidate candidate = candidate(3);
            List<ParallelTask<String>> tasks = new ArrayList<>(copies(3));
            TestFatalError fatal = new TestFatalError();
            tasks.set(1, view -> {
                throw new java.util.concurrent.CompletionException(fatal);
            });
            Throwable thrown = catchThrowable(() -> executor(candidate, pool(threads), threads, 1,
                    BlockExecutor.Hooks.NONE).run(candidate, tasks, recording(new ArrayList<>())));
            assertThat(thrown).as("threads " + threads).isSameAs(fatal);
        }
    }

    @Test
    void anExceptionOnStaleStateIsDecidedByTheInOrderExecution() {
        // Fable's reading 3: a speculation that threw on state a later commit changed is executed again in order;
        // that execution decides. Task 1 throws while k/9 holds its base value; task 0's hook changes k/9.
        for (boolean throwsInOrderToo : new boolean[]{false, true}) {
            MapCandidate candidate = candidate(10);
            CountDownLatch speculated = new CountDownLatch(1);
            AtomicIntegerArray executions = new AtomicIntegerArray(2);
            List<ParallelTask<String>> tasks = List.of(gate(speculated), view -> {
                byte[] value = view.get(key("k/9")).orElseThrow();
                if (value[0] == 9 || throwsInOrderToo) {
                    throw new IllegalStateException("fails on this state");
                }
                return TaskOutput.of("ok:" + value[0]);
            });
            List<String> results = new ArrayList<>();
            CommitHook<String> hook = (index, writes, result, writer) -> {
                results.add(result);
                if (index == 0) writer.put(key("k/9"), new byte[]{42});
            };
            BlockExecutor executor = executor(candidate, pool(2), 2, 1, speculateFirst(1, speculated, executions));
            Throwable thrown = catchThrowable(() -> executor.run(candidate, tasks, hook));
            assertThat(executions.get(1)).as("speculated, then executed in order").isEqualTo(2);
            if (throwsInOrderToo) {
                assertThat(thrown).isInstanceOf(ParallelExecutionAbortedException.class)
                        .hasMessageContaining("task 1 failed");
                assertThat(results).containsExactly("gate");
            } else {
                assertThat(thrown).isNull();
                assertThat(results).containsExactly("gate", "ok:42");
            }
        }
    }

    @Test
    void anInvalidatedSpeculationIsExecutedAgainInOrder() {
        MapCandidate candidate = candidate(3);
        CountDownLatch speculated = new CountDownLatch(1);
        AtomicIntegerArray executions = new AtomicIntegerArray(3);
        List<ParallelTask<String>> tasks = List.of(gate(speculated),
                new CopyTask("k/1", "w/1", view -> {
                    view.invalidateSpeculation();
                    return "";
                }), new CopyTask("k/2", "w/2", null));
        List<String> results = new ArrayList<>();
        executor(candidate, pool(3), 3, 1, speculateFirst(1, speculated, executions))
                .run(candidate, tasks, recording(results));
        assertThat(executions.get(1)).isEqualTo(2);
        assertThat(results).containsExactly("gate", "ok:[1]", "ok:[2]");
    }

    @Test
    void aWriteByTheHookPathInvalidatesALaterSpeculation() {
        // Task 1 reads k/9, which only task 0's hook writes; task 0's in-order execution waits until task 1 has been
        // speculated against the frozen state, so its speculative result is stale and must be executed again.
        MapCandidate candidate = candidate(10);
        CountDownLatch speculated = new CountDownLatch(1);
        List<ParallelTask<String>> tasks = List.of(
                view -> {
                    awaitQuietly(speculated);
                    return TaskOutput.of("zero");
                },
                new CopyTask("k/9", "w/1", null));
        CommitHook<String> hook = (index, writes, result, writer) -> {
            CommitHook.merge(writes, writer);
            if (index == 0) writer.put(key("k/9"), new byte[]{42});
        };
        List<String> results = new ArrayList<>();
        CommitHook<String> recordingHook = (index, writes, result, writer) -> {
            results.add(result);
            hook.committed(index, writes, result, writer);
        };
        executor(candidate, pool(2), 2, 1, new BlockExecutor.Hooks() {
            @Override
            public List<Integer> claimOrder(List<Integer> eligible) {
                return List.of(1, 0);
            }

            @Override
            public void executed(int index, boolean spec) {
                if (spec && index == 1) speculated.countDown();
            }
        }).run(candidate, tasks, recordingHook);
        assertThat(results).containsExactly("zero", "ok:[42]");
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    private static final class TestFatalError extends VirtualMachineError {
        TestFatalError() {
            super("test fatal error");
        }
    }
}
