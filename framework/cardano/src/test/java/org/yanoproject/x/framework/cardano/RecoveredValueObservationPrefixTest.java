package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.SequencedL1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.runtime.appchain.AppChainEngine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-068 D3, fix round (Codex P1): the mandatory prefix check of a re-proposed prepared value verifies each included
 * epoch fact in certified-history mode, so a hole in the local epoch jobs (a member restarted with jobs for epochs 4
 * and 6 but not 5) is UNKNOWN and accepted, while contradicting local evidence stays MISMATCH.
 */
class RecoveredValueObservationPrefixTest {

    @Test
    void recoveredValueVerifiesEpochFactsInCertifiedHistoryMode() {
        List<SequencedL1Observation> included = List.of(new SequencedL1Observation(0, filled(9),
                L1Observation.epoch("epochs", 5, 500, filled(1), new byte[]{5})));
        List<Boolean> modes = new ArrayList<>();
        // The spool's answer for a missing job: MISMATCH when fresh, UNKNOWN in certified-history mode.
        AppChainEngine.L1RefVerdict recovered = AppChainSubsystem.verifyIncludedObservations(included, true,
                sequenced -> AppChainEngine.L1RefVerdict.MISMATCH, (observation, history) -> {
                    modes.add(history);
                    return history ? AppChainEngine.L1RefVerdict.UNKNOWN : AppChainEngine.L1RefVerdict.MISMATCH;
                });
        assertThat(recovered).isEqualTo(AppChainEngine.L1RefVerdict.OK);
        AppChainEngine.L1RefVerdict fresh = AppChainSubsystem.verifyIncludedObservations(included, false,
                sequenced -> AppChainEngine.L1RefVerdict.MISMATCH, (observation, history) -> {
                    modes.add(history);
                    return history ? AppChainEngine.L1RefVerdict.UNKNOWN : AppChainEngine.L1RefVerdict.MISMATCH;
                });
        assertThat(fresh).isEqualTo(AppChainEngine.L1RefVerdict.MISMATCH);
        assertThat(modes).containsExactly(true, false);

        AppChainEngine.L1RefVerdict contradicted = AppChainSubsystem.verifyIncludedObservations(included, true,
                sequenced -> AppChainEngine.L1RefVerdict.OK,
                (observation, history) -> AppChainEngine.L1RefVerdict.MISMATCH);
        assertThat(contradicted).as("contradicting local evidence").isEqualTo(AppChainEngine.L1RefVerdict.MISMATCH);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
