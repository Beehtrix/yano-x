package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.WriteBatch;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.runtime.appchain.parallel.BlockExecutor;
import org.yanoproject.x.framework.runtime.appchain.parallel.ExecutionPath;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;

import java.util.List;
import java.util.OptionalLong;

/**
 * Apply-and-commit one block through the FxKernel pipeline against a ledger —
 * the single non-engine entry point used by the conformance harness and
 * tests, so they exercise byte-identical semantics. {@code AppChainEngine}
 * keeps its own structurally different variant because consensus DEFERS the
 * commit (apply at proposal, commit at cert) — any change to the kernel step
 * order must land in both, which the conformance harness itself verifies by
 * comparing roots.
 */
final class FxBlockApplier {

    /** The committed block (state root filled in), its hash, and the kernel result. */
    record Applied(AppBlock block, byte[] blockHash, FxKernel.Result fx,
                   ObservationKernel.Result observations, OutcomeKernel.Result outcomes) {
    }

    private FxBlockApplier() {
    }

    /** Mirrors AppChainEngine.applyBlock + stageFx + commitBlock in one immediate step. */
    static Applied applyAndCommit(AppLedgerStore store, FxKernel kernel,
                                  AppStateMachine machine, AppBlock block) {
        // The effects-only pipeline still runs the shared outcome step (ADR-059 addition 15).
        OutcomeKernel outcomes = new OutcomeKernel();
        return applyAndCommit(store, (candidateMachine, context, state, fxReader, observationReader) -> {
            OptionalLong retention = outcomes.retention(candidateMachine, state);
            OutcomeKernel.Block outcomeBlock = outcomes.begin(candidateMachine, context, state, retention);
            FxKernel.Result effects = kernel.apply(candidateMachine, outcomeBlock.context(), state, fxReader);
            return new SystemInputKernel.Result(effects, ObservationKernel.Result.NONE, outcomeBlock.finish(state));
        }, machine, block);
    }

    /** The effects-only pipeline under the node's parallel block executor (ADR-067 M2). */
    static Applied applyAndCommit(AppLedgerStore store, FxKernel kernel, AppStateMachine machine, AppBlock block,
                                  ParallelBlockExecution parallel) {
        OutcomeKernel outcomes = new OutcomeKernel();
        return applyAndCommit(store, (candidateMachine, context, state, fxReader, observationReader) -> {
            OptionalLong retention = outcomes.retention(candidateMachine, state);
            OutcomeKernel.Block outcomeBlock = outcomes.begin(candidateMachine, context, state, retention);
            FxKernel.Result effects = kernel.apply(candidateMachine, outcomeBlock.context(), state, fxReader);
            return new SystemInputKernel.Result(effects, ObservationKernel.Result.NONE, outcomeBlock.finish(state));
        }, machine, block, parallel);
    }

    static Applied applyAndCommit(AppLedgerStore store, SystemInputKernel kernel,
                                  AppStateMachine machine, AppBlock block) {
        return applyAndCommit(store, kernel::apply, machine, block, ParallelBlockExecution.OFF);
    }

    /**
     * The same, under the node's parallel block executor (ADR-067 M2): the D7 abort-to-serial rule and shadow mode
     * apply as in the engine. With {@code mode = off} it is the path above.
     */
    static Applied applyAndCommit(AppLedgerStore store, SystemInputKernel kernel,
                                  AppStateMachine machine, AppBlock block, ParallelBlockExecution parallel) {
        return applyAndCommit(store, kernel::apply, machine, block, parallel);
    }

    private static Applied applyAndCommit(AppLedgerStore store, Kernel kernel,
                                          AppStateMachine machine, AppBlock block) {
        return applyAndCommit(store, kernel, machine, block, ParallelBlockExecution.OFF);
    }

