package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-071 D9: the storage tier, its windows, and the anchored versions it keeps (I14). */
class StorageTierSettingsTest {
    @Test
    void defaultsToTheArchiveTierWithATenThousandHeightWindow() {
        StorageTierSettings defaults = StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of()));

        // Pruning is opt-in: by default a node keeps all history.
        assertThat(defaults.tier()).isEqualTo(StorageTierSettings.Tier.ARCHIVE);
        assertThat(defaults.prunesTrieVersions()).isFalse();
        assertThat(defaults.prunesHistory()).isFalse();
        assertThat(defaults.needsArchivePeer()).isFalse();
        assertThat(defaults.retainHeights()).isEqualTo(10_000);
        assertThat(defaults.intervalSeconds()).isEqualTo(3_600);
        assertThat(defaults.markThreads()).isEqualTo(2);
        assertThat(defaults.archivePeers()).isEmpty();
        assertThat(defaults.retainFrom(8_000)).isEqualTo(1);
        assertThat(defaults.retainFrom(10_001)).isEqualTo(2);
        assertThat(defaults.retainFrom(0)).isZero();
        assertThat(AppChainConfig.builder("defaults").signingKeyHex("").build().retentionKeepBlocks())
                .isEqualTo(10_000);
    }

    @Test
    void eachTierNamesWhatItPrunes() {
        StorageTierSettings archive = tier("archive");
        StorageTierSettings proofs = tier("prune-proofs");
        StorageTierSettings history = tier("prune-history");

        assertThat(archive.tier()).isEqualTo(StorageTierSettings.Tier.ARCHIVE);
        assertThat(archive.prunesTrieVersions()).isFalse();
        assertThat(archive.prunesHistory()).isFalse();
        assertThat(archive.needsArchivePeer()).isFalse();

        // prune-proofs keeps every block, so it still serves catch-up from genesis and needs no archive peer.
        assertThat(proofs.tier()).isEqualTo(StorageTierSettings.Tier.PRUNE_PROOFS);
        assertThat(proofs.tier().wire()).isEqualTo("prune-proofs");
        assertThat(proofs.prunesTrieVersions()).isTrue();
        assertThat(proofs.prunesHistory()).isFalse();
        assertThat(proofs.needsArchivePeer()).isFalse();

        assertThat(history.tier()).isEqualTo(StorageTierSettings.Tier.PRUNE_HISTORY);
        assertThat(history.tier().wire()).isEqualTo("prune-history");
        assertThat(history.prunesTrieVersions()).isTrue();
        assertThat(history.prunesHistory()).isTrue();
        assertThat(history.needsArchivePeer()).isTrue();
    }

    @Test
    void aJmtChainKeepsEveryTrieVersionInEveryTier() {
        StorageTierSettings jmt = StorageTierSettings.from(config(StateCommitmentProfiles.CLASSIC_JMT,
                Map.of(StorageTierSettings.TIER, "prune-history")));

        assertThat(jmt.prunesTrieVersions()).isFalse();
        assertThat(jmt.prunesHistory()).isTrue();
    }

    @Test
    void refusesUnknownTiersAndNonPositiveWindows() {
        assertThatThrownBy(() -> tier("Archive"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StorageTierSettings.TIER);
        // The former tier names are gone, with no alias.
        for (String former : new String[]{"full", "pruned", "prune_proofs"}) {
            assertThatThrownBy(() -> tier(former)).as(former)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("archive, prune-proofs or prune-history");
        }
        assertThatThrownBy(() -> tier(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StorageTierSettings.TIER);
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.RETAIN_HEIGHTS, "0"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StorageTierSettings.RETAIN_HEIGHTS);
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.INTERVAL_SECONDS, "-1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StorageTierSettings.INTERVAL_SECONDS);
    }

    @Test
    void markThreadsRangeFromOneToSixteen() {
        for (String threads : new String[]{"1", "8", "16"}) {
            assertThat(StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(StorageTierSettings.MARK_THREADS, threads))).markThreads())
                    .isEqualTo(Integer.parseInt(threads));
        }
        for (String threads : new String[]{"0", "17", "-2", "two"}) {
            assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(StorageTierSettings.MARK_THREADS, threads)))).as(threads)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(StorageTierSettings.MARK_THREADS);
        }
    }

    @Test
    void archivePeersAreAListOfNonBlankEntries() {
        StorageTierSettings settings = StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.ARCHIVE_PEERS, " http://archive-a:7070 , ,http://archive-b:7070")));

        assertThat(settings.archivePeers()).containsExactly("http://archive-a:7070", "http://archive-b:7070");
    }

    /**
     * I14: the anchored heights from the latest L1-stable anchor on are pinned; earlier anchors are not; with no
     * stable anchor every recorded anchor is, since an L1 rollback can restore any of them.
     */
    @Test
    void pinsEveryAnchoredHeightFromTheLatestStableAnchorOn() {
        long[] anchored = {40, 100, 200, 150, 200};

        long[] none = new long[0];
        assertThat(StorageTierSettings.pinnedAnchorHeights(anchored, 100, none)).containsExactly(100, 150, 200);
        assertThat(StorageTierSettings.pinnedAnchorHeights(anchored, 200, none)).containsExactly(200);
        assertThat(StorageTierSettings.pinnedAnchorHeights(anchored, 0, none)).containsExactly(40, 100, 150, 200);
        assertThat(StorageTierSettings.pinnedAnchorHeights(new long[]{0, 7}, 0, none)).containsExactly(7);
        assertThat(StorageTierSettings.pinnedAnchorHeights(none, 50, none)).isEmpty();
        // A known stable anchor retires the pins below it.
        assertThat(StorageTierSettings.pinnedAnchorHeights(anchored, 150, new long[]{20, 40}))
                .containsExactly(150, 200);
    }

    /**
     * I14: while the stable anchored height is unknown (0, for instance when the 256-entry journal holds only newer
     * confirmations), no pin already held is retired; the journal's heights are added to them.
     */
    @Test
    void anUnknownStableAnchorRetiresNoHeldPin() {
        assertThat(StorageTierSettings.pinnedAnchorHeights(new long[]{300, 310}, 0, new long[]{120, 300}))
                .containsExactly(120, 300, 310);
        assertThat(StorageTierSettings.pinnedAnchorHeights(new long[0], 0, new long[]{120})).containsExactly(120);
    }

    /**
     * I14: a pin already held at or above the stable anchor stays when its source no longer names it (a restart, or a
     * journal that moved on); one below the stable anchor is retired.
     */
    @Test
    void aKnownStableAnchorKeepsTheHeldPinsFromItOn() {
        assertThat(StorageTierSettings.pinnedAnchorHeights(new long[]{150, 200}, 150, new long[]{120, 170}))
                .containsExactly(150, 170, 200);
        assertThat(StorageTierSettings.pinnedAnchorHeights(new long[0], 150, new long[]{150})).containsExactly(150);
    }

    /** D9: a tier never promises history the store has pruned; no tier is raised in place. */
    @Test
    void aTierPromisingPrunedHistoryIsRefused() {
        tier("archive").requireStoreHolds("c", 0, 0, 1);
        tier("archive").requireStoreHolds("c", 0, 0, 0);
        tier("prune-proofs").requireStoreHolds("c", 0, 0, 90);
        tier("prune-history").requireStoreHolds("c", 40, 40, 90);
        tier("prune-history").requireStoreHolds("c", 0, 0, 1);

        assertThatThrownBy(() -> tier("archive").requireStoreHolds("c", 40, 0, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("restore from an archive or keep the lower tier");
        assertThatThrownBy(() -> tier("archive").requireStoreHolds("c", 0, 0, 90))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tier("archive").requireStoreHolds("c", 0, 40, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tier("prune-proofs").requireStoreHolds("c", 40, 40, 90))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("storage tier prune-proofs");
        assertThatThrownBy(() -> tier("prune-proofs").requireStoreHolds("c", 40, 0, 90))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tier("prune-proofs").requireStoreHolds("c", 0, 40, 90))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theMachineRetentionFloorClampsAPrune() {
        assertThat(StorageTierSettings.clampToRetentionFloor(90, OptionalLong.empty())).isEqualTo(90);
        assertThat(StorageTierSettings.clampToRetentionFloor(90, OptionalLong.of(40))).isEqualTo(40);
        assertThat(StorageTierSettings.clampToRetentionFloor(90, OptionalLong.of(120))).isEqualTo(90);
        assertThat(StorageTierSettings.clampToRetentionFloor(90, OptionalLong.of(0))).isZero();
        assertThat(StorageTierSettings.clampToRetentionFloor(0, OptionalLong.of(40))).isZero();
    }

    private static StorageTierSettings tier(String tier) {
        return StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(StorageTierSettings.TIER, tier)));
    }

    private static AppChainConfig config(
            org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfile profile,
            Map<String, String> settings) {
        return AppChainConfig.builder("storage-tier-settings")
                .signingKeyHex("")
                .stateCommitmentIdentity(StateCommitmentIdentity.explicit(profile, new byte[32]))
                .pluginSettings(settings)
                .build();
    }
}
