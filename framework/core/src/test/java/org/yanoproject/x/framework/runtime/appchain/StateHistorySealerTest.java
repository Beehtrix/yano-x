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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D4, D6: sealing queued write records into segments of CBOR records in ZSTD chunks (T5 round trip, byte and
 * height bounds, the time threshold, segment naming and manifest content, the decode check before the rename).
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
                .containsExactly("changes-0.zst", "blocks-0.zst");
        assertThat(last.files()).allSatisfy(file -> {
            assertThat(file.first()).isEqualTo(21);
            assertThat(file.last()).isEqualTo(25);
            assertThat(file.records()).isEqualTo(5);
        });

        Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        sealer.addStatus(status, chain.store.tipHeight());
        assertThat(status).containsEntry("state", "OK").containsEntry("newestSealedHeight", 25L)
                .containsEntry("sealLagHeights", 0L).containsEntry("segments", 3).containsEntry("gapCount", 0)
                .containsEntry("seals", 3L).containsEntry("lagging", false);
    }

    /**
     * A manifest's chunk entries hold their SHA-256 digests as 32 raw bytes (every cached view keeps one per chunk);
     * the manifest's hex reads back unchanged, entries compare by value, and a digest that is not 32 bytes of hex is
     * refused when the manifest is read.
     */
    @Test
    void chunkEntriesHoldRawDigestsAndTheManifestHexRoundTrips() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900));
        chain.commitPayments(5, 10, new Random(8));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        Path segment = sealer.segmentDirectories().values().iterator().next();
        StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(segment).orElseThrow());
        StateHistorySegment.FileEntry file = manifest.files().get(0);
        assertThat(java.util.Arrays.stream(StateHistorySegment.FileEntry.class.getRecordComponents())
                .filter(component -> component.getName().toLowerCase(java.util.Locale.ROOT).contains("sha")
                        || component.getName().toLowerCase(java.util.Locale.ROOT).contains("digest"))
                .map(java.lang.reflect.RecordComponent::getType)).containsOnly(byte[].class);
        assertThat(file.sha256()).isEqualTo(StateHistorySegment.sha256Hex(segment.resolve(file.name())));
        assertThat(file.rawSha256()).hasSize(64).matches("[0-9a-f]+");
        String manifestText = Files.readString(segment.resolve(StateHistorySegment.MANIFEST));
        assertThat(manifestText).contains("\"sha256\":\"" + file.sha256() + "\"")
                .contains("\"rawSha256\":\"" + file.rawSha256() + "\"");
        StateHistorySegment.FileEntry copy = new StateHistorySegment.FileEntry(file.name(), file.first(),
                file.last(), file.records(), file.rawBytes(), file.rawSha256(), file.bytes(), file.sha256());
        assertThat(copy).isEqualTo(file).hasSameHashCodeAs(file);
        assertThatThrownBy(() -> new StateHistorySegment.FileEntry(file.name(), file.first(), file.last(),
                file.records(), file.rawBytes(), "ab", file.bytes(), file.sha256()))
                .isInstanceOf(IllegalArgumentException.class);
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

    /**
     * D4: heights committed while a time-triggered seal runs start a new age once the seal has taken every height its
     * range held, so they are not sealed at once into a tiny segment.
     */
    @Test
    void commitsDuringATimeTriggeredSealAreNotSealedAtOnce() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(10_000, 1L << 30, 900));
        chain.commitPayments(5, 5, new Random(3));
        boolean[] once = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.FILES_WRITTEN && once[0]) {
                once[0] = false;
                chain.commitPayments(2, 5, new Random(4));
            }
        });
        chain.clock.addAndGet(900_000);
        chain.queue.sampleFreeSpace();
        long sealStart = chain.clock.get();

        sealer.runOnce();

        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(5L);
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{6, 7});
        assertThat(chain.queue.oldestQueuedRange().orElseThrow().firstQueuedMs()).isEqualTo(sealStart);
        chain.clock.addAndGet(899_000);
        sealer.runOnce();
        assertThat(sealer.manifests()).hasSize(1);
        chain.clock.addAndGet(1_000);
        sealer.runOnce();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(5L, 7L);
        assertThat(chain.queue.queuedRanges()).isEmpty();
    }

    /** D4: a seal cut by the height cap leaves a backlog that keeps its age, so the backlog drains in one pass. */
    @Test
    void aBacklogCutByACapKeepsItsAgeAndDrains() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(3, 1L << 30, 900));
        chain.commitPayments(2, 5, new Random(5));
        chain.clock.addAndGet(900_000);
        chain.queue.sampleFreeSpace();
        chain.commitPayments(5, 5, new Random(6)); // 7 heights: the oldest queued 900 s ago
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 7});
        StateHistorySealer sealer = chain.sealer();

        sealer.runOnce();

        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(3L, 6L, 7L);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        assertThat(chain.queue.queuedBytes()).isZero();
    }

    /**
     * D4, T7, T16: a record larger than a chunk (40 values of 1 MiB, about 40 MiB) is a chunk of its own; a seal of
     * such records survives a stop after the rename, and recovery reads them back.
     */
    @Test
    void aRecordLargerThanAChunkIsAChunkOfItsOwn() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(10_000, 1L << 30, 900));
        Random random = new Random(64);
        for (int height = 1; height <= 2; height++) {
            Map<byte[], byte[]> writes = new LinkedHashMap<>();
            for (int index = 0; index < 40; index++) {
                byte[] value = new byte[1 << 20];
                random.nextBytes(value);
                writes.put(("value-" + height + "-" + index).getBytes(), value);
            }
            chain.commit(writes);
        }
        chain.clock.addAndGet(900_000);
        chain.queue.sampleFreeSpace();
        // The first pass stops after the rename, so the next one also reads the segment back in recovery.
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.SEGMENTS_FSYNCED && armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("stop at " + step);
            }
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(sealer::runOnce).hasMessageContaining("stop at");

        sealer.runOnce();

        assertThat(sealer.sealFailure()).isNull();
        StateHistorySegment.Manifest manifest = sealer.manifests().getFirst();
        assertThat(manifest.to()).isEqualTo(2);
        assertThat(manifest.files()).filteredOn(StateHistorySegment.FileEntry::changes).hasSize(2)
                .allSatisfy(file -> {
                    assertThat(file.records()).isEqualTo(1);
                    assertThat(file.first()).isEqualTo(file.last());
                    assertThat(file.rawBytes()).isGreaterThan(StateHistoryChunks.CHUNK_MAX_BYTES);
                });
        Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        sealer.addStatus(status, chain.store.tipHeight());
        assertThat(status).containsEntry("recoveredSegments", 1L).containsEntry("discardedSegments", 0L);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        assertRoundTrip(chain, sealer.segmentDirectories().values().iterator().next());
    }

    /**
     * D4: with two missing levels above {@code segments/}, a failed fsync of the topmost existing directory fails the
     * seal; the retry fsyncs every level, up to that directory, before its rename. The fsync of that directory's parent,
     * which held it before the archive existed, may fail without stopping the seal.
     */
    @Test
    void everyCreatedLevelIsFsyncedBeforeTheRenameAfterAFailureAtTheTop() throws Exception {
        Path anchor = directory.toAbsolutePath();
        Path nested = anchor.resolve("nested");
        Path archive = nested.resolve("history");
        Path segments = archive.resolve(StateHistorySegment.SEGMENTS);
        StateHistorySettings settings = new StateHistorySettings(StateHistorySettings.DEFAULTS.queueMaxBytes(), 0,
                StateHistorySettings.DEFAULTS.maxRecordBytes(), java.util.Optional.of(archive.toString()))
                .withSealing(3, 1L << 30, 900);
        StateHistoryTestChain chain = chain(settings);
        chain.commitPayments(3, 2, new Random(7));
        assertThat(nested).doesNotExist();
        List<String> events = new ArrayList<>();
        StateHistorySealer sealer = chain.sealer("state-history", step -> events.add("step " + step));
        boolean[] failAnchor = {true};
        sealer.fsyncForTesting(path -> {
            Path absolute = path.toAbsolutePath();
            events.add(absolute.toString());
            if (absolute.equals(anchor) && failAnchor[0]) {
                failAnchor[0] = false;
                throw new java.io.IOException("fsync of the anchor failed");
            }
            if (absolute.equals(anchor.getParent())) {
                throw new java.io.IOException("fsync of the anchor's parent failed");
            }
            StateHistorySegment.fsync(path);
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(sealer::runOnce)
                .hasMessageContaining("fsync of the anchor failed");
        assertThat(segments).isDirectory();
        assertThat(sealer.segmentDirectories()).isEmpty();
        events.clear();
        sealer.runOnce();

        assertThat(sealer.sealFailure()).isNull();
        assertThat(sealer.manifests()).hasSize(1);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        int renamed = events.indexOf("step " + StateHistorySealer.Step.RENAMED);
        assertThat(renamed).isPositive();
        for (Path level : List.of(segments, archive, nested, anchor, anchor.getParent())) {
            assertThat(events.indexOf(level.toString())).as("%s", level).isNotNegative().isLessThan(renamed);
        }
    }

    /**
     * D4: directories created by a pass whose fsync failed are fsynced again by the retry, before its rename and its
     * {@code DeleteRange}.
     */
    @Test
    void aRetryAfterAFailedDirectoryFsyncSyncsTheDirectoriesBeforeTheDeleteRange() throws Exception {
        Path archive = directory.resolve("nested").resolve("history").toAbsolutePath();
        StateHistorySettings settings = new StateHistorySettings(StateHistorySettings.DEFAULTS.queueMaxBytes(), 0,
                StateHistorySettings.DEFAULTS.maxRecordBytes(), java.util.Optional.of(archive.toString()))
                .withSealing(3, 1L << 30, 900);
        StateHistoryTestChain chain = chain(settings);
        chain.commitPayments(3, 2, new Random(8));
        List<String> events = new ArrayList<>();
        StateHistorySealer sealer = chain.sealer("state-history",
                step -> events.add("step " + step));
        boolean[] failNext = {true};
        sealer.fsyncForTesting(path -> {
            // segments/ was created; the fsync of its parent, the archive directory, fails once.
            if (failNext[0] && path.toAbsolutePath().equals(archive)) {
                failNext[0] = false;
                throw new java.io.IOException("fsync failed");
            }
            events.add(path.toAbsolutePath().toString());
            StateHistorySegment.fsync(path);
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(sealer::runOnce).hasMessageContaining("fsync failed");
        assertThat(archive.resolve(StateHistorySegment.SEGMENTS)).isDirectory();
        events.clear();
        sealer.runOnce();

        assertThat(sealer.manifests()).hasSize(1);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        int renamed = events.indexOf("step " + StateHistorySealer.Step.RENAMED);
        int deleteRange = events.indexOf("step " + StateHistorySealer.Step.SEGMENTS_FSYNCED);
        assertThat(renamed).isPositive().isLessThan(deleteRange);
        for (Path synced : List.of(archive.getParent(), archive, archive.resolve(StateHistorySegment.SEGMENTS))) {
            assertThat(events.indexOf(synced.toString())).as("%s", synced).isNotNegative().isLessThan(renamed);
        }
    }

    /**
     * D4, T7: a chunk damaged after it was written and before the rename is caught by the decode check; nothing is
     * renamed, the range stays queued, and the next pass seals it.
     */
    @Test
    void aChunkDamagedBeforeTheRenameIsCaughtByTheDecodeCheck() throws Exception {
        StateHistoryTestChain chain = chain(StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900));
        chain.commitPayments(5, 20, new Random(7));
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer("state-history", step -> {
            if (step == StateHistorySealer.Step.FILES_WRITTEN && armed[0]) {
                armed[0] = false;
                Path segments = directory.resolve("ledger-history").resolve(StateHistorySegment.SEGMENTS);
                try (var temporary = Files.list(segments)) {
                    Path chunk = temporary.filter(path -> path.getFileName().toString()
                            .startsWith(StateHistorySegment.TEMP_PREFIX)).findFirst().orElseThrow()
                            .resolve("changes-0.zst");
                    byte[] bytes = Files.readAllBytes(chunk);
                    bytes[bytes.length / 2] ^= 0x01;
                    Files.write(chunk, bytes);
                }
            }
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(sealer::runOnce)
                .hasMessageContaining("changes-0.zst");

        assertThat(sealer.segmentDirectories()).isEmpty();
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 5});
        sealer.runOnce();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(5L);
        assertThat(chain.queue.queuedRanges()).isEmpty();
        assertRoundTrip(chain, sealer.segmentDirectories().values().iterator().next());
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
        List<StateHistoryChunks.BlockRow> blocks = StateHistoryTestChain.blockRows(segment);
        assertThat(blocks).extracting(StateHistoryChunks.BlockRow::height)
                .containsExactlyElementsOf(expected.keySet());
        for (StateHistoryChunks.BlockRow block : blocks) {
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
