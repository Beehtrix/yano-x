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
 * composite component's are different scripts. The hashes were re-recorded when the julc backends moved to julc
 * 0.1.0-pre22 and again when the thread and shard token names were bound to their scripts (carrier-token
 * provenance), with the layout code unchanged.
 */
class StandaloneLayoutPinsTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theStandaloneLayoutAppliesTheScriptsItAlwaysApplied() {
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC).vaultHash))
                .isEqualTo("d11fd71c79dc71ce5d2a8129f2ed9e64daf79ffcb3ecf7af325574cd");
        assertThat(HEX.formatHex(new PayoutWorld(AssetId.ADA, ShardBackend.AIKEN).vaultHash))
                .isEqualTo("4a9f976f707c098d299627e5eca75de5d70a77413db29d40a50d4103");
        OpenVaultWorld julc = new OpenVaultWorld(OpenVaultBackend.JULC);
        assertThat(HEX.formatHex(julc.vaultHash)).isEqualTo("afd857dc9d6afa5715bd2bac464281b7f9be67b0d6f4945f0a5fe87e");
        assertThat(HEX.formatHex(julc.delegateHash))
                .isEqualTo("c068926a5bbaa6b7e9538e4d2e6fece253cc64a613fd874daa3833a6");
        OpenVaultWorld aiken = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        assertThat(HEX.formatHex(aiken.vaultHash))
                .isEqualTo("363fe724bf8bc925c5584b9bf7be430d4396f6312c75b28ed9cc87b0");
        assertThat(HEX.formatHex(aiken.delegateHash))
                .isEqualTo("4695e08e0207514f1447c14f75fdc8c0bcaec9c0915e1ce696814bef");
        assertThat(HEX.formatHex(ForcedRequestsTest.INBOX_HASH))
                .isEqualTo("6dfaad1ca16fb353e9cf570853e14d1cf93e8d932666229ddedfcc2f");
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
                .isNotEqualTo("d11fd71c79dc71ce5d2a8129f2ed9e64daf79ffcb3ecf7af325574cd");
        assertThat(JulcScriptAdapter.scriptHash(ForcedRequestsTest.inbox(layout)))
                .isNotEqualTo(HEX.formatHex(ForcedRequestsTest.INBOX_HASH));
    }
}
