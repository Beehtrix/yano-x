package org.yanoproject.x.walletauth;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-067 D4, D13: a computation that runs its signature checks inside {@link VerifierFailures#reportingTo} is told,
 * on its own thread, each time a verifier exception is absorbed as a rejection, and never for a verdict the verifier
 * returned.
 */
class VerifierFailuresTest {
    final byte[] seed = new byte[32];
    final byte[] message = {4, 5, 6};
    final byte[] key;
    final byte[] signature;

    VerifierFailuresTest() {
        seed[0] = 9;
        key = KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        signature = WalletEd25519.sign(message, seed);
    }

    @Test
    void anAbsorbedVerifierExceptionIsReportedOnTheBindingThreadOnly() throws Exception {
        AtomicInteger reported = new AtomicInteger();
        AtomicBoolean otherThreadVerdict = new AtomicBoolean(true);
        boolean verdict = WalletEd25519.withVerifierUncached((s, m, k) -> {
            throw new IllegalStateException("verifier unavailable");
        }, () -> VerifierFailures.reportingTo(reported::incrementAndGet, () -> {
            boolean first = WalletEd25519.verify(signature, message, key);
            Thread other = new Thread(() -> otherThreadVerdict.set(WalletEd25519.verify(new byte[64], message, key)));
            other.start();
            try {
                other.join();
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return first;
        }));
        assertThat(verdict).as("absorbed as a rejection, as before").isFalse();
        assertThat(reported.get()).isEqualTo(1);
        assertThat(otherThreadVerdict.get()).isFalse();
    }

    @Test
    void aReturnedVerdictIsNeverReported() {
        AtomicInteger reported = new AtomicInteger();
        boolean[] verdicts = VerifierFailures.reportingTo(reported::incrementAndGet, () -> {
            byte[] bad = signature.clone();
            bad[0] ^= 1;
            return new boolean[] {WalletEd25519.verify(signature, message, key),
                    WalletEd25519.verify(bad, message, key)};
        });
        assertThat(verdicts).containsExactly(true, false);
        assertThat(reported.get()).isZero();
        // Outside the scope an absorbed exception is not reported anywhere.
        assertThat(WalletEd25519.<Boolean>withVerifierUncached((s, m, k) -> {
            throw new IllegalStateException("verifier unavailable");
        }, () -> WalletEd25519.verify(signature, message, key))).isFalse();
        assertThat(reported.get()).isZero();
    }
}
