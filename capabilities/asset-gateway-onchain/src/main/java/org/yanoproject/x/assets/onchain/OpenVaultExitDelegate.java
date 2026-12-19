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
import org.julclang.stdlib.annotation.MultiValidator;
import org.julclang.stdlib.annotation.Param;
import org.julclang.stdlib.lib.ValuesLib;
import org.yanoproject.x.proofs.onchain.MpfOnChainVerifier;

import java.math.BigInteger;

/**
 * ADR-065 D14 exit delegate {@code e} of the open vault: the EXIT-only actions {@code RefundAbsent} (5),
 * {@code RefundUncredited} (6), {@code BalanceExit} (7) and {@code Consolidate} (8), moved out of
 * {@link OpenVaultValidator} so that the spend script fits the size guard. It is derived first, from the open vault's
 * parameters; the open vault takes this script's hash as its last parameter.
 *
 * <p>Handlers (061-D2's table): {@code withdraw} runs the action; {@code publish} accepts only
 * {@code RegisterCredential}; {@code spend} and every other purpose fail.
 *
 * <p>Native delegation rule (D14, V24): the redeemer is {@code DelegatedActionV1(openVaultScriptHash, action)}. This
 * script finds the inputs whose payment credential is that hash, requires the lead one's spend redeemer to equal the
 * action (so the spend side ran and agrees), checks V11 (the exit-mode thread is {@code EXIT}) itself, and runs the
 * action's full rules over those inputs at the exact enterprise address. Run against a foreign hash it only adds
 * constraints to that script's transaction. The withdrawal's amount is not constrained: Cardano requires a
 * withdrawal to take the full reward balance and anyone can credit it; that balance is never custody.
 */
@MultiValidator
public final class OpenVaultExitDelegate {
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

    /** {@code DelegatedActionV1 = Constr 0 [openVaultScriptHash, action]}. */
    record DelegatedAction(byte[] vaultHash, PlutusData action) {
    }

    /** An {@code AssetId} as Plutus Data. */
    record Lane(byte[] policyId, byte[] assetName) {
    }

    /** The delegated actions; constructors 0 to 4 are the open vault's own and never valid here. */
    sealed interface ExitAction permits A0, A1, A2, A3, A4, RefundAbsent, RefundUncredited, BalanceExit,
            Consolidate {
    }

    record A0() implements ExitAction {
    }

    record A1() implements ExitAction {
    }

    record A2() implements ExitAction {
    }

    record A3() implements ExitAction {
    }

    record A4() implements ExitAction {
    }

    record RefundAbsent(MpfOnChainVerifier.AbsenceProof proof) implements ExitAction {
    }

    record RefundUncredited(MpfOnChainVerifier.Proof proof) implements ExitAction {
    }

    record BalanceExit(byte[] holderId, byte[] holderKeyHash, BigInteger amount, BigInteger vaultLovelace,
                       byte[] recipient, MpfOnChainVerifier.Proof proof, BigInteger shardIndex, Lane lane)
            implements ExitAction {
    }

    record Consolidate(Lane lane) implements ExitAction {
    }

    private OpenVaultExitDelegate() {
    }

    /**
     * One entrypoint, dispatched on the script purpose: {@code withdraw} (constructor 2) runs the actions,
     * {@code publish} (3) accepts only {@code RegisterCredential}; {@code spend} and every other purpose fail.
     */
    @Entrypoint
    public static boolean validate(PlutusData redeemer, ScriptContext context) {
        PlutusData info = context.scriptInfo().toPlutusData();
        long purpose = Builtins.constrTag(info);
        if (purpose == 3) {
            // Registering this credential is the only certificate it witnesses (D14).
            return Builtins.constrTag(Builtins.headList(Builtins.tailList(Builtins.constrFields(info)))) == 0;
        }
        return purpose == 2 && withdraw(redeemer, context.txInfo(), Builtins.headList(Builtins.constrFields(info)));
    }

