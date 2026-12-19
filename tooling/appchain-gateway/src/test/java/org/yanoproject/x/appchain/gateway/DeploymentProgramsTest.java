package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.common.model.Networks;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The programs the deployment mints with and publishes hash to the derived values (ADR-072 D3), the seeds the
 * deployment reserves are exactly its seed outputs (I74), and a sealed plan is derived again only when every sealed
 * derived setting matches.
 */
class DeploymentProgramsTest {
    private static final HexFormat HEX = HexFormat.of();

    static Map<String, String> settings() {
        Map<String, String> settings = new TreeMap<>();
        settings.put("gateway.seed-tx", "a1".repeat(32));
        settings.put("gateway.vaults.0.asset", "lovelace");
        settings.put("gateway.vaults.0.ticker", "ADA");
        settings.put("gateway.vaults.0.decimals", "6");
        settings.put("state.commitment-profile", "mpf-blake2b256-v1");
        settings.put("state.format-fingerprint", "0b".repeat(32));
        return settings;
    }

    static GatewayDerivation.Derived derived(Map<String, String> settings) {
        Map<String, String> plan = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (key.startsWith("gateway.")) plan.put(key.substring(8), value);
        });
        return GatewayDerivation.derive(new GatewayDerivation.Chain("pay", 42, new byte[32], "asset-payments",
                "mpf-blake2b256-v1", HEX.parseHex("0b".repeat(32)), 600_000, ProofKeyLayout.standalone()),
                GatewayDerivation.Plan.parse(plan));
    }

    @Test
    void theMintedAndPublishedProgramsHashToTheDerivedValues() {
        GatewayDerivation.Derived d = derived(settings());
        assertThat(Wallets.scriptHash(Wallets.plutus(d.programs().exitPolicy())))
                .isEqualTo(HEX.formatHex(d.exitPolicyId()));
        assertThat(Wallets.scriptHash(Wallets.plutus(d.programs().exitValidator())))
                .isEqualTo(HEX.formatHex(d.exitScriptHash()));
        GatewayDerivation.VaultPrograms vault = d.programs().vaults().getFirst();
        assertThat(Wallets.scriptHash(Wallets.plutus(vault.vault())))
                .isEqualTo(HEX.formatHex(d.vaults().getFirst().scriptHash()));
        assertThat(Wallets.scriptHash(Wallets.plutus(vault.shard())))
                .isEqualTo(HEX.formatHex(d.vaults().getFirst().shardScriptHash()));
        assertThat(Wallets.plutusBytes(vault.vault())).isLessThan(16_384 - 400);
    }

    @Test
    void theReservedSeedsAreTheSeedOutputs() {
        GatewayDerivation.Derived d = derived(settings());
        String seed = "a1".repeat(32);
        assertThat(Deployment.seeds(d)).containsExactly(seed + "#0", seed + "#1", seed + "#2");
        assertThat(Deployment.seedCost(3)).isEqualTo(Deployment.ANCHOR_SEED.add(Deployment.EXIT_SEED)
                .add(Deployment.SHARD_SEED));
    }

    @Test
    void theUnspendableAddressIsAScriptAddressNoKeyControls() {
        String address = Wallets.unspendableAddress(Networks.testnet());
        assertThat(address).startsWith("addr_test1w");
        assertThat(Wallets.unspendableAddress(Networks.testnet())).isEqualTo(address);
    }

    @Test
    void aSealedPlanIsDerivedAgainOnlyWhenItsDerivedSettingsMatch() {
        Map<String, String> settings = settings();
        GatewayDerivation.Derived d = derived(settings);
        Map<String, String> sealed = new TreeMap<>(settings);
        sealed.putAll(GatewayDerivation.consensusSettings(d, 1));
        assertThat(SealedPlan.derive("pay", 42, new byte[32], sealed).vaults().getFirst().address())
                .isEqualTo(d.vaults().getFirst().address());
        String key = GatewayDerivation.consensusSettings(d, 1).keySet().stream()
                .filter(name -> name.endsWith("script-hash")).findFirst().orElseThrow();
        sealed.put(key, "00".repeat(28));
        assertThatThrownBy(() -> SealedPlan.derive("pay", 42, new byte[32], sealed))
                .hasMessageContaining(key);
    }
}
