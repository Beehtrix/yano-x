package org.yanoproject.x.framework.api.appchain.outcomes;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One block's outcome records, in emission order. The framework creates one per block and attaches it to the
 * block's execution context; machines only see source-bound {@link AppOutcomeEmitter}s. A test harness may create
 * one to capture what a machine emits. Not thread-safe: block application is single-threaded.
 */
public final class OutcomeBuffer {
    private final long height;
    private final List<OutcomeRecordV1> records = new ArrayList<>();

    /** A buffer for the block at {@code height}. */
    public OutcomeBuffer(long height) {
        if (height < 1) {
            throw new IllegalArgumentException("outcome heights start at 1");
        }
        this.height = height;
    }

    /** The block height. */
    public long height() {
        return height;
    }

    /** An emitter whose records carry {@code source}. */
    public AppOutcomeEmitter emitter(String source) {
        String checked = OutcomeRecordV1.requireSource(source);
        return (lookupKey, body) -> append(checked, lookupKey, body);
    }

    /** The records emitted so far, in ordinal order. */
    public List<OutcomeRecordV1> records() {
        return List.copyOf(records);
    }

    /** How many records were emitted. */
    public int size() {
        return records.size();
    }

    private void append(String source, byte[] lookupKey, byte[] body) {
        Objects.requireNonNull(body, "body");
        if (records.size() >= OutcomeKeys.MAX_OUTCOMES_PER_BLOCK) {
            throw new IllegalArgumentException("more than " + OutcomeKeys.MAX_OUTCOMES_PER_BLOCK
                    + " outcome records at height " + height);
        }
        records.add(new OutcomeRecordV1(height, records.size(), source, lookupKey, body));
    }
}
