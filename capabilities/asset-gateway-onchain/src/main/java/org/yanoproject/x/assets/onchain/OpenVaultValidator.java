package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.core.types.JulcList;
import org.julclang.ledger.ScriptContext;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.Value;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.Param;
import org.julclang.stdlib.annotation.SpendingValidator;
import org.julclang.stdlib.lib.ContextsLib;
import org.julclang.stdlib.lib.IntervalLib;
import org.julclang.stdlib.lib.ValuesLib;
import org.yanoproject.x.proofs.onchain.MpfAnchorLib;
import org.yanoproject.x.proofs.onchain.MpfOnChainVerifier;

import java.math.BigInteger;
import java.util.Optional;

/**
 * ADR-065 open asset vault: one vault script, fixed at genesis, that holds any native token in per-asset lanes (D3).
 * The rules are {@link AssetVaultValidator}'s (ADR-059 V1-V13) with "the vault's asset" read as the transaction's lane
 * asset and "the pinned {@code VaultId}" as that lane's {@code laneId}, plus V19-V25.
 *
 * <p><b>Parameters</b> (D3, in declaration order): {@code AssetVaultValidator}'s without {@code assetPolicyId},
 * {@code assetName} and {@code vaultOrdinal}, then the exit delegate's hash (D14). The lane ordinal 1 is a constant
 * ({@link OpenVaultCodec#laneId}).
 *
 * <p><b>Redeemers</b> (D3; constructor indexes and leading fields of {@code AssetVaultValidator}'s, {@code lane =
 * Constr 0 [policyId, assetName]} appended last):
 * <ul>
 *   <li>0 {@code Settle(claims, shardIndex, lane)} (NORMAL) and 1 {@code Exit(exits, statusProof, shardIndex, lane)}:
 *       payouts from accepted custody of the lane; the continuation is {@code LaneContinuationV1(laneId, paid ids)}
 *       with at least {@code continuationFloor} lovelace (V23).</li>
 *   <li>3 {@code AcceptCosigned(lane)}, 4 {@code AcceptProved(proofs, lane)}: deposit-shaped inputs whose
 *       {@code laneOf(value)} is the lane merge into {@code LaneContinuationV1(laneId, [])}, keeping the native assets
 *       exactly and at least the inputs' lovelace (V25), with no floor.</li>
 *   <li>2 {@code SweepExit} and 10 {@code RefundReleased(proof)} (NORMAL) carry no lane: the id is {@code laneOf} of
 *       the one spent input's value (V20). {@code RefundReleased} proves the record {@code UNCREDITED(RELEASED)} under
 *       the anchor root and pays the refund address exactly the native assets and at least the lovelace (V22).</li>
 *   <li>5 {@code RefundAbsent}, 6 {@code RefundUncredited}, 7 {@code BalanceExit} and 8 {@code Consolidate} (EXIT)
 *       are delegated (D14, V24): this script checks only V11 and that the transaction's one withdrawal is
 *       {@code Script(exitDelegateHash)} with the reward redeemer {@code DelegatedActionV1(ownHash, redeemer)};
 *       {@link OpenVaultExitDelegate} runs their rules.</li>
 *   <li>9 {@code Follow}: never an action.</li>
 * </ul>
 *
 * <p><b>Custody</b> (D4): accepted custody of lane {@code L} is a {@code LaneContinuationV1(L, ids)} ({@code Constr 4
 * [L, ids]}, at most 64 ids of 32 bytes) whose value is lane-clean for {@code L} (lovelace, plus optionally the lane
 * asset alone), or a {@code LaneTopUpV1(L)} ({@code Constr 5 [L]}) holding lovelace alone. Dedicated-vault shapes
 * ({@code VaultContinuationV1}, {@code FloorTopUpV1}, {@code MigrationInV1}) are never accepted and never created
 * (V21). The lane is bound by the datum, not inferred from the value.
 */
@SpendingValidator
public final class OpenVaultValidator {
    @Param
    static byte[] gatewayDomainId;
    @Param
    static BigInteger addressNetworkId;
    @Param
    static byte[] anchorThreadPolicyId;
    @Param
    static byte[] anchorThreadAssetName;
    @Param
    static byte[] anchorScriptHash;
    @Param
    static byte[] chainGenesisId;
    @Param
    static byte[] applicationId;
    @Param
    static byte[] commitmentProfileId;
    @Param
    static byte[] formatFingerprint;
    @Param
    static byte[] shardThreadPolicyId;
    @Param
    static byte[] exitModeThreadPolicyId;
    @Param
    static byte[] exitModeScriptHash;
    @Param
    static byte[] claimKeyPrefix;
    @Param
    static byte[] depositKeyPrefix;
    @Param
    static byte[] exitKeyPrefix;
    @Param
    static byte[] domainStatusKey;
    @Param
    static BigInteger maxSettleBatch;
    @Param
    static BigInteger maxExitBatch;
    @Param
    static BigInteger continuationFloor;
    @Param
    static BigInteger exitDelayFloorMs;
    @Param
    static BigInteger exitDelayCeilingMs;
    @Param
    static BigInteger maxPauseMs;
    @Param
    static byte[] exitDelegateHash;

    /** An {@code AssetId} as Plutus Data. */
    record Lane(byte[] policyId, byte[] assetName) {
    }

    /** The fields of a {@code ClaimLeafV1} for the lane asset; {@code recipient} is raw Shelley address bytes. */
    record Claim(byte[] claimId, BigInteger kind, BigInteger quantity, BigInteger vaultLovelace, byte[] recipient,
                 BigInteger reservedHeight, BigInteger reservedAtMs) {
    }

    record ExitClaim(Claim claim, MpfOnChainVerifier.Proof proof) {
    }

    sealed interface VaultAction permits Settle, Exit, SweepExit, AcceptCosigned, AcceptProved, RefundAbsent,
            RefundUncredited, BalanceExit, Consolidate, Follow, RefundReleased {
    }

