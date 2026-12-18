package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D9, T8 (import), H7: a node whose capture was suspended has a gap; a replay archive node that committed the
 * same blocks from genesis seals segments over it; {@code import} copies the overlapping ones in after checking every
 * height against the node's roots, the node's coverage no longer reports the gap, {@code verify} passes, and every
 * height is reconstructible from the archive alone. A wrong trusted root, a damaged or forged segment and a gap the
 * source cannot fill each install nothing.
 */
@Timeout(180)
class StateHistoryImportTest {
    private static final int HEIGHTS = 40;
    /** Room for about two queued records: capture suspends after a few heights while the sealer is stopped. */
    private static final StateHistorySettings SMALL_QUEUE = new StateHistorySettings(12_000, 0, 12_000,
            Optional.empty()).withSealing(5, 1L << 30, 900);
    private static final StateHistorySettings REPLAY = StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900);

    @TempDir
    Path directory;

    private final List<Map<byte[], byte[]>> blocks = new ArrayList<>();
    private final List<AutoCloseable> closing = new ArrayList<>();
    private final Map<Long, byte[]> forgedRoots = new ConcurrentHashMap<>();
    private StateHistoryTestChain node;
    private StateHistorySealer nodeSealer;
    private StateHistoryTestChain replay;

    @BeforeEach
    void nodeWithAGapAndAReplayNode() throws Exception {
        Random random = new Random(76);
        for (long height = 1; height <= HEIGHTS; height++) {
            blocks.add(StateHistoryTestChain.payments(height, 10, random));
        }
        // T8 (M1): the sealer is stopped, the queue fills, capture is suspended with a skip note, the node goes on.
        node = open(StateHistoryTestChain.withTrieRoots(directory.resolve("node"), SMALL_QUEUE));
        for (int height = 1; height <= 30; height++) {
            node.commit(blocks.get(height - 1));
        }
        assertThat(node.queue.suspended()).isTrue();
        long captured = node.records.size();
        nodeSealer = node.sealer();
        node.clock.addAndGet(900_000);
        node.queue.sampleFreeSpace();
        nodeSealer.runOnce();
        // Sealing keeps up from here: capture resumes and later heights are sealed.
        for (int height = 31; height <= HEIGHTS; height++) {
            node.commit(blocks.get(height - 1));
            node.clock.addAndGet(900_000);
            node.queue.sampleFreeSpace();
            nodeSealer.runOnce();
        }
        assertThat(node.queue.suspended()).isFalse();
        assertThat(node.queue.gaps(HEIGHTS)).containsExactly(new long[]{captured + 1, 30});
        assertThat(StateHistorySealerRecoveryTest.status(node, nodeSealer)).containsEntry("state", "DEGRADED");

        // D9: a replay archive node, started from genesis, catches up through the same commit path and captures
        // every height.
        replay = open(StateHistoryTestChain.withTrieRoots(directory.resolve("replay"), REPLAY));
        for (Map<byte[], byte[]> writes : blocks) {
            replay.commit(writes);
        }
        replay.clock.addAndGet(900_000);
        replay.sealer().runOnce();
        assertThat(replay.queue.queuedRanges()).isEmpty();
    }

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable closeable : closing.reversed()) {
            closeable.close();
        }
    }

    /** T8 (import), H7. */
    @Test
    void aReplayNodesOverlappingSegmentsCloseTheGapAndVerifyPasses() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps), message -> { });

        assertThat(report.segments()).isNotEmpty().allSatisfy(name -> {
            long[] range = StateHistorySegment.parseName(name).orElseThrow();
            assertThat(range[0] <= gaps.getFirst()[1] && range[1] >= gaps.getFirst()[0]).isTrue();
        });
        assertThat(report.uncovered()).isEmpty();
        assertThat(report.heightsChecked()).isPositive();
        assertThat(stagingDirectories()).isEmpty();
        // The imported segments keep the replay node's names.
        try (Stream<Path> replayed = Files.list(archive(replay).resolve("segments"))) {
            assertThat(replayed.map(path -> path.getFileName().toString()).toList())
                    .containsAll(report.segments());
        }

        nodeSealer.checkNow();
        assertThat(node.queue.gaps(HEIGHTS)).isEmpty();
        assertThat(StateHistorySealerRecoveryTest.status(node, nodeSealer)).containsEntry("state", "OK")
                .containsEntry("gapCount", 0);
        // Importing again finds everything present.
        StateHistoryImport.Report again = StateHistoryImport.run(request(gaps), message -> { });
        assertThat(again.segments()).isEmpty();
        assertThat(again.alreadyPresent()).containsAll(report.segments());

        try (StateHistoryRebuilder rebuilder = rebuilder(StateHistorySource.local(archive(node)), trust())) {
            StateHistoryRebuilder.VerifyReport verified = rebuilder.verify(1, HEIGHTS, message -> { });
            assertThat(verified.passed()).as(verified.failure()).isTrue();
            assertThat(verified.heightsVerified()).isEqualTo(HEIGHTS);
            // H7: every height is reconstructible from the archive alone.
            TreeMap<String, byte[]> state = new TreeMap<>();
            for (long height = 1; height <= HEIGHTS; height++) {
                blocks.get((int) height - 1).forEach((key, value) -> {
                    if (value == null) {
                        state.remove(HexFormat.of().formatHex(key));
                    } else {
                        state.put(HexFormat.of().formatHex(key), value);
                    }
                });
                if (height % 3 != 0) {
                    continue;
                }
                byte[] key = HexFormat.of().parseHex(state.firstKey());
                StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
                assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
                assertThat(answer.value()).isEqualTo(state.firstEntry().getValue());
            }
        }
    }

    @Test
    void aWrongTrustedRootInstallsNothing() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        long inGap = gaps.getFirst()[0] + 1;
        forgedRoots.put(inGap, new byte[32]);
        List<String> before = segmentNames(node);

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class)
                .satisfies(refusal -> assertThat(((StateHistoryRefusal) refusal).height()).isEqualTo(inGap));
        assertThat(segmentNames(node)).isEqualTo(before);
        assertThat(stagingDirectories()).isEmpty();
        nodeSealer.checkNow();
        assertThat(node.queue.gaps(HEIGHTS)).containsExactly(gaps.toArray(long[][]::new));
    }

    @Test
    void aDamagedSourceFileInstallsNothing() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        Path segment = replaySegmentHolding(gaps.getFirst()[0]);
        Path chunk = segment.resolve("changes-0.zst");
        byte[] bytes = Files.readAllBytes(chunk);
        bytes[bytes.length / 2] ^= 0x5a;
        Files.write(chunk, bytes);
        List<String> before = segmentNames(node);

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class).hasMessageContaining("does not match its manifest's SHA-256");
        assertThat(segmentNames(node)).isEqualTo(before);
        assertThat(stagingDirectories()).isEmpty();
    }

    /** H3: a segment whose files match its manifest but whose records do not rebuild the trusted roots. */
    @Test
    void aForgedSegmentIsRefusedAtTheHeightItBreaks() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        long target = gaps.getFirst()[0];
        Path segment = replaySegmentHolding(target);
        Map<Long, List<StateChangeRecordCodec.Entry>> records = StateHistoryTestChain.segmentRows(segment);
        List<StateChangeRecordCodec.Entry> changed = new ArrayList<>(records.get(target));
        StateChangeRecordCodec.Entry first = changed.getFirst();
        changed.set(0, new StateChangeRecordCodec.Entry(first.key(), "forged".getBytes()));
        records.put(target, changed);
        List<StateHistoryChunks.BlockRow> rows = StateHistoryTestChain.blockRows(segment);
        StateHistoryTestChain.rewriteSegment(segment, records, rows, rows.getLast().stateRoot());

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class)
                .satisfies(refusal -> assertThat(((StateHistoryRefusal) refusal).height()).isEqualTo(target));
        assertThat(stagingDirectories()).isEmpty();
    }

    /** A manifest root hint the node's start check would compare is checked too, even when the records are right. */
    @Test
    void aForgedManifestRootIsRefused() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        Path segment = replaySegmentHolding(gaps.getFirst()[0]);
        List<StateHistoryChunks.BlockRow> rows = StateHistoryTestChain.blockRows(segment);
        StateHistoryTestChain.rewriteSegment(segment, StateHistoryTestChain.segmentRows(segment), rows, new byte[32]);

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class).hasMessageContaining("manifest gives a state root");
        assertThat(stagingDirectories()).isEmpty();
    }

    /** A source missing the gap's heights imports nothing and reports what stays uncovered. */
    @Test
    void aSourceWithoutTheGapReportsItUncovered() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        try (Stream<Path> listed = Files.list(archive(replay).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                long[] range = StateHistorySegment.parseName(segment.getFileName().toString()).orElseThrow();
                if (range[0] <= gaps.getFirst()[1] && range[1] >= gaps.getFirst()[0]) {
                    StateHistorySegment.deleteTree(segment);
                }
            }
        }
        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps), message -> { });
        assertThat(report.segments()).isEmpty();
        assertThat(report.uncovered()).containsExactly(gaps.getFirst());
    }

    /**
     * ADR-076 D11: a node that archives bodies takes no segment without a body part (the replay node here seals none),
     * since its body archive could never pass those heights; the gap stays and nothing is installed.
     */
    @Test
    void aNodeThatArchivesBodiesTakesNoSegmentWithoutABodyPart() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        List<String> before = segmentNames(node);

        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps, true), message -> { });

        assertThat(report.segments()).isEmpty();
        assertThat(report.withoutBodies()).isNotEmpty().allSatisfy(name -> {
            long[] range = StateHistorySegment.parseName(name).orElseThrow();
            assertThat(range[0] <= gaps.getFirst()[1] && range[1] >= gaps.getFirst()[0]).isTrue();
        });
        assertThat(report.uncovered()).containsExactly(gaps.getFirst());
        assertThat(report.whyUncovered()).containsExactly(StateHistoryImport.Report.Uncovered.NO_BODY_PART);
        assertThat(segmentNames(node)).isEqualTo(before);
        assertThat(stagingDirectories()).isEmpty();
        // The same source imports on a node without the body archive.
        assertThat(StateHistoryImport.run(request(gaps, false), message -> { }).segments())
                .containsExactlyInAnyOrderElementsOf(report.withoutBodies());
    }

    /** ADR-076 D11: a node that archives bodies imports a replay node's segments that have a body part. */
    @Test
    void aNodeThatArchivesBodiesImportsSegmentsWithABodyPart() throws Exception {
        StateHistoryTestChain bodyReplay = open(StateHistoryTestChain.withTrieRoots(directory.resolve("body-replay"),
                StateHistoryBodyArchiveTest.SETTINGS));
        for (Map<byte[], byte[]> writes : blocks) {
            bodyReplay.commit(writes);
        }
        bodyReplay.clock.addAndGet(900_000);
        bodyReplay.sealer().runOnce();
        List<long[]> gaps = node.queue.gaps(HEIGHTS);

        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps, true, bodyReplay), message -> { });

        assertThat(report.withoutBodies()).isEmpty();
        assertThat(report.segments()).isNotEmpty();
        assertThat(report.uncovered()).isEmpty();
        StateHistorySource imported = StateHistorySource.local(archive(node));
        for (String name : report.segments()) {
            assertThat(StateHistorySegment.hasBodies(StateHistorySegment.readManifest(name,
                    imported.manifest(StateHistorySource.Kind.SEGMENT, name)).files())).as(name).isTrue();
        }
    }

    /** Why a gap stays: the left-out segments without a body part hold all of it, some of it, or none of it. */
    @Test
    void theReportSaysWhyAGapStays() {
        List<String> withoutBodies = List.of("1-10-0123456789abcdef", "11-20-0123456789abcdef");
        List<String> aboveTip = List.of("21-30-0123456789abcdef");
        assertThat(report(withoutBodies, List.of(), new long[]{5, 20}).whyUncovered())
                .containsExactly(StateHistoryImport.Report.Uncovered.NO_BODY_PART);
        assertThat(report(withoutBodies, List.of(), new long[]{15, 25}).whyUncovered())
                .containsExactly(StateHistoryImport.Report.Uncovered.NO_BODY_PART,
                        StateHistoryImport.Report.Uncovered.NOT_SEALED);
        assertThat(report(withoutBodies, aboveTip, new long[]{15, 25}).whyUncovered())
                .containsExactly(StateHistoryImport.Report.Uncovered.NO_BODY_PART,
                        StateHistoryImport.Report.Uncovered.ABOVE_TIP);
        assertThat(report(List.of(), aboveTip, new long[]{25, 35}).whyUncovered())
                .containsExactly(StateHistoryImport.Report.Uncovered.ABOVE_TIP,
                        StateHistoryImport.Report.Uncovered.NOT_SEALED);
        assertThat(report(List.of(), List.of(), new long[]{1, 5}).whyUncovered())
                .containsExactly(StateHistoryImport.Report.Uncovered.NOT_SEALED);
    }

    private static StateHistoryImport.Report report(List<String> withoutBodies, List<String> aboveTip,
                                                    long[] uncovered) {
        return new StateHistoryImport.Report(List.of(), List.of(), List.of(), aboveTip, withoutBodies, 0,
                List.<long[]>of(uncovered), List.of(), List.of(), List.of(), List.of());
    }

    /**
     * A segment the source holds above the trusted tip is not imported: its roots cannot be checked yet. The gap it
     * would fill stays, and the report says why: above the tip, not unsealed.
     */
    @Test
    void segmentsAboveTheTrustedTipAreLeftOut() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        long tip = gaps.getFirst()[1] - 2; // the replay node's last segment over the gap reaches above it
        StateHistoryImport.Report report = StateHistoryImport.run(new StateHistoryImport.Request(archive(node),
                StateHistorySource.local(archive(replay)), StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(),
                trust(tip), gaps, directory.resolve("work"), 2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES,
                false), message -> { });
        assertThat(report.aboveTip()).hasSize(1);
        assertThat(report.segments()).noneMatch(name -> StateHistorySegment.parseName(name).orElseThrow()[1] > tip);
        assertThat(report.uncovered()).isNotEmpty();
        assertThat(report.whyUncovered()).containsExactly(StateHistoryImport.Report.Uncovered.ABOVE_TIP);
    }

    /** One segment above the trusted tip and without a body part is reported for both reasons. */
    @Test
    void aSegmentWithBothReasonsIsReportedForBoth() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        long tip = gaps.getFirst()[1] - 2;
        StateHistoryImport.Report report = StateHistoryImport.run(new StateHistoryImport.Request(archive(node),
                StateHistorySource.local(archive(replay)), StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(),
                trust(tip), gaps, directory.resolve("work"), 2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES,
                true), message -> { });
        assertThat(report.aboveTip()).hasSize(1);
        assertThat(report.withoutBodies()).contains(report.aboveTip().getFirst());
        assertThat(report.segments()).isEmpty();
        assertThat(report.whyUncovered()).containsExactlyInAnyOrder(StateHistoryImport.Report.Uncovered.ABOVE_TIP,
                StateHistoryImport.Report.Uncovered.NO_BODY_PART);
    }

    /** F1:the segments over a gap are checked as one contiguous run, from one base, not one base per segment. */
    @Test
    void aContiguousRunIsCheckedFromOneBase() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        List<String> overlapping = new ArrayList<>();
        try (Stream<Path> listed = Files.list(archive(replay).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                long[] range = StateHistorySegment.parseName(segment.getFileName().toString()).orElseThrow();
                if (range[0] <= gaps.getFirst()[1] && range[1] >= gaps.getFirst()[0]) {
                    overlapping.add(segment.getFileName().toString());
                }
            }
        }
        assertThat(overlapping).hasSizeGreaterThan(3);
        long heights = overlapping.stream().mapToLong(name -> {
            long[] range = StateHistorySegment.parseName(name).orElseThrow();
            return range[1] - range[0] + 1;
        }).sum();
        try (StateHistoryRebuilder rebuilder = rebuilder(StateHistorySource.layered(archive(node),
                StateHistorySource.local(archive(replay))), trust())) {
            assertThat(rebuilder.check(overlapping, List.of(), message -> { })).isEqualTo(heights);
            assertThat(rebuilder.checkBasesForTesting()).isEqualTo(1);
        }
    }

    /** Codex 5: the heights below the gap are only in the source (the node keeps them in a store): still checked. */
    @Test
    void aPrefixOnlyInTheSourceGivesTheBase() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        try (Stream<Path> listed = Files.list(archive(node).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                if (StateHistorySegment.parseName(segment.getFileName().toString()).orElseThrow()[1]
                        < gaps.getFirst()[0]) {
                    StateHistorySegment.deleteTree(segment);
                }
            }
        }
        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps), message -> { });
        assertThat(report.segments()).isNotEmpty().allSatisfy(name ->
                assertThat(StateHistorySegment.parseName(name).orElseThrow()[1]).isGreaterThanOrEqualTo(
                        gaps.getFirst()[0]));
        assertThat(report.uncovered()).isEmpty();
    }

    /**
     * Codex 2: every record of a chunk must lie in the range its manifest entry names: a leading record below
     * {@code first} and a trailing record above {@code last} are each refused on read, naming the record's height.
     */
    @Test
    void aChunkWhoseRecordsDoNotSpanItsManifestRangeIsRefused() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        Path segment = replaySegmentHolding(gaps.getFirst()[0] + 5);
        long[] range = StateHistorySegment.parseName(segment.getFileName().toString()).orElseThrow();
        relabelChanges(segment, range[0] + 1, range[1]);
        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("record of height " + range[0] + ", outside the heights " + (range[0] + 1)
                        + ".." + range[1])
                .satisfies(refusal -> assertThat(((StateHistoryRefusal) refusal).height()).isEqualTo(range[0]));
        assertThat(stagingDirectories()).isEmpty();

        // A trailing record above last.
        segment = replaySegmentHolding(gaps.getFirst()[0] + 5);
        relabelChanges(segment, range[0], range[1] - 1);
        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("record of height " + range[1] + ", outside the heights " + range[0] + ".."
                        + (range[1] - 1))
                .satisfies(refusal -> assertThat(((StateHistoryRefusal) refusal).height()).isEqualTo(range[1]));
        assertThat(stagingDirectories()).isEmpty();
    }

    /** Codex 7: a second import on the same archive is refused while one holds the lock. */
    @Test
    void aSecondImportIsRefusedWhileOneHoldsTheLock() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                archive(node).resolve(StateHistoryImport.LOCK_FILE), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock held = channel.lock()) {
            assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                    .isInstanceOf(StateHistoryImport.Refused.class).hasMessageContaining("another import");
        }
        assertThat(StateHistoryImport.run(request(gaps), message -> { }).segments()).isNotEmpty();
    }

    /** Codex 8: an archive directory holding another chain's object is refused before anything is copied. */
    @Test
    void anArchiveHoldingAnotherChainsObjectIsRefused() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        Path donor = replaySegmentHolding(gaps.getFirst()[0]);
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(donor).orElseThrow());
        byte[] bytes = new StateHistorySegment.Manifest(new StateHistorySegment.ChainIdentity("other-chain",
                manifest.chain().genesisId(), manifest.chain().stateProfile()), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), manifest.stateRoot(), manifest.rows(), manifest.gaps(), manifest.heights(),
                manifest.files()).encode();
        Path foreign = archive(node).resolve("segments")
                .resolve(StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes));
        StateHistorySealerRecoveryTest.copyTree(donor, foreign);
        Files.write(foreign.resolve(StateHistorySegment.MANIFEST), bytes);

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryImport.Refused.class).hasMessageContaining("of chain other-chain");
        assertThat(stagingDirectories()).isEmpty();
        assertThat(foreign).exists();
    }

    /**
     * Codex 4: a directory of a selected object's name that is in the archive but incomplete is not taken as present;
     * the import stops and leaves it for the operator to move away.
     */
    @Test
    void anIncompleteLocalCopyStopsTheImportAndIsLeftInPlace() throws Exception {
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        Path donor = replaySegmentHolding(gaps.getFirst()[0]);
        Path partial = archive(node).resolve("segments").resolve(donor.getFileName());
        StateHistorySealerRecoveryTest.copyTree(donor, partial);
        Files.delete(partial.resolve("changes-0.zst"));
        List<String> before = segmentNames(node);

        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryImport.Refused.class).hasMessageContaining("move it out of the archive");
        assertThat(segmentNames(node)).isEqualTo(before);
        assertThat(partial.resolve(StateHistorySegment.MANIFEST)).exists();

        StateHistorySegment.deleteTree(partial);
        assertThat(StateHistoryImport.run(request(gaps), message -> { }).uncovered()).isEmpty();
    }

    /** Rewrites the changes chunk entry of a one-chunk segment with another range, under a matching name and id. */
    /**
     * D9 (r16a): a snapshot imported brings the shared entry parts it references that the node lacks, each checked
     * against its manifest and installed (with {@code entries/} fsynced) before the snapshot; the node then reads it.
     * A source part that does not match the manifest naming it refuses the import, by the part's path, and installs
     * nothing.
     */
    @Test
    void anImportedSnapshotBringsTheEntryPartsItReferences() throws Exception {
        StateHistorySettings folding = REPLAY.withSnapshots(10, 10);
        StateHistoryFolder folder = replay.store.stateHistoryFolder(folding, StateHistoryArchiveFixture.CHAIN_ID,
                replay.clock::get, () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        for (int pass = 0; pass < 4; pass++) {
            folder.runOnce();
        }
        replay.store.stopStateHistoryFolderForTesting();
        Path replayEntries = archive(replay).resolve(StateHistorySnapshot.ENTRIES);
        String first;
        try (Stream<Path> listed = Files.list(replayEntries)) {
            first = listed.map(path -> path.getFileName().toString()).filter(name -> name.startsWith("1-10-"))
                    .findFirst().orElseThrow();
        }
        List<long[]> gaps = node.queue.gaps(HEIGHTS);
        byte[] original = Files.readAllBytes(replayEntries.resolve(first));
        byte[] damaged = original.clone();
        damaged[damaged.length / 2] ^= 0x04;
        Files.write(replayEntries.resolve(first), damaged);
        List<String> before = segmentNames(node);
        assertThatThrownBy(() -> StateHistoryImport.run(request(gaps), message -> { }))
                .isInstanceOf(StateHistoryRefusal.class).hasMessageContaining("entries/" + first);
        assertThat(segmentNames(node)).isEqualTo(before);
        assertThat(archive(node).resolve(StateHistorySnapshot.ENTRIES).resolve(first)).doesNotExist();

        Files.write(replayEntries.resolve(first), original);
        StateHistoryImport.Report report = StateHistoryImport.run(request(gaps), message -> { });
        assertThat(report.snapshots()).isNotEmpty();
        assertThat(report.entryPartsImported()).contains(first);
        for (String snapshot : report.snapshots()) {
            for (StateHistorySnapshot.EntryPart part : StateHistoryFolderTest.manifest(archive(node)
                    .resolve(StateHistorySnapshot.SNAPSHOTS).resolve(snapshot)).entryParts()) {
                assertThat(Files.readAllBytes(archive(node).resolve(part.path())))
                        .isEqualTo(Files.readAllBytes(archive(replay).resolve(part.path())));
            }
        }
        try (StateHistoryRebuilder rebuilder = rebuilder(StateHistorySource.local(archive(node)), trust())) {
            StateHistoryRebuilder.VerifyReport verified = rebuilder.verify(1, HEIGHTS, message -> { });
            assertThat(verified.passed()).as(verified.failure()).isTrue();
            assertThat(verified.snapshotsVerified()).isNotEmpty();
        }
    }

    /**
     * T7, r16a: a rerun of an import stopped after its entry parts got their names, before {@code entries/} was fsynced,
     * finds the parts present and stages none; it still fsyncs {@code entries/} before renaming a snapshot directory.
     */
    @Test
    void aRerunWithItsEntryPartsAlreadyInPlaceStillFsyncsEntriesBeforeTheSnapshots() throws Exception {
        StateHistorySettings folding = REPLAY.withSnapshots(10, 10);
        StateHistoryFolder folder = replay.store.stateHistoryFolder(folding, StateHistoryArchiveFixture.CHAIN_ID,
                replay.clock::get, () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        for (int pass = 0; pass < 4; pass++) {
            folder.runOnce();
        }
        replay.store.stopStateHistoryFolderForTesting();
        Path entries = Files.createDirectories(archive(node).resolve(StateHistorySnapshot.ENTRIES));
        try (Stream<Path> listed = Files.list(archive(replay).resolve(StateHistorySnapshot.ENTRIES))) {
            for (Path part : listed.filter(path -> StateHistorySnapshot.isEntryPartName(
                    path.getFileName().toString())).toList()) {
                Files.copy(part, entries.resolve(part.getFileName()));
            }
        }
        List<String> fsyncs = new ArrayList<>();
        StateHistoryImport.Report report = StateHistoryImport.run(request(node.queue.gaps(HEIGHTS)), message -> { },
                path -> {
                    fsyncs.add(path.toAbsolutePath().toString());
                    StateHistorySealer.Fsync.DEFAULT.fsync(path);
                });
        assertThat(report.snapshots()).isNotEmpty();
        assertThat(report.entryPartsImported()).isEmpty();
        int entriesSynced = fsyncs.indexOf(entries.toAbsolutePath().toString());
        int snapshotsSynced = fsyncs.indexOf(archive(node).resolve(StateHistorySnapshot.SNAPSHOTS).toAbsolutePath()
                .toString());
        assertThat(entriesSynced).as("entries/ fsynced").isNotNegative();
        assertThat(snapshotsSynced).as("snapshots/ fsynced").isGreaterThan(entriesSynced);
    }

    private static void relabelChanges(Path segment, long first, long last) throws Exception {
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        List<StateHistorySegment.FileEntry> files = new ArrayList<>();
        for (StateHistorySegment.FileEntry file : manifest.files()) {
            files.add(file.changes() ? new StateHistorySegment.FileEntry(file.name(), first, last, file.records(),
                    file.rawBytes(), file.rawSha256(), file.bytes(), file.sha256()) : file);
        }
        assertThat(files.stream().filter(StateHistorySegment.FileEntry::changes)).hasSize(1);
        byte[] bytes = new StateHistorySegment.Manifest(manifest.chain(), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), manifest.stateRoot(), manifest.rows(), manifest.gaps(), manifest.heights(),
                files).encode();
        Path target = segment.resolveSibling(StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes));
        Files.move(segment, target);
        Files.write(target.resolve(StateHistorySegment.MANIFEST), bytes);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryImport.Request request(List<long[]> gaps) {
        return request(gaps, false);
    }

    private StateHistoryImport.Request request(List<long[]> gaps, boolean archiveBodies) {
        return request(gaps, archiveBodies, replay);
    }

    private StateHistoryImport.Request request(List<long[]> gaps, boolean archiveBodies,
                                               StateHistoryTestChain source) {
        return new StateHistoryImport.Request(archive(node), StateHistorySource.local(archive(source)),
                StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(), trust(), gaps, directory.resolve("work"),
                2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES, archiveBodies);
    }

    private StateHistoryRebuilder rebuilder(StateHistorySource source, StateHistoryRebuilder.Trust trust)
            throws IOException {
        return new StateHistoryRebuilder(source, StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(), trust,
                directory.resolve("work"), 2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
    }

    private StateHistoryRebuilder.Trust trust() {
        return trust(HEIGHTS);
    }

    /** The node's header roots, with {@link #forgedRoots} in their place, up to {@code tip}. */
    private StateHistoryRebuilder.Trust trust(long tip) {
        return new StateHistoryRebuilder.Trust() {
            @Override
            public Optional<byte[]> stateRoot(long height) {
                if (height < 1 || height > tip) {
                    return Optional.empty();
                }
                return Optional.of(forgedRoots.getOrDefault(height, node.root(height)));
            }

            @Override
            public long tipHeight() {
                return tip;
            }

            @Override
            public String describe() {
                return "the node";
            }
        };
    }

    private String genesis() {
        return HexFormat.of().formatHex(node.store.stateCommitmentIdentity().genesisId());
    }

    private String profile() {
        return node.store.stateCommitmentIdentity().profile().id();
    }

    private Path replaySegmentHolding(long height) throws IOException {
        try (Stream<Path> listed = Files.list(archive(replay).resolve("segments"))) {
            return listed.filter(path -> StateHistorySegment.parseName(path.getFileName().toString())
                    .map(range -> range[0] <= height && range[1] >= height).orElse(false)).findFirst().orElseThrow();
        }
    }

    private List<String> segmentNames(StateHistoryTestChain chain) throws IOException {
        return StateHistorySource.local(archive(chain)).names(StateHistorySource.Kind.SEGMENT).stream().sorted()
                .toList();
    }

    private List<Path> stagingDirectories() throws IOException {
        try (Stream<Path> listed = Files.list(archive(node))) {
            return listed.filter(path -> path.getFileName().toString().startsWith(StateHistoryImport.STAGING_PREFIX))
                    .toList();
        }
    }

    private static Path archive(StateHistoryTestChain chain) {
        return chain.settings.directory(chain.ledgerPath.toString());
    }

    private StateHistoryTestChain open(StateHistoryTestChain chain) {
        closing.add(chain);
        return chain;
    }
}