    private static Applied applyAndCommit(AppLedgerStore store, Kernel kernel, AppStateMachine machine,
                                          AppBlock block, ParallelBlockExecution parallel) {
        Prepared prepared;
        if (!parallel.enabled()) {
            prepared = prepare(store, kernel, machine, block, ExecutionPath.DEFAULT, parallel);
        } else if (parallel.tripped()) {
            prepared = prepare(store, kernel, machine, block, ExecutionPath.SERIAL, parallel);
        } else if (!parallel.engages(machine) || !store.supportsParallelExecutor()) {
            prepared = prepare(store, kernel, machine, block, ExecutionPath.DEFAULT, parallel);
        } else {
            ParallelBlockExecution.Attempt<Prepared> attempt = parallel.apply(block.height(),
                    path -> prepare(store, kernel, machine, block, path, parallel),
                    applied -> applied.applied.stateRoot());
            prepared = attempt.applied();
            if (attempt.executor()) {
                try {
                    prepared.executor.keep(); // ADR-067 D13 P1: the machine publishes this attempt's diagnostics
                } catch (Throwable failure) { // whatever escapes never leaks the batch or the read lock
                    try {
                        prepared.close();
                    } catch (Throwable cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    if (failure instanceof Error error) {
                        throw error;
                    }
                    if (failure instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new IllegalStateException("an attempt-kept action failed", failure);
                }
            }
        }
        try (prepared) {
            store.stageFx(prepared.batch, block.height(), prepared.result.effects());
            store.stageObservations(prepared.batch, block.height(), prepared.result.observations());
            store.stageOutcomes(prepared.batch, block.height(), prepared.result.outcomes());
            byte[] blockHash = AppBlockCodec.blockHash(prepared.applied);
            store.commitBlock(prepared.applied, blockHash, prepared.stateCommit, prepared.batch, List.of());
            return new Applied(prepared.applied, blockHash, prepared.result.effects(),
                    prepared.result.observations(), prepared.result.outcomes());
        } catch (Throwable failure) {
            if (failure instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to apply app block " + block.height(), failure);
        }
    }

    /** Applies the block once on {@code path} to a prepared, uncommitted result; closes everything on failure. */
    private static Prepared prepare(AppLedgerStore store, Kernel kernel, AppStateMachine machine, AppBlock block,
                                    ExecutionPath path, ParallelBlockExecution parallel) {
        FxKernel.FxReader reader = store.fxReader();
        WriteBatch batch = new WriteBatch();
        CandidateState candidate = null;
        StagedStateCommit stateCommit = null;
        try {
            long baseHeight = store.tipHeight();
            byte[] committedRoot = store.stateRoot();
            byte[] baseRoot = committedRoot != null ? committedRoot : new byte[32];
            candidate = path == ExecutionPath.SERIAL
                    ? store.beginSerialCandidate(baseHeight, baseRoot, block.height())
                    : store.stateBackend().beginCandidate(baseHeight, baseRoot, block.height());
            StateCommitmentGuard stateGuard = new StateCommitmentGuard(
                    store.stateCommitmentIdentity());
            stateGuard.apply(block.height(), candidate);
            AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block);
            if (path != ExecutionPath.SERIAL && store.prefetches()) {
                context = context.withPrefetch(candidate::prefetch);
            }
            BlockExecutor executor = null;
            if (path == ExecutionPath.EXECUTOR) {
                ParallelExecution pool = store.parallelExecution();
                executor = parallel.executor(candidate, machine.parallelExecution(), pool.executor(), pool.threads());
                context = context.withParallelExecutor(executor);
            }
            SystemInputKernel.Result result = kernel.apply(
                    machine, context, candidate, reader, store.observationReader());
            if (executor != null && executor.aborted()) {
                throw new ParallelExecutionAbortedException("a parallel run of block " + block.height() + " aborted");
            }
            var staged = candidate.prepare();
            if (!(staged instanceof StagedStateCommit commit)) {
                staged.close();
                throw new IllegalStateException(
                        "authenticated-state backend cannot join the ledger WriteBatch");
            }
            stateCommit = commit;
            byte[] effectiveRoot = stateCommit.stateRoot();
            AppBlock applied = new AppBlock(block.version(), block.chainId(), block.height(),
                    block.consensusContextDigest(), block.view(), block.prevHash(),
                    block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                    block.messagesRoot(), effectiveRoot, block.messages(), block.proposer(),
                    block.justification(), block.cert());
            return new Prepared(applied, stateCommit, batch, result, executor);
        } catch (Throwable failure) {
            if (stateCommit != null) {
                stateCommit.close();
            } else if (candidate != null) {
                candidate.discard();
            }
            batch.close();
            if (failure instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to apply app block " + block.height(), failure);
        }
    }

    /** One applied, uncommitted attempt. */
    private record Prepared(AppBlock applied, StagedStateCommit stateCommit, WriteBatch batch,
                            SystemInputKernel.Result result, BlockExecutor executor) implements AutoCloseable {
        @Override
        public void close() {
            try {
                stateCommit.close();
            } finally {
                batch.close();
            }
        }
    }

    @FunctionalInterface
    private interface Kernel {
        SystemInputKernel.Result apply(AppStateMachine machine,
                                       AppBlockExecutionContext context,
                                       AppStateWriter state,
                                       FxKernel.FxReader reader,
                                       ObservationKernel.Reader observationReader);
    }
}