    record Settle(JulcList<Claim> claims, BigInteger shardIndex, Lane lane) implements VaultAction {
    }

    record Exit(JulcList<ExitClaim> exits, MpfOnChainVerifier.Proof statusProof, BigInteger shardIndex, Lane lane)
            implements VaultAction {
    }

    /** One {@code [policy, name, quantity]} entry of a swept value, in canonical {@code AssetId} order. */
    record SweepAsset(byte[] policyId, byte[] assetName, BigInteger quantity) {
    }

    record SweepExit(byte[] claimId, byte[] recipient, BigInteger reservedHeight, BigInteger reservedAtMs,
                     JulcList<SweepAsset> assets, MpfOnChainVerifier.Proof proof,
                     MpfOnChainVerifier.Proof statusProof, BigInteger sequence, BigInteger shardIndex)
            implements VaultAction {
    }

    record AcceptCosigned(Lane lane) implements VaultAction {
    }

    record AcceptProved(JulcList<MpfOnChainVerifier.Proof> proofs, Lane lane) implements VaultAction {
    }

    /** Delegated to the exit delegate (D14), which reads its fields; constructor 5. */
    record RefundAbsent() implements VaultAction {
    }

    /** Delegated (D14); constructor 6. */
    record RefundUncredited() implements VaultAction {
    }

    /** Delegated (D14); constructor 7. */
    record BalanceExit() implements VaultAction {
    }

    /** Delegated (D14); constructor 8. */
    record Consolidate() implements VaultAction {
    }

    /** The marker a non-lead vault input may carry instead of repeating the lead's redeemer. Never an action. */
    record Follow() implements VaultAction {
    }

    record RefundReleased(MpfOnChainVerifier.Proof proof) implements VaultAction {
    }

    private OpenVaultValidator() {
    }

    @Entrypoint
    public static boolean validate(PlutusData redeemer, ScriptContext context) {
        TxInfo tx = context.txInfo();
        TxInInfo own = ContextsLib.findOwnInput(context).get();
        byte[] ownHash = GatewayCodec.paymentScriptHash(own.resolved().address().toPlutusData());
        TxInInfo lead = firstVaultInput(tx.inputs(), ownHash);
        if (!Builtins.equalsData(own.outRef().toPlutusData(), lead.outRef().toPlutusData())) {
            PlutusData leadRedeemer = GatewayTx.spendRedeemer(tx, lead.outRef());
            long leadTag = Builtins.constrTag(leadRedeemer);
            return leadTag != 9 && leadTag <= 10
                    && (Builtins.equalsData(redeemer, Builtins.constrData(9, Builtins.mkNilData()))
                    || Builtins.equalsData(redeemer, leadRedeemer));
        }
        PlutusData mode = GatewayTx.exitModeDatum(tx.referenceInputs(), exitModeThreadPolicyId, exitModeScriptHash);
        long modeTag = Builtins.constrTag(mode);
        long tag = Builtins.constrTag(redeemer);
        // D3: each constructor has exactly its table's field count ("34912118101" lists them for 0 to 10, as ASCII
        // digits); a constructor above 10 fails.
        if (lengthOf(Builtins.constrFields(redeemer)) != Builtins.indexByteString("34912118101".getBytes(), tag) - 48) {
            return false;
        }
        if (tag >= 5 && tag <= 8) {
            // D14 / V24: the EXIT-only actions run in the exit delegate e, under a redeemer that mirrors this one.
            return modeTag == 1 && delegated(tx, ownHash, redeemer);
        }
        JulcList<TxInInfo> vaults = vaultInputs(tx.inputs(), ownHash);
        return modeTag <= 1
                && exactAddresses(vaults, ownHash)
                && GatewayTx.noCertificatesOrWithdrawals(tx)
                && !ValuesLib.containsPolicy(tx.mint(), shardThreadPolicyId)
                && actionValid((VaultAction) (Object) redeemer, mode, modeTag == 0, tx, ownHash, vaults);
    }

    private static boolean actionValid(VaultAction action, PlutusData mode, boolean normal, TxInfo tx,
                                       byte[] ownHash, JulcList<TxInInfo> vaults) {
        return switch (action) {
            case Settle settle -> normal && laneValid(settle.lane())
                    && settleValid(settle, tx, ownHash, vaults, laneIdOf(settle.lane()));
            case Exit exit -> laneValid(exit.lane())
                    && exitValid(exit, normal, mode, tx, ownHash, vaults, laneIdOf(exit.lane()));
            case SweepExit sweep -> normal && sweepValid(sweep, tx, ownHash, vaults);
            case AcceptCosigned accept -> normal && laneValid(accept.lane())
                    && acceptShaped(tx, ownHash, vaults, accept.lane()) && cosigned(tx);
            case AcceptProved accept -> laneValid(accept.lane())
                    && acceptShaped(tx, ownHash, vaults, accept.lane())
                    && depositsProved(accept.proofs(), vaults, laneIdOf(accept.lane()), stateRoot(normal, mode, tx));
            case RefundAbsent refund -> false;
            case RefundUncredited refund -> false;
            case BalanceExit exit -> false;
            case Consolidate consolidate -> false;
            case Follow follow -> false;
            case RefundReleased refund -> normal && refundShapeValid(tx, ownHash, vaults)
                    && releasedProved(refund.proof(), vaults.head(), tx);
        };
    }

