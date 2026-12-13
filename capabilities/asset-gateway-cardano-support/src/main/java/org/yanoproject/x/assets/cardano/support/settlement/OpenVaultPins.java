package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * The pinned identity of the ADR-065 open vault, as its scripts were parameterized (D1, D3, D14): one script, one
 * enterprise address, one exit delegate {@code e} and one shard set for every lane. Node settings name only these; the
 * pins of a lane ({@link #lane}) are derived at runtime from the committed registry (D12), never from a request.
 *
 * @param scriptHash      the open vault's script hash, the selected backend's script for the parameters
 * @param address         the exact enterprise address of {@code scriptHash} (raw bytes)
 * @param shardScriptHash the shard script {@code AssetShardValidator(shardSeed)} of {@code shardBackend}, its own
 *                        thread policy, so equal to {@code shardPolicyId} (checked here)
 * @param shardSeed       the shard's seed outpoint
 * @param exitKeyPrefix   the exit-leaf key prefix a {@code BalanceExit} proves under (D16)
 */
public record OpenVaultPins(VaultPins.Open open, int addressNetworkId, byte[] scriptHash, byte[] address,
                            byte[] shardPolicyId, byte[] shardScriptHash, byte[] shardAddress,
                            ResolvedOutput.Outpoint shardSeed, VaultPins.Anchor anchor,
                            byte[] exitModePolicyId, byte[] exitModeScriptHash, byte[] claimKeyPrefix,
                            byte[] depositKeyPrefix, byte[] exitKeyPrefix, byte[] domainStatusKey,
                            BigInteger continuationFloor, int maxSettleBatch, int maxExitBatch, long maxPauseMs,
                            ShardBackend shardBackend) {
    public OpenVaultPins {
        Objects.requireNonNull(open, "open");
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(shardBackend, "shard backend");
        Objects.requireNonNull(continuationFloor, "continuation floor");
        scriptHash = scriptHash.clone();
        address = address.clone();
        shardPolicyId = shardPolicyId.clone();
        shardScriptHash = shardScriptHash.clone();
        shardAddress = shardAddress.clone();
        exitModePolicyId = exitModePolicyId.clone();
        exitModeScriptHash = exitModeScriptHash.clone();
        claimKeyPrefix = claimKeyPrefix.clone();
        depositKeyPrefix = depositKeyPrefix.clone();
        exitKeyPrefix = exitKeyPrefix.clone();
        domainStatusKey = domainStatusKey.clone();
        if (!Arrays.equals(shardPolicyId, shardScriptHash)) {
            throw new IllegalArgumentException("the shard script is its own thread policy: the open vault's shard"
                    + " policy id is its shard script hash");
        }
        shardBackend.requireDerived(Objects.requireNonNull(shardSeed, "shard seed"), false, addressNetworkId,
                shardScriptHash, "open-vault shard script hash");
        if (address.length != 29 || (address[0] & 0xff) != (0x70 | addressNetworkId)
                || !Arrays.equals(Arrays.copyOfRange(address, 1, 29), scriptHash)) {
            throw new IllegalArgumentException("the open-vault address is the enterprise address of its script hash");
        }
    }

    public Hash32 openVaultId() {
        return open.openVaultId();
    }

    public Hash32 laneId(AssetId asset) {
        return GatewayIds.laneId(open.domainId(), asset);
    }

    /** {@code laneOf(value)} of a value's native assets (D2): the lane of its one asset, or {@code OpenVaultId}. */
    public Hash32 laneOf(Map<AssetId, BigInteger> nativeAssets) {
        return GatewayIds.laneOf(open.domainId(), nativeAssets);
    }

    /** The pins of {@code lane} (D12): this open vault with {@code vaultId = laneId(lane)}. */
    public VaultPins lane(AssetId lane) {
        return VaultPins.openLane(open, lane, addressNetworkId, scriptHash, address, shardPolicyId, shardScriptHash,
                shardAddress, shardSeed, anchor, exitModePolicyId, exitModeScriptHash, claimKeyPrefix, depositKeyPrefix,
                domainStatusKey, continuationFloor, maxSettleBatch, maxExitBatch, maxPauseMs, shardBackend);
    }

    @Override
    public byte[] scriptHash() {
        return scriptHash.clone();
    }

    @Override
    public byte[] address() {
        return address.clone();
    }

    @Override
    public byte[] shardPolicyId() {
        return shardPolicyId.clone();
    }

    @Override
    public byte[] shardScriptHash() {
        return shardScriptHash.clone();
    }

    @Override
    public byte[] shardAddress() {
        return shardAddress.clone();
    }

    @Override
    public byte[] exitModePolicyId() {
        return exitModePolicyId.clone();
    }

    @Override
    public byte[] exitModeScriptHash() {
        return exitModeScriptHash.clone();
    }

    @Override
    public byte[] claimKeyPrefix() {
        return claimKeyPrefix.clone();
    }

    @Override
    public byte[] depositKeyPrefix() {
        return depositKeyPrefix.clone();
    }

    @Override
    public byte[] exitKeyPrefix() {
        return exitKeyPrefix.clone();
    }

    @Override
    public byte[] domainStatusKey() {
        return domainStatusKey.clone();
    }
}
