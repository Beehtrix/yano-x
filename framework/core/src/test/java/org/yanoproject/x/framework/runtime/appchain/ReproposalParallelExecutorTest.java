package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-068 D3 re-proposals under the ADR-067 executor: the leader's and the member's re-execution of the prepared value
 * go through the D8 recheck as a fresh proposal does. A kept executor attempt publishes its diagnostics exactly once,
 * and a forced executor mismatch is applied again serially, counted and trips the node to serial execution.
 */
@Timeout(120)
class ReproposalParallelExecutorTest extends ThreeMemberEngineHarness {
    private final ParallelReferenceMachine[] machines = {
            new ParallelReferenceMachine(), new ParallelReferenceMachine(), new ParallelReferenceMachine()};
    private final ParallelBlockExecution[] executors = new ParallelBlockExecution[3];
    private final ParallelExecution[] parallel = new ParallelExecution[3];

    ReproposalParallelExecutorTest() {
        stateMachineFactory = member -> machines[member];
        engineSetup = (member, engine) -> {
            parallel[member] = new ParallelExecution(4);
            ledgers.get(member).useParallelExecution(parallel[member]);
            engine.useParallelExecution(parallel[member]);
            executors[member] = ParallelBlockExecution.configured(ParallelExecutionMode.ON, 1);
            engine.useParallelBlockExecution(executors[member]);
        };
    }

    @AfterEach
    void closePools() {
        for (ParallelExecution pool : parallel) {
            if (pool != null) pool.close();
        }
    }

    @Test
    void aReproposedBlockKeepsItsExecutorAttemptExactlyOnce() throws Exception {
        AppBlock x = prepareTransfersThenReachViewOne();
        int keptB = machines[B].keptAttempts.size();
        int keptC = machines[C].keptAttempts.size();
        int runsB = machines[B].executorRuns.get();

        awaitReproposal(B); // the leader re-executes X under the executor
        assertThat(machines[B].executorRuns.get()).as("the leader's re-execution ran the executor")
                .isGreaterThan(runsB);
        assertThat(machines[B].keptAttempts).as("the leader keeps its re-execution once").hasSize(keptB + 1);

        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE); // the member re-executes X under the executor
        await("C prepares X in view 1", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(machines[C].keptAttempts).as("the member keeps its re-execution once").hasSize(keptC + 1);

        finishViewOneRound(x);
        assertThat(machines[B].keptAttempts).as("nothing is kept again at commit").hasSize(keptB + 1);
        assertThat(machines[C].keptAttempts).hasSize(keptC + 1);
        for (int member : new int[]{B, C}) {
            assertThat(executors[member].tripped()).isFalse();
            assertThat(executors[member].status()).containsEntry("divergences", 0L);
        }
    }

    @Test
    void aForcedMismatchOnAReproposalIsRetriedSeriallyAndTrips() throws Exception {
        AppBlock x = prepareTransfersThenReachViewOne();
        int keptB = machines[B].keptAttempts.size();
        int keptC = machines[C].keptAttempts.size();
        machines[B].divergentUnderExecutor = true;
        machines[C].divergentUnderExecutor = true;

        awaitReproposal(B);
        assertThat(executors[B].tripped()).as("the leader's executor result differed: rechecked and tripped")
                .isTrue();
        assertThat(executors[B].status()).containsEntry("divergences", 1L);
        assertThat(machines[B].keptAttempts).as("the rechecked attempt is never kept").hasSize(keptB);

        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares X in view 1", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(executors[C].tripped()).isTrue();
        assertThat(executors[C].status()).containsEntry("divergences", 1L);
        assertThat(machines[C].keptAttempts).hasSize(keptC);

        finishViewOneRound(x);
    }

    /**
     * A proposes X (a run of transfers); B and C prepare it under the executor; A forms the prepared certificate and
     * B and C learn it; then B and C time out into view 1, which B leads.
     */
    private AppBlock prepareTransfersThenReachViewOne() throws Exception {
        startGroup();
        engines[A].proposeTick(); // nothing pooled yet: no block
        for (int i = 0; i < 6; i++) {
            pools[A].add(signed(signers.get(A), ParallelReferenceMachine.TRANSFER,
                    ("user" + i + ":merchant:" + (i + 1)).getBytes(StandardCharsets.UTF_8), i + 1));
        }
        AppBlock x = awaitProposal(A);
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("B and C prepare", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE)
                && topics(C).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(B, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate", () -> topics(A).contains(ConsensusCodec.TOPIC_PREPARED));
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("B and C record X", () -> storedPreparedValue(B) != null && storedPreparedValue(C) != null);
        assertThat(machines[B].executorRuns.get()).as("B prepared X under the executor").isPositive();
        installTogether(B, C, 1);
        return x;
    }

    /** B and C finish the view-1 round on X and finalize height 1 with X's state root. */
    private void finishViewOneRound(AppBlock x) throws Exception {
        int fromB = outbox.get(B).size();
        int fromC = outbox.get(C).size();
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the view-1 prepared certificate and commits",
                () -> topicsSince(B, fromB).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(C, B, ConsensusCodec.TOPIC_COMMIT);
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT);
        await("B and C finalize height 1", () -> engines[B].tipHeight() == 1 && engines[C].tipHeight() == 1);
        assertThat(ledgers.get(B).stateRoot()).isEqualTo(x.stateRoot());
        assertThat(ledgers.get(C).stateRoot()).isEqualTo(x.stateRoot());
    }
}
