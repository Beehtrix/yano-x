package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.VaultAddresses;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.asset;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.bounded;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.hex;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.optional;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.required;

/**
 * The consensus settings of an {@code asset-vault-payout-v1} or {@code asset-shard-bootstrap-v1} observer
 * (ADR-059 D8c, D10), read from {@code yano.app-chain.observers.<id>.*}:
 *
 * <pre>
 * domain.*                     as for asset-vault-deposit-v1 (the GatewayDomain)
 * vaults.N.asset               lovelace | &lt;policy hex&gt;.&lt;asset name hex&gt;   (N = 0, 1, ... contiguous)
 * vaults.N.script-hash         56 lowercase hex
 * vaults.N.address             canonical bech32 enterprise script address of that hash
 * vaults.N.vault-id            optional; must equal the derived VaultId
 * shard-backend                julc | aiken, default julc: the nullifier-shard validator of every vault (r23)
 * vaults.N.shard-policy-id     56 lowercase hex: the shard-backend's shard validator(seed) of this vault, which is
 *                              its own thread policy; its tokens are named [i] ‖ script-hash
 * vaults.N.shard-script-hash   56 lowercase hex: the same hash (the shard script is its own thread policy)
 * vaults.N.shard-address       canonical bech32 enterprise script address of the shard hash
 * vaults.N.shard-seed          txhash#index: the shard's seed; the shard-backend's shard (native, or the CIP-113
 *                              variant for a cip113 vault) of it must be shard-script-hash
 * vaults.N.custody             native (default) | cip113 (ADR-061)
 * vaults.N.cip113.plb-hash     56 hex, for cip113: the pinned deployment's base script
 * vaults.N.cip113.exit-delegate-hash  56 hex, for cip113: the exit delegate e the custody script h takes
 * programmable-backend         julc | aiken, default julc: the custody backend of every CIP-113 vault (ADR-061 D3)
 * min-stability-depth          1..100000, default 1
 * open-vault.*                 ADR-065: the optional open vault, its shard the shard-backend's shard of it
 *                              ({@link OpenVaultObserverSettings})
 * </pre>
 *
 * The vault set is fixed at genesis (D5). Every value is part of the observer's consensus identity; invalid settings
 * fail startup. The vault script hash is pinned (deriving it needs the whole vault profile). The shard script hash
 * is pinned too, and must equal the shard policy id: the shard script ({@link ShardBackend#derive} of its seed) is
 * its own one-shot thread policy, mints the tokens {@code [i] ‖ vaultScriptHash} only at its own address with the
 * empty root (carrier-token provenance), and the vault pins it. Members with different backends have different
 * consensus identities.
 */