    /**
     * D14: exactly one withdrawal, of {@code Script(e)}, whose redeemer is {@code DelegatedActionV1(ownHash, action)}
     * ({@code Constr 0 [ownHash, action]}). Its amount is not constrained.
     */
    private static boolean delegated(TxInfo tx, byte[] ownHash, PlutusData action) {
        PlutusData withdrawals = (PlutusData) (Object) tx.withdrawals();
        PlutusData credential = Builtins.constrData(1,
                Builtins.mkCons(Builtins.bData(exitDelegateHash), Builtins.mkNilData()));
        return !Builtins.nullList(withdrawals) && Builtins.nullList(Builtins.tailList(withdrawals))
                && Builtins.equalsData(Builtins.fstPair(Builtins.headList(withdrawals)), credential)
                && Builtins.equalsData(rewardRedeemer((PlutusData) (Object) tx.redeemers(),
                Builtins.constrData(2, Builtins.mkCons(credential, Builtins.mkNilData()))),
                Builtins.constrData(0, Builtins.mkCons(Builtins.bData(ownHash),
                        Builtins.mkCons(action, Builtins.mkNilData()))));
    }

    /** The redeemer of {@code purpose} in the redeemer map's pairs, or {@code I -1}. */
    private static PlutusData rewardRedeemer(PlutusData pairs, PlutusData purpose) {
        if (Builtins.nullList(pairs)) {
            return Builtins.iData(-1);
        }
        PlutusData pair = Builtins.headList(pairs);
        return Builtins.equalsData(Builtins.fstPair(pair), purpose) ? Builtins.sndPair(pair)
                : rewardRedeemer(Builtins.tailList(pairs), purpose);
    }

    /**
     * V19: a lane is an {@code AssetId}, exactly {@code Constr 0 [policy, name]}, of a native asset: a 28-byte policy
     * (there is no ADA lane) and a name of at most 32 bytes.
     */
    private static boolean laneValid(Lane lane) {
        PlutusData data = (PlutusData) (Object) lane;
        PlutusData name = Builtins.tailList(Builtins.constrFields(data));
        return Builtins.constrTag(data) == 0
                && Builtins.nullList(Builtins.tailList(name))
                && Builtins.lengthOfByteString(lane.policyId()) == 28
                && Builtins.lengthOfByteString(Builtins.unBData(Builtins.headList(name))) <= 32;
    }

    private static byte[] laneIdOf(Lane lane) {
        return OpenVaultCodec.laneId(gatewayDomainId, lane.policyId(), lane.assetName());
    }

    /** V20: the id of a spent input, from its value. */
    private static byte[] inputLane(TxInInfo input) {
        return OpenVaultCodec.laneOf(gatewayDomainId, input.resolved().value());
    }

    // ------------------------------------------------------------------
    // Settle (V9) and Exit (V1-V3)

    private static boolean settleValid(Settle settle, TxInfo tx, byte[] ownHash, JulcList<TxInInfo> vaults,
                                       byte[] laneId) {
        JulcList<Claim> claims = settle.claims();
        long count = claims.size();
        return count >= 1 && count <= maxSettleBatch.longValue() && count <= 64
                && cosigned(tx)
                && userWithdrawalsOnly(claims)
                && payoutsValid(claims, tx, ownHash, vaults, settle.shardIndex(), laneId, settle.lane());
    }

    private static boolean userWithdrawalsOnly(JulcList<Claim> claims) {
        if (claims.isEmpty()) {
            return true;
        }
        return claims.head().kind().signum() == 0 && userWithdrawalsOnly(claims.tail());
    }

    private static boolean exitValid(Exit exit, boolean normal, PlutusData mode, TxInfo tx, byte[] ownHash,
                                     JulcList<TxInInfo> vaults, byte[] laneId) {
        JulcList<ExitClaim> exits = exit.exits();
        long count = exits.size();
        JulcList<Claim> claims = claimsOf(exits);
        Lane lane = exit.lane();
        if (count < 1 || count > maxExitBatch.longValue() || count > 64
                || !payoutsValid(claims, tx, ownHash, vaults, exit.shardIndex(), laneId, lane)) {
            return false;
        }
        if (!normal) {
            return claimsProved(exits, laneId, lane, GatewayTx.frozenRoot(mode), BigInteger.valueOf(-1),
                    BigInteger.ZERO, BigInteger.ZERO);
        }
        Optional<MpfAnchorLib.AnchorState> anchor = anchorState(tx);
        if (anchor.isEmpty()) {
            return false;
        }
        byte[] root = anchor.get().stateRoot();
        GatewayCodec.DomainStatus status = provedStatus(exit.statusProof(), root);
        return status.status().signum() >= 0
                && claimsProved(exits, laneId, lane, root, status.status(), status.exitDelayMs(),
                IntervalLib.finiteLowerBound(tx.validRange()));
    }

    /**
     * Each claim's script-computed leaf, naming the lane id and the lane asset, is proved at its script-computed key
     * (V2). {@code status < 0} means exit mode: user claims only, no delay and no status. Otherwise V3.
     */
    private static boolean claimsProved(JulcList<ExitClaim> exits, byte[] laneId, Lane lane, byte[] root,
                                        BigInteger status, BigInteger exitDelayMs, BigInteger lowerBound) {
        if (exits.isEmpty()) {
            return true;
        }
        ExitClaim exit = exits.head();
        Claim claim = exit.claim();
        long kind = claim.kind().longValue();
        BigInteger matured = claim.reservedAtMs().add(exitDelayMs);
        boolean timing = status.signum() < 0
                ? kind == 0
                : (kind == 0 || kind == 2)
                && matured.compareTo(lowerBound) <= 0
                && (status.signum() == 0
                || (kind == 0 && matured.add(maxPauseMs).compareTo(lowerBound) <= 0));
        MpfOnChainVerifier.Proof proof = exit.proof();
        return timing
                && Builtins.equalsByteString(proof.key(), Builtins.appendByteString(claimKeyPrefix, claim.claimId()))
                && Builtins.equalsByteString(proof.value(), GatewayCodec.claimLeaf(claim.claimId(), laneId,
                claim.kind(), GatewayCodec.assetValue(lane.policyId(), lane.assetName(), claim.quantity()),
                claim.vaultLovelace(), claim.recipient(), claim.reservedHeight(), claim.reservedAtMs()))
                && MpfOnChainVerifier.verifyInclusion(proof, root)
                && claimsProved(exits.tail(), laneId, lane, root, status, exitDelayMs, lowerBound);
    }

