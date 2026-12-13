package org.yanoproject.x.assets.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The placement claim of an {@code asset-exit-mode-v1} observation (a gateway readiness gate): the phase-2-valid L1
 * transaction that mints the domain's pinned exit-mode thread policy places the thread token, named with the pinned
 * thread validator's hash, at that validator's enterprise address with the inline datum {@code NORMAL}. The observer
 * reports it beside the freeze ({@link ExitModeObservationV1}); the payments ledger records the first finalized one,
 * and credits no deposit before it.
 *
 * <p>{@code eventOrdinal} is the thread output's index. Wire form: {@code [1, tx_id, output_index, slot, block_hash]},
 * five items, so it never decodes as an {@link ExitModeObservationV1} (eight) or the reverse.
 */
public record ExitThreadPlacementV1(Hash32 txId, long outputIndex, long slot, Hash32 blockHash) {
    public static final int VERSION = 1;

    public ExitThreadPlacementV1 {
        Objects.requireNonNull(txId, "tx id");
        Objects.requireNonNull(blockHash, "block hash");
        if (outputIndex < 0 || outputIndex > PayoutClaimV1.MAX_INDEX || slot < 0) {
            throw new IllegalArgumentException("thread placement positions are non-negative");
        }
    }

    public byte[] encode() {
        Array array = new Array();
        array.add(AssetCbor.uint(VERSION));
        array.add(AssetCbor.bstr(txId.bytes()));
        array.add(AssetCbor.uint(outputIndex));
        array.add(AssetCbor.uint(slot));
        array.add(AssetCbor.bstr(blockHash.bytes()));
        return AssetCbor.encode(array);
    }

    public static ExitThreadPlacementV1 decode(byte[] cbor) {
        List<DataItem> items = AssetCbor.decodeArray(cbor, 5).getDataItems();
        if (AssetCbor.uintLong(items.get(0)) != VERSION) throw AssetCbor.malformed("thread placement version");
        try {
            return new ExitThreadPlacementV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                    AssetCbor.uintLong(items.get(2)), AssetCbor.uintLong(items.get(3)),
                    Hash32.of(AssetCbor.bytes(items.get(4), 32, 32)));
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ExitThreadPlacementV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }
}
