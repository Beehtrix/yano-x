package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.core.types.JulcList;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxInfo;
import org.julclang.ledger.TxOut;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;
import org.julclang.stdlib.lib.ValuesLib;

import java.math.BigInteger;

/**
 * The mint of a vault's 16 nullifier shard threads (ADR-059 D8c), shared by both julc shard scripts. A shard script
 * is its own thread policy (one multi-purpose script, parameterized by a seed outpoint), so the token name carries the
 * vault instead: shard {@code i} of the vault with script hash {@code V} is the token {@code [i] ‖ V} (29 bytes) under
 * the shard script's hash. Carrier-token provenance: the mint puts each token at the shard script's own enterprise
 * address with the empty root, and the spend keeps it there, so a vault that pins the shard script hash and looks up
 * {@code [i] ‖ ownHash} only ever reads a shard that started empty and advanced by proved inserts.
 */
@OnchainLibrary
public final class ShardThreads {
    private ShardThreads() {
    }

    /**
     * The one-shot mint under {@code policy}: the seed outpoint is spent; the mint under {@code policy} is exactly 16
     * tokens {@code [i] ‖ V} at +1, {@code i} in {@code 0..15} and one 28-byte {@code V} for all of them; and every
     * output that holds the policy sits at the policy's own enterprise script address, holds lovelace and exactly
     * one of its tokens at 1 and nothing else, has no reference script, and carries the inline datum
     * {@code ShardDatumV1(1, i, 32 zero bytes)} for its token's index.
     */
    public static boolean mintValid(TxInfo tx, byte[] policy, byte[] seedTxId, BigInteger seedIndex) {
        PlutusData minted = policyTokens(Builtins.unMapData(tx.mint()), policy);
        byte[] first = Builtins.unBData(Builtins.fstPair(Builtins.headList(minted)));
        return consumesSeed(tx.inputs(), seedTxId, seedIndex)
                && Builtins.lengthOfByteString(first) == 29
                && mintedNames(minted, Builtins.sliceByteString(1, 28, first)) == 16
                && carriers(tx.outputs(), policy);
    }

    /** The number of minted pairs when each is {@code ([i] ‖ vault, 1)} with {@code i < 16}; -1 otherwise. */
    private static long mintedNames(PlutusData minted, byte[] vault) {
        if (Builtins.nullList(minted)) {
            return 0;
        }
        PlutusData pair = Builtins.headList(minted);
        byte[] name = Builtins.unBData(Builtins.fstPair(pair));
        long rest = mintedNames(Builtins.tailList(minted), vault);
        return rest >= 0
                && Builtins.lengthOfByteString(name) == 29
                && Builtins.indexByteString(name, 0) < 16
                && Builtins.equalsByteString(Builtins.sliceByteString(1, 28, name), vault)
                && Builtins.unIData(Builtins.sndPair(pair)).equals(BigInteger.ONE) ? rest + 1 : -1;
    }

    /**
     * Every output holding {@code policy} is a fresh shard of it: own enterprise address, lovelace plus exactly one of
     * its tokens, no reference script, empty root.
     */
    private static boolean carriers(JulcList<TxOut> outputs, byte[] policy) {
        if (outputs.isEmpty()) {
            return true;
        }
        TxOut out = outputs.head();
        PlutusData tokens = policyTokens(Builtins.unMapData(out.value()), policy);
        if (Builtins.nullList(tokens)) {
            return carriers(outputs.tail(), policy);
        }
        PlutusData token = Builtins.headList(tokens);
        byte[] name = Builtins.unBData(Builtins.fstPair(token));
        return Builtins.nullList(Builtins.tailList(tokens))
                && Builtins.unIData(Builtins.sndPair(token)).equals(BigInteger.ONE)
                && Builtins.lengthOfByteString(name) == 29
                && Builtins.nullList(Builtins.tailList(Builtins.tailList(Builtins.unMapData(out.value()))))
                && out.referenceScript().isEmpty()
                && GatewayCodec.isEnterpriseScript(out.address().toPlutusData(), policy)
                && Builtins.equalsData(GatewayTx.inlineDatum(out.datum()), Builtins.constrData(0,
                Builtins.mkCons(Builtins.iData(1), Builtins.mkCons(Builtins.iData(Builtins.indexByteString(name, 0)),
                        Builtins.mkCons(Builtins.bData(new byte[] {0, 0, 0, 0, 0, 0, 0, 0,
                                0, 0, 0, 0, 0, 0, 0, 0,
                                0, 0, 0, 0, 0, 0, 0, 0,
                                0, 0, 0, 0, 0, 0, 0, 0}), Builtins.mkNilData())))))
                && carriers(outputs.tail(), policy);
    }

    private static boolean consumesSeed(JulcList<TxInInfo> inputs, byte[] seedTxId, BigInteger seedIndex) {
        if (inputs.isEmpty()) {
            return false;
        }
        TxInInfo input = inputs.head();
        return (Builtins.equalsByteString((byte[]) (Object) input.outRef().txId(), seedTxId)
                && input.outRef().index().equals(seedIndex))
                || consumesSeed(inputs.tail(), seedTxId, seedIndex);
    }

    /**
     * The name of the one thread token of {@code policy} a shard input holds, when it is {@code [shardIndex] ‖ V} at
     * quantity 1; the empty name otherwise.
     */
    public static byte[] heldName(TxOut own, byte[] policy, BigInteger shardIndex) {
        PlutusData tokens = policyTokens(Builtins.unMapData(own.value()), policy);
        if (Builtins.nullList(tokens)) {
            return Builtins.emptyByteString();
        }
        PlutusData token = Builtins.headList(tokens);
        byte[] name = Builtins.unBData(Builtins.fstPair(token));
        return Builtins.nullList(Builtins.tailList(tokens))
                && Builtins.unIData(Builtins.sndPair(token)).equals(BigInteger.ONE)
                && Builtins.lengthOfByteString(name) == 29
                && Builtins.indexByteString(name, 0) == shardIndex.longValue() ? name : Builtins.emptyByteString();
    }

    /** The vault script hash a shard token name {@code [i] ‖ V} names. */
    public static byte[] vaultOf(byte[] name) {
        return Builtins.sliceByteString(1, 28, name);
    }

    /** The token name of shard {@code shardIndex} of the vault {@code vaultHash}: {@code [shardIndex] ‖ vaultHash}. */
    public static byte[] shardName(BigInteger shardIndex, byte[] vaultHash) {
        return Builtins.consByteString(shardIndex.longValue(), vaultHash);
    }

    /** The token pairs of {@code policy} in a value map's pair list; empty when the policy is absent. */
    public static PlutusData policyTokens(PlutusData policies, byte[] policy) {
        if (Builtins.nullList(policies)) {
            return Builtins.mkNilPairData();
        }
        PlutusData entry = Builtins.headList(policies);
        if (Builtins.equalsByteString(Builtins.unBData(Builtins.fstPair(entry)), policy)) {
            return Builtins.unMapData(Builtins.sndPair(entry));
        }
        return policyTokens(Builtins.tailList(policies), policy);
    }
}
