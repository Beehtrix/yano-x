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
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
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

/** ADR-059 §7 framework addition 15 and ADR-071 D2 through the production pipeline and ledger. */
class OutcomeCommitmentTest {
    private static final String CHAIN = "outcome-chain";
    private static final String MPF = AppChainProofVerifier.MPF_BLAKE2B256_V1;
    private static final long T0 = 1_700_000_000_000L;

    @Test
    void blocksWithoutOutcomesHaveAZeroOutcomeEntryAndNoRows(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
            chain.block(T0, "w:a", "w:b");
            chain.block(T0 + 1_000);
            for (long height = 1; height <= 2; height++) {
                var entry = entry(chain, height);
                assertThat(entry.outcomeCount()).isZero();
                assertThat(entry.outcomesRoot()).isEqualTo(new byte[32]);
            }
            assertThat(chain.store.outcomeRecordsAt(1)).isEmpty();
            assertThat(chain.store.stateGet("~ox/root/".getBytes(StandardCharsets.UTF_8))).isEmpty();
        }
    }

    @Test
    void outcomesCommitTheEntryRootRowsAndAVerifiableProof(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
            chain.block(T0, "o:intent-1", "w:x", "o:intent-2");
            chain.block(T0 + 1_000);
            chain.block(T0 + 2_000, "o:intent-3");
            var entry = entry(chain, 1);
            assertThat(entry.outcomeCount()).isEqualTo(2);
            assertThat(entry.timestampMs()).isEqualTo(T0);
            assertThat(entry(chain, 2).outcomeCount()).isZero();
            List<OutcomeRecordV1> records = chain.store.outcomeRecordsAt(1);
            assertThat(records).extracting(OutcomeRecordV1::source).containsOnly("emitter");
            assertThat(entry.outcomesRoot()).isEqualTo(OutcomeKeys.outcomesRoot(records.stream()
                    .map(OutcomeRecordV1::hash).toList()));

            // under the emission root, and under a later root: entries are never deleted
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
        try (Pipeline enabled = new Pipeline(dir.resolve("on"), Map.of("effects.enabled", "true"));
             Pipeline disabled = new Pipeline(dir.resolve("off"), Map.of("effects.enabled", "false"))) {
            for (Pipeline chain : List.of(enabled, disabled)) {
                chain.block(T0, "o:a", "o:b");
            }
            assertThat(entry(disabled, 1)).isEqualTo(entry(enabled, 1));
            assertThat(disabled.store.outcomeRecordsAt(1)).isEqualTo(enabled.store.outcomeRecordsAt(1));
        }
    }

    @Test
    void theOutcomeKeyspaceIsReservedEvenWithoutTheStrictPrefix(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of("effects.strict-reserved-prefix", "false"))) {
            assertThatThrownBy(() -> chain.block(T0, "x:~ox/root/forged")).hasRootCauseMessage(
                    "Application state keys must not use the reserved '~ox/' prefix (ADR-059 addition 15)");
        }
    }

    @Test
    void anEntryWithoutItsRowsIsAnIntegrityError(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
            chain.blockWithoutOutcomeRows(T0, "o:lost");
            assertThatThrownBy(() -> chain.store.outcomeProof("emitter", bytes("lost"), OptionalLong.of(1),
                    OptionalInt.of(0), 1)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("without their side-store");
            assertThat(chain.store.outcomeProof("emitter", bytes("lost"), OptionalLong.empty(), OptionalInt.empty(),
                    1).status()).isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
        }
    }

    @Test
    void outOfRangeAndPrunedRootsAreClassifiedInTheStore(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
            chain.block(T0, "o:a");
            chain.block(T0 + 1);
            assertThat(chain.store.outcomeProof("emitter", bytes("b"), OptionalLong.of(2), OptionalInt.of(0), 2)
                    .status()).as("an outcome-free height").isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
            assertThat(chain.store.outcomeProof("emitter", bytes("a"), OptionalLong.of(1), OptionalInt.of(7), 2)
                    .status()).as("an ordinal past the count").isEqualTo(OutcomeProofLookup.Status.NOT_INDEXED);
        }
        try (Pipeline chain = new Pipeline(dir.resolve("roots"), Map.of())) {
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
            Pipeline shape = new Pipeline(dir.resolve("shape"), Map.of());
            AppBlock block = shape.next(T0, "o:legacy");
            shape.close();
            FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(store, kernel, new Emitter(), block);
            assertThat(applied.outcomes().records()).hasSize(1);
            assertThat(FinalizedBlockMessageRootIndex.decode(store.stateGet(
                    FinalizedBlockMessageRootIndex.blockKey(1)).orElseThrow()).outcomeCount()).isEqualTo(1);
            assertThat(store.outcomeIndex("emitter", bytes("legacy"))).isPresent();
        }
    }

    @Test
    void theCommittedSnapshotCarriesTheTipTimestampAcrossRestart(@TempDir Path dir) {
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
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
        try (Pipeline chain = new Pipeline(dir, Map.of())) {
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
        try (Pipeline first = new Pipeline(dir.resolve("a"), Map.of());
             Pipeline replay = new Pipeline(dir.resolve("b"), Map.of())) {
            for (Pipeline chain : List.of(first, replay)) {
                chain.block(T0, "o:a", "w:x", "o:b");
                chain.block(T0 + 1, "o:c");
                chain.block(T0 + 2);
            }
            for (long height = 1; height <= 3; height++) {
                assertThat(replay.store.block(height).orElseThrow().stateRoot())
                        .isEqualTo(first.store.block(height).orElseThrow().stateRoot());
            }
            assertThat(replay.store.outcomeRecordsAt(2)).isEqualTo(first.store.outcomeRecordsAt(2));
            assertThat(entry(replay, 2)).isEqualTo(entry(first, 2));
            assertThat(replay.store.outcomeIndex("emitter", bytes("c")).orElseThrow())
                    .isEqualTo(first.store.outcomeIndex("emitter", bytes("c")).orElseThrow());
        }
    }

    private static FinalizedBlockMessageRootIndex.BlockRecord entry(Pipeline chain, long height) {
        return FinalizedBlockMessageRootIndex.decode(chain.store.stateGet(
                FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Bodies: {@code o:<key>} emits an outcome keyed {@code key}; {@code w:<key>} writes state; {@code x:<key>}
     * writes the raw key (to probe the reserved keyspace).
     */
    static class Emitter implements AppStateMachine {
        @Override public String id() { return "emitter"; }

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

        Pipeline(Path dir, Map<String, String> settings) {
            this(dir, new Emitter(), settings);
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
                    store.observationReader(), candidate.baseRoot());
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
