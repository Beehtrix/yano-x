package org.yanoproject.x.walletauth;

import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.util.ArrayList;
import java.util.List;

/**
 * A block's wallet and session signatures, verified in parallel ahead of the ordered per-message rules, which still
 * decide in order. A signature here is only checked, never accepted: the ordered rules call
 * {@link CoseSign1Verifier#verify} and {@link WalletAuthorizer#authorizeSession} as before, and when one of those
 * verifies exactly the bytes checked here, it reads the verdict the node kept instead of computing it again
 * ({@link WalletEd25519}). The rule is a pure function of the bytes, so every outcome, and so the block's result, is
 * the same as checking one by one, whatever order the parallel checks finish in. A signature queued with other bytes
 * than the ordered rules end up verifying (a grant replaced earlier in the block, say) is simply verified again there,
 * and so is one whose check ahead threw: an exception is not a verdict, so it is never kept.
 */
public final class WalletSignatureBatch {
    /** Below this many signatures they are checked by the ordered rules alone. */
    public static final int PARALLEL_THRESHOLD = 64;

    /** The check run ahead; it may throw, and then the signature is left to the ordered rules. */
    @FunctionalInterface
    interface Verifier {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey);
    }

    private record Check(byte[] signature, byte[] message, byte[] publicKey) {
    }

    private final List<Check> checks = new ArrayList<>();
    private final Verifier verifier;

    public WalletSignatureBatch() {
        this(WalletEd25519::verifyOrThrow);
    }

    /** With another check run ahead, for tests that make it fail. */
    WalletSignatureBatch(Verifier verifier) {
        this.verifier = verifier;
    }

    /** Queues the signature of a CIP-30 {@code signData} result; one that fails any other check is left out. */
    public void addCose(byte[] coseSign1, byte[] coseKey) {
        try {
            CoseSign1Verifier.Parsed parsed = CoseSign1Verifier.parse(coseSign1, coseKey);
            checks.add(new Check(parsed.signature(), parsed.toVerify(), parsed.publicKey()));
        } catch (RuntimeException malformed) {
            // The ordered rules refuse it the same way.
        }
    }

    /**
     * Queues a session signature over an intent envelope under the grant's session key. The arrays are not copied:
     * the check ahead verifies a snapshot of whatever they hold then, and the ordered rules decide the outcome.
     */
    public void addSession(byte[] envelope, byte[] signature, byte[] sessionKey) {
        if (envelope == null || signature == null || sessionKey == null) return;
        checks.add(new Check(signature, envelope, sessionKey));
    }

    public int size() {
        return checks.size();
    }

    /**
     * Verifies every queued signature, in parallel from {@link #PARALLEL_THRESHOLD} on, then runs {@code ordered} on
     * this thread, where each verdict computed ahead is read instead of computed again.
     */
    public void verifyThenRun(Runnable ordered) {
        if (checks.size() >= PARALLEL_THRESHOLD) {
            checks.parallelStream().forEach(check -> {
                try {
                    verifier.verify(check.signature(), check.message(), check.publicKey());
                } catch (Exception | LinkageError failure) {
                    // A verifier exception is no verdict and is not kept: the ordered rules verify this signature.
                }
            });
        }
        ordered.run();
    }
}
