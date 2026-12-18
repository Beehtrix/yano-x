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
 * The node's storage tier (ADR-071 D9, amended by ADR-076 D1): node-local and restart-required; it never enters
 * consensus identity.
 *
 * <ul>
 *   <li>{@code archive} (the default) prunes trie versions below its window (default
 *       {@value #DEFAULT_ARCHIVE_RETAIN_HEIGHTS} heights) like {@code prune-proofs}, keeps every block body, message id
 *       and outcome record, and keeps a state history archive instead of the older trie versions: each committed
 *       block's write record is captured into a bounded queue (ADR-076 D2, D3);</li>
 *   <li>{@code prune-proofs} prunes trie versions below the {@code state.proof-pruning.retain-heights} window and
 *       keeps block bodies, message ids, outcome records and the outcome lookup index forever, so it still serves
 *       catch-up from genesis;</li>
 *   <li>{@code prune-history} also drops block bodies, message ids, the id index, the query index and outcome
 *       records below the anchor horizon less {@code retention.keep-blocks}.</li>
 * </ul>
 *
 * <p>Every tier keeps, besides the window, the trie version of every anchored height from the latest L1-stable anchor
 * onward (I14). The state machine's proof-retention floor ({@code AppStateMachine#proofRetentionFloor}) clamps every
 * prune the same way, from committed state.</p>
 *
 * <p>Trie versions are pruned only by the MPF backend; a {@code classic-jmt} chain keeps every version in every tier
 * and reports it, and has no state history archive (the capture is MPF-specific).</p>
 *
 * @param tier                 the configured tier
 * @param retainHeights        the trie-version window
 * @param intervalSeconds      the delay between trie-version pruning passes; a node's first pass follows the last
 *                             completed one by this delay too, across restarts ({@link #firstPassDelaySeconds})
 * @param markThreads          the workers that mark retained trie nodes in a pass, {@value #MIN_MARK_THREADS} to
 *                             {@value #MAX_MARK_THREADS}: more workers mark faster and raise random-read IOPS
 * @param archivePeers         archive nodes the operator names for this chain; without one, a
 *                             {@code prune-history} node, which cannot serve catch-up from genesis, reports a status
 *                             warning (Q8)
 * @param trieVersionsPrunable whether the chain's state backend can prune trie versions (MPF only)
 * @param history              the state history archive's node-local settings (ADR-076)
 */
record StorageTierSettings(Tier tier, long retainHeights, long intervalSeconds, int markThreads,
                           List<String> archivePeers, boolean trieVersionsPrunable, StateHistorySettings history) {
    static final String TIER = "storage.tier";
    static final String ARCHIVE_PEERS = "storage.archive-peers";
    static final String RETAIN_HEIGHTS = "state.proof-pruning.retain-heights";
    static final String INTERVAL_SECONDS = "state.proof-pruning.interval-seconds";
    static final String MARK_THREADS = "state.proof-pruning.mark-threads";
    static final long DEFAULT_RETAIN_HEIGHTS = 10_000;
    /**
     * The {@code archive} tier's default window (ADR-076 Q3): at least two {@code segment-max-seconds} of blocks, so a
     * height stays provable from the node until its write record is sealed; older heights come from the archive.
     */
    static final long DEFAULT_ARCHIVE_RETAIN_HEIGHTS = 2_000;
    static final long DEFAULT_INTERVAL_SECONDS = 3_600;
    static final int DEFAULT_MARK_THREADS = 2;
    static final int MIN_MARK_THREADS = 1;
    static final int MAX_MARK_THREADS = 16;
    /** The least delay from a start to its first pruning pass: the node first catches up and warms its caches. */
    static final long FIRST_PASS_MIN_DELAY_SECONDS = 60;

    /** The storage tiers of ADR-071 D9 (ADR-076 D1). */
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
        java.util.Objects.requireNonNull(history, "history");
    }

    static StorageTierSettings from(AppChainConfig config) {
        Map<String, String> settings = config.pluginSettings();
        String configuredTier = settings.get(TIER);
        Tier tier = configuredTier == null ? Tier.ARCHIVE : Tier.parse(configuredTier);
        long retainHeights = parsePositive(settings, RETAIN_HEIGHTS,
                tier == Tier.ARCHIVE ? DEFAULT_ARCHIVE_RETAIN_HEIGHTS : DEFAULT_RETAIN_HEIGHTS);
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
        StateHistorySettings history = StateHistorySettings.from(settings);
        if (history.archiveBodies() && (tier != Tier.ARCHIVE || !mpf)) {
            // ADR-076 D11: the body archive lives in the state history archive, which only archive on MPF keeps.
            throw new IllegalArgumentException("App-chain '" + config.chainId() + "': "
                    + StateHistorySettings.ARCHIVE_BODIES + " needs " + TIER + " archive on an MPF chain (this node: "
                    + tier.wire() + (mpf ? "" : ", not MPF") + "); remove " + StateHistorySettings.ARCHIVE_BODIES);
        }
        return new StorageTierSettings(tier, retainHeights, intervalSeconds, (int) markThreads, archivePeers, mpf,
                history);
    }

    /**
     * Whether this node strips old message bodies into the state history archive (ADR-076 D11): the {@code archive}
     * tier on MPF with {@code storage.history.archive-bodies}. Only {@code pruneBodiesBelow} runs, never the history
     * prune of {@code prune-history}.
     */
    boolean archivesBodies() {
        return capturesStateHistory() && history.archiveBodies();
    }

    /**
     * The delay from a start to its first pruning pass: one interval after the last completed pass, so a restart
     * neither postpones a due pass by a whole interval nor repeats a recent one. It is at least
     * {@value #FIRST_PASS_MIN_DELAY_SECONDS} seconds and at most one interval (both capped by the interval), also
     * when the clock moved back. A pass a restart stopped, or a node with no completed pass, is due at once.
     *
     * @param lastCompletedAtMillis when the last completed pass ended (epoch milliseconds), {@code 0} for none
     */
    long firstPassDelaySeconds(long lastCompletedAtMillis, long nowMillis) {
        if (lastCompletedAtMillis > 0 && nowMillis <= lastCompletedAtMillis) {
            return intervalSeconds; // the clock moved back, or the pass ended this very millisecond
        }
        long earliest = Math.min(intervalSeconds, FIRST_PASS_MIN_DELAY_SECONDS);
        long dueIn = lastCompletedAtMillis <= 0 ? 0
                : intervalSeconds - Math.floorDiv(nowMillis - lastCompletedAtMillis, 1_000);
        return Math.min(intervalSeconds, Math.max(earliest, dueIn));
    }

    /**
     * Whether this node prunes trie versions: every tier on a backend that can (ADR-076 D1: {@code archive} keeps a
     * state history archive instead of every trie version).
     */
    boolean prunesTrieVersions() {
        return trieVersionsPrunable;
    }

    /**
     * Whether this node captures write records for the state history archive (ADR-076 D1, D3): the {@code archive}
     * tier on the MPF backend. A {@code classic-jmt} chain keeps every trie version instead.
     */
    boolean capturesStateHistory() {
        return tier == Tier.ARCHIVE && trieVersionsPrunable;
    }

    /**
     * Whether this node drops history below the anchor horizon: block bodies, message ids, the id and query indexes
     * and outcome records.
     */
    boolean prunesHistory() {
        return tier == Tier.PRUNE_HISTORY;
    }

    /**
     * Whether this node needs a named archive peer (Q8): a {@code prune-history} node, or an {@code archive} node with
     * the body archive (ADR-076 D11), no longer serves catch-up from genesis, while a {@code prune-proofs} node still
     * holds every block.
     */
    boolean needsArchivePeer() {
        return tier == Tier.PRUNE_HISTORY || archivesBodies();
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
     * The anchored heights whose trie versions pruning keeps (I14): every anchored height and every pin already
     * {@code held} at or above the latest L1-stable anchor, ascending and distinct. Without a known stable anchor every
     * one counts, since an L1 rollback may restore any of them. A held pin is kept whether or not its source still
     * names it (after a restart, or once the bounded journal moved on); only a stable anchor above it retires it.
     */
    static long[] pinnedAnchorHeights(long[] anchoredHeights, long stableAnchorHeight, long[] held) {
        return java.util.stream.LongStream.concat(Arrays.stream(anchoredHeights), Arrays.stream(held))
                .filter(height -> height > 0 && height >= stableAnchorHeight)
                .sorted().distinct().toArray();
    }

    /**
     * Refuses a tier that promises more history than the store holds (ADR-071 D9, ADR-076 D1): {@code archive} and
     * {@code prune-proofs} need a store that never pruned bodies, message ids or outcome records (a former
     * {@code prune-history} store); a trie-version watermark is allowed, since both tiers prune trie versions.
     * {@code prune-history} accepts any store. ADR-076 D11: {@code archive} with {@code storage.history.archive-bodies}
     * accepts a body cursor above 0 (its bodies are in the archive; a checkpoint of such a node starts one too), so
     * turning the setting off after a strip is refused like any store that lacks bodies. A tier is never raised in
     * place: the missing history comes back only from an archive.
     *
     * @param bodiesPrunedThrough  the body prune cursor ({@code 0} when no body was stripped)
     * @param historyPrunedThrough the history prune cursor ({@code 0} when no id or outcome was dropped)
     */
    void requireStoreHolds(String chainId, long bodiesPrunedThrough, long historyPrunedThrough) {
        if (archivesBodies() && historyPrunedThrough == 0) {
            return;
        }
        if (tier != Tier.PRUNE_HISTORY && (bodiesPrunedThrough > 0 || historyPrunedThrough > 0)) {
            // ADR-076 D11: a store whose bodies only were stripped can start an archive node with the body archive.
            String bodiesOnly = tier == Tier.ARCHIVE && historyPrunedThrough == 0
                    ? "; if a state history archive holds them, set " + StateHistorySettings.ARCHIVE_BODIES + "=true"
                    : "";
            throw new IllegalStateException("App-chain '" + chainId + "': storage tier " + tier.wire()
                    + " promises history this store has pruned (block bodies through " + bodiesPrunedThrough
                    + ", message ids and outcome records through " + historyPrunedThrough
                    + "); restore from an archive or keep the lower tier" + bodiesOnly);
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
