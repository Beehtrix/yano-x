package org.yanoproject.x.framework.host;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.plugin.spi.PluginCallbackScope;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-067 M3 (Fable's M2 review, items 1 to 3): through the host's plugin facade a state machine's parallel-executor
 * opt-in and commit-only prefixes reach the engine; {@code apply} runs on the thread that applies the block (the one
 * the executor binds as its coordinator); and the executor's work on other threads (each task, each prediction) and
 * the attempt-kept actions run inside the plugin's callback scope, with its class loader as the context class loader.
 */
class ParallelExecutorFacadeTest {
    private static final byte[] QUEUE = "q/".getBytes(StandardCharsets.UTF_8);
    /** The plugin's class loader: the scope sets it as TCCL, so seeing it means running inside the scope. */
    private static final ClassLoader PLUGIN_LOADER =
            new URLClassLoader(new URL[0], ParallelExecutorFacadeTest.class.getClassLoader());

    @Test
    void theOptInReachesTheEngineAndWorkersRunInsideTheCallbackScope() throws Exception {
        Scope scope = new Scope();
        Plugin plugin = new Plugin();
        AppStateMachine machine = new AppLedgerKindBindings.StateMachine().facade(plugin, scope)
                .create(new AppStateMachineContext() {
                    @Override public String chainId() { return "chain"; }
                    @Override public Map<String, String> settings() { return Map.of(); }
                });
        ParallelExecutionSupport support = machine.parallelExecution();
        assertThat(support.parallel()).isTrue();
        assertThat(support.commitOnlyKeyPrefixes()).containsExactly(QUEUE);

        WorkerExecutor engine = new WorkerExecutor();
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block())
                .withParallelExecutor(engine);
        Thread applying = Thread.currentThread();
        machine.apply(context, null, null);

        PluginMachine applied = plugin.created.getFirst();
        assertThat(applied.applyThread).as("apply runs on the thread that applies the block").isSameAs(applying);
        assertThat(applied.applyInScope).isTrue();
        assertThat(applied.sawAttempt).isEqualTo(42L);
        // Each task and each prediction ran on a worker thread, inside the scope, under the plugin's loader.
        assertThat(applied.taskCalls).hasSize(4).allSatisfy(call -> {
            assertThat(call.thread()).isNotSameAs(applying);
            assertThat(call.inScope()).isTrue();
            assertThat(call.loader()).isSameAs(PLUGIN_LOADER);
        });
        assertThat(applied.hookInScope).containsExactly(true, true);
        // The plugin's attempt-kept action, run by the runtime after apply, enters the scope too.
        engine.keep();
        assertThat(applied.keptInScope).containsExactly(true);
    }

    private static AppBlock block() {
        List<AppMessage> messages = List.of(message(1), message(2));
        return new AppBlock(AppBlock.BLOCK_VERSION, "chain", 7, new byte[32], 20, new byte[32], 100, new byte[32],
                new byte[32], messages, new byte[32], FinalityCert.empty());
    }

    private static AppMessage message(int id) {
        byte[] messageId = new byte[32];
        messageId[0] = (byte) id;
        return AppMessage.builder().version(1).messageId(messageId).chainId("chain").topic("t")
                .sender(new byte[32]).senderSeq(id).expiresAt(Long.MAX_VALUE).body(new byte[] {(byte) id})
                .authScheme(0).authProof(new byte[64]).build();
    }

    /** One call of a task or a prediction: where it ran. */
    private record Call(Thread thread, boolean inScope, ClassLoader loader) {
    }

    /** A callback scope that, like the host's, sets the plugin's loader as TCCL around each callback. */
    private static final class Scope implements PluginCallbackScope {
        @Override public String bundleId() { return "test.bundle"; }
        @Override public String selector() { return "opting-in"; }
        @Override public ClassLoader loader() { return PLUGIN_LOADER; }

        @Override
        public <T, X extends Throwable> T call(Callback<T, X> callback) throws X {
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(PLUGIN_LOADER);
            try {
                return callback.get();
            } finally {
                thread.setContextClassLoader(previous);
            }
        }

        @Override
        public <X extends Throwable> void run(Action<X> action) throws X {
            call(() -> {
                action.run();
                return null;
            });
        }

        @Override public <X extends Throwable> void runCleanup(Action<X> action) throws X { run(action); }
        @Override public <T> T activation(String action, Supplier<T> supplier) { return supplier.get(); }
        @Override public <T> T product(T product, UnaryOperator<T> wrap) { return wrap.apply(product); }
        @Override public <T> List<T> products(List<T> products, UnaryOperator<T> wrap) {
            return products.stream().map(wrap).toList();
        }

    }

    private static final class Plugin implements AppStateMachineProvider {
        final List<PluginMachine> created = new ArrayList<>();

        @Override public String id() { return "opting-in"; }
        @Override public AppStateMachine create() { return create(null); }

        @Override
        public AppStateMachine create(AppStateMachineContext context) {
            PluginMachine machine = new PluginMachine();
            created.add(machine);
            return machine;
        }
    }

    /** A plugin machine that hands two tasks to the executor and records where everything ran. */
    private static final class PluginMachine implements AppStateMachine {
        final List<Call> taskCalls = new CopyOnWriteArrayList<>();
        final List<Boolean> hookInScope = new CopyOnWriteArrayList<>();
        final List<Boolean> keptInScope = new CopyOnWriteArrayList<>();
        Thread applyThread;
        boolean applyInScope;
        long sawAttempt;

        @Override public String id() { return "opting-in"; }

        @Override
        public ParallelExecutionSupport parallelExecution() {
            return ParallelExecutionSupport.optimistic(List.of(QUEUE));
        }

        private Call here() {
            Thread thread = Thread.currentThread();
            ClassLoader loader = thread.getContextClassLoader();
            return new Call(thread, loader == PLUGIN_LOADER, loader);
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            applyThread = Thread.currentThread();
            applyInScope = here().inScope();
            ParallelExecutor executor = context.parallelExecutor().orElseThrow();
            sawAttempt = executor.attempt();
            executor.onAttemptKept(() -> keptInScope.add(here().inScope()));
            List<ParallelTask<String>> tasks = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                tasks.add(new ParallelTask<>() {
                    @Override
                    public TaskOutput<String> execute(TaskView view) {
                        taskCalls.add(here());
                        return TaskOutput.of("done");
                    }

                    @Override
                    public Collection<byte[]> predictedKeys(AppStateReader base) {
                        taskCalls.add(here());
                        return List.of();
                    }
                });
            }
            executor.run(writer, tasks, (index, writes, result, hookWriter) -> hookInScope.add(here().inScope()));
        }
    }

    /**
     * An executor that, like the framework's, executes tasks and predictions on worker threads and calls the hooks on
     * the calling thread. It sees the plugin's tasks only through whatever the facade hands it.
     */
    private static final class WorkerExecutor implements ParallelExecutor {
        private final List<Runnable> kept = new ArrayList<>();

        @Override
        public <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks, CommitHook<R> onCommit) {
            List<TaskOutput<R>> outputs = new ArrayList<>();
            for (ParallelTask<R> task : tasks) {
                Object[] out = new Object[1];
                Thread worker = new Thread(() -> {
                    task.predictedKeys(null);
                    out[0] = task.execute(null);
                });
                worker.start();
                try {
                    worker.join();
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                @SuppressWarnings("unchecked")
                TaskOutput<R> output = (TaskOutput<R>) out[0];
                outputs.add(output);
            }
            for (int i = 0; i < outputs.size(); i++) {
                onCommit.committed(i, outputs.get(i).writes(), outputs.get(i).result(), writer);
            }
        }

        @Override
        public long attempt() {
            return 42L;
        }

        @Override
        public void onAttemptKept(Runnable action) {
            kept.add(action);
        }

        void keep() {
            kept.forEach(Runnable::run);
        }
    }
}
