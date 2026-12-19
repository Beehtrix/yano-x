package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.EnvelopeExpiry.Verdict.ADMITTED;
import static org.yanoproject.x.framework.runtime.appchain.EnvelopeExpiry.Verdict.EXPIRED;
import static org.yanoproject.x.framework.runtime.appchain.EnvelopeExpiry.Verdict.TOO_FAR;

/**
 * ADR-071 T7, rule E1 in whole seconds: the expected verdicts are the ADR's boundary table, not derived from the code.
 * The engine paths that apply it are covered by {@link EnvelopeExpiryEngineTest}.
 */
class EnvelopeExpiryTest {

    private static final long TTL = 60;

    @Test
    void lowerBoundIsTheBlockSecondItself() {
        // Block at 100,999 ms: ts = 100.
        assertThat(judge("payload", 100, 100_999)).isEqualTo(ADMITTED);
        assertThat(judge("payload", 99, 100_999)).isEqualTo(EXPIRED);
        // Block at 101,000 ms: ts = 101, so expiresAt 100 is expired.
        assertThat(judge("payload", 100, 101_000)).isEqualTo(EXPIRED);
        // Zero ("never expires" in the envelope format) is refused at every block time, second 0 included.
        assertThat(judge("payload", 0, 0)).isEqualTo(EXPIRED);
        assertThat(judge("payload", 0, 999)).isEqualTo(EXPIRED);
        assertThat(judge("payload", 0, 1_000)).isEqualTo(EXPIRED);
        assertThat(judge("payload", 1, 0)).isEqualTo(ADMITTED);
    }

    @Test
    void upperBoundIsMaxTtlSecondsAfterTheBlockSecond() {
        assertThat(judge("payload", 100 + TTL, 100_000)).isEqualTo(ADMITTED);
        assertThat(judge("payload", 100 + TTL + 1, 100_000)).isEqualTo(TOO_FAR);
        // The millisecond part never widens the bound: ts is 100 for 100,999 ms as for 100,000 ms.
        assertThat(judge("payload", 100 + TTL + 1, 100_999)).isEqualTo(TOO_FAR);
        assertThat(judge("payload", 100 + TTL + 1, 101_000)).isEqualTo(ADMITTED);
    }

    @Test
    void zeroAndTheLargestExpiryAreRefusedOnNonDurableTopicsWithoutOverflow() {
        long now = 1_765_000_000_000L;
        assertThat(judge("payload", 0, now)).isEqualTo(EXPIRED);
        assertThat(judge("payload", Long.MAX_VALUE, now)).isEqualTo(TOO_FAR);
        assertThat(judge("payload", Long.MAX_VALUE, 0)).isEqualTo(TOO_FAR);
        assertThat(judge("payload", Long.MAX_VALUE, Long.MAX_VALUE)).isEqualTo(TOO_FAR);
        // The largest bound: expiresAt − ts is Long.MAX_VALUE − ts, never wrapped.
        assertThat(EnvelopeExpiry.judge(message("payload", Long.MAX_VALUE), 0, Long.MAX_VALUE))
                .isEqualTo(ADMITTED);
        assertThatThrownBy(() -> EnvelopeExpiry.judge(message("payload", 1), -1, TTL))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void durableTopicsAreExactlyTheFrameworkInputsThatNeverExpire() {
        long now = 1_765_000_000_000L;
        for (String durable : new String[] {"~l1/tx/observer", "~l1/x", ObservationTopics.RESULT,
                ObservationTopics.TICK}) {
            assertThat(EnvelopeExpiry.durable(durable)).as(durable).isTrue();
            assertThat(judge(durable, Long.MAX_VALUE, now)).isEqualTo(ADMITTED);
            assertThat(judge(durable, 0, now)).isEqualTo(ADMITTED);
        }
        for (String nonDurable : new String[] {"payload", "~governance/member", "~fx/result", "~l1",
                ObservationTopics.REPORT, ObservationTopics.CERTIFICATE, "~obs/result/v2"}) {
            assertThat(EnvelopeExpiry.durable(nonDurable)).as(nonDurable).isFalse();
        }
        assertThat(EnvelopeExpiry.durable(null)).isFalse();
    }

    private static EnvelopeExpiry.Verdict judge(String topic, long expiresAt, long blockTimestampMs) {
        return EnvelopeExpiry.judge(message(topic, expiresAt), blockTimestampMs, TTL);
    }

    private static AppMessage message(String topic, long expiresAt) {
        return AppMessage.builder().topic(topic).expiresAt(expiresAt).build();
    }
}
