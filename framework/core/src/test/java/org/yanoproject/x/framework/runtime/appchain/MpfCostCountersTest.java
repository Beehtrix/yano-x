package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 M0: the MPF cost counters count the work of a flush and of trie reads, and change no root. The expected hash
 * count comes from an independent trie over an in-memory store, counting its own Blake2b-256 calls.
 */
class MpfCostCountersTest {

    @Test
    void aFlushCountsItsKeysAndExactlyTheHashesOfTheSameUpdatesAndKeepsTheRoot(@TempDir Path directory) {
        LongAdder referenceHashes = new LongAdder();
        MpfTrie reference = new MpfTrie(new MapNodeStore(), MpfCostCounters.counting(referenceHashes), null);
        referenceHashes.reset(); // the commitment scheme's construction probe is not an update
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger("cost"))) {
            MpfCostCounters cost = ((MpfAuthenticatedStateBackend) ledger.stateBackend()).cost();
            CandidateState candidate = ledger.stateBackend().beginCandidate(0, new byte[32], 1);
            for (int i = 0; i < 50; i++) {
                candidate.put(bytes("key-" + i), bytes("value-" + i));
                reference.put(bytes("key-" + i), bytes("value-" + i));
            }
            byte[] root = candidate.stateRoot();
            MpfCostCounters.Snapshot after = cost.snapshot();

            assertThat(root).isEqualTo(reference.getRootHash());
            assertThat(after.flushes()).isEqualTo(1);
            assertThat(after.updates()).isEqualTo(50);
            assertThat(after.updateHashes()).isEqualTo(referenceHashes.sum());
            assertThat(after.flushNanos()).isPositive();
            assertThat(after.hashesPerUpdate()).isEqualTo(referenceHashes.sum() / 50.0);

            // A read the block wrote is answered above the trie and is not a trie read; a read of an unwritten key is.
            assertThat(candidate.get(bytes("key-3"))).isPresent();
            assertThat(cost.snapshot().stateReads()).isZero();
            assertThat(candidate.get(bytes("absent"))).isEmpty();
            assertThat(cost.snapshot().stateReads()).isEqualTo(1);
            assertThat(cost.snapshot().stateReadNanos()).isPositive();
            // Nothing pending: a second root read flushes nothing.
            candidate.stateRoot();
            assertThat(cost.snapshot().flushes()).isEqualTo(1);
            // A parallel executor's frozen reader counts its trie reads too; a read of a block write does not.
            var frozen = candidate.concurrentReader().orElseThrow();
            assertThat(frozen.get(bytes("key-7"))).isPresent();
            assertThat(cost.snapshot().stateReads()).isEqualTo(1);
            assertThat(frozen.get(bytes("absent-too"))).isEmpty();
            assertThat(cost.snapshot().stateReads()).isEqualTo(2);
            candidate.discard();
        }
    }

    @Test
    void theStatusAndTheDifferenceOfTwoSnapshots() {
        MpfCostCounters cost = new MpfCostCounters();
        cost.flushed(4, 100, 8_000);
        MpfCostCounters.Snapshot first = cost.snapshot();
        cost.flushed(6, 140, 12_000);
        cost.stateRead(500);
        MpfCostCounters.Snapshot delta = cost.snapshot().minus(first);

        assertThat(delta).isEqualTo(new MpfCostCounters.Snapshot(1, 6, 140, 12_000, 1, 500));
        assertThat(cost.snapshot().toStatus()).containsEntry("updates", 10L).containsEntry("updateHashes", 240L)
                .containsEntry("hashesPerUpdate", 24.0).containsEntry("nanosPerUpdate", 2_000L)
                .containsEntry("nanosPerStateRead", 500L);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] key) {
            byte[] value = nodes.get(HexFormat.of().formatHex(key));
            return value != null ? value.clone() : null;
        }

        @Override public void put(byte[] key, byte[] value) {
            nodes.put(HexFormat.of().formatHex(key), value.clone());
        }

        @Override public void delete(byte[] key) {
            nodes.remove(HexFormat.of().formatHex(key));
        }
    }
}
