package org.yanoproject.x.framework.runtime.appchain.parallel;

import java.util.Locale;

/**
 * The node-local executor switch {@code yano.app-chain.execution.parallel.mode} (ADR-067 D11). It is in no digest and
 * changes no result.
 */
public enum ParallelExecutionMode {
    /** Today's code paths; no machine receives an executor (the default). */
    OFF,
    /** Execute both ways, compare, and vote with the serial result; mismatches are counted. */
    SHADOW,
    /** Use the executor; abort to a serial attempt on any failure (D7), recheck serially on a root mismatch (D8). */
    ON;

    /** Parses a setting value; blank means {@link #OFF}. */
    public static ParallelExecutionMode parse(Object configured) {
        if (configured == null || String.valueOf(configured).isBlank()) {
            return OFF;
        }
        String value = String.valueOf(configured).trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "off" -> OFF;
            case "shadow" -> SHADOW;
            case "on" -> ON;
            default -> throw new IllegalArgumentException(
                    "execution.parallel.mode must be off, shadow or on: " + configured);
        };
    }

    /** The setting's spelling. */
    public String settingValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
