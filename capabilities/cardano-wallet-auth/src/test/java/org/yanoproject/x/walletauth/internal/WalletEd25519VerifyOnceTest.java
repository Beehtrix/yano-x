package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link WalletEd25519}: each signature verified once per node, with the verdicts of the rule. */
class WalletEd25519VerifyOnceTest {
    final byte[] seed = new byte[32];
    final byte[] message = {1, 2, 3};
    final byte[] key;
    final byte[] signature;

    WalletEd25519VerifyOnceTest() {
        seed[0] = 7;
        key = KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        signature = WalletEd25519.sign(message, seed);
    }

    byte[] bad() {
        byte[] out = signature.clone();
        out[0] ^= 1;
        return out;
    }

    @Test
    void eachSignatureIsVerifiedOnceWithTheRulesVerdict() {
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> verdicts = WalletEd25519.withVerifier((s, m, k) -> {
            calls.incrementAndGet();
            return WalletEd25519.verifyUncached(s, m, k);
        }, () -> List.of(
                WalletEd25519.verify(signature, message, key), WalletEd25519.verify(signature.clone(), message, key),
                WalletEd25519.verify(bad(), message, key), WalletEd25519.verifyOrThrow(bad(), message, key)));
        assertThat(verdicts).containsExactly(true, true, false, false);
        assertThat(calls.get()).isEqualTo(2);
        // The node's memory gives the same answers as the rule.
        assertThat(WalletEd25519.verify(signature, message, key)).isTrue();
        assertThat(WalletEd25519.verify(signature, message, key)).isTrue();
        assertThat(WalletEd25519.verify(bad(), message, key)).isFalse();
        assertThat(WalletEd25519.verifyUncached(signature, message, key)).isTrue();
        assertThat(WalletEd25519.verifyUncached(bad(), message, key)).isFalse();
    }

    @Test
    void anExceptionIsARejectionAndIsNeverKept() {
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> verdicts = WalletEd25519.withVerifier((s, m, k) -> {
            if (calls.getAndIncrement() == 0) throw new IllegalStateException("unavailable");
            return WalletEd25519.verifyUncached(s, m, k);
        }, () -> List.of(WalletEd25519.verify(signature, message, key), WalletEd25519.verify(signature, message, key),
                WalletEd25519.verify(signature, message, key)));
        // The first check threw: refused, and checked again by the next; that verdict is kept.
        assertThat(verdicts).containsExactly(false, true, true);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void verifyOrThrowPropagatesTheVerifiersException() {
        RuntimeException unavailable = new IllegalStateException("unavailable");
        assertThatThrownBy(() -> WalletEd25519.withVerifier((s, m, k) -> {
            throw unavailable;
        }, () -> WalletEd25519.verifyOrThrow(signature, message, key))).isSameAs(unavailable);
    }

    @Test
    void malformedArgumentsAreRefusedWithoutAskingTheVerifier() {
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> verdicts = WalletEd25519.withVerifier((s, m, k) -> {
            calls.incrementAndGet();
            return true;
        }, () -> List.of(WalletEd25519.verify(null, message, key), WalletEd25519.verify(new byte[63], message, key),
                WalletEd25519.verify(signature, null, key), WalletEd25519.verify(signature, message, new byte[31])));
        assertThat(verdicts).containsOnly(false);
        assertThat(calls.get()).isZero();
    }

    @Test
    void aVerdictIsKeptOnlyForTheExactBytesItWasComputedOn() {
        List<String> computed = new ArrayList<>();
        byte[] callerSignature = signature.clone();
        byte[] otherKey = KeyGenUtil.getPublicKeyFromPrivateKey(new byte[32]);
        List<Boolean> verdicts = WalletEd25519.withVerifier((s, m, k) -> {
            computed.add(HexFormat.of().formatHex(s) + ":" + HexFormat.of().formatHex(m) + ":"
                    + HexFormat.of().formatHex(k));
            return WalletEd25519.verifyUncached(s, m, k);
        }, () -> {
            List<Boolean> out = new ArrayList<>();
            out.add(WalletEd25519.verify(callerSignature, message, key));
            out.add(WalletEd25519.verify(signature, new byte[] {1, 2, 4}, key)); // only the message differs
            out.add(WalletEd25519.verify(signature, message, otherKey)); // only the key differs
            callerSignature[0] ^= 1; // the caller changes its array after the verdict was kept
            out.add(WalletEd25519.verify(callerSignature, message, key));
            out.add(WalletEd25519.verify(signature, message, key)); // the original bytes: the kept verdict
            return out;
        });
        assertThat(verdicts).containsExactly(true, false, false, false, true);
        assertThat(computed).hasSize(4).doesNotHaveDuplicates();
    }

    @Test
    void theVerifierSeesASnapshotNotTheCallersArrays() {
        byte[] callerMessage = message.clone();
        boolean verdict = WalletEd25519.withVerifier((s, m, k) -> {
            callerMessage[0] ^= 1; // the caller's array changes while the check runs
            return WalletEd25519.verifyUncached(s, m, k);
        }, () -> WalletEd25519.verify(signature, callerMessage, key));
        assertThat(verdict).isTrue();
    }
}