    private static boolean withdraw(PlutusData redeemer, TxInfo tx, PlutusData credential) {
        byte[] ownHash = Builtins.unBData(Builtins.headList(Builtins.constrFields(credential)));
        DelegatedAction delegated = (DelegatedAction) (Object) redeemer;
        byte[] vaultHash = delegated.vaultHash();
        PlutusData action = delegated.action();
        JulcList<TxInInfo> vaults = vaultInputs(tx.inputs(), vaultHash);
        PlutusData mode = GatewayTx.exitModeDatum(tx.referenceInputs(), exitModeThreadPolicyId, exitModeScriptHash);
        long tag = Builtins.constrTag(action);
        PlutusData withdrawals = (PlutusData) (Object) tx.withdrawals();
        // DelegatedActionV1 is exactly Constr 0 [hash, action]; the action has exactly its D3 field count.
        if (Builtins.constrTag(credential) != 1 || Builtins.constrTag(mode) != 1 || tag < 5 || tag > 8
                || Builtins.constrTag(redeemer) != 0
                || !Builtins.nullList(Builtins.tailList(Builtins.tailList(Builtins.constrFields(redeemer))))
                || lengthOf(Builtins.constrFields(action))
                != Builtins.indexByteString("34912118101".getBytes(), tag) - 48
                || vaults.isEmpty()
                || Builtins.lengthOfByteString(vaultHash) != 28
                || !Builtins.equalsData(GatewayTx.spendRedeemer(tx, vaults.head().outRef()), action)
                || !exactAddresses(vaults, vaultHash)
                || !tx.certificates().isEmpty()
                || Builtins.nullList(withdrawals) || !Builtins.nullList(Builtins.tailList(withdrawals))
                || !Builtins.equalsData(Builtins.fstPair(Builtins.headList(withdrawals)), credential)
                || ValuesLib.containsPolicy(tx.mint(), shardThreadPolicyId)) {
            return false;
        }
        byte[] frozenRoot = GatewayTx.frozenRoot(mode);
        return switch ((ExitAction) (Object) action) {
            case RefundAbsent refund -> refundShapeValid(tx, vaultHash, vaults)
                    && Builtins.equalsByteString(refund.proof().key(), Builtins.appendByteString(depositKeyPrefix,
                    depositIdOf(vaults.head())))
                    && MpfOnChainVerifier.verifyAbsence(refund.proof(), frozenRoot);
            case RefundUncredited refund -> refundShapeValid(tx, vaultHash, vaults)
                    && depositRecordProved(refund.proof(), vaults.head(), frozenRoot);
            case BalanceExit exit -> laneValid(exit.lane())
                    && balanceExitValid(exit, frozenRoot, tx, vaultHash, vaults);
            case Consolidate consolidate -> laneValid(consolidate.lane())
                    && !vaults.tail().isEmpty()
                    && vaultsAccepted(vaults, laneIdOf(consolidate.lane()))
                    && mergeValid(tx, vaultHash, vaults, consolidate.lane());
            case A0 a -> false;
            case A1 a -> false;
            case A2 a -> false;
            case A3 a -> false;
            case A4 a -> false;
        };
    }

    /** As {@code OpenVaultValidator.laneValid}: exactly {@code Constr 0 [policy(28), name(<= 32)]}. */
    private static boolean laneValid(Lane lane) {
        PlutusData data = (PlutusData) (Object) lane;
        return Builtins.constrTag(data) == 0
                && Builtins.nullList(Builtins.tailList(Builtins.tailList(Builtins.constrFields(data))))
                && Builtins.lengthOfByteString(lane.policyId()) == 28
                && Builtins.lengthOfByteString(lane.assetName()) <= 32;
    }

    private static long lengthOf(PlutusData list) {
        if (Builtins.nullList(list)) {
            return 0;
        }
        return 1 + lengthOf(Builtins.tailList(list));
    }

    private static byte[] laneIdOf(Lane lane) {
        return OpenVaultCodec.laneId(gatewayDomainId, lane.policyId(), lane.assetName());
    }

    /** V20: {@code DepositId(laneOf(value), outpoint)} of a spent input. */
    private static byte[] depositIdOf(TxInInfo input) {
        return GatewayCodec.depositId(OpenVaultCodec.laneOf(gatewayDomainId, input.resolved().value()),
                (byte[]) (Object) input.outRef().txId(), input.outRef().index());
    }

    /** The proof shows {@code deposit/<DepositId>} of {@code input} as {@code UNCREDITED} under {@code root}. */
    private static boolean depositRecordProved(MpfOnChainVerifier.Proof proof, TxInInfo input, byte[] root) {
        byte[] depositId = depositIdOf(input);
        return Builtins.equalsByteString(proof.key(), Builtins.appendByteString(depositKeyPrefix, depositId))
                && GatewayCodec.depositStatus(proof.value(), depositId,
                OpenVaultCodec.laneOf(gatewayDomainId, input.resolved().value())).equals(BigInteger.ONE)
                && MpfOnChainVerifier.verifyInclusion(proof, root);
    }

