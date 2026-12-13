package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * V1 (ADR-067 §11): the executor against a serial reference over random tasks, base states, 1–16 threads, seeded
 * worker delays and claim orders, forced aborts and latched refusals (also inside a task that catches
 * {@code RuntimeException}). Writes, results, hook order and verdict must equal the reference; no task executes more
 * than twice (I6) and no worker outlives its run (D4 step 5).
 */
@Timeout(300)
class BlockExecutorPropertyTest {
    private static final ParallelExecutionSupport SUPPORT = ParallelExecutionSupport.optimistic(
            List.of(SyntheticRun.COMMIT_ONLY_PREFIX.getBytes(StandardCharsets.UTF_8)));
    private static final Map<String, ThreadPoolExecutor> POOLS = new HashMap<>();

    @AfterAll
    static void closePools() {
        POOLS.values().forEach(ThreadPoolExecutor::shutdownNow);
    }

    @Test
    void parallelRunsEqualTheSerialReference() {
        int scenarios = Integer.getInteger("parallel.v1.scenarios", 4000);
        long seed0 = Long.getLong("parallel.v1.seed", 0x0670_0001L);
        int completed = 0;
        int aborted = 0;
        long speculated = 0;
        for (int scenario = 0; scenario < scenarios; scenario++) {
            long seed = seed0 + scenario;
            Random random = new Random(seed);
            SyntheticRun run = SyntheticRun.random(random, random.nextInt(5) < 2);
            int threads = 1 + random.nextInt(16);
            int minRun = 1 + random.nextInt(6);
            boolean queueing = random.nextBoolean();
            Result result = execute(run, threads, minRun, queueing, random);
            SyntheticRun.Outcome expected = run.serialReference();
            String context = "seed " + seed + ", threads " + threads + ", minRun " + minRun + ", tasks "
                    + run.specs.size();
            assertThat(result.outcome.completed()).as("verdict, " + context).isEqualTo(expected.completed());
            assertThat(result.outcome.hookCalls()).as("hook calls, " + context).isEqualTo(expected.hookCalls());
            assertThat(result.outcome.state()).as("state, " + context).isEqualTo(expected.state());
            assertThat(result.maxExecutions).as("executions per task (I6), " + context).isLessThanOrEqualTo(2);
            assertThat(result.activeAfterExit).as("tasks running after exit, " + context).isZero();
            assertThat(result.lateReads).as("frozen reads after exit, " + context).isZero();
            if (expected.completed()) completed++;
            else aborted++;
            speculated += result.speculative;
        }
        assertThat(completed).as("scenarios that completed").isGreaterThan(scenarios / 4);
        assertThat(aborted).as("scenarios that aborted").isGreaterThan(scenarios / 10);
        assertThat(speculated).as("speculative executions").isGreaterThan(scenarios);
    }

    private record Result(SyntheticRun.Outcome outcome, int maxExecutions, int activeAfterExit, int lateReads,
                          long speculative) {
    }

    static Result execute(SyntheticRun run, int threads, int minRun, boolean queueing, Random random) {
        MapCandidate candidate = new MapCandidate(run.base);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        int size = run.specs.size();
        AtomicIntegerArray executions = new AtomicIntegerArray(Math.max(1, size));
        AtomicIntegerArray speculative = new AtomicIntegerArray(Math.max(1, size));
        long delaySeed = random.nextLong();
        long claimSeed = random.nextLong();
        BlockExecutor.Hooks hooks = new BlockExecutor.Hooks() {
            @Override
            public List<Integer> claimOrder(List<Integer> eligible) {
                List<Integer> order = new ArrayList<>(eligible);
                Collections.shuffle(order, new Random(claimSeed));
                return order;
            }

            @Override
            public void beforeSpeculation(int index) {
                long nanos = new Random(delaySeed ^ index).nextInt(200_000);
                LockSupport.parkNanos(nanos);
            }

            @Override
            public void executed(int index, boolean spec) {
                executions.incrementAndGet(index);
                if (spec) speculative.incrementAndGet(index);
            }
        };
        ParallelBlockExecution node = ParallelBlockExecution.configured(ParallelExecutionMode.ON, minRun);
        BlockExecutor executor = node.executor(candidate, SUPPORT, pool(threads, queueing), threads, hooks);
        boolean completed;
        try {
            executor.run(candidate, run.tasks(), run.hook(calls));
            completed = true;
        } catch (ParallelExecutionAbortedException abort) {
            completed = false;
            assertThat(executor.aborted()).isTrue();
        }
        int activeAfterExit = run.activeTasks.get();
        candidate.runFinished.set(true);
        int max = 0;
        long spec = 0;
        for (int i = 0; i < size; i++) {
            max = Math.max(max, executions.get(i));
            assertThat(speculative.get(i)).isLessThanOrEqualTo(1);
            spec += speculative.get(i);
        }
        return new Result(new SyntheticRun.Outcome(completed, List.copyOf(calls), SyntheticRun.snapshot(candidate)),
                max, activeAfterExit, candidate.lateReads.get(), spec);
    }

    static synchronized Executor pool(int threads, boolean queueing) {
        if (threads <= 1) {
            return Runnable::run;
        }
        return POOLS.computeIfAbsent(threads + ":" + queueing, key -> {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(threads - 1, threads - 1, 30, TimeUnit.SECONDS,
                    queueing ? new LinkedBlockingQueue<>() : new SynchronousQueue<>(),
                    new ThreadPoolExecutor.AbortPolicy());
            pool.prestartAllCoreThreads();
            return pool;
        });
    }

    @Test
    void aSwallowedRefusalAbortsEvenWhenTheTaskCatchesIt() {
        for (SyntheticRun.Behavior behavior : List.of(SyntheticRun.Behavior.SWALLOWED_COMMIT_ONLY_READ,
                SyntheticRun.Behavior.SWALLOWED_STATE_ROOT)) {
            for (int threads : new int[]{1, 4}) {
                SyntheticRun run = fixed(12, 5, behavior);
                MapCandidate candidate = new MapCandidate(run.base);
                List<String> calls = new ArrayList<>();
                BlockExecutor executor = ParallelBlockExecution.configured(ParallelExecutionMode.ON, 1)
                        .executor(candidate, SUPPORT, pool(threads, true), threads);
                Throwable thrown = catchThrowable(() -> executor.run(candidate, run.tasks(), run.hook(calls)));
                assertThat(thrown).as(behavior + " at threads " + threads)
                        .isInstanceOf(ParallelExecutionAbortedException.class)
                        .hasMessageContaining("refused read or called stateRoot()");
                assertThat(calls).hasSize(5);
                assertThat(executor.aborted()).isTrue();
            }
        }
    }

    /** {@code size} normal tasks over disjoint keys, with {@code behavior} at {@code at}. */
    static SyntheticRun fixed(int size, int at, SyntheticRun.Behavior behavior) {
        Random random = new Random(42);
        SyntheticRun template = SyntheticRun.random(random, false);
        List<SyntheticRun.Spec> specs = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            specs.add(new SyntheticRun.Spec(i, List.of("k/" + i), List.of("k/" + (100 + i)), List.of("k/" + i),
                    false, i == at ? behavior : SyntheticRun.Behavior.NORMAL, null));
        }
        return SyntheticRun.of(template.base, specs);
    }
}