    /**
     * The proved {@code DomainStatusV1}, with {@code status = -1} unless it is proved at the pinned key and its
     * delay lies within [{@code exitDelayFloorMs}, {@code exitDelayCeilingMs}], which must lie within [6 h, 30 d]
     * (and {@code maxPauseMs} within [72 h, 30 d]).
     */
    private static GatewayCodec.DomainStatus provedStatus(MpfOnChainVerifier.Proof proof, byte[] root) {
        GatewayCodec.DomainStatus status = GatewayCodec.domainStatus(proof.value());
        boolean valid = Builtins.equalsByteString(proof.key(), domainStatusKey)
                && status.status().signum() >= 0
                && status.exitDelayMs().compareTo(exitDelayFloorMs) >= 0
                && status.exitDelayMs().compareTo(exitDelayCeilingMs) <= 0
                && exitDelayFloorMs.compareTo(BigInteger.valueOf(21600000L)) >= 0
                && exitDelayCeilingMs.compareTo(BigInteger.valueOf(2592000000L)) <= 0
                && maxPauseMs.compareTo(BigInteger.valueOf(259200000L)) >= 0
                && maxPauseMs.compareTo(BigInteger.valueOf(2592000000L)) <= 0
                && MpfOnChainVerifier.verifyInclusion(proof, root);
        return valid ? status : new GatewayCodec.DomainStatus(BigInteger.valueOf(-1), BigInteger.ZERO,
                BigInteger.ZERO);
    }

    private static JulcList<Claim> claimsOf(JulcList<ExitClaim> exits) {
        if (exits.isEmpty()) {
            return JulcList.empty();
        }
        return claimsOf(exits.tail()).prepend(exits.head().claim());
    }

    // ------------------------------------------------------------------
    // Payouts, continuation and inserts (V4-V8, V10, V19, V23)

    private static boolean payoutsValid(JulcList<Claim> claims, TxInfo tx, byte[] ownHash,
                                        JulcList<TxInInfo> vaults, BigInteger shardIndex, byte[] laneId,
                                        Lane lane) {
        JulcList<TxOut> outputs = tx.outputs();
        long count = claims.size();
        return count < outputs.size()
                && claimsPaid(claims, outputs, shardIndex, lane)
                && vaultsAccepted(vaults, laneId)
                && foreignInputs(tx.inputs(), ownHash).equals(BigInteger.ONE)
                && Builtins.equalsByteString(shardInserts(tx, shardIndex, ownHash), joinedIds(claims))
                && continuationValid(outputs, count, ownHash, vaults, lane, laneId, sumQuantity(claims),
                sumLovelace(claims), idsData(claims), false);
    }

    /** V5, positionally: output {@code i} pays {@code claim[i]}. */
    private static boolean claimsPaid(JulcList<Claim> claims, JulcList<TxOut> outputs, BigInteger shardIndex,
                                      Lane lane) {
        if (claims.isEmpty()) {
            return true;
        }
        Claim claim = claims.head();
        return claimShapeValid(claim, shardIndex)
                && paysClaim(outputs.head(), claim.recipient(), claim.quantity(), claim.vaultLovelace(), lane)
                && claimsPaid(claims.tail(), outputs.tail(), shardIndex, lane);
    }

    private static BigInteger sumQuantity(JulcList<Claim> claims) {
        if (claims.isEmpty()) {
            return BigInteger.ZERO;
        }
        return claims.head().quantity().add(sumQuantity(claims.tail()));
    }

    private static BigInteger sumLovelace(JulcList<Claim> claims) {
        if (claims.isEmpty()) {
            return BigInteger.ZERO;
        }
        return claims.head().vaultLovelace().add(sumLovelace(claims.tail()));
    }

    private static byte[] joinedIds(JulcList<Claim> claims) {
        if (claims.isEmpty()) {
            return Builtins.emptyByteString();
        }
        return Builtins.appendByteString(claims.head().claimId(), joinedIds(claims.tail()));
    }

    private static PlutusData idsData(JulcList<Claim> claims) {
        if (claims.isEmpty()) {
            return Builtins.mkNilData();
        }
        return Builtins.mkCons(Builtins.bData(claims.head().claimId()), idsData(claims.tail()));
    }

    private static boolean claimShapeValid(Claim claim, BigInteger shardIndex) {
        long recipientLength = Builtins.lengthOfByteString(claim.recipient());
        byte[] claimId = claim.claimId();
        BigInteger quantity = claim.quantity();
        BigInteger lovelace = claim.vaultLovelace();
        return Builtins.lengthOfByteString(claimId) == 32
                && Builtins.indexByteString(claimId, 31) % 16 == shardIndex.longValue()
                && claim.kind().signum() >= 0
                && quantity.signum() >= 0
                && lovelace.signum() >= 0
                && quantity.add(lovelace).signum() > 0
                && recipientLength >= 1 && recipientLength <= 128
                && claim.reservedHeight().signum() >= 0
                && claim.reservedAtMs().signum() >= 0;
    }

    /**
     * V5: the output pays a key-payment {@code recipient} (raw address bytes) exactly {@code quantity} of the lane
     * asset plus at least {@code vaultLovelace}. Other tokens in the output are not constrained.
     */
    private static boolean paysClaim(TxOut output, byte[] recipient, BigInteger quantity, BigInteger vaultLovelace,
                                     Lane lane) {
        PlutusData address = output.address().toPlutusData();
        return ValuesLib.assetOf(output.value(), lane.policyId(), lane.assetName()).equals(quantity)
                && GatewayTx.lovelaceOf(output.value()).compareTo(vaultLovelace) >= 0
                && Builtins.lengthOfByteString(GatewayCodec.paymentKeyHash(address)) == 28
                && Builtins.equalsByteString(GatewayCodec.addressBytes(address, addressNetworkId.longValue()),
                recipient);
    }

