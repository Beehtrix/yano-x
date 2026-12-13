package org.yanoproject.x.assets.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.UnicodeString;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Domain-separated identifiers (ADR-059 D4). Every identifier is
 * {@code blake2b-256(tag ‖ canonical CBOR of its fields)}, where each tag is a distinct ASCII
 * string ending in NUL. The order of derivation is acyclic: the domain, then the vault, then
 * deposit and claim ids. No identifier depends on a script hash or on finality evidence.
 */
public final class GatewayIds {
    public static final String DOMAIN_TAG = "yano-asset-gateway-domain-v1\0";
    public static final String VAULT_TAG = "yano-asset-gateway-vault-v1\0";
    public static final String DEPOSIT_TAG = "yano-asset-gateway-deposit-v1\0";
    /** ADR-061 D6: the tag of a CIP-113 vault's origin-keyed {@code DepositId}. */
    public static final String PROGRAMMABLE_DEPOSIT_TAG = "deposit-cip113\0";
    public static final String CLAIM_TAG = "yano-asset-gateway-claim-v1\0";
    public static final String INTENT_TAG = "yano-asset-gateway-intent-v1\0";
    public static final String ESCAPE_TAG = "escape\0";
    public static final String FORCED_TAG = "forced\0";
    /** ADR-065 D2: the tag of {@code OpenVaultId}, the id of open-vault outputs that name no lane. */
    public static final String OPEN_VAULT_TAG = "yano-asset-gateway-open-vault-v1\0";
    /** ADR-065 D2: dedicated vaults use ordinal 0 and lanes of the open vault ordinal 1, so their ids never meet. */
    public static final long DEDICATED_ORDINAL = 0;
    public static final long LANE_ORDINAL = 1;

    public static final int MAX_TEXT_BYTES = 64;
    public static final int MAX_WITHDRAWAL_KEY_BYTES = 64;
    public static final int MAX_ADDRESS_BYTES = 128;
    public static final int MAX_HOLDER_ID_BYTES = 64;

    private GatewayIds() {
    }

    /**
     * The gateway domain: Cardano address network id, network magic, app ledger chain id,
     * genesis id, application id, profile id and profile version.
     */
    public static Hash32 domainId(int addressNetworkId, long networkMagic, String chainId,
                                  Hash32 genesisId, String applicationId, String profileId,
                                  long profileVersion) {
        if (addressNetworkId < 0 || addressNetworkId > 15) {
            throw new IllegalArgumentException("address network id is a 4-bit value");
        }
        Array fields = new Array();
        fields.add(AssetCbor.uint(addressNetworkId));
        fields.add(AssetCbor.uint(networkMagic));
        fields.add(text(chainId, "chain id"));
        fields.add(AssetCbor.bstr(genesisId.bytes()));
        fields.add(text(applicationId, "application id"));
        fields.add(text(profileId, "profile id"));
        fields.add(AssetCbor.uint(profileVersion));
        return digest(DOMAIN_TAG, fields);
    }

    /** One vault per asset in v1 (I29); the ordinal is reserved for later profiles and is 0. */
    public static Hash32 vaultId(Hash32 domainId, AssetId asset, long vaultOrdinal) {
        Array fields = new Array();
        fields.add(AssetCbor.bstr(domainId.bytes()));
        fields.add(asset.toItem());
        fields.add(AssetCbor.uint(vaultOrdinal));
        return digest(VAULT_TAG, fields);
    }

    /**
     * ADR-065 D2: the id of the open vault's lane for a native asset, {@code VaultId(GatewayDomain, asset, 1)}. It
     * never equals a dedicated vault's id ({@code VaultId(…, 0)}), even for the same asset. There is no ADA lane.
     */
    public static Hash32 laneId(Hash32 domainId, AssetId asset) {
        if (asset == null || asset.isAda()) throw new IllegalArgumentException("a lane holds a native asset");
        return vaultId(domainId, asset, LANE_ORDINAL);
    }

    /**
     * ADR-065 D2: {@code OpenVaultId = blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ canonical CBOR
     * [GatewayDomain])}. It names outputs at the open address that do not carry exactly one native asset; it is never a
     * registry entry and never holds a balance.
     */
    public static Hash32 openVaultId(Hash32 domainId) {
        Array fields = new Array();
        fields.add(AssetCbor.bstr(domainId.bytes()));
        return digest(OPEN_VAULT_TAG, fields);
    }

