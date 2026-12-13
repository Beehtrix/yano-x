package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.DedicatedVaultScripts;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

/**
 * The dedicated USDM vault of the settlement test worlds, derived from their shared pins (ADR-066 D8, Codex N3): a
 * settling node refuses a vault script hash its parameters and key layout do not derive.
 */
final class DedicatedVaults {
    static final String CHAIN = "payments-1";
    static final String GENESIS = "6c".repeat(32);
    static final AssetId USDM = AssetId.ofHex("f0".repeat(28), "5553444d");
    static final Hash32 DOMAIN = GatewayIds.domainId(0, 42, CHAIN, Hash32.ofHex(GENESIS), "asset-payments",
            "anchored-claim-vault-v1", 1);
    static final long HOUR = 3_600_000L;
    static final long DAY = 24 * HOUR;

    private DedicatedVaults() {
    }

    /** The default world's vault: batch caps 16 and 8, a 2 ADA floor, a 7-day maximum pause. */
    static byte[] standalone() {
        return hash(ProofKeyLayout.standalone(), 16, 8, 2_000_000, 7 * DAY);
    }

    static byte[] hash(ProofKeyLayout layout, int maxSettle, int maxExit, long floor, long maxPause) {
        return hash(USDM, layout, maxSettle, maxExit, floor, maxPause);
    }

    static byte[] hash(AssetId asset, ProofKeyLayout layout, int maxSettle, int maxExit, long floor, long maxPause) {
        return hash(asset, "a2".repeat(28), layout, maxSettle, maxExit, floor, maxPause);
    }

    static byte[] hash(AssetId asset, String shardPolicy, ProofKeyLayout layout, int maxSettle, int maxExit, long floor,
                       long maxPause) {
        return hash(asset, shardPolicy, new byte[0], layout, maxSettle, maxExit, floor, maxPause);
    }

    static byte[] hash(AssetId asset, String shardPolicy, byte[] anchorName, ProofKeyLayout layout, int maxSettle,
                       int maxExit, long floor, long maxPause) {
        var anchor = new VaultPins.Anchor(HexFormat.of().parseHex("c1".repeat(28)), anchorName, filled(0x21),
                HexFormat.of().parseHex(GENESIS), "asset-payments".getBytes(StandardCharsets.US_ASCII),
                "mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII), HexFormat.of().parseHex("fa".repeat(32)));
        return DedicatedVaultScripts.scriptHash(new DedicatedVaultScripts.Parameters(DOMAIN, asset, 0, anchor,
                HexFormat.of().parseHex(shardPolicy), HexFormat.of().parseHex("d1".repeat(28)), filled(0x31),
                layout.claimKeyPrefix(), layout.depositKeyPrefix(), layout.exitKeyPrefix(), layout.domainStatusKey(),
                maxSettle, maxExit, BigInteger.valueOf(floor), 6 * HOUR, 30 * DAY, maxPause));
    }

    /** The vault the settings' batch caps, floor, pause and component id derive, as the executor checks it. */
    static byte[] forConfig(Map<String, String> config) {
        String component = config.get("component-id");
        ProofKeyLayout layout = component == null ? ProofKeyLayout.standalone() : ProofKeyLayout.composite(component);
        return hash(layout, Integer.parseInt(config.getOrDefault("max-settle-batch", "16")),
                Integer.parseInt(config.getOrDefault("max-exit-batch", "8")),
                Long.parseLong(config.getOrDefault("continuation-floor", "2000000")),
                Long.parseLong(config.getOrDefault("max-pause-ms", String.valueOf(7 * DAY))));
    }

    /**
     * The settings with vault 0's script hash, address and (julc) shard re-derived from the settings' own pins, as a
     * settings-only test needs after changing a script parameter.
     */
    static Map<String, String> derive(Map<String, String> config) {
        String component = config.get("component-id");
        ProofKeyLayout layout = component == null ? ProofKeyLayout.standalone()
                : ProofKeyLayout.composite(component.trim());
        Hash32 domain = GatewayIds.domainId(Integer.parseInt(config.get("domain.address-network-id")),
                Long.parseLong(config.get("domain.network-magic")), config.get("domain.chain-id"),
                Hash32.ofHex(config.get("domain.genesis-id")), "asset-payments", "anchored-claim-vault-v1", 1);
        String asset = config.get("vaults.0.asset");
        AssetId id = asset.equals("lovelace") ? AssetId.ADA
                : AssetId.ofHex(asset.substring(0, asset.indexOf('.')), asset.substring(asset.indexOf('.') + 1));
        var anchor = new VaultPins.Anchor(hex(config.get("anchor.thread-policy-id")),
                hex(config.getOrDefault("anchor.thread-asset-name", "")), hex(config.get("anchor.script-hash")),
                hex(config.get("anchor.genesis-id")),
                config.get("anchor.application-id").getBytes(StandardCharsets.US_ASCII),
                config.get("anchor.commitment-profile").getBytes(StandardCharsets.US_ASCII),
                hex(config.get("anchor.format-fingerprint")));
        byte[] vault = DedicatedVaultScripts.scriptHash(new DedicatedVaultScripts.Parameters(domain, id,
                Integer.parseInt(config.get("domain.address-network-id")), anchor,
                hex(config.get("vaults.0.shard-policy-id")), hex(config.get("exit-mode.policy-id")),
                hex(config.get("exit-mode.script-hash")), layout.claimKeyPrefix(), layout.depositKeyPrefix(),
                layout.exitKeyPrefix(), layout.domainStatusKey(),
                Integer.parseInt(config.getOrDefault("max-settle-batch", "16")),
                Integer.parseInt(config.getOrDefault("max-exit-batch", "8")),
                new BigInteger(config.getOrDefault("continuation-floor", "2000000")), 6 * HOUR, 30 * DAY,
                Long.parseLong(config.getOrDefault("max-pause-ms", String.valueOf(7 * DAY)))));
        byte[] shard = org.yanoproject.x.assets.cardano.support.settlement.ShardBackend.JULC.derive(
                hex(config.get("vaults.0.shard-policy-id")), vault, 0).scriptHash();
        Map<String, String> out = new java.util.LinkedHashMap<>(config);
        out.put("vaults.0.script-hash", HexFormat.of().formatHex(vault));
        out.put("vaults.0.address", enterprise(vault));
        out.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(shard));
        out.put("vaults.0.shard-address", enterprise(shard));
        return out;
    }

    static String enterprise(byte[] scriptHash) {
        return com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(scriptHash),
                com.bloxbean.cardano.client.common.model.Networks.testnet()).getAddress();
    }

    private static byte[] hex(String value) {
        return HexFormat.of().parseHex(value.trim());
    }

    private static byte[] filled(int value) {
        byte[] out = new byte[28];
        java.util.Arrays.fill(out, (byte) value);
        return out;
    }
}