record AssetVaultShardSettings(DomainSettings domain, ShardBackend shardBackend, List<Vault> vaults,
                               int minStabilityDepth, ProgrammableBackend programmableBackend,
                               Optional<OpenVaultObserverSettings> openVault) {
    /** The nullifier-shard backend setting (ADR-059 r23). */
    static final String SHARD_BACKEND = "shard-backend";
    /** The CIP-113 custody backend setting (ADR-061 D3). */
    static final String PROGRAMMABLE_BACKEND = "programmable-backend";
    private static final Set<String> VAULT_KEYS = Set.of("asset", "ordinal", "script-hash", "address", "vault-id",
            "shard-policy-id", "shard-script-hash", "shard-address", "shard-seed", "custody", "cip113.plb-hash",
            "cip113.exit-delegate-hash");

    /** One vault and its nullifier shard thread. */
    record Vault(int index, Hash32 vaultId, AssetId asset, byte[] scriptHash, String address, byte[] shardPolicyId,
                 byte[] shardScriptHash, String shardAddress, ResolvedOutput.Outpoint shardSeed,
                 Optional<byte[]> plbHash, Optional<byte[]> exitDelegateHash) {
        Vault(int index, Hash32 vaultId, AssetId asset, byte[] scriptHash, String address, byte[] shardPolicyId,
              byte[] shardScriptHash, String shardAddress, ResolvedOutput.Outpoint shardSeed) {
            this(index, vaultId, asset, scriptHash, address, shardPolicyId, shardScriptHash, shardAddress, shardSeed,
                    Optional.empty(), Optional.empty());
        }

        /** ADR-061: a CIP-113 vault, whose address is its smart wallet and whose shard is the binding variant. */
        boolean programmable() {
            return plbHash.isPresent();
        }

        Vault {
            Objects.requireNonNull(shardSeed, "shard seed");
            Objects.requireNonNull(plbHash, "plb hash");
            Objects.requireNonNull(exitDelegateHash, "exit delegate hash");
            if (plbHash.isPresent() != exitDelegateHash.isPresent()) {
                throw new IllegalArgumentException("a CIP-113 vault pins both its PLB hash and its exit delegate");
            }
            plbHash = plbHash.map(byte[]::clone);
            exitDelegateHash = exitDelegateHash.map(byte[]::clone);
            scriptHash = scriptHash.clone();
            shardPolicyId = shardPolicyId.clone();
            shardScriptHash = shardScriptHash.clone();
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

        @Override
        public boolean equals(Object other) {
            return other instanceof Vault that && index == that.index && vaultId.equals(that.vaultId)
                    && asset.equals(that.asset) && Arrays.equals(scriptHash, that.scriptHash)
                    && address.equals(that.address) && Arrays.equals(shardPolicyId, that.shardPolicyId)
                    && Arrays.equals(shardScriptHash, that.shardScriptHash) && shardAddress.equals(that.shardAddress)
                    && shardSeed.equals(that.shardSeed);
        }

        @Override
        public int hashCode() {
            return Objects.hash(index, vaultId, address, shardAddress);
        }
    }

    AssetVaultShardSettings {
        vaults = List.copyOf(vaults);
    }

    static AssetVaultShardSettings parse(Map<String, String> settings) {
        DomainSettings domain = DomainSettings.parse(settings);
        ShardBackend backend = ShardBackend.parse(settings.get(SHARD_BACKEND));
        ProgrammableBackend programmableBackend = ProgrammableBackend.parse(settings.get(PROGRAMMABLE_BACKEND));
        List<Vault> vaults = new ArrayList<>();
        Set<AssetId> assets = new HashSet<>();
        Set<String> addresses = new HashSet<>();
        Set<String> policies = new HashSet<>();
        for (int index = 0; settings.containsKey("vaults." + index + ".asset"); index++) {
            if (index >= AssetVaultDepositSettings.MAX_VAULTS) throw new IllegalArgumentException("at most 16 vaults");
            String prefix = "vaults." + index + ".";
            AssetId asset = asset(required(settings, prefix + "asset"), prefix + "asset");
            if (!assets.add(asset)) throw new IllegalArgumentException("v1 allows one vault per asset (I29)");
            if (!"0".equals(optional(settings, prefix + "ordinal", "0"))) {
                throw new IllegalArgumentException(prefix + "ordinal must be 0 in v1");
            }
            byte[] scriptHash = hex(required(settings, prefix + "script-hash"), 28, prefix + "script-hash");
            String custody = optional(settings, prefix + "custody", "native");
            Optional<byte[]> plb = Optional.empty();
            Optional<byte[]> exitDelegate = Optional.empty();
            String address;
            if (custody.equals("cip113")) {
                // ADR-061 D4: the observer reads the continuation at the full vault smart-wallet address.
                plb = Optional.of(hex(required(settings, prefix + "cip113.plb-hash"), 28, prefix + "cip113.plb-hash"));
                exitDelegate = Optional.of(hex(required(settings, prefix + "cip113.exit-delegate-hash"), 28,
                        prefix + "cip113.exit-delegate-hash"));
                address = required(settings, prefix + "address");
                byte[] expected = org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend
                        .smartWallet(plb.get(), scriptHash, domain.addressNetworkId());
                if (!Arrays.equals(L1Tx.addressBytes(address), expected)) {
                    throw new IllegalArgumentException(prefix + "address must be the vault smart wallet");
                }
            } else if (custody.equals("native")) {
                address = VaultAddresses.requireEnterpriseScript(required(settings, prefix + "address"),
                        scriptHash, domain.addressNetworkId());
            } else {
                throw new IllegalArgumentException(prefix + "custody must be native or cip113");
            }
            byte[] shardPolicy = hex(required(settings, prefix + "shard-policy-id"), 28, prefix + "shard-policy-id");
            byte[] shardHash = hex(required(settings, prefix + "shard-script-hash"), 28, prefix + "shard-script-hash");
            String shardAddress = VaultAddresses.requireEnterpriseScript(required(settings, prefix + "shard-address"),
                    shardHash, domain.addressNetworkId());
            if (!Arrays.equals(shardPolicy, shardHash)) {
                // Carrier-token provenance: the shard script is its own thread policy.
                throw new IllegalArgumentException(prefix + "shard-script-hash must equal " + prefix
                        + "shard-policy-id: the shard script is its own thread policy");
            }
            // The backend and the custody type select the shard template; the seed is its one parameter.
            ResolvedOutput.Outpoint shardSeed = ShardBackend.parseSeed(settings.get(prefix + "shard-seed"),
                    prefix + "shard-seed");
            backend.requireDerived(shardSeed, plb.isPresent(), domain.addressNetworkId(), shardHash,
                    prefix + "shard-script-hash");
            if (!addresses.add(address) || !addresses.add(shardAddress)) {
                throw new IllegalArgumentException("vault and shard addresses must be distinct");
            }
            if (!policies.add(HexFormat.of().formatHex(shardPolicy))) {
                throw new IllegalArgumentException("each vault has its own shard thread policy (D8c)");
            }
            Hash32 vaultId = GatewayIds.vaultId(domain.domainId(), asset, 0);
            String declared = settings.get(prefix + "vault-id");
            if (declared != null && !declared.trim().equals(vaultId.hex())) {
                throw new IllegalArgumentException(prefix + "vault-id differs from the derived VaultId " + vaultId);
            }
            vaults.add(new Vault(index, vaultId, asset, scriptHash, address, shardPolicy, shardHash, shardAddress,
                    shardSeed, plb, exitDelegate));
        }
        if (vaults.isEmpty()) throw new IllegalArgumentException("at least one vault (vaults.0.*) is required");
        for (String key : settings.keySet()) {
            if (!key.startsWith("vaults.")) continue;
            String rest = key.substring("vaults.".length());
            int dot = rest.indexOf('.');
            int index;
            try {
                index = dot < 0 ? -1 : Integer.parseInt(rest.substring(0, dot));
            } catch (NumberFormatException invalid) {
                index = -1;
            }
            if (index < 0 || index >= vaults.size() || !VAULT_KEYS.contains(rest.substring(dot + 1))) {
                throw new IllegalArgumentException("unknown vault setting " + key);
            }
        }
        int minDepth = (int) bounded(optional(settings, "min-stability-depth", "1"), 1, 100_000,
                "min-stability-depth");
        Optional<OpenVaultObserverSettings> openVault = OpenVaultObserverSettings.parse(settings, domain.domainId(),
                domain.addressNetworkId(), Optional.of(backend));
        openVault.ifPresent(open -> {
            if (addresses.contains(open.address()) || addresses.contains(open.shardAddress())
                    || policies.contains(open.shardPolicyHex())) {
                throw new IllegalArgumentException("the open vault has its own addresses and shard policy (D1)");
            }
        });
        return new AssetVaultShardSettings(domain, backend, vaults, minDepth, programmableBackend, openVault);
    }

    /** Every consensus-relevant value in a fixed order and normalized form. */
    List<String> identityFields() {
        Map<String, String> fields = new LinkedHashMap<>();
        domain.identityFields(fields);
        fields.put(SHARD_BACKEND, shardBackend.id());
        for (Vault vault : vaults) {
            String prefix = "vaults." + vault.index() + ".";
            fields.put(prefix + "vault-id", vault.vaultId().hex());
            fields.put(prefix + "asset", vault.asset().toString());
            fields.put(prefix + "script-hash", HexFormat.of().formatHex(vault.scriptHash()));
            fields.put(prefix + "address", vault.address());
            fields.put(prefix + "shard-policy-id", vault.shardPolicyHex());
            fields.put(prefix + "shard-script-hash", HexFormat.of().formatHex(vault.shardScriptHash()));
            fields.put(prefix + "shard-address", vault.shardAddress());
            fields.put(prefix + "shard-seed", vault.shardSeed().toString());
            vault.plbHash().ifPresent(plb -> {
                fields.put(prefix + "custody", "cip113");
                fields.put(prefix + "cip113.plb-hash", HexFormat.of().formatHex(plb));
                fields.put(prefix + "cip113.exit-delegate-hash",
                        HexFormat.of().formatHex(vault.exitDelegateHash().orElseThrow()));
            });
        }
        // ADR-061 D3: the custody backend determines h and e, so it is part of the identity of a CIP-113 domain; a
        // native domain's identity bytes are unchanged.
        if (vaults.stream().anyMatch(Vault::programmable)) {
            fields.put(PROGRAMMABLE_BACKEND, programmableBackend.id());
        }
        // ADR-065 D5: the open-vault block; absent, the identity bytes are unchanged (I55).
        openVault.ifPresent(open -> open.identityFields(fields));
        fields.put("min-stability-depth", String.valueOf(minStabilityDepth));
        List<String> out = new ArrayList<>();
        fields.forEach((key, value) -> out.add(key + "=" + value));
        return out;
    }
}
