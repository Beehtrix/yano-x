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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The node-local {@code state.mpf-node-cache.max-bytes} setting reaches the backend, and the node status shows it. */
@Timeout(60)
class MpfNodeCacheRuntimeTest {
    @TempDir
    Path directory;

    @Test
    void theConfiguredBoundAndTheCountersAppearInTheNodeStatus() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime(events, "bounded", Map.of(MpfNodeCache.MAX_BYTES_SETTING, "1048576"));
        try {
            runtime.start();
            for (int index = 0; index < 4; index++) {
                runtime.submit("history", ("message-" + index).getBytes(StandardCharsets.UTF_8));
                int expected = index + 1;
                await(() -> runtime.tipHeight() >= expected);
            }
            Map<?, ?> cache = cacheStatus(runtime);
            assertThat(cache.get("enabled")).isEqualTo(true);
            assertThat(cache.get("maxBytes")).isEqualTo(1_048_576L);
            assertThat(((Number) cache.get("admitted")).longValue()).isPositive();
            assertThat(((Number) cache.get("bytes")).longValue()).isPositive().isLessThanOrEqualTo(1_048_576L);
            assertThat(new java.util.HashSet<Object>(cache.keySet())).contains("hits", "misses", "hitRate", "evictions", "entries", "clears");

            // State reads go through the cache: the status's counters grow with them.
            long readsBefore = reads(cache);
            long hitsBefore = ((Number) cache.get("hits")).longValue();
            for (int index = 0; index < 8; index++) {
                runtime.stateValue(("key-" + index).getBytes(StandardCharsets.UTF_8));
            }
            Map<?, ?> after = cacheStatus(runtime);
            assertThat(reads(after)).isGreaterThanOrEqualTo(readsBefore + 8);
            assertThat(((Number) after.get("hits")).longValue()).isGreaterThan(hitsBefore);
        } finally {
            runtime.close();
            events.close();
        }
    }

    @Test
    void zeroDisablesTheCacheAndANegativeBoundFailsStartup() throws Exception {
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = runtime(events, "off", Map.of(MpfNodeCache.MAX_BYTES_SETTING, "0"));
        try {
            runtime.start();
            runtime.submit("history", "one".getBytes(StandardCharsets.UTF_8));
            await(() -> runtime.tipHeight() >= 1);
            Map<?, ?> cache = cacheStatus(runtime);
            assertThat(cache.get("enabled")).isEqualTo(false);
            assertThat(cache.get("entries")).isEqualTo(0L);
        } finally {
            runtime.close();
            events.close();
        }
        assertThatThrownBy(() -> runtime(events, "negative", Map.of(MpfNodeCache.MAX_BYTES_SETTING, "-1")))
                .hasMessageContaining(MpfNodeCache.MAX_BYTES_SETTING);
    }

    private static Map<?, ?> cacheStatus(AppLedgerRuntime runtime) {
        Map<?, ?> commitment = (Map<?, ?>) runtime.status().get("stateCommitment");
        return (Map<?, ?>) commitment.get("mpfNodeCache");
    }

    private static long reads(Map<?, ?> cache) {
        return ((Number) cache.get("hits")).longValue() + ((Number) cache.get("misses")).longValue();
    }

    private AppLedgerRuntime runtime(SimpleEventBus events, String name, Map<String, String> extra) {
        Map<String, String> settings = new HashMap<>(extra);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 76);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        AppChainConfig config = AppChainConfig.builder("node-cache")
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(settings)
                .build();
        return new AppLedgerRuntime(config, 424242, events, new OrderedLogStateMachine(),
                directory.resolve(name).toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
