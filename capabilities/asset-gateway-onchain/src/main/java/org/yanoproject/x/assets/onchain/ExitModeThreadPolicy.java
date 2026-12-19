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
import org.julclang.stdlib.annotation.MintingValidator;
import org.julclang.stdlib.annotation.Param;
import org.julclang.stdlib.lib.ContextsLib;
import org.julclang.stdlib.lib.ValuesLib;

import java.math.BigInteger;

/**
 * ADR-059 D8g §3: the one-shot policy of a domain's single {@code ExitModeV1} thread token (D4 step 3.1). Minting is
 * valid only in the transaction that spends the seed outpoint, and only as exactly one token at +1 under this policy,
 * named with a 28-byte script hash {@code n}; a burn is never valid, so the thread lives forever. Exactly one output
 * carries the policy: it sits at the enterprise script address of {@code n}, holds lovelace and the thread token only,
 * has no reference script and carries the inline datum {@code NORMAL} ({@code Constr 0 []}). The token name therefore
 * binds the thread to its script (carrier-token provenance): the vaults, the exit delegates and the inbox look the
 * thread up by the name of the script they expect it at, and the exit-mode validator keeps the name equal to its own
 * hash.
 */
@MintingValidator
public final class ExitModeThreadPolicy {
    /** Tx hash (32 bytes) of the seed UTxO. */
    @Param
    static byte[] seedTxId;

    /** Output index of the seed UTxO. */
    @Param
    static BigInteger seedIndex;

    private ExitModeThreadPolicy() {
    }

    @Entrypoint
    public static boolean validate(PlutusData redeemer, ScriptContext context) {
        TxInfo tx = context.txInfo();
        byte[] ownPolicy = ContextsLib.ownHash(context);
        PlutusData minted = policyTokens(Builtins.unMapData(tx.mint()), ownPolicy);
        PlutusData token = Builtins.headList(minted);
        byte[] name = Builtins.unBData(Builtins.fstPair(token));
        JulcList<TxOut> carriers = carriers(tx.outputs(), ownPolicy);
        if (!consumesSeed(tx.inputs())
                || !Builtins.nullList(Builtins.tailList(minted))
                || !Builtins.unIData(Builtins.sndPair(token)).equals(BigInteger.ONE)
                || carriers.isEmpty() || !carriers.tail().isEmpty()) {
            return false;
        }
        TxOut thread = carriers.head();
        return GatewayCodec.isEnterpriseScript(thread.address().toPlutusData(), name)
                && threadOnly(thread.value(), ownPolicy, name)
                && thread.referenceScript().isEmpty()
                && Builtins.equalsData(GatewayTx.inlineDatum(thread.datum()),
                Builtins.constrData(0, Builtins.mkNilData()));
    }

    /** The outputs that hold any token of {@code policy}. */
    private static JulcList<TxOut> carriers(JulcList<TxOut> outputs, byte[] policy) {
        if (outputs.isEmpty()) {
            return JulcList.empty();
        }
        TxOut out = outputs.head();
        JulcList<TxOut> rest = carriers(outputs.tail(), policy);
        return ValuesLib.containsPolicy(out.value(), policy) ? rest.prepend(out) : rest;
    }

    /** Lovelace plus exactly one token {@code (policy, name)}, and nothing else. */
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

    private static boolean consumesSeed(JulcList<TxInInfo> inputs) {
        if (inputs.isEmpty()) {
            return false;
        }
        TxInInfo input = inputs.head();
        return (Builtins.equalsByteString((byte[]) (Object) input.outRef().txId(), seedTxId)
                && input.outRef().index().equals(seedIndex))
                || consumesSeed(inputs.tail());
    }

    /** The token pairs of {@code policy} in a value map's pair list; empty when the policy is absent. */
    private static PlutusData policyTokens(PlutusData policies, byte[] policy) {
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
