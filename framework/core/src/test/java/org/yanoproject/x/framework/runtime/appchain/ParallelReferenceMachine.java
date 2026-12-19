package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A test-only state machine that opts in to the ADR-067 executor, for V4 and the engine tests. Messages on topic
 * {@value #TRANSFER} move a balance ({@code from:to:amount}); messages on {@value #FEE} set the fee every transfer
 * reads, and are serial barriers. Each commit hook appends the message id to a log under commit-only keys
 * ({@code q/seq}, {@code q/log/<n>}), the shape of the payments used-intent queue. The serial path runs the same
 * task and hook in order, so the machine gives the same result with and without the executor.
 *
 * <p>Fault switches, each violating a rule on purpose: {@code divergentUnderExecutor} writes an extra key only when
 * the executor runs (a parity bug, for D8 and shadow); a transfer body ending in {@code :peek} reads a commit-only key
 * (refused under the executor, harmless serially, for D7); {@code swallowAborts} catches the executor's abort and
 * carries on (the D7 latch).</p>
 */
final class ParallelReferenceMachine implements AppStateMachine {
    static final String TRANSFER = "ref/transfer";
    static final String FEE = "ref/fee";
    static final long DEFAULT_BALANCE = 1_000;

    volatile boolean divergentUnderExecutor;
    volatile boolean swallowAborts;
    /** Fails every serial application with an ordinary {@link Error} (not JVM-fatal). */
    volatile boolean errorWithoutExecutor;
    final AtomicInteger executorRuns = new AtomicInteger();
    final AtomicInteger serialRuns = new AtomicInteger();
    /** The executor attempts the runtime kept (ADR-067 D13 P1), each recorded by its attempt-kept action. */
    final List<Long> keptAttempts = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Thrown by an attempt-kept action registered before the one that records the attempt; null for none. */
    volatile Error keptFailure;
    /** Whether each application this machine saw was a verification-only replay. */
    final List<Boolean> replays = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public String id() {
        return "parallel-reference";
    }

    @Override
    public ParallelExecutionSupport parallelExecution() {
        return ParallelExecutionSupport.optimistic(List.of(bytes("q/")));
    }

    @Override
    public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        List<AppMessage> messages = context.messages();
        Optional<ParallelExecutor> executor = context.parallelExecutor();
        replays.add(context.verificationReplay());
        if (executor.isEmpty() && errorWithoutExecutor) {
            throw new AssertionError("serial application fails");
        }
        executor.ifPresent(attempt -> attempt.onAttemptKept(() -> {
            Error failure = keptFailure;
            if (failure != null) {
                throw failure;
            }
        }));
        executor.ifPresent(attempt -> attempt.onAttemptKept(() -> keptAttempts.add(attempt.attempt())));
        int index = 0;
        while (index < messages.size()) {
            AppMessage message = messages.get(index);
            if (FEE.equals(message.getTopic())) {
                writer.put(bytes("cfg/fee"), longBytes(Long.parseLong(text(message.getBody()).trim())));
                index++;
                continue;
            }
            if (!TRANSFER.equals(message.getTopic())) {
                index++;
                continue;
            }
            List<Transfer> run = new ArrayList<>();
            while (index < messages.size() && TRANSFER.equals(messages.get(index).getTopic())) {
                run.add(new Transfer(messages.get(index)));
                index++;
            }
            CommitHook<String> hook = hook(run, executor.isPresent(), context.block().height());
            if (executor.isPresent()) {
                executorRuns.incrementAndGet();
                try {
                    executor.get().run(writer, run, hook);
                } catch (ParallelExecutionAbortedException abort) {
                    if (!swallowAborts) {
                        throw abort;
                    }
                }
            } else {
                serialRuns.incrementAndGet();
                for (int i = 0; i < run.size(); i++) {
                    TaskOutput<String> output = run.get(i).execute(new SerialView(writer));
                    hook.committed(i, output.writes(), output.result(), writer);
                }
            }
        }
    }

    private CommitHook<String> hook(List<Transfer> run, boolean underExecutor, long height) {
        return (index, writes, result, writer) -> {
            CommitHook.merge(writes, writer);
            long sequence = writer.get(bytes("q/seq")).map(ParallelReferenceMachine::longOf).orElse(0L);
            writer.put(bytes("q/log/" + sequence), run.get(index).message.getMessageId());
            writer.put(bytes("q/seq"), longBytes(sequence + 1));
            writer.put(bytes("last/" + result.charAt(0)), longBytes(height));
            if (underExecutor && divergentUnderExecutor) {
                writer.put(bytes("bug/" + height), new byte[]{1});
            }
        };
    }

    /** One transfer: reads the fee and both balances, writes both balances or refuses. */
    private static final class Transfer implements ParallelTask<String> {
        private final AppMessage message;
        private final String from;
        private final String to;
        private final long amount;
        private final boolean peek;

        Transfer(AppMessage message) {
            this.message = message;
            String[] parts = text(message.getBody()).split(":");
            this.from = parts[0];
            this.to = parts[1];
            this.amount = Long.parseLong(parts[2]);
            this.peek = parts.length > 3 && "peek".equals(parts[3]);
        }

        @Override
        public TaskOutput<String> execute(TaskView view) {
            long fee = view.get(bytes("cfg/fee")).map(ParallelReferenceMachine::longOf).orElse(0L);
            if (peek) {
                try {
                    view.get(bytes("q/seq")); // commit-only: refused under the executor
                } catch (RuntimeException swallowed) {
                    // a machine that absorbs failures: the latch still aborts the attempt
                }
            }
            long fromBalance = balance(view, from);
            if (from.equals(to) || fromBalance < amount + fee) {
                return TaskOutput.of("REFUSED");
            }
            long toBalance = balance(view, to);
            return new TaskOutput<>(List.of(
                    StateMutation.put(account(from), longBytes(fromBalance - amount - fee)),
                    StateMutation.put(account(to), longBytes(toBalance + amount))), "OK");
        }

        /** Deliberately partial (the sender only): recipient conflicts are left to validation. */
        @Override
        public Collection<byte[]> predictedKeys(AppStateReader base) {
            return List.of(account(from));
        }
    }

    private static long balance(AppStateReader view, String name) {
        return view.get(account(name)).map(ParallelReferenceMachine::longOf).orElse(DEFAULT_BALANCE);
    }

    static byte[] account(String name) {
        return bytes("acct/" + name);
    }

    /** The serial path's view: the live writer. */
    private record SerialView(AppStateWriter writer) implements TaskView {
        @Override
        public Optional<byte[]> get(byte[] key) {
            return writer.get(key);
        }

        @Override
        public byte[] stateRoot() {
            return writer.stateRoot();
        }

        @Override
        public long committedHeight() {
            return writer.committedHeight();
        }

        @Override
        public void invalidateSpeculation() {
        }
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static byte[] longBytes(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    static long longOf(byte[] bytes) {
        return ByteBuffer.wrap(bytes).getLong();
    }
}