    /**
     * ADR-065 D2 {@code laneOf(value)}: {@link #laneId} of the value's one native asset when it holds exactly one
     * (any positive quantity), and {@link #openVaultId} otherwise (lovelace only, or two or more native assets).
     * {@code nativeAssets} lists the value's native assets; ADA and zero quantities are not assets of a value.
     */
    public static Hash32 laneOf(Hash32 domainId, Map<AssetId, BigInteger> nativeAssets) {
        AssetId sole = null;
        int count = 0;
        for (Map.Entry<AssetId, BigInteger> entry : nativeAssets.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isAda() || entry.getValue() == null
                    || entry.getValue().signum() <= 0) {
                throw new IllegalArgumentException("a value's native assets have positive quantities");
            }
            sole = entry.getKey();
            count++;
        }
        return count == 1 ? laneId(domainId, sole) : openVaultId(domainId);
    }

    /** {@link #laneOf(Hash32, Map)} from a value summary: the sole native asset, if the count is exactly one. */
    public static Hash32 laneOf(Hash32 domainId, long nativeAssetCount, AssetId soleAsset) {
        if (nativeAssetCount == 1) return laneId(domainId, soleAsset);
        return openVaultId(domainId);
    }

    /** The permanent exactly-once key of a deposit: its vault and accepted outpoint. */
    public static Hash32 depositId(Hash32 vaultId, Hash32 txId, long outputIndex) {
        Array fields = new Array();
        fields.add(AssetCbor.bstr(vaultId.bytes()));
        fields.add(AssetCbor.bstr(txId.bytes()));
        fields.add(AssetCbor.uint(outputIndex));
        return digest(DEPOSIT_TAG, fields);
    }

    /**
     * ADR-061 D6: the {@code DepositId} of a CIP-113 vault, computed from the deposit datum's origin:
     * {@code blake2b-256("deposit-cip113\0" ‖ [vault_id, [origin_tx_id, origin_index], output_index])}. It identifies
     * the genuine deposit output, survives re-spends that keep the datum, and is never the live outpoint.
     */
    public static Hash32 programmableDepositId(Hash32 vaultId, Hash32 originTxId, long originIndex,
                                               long outputIndex) {
        return programmableDepositId(vaultId, originTxId, BigInteger.valueOf(originIndex),
                BigInteger.valueOf(outputIndex));
    }

    /** The same id over the datum's exact unsigned 64-bit indexes (ADR-061 D6), as the custody scripts hash them. */
    public static Hash32 programmableDepositId(Hash32 vaultId, Hash32 originTxId, BigInteger originIndex,
                                               BigInteger outputIndex) {
        Quantities.requireU64(originIndex, "origin index");
        Quantities.requireU64(outputIndex, "output index");
        Array origin = new Array();
        origin.add(AssetCbor.bstr(originTxId.bytes()));
        origin.add(AssetCbor.uint(originIndex));
        Array fields = new Array();
        fields.add(AssetCbor.bstr(vaultId.bytes()));
        fields.add(origin);
        fields.add(AssetCbor.uint(outputIndex));
        return digest(PROGRAMMABLE_DEPOSIT_TAG, fields);
    }

    /** Fixed at reservation from finalized state only (D7). */
    public static Hash32 claimId(Hash32 domainId, Hash32 vaultId, ClaimKind kind,
                                 byte[] withdrawalKey, byte[] recipientAddress, AssetValue value,
                                 BigInteger vaultLovelace, long sequence) {
        requireLength(withdrawalKey, 1, MAX_WITHDRAWAL_KEY_BYTES, "withdrawal key");
        requireLength(recipientAddress, 1, MAX_ADDRESS_BYTES, "recipient address");
        Array fields = new Array();
        fields.add(AssetCbor.bstr(domainId.bytes()));
        fields.add(AssetCbor.bstr(vaultId.bytes()));
        fields.add(AssetCbor.uint(kind.code()));
        fields.add(AssetCbor.bstr(withdrawalKey));
        fields.add(AssetCbor.bstr(recipientAddress));
        fields.add(value.toItem());
        fields.add(AssetCbor.uint(Quantities.requireU64(vaultLovelace, "vault lovelace")));
        fields.add(AssetCbor.uint(sequence));
        return digest(CLAIM_TAG, fields);
    }

    /** The identity of a signed intent: the hash of the exact signed envelope bytes. */
    public static Hash32 intentId(byte[] signedEnvelopeBytes) {
        requireLength(signedEnvelopeBytes, 1, AssetCbor.MAX_WIRE_BYTES, "envelope");
        byte[] tag = INTENT_TAG.getBytes(StandardCharsets.US_ASCII);
        byte[] preimage = new byte[tag.length + signedEnvelopeBytes.length];
        System.arraycopy(tag, 0, preimage, 0, tag.length);
        System.arraycopy(signedEnvelopeBytes, 0, preimage, tag.length, signedEnvelopeBytes.length);
        return Hash32.of(Blake2bUtil.blake2bHash256(preimage));
    }

    /**
     * The escape nullifier of one exit leaf (D8g §4): {@code blake2b-256("escape\0" ‖ VaultId ‖
     * holderId)} as a raw concatenation, which the vault script reproduces. VaultId is a fixed
     * 32 bytes, so the concatenation is unambiguous.
     */
    public static Hash32 escapeNullifier(Hash32 vaultId, byte[] holderId) {
        requireLength(holderId, 1, MAX_HOLDER_ID_BYTES, "holder id");
        byte[] tag = ESCAPE_TAG.getBytes(StandardCharsets.US_ASCII);
        byte[] vault = vaultId.bytes();
        byte[] preimage = new byte[tag.length + vault.length + holderId.length];
        System.arraycopy(tag, 0, preimage, 0, tag.length);
        System.arraycopy(vault, 0, preimage, tag.length, vault.length);
        System.arraycopy(holderId, 0, preimage, tag.length + vault.length, holderId.length);
        return Hash32.of(Blake2bUtil.blake2bHash256(preimage));
    }

    /**
     * The id of a forced-withdrawal request token (D8g R1): {@code blake2b-256("forced\0" ‖ outpoint)}, where
     * {@code outpoint} is the CBOR of the Cardano {@code transaction_input} of the minting transaction's first
     * spent input, {@code [transaction_id, index]} ({@code 82 5820 <tx id> <uint index>}, shortest form). The
     * ledger sorts inputs, so "first" is the smallest outpoint. The forced-inbox policy reproduces these bytes.
     */
    public static Hash32 forcedRequestId(Hash32 firstInputTxId, long firstInputIndex) {
        if (firstInputIndex < 0) throw new IllegalArgumentException("output index is non-negative");
        byte[] tag = FORCED_TAG.getBytes(StandardCharsets.US_ASCII);
        byte[] outpoint = outpointCbor(firstInputTxId, firstInputIndex);
        byte[] preimage = new byte[tag.length + outpoint.length];
        System.arraycopy(tag, 0, preimage, 0, tag.length);
        System.arraycopy(outpoint, 0, preimage, tag.length, outpoint.length);
        return Hash32.of(Blake2bUtil.blake2bHash256(preimage));
    }

    /**
     * The CBOR of a Cardano {@code transaction_input}, {@code [transaction_id, index]}. A {@code SWEEP_UNATTRIBUTED}
     * claim uses these bytes as its withdrawal key, which binds the claim to the one outpoint it sweeps (D8d).
     */
    public static byte[] outpointCbor(Hash32 txId, long index) {
        Array fields = new Array();
        fields.add(AssetCbor.bstr(txId.bytes()));
        fields.add(AssetCbor.uint(index));
        return AssetCbor.encode(fields);
    }

    static Hash32 digest(String tag, Array fields) {
        byte[] tagBytes = tag.getBytes(StandardCharsets.US_ASCII);
        byte[] body = AssetCbor.encode(fields);
        byte[] preimage = new byte[tagBytes.length + body.length];
        System.arraycopy(tagBytes, 0, preimage, 0, tagBytes.length);
        System.arraycopy(body, 0, preimage, tagBytes.length, body.length);
        return Hash32.of(Blake2bUtil.blake2bHash256(preimage));
    }

    private static UnicodeString text(String value, String name) {
        int length;
        try {
            length = value == null ? 0 : StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(value)).remaining();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalArgumentException(name + " is not valid Unicode text");
        }
        if (length == 0 || length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException(name + " must be 1-64 bytes of UTF-8");
        }
        return new UnicodeString(value);
    }

    private static void requireLength(byte[] value, int min, int max, String name) {
        if (value == null || value.length < min || value.length > max) {
            throw new IllegalArgumentException(name + " must be " + min + "-" + max + " bytes");
        }
    }
}
