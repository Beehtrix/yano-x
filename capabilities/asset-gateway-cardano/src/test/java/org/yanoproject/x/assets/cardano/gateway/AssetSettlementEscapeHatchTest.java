package org.yanoproject.x.assets.cardano.gateway;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.EscapeHatchScripts;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-059 D8g (FW1): a settling node derives the forced inbox and the exit-mode thread validator from its configured
 * parameters at startup and refuses to start unless they are the pinned inbox policy and exit-mode script hash.
 */
class AssetSettlementEscapeHatchTest {
    static final long H72 = 72L * 3_600_000;

    static Map<String, String> base() throws Exception {
        return new AssetSettlementTasksTest().config(false, false);
    }

    static EscapeHatchScripts.Parameters parameters(Map<String, String> config, byte[] inbox, long deadline) {
        Map<String, String> anchor = new LinkedHashMap<>();
        config.forEach((key, value) -> {
            if (key.startsWith("anchor.")) anchor.put(key, value);
        });
        VaultPins.Anchor pins = AssetSettlementSettings.pinnedAnchor(AssetAnchorSettings.parse(anchor));
        return new EscapeHatchScripts.Parameters(AssetSettlementTasksTest.DOMAIN, pins,
                HexFormat.of().parseHex(AssetSettlementTasksTest.EXIT_POLICY), inbox, H72, deadline, 604_800_000L,
                "ap/forced/".getBytes(StandardCharsets.US_ASCII),
                "ap/domain-status".getBytes(StandardCharsets.US_ASCII), 600_000);
    }

    /** A config whose inbox and exit-mode pins are the scripts derived from its own parameters. */
    static Map<String, String> derived() throws Exception {
        Map<String, String> config = base();
        byte[] inbox = EscapeHatchScripts.inboxHash(parameters(config, new byte[28], H72));
        config.put("forced-inbox.policy-id", HexFormat.of().formatHex(inbox));
        config.put("exit-mode.script-hash", HexFormat.of().formatHex(EscapeHatchScripts.exitModeHash(
                parameters(config, inbox, H72))));
        // ADR-066 D8 (Codex N3): the dedicated vault takes the exit-mode thread as a parameter too.
        return DedicatedVaults.derive(config);
    }

    @Test
    void theDerivedScriptsStartAndAnyMismatchRefusesToStart() throws Exception {
        assertThat(AssetSettlementSettings.parse(derived())).isNotNull();
        Map<String, String> deadline = derived();
        deadline.put("forced-deadline-ms", String.valueOf(H72 + 1));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(deadline)).hasMessageContaining("exit-mode script hash");
        Map<String, String> pause = derived();
        pause.put("max-pause-ms", String.valueOf(604_800_000L + 1));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(pause)).hasMessageContaining("exit-mode script hash");
        // ADR-066 D8: the scripts' key prefixes follow from component-id; another layout derives another inbox.
        Map<String, String> component = derived();
        component.put("component-id", "payments");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(component)).hasMessageContaining("inbox policy");
        // Codex N17: a legacy prefix setting naming exactly the derived bytes is accepted; another is refused.
        Map<String, String> prefix = derived();
        prefix.put("forced-key-prefix", "ap/forced/");
        assertThat(AssetSettlementSettings.parse(prefix)).isNotNull();
        prefix.put("domain-status-key", HexFormat.of().formatHex(
                "ap/domain-status".getBytes(StandardCharsets.US_ASCII)));
        assertThat(AssetSettlementSettings.parse(prefix)).isNotNull();
        prefix.put("forced-key-prefix", "ap/other/");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(prefix)).hasMessageContaining("differs")
                .hasMessageContaining("component-id");
        Map<String, String> tooLong = derived();
        tooLong.put("component-id", "p" + "a".repeat(21));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(tooLong)).hasMessageContaining("component-id")
                .hasMessageContaining("65 bytes");
        Map<String, String> window = derived();
        window.put("max-mint-window-ms", "300000");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(window)).hasMessageContaining("inbox policy");
        Map<String, String> bounds = derived();
        bounds.put("heartbeat-timeout-ms", "1000");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(bounds)).hasMessageContaining("§8");
    }

    @Test
    void withoutAnInboxPinTheEscapeHatchKeysAreRefusedAndNothingIsDerived() throws Exception {
        assertThat(AssetSettlementSettings.parse(base())).isNotNull();
        Map<String, String> stray = base();
        stray.put("forced-deadline-ms", String.valueOf(H72));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(stray)).hasMessageContaining("forced-inbox.policy-id");
    }
}
