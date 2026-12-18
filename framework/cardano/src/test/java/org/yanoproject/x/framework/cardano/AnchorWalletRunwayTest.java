package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** The anchor wallet runway estimate and its funding states (OK, LOW, STALLED). */
class AnchorWalletRunwayTest {

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;

    private final Logger log = mock(Logger.class);
    private final AnchorWalletRunway runway = new AnchorWalletRunway("addr_test1anchor", 1_000_000, log);

    @Test
    void unknownUntilAFeeAndACadenceAreSeen() {
        assertThat(runway.runway()).isEqualTo(new AnchorWalletRunway.Runway(-1, -1, -1, -1, -1));
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.OK);
        assertThat(runway.status()).containsOnlyKeys("funding", "insufficientFundsFailures");

        runway.observeBalance(101_000_000);
        runway.submitted(0, 200_000);

        // One anchor gives the fee and the anchors left, but no cadence yet.
        AnchorWalletRunway.Runway estimate = runway.runway();
        assertThat(estimate.balanceLovelace()).isEqualTo(100_800_000);
        assertThat(estimate.avgFeeLovelace()).isEqualTo(200_000);
        assertThat(estimate.anchorsLeft()).isEqualTo((100_800_000 - 1_000_000) / 200_000);
        assertThat(estimate.avgIntervalMs()).isEqualTo(-1);
        assertThat(estimate.runwayMs()).isEqualTo(-1);
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.OK);
    }

    @Test
    void runwayIsAnchorsLeftTimesTheAverageInterval() {
        runway.observeBalance(51_000_000);
        runway.submitted(0, 300_000);
        runway.submitted(10 * MINUTE, 200_000);
        runway.submitted(20 * MINUTE, 100_000);

        AnchorWalletRunway.Runway estimate = runway.runway();
        assertThat(estimate.balanceLovelace()).isEqualTo(50_400_000);
        assertThat(estimate.avgFeeLovelace()).isEqualTo(200_000);
        assertThat(estimate.avgIntervalMs()).isEqualTo(10 * MINUTE);
        assertThat(estimate.anchorsLeft()).isEqualTo(247); // (50.4 − 1 ADA reserve) / 0.2 ADA
        assertThat(estimate.runwayMs()).isEqualTo(247 * 10 * MINUTE);
        assertThat(runway.status())
                .containsEntry("walletBalanceLovelace", 50_400_000L)
                .containsEntry("avgAnchorFeeLovelace", 200_000L)
                .containsEntry("avgAnchorIntervalSeconds", 600L)
                .containsEntry("runwayAnchors", 247L)
                .containsEntry("runwayHours", 247 * 10 / 60d);
    }

    @Test
    void scriptAnchorsKeepTheCollateralBack() {
        AnchorWalletRunway script = new AnchorWalletRunway("addr_test1anchor",
                ScriptAnchorService.SCRIPT_RUNWAY_RESERVE_LOVELACE, log);
        script.observeBalance(10_500_000);
        script.submitted(0, 500_000);

        assertThat(script.runway().anchorsLeft()).isEqualTo(10); // (10 − 5 ADA collateral reserve) / 0.5 ADA
    }

    @Test
    void averagesCoverOnlyTheRecentWindow() {
        // An old, faster cadence with a higher fee leaves the window.
        for (int index = 0; index < AnchorWalletRunway.WINDOW; index++) {
            runway.submitted(index * MINUTE, 900_000);
        }
        long start = AnchorWalletRunway.WINDOW * MINUTE;
        for (int index = 0; index < AnchorWalletRunway.WINDOW; index++) {
            runway.submitted(start + index * 5 * MINUTE, 170_000);
        }
        AnchorWalletRunway.Runway estimate = runway.runway();
        assertThat(estimate.avgFeeLovelace()).isEqualTo(170_000);
        assertThat(estimate.avgIntervalMs()).isEqualTo(5 * MINUTE);
    }

    @Test
    void estimateHandlesADryWalletAndAWrappedWindow() {
        long[] at = new long[AnchorWalletRunway.WINDOW];
        long[] fees = new long[AnchorWalletRunway.WINDOW];
        for (int index = 0; index < at.length; index++) {
            fees[index] = 200_000;
        }
        // Full window written to index 3 last: the oldest sample is at index 4.
        for (int sample = 0; sample < at.length; sample++) {
            at[(4 + sample) % at.length] = sample * HOUR;
        }
        AnchorWalletRunway.Runway estimate = AnchorWalletRunway.estimate(500_000, 1_000_000, at, fees, at.length, 4);
        assertThat(estimate.avgIntervalMs()).isEqualTo(HOUR);
        assertThat(estimate.anchorsLeft()).isZero(); // below the change reserve
        assertThat(estimate.runwayMs()).isZero();
    }

    @Test
    void lowRunwayBelowOneDayWarnsOnceAndRecoversWithATopUp() {
        // 0.2 ADA per anchor every hour: 23 anchors left is 23 h of runway.
        runway.observeBalance(1_000_000 + 24 * 200_000 + 200_000);
        runway.submitted(0, 200_000);
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.OK); // no cadence yet
        runway.submitted(HOUR, 200_000);

        assertThat(runway.runway().runwayMs()).isEqualTo(23 * HOUR);
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.LOW);
        assertThat(runway.status()).containsEntry("funding", "LOW");
        runway.observeBalance(1_000_000 + 23 * 200_000); // the same reading again: no second WARN
        verify(log, times(1)).warn(startsWith("Anchor wallet {} runway is low"), any(), any(), any(), any(), any());

        runway.observeBalance(100_000_000);
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.OK);
        verify(log, times(1)).info(startsWith("Anchor wallet {} funding is OK again"), any(), any());
    }

    @Test
    void stalledForFundsUntilAFundedBuildThenBackToOk() {
        runway.observeBalance(400_000);
        runway.insufficientFunds();
        runway.insufficientFunds();

        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.STALLED);
        assertThat(runway.insufficientFundsFailures()).isEqualTo(2);
        assertThat(runway.status())
                .containsEntry("funding", "STALLED")
                .containsEntry("insufficientFundsFailures", 2L);
        verify(log, times(1)).warn(startsWith("Anchor STALLED (insufficient funds)"), any(), any());

        // A top-up seen by a balance read alone does not clear the stall; a funded build does.
        runway.observeBalance(50_000_000);
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.STALLED);
        runway.funded();
        assertThat(runway.funding()).isEqualTo(AnchorWalletRunway.Funding.OK);
        verify(log, times(1)).info(startsWith("Anchor wallet {} funding is OK again"), any(), any());
        verify(log, never()).warn(startsWith("Anchor wallet {} runway is low"), any(), any(), any(), any(), any());
    }
}
