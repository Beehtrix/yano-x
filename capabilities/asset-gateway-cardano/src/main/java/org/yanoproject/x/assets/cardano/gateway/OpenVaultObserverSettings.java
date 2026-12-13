package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.Address;
import org.yanoproject.x.assets.cardano.support.VaultAddresses;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.hex;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.required;

/**
 * The optional {@code open-vault} block of the three gateway observers (ADR-065 D5), read from
 * {@code yano.app-chain.observers.<id>.open-vault.*} with exactly the keys the {@code asset-payments} ledger compares
 * with its own genesis block:
 *
 * <pre>
 * open-vault.script-hash    56 lowercase hex: the open vault script (the backend's script for the genesis parameters)
 * open-vault.address        canonical bech32 enterprise script address of that hash
 * open-vault.shard-policy   56 lowercase hex: the open vault's own one-shot shard thread policy (D1)
 * open-vault.shard-address  canonical bech32 enterprise address of AssetShardValidator(shard-policy, script-hash) of
 *                           the observer's shard-backend (the payout and bootstrap observers check the derivation)
 * open-vault.backend        aiken (default) | julc (D15)
 * </pre>
 *
 * The block is part of the observer's consensus identity; when it is absent nothing is added, so the identity bytes
 * are exactly those of an observer built before ADR-065 (I55). It is a pure function of these settings: listing a lane
 * never changes it (I51).
 */
record OpenVaultObserverSettings(Hash32 openVaultId, byte[] scriptHash, String address, byte[] shardPolicyId,
                                 String shardAddress, OpenVaultBackend backend) {
    static final String PREFIX = "open-vault.";
    static final Set<String> KEYS = Set.of("script-hash", "address", "shard-policy", "shard-address", "backend");

    OpenVaultObserverSettings {
        scriptHash = scriptHash.clone();
        shardPolicyId = shardPolicyId.clone();
    }

    @Override
    public byte[] scriptHash() {
        return scriptHash.clone();
    }

    @Override
    public byte[] shardPolicyId() {
        return shardPolicyId.clone();
    }

    String shardPolicyHex() {
        return HexFormat.of().formatHex(shardPolicyId);
    }

    /**
     * The block, or empty when the settings name no {@code open-vault.*} key.
     *
     * @param shardBackend the observer's nullifier-shard backend, when it has one: the shard address must then be that
     *                     backend's shard of the open vault
     */
    static Optional<OpenVaultObserverSettings> parse(Map<String, String> settings, Hash32 domainId, int networkId,
                                                     Optional<ShardBackend> shardBackend) {
        boolean any = false;
        for (String key : settings.keySet()) {
            if (!key.startsWith(PREFIX)) continue;
            any = true;
            if (!KEYS.contains(key.substring(PREFIX.length()))) {
                throw new IllegalArgumentException("unknown open-vault setting " + key);
            }
        }
        if (!any) return Optional.empty();
        byte[] scriptHash = hex(required(settings, PREFIX + "script-hash"), 28, PREFIX + "script-hash");
        String address = VaultAddresses.requireEnterpriseScript(required(settings, PREFIX + "address"), scriptHash,
                networkId);
        byte[] shardPolicy = hex(required(settings, PREFIX + "shard-policy"), 28, PREFIX + "shard-policy");
        String shardAddressSetting = required(settings, PREFIX + "shard-address");
        byte[] shardHash;
        try {
            byte[] raw = new Address(shardAddressSetting).getBytes();
            if (raw.length != 29) throw new IllegalArgumentException("not an enterprise address");
            shardHash = Arrays.copyOfRange(raw, 1, 29);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(PREFIX + "shard-address must be an enterprise script address", invalid);
        }
        String shardAddress = VaultAddresses.requireEnterpriseScript(shardAddressSetting, shardHash, networkId);
        if (shardBackend.isPresent()) {
            byte[] derived = shardBackend.get().derive(shardPolicy, scriptHash, networkId).scriptHash();
            if (!Arrays.equals(derived, shardHash)) {
                throw new IllegalArgumentException(PREFIX + "shard-address is not the " + shardBackend.get().id()
                        + " shard of open-vault.shard-policy and open-vault.script-hash (expected script hash "
                        + HexFormat.of().formatHex(derived) + "; check shard-backend)");
            }
        }
        OpenVaultBackend backend = OpenVaultBackend.parse(settings.get(PREFIX + "backend"));
        return Optional.of(new OpenVaultObserverSettings(GatewayIds.openVaultId(domainId), scriptHash, address,
                shardPolicy, shardAddress, backend));
    }

    /** The identity fields of the block, after the observer's own. */
    void identityFields(Map<String, String> fields) {
        fields.put(PREFIX + "open-vault-id", openVaultId.hex());
        fields.put(PREFIX + "script-hash", HexFormat.of().formatHex(scriptHash));
        fields.put(PREFIX + "address", address);
        fields.put(PREFIX + "shard-policy", shardPolicyHex());
        fields.put(PREFIX + "shard-address", shardAddress);
        fields.put(PREFIX + "backend", backend.id());
    }
}
