package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;

/**
 * ADR-071 D5: envelope expiry is a block-validity rule.
 *
 * <p><b>Rule E1.</b> Let {@code ts = floorDiv(block.timestampMs, 1000)}, the time of the block being built or
 * checked. Every envelope on a non-durable topic satisfies {@code expiresAt != 0}, {@code expiresAt >= ts} and
 * {@code expiresAt - ts <= max-ttl-seconds}. The comparison is in whole seconds, and the subtraction runs only once
 * {@code expiresAt >= ts >= 0} holds, so it cannot overflow. A block that breaks E1 is invalid. The rule reads only
 * the block header and the consensus profile, never a clock (I6).</p>
 *
 * <p><b>Durable topics</b> are exempt from E1 and keep their own replay domains. They are the framework inputs that
 * carry {@code expiresAt = Long.MAX_VALUE} today, as the code produces them:</p>
 * <ul>
 *   <li>{@code ~l1/*}: L1 observations, the mandatory prefix of a block
 *       ({@code AppChainSubsystem.buildDurableObservationInput}, {@code unsignedObservationInput}), identified by the
 *       observation bytes;</li>
 *   <li>{@value ObservationTopics#RESULT} and {@value ObservationTopics#TICK}: generic observation results and ticks
 *       ({@code AppLedgerRuntime.buildDurableGenericObservationInput}), each in its own sender-seq domain
 *       ({@link AppLedgerStore#senderSeqDomain}).</li>
 * </ul>
 * <p>Every other topic a block can carry is non-durable: its producers stamp {@code now + ttl}, and ingress refuses
 * {@code expiresAt = 0} on it. The diffusion-only topics never reach a block.</p>
 *
 * <p><b>Rule E2</b> is kept by {@link AppLedgerStore}: a finalized non-durable id stays in the dedupe set until a
 * block with {@code ts > expiresAt} is finalized; from that block on E1 refuses it. Durable ids stay forever.</p>
 */
final class EnvelopeExpiry {

    /** How an envelope stands against E1 at one block time. */
    enum Verdict {
        /** Within {@code [ts, ts + max-ttl-seconds]}, or on a durable topic. */
        ADMITTED,
        /** {@code expiresAt < ts}: no block at or after this time may carry it. */
        EXPIRED,
        /** {@code expiresAt - ts > max-ttl-seconds}: a later block may carry it. */
        TOO_FAR
    }

    private EnvelopeExpiry() {
    }

    /** True for the durable topics listed above, which E1 exempts and E2 keeps forever. */
    static boolean durable(String topic) {
        return topic != null && (topic.startsWith(L1Observation.TOPIC_PREFIX)
                || ObservationTopics.RESULT.equals(topic)
                || ObservationTopics.TICK.equals(topic));
    }

    /** A block timestamp in whole seconds, as E1 and E2 compare it. */
    static long blockSeconds(long timestampMs) {
        if (timestampMs < 0) {
            throw new IllegalArgumentException("block timestamp must be non-negative");
        }
        return timestampMs / 1000;
    }

    /** E1 for {@code message} in a block stamped {@code blockTimestampMs}. */
    static Verdict judge(AppMessage message, long blockTimestampMs, long maxTtlSeconds) {
        if (durable(message.getTopic())) {
            return Verdict.ADMITTED;
        }
        long expiresAt = message.getExpiresAt();
        // Zero means "never expires" in the envelope format; no block may carry it on a non-durable topic.
        if (expiresAt == 0) {
            return Verdict.EXPIRED;
        }
        long ts = blockSeconds(blockTimestampMs);
        if (expiresAt < ts) {
            return Verdict.EXPIRED;
        }
        return expiresAt - ts <= maxTtlSeconds ? Verdict.ADMITTED : Verdict.TOO_FAR;
    }

    /** True when E1 admits {@code message} in a block stamped {@code blockTimestampMs}. */
    static boolean admits(AppMessage message, long blockTimestampMs, long maxTtlSeconds) {
        return judge(message, blockTimestampMs, maxTtlSeconds) == Verdict.ADMITTED;
    }
}
