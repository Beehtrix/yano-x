package org.yanoproject.x.assets.cardano.support.settlement;

import org.julclang.clientlib.JulcScriptAdapter;
import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The runtime derivation of the forced inbox and the exit-mode thread validator equals julc's {@code applyParams}
 * on the committed envelopes, and a mismatch in any configured value refuses with its reason.
 */
class EscapeHatchScriptsTest {
    final OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);

    EscapeHatchScripts.Parameters parameters(byte[] inbox, long deadline) {
        return new EscapeHatchScripts.Parameters(PayoutWorld.DOMAIN, world.pins.anchor(), PayoutWorld.EXIT_POLICY,
                inbox, OpenVaultWorld.HEARTBEAT, deadline, PayoutWorld.MAX_PAUSE, OpenVaultWorld.FORCED_PREFIX,
                PayoutWorld.STATUS_KEY, ForcedRequestsTest.WINDOW);
    }

    @Test
    void theDerivationEqualsJulcsAppliedScripts() {
        assertThat(EscapeHatchScripts.inboxHash(parameters(ForcedRequestsTest.INBOX_HASH,
                OpenVaultWorld.FORCED_DEADLINE))).isEqualTo(ForcedRequestsTest.INBOX_HASH);
        // OpenVaultWorld's thread validator takes its stand-in inbox policy.
        byte[] exit = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(OpenVaultWorld.exitModeProgram()));
        assertThat(EscapeHatchScripts.exitModeHash(parameters(OpenVaultWorld.INBOX_POLICY,
                OpenVaultWorld.FORCED_DEADLINE))).isEqualTo(exit);
    }

    @Test
    void aMismatchedInboxOrTimeoutRefusesWithItsReason() {
        byte[] exit = EscapeHatchScripts.exitModeHash(parameters(ForcedRequestsTest.INBOX_HASH,
                OpenVaultWorld.FORCED_DEADLINE));
        EscapeHatchScripts.requireDerived(parameters(ForcedRequestsTest.INBOX_HASH, OpenVaultWorld.FORCED_DEADLINE),
                exit);
        assertThatThrownBy(() -> EscapeHatchScripts.requireDerived(parameters(OpenVaultWorld.INBOX_POLICY,
                OpenVaultWorld.FORCED_DEADLINE), exit)).hasMessageContaining("not the pinned inbox policy");
        assertThatThrownBy(() -> EscapeHatchScripts.requireDerived(parameters(ForcedRequestsTest.INBOX_HASH,
                OpenVaultWorld.FORCED_DEADLINE + 1), exit)).hasMessageContaining("not the pinned exit-mode script");
        assertThatThrownBy(() -> EscapeHatchScripts.requireDerived(parameters(ForcedRequestsTest.INBOX_HASH, 1_000),
                exit)).hasMessageContaining("§8");
    }
}
