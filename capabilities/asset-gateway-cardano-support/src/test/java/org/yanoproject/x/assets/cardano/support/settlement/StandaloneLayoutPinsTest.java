package org.yanoproject.x.assets.cardano.support.settlement;

import org.julclang.clientlib.JulcScriptAdapter;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-066 D8 item 3, standalone unchanged: the test worlds' scripts applied with the standalone layout are the script
 * hashes these worlds had before the layout existed (recorded at 4090f8470, where the prefixes were literals), and a
 * composite component's are different scripts. The julc scripts' hashes were re-recorded when the julc backends moved
 * to julc 0.1.0-pre22, with the layout code unchanged; the Aiken open vault's are the 4090f8470 values.
 */
class StandaloneLayoutPinsTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theStandaloneLayoutAppliesTheScriptsItAlwaysApplied() {
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC).vaultHash))
                .isEqualTo("be93fd6d10f98a2df6ca675dbdcfc45e26610e694e5a16459e88b8e8");
        assertThat(HEX.formatHex(new PayoutWorld(AssetId.ADA, ShardBackend.AIKEN).vaultHash))
                .isEqualTo("dbc8d21a0992e6a956e86194adbc6204004b7cd6af0ad73fdd90f275");
        OpenVaultWorld julc = new OpenVaultWorld(OpenVaultBackend.JULC);
        assertThat(HEX.formatHex(julc.vaultHash)).isEqualTo("e2717b51c3a73e8b213a86a78fe55cf879c4d14ff94dcd8469892208");
        assertThat(HEX.formatHex(julc.delegateHash))
                .isEqualTo("bb8385b02a98d05b1194f1267c61926e16bc2b9dcc7639da2235a819");
        OpenVaultWorld aiken = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        assertThat(HEX.formatHex(aiken.vaultHash))
                .isEqualTo("21b4b16acd3f348d3725c746a0028f820c6d00b8dea8815313be531d");
        assertThat(HEX.formatHex(aiken.delegateHash))
                .isEqualTo("b3d99f86a430ca9c1dc19b5626a72dee4cf17d982617fd27dcb51e46");
        assertThat(HEX.formatHex(ForcedRequestsTest.INBOX_HASH))
                .isEqualTo("d658b66dfd7ebc7728c1dc1c3e9dfbcbe72658abd188c8a4b177bf3f");
        // The worlds' key constants are the standalone layout.
        assertThat(PayoutWorld.CLAIM_PREFIX).isEqualTo("ap/claim/".getBytes());
        assertThat(OpenVaultWorld.EXIT_PREFIX).isEqualTo("ap/x/".getBytes());
        assertThat(OpenVaultWorld.FORCED_PREFIX).isEqualTo("ap/forced/".getBytes());
        assertThat(PayoutWorld.STATUS_KEY).isEqualTo("ap/domain-status".getBytes());
    }

    @Test
    void aCompositeComponentAppliesOtherScripts() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC, layout).vaultHash))
                .isNotEqualTo("be93fd6d10f98a2df6ca675dbdcfc45e26610e694e5a16459e88b8e8");
        assertThat(JulcScriptAdapter.scriptHash(ForcedRequestsTest.inbox(layout)))
                .isNotEqualTo(HEX.formatHex(ForcedRequestsTest.INBOX_HASH));
    }
}
