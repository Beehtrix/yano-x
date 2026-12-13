package org.yanoproject.x.assets.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The claim of one {@code asset-exit-mode-v1} observation (ADR-059 D8g §3, ADR-065 D5, D16): a phase-2-valid L1
 * transaction whose output carries the domain's pinned exit-mode thread token at the pinned thread address with an
 * {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)} datum. The thread policy is one-shot and the thread never leaves
 * its validator, and exit mode is terminal in v1, so the first such observation is the domain's freeze. The consumer
 * records it once and from then on refuses every intent, reservation and credit; L1 pays only from
 * {@code frozenRoot}.
 *
 * <p>Claim schema {@value #CLAIM_SCHEMA}; {@code eventOrdinal} is the thread output's index. Wire form:
 * {@code [1, tx_id, output_index, slot, block_hash, frozen_root, frozen_height, frozen_at_ms]}.
 */
public record ExitModeObservationV1(Hash32 txId, long outputIndex, long slot, Hash32 blockHash, Hash32 frozenRoot,
                                    long frozenHeight, long frozenAtMs) {
    public static final int VERSION = 1;
    public static final String CLAIM_SCHEMA = "asset-exit-mode-claim-v1";

    public ExitModeObservationV1 {
        Objects.requireNonNull(txId, "tx id");
        Objects.requireNonNull(blockHash, "block hash");
        Objects.requireNonNull(frozenRoot, "frozen root");
        if (outputIndex < 0 || outputIndex > PayoutClaimV1.MAX_INDEX || slot < 0 || frozenHeight < 0
                || frozenAtMs < 0) {
            throw new IllegalArgumentException("exit-mode observation positions are non-negative");
        }
    }

    public byte[] encode() {
        Array array = new Array();
        array.add(AssetCbor.uint(VERSION));
        array.add(AssetCbor.bstr(txId.bytes()));
        array.add(AssetCbor.uint(outputIndex));
        array.add(AssetCbor.uint(slot));
        array.add(AssetCbor.bstr(blockHash.bytes()));
        array.add(AssetCbor.bstr(frozenRoot.bytes()));
        array.add(AssetCbor.uint(frozenHeight));
        array.add(AssetCbor.uint(frozenAtMs));
        return AssetCbor.encode(array);
    }

    public static ExitModeObservationV1 decode(byte[] cbor) {
        List<DataItem> items = AssetCbor.decodeArray(cbor, 8).getDataItems();
        if (AssetCbor.uintLong(items.get(0)) != VERSION) throw AssetCbor.malformed("exit-mode claim version");
        try {
            return new ExitModeObservationV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                    AssetCbor.uintLong(items.get(2)), AssetCbor.uintLong(items.get(3)),
                    Hash32.of(AssetCbor.bytes(items.get(4), 32, 32)), Hash32.of(AssetCbor.bytes(items.get(5), 32, 32)),
                    AssetCbor.uintLong(items.get(6)), AssetCbor.uintLong(items.get(7)));
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ExitModeObservationV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }
}
