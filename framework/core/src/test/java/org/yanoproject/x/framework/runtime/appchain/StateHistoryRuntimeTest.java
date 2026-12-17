package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 through the runtime: the archive tier captures every finalized block's write record (D3), which equals the
 * trie diff of its two roots once no-ops are removed (T15); a block applied by certified catch-up records the same
 * digest as the block finalized (T13, H9); {@code storage.history} reports the start, the queue and the gaps (D6),
 * including the heights committed while the tier was not {@code archive}.
 */
@Timeout(180)
class StateHistoryRuntimeTest {
    private static final String CHAIN = "state-history";
    private static final byte[] SEED = seed();
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));

    @TempDir
    Path directory;

    /** T15: for every block, the write record with its no-ops removed equals {@code MpfTrieWalker.diff}. */
    @Test
    void eachWriteRecordWithoutItsNoOpsIsTheTrieDiffOfItsRoots() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("oracle"), "archive");
        try {
            submit(runtime, 0, 30, 3);
            long tip = runtime.tipHeight();
            assertThat(tip).isGreaterThanOrEqualTo(10);
            AppLedgerStore ledger = runtime.ledger;
            MpfTrieWalker walker = new MpfTrieWalker(
                    ((MpfAuthenticatedStateBackend) ledger.stateBackend()).nodes());
            long noOps = 0;
            for (long height = 1; height <= tip; height++) {
                List<StateChangeRecordCodec.Entry> record =
                        StateChangeRecordCodec.decode(ledger.stateChangeRecordParts(height));
                assertThat(record).as("record of height %d", height).isNotEmpty();
                Map<String, String> effective = new TreeMap<>();
                for (StateChangeRecordCodec.Entry entry : record) {
                    Optional<byte[]> before = ledger.stateBackend().get(height - 1, entry.key());
                    boolean noOp = entry.delete() ? before.isEmpty()
                            : before.isPresent() && Arrays.equals(before.get(), entry.value());
                    if (noOp) {
                        noOps++;
                    } else {
                        effective.put(hex(entry.key()), entry.delete() ? "delete" : hex(entry.value()));
                    }
                }
                Map<String, String> diff = new TreeMap<>();
                walker.diff(root(ledger, height - 1), root(ledger, height), change -> diff.put(
                        hex(change.after() != null ? change.after().key() : change.before().key()),
                        change.after() == null ? "delete" : hex(change.after().value())));
                assertThat(effective).as("height %d", height).isEqualTo(diff);
            }
            assertThat(noOps).as("the machine writes no-op puts and deletes").isPositive();

            Map<?, ?> history = history(runtime);
            assertThat(history.get("state")).isEqualTo("OK");
            assertThat(history.get("start")).isEqualTo(1L);
            assertThat(history.get("queueHeights")).isEqualTo(tip);
            assertThat(history.get("captureSuspended")).isEqualTo(false);
            assertThat(history.get("gapCount")).isEqualTo(0);
            assertThat((String) history.get("dir")).endsWith(CHAIN + "-history");
        } finally {
            runtime.close();
        }
    }

    /**
     * T13 (H9): a node restored from an early snapshot that applies the rest by certified catch-up records the same
     * write-record digest at every height as the node that finalized those blocks.
     */
    @Test
    void certifiedCatchUpRecordsTheSameDigestsAsFinalization() throws Exception {
        Path archiveBase = directory.resolve("finalizing");
        Path snapshot = directory.resolve("snapshot");
        StateCommitmentIdentity identity;
        AppLedgerRuntime finalizing = runtime(archiveBase, "archive");
        long tip;
        try {
            identity = finalizing.ledger.stateCommitmentIdentity();
            submit(finalizing, 0, 4, 1);
            long snapshotHeight = finalizing.tipHeight();
            assertThat(finalizing.snapshot(snapshot.toString())).isEqualTo(snapshotHeight);
            submit(finalizing, 4, 40, 4);
            tip = finalizing.tipHeight();
        } finally {
            finalizing.close();
        }
        Path replayBase = directory.resolve("catching-up");
        Path store = replayBase.resolve(CHAIN);
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN), MEMBER);
        AppLedgerRuntime replaying = runtime(replayBase, "archive");
        long from;
        try {
            from = replaying.tipHeight() + 1;
            replaying.replayFromArchive(archiveBase.resolve(CHAIN).toString(), 0);
            assertThat(replaying.tipHeight()).isEqualTo(tip);
        } finally {
            replaying.close();
        }
        assertThat(tip - from).isPositive();
        try (AppLedgerStore finalized = open(archiveBase.resolve(CHAIN), identity);
             AppLedgerStore caughtUp = open(store, identity)) {
            for (long height = 1; height <= tip; height++) {
                byte[] expected = digest(finalized, height);
                assertThat(digest(caughtUp, height)).as("digest of height %d", height).isEqualTo(expected);
            }
        }
    }

    /**
     * D3, D6: heights committed while the tier was not {@code archive} are not queued and become a gap of the
     * coverage once the node is an archive again; the start never moves; a non-archive node reports {@code OFF}.
     */
    @Test
    void heightsCommittedInAnotherTierAreAGap() throws Exception {
        Path base = directory.resolve("switching");
        AppLedgerRuntime archive = runtime(base, "archive");
        long first;
        try {
            submit(archive, 0, 3, 1);
            first = archive.tipHeight();
        } finally {
            archive.close();
        }
        AppLedgerRuntime proofs = runtime(base, "prune-proofs");
        long second;
        try {
            submit(proofs, 3, 6, 1);
            second = proofs.tipHeight();
            Map<?, ?> history = history(proofs);
            assertThat(history.get("state")).isEqualTo("OFF");
            assertThat((String) history.get("reason")).contains("prune-proofs");
        } finally {
            proofs.close();
        }
        AppLedgerRuntime again = runtime(base, "archive");
        try {
            submit(again, 6, 8, 1);
            long tip = again.tipHeight();
            Map<?, ?> history = history(again);
            assertThat(history.get("state")).isEqualTo("DEGRADED");
            assertThat(history.get("start")).isEqualTo(1L);
            assertThat(history.get("queueHeights")).isEqualTo(first + tip - second);
            assertThat((List<?>) history.get("gaps")).singleElement().satisfies(gap -> {
                Map<?, ?> range = (Map<?, ?>) gap;
                assertThat(range.get("from")).isEqualTo(first + 1);
                assertThat(range.get("to")).isEqualTo(second);
                assertThat((List<?>) range.get("skipNotes")).as("no note: capture was off").isEmpty();
            });
        } finally {
            again.close();
        }
    }

    /**
     * ADR-076 D4, D6: the runtime's sealer thread seals queued ranges into segments, the queue drains, the status
     * reports the newest sealed height, and a restart finds the same segments with no gap.
     */
    @Test
    void theRuntimeSealsQueuedRangesIntoSegmentsAcrossARestart() throws Exception {
        Path base = directory.resolve("sealing");
        Map<String, String> sealing = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4");
        AppLedgerRuntime runtime = runtime(base, "archive", sealing);
        long sealed;
        try {
            submit(runtime, 0, 14, 1);
            await(() -> ((Number) history(runtime).get("seals")).longValue() >= 3, 30);
            Map<?, ?> history = history(runtime);
            // Segments of four heights each, from height 1; a seal counts once its range has left the queue.
            sealed = 4 * ((Number) history.get("seals")).longValue();
            assertThat(((Number) history.get("newestSealedHeight")).longValue()).isGreaterThanOrEqualTo(sealed);
            assertThat(history.get("state")).isEqualTo("OK");
            assertThat(history.get("gapCount")).isEqualTo(0);
            assertThat(((Number) history.get("lastSealBytes")).longValue()).isPositive();
            for (long height = 1; height <= sealed; height++) {
                assertThat(runtime.ledger.stateChangeRecordParts(height)).as("height %d left the queue", height)
                        .isEmpty();
            }
        } finally {
            runtime.close();
        }
        AppLedgerRuntime restarted = runtime(base, "archive", sealing);
        try {
            await(() -> ((Number) history(restarted).get("newestSealedHeight")).longValue() >= sealed, 30);
            Map<?, ?> history = history(restarted);
            assertThat(history.get("gapCount")).isEqualTo(0);
            assertThat(history.get("state")).isIn("OK", "LAGGING");
            assertThat(((Number) history.get("segments")).intValue()).isGreaterThanOrEqualTo((int) (sealed / 4));
        } finally {
            restarted.close();
        }
    }

    /**
     * ADR-076 D7: with {@code storage.history.stores} the runtime starts an uploader that puts sealed segments under
     * the chain's namespace and reports each store; a store that cannot list is refused at start, naming the setting.
     */
    @Test
    void theRuntimeUploadsToItsStoresAndRefusesOneThatCannotList() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Map<String, String> uploading = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4",
                StateHistorySettings.STORES, "a", "state-publication-stores.memory.targets.a.note", "test");
        AppLedgerRuntime runtime = runtime(directory.resolve("uploading"), "archive", uploading,
                registry("memory", store));
        try {
            submit(runtime, 0, 10, 1);
            await(() -> ((Number) history(runtime).get("uploads")).longValue() >= 1, 60);
            Map<?, ?> history = history(runtime);
            String namespace = (String) history.get("storeNamespace");
            assertThat(namespace).matches("[0-9a-f]{64}");
            assertThat(history.get("storeKeyPrefix")).isEqualTo("v1/" + namespace + "/history/");
            assertThat(store.keys("v1/" + namespace + "/history/segments/")).isNotEmpty();
            assertThat((List<?>) history.get("stores")).singleElement()
                    .satisfies(entry -> assertThat(((Map<?, ?>) entry).get("alias")).isEqualTo("a"));
            assertThat(history.get("localRetention")).isEqualTo("all");
        } finally {
            runtime.close();
        }

        MemoryHistoryStore unlisted = new MemoryHistoryStore() {
            @Override
            public boolean canList() {
                return false;
            }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runtime(directory.resolve("refused"), "archive",
                        uploading, registry("memory", unlisted)))
                .hasStackTraceContaining("yano.app-chain.storage.history.stores");
    }

    /**
     * D7: a file store whose directory cannot be made (here, below a regular file) does not stop the start; its puts
     * fail, the archive shows DEGRADED, and the chain goes on.
     */
    @Test
    void anUnavailableFileStoreIsAnUploadFailureNotARefusedStart() throws Exception {
        Path blocker = Files.writeString(directory.resolve("not-a-directory"), "x");
        Map<String, String> uploading = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4",
                StateHistorySettings.STORES, "disk", "state-publication-stores.file.targets.disk.directory",
                blocker.resolve("store").toString());
        AppLedgerRuntime runtime = runtime(directory.resolve("unavailable"), "archive", uploading,
                registry(new org.yanoproject.x.publication.file.FilePublicationStoreFactory()));
        try {
            submit(runtime, 0, 10, 1);
            await(() -> history(runtime).containsKey("uploadFailure"), 60);
            Map<?, ?> history = history(runtime);
            assertThat(history.get("state")).isEqualTo("DEGRADED");
            assertThat(((Number) history.get("uploads")).longValue()).isZero();
            long tip = runtime.tipHeight();
            submit(runtime, 10, 14, 1);
            assertThat(runtime.tipHeight()).isGreaterThan(tip);
        } finally {
            runtime.close();
        }
    }

    private static PluginProviderRegistry registry(
            org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory factory) {
        return new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> kind, String selector) {
                return kind == org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory.class
                        && factory.type().equals(selector) ? Optional.of(kind.cast(factory)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> kind) {
                return List.of(factory.type());
            }
        };
    }

    private static PluginProviderRegistry registry(String type,
                                                   org.yanoproject.x.framework.api.appchain.publication
                                                           .StatePublicationStore store) {
        org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory factory =
                new org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory() {
                    @Override
                    public String type() {
                        return type;
                    }

                    @Override
                    public org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore create(
                            org.yanoproject.x.framework.api.appchain.publication.StoreTarget target) {
                        return store;
                    }
                };
        return new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> kind, String selector) {
                return kind == org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory.class
                        && type.equals(selector) ? Optional.of(kind.cast(factory)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> kind) {
                return List.of(type);
            }
        };
    }

    /**
     * T5 (H4): the runtime's folder thread folds snapshots, and for random heights and keys the archive tool's proof
     * bytes equal the proof of the node itself, which retains every trie version ({@code archive}).
     */
    @Test
    void theRebuiltProofsAreTheNodesProofs() throws Exception {
        Path base = directory.resolve("proofs");
        Map<String, String> folding = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4",
                StateHistorySettings.SNAPSHOT_EVERY_HEIGHTS, "8");
        AppLedgerRuntime runtime = runtime(base, "archive", folding);
        try {
            submit(runtime, 0, 60, 2);
            StateHistoryFolder folder = runtime.ledger.stateHistoryFolder().orElseThrow();
            await(() -> {
                folder.wake();
                return ((Number) history(runtime).get("newestSnapshotHeight")).longValue() >= 24;
            }, 60);
            Map<?, ?> history = history(runtime);
            assertThat(history.get("state")).isIn("OK", "LAGGING");
            assertThat(((Number) history.get("folds")).longValue()).isGreaterThanOrEqualTo(3);
            long sealed = ((Number) history.get("newestSealedHeight")).longValue();
            AppLedgerStore ledger = runtime.ledger;
            StateHistoryRebuilder.Trust trust = new StateHistoryRebuilder.Trust() {
                @Override
                public Optional<byte[]> stateRoot(long height) {
                    return ledger.block(height).map(block -> block.stateRoot());
                }

                @Override
                public long tipHeight() {
                    return ledger.tipHeight();
                }

                @Override
                public String describe() {
                    return "the node";
                }
            };
            StateCommitmentIdentity identity = ledger.stateCommitmentIdentity();
            java.util.Random random = new java.util.Random(5);
            try (StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(
                    StateHistorySource.local(Path.of(base.resolve(CHAIN) + "-history")), CHAIN,
                    HexFormat.of().formatHex(identity.genesisId()), identity.profile().id(), trust,
                    directory.resolve("tool-work"), 64L * 1024 * 1024, 2,
                    StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES)) {
                for (int query = 0; query < 25; query++) {
                    long height = 1 + random.nextInt((int) sealed);
                    String name = random.nextInt(5) == 0 ? "counter" : "acct/" + random.nextInt(60);
                    byte[] key = name.getBytes(StandardCharsets.UTF_8);
                    StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
                    var proof = ledger.stateBackend().prove(height, key).orElseThrow();
                    assertThat(answer.status()).isEqualTo(StateHistoryRebuilder.Status.ANSWERED);
                    assertThat(answer.proofWire()).as("proof of %s at %d", name, height)
                            .isEqualTo(proof.nativeProof());
                    assertThat(answer.value()).isEqualTo(proof.value());
                }
            }
        } finally {
            runtime.close();
        }
    }

    /** D5, D6: an archive that does not start at height 1 has no base to fold from and says so. */
    @Test
    void anArchiveStartedLateWaitsForASnapshotBase() throws Exception {
        Path base = directory.resolve("late");
        AppLedgerRuntime proofs = runtime(base, "prune-proofs");
        try {
            submit(proofs, 0, 3, 1);
        } finally {
            proofs.close();
        }
        Map<String, String> folding = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "2",
                StateHistorySettings.SNAPSHOT_EVERY_HEIGHTS, "4");
        AppLedgerRuntime archive = runtime(base, "archive", folding);
        try {
            submit(archive, 3, 12, 1);
            StateHistoryFolder folder = archive.ledger.stateHistoryFolder().orElseThrow();
            await(() -> {
                folder.wake();
                return String.valueOf(history(archive).get("foldWaiting")).contains("no snapshot base");
            }, 30);
            assertThat(history(archive).get("newestSnapshotHeight")).isEqualTo(0L);
        } finally {
            archive.close();
        }
    }

    private static byte[] digest(AppLedgerStore store, long height) {
        List<byte[]> parts = store.stateChangeRecordParts(height);
        assertThat(parts).as("record of height %d", height).isNotEmpty();
        return StateChangeRecordCodec.digest(StateChangeRecordCodec.decode(parts));
    }

    private static byte[] root(AppLedgerStore ledger, long height) {
        return height == 0 ? new byte[32] : ledger.block(height).orElseThrow().stateRoot();
    }

    static Map<?, ?> history(AppLedgerRuntime runtime) {
        Map<?, ?> storage = (Map<?, ?>) runtime.status().get("storage");
        return (Map<?, ?>) storage.get("history");
    }

    /** Submits messages {@code from..to - 1}, waiting for each group of {@code perBlock} to finalize. */
    private static void submit(AppLedgerRuntime runtime, int from, int to, int perBlock) throws Exception {
        for (int index = from; index < to; index += perBlock) {
            String last = null;
            for (int at = index; at < Math.min(to, index + perBlock); at++) {
                last = runtime.submit("history", Integer.toString(at).getBytes(StandardCharsets.UTF_8));
            }
            byte[] id = HexFormat.of().parseHex(last);
            await(() -> runtime.messageHeight(id).isPresent(), 30);
        }
    }

    private AppLedgerRuntime runtime(Path base, String tier) {
        return runtime(base, tier, Map.of());
    }

    private AppLedgerRuntime runtime(Path base, String tier, Map<String, String> extra) {
        return runtime(base, tier, extra, PluginProviderRegistry.empty());
    }

    private AppLedgerRuntime runtime(Path base, String tier, Map<String, String> extra,
                                     PluginProviderRegistry registry) {
        Map<String, String> settings = new HashMap<>(extra);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        settings.put(StorageTierSettings.TIER, tier);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(20)
                .maxBlockMessages(8)
                .stateMachineId(Writes.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(settings)
                .build();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, null, new Writes(), base.toString(),
                registry, LoggerFactory.getLogger(getClass()));
        runtime.start();
        return runtime;
    }

    private AppLedgerStore open(Path store, StateCommitmentIdentity identity) {
        return new AppLedgerStore(store.toString(), LoggerFactory.getLogger(getClass()), identity);
    }

    private static void await(BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    static void copyTree(Path source, Path target) throws Exception {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else if (!path.getFileName().toString().equals("LOCK")) {
                    Files.copy(path, destination);
                }
            }
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] seed() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 76);
        return seed;
    }

    /**
     * Message {@code n}: puts {@code acct/n}, puts {@code acct/n-1} again with its value (a no-op put), deletes
     * {@code acct/n-2} (a real delete), deletes {@code never/n} (a no-op delete) and moves a counter.
     */
    static final class Writes implements AppStateMachine {
        static final String ID = "state-history-writes";

        @Override
        public String id() {
            return ID;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                int n = Integer.parseInt(new String(message.getBody(), StandardCharsets.UTF_8));
                writer.put(key("acct/" + n), value(n));
                if (n >= 1 && writer.get(key("acct/" + (n - 1))).isPresent()) {
                    writer.put(key("acct/" + (n - 1)), value(n - 1));
                }
                if (n >= 2) {
                    writer.delete(key("acct/" + (n - 2)));
                }
                writer.delete(key("never/" + n));
                writer.put(key("counter"), value(n));
            }
        }

        private static byte[] key(String key) {
            return key.getBytes(StandardCharsets.UTF_8);
        }

        private static byte[] value(int n) {
            return ("value-" + n).getBytes(StandardCharsets.UTF_8);
        }
    }
}
