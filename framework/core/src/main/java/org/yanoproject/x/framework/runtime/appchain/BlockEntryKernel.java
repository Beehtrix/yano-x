package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.util.Objects;

/**
 * Writes the block's permanent entry (ADR-071 D1–D3) as the last framework step of every block, on both block
 * pipelines ({@link SystemInputKernel} and the effects-only pipeline of {@link FxBlockApplier}), after the outcome
 * step: {@code entryKey(H) → [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs,
 * parentStateRoot]}.
 *
 * <p>The key lies under the reserved {@code ~yano/} prefix, which the application state writer refuses, so this is
 * the only writer; it goes through the framework writer, past that guard. An entry is written once and never changed
 * or deleted: a key that is already present fails the block.</p>
 */
final class BlockEntryKernel {

    private BlockEntryKernel() {
    }

    /**
     * Writes block {@code block}'s entry.
     *
     * @param block           the block being applied, as its header states it
     * @param outcomes        the block's outcome step result
     * @param parentStateRoot header H−1's state root: the root this block's execution started from (the genesis state
     *                        root for H = 1)
     * @param state           the framework state writer of the block's candidate
     */
    static FinalizedBlockMessageRootIndex.BlockRecord write(AppBlock block, OutcomeKernel.Result outcomes,
                                                            byte[] parentStateRoot, AppStateWriter state) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(outcomes, "outcomes");
        Objects.requireNonNull(state, "state");
        if (outcomes.height() != block.height()) {
            throw new IllegalStateException("outcome step of height " + outcomes.height() + " in block "
                    + block.height());
        }
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(block.height());
        if (state.get(key).isPresent()) {
            throw new IllegalStateException("the entry of block " + block.height() + " already exists");
        }
        FinalizedBlockMessageRootIndex.BlockRecord entry = new FinalizedBlockMessageRootIndex.BlockRecord(
                block.messagesRoot(), block.messages().size(), outcomes.root(), outcomes.count(), block.timestamp(),
                Objects.requireNonNull(parentStateRoot, "parentStateRoot"));
        state.put(key, entry.canonicalBytes());
        return entry;
    }
}
