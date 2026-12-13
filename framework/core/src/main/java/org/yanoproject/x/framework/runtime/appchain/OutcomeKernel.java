package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRootV1;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The deterministic outcome-commitment step of block application (ADR-059 §7 framework addition 15). It runs around
 * {@code machine.apply} on every block, whether effects are enabled or not, as its own step of the system-input
 * pipeline; it shares only the list merkleization ({@link OutcomeKeys}) and the commit-batch staging pattern with
 * effects.
 *
 * <ol>
 *   <li>{@link #retention} reads the outer machine's {@code outcomeRetentionMs} from the parent state before any of
 *       the block's writes; {@link #begin}, when it is
 *       finite, prunes at most {@value OutcomeKeys#MAX_PRUNED_PER_BLOCK} expired root leaves from the head of the
 *       expiry queue; then attaches the block's {@link OutcomeBuffer} to the execution context, with the machine id
 *       as the records' source.</li>
 *   <li>{@link Block#finish}: after the machine has applied, writes {@code ~ox/root/<height>} only when the block
 *       emitted records, and appends the height to the expiry queue only when the retention is finite.</li>
 * </ol>
 * Everything is a pure function of the block and committed state. The record bodies and the lookup index go to the
 * {@code app_outcomes} column family in the block's commit batch ({@code AppLedgerStore.stageOutcomes}).
 */
final class OutcomeKernel {

    /**
     * What one block's outcome step produced, for staging with the block.
     *
     * @param height        the block height
     * @param records       the emitted records, in ordinal order
     * @param root          the block's leaf value, or null when it emitted nothing
     * @param prunedHeights the heights whose leaves this block pruned, in queue order
     */
    record Result(long height, List<OutcomeRecordV1> records, OutcomeRootV1 root, List<Long> prunedHeights) {
        Result {
            records = List.copyOf(records);
            prunedHeights = List.copyOf(prunedHeights);
        }

        static Result none(long height) {
            return new Result(height, List.of(), null, List.of());
        }

        boolean isEmpty() {
            return records.isEmpty() && prunedHeights.isEmpty();
        }
    }

    /** One block in progress. */
    static final class Block {
        private final AppBlock block;
        private final OutcomeBuffer buffer;
        private final AppBlockExecutionContext context;
        private final boolean finite;
        private final List<Long> pruned;

        private Block(AppBlock block, OutcomeBuffer buffer, AppBlockExecutionContext context, boolean finite,
                      List<Long> pruned) {
            this.block = block;
            this.buffer = buffer;
            this.context = context;
            this.finite = finite;
            this.pruned = pruned;
        }

        /** The execution context with this block's outcome emitter attached. */
        AppBlockExecutionContext context() {
            return context;
        }

        /** Commits the block's records into state; call once, after the machine has applied. */
        Result finish(AppStateWriter state) {
            List<OutcomeRecordV1> records = buffer.records();
            if (records.isEmpty()) {
                return new Result(block.height(), List.of(), null, pruned);
            }
            List<byte[]> hashes = new ArrayList<>(records.size());
            for (OutcomeRecordV1 record : records) {
                hashes.add(record.hash());
            }
            OutcomeRootV1 root = new OutcomeRootV1(OutcomeKeys.outcomesRoot(hashes), records.size(),
                    Math.max(0, block.timestamp()));
            state.put(OutcomeKeys.rootKey(block.height()), root.encode());
            if (finite) {
                long[] meta = queueMeta(state);
                state.put(OutcomeKeys.queueKey(meta[1]), encodeUint(block.height()));
                state.put(OutcomeKeys.queueMetaKey(), encodeQueueMeta(meta[0], meta[1] + 1));
            }
            return new Result(block.height(), records, root, pruned);
        }
    }

    /**
     * The outer machine's declared retention, read before any write of the block through a read-only view of the
     * parent state, so the machine can neither write nor see this block's framework writes.
     */
    OptionalLong retention(AppStateMachine machine, AppStateReader parent) {
        AppStateReader view = readOnly(parent);
        OptionalLong declared = Objects.requireNonNull(machine.outcomeRetentionMs(view),
                "AppStateMachine.outcomeRetentionMs returned null");
        if (declared.isPresent() && declared.getAsLong() <= 0) {
            throw new IllegalStateException("outcome retention must be positive, got " + declared.getAsLong());
        }
        return declared;
    }

    /**
     * Starts a block: prunes expired leaves (when {@code declared} is finite) and attaches the block's outcome
     * buffer. Writes made here bypass the reserved-prefix guard, which refuses {@code ~ox/} to the machine.
     */
    Block begin(AppStateMachine machine, AppBlockExecutionContext context, AppStateWriter state,
                OptionalLong declared) {
        AppBlock block = context.block();
        boolean finite = declared.isPresent() && declared.getAsLong() != OutcomeKeys.FOREVER;
        List<Long> pruned = finite ? prune(state, declared.getAsLong(), block.timestamp()) : List.of();
        OutcomeBuffer buffer = new OutcomeBuffer(block.height());
        return new Block(block, buffer, context.withOutcomes(buffer, machine.id()), finite, pruned);
    }

    /** A view that only reads, with the root and height fixed when it is made. */
    private static AppStateReader readOnly(AppStateReader state) {
        byte[] root = state.stateRoot();
        long height = state.committedHeight();
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return state.get(key);
            }

            @Override
            public byte[] stateRoot() {
                return root.clone();
            }

            @Override
            public long committedHeight() {
                return height;
            }
        };
    }

    private static List<Long> prune(AppStateWriter state, long retentionMs, long blockTimeMs) {
        long[] meta = queueMeta(state);
        long head = meta[0];
        long tail = meta[1];
        List<Long> pruned = new ArrayList<>();
        while (head < tail && pruned.size() < OutcomeKeys.MAX_PRUNED_PER_BLOCK) {
            long sequence = head;
            byte[] queueKey = OutcomeKeys.queueKey(sequence);
            long height = decodeUint(state.get(queueKey).orElseThrow(() -> new IllegalStateException(
                    "outcome expiry queue misses its entry " + sequence)));
            byte[] rootKey = OutcomeKeys.rootKey(height);
            OutcomeRootV1 leaf = OutcomeRootV1.decode(state.get(rootKey).orElseThrow(() ->
                    new IllegalStateException("outcome expiry queue names height " + height
                            + " without its root leaf")));
            long expiresAt;
            try {
                expiresAt = Math.addExact(leaf.blockTimeMs(), retentionMs);
            } catch (ArithmeticException never) {
                break; // not expired within the representable time
            }
            if (expiresAt > blockTimeMs) {
                break; // block timestamps never decrease, so the queue is in expiry order
            }
            state.delete(rootKey);
            state.delete(queueKey);
            pruned.add(height);
            head++;
        }
        if (!pruned.isEmpty()) {
            state.put(OutcomeKeys.queueMetaKey(), encodeQueueMeta(head, tail));
        }
        return pruned;
    }

    /** {@code [head, tail]} of the expiry queue; {@code [0, 0]} before the first entry. */
    private static long[] queueMeta(AppStateWriter state) {
        return state.get(OutcomeKeys.queueMetaKey()).map(bytes -> {
            CanonicalCborReader reader = CanonicalCborReader.of(bytes);
            reader.expectArray(2);
            long head = reader.readUint();
            long tail = reader.readUint();
            reader.requireEnd();
            if (head > tail) {
                throw new IllegalStateException("outcome expiry queue head passes its tail");
            }
            return new long[]{head, tail};
        }).orElseGet(() -> new long[]{0, 0});
    }

    private static byte[] encodeQueueMeta(long head, long tail) {
        return CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(2).writeUint(head).writeUint(tail));
    }

    private static byte[] encodeUint(long value) {
        return CanonicalCborWriter.encode(writer -> writer.writeUint(value));
    }

    private static long decodeUint(byte[] bytes) {
        CanonicalCborReader reader = CanonicalCborReader.of(bytes);
        long value = reader.readUint();
        reader.requireEnd();
        return value;
    }
}
