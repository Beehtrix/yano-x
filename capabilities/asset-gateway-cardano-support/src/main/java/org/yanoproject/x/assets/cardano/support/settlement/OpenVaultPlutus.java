package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The ADR-065 open vault's datums and redeemers ({@code asset-gateway-onchain-open-vault-v1.cddl}) as cardano-client-lib
 * Plutus Data, and their strict decoding for the members' body check. The constructor indexes and leading fields are
 * {@code AssetVaultValidator}'s; {@code lane = Constr 0 [policy_id(28), asset_name(0..32)]} is appended last (D3).
 *
 * <p>Decoding is strict, the form the scripts accept: exact constructor indexes and arities, a lane of exactly two
 * fields with a 28-byte policy and a name of at most 32 bytes, and {@code DelegatedActionV1 = Constr 0} of exactly
 * two fields. Every claim field comes from a committed {@link ClaimLeafV1}; nothing here invents one.
 */
public final class OpenVaultPlutus {
    public static final int SETTLE = 0;
    public static final int EXIT = 1;
    public static final int SWEEP_EXIT = 2;
    public static final int ACCEPT_COSIGNED = 3;
    public static final int ACCEPT_PROVED = 4;
    public static final int REFUND_ABSENT = 5;
    public static final int REFUND_UNCREDITED = 6;
    public static final int BALANCE_EXIT = 7;
    public static final int CONSOLIDATE = 8;
    public static final int FOLLOW = 9;
    public static final int REFUND_RELEASED = 10;
    /** {@code LaneContinuationV1}'s constructor (D4). */
    public static final int LANE_CONTINUATION = 4;
    /** {@code LaneTopUpV1}'s constructor (D4). */
    public static final int LANE_TOP_UP = 5;
    /** The longest asset name a lane carries (a Cardano asset name). */
    public static final int MAX_ASSET_NAME_BYTES = 32;

    private OpenVaultPlutus() {
    }

    /** {@code lane = Constr 0 [policy_id, asset_name]}: a native asset (there is no ADA lane). */
    public static PlutusData lane(AssetId asset) {
        if (asset.isAda()) throw new IllegalArgumentException("there is no ADA lane");
        return ConstrPlutusData.of(0, BytesPlutusData.of(asset.policyId()), BytesPlutusData.of(asset.assetName()));
    }

    /** {@code Settle(claims, shard_index, lane)}: constructor 0. */
    public static PlutusData settle(List<ClaimLeafV1> claims, AssetId lane, int shardIndex) {
        List<PlutusData> items = new ArrayList<>();
        for (ClaimLeafV1 leaf : claims) items.add(GatewayPlutus.claim(leaf, lane));
        return ConstrPlutusData.of(SETTLE, GatewayPlutus.list(items), BigIntPlutusData.of(shardIndex), lane(lane));
    }

    /** {@code Exit([Constr 0 [claim, proof]], status_proof, shard_index, lane)}: constructor 1. */
    public static PlutusData exit(List<ClaimLeafV1> claims, List<StateProof> proofs, StateProof statusProof,
                                  AssetId lane, int shardIndex) {
        if (claims.size() != proofs.size()) throw new IllegalArgumentException("one proof per claim");
        List<PlutusData> items = new ArrayList<>();
        for (int i = 0; i < claims.size(); i++) {
            items.add(ConstrPlutusData.of(0, GatewayPlutus.claim(claims.get(i), lane), proofs.get(i).toPlutusData()));
        }
        return ConstrPlutusData.of(EXIT, GatewayPlutus.list(items), statusProof.toPlutusData(),
                BigIntPlutusData.of(shardIndex), lane(lane));
    }

    /** {@code AcceptCosigned(lane)}: constructor 3. */
    public static PlutusData acceptCosigned(AssetId lane) {
        return ConstrPlutusData.of(ACCEPT_COSIGNED, lane(lane));
    }

    /** {@code AcceptProved(proofs, lane)}: constructor 4, proof {@code i} for the {@code i}-th vault input. */
    public static PlutusData acceptProved(List<StateProof> proofs, AssetId lane) {
        List<PlutusData> items = new ArrayList<>();
        for (StateProof proof : proofs) items.add(proof.toPlutusData());
        return ConstrPlutusData.of(ACCEPT_PROVED, GatewayPlutus.list(items), lane(lane));
    }

