package org.yanoproject.x.assets.contracts;

/**
 * The escape-hatch timing rules of ADR-059 D8g, shared by genesis validation and the doctor.
 *
 * <ul>
 *   <li>§8: {@code heartbeatTimeoutMs} and {@code forcedDeadlineMs} are script parameters within
 *       [{@value #MIN_TIMEOUT_MS}, {@value #MAX_TIMEOUT_MS}] ms (24 h to 30 d); the exit-mode thread validator refuses
 *       any other value, so a domain configured outside them could never enter exit mode.</li>
 *   <li>R5: {@code forcedDeadlineMs} is at least {@value #DEADLINE_MARGIN} × (the stability-depth time + the anchor
 *       interval), so an honestly processed request is always recorded and anchored long before trigger (b) opens.
 *       The stability-depth time is the depth in mean L1 block intervals ({@value #L1_BLOCK_INTERVAL_MS} ms).</li>
 * </ul>
 */
public final class EscapeHatchParameters {
    public static final long MIN_TIMEOUT_MS = 24L * 3_600_000;
    public static final long MAX_TIMEOUT_MS = 30L * 24 * 3_600_000;
    public static final long DEFAULT_TIMEOUT_MS = 72L * 3_600_000;
    public static final long DEADLINE_MARGIN = 10;
    /** The mean Cardano L1 block interval. */
    public static final long L1_BLOCK_INTERVAL_MS = 20_000;

    private EscapeHatchParameters() {
    }

    /** The smallest {@code forcedDeadlineMs} R5 admits for this stability depth and anchor interval. */
    public static long minimumForcedDeadlineMs(long stabilityDepth, long anchorIntervalMs) {
        if (stabilityDepth < 0 || anchorIntervalMs < 0) throw new IllegalArgumentException("negative timing");
        return Math.multiplyExact(DEADLINE_MARGIN, Math.addExact(Math.multiplyExact(stabilityDepth,
                L1_BLOCK_INTERVAL_MS), anchorIntervalMs));
    }

    /** Why these parameters are refused (§8 bounds, then R5), or null when they are admissible. */
    public static String refusal(long forcedDeadlineMs, long heartbeatTimeoutMs, long stabilityDepth,
                                 long anchorIntervalMs) {
        if (heartbeatTimeoutMs < MIN_TIMEOUT_MS || heartbeatTimeoutMs > MAX_TIMEOUT_MS) {
            return "heartbeatTimeoutMs " + heartbeatTimeoutMs + " is outside [24 h, 30 d] (ADR-059 D8g §8)";
        }
        if (forcedDeadlineMs < MIN_TIMEOUT_MS || forcedDeadlineMs > MAX_TIMEOUT_MS) {
            return "forcedDeadlineMs " + forcedDeadlineMs + " is outside [24 h, 30 d] (ADR-059 D8g §8)";
        }
        long minimum = minimumForcedDeadlineMs(stabilityDepth, anchorIntervalMs);
        if (forcedDeadlineMs < minimum) {
            return "forcedDeadlineMs " + forcedDeadlineMs + " is below " + minimum + ", 10 x (stability depth "
                    + stabilityDepth + " x " + L1_BLOCK_INTERVAL_MS + " ms + anchor interval " + anchorIntervalMs
                    + " ms) (ADR-059 D8g R5)";
        }
        return null;
    }
}
