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
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D8 (H3, H4): historical state rebuilt from snapshots and segments. Every answer's root equals the trusted
 * root of its height and its proof is byte for byte the trie's own (T5 shape); a tampered archive is refused at the
 * failing height and never yields a wrong answer (T6); large keys, values and multi-part records round trip (T16);
 * {@code verify} marks what it checked.
 */
@Timeout(300)
class StateHistoryRebuilderTest {
    private static final StateHistorySettings SETTINGS = StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900)
            .withSnapshots(10, 3);

    @TempDir
    Path directory;

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (int index = closing.size() - 1; index >= 0; index--) {
            closing.get(index).close();
        }
    }

    /** H3, H4: random heights and keys, present and absent: value and proof bytes equal the trie at that height. */
    @Test
    void answersEqualTheTrieAtTheirHeight() throws Exception {
        StateHistoryTestChain chain = chain("answers");
        chain.commitPayments(33, 6, new Random(21));
        chain.sealer().runOnce();
        fold(chain, 3);
        StateHistoryRebuilder rebuilder = rebuilder(chain, 2);
        Random random = new Random(22);
        List<byte[]> keys = new ArrayList<>();
        chain.records.values().forEach(entries -> entries.forEach(entry -> keys.add(entry.key())));
        keys.add("absent-key".getBytes(StandardCharsets.UTF_8));
        for (int query = 0; query < 40; query++) {
            long height = 1 + random.nextInt(30);
            byte[] key = keys.get(random.nextInt(keys.size()));
            StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
            assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
            assertThat(answer.stateRoot()).isEqualTo(chain.root(height));
            assertThat(answer.value()).isEqualTo(chain.trieAt(height).get(key));
            assertThat(answer.proofWire()).as("proof of height %d", height)
                    .isEqualTo(chain.trieAt(height).getProofWire(key).orElseThrow());
            assertThat(answer.baseHeight()).isEqualTo(height / 10 * 10);
        }
        // A base already materialized is not materialized again, and no manifest is parsed again.
        long parses = rebuilder.manifestParses();
        rebuilder.state(12, keys.get(0));
        assertThat(rebuilder.state(13, keys.get(0)).timings().materializeMs()).isZero();
        assertThat(rebuilder.manifestParses()).isEqualTo(parses);
    }

    /** D4, D8: a committed height not yet sealed is PENDING; above the trusted tip is NOT_ARCHIVED. */
    @Test
    void unsealedHeightsArePendingAndHeightsAboveTheTipAreNotArchived() throws Exception {
        StateHistoryTestChain chain = chain("pending");
        chain.commitPayments(8, 2, new Random(23));
        chain.sealer().runOnce();
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1);
        byte[] key = chain.records.get(1L).get(0).key();
        assertThat(rebuilder.state(5, key).status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        StateHistoryRebuilder.Answer pending = rebuilder.state(7, key);
        assertThat(pending.status()).isEqualTo(StateHistoryRebuilder.Status.PENDING);
        assertThat(pending.detail()).contains("sealed through height 5");
        assertThat(rebuilder.state(9, key).status()).isEqualTo(StateHistoryRebuilder.Status.NOT_ARCHIVED);
    }

    /** D5, D8: verify checks every height and every snapshot and marks them; markers survive and are reported. */
    @Test
    void verifyMarksEverySegmentAndSnapshotItChecked() throws Exception {
        StateHistoryTestChain chain = chain("verify");
        chain.commitPayments(22, 4, new Random(24));
        chain.sealer().runOnce();
        fold(chain, 2);
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1);
        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, Long.MAX_VALUE, message -> { });
        assertThat(report.passed()).isTrue();
        assertThat(report.heightsVerified()).isEqualTo(20);
        assertThat(report.segmentsVerified()).hasSize(4);
        assertThat(report.snapshotsVerified()).hasSize(2);
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        for (String snapshot : report.snapshotsVerified()) {
            assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, snapshot))
                    .isTrue();
        }
        for (String segment : report.segmentsVerified()) {
            assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT, segment))
                    .isTrue();
        }
        // The folder reports the newest snapshot as verified.
        StateHistoryFolder folder = chain.store.stateHistoryFolder(SETTINGS, "state-history", chain.clock::get,
                StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        Map<String, Object> status = new LinkedHashMap<>();
        folder.addStatus(status);
        assertThat(status).containsEntry("newestSnapshotHeight", 20L).containsEntry("newestSnapshotVerified", true);
    }

    // ---- T6: a tampered archive --------------------------------------------------------------------------------

    /**
     * T6: a flipped value at height 3 whose key height 4 writes again: height 3 is refused, naming it; heights from 4
     * (where the roots converge again) answer correctly; verify stops at height 3.
     */
    @Test
    void aFlippedValueIsRefusedAtItsHeightAndLaterHeightsStayCorrect() throws Exception {
        StateHistoryTestChain chain = chain("flip");
        byte[] key = "account".getBytes(StandardCharsets.UTF_8);
        for (int height = 1; height <= 12; height++) {
            Map<byte[], byte[]> writes = new LinkedHashMap<>();
            writes.put(key, ("balance-" + height).getBytes(StandardCharsets.UTF_8));
            writes.put(("other-" + height).getBytes(StandardCharsets.UTF_8), new byte[]{(byte) height});
            chain.commit(writes);
        }
        chain.sealer().runOnce();
        forge(chain, 1, records -> records.put(3L, records.get(3L).stream().map(entry -> Arrays.equals(entry.key(), key)
                ? new StateChangeRecordCodec.Entry(key, "balance-999".getBytes(StandardCharsets.UTF_8))
                : entry).toList()), UnaryOperator.identity());
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1);

        assertThatThrownBy(() -> rebuilder.state(3, key)).isInstanceOf(StateHistoryRefusal.class)
                .satisfies(failure -> assertThat(((StateHistoryRefusal) failure).height()).isEqualTo(3))
                .hasMessageContaining("refused at height 3");
        for (long height = 4; height <= 10; height++) {
            StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
            assertThat(answer.value()).isEqualTo(("balance-" + height).getBytes(StandardCharsets.UTF_8));
            assertThat(answer.proofWire()).isEqualTo(chain.trieAt(height).getProofWire(key).orElseThrow());
        }
        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 10, message -> { });
        assertThat(report.failedHeight()).isEqualTo(3);
        assertThat(report.heightsVerified()).isEqualTo(2);
        assertThat(report.segmentsVerified()).as("segment 1-5 failed; 6-10 was not reached").isEmpty();
    }

    /** T6: a dropped row and reordered rows are refused at their height. */
    @Test
    void aDroppedOrReorderedRowIsRefusedAtItsHeight() throws Exception {
        StateHistoryTestChain dropped = chain("drop");
        dropped.commitPayments(10, 3, new Random(25));
        dropped.sealer().runOnce();
        forge(dropped, 1, records -> {
            // The first row of height 2 (not its per-block entry, which sorts last): the record stays canonical,
            // only the root tells.
            List<StateChangeRecordCodec.Entry> kept = new ArrayList<>(records.get(2L));
            assertThat(kept).hasSizeGreaterThan(1);
            assertThat(StateHistorySnapshot.isEntryKey(kept.getFirst().key())).isFalse();
            kept.removeFirst();
            records.put(2L, kept);
        }, UnaryOperator.identity());
        StateHistoryRebuilder droppedRebuilder = rebuilder(dropped, 1);
        byte[] key = dropped.records.get(1L).get(0).key();
        assertThatThrownBy(() -> droppedRebuilder.state(4, key)).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("refused at height 4");
        assertThat(droppedRebuilder.verify(1, 5, message -> { }).failedHeight()).isEqualTo(2);

        StateHistoryTestChain reordered = chain("reorder");
        reordered.commitPayments(10, 3, new Random(26));
        reordered.sealer().runOnce();
        forge(reordered, 1, records -> {
            List<StateChangeRecordCodec.Entry> swapped = new ArrayList<>(records.get(3L));
            swapped.set(0, records.get(3L).get(1));
            swapped.set(1, records.get(3L).get(0));
            records.put(3L, swapped);
        }, UnaryOperator.identity());
        StateHistoryRebuilder reorderedRebuilder = rebuilder(reordered, 1);
        byte[] other = reordered.records.get(1L).get(0).key();
        assertThatThrownBy(() -> reorderedRebuilder.state(5, other)).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("refused at height 3");
        assertThat(reorderedRebuilder.state(2, other).status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
    }

    /**
     * T6: forged root hints in the block rows and manifest change nothing (roots come only from the trust source);
     * a snapshot whose part was swapped for another's does not rebuild its trusted root, so it is passed over for an
     * older base, and verify marks it bad, after which the folder never folds from it.
     */
    @Test
    void forgedHintsAreIgnoredAndASwappedSnapshotPartIsBad() throws Exception {
        StateHistoryTestChain chain = chain("swap");
        chain.commitPayments(31, 4, new Random(27));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        fold(chain, 3);
        forge(chain, 16, records -> { }, block -> new StateHistoryChunks.BlockRow(block.height(),
                block.blockHash(), block.timestamp(), new byte[32], block.prevStateRoot(), block.rows(),
                block.digest()));
        List<Path> snapshots = StateHistoryFolderTest.snapshots(chain);
        assertThat(snapshots).hasSize(3);
        swapPart(snapshots.get(1), snapshots.get(0));
        snapshots = StateHistoryFolderTest.snapshots(chain);
        String swapped = snapshots.get(1).getFileName().toString();

        StateHistoryRebuilder rebuilder = rebuilder(chain, 2);
        byte[] key = chain.records.get(12L).get(0).key();
        StateHistoryRebuilder.Answer answer = rebuilder.state(17, key);
        assertThat(answer.baseHeight()).as("the swapped snapshot at 20 is above; 10 is the base").isEqualTo(10);
        answer = rebuilder.state(25, key);
        assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        assertThat(answer.baseHeight()).as("snapshot 20 does not rebuild its root; 10 is used").isEqualTo(10);
        assertThat(answer.proofWire()).isEqualTo(chain.trieAt(25).getProofWire(key).orElseThrow());

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 30, message -> { });
        assertThat(report.snapshotsBad()).containsExactly(swapped);
        assertThat(report.failedHeight()).isEqualTo(-1);
        assertThat(report.passed()).isFalse();
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        assertThat(source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, swapped)).isTrue();
        // The forged segment's marker records the trusted root its last height passed with, not its manifest's.
        Path forgedMarker = markers(chain, StateHistorySource.VERIFIED).stream()
                .filter(path -> path.getParent().getFileName().toString().equals("segments")
                        && path.getFileName().toString().startsWith("16-20-"))
                .findFirst().orElseThrow();
        assertThat(Files.readString(forgedMarker)).contains(java.util.HexFormat.of().formatHex(chain.root(20)));

        // The folder's next fold (40) would start from 30; with 30 removed it must not start from bad 20.
        StateHistorySegment.deleteTree(snapshots.get(2));
        chain.commitPayments(10, 4, new Random(28));
        sealer.runOnce();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(SETTINGS, "state-history", chain.clock::get,
                StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        StateHistorySnapshot.Manifest folded = StateHistoryFolderTest.manifest(
                StateHistoryFolderTest.snapshots(chain).getLast());
        assertThat(folded.height()).isEqualTo(30);
        assertThat(folded.base().height()).isEqualTo(10);
        assertThat(StateHistoryFolderTest.entries(StateHistoryFolderTest.snapshots(chain).getLast()))
                .isEqualTo(StateHistoryFolderTest.hex(chain.stateAt(30)));
    }

    /**
     * D4, D7: verify marks only what is stored as its manifest lists it. A segment whose block chunk (never decoded
     * by a rebuild) was changed is not marked verified and the run fails at the segment; a snapshot whose manifest
     * lists other stored bytes for a part, though the part decodes to its identity, is marked bad.
     */
    @Test
    void verifyMarksOnlyFilesStoredAsTheirManifestLists() throws Exception {
        StateHistoryTestChain chain = chain("stored");
        chain.commitPayments(22, 4, new Random(37));
        chain.sealer().runOnce();
        fold(chain, 2);
        Path segments = archive(chain).resolve("segments");
        Path second;
        try (Stream<Path> listed = Files.list(segments)) {
            second = listed.filter(path -> path.getFileName().toString().startsWith("6-10-")).findFirst()
                    .orElseThrow();
        }
        Path blocks = second.resolve("blocks-0.zst");
        byte[] bytes = Files.readAllBytes(blocks);
        bytes[bytes.length / 2] ^= 0x01;
        Files.write(blocks, bytes);
        Path snapshot = StateHistoryFolderTest.snapshots(chain).get(1);
        StateHistorySnapshot.Manifest manifest = StateHistoryFolderTest.manifest(snapshot);
        List<StateHistorySnapshot.Part> parts = new ArrayList<>();
        for (StateHistorySnapshot.Part part : manifest.parts()) {
            parts.add(new StateHistorySnapshot.Part(part.name(), part.rows(), part.rawBytes(), part.rawSha256(),
                    part.bytes(), "00".repeat(32)));
        }
        byte[] manifestBytes = new StateHistorySnapshot.Manifest(manifest.chain(), manifest.height(),
                manifest.stateRoot(), manifest.base(), manifest.rows(), parts, manifest.entryParts()).encode();
        Files.write(snapshot.resolve(StateHistorySnapshot.MANIFEST), manifestBytes);
        Path relisted = snapshot.resolveSibling(StateHistorySnapshot.directoryName(manifest.height(), manifestBytes));
        Files.move(snapshot, relisted);

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 20, message -> { });

        assertThat(report.passed()).isFalse();
        assertThat(report.failedHeight()).isEqualTo(6);
        assertThat(report.failure()).contains(second.getFileName().toString())
                .contains("blocks-0.zst does not match its manifest's SHA-256");
        assertThat(report.segmentsVerified()).noneMatch(name -> name.startsWith("6-10-"))
                .anyMatch(name -> name.startsWith("1-5-"));
        assertThat(report.snapshotsBad()).containsExactly(relisted.getFileName().toString());
        assertThat(report.snapshotsVerified()).doesNotContain(relisted.getFileName().toString());
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT,
                second.getFileName().toString())).isFalse();
    }

    /**
     * A segment that fails a re-check keeps no verified marker from an earlier pass: one whose block chunk changed
     * (same size) and one whose write-record chunk changed (same size, refused at its height) both lose it.
     */
    @Test
    void aSegmentThatFailsAReCheckLosesItsVerifiedMarker() throws Exception {
        StateHistoryTestChain chain = chain("recheck");
        chain.commitPayments(17, 4, new Random(38));
        chain.sealer().runOnce();
        assertThat(rebuilder(chain, 1).verify(1, 15, message -> { }).passed()).isTrue();
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        Path first = segment(chain, "1-5-");
        Path second = segment(chain, "6-10-");
        Path third = segment(chain, "11-15-");
        for (Path segment : List.of(first, second, third)) {
            assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT,
                    segment.getFileName().toString())).isTrue();
        }
        flipMiddleByte(second.resolve("blocks-0.zst"));
        flipMiddleByte(third.resolve("changes-0.zst"));

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 15, message -> { });

        assertThat(report.passed()).isFalse();
        assertThat(report.failedHeight()).isEqualTo(11);
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT,
                first.getFileName().toString())).isTrue();
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT,
                second.getFileName().toString())).isFalse();
        assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SEGMENT,
                third.getFileName().toString())).isFalse();
    }

    /**
     * D4: a manifest listing chunk sizes no chunk can have (compressed bytes above the largest frame of its
     * uncompressed size, or more uncompressed bytes than one array holds) is unreadable, so its object counts as
     * absent: verify reports the segment's heights as a gap.
     */
    @Test
    void aManifestListingImpossibleChunkSizesIsUnreadable() throws Exception {
        StateHistoryTestChain chain = chain("sizes");
        chain.commitPayments(17, 4, new Random(39));
        chain.sealer().runOnce();
        fold(chain, 1);
        Path segment = segment(chain, "6-10-");
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        long bound = StateHistoryChunks.maxFrameBytes(manifest.files().getFirst().rawBytes());
        List<StateHistorySegment.FileEntry> files = new ArrayList<>(manifest.files());
        StateHistorySegment.FileEntry file = files.getFirst();
        files.set(0, new StateHistorySegment.FileEntry(file.name(), file.first(), file.last(), file.records(),
                file.rawBytes(), file.rawSha256(), bound + 1, file.sha256()));
        byte[] bytes = new StateHistorySegment.Manifest(manifest.chain(), manifest.from(), manifest.to(),
                manifest.prevStateRoot(), manifest.stateRoot(), manifest.rows(), manifest.gaps(), manifest.heights(),
                files).encode();
        String name = StateHistorySegment.directoryName(manifest.from(), manifest.to(), bytes);
        assertThatThrownBy(() -> StateHistorySegment.readManifest(name, bytes))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than a frame");
        Files.write(segment.resolve(StateHistorySegment.MANIFEST), bytes);
        Files.move(segment, segment.resolveSibling(name));

        Path snapshot = StateHistoryFolderTest.snapshots(chain).getFirst();
        StateHistorySnapshot.Manifest snapshotManifest = StateHistoryFolderTest.manifest(snapshot);
        StateHistorySnapshot.Part part = snapshotManifest.parts().getFirst();
        byte[] snapshotBytes = new StateHistorySnapshot.Manifest(snapshotManifest.chain(), snapshotManifest.height(),
                snapshotManifest.stateRoot(), snapshotManifest.base(), snapshotManifest.rows(),
                List.of(new StateHistorySnapshot.Part(part.name(), part.rows(), 1L << 31, part.rawSha256(),
                        part.bytes(), part.sha256())), snapshotManifest.entryParts()).encode();
        String snapshotName = StateHistorySnapshot.directoryName(snapshotManifest.height(), snapshotBytes);
        assertThatThrownBy(() -> StateHistorySnapshot.readManifest(snapshotName, snapshotBytes))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than a chunk can hold");

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 15, message -> { });

        assertThat(report.gapAt()).isEqualTo(6);
        assertThat(report.passed()).isFalse();
    }

    private static Path segment(StateHistoryTestChain chain, String prefix) throws IOException {
        try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
            return listed.filter(path -> path.getFileName().toString().startsWith(prefix)).findFirst().orElseThrow();
        }
    }

    private static void flipMiddleByte(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 0x01;
        Files.write(file, bytes);
    }

    /** T16: the largest key tried, a 1 MiB value and a multi-part record: queue, chunks, fold and proof. */
    @Test
    void largeKeysValuesAndMultiPartRecordsRoundTripToAProof() throws Exception {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("large"),
                StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900).withSnapshots(5, 2));
        closing.add(chain);
        byte[] largeKey = new byte[64 * 1024];
        Arrays.fill(largeKey, (byte) 7);
        byte[] mebibyte = new byte[1 << 20];
        new Random(16).nextBytes(mebibyte);
        Map<byte[], byte[]> writes = new LinkedHashMap<>();
        writes.put(largeKey, "large-key".getBytes(StandardCharsets.UTF_8));
        writes.put("one-mebibyte".getBytes(StandardCharsets.UTF_8), mebibyte);
        for (int index = 0; index < 40; index++) {
            byte[] value = mebibyte.clone();
            value[0] = (byte) index;
            writes.put(("part-spanning-" + index).getBytes(StandardCharsets.UTF_8), value);
        }
        chain.commit(writes);
        assertThat(chain.store.stateChangeRecordParts(1)).hasSizeGreaterThan(1);
        chain.commitPayments(4, 2, new Random(29));
        chain.sealer().runOnce();
        chain.store.stateHistoryFolder(chain.settings, "state-history", chain.clock::get,
                StateHistoryFolder.Faults.NONE).runOnce();
        List<Path> snapshots = StateHistoryFolderTest.snapshots(chain);
        assertThat(snapshots).hasSize(1);
        assertThat(StateHistoryFolderTest.manifest(snapshots.get(0)).parts()).as("41 MiB in chunks of 16 MiB")
                .hasSizeGreaterThan(2);
        assertThat(StateHistoryFolderTest.entries(snapshots.get(0)))
                .isEqualTo(StateHistoryFolderTest.hex(chain.stateAt(5)));

        StateHistoryRebuilder rebuilder = rebuilder(chain, 1);
        for (long height : new long[]{1, 3, 5}) {
            for (byte[] key : List.of(largeKey, "one-mebibyte".getBytes(StandardCharsets.UTF_8),
                    "part-spanning-39".getBytes(StandardCharsets.UTF_8))) {
                StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
                assertThat(answer.value()).isEqualTo(chain.trieAt(height).get(key));
                assertThat(answer.proofWire()).isEqualTo(chain.trieAt(height).getProofWire(key).orElseThrow());
            }
        }
    }

    // ---- the trust source, the work directory and budgets ------------------------------------------------------

    /**
     * A trust source without a root for a height (a node restarting, or restored without that block) stops the
     * query and verify with TrustUnavailable: no snapshot is marked bad or passed over, and once the root is served
     * again the same snapshot is the base.
     */
    @Test
    void aMissingTrustedRootStopsWithoutMarkingAnything() throws Exception {
        StateHistoryTestChain chain = chain("trust-gap");
        chain.commitPayments(22, 4, new Random(31));
        chain.sealer().runOnce();
        fold(chain, 2);
        java.util.Set<Long> missing = new java.util.HashSet<>(List.of(10L));
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1, trustMissing(chain, missing),
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
        byte[] key = chain.records.get(1L).get(0).key();

        assertThatThrownBy(() -> rebuilder.state(15, key)).isInstanceOf(StateHistoryRebuilder.TrustUnavailable.class)
                .hasMessageContaining("has no block at height 10");
        assertThatThrownBy(() -> rebuilder.verify(1, 20, message -> { }))
                .isInstanceOf(StateHistoryRebuilder.TrustUnavailable.class);
        assertThat(markers(chain, StateHistorySource.BAD)).isEmpty();

        missing.clear();
        StateHistoryRebuilder.Answer answer = rebuilder.state(15, key);
        assertThat(answer.baseHeight()).as("snapshot 10 was not passed over").isEqualTo(10);
        assertThat(answer.proofWire()).isEqualTo(chain.trieAt(15).getProofWire(key).orElseThrow());
    }

    /** A bad marker left on a snapshot that now rebuilds its trusted root is removed by verify. */
    @Test
    void verifyRemovesAStaleBadMarker() throws Exception {
        StateHistoryTestChain chain = chain("stale-bad");
        chain.commitPayments(12, 4, new Random(32));
        chain.sealer().runOnce();
        fold(chain, 1);
        String snapshot = StateHistoryFolderTest.snapshots(chain).get(0).getFileName().toString();
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        source.mark(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, snapshot,
                "{}".getBytes(StandardCharsets.UTF_8));

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 10, message -> { });

        assertThat(report.passed()).isTrue();
        assertThat(report.snapshotsVerified()).containsExactly(snapshot);
        assertThat(source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, snapshot)).isFalse();
    }

    /** The rebuilder writes only in a directory of its own under the one it is given, and deletes only that. */
    @Test
    void theWorkDirectoryIsOwnedAndOnlyItIsDeleted() throws Exception {
        StateHistoryTestChain chain = chain("work");
        chain.commitPayments(6, 2, new Random(33));
        chain.sealer().runOnce();
        Path parent = Files.createDirectories(directory.resolve("shared-work"));
        Path unrelated = Files.writeString(parent.resolve("keep.txt"), "not the tool's");
        StateHistoryRebuilder first = rebuilder(chain, 1);
        StateHistoryRebuilder second = new StateHistoryRebuilder(StateHistorySource.local(archive(chain)),
                "state-history", java.util.HexFormat.of().formatHex(chain.store.stateCommitmentIdentity().genesisId()),
                chain.store.stateCommitmentIdentity().profile().id(), trust(chain), parent, 1,
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
        Path own = second.workDirectory();
        assertThat(own.getParent()).isEqualTo(parent);
        assertThat(own.getFileName().toString()).startsWith("yano-history-" + ProcessHandle.current().pid() + "-");
        assertThat(own).isNotEqualTo(first.workDirectory());
        byte[] key = chain.records.get(1L).get(0).key();
        assertThat(second.state(5, key).status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        try (Stream<Path> left = Files.list(own)) {
            assertThat(left.map(path -> path.getFileName().toString()))
                    .as("each query's scratch directory is gone")
                    .noneMatch(name -> name.startsWith("query-") || name.startsWith("delta-"));
        }

        second.close();

        assertThat(own).doesNotExist();
        assertThat(unrelated).hasContent("not the tool's");
        assertThat(first.workDirectory()).isDirectory();
    }

    /** A height whose rows hold more than the record budget is refused with the budget named. */
    @Test
    void aHeightAboveTheRecordBudgetIsRefused() throws Exception {
        StateHistoryTestChain chain = chain("budget");
        Map<byte[], byte[]> writes = new java.util.TreeMap<>(Arrays::compareUnsigned);
        for (int index = 0; index < 8; index++) {
            writes.put(account(index), new byte[1_000]);
        }
        chain.commit(writes);
        chain.commitPayments(5, 2, new Random(34));
        chain.sealer().runOnce();
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1, trust(chain), 4_096);

        assertThatThrownBy(() -> rebuilder.state(3, account(0))).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("refused at height 1").hasMessageContaining("more than 4096 bytes");
        assertThat(rebuilder(chain, 1).state(3, account(0)).status())
                .isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
    }

    /**
     * The height budget counts a height's rows as capture encodes them, header and framing included: thousands of
     * tiny deletes above the budget are refused; a record exactly at the capture limit is captured and read.
     */
    @Test
    void theHeightBudgetCountsEncodedBytes() throws Exception {
        StateHistoryTestChain deletes = chain("tiny-deletes");
        Map<byte[], byte[]> gone = new java.util.TreeMap<>(Arrays::compareUnsigned);
        for (int index = 0; index < 3_000; index++) {
            gone.put(String.format("gone/%04d", index).getBytes(StandardCharsets.UTF_8), null);
        }
        deletes.commit(gone);
        deletes.commitPayments(4, 2, new Random(35));
        deletes.sealer().runOnce();
        // 3,000 keys of 9 bytes: 27,000 key bytes, 42,005 bytes encoded, with the per-block entry more.
        StateHistoryRebuilder strict = rebuilder(deletes, 1, trust(deletes), 40_000);
        byte[] key = account(1);
        assertThatThrownBy(() -> strict.state(3, key)).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("refused at height 1").hasMessageContaining("encode to more than 40000");

        Map<byte[], byte[]> puts = new java.util.TreeMap<>(Arrays::compareUnsigned);
        for (int index = 0; index < 1_000; index++) {
            puts.put(String.format("kept/%04d", index).getBytes(StandardCharsets.UTF_8), new byte[20]);
        }
        puts.put(org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex.blockKey(1),
                new byte[20]);
        long limit = StateChangeRecordCodec.headerBytes();
        for (Map.Entry<byte[], byte[]> entry : puts.entrySet()) {
            limit += StateChangeRecordCodec.entryBytes(entry.getKey(), entry.getValue());
        }
        StateHistorySettings capped = new StateHistorySettings(SETTINGS.queueMaxBytes(), SETTINGS.minFreeBytes(),
                limit, java.util.Optional.empty(), SETTINGS.segmentHeights(), SETTINGS.segmentMaxBytes(),
                SETTINGS.segmentMaxSeconds(), SETTINGS.snapshotEveryHeights(),
                SETTINGS.snapshotKeep(), java.util.Optional.empty(), SETTINGS.upload(), false);
        StateHistoryTestChain exact = StateHistoryTestChain.withTrieRoots(directory.resolve("exact"), capped);
        closing.add(exact);
        exact.commit(puts);
        exact.commitPayments(4, 2, new Random(36));
        assertThat(exact.records).as("capture admits a record of exactly max-record bytes").containsKey(1L);
        exact.sealer().runOnce();
        byte[] kept = "kept/0007".getBytes(StandardCharsets.UTF_8);
        StateHistoryRebuilder.Answer answer = rebuilder(exact, 1, trust(exact), limit).state(3, kept);
        assertThat(answer.value()).hasSize(20);
        StateHistoryRebuilder belowLimit = rebuilder(exact, 1, trust(exact), limit - 1);
        assertThatThrownBy(() -> belowLimit.state(3, kept))
                .isInstanceOf(StateHistoryRefusal.class).hasMessageContaining("refused at height 1");
    }

    /** A rebuild stops when its thread is interrupted (serve shutdown). */
    @Test
    void theTrieWriterStopsWhenInterrupted() throws Exception {
        try (StateHistoryScratch store = StateHistoryScratch.create(directory.resolve("interrupted"))) {
            StateHistoryRebuilder.TrieWriter writer = new StateHistoryRebuilder.TrieWriter(store, new byte[32]);
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> writer.add(account(1), new byte[1]))
                        .isInstanceOf(InterruptedException.class);
            } finally {
                Thread.interrupted();
            }
        }
    }

    /** The trie writer flushes a batch once its keys and values reach the byte budget, not only on count. */
    @Test
    void theTrieWriterFlushesOnBytes() throws Exception {
        try (StateHistoryScratch store = StateHistoryScratch.create(directory.resolve("trie-writer"))) {
            StateHistoryRebuilder.TrieWriter writer = new StateHistoryRebuilder.TrieWriter(store, new byte[32]);
            byte[] value = new byte[12 * 1024 * 1024];
            writer.add(account(1), value);
            writer.add(account(2), value);
            assertThat(writer.flushes()).isZero();
            writer.add(account(3), value);
            assertThat(writer.flushes()).as("36 MiB pending is above 32 MiB").isEqualTo(1);
            writer.add(account(4), value);
            writer.flush();
            assertThat(writer.trie().get(account(4))).hasSize(value.length);
        }
    }



    /**
     * T4 at CI size: rebuild phases timed for a chain of 20,000 accounts with a snapshot 1,000 heights below the
     * query. Reported for the record; bounded loosely so a slow CI host does not fail it.
     */
    @Test
    void rebuildPhasesAreTimed() throws Exception {
        StateHistorySettings settings = StateHistorySettings.DEFAULTS.withSealing(500, 1L << 30, 900)
                .withSnapshots(1_000, 2);
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("timed"), settings);
        closing.add(chain);
        Random random = new Random(30);
        for (int block = 0; block < 20; block++) {
            Map<byte[], byte[]> accounts = new LinkedHashMap<>();
            for (int account = 0; account < 1_000; account++) {
                byte[] value = new byte[100];
                random.nextBytes(value);
                accounts.put(account(block * 1_000 + account), value);
            }
            chain.commit(accounts);
        }
        while (chain.store.tipHeight() < 2_000) {
            Map<byte[], byte[]> payments = new java.util.TreeMap<>(Arrays::compareUnsigned);
            for (int payment = 0; payment < 10; payment++) {
                byte[] value = new byte[100];
                random.nextBytes(value);
                payments.put(account(random.nextInt(20_000)), value);
                payments.put(account(random.nextInt(20_000)), value);
            }
            chain.commit(payments);
        }
        chain.sealer().runOnce();
        long foldStarted = System.nanoTime();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        folder.runOnce();
        long foldMs = (System.nanoTime() - foldStarted) / 1_000_000;
        assertThat(StateHistoryFolderTest.snapshots(chain)).hasSize(2);
        StateHistoryRebuilder rebuilder = rebuilder(chain, 1);
        byte[] key = account(7);
        long started = System.nanoTime();
        StateHistoryRebuilder.Answer cold = rebuilder.state(1_999, key);
        long coldMs = (System.nanoTime() - started) / 1_000_000;
        started = System.nanoTime();
        StateHistoryRebuilder.Answer warm = rebuilder.state(1_998, key);
        long warmMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(cold.proofWire()).isEqualTo(chain.trieAt(1_999).getProofWire(key).orElseThrow());
        assertThat(warm.proofWire()).isEqualTo(chain.trieAt(1_998).getProofWire(key).orElseThrow());
        System.out.printf("T4 (CI size: 20,000 accounts, base 1,000, query 1,999): two folds %d ms; cold query %d ms "
                        + "%s; warm query %d ms %s%n", foldMs, coldMs, cold.timings(), warmMs, warm.timings());
        // The accounts and the per-block entries of heights 1..1,000.
        assertThat(cold.timings().baseEntries()).isEqualTo(21_000);
        assertThat(coldMs).isLessThan(120_000);
    }

    // ---- per-block entry parts (ADR-076 D5 r16, D8, M8) -----------------------------------------------------------

    /**
     * T12, r16a: a query skips a snapshot refused for a damaged entry part for that query only; once the part is
     * restored, the same instance (a long-running {@code history serve}) answers from that snapshot again.
     */
    @Test
    void aSnapshotRefusedForAnEntryPartIsUsedAgainOnceThePartIsRestored() throws Exception {
        StateHistoryTestChain chain = chain("restored-part");
        chain.commitPayments(33, 3, new Random(62));
        chain.sealer().runOnce();
        fold(chain, 3);
        StateHistoryRebuilder rebuilder = rebuilder(chain, 2);
        byte[] key = chain.records.values().iterator().next().getFirst().key();
        StateHistoryRebuilder.Answer before = rebuilder.state(29, key);
        assertThat(before.baseHeight()).as(before.status() + ": " + before.detail()).isEqualTo(20);
        rebuilder.close();
        rebuilder = rebuilder(chain, 2);
        Path part = archive(chain).resolve(StateHistoryFolderTest.manifest(StateHistoryFolderTest.snapshots(chain)
                .getLast()).entryParts().getFirst().path());
        byte[] original = Files.readAllBytes(part);
        byte[] flipped = original.clone();
        flipped[flipped.length / 2] ^= 0x01;
        write(part, flipped);
        StateHistoryRebuilder.Answer damaged = rebuilder.state(29, key);
        assertThat(damaged.baseHeight()).isZero();
        assertThat(damaged.stateRoot()).isEqualTo(chain.root(29));

        write(part, original);
        StateHistoryRebuilder.Answer restored = rebuilder.state(29, key);
        assertThat(restored.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        assertThat(restored.baseHeight()).isEqualTo(20);
        assertThat(restored.proofWire()).isEqualTo(chain.trieAt(29).getProofWire(key).orElseThrow());
    }

    /**
     * T6, r16a: a shared entry part damaged, truncated, deleted or swapped for another part's bytes makes verify refuse
     * every snapshot that references it, naming the part, and mark none bad; each refused snapshot loses its
     * verified marker. Restored in place, the next verify marks them verified again.
     */
    @Test
    void aDamagedEntryPartRefusesEverySnapshotReferencingItAndMarksNoneBad() throws Exception {
        StateHistoryTestChain chain = chain("damaged-part");
        chain.commitPayments(33, 3, new Random(61));
        chain.sealer().runOnce();
        fold(chain, 3);
        assertThat(rebuilder(chain, 2).verify(1, 33, line -> { }).passed()).isTrue();
        List<Path> snapshots = StateHistoryFolderTest.snapshots(chain);
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        StateHistorySnapshot.EntryPart first = StateHistoryFolderTest.manifest(snapshots.getLast()).entryParts()
                .getFirst();
        StateHistorySnapshot.EntryPart other = StateHistoryFolderTest.manifest(snapshots.getLast()).entryParts()
                .get(1);
        Path part = entries.resolve(first.name());
        byte[] original = Files.readAllBytes(part);
        Map<String, java.util.function.Consumer<Path>> damages = new LinkedHashMap<>();
        damages.put("does not match its manifest's SHA-256", file -> {
            byte[] flipped = original.clone();
            flipped[flipped.length / 2] ^= 0x01;
            write(file, flipped);
        });
        damages.put("bytes, not the", file -> write(file, Arrays.copyOf(original, original.length - 3)));
        damages.put("is missing", file -> {
            try {
                Files.delete(file);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        damages.put("swapped", file -> {
            try {
                write(file, Files.readAllBytes(entries.resolve(other.name())));
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        LocalStateHistorySource source = new LocalStateHistorySource(archive(chain));
        for (Map.Entry<String, java.util.function.Consumer<Path>> damage : damages.entrySet()) {
            damage.getValue().accept(part);
            StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 2).verify(1, 33, line -> { });
            assertThat(report.passed()).as(damage.getKey()).isFalse();
            assertThat(report.snapshotsBad()).as(damage.getKey()).isEmpty();
            assertThat(report.snapshotsRefused()).as(damage.getKey()).hasSize(3)
                    .allMatch(refused -> refused.contains(first.path()));
            if (!damage.getKey().equals("swapped")) {
                assertThat(report.snapshotsRefused()).allMatch(refused -> refused.contains(damage.getKey()));
            }
            for (Path snapshot : snapshots) {
                String name = snapshot.getFileName().toString();
                assertThat(source.marked(StateHistorySource.VERIFIED, StateHistorySource.Kind.SNAPSHOT, name))
                        .as("%s: %s", damage.getKey(), name).isFalse();
                assertThat(source.marked(StateHistorySource.BAD, StateHistorySource.Kind.SNAPSHOT, name)).isFalse();
            }
            write(part, original);
            StateHistoryRebuilder.VerifyReport again = rebuilder(chain, 2).verify(1, 33, line -> { });
            assertThat(again.passed()).as(damage.getKey()).isTrue();
            assertThat(again.snapshotsVerified()).hasSize(3);
        }

        // A query whose every base is refused for the part names it, rather than reporting no archive.
        Files.delete(part);
        try (StateHistoryRebuilder rebuilder = rebuilder(chain, 1, trust(chain),
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES)) {
            try (Stream<Path> listed = Files.list(archive(chain).resolve("segments"))) {
                for (Path segment : listed.toList()) {
                    if (segment.getFileName().toString().startsWith("1-5-")) {
                        StateHistorySegment.deleteTree(segment);
                    }
                }
            }
            assertThatThrownBy(() -> rebuilder.state(25, account(1))).isInstanceOf(StateHistoryRefusal.class)
                    .hasMessageContaining(first.path()).hasMessageContaining("is missing");
        }
    }

    /**
     * T6, r16a: the reader checks each stream before the merge. A snapshot whose state part holds a per-block entry, or
     * whose entry part holds a mutable key, a missing, extra or out-of-range height, or whose list leaves a gap, is
     * refused at its height, though every file matches its manifest.
     */
    @Test
    void theReaderRefusesTamperedStreams() throws Exception {
        StateHistoryTestChain chain = chain("streams");
        chain.commitPayments(20, 3, new Random(63));
        chain.sealer().runOnce();
        fold(chain, 2);
        Path snapshot = StateHistoryFolderTest.snapshots(chain).getLast();
        StateHistorySnapshot.Manifest manifest = StateHistoryFolderTest.manifest(snapshot);
        Map<String, java.util.function.UnaryOperator<TreeMap<Long, byte[][]>>> tampers = new LinkedHashMap<>();
        tampers.put("holds another key where the per-block entry of height 13 belongs", rows -> {
            rows.put(13L, new byte[][]{"~yano/obs/cursor".getBytes(StandardCharsets.UTF_8), rows.get(13L)[1]});
            return rows;
        });
        tampers.put("holds 9 per-block entries", rows -> {
            rows.remove(20L);
            return rows;
        });
        tampers.put("holds another key where the per-block entry of height 15 belongs", rows -> {
            rows.remove(15L);
            return rows;
        });
        tampers.put("where the per-block entry of height 21 belongs", rows -> {
            rows.put(21L, new byte[][]{org.yanoproject.x.framework.api.appchain.transition
                    .FinalizedBlockMessageRootIndex.blockKey(21), "x".getBytes(StandardCharsets.UTF_8)});
            return rows;
        });
        int index = 0;
        for (Map.Entry<String, java.util.function.UnaryOperator<TreeMap<Long, byte[][]>>> tamper
                : tampers.entrySet()) {
            String name = tamperedSnapshot(chain, snapshot, manifest, "t" + index++, tamper.getValue(), false);
            assertThatThrownBy(() -> read(chain, name)).as(tamper.getKey()).isInstanceOf(StateHistoryRefusal.class)
                    .hasMessageContaining("refused at height 20").hasMessageContaining(tamper.getKey());
        }
        String moved = tamperedSnapshot(chain, snapshot, manifest, "moved", rows -> rows, true);
        assertThatThrownBy(() -> read(chain, moved)).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("per-block entry prefix in its state part");
        // A list that leaves out heights 1..10.
        List<StateHistorySnapshot.EntryPart> gap = manifest.entryParts().subList(1, 2);
        byte[] bytes = new StateHistorySnapshot.Manifest(manifest.chain(), manifest.height(), manifest.stateRoot(),
                manifest.base(), manifest.rows(), manifest.parts(), gap).encode();
        Path copy = snapshot.resolveSibling(StateHistorySnapshot.directoryName(20, bytes));
        copyDirectory(snapshot, copy);
        Files.write(copy.resolve(StateHistorySnapshot.MANIFEST), bytes);
        assertThatThrownBy(() -> read(chain, copy.getFileName().toString())).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("where height 1 is next");
    }

    /** T6, r16a: verify refuses a write record that fails the single-put check, at its height. */
    @Test
    void verifyRefusesARecordFailingTheSinglePutCheck() throws Exception {
        StateHistoryTestChain chain = chain("single-put-verify");
        chain.commitPayments(15, 3, new Random(67));
        chain.sealer().runOnce();
        forge(chain, 12, records -> records.put(12L, records.get(12L).stream()
                .filter(entry -> !StateHistorySnapshot.isEntryKey(entry.key())).toList()), row -> row);
        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, 1).verify(1, 15, line -> { });
        assertThat(report.failedHeight()).isEqualTo(12);
        assertThat(report.failure()).contains("holds no put of its per-block entry");
    }

    /** Reads every entry of the snapshot named {@code name}, as materialization does. */
    private static void read(StateHistoryTestChain chain, String name) throws Exception {
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(new LocalStateHistorySource(archive(chain)),
                new StateHistorySegment.ChainIdentity("state-history", java.util.HexFormat.of().formatHex(
                        chain.store.stateCommitmentIdentity().genesisId()),
                        chain.store.stateCommitmentIdentity().profile().id()));
        StateHistoryArchiveView.Snapshot snapshot = view.snapshots().stream()
                .filter(candidate -> candidate.name().equals(name)).findFirst().orElseThrow();
        view.readSnapshot(snapshot, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES, () -> false, (key, value) -> { });
    }

    /**
     * A copy of {@code snapshot} whose last entry part is rewritten from {@code tamper} of its rows (by height), under
     * a new valid name and a manifest that matches every file; with {@code moveEntry}, height 13's entry also moves into
     * a new state part.
     */
    private static String tamperedSnapshot(StateHistoryTestChain chain, Path snapshot,
                                           StateHistorySnapshot.Manifest manifest, String tag,
                                           java.util.function.UnaryOperator<TreeMap<Long, byte[][]>> tamper,
                                           boolean moveEntry) throws Exception {
        Path entries = archive(chain).resolve(StateHistorySnapshot.ENTRIES);
        StateHistorySnapshot.EntryPart last = manifest.entryParts().getLast();
        TreeMap<Long, byte[][]> rows = new TreeMap<>();
        StateHistoryChunks.Records records = new StateHistoryChunks.Records(StateHistoryChunks.read(
                entries.resolve(last.name()), last.name(), last.rawBytes(), last.rawSha256(), Long.MAX_VALUE));
        for (long height = last.from(); records.hasNext(); height++) {
            rows.put(height, records.nextEntry());
        }
        rows = tamper.apply(rows);
        List<StateHistorySnapshot.Part> parts = new ArrayList<>(manifest.parts());
        Path work = Files.createDirectories(archive(chain).resolve("work-" + tag));
        if (moveEntry) {
            byte[][] moved = rows.remove(13L);
            StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(work, StateHistorySnapshot.PART);
            StateHistoryChunks.RecordBuffer buffer = new StateHistoryChunks.RecordBuffer(256);
            StateHistoryChunks.encodeEntry(moved[0], moved[1], buffer);
            writer.appendEntry(buffer.array(), buffer.length());
            StateHistoryChunks.Chunk chunk = writer.finish().getFirst();
            Path renamed = work.resolve(StateHistoryChunks.fileName(StateHistorySnapshot.PART, parts.size()));
            Files.move(work.resolve(chunk.name()), renamed);
            parts.add(new StateHistorySnapshot.Part(renamed.getFileName().toString(), 1, chunk.rawBytes(),
                    chunk.rawSha256(), chunk.bytes(), chunk.sha256()));
        }
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(work, "entries");
        StateHistoryChunks.RecordBuffer buffer = new StateHistoryChunks.RecordBuffer(256);
        for (Map.Entry<Long, byte[][]> row : rows.entrySet()) {
            StateHistoryChunks.encodeEntry(row.getValue()[0], row.getValue()[1], buffer);
            writer.appendRecord(buffer.array(), buffer.length(), row.getKey());
        }
        StateHistoryChunks.Chunk chunk = writer.finish().getFirst();
        // Listed with the range and row count the tampered part claims to hold.
        StateHistorySnapshot.EntryPart forged = new StateHistorySnapshot.EntryPart(
                StateHistorySnapshot.entryPartName(last.from(), last.to(), chunk.sha256()), last.from(), last.to(),
                last.rows(), chunk.rawBytes(), chunk.rawSha256(), chunk.bytes(), chunk.sha256());
        Files.move(work.resolve(chunk.name()), entries.resolve(forged.name()),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        List<StateHistorySnapshot.EntryPart> listed = new ArrayList<>(manifest.entryParts());
        listed.set(listed.size() - 1, forged);
        byte[] bytes = new StateHistorySnapshot.Manifest(manifest.chain(), manifest.height(), manifest.stateRoot(),
                manifest.base(), manifest.rows() + (moveEntry ? 1 : 0), parts, listed).encode();
        Path copy = snapshot.resolveSibling(StateHistorySnapshot.directoryName(manifest.height(), bytes));
        copyDirectory(snapshot, copy);
        if (moveEntry) {
            Files.move(work.resolve(parts.getLast().name()), copy.resolve(parts.getLast().name()));
        }
        Files.write(copy.resolve(StateHistorySnapshot.MANIFEST), bytes);
        StateHistorySegment.deleteTree(work);
        return copy.getFileName().toString();
    }

    private static void copyDirectory(Path from, Path to) throws IOException {
        Files.createDirectory(to);
        try (Stream<Path> files = Files.list(from)) {
            for (Path file : files.toList()) {
                if (!file.getFileName().toString().equals(StateHistorySnapshot.MANIFEST)) {
                    Files.copy(file, to.resolve(file.getFileName()));
                }
            }
        }
    }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.write(file, bytes);
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private StateHistoryTestChain chain(String name) {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve(name), SETTINGS);
        closing.add(chain);
        return chain;
    }

    private static byte[] account(int id) {
        return ("account/" + id).getBytes(StandardCharsets.UTF_8);
    }

    private static Path archive(StateHistoryTestChain chain) {
        return StateHistoryFolderTest.archive(chain);
    }

    private static void fold(StateHistoryTestChain chain, int passes) throws Exception {
        StateHistoryFolder folder = chain.store.stateHistoryFolder(chain.settings, "state-history", chain.clock::get,
                StateHistoryFolder.Faults.NONE);
        for (int pass = 0; pass < passes; pass++) {
            folder.runOnce();
        }
        chain.store.stopStateHistoryFolderForTesting();
    }

    private StateHistoryRebuilder rebuilder(StateHistoryTestChain chain, int bases) throws IOException {
        return rebuilder(chain, bases, trust(chain), StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
    }

    private StateHistoryRebuilder rebuilder(StateHistoryTestChain chain, int bases, StateHistoryRebuilder.Trust trust,
                                            long maxHeightBytes) throws IOException {
        StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(
                StateHistorySource.local(archive(chain)), "state-history",
                java.util.HexFormat.of().formatHex(chain.store.stateCommitmentIdentity().genesisId()),
                chain.store.stateCommitmentIdentity().profile().id(), trust, directory.resolve("work"), bases,
                maxHeightBytes);
        closing.add(rebuilder);
        return rebuilder;
    }

    /** The test chain's roots, except the heights in {@code missing}, which it has no block for. */
    private static StateHistoryRebuilder.Trust trustMissing(StateHistoryTestChain chain, java.util.Set<Long> missing) {
        StateHistoryRebuilder.Trust all = trust(chain);
        return new StateHistoryRebuilder.Trust() {
            @Override
            public Optional<byte[]> stateRoot(long height) throws IOException {
                return missing.contains(height) ? Optional.empty() : all.stateRoot(height);
            }

            @Override
            public long tipHeight() throws IOException {
                return all.tipHeight();
            }

            @Override
            public String describe() {
                return "a restarting node";
            }
        };
    }

    private static List<Path> markers(StateHistoryTestChain chain, String marker) throws IOException {
        Path folder = archive(chain).resolve("markers").resolve(marker);
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    static StateHistoryRebuilder.Trust trust(StateHistoryTestChain chain) {
        return new StateHistoryRebuilder.Trust() {
            @Override
            public Optional<byte[]> stateRoot(long height) {
                return height >= 1 && height <= chain.store.tipHeight() ? Optional.of(chain.root(height))
                        : Optional.empty();
            }

            @Override
            public long tipHeight() {
                return chain.store.tipHeight();
            }

            @Override
            public String describe() {
                return "test chain";
            }
        };
    }

    /**
     * Rewrites the segment holding {@code height} as an attacker could: changed write records and block rows, with a
     * manifest whose sizes, digests and id match the new files.
     */
    static void forge(StateHistoryTestChain chain, long height,
                      java.util.function.Consumer<Map<Long, List<StateChangeRecordCodec.Entry>>> recordsChange,
                      UnaryOperator<StateHistoryChunks.BlockRow> blockChange) throws Exception {
        Path segments = archive(chain).resolve("segments");
        Path segment;
        try (Stream<Path> listed = Files.list(segments)) {
            segment = listed.filter(path -> StateHistorySegment.parseName(path.getFileName().toString())
                    .map(range -> range[0] <= height && range[1] >= height).orElse(false)).findFirst().orElseThrow();
        }
        Map<Long, List<StateChangeRecordCodec.Entry>> records = StateHistoryTestChain.segmentRows(segment);
        recordsChange.accept(records);
        List<StateHistoryChunks.BlockRow> blocks = StateHistoryTestChain.blockRows(segment).stream()
                .map(blockChange).toList();
        StateHistoryTestChain.rewriteSegment(segment, records, blocks, blocks.getLast().stateRoot());
    }

    /** Replaces {@code target}'s first part by {@code donor}'s, with a manifest that matches the new file. */
    private static void swapPart(Path target, Path donor) throws IOException {
        StateHistorySnapshot.Manifest manifest = StateHistoryFolderTest.manifest(target);
        StateHistorySnapshot.Manifest donorManifest = StateHistoryFolderTest.manifest(donor);
        StateHistorySnapshot.Part donorPart = donorManifest.parts().get(0);
        Files.copy(donor.resolve(donorPart.name()), target.resolve(manifest.parts().get(0).name()),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        List<StateHistorySnapshot.Part> parts = new ArrayList<>(manifest.parts());
        parts.set(0, new StateHistorySnapshot.Part(manifest.parts().get(0).name(), donorPart.rows(),
                donorPart.rawBytes(), donorPart.rawSha256(), donorPart.bytes(),
                donorPart.sha256()));
        StateHistorySnapshot.Manifest swapped = new StateHistorySnapshot.Manifest(manifest.chain(), manifest.height(),
                manifest.stateRoot(), manifest.base(), donorManifest.rows(), parts, manifest.entryParts());
        byte[] bytes = swapped.encode();
        Files.write(target.resolve(StateHistorySnapshot.MANIFEST), bytes);
        Files.move(target, target.resolveSibling(StateHistorySnapshot.directoryName(manifest.height(), bytes)));
    }
}
