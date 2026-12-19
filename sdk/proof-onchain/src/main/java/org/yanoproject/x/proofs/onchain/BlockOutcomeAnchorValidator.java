package org.yanoproject.x.proofs.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.ScriptContext;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.Param;
import org.julclang.stdlib.annotation.SpendingValidator;

/**
 * Reference validator for an outcome proof (ADR-071 D11) under a v1 or v2 anchor datum: the outcome of
 * {@code expectedLookupKey} from {@code expectedSource}, both fixed as script parameters.
 */
@SpendingValidator
public final class BlockOutcomeAnchorValidator {
    @Param static byte[] anchorThreadPolicyId;
    @Param static byte[] anchorThreadAssetName;
    @Param static byte[] anchorScriptHash;
    @Param static byte[] expectedChainGenesisId;
    @Param static byte[] expectedApplicationId;
    @Param static byte[] expectedCommitmentProfileId;
    @Param static byte[] expectedFormatFingerprint;
    @Param static byte[] expectedSource;
    @Param static byte[] expectedLookupKey;

    private BlockOutcomeAnchorValidator() {
    }

    @Entrypoint
    public static boolean validate(PlutusData datum,
                                   BlockOutcomeOnChainVerifier.Claim claim,
                                   ScriptContext context) {
        var anchor = MpfAnchorLib.acceptedAnchorState(context, anchorThreadPolicyId,
                anchorThreadAssetName, anchorScriptHash, expectedChainGenesisId,
                expectedApplicationId, expectedCommitmentProfileId, expectedFormatFingerprint);
        return anchor.isPresent()
                && BlockOutcomeOnChainVerifier.verifyAtRoot(claim, anchor.get().stateRoot(), expectedSource,
                expectedLookupKey);
    }
}
