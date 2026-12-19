package org.yanoproject.x.framework.host;

import org.yanoproject.api.plugin.spi.PluginCallbackScope;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * The block's parallel executor as a plugin state machine sees it (ADR-067 M3). A plugin's {@code apply} runs inside
 * its {@link PluginCallbackScope} on the thread that applies the block, and so do its commit hooks, which the executor
 * calls on that thread. Its tasks also run on the executor's workers: this facade enters the scope, and with it the
 * plugin's class loader as the context class loader, on whichever thread executes a task or computes its predicted
 * keys, and around the actions a plugin registers for a kept attempt, which the runtime runs after {@code apply}.
 */
record ParallelExecutorFacade(ParallelExecutor delegate, PluginCallbackScope scope) implements ParallelExecutor {

    ParallelExecutorFacade {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(scope, "scope");
    }

    /** {@code context} with its executor, if any, behind this facade; the same context when it carries none. */
    static AppBlockExecutionContext scoped(AppBlockExecutionContext context, PluginCallbackScope scope) {
        if (context == null) {
            return null;
        }
        return context.parallelExecutor()
                .map(executor -> context.withParallelExecutor(new ParallelExecutorFacade(executor, scope)))
                .orElse(context);
    }

    @Override
    public <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks, CommitHook<R> onCommit) {
        List<ParallelTask<R>> scoped = null;
        if (tasks != null) {
            scoped = new ArrayList<>(tasks.size());
            for (ParallelTask<R> task : tasks) {
                scoped.add(task == null ? null : new ScopedTask<>(task, scope));
            }
        }
        delegate.run(writer, scoped, onCommit);
    }

    @Override
    public long attempt() {
        return delegate.attempt();
    }

    @Override
    public void onAttemptKept(Runnable action) {
        Objects.requireNonNull(action, "action");
        delegate.onAttemptKept(() -> scope.run(action::run));
    }

    /** One plugin task, entered into the plugin's scope on the thread that executes it. */
    private record ScopedTask<R>(ParallelTask<R> delegate, PluginCallbackScope scope) implements ParallelTask<R> {
        @Override
        public TaskOutput<R> execute(TaskView view) {
            return scope.call(() -> delegate.execute(view));
        }

        @Override
        public Collection<byte[]> predictedKeys(AppStateReader base) {
            return scope.call(() -> delegate.predictedKeys(base));
        }
    }
}
