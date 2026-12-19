package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * ADR-065 D12: the open vault's lanes as this node's committed state lists them. A lane's pins are the open vault's
 * pins with the lane asset and {@code laneId}, derived at runtime from the committed registry: {@code ap/lanes} names
 * the lane ids, and each id's registry entry names its asset, which must hash back to the id and name the open vault's
 * script. Node settings list only the open vault; observers never read this (I51).
 */
final class OpenVaultLanes {
    private OpenVaultLanes() {
    }

    /** The pins of every listed lane; empty without an open vault, and empty when the committed reads fail. */
    static List<VaultPins> lanes(AssetSettlementSettings settings, CommittedClaims committed) {
        if (settings.openVault().isEmpty()) return List.of();
        Optional<List<Hash32>> ids = committed.lanes();
        if (ids.isEmpty()) return List.of();
        List<VaultPins> lanes = new ArrayList<>();
        for (Hash32 id : ids.get()) lane(settings, committed, id).ifPresent(lanes::add);
        return List.copyOf(lanes);
    }

    /**
     * The pins of exactly the lanes {@code ids} (a lane list already read), each resolved once; an id that does not
     * resolve is left out, so a caller compares the sizes (ADR-065 Q10, Q18).
     */
    static List<VaultPins> resolve(AssetSettlementSettings settings, CommittedClaims committed, List<Hash32> ids) {
        List<VaultPins> lanes = new ArrayList<>();
        for (Hash32 id : ids) lane(settings, committed, id).ifPresent(lanes::add);
        return List.copyOf(lanes);
    }

    /** The pins of the listed lane {@code laneId}, from its committed registry entry. */
    static Optional<VaultPins> lane(AssetSettlementSettings settings, CommittedClaims committed, Hash32 laneId) {
        if (settings.openVault().isEmpty()) return Optional.empty();
        OpenVaultPins open = settings.openVault().get().pins();
        return committed.registry(laneId)
                .filter(entry -> !entry.asset().isAda())
                .filter(entry -> open.laneId(entry.asset()).equals(laneId))
                .filter(entry -> Arrays.equals(entry.scriptHash(), open.scriptHash()))
                .map(entry -> open.lane(entry.asset()));
    }

    /** The pins of the lane of {@code asset} when it is listed: the lane a request's redeemer names (D12). */
    static Optional<VaultPins> listedLane(AssetSettlementSettings settings, CommittedClaims committed,
                                          AssetId asset) {
        if (settings.openVault().isEmpty() || asset.isAda()) return Optional.empty();
        Hash32 laneId = settings.openVault().get().pins().laneId(asset);
        Optional<List<Hash32>> ids = committed.lanes();
        if (ids.isEmpty() || !ids.get().contains(laneId)) return Optional.empty();
        return lane(settings, committed, laneId);
    }

    /** Every vault this node settles: the dedicated ones, then the listed lanes. */
    static List<VaultPins> all(AssetSettlementSettings settings, CommittedClaims committed) {
        List<VaultPins> all = new ArrayList<>(settings.pins());
        all.addAll(lanes(settings, committed));
        return List.copyOf(all);
    }

    /**
     * The vault ids whose paid claims share {@code pins}' shards (D12): every listed lane of the open vault, or the
     * dedicated vault alone. Empty when the committed lane list cannot be read.
     */
    static Optional<Set<Hash32>> shardSet(VaultPins pins, CommittedClaims committed) {
        if (!pins.openVault()) return Optional.of(Set.of(pins.vaultId()));
        Optional<List<Hash32>> ids = committed.lanes();
        if (ids.isEmpty()) return Optional.empty();
        Set<Hash32> set = new LinkedHashSet<>(ids.get());
        set.add(pins.vaultId());
        set.add(pins.shardSetId());
        return Optional.of(set);
    }
}
