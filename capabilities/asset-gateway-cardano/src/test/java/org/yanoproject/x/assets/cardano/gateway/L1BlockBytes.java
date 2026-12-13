package org.yanoproject.x.assets.cardano.gateway;

import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.yanoproject.x.assets.contracts.AssetId;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.List;
import java.util.TreeMap;

/**
 * Builds real Conway block bytes ({@code [7, [header, bodies, witnesses, aux, invalid]]}) for tests,
 * so outputs go through the node's own block parser before the observer sees them. Header fields
 * that the parser does not check (VRF, KES, signature) are fixed filler.
 */
final class L1BlockBytes {
    record Output(byte[] address, long lovelace, java.util.Map<AssetId, Long> assets, byte[] inlineDatum) { }

    /** A transaction; {@code mint} and the spend redeemers' Plutus Data bytes are optional (empty for none). */
    record Tx(int inputSeed, List<Output> outputs, java.util.Map<AssetId, Long> mint, List<byte[]> spendRedeemers) {
        Tx(int inputSeed, List<Output> outputs) {
            this(inputSeed, outputs, java.util.Map.of(), List.of());
        }
    }

    private L1BlockBytes() {
    }

    static byte[] block(long blockNumber, long slot, List<Tx> transactions, List<Integer> invalid) {
        Array bodies = new Array();
        Array witnesses = new Array();
        for (Tx tx : transactions) {
            bodies.add(body(tx));
            witnesses.add(witnesses(tx));
        }
        Array invalidTxs = new Array();
        invalid.forEach(index -> invalidTxs.add(new UnsignedInteger(index)));
        Array block = new Array();
        block.add(header(blockNumber, slot));
        block.add(bodies);
        block.add(witnesses);
        block.add(new Map());
        block.add(invalidTxs);
        Array envelope = new Array();
        envelope.add(new UnsignedInteger(7));
        envelope.add(block);
        return encode(envelope);
    }

    /** One full transaction, {@code [body, witnesses, true, null]}, as a block producer takes it. */
    static byte[] transaction(Tx tx) {
        Array transaction = new Array();
        transaction.add(body(tx));
        transaction.add(witnesses(tx));
        transaction.add(co.nstant.in.cbor.model.SimpleValue.TRUE);
        transaction.add(co.nstant.in.cbor.model.SimpleValue.NULL);
        return encode(transaction);
    }

    /**
     * A block holding these exact signed transactions ({@code [body, witnesses, true, null]} each), byte for byte, so
     * the parser computes their real ids: each body and witness set is copied as it was serialized, never re-encoded.
     */
    static byte[] blockOf(long blockNumber, long slot, List<byte[]> signedTransactions) {
        java.io.ByteArrayOutputStream bodies = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream witnesses = new java.io.ByteArrayOutputStream();
        bodies.writeBytes(arrayHead(signedTransactions.size()));
        witnesses.writeBytes(arrayHead(signedTransactions.size()));
        for (byte[] tx : signedTransactions) {
            if ((tx[0] & 0xff) != 0x84) throw new IllegalArgumentException("not a four-element transaction");
            int bodyEnd = itemEnd(tx, 1);
            int witnessEnd = itemEnd(tx, bodyEnd);
            bodies.write(tx, 1, bodyEnd - 1);
            witnesses.write(tx, bodyEnd, witnessEnd - bodyEnd);
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0x82);
        out.write(0x07);
        out.write(0x85);
        out.writeBytes(encode(header(blockNumber, slot)));
        out.writeBytes(bodies.toByteArray());
        out.writeBytes(witnesses.toByteArray());
        out.write(0xa0);
        out.write(0x80);
        return out.toByteArray();
    }

    private static byte[] arrayHead(int count) {
        if (count < 24) return new byte[] {(byte) (0x80 | count)};
        return new byte[] {(byte) 0x98, (byte) count};
    }

    /** The offset just past the CBOR item that starts at {@code at}. */
    static int itemEnd(byte[] cbor, int at) {
        int initial = cbor[at] & 0xff;
        int major = initial >>> 5;
        int info = initial & 0x1f;
        int position = at + 1;
        long argument;
        if (info < 24) {
            argument = info;
        } else if (info == 31) {
            // Indefinite length: items (or chunks) until the break.
            while ((cbor[position] & 0xff) != 0xff) position = itemEnd(cbor, position);
            return position + 1;
        } else {
            int size = 1 << (info - 24);
            argument = 0;
            for (int i = 0; i < size; i++) argument = (argument << 8) | (cbor[position + i] & 0xff);
            position += size;
        }
        return switch (major) {
            case 0, 1, 7 -> position;
            case 2, 3 -> position + (int) argument;
            case 4 -> {
                for (long i = 0; i < argument; i++) position = itemEnd(cbor, position);
                yield position;
            }
            case 5 -> {
                for (long i = 0; i < 2 * argument; i++) position = itemEnd(cbor, position);
                yield position;
            }
            default -> itemEnd(cbor, position); // a tag and its content
        };
    }

