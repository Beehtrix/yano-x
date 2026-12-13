package org.yanoproject.x.framework.api.appchain.publication;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * This node's state-publication status for one chain (ADR-059 D8g §7, design §5.3 and Appendix A.8): node-local,
 * never consensus. A domain API reads it to add the reduced-guarantee notice to the trust label (D18).
 *
 * @param backfillPending           a change set since the latest attested checkpoint is not yet readable from
 *                                  {@code min-retrievable} of this node's stores (after an override or an outage)
 * @param independentStoreLagging   one of this node's {@code independent=true} stores lacks a change set since the
 *                                  latest attested checkpoint: the guarantee is reduced until backfill completes
 * @param overrideUntilMs           the end of an active publication override (A.6), empty when none
 */
public record AnchorPublicationStatus(boolean backfillPending, boolean independentStoreLagging,
                                      OptionalLong overrideUntilMs) {
    public AnchorPublicationStatus {
        Objects.requireNonNull(overrideUntilMs, "overrideUntilMs");
    }

    /** Nothing pending, no override. */
    public static AnchorPublicationStatus clear() {
        return new AnchorPublicationStatus(false, false, OptionalLong.empty());
    }
}
