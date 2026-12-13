package org.yanoproject.x.walletauth;

import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.util.function.Supplier;

/**
 * Where the wallet rules turn a verifier exception into a rejection. {@link CoseSign1Verifier#verify} and
 * {@link WalletAuthorizer#authorizeSession} treat an exception from the Ed25519 verifier as a signature that does not
 * verify, and the caller sees only an unauthenticated intent. A computation that must not keep such an outcome (a
 * speculative execution of ADR-067, which the runtime may only use when it equals the in-order result, D4) runs its
 * authorization inside {@link #reportingTo}, and is told on its own thread each time that happens.
 */
public final class VerifierFailures {
    private VerifierFailures() {
    }

    /**
     * Runs {@code action} on this thread; {@code onAbsorbedFailure} runs, on this thread, each time a wallet or session
     * signature check within it absorbs a verifier exception as a rejection. Checks on other threads are not reported.
     */
    public static <T> T reportingTo(Runnable onAbsorbedFailure, Supplier<T> action) {
        return WalletEd25519.reportingAbsorbedFailures(onAbsorbedFailure, action);
    }
}
