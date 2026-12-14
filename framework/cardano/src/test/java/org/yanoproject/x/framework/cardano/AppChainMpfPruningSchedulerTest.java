package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class AppChainMpfPruningSchedulerTest {
    @Test
    void optInSchedulerPrunesOnItsOwnLaneAndReportsStatus(@TempDir Path directory)
            throws Exception {
        try (AppChainSubsystem node = startedNode(directory, "1")) {
            await(() -> node.oldestProvableHeight() >= 3);
            await(() -> pruningLong(node, "lastCompletedAt") > 0);
            // The watermark advances inside a pass before the pass records its retainFrom.
            await(() -> pruningLong(node, "lastRetainFrom") >= 3);

            Map<?, ?> commitment = (Map<?, ?>) node.status().get("stateCommitment");
            Map<?, ?> pruning = (Map<?, ?>) commitment.get("proofPruning");
            assertThat(pruning.get("enabled")).isEqualTo(true);
            assertThat(pruning.get("degraded")).isEqualTo(false);
            assertThat(((Number) pruning.get("lastCompletedAt")).longValue()).isPositive();
            assertThat(((Number) pruning.get("lastRetainFrom")).longValue())
                    .isGreaterThanOrEqualTo(3);
        }
    }

    @Test
    void aJournalMissingEarlierAnchorsDefersPruningUntilCoverageReturns(@TempDir Path directory) throws Exception {
        try (AppChainSubsystem node = startedNode(directory, "3600")) {
            var field = AppLedgerRuntime.class.getDeclaredField("ledger");
            field.setAccessible(true);
            AppLedgerStore ledger = (AppLedgerStore) field.get(node);
            // The first anchor at 1 fell out before the first sweep. Heartbeats at 2 filled the journal.
            var history = IntStream.range(0, AnchorService.ConfirmationHistory.MAX_ENTRIES)
                    .mapToObj(i -> new AnchorService.Confirmation(2, 2, "tx" + i, 10 + i, new byte[32], new byte[32]))
                    .toList();
            for (byte[] journal : List.of(AnchorService.ConfirmationHistory.encode(history),
                    AnchorService.ConfirmationHistory.encode(history.subList(0, 2)), new byte[]{1, 2})) {
                ledger.metaPutAll(Map.of(), Map.of(AnchorService.META_ANCHOR_HISTORY, journal));
                assertThat(node.pruneStateProofsBefore(4)).isZero();
                assertThat(node.stateProofEnvelopeAtHeight(1, FinalizedBlockMessageRootIndex.blockKey(1)))
                        .isPresent();
            }

            var first = new AnchorService.Confirmation(1, 1, "first", 1, new byte[32], new byte[32]);
            ledger.metaPutAll(Map.of(), Map.of(AnchorService.META_ANCHOR_HISTORY,
                    AnchorService.ConfirmationHistory.encode(List.of(first, history.getFirst()))));
            assertThat(node.anchoredHeights(3)).isEmpty();
            assertThat(node.anchoredHeights(2).orElseThrow()).contains(2L);
            node.pruneStateProofsBefore(4);
            assertThat(node.stateRetained(1)).isTrue();
            assertThat(node.stateRetained(2)).isTrue();
            assertThat(node.stateRetained(3)).isFalse();
        }
    }

    private static AppChainSubsystem startedNode(Path directory, String interval) throws Exception {
        byte[] seed = new byte[32];
        java.util.Arrays.fill(seed, (byte) 0x31);
        String publicKey = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        AppChainConfig config = AppChainConfig.builder("scheduled-pruning")
                .signingKeyHex(HexUtil.encodeHexString(seed))
                .memberKeysHex(Set.of(publicKey))
                .proposerKeyHex(publicKey)
                .threshold(1)
                .blockIntervalMs(100)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(
                        "storage.tier", "prune-proofs",
                        "state.proof-pruning.retain-heights", "2",
                        "state.proof-pruning.interval-seconds", interval))
                .build();

        AppChainSubsystem node = new AppChainSubsystem(config, 42, null, null,
                directory.resolve("appchain").toString(), null,
                LoggerFactory.getLogger("scheduled-pruning-test"));
        try {
            node.start();
            for (int index = 0; index < 4; index++) {
                node.submit("history", ("message-" + index)
                        .getBytes(StandardCharsets.UTF_8));
                int expectedHeight = index + 1;
                await(() -> node.tipHeight() >= expectedHeight);
            }
            return node;
        } catch (Throwable failure) {
            node.close();
            throw failure;
        }
    }

    private static void await(java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static long pruningLong(AppChainSubsystem node, String key) {
        Map<?, ?> commitment = (Map<?, ?>) node.status().get("stateCommitment");
        Map<?, ?> pruning = (Map<?, ?>) commitment.get("proofPruning");
        return ((Number) pruning.get(key)).longValue();
    }
}
