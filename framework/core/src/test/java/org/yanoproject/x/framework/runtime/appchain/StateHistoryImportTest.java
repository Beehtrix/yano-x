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

    /** A segment the source holds above the trusted tip is not imported: its roots cannot be checked yet. */
    @Test
    void segmentsAboveTheTrustedTipAreLeftOut() throws Exception {
        List<long[]> gaps = List.of(new long[]{1, HEIGHTS});
        StateHistoryImport.Report report = StateHistoryImport.run(new StateHistoryImport.Request(archive(node),
                StateHistorySource.local(archive(replay)), StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(),
                trust(HEIGHTS - 3), gaps, directory.resolve("work"), 2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES),
                message -> { });
        assertThat(report.aboveTip()).hasSize(1);
        assertThat(report.segments()).noneMatch(name -> StateHistorySegment.parseName(name).orElseThrow()[1]
                > HEIGHTS - 3);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryImport.Request request(List<long[]> gaps) {
        return new StateHistoryImport.Request(archive(node), StateHistorySource.local(archive(replay)),
                StateHistoryArchiveFixture.CHAIN_ID, genesis(), profile(), trust(), gaps, directory.resolve("work"),
                2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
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