    /**
     * V6/V7/V19: output {@code index} is the only output with the vault's payment credential, sits at the exact
     * enterprise address, is lane-clean, carries no reference script and the inline datum
     * {@code LaneContinuationV1(laneId, ids)}. A payout ({@code merge} false) debits exactly {@code quantity} of the
     * lane asset and {@code lovelace} and keeps at least {@code continuationFloor} lovelace (V23); a merge keeps the
     * lane asset exactly and at least the inputs' lovelace, with no floor (V25).
     */
    private static boolean continuationValid(JulcList<TxOut> outputs, long index, byte[] ownHash,
                                             JulcList<TxInInfo> vaults, Lane lane, byte[] laneId,
                                             BigInteger quantity, BigInteger lovelace, PlutusData ids,
                                             boolean merge) {
        TxOut out = outputs.get(index);
        Value value = out.value();
        BigInteger outLovelace = GatewayTx.lovelaceOf(value);
        BigInteger inLovelace = inputLovelace(vaults);
        BigInteger outAsset = ValuesLib.assetOf(value, lane.policyId(), lane.assetName());
        BigInteger inAsset = inputAsset(vaults, lane);
        boolean amounts = merge
                ? outLovelace.compareTo(inLovelace) >= 0 && outAsset.equals(inAsset)
                : outLovelace.equals(inLovelace.subtract(lovelace))
                && outAsset.equals(inAsset.subtract(quantity))
                && outLovelace.compareTo(continuationFloor) >= 0;
        return amounts
                && laneClean(value, laneId)
                && out.referenceScript().isEmpty()
                && GatewayCodec.isEnterpriseScript(out.address().toPlutusData(), ownHash)
                && GatewayTx.outputsWithCredential(outputs, ownHash) == 1
                && Builtins.equalsData(GatewayTx.inlineDatum(out.datum()),
                Builtins.constrData(4, Builtins.mkCons(Builtins.bData(laneId),
                        Builtins.mkCons(Builtins.listData(ids), Builtins.mkNilData()))));
    }

    /**
     * The ids that inputs carrying the thread token named {@code [shardIndex] ‖ vaultHash} insert, concatenated in
     * redeemer order; with exactly one shard input ({@link #foreignInputs}) that is the one shard's insert list.
     */
    private static byte[] shardInserts(TxInfo tx, BigInteger shardIndex, byte[] vaultHash) {
        byte[] name = Builtins.consByteString(shardIndex.longValue(), vaultHash);
        return shardInsertsIn(tx, tx.inputs(), name);
    }

    private static byte[] shardInsertsIn(TxInfo tx, JulcList<TxInInfo> inputs, byte[] name) {
        if (inputs.isEmpty()) {
            return Builtins.emptyByteString();
        }
        TxInInfo input = inputs.head();
        byte[] rest = shardInsertsIn(tx, inputs.tail(), name);
        return ValuesLib.assetOf(input.resolved().value(), shardThreadPolicyId, name).equals(BigInteger.ONE)
                ? Builtins.appendByteString(insertIds(Builtins.unListData(Builtins.headList(Builtins.constrFields(
                GatewayTx.spendRedeemer(tx, input.outRef()))))), rest)
                : rest;
    }

    private static byte[] insertIds(PlutusData inserts) {
        if (Builtins.nullList(inserts)) {
            return Builtins.emptyByteString();
        }
        return Builtins.appendByteString(
                Builtins.unBData(Builtins.headList(Builtins.constrFields(Builtins.headList(inserts)))),
                insertIds(Builtins.tailList(inserts)));
    }

    // ------------------------------------------------------------------
    // SWEEP_UNATTRIBUTED (059-D8d, D11)

    private static boolean sweepValid(SweepExit sweep, TxInfo tx, byte[] ownHash, JulcList<TxInInfo> vaults) {
        Optional<MpfAnchorLib.AnchorState> anchor = anchorState(tx);
        if (anchor.isEmpty() || !vaults.tail().isEmpty()) {
            return false;
        }
        byte[] root = anchor.get().stateRoot();
        TxInInfo swept = vaults.head();
        TxOut sweptOut = swept.resolved();
        Value value = sweptOut.value();
        byte[] vaultId = inputLane(swept);
        byte[] claimId = sweep.claimId();
        byte[] recipient = sweep.recipient();
        JulcList<SweepAsset> assets = sweep.assets();
        GatewayCodec.DomainStatus status = provedStatus(sweep.statusProof(), root);
        // SweepCommitment: every native entry of the value, and the lovelace as vault_lovelace.
        BigInteger vaultLovelace = GatewayTx.lovelaceOf(value);
        byte[] assetValue = Builtins.appendByteString(
                GatewayCodec.head(4, BigInteger.valueOf(assets.size())), sweptAssets(assets, value));
        byte[] withdrawalKey = GatewayCodec.outRefCbor((byte[]) (Object) swept.outRef().txId(),
                swept.outRef().index());
        MpfOnChainVerifier.Proof proof = sweep.proof();
        TxOut payout = tx.outputs().head();
        return Builtins.lengthOfByteString(claimId) == 32
                && Builtins.indexByteString(claimId, 31) % 16 == sweep.shardIndex().longValue()
                && status.status().signum() == 0
                && sweep.reservedAtMs().add(status.exitDelayMs())
                .compareTo(IntervalLib.finiteLowerBound(tx.validRange())) <= 0
                && Builtins.lengthOfByteString(custodyLane(GatewayTx.inlineDatum(sweptOut.datum()), value)) == 0
                && assets.size() + 1 == valueEntries(Builtins.unMapData(value))
                && Builtins.equalsByteString(claimId, GatewayCodec.claimId(gatewayDomainId, vaultId,
                BigInteger.ONE, withdrawalKey, recipient, assetValue, vaultLovelace, sweep.sequence()))
                && Builtins.equalsByteString(proof.key(), Builtins.appendByteString(claimKeyPrefix, claimId))
                && Builtins.equalsByteString(proof.value(), GatewayCodec.claimLeaf(claimId, vaultId, BigInteger.ONE,
                assetValue, vaultLovelace, recipient, sweep.reservedHeight(), sweep.reservedAtMs()))
                && MpfOnChainVerifier.verifyInclusion(proof, root)
                && nativeAssetsKept(payout.value(), value)
                && Builtins.lengthOfByteString(GatewayCodec.paymentKeyHash(payout.address().toPlutusData())) == 28
                && Builtins.equalsByteString(GatewayCodec.addressBytes(payout.address().toPlutusData(),
                addressNetworkId.longValue()), recipient)
                && Builtins.equalsData(GatewayTx.inlineDatum(payout.datum()),
                Builtins.constrData(4, Builtins.mkCons(Builtins.bData(claimId), Builtins.mkNilData())))
                && foreignInputs(tx.inputs(), ownHash).equals(BigInteger.ONE)
                && GatewayTx.outputsWithCredential(tx.outputs(), ownHash) == 0
                && Builtins.equalsByteString(shardInserts(tx, sweep.shardIndex(), ownHash), claimId);
    }

