package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.PreparedStateCommit;
import org.yanoproject.x.framework.cardano.L1ObservationJournal;
import org.yanoproject.x.framework.cardano.L1ObservationService;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.commitBlock;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.commitPreparedBlock;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.stateBackend;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.stateRoot;

class L1ObservationJournalTest {

    @TempDir
    Path tempDir;

    @Test
    void legacyCursorRecoveryRequiresCommittedAuthorityAndPreservesFailureBarrier() {
        L1Observation observation = observation(10, 0, 7);
        byte[] root;
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            commitWithAuthenticatedCursor(ledger, journal, observation);
            root = stateRoot(ledger);
            replaceCursorWithLegacyKey(ledger);
            journal.markCallbackFailure(10);
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            assertThat(journal.status().get("recoveredLegacyCursors")).isEqualTo(1);
            assertThat(stateRoot(ledger)).isEqualTo(root);
            assertThat(journal.healthy()).isFalse();
            assertThat(journal.callbackFailureSlot()).isEqualTo(10);
            assertThat(journal.acknowledge(observation)).isTrue();
            assertThat(journal.acknowledge(observation)).isFalse();
            journal.clearCallbackFailure(10);
            journal.rollback(10);
            assertThat(journal.healthy()).isTrue();
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            assertThat(journal.status().get("recoveredLegacyCursors")).isEqualTo(0);
            assertThat(stateRoot(ledger)).isEqualTo(root);
            assertThatThrownBy(() -> journal.rollback(9)).hasMessageContaining("DEEP_L1_ROLLBACK");
        }
    }

    @Test
    void legacyCursorWithoutAuthenticatedEvidenceFailsClosedWithoutWriting() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            AppBlock block = blockWith(observation);
            try (WriteBatch batch = new WriteBatch()) {
                journal.stageFinalized(block, batch);
                commitBlock(ledger, block, AppBlockCodec.blockHash(block), block.stateRoot(), batch);
            }
            byte[] legacy = replaceCursorWithLegacyKey(ledger);
            assertThatThrownBy(() -> new L1ObservationJournal(ledger, 1_000_000))
                    .hasMessage("L1_CURSOR_RECOVERY_REQUIRES_COMMITTED_EVIDENCE");
            assertThat(ledger.epochSpoolScan(new byte[]{'C'}, 2).getFirst().value()).isEqualTo(legacy);
        }
    }

    @Test
    void legacyCursorRecoveryRespectsCapacityAndDoesNotClearQuarantine() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            commitWithAuthenticatedCursor(ledger, journal, observation);
            long canonicalBytes = (long) new L1ObservationJournal(ledger, 1_000_000).status().get("usedBytes");
            byte[] legacy = replaceCursorWithLegacyKey(ledger);
            assertThatThrownBy(() -> new L1ObservationJournal(ledger, canonicalBytes - 1))
                    .hasMessage("L1_CURSOR_RECOVERY_EXCEEDS_CAPACITY");
            assertThat(ledger.epochSpoolScan(new byte[]{'C'}, 2).getFirst().value()).isEqualTo(legacy);
            ledger.epochSpoolWrite(List.of(AppLedgerStore.EpochSpoolMutation.put(new byte[]{'Q'}, new byte[]{1})));
            L1ObservationJournal repaired = new L1ObservationJournal(ledger, 1_000_000);
            assertThat(repaired.status().get("recoveredLegacyCursors")).isEqualTo(1);
            assertThat(repaired.healthy()).isFalse();
            assertThat(ledger.epochSpoolGet(new byte[]{'Q'})).containsExactly(1);
        }
    }

    private static byte[] replaceCursorWithLegacyKey(AppLedgerStore ledger) {
        var entry = ledger.epochSpoolScan(new byte[]{'C'}, 2).getFirst();
        ByteBuffer cursor = ByteBuffer.wrap(entry.value());
        byte[] rawKey = new byte[cursor.getInt()];
        cursor.get(rawKey);
        ledger.epochSpoolWrite(List.of(AppLedgerStore.EpochSpoolMutation.put(entry.key(), rawKey)));
        return rawKey;
    }

    @Test
    void recoveryRejectsWrongCursorIdentityAndUnfinalizedRecordsWithoutPartialRepair() {
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            commitWithAuthenticatedCursor(ledger, journal, observation(10, 0, 7));
            byte[] legacy = replaceCursorWithLegacyKey(ledger);
            byte[] originalKey = ledger.epochSpoolScan(new byte[]{'C'}, 2).getFirst().key();
            byte[] wrongKey = originalKey.clone();
            Arrays.fill(wrongKey, 1, wrongKey.length, (byte) 0xff);
            assertThat(wrongKey).isNotEqualTo(originalKey);
            ledger.epochSpoolWrite(List.of(AppLedgerStore.EpochSpoolMutation.put(wrongKey, legacy)));
            assertThatThrownBy(() -> new L1ObservationJournal(ledger, 1_000_000))
                    .hasMessage("L1_CURSOR_RECOVERY_REQUIRES_COMMITTED_EVIDENCE");
            assertThat(ledger.epochSpoolGet(originalKey)).isEqualTo(legacy);
            assertThat(ledger.epochSpoolGet(wrongKey)).isEqualTo(legacy);

            byte[] record = ledger.epochSpoolGet(legacy);
            record[Integer.BYTES] = (byte) L1ObservationJournal.State.SEEN_UNSTABLE.ordinal();
            ledger.epochSpoolWrite(List.of(AppLedgerStore.EpochSpoolMutation.delete(wrongKey),
                    AppLedgerStore.EpochSpoolMutation.put(legacy, record)));
            assertThatThrownBy(() -> new L1ObservationJournal(ledger, 1_000_000))
                    .hasMessage("L1_CURSOR_RECOVERY_REQUIRES_COMMITTED_EVIDENCE");
            assertThat(ledger.epochSpoolGet(originalKey)).isEqualTo(legacy);
        }
    }

    /**
     * An L1-observation-cursor block (ADR-076 T13): the framework writes the observer's authenticated cursor into the
     * block's state. Two nodes committing the same block record the same digest, and the record holds the cursor.
     */
    @Test
    void anObservationCursorBlockRecordsTheSameDigestOnTwoNodes() {
        byte[] cursorDomain = "yano-system-l1-cursor-v1\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        String digest = null;
        for (String node : List.of("node-a", "node-b")) {
            try (AppLedgerStore ledger = openStore(tempDir.resolve(node).toString(),
                    LoggerFactory.getLogger(L1ObservationJournalTest.class), TestStateCommitments.MPF)) {
                AppLedgerTestFixtures.enableStateHistory(ledger);
                commitWithAuthenticatedCursor(ledger, new L1ObservationJournal(ledger, 1_000_000),
                        observation(10, 0, 7));
                assertThat(AppLedgerTestFixtures.stateChangeKeys(ledger, 1)).anySatisfy(key -> assertThat(
                        Arrays.equals(key, 0, cursorDomain.length, cursorDomain, 0, cursorDomain.length)).isTrue());
                String recorded = AppLedgerTestFixtures.stateChangeDigest(ledger, 1);
                if (digest == null) {
                    digest = recorded;
                } else {
                    assertThat(recorded).as(node).isEqualTo(digest);
                }
            }
        }
    }

    private static void commitWithAuthenticatedCursor(AppLedgerStore ledger, L1ObservationJournal journal,
                                                       L1Observation observation) {
        journal.observe(List.of(observation));
        AppBlock input = blockWith(observation);
        try (CandidateState candidate = stateBackend(ledger).beginCandidate(0, new byte[32], 1)) {
            L1ObservationJournal.commitAuthenticatedCursors(input, candidate, new byte[32]);
            PreparedStateCommit prepared = candidate.prepare();
            AppBlock block = new AppBlock(input.version(), input.chainId(), input.height(), input.prevHash(),
                    input.l1Slot(), input.l1BlockHash(), input.timestamp(), input.messagesRoot(), prepared.stateRoot(),
                    input.messages(), input.proposer(), input.cert());
            try (WriteBatch batch = new WriteBatch()) {
                journal.stageFinalized(block, batch);
                commitPreparedBlock(ledger, block, AppBlockCodec.blockHash(block), prepared, batch);
            }
        }
    }

    @Test
    void committedCursorSurvivesRestartAcknowledgementAndGuardsDeepRollback() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            AppBlock block = blockWith(observation);
            try (WriteBatch batch = new WriteBatch()) {
                journal.stageFinalized(block, batch);
                commitBlock(ledger, block, AppBlockCodec.blockHash(block), block.stateRoot(), batch);
            }
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            assertThat(journal.acknowledge(observation)).isTrue();
            assertThat(journal.acknowledge(observation)).isFalse();
            assertThat(journal.pending(20, 10, 1_000_000)).isEmpty();
            journal.rollback(10);
            assertThat(journal.healthy()).isTrue();
            assertThatThrownBy(() -> journal.rollback(9)).hasMessageContaining("DEEP_L1_ROLLBACK");
        }
    }

    @Test
    void pendingSurvivesRestartUntilFinalizedAcknowledgement() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            assertThat(journal.pending(9, 10, 1_000_000)).isEmpty();
            assertThat(journal.pending(10, 10, 1_000_000)).containsExactly(observation);
        }

        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            assertThat(journal.pending(10, 10, 1_000_000)).containsExactly(observation);
            assertThat(journal.acknowledge(observation)).isTrue();
            assertThat(journal.pending(10, 10, 1_000_000)).isEmpty();
        }
    }

    @Test
    void callbackFailureBarrierSurvivesRestartUntilExactSlotReplays() {
        AtomicBoolean fail = new AtomicBoolean(true);
        L1Observer observer = new L1Observer() {
            @Override public String observerId() { return "restart-observer"; }
            @Override
            public List<L1Observation> observe(long slot, byte[] blockHash,
                                               Block block) {
                if (fail.getAndSet(false)) {
                    throw new IllegalStateException("first attempt");
                }
                return List.of();
            }
        };
        try (AppLedgerStore ledger = store()) {
            L1ObservationService service = new L1ObservationService(
                    List.of(observer), 64,
                    new L1ObservationJournal(ledger, 1_000_000),
                    LoggerFactory.getLogger(L1ObservationJournalTest.class));
            assertThatThrownBy(() -> service.onL1Block(10, filled(1), null))
                    .hasMessage("L1_OBSERVER_CALLBACK_FAILED");
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationService restarted = new L1ObservationService(
                    List.of(observer), 64,
                    new L1ObservationJournal(ledger, 1_000_000),
                    LoggerFactory.getLogger(L1ObservationJournalTest.class));
            assertThat(restarted.healthy()).isFalse();
            assertThatThrownBy(() -> restarted.onL1Block(11, filled(2), null))
                    .hasMessageContaining("L1_OBSERVER_REPLAY_REQUIRED");
            restarted.onL1Block(10, filled(1), null);
            assertThat(restarted.healthy()).isTrue();
        }
    }

    @Test
    void rollbackPastCallbackFailureClearsBarrierDurably() {
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.markCallbackFailure(10);
            L1ObservationService service = new L1ObservationService(
                    List.of(), 64, journal,
                    LoggerFactory.getLogger(L1ObservationJournalTest.class));
            assertThat(service.healthy()).isFalse();

            service.onL1Rollback(9);

            assertThat(service.healthy()).isTrue();
            assertThat(journal.callbackFailureSlot()).isEqualTo(-1);
        }
        try (AppLedgerStore ledger = store()) {
            assertThat(new L1ObservationJournal(ledger, 1_000_000).healthy()).isTrue();
        }
    }

    @Test
    void ordersBySlotAndOrdinalAndRejectsConflictingSource() {
        L1Observation laterOrdinal = observation(10, 1, 8);
        L1Observation first = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(laterOrdinal, first));
            assertThat(journal.pending(10, 10, 1_000_000))
                    .containsExactly(first, laterOrdinal);

            L1Observation conflict = L1Observation.transaction("observer", filled(4), 0,
                    10, filled(2), new byte[]{99});
            assertThatThrownBy(() -> journal.observe(List.of(conflict)))
                    .hasMessageContaining("CONFLICTING");
        }
    }

    @Test
    void rollbackDeletesPendingButQuarantinesFinalized() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            journal.rollback(9);
            assertThat(journal.pending(20, 10, 1_000_000)).isEmpty();
            journal.observe(List.of(observation));
            journal.acknowledge(observation);
            assertThatThrownBy(() -> journal.rollback(9))
                    .hasMessageContaining("DEEP_L1_ROLLBACK");
        }
    }

    @Test
    void retainedJournalRejectsAnotherObserverProfile() {
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal =
                    new L1ObservationJournal(ledger, 1_000_000, filled(1));
            journal.observe(List.of(observation(10, 0, 7)));
        }
        try (AppLedgerStore ledger = store()) {
            assertThatThrownBy(() ->
                    new L1ObservationJournal(ledger, 1_000_000, filled(2)))
                    .hasMessageContaining("profile differs");
        }
    }

    @Test
    void preparedObservationIsQuarantinedWhenItsL1FactRollsBack() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            assertThat(journal.pending(10, 10, 1_000_000)).containsExactly(observation);

            AppBlock block = blockWith(observation);
            journal.markInFlight(block);
            assertThat(journal.status().toString()).contains("IN_FLIGHT=1");
            journal.markPrepared(block, false);
            assertThat(journal.status().toString()).contains("QC_PREPARED=1");

            assertThatThrownBy(() -> journal.rollback(9))
                    .hasMessageContaining("L1_INVALIDATED_PREPARED_VALUE");
            assertThat(journal.status().toString()).contains("QUARANTINED=1");
            assertThat(journal.pending(20, 10, 1_000_000)).isEmpty();
            assertThat(journal.healthy()).isFalse();
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal restarted = new L1ObservationJournal(ledger, 1_000_000);
            L1ObservationService service = new L1ObservationService(
                    List.of(), 64, restarted,
                    LoggerFactory.getLogger(L1ObservationJournalTest.class));
            assertThat(restarted.healthy()).isFalse();
            assertThat(service.healthy()).isFalse();
        }
    }

    /**
     * ADR-068 T11. A recovered value may carry an observation this member accepted as UNKNOWN on the prepared QC,
     * with no journal row: it is recorded as prepared. A row with other bytes still conflicts, and a fresh prepared
     * value still needs its row.
     */
    @Test
    void recoveredValueRecordsAnObservationWithoutARowAsPrepared() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            AppBlock block = blockWith(observation);
            assertThatThrownBy(() -> journal.markPrepared(block, false))
                    .hasMessageContaining("absent from the durable journal");

            journal.markPrepared(block, true);
            assertThat(journal.contains(observation)).isTrue();
            assertThat(journal.status().toString()).contains("QC_PREPARED=1");
        }
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            L1Observation other = L1Observation.transaction("observer", filled(4), 0, 11, filled(2),
                    new byte[]{8});
            journal.observe(List.of(other));
            // Same source, other bytes: a recovered value cannot overwrite it.
            L1Observation conflicting = L1Observation.transaction("observer", filled(4), 0, 11, filled(2),
                    new byte[]{9});
            assertThatThrownBy(() -> journal.markPrepared(blockWith(conflicting), true))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /**
     * ADR-068 fix round (Codex P1): a recovered block can finalize an observation this member accepted outside its
     * window, with no journal row, before any prepared hook ran. The block's commit batch still records the finalized
     * row and the observer cursor, so a later L1 rollback below it is caught.
     */
    @Test
    void finalizingAnObservationWithoutARowStillRecordsItsCursor() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            AppBlock block = blockWith(observation);
            ledger.writeAtomically(batch -> journal.stageFinalized(block, batch));
            journal.reloaded();
            assertThat(journal.status().toString()).contains("FINALIZED=1").contains("cursors=1");
            assertThatThrownBy(() -> journal.rollback(9))
                    .hasMessageContaining("DEEP_L1_ROLLBACK_BELOW_FINALIZED_OBSERVATION");
        }
    }

    /** ADR-068 T11. Validating a proposal reads the journal: no SEEN_UNSTABLE -> STABLE_PENDING write. */
    @Test
    void validationReadLeavesTheJournalUnchanged() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            assertThat(journal.status().toString()).contains("SEEN_UNSTABLE=1");

            assertThat(journal.pendingView(10, 10, 1_000_000)).containsExactly(observation);
            assertThat(journal.status().toString()).contains("SEEN_UNSTABLE=1").contains("STABLE_PENDING=0");

            assertThat(journal.pending(10, 10, 1_000_000)).containsExactly(observation);
            assertThat(journal.status().toString()).contains("STABLE_PENDING=1");
        }
    }

    /**
     * ADR-068 T11. Without a journal, validating a proposal leaves the injection queue unchanged; a fact leaves it
     * when a block finalizes it (or when this member, as proposer, drains it).
     */
    @Test
    void validationReadLeavesTheInjectionQueueUntilTheFactFinalizes() {
        L1Observation observation = observation(10, 0, 7);
        L1Observer observer = new L1Observer() {
            @Override public String observerId() { return "observer"; }
            @Override
            public List<L1Observation> observe(long slot, byte[] blockHash, Block block) {
                return slot == 10 ? List.of(observation) : List.of();
            }
        };
        L1ObservationService service = new L1ObservationService(List.of(observer), 64,
                LoggerFactory.getLogger(L1ObservationJournalTest.class));
        service.onL1Block(10, filled(2), null);
        assertThat(service.peekInjectable(10, 10, 1_000_000)).containsExactly(observation);
        assertThat(service.peekInjectable(10, 10, 1_000_000)).as("still queued").containsExactly(observation);
        try (WriteBatch batch = new WriteBatch()) {
            service.stageFinalized(blockWith(observation), batch);
        }
        assertThat(service.peekInjectable(10, 10, 1_000_000)).as("finalized").isEmpty();
    }

    /** App-layer ADR-038, D8b rule 3: a dead unfinalized record is invalidated with its source mapping. */
    @Test
    void reconcileInvalidatesDeadUnfinalizedRecordsWithoutWriting() {
        L1Observation dead = observation(10, 0, 7);
        L1Observation live = L1Observation.transaction("observer", filled(4), 0, 20, filled(3), new byte[]{8});
        BiPredicate<Long, byte[]> onlyLive = (slot, hash) -> slot == 20 && Arrays.equals(hash, filled(3));
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(dead, live));

            L1ObservationJournal.ReconcileDecision decision = journal.reconcile(onlyLive);

            assertThat(decision.quarantine()).isNull();
            assertThat(decision.invalidations()).hasSize(2);
            assertThat(journal.pending(20, 10, 1_000_000)).as("read-only").containsExactly(dead, live);
            ledger.epochSpoolWrite(decision.invalidations());
            journal.reloaded();
            assertThat(journal.pending(20, 10, 1_000_000)).containsExactly(live);
            L1Observation replacement = L1Observation.transaction("observer", filled(4), 0, 10, filled(2),
                    new byte[]{9});
            journal.observe(List.of(replacement)); // the source mapping went with the record
            assertThat(journal.pending(20, 10, 1_000_000)).containsExactly(replacement, live);
        }
    }

    @Test
    void reconcileQuarantinesADeadPreparedObservation() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            AppBlock block = blockWith(observation);
            journal.markInFlight(block);
            journal.markPrepared(block, false);

            L1ObservationJournal.ReconcileDecision decision = journal.reconcile((slot, hash) -> false);

            assertThat(decision.quarantine()).isEqualTo("L1_INVALIDATED_PREPARED_VALUE");
            assertThat(decision.invalidations()).isEmpty();
            assertThat(journal.status().toString()).contains("QC_PREPARED=1");
        }
    }

    @Test
    void reconcileQuarantinesADeadFinalizedRecordAndADeadCursor() {
        L1Observation observation = observation(10, 0, 7);
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(ledger, 1_000_000);
            journal.observe(List.of(observation));
            journal.acknowledge(observation);
            assertThat(journal.reconcile((slot, hash) -> false).quarantine())
                    .isEqualTo("DEEP_L1_ROLLBACK_BELOW_FINALIZED_OBSERVATION");

            AppBlock block = blockWith(observation);
            try (WriteBatch batch = new WriteBatch()) {
                journal.stageFinalized(block, batch);
                commitBlock(ledger, block, AppBlockCodec.blockHash(block), block.stateRoot(), batch);
            }
            assertThat(journal.acknowledge(observation)).isTrue(); // only the cursor remains
            assertThat(journal.status().toString()).contains("FINALIZED=0");
            assertThat(journal.reconcile((slot, hash) -> false).quarantine())
                    .isEqualTo("DEEP_L1_ROLLBACK_BELOW_FINALIZED_OBSERVATION");
            assertThat(journal.reconcile((slot, hash) -> slot == 10).quarantine()).isNull();
        }
    }

    @Test
    void entryLimitRejectsTheWholeObservationBatch() {
        try (AppLedgerStore ledger = store()) {
            L1ObservationJournal journal = new L1ObservationJournal(
                    ledger, 1_000_000, 1, new byte[32]);
            assertThatThrownBy(() -> journal.observe(List.of(
                    observation(10, 0, 7), observation(10, 1, 8))))
                    .hasMessageContaining("ENTRY_CAPACITY");
            assertThat(journal.pending(20, 10, 1_000_000)).isEmpty();
        }
    }

    private AppLedgerStore store() {
        return openStore(tempDir.resolve("ledger").toString(),
                LoggerFactory.getLogger(L1ObservationJournalTest.class),
                TestStateCommitments.MPF);
    }

    private static L1Observation observation(long slot, long ordinal, int claim) {
        return L1Observation.transaction("observer", filled(4), ordinal, slot,
                filled(2), new byte[]{(byte) claim});
    }

    private static AppBlock blockWith(L1Observation observation) {
        byte[] sender = filled(9);
        byte[] body = observation.encode();
        long expiresAt = Long.MAX_VALUE;
        byte[] messageId = AppMessage.computeMessageId("journal-test", observation.topic(),
                sender, 1, expiresAt, body);
        AppMessage message = AppMessage.builder()
                .messageId(messageId)
                .chainId("journal-test")
                .topic(observation.topic())
                .sender(sender)
                .senderSeq(1)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(new byte[64])
                .build();
        return new AppBlock(AppBlock.BLOCK_VERSION, "journal-test", 1,
                AppBlock.GENESIS_PREV_HASH, 10, observation.blockHash(), 1,
                new byte[32], new byte[32], List.of(message), sender,
                FinalityCert.empty());
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
