package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The pinned identity of one vault and its shard threads, as its scripts were parameterized (ADR-059 D4, D8, D8b,
 * D8c). The builder and the co-sign body check read every rule from here, never from a request.
 *
 * @param vaultAddress       the exact enterprise vault address (raw bytes): V8 exact addresses
 * @param shardScriptHash    the shard script hash: {@code shardBackend}'s shard validator applied to its seed
 *                           outpoint; the shard script is its own thread policy, so it equals {@code shardPolicyId}
 * @param shardAddress       the exact enterprise shard address (raw bytes)
 * @param shardSeed          the shard's seed outpoint: {@code shardBackend}'s shard (native, or the CIP-113 variant
 *                           for a CIP-113 vault) of it must be {@code shardScriptHash} (checked here)
 * @param shardPolicyId      the vault's one-shot shard thread policy, the shard script hash; the token of shard
 *                           {@code i} is named {@code [i] ‖ vaultScriptHash} (carrier-token provenance)
 * @param claimKeyPrefix     the vault's {@code claimKeyPrefix} (V2)
 * @param depositKeyPrefix   the vault's {@code depositKeyPrefix}: a deposit record's key is it followed by the
 *                           {@code DepositId} ({@code Accept}, D8f)
 * @param domainStatusKey    the vault's pinned status key (V3)
 * @param continuationFloor  the profile's {@code continuationFloor} (V6)
 * @param maxSettleBatch     the profile's {@code maxSettleBatch} (16, BUDGETS.md)
 * @param maxExitBatch       the profile's {@code maxExitBatch} (8, BUDGETS.md)
 * @param maxPauseMs         the vault's {@code maxPauseMs} (V3 maximum claim age)
 * @param shardBackend       the deployment's nullifier-shard backend (D8c, r23); the body checks and builders only
 *                           read the pinned shard hash and address, so they serve either backend
 * @param programmable       ADR-061: present for a CIP-113 vault, whose {@code vaultScriptHash} is the custody
 *                           script {@code h}, whose {@code vaultAddress} is the 57-byte vault smart wallet
 *                           {@code base(Script(PLB), Script(h))}, and whose shard is the binding variant
 *                           ({@link ShardBackend#deriveProgrammable})
 * @param open               ADR-065: present for one lane of the open vault. {@code vaultId} is then the lane id
 *                           {@code laneId(asset)}, {@code asset} the lane asset, and the script, address and shard pins
 *                           are the open vault's own, shared by every lane ({@link #shardSetId()})
 */
public record VaultPins(Hash32 vaultId, AssetId asset, int addressNetworkId, byte[] vaultScriptHash,
                        byte[] vaultAddress, byte[] shardPolicyId, byte[] shardScriptHash, byte[] shardAddress,
                        ResolvedOutput.Outpoint shardSeed, Anchor anchor, byte[] exitModePolicyId,
                        byte[] exitModeScriptHash, byte[] claimKeyPrefix, byte[] depositKeyPrefix,
                        byte[] domainStatusKey, BigInteger continuationFloor, int maxSettleBatch, int maxExitBatch,
                        long maxPauseMs, ShardBackend shardBackend, Optional<Programmable> programmable,
                        Optional<Open> open) {
    /** The on-chain bound of a continuation's id list, whatever the profile says (r16). */
    public static final int ON_CHAIN_MAX_BATCH = 64;

    /**
     * The custody kind of a CIP-113 vault (ADR-061 D1, D3, D12): the pinned deployment, the exit delegate {@code e}
     * and the custody backend that derived {@code h} and {@code e}, and the deployment's L1 locations the builders and
     * members read: the protocol-params and registry-node addresses, the reference-script UTxOs of the CIP-113 scripts
     * a vault transaction runs, and the substandard whose adapter builds the asset's hook redeemer.
     */
    public record Programmable(ProgrammableVaultTxAssembler.Deployment deployment, byte[] exitDelegateHash,
                               ProgrammableBackend backend, byte[] paramsAddress, byte[] registryAddress,
                               List<ResolvedOutput.Outpoint> referenceScripts, String substandard) {
        public Programmable {
            Objects.requireNonNull(deployment, "deployment");
            exitDelegateHash = hash(exitDelegateHash, "exit delegate hash");
            Objects.requireNonNull(backend, "backend");
            paramsAddress = Objects.requireNonNull(paramsAddress, "params address").clone();
            registryAddress = Objects.requireNonNull(registryAddress, "registry address").clone();
            referenceScripts = List.copyOf(referenceScripts);
            Objects.requireNonNull(substandard, "substandard");
        }

        @Override
        public byte[] exitDelegateHash() {
            return exitDelegateHash.clone();
        }

        @Override
        public byte[] paramsAddress() {
            return paramsAddress.clone();
        }

        @Override
        public byte[] registryAddress() {
            return registryAddress.clone();
        }
    }

    /**
     * ADR-065: the open vault a lane belongs to. Its pins are derived at runtime from the committed registry (D12): the
     * open vault's own pins with the lane asset and {@code laneId}. Node settings list only the open vault.
     *
     * @param domainId         the {@code GatewayDomain} the lane and open-vault ids derive from
     * @param exitDelegateHash the exit delegate {@code e} (D14) the open vault takes as its last parameter
     * @param backend          the backend that derived the open vault and {@code e} (D15)
     */
    public record Open(Hash32 domainId, byte[] exitDelegateHash, OpenVaultBackend backend) {
        public Open {
            Objects.requireNonNull(domainId, "domain id");
            exitDelegateHash = hash(exitDelegateHash, "exit delegate hash");
            Objects.requireNonNull(backend, "backend");
        }

        @Override
        public byte[] exitDelegateHash() {
            return exitDelegateHash.clone();
        }

        /** {@code OpenVaultId} (D2): the id of open-vault outputs that do not carry exactly one native asset. */
        public Hash32 openVaultId() {
            return org.yanoproject.x.assets.contracts.GatewayIds.openVaultId(domainId);
        }
    }

    /** A dedicated vault's pins, native or CIP-113. */
    public VaultPins(Hash32 vaultId, AssetId asset, int addressNetworkId, byte[] vaultScriptHash,
                     byte[] vaultAddress, byte[] shardPolicyId, byte[] shardScriptHash, byte[] shardAddress,
                     ResolvedOutput.Outpoint shardSeed, Anchor anchor, byte[] exitModePolicyId,
                     byte[] exitModeScriptHash, byte[] claimKeyPrefix, byte[] depositKeyPrefix,
                     byte[] domainStatusKey, BigInteger continuationFloor, int maxSettleBatch, int maxExitBatch,
                     long maxPauseMs, ShardBackend shardBackend, Optional<Programmable> programmable) {
        this(vaultId, asset, addressNetworkId, vaultScriptHash, vaultAddress, shardPolicyId, shardScriptHash,
                shardAddress, shardSeed, anchor, exitModePolicyId, exitModeScriptHash, claimKeyPrefix,
                depositKeyPrefix, domainStatusKey, continuationFloor, maxSettleBatch, maxExitBatch, maxPauseMs,
                shardBackend, programmable, Optional.empty());
    }

    /**
     * ADR-065 D12: the pins of {@code lane} in the open vault named by {@code open}: {@code vaultId = laneId(lane)}, and
     * the open vault's script, address, shard, anchor, exit-mode thread and profile.
     */
    public static VaultPins openLane(Open open, AssetId lane, int addressNetworkId, byte[] openVaultScriptHash,
                                     byte[] openVaultAddress, byte[] shardPolicyId, byte[] shardScriptHash,
                                     byte[] shardAddress, ResolvedOutput.Outpoint shardSeed, Anchor anchor,
                                     byte[] exitModePolicyId, byte[] exitModeScriptHash, byte[] claimKeyPrefix,
                                     byte[] depositKeyPrefix, byte[] domainStatusKey, BigInteger continuationFloor, int maxSettleBatch,
                                     int maxExitBatch, long maxPauseMs, ShardBackend shardBackend) {
        return new VaultPins(org.yanoproject.x.assets.contracts.GatewayIds.laneId(open.domainId(), lane), lane,
                addressNetworkId, openVaultScriptHash, openVaultAddress, shardPolicyId, shardScriptHash, shardAddress,
                shardSeed, anchor, exitModePolicyId, exitModeScriptHash, claimKeyPrefix, depositKeyPrefix,
                domainStatusKey, continuationFloor, maxSettleBatch, maxExitBatch, maxPauseMs, shardBackend,
                Optional.empty(), Optional.of(open));
    }

    /** ADR-065: these pins for another lane of the same open vault. */
    public VaultPins withLane(AssetId lane) {
        Open pinned = open.orElseThrow(() -> new IllegalStateException("not a lane of the open vault"));
        return openLane(pinned, lane, addressNetworkId, vaultScriptHash, vaultAddress, shardPolicyId,
                shardScriptHash, shardAddress, shardSeed, anchor, exitModePolicyId, exitModeScriptHash, claimKeyPrefix,
                depositKeyPrefix, domainStatusKey, continuationFloor, maxSettleBatch, maxExitBatch, maxPauseMs,
                shardBackend);
    }

    /** ADR-065: true for a lane of the open vault. */
    public boolean openVault() {
        return open.isPresent();
    }

    /**
     * The id that names this vault's shard set: the vault id of a dedicated vault, and {@code OpenVaultId} for a lane,
     * whose shards every lane shares (D12: a shard mirror is the union of every lane's paid ids).
     */
    public Hash32 shardSetId() {
        return open.map(Open::openVaultId).orElse(vaultId);
    }

    /** A native vault's pins. */
    public VaultPins(Hash32 vaultId, AssetId asset, int addressNetworkId, byte[] vaultScriptHash,
                     byte[] vaultAddress, byte[] shardPolicyId, byte[] shardScriptHash, byte[] shardAddress,
                     ResolvedOutput.Outpoint shardSeed, Anchor anchor, byte[] exitModePolicyId,
                     byte[] exitModeScriptHash, byte[] claimKeyPrefix, byte[] depositKeyPrefix,
                     byte[] domainStatusKey, BigInteger continuationFloor, int maxSettleBatch, int maxExitBatch,
                     long maxPauseMs, ShardBackend shardBackend) {
        this(vaultId, asset, addressNetworkId, vaultScriptHash, vaultAddress, shardPolicyId, shardScriptHash,
                shardAddress, shardSeed, anchor, exitModePolicyId, exitModeScriptHash, claimKeyPrefix, depositKeyPrefix,
                domainStatusKey, continuationFloor, maxSettleBatch, maxExitBatch, maxPauseMs, shardBackend,
                Optional.empty());
    }

    /** The pinned anchor identity (D8b). */
    public record Anchor(byte[] threadPolicyId, byte[] threadAssetName, byte[] scriptHash, byte[] genesisId,
                         byte[] applicationId, byte[] commitmentProfile, byte[] formatFingerprint) {
        public Anchor {
            threadPolicyId = hash(threadPolicyId, "anchor thread policy");
            threadAssetName = Objects.requireNonNull(threadAssetName, "anchor thread name").clone();
            scriptHash = hash(scriptHash, "anchor script hash");
            genesisId = Objects.requireNonNull(genesisId, "genesis id").clone();
            applicationId = Objects.requireNonNull(applicationId, "application id").clone();
            commitmentProfile = Objects.requireNonNull(commitmentProfile, "commitment profile").clone();
            formatFingerprint = Objects.requireNonNull(formatFingerprint, "format fingerprint").clone();
        }
    }

    public VaultPins {
        Objects.requireNonNull(vaultId, "vault id");
        Objects.requireNonNull(asset, "asset");
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(shardBackend, "shard backend");
        Objects.requireNonNull(programmable, "programmable");
        Objects.requireNonNull(open, "open");
        if (open.isPresent()) {
            if (programmable.isPresent()) throw new IllegalArgumentException("an open-vault lane is native custody");
            if (asset.isAda()) throw new IllegalArgumentException("there is no ADA lane (ADR-065 D2)");
            if (!vaultId.equals(org.yanoproject.x.assets.contracts.GatewayIds.laneId(open.get().domainId(), asset))) {
                throw new IllegalArgumentException("an open-vault lane's vault id is laneId(asset) (ADR-065 D2)");
            }
        }
        vaultScriptHash = hash(vaultScriptHash, "vault script hash");
        shardPolicyId = hash(shardPolicyId, "shard policy id");
        shardScriptHash = hash(shardScriptHash, "shard script hash");
        exitModePolicyId = hash(exitModePolicyId, "exit-mode policy id");
        exitModeScriptHash = hash(exitModeScriptHash, "exit-mode script hash");
        if (programmable.isPresent()) {
            if (asset.isAda()) throw new IllegalArgumentException("a CIP-113 vault holds a native asset");
            byte[] wallet = ProgrammableBackend.smartWallet(programmable.get().deployment().plbHash(), vaultScriptHash,
                    addressNetworkId);
            if (vaultAddress == null || !Arrays.equals(vaultAddress, wallet)
                    || programmable.get().deployment().networkId() != addressNetworkId) {
                throw new IllegalArgumentException("vault address must be the vault smart wallet base(Script(PLB),"
                        + " Script(script-hash))");
            }
            vaultAddress = vaultAddress.clone();
        } else {
            vaultAddress = enterpriseScript(vaultAddress, vaultScriptHash, addressNetworkId, "vault address");
        }
        shardAddress = enterpriseScript(shardAddress, shardScriptHash, addressNetworkId, "shard address");
        if (!Arrays.equals(shardPolicyId, shardScriptHash)) {
            throw new IllegalArgumentException("the shard script is its own thread policy: the shard policy id is the"
                    + " shard script hash");
        }
        shardBackend.requireDerived(shardSeed, programmable.isPresent(), addressNetworkId, shardScriptHash,
                "shard script hash");
        claimKeyPrefix = Objects.requireNonNull(claimKeyPrefix, "claim key prefix").clone();
        depositKeyPrefix = Objects.requireNonNull(depositKeyPrefix, "deposit key prefix").clone();
        domainStatusKey = Objects.requireNonNull(domainStatusKey, "domain status key").clone();
        if (continuationFloor == null || continuationFloor.signum() <= 0) {
            throw new IllegalArgumentException("continuation floor is positive");
        }
        if (maxSettleBatch < 1 || maxSettleBatch > ON_CHAIN_MAX_BATCH || maxExitBatch < 1
                || maxExitBatch > ON_CHAIN_MAX_BATCH || maxPauseMs < 0) {
            throw new IllegalArgumentException("batch caps are 1-64");
        }
    }

    /** The shard script these pins name, derived from the backend's template and the seed. */
    public ShardBackend.ShardScript shardScript() {
        return shardBackend.derive(shardSeed, programmable.isPresent(), addressNetworkId);
    }

    /** ADR-061: true for a CIP-113 vault. */
    public boolean cip113() {
        return programmable.isPresent();
    }

    public boolean adaVault() {
        return asset.isAda();
    }

    /** The shard thread token's asset id for {@code shardIndex}: {@code [shardIndex] ‖ vaultScriptHash}. */
    public AssetId shardToken(int shardIndex) {
        return AssetId.of(shardPolicyId, ShardBackend.shardTokenName(shardIndex, vaultScriptHash));
    }

    /** The exit-mode thread token: named with the thread validator's hash (carrier-token provenance). */
    public AssetId exitModeToken() {
        return AssetId.of(exitModePolicyId, exitModeScriptHash);
    }

    public AssetId anchorToken() {
        return AssetId.of(anchor.threadPolicyId(), anchor.threadAssetName());
    }

    private static byte[] hash(byte[] value, String name) {
        if (value == null || value.length != 28) throw new IllegalArgumentException(name + " must be 28 bytes");
        return value.clone();
    }

    private static byte[] enterpriseScript(byte[] address, byte[] scriptHash, int networkId, String name) {
        if (address == null || address.length != 29 || (address[0] & 0xff) != (0x70 | networkId)
                || !Arrays.equals(Arrays.copyOfRange(address, 1, 29), scriptHash)) {
            throw new IllegalArgumentException(name + " must be the enterprise script address of its hash");
        }
        return address.clone();
    }
}
