package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRootV1;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.proof.AppChainProofVerifier;
import org.yanoproject.x.framework.proof.OutcomeProofVerifier;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 §7 framework addition 15 through the production pipeline and ledger. */
class OutcomeCommitmentTest {
    private static final String CHAIN = "outcome-chain";
    private static final String MPF = AppChainProofVerifier.MPF_BLAKE2B256_V1;
    private static final long T0 = 1_700_000_000_000L;
    private static final long DAY = 86_400_000L;

    @Test
    void blocksWithoutOutcomesGetNoLeafAndNoRows(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of())) {
            chain.block(T0, "w:a", "w:b");
            chain.block(T0 + 1_000);
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(1))).isEmpty();
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(2))).isEmpty();
            assertThat(chain.store.outcomeRecordsAt(1)).isEmpty();
            assertThat(chain.store.stateGet(OutcomeKeys.queueMetaKey())).isEmpty();
        }
    }

    @Test
    void outcomesCommitALeafRowsAndAVerifiableProof(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.of(OutcomeKeys.FOREVER), Map.of())) {
            chain.block(T0, "o:intent-1", "w:x", "o:intent-2");
            chain.block(T0 + 1_000);
            chain.block(T0 + 2_000, "o:intent-3");
            OutcomeRootV1 leaf = OutcomeRootV1.decode(chain.store.stateGet(OutcomeKeys.rootKey(1)).orElseThrow());
            assertThat(leaf.count()).isEqualTo(2);
            assertThat(leaf.blockTimeMs()).isEqualTo(T0);
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(2))).isEmpty();
            List<OutcomeRecordV1> records = chain.store.outcomeRecordsAt(1);
            assertThat(records).extracting(OutcomeRecordV1::source).containsOnly("emitter");
            assertThat(leaf.root()).isEqualTo(OutcomeKeys.outcomesRoot(records.stream()
                    .map(OutcomeRecordV1::hash).toList()));
            assertThat(chain.store.stateGet(OutcomeKeys.queueMetaKey())).as("no queue under forever").isEmpty();

            // under the emission root, and under a later root that still holds the leaf
            for (long root : new long[]{1, 3}) {
                OutcomeProofLookup lookup = chain.store.outcomeProof("emitter", bytes("intent-2"),
                        OptionalLong.empty(), OptionalInt.empty(), root);
                assertThat(lookup.status()).isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
                var verified = OutcomeProofVerifier.verifyFor(lookup.proof(),
                        OutcomeProofVerifier.Expected.of("emitter", bytes("intent-2")),
                        chain.store.block(root).orElseThrow().stateRoot(), MPF);
                assertThat(verified.valid()).as(verified.reason()).isTrue();
                assertThat(verified.record().orElseThrow().ordinal()).isEqualTo(1);
            }
            assertThat(chain.store.outcomeProof("emitter", bytes("nobody"), OptionalLong.empty(),
                    OptionalInt.empty(), 3).status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            assertThat(chain.store.outcomeProof("other", bytes("intent-1"), OptionalLong.empty(),
                    OptionalInt.empty(), 3).status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            assertThat(chain.store.outcomeProof("emitter", bytes("intent-3"), OptionalLong.empty(),
                    OptionalInt.empty(), 2).status()).isEqualTo(OutcomeProofLookup.Status.NOT_IN_ROOT);
        }
    }

    @Test
    void bothApplyPathsCommitTheSameOutcomes(@TempDir Path dir) {
        try (Pipeline enabled = new Pipeline(dir.resolve("on"), OptionalLong.empty(), Map.of(
                "effects.enabled", "true"));
             Pipeline disabled = new Pipeline(dir.resolve("off"), OptionalLong.empty(), Map.of(
                     "effects.enabled", "false"))) {
            for (Pipeline chain : List.of(enabled, disabled)) {
                chain.block(T0, "o:a", "o:b");
            }
            assertThat(disabled.store.stateGet(OutcomeKeys.rootKey(1)).orElseThrow())
                    .isEqualTo(enabled.store.stateGet(OutcomeKeys.rootKey(1)).orElseThrow());
            assertThat(disabled.store.outcomeRecordsAt(1)).isEqualTo(enabled.store.outcomeRecordsAt(1));
        }
    }

    @Test
    void theOutcomeKeyspaceIsReservedEvenWithoutTheStrictPrefix(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of(
                "effects.strict-reserved-prefix", "false"))) {
            assertThatThrownBy(() -> chain.block(T0, "x:~ox/root/forged")).hasRootCauseMessage(
                    "Application state keys must not use the reserved '~ox/' prefix (ADR-059 addition 15)");
        }
    }

    @Test
    void finiteRetentionPrunesInOrderAtMost64PerBlock(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.of(365 * DAY), Map.of())) {
            for (int i = 0; i < 70; i++) {
                chain.block(T0 + i, "o:k" + i);
            }
            chain.block(T0 + 70, "o:k0"); // a repeated key keeps its first index row
            assertThat(meta(chain)).containsExactly(0L, 71L);
            // one millisecond short of expiry for block 1: nothing is pruned
            chain.block(T0 + 365 * DAY - 1);
            assertThat(meta(chain)).containsExactly(0L, 71L);
            chain.block(T0 + 365 * DAY + 100); // every leaf expired: 64 go now
            assertThat(meta(chain)).containsExactly(64L, 71L);
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(64))).isEmpty();
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(65))).isPresent();
            assertThat(chain.store.outcomeRecordsAt(1)).isEmpty();
            assertThat(chain.store.outcomePruneWatermark()).isEqualTo(64);
            // the first record of k0 (height 1) is gone with its index row; the repeat at 71 was never indexed
            assertThat(chain.store.outcomeIndex("emitter", bytes("k0"))).isEmpty();
            assertThat(chain.store.outcomeIndex("emitter", bytes("k65")).orElseThrow()[0]).isEqualTo(66);
            long tip = chain.height;
            // The tip's root no longer holds that leaf: PRUNED is only for a root that still holds it.
            assertThat(chain.store.outcomeProof("emitter", bytes("k3"), OptionalLong.of(4), OptionalInt.of(0), tip)
                    .status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            assertThat(chain.store.outcomeProof("emitter", bytes("k3"), OptionalLong.of(4), OptionalInt.of(0), 71)
                    .status()).isEqualTo(OutcomeProofLookup.Status.PRUNED);
            assertThat(chain.store.outcomeProof("emitter", bytes("k3"), OptionalLong.of(4), OptionalInt.of(5), 71)
                    .status()).as("an ordinal outside the block").isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            assertThat(chain.store.outcomeProof("emitter", bytes("k3"), OptionalLong.empty(), OptionalInt.empty(),
                    tip).status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            chain.block(T0 + 365 * DAY + 200);
            assertThat(meta(chain)).containsExactly(71L, 71L);
            assertThat(chain.store.outcomePruneWatermark()).isEqualTo(71);
        }
    }

    @Test
    void aSavedReceiptVerifiesAgainstItsOwnAnchorAfterPruning(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.of(365 * DAY), Map.of())) {
            chain.block(T0, "o:saved");
            chain.block(T0 + 1);
            var saved = chain.store.outcomeProof("emitter", bytes("saved"), OptionalLong.empty(),
                    OptionalInt.empty(), 2).proof();
            byte[] anchoredRoot = chain.store.block(2).orElseThrow().stateRoot();
            chain.block(T0 + 365 * DAY);
            assertThat(chain.store.stateGet(OutcomeKeys.rootKey(1))).isEmpty();
            assertThat(OutcomeProofVerifier.verifyFor(saved, OutcomeProofVerifier.Expected.at("emitter",
                    bytes("saved"), 1, 0), anchoredRoot, MPF).valid()).isTrue();
            // a request with its height and ordinal is PRUNED, even against the old root that holds the leaf
            assertThat(chain.store.outcomeProof("emitter", bytes("saved"), OptionalLong.of(1), OptionalInt.of(0), 2)
                    .status()).isEqualTo(OutcomeProofLookup.Status.PRUNED);
        }
    }

    @Test
    void aLeafWithoutItsRowsIsAnIntegrityError(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of())) {
            chain.blockWithoutOutcomeRows(T0, "o:lost");
            assertThatThrownBy(() -> chain.store.outcomeProof("emitter", bytes("lost"), OptionalLong.of(1),
                    OptionalInt.of(0), 1)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("without its side-store");
            assertThat(chain.store.outcomeProof("emitter", bytes("lost"), OptionalLong.empty(), OptionalInt.empty(),
                    1).status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
        }
    }

    /**
     * Codex D6 (P3 review): below the prune watermark, a saved position that never named a record (an outcome-free
     * height, or an ordinal past the block's count) is NOT_INDEXED, never PRUNED and never an integrity error.
     */
    @Test
    void anOutcomeFreeHeightOrAnOutOfRangeOrdinalBelowTheWatermarkIsNotIndexed(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.of(365 * DAY), Map.of())) {
            chain.block(T0, "o:a");
            chain.block(T0 + 1);
            chain.block(T0 + 2, "o:c");
            chain.block(T0 + 365 * DAY + 100);
            assertThat(chain.store.outcomePruneWatermark()).isEqualTo(3);
            for (long root : new long[] {3, chain.height}) {
                assertThat(chain.store.outcomeProof("emitter", bytes("b"), OptionalLong.of(2), OptionalInt.of(0),
                        root).status()).as("outcome-free height 2 under root %d", root)
                        .isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            }
            assertThat(chain.store.outcomeProof("emitter", bytes("c"), OptionalLong.of(3), OptionalInt.of(7), 3)
                    .status()).as("an ordinal past the count").isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            // The real record at that position is PRUNED, as the root still holds its leaf.
            assertThat(chain.store.outcomeProof("emitter", bytes("c"), OptionalLong.of(3), OptionalInt.of(0), 3)
                    .status()).isEqualTo(OutcomeProofLookup.Status.PRUNED);
        }
    }

    @Test
    void outOfRangeAndPrunedRootsAreClassifiedInTheStore(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of())) {
            chain.block(T0, "o:a");
            chain.block(T0 + 1);
            chain.block(T0 + 2);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.empty(), OptionalInt.empty(), 9)
                    .status()).isEqualTo(OutcomeProofLookup.Status.NO_ROOT);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.empty(), OptionalInt.empty(), 0)
                    .status()).isEqualTo(OutcomeProofLookup.Status.NO_ROOT);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.of(7), OptionalInt.of(0), 3)
                    .status()).as("a saved height past the tip").isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            chain.store.pruneStateProofsBefore(3);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.empty(), OptionalInt.empty(), 2)
                    .status()).isEqualTo(OutcomeProofLookup.Status.STATE_PRUNED);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.empty(), OptionalInt.empty(), 3)
                    .status()).isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
        }
    }

    @Test
    void theEffectsOnlyApplierRunsTheSharedOutcomeStep(@TempDir Path dir) {
        try (AppLedgerStore store = new AppLedgerStore(dir.toString(),
                LoggerFactory.getLogger(OutcomeCommitmentTest.class))) {
            FxKernel kernel = new FxKernel(EffectsSettings.fromSettings(Map.of()));
            Pipeline shape = new Pipeline(dir.resolve("shape"), OptionalLong.empty(), Map.of());
            AppBlock block = shape.next(T0, "o:legacy");
            shape.close();
            FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(store, kernel,
                    new Emitter(OptionalLong.empty()), block);
            assertThat(applied.outcomes().records()).hasSize(1);
            assertThat(store.stateGet(OutcomeKeys.rootKey(1))).isPresent();
            assertThat(store.outcomeIndex("emitter", bytes("legacy"))).isPresent();
        }
    }

    @Test
    void retentionIsReadThroughAReadOnlyViewOfTheParentState(@TempDir Path dir) {
        AppStateReader[] seen = new AppStateReader[1];
        try (Pipeline chain = new Pipeline(dir, new Emitter(OptionalLong.empty()) {
            @Override
            public OptionalLong outcomeRetentionMs(AppStateReader committed) {
                seen[0] = committed;
                return OptionalLong.empty();
            }
        })) {
            chain.block(T0, "w:a");
            byte[] parentRoot = chain.store.block(1).orElseThrow().stateRoot();
            chain.block(T0 + 1, "w:b");
            assertThat(seen[0]).isNotInstanceOf(AppStateWriter.class);
            assertThat(seen[0].stateRoot()).isEqualTo(parentRoot);
            assertThat(seen[0].committedHeight()).isEqualTo(1);
        }
    }

    @Test
    void theCommittedSnapshotCarriesTheTipTimestampAcrossRestart(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of())) {
            assertThat(chain.store.captureCommittedState().tipTimestampMs()).isZero();
            chain.block(T0 + 42);
            assertThat(chain.store.captureCommittedState().tipTimestampMs()).isEqualTo(T0 + 42);
            assertThat(chain.store.tipTimestamp()).isEqualTo(T0 + 42);
        }
        try (AppLedgerStore reopened = new AppLedgerStore(dir.toString(),
                LoggerFactory.getLogger(OutcomeCommitmentTest.class))) {
            assertThat(reopened.captureCommittedState().tipTimestampMs()).isEqualTo(T0 + 42);
        }
    }

    @Test
    void aTipTimestampThatNoLongerMatchesTheTipBlockIsRepairedOnOpen(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, OptionalLong.empty(), Map.of())) {
            chain.block(T0 + 42);
            chain.block(T0 + 99);
            // A tip committed by a build that did not keep the tip timestamp leaves an older value behind.
            chain.store.metaPutLong("tip_timestamp", T0 + 42);
            assertThat(chain.store.tipTimestamp()).isEqualTo(T0 + 42);
        }
        try (AppLedgerStore reopened = new AppLedgerStore(dir.toString(),
                LoggerFactory.getLogger(OutcomeCommitmentTest.class))) {
            assertThat(reopened.tipTimestamp()).isEqualTo(T0 + 99);
            assertThat(reopened.captureCommittedState().tipTimestampMs()).isEqualTo(T0 + 99);
        }
    }

    @Test
    void replayRebuildsIdenticalRootsAndRows(@TempDir Path dir) {
        try (Pipeline first = new Pipeline(dir.resolve("a"), OptionalLong.of(365 * DAY), Map.of());
             Pipeline replay = new Pipeline(dir.resolve("b"), OptionalLong.of(365 * DAY), Map.of())) {
            for (Pipeline chain : List.of(first, replay)) {
                chain.block(T0, "o:a", "w:x", "o:b");
                chain.block(T0 + 1, "o:c");
                chain.block(T0 + 365 * DAY);
            }
            for (long height = 1; height <= 3; height++) {
                assertThat(replay.store.block(height).orElseThrow().stateRoot())
                        .isEqualTo(first.store.block(height).orElseThrow().stateRoot());
            }
            assertThat(replay.store.outcomeRecordsAt(2)).isEqualTo(first.store.outcomeRecordsAt(2));
            assertThat(replay.store.outcomeIndex("emitter", bytes("c")).orElseThrow())
                    .isEqualTo(first.store.outcomeIndex("emitter", bytes("c")).orElseThrow());
        }
    }

    private static List<Long> meta(Pipeline chain) {
        byte[] bytes = chain.store.stateGet(OutcomeKeys.queueMetaKey()).orElseThrow();
        var reader = CanonicalCborReader.of(bytes);
        reader.expectArray(2);
        return List.of(reader.readUint(), reader.readUint());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Bodies: {@code o:<key>} emits an outcome keyed {@code key}; {@code w:<key>} writes state; {@code x:<key>}
     * writes the raw key (to probe the reserved keyspace).
     */
    static class Emitter implements AppStateMachine {
        private final OptionalLong retention;

        Emitter(OptionalLong retention) {
            this.retention = retention;
        }

        @Override public String id() { return "emitter"; }

        @Override public OptionalLong outcomeRetentionMs(AppStateReader committed) { return retention; }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                String arg = body.substring(2);
                switch (body.charAt(0)) {
                    case 'o' -> context.outcomes().emit(bytes(arg), bytes("receipt:" + arg));
                    case 'w' -> writer.put(bytes("app/" + arg), bytes(arg));
                    case 'x' -> writer.put(bytes(arg), new byte[]{1});
                    default -> throw new IllegalArgumentException(body);
                }
            }
        }
    }

    static final class Pipeline implements AutoCloseable {
        final AppLedgerStore store;
        final AppStateMachine machine;
        final SystemInputKernel kernel;
        byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
        long height;
        long sequence;

        Pipeline(Path dir, OptionalLong retention, Map<String, String> settings) {
            this(dir, new Emitter(retention), settings);
        }

        Pipeline(Path dir, AppStateMachine machine) {
            this(dir, machine, Map.of());
        }

        Pipeline(Path dir, AppStateMachine machine, Map<String, String> settings) {
            this.store = new AppLedgerStore(dir.toString(), LoggerFactory.getLogger(OutcomeCommitmentTest.class));
            this.machine = machine;
            String member = "11".repeat(32);
            Map<String, String> all = new LinkedHashMap<>(settings);
            AppChainConfig config = AppChainConfig.builder(CHAIN)
                    .signingKeyHex("22".repeat(32))
                    .memberKeysHex(Set.of(member))
                    .proposerKeyHex(member)
                    .maxBlockMessages(100)
                    .stateCommitmentIdentity(TestStateCommitments.MPF)
                    .pluginSettings(all)
                    .build();
            EffectsSettings effects = EffectsSettings.from(config);
            this.kernel = new SystemInputKernel(effects, new ConsensusProfileGuard(effects.consensusProfile(config)),
                    new ObservationProfileGuard(ObservationProfileV1.disabled()));
        }

        void block(long timestamp, String... bodies) {
            FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(store, kernel, machine,
                    next(timestamp, bodies));
            prevHash = applied.blockHash();
        }

        /** Applies and commits a block, dropping its outcome rows (a corrupted side store). */
        void blockWithoutOutcomeRows(long timestamp, String... bodies) {
            AppBlock block = next(timestamp, bodies);
            CandidateState candidate = store.stateBackend().beginCandidate(store.tipHeight(),
                    store.stateRoot() != null ? store.stateRoot() : new byte[32], block.height());
            new StateCommitmentGuard(store.stateCommitmentIdentity()).apply(block.height(), candidate);
            kernel.apply(machine, AppBlockExecutionContext.fromValidatedBlock(block), candidate, store.fxReader(),
                    store.observationReader());
            try (StagedStateCommit staged = (StagedStateCommit) candidate.prepare();
                 WriteBatch batch = new WriteBatch()) {
                AppBlock applied = new AppBlock(block.version(), block.chainId(), block.height(),
                        block.consensusContextDigest(), block.view(), block.prevHash(), block.l1Slot(),
                        block.l1BlockHash(), block.timestamp(), block.messagesRoot(), staged.stateRoot(),
                        block.messages(), block.proposer(), block.justification(), block.cert());
                byte[] hash = AppBlockCodec.blockHash(applied);
                store.commitBlock(applied, hash, staged, batch, List.of());
                prevHash = hash;
            }
        }

        AppBlock next(long timestamp, String... bodies) {
            height++;
            List<AppMessage> messages = new ArrayList<>();
            for (String body : bodies) {
                byte[] sender = Arrays.copyOf(bytes("sender"), 32);
                long seq = ++sequence;
                byte[] payload = bytes(body);
                byte[] id = AppMessage.computeMessageId(CHAIN, "t", sender, seq, 4_000_000_000L, payload);
                messages.add(AppMessage.builder().messageId(id).chainId(CHAIN).topic("t").sender(sender)
                        .senderSeq(seq).expiresAt(4_000_000_000L).body(payload).authScheme(0)
                        .authProof(new byte[64]).build());
            }
            return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prevHash, 0, new byte[0], timestamp,
                    AppBlockCodec.messagesRoot(messages), new byte[32], messages, new byte[32],
                    FinalityCert.empty());
        }

        @Override
        public void close() {
            store.close();
        }
    }

    static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }
}
