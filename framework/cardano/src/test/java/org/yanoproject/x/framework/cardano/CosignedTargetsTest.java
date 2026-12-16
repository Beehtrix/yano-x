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

    /**
     * Fifteen stale targets and a pending 200, then a new round signs 210 while a prune reads the pins at stable
     * anchor 165. In either order, and with the two running concurrently, 200 stays pinned: stale targets go before
     * the cap.
     */
    @Test
    void aStaleSetNeverEvictsALiveTargetWhenANewOneArrives() throws Exception {
        CosignedTargetsTest.assertBothLive(staleWithPending(), true);
        CosignedTargetsTest.assertBothLive(staleWithPending(), false);
        for (int round = 0; round < 2_000; round++) {
            ScriptAnchorService.CosignedTargets targets = staleWithPending();
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            Thread signer = new Thread(() -> {
                awaitQuietly(go);
                targets.add(210);
            });
            Thread pruner = new Thread(() -> {
                awaitQuietly(go);
                targets.heights(165);
            });
            signer.start();
            pruner.start();
            go.countDown();
            signer.join();
            pruner.join();
            assertThat(targets.heights(165)).as("round " + round).containsExactly(200L, 210L);
        }
    }

    private static void assertBothLive(ScriptAnchorService.CosignedTargets targets, boolean readFirst) {
        if (readFirst) {
            targets.heights(165);
            targets.add(210);
        } else {
            targets.add(210);
            targets.heights(165);
        }
        assertThat(targets.heights(165)).containsExactly(200L, 210L);
    }

    private static ScriptAnchorService.CosignedTargets staleWithPending() {
        ScriptAnchorService.CosignedTargets targets = new ScriptAnchorService.CosignedTargets();
        for (long height = 10; height <= 150; height += 10) {
            targets.add(height);
        }
        targets.add(200);
        return targets;
    }

    private static void awaitQuietly(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * An L1 rollback lowers the stable anchor after a read: a target signed then, above the new stable height, stays
     * pinned while its transaction can still confirm.
     */
    @Test
    void aTargetSignedAfterAStableAnchorRollbackIsKept() {
        ScriptAnchorService.CosignedTargets targets = new ScriptAnchorService.CosignedTargets();
        targets.heights(9);
        targets.add(7);

        assertThat(targets.heights(4)).containsExactly(7L);
    }

    /** The set is stored only when it changed; a target the stable anchor passed leaves it with the next write. */
    @Test
    void anUnchangedSetIsNotStoredAgain() {
        java.util.List<long[]> writes = new java.util.ArrayList<>();
        ScriptAnchorService.CosignedTargets targets =
                new ScriptAnchorService.CosignedTargets(new long[]{5}, writes::add);

        targets.add(5);
        assertThat(writes).isEmpty();
        targets.add(7);
        targets.add(7);
        assertThat(writes).hasSize(1);
        assertThat(writes.getLast()).containsExactly(5, 7);

        targets.heights(6);
        targets.add(7);
        assertThat(writes).hasSize(2);
        assertThat(writes.getLast()).containsExactly(7);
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
