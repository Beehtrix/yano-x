package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-072 D7: DevKit as a network, read from its own genesis. */
class DevKitTest {
    private static final byte[] SHELLEY = """
            {"networkMagic": 42, "systemStart": "2026-12-08T12:15:15Z", "slotLength": 1, "epochLength": 600}
            """.getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path temporary;

    @Test
    void theNetworkIsReadFromDevKitsShelleyGenesis() {
        assertThat(DevKit.magic(SHELLEY)).isEqualTo(42);
        assertThat(DevKit.anchorSlotClock(SHELLEY)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "anchor-profile.slot-zero", "0", "anchor-profile.slot-zero-time-ms", "1796732115000",
                "anchor-profile.slot-length-ms", "1000"));
        assertThat(DevKit.slotClock("""
                {"systemStart": "2026-12-08T12:15:15Z", "slotLength": 0.2}
                """.getBytes(StandardCharsets.UTF_8)).lengthMs()).isEqualTo(200);
        assertThatThrownBy(() -> DevKit.slotClock("{\"slotLength\": 1}".getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("systemStart");
    }

    @Test
    void theNodeSlotClockMatchesTheSealedAnchorClock() throws Exception {
        NodeDir node = new NodeDir(temporary);
        Files.createDirectories(DevKit.directory(node));
        Files.write(DevKit.directory(node).resolve("shelley-genesis.json"), SHELLEY);
        Map<String, String> clock = GatewayNode.slotClock(node, "devkit");
        Map<String, String> anchor = DevKit.anchorSlotClock(SHELLEY);
        assertThat(clock.get("slot.zero-time-ms")).isEqualTo(anchor.get("anchor-profile.slot-zero-time-ms"));
        assertThat(clock.get("slot.zero-slot")).isEqualTo(anchor.get("anchor-profile.slot-zero"));
        assertThat(clock.get("slot.length-ms")).isEqualTo(anchor.get("anchor-profile.slot-length-ms"));
        assertThat(GatewayNode.slotClock(node, "preview")).containsEntry("slot.zero-slot", "0")
                .containsEntry("slot.zero-time-ms", "1666656000000");
        assertThatThrownBy(() -> GatewayNode.slotClock(node, "devnet")).hasMessageContaining("not devnet");
    }

    @Test
    void everyMemberOfAPlannedChainRunsTheSettlementExecutor() {
        // ADR-072 D5: co-signing, the forced-inbox guard and reconciliation run on every member from the start.
        NodeDir node = new NodeDir(temporary);
        var planned = new org.yanoproject.x.appchain.formats.SealedApp.ChainGenesis("pay", "custom-plugin",
                Map.of(GatewayNode.SEED_TX, "a1".repeat(32), "effects.enabled", "true"), Map.of(), List.of());
        assertThat(GatewayNode.chainSettings(node, "preview", "paydemo", planned))
                .containsEntry("effects.executor.enabled", "true")
                .containsEntry(GatewayNode.EXECUTOR + "slot.zero-slot", "0");
        var plain = new org.yanoproject.x.appchain.formats.SealedApp.ChainGenesis("log", "audit-log", Map.of(),
                Map.of(), List.of());
        assertThat(GatewayNode.chainSettings(node, "preview", "paydemo", plain)).isEmpty();
        assertThat(GatewayNode.chainSettings(node, "preview", "paydemo", planned))
                .doesNotContainKey(GatewayNode.EXECUTOR + "validity-window-slots");
    }

    @Test
    void settlementTransactionsStayInsideTheSealedHorizonBound() throws Exception {
        // A DevKit seal bounds anchor.validity-slots by the forecast horizon; the settlement windows take that bound.
        NodeDir node = new NodeDir(temporary);
        Files.createDirectories(DevKit.directory(node));
        Files.write(DevKit.directory(node).resolve("shelley-genesis.json"), SHELLEY);
        var planned = new org.yanoproject.x.appchain.formats.SealedApp.ChainGenesis("pay", "custom-plugin",
                Map.of(GatewayNode.SEED_TX, "a1".repeat(32), "anchor.validity-slots", "299"), Map.of(), List.of());
        assertThat(GatewayNode.chainSettings(node, "devkit", "paydemo", planned))
                .containsEntry(GatewayNode.EXECUTOR + "validity-window-slots", "299");
        // A public network's sealed anchor validity (7200 on preprod) is no settlement bound: the default stays.
        var preprod = new org.yanoproject.x.appchain.formats.SealedApp.ChainGenesis("pay", "custom-plugin",
                Map.of(GatewayNode.SEED_TX, "a1".repeat(32), "anchor.validity-slots", "7200"), Map.of(), List.of());
        assertThat(GatewayNode.chainSettings(node, "preprod", "paydemo", preprod))
                .doesNotContainKey(GatewayNode.EXECUTOR + "validity-window-slots");
        // Within what the executor allows: at least 10 slots, at most 10 minutes.
        assertThat(GatewayNode.settlementWindow(8, 1000)).isEqualTo(10);
        assertThat(GatewayNode.settlementWindow(7200, 1000)).isEqualTo(600);
        assertThat(GatewayNode.settlementWindow(299, 1000)).isEqualTo(299);
    }

    @Test
    void aPinnedAnchorThreadExistsOnlyOnceAMemberAnchored() throws Exception {
        // A pinned identity reports its thread policy before the thread exists (ADR-072 D5 step 7).
        JsonNode pinned = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                "{\"identityPinned\": true, \"threadPolicyId\": \"8b80\", \"observedAnchorCount\": 0,"
                        + " \"lastAnchoredHeight\": 0, \"anchoredCount\": 0}");
        assertThat(AnchorCommand.anchored(pinned)).isFalse();
        assertThat(AnchorCommand.anchored(((com.fasterxml.jackson.databind.node.ObjectNode) pinned.deepCopy())
                .put("observedAnchorCount", 1))).isTrue();
        assertThat(AnchorCommand.anchored(((com.fasterxml.jackson.databind.node.ObjectNode) pinned.deepCopy())
                .put("lastAnchoredHeight", 7))).isTrue();
    }

    @Test
    void verifyWaitsForTheLedgersReadinessNotForAListedAddress() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        Map<String, String> expected = Map.of("aa", "addr_vault");
        JsonNode listedButUnready = json.readTree("{\"gateway\": {\"ready\": false}, \"vaults\": [{\"vaultId\":"
                + " \"aa\", \"ready\": false, \"address\": \"addr_vault\"}]}");
        assertThat(GatewayCommand.ready(listedButUnready, expected)).isFalse();
        JsonNode gatewayNotReady = json.readTree("{\"gateway\": {\"ready\": false}, \"vaults\": [{\"vaultId\":"
                + " \"aa\", \"ready\": true, \"address\": \"addr_vault\"}]}");
        assertThat(GatewayCommand.ready(gatewayNotReady, expected)).isFalse();
        JsonNode otherAddress = json.readTree("{\"gateway\": {\"ready\": true}, \"vaults\": [{\"vaultId\":"
                + " \"aa\", \"ready\": true, \"address\": \"addr_other\"}]}");
        assertThat(GatewayCommand.ready(otherAddress, expected)).isFalse();
        JsonNode ready = json.readTree("{\"gateway\": {\"ready\": true}, \"vaults\": [{\"vaultId\":"
                + " \"aa\", \"ready\": true, \"address\": \"addr_vault\"}]}");
        assertThat(GatewayCommand.ready(ready, expected)).isTrue();
    }
}
