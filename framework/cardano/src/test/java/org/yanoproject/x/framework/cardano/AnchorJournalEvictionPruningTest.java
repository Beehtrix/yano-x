package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.runtime.appchain.AnchorConfirmations;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;

/**
 * ADR-071 I14: an anchored height that leaves the bounded confirmation journal while no L1-stable anchor is known is
 * still pinned by later prunes, also when it was inside the window when the earlier pins were recorded.
 */
@Timeout(120)
class AnchorJournalEvictionPruningTest {
    private static final String CHAIN = "journal-eviction";
    private static final Logger log = LoggerFactory.getLogger(AnchorJournalEvictionPruningTest.class);

    @TempDir
    Path directory;

    private org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity identity;

    @Test
    void anAnchoredHeightThatLeftTheJournalIsStillPinned() throws Exception {
        AppChainConfig config = config();
        // Six blocks; the anchor at 6 confirms; a prune keeps the window [5, 6], so 6 is not a pin below it.
        try (AppChainSubsystem node = node(config)) {
            node.start();
            fill(node, 6);
            identity = node.stateCommitmentIdentity().orElseThrow();
        }
        withStore(store -> journal(store, List.of(confirmation(6, 100))));
        try (AppChainSubsystem node = node(config)) {
            node.start();
            node.pruneStateProofsBefore(5);
            assertThat(node.stateRetained(6)).isTrue();
            assertThat(node.stateRetained(4)).isFalse();
            fill(node, 12);
        }
        // 256 later confirmations (heartbeats at 12) push the anchor at 6 out of the journal; none is L1-stable.
        withStore(store -> {
            List<AnchorConfirmations.Confirmation> history = new ArrayList<>(AnchorConfirmations.decode(
                    store.metaBytes(AnchorConfirmations.META_KEY)));
            for (int index = 0; index < AnchorConfirmations.MAX_ENTRIES; index++) {
                history = AnchorService.appendToHistory(store, history, confirmation(12, 101 + index), 0);
            }
            journal(store, history);
            assertThat(history).noneMatch(entry -> entry.toHeight() == 6);
        });
        try (AppChainSubsystem node = node(config)) {
            node.start();
            node.pruneStateProofsBefore(11);
            assertThat(node.stateRetained(6)).as("anchored height 6 after it left the journal").isTrue();
            assertThat(node.stateRetained(5)).isFalse();
            assertThat(node.stateRetained(11)).isTrue();
        }
    }

    /**
     * At {@code l1.stability-depth} 0 (no L1-stable anchor, as on a node without L1) a journal that rolled over, so
     * its oldest entry starts well above height 1, does not hold scheduled pruning back.
     */
    @Test
    void withoutAStableAnchorARolledOverJournalKeepsScheduledPruning() throws Exception {
        try (AppChainSubsystem node = node(config("3600"))) {
            node.start();
            fill(node, 6);
            identity = node.stateCommitmentIdentity().orElseThrow();
        }
        withStore(store -> {
            List<AnchorConfirmations.Confirmation> history = List.of();
            for (int index = 0; index <= AnchorConfirmations.MAX_ENTRIES; index++) {
                history = AnchorService.appendToHistory(store, history, confirmation(6, 100 + index), 0);
            }
            journal(store, history);
            assertThat(history.getFirst().fromHeight()).isGreaterThan(1);
        });
        try (AppChainSubsystem node = node(config("1"))) {
            node.start();
            fill(node, 12);
            await(() -> node.oldestProvableHeight() >= 11);
            assertThat(node.stateRetained(6)).isTrue();
            assertThat(node.stateRetained(5)).isFalse();
            assertThat(pruning(node).containsKey("deferred")).isFalse();
            assertThat(pruning(node).get("degraded")).isEqualTo(false);
        }
    }

