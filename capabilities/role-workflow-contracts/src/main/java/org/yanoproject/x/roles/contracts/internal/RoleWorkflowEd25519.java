package org.yanoproject.x.roles.contracts.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;
import org.yanoproject.x.roles.contracts.RoleWorkflowException;
import org.yanoproject.x.roles.contracts.RoleWorkflowResultCode;

/**
 * Pinned, strict and total Ed25519 profile for the frozen role-workflow v1 contract, the same rule
 * as {@code WalletEd25519} (ADR-059 D13 §1). One pinned verifier, CCL's
 * {@link BouncyCastleEd25519Verifier}, decides it; it is not read from CCL's global configuration.
 * Under CCL's default configuration its acceptance is the same as the earlier two-verifier
 * profile, which the differential test in this module's tests checks.
 */
public final class RoleWorkflowEd25519 {
    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());

    private RoleWorkflowEd25519() {
    }

    public static byte[] sign(byte[] message, byte[] privateSeed) {
        if (message == null || privateSeed == null || privateSeed.length != 32) {
            throw new RoleWorkflowException(RoleWorkflowResultCode.INVALID_SIGNATURE);
        }
        try {
            return ED25519.sign(message.clone(), privateSeed.clone());
        } catch (RuntimeException failure) {
            throw new RoleWorkflowException(RoleWorkflowResultCode.INVALID_SIGNATURE);
        }
    }

    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        try {
            return ED25519.verify(signature.clone(), message.clone(), publicKey.clone());
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }
}