    /**
     * The entries of the {@code asset_value} array, {@code [policy, name, quantity]} each, concatenated, when every
     * entry has a positive quantity equal to the swept value's under a 28-byte policy; a mismatched entry is prefixed
     * with a stray {@code ff}, which no canonical leaf contains.
     */
    private static byte[] sweptAssets(JulcList<SweepAsset> assets, Value value) {
        if (assets.isEmpty()) {
            return Builtins.emptyByteString();
        }
        SweepAsset asset = assets.head();
        byte[] entry = Builtins.appendByteString(Builtins.appendByteString(Builtins.consByteString(131,
                GatewayCodec.bytes(asset.policyId())), GatewayCodec.bytes(asset.assetName())),
                GatewayCodec.uint(asset.quantity()));
        boolean exact = asset.quantity().signum() > 0
                && Builtins.lengthOfByteString(asset.policyId()) == 28
                && ValuesLib.assetOf(value, asset.policyId(), asset.assetName()).equals(asset.quantity());
        return Builtins.appendByteString(exact ? entry : Builtins.consByteString(255, entry),
                sweptAssets(assets.tail(), value));
    }

    /** The number of (policy, name) entries of a value map, the lovelace entry included. */
    private static long valueEntries(PlutusData policies) {
        if (Builtins.nullList(policies)) {
            return 0;
        }
        return lengthOf(Builtins.unMapData(Builtins.sndPair(Builtins.headList(policies))))
                + valueEntries(Builtins.tailList(policies));
    }

    private static long lengthOf(PlutusData list) {
        if (Builtins.nullList(list)) {
            return 0;
        }
        return 1 + lengthOf(Builtins.tailList(list));
    }

    // ------------------------------------------------------------------
    // Accept and refunds (059-D8f, V22, V25)

    /**
     * Every vault input is deposit-shaped of the lane, and they merge into one {@code LaneContinuationV1(laneId, [])}
     * wherever it sits among the outputs; no shard, no other script input, no other vault output, and no floor.
     */
    private static boolean acceptShaped(TxInfo tx, byte[] ownHash, JulcList<TxInInfo> vaults, Lane lane) {
        byte[] laneId = laneIdOf(lane);
        JulcList<TxOut> outputs = tx.outputs();
        long index = vaultOutputIndex(outputs, ownHash, 0);
        return vaultsDepositShaped(vaults, laneId)
                && foreignInputs(tx.inputs(), ownHash).signum() == 0
                && index >= 0
                && continuationValid(outputs, index, ownHash, vaults, lane, laneId, BigInteger.ZERO, BigInteger.ZERO,
                Builtins.mkNilData(), true);
    }

