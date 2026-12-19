package org.yanoproject.x.exitapp;

import org.yanoproject.x.proofs.cbor.CborBounds;
import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.util.List;
import java.util.TreeMap;

/**
 * One CIP-30 {@code TransactionUnspentOutput}: the CBOR {@code [transaction_input, transaction_output]} a wallet's
 * {@code getUtxos()} returns. Only what the builder needs is read: the outpoint, the address, the value and whether
 * the output carries a datum or a reference script. The wallet's word is not trusted: the service resolves the
 * outpoint on L1 and uses L1's output.
 */
public record Cip30Utxo(ResolvedOutput.Outpoint outpoint, byte[] address, BigInteger lovelace,
                        TreeMap<AssetId, BigInteger> assets, boolean datumOrScript) {
    /** The bound on one encoded UTxO: an output of at most 64 assets and a reference script. */
    static final int MAX_BYTES = 32 * 1024;

    public Cip30Utxo {
        address = address.clone();
        assets = new TreeMap<>(assets);
    }

    @Override
    public byte[] address() {
        return address.clone();
    }

    /** Decodes {@code hex}, or throws {@link IllegalArgumentException} with what is wrong. */
    public static Cip30Utxo decode(String hex) {
        byte[] bytes = Codec.hex(hex, 1, MAX_BYTES, "a CIP-30 UTxO");
        List<DataItem> items;
        try {
            CborBounds.requireWithin(bytes);
            items = new CborDecoder(new ByteArrayInputStream(bytes)).decode();
        } catch (Exception malformed) {
            throw new IllegalArgumentException("a CIP-30 UTxO is not CBOR");
        }
        if (items.size() != 1 || !(items.getFirst() instanceof Array pair) || pair.getDataItems().size() != 2) {
            throw new IllegalArgumentException("a CIP-30 UTxO is [input, output]");
        }
        DataItem input = pair.getDataItems().get(0);
        if (!(input instanceof Array in) || in.getDataItems().size() != 2
                || !(in.getDataItems().get(0) instanceof ByteString txId) || txId.getBytes().length != 32
                || !(in.getDataItems().get(1) instanceof UnsignedInteger index)
                || index.getValue().compareTo(BigInteger.valueOf(65_535)) > 0) {
            throw new IllegalArgumentException("a CIP-30 UTxO's input is not [tx id, index]");
        }
        ResolvedOutput.Outpoint outpoint = new ResolvedOutput.Outpoint(Hash32.of(txId.getBytes()),
                index.getValue().intValueExact());
        DataItem output = pair.getDataItems().get(1);
        byte[] address;
        DataItem value;
        boolean extra;
        if (output instanceof Array legacy && legacy.getDataItems().size() >= 2
                && legacy.getDataItems().size() <= 3) {
            address = bytes(legacy.getDataItems().get(0));
            value = legacy.getDataItems().get(1);
            extra = legacy.getDataItems().size() == 3;
        } else if (output instanceof Map map) {
            address = bytes(map.get(new UnsignedInteger(0)));
            value = map.get(new UnsignedInteger(1));
            extra = map.get(new UnsignedInteger(2)) != null || map.get(new UnsignedInteger(3)) != null;
        } else {
            throw new IllegalArgumentException("a CIP-30 UTxO's output is neither a legacy array nor a map");
        }
        if (value == null) throw new IllegalArgumentException("a CIP-30 UTxO's output has no value");
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace;
        if (value instanceof UnsignedInteger coin) {
            lovelace = coin.getValue();
        } else if (value instanceof Array multi && multi.getDataItems().size() == 2
                && multi.getDataItems().get(0) instanceof UnsignedInteger coin
                && multi.getDataItems().get(1) instanceof Map policies) {
            lovelace = coin.getValue();
            for (DataItem policy : policies.getKeys()) {
                byte[] policyId = bytes(policy);
                if (policyId.length != 28 || !(policies.get(policy) instanceof Map names)) {
                    throw new IllegalArgumentException("a CIP-30 UTxO's multi-asset is malformed");
                }
                for (DataItem name : names.getKeys()) {
                    if (!(names.get(name) instanceof UnsignedInteger quantity) || quantity.getValue().signum() == 0) {
                        throw new IllegalArgumentException("a CIP-30 UTxO's token quantity is malformed");
                    }
                    assets.merge(AssetId.of(policyId, bytes(name)), quantity.getValue(), BigInteger::add);
                }
            }
        } else {
            throw new IllegalArgumentException("a CIP-30 UTxO's value is malformed");
        }
        return new Cip30Utxo(outpoint, address, lovelace, assets, extra);
    }

    private static byte[] bytes(DataItem item) {
        if (!(item instanceof ByteString bytes)) throw new IllegalArgumentException("expected a byte string");
        return bytes.getBytes();
    }
}
