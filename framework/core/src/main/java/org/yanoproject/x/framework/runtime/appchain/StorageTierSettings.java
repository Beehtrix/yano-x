package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The node's storage tier (ADR-071 D9): node-local and restart-required; it never enters consensus identity.
 *
 * <ul>
 *   <li>{@code archive} keeps every trie version, block body, message id and outcome record;</li>
 *   <li>{@code full} (the default) prunes trie versions below the {@code state.proof-pruning.retain-heights}
 *       window and block bodies below the anchor horizon less {@code retention.keep-blocks}; it keeps message ids,
 *       outcome records and the outcome lookup index forever;</li>
 *   <li>{@code pruned} also drops message ids, the id index and outcome records below that body horizon.</li>
 * </ul>
 *
 * <p>Every tier that prunes trie versions keeps, besides the window, the version of every anchored height from the
 * latest L1-stable anchor onward (I14). The state machine's proof-retention floor
 * ({@code AppStateMachine#proofRetentionFloor}) clamps every prune the same way, from committed state.</p>
 *
 * <p>Trie versions are pruned only by the MPF backend; a {@code classic-jmt} chain keeps every version in every tier
 * and reports it.</p>
 *
 * @param tier                 the configured tier
 * @param retainHeights        the trie-version window
 * @param intervalSeconds      the delay between trie-version pruning passes
 * @param archivePeers         archive nodes the operator names for this chain; without one, a pruning tier reports
 *                             a status warning (Q8)
 * @param trieVersionsPrunable whether the chain's state backend can prune trie versions (MPF only)
 */
record StorageTierSettings(Tier tier, long retainHeights, long intervalSeconds, List<String> archivePeers,
                           boolean trieVersionsPrunable) {
    static final String TIER = "storage.tier";
    static final String ARCHIVE_PEERS = "storage.archive-peers";
    static final String RETAIN_HEIGHTS = "state.proof-pruning.retain-heights";
    static final String INTERVAL_SECONDS = "state.proof-pruning.interval-seconds";
    static final long DEFAULT_RETAIN_HEIGHTS = 10_000;
    static final long DEFAULT_INTERVAL_SECONDS = 3_600;

    /** The storage tiers of ADR-071 D9. */
    enum Tier {
        ARCHIVE, FULL, PRUNED;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Tier parse(String value) {
            String normalized = value == null ? "" : value.trim();
            for (Tier tier : values()) {
                if (tier.wire().equals(normalized)) {
                    return tier;
                }
            }
            throw new IllegalArgumentException(TIER + " must be archive, full or pruned");
        }
    }

    StorageTierSettings {
        archivePeers = List.copyOf(archivePeers);
    }

    static StorageTierSettings from(AppChainConfig config) {
        Map<String, String> settings = config.pluginSettings();
        String configuredTier = settings.get(TIER);
        Tier tier = configuredTier == null ? Tier.FULL : Tier.parse(configuredTier);
        long retainHeights = parsePositive(settings, RETAIN_HEIGHTS, DEFAULT_RETAIN_HEIGHTS);
        long intervalSeconds = parsePositive(settings, INTERVAL_SECONDS, DEFAULT_INTERVAL_SECONDS);
        List<String> archivePeers = Arrays.stream(settings.getOrDefault(ARCHIVE_PEERS, "").split(","))
                .map(String::trim).filter(peer -> !peer.isEmpty()).toList();
        boolean mpf = StateCommitmentProfiles.MPF.id().equals(
                StateCommitmentIdentity.fromSettings(settings).profile().id());
        return new StorageTierSettings(tier, retainHeights, intervalSeconds, archivePeers, mpf);
    }

    /** Whether this node prunes trie versions: a pruning tier on a backend that can. */
    boolean prunesTrieVersions() {
        return tier != Tier.ARCHIVE && trieVersionsPrunable;
    }

    /** Whether this node strips block bodies below the anchor horizon. */
    boolean prunesBodies() {
        return tier != Tier.ARCHIVE;
    }

    /** Whether this node drops message ids, the id index and outcome records below the anchor horizon. */
    boolean prunesIdsAndOutcomes() {
        return tier == Tier.PRUNED;
    }

    /** The first height of the trie-version window at {@code tipHeight}; {@code 0} before the first block. */
    long retainFrom(long tipHeight) {
        if (tipHeight <= 0) {
            return 0;
        }
        return Math.max(1, tipHeight - retainHeights + 1);
    }

    /**
     * {@code requested} clamped to the state machine's proof-retention floor: never above a positive {@code floor},
     * and {@code 0} (prune nothing) for a floor at or below 0. Without a floor, or for a request that already prunes
     * nothing, {@code requested} is unchanged.
     */
    static long clampToRetentionFloor(long requested, OptionalLong floor) {
        if (requested <= 0 || floor.isEmpty()) {
            return requested;
        }
        return floor.getAsLong() <= 0 ? 0 : Math.min(requested, floor.getAsLong());
    }

    /**
     * The anchored heights whose trie versions pruning keeps (I14): every anchored height at or above the latest
     * L1-stable anchor, ascending and distinct. Without a known stable anchor every recorded anchored height counts,
     * since an L1 rollback may restore any of them, and no pin already {@code held} is retired: the journal keeps only
     * its newest entries, so the stable anchor may have left it.
     */
    static long[] pinnedAnchorHeights(long[] anchoredHeights, long stableAnchorHeight, long[] held) {
        java.util.stream.LongStream pins = Arrays.stream(anchoredHeights)
                .filter(height -> height > 0 && height >= stableAnchorHeight);
        if (stableAnchorHeight <= 0) {
            pins = java.util.stream.LongStream.concat(pins, Arrays.stream(held).filter(height -> height > 0));
        }
        return pins.sorted().distinct().toArray();
    }

    /**
     * Refuses a tier that promises more history than the store holds (ADR-071 D9): {@code archive} needs a store
     * that never pruned bodies, history or trie versions, and {@code full} one that never pruned message ids or
     * outcome records. A tier is never raised in place: the missing history comes back only from an archive.
     *
     * @param bodiesPrunedThrough  the body prune cursor ({@code 0} when no body was stripped)
     * @param historyPrunedThrough the history prune cursor ({@code 0} when no id or outcome was dropped)
     * @param oldestProvableHeight the backend's oldest provable height ({@code 0} or {@code 1} when none was pruned)
     */
    void requireStoreHolds(String chainId, long bodiesPrunedThrough, long historyPrunedThrough,
                           long oldestProvableHeight) {
        String missing = null;
        if (tier == Tier.ARCHIVE && (bodiesPrunedThrough > 0 || historyPrunedThrough > 0
                || oldestProvableHeight > 1)) {
            missing = "block bodies through " + bodiesPrunedThrough + ", message ids and outcome records through "
                    + historyPrunedThrough + ", trie versions below " + Math.max(1, oldestProvableHeight);
        } else if (tier == Tier.FULL && historyPrunedThrough > 0) {
            missing = "message ids and outcome records through " + historyPrunedThrough;
        }
        if (missing != null) {
            throw new IllegalStateException("App-chain '" + chainId + "': storage tier " + tier.wire()
                    + " promises history this store has pruned (" + missing
                    + "); restore from an archive or keep the lower tier");
        }
    }

    private static long parsePositive(Map<String, String> settings, String key, long defaultValue) {
        String configured = settings.get(key);
        long value;
        try {
            value = configured == null || configured.isBlank()
                    ? defaultValue : Long.parseLong(configured.trim());
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(key + " must be a positive integer", failure);
        }
        if (value <= 0) {
            throw new IllegalArgumentException(key + " must be a positive integer");
        }
        return value;
    }
}
