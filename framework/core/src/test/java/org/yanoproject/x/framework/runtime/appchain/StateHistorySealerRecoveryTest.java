package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D4, H2, H5, H8: a stop at every step of a seal or of its recovery leaves every committed height in the queue
 * or in a complete segment, and resuming produces the same rows and digests (T6, T7).
 */
class StateHistorySealerRecoveryTest {
    private static final StateHistorySettings SETTINGS = StateHistorySettings.DEFAULTS.withSealing(6, 1L << 30, 900);
    private static final int BLOCKS = 14;

    @TempDir
    Path directory;

    private final List<StateHistoryTestChain> chains = new ArrayList<>();

    @AfterEach
    void close() {
        chains.forEach(StateHistoryTestChain::close);
    }

    @TestFactory
    java.util.stream.Stream<DynamicTest> aStopAtAnySealStepResumesWithTheSameRows() {
        return java.util.stream.Stream.of(StateHistorySealer.Step.FILES_WRITTEN, StateHistorySealer.Step.FILES_FSYNCED,
                        StateHistorySealer.Step.DIRECTORY_FSYNCED, StateHistorySealer.Step.RENAMED,
                        StateHistorySealer.Step.SEGMENTS_FSYNCED, StateHistorySealer.Step.RANGE_DELETED)
                .map(step -> DynamicTest.dynamicTest(step.name(), () -> stopAtSealStep(step)));
    }