    /**
     * The anchor at 1 confirms, 256 newer anchors push it out of the journal, then L1 rolls back to the anchor at 1's
     * confirmation: the rollback keeps only the entries at or below that slot, so the journal persists empty. The
     * anchor at 1 still stands on L1, and the record of anchors that left the journal (which a rollback does not touch)
     * keeps its version pinned.
     */
    @Test
    void aRollbackThatEmptiesARolledOverJournalStillKeepsTheSurvivingAnchor() throws Exception {
        try (AppChainSubsystem node = node(config("3600"))) {
            node.start();
            fill(node, 6);
            identity = node.stateCommitmentIdentity().orElseThrow();
        }
        withStore(store -> {
            List<AnchorConfirmations.Confirmation> history = List.of(confirmation(1, 100));
            journal(store, history);
            for (int index = 0; index < AnchorConfirmations.MAX_ENTRIES; index++) {
                history = AnchorService.appendToHistory(store, history, confirmation(6, 101 + index), 0);
            }
            journal(store, history);
            assertThat(history).noneMatch(entry -> entry.toHeight() == 1);
            // What AnchorService.rollbackConfirmedHistory(100) persists: the entries at or below slot 100, none.
            journal(store, history.stream().filter(entry -> entry.l1Slot() <= 100).toList());
        });
        try (AppChainSubsystem node = node(config("1"))) {
            node.start();
            fill(node, 12);
            await(() -> node.oldestProvableHeight() >= 11);
            assertThat(node.stateRetained(1)).as("the anchor at 1 that survived the rollback").isTrue();
            assertThat(node.stateRetained(5)).isFalse();
            assertThat(node.stateProofEnvelopeAtHeight(1,
                    org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex.blockKey(1)))
                    .isPresent();
        }
    }

    /**
     * An unreadable journal names no anchor, so a scheduled pass that read it could drop an anchored version: the pass
     * is deferred, deletes nothing and does not degrade pruning. Once the journal reads again, the next scheduled pass
     * runs, without a restart.
     */
    @Test
    void anUnreadableJournalDefersScheduledPruningUntilItReadsAgain() throws Exception {
        try (AppChainSubsystem node = node(config("3600"))) {
            node.start();
            fill(node, 12);
            identity = node.stateCommitmentIdentity().orElseThrow();
        }
        withStore(store -> store.metaPutAll(Map.of(), Map.of(AnchorConfirmations.META_KEY, new byte[]{1, 2})));
        try (AppChainSubsystem node = node(config("1"))) {
            node.start();
            await(() -> pruning(node).containsKey("deferred"));
            assertThat((String) pruning(node).get("deferred")).contains("journal is unreadable");
            assertThat(pruning(node).get("degraded")).isEqualTo(false);
            assertThat(node.oldestProvableHeight()).isEqualTo(1);
            assertThatThrownBy(() -> node.pruneStateProofsBefore(11))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deferred");
            assertThat(node.oldestProvableHeight()).isEqualTo(1);

            ledgerOf(node).metaPutAll(Map.of(), Map.of(AnchorConfirmations.META_KEY,
                    AnchorConfirmations.encode(List.of(confirmation(3, 100)))));
            await(() -> node.oldestProvableHeight() >= 11);
            await(() -> !pruning(node).containsKey("deferred"));
            assertThat(node.stateRetained(3)).isTrue();
            assertThat(node.stateRetained(4)).isFalse();
            assertThat(pruning(node).get("degraded")).isEqualTo(false);
        }
    }

    /**
     * The stable height is read from the journal before the anchored heights. When the journal no longer holds it, an
     * L1 rollback rewound the journal in between and the stable height is stale: the read fails, which defers the
     * pass. An unreadable record of anchors that left the journal fails the same way.
     */
    @Test
    void theAnchoredHeightsFailWhenTheJournalLostTheStableAnchorOrTheRecordIsUnreadable() {
        try (org.yanoproject.x.framework.runtime.appchain.PublishedStateChain chain =
                     new org.yanoproject.x.framework.runtime.appchain.PublishedStateChain(
                             "stale", directory.resolve("stale"), new byte[32])) {
            AppLedgerStore store = chain.store();
            journal(store, List.of(confirmation(3, 100), confirmation(6, 101)));
            assertThat(AnchorService.recordedAnchoredHeights(store, 6)).containsExactlyInAnyOrder(3, 6);
            assertThat(AnchorService.recordedAnchoredHeights(store, 0)).containsExactlyInAnyOrder(3, 6);

            journal(store, List.of(confirmation(3, 100)));
            assertThatThrownBy(() -> AnchorService.recordedAnchoredHeights(store, 6))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no longer holds the L1-stable anchor at height 6");
            assertThat(AnchorService.recordedAnchoredHeights(store, 3)).containsExactly(3);

            store.metaPutAll(Map.of(), Map.of(AnchorService.META_ANCHOR_EARLIER_HEIGHTS, new byte[]{1, 2, 3}));
            assertThatThrownBy(() -> AnchorService.recordedAnchoredHeights(store, 3))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("unreadable");
        }
    }

