package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.SealedApp;
import org.yanoproject.x.assets.contracts.ExitManifestV1;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-072 D5 steps 10-12: gateway role, the manifest's inputs and the gateway line of status. */
class GatewayRoleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path temporary;

    @Test
    void theOwnerAndARelayerEachPayFromTheirFeeWalletAndTheOwnerRelaysWithItsOwn() {
        Map<String, String> verified = Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0");
        Map<String, String> owner = GatewayNode.withRole(verified, GatewayNode.Role.OWNER, "/n/secrets/fee.key",
                "/n/data/ttl");
        assertThat(owner).containsEntry("owner", "true").containsEntry("fee-wallet.key-file", "/n/secrets/fee.key")
                .containsEntry("pending-ttl-file", "/n/data/ttl").containsEntry("vaults.0.script-ref",
                        "c3".repeat(32) + "#0").doesNotContainKey("exit-relayer.enabled");

        Map<String, String> relayer = GatewayNode.withRole(verified, GatewayNode.Role.RELAYER, "/n/secrets/fee.key",
                "/n/data/ttl");
        assertThat(relayer).containsEntry("exit-relayer.enabled", "true")
                .containsEntry("exit-relayer.fee-wallet.key-file", "/n/secrets/fee.key").doesNotContainKey("owner");

        // The settings refuse an owner with a relayer wallet: the owner relays with its own fee wallet.
        assertThat(GatewayNode.withRole(owner, GatewayNode.Role.RELAYER, "/n/secrets/fee.key", "/n/data/ttl"))
                .containsEntry("owner", "true").containsEntry("exit-relayer.enabled", "true")
                .doesNotContainKey("exit-relayer.fee-wallet.key-file");
        assertThat(GatewayNode.withRole(relayer, GatewayNode.Role.OWNER, "/n/secrets/fee.key", "/n/data/ttl"))
                .containsEntry("owner", "true").containsEntry("exit-relayer.enabled", "true")
                .doesNotContainKey("exit-relayer.fee-wallet.key-file");
        assertThatThrownBy(() -> GatewayNode.Role.of("cosigner")).hasMessageContaining("owner or relayer");
    }

    @Test
    void aFeeWalletCreatedByTheRoleHasNothingPendingSoTheFirstStartWaitsForNothing() throws Exception {
        NodeDir node = new NodeDir(temporary.resolve("carol"));
        Path base = node.path("data", "settlement-pending-ttl").toAbsolutePath();
        List<Path> created = new ArrayList<>();
        var wallet = GatewayNode.feeWallet(node, com.bloxbean.cardano.client.common.model.Networks.testnet(), "pay",
                base, created::add);
        assertThat(created).containsExactly(node.path("secrets", GatewayCommand.FEE_KEY));
        // The executor's name: <base>.<chain>.<the first 4 bytes of the fee wallet's key hash>.
        byte[] keyHash = new com.bloxbean.cardano.client.address.Address(wallet.address()).getPaymentCredentialHash()
                .orElseThrow();
        Path file = base.resolveSibling("settlement-pending-ttl.pay." + java.util.HexFormat.of().formatHex(keyHash, 0, 4));
        assertThat(GatewayNode.pendingTtlFile(base, "pay", wallet.address())).isEqualTo(file);
        assertThat(java.nio.file.Files.readString(file).trim()).isEqualTo("0");
        // A second run finds the key and leaves the file as the executor left it.
        java.nio.file.Files.writeString(file, "377198\n");
        assertThat(GatewayNode.feeWallet(node, com.bloxbean.cardano.client.common.model.Networks.testnet(), "pay",
                base, created::add).address()).isEqualTo(wallet.address());
        assertThat(created).hasSize(1);
        assertThat(java.nio.file.Files.readString(file).trim()).isEqualTo("377198");
    }

    @Test
    void aFeeWalletCreatedAgainOnANodeThatBuiltSettlementsGetsNoPendingFile() throws Exception {
        // The node was an owner with another fee wallet, whose key was removed: its record for this chain remains.
        NodeDir node = new NodeDir(temporary.resolve("carol-again"));
        Path base = node.path("data", "settlement-pending-ttl").toAbsolutePath();
        java.nio.file.Files.createDirectories(base.getParent());
        Path earlier = base.resolveSibling("settlement-pending-ttl.pay.0badc0de");
        java.nio.file.Files.writeString(earlier, "377198\n");
        Path otherChain = base.resolveSibling("settlement-pending-ttl.orders.0badc0de");
        java.nio.file.Files.writeString(otherChain, "1\n");
        List<Path> created = new ArrayList<>();
        var wallet = GatewayNode.feeWallet(node, com.bloxbean.cardano.client.common.model.Networks.testnet(), "pay",
                base, created::add);
        assertThat(created).hasSize(1);
        assertThat(GatewayNode.pendingTtlFile(base, "pay", wallet.address())).doesNotExist();
        assertThat(java.nio.file.Files.readString(earlier).trim()).isEqualTo("377198");
        // Another chain's record does not hold this chain back.
        NodeDir fresh = new NodeDir(temporary.resolve("dave"));
        Path freshBase = fresh.path("data", "settlement-pending-ttl").toAbsolutePath();
        java.nio.file.Files.createDirectories(freshBase.getParent());
        java.nio.file.Files.writeString(freshBase.resolveSibling("settlement-pending-ttl.orders.0badc0de"), "1\n");
        var other = GatewayNode.feeWallet(fresh, com.bloxbean.cardano.client.common.model.Networks.testnet(), "pay",
                freshBase, created::add);
        assertThat(GatewayNode.pendingTtlFile(freshBase, "pay", other.address())).hasContent("0\n");
    }

    @Test
    void aSuppliedFeeWalletKeyGetsNoPendingFileSoTheStartupGraceStays() throws Exception {
        NodeDir node = new NodeDir(temporary.resolve("bob"));
        NodeDir.writeSecret(node.path("secrets", GatewayCommand.FEE_KEY), org.yanoproject.x.appchain.formats.Ed25519
                .newSeed() + "\n");
        Path base = node.path("data", "settlement-pending-ttl").toAbsolutePath();
        List<Path> created = new ArrayList<>();
        var wallet = GatewayNode.feeWallet(node, com.bloxbean.cardano.client.common.model.Networks.testnet(), "pay",
                base, created::add);
        assertThat(created).isEmpty();
        assertThat(GatewayNode.pendingTtlFile(base, "pay", wallet.address())).doesNotExist();
        assertThat(node.path("data")).doesNotExist();
    }

    @Test
    void theManifestReadsTheSealedPinsTheSlotClockAndWhatVerifyStored() {
        NodeDir node = new NodeDir(temporary);
        SealedApp.ChainGenesis chain = new SealedApp.ChainGenesis("pay", "custom-plugin",
                Map.of(GatewayNode.SEED_TX, "a1".repeat(32), "effects.enabled", "true",
                        "machines.asset-payments.data-availability.mode", "published"),
                Map.of(GatewayNode.EXECUTOR + "vaults.0.script-hash", "aa".repeat(28), "pool.max-messages", "10"),
                List.of());
        assertThat(ExitManifestV1.missing(GatewayNode.executorSettings(node, "preview", "paydemo", chain)))
                .containsExactly("vaults.0.script-ref", "vaults.0.shard-script-ref");
        GatewayNode.store(node, "paydemo", "pay", Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0",
                "vaults.0.shard-script-ref", "c3".repeat(32) + "#1"));
        Map<String, String> settings = GatewayNode.executorSettings(node, "preview", "paydemo", chain);
        assertThat(ExitManifestV1.missing(settings)).isEmpty();
        assertThat(settings).containsEntry("vaults.0.script-hash", "aa".repeat(28))
                .containsEntry("slot.zero-time-ms", "1666656000000").doesNotContainKey("pool.max-messages")
                .doesNotContainKey("enabled");
        assertThat(GatewayNode.dataAvailability(chain))
                .isEqualTo(new ExitManifestV1.DataAvailability("published", 86_400));
    }

    @Test
    void statusShowsEachMembersManifestAndRolesAndFlagsDifferentManifestsAndTwoOwners() throws Exception {
        List<String> problems = new ArrayList<>();
        Map<String, Object> agreed = StatusCommand.gateway(List.of(
                member("alice", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":false,"
                        + "\"exitRelayer\":false}}"),
                member("bob", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":false,"
                        + "\"exitRelayer\":true}}"),
                member("carol", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":true,"
                        + "\"exitRelayer\":false}}")), "pay", problems);
        assertThat(agreed).containsEntry("ready", "ready")
                .containsEntry("manifests", Map.of("alice", "d1", "bob", "d1", "carol", "d1"))
                .containsEntry("roles", Map.of("alice", "co-signs", "bob", "relayer", "carol", "owner"));
        assertThat(problems).isEmpty();

        Map<String, Object> split = StatusCommand.gateway(List.of(
                member("alice", "{\"ready\":false,\"manifest\":null,\"roles\":null}"),
                member("bob", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":true}}"),
                member("carol", "{\"ready\":true,\"manifest\":{\"digest\":\"d2\"},\"roles\":{\"owner\":true}}")),
                "pay", problems);
        assertThat(split).containsEntry("ready", "not ready on alice")
                .containsEntry("roles", Map.of("alice", "no executor", "bob", "owner", "carol", "owner"));
        assertThat(problems).hasSize(2);
        assertThat(problems.get(0)).contains("different gateway manifests");
        assertThat(problems.get(1)).contains("bob, carol all run as the gateway's owner");
    }

    private static StatusCommand.MemberView member(String name, String gateway) throws Exception {
        JsonNode node = JSON.readTree(gateway);
        return new StatusCommand.MemberView(name, "k", "http://x", true, Map.of(), Map.of("pay", node));
    }
}
