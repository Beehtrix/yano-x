package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.Value;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * The ADR-065 open-vault identifiers, reproduced on chain byte for byte (D2).
 *
 * <ul>
 *   <li>{@code laneId(asset) = VaultId(GatewayDomain, asset, 1)}: the ADR-059 D4 {@code VaultId} formula and tag
 *       with ordinal 1 ({@link GatewayCodec#vaultId}). Dedicated vaults use ordinal 0, so a lane id never equals a
 *       dedicated vault id.</li>
 *   <li>{@code OpenVaultId = blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ [domain_id])}, the canonical CBOR of
 *       a one-element array holding the 32-byte domain id as a byte string.</li>
 *   <li>{@code laneOf(value)}: {@code laneId((p, n))} when the value holds exactly one native asset, else
 *       {@code OpenVaultId}.</li>
 * </ul>
 *
 * <p>These live apart from {@link GatewayCodec} so the shipped dedicated-vault scripts keep their exact bytes.
 */
@OnchainLibrary
public final class OpenVaultCodec {
    private OpenVaultCodec() {
    }

    /** {@code VaultId(domain, (policy, name), 1)}. */
    public static byte[] laneId(byte[] domainId, byte[] policyId, byte[] assetName) {
        return GatewayCodec.vaultId(domainId, policyId, assetName, BigInteger.ONE);
    }

    /** {@code blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ 81 ‖ bstr(domain_id))}. */
    public static byte[] openVaultId(byte[] domainId) {
        return Builtins.blake2b_256(Builtins.appendByteString(openVaultTag(),
                Builtins.consByteString(129, GatewayCodec.bytes(domainId))));
    }

    /**
     * The lane of a value: {@code laneId} of its one native asset when it holds exactly one (a ledger value lists
     * lovelace first, so the one non-lovelace policy is never empty), otherwise {@code OpenVaultId}.
     */
    public static byte[] laneOf(byte[] domainId, Value value) {
        PlutusData rest = Builtins.tailList(Builtins.unMapData(value));
        if (!Builtins.nullList(rest) && Builtins.nullList(Builtins.tailList(rest))) {
            PlutusData policy = Builtins.headList(rest);
            PlutusData tokens = Builtins.unMapData(Builtins.sndPair(policy));
            if (Builtins.nullList(Builtins.tailList(tokens))) {
                return laneId(domainId, Builtins.unBData(Builtins.fstPair(policy)),
                        Builtins.unBData(Builtins.fstPair(Builtins.headList(tokens))));
            }
        }
        return openVaultId(domainId);
    }

    /**
     * The {@code reason} field (index 9) of a {@code DepositRecordV1}, read after {@code status}; -1 when it is not a
     * shortest-form unsigned integer. Callers first check the record with {@link GatewayCodec#depositStatus}, which
     * validates the version, ids and the fields before {@code status}.
     */
    public static BigInteger depositReason(byte[] record) {
        GatewayCodec.UInt outputIndex = GatewayCodec.readUInt(record, 104);
        GatewayCodec.UInt slot = GatewayCodec.readUInt(record, outputIndex.next());
        GatewayCodec.UInt height = GatewayCodec.readUInt(record, slot.next());
        GatewayCodec.UInt shape = GatewayCodec.readUInt(record, height.next());
        GatewayCodec.UInt status = GatewayCodec.readUInt(record, shape.next());
        return GatewayCodec.readUInt(record, status.next()).value();
    }

    static byte[] openVaultTag() {
        return Builtins.appendByteString("yano-asset-gateway-open-vault-v1".getBytes(),
                Builtins.consByteString(0, Builtins.emptyByteString()));
    }
}
