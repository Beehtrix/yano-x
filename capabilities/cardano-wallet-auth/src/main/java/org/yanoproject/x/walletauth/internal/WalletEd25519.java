package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * The pinned Ed25519 acceptance rule for wallet and session signatures (ADR-059 D13 §1), the same rule as
 * {@code RoleWorkflowEd25519}. One pinned verifier, CCL's {@link BouncyCastleEd25519Verifier}, decides it; it is not
 * read from CCL's global configuration. Under CCL's default configuration its acceptance is the same as the earlier
 * two-verifier profile, which the differential test in this module's tests checks. Every node runs the same rule, so
 * verification is deterministic.
 *
 * <p>The rule is a pure function of the signature, message and key bytes, so a node verifies each signature once: the
 * verdicts the pinned verifier returns are kept in a bounded node-local memory ({@link SignatureVerdicts}) and answer
 * every later check of exactly the same bytes, whether at submission, in the proposer's admission, ahead of a block's
 * ordered rules (WalletSignatureBatch) or in those rules. A verifier exception is no verdict and is never kept.</p>
 */
public final class WalletEd25519 {
    /** The most verdicts the node keeps (each about 120 bytes); a forgotten one is computed again if asked. */
    static final int VERDICT_CAPACITY = 1 << 16;

    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());
    private static final Verifier PINNED = ED25519::verify;
    private static final SignatureVerdicts VERDICTS = new SignatureVerdicts(VERDICT_CAPACITY);
    /** A verifier and a memory (or none) of a test's own, in place of the node's, on the binding thread only. */
    private static final ScopedValue<Verdicts> TEST_SCOPE = ScopedValue.newInstance();
    /** Told, on the binding thread, when {@link #verify} turns a verifier exception into a rejection (ADR-067 D4). */
    private static final ScopedValue<Runnable> ABSORBED_FAILURES = ScopedValue.newInstance();

    /** One check of the rule; an exception is no verdict. */
    @FunctionalInterface
    public interface Verifier {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey);
    }

    /** A test's verifier; {@code memory} null computes every check; only {@code owner} uses it. */
    private record Verdicts(SignatureVerdicts memory, Verifier verifier, Thread owner) {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
            return memory == null ? verifier.verify(signature, message, publicKey)
                    : memory.verify(signature, message, publicKey, verifier);
        }
    }

    private WalletEd25519() {
    }

    /**
     * Whether the rule accepts the signature; a verifier exception counts as a rejection, and is reported to the
     * listener {@link #reportingAbsorbedFailures} bound on this thread, if any.
     */
    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        try {
            return verifyOrThrow(signature, message, publicKey);
        } catch (Exception | LinkageError failure) {
            if (ABSORBED_FAILURES.isBound()) {
                ABSORBED_FAILURES.get().run();
            }
            return false;
        }
    }

    /**
     * Runs {@code action} on this thread with {@code listener} told each time {@link #verify} turns a verifier
     * exception into a rejection there. Only this thread reports: no other thread, nor a child thread that inherits
     * the binding through a structured scope, calls {@code listener} (see {@code VerifierFailures}).
     */
    public static <T> T reportingAbsorbedFailures(Runnable listener, Supplier<T> action) {
        Objects.requireNonNull(listener, "listener");
        Thread owner = Thread.currentThread();
        Runnable onOwner = () -> {
            if (Thread.currentThread() == owner) {
                listener.run();
            }
        };
        return ScopedValue.where(ABSORBED_FAILURES, onOwner).call(action::get);
    }

    /**
     * {@link #verify}, except that an exception from the verifier propagates instead of counting as a rejection. A
     * verdict computed for exactly these bytes before is returned without computing it again.
     */
    public static boolean verifyOrThrow(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        // One snapshot of the bytes is both the key and what is verified, so a verdict is only ever kept under the
        // bytes it was computed on, whatever the caller does with its arrays.
        byte[] signatureCopy = signature.clone();
        byte[] messageCopy = message.clone();
        byte[] keyCopy = publicKey.clone();
        if (TEST_SCOPE.isBound() && TEST_SCOPE.get().owner() == Thread.currentThread()) {
            // A scope's binding is inherited by structured child threads; only the binding thread uses it.
            return TEST_SCOPE.get().verify(signatureCopy, messageCopy, keyCopy);
        }
        return VERDICTS.verify(signatureCopy, messageCopy, keyCopy, PINNED);
    }

    /** How many verdicts the pinned verifier has computed for the node's memory; for tests and diagnostics. */
    public static long computedVerdicts() {
        return VERDICTS.computed();
    }

    /**
     * Runs {@code action} on this thread with each check computed by {@code verifier} and kept in a fresh memory of
     * its own, instead of the node's. This seam exists for tests only; every other thread, a child thread that
     * inherits the binding included, keeps using the node's.
     */
    public static <T> T withVerifier(Verifier verifier, Supplier<T> action) {
        return within(new Verdicts(new SignatureVerdicts(VERDICT_CAPACITY), verifier, Thread.currentThread()), action);
    }

    /**
     * {@link #withVerifier}, with no memory at all: {@code verifier} computes every check on this thread. A baseline
     * for tests that compare an outcome with the memory against one without it.
     */
    public static <T> T withVerifierUncached(Verifier verifier, Supplier<T> action) {
        return within(new Verdicts(null, verifier, Thread.currentThread()), action);
    }

    private static <T> T within(Verdicts verdicts, Supplier<T> action) {
        return ScopedValue.where(TEST_SCOPE, verdicts).call(action::get);
    }

    /**
     * {@link #verifyOrThrow} by the pinned verifier alone, never answered from or kept in the node's memory. For tests
     * and benchmarks; production code calls {@link #verify} or {@link #verifyOrThrow}.
     */
    public static boolean verifyUncached(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        return PINNED.verify(signature.clone(), message.clone(), publicKey.clone());
    }

    public static byte[] sign(byte[] message, byte[] privateSeed) {
        if (message == null || privateSeed == null || privateSeed.length != 32) {
            throw new IllegalArgumentException("a 32-byte seed and a message are required");
        }
        return ED25519.sign(message.clone(), privateSeed.clone());
    }
}
