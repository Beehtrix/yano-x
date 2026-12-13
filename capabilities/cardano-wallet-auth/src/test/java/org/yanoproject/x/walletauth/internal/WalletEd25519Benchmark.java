package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.yanoproject.x.ed25519.differential.Ed25519DualProfile;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * A timed loop of one session-signature verification (a 300-byte envelope): the dual profile ADR-059 D13 §1 first
 * built (SunEC and CCL) against {@link WalletEd25519#verifyUncached}, the pinned verifier without the node's memory of
 * verdicts. Not a test; run its {@code main} with the test runtime class path and an iteration count. Rounds alternate
 * the two so that load on the machine falls on both.
 */
public final class WalletEd25519Benchmark {
    private WalletEd25519Benchmark() {
    }

    public static void main(String[] arguments) {
        int iterations = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 20_000;
        int rounds = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 5;
        byte[] seed = HexFormat.of().parseHex("2a".repeat(32));
        byte[] key = KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        byte[] message = "e".repeat(300).getBytes(StandardCharsets.US_ASCII);
        byte[] signature = WalletEd25519.sign(message, seed);
        for (int warm = 0; warm < 2; warm++) {
            time(iterations / 2, () -> Ed25519DualProfile.verify(signature, message, key));
            time(iterations / 2, () -> WalletEd25519.verifyUncached(signature, message, key));
        }
        for (int round = 1; round <= rounds; round++) {
            double dual = time(iterations, () -> Ed25519DualProfile.verify(signature, message, key));
            double pinned = time(iterations, () -> WalletEd25519.verifyUncached(signature, message, key));
            System.out.printf("round %d: dual profile %.1f us/verify, pinned CCL %.1f us/verify (%.1fx)%n",
                    round, dual, pinned, dual / pinned);
        }
    }

    private interface Check {
        boolean verify();
    }

    private static double time(int iterations, Check check) {
        long started = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            if (!check.verify()) throw new IllegalStateException("an honest signature did not verify");
        }
        return (System.nanoTime() - started) / 1_000.0 / iterations;
    }
}
