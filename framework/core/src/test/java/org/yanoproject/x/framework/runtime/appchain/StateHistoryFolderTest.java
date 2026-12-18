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
        // The state parts hold every live key but the per-block entries, which the entry parts hold, one a height.
        assertThat(first.rows()).isEqualTo(chain.stateAt(10).size() - 10);
        assertThat(first.entryParts()).singleElement().satisfies(part -> {
            assertThat(part.from()).isEqualTo(1);
            assertThat(part.to()).isEqualTo(10);
            assertThat(part.rows()).isEqualTo(10);
        });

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
     * D5, D7: beyond {@code snapshot-keep} a snapshot is deleted, folded here or not, but never the newest verified
     * snapshot or its predecessor, which is the base its manifest names even when another snapshot has its height.
     */
    @Test
    void retentionKeepsTheNewestAndTheVerifiedSnapshotWithItsBase() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(5, 2);
        StateHistoryTestChain chain = chain("retention", settings);
        chain.commitPayments(40, 2, new Random(7));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, settings, StateHistoryFolder.Faults.NONE);
        folder.runOnce(); // 5
        folder.runOnce(); // 10
        folder.runOnce(); // 15
        assertThat(heights(chain)).containsExactly(10L, 15L);
        String ten = name(chain, 10);
        String fifteen = name(chain, 15);
        // 15 is verified; it was folded from 10. A copy of 10 under another manifest sits beside it.
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        source.mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, fifteen,
                "{}".getBytes(StandardCharsets.UTF_8));
        String copy = copyWithoutBase(chain, 10);
        for (int pass = 0; pass < 5; pass++) {
            folder.runOnce(); // 20, 25, 30, 35, 40
        }
        // Newest two (35, 40), the newest verified (15) and the base it names (10). The copy was not folded here:
        // it is a sole copy, which stays while no store holds it (D7 rule 1).
        assertThat(names(chain)).containsExactlyInAnyOrder(ten, copy, fifteen, name(chain, 35), name(chain, 40));
        Map<String, Object> status = new LinkedHashMap<>();
        folder.addStatus(status);
        assertThat(status).containsEntry("newestSnapshotHeight", 40L).containsEntry("snapshots", 5);

        // Once 40 is verified, 10 and 15 go; 35 is 40's base; the copy stays.
        source.mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, name(chain, 40),
                "{}".getBytes(StandardCharsets.UTF_8));
        folder.runOnce();
        assertThat(names(chain)).containsExactlyInAnyOrder(copy, name(chain, 35), name(chain, 40));
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, fifteen)).isFalse();
    }

    /**
     * D5, D7: an archive that does not start at height 1 keeps its oldest good snapshot, the base its covered
     * interval starts from, whoever folded it; here a snapshot folded on another node and copied in.
     */
    @Test
    void anArchiveNotStartingAtGenesisKeepsItsBase() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(5, 2);
        StateHistoryTestChain chain = chain("pinned", settings);
        chain.commitPayments(40, 2, new Random(12));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, settings, StateHistoryFolder.Faults.NONE);
        folder.runOnce(); // 5
        folder.runOnce(); // 10
        // As on a node whose archive starts at 11: the segments below are gone, and 10 is a folded snapshot that
        // came with it.
        Path base = archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS).resolve(name(chain, 10));
        Path copied = Files.createDirectories(directory.resolve("from-another-node"));
        try (Stream<Path> files = Files.list(base)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Files.copy(file, copied.resolve(file.getFileName()));
            }
        }
        for (Path snapshot : snapshots(chain)) {
            StateHistorySegment.deleteTree(snapshot);
        }
        try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                if (StateHistorySegment.parseName(segment.getFileName().toString())
                        .map(range -> range[1] <= 10).orElse(false)) {
                    StateHistorySegment.deleteTree(segment);
                }
            }
        }
        Files.move(copied, base);
        assertThat(manifest(base).folded()).isTrue();

        for (int pass = 0; pass < 7; pass++) {
            folder.runOnce(); // 15 .. 40
        }
        assertThat(heights(chain)).as("the base 10 stays; the newest two").containsExactly(10L, 35L, 40L);
        assertThat(manifest(snapshots(chain).getLast()).height()).isEqualTo(40);
        assertThat(entries(snapshots(chain).getLast())).isEqualTo(hex(chain.stateAt(40)));
    }

    /**
     * D5, D7: the first good snapshot after every gap in the segments is kept, not only the oldest: here segments
     * 6..10 are lost, so snapshot 10 starts the covered interval 11..40.
     */
    @Test
    void theFirstSnapshotAfterEveryGapIsKept() throws Exception {
        StateHistorySettings folding = SETTINGS.withSnapshots(5, 10);
        StateHistoryTestChain chain = chain("gaps", folding);
        chain.commitPayments(40, 2, new Random(16));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, folding, StateHistoryFolder.Faults.NONE);
        for (int pass = 0; pass < 8; pass++) {
            folder.runOnce(); // 5 .. 40
        }
        chain.store.stopStateHistoryFolderForTesting();
        for (long height : new long[]{15, 20, 25, 35}) {
            StateHistorySegment.deleteTree(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS)
                    .resolve(name(chain, height)));
        }
        try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                if (segment.getFileName().toString().startsWith("6-10-")) {
                    StateHistorySegment.deleteTree(segment);
                }
            }
        }
        assertThat(heights(chain)).containsExactly(5L, 10L, 30L, 40L);

        StateHistorySettings keepTwo = SETTINGS.withSnapshots(5, 2);
        folder(chain, keepTwo, StateHistoryFolder.Faults.NONE).runOnce();

        assertThat(heights(chain)).as("10 follows the gap 6..10; 30 and 40 are the newest two")
                .containsExactly(10L, 30L, 40L);
    }

    /**
     * D6: the free-space check runs by bytes as well as by rows: a few large values in small segments are far fewer
     * than 4096 rows, and the fold is still abandoned when the space runs out.
     */
    @Test
    void largeValuesInSmallSegmentsAreCheckedForSpace() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(10, 2);
        StateHistoryTestChain chain = chain("large-space", settings);
        Random random = new Random(17);
        for (int height = 1; height <= 12; height++) {
            Map<byte[], byte[]> writes = new TreeMap<>(Arrays::compareUnsigned);
            byte[] value = new byte[2 << 20];
            random.nextBytes(value);
            writes.put(("big/" + height).getBytes(StandardCharsets.UTF_8), value);
            writes.put(("small/" + height).getBytes(StandardCharsets.UTF_8), new byte[]{(byte) height});
            chain.commit(writes);
        }
        chain.sealer().runOnce();
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                () -> checks.incrementAndGet() == 1 ? Long.MAX_VALUE : 0, StateHistoryFolder.Faults.NONE);

        assertThatThrownBy(folder::runOnce).isInstanceOf(IOException.class).hasMessageContaining("min-free-mb");

        assertThat(checks.get()).isGreaterThan(1);
        assertThat(snapshots(chain)).isEmpty();
        try (Stream<Path> listed = Files.list(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS))) {
            assertThat(listed.toList()).isEmpty();
        }
    }

    /**
     * Scans parse each manifest once: a second scan parses nothing, a new segment is parsed once, while presence and
     * markers are read fresh every time.
     */
    @Test
    void aSecondScanParsesNoManifestAgain() throws Exception {
        StateHistoryTestChain chain = chain("cached", SETTINGS);
        chain.commitPayments(22, 2, new Random(18));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        StateHistorySegment.ChainIdentity identity = StateHistorySegment.ChainIdentity.of("state-history",
                chain.store.stateCommitmentIdentity());
        StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();

        StateHistoryArchiveView first = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(first.segments()).hasSize(4);
        assertThat(first.snapshots()).hasSize(1);
        assertThat(manifests.parses()).isEqualTo(5);
        String snapshot = first.snapshots().get(0).name();
        assertThat(first.snapshots().get(0).verified()).isFalse();

        source.mark(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, snapshot,
                "{}".getBytes(StandardCharsets.UTF_8));
        StateHistoryArchiveView second = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(manifests.parses()).as("nothing parsed again").isEqualTo(5);
        assertThat(second.snapshots().get(0).verified()).as("markers are read fresh").isTrue();
        assertThat(second.cover(0, 20).pieces()).hasSize(4);

        chain.commitPayments(5, 2, new Random(19));
        sealer.runOnce();
        StateHistoryArchiveView third = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(third.segments()).hasSize(5);
        assertThat(manifests.parses()).as("only the new segment").isEqualTo(6);

        // A part that goes missing is seen at once, though its manifest is not parsed again.
        Path segment = archive(chain).resolve("segments").resolve(third.segments().get(0).name());
        Path part = segment.resolve(third.segments().get(0).files().get(0).name());
        byte[] bytes = Files.readAllBytes(part);
        Files.delete(part);
        StateHistoryArchiveView fourth = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(fourth.segments()).hasSize(4);
        assertThat(fourth.problems()).anyMatch(problem -> problem.contains("is incomplete"));
        Files.write(part, bytes);
        assertThat(StateHistoryArchiveView.scan(source, identity, manifests).segments()).hasSize(5);
        assertThat(manifests.parses()).isEqualTo(6);
    }

    /**
     * cover() in one sweep picks the same pieces as choosing, at each height, the segment holding it that reaches
     * furthest: overlapping, nested and duplicate segments, gaps, and ranges starting anywhere.
     */
    @Test
    void coverPicksTheFurthestReachingSegmentAtEachHeight() {
        Random random = new Random(21);
        for (int trial = 0; trial < 500; trial++) {
            List<StateHistoryArchiveView.Segment> segments = new ArrayList<>();
            int count = 1 + random.nextInt(12);
            for (int index = 0; index < count; index++) {
                long from = 1 + random.nextInt(60);
                long to = from + random.nextInt(15);
                segments.add(new StateHistoryArchiveView.Segment(from + "-" + to + "-" + index, from, to, 0,
                        List.of()));
            }
            StateHistoryArchiveView view = StateHistoryArchiveView.ofSegments(
                    new LocalStateHistorySource(directory), segments);
            long after = random.nextInt(40);
            long to = after + 1 + random.nextInt(50);
            StateHistoryArchiveView.Cover cover = view.cover(after, to);
            // The reference: at each height, scan every segment.
            List<String> expected = new ArrayList<>();
            long gap = -1;
            long height = after + 1;
            while (height <= to) {
                StateHistoryArchiveView.Segment best = null;
                for (StateHistoryArchiveView.Segment segment : view.segments()) {
                    if (segment.from() <= height && segment.to() >= height
                            && (best == null || segment.to() > best.to())) {
                        best = segment;
                    }
                }
                if (best == null) {
                    gap = height;
                    break;
                }
                long end = Math.min(best.to(), to);
                expected.add(best.name() + ":" + height + ".." + end);
                height = end + 1;
            }
            assertThat(cover.pieces().stream().map(piece -> piece.segment().name() + ":" + piece.from() + ".."
                    + piece.to()).toList()).as("trial %d", trial).isEqualTo(expected);
            assertThat(cover.gapAt()).as("trial %d", trial).isEqualTo(gap);
        }
    }

    /**
     * A cached manifest that is deleted or truncated while its files keep their sizes is read again: the segment is
     * reported, cover() shows the gap, and retention keeps the snapshot the gap now pins.
     */
    @Test
    void aDeletedOrTruncatedCachedManifestIsReadAgain() throws Exception {
        for (boolean truncate : new boolean[]{false, true}) {
            StateHistorySettings settings = SETTINGS.withSnapshots(10, 1);
            StateHistoryTestChain chain = chain("manifest-" + (truncate ? "truncated" : "deleted"), settings);
            chain.commitPayments(32, 2, new Random(23));
            chain.sealer().runOnce();
            StateHistoryFolder folder = folder(chain, settings, StateHistoryFolder.Faults.NONE);
            folder.runOnce(); // 10
            folder.runOnce(); // 20; 10 is beyond snapshot-keep
            assertThat(heights(chain)).containsExactly(20L);
            LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
            StateHistorySegment.ChainIdentity identity = StateHistorySegment.ChainIdentity.of("state-history",
                    chain.store.stateCommitmentIdentity());
            StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
            assertThat(StateHistoryArchiveView.scan(source, identity, manifests).cover(0, 20).complete()).isTrue();

            Path manifest;
            try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
                manifest = listed.filter(path -> path.getFileName().toString().startsWith("11-15-")).findFirst()
                        .orElseThrow().resolve(StateHistorySegment.MANIFEST);
            }
            if (truncate) {
                byte[] bytes = Files.readAllBytes(manifest);
                Files.write(manifest, Arrays.copyOf(bytes, bytes.length / 2));
            } else {
                Files.delete(manifest);
            }

            StateHistoryArchiveView view = StateHistoryArchiveView.scan(source, identity, manifests);
            assertThat(view.problems()).as(truncate ? "truncated" : "deleted")
                    .anyMatch(problem -> problem.startsWith("segment 11-15-") && problem.contains("unreadable"));
            assertThat(view.cover(0, 20).gapAt()).isEqualTo(11);

            folder.runOnce(); // 30 from 20; 20 now starts the interval above the gap
            assertThat(heights(chain)).as(truncate ? "truncated" : "deleted").containsExactly(20L, 30L);
            chain.store.stopStateHistoryFolderForTesting();
        }
    }

    /** A manifest that could not be read is not remembered as such: once repaired, the next scan reads it. */
    @Test
    void aRepairedManifestIsReadOnTheNextScan() throws Exception {
        StateHistoryTestChain chain = chain("repaired", SETTINGS);
        chain.commitPayments(12, 2, new Random(20));
        chain.sealer().runOnce();
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        StateHistorySegment.ChainIdentity identity = StateHistorySegment.ChainIdentity.of("state-history",
                chain.store.stateCommitmentIdentity());
        StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
        Path manifest;
        try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
            manifest = listed.filter(path -> path.getFileName().toString().startsWith("6-10-")).findFirst()
                    .orElseThrow().resolve(StateHistorySegment.MANIFEST);
        }
        byte[] original = Files.readAllBytes(manifest);
        Files.writeString(manifest, "{ not a manifest");

        StateHistoryArchiveView broken = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(broken.segments()).hasSize(1);
        assertThat(broken.problems()).anyMatch(problem -> problem.contains("is unreadable"));
        assertThat(broken.cover(0, 10).gapAt()).isEqualTo(6);

        Files.write(manifest, original);
        StateHistoryArchiveView repaired = StateHistoryArchiveView.scan(source, identity, manifests);
        assertThat(repaired.segments()).hasSize(2);
        assertThat(repaired.problems()).isEmpty();
        assertThat(repaired.cover(0, 10).complete()).isTrue();
        assertThat(manifests.parses()).as("2 first, then the repaired one again").isEqualTo(3);
    }

    /**
     * D6: free space is checked again once the snapshot's last part is written, before the rename: a fold whose
     * files took the volume below {@code min-free-mb} is abandoned and its files deleted.
     */
    @Test
    void freeSpaceIsCheckedAgainBeforeTheRename() throws Exception {
        StateHistoryTestChain chain = chain("before-rename", SETTINGS);
        chain.commitPayments(12, 2, new Random(22));
        chain.sealer().runOnce();
        java.util.concurrent.atomic.AtomicBoolean low = new java.util.concurrent.atomic.AtomicBoolean();
        List<StateHistoryFolder.Step> steps = new java.util.concurrent.CopyOnWriteArrayList<>();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(SETTINGS, "state-history", chain.clock::get,
                () -> low.get() ? 0 : Long.MAX_VALUE, step -> {
                    steps.add(step);
                    if (step == StateHistoryFolder.Step.DELTA_BUILT) {
                        low.set(true); // the merge and the parts use up the space
                    }
                });

        assertThatThrownBy(folder::runOnce).isInstanceOf(IOException.class).hasMessageContaining("min-free-mb");

        assertThat(steps).containsExactly(StateHistoryFolder.Step.DELTA_BUILT);
        assertThat(snapshots(chain)).isEmpty();
        try (Stream<Path> listed = Files.list(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS))) {
            assertThat(listed.toList()).as("the written parts are deleted").isEmpty();
        }
        chain.store.stopStateHistoryFolderForTesting();
        folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
        assertThat(heights(chain)).containsExactly(10L);
    }

    /**
     * D6: the stop and free-space check runs before each segment is read, so a fold over many segments that wrote
     * no rows stops before its delta is built.
     */
    @Test
    void aFoldOverEmptySegmentsStopsBeforeReadingThem() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(40, 2);
        StateHistoryTestChain chain = chain("empty-segments", settings);
        for (int height = 1; height <= 40; height++) {
            chain.commit(new TreeMap<>(Arrays::compareUnsigned));
        }
        chain.sealer().runOnce();
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        List<StateHistoryFolder.Step> steps = new java.util.concurrent.CopyOnWriteArrayList<>();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                () -> checks.incrementAndGet() == 1 ? Long.MAX_VALUE : 0, steps::add);

        assertThatThrownBy(folder::runOnce).isInstanceOf(IOException.class).hasMessageContaining("min-free-mb");

        assertThat(steps).as("stopped while reading the segments").isEmpty();
        assertThat(checks.get()).isEqualTo(2);
        assertThat(snapshots(chain)).isEmpty();
    }

    /** D7: bad snapshots do not count towards snapshot-keep and a bad folded one is deleted. */
    @Test
    void badSnapshotsAreNotKeptAndTheFoldedOnesAreDeleted() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(5, 2);
        StateHistoryTestChain chain = chain("bad", settings);
        chain.commitPayments(25, 2, new Random(13));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, settings, StateHistoryFolder.Faults.NONE);
        for (int pass = 0; pass < 5; pass++) {
            folder.runOnce(); // 5 .. 25
        }
        assertThat(heights(chain)).containsExactly(20L, 25L);
        String bad = name(chain, 25);
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        source.mark(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, bad,
                "{}".getBytes(StandardCharsets.UTF_8));

        String twenty = name(chain, 20);
        folder.runOnce();

        assertThat(names(chain)).as("the bad 25 is deleted; it did not count towards the two kept")
                .containsExactly(twenty);
        assertThat(source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, bad)).isFalse();
        folder.runOnce();
        assertThat(heights(chain)).as("25 is folded again from 20").containsExactly(20L, 25L);
    }

    /**
     * D5: a directory under the fold's final name that the scan does not count (here a part is missing) is
     * replaced by the fresh snapshot; otherwise every pass would fold the same height again.
     */
    @Test
    void aDamagedSnapshotUnderTheFinalNameIsReplaced() throws Exception {
        StateHistoryTestChain chain = chain("damaged", SETTINGS);
        chain.commitPayments(12, 2, new Random(14));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        Path snapshot = snapshots(chain).get(0);
        String name = snapshot.getFileName().toString();
        Files.delete(snapshot.resolve(manifest(snapshot).parts().get(0).name()));
        assertThat(StateHistoryArchiveView.scan(new LocalStateHistorySource(archive(chain)),
                StateHistorySegment.ChainIdentity.of("state-history", chain.store.stateCommitmentIdentity()))
                .snapshots()).isEmpty();

        folder.runOnce();

        assertThat(snapshots(chain)).hasSize(1);
        assertThat(snapshots(chain).get(0).getFileName().toString()).isEqualTo(name);
        assertThat(entries(snapshots(chain).get(0))).isEqualTo(hex(chain.stateAt(10)));
        try (Stream<Path> listed = Files.list(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS))) {
            assertThat(listed.map(path -> path.getFileName().toString()))
                    .noneMatch(entry -> entry.startsWith(StateHistorySnapshot.TEMP_PREFIX));
        }
    }

    /**
     * D6: below {@code min-free-mb} on the archive volume a fold is not started, and one in progress is abandoned
     * at its next stop check with its files deleted; the folder reports it and retries.
     */
    @Test
    void aFoldNeedsFreeSpaceOnTheArchiveVolume() throws Exception {
        StateHistorySettings settings = SETTINGS.withSnapshots(10, 2);
        StateHistoryTestChain chain = chain("space", settings);
        Map<byte[], byte[]> accounts = new TreeMap<>(Arrays::compareUnsigned);
        for (int account = 0; account < 6_000; account++) {
            accounts.put(("account/" + account).getBytes(StandardCharsets.UTF_8), new byte[16]);
        }
        chain.commit(accounts);
        chain.commitPayments(11, 2, new Random(15));
        chain.sealer().runOnce();
        long plenty = Long.MAX_VALUE;
        java.util.concurrent.atomic.AtomicLong free = new java.util.concurrent.atomic.AtomicLong(0);
        StateHistoryFolder low = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                free::get, StateHistoryFolder.Faults.NONE);

        assertThatThrownBy(low::runOnce).isInstanceOf(IOException.class).hasMessageContaining("min-free-mb");
        assertThat(snapshots(chain)).isEmpty();
        chain.store.stopStateHistoryFolderForTesting();

        // Enough space when the fold starts, too little at the first stop check.
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        StateHistoryFolder midway = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                () -> checks.incrementAndGet() == 1 ? plenty : 0, StateHistoryFolder.Faults.NONE);
        assertThatThrownBy(midway::runOnce).isInstanceOf(IOException.class).hasMessageContaining("min-free-mb");
        assertThat(checks.get()).isGreaterThan(1);
        assertThat(snapshots(chain)).isEmpty();
        try (Stream<Path> listed = Files.list(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS))) {
            assertThat(listed.toList()).as("the fold's temporary snapshot is deleted").isEmpty();
        }
        assertThat(archive(chain).resolve(StateHistoryFolder.WORK)).doesNotExist();
        chain.store.stopStateHistoryFolderForTesting();

        // The thread reports it as a fold failure and folds once there is space.
        StateHistoryFolder threaded = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                free::get, StateHistoryFolder.Faults.NONE);
        threaded.start("state-history");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (threaded.foldFailure() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(threaded.foldFailure()).contains("min-free-mb");
        free.set(plenty);
        threaded.wake();
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (snapshots(chain).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(heights(chain)).containsExactly(10L);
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

    // ---- per-block entry parts (ADR-076 D5 r16, M8) ---------------------------------------------------------------

    /**
     * T22: each fold writes only its own interval's per-block entries as new shared entry parts and references the
     * earlier ones by path and SHA-256, so a snapshot's own bytes (state parts plus its new entry parts) do not grow
     * with old heights; its state parts hold no per-block entry, and its content is the whole state at its height.
     */
    @Test
    void eachFoldWritesOnlyItsOwnIntervalsEntryParts() throws Exception {
        StateHistoryTestChain chain = chain("entry-parts", SETTINGS);
        chain.commitPayments(60, 3, new Random(41));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, SETTINGS.withSnapshots(10, 10), StateHistoryFolder.Faults.NONE);
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        List<Long> newRows = new ArrayList<>();
        List<String> previous = List.of();
        for (int fold = 1; fold <= 6; fold++) {
            List<String> before = entryPartNames(entries);
            folder.runOnce();
            Path snapshot = snapshots(chain).getLast();
            StateHistorySnapshot.Manifest manifest = manifest(snapshot);
            assertThat(manifest.height()).isEqualTo(10L * fold);
            List<String> referenced = manifest.entryParts().stream().map(StateHistorySnapshot.EntryPart::name)
                    .toList();
            assertThat(referenced.subList(0, previous.size())).as("the earlier parts, by name, then the new ones")
                    .isEqualTo(previous);
            List<String> written = new ArrayList<>(entryPartNames(entries));
            written.removeAll(before);
            assertThat(referenced.subList(previous.size(), referenced.size())).containsExactlyElementsOf(written);
            long rows = manifest.entryParts().stream().filter(part -> written.contains(part.name()))
                    .mapToLong(StateHistorySnapshot.EntryPart::rows).sum();
            newRows.add(rows);
            assertThat(manifest.entryParts().getFirst().from()).isEqualTo(1);
            assertThat(manifest.entryParts().getLast().to()).isEqualTo(10L * fold);
            assertThat(entries(snapshot)).isEqualTo(hex(chain.stateAt(10L * fold)));
            for (StateHistorySnapshot.Part part : manifest.parts()) {
                StateHistoryChunks.Records records = new StateHistoryChunks.Records(StateHistoryChunks.read(
                        snapshot.resolve(part.name()), part.name(), part.rawBytes(), part.rawSha256(),
                        Long.MAX_VALUE));
                while (records.hasNext()) {
                    assertThat(StateHistorySnapshot.isEntryKey(records.nextEntry()[0])).isFalse();
                }
            }
            previous = referenced;
        }
        assertThat(newRows).as("each fold writes the entries of its own 10 heights").containsOnly(10L);
    }

    /**
     * T22, r16a: the single-put check fails the fold, publishing nothing, for a write record with no write under the
     * entry prefix, two of them, a delete of its entry, or a put of another height's {@code blockKey} (also one
     * repeating that height's value). A mutable {@code ~yano/} key outside the prefix is state, not an entry.
     */
    @Test
    void aWriteRecordFailingTheSinglePutCheckFailsTheFold() throws Exception {
        byte[] other = org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .blockKey(3);
        Map<String, java.util.function.LongFunction<Map<byte[], byte[]>>> records = new LinkedHashMap<>();
        records.put("holds no put of its per-block entry", height -> Map.of(bytes("acct/x"), bytes("v")));
        records.put("holds 2 writes", height -> {
            Map<byte[], byte[]> writes = new LinkedHashMap<>();
            writes.put(blockKey(height), bytes("e"));
            writes.put(blockKey(height + 1), bytes("e"));
            return writes;
        });
        records.put("deletes a per-block entry key", height -> {
            Map<byte[], byte[]> writes = new LinkedHashMap<>();
            writes.put(blockKey(height), null);
            return writes;
        });
        records.put("puts a per-block entry key other than its own", height -> Map.of(other, bytes("entry-3")));
        int index = 0;
        for (Map.Entry<String, java.util.function.LongFunction<Map<byte[], byte[]>>> record : records.entrySet()) {
            StateHistoryTestChain chain = chain("single-put-" + index++, SETTINGS);
            chain.commitPayments(6, 2, new Random(43));
            chain.commitExactly(record.getValue().apply(7), List.of());
            chain.commitPayments(3, 2, new Random(44));
            chain.sealer().runOnce();
            StateHistoryFolder folder = folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE);
            assertThatThrownBy(folder::runOnce).as(record.getKey()).isInstanceOf(StateHistoryRefusal.class)
                    .hasMessageContaining("refused at height 7").hasMessageContaining(record.getKey());
            assertThat(snapshots(chain)).as(record.getKey()).isEmpty();
        }

        StateHistoryTestChain chain = chain("mutable-yano-key", SETTINGS);
        chain.commitPayments(6, 2, new Random(45));
        Map<byte[], byte[]> writes = new LinkedHashMap<>();
        writes.put(bytes("~yano/obs/cursor"), bytes("7"));
        chain.commit(writes, List.of());
        chain.commitPayments(3, 2, new Random(46));
        chain.sealer().runOnce();
        folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
        assertThat(entries(snapshots(chain).getFirst())).isEqualTo(hex(chain.stateAt(10)))
                .containsKey(java.util.HexFormat.of().formatHex(bytes("~yano/obs/cursor")));
    }

    /**
     * T22, T6, r16a: a part the base references that is missing holds the fold, as a gap does, and the status names it,
     * when the local segments cannot rewrite it; with its segments present the folder rewrites it in place, with the
     * same bytes, and folds.
     */
    @Test
    void aMissingReferencedPartIsRewrittenFromTheSegmentsOrHoldsTheFold() throws Exception {
        StateHistoryTestChain chain = chain("missing-part", SETTINGS);
        chain.commitPayments(40, 2, new Random(47));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, SETTINGS.withSnapshots(10, 10), StateHistoryFolder.Faults.NONE);
        folder.runOnce(); // 10
        folder.runOnce(); // 20
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        StateHistorySnapshot.EntryPart first = manifest(snapshots(chain).getLast()).entryParts().getFirst();
        Path part = entries.resolve(first.name());
        byte[] original = Files.readAllBytes(part);

        Files.delete(part);
        folder.runOnce(); // 30, after the part is rewritten from segments 1..10
        assertThat(heights(chain)).contains(30L);
        assertThat(Files.readAllBytes(part)).isEqualTo(original);
        assertThat(status(chain, folder)).containsEntry("entryPartsRestored", 1L).doesNotContainKey("entryPartMissing");

        Files.write(part, Arrays.copyOf(original, original.length - 1));
        try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
            for (Path segment : listed.toList()) {
                if (segment.getFileName().toString().startsWith("1-5-")) {
                    StateHistorySegment.deleteTree(segment);
                }
            }
        }
        folder.runOnce();
        assertThat(heights(chain)).doesNotContain(40L);
        assertThat(folder.waiting()).contains(first.path()).contains("appchain history import");
        Map<String, Object> status = status(chain, folder);
        assertThat(status).containsEntry("state", "DEGRADED");
        assertThat((String) status.get("entryPartMissing")).contains(first.path());

        Files.write(part, original);
        folder.runOnce();
        assertThat(heights(chain)).contains(40L);
        assertThat(entries(snapshots(chain).getLast())).isEqualTo(hex(chain.stateAt(40)));
        assertThat(status(chain, folder)).doesNotContainKey("entryPartMissing");
    }

    /** T22, H5, r16a: retention deletes snapshots, never a local entry part; every part any manifest names stays. */
    @Test
    void localEntryPartsSurviveEveryRetentionPass() throws Exception {
        StateHistorySettings keepOne = SETTINGS.withSnapshots(5, 1);
        StateHistoryTestChain chain = chain("entries-kept", keepOne);
        chain.commitPayments(40, 2, new Random(49));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, keepOne, StateHistoryFolder.Faults.NONE);
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        java.util.Set<String> seen = new java.util.TreeSet<>();
        for (int pass = 0; pass < 8; pass++) {
            folder.runOnce();
            seen.addAll(entryPartNames(entries));
            assertThat(entryPartNames(entries)).containsAll(seen);
        }
        assertThat(heights(chain)).hasSizeLessThanOrEqualTo(2).contains(40L);
        assertThat(seen).hasSize(8);
        assertThat(manifest(snapshots(chain).getLast()).entryParts().stream()
                .map(StateHistorySnapshot.EntryPart::name).toList()).containsExactlyInAnyOrderElementsOf(seen);
    }

    /**
     * T7, r16a: a fold stopped after its entry parts have their names, before {@code entries/} is fsynced, publishes
     * nothing; redone, it reuses the parts under the same names, and the snapshot is published only after
     * {@code entries/} is fsynced. A part that was lost before the fsync is written again: a published snapshot never
     * references a lost name.
     */
    @Test
    void aFoldStoppedAfterItsEntryPartsIsRedoneReusingThem() throws Exception {
        StateHistoryTestChain chain = chain("entry-crash", SETTINGS);
        chain.commitPayments(20, 2, new Random(51));
        chain.sealer().runOnce();
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        boolean[] crash = {true};
        StateHistoryFolder folder = folder(chain, SETTINGS, step -> {
            if (step == StateHistoryFolder.Step.ENTRY_PARTS_RENAMED && crash[0]) {
                throw new IOException("power lost");
            }
        });
        assertThatThrownBy(folder::runOnce).hasMessageContaining("power lost");
        assertThat(snapshots(chain)).isEmpty();
        List<String> written = entryPartNames(entries);
        assertThat(written).hasSize(1);
        java.nio.file.attribute.FileTime modified = Files.getLastModifiedTime(entries.resolve(written.getFirst()));

        crash[0] = false;
        List<String> fsyncs = new ArrayList<>();
        folder.fsyncForTesting(path -> {
            fsyncs.add(path.toAbsolutePath().toString());
            StateHistorySealer.Fsync.DEFAULT.fsync(path);
        });
        folder.runOnce();
        assertThat(entryPartNames(entries)).isEqualTo(written);
        assertThat(Files.getLastModifiedTime(entries.resolve(written.getFirst()))).as("reused, not rewritten")
                .isEqualTo(modified);
        assertThat(manifest(snapshots(chain).getFirst()).entryParts().getFirst().name()).isEqualTo(written.getFirst());
        int entriesSynced = fsyncs.indexOf(entries.toAbsolutePath().toString());
        int snapshotsSynced = fsyncs.lastIndexOf(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS)
                .toAbsolutePath().toString());
        assertThat(entriesSynced).as("entries/ is fsynced").isNotNegative();
        assertThat(fsyncs.subList(entriesSynced, fsyncs.size())).as("before the snapshot is written and renamed")
                .anyMatch(path -> path.contains(StateHistorySnapshot.TEMP_PREFIX));
        assertThat(entriesSynced).isLessThan(snapshotsSynced);

        // As if the part's rename was lost with entries/ unsynced: the next fold's base check rewrites it.
        StateHistorySegment.deleteTree(snapshots(chain).getFirst());
        Files.delete(entries.resolve(written.getFirst()));
        crash[0] = true;
        assertThatThrownBy(folder::runOnce).hasMessageContaining("power lost");
        Files.delete(entries.resolve(written.getFirst()));
        crash[0] = false;
        folder.runOnce();
        StateHistorySnapshot.Manifest published = manifest(snapshots(chain).getFirst());
        for (StateHistorySnapshot.EntryPart part : published.entryParts()) {
            assertThat(entries.resolve(part.name())).exists().hasSize(part.bytes());
        }
    }

    /** H6: a scan keeps a summary per snapshot, never its entry-part list, which is read from the manifest in use. */
    @Test
    void aScanKeepsNoEntryPartList() throws Exception {
        StateHistoryTestChain chain = chain("summary", SETTINGS);
        chain.commitPayments(20, 2, new Random(53));
        chain.sealer().runOnce();
        StateHistoryFolder folder = folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        folder.runOnce();
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(new LocalStateHistorySource(archive(chain)),
                new StateHistorySegment.ChainIdentity("state-history", java.util.HexFormat.of().formatHex(
                        chain.store.stateCommitmentIdentity().genesisId()),
                        chain.store.stateCommitmentIdentity().profile().id()));
        StateHistoryArchiveView.Snapshot twenty = view.snapshots().getLast();
        assertThatThrownBy(() -> twenty.manifest().entryParts()).isInstanceOf(IllegalStateException.class);
        assertThat(twenty.manifest().entryPartCount()).isEqualTo(2);
        assertThat(view.entryParts(twenty)).hasSize(2);
    }

    /**
     * r16a (preview): an archive holding a snapshot written before M8 (manifest version 1) makes the sealer
     * {@code FAILED}, naming the snapshot; there is no migration.
     */
    @Test
    void aPreM8SnapshotFailsTheArchiveByName() throws Exception {
        StateHistoryTestChain chain = chain("pre-m8", SETTINGS);
        chain.commitPayments(12, 2, new Random(55));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        folder(chain, SETTINGS, StateHistoryFolder.Faults.NONE).runOnce();
        sealer.checkNow();
        assertThat(StateHistorySealerRecoveryTest.status(chain, sealer)).containsEntry("state", "OK");

        byte[] preM8 = StateHistoryUploaderTest.preM8Manifest(chain);
        String old = StateHistorySnapshot.directoryName(10, preM8);
        Path directory = Files.createDirectories(archive(chain).resolve(StateHistorySnapshot.SNAPSHOTS).resolve(old));
        Files.write(directory.resolve(StateHistorySnapshot.MANIFEST), preM8);
        sealer.checkNow();
        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, sealer);
        assertThat(status).containsEntry("state", "FAILED");
        assertThat(status.toString()).contains("snapshot " + old).contains("version 1");
    }

    private static List<String> entryPartNames(Path entries) throws IOException {
        if (!Files.isDirectory(entries)) {
            return List.of();
        }
        try (Stream<Path> listed = Files.list(entries)) {
            return listed.map(path -> path.getFileName().toString()).filter(StateHistorySnapshot::isEntryPartName)
                    .sorted().toList();
        }
    }

    private static Map<String, Object> status(StateHistoryTestChain chain, StateHistoryFolder folder) {
        Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        status.put("state", "OK");
        folder.addStatus(status);
        return status;
    }

    private static byte[] blockKey(long height) {
        return org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex.blockKey(height);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryTestChain chain(String name, StateHistorySettings settings) {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve(name), settings);
        closing.add(chain);
        return chain;
    }

    private static StateHistoryFolder folder(StateHistoryTestChain chain, StateHistorySettings settings,
                                             StateHistoryFolder.Faults faults) {
        return chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get, () -> Long.MAX_VALUE,
                faults);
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

    private static List<String> names(StateHistoryTestChain chain) throws IOException {
        return snapshots(chain).stream().map(path -> path.getFileName().toString()).toList();
    }

    /** A copy of the snapshot of {@code height} under a manifest with no base; returns its name. */
    private static String copyWithoutBase(StateHistoryTestChain chain, long height) throws IOException {
        Path snapshot = snapshots(chain).stream().filter(path -> height(path) == height).findFirst().orElseThrow();
        StateHistorySnapshot.Manifest folded = manifest(snapshot);
        byte[] bytes = new StateHistorySnapshot.Manifest(folded.chain(), folded.height(), folded.stateRoot(), null,
                folded.rows(), folded.parts(), folded.entryParts()).encode();
        Path copy = snapshot.resolveSibling(StateHistorySnapshot.directoryName(height, bytes));
        Files.createDirectory(copy);
        for (StateHistorySnapshot.Part part : folded.parts()) {
            Files.copy(snapshot.resolve(part.name()), copy.resolve(part.name()));
        }
        Files.write(copy.resolve(StateHistorySnapshot.MANIFEST), bytes);
        return copy.getFileName().toString();
    }

    private static String name(StateHistoryTestChain chain, long height) throws IOException {
        return snapshots(chain).stream().filter(path -> height(path) == height).findFirst().orElseThrow()
                .getFileName().toString();
    }

    static StateHistorySnapshot.Manifest manifest(Path snapshot) throws IOException {
        return StateHistorySnapshot.readManifest(snapshot.getFileName().toString(),
                Files.readAllBytes(snapshot.resolve(StateHistorySnapshot.MANIFEST)));
    }

    /**
     * Every entry of a snapshot as hex, in key order: its state parts and the shared entry parts it references
     * ({@code entries/} beside {@code snapshots/}).
     */
    static Map<String, String> entries(Path snapshot) throws Exception {
        TreeMap<byte[], byte[]> entries = new TreeMap<>(java.util.Arrays::compareUnsigned);
        StateHistorySnapshot.Manifest manifest = manifest(snapshot);
        for (StateHistorySnapshot.Part part : manifest.parts()) {
            read(snapshot.resolve(part.name()), part.rawBytes(), part.rawSha256(), entries);
        }
        Path shared = snapshot.getParent().resolveSibling(StateHistorySnapshot.ENTRIES);
        for (StateHistorySnapshot.EntryPart part : manifest.entryParts()) {
            read(shared.resolve(part.name()), part.rawBytes(), part.rawSha256(), entries);
        }
        return hex(entries);
    }

    private static void read(Path file, long rawBytes, String rawSha256, TreeMap<byte[], byte[]> into)
            throws Exception {
        StateHistoryChunks.Records records = new StateHistoryChunks.Records(StateHistoryChunks.read(file,
                file.getFileName().toString(), rawBytes, rawSha256, Long.MAX_VALUE));
        while (records.hasNext()) {
            byte[][] entry = records.nextEntry();
            into.put(entry[0], entry[1]);
        }
    }

    static Map<String, String> hex(TreeMap<byte[], byte[]> state) {
        Map<String, String> entries = new LinkedHashMap<>();
        state.forEach((key, value) -> entries.put(java.util.HexFormat.of().formatHex(key),
                java.util.HexFormat.of().formatHex(value)));
        return entries;
    }
}
