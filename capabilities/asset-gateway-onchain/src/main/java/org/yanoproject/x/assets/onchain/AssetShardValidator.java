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
import org.julclang.stdlib.annotation.MultiValidator;
import org.julclang.stdlib.annotation.Purpose;
import org.julclang.stdlib.lib.ContextsLib;
import org.julclang.stdlib.lib.ValuesLib;
import org.yanoproject.x.assets.onchain.mpf.MerklePatriciaForestry;
import org.yanoproject.x.assets.onchain.mpf.ProofStep;

import java.math.BigInteger;

/**
 * ADR-059 D8c nullifier shard: a vault's 16 threads, each an MPF root over paid claim ids and escape ids. One
 * multi-purpose script, parameterized by a seed outpoint (D4 step 4): its hash is both the thread policy and the
 * shards' enterprise address, and the vault takes it as {@code shardThreadPolicyId}. Carrier-token provenance: the
 * token of shard {@code i} of the vault {@code V} is {@code [i] ‖ V}; it is minted only here, at this script's address
 * with the empty root ({@link ShardThreads#mintValid}), and every spend keeps it here.
 *
 * <p><b>Mint</b> (any redeemer): the seed is spent; exactly the 16 tokens {@code [i] ‖ V} of one {@code V} at +1;
 * every output holding this policy sits at this script's exact enterprise address with exactly one of its tokens and
 * {@code ShardDatumV1(1, i, 32 zero bytes)}. A burn is never valid.
 *
 * <p><b>Spend</b>: datum {@code ShardDatumV1 = Constr 0 [1, shardIndex, nullifierRoot]}. Redeemer {@code InsertBatch
 * = Constr 0 [[Insert = Constr 0 [id, proof]]]}; the vault reads the ordered ids from it. A spend requires: the own
 * input holds the thread token {@code [shardIndex] ‖ V}; an input whose payment credential is {@code V} (the vault) is
 * spent in the same transaction; every id is 32 bytes, routes to this shard by its last nibble and is absent under the
 * running root, which then advances to the post-insert root (I6, I17); exactly one output has this script's payment
 * credential, at the exact enterprise address, with no reference script, holding only lovelace (at least the spent
 * shard's, so a payout keeps the shard's min-ADA out of its fee) and the one thread token, with
 * {@code ShardDatumV1(1, shardIndex, finalRoot)}; and the mint never touches this policy. The MPF value of an id is
 * the id itself.
 */
@MultiValidator
public final class AssetShardValidator {
    /** Tx hash (32 bytes) of the bootstrap seed UTxO. */
    @Param
    static byte[] seedTxId;

    /** Output index of the bootstrap seed UTxO. */
    @Param
    static BigInteger seedIndex;

    record Insert(byte[] id, JulcList<ProofStep> proof) {
    }

    private AssetShardValidator() {
    }

    @Entrypoint(purpose = Purpose.MINT)
    static boolean mint(PlutusData redeemer, ScriptContext context) {
        return ShardThreads.mintValid(context.txInfo(), ContextsLib.ownHash(context), seedTxId, seedIndex);
    }

