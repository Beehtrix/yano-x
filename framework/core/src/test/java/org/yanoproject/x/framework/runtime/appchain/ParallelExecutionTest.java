package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParallelExecutionTest {

    @Test
    void zeroIsSerialAndOtherValuesAreCappedAtTheProcessors() {
        assertThat(ParallelExecution.effectiveThreads(0, 16)).isZero();
        assertThat(ParallelExecution.effectiveThreads(1, 16)).isEqualTo(1);
        assertThat(ParallelExecution.effectiveThreads(5, 16)).isEqualTo(5);
        assertThat(ParallelExecution.effectiveThreads(32, 16)).isEqualTo(16);
        assertThat(ParallelExecution.effectiveThreads(8, 1)).isEqualTo(1);
        assertThatThrownBy(() -> ParallelExecution.effectiveThreads(-1, 16))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ParallelExecution.configured(0)).isSameAs(ParallelExecution.SERIAL);
        assertThat(ParallelExecution.SERIAL.enabled()).isFalse();
    }

    @Test
    void oneThreadRunsEveryTaskOnTheCaller() {
        try (ParallelExecution single = new ParallelExecution(1)) {
            AtomicReference<Thread> ran = new AtomicReference<>();
            single.executor().execute(() -> ran.set(Thread.currentThread()));
            assertThat(ran.get()).isSameAs(Thread.currentThread());
            assertThat(single.workerTasks()).isZero();
        }
    }

    @Test
    void workersAreNamedDaemonsAndABusyPoolRejects() throws Exception {
        try (ParallelExecution pool = new ParallelExecution(3)) {
            Executor executor = pool.executor();
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(2);
            Set<Thread> workers = ConcurrentHashMap.newKeySet();
            for (int i = 0; i < 2; i++) {
                executor.execute(() -> {
                    workers.add(Thread.currentThread());
                    started.countDown();
                    await(release);
                });
            }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            // Both workers are busy: the next task is rejected, and the submitting thread keeps the work.
            assertThatThrownBy(() -> executor.execute(() -> { }))
                    .isInstanceOf(RejectedExecutionException.class);
            release.countDown();
            assertThat(workers).hasSize(2).allSatisfy(thread -> {
                assertThat(thread.isDaemon()).isTrue();
                assertThat(thread.getName()).startsWith("appchain-parallel-");
            });
            assertThat(pool.workerTasks()).isEqualTo(2);
            assertThat(pool.rejectedTasks()).isEqualTo(1);
        }
    }

    @Test
    void afterCloseTheOldExecutorRejectsAndNewOnesRunOnTheCaller() {
        ParallelExecution pool = new ParallelExecution(4);
        Executor before = pool.executor();
        pool.close();
        pool.close();
        assertThatThrownBy(() -> before.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
        AtomicReference<Thread> ran = new AtomicReference<>();
        pool.executor().execute(() -> ran.set(Thread.currentThread()));
        assertThat(ran.get()).isSameAs(Thread.currentThread());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * ADR-067 M3 (Codex review): a worker created from inside a plugin callback starts with the host's context class
     * loader and without the creating thread's inheritable thread locals.
     */
    @Test
    void workersStartWithTheHostLoaderAndNoInheritedThreadLocals() throws Exception {
        InheritableThreadLocal<String> plugin = new InheritableThreadLocal<>();
        ClassLoader pluginLoader = new java.net.URLClassLoader(new java.net.URL[0], getClass().getClassLoader());
        AtomicReference<ClassLoader> seenLoader = new AtomicReference<>();
        AtomicReference<String> seenLocal = new AtomicReference<>("unset");
        CountDownLatch ran = new CountDownLatch(1);
        try (ParallelExecution pool = new ParallelExecution(2)) {
            Thread plugins = new Thread(() -> {
                plugin.set("plugin state");
                Thread.currentThread().setContextClassLoader(pluginLoader);
                pool.executor().execute(() -> {
                    seenLoader.set(Thread.currentThread().getContextClassLoader());
                    seenLocal.set(plugin.get());
                    ran.countDown();
                });
            });
            plugins.start();
            plugins.join();
            assertThat(ran.await(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(seenLoader.get()).isSameAs(ParallelExecution.class.getClassLoader()).isNotSameAs(pluginLoader);
        assertThat(seenLocal.get()).isNull();
    }
}
