package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D11, T20: {@code verify} and {@code block} check a body part against the trusted node's messages of each
 * height (an exact stub match), then by id and signature. Every tampering is refused with its height, also after the
 * node stripped the bodies (its stubs are enough), and {@code block} works from a bucket alone.
 */
@Timeout(180)
class StateHistoryBodyCheckTest {
    private static final String CHAIN = "state-history";
    private static final String NAMESPACE = "ab".repeat(32);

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
    void blockReturnsTheArchivedMessagesCheckedAgainstTheStubs() throws Exception {
        StateHistoryTestChain chain = chain("block");
        chain.store.pruneBodiesBelow(5); // the node keeps stubs only: they are enough
        StateHistoryRebuilder rebuilder = rebuilder(chain, StateHistorySource.local(
                StateHistoryFolderTest.archive(chain)));

        StateHistoryRebuilder.BlockAnswer answer = rebuilder.block(3);
        assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        assertThat(answer.messages()).hasSize(3);
        AppMessage stub = chain.store.block(3).orElseThrow().messages().get(1);
        StateHistoryRebuilder.ArchivedMessage message = answer.messages().get(1);
        assertThat(message.stub().messageId()).isEqualTo(stub.getMessageId());
        assertThat(message.body()).hasSize(40);
        assertThat(message.authProof()).hasSize(64);
        assertThat(rebuilder.block(11).status()).isEqualTo(StateHistoryRebuilder.Status.PENDING);
        assertThat(rebuilder.block(99).status()).isEqualTo(StateHistoryRebuilder.Status.NOT_ARCHIVED);

        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 10, progress -> { });
        assertThat(report.failure()).isNull();
        assertThat(report.bodyHeightsChecked()).isEqualTo(10);
    }

    /** T20: each tampering of a body part is refused by {@code block} and {@code verify}, naming the height. */
    @Test
    void everyTamperingIsRefusedWithItsHeight() throws Exception {
        List<UnaryOperator<List<byte[]>>> tamperings = List.of(
                messages -> replace(messages, 1, m -> copy(m).body(new byte[40]).build()),
                messages -> new ArrayList<>(messages.subList(0, 2)),
                messages -> {
                    List<byte[]> duplicated = new ArrayList<>(messages);
                    duplicated.add(messages.get(2));
                    return duplicated;
                },
                messages -> List.of(messages.get(1), messages.get(0), messages.get(2)),
                messages -> replace(messages, 0, m -> copy(m).topic("other").build()),
                messages -> replace(messages, 0, m -> copy(m).expiresAt(m.getExpiresAt() + 1).build()),
                messages -> replace(messages, 2, m -> {
                    byte[] proof = m.getAuthProof().clone();
                    proof[0] ^= 1;
                    return copy(m).authProof(proof).build();
                }),
                messages -> replace(messages, 1, m -> copy(m).authScheme(m.getAuthScheme() + 1).build()));
        int index = 0;
        for (UnaryOperator<List<byte[]>> tampering : tamperings) {
            StateHistoryTestChain chain = chain("tamper-" + index++);
            Path archive = StateHistoryFolderTest.archive(chain);
            Path segment = segmentHolding(archive, 7);
            TreeMap<Long, List<byte[]>> bodies = StateHistoryTestChain.bodyRecords(segment);
            bodies.put(7L, tampering.apply(bodies.get(7L)));
            StateHistoryTestChain.rewriteBodies(segment, bodies);
            StateHistoryRebuilder rebuilder = rebuilder(chain, StateHistorySource.local(archive));

            assertThatThrownBy(() -> rebuilder.block(7)).isInstanceOf(StateHistoryRefusal.class)
                    .hasMessageContaining("height 7")
                    .satisfies(refused -> assertThat(((StateHistoryRefusal) refused).height()).isEqualTo(7));
            assertThat(rebuilder.block(3).status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
            StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 10, progress -> { });
            assertThat(report.failedHeight()).as("tampering %d", index - 1).isEqualTo(7);
            assertThat(report.failure()).contains("height 7");
            assertThat(report.segmentsVerified()).noneMatch(name -> name.startsWith("6-"));
        }
    }

    /**
     * {@code verify} reads the body part of every segment that has one, also one an overlapping segment hides from the
     * cover: a body segment 1-10 beside a state-only segment 1-15, with a body chunk changed in place at the same size.
     */
    @Test
    void anOverlappingSegmentDoesNotHideADamagedBodyChunk() throws Exception {
        Overlap overlap = overlap("overlap");
        StateHistoryRebuilder.VerifyReport intact = rebuilder(overlap.chain(), StateHistorySource.local(
                overlap.archive())).verify(1, 15, progress -> { });
        assertThat(intact.failure()).isNull();
        assertThat(intact.passed()).isTrue();
        assertThat(intact.bodyHeightsChecked()).isEqualTo(10);

        byte[] content = Files.readAllBytes(overlap.chunkFile());
        content[content.length / 2] ^= 1;
        Files.write(overlap.chunkFile(), content);

        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), StateHistorySource.local(
                overlap.archive())).verify(1, 15, progress -> { });
        assertThat(report.passed()).isFalse();
        assertThat(report.failedHeight()).isEqualTo(1);
        assertThat(report.failure()).contains(overlap.bodySegment().getFileName() + "/"
                + overlap.chunkFile().getFileName()).contains("SHA-256");
    }

    /**
     * A truncated body chunk leaves its segment out of the archive (incomplete), and the state-only segment 1-15 still
     * covers its heights: {@code verify} refuses the local segment by name instead of passing.
     */
    @Test
    void aTruncatedLocalBodyChunkIsRefusedThoughAnotherSegmentCoversItsHeights() throws Exception {
        Overlap overlap = overlap("truncated");
        byte[] content = Files.readAllBytes(overlap.chunkFile());
        Files.write(overlap.chunkFile(), java.util.Arrays.copyOf(content, content.length / 2));

        StateHistoryRebuilder rebuilder = rebuilder(overlap.chain(), StateHistorySource.local(overlap.archive()));
        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 15, progress -> { });
        assertThat(report.failedHeight()).as("every height still rebuilds its root").isEqualTo(-1);
        assertThat(report.heightsVerified()).isEqualTo(15);
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString()
                .startsWith(overlap.bodySegment().getFileName().toString());
        // Out of range, it is not refused.
        assertThat(rebuilder.verify(11, 15, progress -> { }).segmentsRefused()).isEmpty();
    }

    /**
     * A shadowed segment supplies no replay piece, so its state-change chunk is never replayed: a change to it at the
     * same size is still found, by the check of every file of every segment in range, and the segment is refused.
     */
    @Test
    void aDamagedChangesChunkOfAShadowedSegmentIsRefused() throws Exception {
        Overlap overlap = overlap("shadowed-changes");
        StateHistorySegment.FileEntry changes = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(overlap.bodySegment()).orElseThrow()).files().stream()
                .filter(StateHistorySegment.FileEntry::changes).findFirst().orElseThrow();
        Path changesFile = overlap.bodySegment().resolve(changes.name());
        byte[] content = Files.readAllBytes(changesFile);
        content[content.length / 2] ^= 1;
        Files.write(changesFile, content);

        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), StateHistorySource.local(
                overlap.archive())).verify(1, 15, progress -> { });
        assertThat(report.failedHeight()).as("the covering segment rebuilds every root").isEqualTo(-1);
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString()
                .startsWith(overlap.bodySegment().getFileName() + ": " + changes.name())
                .contains("SHA-256");
    }

    /**
     * A store is written files first, manifest last. A store segment whose manifest is listed but a chunk is not is
     * damaged and refused; without its manifest it is an upload in progress and is not refused.
     */
    @Test
    void aStoreSegmentMissingAFileIsRefusedOnlyWhenItsManifestIsListed() throws Exception {
        StateHistoryTestChain chain = chain("store-partial");
        MemoryHistoryStore store = new MemoryHistoryStore();
        closing.add(chain.store.stateHistoryFolder(chain.settings, CHAIN, chain.clock::get, () -> Long.MAX_VALUE,
                StateHistoryFolder.Faults.NONE));
        StateHistoryUploader uploader = chain.store.stateHistoryUploader(chain.settings, CHAIN,
                new StateHistoryStores(List.of(new StateHistoryStores.Target("a", "memory", store)), NAMESPACE),
                chain.clock::get, StateHistoryUploader.Faults.NONE);
        closing.add(uploader);
        uploader.runOnce();
        String chunkKey = store.objects.keySet().stream()
                .filter(key -> key.contains("/" + StateHistorySegment.SEGMENTS + "/6-")
                        && !key.endsWith("/" + StateHistorySegment.MANIFEST))
                .findFirst().orElseThrow();
        store.objects.remove(chunkKey);

        StoreStateHistorySource damaged = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched-damaged")), 1L << 30);
        StateHistoryRebuilder rebuilder = rebuilder(chain, damaged);
        assertThat(rebuilder.problems()).anyMatch(problem -> problem.contains("incomplete"));
        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 10, progress -> { });
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString().startsWith("6-")
                .contains("missing or of another size");

        // As while the upload is still in progress: the manifest goes last.
        store.objects.remove(chunkKey.substring(0, chunkKey.lastIndexOf('/') + 1) + StateHistorySegment.MANIFEST);
        StoreStateHistorySource uploading = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched-uploading")), 1L << 30);
        assertThat(rebuilder(chain, uploading).verify(1, 10, progress -> { }).segmentsRefused()).isEmpty();
    }

    /**
     * Stores never delete a segment: a file of a shadowed store segment that is gone while its manifest stays is
     * refused, not taken for a segment removed during the run.
     */
    @Test
    void aShadowedStoreSegmentWithAFileGoneIsRefused() throws Exception {
        Overlap overlap = overlap("store-gone");
        MemoryHistoryStore store = new MemoryHistoryStore();
        StoreStateHistorySource bucket = bucket(store, overlap.archive(), "store-gone");
        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), removingChanges(bucket, store, overlap))
                .verify(1, 15, progress -> { });
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString()
                .startsWith(overlap.bodySegment().getFileName() + ": ").contains("is missing");
    }

    /** The same for a layered source whose segment is only in the store. */
    @Test
    void aShadowedSegmentOnlyInTheStoreOfALayeredSourceWithAFileGoneIsRefused() throws Exception {
        Overlap overlap = overlap("layered-gone");
        MemoryHistoryStore store = new MemoryHistoryStore();
        StoreStateHistorySource bucket = bucket(store, overlap.archive(), "layered-gone");
        Watched layered = removingChanges(StoreStateHistorySource.layered(overlap.archive(), bucket), store, overlap);
        StateHistorySegment.deleteTree(overlap.bodySegment());
        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), layered).verify(1, 15, progress -> { });
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString()
                .startsWith(overlap.bodySegment().getFileName() + ": ").contains("is missing");
    }

    /**
     * A layered source listed the store while a segment's upload was in progress; the upload then completed and local
     * retention removed the local copy. The check lists again and finds the segment whole: it is not refused.
     */
    @Test
    void aSegmentRemovedLocallyAfterItsUploadCompletedIsNotRefused() throws Exception {
        Overlap overlap = overlap("upload-completed");
        MemoryHistoryStore store = new MemoryHistoryStore();
        StoreStateHistorySource bucket = bucket(store, overlap.archive(), "upload-completed");
        String name = overlap.bodySegment().getFileName().toString();
        String changes = StateHistorySegment.readManifest(StateHistorySegment.parseName(overlap.bodySegment())
                .orElseThrow()).files().stream().filter(StateHistorySegment.FileEntry::changes).findFirst()
                .orElseThrow().name();
        Map<String, byte[]> late = new java.util.HashMap<>();
        for (String file : List.of(changes, StateHistorySegment.MANIFEST)) {
            String key = bucket.key(StateHistorySource.Kind.SEGMENT, name, file);
            late.put(key, store.objects.remove(key));
        }
        boolean[] done = {false};
        Watched source = new Watched(StoreStateHistorySource.layered(overlap.archive(), bucket), (segment, file) -> {
            if (segment.equals(name) && !done[0]) {
                done[0] = true;
                store.objects.putAll(late);
                StateHistorySegment.deleteTree(overlap.bodySegment());
            }
        });

        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), source).verify(1, 15, progress -> { });
        assertThat(overlap.bodySegment()).doesNotExist();
        assertThat(report.segmentsRefused()).isEmpty();
        assertThat(report.passed()).isTrue();
    }

    /** A local segment that loses a chunk and its manifest during the run, its directory kept, is refused. */
    @Test
    void aLocalSegmentThatLosesItsManifestButKeepsItsDirectoryIsRefused() throws Exception {
        Overlap overlap = overlap("manifest-gone");
        String name = overlap.bodySegment().getFileName().toString();
        String changes = StateHistorySegment.readManifest(StateHistorySegment.parseName(overlap.bodySegment())
                .orElseThrow()).files().stream().filter(StateHistorySegment.FileEntry::changes).findFirst()
                .orElseThrow().name();
        Watched source = new Watched(StateHistorySource.local(overlap.archive()), (segment, file) -> {
            if (segment.equals(name) && file.equals(changes)) {
                Files.deleteIfExists(overlap.bodySegment().resolve(changes));
                Files.deleteIfExists(overlap.bodySegment().resolve(StateHistorySegment.MANIFEST));
            }
        });

        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), source).verify(1, 15, progress -> { });
        assertThat(overlap.bodySegment()).isDirectory();
        assertThat(report.passed()).isFalse();
        assertThat(report.segmentsRefused()).singleElement().asString().startsWith(name + ": " + changes);
    }

    /**
     * A store listing with a segment's manifest but not one of its chunks (pages that straddle an upload) leaves the
     * segment out. A fresh scan decides: complete there, it is not refused; still lacking the chunk, it is.
     */
    @Test
    void aSegmentLeftOutByAStaleListingIsRefusedOnlyIfAFreshScanStillLeavesItOut() throws Exception {
        for (int staleListings : new int[]{1, Integer.MAX_VALUE}) {
            Overlap overlap = overlap("stale-" + (staleListings == 1 ? "once" : "always"));
            String name = overlap.bodySegment().getFileName().toString();
            String blocks = StateHistorySegment.readManifest(StateHistorySegment.parseName(overlap.bodySegment())
                    .orElseThrow()).files().stream().map(StateHistorySegment.FileEntry::name)
                    .filter(file -> StateHistoryChunks.isFile(StateHistorySegment.BLOCKS, file)).findFirst()
                    .orElseThrow();
            int[] stale = {0};
            MemoryHistoryStore store = new MemoryHistoryStore() {
                @Override
                public List<Listed> list(String prefix) throws IOException {
                    List<Listed> listed = super.list(prefix);
                    if (!prefix.endsWith("/" + StateHistorySegment.SEGMENTS + "/") || stale[0] <= 0) {
                        return listed;
                    }
                    stale[0]--;
                    return listed.stream().filter(entry -> !entry.key().endsWith("/" + name + "/" + blocks))
                            .toList();
                }
            };
            StoreStateHistorySource bucket = bucket(store, overlap.archive(), "stale-" + staleListings);
            StateHistoryRebuilder rebuilder = rebuilder(overlap.chain(), bucket);
            stale[0] = staleListings;

            StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 15, progress -> { });
            if (staleListings == 1) {
                assertThat(report.segmentsRefused()).isEmpty();
                assertThat(report.passed()).isTrue();
            } else {
                assertThat(report.passed()).isFalse();
                assertThat(report.segmentsRefused()).singleElement().asString().startsWith(name + ": ")
                        .contains("missing or of another size");
            }
        }
    }

    /** A store source over a memory store holding every segment of {@code archive}, as an uploader puts them. */
    private StoreStateHistorySource bucket(MemoryHistoryStore store, Path archive, String name) throws IOException {
        StoreStateHistorySource bucket = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched-" + name)), 1L << 30);
        try (var segments = Files.list(archive.resolve(StateHistorySegment.SEGMENTS))) {
            for (Path segment : segments.toList()) {
                if (StateHistorySegment.parseName(segment.getFileName().toString()).isEmpty()) {
                    continue;
                }
                try (var files = Files.list(segment)) {
                    for (Path file : files.toList()) {
                        store.objects.put(bucket.key(StateHistorySource.Kind.SEGMENT,
                                segment.getFileName().toString(), file.getFileName().toString()),
                                Files.readAllBytes(file));
                    }
                }
            }
        }
        return bucket;
    }

    /** {@code source}, with the body segment's state-change chunk removed from {@code store} when it is first read. */
    private static Watched removingChanges(StateHistorySource source, MemoryHistoryStore store, Overlap overlap)
            throws IOException {
        String name = overlap.bodySegment().getFileName().toString();
        String changes = StateHistorySegment.readManifest(StateHistorySegment.parseName(overlap.bodySegment())
                .orElseThrow()).files().stream().filter(StateHistorySegment.FileEntry::changes).findFirst()
                .orElseThrow().name();
        return new Watched(source, (segment, file) -> {
            if (segment.equals(name) && file.equals(changes)) {
                store.objects.keySet().removeIf(key -> key.endsWith("/" + name + "/" + changes));
            }
        });
    }

    /** A replay that fails early reads no file of a later segment before it reports. */
    @Test
    void anEarlyReplayFailureReadsNoFileOfALaterSegment() throws Exception {
        StateHistoryTestChain chain = chain("early-failure");
        Path archive = StateHistoryFolderTest.archive(chain);
        String later = segmentHolding(archive, 6).getFileName().toString();
        List<String> laterReads = new ArrayList<>();
        Watched source = new Watched(StateHistorySource.local(archive), (name, file) -> {
            if (name.equals(later)) {
                laterReads.add(file);
            }
        });
        StateHistoryRebuilder.Trust honest = trust(chain);
        StateHistoryRebuilder.Trust wrongAtTwo = new StateHistoryRebuilder.Trust() {
            @Override
            public Optional<byte[]> stateRoot(long height) throws IOException {
                return height == 2 ? Optional.of(new byte[32]) : honest.stateRoot(height);
            }

            @Override
            public long tipHeight() throws IOException {
                return honest.tipHeight();
            }

            @Override
            public Optional<List<StateHistoryRebuilder.MessageStub>> messages(long height) throws IOException {
                return honest.messages(height);
            }

            @Override
            public String describe() {
                return "wrong root at 2";
            }
        };

        StateHistoryRebuilder.VerifyReport report = rebuilder(chain, source, wrongAtTwo).verify(1, 10, progress -> { });
        assertThat(report.failedHeight()).isEqualTo(2);
        assertThat(laterReads).isEmpty();
    }

    /**
     * A shadowed segment removed between the scan and the file check (local retention on a live node) is reported as
     * removed, not refused.
     */
    @Test
    void aShadowedSegmentRemovedDuringTheRunIsNotRefused() throws Exception {
        Overlap overlap = overlap("removed");
        String name = overlap.bodySegment().getFileName().toString();
        String changes = StateHistorySegment.readManifest(StateHistorySegment.parseName(overlap.bodySegment())
                .orElseThrow()).files().stream().filter(StateHistorySegment.FileEntry::changes).findFirst()
                .orElseThrow().name();
        Watched source = new Watched(StateHistorySource.local(overlap.archive()), (segment, file) -> {
            if (segment.equals(name) && file.equals(changes)) {
                StateHistorySegment.deleteTree(overlap.bodySegment());
            }
        });
        List<String> progress = new ArrayList<>();

        StateHistoryRebuilder.VerifyReport report = rebuilder(overlap.chain(), source).verify(1, 15, progress::add);
        assertThat(overlap.bodySegment()).doesNotExist();
        assertThat(report.segmentsRefused()).isEmpty();
        assertThat(report.passed()).isTrue();
        assertThat(progress).anyMatch(line -> line.contains(name) && line.contains("removed during the run"));
    }

    /** A source that reports each file it is asked for, before it serves it. */
    private record Watched(StateHistorySource delegate, FileHook onFile) implements StateHistorySource {
        @Override
        public List<String> names(Kind kind) throws IOException {
            return delegate.names(kind);
        }

        @Override
        public byte[] manifest(Kind kind, String name) throws IOException {
            return delegate.manifest(kind, name);
        }

        @Override
        public long size(Kind kind, String name, String file) throws IOException {
            return delegate.size(kind, name, file);
        }

        @Override
        public Path file(Kind kind, String name, String file) throws IOException {
            onFile.accept(name, file);
            return delegate.file(kind, name, file);
        }

        @Override
        public long entrySize(String name) throws IOException {
            return delegate.entrySize(name);
        }

        @Override
        public Path entryFile(String name) throws IOException {
            return delegate.entryFile(name);
        }

        @Override
        public boolean marked(String marker, Kind kind, String name) {
            return delegate.marked(marker, kind, name);
        }

        @Override
        public void mark(String marker, Kind kind, String name, byte[] content) throws IOException {
            delegate.mark(marker, kind, name, content);
        }

        @Override
        public void unmark(String marker, Kind kind, String name) throws IOException {
            delegate.unmark(marker, kind, name);
        }

        @Override
        public boolean local(Kind kind, String name) {
            return delegate.local(kind, name);
        }
    }

    @FunctionalInterface
    private interface FileHook {
        void accept(String name, String file) throws IOException;
    }

    /** A body segment 1-10 and, copied beside it, a state-only segment 1-15 of the same chain. */
    private record Overlap(StateHistoryTestChain chain, Path archive, Path bodySegment, Path chunkFile) {
    }

    private Overlap overlap(String name) throws Exception {
        StateHistoryTestChain bodies = chain(name + "-bodies",
                StateHistoryBodyArchiveTest.SETTINGS.withSealing(10, 1L << 30, 900), 15); // seals 1-10
        StateHistoryTestChain stateOnly = chain(name + "-state",
                StateHistoryFolderTest.SETTINGS.withSealing(15, 1L << 30, 900), 15); // seals 1-15
        Path archive = StateHistoryFolderTest.archive(bodies);
        Path bodySegment = segmentHolding(archive, 1);
        assertThat(StateHistorySegment.parseName(bodySegment.getFileName().toString()).orElseThrow())
                .containsExactly(1, 10);
        Path stateSegment = segmentHolding(StateHistoryFolderTest.archive(stateOnly), 15);
        Path copied = archive.resolve(StateHistorySegment.SEGMENTS).resolve(stateSegment.getFileName());
        Files.createDirectories(copied);
        try (var files = Files.list(stateSegment)) {
            for (Path file : files.toList()) {
                Files.copy(file, copied.resolve(file.getFileName()));
            }
        }
        StateHistorySegment.FileEntry chunk = StateHistorySegment.readManifest(
                StateHistorySegment.parseName(bodySegment).orElseThrow()).files().stream()
                .filter(StateHistorySegment.FileEntry::bodies).findFirst().orElseThrow();
        return new Overlap(bodies, archive, bodySegment, bodySegment.resolve(chunk.name()));
    }

    /** A height whose archived messages add up to more than a block holds is refused there, before its messages. */
    @Test
    void aHeightWithMoreMessageBytesThanABlockIsRefused() throws Exception {
        StateHistoryTestChain chain = chain("oversized");
        Path archive = StateHistoryFolderTest.archive(chain);
        Path segment = segmentHolding(archive, 7);
        TreeMap<Long, List<byte[]>> bodies = StateHistoryTestChain.bodyRecords(segment);
        AppMessage first = StateHistoryChunks.decodeMessage(bodies.get(7L).get(0));
        List<byte[]> oversized = new ArrayList<>();
        for (int message = 0; message < 17; message++) {
            oversized.add(StateHistoryChunks.encodeMessage(copy(first).body(new byte[1_000_000]).build()));
        }
        bodies.put(7L, oversized);
        StateHistoryTestChain.rewriteBodies(segment, bodies);
        StateHistoryRebuilder rebuilder = rebuilder(chain, StateHistorySource.local(archive));

        assertThatThrownBy(() -> rebuilder.block(7)).isInstanceOf(StateHistoryRefusal.class)
                .hasMessageContaining("bytes of messages for height 7")
                .satisfies(refused -> assertThat(((StateHistoryRefusal) refused).height()).isEqualTo(7));
    }

    /** T20: {@code block} from a bucket only, with no local archive. */
    @Test
    void blockWorksFromABucketAlone() throws Exception {
        StateHistoryTestChain chain = chain("bucket");
        MemoryHistoryStore store = new MemoryHistoryStore();
        StateHistorySettings settings = chain.settings;
        closing.add(chain.store.stateHistoryFolder(settings, CHAIN, chain.clock::get, () -> Long.MAX_VALUE,
                StateHistoryFolder.Faults.NONE));
        StateHistoryUploader uploader = chain.store.stateHistoryUploader(settings, CHAIN,
                new StateHistoryStores(List.of(new StateHistoryStores.Target("a", "memory", store)), NAMESPACE),
                chain.clock::get, StateHistoryUploader.Faults.NONE);
        closing.add(uploader);
        uploader.runOnce();

        StoreStateHistorySource bucket = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched")), 1L << 30);
        StateHistoryRebuilder rebuilder = rebuilder(chain, bucket);
        StateHistoryRebuilder.BlockAnswer answer = rebuilder.block(8);
        assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
        assertThat(answer.messages()).extracting(message -> java.util.HexFormat.of().formatHex(
                message.stub().messageId())).containsExactlyElementsOf(chain.store.block(8).orElseThrow().messages()
                .stream().map(AppMessage::getMessageIdHex).toList());
    }

    /** A trust source without stubs cannot check bodies: unavailable, never a pass. */
    @Test
    void aTrustSourceWithoutStubsIsUnavailable() throws Exception {
        StateHistoryTestChain chain = chain("no-stubs");
        StateHistoryRebuilder rebuilder = rebuilder(chain, StateHistorySource.local(
                StateHistoryFolderTest.archive(chain)), StateHistoryRebuilderTest.trust(chain));
        assertThatThrownBy(() -> rebuilder.block(2)).isInstanceOf(StateHistoryRebuilder.TrustUnavailable.class);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private StateHistoryTestChain chain(String name) throws Exception {
        return chain(name, StateHistoryBodyArchiveTest.SETTINGS, 12);
    }

    private StateHistoryTestChain chain(String name, StateHistorySettings settings, int heights) throws Exception {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve(name), settings);
        closing.add(chain);
        long seq = 0;
        for (int height = 1; height <= heights; height++) {
            chain.commit(StateHistoryTestChain.payments(height, 2, new java.util.Random(height)),
                    StateHistoryTestChain.signedMessages(CHAIN, "payments", seq + 1, 3, 40));
            seq += 3;
        }
        StateHistorySealer sealer = chain.sealer();
        closing.add(sealer);
        sealer.runOnce(); // 1-5, 6-10
        return chain;
    }

    private StateHistoryRebuilder rebuilder(StateHistoryTestChain chain, StateHistorySource source)
            throws IOException {
        return rebuilder(chain, source, trust(chain));
    }

    private StateHistoryRebuilder rebuilder(StateHistoryTestChain chain, StateHistorySource source,
                                            StateHistoryRebuilder.Trust trust) throws IOException {
        StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(source, CHAIN,
                java.util.HexFormat.of().formatHex(chain.store.stateCommitmentIdentity().genesisId()),
                chain.store.stateCommitmentIdentity().profile().id(), trust,
                Files.createDirectories(directory.resolve("work-" + System.nanoTime())), 2,
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
        closing.add(rebuilder);
        return rebuilder;
    }

    /** The test chain's roots, and its messages as stubs (what a stripped node's block route reports). */
    static StateHistoryRebuilder.Trust trust(StateHistoryTestChain chain) {
        StateHistoryRebuilder.Trust roots = StateHistoryRebuilderTest.trust(chain);
        return new StateHistoryRebuilder.Trust() {
            @Override
            public Optional<byte[]> stateRoot(long height) throws IOException {
                return roots.stateRoot(height);
            }

            @Override
            public long tipHeight() throws IOException {
                return roots.tipHeight();
            }

            @Override
            public Optional<List<StateHistoryRebuilder.MessageStub>> messages(long height) {
                return chain.store.block(height).map(block -> block.messages().stream()
                        .map(StateHistoryRebuilder.MessageStub::of).toList());
            }

            @Override
            public String describe() {
                return "test chain";
            }
        };
    }

    private static Path segmentHolding(Path archive, long height) throws IOException {
        try (var listed = Files.list(archive.resolve(StateHistorySegment.SEGMENTS))) {
            return listed.filter(path -> StateHistorySegment.parseName(path.getFileName().toString())
                    .map(range -> range[0] <= height && range[1] >= height).orElse(false)).findFirst().orElseThrow();
        }
    }

    private static AppMessage.AppMessageBuilder copy(AppMessage m) {
        return AppMessage.builder().version(m.getVersion()).messageId(m.getMessageId()).chainId(m.getChainId())
                .topic(m.getTopic()).sender(m.getSender()).senderSeq(m.getSenderSeq()).expiresAt(m.getExpiresAt())
                .body(m.getBody()).authScheme(m.getAuthScheme()).authProof(m.getAuthProof());
    }

    private static List<byte[]> replace(List<byte[]> messages, int ordinal, UnaryOperator<AppMessage> change) {
        List<byte[]> changed = new ArrayList<>(messages);
        changed.set(ordinal, StateHistoryChunks.encodeMessage(change.apply(
                StateHistoryChunks.decodeMessage(messages.get(ordinal)))));
        return changed;
    }
}
