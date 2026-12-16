package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 T13 (H9), serial against parallel: the ADR-067 parity corpus (conflicting transfers, barriers, refused runs)
 * applied with the executor off, on and in shadow mode records the same write-record digest at every height. The
 * corpus is applied through {@link FxBlockApplier} into stores whose capture the test turns on; the write sets come from
 * the same candidates the engine commits.
 */
@Timeout(300)
class StateHistoryDeterminismTest {

    @Test
    void serialAndParallelExecutionRecordTheSameDigests(@TempDir Path directory) {
        List<AppBlock> corpus = ParallelReplayParityTest.corpus(new Random(0x0760_0013L));
        Map<String, Object[]> runs = Map.of(
                "off", new Object[]{0, ParallelExecutionMode.OFF},
                "threads-only", new Object[]{8, ParallelExecutionMode.OFF},
                "on", new Object[]{8, ParallelExecutionMode.ON},
                "shadow", new Object[]{4, ParallelExecutionMode.SHADOW});
        List<String> baseline = null;
        for (String name : List.of("off", "threads-only", "on", "shadow")) {
            Object[] run = runs.get(name);
            List<String> digests = apply(directory.resolve(name), corpus, (Integer) run[0],
                    (ParallelExecutionMode) run[1]);
            assertThat(digests).hasSize(corpus.size());
            if (baseline == null) {
                baseline = digests;
            } else {
                assertThat(digests).as(name + " digests per height").isEqualTo(baseline);
            }
        }
    }

    private static List<String> apply(Path directory, List<AppBlock> corpus, int threads, ParallelExecutionMode mode) {
        List<String> digests = new ArrayList<>();
        ParallelReferenceMachine machine = new ParallelReferenceMachine();
        FxKernel kernel = new FxKernel(EffectsSettings.fromSettings(Map.of()));
        try (ParallelExecution pool = threads == 0 ? ParallelExecution.SERIAL : new ParallelExecution(threads);
             AppLedgerStore store = new AppLedgerStore(directory.toString(), LoggerFactory.getLogger("determinism"))) {
            store.useParallelExecution(pool);
            store.enableStateHistoryForTesting(StateHistorySettings.DEFAULTS, () -> Long.MAX_VALUE,
                    System::currentTimeMillis);
            ParallelBlockExecution executor = ParallelBlockExecution.configured(mode, 8);
            byte[] previous = AppBlock.GENESIS_PREV_HASH;
            for (AppBlock template : corpus) {
                AppBlock block = new AppBlock(template.version(), template.chainId(), template.height(), previous,
                        template.l1Slot(), template.l1BlockHash(), template.timestamp(), template.messagesRoot(),
                        template.stateRoot(), template.messages(), template.proposer(), template.cert());
                FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(store, kernel, machine, block, executor);
                previous = applied.blockHash();
                digests.add(HexUtil.encodeHexString(StateChangeRecordCodec.digest(
                        StateChangeRecordCodec.decode(store.stateChangeRecordParts(block.height())))));
            }
            assertThat(store.stateHistory().orElseThrow().queuedRanges())
                    .containsExactly(new long[]{1, corpus.size()});
        }
        return digests;
    }
}
