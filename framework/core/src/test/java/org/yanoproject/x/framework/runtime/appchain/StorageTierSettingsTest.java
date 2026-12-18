package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-071 D9, ADR-076 D1: the storage tier, its windows, and the anchored versions it keeps (I14). */
class StorageTierSettingsTest {
    @Test
    void defaultsToTheArchiveTierWithATwoThousandHeightWindow() {
        StorageTierSettings defaults = StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of()));

        // ADR-076 D1: the default archive tier prunes trie versions and keeps a state history archive instead.
        assertThat(defaults.tier()).isEqualTo(StorageTierSettings.Tier.ARCHIVE);
        assertThat(defaults.prunesTrieVersions()).isTrue();
        assertThat(defaults.capturesStateHistory()).isTrue();
        assertThat(defaults.prunesHistory()).isFalse();
        assertThat(defaults.needsArchivePeer()).isFalse();
        assertThat(defaults.retainHeights()).isEqualTo(2_000);
        assertThat(defaults.intervalSeconds()).isEqualTo(3_600);
        assertThat(defaults.markThreads()).isEqualTo(2);
        assertThat(defaults.archivePeers()).isEmpty();
        assertThat(defaults.retainFrom(1_500)).isEqualTo(1);
        assertThat(defaults.retainFrom(2_001)).isEqualTo(2);
        assertThat(defaults.retainFrom(0)).isZero();
        assertThat(defaults.history()).isEqualTo(StateHistorySettings.DEFAULTS);
        assertThat(AppChainConfig.builder("defaults").signingKeyHex("").build().retentionKeepBlocks())
                .isEqualTo(10_000);
    }

    /**
     * A restart neither postpones a due pass by a whole interval nor repeats a recent one: the first pass follows the
     * last completed one by an interval, at least a minute after the start and at most an interval.
     */
    @Test
    void theFirstPassFollowsTheLastCompletedPassAcrossRestarts() {
        StorageTierSettings hourly = tier("prune-proofs");
        long now = 1_800_000_000_000L;

        assertThat(hourly.firstPassDelaySeconds(0, now)).as("no completed pass").isEqualTo(60);
        assertThat(hourly.firstPassDelaySeconds(now - 3 * 3_600_000L, now)).as("overdue").isEqualTo(60);
        assertThat(hourly.firstPassDelaySeconds(now - 600_000L, now)).as("ten minutes ago").isEqualTo(3_000);
        assertThat(hourly.firstPassDelaySeconds(now - 3_570_000L, now)).as("due in 30 s").isEqualTo(60);
        assertThat(hourly.firstPassDelaySeconds(now + 600_000L, now)).as("clock moved back").isEqualTo(3_600);
        StorageTierSettings everySecond = StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.INTERVAL_SECONDS, "1")));
        assertThat(everySecond.firstPassDelaySeconds(0, now)).isEqualTo(1);
        StorageTierSettings longest = StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.INTERVAL_SECONDS, Long.toString(Long.MAX_VALUE))));
        assertThat(longest.firstPassDelaySeconds(now + 1, now)).as("clock back, longest interval")
                .isEqualTo(Long.MAX_VALUE);
        assertThat(longest.firstPassDelaySeconds(now, now)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void thePruneTiersKeepATenThousandHeightWindow() {
        assertThat(tier("prune-proofs").retainHeights()).isEqualTo(10_000);
        assertThat(tier("prune-history").retainHeights()).isEqualTo(10_000);
        assertThat(StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.TIER, "archive", StorageTierSettings.RETAIN_HEIGHTS, "500")))
                .retainHeights()).isEqualTo(500);
    }

    @Test
    void eachTierNamesWhatItPrunes() {
        StorageTierSettings archive = tier("archive");
        StorageTierSettings proofs = tier("prune-proofs");
        StorageTierSettings history = tier("prune-history");

        assertThat(archive.tier()).isEqualTo(StorageTierSettings.Tier.ARCHIVE);
        assertThat(archive.prunesTrieVersions()).isTrue();
        assertThat(archive.capturesStateHistory()).isTrue();
        assertThat(archive.prunesHistory()).isFalse();
        assertThat(archive.needsArchivePeer()).isFalse();

        // prune-proofs keeps every block, so it still serves catch-up from genesis and needs no archive peer.
        assertThat(proofs.tier()).isEqualTo(StorageTierSettings.Tier.PRUNE_PROOFS);
        assertThat(proofs.tier().wire()).isEqualTo("prune-proofs");
        assertThat(proofs.prunesTrieVersions()).isTrue();
        assertThat(proofs.capturesStateHistory()).isFalse();
        assertThat(proofs.prunesHistory()).isFalse();
        assertThat(proofs.needsArchivePeer()).isFalse();

        assertThat(history.tier()).isEqualTo(StorageTierSettings.Tier.PRUNE_HISTORY);
        assertThat(history.tier().wire()).isEqualTo("prune-history");
        assertThat(history.prunesTrieVersions()).isTrue();
        assertThat(history.capturesStateHistory()).isFalse();
        assertThat(history.prunesHistory()).isTrue();
        assertThat(history.needsArchivePeer()).isTrue();
    }

    @Test
    void aJmtChainKeepsEveryTrieVersionInEveryTier() {
        StorageTierSettings jmt = StorageTierSettings.from(config(StateCommitmentProfiles.CLASSIC_JMT,
                Map.of(StorageTierSettings.TIER, "prune-history")));
        StorageTierSettings jmtArchive = StorageTierSettings.from(config(StateCommitmentProfiles.CLASSIC_JMT,
                Map.of(StorageTierSettings.TIER, "archive")));

        assertThat(jmt.prunesTrieVersions()).isFalse();
        assertThat(jmt.prunesHistory()).isTrue();
        // ADR-076 D1: a classic-jmt archive keeps every version and has no state history archive.
        assertThat(jmtArchive.prunesTrieVersions()).isFalse();
        assertThat(jmtArchive.capturesStateHistory()).isFalse();
    }

    /** ADR-076 D3, D4: the history settings, in MiB, with their defaults and bounds. */
    @Test
    void theHistorySettingsParseInMebibytes() {
        StateHistorySettings history = StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(
                StateHistorySettings.QUEUE_MAX_MB, "100", StateHistorySettings.MIN_FREE_MB, "0",
                StateHistorySettings.MAX_RECORD_MB, "2", StateHistorySettings.DIR, " /data/history "))).history();

        assertThat(history.queueMaxBytes()).isEqualTo(100L << 20);
        assertThat(history.minFreeBytes()).isZero();
        assertThat(history.maxRecordBytes()).isEqualTo(2L << 20);
        assertThat(history.directory("/data/ledger")).isEqualTo(java.nio.file.Path.of("/data/history"));
        assertThat(StateHistorySettings.DEFAULTS.queueMaxBytes()).isEqualTo(16_384L << 20);
        assertThat(StateHistorySettings.DEFAULTS.minFreeBytes()).isEqualTo(4_096L << 20);
        assertThat(StateHistorySettings.DEFAULTS.maxRecordBytes()).isEqualTo(64L << 20);
        assertThat(StateHistorySettings.DEFAULTS.directory("/data/ledger"))
                .isEqualTo(java.nio.file.Path.of("/data/ledger-history"));
        for (String key : new String[]{StateHistorySettings.QUEUE_MAX_MB, StateHistorySettings.MAX_RECORD_MB}) {
            for (String bad : new String[]{"0", "-1", "many"}) {
                assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                        Map.of(key, bad)))).as(key + "=" + bad)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(key);
            }
        }
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StateHistorySettings.MIN_FREE_MB, "-1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StateHistorySettings.MIN_FREE_MB);
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StateHistorySettings.QUEUE_MAX_MB, "10", StateHistorySettings.MAX_RECORD_MB, "64"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StateHistorySettings.QUEUE_MAX_MB + " must be at least "
                        + StateHistorySettings.MAX_RECORD_MB);
    }

    /** ADR-076 D4: the sealing settings, with their defaults and bounds. */
    @Test
    void theSealingSettingsParseWithTheirDefaults() {
        StateHistorySettings history = StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(
                StateHistorySettings.SEGMENT_HEIGHTS, "500", StateHistorySettings.SEGMENT_MAX_MB, "32",
                StateHistorySettings.SEGMENT_MAX_SECONDS, "60", StateHistorySettings.MAX_RECORD_MB, "32")))
                .history();

        assertThat(history.segmentHeights()).isEqualTo(500);
        assertThat(history.segmentMaxBytes()).isEqualTo(32L << 20);
        assertThat(history.segmentMaxSeconds()).isEqualTo(60);
        assertThat(StateHistorySettings.DEFAULTS.segmentHeights()).isEqualTo(10_000);
        assertThat(StateHistorySettings.DEFAULTS.segmentMaxBytes()).isEqualTo(512L << 20);
        assertThat(StateHistorySettings.DEFAULTS.segmentMaxSeconds()).isEqualTo(900);
        for (String key : new String[]{StateHistorySettings.SEGMENT_HEIGHTS, StateHistorySettings.SEGMENT_MAX_MB,
                StateHistorySettings.SEGMENT_MAX_SECONDS}) {
            assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(key, "0")))).as(key).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(key);
        }
        // D4: a record larger than a chunk is a chunk of its own, so max-record-mb is not tied to any other setting.
        assertThat(StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(
                StateHistorySettings.MAX_RECORD_MB, "1024"))).history().maxRecordBytes()).isEqualTo(1024L << 20);
        // H6: a record is one chunk in memory, so max-record-mb is capped at 1024.
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(
                StateHistorySettings.MAX_RECORD_MB, "1025"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StateHistorySettings.MAX_RECORD_MB + " must be at most 1024");
    }

    /** ADR-076 D5, D8: the snapshot settings and the public archive URL, with their defaults and bounds. */
    @Test
    void theSnapshotSettingsAndPublicUrlParse() {
        StateHistorySettings history = StorageTierSettings.from(config(StateCommitmentProfiles.MPF, Map.of(
                StateHistorySettings.SNAPSHOT_EVERY_HEIGHTS, "5000", StateHistorySettings.SNAPSHOT_KEEP, "3",
                StateHistorySettings.PUBLIC_URL, " https://history.example.org/chain ")))
                .history();
        assertThat(history.snapshotEveryHeights()).isEqualTo(5_000);
        assertThat(history.snapshotKeep()).isEqualTo(3);
        assertThat(history.publicUrl()).contains("https://history.example.org/chain");
        assertThat(StateHistorySettings.DEFAULTS.snapshotEveryHeights()).isEqualTo(100_000);
        assertThat(StateHistorySettings.DEFAULTS.snapshotKeep()).isEqualTo(2);
        assertThat(StateHistorySettings.DEFAULTS.publicUrl()).isEmpty();
        for (String key : new String[]{StateHistorySettings.SNAPSHOT_EVERY_HEIGHTS,
                StateHistorySettings.SNAPSHOT_KEEP}) {
            assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(key, "0")))).as(key).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(key);
        }
        for (String url : new String[]{"history.example.org", "ftp://history.example.org", "https://"}) {
            assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(StateHistorySettings.PUBLIC_URL, url)))).as(url)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(StateHistorySettings.PUBLIC_URL);
        }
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

    /**
     * D9, ADR-076 D1: a tier never promises history the store has pruned; no tier is raised in place. A trie-version
     * watermark is allowed in every tier.
     */
    @Test
    void aTierPromisingPrunedHistoryIsRefused() {
        tier("archive").requireStoreHolds("c", 0, 0);
        tier("prune-proofs").requireStoreHolds("c", 0, 0);
        tier("prune-history").requireStoreHolds("c", 40, 40);
        tier("prune-history").requireStoreHolds("c", 0, 0);

        for (String refusing : new String[]{"archive", "prune-proofs"}) {
            assertThatThrownBy(() -> tier(refusing).requireStoreHolds("c", 40, 0)).as(refusing)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("storage tier " + refusing)
                    .hasMessageContaining("restore from an archive or keep the lower tier");
            assertThatThrownBy(() -> tier(refusing).requireStoreHolds("c", 0, 40)).as(refusing)
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> tier(refusing).requireStoreHolds("c", 40, 40)).as(refusing)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** ADR-076 D11: archive-bodies on the archive tier of an MPF chain only; its start checks. */
    @Test
    void theBodyArchiveIsAnArchiveTierSettingWithItsOwnStartChecks() {
        StorageTierSettings bodies = StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StorageTierSettings.TIER, "archive", StateHistorySettings.ARCHIVE_BODIES, "true")));
        assertThat(bodies.archivesBodies()).isTrue();
        assertThat(bodies.needsArchivePeer()).isTrue();
        assertThat(tier("archive").archivesBodies()).isFalse();
        assertThat(tier("archive").needsArchivePeer()).isFalse();
        // A checkpoint of a stripping node (its body cursor) starts it; a pruned history does not.
        bodies.requireStoreHolds("c", 40, 0);
        assertThatThrownBy(() -> bodies.requireStoreHolds("c", 40, 40)).isInstanceOf(IllegalStateException.class);
        // Turned off after a strip: plain archive refuses, naming the setting.
        assertThatThrownBy(() -> tier("archive").requireStoreHolds("c", 40, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(StateHistorySettings.ARCHIVE_BODIES + "=true");
        assertThatThrownBy(() -> tier("prune-proofs").requireStoreHolds("c", 40, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(StateHistorySettings.ARCHIVE_BODIES);

        for (String wrong : new String[]{"prune-proofs", "prune-history"}) {
            assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                    Map.of(StorageTierSettings.TIER, wrong, StateHistorySettings.ARCHIVE_BODIES, "true"))))
                    .as(wrong).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(StateHistorySettings.ARCHIVE_BODIES);
        }
        assertThatThrownBy(() -> StorageTierSettings.from(config(StateCommitmentProfiles.MPF,
                Map.of(StateHistorySettings.ARCHIVE_BODIES, "yes"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(StateHistorySettings.ARCHIVE_BODIES);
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