    private static long vaultOutputIndex(JulcList<TxOut> outputs, byte[] ownHash, long index) {
        if (outputs.isEmpty()) {
            return -1;
        }
        if (Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(outputs.head().address().toPlutusData()), ownHash)) {
            return index;
        }
        return vaultOutputIndex(outputs.tail(), ownHash, index + 1);
    }

    private static boolean cosigned(TxInfo tx) {
        Optional<MpfAnchorLib.AnchorState> anchor = anchorState(tx);
        return anchor.isPresent() && MpfAnchorLib.signedByThreshold(tx, anchor.get());
    }

    /** Proof {@code i} shows {@code deposit/<DepositId of vault input i> = CREDITED} under {@code root}. */
    private static boolean depositsProved(JulcList<MpfOnChainVerifier.Proof> proofs, JulcList<TxInInfo> vaults,
                                          byte[] laneId, byte[] root) {
        if (vaults.isEmpty()) {
            return proofs.isEmpty();
        }
        return !proofs.isEmpty()
                && depositRecordProved(proofs.head(), vaults.head(), laneId, root, BigInteger.ZERO)
                && depositsProved(proofs.tail(), vaults.tail(), laneId, root);
    }

    /** The proof shows the deposit record of {@code input} under {@code vaultId} with {@code status}. */
    private static boolean depositRecordProved(MpfOnChainVerifier.Proof proof, TxInInfo input, byte[] vaultId,
                                               byte[] root, BigInteger status) {
        byte[] depositId = GatewayCodec.depositId(vaultId, (byte[]) (Object) input.outRef().txId(),
                input.outRef().index());
        return Builtins.equalsByteString(proof.key(), Builtins.appendByteString(depositKeyPrefix, depositId))
                && GatewayCodec.depositStatus(proof.value(), depositId, vaultId).equals(status)
                && MpfOnChainVerifier.verifyInclusion(proof, root);
    }

    /**
     * V22: under the referenced anchor's root, the deposit record of the one input, under {@code laneOf(value)}, is
     * {@code UNCREDITED} with reason {@code RELEASED} (17).
     */
    private static boolean releasedProved(MpfOnChainVerifier.Proof proof, TxInInfo deposit, TxInfo tx) {
        Optional<MpfAnchorLib.AnchorState> anchor = anchorState(tx);
        return anchor.isPresent()
                && depositRecordProved(proof, deposit, inputLane(deposit), anchor.get().stateRoot(), BigInteger.ONE)
                && OpenVaultCodec.depositReason(proof.value()).equals(BigInteger.valueOf(17));
    }

    /**
     * A refund: the one vault input is deposit-shaped, its {@code refundKeyHash} signs, and output 0 pays its
     * {@code refundAddress} exactly its native assets and at least its lovelace (V25); no other script input and no
     * output with the vault's credential.
     */
    private static boolean refundShapeValid(TxInfo tx, byte[] ownHash, JulcList<TxInInfo> vaults) {
        TxInInfo deposit = vaults.head();
        PlutusData datum = GatewayTx.inlineDatum(deposit.resolved().datum());
        PlutusData fields = Builtins.constrFields(datum);
        PlutusData f1 = Builtins.tailList(fields);
        byte[] refundAddress = Builtins.unBData(Builtins.headList(f1));
        PlutusData f2 = Builtins.tailList(f1);
        byte[] refundKeyHash = Builtins.unBData(Builtins.headList(f2));
        TxOut refund = tx.outputs().head();
        return vaults.tail().isEmpty()
                && Builtins.constrTag(datum) == 0
                && foreignInputs(tx.inputs(), ownHash).signum() == 0
                && Builtins.nullList(Builtins.tailList(f2))
                && Builtins.lengthOfByteString(refundKeyHash) == 28
                && GatewayTx.signedBy(tx, refundKeyHash)
                && nativeAssetsKept(refund.value(), deposit.resolved().value())
                && Builtins.equalsByteString(GatewayCodec.addressBytes(refund.address().toPlutusData(),
                addressNetworkId.longValue()), refundAddress)
                && GatewayTx.outputsWithCredential(tx.outputs(), ownHash) == 0;
    }

    /** {@code paid} holds exactly the native assets of {@code spent} and at least its lovelace. */
    private static boolean nativeAssetsKept(Value paid, Value spent) {
        return GatewayTx.lovelaceOf(paid).compareTo(GatewayTx.lovelaceOf(spent)) >= 0
                && Builtins.equalsData(Builtins.mapData(Builtins.tailList(Builtins.unMapData(paid))),
                Builtins.mapData(Builtins.tailList(Builtins.unMapData(spent))));
    }

    // ------------------------------------------------------------------
    // Inputs, values and the anchor

    /** The first input whose payment credential is this vault: the lead. */
    private static TxInInfo firstVaultInput(JulcList<TxInInfo> inputs, byte[] ownHash) {
        TxInInfo input = inputs.head();
        if (Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(input.resolved().address().toPlutusData()), ownHash)) {
            return input;
        }
        return firstVaultInput(inputs.tail(), ownHash);
    }

    /** The inputs whose payment credential is this vault, in ledger order. */
    private static JulcList<TxInInfo> vaultInputs(JulcList<TxInInfo> inputs, byte[] ownHash) {
        if (inputs.isEmpty()) {
            return JulcList.empty();
        }
        TxInInfo input = inputs.head();
        JulcList<TxInInfo> rest = vaultInputs(inputs.tail(), ownHash);
        return Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(input.resolved().address().toPlutusData()), ownHash)
                ? rest.prepend(input) : rest;
    }

    /** Every vault input sits at the exact enterprise vault address. */
    private static boolean exactAddresses(JulcList<TxInInfo> vaults, byte[] ownHash) {
        if (vaults.isEmpty()) {
            return true;
        }
        return GatewayCodec.isEnterpriseScript(vaults.head().resolved().address().toPlutusData(), ownHash)
                && exactAddresses(vaults.tail(), ownHash);
    }

    /**
     * The other inputs that matter to V4/V8, as {@code shards + 256 * otherScripts}: inputs carrying a shard thread
     * token, and script inputs that are neither this vault's nor a shard.
     */
    private static BigInteger foreignInputs(JulcList<TxInInfo> inputs, byte[] ownHash) {
        if (inputs.isEmpty()) {
            return BigInteger.ZERO;
        }
        TxOut out = inputs.head().resolved();
        byte[] scriptHash = GatewayCodec.paymentScriptHash(out.address().toPlutusData());
        BigInteger rest = foreignInputs(inputs.tail(), ownHash);
        if (Builtins.equalsByteString(scriptHash, ownHash)) {
            return rest;
        }
        if (ValuesLib.containsPolicy(out.value(), shardThreadPolicyId)) {
            return rest.add(BigInteger.ONE);
        }
        return Builtins.lengthOfByteString(scriptHash) > 0 ? rest.add(BigInteger.valueOf(256)) : rest;
    }

    /** V10 per lane (D4): every vault input is accepted custody of {@code laneId}. */
    private static boolean vaultsAccepted(JulcList<TxInInfo> vaults, byte[] laneId) {
        if (vaults.isEmpty()) {
            return true;
        }
        TxOut out = vaults.head().resolved();
        return Builtins.equalsByteString(custodyLane(GatewayTx.inlineDatum(out.datum()), out.value()), laneId)
                && vaultsAccepted(vaults.tail(), laneId);
    }

    /** Every vault input is deposit-shaped ({@code Constr 0}) and {@code laneOf(value)} is the lane (V19). */
    private static boolean vaultsDepositShaped(JulcList<TxInInfo> vaults, byte[] laneId) {
        if (vaults.isEmpty()) {
            return true;
        }
        TxOut out = vaults.head().resolved();
        return Builtins.constrTag(GatewayTx.inlineDatum(out.datum())) == 0
                && Builtins.equalsByteString(OpenVaultCodec.laneOf(gatewayDomainId, out.value()), laneId)
                && vaultsDepositShaped(vaults.tail(), laneId);
    }

    private static BigInteger inputLovelace(JulcList<TxInInfo> vaults) {
        if (vaults.isEmpty()) {
            return BigInteger.ZERO;
        }
        return GatewayTx.lovelaceOf(vaults.head().resolved().value()).add(inputLovelace(vaults.tail()));
    }

    private static BigInteger inputAsset(JulcList<TxInInfo> vaults, Lane lane) {
        if (vaults.isEmpty()) {
            return BigInteger.ZERO;
        }
        return ValuesLib.assetOf(vaults.head().resolved().value(), lane.policyId(), lane.assetName())
                .add(inputAsset(vaults.tail(), lane));
    }

    /**
     * D4, the one acceptance rule (payouts, {@code Consolidate}, the sweep exclusion): the lane id of accepted
     * custody, or empty when the output is not accepted custody. It reads the datum's canonical Plutus serialization,
     * so the rule is total over every datum:
     * <ul>
     *   <li>{@code LaneTopUpV1(L)}: {@code d87e 9f 5820 <L> ff} (38 bytes), holding lovelace alone;</li>
     *   <li>{@code LaneContinuationV1(L, [])}: {@code d87d 9f 5820 <L> 80 ff} (39 bytes), or with ids
     *       {@code d87d 9f 5820 <L> 9f (5820 <id>){1..64} ff ff}, holding a lane-clean value for {@code L}.</li>
     * </ul>
     */
    private static byte[] custodyLane(PlutusData datum, Value value) {
        byte[] encoded = Builtins.serialiseData(datum);
        long length = Builtins.lengthOfByteString(encoded);
        BigInteger header = Builtins.byteStringToInteger(true, Builtins.sliceByteString(0, 5, encoded));
        byte[] lane = Builtins.sliceByteString(5, 32, encoded);
        // Big-endian: d87e9f5820 (top-up), d87d9f5820 (continuation), 80ff and ffff.
        boolean topUp = header.equals(BigInteger.valueOf(929837307936L)) && length == 38
                && Builtins.indexByteString(encoded, 37) == 255
                && Builtins.nullList(Builtins.tailList(Builtins.unMapData(value)));
        boolean continuation = header.equals(BigInteger.valueOf(929820530720L))
                && ((length == 39 && Builtins.byteStringToInteger(true, Builtins.sliceByteString(37, 2, encoded))
                .equals(BigInteger.valueOf(33023L)))
                || (length >= 74 && length <= 40 + 64 * 34 && (length - 40) % 34 == 0
                && Builtins.indexByteString(encoded, 37) == 159
                && Builtins.byteStringToInteger(true, Builtins.sliceByteString(length - 2, 2, encoded))
                .equals(BigInteger.valueOf(65535L))
                && idChunks(encoded, 38, length - 2)))
                && laneClean(value, lane);
        return topUp || continuation ? lane : Builtins.emptyByteString();
    }

    /** {@code encoded[at, end)} is a run of 32-byte byte strings, {@code 5820 <id>} each. */
    private static boolean idChunks(byte[] encoded, long at, long end) {
        if (at == end) {
            return true;
        }
        return Builtins.indexByteString(encoded, at) == 88 && Builtins.indexByteString(encoded, at + 1) == 32
                && idChunks(encoded, at + 34, end);
    }

    /**
     * Lane-clean for {@code laneId}: lovelace alone, or lovelace and exactly one native asset whose {@code laneId} is
     * {@code laneId}. A value with two or more assets is never lane-clean, whatever the datum names.
     */
    private static boolean laneClean(Value value, byte[] laneId) {
        PlutusData rest = Builtins.tailList(Builtins.unMapData(value));
        return Builtins.nullList(rest)
                || (Builtins.nullList(Builtins.tailList(rest)) && onlyLane(Builtins.headList(rest), laneId));
    }

    /** The one policy entry holds one token, whose lane is {@code laneId} (never {@code OpenVaultId}). */
    private static boolean onlyLane(PlutusData policy, byte[] laneId) {
        PlutusData tokens = Builtins.unMapData(Builtins.sndPair(policy));
        return Builtins.nullList(Builtins.tailList(tokens))
                && Builtins.equalsByteString(OpenVaultCodec.laneId(gatewayDomainId, Builtins.unBData(
                Builtins.fstPair(policy)), Builtins.unBData(Builtins.fstPair(Builtins.headList(tokens)))), laneId);
    }

    /** V1: the pinned anchor, read as a v2 datum. */
    private static Optional<MpfAnchorLib.AnchorState> anchorState(TxInfo tx) {
        Optional<MpfAnchorLib.AnchorState> anchor = MpfAnchorLib.acceptedAnchorStateIn(tx.referenceInputs(),
                anchorThreadPolicyId, anchorThreadAssetName, anchorScriptHash, chainGenesisId, applicationId,
                commitmentProfileId, formatFingerprint);
        return anchor.isPresent() && anchor.get().version().equals(BigInteger.TWO) ? anchor : Optional.empty();
    }

    /** The root proofs are checked against: {@code frozenRoot} in EXIT, else the anchor's (empty when none). */
    private static byte[] stateRoot(boolean normal, PlutusData mode, TxInfo tx) {
        if (!normal) {
            return GatewayTx.frozenRoot(mode);
        }
        Optional<MpfAnchorLib.AnchorState> anchor = anchorState(tx);
        return anchor.isPresent() ? anchor.get().stateRoot() : Builtins.emptyByteString();
    }
}
