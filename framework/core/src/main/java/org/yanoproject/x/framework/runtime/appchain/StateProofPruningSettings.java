package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.Map;
import java.util.OptionalLong;

/**
 * Node-local, restart-required proof-retention policy. It never enters consensus identity.
 *
 * <p>{@code l1StableAnchorFloor} (ADR-059 framework addition 2, D8b, D8h §5) keeps every
 * proof from the latest L1-stable anchor height onward:
 * {@code retainFrom = min(tip-derived retention, latest L1-stable anchor height)}. While no
 * anchor is L1-stable yet, nothing is pruned.</p>
 *
 * <p>The state machine's proof-retention floor ({@code AppStateMachine#proofRetentionFloor}) clamps every prune the
 * same way, from committed state: proofs at or above it are never deleted. It is node-local too.</p>
 */
record StateProofPruningSettings(boolean enabled, long retainHeights, long intervalSeconds,
                                 boolean l1StableAnchorFloor) {
    static final String ENABLED = "state.proof-pruning.enabled";
    static final String RETAIN_HEIGHTS = "state.proof-pruning.retain-heights";
    static final String INTERVAL_SECONDS = "state.proof-pruning.interval-seconds";
    static final String L1_STABLE_ANCHOR_FLOOR = "state.proof-pruning.l1-stable-anchor-floor";
    static final long DEFAULT_RETAIN_HEIGHTS = 10_000;
    static final long DEFAULT_INTERVAL_SECONDS = 3_600;

    static StateProofPruningSettings from(AppChainConfig config) {
        Map<String, String> settings = config.pluginSettings();
        boolean enabled = Boolean.parseBoolean(settings.getOrDefault(ENABLED, "false"));
        long retainHeights = parsePositive(settings, RETAIN_HEIGHTS,
                DEFAULT_RETAIN_HEIGHTS);
        long intervalSeconds = parsePositive(settings, INTERVAL_SECONDS,
                DEFAULT_INTERVAL_SECONDS);
        String floor = settings.getOrDefault(L1_STABLE_ANCHOR_FLOOR, "false").trim();
        if (!"true".equalsIgnoreCase(floor) && !"false".equalsIgnoreCase(floor)) {
            throw new IllegalArgumentException(L1_STABLE_ANCHOR_FLOOR + " must be true or false");
        }
        boolean l1StableAnchorFloor = Boolean.parseBoolean(floor);
        if (enabled && !StateCommitmentProfiles.MPF.id().equals(
                StateCommitmentIdentity.fromSettings(settings).profile().id())) {
            throw new IllegalArgumentException(
                    "state.proof-pruning.enabled=true is supported only by mpf-blake2b256-v1");
        }
        return new StateProofPruningSettings(enabled, retainHeights, intervalSeconds,
                l1StableAnchorFloor);
    }

    long retainFrom(long tipHeight) {
        if (tipHeight <= 0) {
            return 0;
        }
        return Math.max(1, tipHeight - retainHeights + 1);
    }

    /**
     * The first height to keep proofs for; {@code 0} means prune nothing. With the
     * L1-stable anchor floor, it never exceeds {@code stableAnchorHeight}, and an absent
     * stable anchor ({@code <= 0}) prunes nothing.
     */
    long retainFrom(long tipHeight, long stableAnchorHeight) {
        long tipDerived = retainFrom(tipHeight);
        if (!l1StableAnchorFloor || tipDerived == 0) {
            return tipDerived;
        }
        return clampToStableAnchor(tipDerived, stableAnchorHeight);
    }

    /**
     * {@code requested} clamped to the L1-stable anchor floor: never above
     * {@code stableAnchorHeight}, and {@code 0} (prune nothing) without a stable anchor.
     */
    static long clampToStableAnchor(long requested, long stableAnchorHeight) {
        if (requested <= 0 || stableAnchorHeight <= 0) {
            return 0;
        }
        return Math.min(requested, stableAnchorHeight);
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

    private static long parsePositive(Map<String, String> settings, String key,
                                      long defaultValue) {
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
