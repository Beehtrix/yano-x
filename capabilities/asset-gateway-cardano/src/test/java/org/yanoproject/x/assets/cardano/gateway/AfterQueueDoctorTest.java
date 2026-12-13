package org.yanoproject.x.assets.cardano.gateway;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-066 D8 (Codex N18): the doctor flags after-commit events the payments ledger dropped. */
class AfterQueueDoctorTest {
    @Test
    void theDoctorFlagsANonZeroDropCount() {
        assertThat(ReconciliationTask.afterQueueWarning(0, -1)).isEmpty();
        assertThat(ReconciliationTask.afterQueueWarning(3, 4097)).contains("3 after-commit event(s) were dropped")
                .contains("last id 4097");
    }

    @Test
    void theCommittedHeaderIsReadThroughTheLedgersQuery() {
        byte[] header = TransitionScalars.encode(Map.of("head", 0L, "tail", 4096L, "count", 4096L, "overflow", 2L,
                "lastDroppedId", 4097L));
        CommittedClaims full = new CommittedClaims((path, request) -> path.equals(CommittedClaims.AFTER_QUEUE)
                ? header : new byte[0]);
        assertThat(full.afterQueueDrops()).hasValueSatisfying(drops -> assertThat(drops).containsExactly(2, 4097));
        CommittedClaims none = new CommittedClaims((path, request) -> new byte[0]);
        assertThat(none.afterQueueDrops()).hasValueSatisfying(drops -> assertThat(drops).containsExactly(0, -1));
    }
}
