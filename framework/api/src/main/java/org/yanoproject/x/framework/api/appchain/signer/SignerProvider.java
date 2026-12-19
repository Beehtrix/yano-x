package org.yanoproject.x.framework.api.appchain.signer;

/**
 * Sign-only signing identity for an app-chain member (ADR app-layer/006 E4.3).
 * Abstracts where the private key lives so a KMS/HSM/Vault plugin can hold it
 * instead of a raw seed in config — the node never sees or exports the key.
 * <p>
 * The default is the in-config Ed25519 seed. Custom providers are supplied via
 * {@link SignerProviderFactory} (ServiceLoader), selected by a scheme prefix in
 * {@code yano.app-chain.signing-key} (e.g. {@code kms:...}, {@code vault:...}).
 */
public interface SignerProvider {

    /**
     * Ed25519 signature over {@code message} (envelope auth scheme 0).
     * <p>
     * The runtime calls this while holding its own-sequence lock (ADR 008.1.1), which orders this node's
     * submissions, governance commands and consensus broadcasts. Keep it local and fast: a remote or KMS
     * round trip here serializes all of them behind the slowest signature.
     */
    byte[] sign(byte[] message);

    /** The 32-byte Ed25519 public key — this member's identity. */
    byte[] publicKey();

    /** The public key as lower-case hex. */
    default String publicKeyHex() {
        return com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(publicKey());
    }
}
