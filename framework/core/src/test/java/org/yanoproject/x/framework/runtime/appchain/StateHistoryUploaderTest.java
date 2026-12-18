package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR-076 D7: the uploader (files first, manifest last, each verified before the marker; a crash mid-upload resumes
 * without duplicates; a checksum mismatch is never marked), store outages (T9: sealing goes on, nothing is deleted,
 * uploads resume; a stop mid-upload ends promptly), the deletion rule with coverage (T12, T17: sole copies go only
 * when every store holds them and a newer snapshot is verified; a part removed from the store is a gap), and stores
 * that cannot list refused at start.
 */
@Timeout(180)
class StateHistoryUploaderTest {
    private static final String NAMESPACE = "ab".repeat(32);
    private static final String PREFIX = "v1/" + NAMESPACE + "/history/";
    private static final StateHistorySettings SETTINGS = StateHistoryFolderTest.SETTINGS.withSnapshots(10, 2)
            .withUpload(new StateHistorySettings.Upload(List.of("a"), StateHistorySettings.LocalRetention.parse("1"),
                    0));

    @TempDir
    Path directory;

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (int index = closing.size() - 1; index >= 0; index--) {
            closing.get(index).close();
        }
    }

    /** T7: files then manifest under the chain's prefix, a marker per object, and nothing put twice on a rerun. */
    @Test
    void uploadsEveryObjectVerifiedThenMarksIt() throws Exception {
        Fixture fixture = fixture("uploads", SETTINGS, StateHistoryUploader.Faults.NONE, new MemoryHistoryStore());
        fixture.chain.commitPayments(25, 3, new Random(1));
        fixture.sealer.runOnce();
        fixture.folder.runOnce(); // 10
        fixture.folder.runOnce(); // 20
        fixture.uploader.runOnce();

        MemoryHistoryStore store = fixture.stores.get(0);
        List<String> segments = names(fixture, "segments");
        List<String> snapshots = names(fixture, "snapshots");
        assertThat(segments).hasSize(5);
        assertThat(snapshots).hasSize(2);
        for (String segment : segments) {
            assertThat(store.keys(PREFIX + "segments/" + segment + "/"))
                    .contains(PREFIX + "segments/" + segment + "/manifest.json").hasSizeGreaterThan(1);
            assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segment, "a")).isTrue();
        }
        for (String snapshot : snapshots) {
            assertThat(store.keys(PREFIX + "snapshots/" + snapshot + "/"))
                    .contains(PREFIX + "snapshots/" + snapshot + "/manifest.json");
            assertThat(fixture.marked(StateHistorySource.Kind.SNAPSHOT, snapshot, "a")).isTrue();
        }
        assertThat(store.objects.keySet()).allMatch(key -> key.startsWith(PREFIX));
        // Without a confirmed checksum (a file store), each object was read back.
        assertThat(store.gets.get()).isEqualTo(store.objects.size());
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("state", "OK").containsEntry("uploadBacklogObjects", 0L)
                .containsEntry("storeKeyPrefix", PREFIX).containsEntry("uploads", 7L);

        int puts = store.puts.get();
        fixture.uploader.runOnce();
        assertThat(store.puts.get()).as("a marked object is not put again").isEqualTo(puts);
    }

    /** T7: a crash after some files, or after the manifest but before the marker, resumes with no duplicate. */
    @Test
    void aCrashMidUploadResumesWithoutDuplicates() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        AtomicBoolean crashFile = new AtomicBoolean(true);
        AtomicBoolean crashManifest = new AtomicBoolean(false);
        Fixture fixture = fixture("crash", SETTINGS, (step, alias, key) -> {
            if (step == StateHistoryUploader.Step.FILE_VERIFIED && crashFile.getAndSet(false)
                    || step == StateHistoryUploader.Step.MANIFEST_VERIFIED && crashManifest.getAndSet(false)) {
                throw new IOException("the node crashed");
            }
        }, store);
        fixture.chain.commitPayments(12, 3, new Random(2));
        fixture.sealer.runOnce();
        String first = names(fixture, "segments").get(0);

        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("the node crashed");
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, first, "a")).isFalse();
        assertThat(store.keys(PREFIX + "segments/" + first + "/")).hasSize(1)
                .noneMatch(key -> key.endsWith("manifest.json"));

        crashManifest.set(true);
        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("the node crashed");
        assertThat(store.keys(PREFIX + "segments/" + first + "/")).anyMatch(key -> key.endsWith("manifest.json"));
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, first, "a")).isFalse();

        // A restarted uploader: the objects already there count as uploaded once their checksum matches.
        fixture.chain.store.stopStateHistoryUploaderForTesting();
        StateHistoryUploader restarted = fixture.chain.store.stateHistoryUploader(SETTINGS, "state-history",
                fixture.openStores(), fixture.chain.clock::get, StateHistoryUploader.Faults.NONE);
        restarted.runOnce();
        for (String segment : names(fixture, "segments")) {
            assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segment, "a")).isTrue();
        }
        assertThat(store.created.get()).as("each object created once").isEqualTo(store.objects.size());
    }

    /** T7: an object the store returns with other bytes, or confirms with another SHA-256, is not marked. */
    @Test
    void aChecksumMismatchIsNeverMarked() throws Exception {
        MemoryHistoryStore readBack = new MemoryHistoryStore();
        readBack.corrupting.set(true);
        Fixture fixture = fixture("read-back", SETTINGS, StateHistoryUploader.Faults.NONE, readBack);
        fixture.chain.commitPayments(6, 2, new Random(3));
        fixture.sealer.runOnce();
        String segment = names(fixture, "segments").get(0);
        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("another SHA-256 than the local file");
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segment, "a")).isFalse();
        assertThat(fixture.status()).containsEntry("state", "DEGRADED").containsKey("uploadFailure");

        MemoryHistoryStore lying = new MemoryHistoryStore();
        lying.confirming.set(true);
        lying.lying.set(true);
        Fixture other = fixture("confirmed", SETTINGS, StateHistoryUploader.Faults.NONE, lying);
        other.chain.commitPayments(6, 2, new Random(3));
        other.sealer.runOnce();
        assertThatThrownBy(other.uploader::runOnce).hasMessageContaining("another SHA-256");
        assertThat(other.marked(StateHistorySource.Kind.SEGMENT, names(other, "segments").get(0), "a")).isFalse();
        assertThat(lying.gets.get()).as("a confirmed checksum is not read back").isZero();
    }

    /**
     * T9: while the store is down the chain keeps committing and sealing, nothing is deleted locally and the archive
     * is DEGRADED; when it is back the uploads resume and retention deletes what every store holds.
     */
    @Test
    void aStoreOutageDeletesNothingAndUploadsResume() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        store.down.set(true);
        Fixture fixture = fixture("outage", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(25, 2, new Random(4));
        fixture.sealer.runOnce();
        fixture.folder.runOnce(); // 10
        fixture.folder.runOnce(); // 20
        fixture.verify(10);
        fixture.verify(20);
        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("503");
        fixture.chain.commitPayments(5, 2, new Random(5));
        fixture.sealer.runOnce();
        fixture.folder.runOnce(); // 30
        assertThat(names(fixture, "segments")).hasSize(6);
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("deletedSegments", 0L);
        assertThat((List<?>) status.get("stores")).singleElement()
                .satisfies(entry -> assertThat(((Map<?, ?>) entry).get("state")).isEqualTo("FAILING"));

        store.down.set(false);
        fixture.uploader.runOnce();
        fixture.folder.runOnce();
        // Every segment at or below the newest verified snapshot (20) went; 21-25 and 26-30 stay.
        assertThat(names(fixture, "segments")).hasSize(2);
        assertThat(fixture.status()).containsEntry("state", "OK").containsEntry("deletedSegments", 4L);
    }

    /** T9: a runtime stop during an upload ends promptly and leaves the object unmarked. */
    @Test
    void aStopDuringAnUploadEndsPromptly() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        store.putEntered = new CountDownLatch(1);
        store.putRelease = new CountDownLatch(1);
        Fixture fixture = fixture("stop", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(6, 2, new Random(6));
        fixture.sealer.runOnce();
        fixture.uploader.start("stop");
        assertThat(store.putEntered.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        fixture.chain.store.stopStateHistoryUploaderForTesting();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(4_000);
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, names(fixture, "segments").get(0), "a"))
                .isFalse();
        assertThat(store.objects).isEmpty();
    }

    /**
     * Addendum to D7 rule 2: segments every store holds stay while no snapshot at or above them is verified, and
     * are reported as awaiting verify; each verified snapshot lets the segments below it go.
     */
    @Test
    void segmentsStayUntilTheSnapshotAboveThemIsVerified() throws Exception {
        Fixture fixture = fixture("awaiting", SETTINGS, StateHistoryUploader.Faults.NONE, new MemoryHistoryStore());
        fixture.chain.commitPayments(25, 2, new Random(7));
        fixture.sealer.runOnce();
        fixture.folder.runOnce(); // 10
        fixture.folder.runOnce(); // 20
        fixture.uploader.runOnce();
        MemoryHistoryStore store = fixture.stores.get(0);
        int reads = store.gets.get();
        fixture.folder.runOnce();
        assertThat(store.gets.get()).as("segments awaiting verify never reach the store").isEqualTo(reads);
        List<String> segments = names(fixture, "segments");
        assertThat(segments).hasSize(5);
        Map<String, Object> status = fixture.status();
        // 1-5 .. 16-20 are held by the store and await verify; 21-25 is the newest and stays anyway.
        assertThat(status).containsEntry("awaitingVerifySegments", 4L).containsEntry("deletedSegments", 0L);
        assertThat((Long) status.get("awaitingVerifyBytes")).isPositive();

        fixture.verify(10);
        fixture.folder.runOnce();
        assertThat(store.gets.get()).as("each deleted segment was read back first").isGreaterThan(reads);
        assertThat(names(fixture, "segments")).containsExactlyElementsOf(segments.subList(2, 5));
        assertThat(fixture.status()).containsEntry("awaitingVerifySegments", 2L)
                .containsEntry("deletedSegments", 2L);

        fixture.verify(20);
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).containsExactly(segments.get(4));
        // The deleted heights stay covered: the store holds them.
        fixture.sealer.checkNow();
        Map<String, Object> after = fixture.status();
        assertThat(after).containsEntry("awaitingVerifySegments", 0L).containsEntry("awaitingVerifyBytes", 0L)
                .containsEntry("deletedSegments", 4L);
        assertThat(after).containsEntry("gapCount", 0).containsEntry("state", "OK");
    }

    /**
     * D7 rule 1 with several stores: a sole copy goes only when every store holds it; without stores, or with
     * {@code local-retention=all}, it never goes, verified or not.
     */
    @Test
    void soleCopiesGoOnlyWhenEveryStoreHoldsThem() throws Exception {
        StateHistorySettings two = SETTINGS.withUpload(new StateHistorySettings.Upload(List.of("a", "b"),
                StateHistorySettings.LocalRetention.parse("1"), 0));
        MemoryHistoryStore b = new MemoryHistoryStore();
        b.down.set(true);
        Fixture fixture = fixture("two", two, StateHistoryUploader.Faults.NONE, new MemoryHistoryStore(), b);
        fixture.chain.commitPayments(25, 2, new Random(8));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        fixture.folder.runOnce();
        fixture.verify(20);
        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("store 'b'");
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).as("store b lacks them").hasSize(5);

        b.down.set(false);
        fixture.uploader.runOnce();
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).hasSize(1);

        // No store: nothing a node alone holds is deleted, even with a retention setting and a verified snapshot.
        StateHistorySettings alone = SETTINGS.withUpload(new StateHistorySettings.Upload(List.of(),
                StateHistorySettings.LocalRetention.parse("1"), 0));
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("alone"), alone);
        closing.add(chain);
        chain.commitPayments(25, 2, new Random(8));
        chain.sealer().runOnce();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(alone, "state-history", chain.clock::get,
                () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        folder.runOnce();
        folder.runOnce();
        new LocalStateHistorySource(StateHistoryFolderTest.archive(chain)).mark(StateHistorySource.VERIFIED,
                StateHistorySource.Kind.SNAPSHOT, StateHistoryFolderTest.snapshots(chain).get(1).getFileName()
                        .toString(), "{}".getBytes(StandardCharsets.UTF_8));
        folder.runOnce();
        try (Stream<Path> listed = Files.list(StateHistoryFolderTest.archive(chain).resolve("segments"))) {
            assertThat(listed.filter(Files::isDirectory).count()).isEqualTo(5);
        }
    }

    /**
     * T12: an archive whose old segments were deleted locally rebuilds from the store's copies; T17: a part removed
     * from the store afterwards is a gap, and the archive is DEGRADED.
     */
    @Test
    void aPartRemovedFromTheStoreIsAGap() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("removed", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(25, 2, new Random(9));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        fixture.folder.runOnce();
        fixture.verify(20);
        fixture.uploader.runOnce();
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).hasSize(1);

        // The rebuilder reads the store's copies through the layered source.
        StoreStateHistorySource remote = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched")), 1L << 30);
        StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(
                StoreStateHistorySource.layered(fixture.archive(), remote), "state-history",
                java.util.HexFormat.of().formatHex(fixture.chain.store.stateCommitmentIdentity().genesisId()),
                fixture.chain.store.stateCommitmentIdentity().profile().id(),
                StateHistoryRebuilderTest.trust(fixture.chain), directory.resolve("work"), 2,
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
        closing.add(rebuilder);
        assertThat(rebuilder.verify(1, 25, line -> { }).passed()).isTrue();

        fixture.sealer.checkNow();
        assertThat(fixture.status()).containsEntry("gapCount", 0);
        String part = store.keys(PREFIX + "segments/").stream().filter(key -> !key.endsWith("manifest.json"))
                .findFirst().orElseThrow();
        byte[] removed = store.objects.remove(part);
        // Every store is listed again each interval.
        fixture.chain.clock.addAndGet(StateHistoryUploader.RELIST_INTERVAL_MS);
        fixture.uploader.runOnce();
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("state", "DEGRADED");
        assertThat((Integer) status.get("gapCount")).isPositive();

        // The part put back: the next listing closes the gap, with no restart.
        store.objects.put(part, removed);
        fixture.uploader.runOnce();
        assertThat(fixture.status().get("gapCount")).as("not listed again before the interval").isNotEqualTo(0);
        fixture.chain.clock.addAndGet(StateHistoryUploader.RELIST_INTERVAL_MS);
        fixture.uploader.runOnce();
        assertThat(fixture.status()).containsEntry("gapCount", 0).containsEntry("state", "OK");
    }

    /**
     * D7 rule 1 at delete time (r15c): a store copy removed or damaged after its upload, with its listing unchanged,
     * fails the read-back just before the delete, so the local copy stays and the status says why.
     */
    @Test
    void aStoreCopyDamagedAfterUploadKeepsTheLocalCopy() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("damaged", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(25, 2, new Random(11));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        fixture.folder.runOnce();
        fixture.uploader.runOnce();
        List<String> segments = names(fixture, "segments");
        String damagedKey = part(store, segments.get(0));
        byte[] original = store.objects.get(damagedKey).clone();
        byte[] damaged = original.clone();
        damaged[damaged.length / 2] ^= 1;
        store.objects.put(damagedKey, damaged);
        String removedKey = part(store, segments.get(1));
        byte[] removed = store.objects.remove(removedKey);
        fixture.verify(20);

        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).containsExactly(segments.get(0), segments.get(1), segments.get(4));
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("heldByStoreCheck", 2L).containsEntry("state", "DEGRADED");
        assertThat((String) status.get("storeCheckFailure")).contains(segments.get(0));

        // A store that does not answer keeps everything too, and is asked once per pass, not once per object.
        store.objects.put(damagedKey, original);
        store.objects.put(removedKey, removed);
        store.down.set(true);
        int calls = store.getCalls.get();
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).hasSize(3);
        assertThat(store.getCalls.get()).isEqualTo(calls + 1);
        assertThat(fixture.status()).containsEntry("heldByStoreCheck", 2L);

        store.down.set(false);
        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).containsExactly(segments.get(4));
        assertThat(fixture.status()).containsEntry("heldByStoreCheck", 0L).doesNotContainKey("storeCheckFailure");
    }

    /**
     * A local manifest that cannot be read at delete time concerns that object only: it stays, and later eligible
     * objects are still checked against the stores and deleted.
     */
    @Test
    void anUnreadableLocalManifestKeepsOnlyItsObject() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("unreadable", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(25, 2, new Random(11));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        fixture.folder.runOnce();
        fixture.uploader.runOnce();
        List<String> segments = names(fixture, "segments");
        Path manifest = fixture.archive().resolve("segments").resolve(segments.get(0)).resolve("manifest.json");
        assumeTrue(Files.getFileStore(manifest).supportsFileAttributeView(PosixFileAttributeView.class));
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(manifest);
        Files.setPosixFilePermissions(manifest, Set.of());
        try {
            assumeTrue(!Files.isReadable(manifest), "the test runs with permission to read any file");
            fixture.verify(20);

            fixture.folder.runOnce();
            assertThat(names(fixture, "segments")).containsExactly(segments.get(0), segments.get(4));
            Map<String, Object> status = fixture.status();
            assertThat(status).containsEntry("heldByStoreCheck", 1L);
            assertThat((String) status.get("storeCheckFailure")).contains(segments.get(0)).contains("cannot be read");
        } finally {
            Files.setPosixFilePermissions(manifest, permissions);
        }

        fixture.folder.runOnce();
        assertThat(names(fixture, "segments")).containsExactly(segments.get(4));
        assertThat(fixture.status()).containsEntry("heldByStoreCheck", 0L).doesNotContainKey("storeCheckFailure");
    }

    /** A local file that does not match its manifest is skipped and reported; the other objects are uploaded. */
    @Test
    void aBadLocalFileDoesNotHoldBackTheOthers() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("bad-local", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(15, 2, new Random(12));
        fixture.sealer.runOnce();
        List<String> segments = names(fixture, "segments");
        Path bad;
        try (Stream<Path> files = Files.list(fixture.archive().resolve("segments").resolve(segments.get(0)))) {
            bad = files.filter(file -> !file.getFileName().toString().equals("manifest.json")).findFirst()
                    .orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(bad);
        bytes[bytes.length / 2] ^= 1;
        Files.write(bad, bytes);

        fixture.uploader.runOnce();
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segments.get(0), "a")).isFalse();
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segments.get(1), "a")).isTrue();
        assertThat(fixture.marked(StateHistorySource.Kind.SEGMENT, segments.get(2), "a")).isTrue();
        assertThat(store.keys(PREFIX + "segments/" + segments.get(0) + "/"))
                .noneMatch(key -> key.endsWith("manifest.json"));
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("uploadLocalMismatches", 1).containsEntry("state", "DEGRADED");
        assertThat((String) status.get("uploadFailure")).contains("does not match its manifest");

        // The operator removes the damaged local object: it is no longer reported.
        StateHistorySegment.deleteTree(fixture.archive().resolve("segments").resolve(segments.get(0)));
        fixture.uploader.runOnce();
        assertThat(fixture.status()).containsEntry("uploadLocalMismatches", 0).doesNotContainKey("uploadFailure");
    }

    private static String part(MemoryHistoryStore store, String segment) {
        return store.keys(PREFIX + "segments/" + segment + "/").stream()
                .filter(key -> !key.endsWith("manifest.json")).findFirst().orElseThrow();
    }

    /** D7: a store type that cannot list and read back (ipfs, a read-only s3 target) is refused at start. */
    @Test
    void aStoreThatCannotListIsRefusedAtStart() {
        AtomicBoolean closed = new AtomicBoolean();
        StatePublicationStoreFactory ipfs = new StatePublicationStoreFactory() {
            @Override
            public String type() {
                return "ipfs";
            }

            @Override
            public StatePublicationStore create(StoreTarget target) {
                return new StatePublicationStore() {
                    @Override
                    public boolean canWrite() {
                        return true;
                    }

                    @Override
                    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public Optional<java.io.InputStream> open(String key, Optional<byte[]> cid, long maxBytes) {
                        return Optional.empty();
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                };
            }
        };
        PluginProviderRegistry registry = new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                return type == StatePublicationStoreFactory.class && "ipfs".equals(selector)
                        ? Optional.of(type.cast(ipfs)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                return List.of("ipfs");
            }
        };
        Map<String, String> settings = Map.of("state-publication-stores.ipfs.targets.pin.api-url",
                "http://127.0.0.1:5001");
        assertThatThrownBy(() -> StateHistoryStores.open("c", new StateHistorySettings.Upload(List.of("pin"),
                StateHistorySettings.LocalRetention.ALL, 0), settings, registry, NAMESPACE, directory.resolve("archive")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("yano.app-chain.storage.history.stores")
                .hasMessageContaining("cannot list");
        assertThat(closed).isTrue();
        assertThatThrownBy(() -> StateHistoryStores.open("c", new StateHistorySettings.Upload(List.of("none"),
                StateHistorySettings.LocalRetention.ALL, 0), settings, registry, NAMESPACE, directory.resolve("archive")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("yano.app-chain.storage.history.stores");
    }

    /**
     * D7: a file store whose directory holds the archive directory, or lies inside it, is refused at start with
     * both settings named; real paths are compared.
     */
    @Test
    void aFileStoreOverlappingTheArchiveIsRefused() throws Exception {
        PluginProviderRegistry registry = new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                StatePublicationStoreFactory file = new StatePublicationStoreFactory() {
                    @Override
                    public String type() {
                        return "file";
                    }

                    @Override
                    public StatePublicationStore create(StoreTarget target) {
                        return new MemoryHistoryStore();
                    }
                };
                return type == StatePublicationStoreFactory.class && "file".equals(selector)
                        ? Optional.of(type.cast(file)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                return List.of("file");
            }
        };
        Path archive = Files.createDirectories(directory.resolve("ledger-history"));
        Path link = Files.createSymbolicLink(directory.resolve("link"), directory);
        StateHistorySettings.Upload upload = new StateHistorySettings.Upload(List.of("disk"),
                StateHistorySettings.LocalRetention.ALL, 0);
        for (Path overlapping : List.of(directory, archive.resolve("v1"), link)) {
            assertThatThrownBy(() -> StateHistoryStores.open("c", upload,
                    Map.of("state-publication-stores.file.targets.disk.directory", overlapping.toString()), registry,
                    NAMESPACE, archive))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("state-publication-stores.file.targets.disk.directory")
                    .hasMessageContaining("yano.app-chain.storage.history.dir");
        }
        try (StateHistoryStores stores = StateHistoryStores.open("c", upload,
                Map.of("state-publication-stores.file.targets.disk.directory",
                        directory.resolve("bucket").toString()), registry, NAMESPACE, archive)) {
            assertThat(stores.targets()).hasSize(1);
        }
    }

    /** {@code storage.history.stores}, {@code local-retention} and {@code upload-max-mbps} parse and validate. */
    @Test
    void parsesTheUploadSettings() {
        StateHistorySettings.Upload upload = StateHistorySettings.Upload.from(Map.of(
                StateHistorySettings.STORES, "a, b", StateHistorySettings.LOCAL_RETENTION, "30d",
                StateHistorySettings.UPLOAD_MAX_MBPS, "8"));
        assertThat(upload.stores()).containsExactly("a", "b");
        assertThat(upload.localRetention().kind()).isEqualTo(StateHistorySettings.LocalRetention.Kind.AGE);
        assertThat(upload.localRetention().age()).isEqualTo(java.time.Duration.ofDays(30));
        assertThat(upload.maxBytesPerSecond()).isEqualTo(1_000_000);
        assertThat(StateHistorySettings.Upload.from(Map.of())).isEqualTo(StateHistorySettings.Upload.NONE);
        assertThat(StateHistorySettings.LocalRetention.parse("all").kind())
                .isEqualTo(StateHistorySettings.LocalRetention.Kind.ALL);
        StateHistorySettings.LocalRetention heights = StateHistorySettings.LocalRetention.parse("1000");
        assertThat(heights.allows(1, 1001, 0, 0)).isTrue();
        assertThat(heights.allows(2, 1001, 0, 0)).isFalse();
        StateHistorySettings.LocalRetention age = StateHistorySettings.LocalRetention.parse("PT1H");
        assertThat(age.allows(1, 2, 0, 3_600_000)).isTrue();
        assertThat(age.allows(1, 2, 1, 3_600_000)).isFalse();
        assertThatThrownBy(() -> StateHistorySettings.LocalRetention.parse("soon"))
                .hasMessageContaining(StateHistorySettings.LOCAL_RETENTION);
        assertThatThrownBy(() -> StateHistorySettings.Upload.from(Map.of(StateHistorySettings.STORES, "a,a")))
                .hasMessageContaining("twice");
        assertThatThrownBy(() -> StateHistorySettings.from(Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "100001")))
                .hasMessageContaining(StateHistorySettings.SEGMENT_HEIGHTS).hasMessageContaining("100000");
        assertThat(StateHistorySettings.from(Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "100000"))
                .segmentHeights()).isEqualTo(100_000);
        assertThatThrownBy(() -> StateHistorySettings.Upload.from(Map.of(StateHistorySettings.UPLOAD_MAX_MBPS,
                "0"))).hasMessageContaining(StateHistorySettings.UPLOAD_MAX_MBPS);
    }

    /** The rate limit waits so that the average stays at {@code upload-max-mbps}. */
    @Test
    void theRateLimitPacesUploads() throws Exception {
        StateHistorySettings slow = SETTINGS.withUpload(new StateHistorySettings.Upload(List.of("a"),
                StateHistorySettings.LocalRetention.ALL, 1_000));
        Fixture fixture = fixture("paced", slow, StateHistoryUploader.Faults.NONE, new MemoryHistoryStore());
        List<Long> waits = new ArrayList<>();
        fixture.uploader.pacerForTesting(waits::add);
        fixture.chain.commitPayments(6, 2, new Random(10));
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();
        long bytes = fixture.stores.get(0).objects.values().stream().mapToLong(value -> value.length).sum();
        // Each file is sent and read back: twice its bytes at 1,000 bytes per second.
        assertThat(waits.stream().mapToLong(Long::longValue).sum()).isGreaterThan(bytes * 2 * 1000 / 1_000 / 2);
    }

    // ---- fixture -----------------------------------------------------------------------------------------------

    private Fixture fixture(String name, StateHistorySettings settings, StateHistoryUploader.Faults faults,
                            MemoryHistoryStore... stores) {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve(name), settings);
        closing.add(chain);
        StateHistorySealer sealer = chain.sealer();
        StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        Fixture fixture = new Fixture(chain, sealer, folder, null, List.of(stores), settings);
        StateHistoryUploader uploader = chain.store.stateHistoryUploader(settings, "state-history",
                fixture.openStores(), chain.clock::get, faults);
        return new Fixture(chain, sealer, folder, uploader, List.of(stores), settings);
    }

    /**
     * T12 (r16a): each shared entry part goes to each store once, before any snapshot manifest that references it;
     * a snapshot counts as held by a store only while every part it references is listed there.
     */
    @Test
    void entryPartsGoToEachStoreOnceBeforeTheManifestsReferencingThem() throws Exception {
        StateHistorySettings two = SETTINGS.withUpload(new StateHistorySettings.Upload(List.of("a", "b"),
                StateHistorySettings.LocalRetention.parse("1"), 0));
        Fixture fixture = fixture("entry-uploads", two, StateHistoryUploader.Faults.NONE, new MemoryHistoryStore(),
                new MemoryHistoryStore());
        fixture.chain.commitPayments(25, 2, new Random(71));
        fixture.sealer.runOnce();
        fixture.folder.runOnce(); // 10
        fixture.uploader.runOnce();
        fixture.folder.runOnce(); // 20
        fixture.uploader.runOnce();
        fixture.uploader.runOnce();

        List<String> local = names(fixture, StateHistorySnapshot.ENTRIES);
        assertThat(local).hasSize(2);
        for (MemoryHistoryStore store : fixture.stores) {
            for (String part : local) {
                String key = PREFIX + "entries/" + part;
                assertThat(store.putKeys).as("put once").containsOnlyOnce(key);
                assertThat(store.objects.get(key)).isEqualTo(Files.readAllBytes(
                        fixture.archive().resolve(StateHistorySnapshot.ENTRIES).resolve(part)));
            }
            for (String snapshot : names(fixture, "snapshots")) {
                int manifest = store.putKeys.indexOf(PREFIX + "snapshots/" + snapshot + "/manifest.json");
                assertThat(manifest).isNotNegative();
                for (StateHistorySnapshot.EntryPart part : StateHistoryFolderTest.manifest(fixture.archive()
                        .resolve("snapshots").resolve(snapshot)).entryParts()) {
                    assertThat(store.putKeys.indexOf(PREFIX + part.path())).isNotNegative().isLessThan(manifest);
                }
            }
            assertThat(fixture.marked(StateHistorySource.Kind.SNAPSHOT, names(fixture, "snapshots").getLast(),
                    "a")).isTrue();
        }
        assertThat(new LocalStateHistorySource(fixture.archive()).entryMarked(StateHistoryUploader.marker("b"),
                local.getFirst())).isTrue();
    }

    /**
     * T12 (r16a): an entry part lost from the store after its upload is put again once the next listing misses it,
     * though its marker is there; until then the snapshots referencing it are not held by that store.
     */
    @Test
    void anEntryPartLostFromTheStoreIsPutAgainAfterTheNextListing() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("entry-lost", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(25, 2, new Random(73));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        fixture.folder.runOnce();
        fixture.uploader.runOnce();
        String part = names(fixture, StateHistorySnapshot.ENTRIES).getFirst();
        String key = PREFIX + "entries/" + part;
        byte[] bytes = store.objects.remove(key);
        assertThat(bytes).isNotNull();

        fixture.uploader.runOnce();
        assertThat(store.objects).as("not listed again before the interval").doesNotContainKey(key);
        fixture.chain.clock.addAndGet(StateHistoryUploader.RELIST_INTERVAL_MS);
        fixture.uploader.runOnce();
        assertThat(store.objects.get(key)).isEqualTo(bytes);
        assertThat(store.putKeys.stream().filter(key::equals).count()).isEqualTo(2);
    }

    /**
     * T12, H5 (r16a): retention removes local sole copies only when every store holds them, and never a local entry
     * part; verify and prove then work from the store alone, the store's entry parts in place of nothing local.
     */
    @Test
    void localEntryPartsStayAndTheStoreAloneAnswers() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("entry-retention", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(35, 2, new Random(75));
        fixture.sealer.runOnce();
        for (int pass = 0; pass < 3; pass++) {
            fixture.folder.runOnce();
            fixture.verify(10L * (pass + 1));
            fixture.uploader.runOnce();
        }
        fixture.folder.runOnce();
        List<String> local = names(fixture, StateHistorySnapshot.ENTRIES);
        assertThat(local).hasSize(3);
        assertThat(store.keys(PREFIX + "entries/")).hasSize(3);

        StoreStateHistorySource remote = new StoreStateHistorySource(store, NAMESPACE,
                Files.createDirectories(directory.resolve("fetched")), 1L << 30);
        StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(remote, "state-history",
                java.util.HexFormat.of().formatHex(fixture.chain.store.stateCommitmentIdentity().genesisId()),
                fixture.chain.store.stateCommitmentIdentity().profile().id(),
                StateHistoryRebuilderTest.trust(fixture.chain), directory.resolve("work"), 2,
                StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES);
        closing.add(rebuilder);
        StateHistoryRebuilder.VerifyReport report = rebuilder.verify(1, 30, line -> { });
        assertThat(report.passed()).as(report.failure()).isTrue();
        assertThat(report.snapshotsVerified()).isNotEmpty();
        byte[] key = store.objects.keySet().stream().findFirst().orElseThrow().getBytes(StandardCharsets.UTF_8);
        StateHistoryRebuilder.Answer answer = rebuilder.state(25, key);
        assertThat(answer.stateRoot()).isEqualTo(fixture.chain.root(25));
        assertThat(answer.proofWire()).isEqualTo(fixture.chain.trieAt(25).getProofWire(key).orElseThrow());
    }

    /** r16a (preview): a store holding a pre-M8 snapshot manifest is refused at listing, by name. */
    @Test
    void aStoreHoldingAPreM8SnapshotIsRefused() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("pre-m8-store", SETTINGS, StateHistoryUploader.Faults.NONE, store);
        fixture.chain.commitPayments(12, 2, new Random(77));
        fixture.sealer.runOnce();
        fixture.folder.runOnce();
        byte[] preM8 = preM8Manifest(fixture.chain);
        String old = StateHistorySnapshot.directoryName(10, preM8);
        store.objects.put(PREFIX + "snapshots/" + old + "/manifest.json", preM8);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(fixture.uploader::runOnce);
        assertThat(thrown).isNotNull();
        assertThat(thrown.getMessage() + " " + fixture.status()).contains(old).contains("before per-block entry");
        assertThat(store.keys(PREFIX + "entries/")).isEmpty();
    }

    /** A version 1 manifest of the fixture's chain, from its first snapshot (height 10). */
    static byte[] preM8Manifest(StateHistoryTestChain chain) throws IOException {
        Path snapshot = StateHistoryFolderTest.snapshots(chain).getFirst();
        String json = Files.readString(snapshot.resolve(StateHistorySnapshot.MANIFEST));
        return json.replaceFirst("\"version\":2", "\"version\":1").replaceAll(",\"entries\":\\[[^\\]]*\\]", "")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> names(Fixture fixture, String kind) throws IOException {
        Path folder = fixture.archive().resolve(kind);
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> listed = Files.list(folder)) {
            return listed.map(path -> path.getFileName().toString()).filter(file -> !file.startsWith("."))
                    .sorted((a, b) -> Long.compare(Long.parseLong(a.split("-")[0]), Long.parseLong(b.split("-")[0])))
                    .toList();
        }
    }

    private record Fixture(StateHistoryTestChain chain, StateHistorySealer sealer, StateHistoryFolder folder,
                           StateHistoryUploader uploader, List<MemoryHistoryStore> stores,
                           StateHistorySettings settings) {
        Path archive() {
            return StateHistoryFolderTest.archive(chain);
        }

        StateHistoryStores openStores() {
            List<StateHistoryStores.Target> targets = new ArrayList<>();
            List<String> aliases = settings.upload().stores();
            for (int index = 0; index < stores.size(); index++) {
                targets.add(new StateHistoryStores.Target(aliases.get(index), "memory", stores.get(index)));
            }
            return new StateHistoryStores(targets, NAMESPACE);
        }

        boolean marked(StateHistorySource.Kind kind, String name, String alias) {
            return new LocalStateHistorySource(archive()).marked(StateHistoryUploader.marker(alias), kind, name);
        }

        void verify(long height) throws IOException {
            String name = StateHistoryFolderTest.snapshots(chain).stream()
                    .filter(path -> path.getFileName().toString().startsWith(height + "-")).findFirst()
                    .orElseThrow().getFileName().toString();
            new LocalStateHistorySource(archive()).mark(StateHistorySource.VERIFIED,
                    StateHistorySource.Kind.SNAPSHOT, name, "{}".getBytes(StandardCharsets.UTF_8));
        }

        Map<String, Object> status() {
            long tip = chain.store.tipHeight();
            Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(tip));
            sealer.addStatus(status, tip);
            folder.addStatus(status);
            if (uploader != null) {
                uploader.addStatus(status);
            }
            return status;
        }
    }
}
