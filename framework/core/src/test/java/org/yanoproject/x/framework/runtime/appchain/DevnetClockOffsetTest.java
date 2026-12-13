package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The devnet-only app-block clock offset (ADR-059 M4a drill F12): devnet only, zero or unset means none. */
class DevnetClockOffsetTest {
    static final long YEAR_AND_A_DAY = 366L * 86_400_000L;

    @Test
    void unsetOrZeroIsNoOffsetOnAnyNetwork() {
        assertThat(DevnetClockOffset.from(Map.of(), 764824073L)).isEmpty();
        assertThat(DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING, "0"), 1L)).isEmpty();
        assertThat(DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING, " "), 2L)).isEmpty();
    }

    @Test
    void aDevnetMovesTheBlockClockByTheOffset() {
        OptionalLong offset = DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING,
                Long.toString(YEAR_AND_A_DAY)), DevnetClockOffset.DEVNET_PROTOCOL_MAGIC);
        assertThat(offset).hasValue(YEAR_AND_A_DAY);
        assertThat(DevnetClockOffset.clock(offset.getAsLong(), () -> 1_000L).getAsLong())
                .isEqualTo(1_000L + YEAR_AND_A_DAY);
    }

    @Test
    void anyOtherNetworkRefusesItAndAMalformedValueIsRefused() {
        for (long magic : new long[] {764824073L, 1L, 2L, 4L}) {
            assertThatThrownBy(() -> DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING, "1000"), magic))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("devnet test setting");
        }
        assertThatThrownBy(() -> DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING, "1000",
                "consensus.operating-profile", "standalone-v1"), DevnetClockOffset.DEVNET_PROTOCOL_MAGIC))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("standalone operating profile");
        assertThatThrownBy(() -> DevnetClockOffset.from(Map.of(DevnetClockOffset.SETTING, "a year"), 42L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("whole number");
    }
}
