package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The state machine's node-local proof-retention floor ({@link AppStateMachine#proofRetentionFloor}, ADR-059 D8g §7):
 * read from committed state before every prune, it clamps the scheduled pass and the operator path alike; a floor
 * below the watermark is a no-op, an unreadable floor keeps everything, and no floor leaves pruning unchanged.
 */
@Timeout(60)
class ProofRetentionFloorRuntimeTest {
    @TempDir
    Path directory;

    /** An ordered log that names {@link #floor} as its retention floor and records the height it was read at. */
    private static final class FlooredLog implements AppStateMachine {
        private final OrderedLogStateMachine delegate = new OrderedLogStateMachine();
        final AtomicReference<OptionalLong> floor = new AtomicReference<>(OptionalLong.empty());
        final AtomicLong readAtHeight = new AtomicLong(-1);
        volatile boolean failing;
        volatile java.util.function.Function<AppStateReader, OptionalLong> racing;

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public AppCapabilityManifest capabilityManifest() {
            return delegate.capabilityManifest();
        }

        @Override
        public Optional<TransitionKernel<?, ?>> transitionKernel() {
            return delegate.transitionKernel();
        }

        @Override
        public List<ProofSubjectProvider> proofSubjectProviders() {
            return delegate.proofSubjectProviders();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            delegate.apply(context, writer, effects);
        }

        @Override
        public OptionalLong proofRetentionFloor(AppStateReader committedState) {
            readAtHeight.set(committedState.committedHeight());
            if (failing) throw new IllegalStateException("unreadable");
            if (racing != null) return racing.apply(committedState);
            return floor.get();
        }
    }

    @Test
    void theScheduledPassKeepsEveryProofFromTheFloorOn() throws Exception {
        FlooredLog machine = new FlooredLog();
        machine.floor.set(OptionalLong.of(3));
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime(machine, events, "scheduled", Map.of(
                StateProofPruningSettings.ENABLED, "true",
                StateProofPruningSettings.RETAIN_HEIGHTS, "1",
                StateProofPruningSettings.INTERVAL_SECONDS, "1"));
        try {
            runtime.start();
            submit(runtime, 6);
            // retain-heights 1 alone would keep only the tip; the floor keeps 3 and above.
            await(() -> runtime.oldestProvableHeight() == 3);
            long settled = pruning(runtime, "lastCompletedAt");
            await(() -> pruning(runtime, "lastCompletedAt") > settled);
            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);
            assertThat(pruning(runtime, "lastRetainFrom")).isEqualTo(3);
            assertThat(pruning(runtime, "retentionFloor")).isEqualTo(3);
            assertThat(machine.readAtHeight.get()).isGreaterThanOrEqualTo(6);

            // A floor below the watermark is a no-op, never a failure; an unreadable one keeps everything.
            machine.floor.set(OptionalLong.of(2));
            long lowered = pruning(runtime, "lastCompletedAt");
            await(() -> pruning(runtime, "lastCompletedAt") > lowered);
            machine.failing = true;
            long failed = pruning(runtime, "lastCompletedAt");
            await(() -> pruning(runtime, "lastCompletedAt") > failed);
            assertThat(pruning(runtime, "lastRetainFrom")).isZero();
            assertThat(pruningMap(runtime).get("degraded")).isEqualTo(false);
            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);

