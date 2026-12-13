package org.yanoproject.x.assets.cardano.gateway;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-066 D8 (Codex N3): a settling node re-derives each dedicated vault from its parameters and key layout, as the
 * exit app does, and refuses a pinned script hash that does not match; a composite component's vault is its own.
 */
class DedicatedVaultPinTest {
    @Test
    void theDerivationIsTheCompiledValidatorsHash() {
        assertThat(DedicatedVaults.standalone()).containsExactly(AssetSettlementTasksTest.VAULT_HASH);
        assertThat(DedicatedVaults.hash(ProofKeyLayout.composite("payments"), 16, 8, 2_000_000,
                7 * DedicatedVaults.DAY)).containsExactly(HexFormat.of().parseHex(
                        org.julclang.clientlib.JulcScriptAdapter.scriptHash(AssetSettlementTasksTest.vaultProgram(
                                ProofKeyLayout.composite("payments")))));
    }

    @Test
    void aPinnedVaultItsParametersDoNotDeriveIsRefused() throws Exception {
        Map<String, String> config = new AssetSettlementTasksTest().config(false, false);
        assertThat(AssetSettlementSettings.parse(config)).isNotNull();
        Map<String, String> wrong = new java.util.LinkedHashMap<>(config);
        // A consistent but underived pin set: another hash, its address and its shard.
        byte[] other = DedicatedVaults.hash(ProofKeyLayout.standalone(), 16, 8, 3_000_000, 7 * DedicatedVaults.DAY);
        byte[] shard = org.yanoproject.x.assets.cardano.support.settlement.ShardBackend.JULC.derive(
                HexFormat.of().parseHex(AssetSettlementTasksTest.SHARD_POLICY), other, 0).scriptHash();
        wrong.put("vaults.0.script-hash", HexFormat.of().formatHex(other));
        wrong.put("vaults.0.address", DedicatedVaults.enterprise(other));
        wrong.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(shard));
        wrong.put("vaults.0.shard-address", DedicatedVaults.enterprise(shard));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(wrong))
                .hasMessageContaining("the dedicated vault derived from its parameters and key layout");
        // The standalone vault under a composite's key layout is another script.
        Map<String, String> composite = new java.util.LinkedHashMap<>(config);
        composite.put("component-id", "payments");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(composite)).hasMessageContaining("component-id");
    }
}