    /**
     * A recorded height below the store's oldest provable height leaves the record with the next append, also while
     * no L1-stable anchor is known; one at or above it stays.
     */
    @Test
    void recordedHeightsBelowTheProvableWindowAreTrimmed() {
        try (org.yanoproject.x.framework.runtime.appchain.PublishedStateChain chain =
                     new org.yanoproject.x.framework.runtime.appchain.PublishedStateChain(
                             "trim", directory.resolve("trim"), new byte[32])) {
            for (int height = 1; height <= 6; height++) {
                chain.block(List.of("p:k" + height + "=" + height));
            }
            AppLedgerStore store = chain.store();
            store.metaPutAll(Map.of(), Map.of(AnchorService.META_ANCHOR_EARLIER_HEIGHTS,
                    AnchorService.encodeHeights(new long[]{2, 4, 5})));
            chain.pruneBefore(5);

            AnchorService.appendToHistory(store, List.of(), confirmation(6, 100), 0);

            assertThat(AnchorService.earlierAnchoredHeights(store)).containsExactly(5);
        }
    }

    private interface StoreWork {
        void run(AppLedgerStore store) throws Exception;
    }

    private void withStore(StoreWork work) throws Exception {
        AppLedgerStore store = openStore(directory.resolve(CHAIN).toString(), log, identity);
        try {
            work.run(store);
        } finally {
            store.close();
        }
    }

    private static void journal(AppLedgerStore store, List<AnchorConfirmations.Confirmation> history) {
        store.metaPutAll(Map.of(), Map.of(AnchorConfirmations.META_KEY,
                AnchorConfirmations.encode(history)));
    }

    private static AnchorConfirmations.Confirmation confirmation(long height, long slot) {
        byte[] l1Hash = new byte[32];
        Arrays.fill(l1Hash, (byte) (slot % 251 + 1));
        return new AnchorConfirmations.Confirmation(height, height, "tx-" + slot, slot, new byte[32], l1Hash);
    }

    private static Map<?, ?> pruning(AppChainSubsystem node) {
        Map<?, ?> commitment = (Map<?, ?>) node.status().get("stateCommitment");
        return (Map<?, ?>) commitment.get("proofPruning");
    }

    private static AppLedgerStore ledgerOf(AppChainSubsystem node) throws ReflectiveOperationException {
        var field = org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime.class.getDeclaredField("ledger");
        field.setAccessible(true);
        return (AppLedgerStore) field.get(node);
    }

    private AppChainSubsystem node(AppChainConfig config) {
        return new AppChainSubsystem(config, 42, null, null, directory.toString(), null, log);
    }

    private static void fill(AppChainSubsystem node, int tip) throws InterruptedException {
        for (long height = node.tipHeight() + 1; height <= tip; height++) {
            node.submit("history", ("message-" + height).getBytes(StandardCharsets.UTF_8));
            long expected = height;
            await(() -> node.tipHeight() >= expected);
        }
    }

    private static AppChainConfig config() {
        return config("3600");
    }

    private static AppChainConfig config(String intervalSeconds) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 0x37);
        String publicKey = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed))
                .memberKeysHex(Set.of(publicKey))
                .proposerKeyHex(publicKey)
                .threshold(1)
                .blockIntervalMs(50)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(
                        "storage.tier", "prune-proofs",
                        "state.proof-pruning.retain-heights", "2",
                        "state.proof-pruning.interval-seconds", intervalSeconds))
                .build();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
