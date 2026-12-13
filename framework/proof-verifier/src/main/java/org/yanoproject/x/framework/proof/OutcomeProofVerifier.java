package org.yanoproject.x.framework.proof;

import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Verifies an {@link OutcomeProof} against what the caller expects and a state root it trusts (ADR-059 D14, §7
 * framework addition 15, R6; ADR-071 D2).
 *
 * <p>It checks, in order:</p>
 * <ol>
 *   <li>the record decodes canonically and its {@code source} and {@code lookup-key} equal the expected ones (and,
 *       when the caller names them, the expected height and ordinal of a saved receipt);</li>
 *   <li>{@code ordinal < count}, and the Merkle path has exactly the shape of that ordinal and count;</li>
 *   <li>the folded root and the count equal the {@code outcomesRoot} and {@code outcomeCount} of the block entry
 *       value;</li>
 *   <li>the state proof of the entry under the trusted root verifies at {@code entryKey(record height)}, a key this
 *       verifier derives from the record's height and never takes from the proof (ADR-071 I11).</li>
 * </ol>
 * <p>Checking the trusted root itself against the L1 anchor datum (or pinning it) is the caller's step. A
 * successful result carries the verified record: show the outcome from its body, never from unverified view
 * fields.</p>
 */
public final class OutcomeProofVerifier {

    private OutcomeProofVerifier() {
    }

    /** What the caller expects the proof to bind. */
    public record Expected(String source, byte[] lookupKey, OptionalLong height, OptionalInt ordinal) {
        public Expected {
            Objects.requireNonNull(source, "source");
            lookupKey = Objects.requireNonNull(lookupKey, "lookupKey").clone();
            Objects.requireNonNull(height, "height");
            Objects.requireNonNull(ordinal, "ordinal");
        }

        /** A lookup by source and key alone. */
        public static Expected of(String source, byte[] lookupKey) {
            return new Expected(source, lookupKey, OptionalLong.empty(), OptionalInt.empty());
        }

        /** A saved receipt: also binds the record's height and ordinal. */
        public static Expected at(String source, byte[] lookupKey, long height, int ordinal) {
            return new Expected(source, lookupKey, OptionalLong.of(height), OptionalInt.of(ordinal));
        }

        @Override
        public byte[] lookupKey() {
            return lookupKey.clone();
        }
    }

    /**
     * The outcome of a verification.
     *
     * @param record the verified record, present only when the proof verified
     * @param reason why it failed; empty when it verified
     */
    public record Result(Optional<OutcomeRecordV1> record, String reason) {
        public Result {
            Objects.requireNonNull(record, "record");
            Objects.requireNonNull(reason, "reason");
        }

        public boolean valid() {
            return record.isPresent();
        }

        static Result ok(OutcomeRecordV1 record) {
            return new Result(Optional.of(record), "");
        }

        static Result fail(String reason) {
            return new Result(Optional.empty(), reason);
        }
    }

    /**
     * Verifies {@code proof} for a record of {@code expected.source()} and {@code expected.lookupKey()} under
     * {@code trustedRoot}, a state root of the chain's commitment profile {@code stateProfile} (for example
     * {@link AppChainProofVerifier#MPF_BLAKE2B256_V1}). Never throws for malformed input.
     */
    public static Result verifyFor(OutcomeProof proof, Expected expected, byte[] trustedRoot, String stateProfile) {
        if (proof == null || expected == null || trustedRoot == null || trustedRoot.length != 32
                || stateProfile == null) {
            return Result.fail("missing proof, expectation, trusted root or profile");
        }
        OutcomeRecordV1 record;
        FinalizedBlockMessageRootIndex.BlockRecord entry;
        try {
            record = OutcomeRecordV1.decode(proof.record());
            entry = FinalizedBlockMessageRootIndex.decode(proof.entryValue());
        } catch (RuntimeException malformed) {
            return Result.fail("malformed record or block entry: " + malformed.getMessage());
        }
        if (!record.source().equals(expected.source())) {
            return Result.fail("record source differs from the expected source");
        }
        if (!Arrays.equals(record.lookupKey(), expected.lookupKey())) {
            return Result.fail("record lookup key differs from the expected key");
        }
        if (expected.height().isPresent() && expected.height().getAsLong() != record.height()) {
            return Result.fail("record height differs from the expected height");
        }
        if (expected.ordinal().isPresent() && expected.ordinal().getAsInt() != record.ordinal()) {
            return Result.fail("record ordinal differs from the expected ordinal");
        }
        if (proof.stateHeight() < record.height()) {
            return Result.fail("state root precedes the record's block");
        }
        if (proof.count() != entry.outcomeCount() || record.ordinal() >= entry.outcomeCount()) {
            return Result.fail("ordinal or count does not match the block entry");
        }
        if (!OutcomeKeys.verifyOutcomeProof(record.hash(), record.ordinal(), entry.outcomeCount(),
                proof.merklePath(), entry.outcomesRoot())) {
            return Result.fail("Merkle path does not fold to the block entry's outcome root");
        }
        if (!Arrays.equals(proof.stateRoot(), trustedRoot)) {
            return Result.fail("proof is for a different state root than the trusted one");
        }
        if (!AppChainProofVerifier.verify(stateProfile, AppChainProofVerifier.Presence.PRESENT, trustedRoot,
                FinalizedBlockMessageRootIndex.blockKey(record.height()), proof.entryValue(),
                proof.stateProofWire())) {
            return Result.fail("state proof of the block entry does not verify");
        }
        return Result.ok(record);
    }
}
