package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Run-7 review: the proposer's INFO line names a machine's refusal by its symbolic code only; the reason, which is
 * plugin text that may carry application data, goes to DEBUG escaped and bounded to one line.
 */
class ProposerRejectionLogTest {

    @Test
    void infoCarriesOnlyTheSymbolicCode() {
        assertThat(AppChainEngine.rejectionCode("INSUFFICIENT_FUNDS")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(AppChainEngine.rejectionCode("credential cred-7f3a is revoked"))
                .as("free text never reaches INFO").isEqualTo("APPLICATION_REJECTED");
        assertThat(AppChainEngine.rejectionCode(null)).isEqualTo("APPLICATION_REJECTED");
    }

    @Test
    void theDebugReasonIsEscapedOntoOneLineAndBounded() {
        String reason = AppChainEngine.escapedReason("balance\n0 < 5 \"x\"");
        assertThat(reason).isEqualTo("balance\\u000a0 < 5 \\\"x\\\"").doesNotContain("\n");
        assertThat(AppChainEngine.escapedReason("y".repeat(1_000))).hasSizeLessThan(260).endsWith("...");
        assertThat(AppChainEngine.escapedReason(null)).isEqualTo("<null>");
    }
}