    /** {@code RefundAbsent(absence_proof)}: constructor 5 (EXIT, delegated to {@code e}); no lane (V20). */
    public static PlutusData refundAbsent(PlutusData absenceProof) {
        return ConstrPlutusData.of(REFUND_ABSENT, absenceProof);
    }

    /** {@code RefundUncredited(proof)}: constructor 6 (EXIT, delegated to {@code e}); no lane (V20). */
    public static PlutusData refundUncredited(StateProof proof) {
        return ConstrPlutusData.of(REFUND_UNCREDITED, proof.toPlutusData());
    }

    /**
     * {@code BalanceExit(holder_id, holder_key_hash, amount, vault_lovelace, recipient, proof, shard_index, lane)}:
     * constructor 7 (EXIT, delegated to {@code e}).
     */
    public static PlutusData balanceExit(byte[] holderId, byte[] holderKeyHash, BigInteger amount,
                                         BigInteger vaultLovelace, byte[] recipient, StateProof proof, int shardIndex,
                                         AssetId lane) {
        return ConstrPlutusData.of(BALANCE_EXIT, BytesPlutusData.of(holderId), BytesPlutusData.of(holderKeyHash),
                BigIntPlutusData.of(amount), BigIntPlutusData.of(vaultLovelace), BytesPlutusData.of(recipient),
                proof.toPlutusData(), BigIntPlutusData.of(shardIndex), lane(lane));
    }

    /** {@code Consolidate(lane)}: constructor 8 (EXIT, delegated to {@code e}). */
    public static PlutusData consolidate(AssetId lane) {
        return ConstrPlutusData.of(CONSOLIDATE, lane(lane));
    }

    /** {@code RefundReleased(proof)}: constructor 10 (NORMAL, V22); no lane (V20). */
    public static PlutusData refundReleased(StateProof proof) {
        return ConstrPlutusData.of(REFUND_RELEASED, proof.toPlutusData());
    }

    /** {@code Follow}: constructor 9, the marker a non-lead open-vault input carries (V13). */
    public static PlutusData follow() {
        return GatewayPlutus.follow();
    }

    /** {@code DelegatedActionV1(open_vault_script_hash, action)} = {@code Constr 0 [hash, action]} (D14). */
    public static PlutusData delegatedAction(byte[] openVaultScriptHash, PlutusData action) {
        if (openVaultScriptHash.length != 28) throw new IllegalArgumentException("script hash is 28 bytes");
        return ConstrPlutusData.of(0, BytesPlutusData.of(openVaultScriptHash), action);
    }

    /** True for an action the exit delegate runs (D14): constructors 5 to 8. */
    public static boolean delegated(int action) {
        return action >= REFUND_ABSENT && action <= CONSOLIDATE;
    }

    /** {@code LaneContinuationV1(lane_id, ids)}: constructor 4. */
    public static PlutusData laneContinuation(Hash32 laneId, List<Hash32> ids) {
        if (ids.size() > VaultPins.ON_CHAIN_MAX_BATCH) throw new IllegalArgumentException("at most 64 ids");
        List<PlutusData> items = new ArrayList<>();
        for (Hash32 id : ids) items.add(BytesPlutusData.of(id.bytes()));
        return ConstrPlutusData.of(LANE_CONTINUATION, BytesPlutusData.of(laneId.bytes()), GatewayPlutus.list(items));
    }

    /** {@code LaneTopUpV1(lane_id)}: constructor 5, lovelace only. */
    public static PlutusData laneTopUp(Hash32 laneId) {
        return ConstrPlutusData.of(LANE_TOP_UP, BytesPlutusData.of(laneId.bytes()));
    }

    // ------------------------------------------------------------------ decoding (body check)

    /** The asset a lane names, strictly: {@code Constr 0} of exactly a 28-byte policy and a name of 0..32 bytes. */
    public static AssetId decodeLane(PlutusData data) {
        List<PlutusData> fields = GatewayPlutus.constr(data, 0, 2).getData().getPlutusDataList();
        byte[] policy = GatewayPlutus.bytes(fields.get(0));
        byte[] name = GatewayPlutus.bytes(fields.get(1));
        if (policy.length != 28 || name.length > MAX_ASSET_NAME_BYTES) {
            throw new IllegalArgumentException("a lane is a 28-byte policy and a name of at most 32 bytes");
        }
        return AssetId.of(policy, name);
    }