    static Block parse(byte[] bytes) {
        return BlockSerializer.INSTANCE.deserialize(bytes);
    }

    private static DataItem body(Tx tx) {
        Map body = new Map();
        Array inputs = new Array();
        Array input = new Array();
        byte[] txIn = new byte[32];
        java.util.Arrays.fill(txIn, (byte) tx.inputSeed());
        input.add(new ByteString(txIn));
        input.add(new UnsignedInteger(tx.inputSeed()));
        inputs.add(input);
        body.put(new UnsignedInteger(0), inputs);
        Array outputs = new Array();
        for (Output output : tx.outputs()) outputs.add(output(output));
        body.put(new UnsignedInteger(1), outputs);
        body.put(new UnsignedInteger(2), new UnsignedInteger(200_000));
        if (!tx.mint().isEmpty()) body.put(new UnsignedInteger(9), multiAsset(tx.mint()));
        return body;
    }

    /** Conway map-form redeemers: {@code {[0, index] => [data, [mem, steps]]}}. */
    private static DataItem witnesses(Tx tx) {
        Map witnesses = new Map();
        if (tx.spendRedeemers().isEmpty()) return witnesses;
        Map redeemers = new Map();
        for (int i = 0; i < tx.spendRedeemers().size(); i++) {
            Array key = new Array();
            key.add(new UnsignedInteger(0));
            key.add(new UnsignedInteger(i));
            Array value = new Array();
            try {
                value.add(co.nstant.in.cbor.CborDecoder.decode(tx.spendRedeemers().get(i)).getFirst());
            } catch (co.nstant.in.cbor.CborException invalid) {
                throw new IllegalArgumentException(invalid);
            }
            Array units = new Array();
            units.add(new UnsignedInteger(1_000));
            units.add(new UnsignedInteger(1_000_000));
            value.add(units);
            redeemers.put(key, value);
        }
        witnesses.put(new UnsignedInteger(5), redeemers);
        return witnesses;
    }

    private static Map multiAsset(java.util.Map<AssetId, Long> assets) {
        TreeMap<String, Map> policies = new TreeMap<>();
        for (var entry : new TreeMap<>(assets).entrySet()) {
            String policy = java.util.HexFormat.of().formatHex(entry.getKey().policyId());
            long quantity = entry.getValue();
            policies.computeIfAbsent(policy, ignored -> new Map()).put(new ByteString(entry.getKey().assetName()),
                    quantity < 0 ? new co.nstant.in.cbor.model.NegativeInteger(quantity)
                            : new UnsignedInteger(BigInteger.valueOf(quantity)));
        }
        Map multiAsset = new Map();
        policies.forEach((policy, names) ->
                multiAsset.put(new ByteString(java.util.HexFormat.of().parseHex(policy)), names));
        return multiAsset;
    }

    private static DataItem output(Output output) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new ByteString(output.address()));
        if (output.assets().isEmpty()) {
            map.put(new UnsignedInteger(1), new UnsignedInteger(output.lovelace()));
        } else {
            Array value = new Array();
            value.add(new UnsignedInteger(output.lovelace()));
            value.add(multiAsset(output.assets()));
            map.put(new UnsignedInteger(1), value);
        }
        if (output.inlineDatum() != null) {
            Array datumOption = new Array();
            datumOption.add(new UnsignedInteger(1));
            ByteString datum = new ByteString(output.inlineDatum());
            datum.setTag(24);
            datumOption.add(datum);
            map.put(new UnsignedInteger(2), datumOption);
        }
        return map;
    }

    private static DataItem header(long blockNumber, long slot) {
        Array body = new Array();
        body.add(new UnsignedInteger(blockNumber));
        body.add(new UnsignedInteger(slot));
        body.add(new ByteString(new byte[32]));
        body.add(new ByteString(new byte[32]));
        body.add(new ByteString(new byte[32]));
        Array vrf = new Array();
        vrf.add(new ByteString(new byte[64]));
        vrf.add(new ByteString(new byte[80]));
        body.add(vrf);
        body.add(new UnsignedInteger(1024));
        body.add(new ByteString(new byte[32]));
        Array opCert = new Array();
        opCert.add(new ByteString(new byte[32]));
        opCert.add(new UnsignedInteger(0));
        opCert.add(new UnsignedInteger(0));
        opCert.add(new ByteString(new byte[64]));
        body.add(opCert);
        Array version = new Array();
        version.add(new UnsignedInteger(10));
        version.add(new UnsignedInteger(0));
        body.add(version);
        Array header = new Array();
        header.add(body);
        header.add(new ByteString(new byte[448]));
        return header;
    }

    private static byte[] encode(DataItem item) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new CborEncoder(out).nonCanonical().encode(item);
            return out.toByteArray();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
