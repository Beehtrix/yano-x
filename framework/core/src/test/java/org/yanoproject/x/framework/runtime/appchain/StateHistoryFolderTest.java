package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D5, D6, D7: folding snapshots from sealed segments (genesis base, chained bases, content equal to the state
 * at the height), retention, a fold abandoned at any step and redone with identical rows, the folder thread stopping
 * mid-fold, and failures reported as {@code DEGRADED}.
 */
@Timeout(180)
class StateHistoryFolderTest {
    static final StateHistorySettings SETTINGS = StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900)
            .withSnapshots(10, 2);

    @TempDir
    Path directory;

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (int index = closing.size() - 1; index >= 0; index--) {
            closing.get(index).close();
        }
    }

    @Test
    void foldsFromTheEmptyTrieThenFromThePreviousSnapshot() throws Exception {
        StateHistoryTestChain chain = chain("folds", SETTINGS);
        chain.commitPayments(25, 6, new Random(5));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE);

        folder.runOnce();
        List<Path> snapshots = snapshots(chain);
        assertThat(snapshots).hasSize(1);
        StateHistorySnapshot.Manifest first = manifest(snapshots.get(0));
        assertThat(first.height()).isEqualTo(10);
        assertThat(first.base()).isEqualTo(StateHistorySnapshot.Base.EMPTY);
        assertThat(first.stateRoot()).isEqualTo(chain.root(10));
        assertThat(entries(snapshots.get(0))).isEqualTo(hex(chain.stateAt(10)));
        assertThat(first.rows()).isEqualTo(chain.stateAt(10).size());

        folder.runOnce();
        snapshots = snapshots(chain);
        assertThat(snapshots).hasSize(2);
        StateHistorySnapshot.Manifest second = manifest(snapshots.get(1));
        assertThat(second.height()).isEqualTo(20);
        assertThat(second.base()).isEqualTo(new StateHistorySnapshot.Base(10,
                StateHistorySnapshot.idOf(snapshots.get(0).getFileName().toString())));
        assertThat(entries(snapshots.get(1))).isEqualTo(hex(chain.stateAt(20)));

        // Height 30 is not sealed yet: no fold, and the status says why.
        folder.runOnce();
        assertThat(snapshots(chain)).hasSize(2);
        assertThat(folder.waiting()).contains("waiting for height 30 to be sealed");
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", "OK");
        folder.addStatus(status);
        assertThat(status).containsEntry("state", "OK").containsEntry("newestSnapshotHeight", 20L)
                .containsEntry("newestSnapshotVerified", false).containsEntry("snapshots", 2)
                .containsEntry("folds", 2L).containsEntry("lastFoldHeight", 20L);
        assertThat((String) status.get("foldWaiting")).contains("height 30");
    }

    /** A gap in the segments below the next snapshot height stops folds and is named. */
    @Test
    void aMissingSegmentHoldsTheFoldAndIsNamed() throws Exception {
        StateHistoryTestChain chain = chain("gap", SETTINGS);
        chain.commitPayments(16, 2, new Random(6));
        chain.sealer().runOnce();
        Path segments = chain.settings.directory(chain.ledgerPath.toString()).resolve("segments");
        try (Stream<Path> listed = Files.list(segments)) {
            Path second = listed.filter(path -> path.getFileName().toString().startsWith("6-")).findFirst()
                    .orElseThrow();
            StateHistorySegment.deleteTree(second);
        }
        StateHistoryFolder folder = folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        assertThat(snapshots(chain)).isEmpty();
        assertThat(folder.waiting()).contains("height 6 is in no present segment");
    }

    /**
     * D5, D7: beyond {@code snapshot-keep} a folded snapshot is deleted, but never the newest verified snapshot or
     * the one below it, and never a snapshot not folded here.
     */
    @Test
    void retentionKeepsTheNewestTheVerifiedPairAndPinnedBases() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(5, 2);
        StateHistoryTestChain chain = chain("retention", settings);
        chain.commitPayments(40, 2, new Random(7));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, settings, StateHistoryFolder.Faults.NONE);
        folder.runOnce(); // 5
        folder.runOnce(); // 10
        folder.runOnce(); // 15
        assertThat(heights(chain)).containsExactly(10L, 15L);
        // 10 is verified; 15's fold made it from 10.
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        String ten = name(chain, 10);
        source.mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, ten,
                "{}".getBytes(StandardCharsets.UTF_8));
        // 15 is replaced by a copy not folded here: a pinned base, as an imported snapshot is.
        pin(chain, 15);
        for (int pass = 0; pass < 5; pass++) {
            folder.runOnce(); // 20, 25, 30, 35, 40
        }
        // Newest two (35, 40), the newest verified (10), the snapshot below it (none left: 5 is gone), the pin (15).
        assertThat(heights(chain)).containsExactly(10L, 15L, 35L, 40L);
        Map<String, Object> status = new LinkedHashMap<>();
        folder.addStatus(status);
        assertThat(status).containsEntry("newestSnapshotHeight", 40L).containsEntry("snapshots", 4)
                .containsEntry("deletedSnapshots", 4L);

        // Once 35 is verified, 10 goes; 15 stays pinned; 35's predecessor 15 is kept anyway.
        source.mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, name(chain, 35),
                "{}".getBytes(StandardCharsets.UTF_8));
        folder.runOnce();
        assertThat(heights(chain)).containsExactly(15L, 35L, 40L);
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, ten)).isFalse();
    }

    /**
     * D5 (T6 fold crash): a fold stopped after any step leaves no snapshot under a final name, or the finished one;
     * the redo makes the same snapshot, byte for byte, as a fold never stopped.
     */
    @Test
    void anAbandonedFoldIsRedoneWithIdenticalRows() throws Exception {
        StateHistoryTestChain clean = chain("clean", SETTINGS);
        clean.commitPayments(12, 8, new Random(8));
        clean.sealer().runOnce();
        folder(clean, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
        List<Path> expected = snapshots(clean);
        assertThat(expected).hasSize(1);

        for (StateHistoryFolder.Step step : StateHistoryFolder.Step.values()) {
            StateHistoryTestChain chain = chain("crash-" + step, SETTINGS);
            chain.commitPayments(12, 8, new Random(8));
            chain.sealer().runOnce();
            StateHistoryFolder crashing = chain.store.stateHistoryFolder(SETTINGS, "state-history",
                    chain.clock::get, at -> {
                        if (at == step) {
                            throw new IOException("injected stop at " + at);
                        }
                    });
            assertThatThrownBy(crashing::runOnce).hasMessageContaining("injected stop at " + step);
            chain.store.stopStateHistoryFolderForTesting();
            // A temporary directory a stop left behind is deleted at the next start.
            Files.createDirectories(chain.settings.directory(chain.ledgerPath.toString())
                    .resolve(StateHistorySnapshot.SNAPSHOTS).resolve(StateHistorySnapshot.TEMP_PREFIX + "10-left"));
            folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
            List<Path> redone = snapshots(chain);
            assertThat(redone).as("after a stop at %s", step).hasSize(1);
            assertThat(redone.get(0).getFileName()).isEqualTo(expected.get(0).getFileName());
            assertThat(Files.readAllBytes(redone.get(0).resolve(StateHistorySnapshot.MANIFEST)))
                    .isEqualTo(Files.readAllBytes(expected.get(0).resolve(StateHistorySnapshot.MANIFEST)));
            try (Stream<Path> listed = Files.list(redone.get(0).getParent())) {
                assertThat(listed.map(path -> path.getFileName().toString()))
                        .noneMatch(name -> name.startsWith(StateHistorySnapshot.TEMP_PREFIX));
            }
        }
    }

    /** D6: the folder thread stops mid-fold when the ledger closes; the fold is abandoned and nothing is left. */
    @Test
    void closingTheLedgerStopsAFoldInProgress() throws Exception {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("lifecycle"), SETTINGS);
        chain.commitPayments(12, 4, new Random(9));
        chain.sealer().runOnce();
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch never = new CountDownLatch(1);
        StateHistoryFolder folder = chain.store.stateHistoryFolder(SETTINGS, "state-history", chain.clock::get,
                step -> {
                    if (step == StateHistoryFolder.Step.DELTA_BUILT) {
                        reached.countDown();
                        never.await();
                    }
                });
        folder.start("state-history");
        assertThat(reached.await(60, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        chain.close();
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(30);
        assertThat(snapshots(chain)).isEmpty();
    }

    /** D6: a failing fold is reported as {@code DEGRADED} and retried; commits go on. */
    @Test
    void aFailingFoldIsDegradedAndCommitsGoOn() throws Exception {
        StateHistoryTestChain chain = chain("failing", SETTINGS);
        chain.commitPayments(12, 2, new Random(10));
        chain.sealer().runOnce();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(SETTINGS, "state-history", chain.clock::get,
                step -> {
                    throw new IOException("disk full");
                });
        folder.start("state-history");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (folder.foldFailure() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(folder.foldFailure()).contains("disk full");
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", "OK");
        folder.addStatus(status);
        assertThat(status).containsEntry("state", "DEGRADED");
        assertThat((String) status.get("foldFailure")).contains("disk full");
        chain.commitPayments(3, 2, new Random(11));
        assertThat(chain.store.tipHeight()).isEqualTo(15);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryTestChain chain(String name, StateHistorySettings settings) {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve(name), settings);
        closing.add(chain);
        return chain;
    }

    private static StateHistoryFolder folder(StateHistoryTestChain chain, StateHistorySettings settings,
                                             StateHistoryFolder.Faults faults) {
        return chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get, faults);
    }

    static Path archive(StateHistoryTestChain chain) {
        return chain.settings.directory(chain.ledgerPath.toString());
    }

    /** The snapshot directories, by height. */
    static List<Path> snapshots(StateHistoryTestChain chain) throws IOException {
        Path snapshots = archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS);
        if (!Files.isDirectory(snapshots)) {
            return List.of();
        }
        try (Stream<Path> listed = Files.list(snapshots)) {
            return listed.filter(path -> StateHistorySnapshot.parseName(path.getFileName().toString()).isPresent())
                    .sorted((a, b) -> Long.compare(height(a), height(b))).toList();
        }
    }

    private static List<Long> heights(StateHistoryTestChain chain) throws IOException {
        return snapshots(chain).stream().map(StateHistoryFolderTest::height).toList();
    }

    private static long height(Path snapshot) {
        return Long.parseLong(snapshot.getFileName().toString().split("-")[0]);
    }

    private static String name(StateHistoryTestChain chain, long height) throws IOException {
        return snapshots(chain).stream().filter(path -> height(path) == height).findFirst().orElseThrow()
                .getFileName().toString();
    }

    static StateHistorySnapshot.Manifest manifest(Path snapshot) throws IOException {
        return StateHistorySnapshot.readManifest(snapshot.getFileName().toString(),
                Files.readAllBytes(snapshot.resolve(StateHistorySnapshot.MANIFEST)));
    }

    /** Every entry of a snapshot, in file order, as hex. */
    static Map<String, String> entries(Path snapshot) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        try (StateHistoryParquet parquet = StateHistoryParquet.open(snapshot,
                StateHistorySettings.DEFAULTS.memoryLimitBytes(), snapshot.getParent().resolve(".test-duckdb-tmp"))) {
            for (StateHistorySnapshot.Part part : manifest(snapshot).parts()) {
                parquet.readEntries(snapshot.resolve(part.name()), (key, value) ->
                        entries.put(java.util.HexFormat.of().formatHex(key), java.util.HexFormat.of().formatHex(value)));
            }
        }
        return entries;
    }

    static Map<String, String> hex(TreeMap<byte[], byte[]> state) {
        Map<String, String> entries = new LinkedHashMap<>();
        state.forEach((key, value) -> entries.put(java.util.HexFormat.of().formatHex(key),
                java.util.HexFormat.of().formatHex(value)));
        return entries;
    }

    /** Replaces the snapshot of {@code height} by the same entries under a manifest with no base: a pinned base. */
    static void pin(StateHistoryTestChain chain, long height) throws IOException {
        Path snapshot = snapshots(chain).stream().filter(path -> height(path) == height).findFirst().orElseThrow();
        StateHistorySnapshot.Manifest folded = manifest(snapshot);
        StateHistorySnapshot.Manifest pinned = new StateHistorySnapshot.Manifest(folded.chain(), folded.height(),
                folded.stateRoot(), null, folded.rows(), folded.parts());
        byte[] bytes = pinned.encode();
        Files.write(snapshot.resolve(StateHistorySnapshot.MANIFEST), bytes);
        Files.move(snapshot, snapshot.resolveSibling(StateHistorySnapshot.directoryName(height, bytes)));
        assertThat(Arrays.equals(bytes, folded.encode())).isFalse();
    }
}
