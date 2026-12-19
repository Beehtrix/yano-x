package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The deterministic outcome-commitment step of block application (ADR-059 §7 framework addition 15, ADR-071 D2). It
 * runs around {@code machine.apply} on every block, whether effects are enabled or not, as its own step of the
 * system-input pipeline; it shares only the list merkleization ({@link OutcomeKeys}) and the commit-batch staging
 * pattern with effects.
 *
 * <ol>
 *   <li>{@link #begin} attaches the block's {@link OutcomeBuffer} to the execution context, with the machine id as
 *       the records' source.</li>
 *   <li>{@link Block#finish}: after the machine has applied, computes the block's list root and count. It writes no
 *       state: the root and count are fields of the block's entry ({@link BlockEntryKernel}), written next.</li>
 * </ol>
 * Everything is a pure function of the block. The record bodies and the lookup index go to the {@code app_outcomes}
 * column family in the block's commit batch ({@code AppLedgerStore.stageOutcomes}).
 */
final class OutcomeKernel {

    /**
     * What one block's outcome step produced, for its entry and for staging with the block.
     *
     * @param height  the block height
     * @param records the emitted records, in ordinal order
     * @param root    the list root over the records' hashes; 32 zero bytes when the block emitted none
     */
    record Result(long height, List<OutcomeRecordV1> records, byte[] root) {
        Result {
            records = List.copyOf(records);
            root = Objects.requireNonNull(root, "root").clone();
        }

        static Result none(long height) {
            return new Result(height, List.of(), new byte[32]);
        }

        @Override
        public byte[] root() {
            return root.clone();
        }

        int count() {
            return records.size();
        }

        boolean isEmpty() {
            return records.isEmpty();
        }
    }

    /** One block in progress. */
    static final class Block {
        private final AppBlock block;
        private final OutcomeBuffer buffer;
        private final AppBlockExecutionContext context;

        private Block(AppBlock block, OutcomeBuffer buffer, AppBlockExecutionContext context) {
            this.block = block;
            this.buffer = buffer;
            this.context = context;
        }

        /** The execution context with this block's outcome emitter attached. */
        AppBlockExecutionContext context() {
            return context;
        }

        /** The block's records and their list root; call once, after the machine has applied. */
        Result finish() {
            List<OutcomeRecordV1> records = buffer.records();
            if (records.isEmpty()) {
                return Result.none(block.height());
            }
            List<byte[]> hashes = new ArrayList<>(records.size());
            for (OutcomeRecordV1 record : records) {
                hashes.add(record.hash());
            }
            return new Result(block.height(), records, OutcomeKeys.outcomesRoot(hashes));
        }
    }

    /** Starts a block: attaches the block's outcome buffer, with the outer machine's id as the records' source. */
    Block begin(AppStateMachine machine, AppBlockExecutionContext context) {
        AppBlock block = context.block();
        OutcomeBuffer buffer = new OutcomeBuffer(block.height());
        return new Block(block, buffer, context.withOutcomes(buffer, machine.id()));
    }
}
