package org.yanoproject.x.ed25519.differential;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;

import java.security.KeyFactory;
import java.security.Provider;
import java.security.Security;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/**
 * The reference for the differential test: the Ed25519 acceptance rule of ADR-059 D13 §1 as first built, kept here
 * only as a test oracle. A signature is accepted only if the JDK's SunEC verifier and CCL's verifier both accept it.
 * This is literally the code {@code WalletEd25519} and {@code RoleWorkflowEd25519} ran before the SunEC pass was
 * dropped: {@code new EdDSASigningProvider()}, which verifies with CCL's global {@code CryptoConfiguration} verifier.
 * The comparison therefore holds under CCL's default configuration (its {@code BouncyCastleEd25519Verifier}), which
 * no production code here changes; production now pins that verifier.
 */
public final class Ed25519DualProfile {
    private static final byte[] X509_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };
    private static final SigningProvider CCL = new EdDSASigningProvider();
    private static final Provider SUN_EC = sunEc();

    private Ed25519DualProfile() {
    }

    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        try {
            byte[] encodedKey = new byte[X509_PREFIX.length + publicKey.length];
            System.arraycopy(X509_PREFIX, 0, encodedKey, 0, X509_PREFIX.length);
            System.arraycopy(publicKey, 0, encodedKey, X509_PREFIX.length, publicKey.length);
            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519", SUN_EC);
            Signature strict = Signature.getInstance("Ed25519", SUN_EC);
            strict.initVerify(keyFactory.generatePublic(new X509EncodedKeySpec(encodedKey)));
            strict.update(message);
            return strict.verify(signature)
                    && CCL.verify(signature.clone(), message.clone(), publicKey.clone());
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    /** The JDK verifier alone, to report how often each side of the conjunction decides. */
    public static boolean sunEcAlone(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        try {
            byte[] encodedKey = new byte[X509_PREFIX.length + publicKey.length];
            System.arraycopy(X509_PREFIX, 0, encodedKey, 0, X509_PREFIX.length);
            System.arraycopy(publicKey, 0, encodedKey, X509_PREFIX.length, publicKey.length);
            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519", SUN_EC);
            Signature strict = Signature.getInstance("Ed25519", SUN_EC);
            strict.initVerify(keyFactory.generatePublic(new X509EncodedKeySpec(encodedKey)));
            strict.update(message);
            return strict.verify(signature);
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    private static Provider sunEc() {
        Provider provider = Security.getProvider("SunEC");
        if (provider == null) throw new IllegalStateException("the SunEC reference is unavailable");
        return provider;
    }
}
