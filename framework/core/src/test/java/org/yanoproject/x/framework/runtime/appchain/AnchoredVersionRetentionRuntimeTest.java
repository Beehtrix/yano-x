package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 T21 (D9, I14), scaled down: with a trie-version window smaller than the distance to the anchors, pruning
 * keeps the version of every anchored height from the latest L1-stable anchor on (the stable anchor and every pending
 * one) and prunes the versions between them and the window. With a stable anchor at 3 and a pending anchor at 6
 * (the ADR's 100 and 200): a proof at 6 is served before 6 is stable; after an L1 rollback of 6, a proof at 3 is
 * served; when 6 is promoted to stable after it left the window, its version is still there, and 3 is released.
 */
@Timeout(60)
class AnchoredVersionRetentionRuntimeTest {
    private static final int BLOCKS = 12;

    @TempDir
    Path directory;

    /** While set, the stable anchored height or the anchored heights fail to read (as a failed ledger read would). */
    private final AtomicReference<RuntimeException> stableReadFailure = new AtomicReference<>();
    private final AtomicReference<RuntimeException> anchoredReadFailure = new AtomicReference<>();

    @Test
    void aPendingAnchorIsServedBeforeItIsStableAndKeptWhenPromotedAfterLeavingTheWindow() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{1, 3, 6});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("promotion", stable, anchored, events);
        try {
            fill(runtime);

            // Window [11, 12]; anchors 3 (stable) and 6 (pending) pinned; 1 is older than the stable anchor.
            assertThat(runtime.pruneStateProofsBefore(11)).isPositive();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(11);
            assertRetained(runtime, 3, 6, 11, 12);
            assertThat(pruningStatus(runtime).get("pinnedHeights")).isEqualTo(List.of(3L, 6L));
            assertThat(storageStatus(runtime).get("pinnedHeights")).isEqualTo(List.of(3L, 6L));

            // A state proof at the pending anchor, against its own root, before it is stable.
            var atPending = runtime.stateProofEnvelopeAtHeight(6, FinalizedBlockMessageRootIndex.blockKey(6));
            assertThat(atPending).isPresent();
            assertThat(atPending.orElseThrow().proof().snapshot().stateRoot())
                    .isEqualTo(runtime.block(6).orElseThrow().stateRoot());
            assertThat(runtime.stateProofEnvelopeAtHeight(5, FinalizedBlockMessageRootIndex.blockKey(5)))
                    .isEmpty();

            // 6 becomes L1-stable after it left the window: its version is still there; 3 is no longer needed.
            stable.set(6);
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 6, 11, 12);
            assertThat(runtime.stateRetained(3)).isFalse();
            assertThat(runtime.stateProofEnvelopeAtHeight(6, FinalizedBlockMessageRootIndex.blockKey(6)))
                    .isPresent();
        } finally {
            runtime.close();
            events.close();
        }

        // The pins are durable: after a restart the pinned version is still served and nothing else came back.
        SimpleEventBus restartEvents = new SimpleEventBus();
        AppLedgerRuntime restarted = runtime("promotion", stable, anchored, restartEvents);
        try {
            restarted.start();
            assertRetained(restarted, 6, 11, 12);
            assertThat(storageStatus(restarted).get("pinnedHeights")).isEqualTo(List.of(6L));
            assertThat(restarted.stateProofEnvelopeAtHeight(6, FinalizedBlockMessageRootIndex.blockKey(6)))
                    .isPresent();
        } finally {
            restarted.close();
            restartEvents.close();
        }
    }

    @Test
    void anL1RollbackOfThePendingAnchorStillFindsTheStableAnchorsRoot() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3, 6});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("rollback", stable, anchored, events);
        try {
            fill(runtime);
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 3, 6, 11, 12);

            // L1 rolls back the anchor at 6: the journal no longer names it. The stable anchor's root is still served;
            // the held pin at 6 stays until a stable anchor passes it.
            anchored.set(new long[]{3});
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 3, 6, 11, 12);
            assertThat(runtime.stateProofEnvelopeAtHeight(3, FinalizedBlockMessageRootIndex.blockKey(3)))
                    .isPresent();

            stable.set(11);
            anchored.set(new long[]{11});
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 11, 12);

            // A pin cannot bring back a version that was pruned: 6 is anchored again, but its version is gone.
            stable.set(0);
            anchored.set(new long[]{3, 6, 11});
            runtime.pruneStateProofsBefore(11);
            assertThat(runtime.stateRetained(6)).isFalse();
            assertThat(storageStatus(runtime).get("pinnedHeights")).isEqualTo(List.of());
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * I14: a co-signer registers its target, then asks, under the state lock, whether the version is stored. A pass
     * that read its pins before the registration has, by then, recorded its pruned set: the answer is never "stored"
     * for a version that pass removes.
     */
    @Test
    void aTargetRegisteredDuringAPassIsNeverReportedStoredAndThenPruned() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3});
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicReference<Boolean> reportedStored = new AtomicReference<>();
        java.util.concurrent.CountDownLatch registered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch checked = new java.util.concurrent.CountDownLatch(1);
        AppLedgerRuntime[] self = new AppLedgerRuntime[1];
        Thread[] cosigner = new Thread[1];
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config(Map.of(StorageTierSettings.RETAIN_HEIGHTS, "2")),
                424242, events, null, directory.resolve("cosign-during-pass").toString(),
                PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass())) {
            @Override
            protected long stableAnchoredHeight() {
                return stable.get();
            }

            @Override
            protected long[] anchoredHeights(long stableAnchorHeight) {
                long[] readNow = anchored.get().clone();
                if (armed.compareAndSet(true, false)) {
                    // Right after this read, a member co-signs target 6: it registers 6, then checks its version.
                    cosigner[0] = Thread.ofPlatform().start(() -> {
                        anchored.set(new long[]{3, 6});
                        registered.countDown();
                        reportedStored.set(self[0].ledger.stateRetainedNow(6));
                        checked.countDown();
                    });
                    awaitLatch(registered, 20_000);
                    // Give the check the chance to finish before the pass goes on.
                    awaitLatch(checked, 500);
                }
                return readNow;
            }
        };
        self[0] = runtime;
        try {
            fill(runtime);
            armed.set(true);
            runtime.pruneStateProofsBefore(11);
            cosigner[0].join(20_000);

            assertThat(reportedStored.get()).isNotNull();
            assertThat(!reportedStored.get() || runtime.stateRetained(6))
                    .as("reported stored (%s), retained after the pass (%s)", reportedStored.get(),
                            runtime.stateRetained(6))
                    .isTrue();
            assertThat(runtime.stateRetained(3)).isTrue();
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * I14: a pin held at or above the stable anchor survives a restart after which no source names it any more (a
     * co-signed target is no longer in memory), and a later prune keeps it until a stable anchor passes it.
     */
    @Test
    void aHeldPinSurvivesARestartAndTheNextPrune() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3, 6});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("held-restart", stable, anchored, events);
        try {
            fill(runtime);
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 3, 6, 11, 12);
        } finally {
            runtime.close();
            events.close();
        }

        anchored.set(new long[]{3});
        SimpleEventBus restartEvents = new SimpleEventBus();
        AppLedgerRuntime restarted = runtime("held-restart", stable, anchored, restartEvents);
        try {
            restarted.start();
            restarted.pruneStateProofsBefore(11);
            assertRetained(restarted, 3, 6, 11, 12);

            stable.set(11);
            restarted.pruneStateProofsBefore(11);
            assertRetained(restarted, 11, 12);
        } finally {
            restarted.close();
            restartEvents.close();
        }
    }

    private static void awaitLatch(java.util.concurrent.CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The scheduled pass applies the same rule: window plus pins, never every version since the stable anchor. */
    @Test
    void theScheduledPassPinsAnchoredVersionsOnly() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3, 6});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("scheduled", stable, anchored, events, Map.of(
                StorageTierSettings.RETAIN_HEIGHTS, "2",
                StorageTierSettings.INTERVAL_SECONDS, "1"));
        try {
            fill(runtime);
            // A pass during the fill can see a lower tip; wait for one after it, whose window starts above 7.
            await(() -> !runtime.stateRetained(7));
            assertThat(runtime.stateRetained(3)).isTrue();
            assertThat(runtime.stateRetained(6)).isTrue();
            assertThat(runtime.stateRetained(4)).isFalse();
            assertThat(runtime.stateRetained(5)).isFalse();
            assertThat(pruningStatus(runtime).get("degraded")).isEqualTo(false);
            assertThat(((Number) pruningStatus(runtime).get("stableAnchorHeight")).longValue()).isEqualTo(3);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * A shutdown interrupts a running scheduled pass: that is a stop, not a failure. Pruning is not degraded, the pass
     * is not recorded as completed, and the next pass runs it in full and records when it ended (the next start
     * schedules its first pass from that time).
     */
    @Test
    void aScheduledPassThatAStopInterruptsIsNotAFailure() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("stopped-pass", new AtomicLong(3), new AtomicReference<>(new long[]{3}),
                events);
        try {
            fill(runtime);
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) runtime.ledger.stateBackend();
            backend.pruneHook = phase -> Thread.currentThread().interrupt();
            try {
                runtime.proofPruningTickForTesting();
            } finally {
                backend.pruneHook = null;
                Thread.interrupted();
            }

            assertThat(pruningStatus(runtime).get("degraded")).isEqualTo(false);
            assertThat(pruningStatus(runtime).containsKey("failure")).isFalse();
            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isZero();
            assertThat(runtime.ledger.mpfProofGcCompletedAtMillis()).isZero();

            runtime.proofPruningTickForTesting();

            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isPositive();
            assertThat(runtime.ledger.mpfProofGcCompletedAtMillis()).isPositive();
            assertRetained(runtime, 3, 11, 12);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * I14: a scheduled pass whose anchored heights cannot be read (an unreadable journal, or one that lost the stable
     * anchor) is deferred: it deletes nothing, moves neither the watermark nor the pins, is not recorded as completed
     * and does not degrade pruning. The status says why. The next pass that reads them runs in full.
     */
    @Test
    void aScheduledPassThatCannotReadTheAnchoredHeightsIsDeferredAndTheNextOneRuns() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("deferred", new AtomicLong(3), new AtomicReference<>(new long[]{3, 6}),
                events);
        try {
            fill(runtime);
            runtime.proofPruningTickForTesting();
            assertRetained(runtime, 3, 6, 11, 12);
            long completedAt = ((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue();
            assertThat(completedAt).isPositive();
            addBlocks(runtime, 2);

            anchoredReadFailure.set(new IllegalStateException("the anchor confirmation journal is unreadable"));
            runtime.proofPruningTickForTesting();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(11);
            assertRetained(runtime, 3, 6, 11, 12);
            Map<?, ?> deferred = pruningStatus(runtime);
            assertThat((String) deferred.get("deferred")).contains("journal is unreadable");
            assertThat(deferred.get("degraded")).isEqualTo(false);
            assertThat(((Number) deferred.get("lastCompletedAt")).longValue()).isEqualTo(completedAt);
            assertThat(deferred.get("requestedPins")).isEqualTo(List.of(3L, 6L));
            assertThat(deferred.get("pinnedHeights")).isEqualTo(List.of(3L, 6L));

            // The operator call reports the deferral, not "nothing to prune".
            assertThatThrownBy(() -> runtime.pruneStateProofsBefore(13))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deferred")
                    .hasMessageContaining("journal is unreadable");
            assertThat(runtime.oldestProvableHeight()).isEqualTo(11);

            anchoredReadFailure.set(null);
            runtime.proofPruningTickForTesting();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(13);
            assertRetained(runtime, 3, 6);
            Map<?, ?> resumed = pruningStatus(runtime);
            assertThat(resumed.containsKey("deferred")).isFalse();
            assertThat(((Number) resumed.get("lastCompletedAt")).longValue()).isGreaterThanOrEqualTo(completedAt);
            assertThat(((Number) resumed.get("lastRetainFrom")).longValue()).isEqualTo(13);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * A failed read of the stable anchored height (for example a transient ledger read error) defers that pass only:
     * pruning is not degraded, and the next scheduled pass runs once the read works again, without a restart.
     */
    @Test
    void aTransientReadFailureDoesNotDisableLaterScheduledPasses() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("transient", new AtomicLong(3), new AtomicReference<>(new long[]{3}),
                events);
        try {
            fill(runtime);
            stableReadFailure.set(new RuntimeException("org.rocksdb.RocksDBException: transient read failure"));
            runtime.proofPruningTickForTesting();
            runtime.proofPruningTickForTesting();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(1);
            assertThat(pruningStatus(runtime).get("degraded")).isEqualTo(false);
            assertThat(pruningStatus(runtime).containsKey("failure")).isFalse();
            assertThat((String) pruningStatus(runtime).get("deferred")).contains("transient read failure");
            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isZero();

            stableReadFailure.set(null);
            runtime.proofPruningTickForTesting();
            assertRetained(runtime, 3, 11, 12);
            assertThat(pruningStatus(runtime).containsKey("deferred")).isFalse();
            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isPositive();
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * A scheduled pass reads its height before it takes the pruning lock. An operator prune that moves the watermark
     * past that height in between leaves the pass nothing to do: it prunes nothing and does not degrade pruning.
     */
    @Test
    void aScheduledPassOvertakenByAnOperatorPruneDoesNotDegrade() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("overtaken", new AtomicLong(3), new AtomicReference<>(new long[]{3}),
                events);
        try {
            fill(runtime);
            addBlocks(runtime, 2);
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) runtime.ledger.stateBackend();
            // The tick asks for 13 (tip 14, window 2); an operator prune to 14 gets the lock first.
            backend.beforePruneLockHook = () -> {
                backend.beforePruneLockHook = null;
                assertThat(runtime.pruneStateProofsBefore(14)).isPositive();
            };
            runtime.proofPruningTickForTesting();
            assertThat(backend.beforePruneLockHook).as("the operator prune ran first").isNull();

            assertThat(runtime.oldestProvableHeight()).isEqualTo(14);
            assertThat(runtime.stateRetained(3)).isTrue();
            assertThat(pruningStatus(runtime).get("degraded")).isEqualTo(false);
            assertThat(pruningStatus(runtime).containsKey("failure")).isFalse();
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * A pass that returns before it reads the pins (here: an export lease holds the window) leaves the deferral
     * reported while the last read failed, and is not recorded as completed.
     */
    @Test
    void aPassThatDoesNotReadThePinsKeepsTheDeferralReported() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("deferral-kept", new AtomicLong(3), new AtomicReference<>(new long[]{3}),
                events);
        try {
            fill(runtime);
            anchoredReadFailure.set(new IllegalStateException("the anchor confirmation journal is unreadable"));
            runtime.proofPruningTickForTesting();
            assertThat((String) pruningStatus(runtime).get("deferred")).contains("journal is unreadable");

            // An export lease at the oldest provable height: the next pass returns before it reads the pins.
            try (StateExporter.Lease lease = runtime.ledger.stateExporter().lease(1, 1_000)) {
                runtime.proofPruningTickForTesting();
                assertThat(lease.active()).isTrue();
            }
            assertThat((String) pruningStatus(runtime).get("deferred")).contains("journal is unreadable");
            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isZero();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(1);

            anchoredReadFailure.set(null);
            runtime.proofPruningTickForTesting();
            assertThat(pruningStatus(runtime).containsKey("deferred")).isFalse();
            assertThat(((Number) pruningStatus(runtime).get("lastCompletedAt")).longValue()).isPositive();
            assertRetained(runtime, 3, 11, 12);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * A diffusion-only node (no sequencer) opens no ledger, so no prune pass is scheduled: pruning neither runs nor
     * degrades.
     */
    @Test
    void aDiffusionOnlyNodeSchedulesNoPrunePass() throws Exception {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 75);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        AppChainConfig diffusionOnly = AppChainConfig.builder("diffusion-only")
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .threshold(1)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(StorageTierSettings.TIER, "archive",
                        StorageTierSettings.INTERVAL_SECONDS, "1",
                        AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
        assertThat(diffusionOnly.sequencingEnabled()).isFalse();
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = new AppLedgerRuntime(diffusionOnly, 424242, events, null,
                directory.resolve("diffusion-only").toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        try {
            runtime.start();
            // A scheduled pass would run within the 1 s interval.
            Thread.sleep(2_500);
            assertThat(pruningStatus(runtime).get("degraded")).isEqualTo(false);
            assertThat(pruningStatus(runtime).containsKey("failure")).isFalse();
            assertThat(((Number) pruningStatus(runtime).get("lastStartedAt")).longValue()).isZero();
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * I14: while the stable anchored height is unknown (0: the 256-entry journal may hold only newer confirmations),
     * a prune retires no pin it already holds; a known stable anchor retires the older ones again.
     */
    @Test
    void anUnknownStableAnchorRetiresNoHeldPin() throws Exception {
        AtomicLong stable = new AtomicLong(0);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3, 6});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("unknown-stable", stable, anchored, events);
        try {
            fill(runtime);
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 3, 6, 11, 12);

            // The journal moved on (3 and 6 left it) and no stable anchor is known: both pins stay.
            anchored.set(new long[]{11, 12});
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 3, 6, 11, 12);
            assertThat(storageStatus(runtime).get("pinnedHeights")).isEqualTo(List.of(3L, 6L));

            stable.set(11);
            runtime.pruneStateProofsBefore(11);
            assertRetained(runtime, 11, 12);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /** D9: a store that pruned does not restart as an archive: the tier would promise versions it no longer holds. */
    /**
     * ADR-076 D1: a store whose trie versions were pruned restarts as an archive (a trie watermark is allowed); one
     * whose block bodies were pruned (a former {@code prune-history} store) does not.
     */
    @Test
    void anArchiveAcceptsATrieWatermarkButNotPrunedBodies() throws Exception {
        AtomicLong stable = new AtomicLong(3);
        AtomicReference<long[]> anchored = new AtomicReference<>(new long[]{3});
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("promote", stable, anchored, events);
        try {
            fill(runtime);
            runtime.pruneStateProofsBefore(11);
        } finally {
            runtime.close();
            events.close();
        }

        SimpleEventBus archiveEvents = new SimpleEventBus();
        AppLedgerRuntime archive = runtime("promote", stable, anchored, archiveEvents,
                Map.of(StorageTierSettings.TIER, "archive"));
        try {
            archive.start();
            assertThat(archive.oldestProvableHeight()).isEqualTo(11);
            assertThat(storageStatus(archive).get("tier")).isEqualTo("archive");
            AppLedgerTestFixtures.pruneBodiesBelow(archive.ledger, 5);
        } finally {
            archive.close();
            archiveEvents.close();
        }

        SimpleEventBus refusedEvents = new SimpleEventBus();
        AppLedgerRuntime refused = runtime("promote", stable, anchored, refusedEvents,
                Map.of(StorageTierSettings.TIER, "archive"));
        try {
            assertThatThrownBy(refused::start)
                    .hasStackTraceContaining("restore from an archive or keep the lower tier");
        } finally {
            refused.close();
            refusedEvents.close();
        }
    }

    /** A backend that keeps every trie version (classic JMT) cannot keep pins through a prune, so it refuses one. */
    @Test
    void aBackendWithoutPrunableVersionsRefusesAnOperatorPrune() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config(Map.of(StorageTierSettings.RETAIN_HEIGHTS, "2"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.CLASSIC_JMT, new byte[32])), 424242,
                events, null, directory.resolve("classic").toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        try {
            fill(runtime);
            assertThatThrownBy(() -> runtime.pruneStateProofsBefore(11))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("keeps every trie version");
            for (long height = 1; height <= BLOCKS; height++) {
                assertThat(runtime.stateRetained(height)).isTrue();
            }
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * ADR-076 D1: the archive tier prunes trie versions like {@code prune-proofs}, by the operator and on its schedule,
     * keeping the window and the anchored versions from the latest L1-stable anchor on.
     */
    @Test
    void theArchiveTierPrunesTrieVersionsLikePruneProofs() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime("archive", new AtomicLong(3), new AtomicReference<>(new long[]{3}),
                events, Map.of(StorageTierSettings.TIER, "archive", StorageTierSettings.RETAIN_HEIGHTS, "2"));
        try {
            fill(runtime);
            assertThat(runtime.pruneStateProofsBefore(11)).isPositive();
            assertRetained(runtime, 3, 11, 12);
            assertThat(storageStatus(runtime).get("tier")).isEqualTo("archive");
            assertThat(storageStatus(runtime).get("trieVersions"))
                    .isEqualTo("window and anchored versions from the latest L1-stable anchor");
            assertThat(pruningStatus(runtime).get("enabled")).isEqualTo(true);
            assertThat((List<?>) storageStatus(runtime).get("warnings")).isEmpty();

            // The scheduled pass runs in the archive tier too.
            for (int index = 0; index < 2; index++) {
                runtime.submit("history", ("more-" + index).getBytes(StandardCharsets.UTF_8));
                int expected = BLOCKS + index + 1;
                await(() -> runtime.tipHeight() >= expected);
            }
            runtime.proofPruningTickForTesting();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(BLOCKS + 1);
            assertThat(runtime.stateRetained(3)).isTrue();
        } finally {
            runtime.close();
            events.close();
        }
    }

    /** ADR-076 D1: on a classic JMT chain the archive tier keeps every version and has no state history archive. */
    @Test
    void aJmtArchiveKeepsEveryVersionWithoutAHistoryArchive() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config(Map.of(StorageTierSettings.TIER, "archive"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.CLASSIC_JMT, new byte[32])), 424242,
                events, null, directory.resolve("classic-archive").toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        try {
            fill(runtime);
            assertThat(storageStatus(runtime).get("trieVersions")).isEqualTo("all (the state backend does not prune)");
            Map<?, ?> history = (Map<?, ?>) storageStatus(runtime).get("history");
            assertThat(history.get("state")).isEqualTo("OFF");
            assertThat((String) history.get("reason")).contains("classic-jmt");
            assertThat(runtime.ledger.stateHistory()).isEmpty();
            for (long height = 1; height <= BLOCKS; height++) {
                assertThat(runtime.stateRetained(height)).isTrue();
            }
        } finally {
            runtime.close();
            events.close();
        }
    }

    private static void assertRetained(AppLedgerRuntime runtime, long... heights) {
        for (long height = 1; height <= BLOCKS; height++) {
            long at = height;
            boolean expected = Arrays.stream(heights).anyMatch(retained -> retained == at);
            assertThat(runtime.stateRetained(height)).as("height %d retained", height).isEqualTo(expected);
        }
    }

    private static void addBlocks(AppLedgerRuntime runtime, int count) throws InterruptedException {
        long tip = runtime.tipHeight();
        for (int index = 0; index < count; index++) {
            runtime.submit("history", ("more-" + tip + "-" + index).getBytes(StandardCharsets.UTF_8));
            long expected = tip + index + 1;
            await(() -> runtime.tipHeight() >= expected);
        }
    }

    private void fill(AppLedgerRuntime runtime) throws InterruptedException {
        runtime.start();
        for (int index = 0; index < BLOCKS; index++) {
            runtime.submit("history", ("message-" + index).getBytes(StandardCharsets.UTF_8));
            int expected = index + 1;
            await(() -> runtime.tipHeight() >= expected);
        }
    }

    private AppLedgerRuntime runtime(String name, AtomicLong stable, AtomicReference<long[]> anchored,
                                     SimpleEventBus events) {
        // A long interval: only the operator path prunes.
        return runtime(name, stable, anchored, events, Map.of(StorageTierSettings.RETAIN_HEIGHTS, "2"));
    }

    private AppLedgerRuntime runtime(String name, AtomicLong stable, AtomicReference<long[]> anchored,
                                     SimpleEventBus events, Map<String, String> storage) {
        return new AppLedgerRuntime(config(storage), 424242, events, null,
                directory.resolve(name).toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass())) {
            @Override
            protected long stableAnchoredHeight() {
                throwIfSet(stableReadFailure);
                return stable.get();
            }

            @Override
            protected long[] anchoredHeights(long stableAnchorHeight) {
                throwIfSet(anchoredReadFailure);
                return anchored.get().clone();
            }
        };
    }

    private static void throwIfSet(AtomicReference<RuntimeException> failure) {
        RuntimeException set = failure.get();
        if (set != null) {
            throw set;
        }
    }

    static Map<?, ?> pruningStatus(AppLedgerRuntime runtime) {
        Map<?, ?> commitment = (Map<?, ?>) runtime.status().get("stateCommitment");
        return (Map<?, ?>) commitment.get("proofPruning");
    }

    static Map<?, ?> storageStatus(AppLedgerRuntime runtime) {
        return (Map<?, ?>) runtime.status().get("storage");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static AppChainConfig config(Map<String, String> storage) {
        return config(storage, TestStateCommitments.MPF);
    }

    private static AppChainConfig config(Map<String, String> storage, StateCommitmentIdentity identity) {
        Map<String, String> settings = new java.util.HashMap<>(storage);
        // These cases prune trie versions, which needs an opt-in tier; the archive cases set theirs.
        settings.putIfAbsent(StorageTierSettings.TIER, "prune-proofs");
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 74);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        return AppChainConfig.builder("anchored-versions")
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(identity)
                .pluginSettings(settings)
                .build();
    }
}
