package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.walletauth.VerifierFailures;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The payments ledger's opt-in to the framework's parallel block executor (ADR-067 D13, milestone M3). Node-local and
 * off by default: it runs only when the node's {@code execution.parallel.mode} hands the standalone ledger an executor,
 * and a block's outputs are the serial driver's, byte for byte. Everything the opt-in adds lives here; removing this
 * class and its three call sites in {@link AssetPaymentsStateMachine} leaves the serial ledger.
 *
 * <p><b>The block.</b> The serial prologue (genesis, the issuer-marker prune, opening the intents' replay window, the
 * wallet signature pass; no read-ahead, which would hold the pool's workers) and the serial epilogue (closing the
 * replay window, the settlement flush, the backlog) are the machine's own. Between them, the messages run in
 * block order: a maximal sequence of consecutive {@code asset-intent} messages is one executor run (the executor runs a
 * run shorter than {@code min-run} in order); every other message of this ledger (an L1 observation, a governance,
 * issuer or KYC command) is a barrier, applied serially on the live state, since it writes what every intent reads;
 * a message on a topic this ledger does not handle does nothing on either path and is skipped.</p>
 *
 * <p><b>Tasks and merges.</b> An intent's task is the serial driver's decision ({@link
 * AssetPaymentsStateMachine#decideIntent}) against the task's view: it reads only through the view and writes, emits
 * and counts nothing. Its commit hook is the serial driver's merge ({@link AssetPaymentsStateMachine#mergeIntent})
 * through the hook's writer: it commits the intent's writes, records the intent in the block's replay window (its
 * marker, written through the machine's writer, so the executor sees it), emits its receipts and counts it. The serial
 * driver runs the same two steps, so there is one code path. Merges run in block order, and the window sorts a
 * bucket's ids when it closes, so the window's writes are the serial driver's byte for byte (ADR-071 D6). The
 * window's bucket and meta keys are commit-only (D3.6): no task reads them, and only the close at the end of the
 * block writes them. A marker stays ordinary: a task reads it to refuse a replay, and a merge that writes it makes a
 * later task that read it run again in order. The claim sequence, balances and every other key stay ordinary too: a
 * task's writes depend on them.</p>
 *
 * <p><b>No predicted keys.</b> A task predicts nothing, so every task of a run is speculated, and one that conflicts
 * with an earlier one (a merchant credited many times, a sender paying twice) fails validation and executes again in
 * order. Measured through the MPF store, predicting each intent's keys on the applying thread (an envelope decode per
 * intent) cost more there than it saved: a predicted-dependent task waits to be read ahead until the workers finish
 * speculating, so it reads its keys cold on the applying thread.</p>
 *
 * <p><b>Speculation.</b> An authorization that absorbs a verifier exception as a rejection marks its task's result as
 * unusable speculatively ({@link VerifierFailures}), so the executor runs that intent again in order. A decision that
 * overflows the stack is carried to the merge, which throws it where the serial driver would.</p>
 */
final class AssetPaymentsParallelDriver {
    /** The commit-only keys (ADR-067 D3.6): the intents' replay-window buckets and meta (ADR-071 D6). */
    static final List<byte[]> COMMIT_ONLY_PREFIXES = List.of(
            concat(AssetPaymentsContract.PREFIX, "rw/" + AssetPaymentsContract.INTENT_WINDOW_ID + "/b/"),
            concat(AssetPaymentsContract.PREFIX, "rw/" + AssetPaymentsContract.INTENT_WINDOW_ID + "/meta"));

    private final AssetPaymentsStateMachine machine;
    /** Executor runs this driver handed over, for tests and the benchmark; node-local. */
    private long runs;

    AssetPaymentsParallelDriver(AssetPaymentsStateMachine machine) {
        this.machine = machine;
    }

    /** The opt-in a standalone ledger declares; a composite component stays serial (ADR-067 D15). */
    static ParallelExecutionSupport support(boolean standalone) {
        return standalone ? ParallelExecutionSupport.optimistic(COMMIT_ONLY_PREFIXES) : ParallelExecutionSupport.SERIAL;
    }

    /** The block's executor, when the runtime bound one for this standalone ledger. */
    static Optional<ParallelExecutor> executor(AppBlockExecutionContext context, boolean standalone) {
        return standalone ? context.parallelExecutor() : Optional.empty();
    }

    /**
     * ADR-067 D13 (P1): starts this attempt's diagnostics. An executor attempt's are buffered until the runtime keeps
     * it; every other attempt records as before.
     */
    static void beginDiagnostics(LedgerDiagnostics diagnostics, AppBlockExecutionContext context, long height,
                                 boolean standalone) {
        if (context.verificationReplay()) {
            diagnostics.beginSuppressed(); // a verification replay publishes nothing
            return;
        }
        Optional<ParallelExecutor> executor = executor(context, standalone);
        if (executor.isPresent()) {
            diagnostics.beginAttempt(height, executor.get().attempt(), executor.get()::onAttemptKept);
        } else {
            diagnostics.begin(height);
        }
    }

    long runs() {
        return runs;
    }

    /**
     * The block's messages, in order, with each run of consecutive intents handed to {@code executor}. {@code writer}
     * is the writer {@code apply} received, and {@code state} passes through to it unbuffered, so no write is held
     * across a run. {@code window} is the block's intents' replay window, over {@code state}.
     */
    void applyMessages(AppBlockExecutionContext context, ParallelExecutor executor, AppStateWriter writer,
                       AssetAccounts.Store state, AppBlock block, List<AppMessage> messages,
                       AfterCommitEvents.Subscription after, ReplayWindow.BlockWork window) {
        AppOutcomeEmitter outcomes = context.outcomes();
        CommitHook<AssetPaymentsStateMachine.IntentDecision> hook = (index, writes, decision, hookWriter) ->
                machine.mergeIntent(decision, StagedStore.over(hookWriter), block.height(), outcomes, window);
        int visible = 0;
        while (visible < messages.size()) {
            String topic = messages.get(visible).getTopic();
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(topic)) {
                if (machine.handles(topic)) {
                    machine.applyMessage(context, state, block, messages, visible, after, window); // a barrier
                }
                visible++;
                continue;
            }
            List<IntentTask> run = new ArrayList<>();
            for (; visible < messages.size(); visible++) {
                AppMessage message = messages.get(visible);
                if (AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) {
                    run.add(new IntentTask(message, context.originalMessageIndex(visible), block));
                } else if (machine.handles(message.getTopic())) {
                    break;
                }
            }
            runs++;
            executor.run(writer, run, hook);
        }
    }

    /** One intent: the serial driver's decision against the task's view. */
    private final class IntentTask implements ParallelTask<AssetPaymentsStateMachine.IntentDecision> {
        private final AppMessage message;
        private final int originalIndex;
        private final AppBlock block;

        IntentTask(AppMessage message, int originalIndex, AppBlock block) {
            this.message = message;
            this.originalIndex = originalIndex;
            this.block = block;
        }

        @Override
        public TaskOutput<AssetPaymentsStateMachine.IntentDecision> execute(TaskView view) {
            AssetAccounts.Store store = StagedStore.readOnly(view);
            try {
                return TaskOutput.of(VerifierFailures.reportingTo(view::invalidateSpeculation,
                        () -> machine.decideIntent(store, message, originalIndex, block)));
            } catch (StackOverflowError overflow) {
                // Thread-dependent: only an in-order execution may decide it, and then the merge throws it.
                view.invalidateSpeculation();
                return TaskOutput.of(new AssetPaymentsStateMachine.IntentDecision.Overflowed(overflow));
            }
        }
    }

    private static byte[] concat(byte[] prefix, String suffix) {
        byte[] tail = suffix.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[prefix.length + tail.length];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(tail, 0, out, prefix.length, tail.length);
        return out;
    }
}
