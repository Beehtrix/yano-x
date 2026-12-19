package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.SecretKey;
import com.bloxbean.cardano.client.crypto.VerificationKey;
import com.bloxbean.cardano.client.function.TxSigner;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptAny;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;

/** The keys, addresses and scripts the gateway ceremony signs with and pays to. */
public final class Wallets {
    private static final HexFormat HEX = HexFormat.of();

    private Wallets() {
    }

    /** A key wallet's enterprise address; its seed stays in memory and is never printed. */
    public record Wallet(String address, TxSigner signer) {
        @Override
        public String toString() {
            return "Wallet[" + address + "]";
        }
    }

    /** The L1 network of an address network id (0 test, 1 main) and magic. */
    public static Network network(int addressNetworkId, long magic) {
        return new Network(addressNetworkId, magic);
    }

    /** The wallet of a 32-byte Ed25519 seed (hex), as the node's anchor wallet derives its address. */
    public static Wallet wallet(String seedHex, Network network) {
        byte[] seed = HEX.parseHex(seedHex.strip());
        if (seed.length != 32) throw new IllegalArgumentException("a wallet key is a 32-byte Ed25519 seed (hex)");
        try {
            SecretKey key = SecretKey.create(seed);
            VerificationKey vk = KeyGenUtil.getPublicKeyFromPrivateKey(key);
            String address = AddressProvider.getEntAddress(Credential.fromKey(KeyGenUtil.getKeyHash(vk)), network)
                    .getAddress();
            return new Wallet(address, SignerProviders.signerFrom(key));
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid wallet key", invalid);
        }
    }

    /**
     * The address reference scripts are published at (ADR-072 D5): a native script that no witness satisfies
     * ({@code any} of nothing), so no one can spend a reference output and every builder can read it for good.
     */
    public static String unspendableAddress(Network network) {
        try {
            return AddressProvider.getEntAddress(new ScriptAny(), network).getAddress();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A Plutus V3 script from its applied flat program, whose hash is the derivation's {@code ShardBackend} hash. */
    public static PlutusV3Script plutus(byte[] flat) {
        return PlutusV3Script.builder().cborHex(HEX.formatHex(bytes(bytes(flat)))).build();
    }

    /** The size of a script as a transaction carries it (the reference-script fee and min-ADA basis). */
    public static int plutusBytes(byte[] flat) {
        return bytes(bytes(flat)).length;
    }

    /** The script's hash (hex). */
    public static String scriptHash(PlutusV3Script script) {
        try {
            return HEX.formatHex(script.getScriptHash());
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A CBOR byte string holding {@code value}. */
    static byte[] bytes(byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 5);
        int n = value.length;
        if (n < 24) {
            out.write(0x40 | n);
        } else if (n < 0x100) {
            out.write(0x58);
            out.write(n);
        } else if (n < 0x10000) {
            out.write(0x59);
            out.write(n >> 8);
            out.write(n);
        } else {
            out.write(0x5a);
            out.write(n >>> 24);
            out.write(n >> 16);
            out.write(n >> 8);
            out.write(n);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }
}
