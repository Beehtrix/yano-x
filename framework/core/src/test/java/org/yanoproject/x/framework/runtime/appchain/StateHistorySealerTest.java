package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 D4, D6: sealing queued write records into Parquet segments (T5 round trip, byte and height bounds, the time
 * threshold, segment naming and manifest content).
 */
class StateHistorySealerTest {
    @TempDir
    Path directory;

    private final List<StateHistoryTestChain> chains = new ArrayList<>();

    @AfterEach
    void close() {
        chains.forEach(StateHistoryTestChain::close);
    }

    @Test
    void sealedRowsEqualTheQueuedRecordsAndTheRangeLeavesTheQueue() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(10, 1L << 30, 900));
        Random random = new Random(76);
        chain.commitPayments(23, 20, random);
        // A record over one 4 MiB part, and a block with no writes at all.
        Map<byte[], byte[]> large = new LinkedHashMap<>();
        large.put(new byte[64 * 1024], new byte[1 << 20]);
        for (int index = 0; index < 5; index++) {
            large.put(("large-" + index).getBytes(), new byte[1 << 20]);
        }
        chain.commit(large);
        chain.commit(Map.of());
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        List<StateHistorySegment.Manifest> manifests = sealer.manifests();
        assertThat(manifests).extracting(StateHistorySegment.Manifest::from).containsExactly(1L, 11L);
        assertThat(manifests).extracting(StateHistorySegment.Manifest::to).containsExactly(10L, 20L);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{21, 25});
        assertThat(chain.queuedHeights()).containsExactly(21L, 22L, 23L, 24L, 25L);
        assertThat(chain.queue.queuedBytes()).isEqualTo(queuedBytes(chain));
        for (Path segment : sealer.segmentDirectories().values()) {
            assertRoundTrip(chain, segment);
        }

        // The rest waits for the time threshold, then is sealed as one segment.
        chain.clock.addAndGet(899_000);
        sealer.runOnce();
        assertThat(sealer.manifests()).hasSize(2);
        chain.clock.addAndGet(1_000);
        sealer.runOnce();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(10L, 20L, 25L);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        assertThat(chain.queue.queuedBytes()).isZero();
        for (Path segment : sealer.segmentDirectories().values()) {
            assertRoundTrip(chain, segment);
        }
        StateHistorySegment.Manifest last = sealer.manifests().get(2);
        assertThat(last.files()).extracting(StateHistorySegment.FileEntry::name)
                .containsExactly("changes-0.parquet", "blocks.parquet");

        Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        sealer.addStatus(status, chain.store.tipHeight());
        assertThat(status).containsEntry("state", "OK").containsEntry("newestSealedHeight", 25L)
                .containsEntry("sealLagHeights", 0L).containsEntry("segments", 3).containsEntry("gapCount", 0)
                .containsEntry("seals", 3L).containsEntry("lagging", false);
    }

    @Test
    void aSegmentHoldsAtMostTheByteBoundOfRecords() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(10_000, 40_000, 900));
        chain.commitPayments(30, 20, new Random(1));
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        List<StateHistorySegment.Manifest> manifests = sealer.manifests();
        assertThat(manifests).hasSizeGreaterThan(1);
        long next = 1;
        for (StateHistorySegment.Manifest manifest : manifests) {
            assertThat(manifest.from()).isEqualTo(next);
            next = manifest.to() + 1;
            long bytes = 0;
            for (long height = manifest.from(); height <= manifest.to(); height++) {
                bytes += recordBytes(chain, height);
            }
            assertThat(bytes).isLessThanOrEqualTo(40_000);
            assertThat(bytes + recordBytes(chain, manifest.to() + 1)).isGreaterThan(40_000);
        }
        // What is left is below the bound, so it waits.
        assertThat(chain.queue.oldestQueuedRange().orElseThrow().from()).isEqualTo(next);
        assertThat(chain.queue.oldestQueuedRange().orElseThrow().bytes()).isLessThan(40_000);
    }

    @Test
    void theManifestNamesTheSegmentAndRecordsItsRangeRootsDigestsAndFiles() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900));
        chain.commitPayments(5, 3, new Random(5));
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        Path segment = sealer.segmentDirectories().values().iterator().next();
        byte[] manifestBytes = Files.readAllBytes(segment.resolve(StateHistorySegment.MANIFEST));
        assertThat(segment.getFileName().toString())
                .isEqualTo("1-5-" + StateHistorySegment.id(manifestBytes));
        StateHistorySegment.Manifest manifest = StateHistorySegment.Manifest.decode(manifestBytes);
        assertThat(manifest.encode()).isEqualTo(manifestBytes);
        assertThat(manifest.chain()).isEqualTo(StateHistorySegment.ChainIdentity.of("state-history",
                chain.store.stateCommitmentIdentity()));
        assertThat(manifest.prevStateRoot()).isNull();
        assertThat(manifest.stateRoot()).isEqualTo(chain.root(5));
        assertThat(manifest.gaps()).isEmpty();
        assertThat(manifest.heights()).extracting(StateHistorySegment.HeightDigest::height)
                .containsExactly(1L, 2L, 3L, 4L, 5L);
        for (StateHistorySegment.HeightDigest height : manifest.heights()) {
            assertThat(height.digest()).isEqualTo(StateChangeRecordCodec.digest(chain.records.get(height.height())));
            assertThat(height.rows()).isEqualTo(chain.records.get(height.height()).size());
        }
        assertThat(StateHistorySegment.verifyFiles(segment, manifest)).isNull();
        assertThat(manifest.rows()).isEqualTo(manifest.heights().stream()
                .mapToLong(StateHistorySegment.HeightDigest::rows).sum());
    }

    static void assertRoundTrip(StateHistoryTestChain chain, Path segment) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        Map<Long, List<StateChangeRecordCodec.Entry>> rows = StateHistoryTestChain.segmentRows(segment);
        Map<Long, List<StateChangeRecordCodec.Entry>> expected = chain.sortedRecords(manifest.from(), manifest.to());
        assertThat(rows.keySet()).containsExactlyElementsOf(expected.keySet());
        rows.forEach((height, entries) -> {
            List<StateChangeRecordCodec.Entry> want = expected.get(height);
            assertThat(entries).hasSameSizeAs(want);
            for (int index = 0; index < entries.size(); index++) {
                assertThat(entries.get(index).key()).isEqualTo(want.get(index).key());
                assertThat(entries.get(index).value()).isEqualTo(want.get(index).value());
            }
        });
        List<StateHistoryParquet.BlockRow> blocks = StateHistoryTestChain.blockRows(segment);
        assertThat(blocks).extracting(StateHistoryParquet.BlockRow::height)
                .containsExactlyElementsOf(expected.keySet());
        for (StateHistoryParquet.BlockRow block : blocks) {
            AppBlock stored = chain.store.block(block.height()).orElseThrow();
            assertThat(block.blockHash()).isEqualTo(AppBlockCodec.blockHash(stored));
            assertThat(block.timestamp()).isEqualTo(stored.timestamp());
            assertThat(block.stateRoot()).isEqualTo(stored.stateRoot());
            assertThat(block.prevStateRoot()).isEqualTo(block.height() == 1 ? null : chain.root(block.height() - 1));
            assertThat(block.rows()).isEqualTo(expected.get(block.height()).size());
            assertThat(block.digest()).isEqualTo(StateChangeRecordCodec.digest(chain.records.get(block.height())));
        }
    }

    static long queuedBytes(StateHistoryTestChain chain) {
        long bytes = 0;
        for (long height : chain.queuedHeights()) {
            for (byte[] part : chain.store.stateChangeRecordParts(height)) {
                bytes += part.length;
            }
        }
        return bytes;
    }

    static long recordBytes(StateHistoryTestChain chain, long height) {
        List<StateChangeRecordCodec.Entry> entries = chain.records.get(height);
        return entries == null ? 0 : StateChangeRecordCodec.encodedSize(
                visitor -> entries.forEach(entry -> visitor.accept(entry.key(), entry.value())));
    }

    private StateHistoryTestChain chain(StateHistorySettings settings) {
        StateHistoryTestChain chain = StateHistoryTestChain.open(directory.resolve("ledger"), settings);
        chains.add(chain);
        return chain;
    }
}