    /**
     * A refund: the one vault input is deposit-shaped, its {@code refundKeyHash} signs, and output 0 pays its
     * {@code refundAddress} exactly its native assets and at least its lovelace (V25); no other script input and no
     * output with the vault's credential.
     */
    private static boolean refundShapeValid(TxInfo tx, byte[] vaultHash, JulcList<TxInInfo> vaults) {
        TxInInfo deposit = vaults.head();
        PlutusData datum = GatewayTx.inlineDatum(deposit.resolved().datum());
        PlutusData fields = Builtins.constrFields(datum);
        PlutusData f1 = Builtins.tailList(fields);
        byte[] refundAddress = Builtins.unBData(Builtins.headList(f1));
        PlutusData f2 = Builtins.tailList(f1);
        byte[] refundKeyHash = Builtins.unBData(Builtins.headList(f2));
        TxOut refund = tx.outputs().head();
        Value paid = refund.value();
        Value spent = deposit.resolved().value();
        return vaults.tail().isEmpty()
                && Builtins.constrTag(datum) == 0
                && foreignInputs(tx.inputs(), vaultHash).signum() == 0
                && Builtins.nullList(Builtins.tailList(f2))
                && Builtins.lengthOfByteString(refundKeyHash) == 28
                && GatewayTx.signedBy(tx, refundKeyHash)
                && GatewayTx.lovelaceOf(paid).compareTo(GatewayTx.lovelaceOf(spent)) >= 0
                && Builtins.equalsData(Builtins.mapData(Builtins.tailList(Builtins.unMapData(paid))),
                Builtins.mapData(Builtins.tailList(Builtins.unMapData(spent))))
                && Builtins.equalsByteString(GatewayCodec.addressBytes(refund.address().toPlutusData(),
                addressNetworkId.longValue()), refundAddress)
                && GatewayTx.outputsWithCredential(tx.outputs(), vaultHash) == 0;
    }

    // ------------------------------------------------------------------
    // BalanceExit (059-D8g §4, D16) and Consolidate

    private static boolean balanceExitValid(BalanceExit exit, byte[] frozenRoot, TxInfo tx, byte[] vaultHash,
                                            JulcList<TxInInfo> vaults) {
        Lane lane = exit.lane();
        byte[] laneId = laneIdOf(lane);
        byte[] holderId = exit.holderId();
        long holderLength = Builtins.lengthOfByteString(holderId);
        byte[] escapeId = GatewayCodec.escapeId(laneId, holderId);
        MpfOnChainVerifier.Proof proof = exit.proof();
        BigInteger amount = exit.amount();
        BigInteger lovelace = exit.vaultLovelace();
        JulcList<TxOut> outputs = tx.outputs();
        TxOut payout = outputs.head();
        PlutusData address = payout.address().toPlutusData();
        return holderLength >= 1 && holderLength <= 64
                && Builtins.lengthOfByteString(exit.holderKeyHash()) == 28
                && amount.signum() >= 0
                && lovelace.signum() >= 0
                && amount.add(lovelace).signum() > 0
                && GatewayTx.signedBy(tx, exit.holderKeyHash())
                && Builtins.equalsByteString(proof.key(),
                Builtins.appendByteString(Builtins.appendByteString(exitKeyPrefix, laneId), holderId))
                && Builtins.equalsByteString(proof.value(),
                GatewayCodec.exitLeaf(exit.holderKeyHash(), laneId, amount, lovelace))
                && MpfOnChainVerifier.verifyInclusion(proof, frozenRoot)
                && Builtins.indexByteString(escapeId, 31) % 16 == exit.shardIndex().longValue()
                && Builtins.equalsByteString(shardInserts(tx, exit.shardIndex(), vaultHash), escapeId)
                && vaultsAccepted(vaults, laneId)
                && foreignInputs(tx.inputs(), vaultHash).equals(BigInteger.ONE)
                && outputs.size() > 1
                && ValuesLib.assetOf(payout.value(), lane.policyId(), lane.assetName()).equals(amount)
                && GatewayTx.lovelaceOf(payout.value()).compareTo(lovelace) >= 0
                && Builtins.lengthOfByteString(GatewayCodec.paymentKeyHash(address)) == 28
                && Builtins.equalsByteString(GatewayCodec.addressBytes(address, addressNetworkId.longValue()),
                exit.recipient())
                && continuationValid(outputs, 1, vaultHash, vaults, lane, amount, lovelace,
                Builtins.mkCons(Builtins.bData(escapeId), Builtins.mkNilData()), false);
    }

    /** The vault inputs merge into one continuation, with no shard and no other script input (V25, no floor). */
    private static boolean mergeValid(TxInfo tx, byte[] vaultHash, JulcList<TxInInfo> vaults, Lane lane) {
        JulcList<TxOut> outputs = tx.outputs();
        long index = vaultOutputIndex(outputs, vaultHash, 0);
        return foreignInputs(tx.inputs(), vaultHash).signum() == 0
                && index >= 0
                && continuationValid(outputs, index, vaultHash, vaults, lane, BigInteger.ZERO, BigInteger.ZERO,
                Builtins.mkNilData(), true);
    }

