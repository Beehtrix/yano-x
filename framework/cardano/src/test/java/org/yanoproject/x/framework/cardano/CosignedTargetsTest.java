package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-071 I14: a co-signing member pins every target it signed while a transaction for it can still confirm. */
class CosignedTargetsTest {

    @Test
    void anOverlappingRoundKeepsTheEarlierTarget() {
        ScriptAnchorService.CosignedTargets targets = new ScriptAnchorService.CosignedTargets();
        targets.add(200);
        // The leader's submission timed out and a new round signs 210 while 200 still awaits inclusion.
        targets.add(210);

        assertThat(targets.heights(100)).containsExactly(200L, 210L);
    }

    @Test
    void aTargetBelowTheStableAnchorIsReleased() {
        ScriptAnchorService.CosignedTargets targets = new ScriptAnchorService.CosignedTargets();
        targets.add(200);
        targets.add(210);

        assertThat(targets.heights(210)).containsExactly(210L);
        assertThat(targets.heights(0)).as("released for good").containsExactly(210L);
    }

    @Test
    void atMostSixteenAreKeptTheLowestDroppedFirst() {
        ScriptAnchorService.CosignedTargets targets = new ScriptAnchorService.CosignedTargets();
        for (long height = 1; height <= 20; height++) {
            targets.add(height * 10);
        }

        assertThat(targets.heights(0)).hasSize(ScriptAnchorService.CosignedTargets.MAX)
                .first().isEqualTo(50L);
        assertThat(targets.heights(0)).last().isEqualTo(200L);
    }
}
