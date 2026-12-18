package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 T13 (D9, I10, I13) through the runtime: a {@code prune-history} node answers typed {@code STATE_PRUNED}/
 * {@code PRUNED} below its windows, {@code prune-proofs} and {@code archive} (ADR-076 D1) answer Q-B and Q-C for any
 * height and serve catch-up from genesis, and a node restored from a snapshot replays an archive's blocks and regenerates the same roots,
 * entries and outcome records.
 */
@Timeout(120)
class StorageTierRuntimeTest {
    private static final String CHAIN = "storage-tiers";
    private static final String SOURCE = "tier-outcomes";
    private static final byte[] SEED = seed();
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));
    private static final int BLOCKS = 12;
    /** Caps replay blocks at ten messages, so the replay measures many blocks. */
    private static final int MESSAGES_PER_BLOCK = 10;

    @TempDir
    Path directory;

    @Test
    void aPruneHistoryNodeAnswersTypedPrunedBelowItsWindows() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("prune-history"), "prune-history");
        try {
            List<byte[]> ids = oneMessagePerBlock(runtime, BLOCKS);
            byte[] rootAtThree = runtime.block(3).orElseThrow().stateRoot();
            prune(runtime, 10, 11);

            // Message ids, outcome records and lookup rows through height 6 are gone; the header and entry are not.
            assertThat(runtime.historyRetainedFrom()).isEqualTo(7);
            assertThat(runtime.messageHeight(ids.get(2))).isEmpty();
            assertThat(runtime.messageHeight(ids.get(7))).hasValue(8L);
            AppBlock three = runtime.block(3).orElseThrow();
            assertThat(three.messages()).isEmpty();
            assertThat(three.stateRoot()).isEqualTo(rootAtThree);
            assertThat(runtime.stateValue(FinalizedBlockMessageRootIndex.blockKey(3))).isPresent();
            // The proof package reads the block once: a pruned message has none, never a package without its message.
            assertThat(runtime.messageProofPackage(ids.get(2))).isEmpty();
            var retained = runtime.messageProofPackage(ids.get(7)).orElseThrow();
            assertThat(retained.suppliedMessage().getMessageId()).isEqualTo(ids.get(7));
            assertThat(retained.messageInclusionProof().blockHeight()).isEqualTo(8L);

            assertThat(outcome(runtime, 3, OptionalLong.empty())).isEqualTo(OutcomeProofLookup.Status.PRUNED);
            assertThat(outcome(runtime, 3, OptionalLong.of(3))).isEqualTo(OutcomeProofLookup.Status.PRUNED);
            assertThat(runtime.ledger.outcomeIndex(SOURCE, key(3))).as("the lookup row of a pruned record").isEmpty();
            assertThat(runtime.ledger.outcomeRecordsAt(3)).isEmpty();
            assertThat(outcome(runtime, 8, OptionalLong.empty())).isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
            assertThat(runtime.outcomeProof(SOURCE, key(8), OptionalLong.empty(), OptionalInt.empty(), 8).status())
                    .as("a root below the trie window").isEqualTo(OutcomeProofLookup.Status.STATE_PRUNED);

            assertThat(runtime.stateRetained(3)).isFalse();
            assertThat(runtime.stateProofEnvelopeAtHeight(3, FinalizedBlockMessageRootIndex.blockKey(3))).isEmpty();
            assertThat(runtime.stateRetained(11)).isTrue();

            // A catching-up peer is not served blocks it could not re-execute; above the cursors it is.
            assertThat(runtime.ledger.blockBytesRange(3, BLOCKS)).isEmpty();
            assertThat(runtime.ledger.blockBytesRange(6, BLOCKS)).isEmpty();
            assertThat(runtime.ledger.blockBytesRange(7, BLOCKS)).hasSize(BLOCKS - 6);

            Map<?, ?> storage = (Map<?, ?>) runtime.status().get("storage");
            assertThat(storage.get("tier")).isEqualTo("prune-history");
            assertThat(((Number) storage.get("historyPrunedThrough")).longValue()).isEqualTo(6);
            assertThat(((Number) storage.get("bodiesPrunedThrough")).longValue()).isEqualTo(6);
            assertThat((List<?>) storage.get("warnings")).singleElement()
                    .isEqualTo(AppLedgerRuntime.NO_ARCHIVE_PEER_WARNING);
        } finally {
            runtime.close();
        }
    }

    /**
     * D9: a {@code prune-proofs} node prunes trie versions only. It keeps every block body, message id and outcome
     * record, so it answers for any height and still serves a catching-up peer from genesis; it needs no archive
     * peer.
     */
    @Test
    void aPruneProofsNodeServesCatchUpFromGenesisAfterItsTrieVersionsArePruned() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("prune-proofs"), "prune-proofs");
        try {
            List<byte[]> ids = oneMessagePerBlock(runtime, BLOCKS);
            prune(runtime, 10, 11);

            assertThat(runtime.stateRetained(3)).as("trie versions below the window are pruned").isFalse();
            assertThat(runtime.stateRetained(11)).isTrue();
            assertThat(runtime.historyRetainedFrom()).isEqualTo(1);
            assertThat(runtime.bodiesRetainedFrom()).isEqualTo(1);
            for (int height = 1; height <= BLOCKS; height++) {
                assertThat(runtime.messageHeight(ids.get(height - 1))).hasValue((long) height);
                assertThat(runtime.block(height).orElseThrow().messages().get(0).getBody()).isNotEmpty();
                assertThat(outcome(runtime, height, OptionalLong.of(height)))
                        .isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
            }

            List<byte[]> served = runtime.ledger.blockBytesRange(1, BLOCKS);
            assertThat(served).as("catch-up from height 1").hasSize(BLOCKS);
            for (int height = 1; height <= BLOCKS; height++) {
                AppBlock block = AppBlockCodec.deserialize(served.get(height - 1));
                assertThat(block.height()).isEqualTo(height);
                assertThat(block.messages()).singleElement().satisfies(message ->
                        assertThat(message.getBody()).as("the body a catching-up peer re-executes").isNotEmpty());
                assertThat(AppBlockCodec.blockHash(block))
                        .isEqualTo(AppBlockCodec.blockHash(runtime.block(height).orElseThrow()));
            }

            Map<?, ?> storage = (Map<?, ?>) runtime.status().get("storage");
            assertThat(storage.get("tier")).isEqualTo("prune-proofs");
            assertThat(((Number) storage.get("historyPrunedThrough")).longValue()).isZero();
            assertThat(((Number) storage.get("bodiesPrunedThrough")).longValue()).isZero();
            assertThat(((Number) storage.get("oldestProvableHeight")).longValue()).isGreaterThan(1);
            assertThat((List<?>) storage.get("warnings")).as("no archive peer needed").isEmpty();
        } finally {
            runtime.close();
        }
    }

    /**
     * ADR-076 D1: an archive node prunes trie versions like {@code prune-proofs} and keeps every block body, message id
     * and outcome record; the retention tick drops no block data.
     */
    @Test
    void anArchiveNodeKeepsAllBlockDataAndPrunesTrieVersions() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("archive"), "archive");
        try {
            List<byte[]> ids = oneMessagePerBlock(runtime, BLOCKS);
            prune(runtime, 10, 11);

            for (int height = 1; height <= BLOCKS; height++) {
                assertThat(runtime.messageHeight(ids.get(height - 1))).hasValue((long) height);
                assertThat(runtime.block(height).orElseThrow().messages().get(0).getBody()).isNotEmpty();
                assertThat(outcome(runtime, height, OptionalLong.of(height)))
                        .isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
            }
            assertThat(runtime.stateRetained(3)).as("trie versions below the window are pruned").isFalse();
            assertThat(runtime.stateRetained(11)).isTrue();
            assertThat(runtime.ledger.blockBytesRange(1, BLOCKS)).as("catch-up from height 1").hasSize(BLOCKS);
            Map<?, ?> storage = (Map<?, ?>) runtime.status().get("storage");
            assertThat(((Number) storage.get("bodiesPrunedThrough")).longValue()).isZero();
            assertThat(((Number) storage.get("historyPrunedThrough")).longValue()).isZero();
            assertThat((List<?>) storage.get("warnings")).isEmpty();
        } finally {
            runtime.close();
        }
    }

    /**
     * I13 with the replay-from-snapshot tool: a node restored from an early snapshot replays an archive's blocks
     * through the catch-up path and holds the same blocks, roots, entries and outcome records. A pruned source has no
     * replayable blocks below its cursors and the replay says so.
     */
    @Test
    void aNodeRestoredFromASnapshotReplaysTheArchiveToTheSameRecords() throws Exception {
        int messages = Integer.getInteger("adr071.replayMessages", 2_000);
        Path archiveBase = directory.resolve("archive-node");
        Path snapshot = directory.resolve("snapshot");
        AppLedgerRuntime archive = runtime(archiveBase, "archive");
        long archiveTip;
        StateCommitmentIdentity identity = archive.ledger.stateCommitmentIdentity();
        try {
            oneMessagePerBlock(archive, 4);
            assertThat(archive.snapshot(snapshot.toString())).isEqualTo(4);
            List<String> submitted = new ArrayList<>();
            for (int index = 4; index < 4 + messages; index++) {
                submitted.add(archive.submit("history", body(index)));
            }
            byte[] last = HexFormat.of().parseHex(submitted.get(submitted.size() - 1));
            await(() -> archive.messageHeight(last).isPresent(), 60);
            archiveTip = archive.tipHeight();
        } finally {
            archive.close();
        }
        Path archiveStore = archiveBase.resolve(CHAIN);

        Path replayBase = directory.resolve("replaying");
        restore(snapshot, replayBase);
        AppLedgerRuntime replaying = runtime(replayBase, "prune-proofs");
        AppChainGateway.ArchiveReplay replay;
        try {
            assertThat(replaying.tipHeight()).isEqualTo(4);
            replay = replaying.replayFromArchive(archiveStore.toString(), 0);
            assertThat(replay.fromHeight()).isEqualTo(5);
            assertThat(replay.toHeight()).isEqualTo(archiveTip);
            assertThat(replaying.tipHeight()).isEqualTo(archiveTip);
            // Nothing more to replay.
            assertThat(replaying.replayFromArchive(archiveStore.toString(), 0).blocks()).isZero();
        } finally {
            replaying.close();
        }
        System.out.printf("ADR-071 M6 replay: %d blocks, %d messages in %d ms (%.1f blocks/s)%n", replay.blocks(),
                messages, replay.elapsedMillis(), replay.blocks() * 1000.0 / Math.max(1, replay.elapsedMillis()));

        try (AppLedgerStore original = open(archiveStore, identity);
             AppLedgerStore replayed = open(replayBase.resolve(CHAIN), identity)) {
            for (long h = 1; h <= archiveTip; h++) {
                long height = h;
                AppBlock expected = original.block(height).orElseThrow();
                AppBlock actual = replayed.block(height).orElseThrow();
                assertThat(AppBlockCodec.blockHash(actual)).as("block %d", height)
                        .isEqualTo(AppBlockCodec.blockHash(expected));
                assertThat(actual.stateRoot()).isEqualTo(expected.stateRoot());
                assertThat(replayed.outcomeRecordsAt(height)).isEqualTo(original.outcomeRecordsAt(height));
                assertThat(replayed.stateGet(FinalizedBlockMessageRootIndex.blockKey(height)))
                        .hasValueSatisfying(entry -> assertThat(entry).isEqualTo(
                                original.stateGet(FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow()));
            }
            assertThat(replayed.stateRoot()).isEqualTo(original.stateRoot());
            assertThat(replayed.outcomeIndex(SOURCE, key(4 + messages - 1)).orElseThrow())
                    .isEqualTo(original.outcomeIndex(SOURCE, key(4 + messages - 1)).orElseThrow());
        }

        // A pruned source: its history through height 6 is gone, so a replay from 5 has nothing to apply.
        Path prunedSource = directory.resolve("pruned-source");
        copyTree(archiveStore, prunedSource);
        try (AppLedgerStore pruned = open(prunedSource, identity)) {
            pruned.pruneHistoryBelow(6);
        }
        Path secondBase = directory.resolve("second");
        restore(snapshot, secondBase);
        AppLedgerRuntime second = runtime(secondBase, "prune-proofs");
        try {
            assertThatThrownBy(() -> second.replayFromArchive(prunedSource.toString(), 0))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no replayable block at height 5")
                    .hasMessageContaining("replays from height 7");
            assertThat(second.tipHeight()).isEqualTo(4);
        } finally {
            second.close();
        }
    }

    /**
     * I13: a replay applies only this chain's history. It refuses a target above the archive's tip before applying
     * anything, refuses an archive whose block differs from this node's where the replay resumes, and a retried replay
     * whose target this node already holds still compares that block.
     */
    @Test
    void aReplayRefusesAnotherHistoryAndATargetBeyondTheArchive() throws Exception {
        Path snapshot = directory.resolve("refuse-snapshot");
        AppLedgerRuntime archive = runtime(directory.resolve("refuse-archive"), "archive");
        try {
            oneMessagePerBlock(archive, 4);
            assertThat(archive.snapshot(snapshot.toString())).isEqualTo(4);
            for (int index = 4; index < 10; index++) {
                archive.submit("history", body(index));
                int expected = index + 1;
                await(() -> archive.tipHeight() >= expected, 20);
            }
            assertThat(archive.tipHeight()).isEqualTo(10);
        } finally {
            archive.close();
        }
        // Another history of the same chain: its blocks differ from height 1 on.
        AppLedgerRuntime other = runtime(directory.resolve("refuse-other"), "archive");
        try {
            for (int index = 100; index < 110; index++) {
                other.submit("history", body(index));
                int expected = index - 99;
                await(() -> other.tipHeight() >= expected, 20);
            }
        } finally {
            other.close();
        }
        String archiveStore = directory.resolve("refuse-archive").resolve(CHAIN).toString();
        String otherStore = directory.resolve("refuse-other").resolve(CHAIN).toString();

        Path base = directory.resolve("refuse-replaying");
        restore(snapshot, base);
        AppLedgerRuntime replaying = runtime(base, "prune-proofs");
        try {
            assertThatThrownBy(() -> replaying.replayFromArchive(archiveStore, 11))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("above the archive ledger's tip 10");
            assertThatThrownBy(() -> replaying.replayFromArchive(otherStore, 0))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("block at height 4 differs from this node's");
            assertThat(replaying.tipHeight()).isEqualTo(4);

            AppLedgerRuntime.ArchiveReplay toSeven = replaying.replayFromArchive(archiveStore, 7);
            assertThat(toSeven.fromHeight()).isEqualTo(5);
            assertThat(toSeven.toHeight()).isEqualTo(7);
            assertThat(toSeven.blocks()).isEqualTo(3);
            assertThat(replaying.tipHeight()).isEqualTo(7);
            // A retry whose target is already held applies nothing and still compares it.
            assertThat(replaying.replayFromArchive(archiveStore, 7).blocks()).isZero();
            assertThatThrownBy(() -> replaying.replayFromArchive(otherStore, 7))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("block at height 7 differs from this node's");

            // The node finalizes a block of its own past the target: a replay to the target compares the target,
            // answers it rather than the live tip, and does not read beyond it.
            replaying.submit("history", body(200));
            await(() -> replaying.tipHeight() >= 8, 20);
            AppLedgerRuntime.ArchiveReplay behindTheTip = replaying.replayFromArchive(archiveStore, 7);
            assertThat(behindTheTip.toHeight()).isEqualTo(7);
            assertThat(behindTheTip.blocks()).isZero();
            assertThat(replaying.replayFromArchive(archiveStore, 5).toHeight()).isEqualTo(5);
        } finally {
            replaying.close();
        }
    }

    /**
     * D9: a lookup that a first history prune overtakes mid-read answers {@code PRUNED} from the cursor read again,
     * not {@code NOT_INDEXED} from the one it started with.
     */
    @Test
    void aLookupOvertakenByAHistoryPruneAnswersPruned() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("overtaken"), "prune-history");
        try {
            oneMessagePerBlock(runtime, BLOCKS);
            confirmAnchors(runtime, canonical(runtime, 10));
            java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
            runtime.ledger.afterHistoryCursorReadForTesting = () -> {
                if (once.getAndSet(false)) {
                    runtime.retentionTickForTesting();
                }
            };

            assertThat(outcome(runtime, 3, OptionalLong.empty())).isEqualTo(OutcomeProofLookup.Status.PRUNED);
            assertThat(runtime.historyRetainedFrom()).isEqualTo(7);
        } finally {
            runtime.close();
        }
    }

    /**
     * Retention follows the newest anchor confirmation still on L1's canonical chain: with the newest anchor rolled
     * back on L1 (its confirmation reconciled without an L1 block hash, while {@code anchor_last_height} still names
     * it), the node prunes only below the canonical confirmation less keep-blocks.
     */
    @Test
    void retentionDoesNotPrunePastAnAnchorRolledBackOnL1() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("rolled-back-anchor"), "prune-history");
        try {
            oneMessagePerBlock(runtime, BLOCKS);
            AnchorConfirmations.Confirmation orphaned = canonical(runtime, 10);
            confirmAnchors(runtime, canonical(runtime, 6), new AnchorConfirmations.Confirmation(
                    orphaned.fromHeight(), orphaned.toHeight(), orphaned.txHash(), orphaned.l1Slot(),
                    orphaned.blockHash(), null));
            runtime.ledger.metaPutLong("anchor_last_height", 10);

            runtime.retentionTickForTesting();

            // keep-blocks 4 below the canonical anchor at 6: heights through 1 go, not through 5.
            assertThat(runtime.historyRetainedFrom()).isEqualTo(3);
            assertThat(runtime.ledger.pruneCursor()).isEqualTo(2);

            confirmAnchors(runtime);
            runtime.retentionTickForTesting();
            assertThat(runtime.historyRetainedFrom()).as("no confirmed anchor prunes nothing more").isEqualTo(3);
        } finally {
            runtime.close();
        }
    }

    private static void prune(AppLedgerRuntime runtime, long anchorHeight, long retainFrom) {
        // keep-blocks 4: in the prune-history tier, bodies, ids and outcomes below the anchor minus 4 go.
        confirmAnchors(runtime, canonical(runtime, anchorHeight));
        runtime.retentionTickForTesting();
        runtime.pruneStateProofsBefore(retainFrom);
    }

    /** A confirmation of the anchor at {@code height} that is on L1's canonical chain. */
    private static AnchorConfirmations.Confirmation canonical(AppLedgerRuntime runtime, long height) {
        byte[] l1BlockHash = new byte[32];
        Arrays.fill(l1BlockHash, (byte) height);
        return new AnchorConfirmations.Confirmation(1, height, "%064x".formatted(height), 100 + height,
                AppBlockCodec.blockHash(runtime.block(height).orElseThrow()), l1BlockHash);
    }

    private static void confirmAnchors(AppLedgerRuntime runtime, AnchorConfirmations.Confirmation... confirmations) {
        runtime.ledger.metaPutAll(Map.of(), Map.of(AnchorConfirmations.META_KEY,
                AnchorConfirmations.encode(List.of(confirmations))));
    }

    private static OutcomeProofLookup.Status outcome(AppLedgerRuntime runtime, int height, OptionalLong at) {
        return runtime.outcomeProof(SOURCE, key(height), at, at.isPresent() ? OptionalInt.of(0) : OptionalInt.empty(),
                runtime.tipHeight()).status();
    }

    /** Message {@code n} (1-based) carries body {@code n}, so height n's outcome is keyed {@code key(n)}. */
    private static List<byte[]> oneMessagePerBlock(AppLedgerRuntime runtime, int count) throws InterruptedException {
        List<byte[]> ids = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            ids.add(HexFormat.of().parseHex(runtime.submit("history", body(index))));
            int expected = index + 1;
            await(() -> runtime.tipHeight() >= expected, 20);
        }
        return ids;
    }

    private static byte[] body(int index) {
        return ("message-" + (index + 1)).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] key(int number) {
        return ("message-" + number).getBytes(StandardCharsets.UTF_8);
    }

    private void restore(Path snapshot, Path base) throws Exception {
        Path store = base.resolve(CHAIN);
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN), MEMBER);
    }

    private AppLedgerRuntime runtime(Path base, String tier) {
        return runtime(base, tier, Map.of());
    }

    private AppLedgerRuntime runtime(Path base, String tier, Map<String, String> extra) {
        Map<String, String> settings = new HashMap<>(extra);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        settings.put(StorageTierSettings.TIER, tier);
        settings.put(StorageTierSettings.RETAIN_HEIGHTS, "2");
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(20)
                .maxBlockMessages(MESSAGES_PER_BLOCK)
                .retentionKeepBlocks(4)
                .stateMachineId(SOURCE)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(settings)
                .build();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, null, new OutcomeLog(), base.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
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

    private static void copyTree(Path source, Path target) throws Exception {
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

    private static byte[] seed() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 91);
        return seed;
    }

    /** Writes each message's body under its id and emits an outcome keyed by the body. */
    static final class OutcomeLog implements AppStateMachine {
        @Override
        public String id() {
            return SOURCE;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                writer.put(message.getMessageId(), message.getBody());
                context.outcomes().emit(message.getBody(),
                        ("receipt:" + new String(message.getBody(), StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8));
            }
        }
    }
}
