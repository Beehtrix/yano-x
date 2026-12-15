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
 *   <li>{@code archive} (the default) keeps every trie version, block body, message id and outcome record;</li>
 *   <li>{@code prune-proofs} prunes trie versions below the {@code state.proof-pruning.retain-heights} window and
 *       keeps block bodies, message ids, outcome records and the outcome lookup index forever, so it still serves
 *       catch-up from genesis;</li>
 *   <li>{@code prune-history} also drops block bodies, message ids, the id index, the query index and outcome
 *       records below the anchor horizon less {@code retention.keep-blocks}.</li>
 * </ul>
 *
 * <p>Pruning is opt-in: only an operator who sets {@code prune-proofs} or {@code prune-history} gives up history.</p>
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
 * @param markThreads          the workers that mark retained trie nodes in a pass, {@value #MIN_MARK_THREADS} to
 *                             {@value #MAX_MARK_THREADS}: more workers mark faster and raise random-read IOPS
 * @param archivePeers         archive nodes the operator names for this chain; without one, a
 *                             {@code prune-history} node, which cannot serve catch-up from genesis, reports a status
 *                             warning (Q8)
 * @param trieVersionsPrunable whether the chain's state backend can prune trie versions (MPF only)
 */
record StorageTierSettings(Tier tier, long retainHeights, long intervalSeconds, int markThreads,
                           List<String> archivePeers, boolean trieVersionsPrunable) {
    static final String TIER = "storage.tier";
    static final String ARCHIVE_PEERS = "storage.archive-peers";
    static final String RETAIN_HEIGHTS = "state.proof-pruning.retain-heights";
    static final String INTERVAL_SECONDS = "state.proof-pruning.interval-seconds";
    static final String MARK_THREADS = "state.proof-pruning.mark-threads";
    static final long DEFAULT_RETAIN_HEIGHTS = 10_000;
    static final long DEFAULT_INTERVAL_SECONDS = 3_600;
    static final int DEFAULT_MARK_THREADS = 2;
    static final int MIN_MARK_THREADS = 1;
    static final int MAX_MARK_THREADS = 16;

    /** The storage tiers of ADR-071 D9. */
    enum Tier {
        ARCHIVE, PRUNE_PROOFS, PRUNE_HISTORY;

        String wire() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        static Tier parse(String value) {
            String normalized = value == null ? "" : value.trim();
            for (Tier tier : values()) {
                if (tier.wire().equals(normalized)) {
                    return tier;
                }
            }
            throw new IllegalArgumentException(TIER + " must be archive, prune-proofs or prune-history");
        }
    }

    StorageTierSettings {
        archivePeers = List.copyOf(archivePeers);
    }

    static StorageTierSettings from(AppChainConfig config) {
        Map<String, String> settings = config.pluginSettings();
        String configuredTier = settings.get(TIER);
        Tier tier = configuredTier == null ? Tier.ARCHIVE : Tier.parse(configuredTier);
        long retainHeights = parsePositive(settings, RETAIN_HEIGHTS, DEFAULT_RETAIN_HEIGHTS);
        long intervalSeconds = parsePositive(settings, INTERVAL_SECONDS, DEFAULT_INTERVAL_SECONDS);
        long markThreads = parsePositive(settings, MARK_THREADS, DEFAULT_MARK_THREADS);
        if (markThreads < MIN_MARK_THREADS || markThreads > MAX_MARK_THREADS) {
            throw new IllegalArgumentException(
                    MARK_THREADS + " must be " + MIN_MARK_THREADS + " to " + MAX_MARK_THREADS);
        }
        List<String> archivePeers = Arrays.stream(settings.getOrDefault(ARCHIVE_PEERS, "").split(","))
                .map(String::trim).filter(peer -> !peer.isEmpty()).toList();
        boolean mpf = StateCommitmentProfiles.MPF.id().equals(
                StateCommitmentIdentity.fromSettings(settings).profile().id());
        return new StorageTierSettings(tier, retainHeights, intervalSeconds, (int) markThreads, archivePeers, mpf);
    }

    /** Whether this node prunes trie versions: a pruning tier on a backend that can. */
    boolean prunesTrieVersions() {
        return tier != Tier.ARCHIVE && trieVersionsPrunable;
    }

    /**
     * Whether this node drops history below the anchor horizon: block bodies, message ids, the id and query indexes
     * and outcome records.
     */
    boolean prunesHistory() {
        return tier == Tier.PRUNE_HISTORY;
    }

    /**
     * Whether this node needs a named archive peer (Q8): a {@code prune-history} node no longer serves catch-up
     * from genesis, while a {@code prune-proofs} node still holds every block.
     */
    boolean needsArchivePeer() {
        return tier == Tier.PRUNE_HISTORY;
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
     * that never pruned bodies, history or trie versions, and {@code prune-proofs} one that never pruned bodies,
     * message ids or outcome records; {@code prune-history} accepts any store. A tier is never raised in place: the
     * missing history comes back only from an archive.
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
        } else if (tier == Tier.PRUNE_PROOFS && (bodiesPrunedThrough > 0 || historyPrunedThrough > 0)) {
            missing = "block bodies through " + bodiesPrunedThrough + ", message ids and outcome records through "
                    + historyPrunedThrough;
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
