package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-059 D8g §8 bounds and R5's margin, as genesis validation and the doctor apply them. */
class EscapeHatchParametersTest {
    static final long HOUR = 3_600_000;

    @Test
    void theDefaultsAreAdmissibleAtTheDefaultAnchorInterval() {
        assertThat(EscapeHatchParameters.refusal(72 * HOUR, 72 * HOUR, 4, HOUR)).isNull();
        assertThat(EscapeHatchParameters.minimumForcedDeadlineMs(4, HOUR)).isEqualTo(10 * (4 * 20_000 + HOUR));
    }

    @Test
    void theBoundsAndTheMarginAreEnforced() {
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR, 0, 0)).isNull();
        assertThat(EscapeHatchParameters.refusal(30 * 24 * HOUR, 30 * 24 * HOUR, 0, 0)).isNull();
        assertThat(EscapeHatchParameters.refusal(24 * HOUR - 1, 24 * HOUR, 0, 0)).contains("forcedDeadlineMs");
        assertThat(EscapeHatchParameters.refusal(30 * 24 * HOUR + 1, 24 * HOUR, 0, 0)).contains("forcedDeadlineMs");
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR - 1, 0, 0)).contains("heartbeatTimeoutMs");
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 30 * 24 * HOUR + 1, 0, 0)).contains("heartbeat");
        // 24 h = 10 x 8,640 s: depth 0 and an anchor interval of 8,640 s fits exactly, one more millisecond does not.
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR, 0, 8_640_000)).isNull();
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR, 0, 8_640_001)).contains("R5");
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR, 432, 0)).isNull();
        assertThat(EscapeHatchParameters.refusal(24 * HOUR, 24 * HOUR, 433, 0)).contains("R5");
    }
}
