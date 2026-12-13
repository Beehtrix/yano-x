package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;

import java.util.Objects;

/**
 * Emits outcome records during a deterministic transition (ADR-059 §7 framework addition 15), reached through
 * {@link AppBlockExecutionContext#outcomes()}.
 *
 * <p>An outcome is a fact about the block's result that clients need to prove later, such as a payment receipt,
 * but that need not stay in state. The framework commits each block's records under one {@code ~ox/root/<height>}
 * leaf and keeps the bodies in a side store, so a record costs no state growth beyond that one leaf per block.
 * Machines that emit nothing are unaffected: no leaf, no side-store row, no change to their roots.</p>
 *
 * <p>Emit a record only once the writes it reports are final within the block, never from inside a staged buffer
 * that may still be dropped. Emission is consensus data: it must be a pure function of the block and committed
 * state, like every write in {@code apply}. The source of each record is fixed by the framework (the machine id, or
 * the component id inside a composite), so a record cannot claim another source.</p>
 */
@FunctionalInterface
public interface AppOutcomeEmitter {

    /**
     * Emits one record. Its ordinal is its emission order in the block.
     *
     * @param lookupKey the key a client looks the record up by, unique per source (for example an intent id);
     *                  1..{@value OutcomeKeys#MAX_LOOKUP_KEY_BYTES} bytes. When a source emits a key twice, the
     *                  lookup index keeps the first record.
     * @param body      the record body, at most {@value OutcomeKeys#MAX_BODY_BYTES} bytes
     * @throws IllegalArgumentException for a key or body out of bounds, or past
     *                                  {@value OutcomeKeys#MAX_OUTCOMES_PER_BLOCK} records in one block; the
     *                                  block's application fails deterministically
     */
    void emit(byte[] lookupKey, byte[] body);

    /** An emitter that refuses every record with {@code reason}, for contexts built outside the runtime. */
    static AppOutcomeEmitter unavailable(String reason) {
        Objects.requireNonNull(reason, "reason");
        return (lookupKey, body) -> {
            throw new IllegalStateException(reason);
        };
    }
}