    /** A decoded open-vault {@code Settle}: its claims, shard index and lane. */
    public record DecodedSettle(List<GatewayPlutus.RedeemerClaim> claims, int shardIndex, AssetId lane) {
        public DecodedSettle {
            claims = List.copyOf(claims);
        }

        /** The dedicated-vault view the shared settle check reads. */
        GatewayPlutus.DecodedSettle settle() {
            return new GatewayPlutus.DecodedSettle(claims, shardIndex);
        }
    }

    /** Decodes an open-vault {@code Settle} exactly (constructor 0, three fields), or throws. */
    public static DecodedSettle decodeSettle(PlutusData data) {
        List<PlutusData> fields = GatewayPlutus.constr(data, SETTLE, 3).getData().getPlutusDataList();
        GatewayPlutus.DecodedSettle settle = GatewayPlutus.decodeSettle(ConstrPlutusData.of(GatewayPlutus.SETTLE,
                fields.get(0), fields.get(1)));
        return new DecodedSettle(settle.claims(), settle.shardIndex(), decodeLane(fields.get(2)));
    }

    /** The lane of an exact {@code AcceptCosigned(lane)} ({@code Constr 3}, one field), or empty. */
    public static Optional<AssetId> acceptCosignedLane(PlutusData data) {
        try {
            return Optional.of(decodeLane(GatewayPlutus.constr(data, ACCEPT_COSIGNED, 1).getData()
                    .getPlutusDataList().getFirst()));
        } catch (RuntimeException notAccept) {
            return Optional.empty();
        }
    }

    /** The lane a lead redeemer names, for the redeemers that carry one (D3 table); empty otherwise. */
    public static Optional<AssetId> laneOfRedeemer(PlutusData data) {
        if (!(data instanceof ConstrPlutusData constr) || constr.getData() == null) return Optional.empty();
        List<PlutusData> fields = constr.getData().getPlutusDataList();
        int arity = switch ((int) constr.getAlternative()) {
            case SETTLE -> 3;
            case EXIT -> 4;
            case ACCEPT_COSIGNED, CONSOLIDATE -> 1;
            case ACCEPT_PROVED -> 2;
            case BALANCE_EXIT -> 8;
            default -> -1;
        };
        if (arity < 0 || fields.size() != arity) return Optional.empty();
        try {
            return Optional.of(decodeLane(fields.getLast()));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /** The lane id and ids of a {@code LaneContinuationV1} datum, or throws. */
    public static ContinuationDatum decodeLaneContinuation(PlutusData data) {
        List<PlutusData> fields = GatewayPlutus.constr(data, LANE_CONTINUATION, 2).getData().getPlutusDataList();
        byte[] lane = GatewayPlutus.bytes(fields.get(0));
        if (lane.length != Hash32.BYTES) throw new IllegalArgumentException("lane id is 32 bytes");
        List<PlutusData> items = GatewayPlutus.listOf(fields.get(1));
        if (items.size() > VaultPins.ON_CHAIN_MAX_BATCH) throw new IllegalArgumentException("at most 64 ids");
        List<Hash32> ids = new ArrayList<>();
        for (PlutusData item : items) {
            byte[] id = GatewayPlutus.bytes(item);
            if (id.length != Hash32.BYTES) throw new IllegalArgumentException("continuation id is 32 bytes");
            ids.add(Hash32.of(id));
        }
        return new ContinuationDatum(Hash32.of(lane), ids);
    }

    /** A decoded {@code LaneContinuationV1}. */
    public record ContinuationDatum(Hash32 laneId, List<Hash32> ids) {
        public ContinuationDatum {
            ids = List.copyOf(ids);
        }
    }

    /** The {@code (open_vault_script_hash, action)} of an exact {@code DelegatedActionV1}, or throws. */
    public static Delegated decodeDelegatedAction(PlutusData data) {
        List<PlutusData> fields = GatewayPlutus.constr(data, 0, 2).getData().getPlutusDataList();
        byte[] hash = GatewayPlutus.bytes(fields.get(0));
        if (hash.length != 28) throw new IllegalArgumentException("script hash is 28 bytes");
        return new Delegated(hash, fields.get(1));
    }

    /** A decoded {@code DelegatedActionV1}. */
    public record Delegated(byte[] openVaultScriptHash, PlutusData action) {
        public Delegated {
            openVaultScriptHash = openVaultScriptHash.clone();
        }

        @Override
        public byte[] openVaultScriptHash() {
            return openVaultScriptHash.clone();
        }
    }
}
