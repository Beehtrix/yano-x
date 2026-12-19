package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 I69 at the machine: on a chain whose gateway is derived from a sealed plan, the domain's genesis id must be
 * the effective genesis id the runtime reports in the machine context.
 */
class GatewayGenesisCheckTest {
    @Test
    void aPlannedChainsDomainGenesisIsTheContextsEffectiveGenesis() {
        AssetPaymentsSettings settings = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, PaymentsHarness.settings());
        Map<String, String> planned = new TreeMap<>(PaymentsHarness.settings());
        planned.put("gateway.seed-tx", "a1".repeat(32));

        AssetPaymentsStateMachineProvider.checkGatewayGenesis(settings, context(planned, PaymentsHarness.GENESIS));
        assertThatThrownBy(() -> AssetPaymentsStateMachineProvider.checkGatewayGenesis(settings,
                context(planned, "7d".repeat(32))))
                .hasMessageContaining("domain.genesis-id " + PaymentsHarness.GENESIS)
                .hasMessageContaining("is not the chain's effective genesis id " + "7d".repeat(32));
        // A chain whose gateway settings are written by hand (no plan) is not held to it.
        AssetPaymentsStateMachineProvider.checkGatewayGenesis(settings,
                context(PaymentsHarness.settings(), "7d".repeat(32)));
    }

    private static AppStateMachineContext context(Map<String, String> settings, String genesis) {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF,
                HexFormat.of().parseHex(genesis));
        return new AppStateMachineContext() {
            @Override public String chainId() { return PaymentsHarness.CHAIN; }
            @Override public Map<String, String> settings() { return settings; }
            @Override public Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
                return Optional.of(identity);
            }
        };
    }
}
