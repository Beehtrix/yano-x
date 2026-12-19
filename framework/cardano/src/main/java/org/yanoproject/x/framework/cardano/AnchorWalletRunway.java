package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Operator signals for the anchor wallet that pays anchor fees: its spendable balance, the average fee and
 * interval of this node's recent anchor transactions, the runway they imply, and whether anchoring has stalled
 * because the wallet cannot pay.
 *
 * <p>Fed only by the anchor submission path, with the wallet read that path already makes, so it never reads
 * the UTxO view or L1 more often than anchoring does. The balance is the anchor path's own notion of spendable:
 * pure-ADA outputs of at least 1 ADA among the wallet outputs the node reads for input selection.
 *
 * <p>Funding is {@link Funding#STALLED} from a build that failed for lack of funds until a later build is funded,
 * {@link Funding#LOW} while the estimated runway is under {@link #LOW_RUNWAY_MS}, and {@link Funding#OK}
 * otherwise, including while the runway cannot be estimated yet. Each change is logged once: a WARN into
 * {@code LOW} or {@code STALLED}, an INFO back to {@code OK}.
 */
final class AnchorWalletRunway {
    /** The runway below which funding is {@link Funding#LOW}: one day, time enough to top the wallet up. */
    static final long LOW_RUNWAY_MS = 24L * 60 * 60 * 1_000;
    /** Recent anchor transactions the averages are taken over. */
    static final int WINDOW = 32;

    enum Funding { OK, LOW, STALLED }

    /** The estimate; {@code -1} marks a value that is not known yet. */
    record Runway(long balanceLovelace, long avgFeeLovelace, long avgIntervalMs, long anchorsLeft, long runwayMs) {
    }

    private final String walletAddress;
    /** Kept back from the runway: what the wallet must still hold to build an anchor (change, collateral). */
    private final long reserveLovelace;
    private final Logger log;
    private final long[] submittedAtMs = new long[WINDOW];
    private final long[] fees = new long[WINDOW];
    private int samples;
    private int next;
    private long balanceLovelace = -1;
    private boolean stalled;
    private long insufficientFundsFailures;
    private Funding reported = Funding.OK;

    AnchorWalletRunway(String walletAddress, long reserveLovelace, Logger log) {
        this.walletAddress = Objects.requireNonNull(walletAddress, "walletAddress");
        this.reserveLovelace = reserveLovelace;
        this.log = Objects.requireNonNull(log, "log");
    }

    /** The wallet's spendable balance, as the anchor path just read it. */
    synchronized void observeBalance(long lovelace) {
        balanceLovelace = Math.max(0, lovelace);
        report();
    }

    /** A build that found enough funds for its fee: a stall for funds is over. */
    synchronized void funded() {
        stalled = false;
        report();
    }

    /** An anchor transaction paying {@code feeLovelace} was submitted at {@code atMs}. */
    synchronized void submitted(long atMs, long feeLovelace) {
        submittedAtMs[next] = atMs;
        fees[next] = Math.max(0, feeLovelace);
        next = (next + 1) % WINDOW;
        samples = Math.min(WINDOW, samples + 1);
        if (balanceLovelace >= 0) {
            balanceLovelace = Math.max(0, balanceLovelace - feeLovelace);
        }
        stalled = false;
        report();
    }

    /** A build failed because the wallet cannot pay the fee: anchoring is stalled until the wallet is topped up. */
    synchronized void insufficientFunds() {
        insufficientFundsFailures++;
        stalled = true;
        report();
    }

    synchronized Funding funding() {
        if (stalled) {
            return Funding.STALLED;
        }
        long runwayMs = runway().runwayMs();
        return runwayMs >= 0 && runwayMs < LOW_RUNWAY_MS ? Funding.LOW : Funding.OK;
    }

    synchronized Runway runway() {
        return estimate(balanceLovelace, reserveLovelace, submittedAtMs, fees, samples, next);
    }

    synchronized long insufficientFundsFailures() {
        return insufficientFundsFailures;
    }

    /** The wallet fields of the anchor status; unknown values are left out. */
    synchronized Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        Runway runway = runway();
        status.put("funding", funding().name());
        if (runway.balanceLovelace() >= 0) status.put("walletBalanceLovelace", runway.balanceLovelace());
        if (runway.avgFeeLovelace() >= 0) status.put("avgAnchorFeeLovelace", runway.avgFeeLovelace());
        if (runway.avgIntervalMs() >= 0) status.put("avgAnchorIntervalSeconds", runway.avgIntervalMs() / 1_000);
        if (runway.anchorsLeft() >= 0) status.put("runwayAnchors", runway.anchorsLeft());
        if (runway.runwayMs() >= 0) status.put("runwayHours", runway.runwayMs() / 3_600_000d);
        status.put("insufficientFundsFailures", insufficientFundsFailures);
        return status;
    }

    /**
     * The runway at the recent average fee and cadence: anchors left = (balance − reserve) / fee,
     * time left = anchors left × interval. The fee needs one submitted anchor and the interval two.
     */
    static Runway estimate(long balanceLovelace, long reserveLovelace, long[] submittedAtMs, long[] fees, int samples,
                           int next) {
        long avgFee = -1;
        long avgInterval = -1;
        if (samples > 0) {
            long total = 0;
            for (int index = 0; index < samples; index++) {
                total += fees[index];
            }
            avgFee = total / samples;
            if (samples > 1) {
                int newest = Math.floorMod(next - 1, fees.length);
                int oldest = samples < fees.length ? 0 : next;
                avgInterval = Math.max(0, submittedAtMs[newest] - submittedAtMs[oldest]) / (samples - 1);
            }
        }
        long anchorsLeft = -1;
        if (balanceLovelace >= 0 && avgFee > 0) {
            anchorsLeft = Math.max(0, balanceLovelace - reserveLovelace) / avgFee;
        }
        long runwayMs = anchorsLeft >= 0 && avgInterval >= 0
                ? saturatedMultiply(anchorsLeft, avgInterval) : -1;
        return new Runway(balanceLovelace, avgFee, avgInterval, anchorsLeft, runwayMs);
    }

    private static long saturatedMultiply(long a, long b) {
        long high = Math.multiplyHigh(a, b);
        long low = a * b;
        return high != 0 || low < 0 ? Long.MAX_VALUE : low;
    }

    private void report() {
        Funding now = funding();
        if (now == reported) {
            return;
        }
        reported = now;
        Runway runway = runway();
        try {
            switch (now) {
                case STALLED -> log.warn("Anchor STALLED (insufficient funds): anchor wallet {} cannot pay the next "
                                + "anchor fee (spendable {} lovelace). Top it up; anchoring retries on its own, no "
                                + "restart needed", walletAddress, runway.balanceLovelace());
                case LOW -> log.warn("Anchor wallet {} runway is low: about {} h ({} anchors at {} lovelace each, "
                                + "spendable {} lovelace). Top it up before it runs dry", walletAddress,
                        runway.runwayMs() / 3_600_000, runway.anchorsLeft(), runway.avgFeeLovelace(),
                        runway.balanceLovelace());
                case OK -> log.info("Anchor wallet {} funding is OK again (spendable {} lovelace)", walletAddress,
                        runway.balanceLovelace());
            }
        } catch (Throwable diagnosticFailure) {
            LifecycleFailures.rethrowIfProcessFatal(diagnosticFailure);
        }
    }
}
