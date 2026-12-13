package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.address.Address;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Hex, address, unit and outpoint conversions shared by the manifest, the API and the planner. */
final class Codec {
    static final HexFormat HEX = HexFormat.of();
    private static final Pattern LOWER_HEX = Pattern.compile("([0-9a-f]{2})*");
    private static final Pattern OUTPOINT = Pattern.compile("([0-9a-f]{64})#(0|[1-9][0-9]{0,4})");

    private Codec() {
    }

    /** Lowercase hex of {@code min} to {@code max} bytes; anything else is refused with {@code what}. */
    static byte[] hex(String value, int min, int max, String what) {
        if (value == null) throw new IllegalArgumentException(what + " is required");
        if (!LOWER_HEX.matcher(value).matches()) throw new IllegalArgumentException(what + " is not lowercase hex");
        int length = value.length() / 2;
        if (length < min || length > max) {
            throw new IllegalArgumentException(what + " is " + length + " bytes, not " + (min == max ? min
                    : min + " to " + max));
        }
        return HEX.parseHex(value);
    }

    static byte[] hash28(String value, String what) {
        return hex(value, 28, 28, what);
    }

    static Hash32 hash32(String value, String what) {
        return Hash32.of(hex(value, 32, 32, what));
    }

    static String hex(byte[] value) {
        return HEX.formatHex(value);
    }

    /** The raw bytes of a bech32 Shelley address. */
    static byte[] bech32(String value, String what) {
        if (value == null) throw new IllegalArgumentException(what + " is required");
        try {
            return new Address(value).getBytes();
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException(what + " is not a bech32 Shelley address");
        }
    }

    /** The bech32 form of raw Shelley address bytes. */
    static String bech32(byte[] raw) {
        return new Address(raw).getAddress();
    }

    /** {@code lovelace}, or a policy id (28 bytes) followed by an asset name of at most 32 bytes. */
    static AssetId unit(String value, String what) {
        if ("lovelace".equals(value)) return AssetId.ADA;
        byte[] bytes = hex(value, 28, 60, what);
        return AssetId.of(Arrays.copyOfRange(bytes, 0, 28), Arrays.copyOfRange(bytes, 28, bytes.length));
    }

    static String unit(AssetId asset) {
        return asset.isAda() ? "lovelace" : HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName());
    }

    static ResolvedOutput.Outpoint outpoint(String value, String what) {
        if (value == null) throw new IllegalArgumentException(what + " is required");
        var matcher = OUTPOINT.matcher(value);
        if (!matcher.matches()) throw new IllegalArgumentException(what + " is not an outpoint txId#index");
        return new ResolvedOutput.Outpoint(Hash32.ofHex(matcher.group(1)), Integer.parseInt(matcher.group(2)));
    }

    static String outpoint(ResolvedOutput.Outpoint outpoint) {
        return outpoint.txIdHex() + "#" + outpoint.index();
    }

    /** The enterprise address of a script hash: header {@code 0x70 | network}. */
    static byte[] enterpriseScript(byte[] scriptHash, int networkId) {
        return concat(new byte[] {(byte) (0x70 | networkId)}, scriptHash);
    }

    /** The enterprise address of a key hash: header {@code 0x60 | network}. */
    static byte[] enterpriseKey(byte[] keyHash, int networkId) {
        return concat(new byte[] {(byte) (0x60 | networkId)}, keyHash);
    }

    /** The reward address of a script credential: header {@code 0xf0 | network}. */
    static byte[] scriptReward(byte[] scriptHash, int networkId) {
        return concat(new byte[] {(byte) (0xf0 | networkId)}, scriptHash);
    }

    static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    static boolean startsWith(byte[] value, byte[] prefix) {
        return value.length >= prefix.length && Arrays.equals(value, 0, prefix.length, prefix, 0, prefix.length);
    }
}
