package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 M8 at size (T22, T23, T4 re-run). Run with {@code ./gradlew :framework:core:adr076RebuildBenchmark --tests
 * '*StateHistoryEntryPartsBenchmark.<method>'} and the {@code -Padr076*} properties of the task.
 *
 * <ul>
 *   <li>{@link #snapshotGrowthAndBucketCost}: a chain with synthetic header roots (no trie), {@code adr076.accounts}
 *   accounts, then payment blocks ({@code adr076.payments} payments a height: two balance puts, a replay-marker put and
 *   the delete of the marker 50 heights back, and the height's per-block entry, a {@code BlockRecord} with random
 *   hashes) up to {@code adr076.heights}, sealed every 10,000 heights, folded every {@code adr076.every} heights and
 *   uploaded to a directory store after each fold. Prints each fold's own bytes (T22), the store's payload and
 *   manifest bytes and the largest manifest (T23), peak heap at a cold-start upload pass and at a relist (H6), and the
 *   time to materialize the newest snapshot (accounts plus every per-block entry) at the heights in
 *   {@code adr076.materializeAt} (T4, per-snapshot verify).</li>
 *   <li>{@link #queryDeltasAboveTheBase}: a chain with real MPF roots, the same block shape; queries at +1, +1,000,
 *   +10,000 and +99,999 heights above the base snapshot.</li>
 *   <li>{@link #materializeAtChainAges}: materializes snapshots of an archive the first method left, uncontended.</li>
 * </ul>
 */
@Tag("adr076-benchmark")
class StateHistoryEntryPartsBenchmark {
    private static final int LOAD_BLOCK = 10_000;
    private static final String NAMESPACE = "ab".repeat(32);

    @TempDir
    Path directory;

    @Test
    void snapshotGrowthAndBucketCost() throws Exception {
        int accounts = Integer.getInteger("adr076.accounts", 1_000_000);
        long heights = Long.getLong("adr076.heights", 10_000_000);
        long every = Long.getLong("adr076.every", 100_000);
        int payments = Integer.getInteger("adr076.payments", 2);
        List<Long> materializeAt = Arrays.stream(System.getProperty("adr076.materializeAt", "").split(","))
                .filter(text -> !text.isBlank()).map(Long::valueOf).toList();
        Path base = Files.createDirectories(Path.of(System.getProperty("adr076.dir", directory.toString()))
                .resolve("growth-" + System.nanoTime()));
        Path bucket = Files.createDirectories(base.resolve("bucket"));
        // The ledger commits each block with a synced write; adr076.ledgerDir may put it on a faster volume (a RAM
        // disk), while the archive and the bucket stay under adr076.dir.
        Path ledger = Path.of(System.getProperty("adr076.ledgerDir", base.toString())).resolve(base.getFileName()
                + "-ledger");
        // Sealed and folded at every multiple of the step, so a fold never waits for the next seal.
        long step = Math.min(10_000, every);
        StateHistorySettings defaults = StateHistorySettings.DEFAULTS;
        StateHistorySettings settings = new StateHistorySettings(defaults.queueMaxBytes(), defaults.minFreeBytes(),
                defaults.maxRecordBytes(), Optional.of(base.resolve("archive").toString()), step, 1L << 30, 900,
                every, 2, Optional.empty(), new StateHistorySettings.Upload(List.of("bench"),
                StateHistorySettings.LocalRetention.parse("all"), 0), false);
        DirectoryStore store = new DirectoryStore(bucket);
        Random random = new Random(76);
        try (StateHistoryTestChain chain = StateHistoryTestChain.open(ledger, settings)) {
            Path archive = settings.directory(chain.ledgerPath.toString());
            StateHistorySealer sealer = chain.sealer();
            StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                    () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
            StateHistoryUploader uploader = chain.store.stateHistoryUploader(settings, "state-history",
                    stores(store), chain.clock::get, StateHistoryUploader.Faults.NONE);
            long started = System.nanoTime();
            load(chain, accounts, random);
            long loaded = chain.store.tipHeight();
            System.out.printf("T23 setup: %,d accounts loaded in %,d heights, %,d ms%n", accounts, loaded,
                    millis(started));
            long commitNanos = 0;
            long foldNanos = 0;
            long uploadNanos = 0;
            long previousFoldBytes = -1;
            List<String> foldLines = new ArrayList<>();
            while (chain.store.tipHeight() < heights) {
                long commitStarted = System.nanoTime();
                long next = Math.min(heights, (chain.store.tipHeight() / step + 1) * step);
                while (chain.store.tipHeight() < next) {
                    chain.commit(payments(chain.store.tipHeight() + 1, payments, accounts, random));
                }
                chain.records.clear();
                if (next % 10_000 == 0) {
                    compactMeta(chain);
                }
                commitNanos += System.nanoTime() - commitStarted;
                sealer.runOnce();
                if (next % every != 0) {
                    continue;
                }
                long foldStarted = System.nanoTime();
                folder.runOnce();
                foldNanos += System.nanoTime() - foldStarted;
                Path snapshot = newest(archive);
                StateHistorySnapshot.Manifest manifest = StateHistoryFolderTest.manifest(snapshot);
                assertThat(manifest.height()).isEqualTo(next);
                long stateBytes = manifest.parts().stream().mapToLong(StateHistorySnapshot.Part::bytes).sum();
                StateHistorySnapshot.EntryPart newest = manifest.entryParts().getLast();
                List<StateHistorySnapshot.EntryPart> ownParts = manifest.entryParts().stream()
                        .filter(part -> part.from() > next - every).toList();
                long ownEntryBytes = ownParts.stream().mapToLong(StateHistorySnapshot.EntryPart::bytes).sum();
                long ownEntryRows = ownParts.stream().mapToLong(StateHistorySnapshot.EntryPart::rows).sum();
                long manifestBytes = Files.size(snapshot.resolve(StateHistorySnapshot.MANIFEST));
                long own = stateBytes + ownEntryBytes;
                // T22: a snapshot's own bytes (state parts and its new entry parts) do not grow with old heights.
                if (previousFoldBytes > 0) {
                    assertThat(own).as("the own bytes of snapshot %d", next)
                            .isLessThan(previousFoldBytes + previousFoldBytes / 10);
                }
                previousFoldBytes = previousFoldBytes < 0 ? own : previousFoldBytes;
                assertThat(newest.to()).isEqualTo(next);
                long uploadStarted = System.nanoTime();
                uploader.runOnce();
                uploadNanos += System.nanoTime() - uploadStarted;
                String line = String.format("T22 fold %,d: state parts %,d B (%,d rows), own entry parts %,d B (%,d "
                                + "rows in %d), referenced entry parts %,d (%,d B), manifest %,d B", next, stateBytes,
                        manifest.rows(), ownEntryBytes, ownEntryRows, ownParts.size(), manifest.entryParts().size(),
                        manifest.entryParts().stream().mapToLong(StateHistorySnapshot.EntryPart::bytes).sum(),
                        manifestBytes);
                foldLines.add(line);
                if (foldLines.size() <= 3 || next % (every * 10) == 0 || next == heights) {
                    System.out.println(line);
                }
                if (materializeAt.contains(next)) {
                    materialize(chain, archive, snapshot);
                }
            }
            System.out.printf("T23 run: %,d heights, commits %,d ms, folds %,d ms (%,d folds), uploads %,d ms%n",
                    heights, commitNanos / 1_000_000, foldNanos / 1_000_000, foldLines.size(),
                    uploadNanos / 1_000_000);

            Path prefix = bucket.resolve("v1/" + NAMESPACE + "/history");
            long[] entries = tally(prefix.resolve("entries"), path -> true);
            long[] stateParts = tally(prefix.resolve("snapshots"),
                    path -> path.getFileName().toString().startsWith(StateHistorySnapshot.PART));
            long[] manifests = tally(prefix.resolve("snapshots"),
                    path -> path.getFileName().toString().equals(StateHistorySnapshot.MANIFEST));
            long[] segments = tally(prefix.resolve("segments"), path -> true);
            long largest;
            try (Stream<Path> files = Files.walk(prefix.resolve("snapshots"))) {
                largest = files.filter(path -> path.getFileName().toString().equals(StateHistorySnapshot.MANIFEST))
                        .mapToLong(path -> path.toFile().length()).max().orElse(0);
            }
            System.out.printf("T23 store: entry parts %,d files %,d B; snapshot state parts %,d files %,d B; snapshot "
                            + "manifests %,d files %,d B (largest %,d B, cap %,d B); segments %,d files %,d B%n",
                    entries[0], entries[1], stateParts[0], stateParts[1], manifests[0], manifests[1], largest,
                    64L << 20, segments[0], segments[1]);
            assertThat(largest).isLessThan(64L << 20);

            // H6: peak heap of a cold-start pass (every store listed, every manifest summarized) and of a relist.
            chain.store.stopStateHistoryUploaderForTesting();
            heap("T23 heap before cold start");
            resetPeaks();
            StateHistoryUploader cold = chain.store.stateHistoryUploader(settings, "state-history", stores(store),
                    chain.clock::get, StateHistoryUploader.Faults.NONE);
            long coldStarted = System.nanoTime();
            cold.runOnce();
            System.out.printf("T23 cold-start upload pass %,d ms, peak heap %,d MB%n", millis(coldStarted),
                    peakMb());
            // A relist reads the store as the bucket reader does: every key listed, each new manifest summarized.
            resetPeaks();
            long relistStarted = System.nanoTime();
            StateHistoryArchiveView listed = StateHistoryArchiveView.scan(new StoreStateHistorySource(store,
                    NAMESPACE, Files.createDirectories(base.resolve("fetched")), 1L << 30),
                    new StateHistorySegment.ChainIdentity("state-history", java.util.HexFormat.of().formatHex(
                            chain.store.stateCommitmentIdentity().genesisId()),
                            chain.store.stateCommitmentIdentity().profile().id()));
            System.out.printf("T23 store scan (%,d segments, %,d snapshots) %,d ms, peak heap %,d MB%n",
                    listed.segments().size(), listed.snapshots().size(), millis(relistStarted), peakMb());
            heap("T23 heap after relist");
            chain.store.stopStateHistoryUploaderForTesting();
            chain.store.stopStateHistoryFolderForTesting();
        }
    }

    @Test
    void queryDeltasAboveTheBase() throws Exception {
        int accounts = Integer.getInteger("adr076.accounts", 1_000_000);
        long every = Long.getLong("adr076.every", 100_000);
        int payments = Integer.getInteger("adr076.payments", 2);
        Path ledger = Path.of(System.getProperty("adr076.ledgerDir", directory.toString()))
                .resolve("query-" + System.nanoTime() + "-ledger");
        StateHistorySettings defaults = StateHistorySettings.DEFAULTS;
        StateHistorySettings settings = new StateHistorySettings(defaults.queueMaxBytes(), defaults.minFreeBytes(),
                defaults.maxRecordBytes(), Optional.of(directory.resolve("archive").toString()), 10_000, 1L << 30,
                900, every, 2, Optional.empty(), defaults.upload(), false);
        Random random = new Random(77);
        try (StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(ledger, settings)) {
            long started = System.nanoTime();
            load(chain, accounts, random);
            long loaded = chain.store.tipHeight();
            long target = 2 * every;
            while (chain.store.tipHeight() < target) {
                chain.commit(payments(chain.store.tipHeight() + 1, payments, accounts, random));
                if (chain.store.tipHeight() % 10_000 == 0) {
                    compactMeta(chain);
                }
            }
            chain.records.clear();
            System.out.printf("T4 setup: %,d accounts in %,d heights, then payments to %,d, %,d ms%n", accounts,
                    loaded, target, millis(started));
            chain.sealer().runOnce();
            StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                    () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
            started = System.nanoTime();
            folder.runOnce();
            System.out.printf("T4 fold of %,d from the empty state %,d ms%n", every, millis(started));
            chain.store.stopStateHistoryFolderForTesting();
            Path archive = settings.directory(chain.ledgerPath.toString());
            try (StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(StateHistorySource.local(archive),
                    "state-history", java.util.HexFormat.of().formatHex(
                    chain.store.stateCommitmentIdentity().genesisId()),
                    chain.store.stateCommitmentIdentity().profile().id(), StateHistoryRebuilderTest.trust(chain),
                    directory.resolve("work"), 2, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES)) {
                for (long above : new long[]{1, 1_000, 10_000, every - 1}) {
                    long height = every + above;
                    byte[] key = account(random.nextInt(accounts));
                    started = System.nanoTime();
                    StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
                    long totalMs = millis(started);
                    assertThat(answer.stateRoot()).isEqualTo(chain.root(height));
                    assertThat(answer.proofWire()).isEqualTo(chain.trieAt(height).getProofWire(key).orElseThrow());
                    System.out.printf("T4 query at +%,d (base %,d): total %,d ms, per-block entry puts %,d, %s%n",
                            above, answer.baseHeight(), totalMs, above, answer.timings());
                }
            }
        }
    }

    /**
     * T4 per-snapshot verify at chain ages, uncontended: materializes the snapshots at the heights in
     * {@code adr076.materializeAt} of the archive (or bucket prefix, which has the same layout) in {@code adr076.archive},
     * as {@link #snapshotGrowthAndBucketCost} left it.
     */
    @Test
    void materializeAtChainAges() throws Exception {
        Path archive = Path.of(System.getProperty("adr076.archive"));
        for (String height : System.getProperty("adr076.materializeAt", "").split(",")) {
            if (height.isBlank()) {
                continue;
            }
            StateHistoryArchiveView view = StateHistoryArchiveView.scan(new LocalStateHistorySource(archive),
                    chainOf(archive));
            StateHistoryArchiveView.Snapshot snapshot = view.snapshots().stream()
                    .filter(candidate -> candidate.height() == Long.parseLong(height)).findFirst().orElseThrow();
            materialize(view, snapshot);
        }
    }

    /** The chain identity the archive's first snapshot manifest names. */
    private static StateHistorySegment.ChainIdentity chainOf(Path archive) throws IOException {
        try (Stream<Path> listed = Files.list(archive.resolve(StateHistorySnapshot.SNAPSHOTS))) {
            Path first = listed.filter(path -> StateHistorySnapshot.parseName(path.getFileName().toString())
                    .isPresent()).findFirst().orElseThrow();
            return StateHistorySnapshot.readManifest(first.getFileName().toString(),
                    Files.readAllBytes(first.resolve(StateHistorySnapshot.MANIFEST))).chain();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /** Times the materialization of {@code snapshot} into a scratch trie: what a per-snapshot verify does. */
    private void materialize(StateHistoryTestChain chain, Path archive, Path snapshot) throws Exception {
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(new LocalStateHistorySource(archive),
                new StateHistorySegment.ChainIdentity("state-history", java.util.HexFormat.of().formatHex(
                        chain.store.stateCommitmentIdentity().genesisId()),
                        chain.store.stateCommitmentIdentity().profile().id()));
        materialize(view, view.snapshots().stream()
                .filter(candidate -> candidate.name().equals(snapshot.getFileName().toString())).findFirst()
                .orElseThrow());
    }

    private void materialize(StateHistoryArchiveView view, StateHistoryArchiveView.Snapshot found) throws Exception {
        long[] entries = {0};
        long started = System.nanoTime();
        try (StateHistoryScratch scratch = StateHistoryScratch.create(directory.resolve("materialize-"
                + found.height()))) {
            StateHistoryRebuilder.TrieWriter writer = new StateHistoryRebuilder.TrieWriter(scratch, new byte[32]);
            view.readSnapshot(found, StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES, () -> false, (key, value) -> {
                writer.add(key, value);
                entries[0]++;
            });
            writer.finish();
        }
        long ms = millis(started);
        System.out.printf("T4 materialize snapshot %,d: %,d entries (%,d state, %,d per-block), %,d ms, %.1f us/entry%n",
                found.height(), entries[0], entries[0] - found.height(), found.height(), ms,
                ms * 1000.0 / Math.max(1, entries[0]));
    }

    /**
     * Each commit stages range deletes of its height's consensus records in the ledger's meta column family; at
     * millions of heights their tombstones slow every meta read of the commit path. The benchmark compacts that column
     * family every 10,000 heights (as RocksDB's own compactions would over time) so commits keep their pace.
     */
    private static void compactMeta(StateHistoryTestChain chain) throws Exception {
        java.lang.reflect.Field db = AppLedgerStore.class.getDeclaredField("db");
        java.lang.reflect.Field meta = AppLedgerStore.class.getDeclaredField("metaCf");
        db.setAccessible(true);
        meta.setAccessible(true);
        org.rocksdb.RocksDB rocks = (org.rocksdb.RocksDB) db.get(chain.store);
        org.rocksdb.ColumnFamilyHandle handle = (org.rocksdb.ColumnFamilyHandle) meta.get(chain.store);
        try (org.rocksdb.FlushOptions flush = new org.rocksdb.FlushOptions().setWaitForFlush(true)) {
            rocks.flush(flush, handle);
        }
        rocks.compactRange(handle);
    }

    private static void load(StateHistoryTestChain chain, int accounts, Random random) {
        for (int first = 0; first < accounts; first += LOAD_BLOCK) {
            Map<byte[], byte[]> block = new TreeMap<>(Arrays::compareUnsigned);
            for (int account = first; account < Math.min(accounts, first + LOAD_BLOCK); account++) {
                block.put(account(account), bytes(100, random));
            }
            block.put(FinalizedBlockMessageRootIndex.blockKey(chain.store.tipHeight() + 1),
                    blockRecord(chain.store.tipHeight() + 1, random));
            chain.commit(block);
        }
        chain.records.clear();
    }

    /** The ADR-076 T1 payment shape over {@code accounts} accounts, with the height's per-block entry. */
    private static Map<byte[], byte[]> payments(long height, int payments, int accounts, Random random) {
        Map<byte[], byte[]> writes = new TreeMap<>(Arrays::compareUnsigned);
        for (int payment = 0; payment < payments; payment++) {
            writes.put(account(random.nextInt(accounts)), bytes(100, random));
            writes.put(account(random.nextInt(accounts)), bytes(100, random));
            writes.put(marker(height * 100 + payment), bytes(48, random));
            if (height > 50) {
                writes.put(marker((height - 50) * 100 + payment), null);
            }
        }
        writes.put(FinalizedBlockMessageRootIndex.blockKey(height), blockRecord(height, random));
        return new LinkedHashMap<>(writes);
    }

    private static byte[] blockRecord(long height, Random random) {
        return new FinalizedBlockMessageRootIndex.BlockRecord(bytes(32, random), 2, bytes(32, random), 2,
                1_700_000_000_000L + height, bytes(32, random)).canonicalBytes();
    }

    private static byte[] account(int id) {
        byte[] key = new byte[36];
        key[0] = 'b';
        ByteBuffer.wrap(key, 28, 8).putLong(id);
        return key;
    }

    private static byte[] marker(long id) {
        byte[] key = new byte[43];
        key[0] = 's';
        ByteBuffer.wrap(key, 35, 8).putLong(id);
        return key;
    }

    private static byte[] bytes(int length, Random random) {
        byte[] value = new byte[length];
        random.nextBytes(value);
        return value;
    }

    private static StateHistoryStores stores(DirectoryStore store) {
        return new StateHistoryStores(List.of(new StateHistoryStores.Target("bench", "directory", store)), NAMESPACE);
    }

    private static Path newest(Path archive) throws IOException {
        try (Stream<Path> listed = Files.list(archive.resolve(StateHistorySnapshot.SNAPSHOTS))) {
            return listed.filter(path -> StateHistorySnapshot.parseName(path.getFileName().toString()).isPresent())
                    .max((a, b) -> Long.compare(height(a), height(b))).orElseThrow();
        }
    }

    private static long height(Path snapshot) {
        return StateHistorySnapshot.parseName(snapshot.getFileName().toString()).orElseThrow()[0];
    }

    /** Files and bytes under {@code root} matching {@code filter}. */
    private static long[] tally(Path root, java.util.function.Predicate<Path> filter) throws IOException {
        if (!Files.isDirectory(root)) {
            return new long[]{0, 0};
        }
        try (Stream<Path> files = Files.walk(root)) {
            long[] tally = {0, 0};
            files.filter(Files::isRegularFile).filter(filter).forEach(path -> {
                tally[0]++;
                tally[1] += path.toFile().length();
            });
            return tally;
        }
    }

    private static void resetPeaks() {
        System.gc();
        ManagementFactory.getMemoryPoolMXBeans().forEach(MemoryPoolMXBean::resetPeakUsage);
    }

    private static long peakMb() {
        return ManagementFactory.getMemoryPoolMXBeans().stream().filter(pool -> pool.getType() == MemoryType.HEAP)
                .mapToLong(pool -> pool.getPeakUsage().getUsed()).sum() >> 20;
    }

    private static void heap(String label) {
        System.gc();
        Runtime runtime = Runtime.getRuntime();
        System.out.printf("%s: %,d MB used after GC (max %,d MB)%n", label,
                (runtime.totalMemory() - runtime.freeMemory()) >> 20, runtime.maxMemory() >> 20);
    }

    private static long millis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    /** A bucket in a directory, as the {@code file} store keeps one: create-only puts, listing and reads. */
    private static final class DirectoryStore implements StatePublicationStore {
        private final Path root;

        DirectoryStore(Path root) {
            this.root = root;
        }

        @Override
        public boolean canWrite() {
            return true;
        }

        @Override
        public boolean canList() {
            return true;
        }

        @Override
        public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
            StatePublicationStore.requireKey(key);
            Path target = root.resolve(key);
            if (Files.exists(target)) {
                return new PutResult(PutResult.Outcome.ALREADY_PRESENT, Optional.empty(), Optional.empty());
            }
            Files.createDirectories(target.getParent());
            Path temporary = target.resolveSibling(".put-" + target.getFileName());
            Files.copy(file, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            return new PutResult(PutResult.Outcome.CREATED, Optional.empty(), Optional.empty());
        }

        @Override
        public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
            return get(key, maxBytes);
        }

        @Override
        public List<Listed> list(String prefix) throws IOException {
            StatePublicationStore.requirePrefix(prefix);
            List<Listed> listed = new ArrayList<>();
            Path start = root.resolve(prefix);
            Path walk = Files.isDirectory(start) ? start : start.getParent();
            if (walk == null || !Files.isDirectory(walk)) {
                return listed;
            }
            try (Stream<Path> files = Files.walk(walk)) {
                files.filter(Files::isRegularFile).forEach(path -> {
                    String key = root.relativize(path).toString().replace('\\', '/');
                    if (key.startsWith(prefix) && !path.getFileName().toString().startsWith(".put-")) {
                        listed.add(new Listed(key, path.toFile().length()));
                    }
                });
            }
            return listed;
        }

        @Override
        public Optional<InputStream> get(String key, long maxBytes) throws IOException {
            StatePublicationStore.requireKey(key);
            Path path = root.resolve(key);
            if (!Files.isRegularFile(path)) {
                return Optional.empty();
            }
            if (Files.size(path) > maxBytes) {
                throw new IOException("the object exceeds the expected " + maxBytes + " bytes");
            }
            return Optional.of(Files.newInputStream(path));
        }

        @Override
        public void close() {
        }
    }
}
