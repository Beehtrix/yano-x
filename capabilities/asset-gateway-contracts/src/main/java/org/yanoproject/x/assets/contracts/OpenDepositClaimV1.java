package org.yanoproject.x.assets.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-065 D5: the observed fact for one output at the <b>open vault</b> address, claim schema {@value #CLAIM_SCHEMA}.
 * The deposit observer emits one per phase-2-valid output at the open address, except a lane continuation with a
 * lane-clean value (custody), with {@code eventOrdinal = outputIndex}. The dedicated vaults keep
 * {@link AssetDepositClaimV1} byte for byte. It reports facts only; {@link DepositAdmission#admitOpen} decides.
 *
 * <ul>
 *   <li>{@code id}: the datum's lane id for a lovelace-only {@code LaneTopUpV1}, and {@code laneOf(value)} for every
 *       other output, look-alikes that carry a token included; {@code depositId} is
 *       {@code DepositId(id, txId, outputIndex)};</li>
 *   <li>{@code asset}: the output's sole native asset, present exactly when it holds one native asset;</li>
 *   <li>{@code shape}: the D4 shape ({@link VaultOutputShape#classifyOpen}); {@code datumLane}: the lane id the datum
 *       names, present exactly for {@code LANE_CONTINUATION} and {@code LANE_TOP_UP}, so the consumer can judge
 *       whether a token-bearing continuation is lane-clean;</li>
 *   <li>{@code beneficiary}: the decoded deposit datum (account, refund address, refund key hash), a
 *       {@code MALFORMED} reason, or not applicable;</li>
 *   <li>the bounded value summary: the sole asset's quantity (0 when there is none), the lovelace, the native asset
 *       count and {@code blake2b-256} of the full value's canonical Cardano CBOR.</li>
 * </ul>
 *
 * <p>Wire form (strict contract subset, 15 elements): {@code [1, deposit_id, id, tx_id, output_index, slot,
 * block_hash, shape, asset / [], datum_lane / h'', beneficiary, asset_quantity, lovelace, native_asset_count,
 * value_hash]}, where {@code beneficiary} is {@code [0, account_id(28), refund_address(1..64),
 * refund_key_hash(28)]}, {@code [1, malformed_reason]} or {@code [2]}.
 */
public record OpenDepositClaimV1(Hash32 depositId, Hash32 id, Hash32 txId, long outputIndex, long slot,
                                 Hash32 blockHash, VaultOutputShape shape, Optional<AssetId> asset,
                                 Optional<Hash32> datumLane, Beneficiary beneficiary, BigInteger assetQuantity,
                                 BigInteger lovelace, long nativeAssetCount, Hash32 valueHash) {
    public static final int VERSION = 1;
    public static final String CLAIM_SCHEMA = "asset-open-deposit-claim-v1";
    private static final int ARITY = 15;

    /** The decoded deposit datum, or why there is none. */
    public sealed interface Beneficiary permits Datum, Malformed, NotApplicable { }

    /** A decoded {@link DepositDatumV1}: the beneficiary account and the depositor's refund pins. */
    public record Datum(DepositDatumV1 datum) implements Beneficiary {
        public Datum {
            Objects.requireNonNull(datum, "datum");
        }
    }

    public record Malformed(AssetDepositClaimV1.MalformedReason reason) implements Beneficiary {
        public Malformed {
            Objects.requireNonNull(reason, "reason");
        }
    }

    public record NotApplicable() implements Beneficiary { }

    public OpenDepositClaimV1 {
        Objects.requireNonNull(depositId, "deposit id");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(txId, "tx id");
        Objects.requireNonNull(blockHash, "block hash");
        Objects.requireNonNull(shape, "shape");
        Objects.requireNonNull(asset, "asset");
        Objects.requireNonNull(datumLane, "datum lane");
        Objects.requireNonNull(beneficiary, "beneficiary");
        Objects.requireNonNull(valueHash, "value hash");
        if (outputIndex < 0 || outputIndex > AssetDepositClaimV1.MAX_INDEX || slot < 0
                || nativeAssetCount < 0 || nativeAssetCount > AssetDepositClaimV1.MAX_INDEX) {
            throw new IllegalArgumentException("output index, slot or asset count out of range");
        }
        Quantities.requireU64(assetQuantity, "asset quantity");
        Quantities.requireU64(lovelace, "lovelace");
        if (shape != VaultOutputShape.DEPOSIT && shape != VaultOutputShape.LANE_CONTINUATION
                && shape != VaultOutputShape.LANE_TOP_UP && shape != VaultOutputShape.OTHER) {
            throw new IllegalArgumentException("an open-vault output is a deposit, a lane shape or other");
        }
        if (asset.isPresent() != (nativeAssetCount == 1) || asset.filter(AssetId::isAda).isPresent()) {
            throw new IllegalArgumentException("the sole native asset is present exactly when there is one");
        }
        if (asset.isPresent() != (assetQuantity.signum() > 0)) {
            throw new IllegalArgumentException("the sole asset's quantity is positive exactly when it is present");
        }
        boolean laneShape = shape == VaultOutputShape.LANE_CONTINUATION || shape == VaultOutputShape.LANE_TOP_UP;
        if (datumLane.isPresent() != laneShape) {
            throw new IllegalArgumentException("only a lane shape names a datum lane");
        }
        if ((shape == VaultOutputShape.DEPOSIT) == (beneficiary instanceof NotApplicable)) {
            throw new IllegalArgumentException("only a deposit-shaped output carries a beneficiary");
        }
    }

    /**
     * The claim of one output at the open address, from its facts: the D4 shape, the lane its datum names (for the
     * lane shapes), the decoded beneficiary, and the full value. It derives the id (D5), the deposit id, the sole
     * asset and the value summary exactly as the observer reports them.
     */
    public static OpenDepositClaimV1 of(Hash32 domainId, Hash32 txId, long outputIndex, long slot, Hash32 blockHash,
                                        VaultOutputShape shape, Optional<Hash32> datumLane, Beneficiary beneficiary,
                                        BigInteger lovelace, java.util.Map<AssetId, BigInteger> nativeAssets) {
        Optional<AssetId> sole = nativeAssets.size() == 1
                ? Optional.of(nativeAssets.keySet().iterator().next()) : Optional.empty();
        Hash32 id = shape == VaultOutputShape.LANE_TOP_UP && nativeAssets.isEmpty()
                ? datumLane.orElseThrow(() -> new IllegalArgumentException("a lane top-up names its lane"))
                : GatewayIds.laneOf(domainId, nativeAssets);
        return new OpenDepositClaimV1(GatewayIds.depositId(id, txId, outputIndex), id, txId, outputIndex, slot,
                blockHash, shape, sole, datumLane, beneficiary, sole.map(nativeAssets::get).orElse(BigInteger.ZERO),
                lovelace, nativeAssets.size(), CardanoValueCbor.hash(lovelace, nativeAssets));
    }

    /** Whether this is a lovelace-only {@code LaneTopUpV1}, the one output keyed by its datum's lane (D5). */
    public boolean cleanTopUp() {
        return shape == VaultOutputShape.LANE_TOP_UP && nativeAssetCount == 0;
    }

    /** The id the observer must report: the datum lane of a clean top-up, {@code laneOf(value)} otherwise. */
    public Hash32 expectedId(Hash32 domainId) {
        return cleanTopUp() ? datumLane.orElseThrow()
                : GatewayIds.laneOf(domainId, nativeAssetCount, asset.orElse(null));
    }

    public byte[] encode() {
        Array array = new Array();
        array.add(AssetCbor.uint(VERSION));
        array.add(AssetCbor.bstr(depositId.bytes()));
        array.add(AssetCbor.bstr(id.bytes()));
        array.add(AssetCbor.bstr(txId.bytes()));
        array.add(AssetCbor.uint(outputIndex));
        array.add(AssetCbor.uint(slot));
        array.add(AssetCbor.bstr(blockHash.bytes()));
        array.add(AssetCbor.uint(shape.code()));
        array.add(asset.map(AssetId::toItem).orElseGet(Array::new));
        array.add(AssetCbor.bstr(datumLane.map(Hash32::bytes).orElse(new byte[0])));
        Array who = new Array();
        switch (beneficiary) {
            case Datum datum -> {
                who.add(AssetCbor.uint(0));
                who.add(AssetCbor.bstr(datum.datum().beneficiaryAccount()));
                who.add(AssetCbor.bstr(datum.datum().refundAddress()));
                who.add(AssetCbor.bstr(datum.datum().refundKeyHash()));
            }
            case Malformed malformed -> {
                who.add(AssetCbor.uint(1));
                who.add(AssetCbor.uint(malformed.reason().code()));
            }
            case NotApplicable ignored -> who.add(AssetCbor.uint(2));
        }
        array.add(who);
        array.add(AssetCbor.uint(assetQuantity));
        array.add(AssetCbor.uint(lovelace));
        array.add(AssetCbor.uint(nativeAssetCount));
        array.add(AssetCbor.bstr(valueHash.bytes()));
        return AssetCbor.encode(array);
    }

    public static OpenDepositClaimV1 decode(byte[] cbor) {
        List<DataItem> items = AssetCbor.decodeArray(cbor, ARITY).getDataItems();
        if (AssetCbor.uintLong(items.get(0)) != VERSION) throw AssetCbor.malformed("open deposit claim version");
        List<DataItem> who = AssetCbor.array(items.get(10), 1, 4).getDataItems();
        long kind = AssetCbor.uintLong(who.getFirst());
        try {
            Beneficiary beneficiary;
            if (kind == 0 && who.size() == 4) {
                beneficiary = new Datum(new DepositDatumV1(AssetCbor.bytes(who.get(1), 28, 28),
                        AssetCbor.bytes(who.get(2), 1, DepositDatumV1.MAX_REFUND_ADDRESS_BYTES),
                        AssetCbor.bytes(who.get(3), 28, 28)));
            } else if (kind == 1 && who.size() == 2) {
                beneficiary = new Malformed(AssetDepositClaimV1.MalformedReason.fromCode(
                        AssetCbor.uintLong(who.get(1))));
            } else if (kind == 2 && who.size() == 1) {
                beneficiary = new NotApplicable();
            } else {
                throw AssetCbor.malformed("unknown beneficiary form");
            }
            Array assetItem = AssetCbor.array(items.get(8), 0, 2);
            Optional<AssetId> asset = assetItem.getDataItems().isEmpty()
                    ? Optional.empty() : Optional.of(AssetId.fromItem(assetItem));
            byte[] lane = AssetCbor.bytes(items.get(9), 0, 32);
            if (lane.length != 0 && lane.length != 32) throw AssetCbor.malformed("datum lane");
            return new OpenDepositClaimV1(hash(items.get(1)), hash(items.get(2)), hash(items.get(3)),
                    AssetCbor.uintLong(items.get(4)), AssetCbor.uintLong(items.get(5)), hash(items.get(6)),
                    VaultOutputShape.fromCode(AssetCbor.uintLong(items.get(7))), asset,
                    lane.length == 0 ? Optional.empty() : Optional.of(Hash32.of(lane)), beneficiary,
                    AssetCbor.uint(items.get(11), Quantities.MAX_U64),
                    AssetCbor.uint(items.get(12), Quantities.MAX_U64),
                    AssetCbor.uintLong(items.get(13)), hash(items.get(14)));
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    private static Hash32 hash(DataItem item) {
        return Hash32.of(AssetCbor.bytes(item, 32, 32));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OpenDepositClaimV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }
}