            // Without a floor pruning resumes as configured.
            machine.failing = false;
            machine.floor.set(OptionalLong.empty());
            await(() -> runtime.oldestProvableHeight() == runtime.tipHeight());
            assertThat(pruningMap(runtime).containsKey("retentionFloor")).isFalse();
        } finally {
            runtime.close();
            events.close();
        }
    }

    @Test
    void operatorPruningIsClampedToTheFloor() throws Exception {
        FlooredLog machine = new FlooredLog();
        SimpleEventBus events = new SimpleEventBus();
        // Scheduler off: only the operator path prunes.
        AppLedgerRuntime runtime = runtime(machine, events, "operator", Map.of());
        try {
            runtime.start();
            submit(runtime, 7);
            machine.floor.set(OptionalLong.of(0));
            assertThat(runtime.pruneStateProofsBefore(6)).isZero();
            assertThat(runtime.oldestProvableHeight()).isLessThanOrEqualTo(1);

            machine.floor.set(OptionalLong.of(3));
            runtime.pruneStateProofsBefore(6);
            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);
            machine.floor.set(OptionalLong.of(2));
            assertThat(runtime.pruneStateProofsBefore(6)).isZero();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);
            machine.failing = true;
            assertThat(runtime.pruneStateProofsBefore(6)).isZero();
            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);

            // A request below the floor, or no floor at all, prunes as asked.
            machine.failing = false;
            machine.floor.set(OptionalLong.of(5));
            runtime.pruneStateProofsBefore(4);
            assertThat(runtime.oldestProvableHeight()).isEqualTo(4);
            machine.floor.set(OptionalLong.empty());
            runtime.pruneStateProofsBefore(6);
            assertThat(runtime.oldestProvableHeight()).isEqualTo(6);
        } finally {
            runtime.close();
            events.close();
        }
    }

    /**
     * R3: a prune whose floor read predates a block that records a floor (exit mode) must not prune past it. The
     * interleaving is forced: the first floor read (at the old tip, no floor yet) waits until the next block commits;
     * the backend then reads the floor again under its write lock, at the new tip, and stops at it.
     */
    @Test
    void aFloorCommittedAfterThePrunesFirstReadStillHoldsUnderTheBackendLock() throws Exception {
        FlooredLog machine = new FlooredLog();
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime(machine, events, "race", Map.of());
        java.util.concurrent.ExecutorService pruner = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            runtime.start();
            submit(runtime, 7);
            long trigger = runtime.tipHeight() + 1;
            java.util.concurrent.CountDownLatch firstRead = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch committed = new java.util.concurrent.CountDownLatch(1);
            machine.racing = committedState -> {
                if (committedState.committedHeight() < trigger) {
                    firstRead.countDown();
                    try {
                        committed.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return OptionalLong.empty();
                }
                return OptionalLong.of(3); // the block at the trigger height recorded the floor
            };
            java.util.concurrent.Future<Integer> prune = pruner.submit(() -> runtime.pruneStateProofsBefore(6));
            assertThat(firstRead.await(20, TimeUnit.SECONDS)).isTrue();
            runtime.submit("history", "exit-mode".getBytes(StandardCharsets.UTF_8));
            await(() -> runtime.tipHeight() >= trigger);
            committed.countDown();
            prune.get(20, TimeUnit.SECONDS);

            assertThat(runtime.oldestProvableHeight()).isEqualTo(3);
        } finally {
            pruner.shutdownNow();
            runtime.close();
            events.close();
        }
    }

    @Test
    void theClampNeverRaisesARequestAndKeepsEverythingForAFloorAtOrBelowZero() {
        assertThat(StateProofPruningSettings.clampToRetentionFloor(9, OptionalLong.empty())).isEqualTo(9);
        assertThat(StateProofPruningSettings.clampToRetentionFloor(9, OptionalLong.of(4))).isEqualTo(4);
        assertThat(StateProofPruningSettings.clampToRetentionFloor(3, OptionalLong.of(4))).isEqualTo(3);
        assertThat(StateProofPruningSettings.clampToRetentionFloor(9, OptionalLong.of(0))).isZero();
        assertThat(StateProofPruningSettings.clampToRetentionFloor(0, OptionalLong.of(4))).isZero();
    }

    @Test
    void theDefaultNamesNoFloor() {
        assertThat(new OrderedLogStateMachine().proofRetentionFloor(null)).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private AppLedgerRuntime runtime(AppStateMachine machine, SimpleEventBus events, String name,
                                     Map<String, String> pruning) {
        return new AppLedgerRuntime(config(pruning), 424242, events, machine, directory.resolve(name).toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private static void submit(AppLedgerRuntime runtime, int count) throws Exception {
        for (int index = 0; index < count; index++) {
            runtime.submit("history", ("message-" + index).getBytes(StandardCharsets.UTF_8));
            int expected = index + 1;
            await(() -> runtime.tipHeight() >= expected);
        }
    }

    private static Map<?, ?> pruningMap(AppLedgerRuntime runtime) {
        Map<?, ?> commitment = (Map<?, ?>) runtime.status().get("stateCommitment");
        return (Map<?, ?>) commitment.get("proofPruning");
    }

    private static long pruning(AppLedgerRuntime runtime, String key) {
        return ((Number) pruningMap(runtime).get(key)).longValue();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static AppChainConfig config(Map<String, String> pruning) {
        Map<String, String> settings = new HashMap<>(pruning);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 75);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        return AppChainConfig.builder("retention-floor")
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(settings)
                .build();
    }
}
