package org.yanoproject.x.proofs.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.ScriptContext;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.Param;
import org.julclang.stdlib.annotation.SpendingValidator;

/**
 * Reference validator for a historical state proof (ADR-071 D11, Q-A) under a v1 or v2 anchor datum: the value of
 * {@code expectedStateKey}, fixed as a script parameter, at the height the claim names, proven through
 * {@code entry(H+1)} under the anchored root.
 */
@SpendingValidator
public final class HistoricalStateAnchorValidator {
    @Param static byte[] anchorThreadPolicyId;
    @Param static byte[] anchorThreadAssetName;
    @Param static byte[] anchorScriptHash;
    @Param static byte[] expectedChainGenesisId;
    @Param static byte[] expectedApplicationId;
    @Param static byte[] expectedCommitmentProfileId;
    @Param static byte[] expectedFormatFingerprint;
    @Param static byte[] expectedStateKey;

    private HistoricalStateAnchorValidator() {
    }

    @Entrypoint
    public static boolean validate(PlutusData datum,
                                   HistoricalStateOnChainVerifier.Claim claim,
                                   ScriptContext context) {
        var anchor = MpfAnchorLib.acceptedAnchorState(context, anchorThreadPolicyId,
                anchorThreadAssetName, anchorScriptHash, expectedChainGenesisId,
                expectedApplicationId, expectedCommitmentProfileId, expectedFormatFingerprint);
        return anchor.isPresent()
                && Builtins.equalsByteString(claim.stateProof().key(), expectedStateKey)
                && HistoricalStateOnChainVerifier.verifyInclusionAtRoot(claim, anchor.get().stateRoot());
    }
}