    private static long vaultOutputIndex(JulcList<TxOut> outputs, byte[] vaultHash, long index) {
        if (outputs.isEmpty()) {
            return -1;
        }
        if (Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(outputs.head().address().toPlutusData()), vaultHash)) {
            return index;
        }
        return vaultOutputIndex(outputs.tail(), vaultHash, index + 1);
    }

    /** As {@code OpenVaultValidator.continuationValid}. */
    private static boolean continuationValid(JulcList<TxOut> outputs, long index, byte[] vaultHash,
                                             JulcList<TxInInfo> vaults, Lane lane, BigInteger quantity,
                                             BigInteger lovelace, PlutusData ids, boolean merge) {
        TxOut out = outputs.get(index);
        Value value = out.value();
        byte[] laneId = laneIdOf(lane);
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
                && GatewayCodec.isEnterpriseScript(out.address().toPlutusData(), vaultHash)
                && GatewayTx.outputsWithCredential(outputs, vaultHash) == 1
                && Builtins.equalsData(GatewayTx.inlineDatum(out.datum()),
                Builtins.constrData(4, Builtins.mkCons(Builtins.bData(laneId),
                        Builtins.mkCons(Builtins.listData(ids), Builtins.mkNilData()))));
    }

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
    // Inputs and custody

    private static JulcList<TxInInfo> vaultInputs(JulcList<TxInInfo> inputs, byte[] vaultHash) {
        if (inputs.isEmpty()) {
            return JulcList.empty();
        }
        TxInInfo input = inputs.head();
        JulcList<TxInInfo> rest = vaultInputs(inputs.tail(), vaultHash);
        return Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(input.resolved().address().toPlutusData()), vaultHash)
                ? rest.prepend(input) : rest;
    }

    private static boolean exactAddresses(JulcList<TxInInfo> vaults, byte[] vaultHash) {
        if (vaults.isEmpty()) {
            return true;
        }
        return GatewayCodec.isEnterpriseScript(vaults.head().resolved().address().toPlutusData(), vaultHash)
                && exactAddresses(vaults.tail(), vaultHash);
    }

    /** {@code shards + 256 * otherScripts} among the inputs, as in {@code OpenVaultValidator}. */
    private static BigInteger foreignInputs(JulcList<TxInInfo> inputs, byte[] vaultHash) {
        if (inputs.isEmpty()) {
            return BigInteger.ZERO;
        }
        TxOut out = inputs.head().resolved();
        byte[] scriptHash = GatewayCodec.paymentScriptHash(out.address().toPlutusData());
        BigInteger rest = foreignInputs(inputs.tail(), vaultHash);
        if (Builtins.equalsByteString(scriptHash, vaultHash)) {
            return rest;
        }
        if (ValuesLib.containsPolicy(out.value(), shardThreadPolicyId)) {
            return rest.add(BigInteger.ONE);
        }
        return Builtins.lengthOfByteString(scriptHash) > 0 ? rest.add(BigInteger.valueOf(256)) : rest;
    }

    private static boolean vaultsAccepted(JulcList<TxInInfo> vaults, byte[] laneId) {
        if (vaults.isEmpty()) {
            return true;
        }
        TxOut out = vaults.head().resolved();
        return Builtins.equalsByteString(custodyLane(GatewayTx.inlineDatum(out.datum()), out.value()), laneId)
                && vaultsAccepted(vaults.tail(), laneId);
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

    /** As {@code OpenVaultValidator.custodyLane}: the D4 acceptance rule, total over every datum. */
    private static byte[] custodyLane(PlutusData datum, Value value) {
        byte[] encoded = Builtins.serialiseData(datum);
        long length = Builtins.lengthOfByteString(encoded);
        BigInteger header = Builtins.byteStringToInteger(true, Builtins.sliceByteString(0, 5, encoded));
        byte[] lane = Builtins.sliceByteString(5, 32, encoded);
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

    private static boolean idChunks(byte[] encoded, long at, long end) {
        if (at == end) {
            return true;
        }
        return Builtins.indexByteString(encoded, at) == 88 && Builtins.indexByteString(encoded, at + 1) == 32
                && idChunks(encoded, at + 34, end);
    }

    /** As {@code OpenVaultValidator.laneClean}: lovelace alone, or exactly one native asset of {@code laneId}. */
    private static boolean laneClean(Value value, byte[] laneId) {
        PlutusData rest = Builtins.tailList(Builtins.unMapData(value));
        return Builtins.nullList(rest)
                || (Builtins.nullList(Builtins.tailList(rest)) && onlyLane(Builtins.headList(rest), laneId));
    }

    private static boolean onlyLane(PlutusData policy, byte[] laneId) {
        PlutusData tokens = Builtins.unMapData(Builtins.sndPair(policy));
        return Builtins.nullList(Builtins.tailList(tokens))
                && Builtins.equalsByteString(OpenVaultCodec.laneId(gatewayDomainId, Builtins.unBData(
                Builtins.fstPair(policy)), Builtins.unBData(Builtins.fstPair(Builtins.headList(tokens)))), laneId);
    }
}