    private void stopAtSealStep(StateHistorySealer.Step step) throws Exception {
        StateHistoryTestChain chain = chain(step.name());
        chain.commitPayments(BLOCKS, 10, new Random(7));
        Map<Long, byte[]> digests = digests(chain);
        StateHistorySealer failing = chain.sealer("state-history", failAt(step));

        assertThatThrownBy(failing::runOnce).hasMessageContaining("stop at " + step);
        assertEveryHeightHeld(chain, BLOCKS);

        StateHistoryTestChain restarted = restart(chain);
        StateHistorySealer sealer = restarted.sealer();
        sealer.runOnce();

        assertThat(tempDirectories(sealer)).isEmpty();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::from).containsExactly(1L, 7L);
        assertThat(restarted.queue.queuedRanges()).containsExactly(new long[]{13, 14});
        assertThat(restarted.queue.queuedBytes()).isEqualTo(StateHistorySealerTest.queuedBytes(restarted));
        assertEveryHeightHeld(restarted, BLOCKS);
        for (Path segment : sealer.segmentDirectories().values()) {
            StateHistorySealerTest.assertRoundTrip(restarted, segment);
        }
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 12));
        boolean renamedBeforeTheStop = step.compareTo(StateHistorySealer.Step.RENAMED) >= 0;
        Map<String, Object> status = status(restarted, sealer);
        assertThat(status.get("recoveredSegments")).isEqualTo(renamedBeforeTheStop
                && step != StateHistorySealer.Step.RANGE_DELETED ? 1L : 0L);
        assertThat(status).containsEntry("gapCount", 0).containsEntry("state", "OK");
    }

    @TestFactory
    java.util.stream.Stream<DynamicTest> aStopDuringRecoveryResumesWithTheSameRows() {
        return java.util.stream.Stream.of(StateHistorySealer.Step.RECOVERY_VERIFIED,
                        StateHistorySealer.Step.RECOVERY_RANGE_DELETED)
                .map(step -> DynamicTest.dynamicTest(step.name(), () -> stopDuringRecovery(step)));
    }

    private void stopDuringRecovery(StateHistorySealer.Step step) throws Exception {
        StateHistoryTestChain chain = chain(step.name());
        chain.commitPayments(BLOCKS, 10, new Random(8));
        Map<Long, byte[]> digests = digests(chain);
        assertThatThrownBy(chain.sealer("state-history", failAt(StateHistorySealer.Step.SEGMENTS_FSYNCED))::runOnce)
                .hasMessageContaining("stop at");

        StateHistoryTestChain second = restart(chain);
        assertThatThrownBy(second.sealer("state-history", failAt(step))::runOnce).hasMessageContaining("stop at");
        assertEveryHeightHeld(second, BLOCKS);

        StateHistoryTestChain third = restart(second);
        StateHistorySealer sealer = third.sealer();
        sealer.runOnce();

        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(6L, 12L);
        assertThat(third.queue.queuedRanges()).containsExactly(new long[]{13, 14});
        assertThat(third.queue.queuedBytes()).isEqualTo(StateHistorySealerTest.queuedBytes(third));
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 12));
        for (Path segment : sealer.segmentDirectories().values()) {
            StateHistorySealerTest.assertRoundTrip(third, segment);
        }
    }

    @Test
    void aSealFailingAfterTheRenameIsRecoveredByTheNextPassNotSealedTwice() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(BLOCKS, 10, new Random(9));
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new java.io.IOException("stop at " + step);
            }
        });

        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        sealer.runOnce();

        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::from).containsExactly(1L, 7L);
        assertThat(sealer.segmentDirectories()).hasSize(2);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{13, 14});
        assertThat(status(chain, sealer).get("recoveredSegments")).isEqualTo(1L);
    }

    /**
     * D4: a seal that stopped after its {@code DeleteRange} and before memory caught up, retried in the same process:
     * the heights are no longer in the column family, so the segment is kept and memory corrected, never deleted.
     */
    @Test
    void aRangeDeletedInThisProcessKeepsItsSegmentAndCorrectsMemory() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(BLOCKS, 10, new Random(13));
        Map<Long, byte[]> digests = digests(chain);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.RANGE_DELETED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path first = sealer.segmentDirectories().values().iterator().next();
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, BLOCKS});

        sealer.runOnce();

        assertThat(first).exists();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::from).containsExactly(1L, 7L);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{13, 14});
        assertThat(chain.queue.queuedBytes()).isEqualTo(StateHistorySealerTest.queuedBytes(chain));
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 12));
        Map<String, Object> status = status(chain, sealer);
        assertThat(status).containsEntry("discardedSegments", 0L).containsEntry("gapCount", 0)
                .containsEntry("state", "OK");
        assertEveryHeightHeld(chain, BLOCKS);
    }

    /** D4: a queued record missing a part is queue-side trouble: the pass fails, the segment is kept. */
    @Test
    void aMissingQueuePartFailsRecoveryAndKeepsTheSegment() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(5, 10, new Random(14));
        Map<byte[], byte[]> large = new java.util.LinkedHashMap<>();
        for (int index = 0; index < 5; index++) {
            large.put(("large-" + index).getBytes(), new byte[1 << 20]);
        }
        chain.commit(large); // height 6: a record of two parts
        assertThat(chain.store.stateChangeRecordParts(6)).hasSize(2);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path segment = sealer.segmentDirectories().values().iterator().next();
        chain.queue.deletePartForTesting(6, 0);

        assertThatThrownBy(sealer::runOnce).hasMessageContaining("lacks part 0");

        assertThat(segment).exists();
        assertThat(status(chain, sealer)).containsEntry("discardedSegments", 0L);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 6});
    }

    /**
     * The queue counter is an admission bound: a drop debits exactly the bytes it deletes, so dropping a small record
     * beside a large readable one leaves the counter at the bytes still held, not below them.
     */
    @Test
    void droppingASmallRecordBesideALargeOneDebitsOnlyItsBytes() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(5, 10, new Random(26));
        Map<byte[], byte[]> large = new java.util.LinkedHashMap<>();
        for (int index = 0; index < 9; index++) {
            large.put(("large-" + index).getBytes(), new byte[1 << 20]);
        }
        chain.commit(large); // height 6: about 9 MiB, readable
        chain.queue.damagePartForTesting(5, 0);

        chain.queue.dropUnreadable(5, 5);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 4}, new long[]{6, 6});
        assertThat(chain.queue.queuedBytes()).isEqualTo(StateHistorySealerTest.queuedBytes(chain));
    }

    /**
     * ADR-076 D6: "unreadable" is judged from the height's own parts, so a damaged table block holding the next height
     * does not make a readable height droppable. (Damage in a table file is a restore: RocksDB may then refuse writes.)
     */
    @Test
    void aDamagedNeighbourBlockDoesNotMakeAReadableHeightDroppable() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(5, 10, new Random(23));
        byte[] marker = new byte[64 * 1024];
        new Random(24).nextBytes(marker); // incompressible, so its bytes are in the table file as they are
        chain.commit(Map.of("marker".getBytes(), marker)); // height 6, in a table block of its own
        chain.commitPayments(1, 10, new Random(25));
        chain.queue.flushForTesting();
        damageTableBytes(chain.ledgerPath, java.util.Arrays.copyOfRange(marker, 4_096, 4_160));

        assertThatThrownBy(() -> chain.queue.dropUnreadable(5, 5)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("height 5 reads");
        assertThatThrownBy(() -> chain.queue.dropUnreadable(5, 6)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("height 5 reads");
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 7});
    }

    /** Inverts one byte inside {@code needle} in the table file that holds it. */
    private static void damageTableBytes(Path ledger, byte[] needle) throws Exception {
        List<Path> tables;
        try (java.util.stream.Stream<Path> files = Files.walk(ledger)) {
            tables = files.filter(file -> file.toString().endsWith(".sst")).toList();
        }
        for (Path table : tables) {
            byte[] bytes = Files.readAllBytes(table);
            for (int at = 0; at + needle.length <= bytes.length; at++) {
                if (java.util.Arrays.equals(bytes, at, at + needle.length, needle, 0, needle.length)) {
                    try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(table.toFile(), "rw")) {
                        file.seek(at + needle.length / 2);
                        file.write(~bytes[at + needle.length / 2]);
                    }
                    return;
                }
            }
        }
        throw new AssertionError("no table file holds the marker");
    }

    /**
     * D3, D6: a queued record that cannot be read stops sealing at its height for good. The operator drops it, and
     * only it: a range with a readable height or a height not queued is refused. The dropped heights stay a gap with a
     * skip note ({@code DEGRADED}, also after a restart) until an import fills it, and the sealer seals the rest.
     */
    @Test
    void anUnreadableQueuedHeightIsDroppedAsANotedGapAndSealingGoesOn() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(5, 10, new Random(21));
        Map<byte[], byte[]> large = new java.util.LinkedHashMap<>();
        for (int index = 0; index < 5; index++) {
            large.put(("large-" + index).getBytes(), new byte[1 << 20]);
        }
        chain.commit(large); // height 6: a record of two parts
        chain.commitPayments(8, 10, new Random(22));
        chain.queue.damagePartForTesting(6, 0);
        StateHistorySealer sealer = chain.sealer();
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("not a version 1 write record");
        assertThatThrownBy(sealer::runOnce).as("stuck").hasMessageContaining("not a version 1 write record");

        assertThatThrownBy(() -> chain.queue.dropUnreadable(5, 6)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("height 5");
        assertThatThrownBy(() -> chain.queue.dropUnreadable(6, 15)).isInstanceOf(IllegalArgumentException.class);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 14});

        StateHistoryQueue.SkipNote note = chain.queue.dropUnreadable(6, 6);
        assertThat(note).isEqualTo(new StateHistoryQueue.SkipNote(6, 6, "dropped-unreadable"));
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 5}, new long[]{7, 14});
        assertThat(chain.queue.queuedBytes()).isEqualTo(StateHistorySealerTest.queuedBytes(chain));

        chain.clock.addAndGet(901_000); // the range below the gap is due by age
        sealer.runOnce();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::from).contains(1L, 7L);
        assertThat(sealer.manifests()).noneMatch(manifest -> manifest.from() <= 6 && manifest.to() >= 6);
        assertDroppedGap(status(chain, sealer));

        StateHistoryTestChain restarted = restart(chain);
        StateHistorySealer again = restarted.sealer();
        again.checkNow(); // the segments present after the restart
        assertDroppedGap(status(restarted, again));
    }

    @SuppressWarnings("unchecked")
    private static void assertDroppedGap(Map<String, Object> status) {
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("gapHeights", 1L);
        Map<String, Object> gap = ((List<Map<String, Object>>) status.get("gaps")).get(0);
        assertThat(gap).containsEntry("from", 6L).containsEntry("to", 6L);
        assertThat((List<Map<String, Object>>) gap.get("skipNotes")).containsExactly(
                Map.of("from", 6L, "to", 6L, "reason", "dropped-unreadable"));
    }

    /**
     * D4: a mismatched segment is renamed out of sight before it is deleted, so a stop mid-delete leaves no partial
     * segment under its name; the next pass deletes the leftover and seals the range anew.
     */
    @Test
    void aDiscardedSegmentLeavesItsNameBeforeItsFilesGo() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(6, 10, new Random(16));
        Map<Long, byte[]> digests = digests(chain);
        java.util.Set<StateHistorySealer.Step> armed = java.util.EnumSet.of(StateHistorySealer.Step.SEGMENTS_FSYNCED,
                StateHistorySealer.Step.RECOVERY_DISCARD_RENAMED);
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (armed.remove(step)) {
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path original = sealer.segmentDirectories().values().iterator().next();
        Path reordered = rewriteWithHeightReversed(original, 2);

        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at RECOVERY_DISCARD_RENAMED");
        assertThat(reordered).doesNotExist();
        Path doomed = reordered.resolveSibling(StateHistorySegment.TEMP_PREFIX + "deleted-"
                + reordered.getFileName());
        assertThat(doomed).isDirectory();

        sealer.runOnce();
        assertThat(doomed).doesNotExist();
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 6));
        assertThat(chain.queue.queuedRanges()).isEmpty();
    }

    /**
     * D4: when the fsync of {@code segments/} after a discard's rename fails, the next pass fsyncs {@code segments/}
     * again before it deletes the renamed directory.
     */
    @Test
    void aRenameWhoseFsyncFailedIsMadeDurableBeforeTheFilesGo() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(6, 10, new Random(17));
        Map<Long, byte[]> digests = digests(chain);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path original = sealer.segmentDirectories().values().iterator().next();
        Path reordered = rewriteWithHeightReversed(original, 2);
        Path segmentsDir = reordered.getParent().toAbsolutePath().normalize();
        Path doomed = reordered.resolveSibling(StateHistorySegment.TEMP_PREFIX + "deleted-"
                + reordered.getFileName());
        boolean[] failNext = {true};
        List<Boolean> syncedWhileRenamedAside = new ArrayList<>();
        sealer.fsyncForTesting(path -> {
            if (path.toAbsolutePath().normalize().equals(segmentsDir) && Files.isDirectory(doomed)) {
                if (failNext[0]) {
                    failNext[0] = false;
                    throw new java.io.IOException("fsync failed");
                }
                syncedWhileRenamedAside.add(true);
            }
            StateHistorySegment.fsync(path);
        });

        assertThatThrownBy(sealer::runOnce).hasMessageContaining("fsync failed");
        assertThat(doomed).isDirectory();

        sealer.runOnce();
        assertThat(syncedWhileRenamedAside).isNotEmpty();
        assertThat(doomed).doesNotExist();
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 6));
    }

    /**
     * D4: recovery requires each height's keys strictly ascending. A segment whose rows of one height are reordered is
     * not canonical: it is deleted and the range sealed anew.
     */
    @Test
    void aSegmentWithKeysOutOfOrderIsDiscarded() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(6, 10, new Random(15));
        Map<Long, byte[]> digests = digests(chain);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path original = sealer.segmentDirectories().values().iterator().next();
        Path reordered = rewriteWithHeightReversed(original, 2);

        sealer.runOnce();

        assertThat(reordered).doesNotExist();
        Map<String, Object> status = status(chain, sealer);
        assertThat(status).containsEntry("discardedSegments", 1L);
        assertThat(status.get("lastError").toString()).contains(reordered.getFileName().toString())
                .contains("at height 2 (").contains("holds keys out of order");
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 6));
        assertThat(chain.queue.queuedRanges()).isEmpty();
    }

    /**
     * D4: readers pick chunks by the manifest's first and last heights, so recovery requires each write-record chunk's
     * listed range and record count to be the decoded ones. A segment whose manifest lists a shorter range for its
     * chunk (all files and digests intact) is deleted and the range sealed anew.
     */
    @Test
    void aSegmentWhoseChunkRangeDiffersFromItsManifestIsDiscarded() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(6, 10, new Random(16));
        Map<Long, byte[]> digests = digests(chain);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");
        Path original = sealer.segmentDirectories().values().iterator().next();
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(original).orElseThrow());
        List<StateHistorySegment.FileEntry> files = new ArrayList<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            files.add(!file.changes() ? file : new StateHistorySegment.FileEntry(file.name(), file.first(),
                    file.last() - 1, file.records() - 1, file.rawBytes(), file.rawSha256(), file.bytes(),
                    file.sha256()));
        }
        byte[] bytes = new StateHistorySegment.Manifest(manifest.chain(), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), manifest.stateRoot(), manifest.rows(), manifest.gaps(), manifest.heights(),
                files).encode();
        Files.write(original.resolve(StateHistorySegment.MANIFEST), bytes);
        Path forged = original.resolveSibling(StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes));
        Files.move(original, forged);

        sealer.runOnce();

        assertThat(forged).doesNotExist();
        Map<String, Object> status = status(chain, sealer);
        assertThat(status).containsEntry("discardedSegments", 1L);
        assertThat(status.get("lastError").toString()).contains(forged.getFileName().toString())
                .contains("the manifest lists changes-0.zst as heights 1..5 in 5 records");
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 6));
        assertThat(chain.queue.queuedRanges()).isEmpty();
    }

    /** Rewrites a segment with height {@code height}'s rows in reverse key order, under a new valid manifest. */
    private static Path rewriteWithHeightReversed(Path segment, long height) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        Map<Long, List<StateChangeRecordCodec.Entry>> rows = StateHistoryTestChain.segmentRows(segment);
        assertThat(rows.get(height).size()).isGreaterThan(1);
        List<StateChangeRecordCodec.Entry> reversed = new ArrayList<>(rows.get(height));
        java.util.Collections.reverse(reversed);
        rows.put(height, reversed);
        return StateHistoryTestChain.rewriteSegment(segment, rows, StateHistoryTestChain.blockRows(segment),
                manifest.stateRoot());
    }

    @Test
    void temporaryDirectoriesAreDeletedAtStart() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(3, 2, new Random(10));
        Path segments = SETTINGS.directory(chain.ledgerPath.toString()).resolve(StateHistorySegment.SEGMENTS);
        Path leftover = Files.createDirectories(segments.resolve(".tmp-1-123"));
        Files.write(leftover.resolve("changes-0.zst"), new byte[]{1, 2, 3});
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        assertThat(leftover).doesNotExist();
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 3});
    }

    @Test
    void aForgedSegmentOfQueuedHeightsIsDiscardedAndTheRangeSealedAnew() throws Exception {
        // Another ledger of the same chain with other writes at heights 1..6 provides a well-formed but wrong segment.
        StateHistoryTestChain other = StateHistoryTestChain.open(directory.resolve("other"), SETTINGS);
        chains.add(other);
        other.commitPayments(6, 10, new Random(99));
        StateHistorySealer otherSealer = other.sealer();
        otherSealer.runOnce();
        Path forged = otherSealer.segmentDirectories().values().iterator().next();

        StateHistoryTestChain chain = chain();
        chain.commitPayments(BLOCKS, 10, new Random(11));
        Map<Long, byte[]> digests = digests(chain);
        Path segments = SETTINGS.directory(chain.ledgerPath.toString()).resolve(StateHistorySegment.SEGMENTS);
        Files.createDirectories(segments);
        copyTree(forged, segments.resolve(forged.getFileName()));
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        assertThat(segments.resolve(forged.getFileName())).doesNotExist();
        Map<String, Object> status = status(chain, sealer);
        assertThat(status).containsEntry("discardedSegments", 1L);
        // The status names the segment and its first mismatching height.
        assertThat(status.get("lastError").toString()).contains(forged.getFileName().toString())
                .contains("at height 1 (its rows differ from its queued record)");
        assertThat(manifestDigests(sealer)).isEqualTo(subMap(digests, 1, 12));
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{13, 14});
    }

    @Test
    void stoppingTheRuntimeDuringASealAbandonsItAndTheNextStartRedoesIt() throws Exception {
        StateHistoryTestChain chain = chain();
        chain.commitPayments(BLOCKS, 10, new Random(12));
        Map<Long, byte[]> digests = digests(chain);
        CountDownLatch inSeal = new CountDownLatch(1);
        StateHistorySealer sealer = chain.store.stateHistorySealer(SETTINGS, "state-history", chain.clock::get,
                step -> {
                    if (step == StateHistorySealer.Step.FILES_WRITTEN) {
                        inSeal.countDown();
                        Thread.sleep(60_000);
                    }
                });
        sealer.start("stop-test");
        assertThat(inSeal.await(30, TimeUnit.SECONDS)).isTrue();

        // Closing the ledger stops and joins the sealer first.
        StateHistoryTestChain restarted = restart(chain);
        assertEveryHeightHeld(restarted, BLOCKS);
        StateHistorySealer next = restarted.sealer();
        next.runOnce();

        assertThat(tempDirectories(next)).isEmpty();
        assertThat(manifestDigests(next)).isEqualTo(subMap(digests, 1, 12));
    }

    private static StateHistorySealer.Faults failAt(StateHistorySealer.Step target) {
        return step -> {
            if (step == target) {
                throw new IllegalStateException("stop at " + step);
            }
        };
    }

    /** Every committed height is queued or in a complete, present segment that holds its record. */
    private static void assertEveryHeightHeld(StateHistoryTestChain chain, long tip) throws Exception {
        Path segments = chain.settings.directory(chain.ledgerPath.toString()).resolve(StateHistorySegment.SEGMENTS);
        Map<Long, byte[]> sealed = new TreeMap<>();
        for (StateHistorySegment.Located located : StateHistorySegment.list(segments)) {
            StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(located);
            if (StateHistorySegment.verifyFiles(located.directory(), manifest) == null) {
                for (StateHistorySegment.HeightDigest height : manifest.heights()) {
                    sealed.put(height.height(), height.digest());
                }
            }
        }
        for (long height = 1; height <= tip; height++) {
            boolean queued = !chain.store.stateChangeRecordParts(height).isEmpty();
            assertThat(queued || sealed.containsKey(height)).as("height %d held", height).isTrue();
            if (sealed.containsKey(height)) {
                assertThat(sealed.get(height)).isEqualTo(StateChangeRecordCodec.digest(chain.records.get(height)));
            }
        }
    }

    private static Map<Long, byte[]> digests(StateHistoryTestChain chain) {
        Map<Long, byte[]> digests = new TreeMap<>();
        chain.records.forEach((height, entries) -> digests.put(height, StateChangeRecordCodec.digest(entries)));
        return digests;
    }

    private static Map<Long, String> manifestDigests(StateHistorySealer sealer) {
        Map<Long, String> digests = new TreeMap<>();
        for (StateHistorySegment.Manifest manifest : sealer.manifests()) {
            for (StateHistorySegment.HeightDigest height : manifest.heights()) {
                digests.put(height.height(), java.util.HexFormat.of().formatHex(height.digest()));
            }
        }
        return digests;
    }

    private static Map<Long, String> subMap(Map<Long, byte[]> digests, long from, long to) {
        Map<Long, String> hex = new TreeMap<>();
        digests.forEach((height, digest) -> {
            if (height >= from && height <= to) {
                hex.put(height, java.util.HexFormat.of().formatHex(digest));
            }
        });
        return hex;
    }

    private static List<Path> tempDirectories(StateHistorySealer sealer) throws Exception {
        try (var entries = Files.list(sealer.segmentsDirectory())) {
            return entries.filter(path -> path.getFileName().toString().startsWith(StateHistorySegment.TEMP_PREFIX))
                    .toList();
        }
    }

    static Map<String, Object> status(StateHistoryTestChain chain, StateHistorySealer sealer) {
        Map<String, Object> status = new java.util.LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        sealer.addStatus(status, chain.store.tipHeight());
        return status;
    }

    static void copyTree(Path from, Path to) throws Exception {
        Files.createDirectories(to);
        try (var files = Files.list(from)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }

    private StateHistoryTestChain restart(StateHistoryTestChain chain) {
        chains.remove(chain);
        StateHistoryTestChain restarted = chain.reopen();
        chains.add(restarted);
        return restarted;
    }

    private StateHistoryTestChain chain() {
        return chain("ledger");
    }

    private StateHistoryTestChain chain(String name) {
        StateHistoryTestChain chain = StateHistoryTestChain.open(directory.resolve(name), SETTINGS);
        chains.add(chain);
        return chain;
    }
}