    @Entrypoint(purpose = Purpose.SPEND)
    static boolean spend(PlutusData redeemer, ScriptContext context) {
        TxInfo tx = context.txInfo();
        TxInInfo own = ContextsLib.findOwnInput(context).get();
        byte[] ownHash = GatewayCodec.paymentScriptHash(own.resolved().address().toPlutusData());
        PlutusData datum = GatewayTx.inlineDatum(own.resolved().datum());
        PlutusData fields = Builtins.constrFields(datum);
        BigInteger version = Builtins.unIData(Builtins.headList(fields));
        PlutusData f1 = Builtins.tailList(fields);
        BigInteger shardIndex = Builtins.unIData(Builtins.headList(f1));
        PlutusData f2 = Builtins.tailList(f1);
        byte[] root = Builtins.unBData(Builtins.headList(f2));
        JulcList<Insert> inserts = (JulcList<Insert>) (Object) Builtins.unListData(
                Builtins.headList(Builtins.constrFields(redeemer)));
        byte[] name = ShardThreads.heldName(own.resolved(), ownHash, shardIndex);
        if (Builtins.constrTag(datum) != 0 || !version.equals(BigInteger.ONE)
                || !Builtins.nullList(Builtins.tailList(f2))
                || shardIndex.signum() < 0 || shardIndex.compareTo(BigInteger.valueOf(16)) >= 0
                || Builtins.lengthOfByteString(root) != 32
                || inserts.isEmpty()
                || Builtins.lengthOfByteString(name) != 29
                || !vaultSpent(tx.inputs(), ShardThreads.vaultOf(name))
                || ValuesLib.containsPolicy(tx.mint(), ownHash)
                || GatewayTx.outputsWithCredential(tx.outputs(), ownHash) != 1) {
            return false;
        }
        byte[] finalRoot = fold(inserts, root, shardIndex.longValue());
        TxOut next = continuation(tx.outputs(), ownHash);
        PlutusData expected = Builtins.constrData(0, Builtins.mkCons(Builtins.iData(1),
                Builtins.mkCons(Builtins.iData(shardIndex), Builtins.mkCons(Builtins.bData(finalRoot),
                        Builtins.mkNilData()))));
        return Builtins.lengthOfByteString(finalRoot) == 32
                && GatewayCodec.isEnterpriseScript(next.address().toPlutusData(), ownHash)
                && threadOnly(next.value(), ownHash, name)
                && GatewayTx.lovelaceOf(next.value()).compareTo(GatewayTx.lovelaceOf(own.resolved().value())) >= 0
                && next.referenceScript().isEmpty()
                && Builtins.equalsData(GatewayTx.inlineDatum(next.datum()), expected);
    }

    /**
     * Each id must be absent under the running root (exclusion proof); the root then advances to its post-insert
     * value. A wrong-shard id or a failed exclusion collapses to a 1-byte sentinel that is never a root.
     */
    private static byte[] fold(JulcList<Insert> inserts, byte[] root, long shardIndex) {
        if (inserts.isEmpty()) {
            return root;
        }
        Insert insert = inserts.head();
        byte[] id = insert.id();
        if (Builtins.lengthOfByteString(id) != 32
                || Builtins.indexByteString(id, 31) % 16 != shardIndex
                || !MerklePatriciaForestry.miss(root, id, insert.proof())) {
            return Builtins.consByteString(0, Builtins.emptyByteString());
        }
        // including() does not check the proof shape; miss() above just checked this proof for this key.
        return fold(inserts.tail(), MerklePatriciaForestry.including(id, id, insert.proof()), shardIndex);
    }

    private static boolean vaultSpent(JulcList<TxInInfo> inputs, byte[] vaultScriptHash) {
        if (inputs.isEmpty()) {
            return false;
        }
        return Builtins.equalsByteString(
                GatewayCodec.paymentScriptHash(inputs.head().resolved().address().toPlutusData()), vaultScriptHash)
                || vaultSpent(inputs.tail(), vaultScriptHash);
    }

    private static TxOut continuation(JulcList<TxOut> outputs, byte[] ownHash) {
        TxOut out = outputs.head();
        if (Builtins.equalsByteString(GatewayCodec.paymentScriptHash(out.address().toPlutusData()), ownHash)) {
            return out;
        }
        return continuation(outputs.tail(), ownHash);
    }

    /** Lovelace plus exactly the one thread token {@code (policy, name)}, and nothing else. */
    private static boolean threadOnly(Value value, byte[] policy, byte[] name) {
        PlutusData rest = Builtins.tailList(Builtins.unMapData(value));
        PlutusData entry = Builtins.headList(rest);
        PlutusData tokens = Builtins.unMapData(Builtins.sndPair(entry));
        PlutusData token = Builtins.headList(tokens);
        return Builtins.nullList(Builtins.tailList(rest))
                && Builtins.equalsByteString(Builtins.unBData(Builtins.fstPair(entry)), policy)
                && Builtins.nullList(Builtins.tailList(tokens))
                && Builtins.equalsByteString(Builtins.unBData(Builtins.fstPair(token)), name)
                && Builtins.unIData(Builtins.sndPair(token)).equals(BigInteger.ONE);
    }
}
