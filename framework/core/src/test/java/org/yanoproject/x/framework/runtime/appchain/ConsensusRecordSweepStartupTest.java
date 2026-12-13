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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** The startup sweep still runs when its first step fires before startup has published RUNNING. */
@Timeout(60)
class ConsensusRecordSweepStartupTest {
    private static final String CHAIN = "sweep-startup";

    @TempDir
    Path directory;

    @Test
    void sweepFiringDuringASlowStartRetriesAndCleansLegacyRecords() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        try {
            long tip;
            AppLedgerRuntime first = runtime(events, false, new AtomicBoolean());
            first.consensusRecordSweepStartDelayMs = 600_000; // this run must not sweep
            try {
                first.start();
                for (int index = 0; index < 4; index++) {
                    byte[] id = HexFormat.of().parseHex(first.submit("orders",
                            ("order-" + index).getBytes(StandardCharsets.UTF_8)));
                    awaitTrue("message " + index + " finalized", () -> first.messageHeight(id).isPresent());
                }
                tip = first.tipHeight();
                // Records as a build without commit-time removal left them, for every committed height.
                AppLedgerStore store = first.ledger;
                for (long height = 1; height <= tip; height++) {
                    store.putVoteLock(height, 0, new byte[32]);
                    store.putVoteLockEnvelope(height, new byte[1_024]);
                    store.metaPutBytesSync("consensus_prepared_value_" + height, new byte[4_096]);
                    store.metaPutBytesSync("consensus_commit_vote_" + height + "_0", new byte[32]);
                }
            } finally {
                first.close();
            }
            assertThat(tip).isGreaterThanOrEqualTo(4);

            // Startup is held well past the sweep's first firing (50 ms), while the lifecycle is still STARTING.
            AtomicBoolean held = new AtomicBoolean();
            AppLedgerRuntime second = runtime(events, true, held);
            second.consensusRecordSweepStartDelayMs = 50;
            try {
                second.start();
                assertThat(held).isTrue();
                long collectible = tip - ConsensusRecordKeys.RETAINED_HEIGHTS;
                awaitTrue("legacy records swept", () -> second.ledger.metaBytes(
                        "consensus_prepared_value_" + collectible) == null);
                for (long height = 1; height <= collectible; height++) {
                    assertThat(second.ledger.metaBytes("vote_lock_env_" + height)).isNull();
                    assertThat(second.ledger.metaBytes("consensus_prepared_value_" + height)).isNull();
                    assertThat(second.ledger.metaBytes("consensus_commit_vote_" + height + "_0")).isNull();
                }
                for (long height = collectible + 1; height <= tip; height++) {
                    assertThat(second.ledger.metaBytes("vote_lock_env_" + height)).isNotNull();
                    assertThat(second.ledger.metaBytes("consensus_prepared_value_" + height)).isNotNull();
                }
            } finally {
                second.close();
            }
        } finally {
            events.close();
        }
    }

    private AppLedgerRuntime runtime(SimpleEventBus events, boolean slowStart, AtomicBoolean held) {
        return new AppLedgerRuntime(config(), 424242, events, null, directory.resolve("ledger").toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass())) {
            @Override
            protected void scheduleIntegration(ScheduledExecutorService exec) {
                if (slowStart) {
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    held.set(true);
                }
            }
        };
    }

    private static AppChainConfig config() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 74);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }
}
