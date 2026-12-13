package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.api.Ed25519Verifier;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** The verifier is pinned: reconfiguring CCL's global Ed25519 verifier changes nothing WalletEd25519 accepts. */
class WalletEd25519PinnedVerifierTest {
    private static final byte[] SEED = new byte[32];

    @Test
    void theGlobalCclVerifierDoesNotDecide() {
        byte[] message = "pinned".getBytes(StandardCharsets.US_ASCII);
        byte[] publicKey = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);
        byte[] signature = WalletEd25519.sign(message, SEED);
        byte[] forged = signature.clone();
        forged[0] ^= 1;
        Ed25519Verifier global = CryptoConfiguration.INSTANCE.getEd25519Verifier();
        try {
            CryptoConfiguration.INSTANCE.setEd25519Verifier((sig, msg, key) -> true);
            assertThat(WalletEd25519.verify(forged, message, publicKey)).isFalse();
            CryptoConfiguration.INSTANCE.setEd25519Verifier((sig, msg, key) -> false);
            assertThat(WalletEd25519.verify(signature, message, publicKey)).isTrue();
            assertThat(WalletEd25519.verifyUncached(forged, message, publicKey)).isFalse();
            CryptoConfiguration.INSTANCE.setEd25519Verifier((sig, msg, key) -> true);
            assertThat(WalletEd25519.verifyUncached(forged, message, publicKey)).isFalse();
        } finally {
            CryptoConfiguration.INSTANCE.setEd25519Verifier(global);
        }
    }
}
