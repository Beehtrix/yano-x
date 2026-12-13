package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.topics.TopicWriteRules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The proposer's topic and machine admission of its block candidates (ADR-067 D9.1). The candidates are judged in
 * block order: the topic judge against the parent state and the statements kept earlier in the block, then, for a
 * message outside the {@code ~} system topics, the machine's {@code validateForBlock} on the judge's machine message. A
 * refused message is dropped and reported; the rest stay in order.
 *
 * <p>With {@code threads = 0}, or fewer than {@link #MIN_CANDIDATES} eligible candidates, every message is judged in
 * order on the calling thread, as before. Above that, a pre-pass first computes each eligible candidate's verdicts on
 * the node's pool: the topic judge with an empty statement set, then the machine. Neither depends on the block prefix
 * for an allowed write (the judge reads the statement set only to refuse a replayed statement), so the ordered loop
 * reuses them and checks only that one prefix-dependent fact: whether the write's statement is already in the block.
 * The ordered loop judges a candidate in place, exactly as the serial path does, when:</p>
 * <ul>
 *   <li>it is on a {@code ~} topic (registry commands keep the full judge; the others skip the machine);</li>
 *   <li>its pre-pass failed or did not run;</li>
 *   <li>its statement is already in the block (the in-place judge refuses it as a replay);</li>
 *   <li>the pre-pass judge refused it and the block already holds statements (a replay refusal may come first).</li>
 * </ul>
 * <p>So, for deterministic verdicts, the kept list, its order, the reported refusals and their codes are those of
 * the serial path. A pre-pass verdict that threw (a transient state read failure, say) is not a verdict: the ordered
 * loop computes it again in place, where a second failure propagates at the candidate's serial position. A failure that
 * would have aborted a serial selection may therefore succeed on retry. A candidate judged in place after its pre-pass
 * (a replayed write, say) costs one more judge and one more {@code validateForBlock} call, which the machine contract
 * allows: admission is side-effect free.</p>
 *
 * <p>Admission verdicts are a selection-time snapshot, as on the serial path: each judges against the committed state
 * and the machine's live view (membership, say) when it runs. Members re-validate in apply, so a verdict made stale by
 * a change during selection at worst becomes a refusal there.</p>
 */
final class ProposalAdmission {
    private static final Logger log = LoggerFactory.getLogger(ProposalAdmission.class);

    /**
     * Fewer eligible candidates than this are judged on the calling thread alone (ADR-067 D11 {@code min-run}). A
     * constant until {@code min-run} becomes a node setting.
     */
    static final int MIN_CANDIDATES = 64;

    /** The topic judge against the parent state, given the statements kept earlier in the block. */
    @FunctionalInterface
    interface Judge {
        TopicRegistryKernel.Verdict judge(AppMessage message, Set<String> earlierStatements);
    }

    /** The machine's admission of a judged message against the parent state. */
    @FunctionalInterface
    interface Machine {
        AdmissionResult admit(AppMessage machineMessage);
    }

    /** Where refusals go, in block order. */
    interface Refusals {
        void topic(AppMessage message, TopicRegistryKernel.Verdict verdict);

        void machine(AppMessage message, AdmissionResult result);
    }

    /** One candidate's pre-pass verdicts; {@code machine} is null when the judge refused. */
    private record Prejudged(TopicRegistryKernel.Verdict verdict, AdmissionResult machine) {
    }

    /** Threads per pre-pass, the caller included; {@code 0} is serial. */
    private final int threads;
    /** The pool's executor at each pre-pass; it rejects a task when no worker is idle. */
    private final Supplier<Executor> executor;
    private final int minCandidates;
    private final AtomicLong prePasses = new AtomicLong();
    private final AtomicLong prePassFailures = new AtomicLong();
    private final AtomicLong reused = new AtomicLong();

    ProposalAdmission(ParallelExecution parallel) {
        this(parallel, MIN_CANDIDATES);
    }

    ProposalAdmission(ParallelExecution parallel, int minCandidates) {
        this(Objects.requireNonNull(parallel, "parallel").threads(), parallel::executor, minCandidates);
    }

    /** With {@code executor} in place of the node's pool; a seam for submission-failure tests. */
    ProposalAdmission(int threads, Supplier<Executor> executor, int minCandidates) {
        if (threads < 0 || minCandidates < 1) {
            throw new IllegalArgumentException("invalid admission bounds: threads " + threads + ", minCandidates "
                    + minCandidates);
        }
        this.threads = threads;
        this.executor = Objects.requireNonNull(executor, "executor");
        this.minCandidates = minCandidates;
    }

    /** Blocks whose candidates went through the parallel pre-pass. */
    long prePasses() {
        return prePasses.get();
    }

    /** Candidates whose pre-pass threw; the ordered loop judged them in place. */
    long prePassFailures() {
        return prePassFailures.get();
    }

    /** Candidates whose pre-pass verdicts the ordered loop used as they were. */
    long reused() {
        return reused.get();
    }

    /**
     * Removes from {@code candidates} every message admission refuses, in order, and reports each refusal. What the
     * judge or the machine throws while judging in place propagates, as on the serial path.
     */
    void admit(List<AppMessage> candidates, Judge judge, Machine machine, Refusals refusals) {
        Set<String> statementsInBlock = new HashSet<>();
        Prejudged[] prejudged = threads > 0 ? prePass(candidates, judge, machine) : null;
        if (prejudged == null) {
            candidates.removeIf(m -> !judgeInPlace(m, judge, machine, refusals, statementsInBlock));
            return;
        }
        List<AppMessage> kept = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            AppMessage message = candidates.get(i);
            Prejudged known = prejudged[i];
            boolean keep;
            if (reusable(known, statementsInBlock)) {
                reused.incrementAndGet();
                keep = keep(message, known.verdict(), known::machine, refusals, statementsInBlock);
            } else {
                keep = judgeInPlace(message, judge, machine, refusals, statementsInBlock);
            }
            if (keep) {
                kept.add(message);
            }
        }
        candidates.clear();
        candidates.addAll(kept);
    }

    /**
     * Whether a pre-pass result is the verdict the in-place judge would reach with {@code statementsInBlock}. An allowed
     * write is, unless its statement is already in the block; a refusal is only while the block holds no statement.
     */
    private static boolean reusable(Prejudged known, Set<String> statementsInBlock) {
        if (known == null) {
            return false;
        }
        if (statementsInBlock.isEmpty()) {
            return true;
        }
        if (!known.verdict().allowed()) {
            return false;
        }
        TopicWriteRules.Result write = known.verdict().write();
        return !write.framed() || !statementsInBlock.contains(write.statementHash());
    }

    /** Today's step: the full judge with the block's statements, then the machine. */
    private static boolean judgeInPlace(AppMessage message, Judge judge, Machine machine, Refusals refusals,
                                        Set<String> statementsInBlock) {
        TopicRegistryKernel.Verdict verdict = judge.judge(message, statementsInBlock);
        return keep(message, verdict, () -> machine.admit(verdict.machineMessage()), refusals, statementsInBlock);
    }

    private static boolean keep(AppMessage message, TopicRegistryKernel.Verdict verdict,
                                Supplier<AdmissionResult> machine, Refusals refusals, Set<String> statementsInBlock) {
        if (!verdict.allowed()) {
            refusals.topic(message, verdict);
            return false;
        }
        if (verdict.command() != null) {
            statementsInBlock.add(verdict.command()); // a registry command is single-use (D9)
        }
        if (systemTopic(message)) {
            return true;
        }
        AdmissionResult result = machine.get();
        if (!result.isAccepted()) {
            refusals.machine(message, result);
            return false;
        }
        TopicWriteRules.Result write = verdict.write();
        if (write.framed()) {
            statementsInBlock.add(write.statementHash()); // only kept messages count (D9)
        }
        return true;
    }

    private static boolean systemTopic(AppMessage message) {
        return message.getTopic() != null && message.getTopic().startsWith("~");
    }

    /**
     * The pre-pass over the eligible candidates on the node's pool, the calling thread included; null when there are
     * too few of them. A candidate whose verdicts threw has no entry. A JVM-fatal error, and a failure to submit a
     * helper, propagate once every helper that was started has stopped.
     */
    private Prejudged[] prePass(List<AppMessage> candidates, Judge judge, Machine machine) {
        int[] eligible = new int[candidates.size()];
        int count = 0;
        for (int i = 0; i < candidates.size(); i++) {
            if (!systemTopic(candidates.get(i))) {
                eligible[count++] = i;
            }
        }
        if (count < minCandidates) {
            return null;
        }
        prePasses.incrementAndGet();
        Prejudged[] prejudged = new Prejudged[candidates.size()];
        int total = count;
        AtomicInteger next = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> fatal = new AtomicReference<>();
        Runnable work = () -> {
            int claimed;
            while (!stop.get() && (claimed = next.getAndIncrement()) < total) {
                int index = eligible[claimed];
                try {
                    prejudged[index] = prejudge(candidates.get(index), judge, machine);
                } catch (Throwable failure) {
                    if (jvmFatal(failure)) {
                        fatal.compareAndSet(null, failure);
                        stop.set(true);
                        return;
                    }
                    failures.incrementAndGet();
                }
            }
        };
        List<FutureTask<Void>> helpers = new ArrayList<>();
        boolean completed = false;
        try {
            Executor pool = executor.get();
            for (int helper = 1; helper < threads && helper < total; helper++) {
                FutureTask<Void> task = new FutureTask<>(work, null);
                try {
                    pool.execute(task);
                } catch (RejectedExecutionException busy) {
                    break; // no idle worker: the calling thread keeps the rest
                }
                helpers.add(task); // accepted: joined below whatever happens next
            }
            work.run();
            completed = true;
        } finally {
            if (!completed) {
                stop.set(true); // a submission failed: no new claims, then wait for every accepted helper
            }
            joinAll(helpers, stop);
        }
        Throwable fatalFailure = fatal.get();
        if (fatalFailure instanceof Error error) {
            throw error;
        }
        if (failures.get() > 0) {
            prePassFailures.addAndGet(failures.get());
            log.warn("Parallel admission pre-pass failed for {} of {} candidates; judging them in order",
                    failures.get(), total);
        }
        return prejudged;
    }

    private static Prejudged prejudge(AppMessage message, Judge judge, Machine machine) {
        TopicRegistryKernel.Verdict verdict = judge.judge(message, Set.of());
        return new Prejudged(verdict, verdict.allowed() ? machine.admit(verdict.machineMessage()) : null);
    }

    /** Waits for every helper; an interrupt stops further claims and is restored once all have stopped. */
    private static void joinAll(List<FutureTask<Void>> helpers, AtomicBoolean stop) {
        boolean interrupted = false;
        for (FutureTask<Void> helper : helpers) {
            while (true) {
                try {
                    helper.get();
                    break;
                } catch (InterruptedException interrupt) {
                    interrupted = true;
                    stop.set(true);
                } catch (ExecutionException unexpected) {
                    break; // the work catches every failure itself
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A failure that ends the pre-pass. A {@link StackOverflowError} is not one: a message can cause it, and it depends
     * on the thread's stack, so the candidate is judged again in place and throws, if at all, at its serial position.
     */
    @SuppressWarnings("removal")
    private static boolean jvmFatal(Throwable failure) {
        return failure instanceof VirtualMachineError && !(failure instanceof StackOverflowError)
                || failure instanceof ThreadDeath;
    }
}
