package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D3, D6 at the store: write records captured into the block's batch, the exact byte counter, admission with
 * skip notes and hysteresis, the save-point rollback, the uncharge of a failed write, the rebuild at start, and
 * {@code history/start}.
 */
class StateHistoryQueueTest {
    private static final long GIB = 1L << 30;
    private static final int VALUE_BYTES = 100;
    /** One put of an 8-byte key and a 100-byte value: 5 + 4 + 8 + 1 + 4 + 100. */
    private static final long RECORD_BYTES = 122;

    @TempDir
    Path directory;

    private final AtomicLong free = new AtomicLong(100 * GIB);
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final List<AppLedgerStore> opened = new ArrayList<>();

    @AfterEach
    void close() {
        opened.forEach(AppLedgerStore::close);
    }

    @Test
    void eachCommittedHeightIsQueuedAndTheMemoryIsRebuiltAtStart() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        for (int height = 1; height <= 3; height++) {
            commit(store, one(height));
        }
        Map<String, byte[]> withDelete = new LinkedHashMap<>();
        withDelete.put("key-0002", new byte[VALUE_BYTES]);
        withDelete.put("absent!!", null);
        commit(store, withDelete);

        assertThat(queue.start()).hasValue(1);
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 4});
        long fourth = 5 + (4 + 8 + 1 + 4 + VALUE_BYTES) + (4 + 8 + 1);
        assertThat(queue.queuedBytes()).isEqualTo(3 * RECORD_BYTES + fourth);
        assertThat(queue.gaps(4)).isEmpty();
        List<StateChangeRecordCodec.Entry> record = StateChangeRecordCodec.decode(store.stateChangeRecordParts(4));
        assertThat(record).hasSize(2);
        // A delete of an absent key is recorded as written (a no-op the loader tolerates).
        assertThat(record).anySatisfy(entry -> {
            assertThat(new String(entry.key(), StandardCharsets.UTF_8)).isEqualTo("absent!!");
            assertThat(entry.delete()).isTrue();
        });
        Map<String, Object> status = queue.status(4);
        assertThat(status).containsEntry("state", "OK").containsEntry("start", 1L)
                .containsEntry("queueHeights", 4L).containsEntry("captureSuspended", false)
                .containsEntry("gapCount", 0).containsEntry("captured", 4L).doesNotContainKey("lastError");

        store.close();
        opened.remove(store);
        AppLedgerStore reopened = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue rebuilt = enable(reopened, StateHistorySettings.DEFAULTS);
        assertThat(rebuilt.queuedBytes()).isEqualTo(queue.queuedBytes());
        assertThat(rebuilt.queuedRanges()).containsExactly(new long[]{1, 4});
        assertThat(rebuilt.start()).hasValue(1);
        commit(reopened, one(5));
        assertThat(rebuilt.queuedRanges()).containsExactly(new long[]{1, 5});
    }

    /**
     * D4 (r7): {@code history/start} is written in the batch of the first block committed with capture on, even when
     * that block's record is not captured, so the skipped height is a gap; it never moves.
     */
    @Test
    void theStartIsWrittenOnceEvenWhenTheFirstArchiveBlockIsSkipped() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        commit(store, one(1));
        commit(store, one(2));
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, 0, 1, Optional.empty()));
        assertThat(queue.start()).isEmpty();
        commit(store, one(3));

        assertThat(queue.start()).hasValue(3);
        assertThat(queue.queuedRanges()).isEmpty();
        assertThat(queue.gaps(3)).containsExactly(new long[]{3, 3});
        assertThat(store.metaBytes("history/start")).isEqualTo(u64(3));
        Map<String, Object> status = queue.status(3);
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("captureSuspended", false);
        assertThat(gapNotes(status)).containsExactly(List.of(3L, 3L, "record-too-large"));

        store.close();
        opened.remove(store);
        AppLedgerStore reopened = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue later = enable(reopened, StateHistorySettings.DEFAULTS);
        commit(reopened, one(4));
        assertThat(later.start()).as("the start never moves").hasValue(3);
        assertThat(reopened.metaBytes("history/start")).isEqualTo(u64(3));
        assertThat(later.gaps(4)).containsExactly(new long[]{3, 3});
        assertThat(later.queuedRanges()).containsExactly(new long[]{4, 4});
    }

    /** D3: a full queue suspends capture; consecutive skips extend one note; capture resumes below half the bound. */
    @Test
    void aFullQueueSkipsHeightsWithOneNoteUntilItDrainsBelowHalf() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(4 * RECORD_BYTES, 0, RECORD_BYTES,
                Optional.empty()));
        for (int height = 1; height <= 7; height++) {
            commit(store, one(height));
        }
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 4});
        assertThat(queue.queuedBytes()).isEqualTo(4 * RECORD_BYTES);
        assertThat(queue.suspended()).isTrue();
        assertThat(queue.gaps(7)).containsExactly(new long[]{5, 7});
        assertThat(gapNotes(queue.status(7))).containsExactly(List.of(5L, 7L, "queue-full"));
        assertThat(queue.status(7)).containsEntry("suspendedReason", "queue-full");

        // A seal that leaves the queue at half its bound: still suspended (hysteresis).
        queue.sealed(1, 2, 2 * RECORD_BYTES);
        commit(store, one(8));
        assertThat(queue.queuedRanges()).containsExactly(new long[]{3, 4});
        // Below half: capture resumes.
        queue.sealed(3, 3, RECORD_BYTES);
        commit(store, one(9));
        assertThat(queue.suspended()).isFalse();
        assertThat(queue.queuedRanges()).containsExactly(new long[]{4, 4}, new long[]{9, 9});
        assertThat(gapNotes(queue.status(9))).containsExactly(List.of(5L, 8L, "queue-full"));
    }

    /** D3: low free space, counted with the record's size, suspends capture; it resumes above the threshold + 25 %. */
    @Test
    void lowFreeSpaceSuspendsCaptureUntilTheThresholdPlusAQuarter() {
        long minFree = 1_000_000;
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        free.set(minFree + RECORD_BYTES);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, minFree, StateHistorySettings.DEFAULTS.maxRecordBytes(),
                Optional.empty()));
        commit(store, one(1));
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 1});

        free.set(minFree + RECORD_BYTES - 1);
        queue.sampleFreeSpace();
        commit(store, one(2));
        assertThat(queue.suspended()).isTrue();
        // Enough for the record, but not above the threshold plus a quarter: still suspended.
        free.set(minFree + minFree / 4);
        queue.sampleFreeSpace();
        commit(store, one(3));
        free.set(minFree + minFree / 4 + 1);
        queue.sampleFreeSpace();
        commit(store, one(4));

        assertThat(queue.suspended()).isFalse();
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 1}, new long[]{4, 4});
        assertThat(gapNotes(queue.status(4))).containsExactly(List.of(2L, 3L, "low-free-space"));
    }

    /** D3: a free-space sample older than five seconds, or none, counts as low space. */
    @Test
    void aStaleFreeSpaceSampleCountsAsLowSpace() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, 0, StateHistorySettings.DEFAULTS.maxRecordBytes(),
                Optional.empty()));
        clock.addAndGet(StateHistoryQueue.SAMPLE_MAX_AGE_MS);
        commit(store, one(1));
        assertThat(queue.queuedRanges()).as("a five-second-old sample is fresh").containsExactly(new long[]{1, 1});

        clock.addAndGet(1);
        commit(store, one(2));
        assertThat(queue.suspended()).isTrue();
        queue.sampleFreeSpace();
        commit(store, one(3));

        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 1}, new long[]{3, 3});
        assertThat(gapNotes(queue.status(3))).containsExactly(List.of(2L, 2L, "free-space-sample-stale"));

        // A probe that fails leaves the last sample, which goes stale.
        AppLedgerStore other = openAt(directory.resolve("failing-probe"), StateCommitFaultInjector.NONE);
        StateHistoryQueue failing = other.enableStateHistoryForTesting(StateHistorySettings.DEFAULTS, () -> {
            throw new IllegalStateException("statfs failed");
        }, clock::get);
        commit(other, one(1));
        assertThat(failing.gaps(1)).containsExactly(new long[]{1, 1});
        assertThat(gapNotes(failing.status(1))).containsExactly(List.of(1L, 1L, "free-space-sample-stale"));
    }

    /** D3: a record above max-record-mb is not captured; it does not suspend capture; notes differ by reason. */
    @Test
    void anOversizedRecordIsSkippedOnItsOwn() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, 0, 1_000, Optional.empty()));
        commit(store, Map.of("key-0001", new byte[2_000]));
        commit(store, Map.of("key-0002", new byte[2_000]));
        free.set(0);
        queue.sampleFreeSpace();
        commit(store, one(3));
        free.set(GIB);
        queue.sampleFreeSpace();
        commit(store, one(4));

        assertThat(queue.suspended()).isFalse();
        assertThat(queue.queuedRanges()).containsExactly(new long[]{4, 4});
        assertThat(gapNotes(queue.status(4))).containsExactly(
                List.of(1L, 2L, "record-too-large"), List.of(3L, 3L, "low-free-space"));
    }

    /** D3: encoding runs after a save point; a failure rolls the batch back to it, leaving no part, and is a gap. */
    @Test
    void anEncodingFailureRollsBackToTheSavePoint() throws Exception {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        java.util.concurrent.atomic.AtomicInteger passes = new java.util.concurrent.atomic.AtomicInteger();
        StateChangeRecordCodec.Writes failing = visitor -> {
            int pass = passes.incrementAndGet();
            visitor.accept("key-0001".getBytes(StandardCharsets.UTF_8), new byte[5_000_000]);
            // The size pass completes; the encoding pass fails after its first (4 MiB) part.
            if (pass == 2) {
                throw new IllegalStateException("encoding failed");
            }
        };
        try (WriteBatch batch = new WriteBatch()) {
            batch.put(new byte[]{1}, new byte[]{1});
            StateHistoryQueue.Ticket ticket = queue.stage(batch, 1, failing);

            assertThat(passes).hasValue(2);
            assertThat(ticket.captured()).isFalse();
            assertThat(ticket.note()).isEqualTo(new StateHistoryQueue.SkipNote(1, 1, "encoding-failed"));
            // The earlier write, the start and the note: no record part.
            assertThat(batch.count()).isEqualTo(3);
            assertThat(queue.queuedBytes()).isZero();
            assertThat(queue.status(0)).containsKey("lastError");
        }
    }

    /**
     * D3: the counter is charged at stage and uncharged when the commit's durable write fails; a commit whose write
     * landed before a later failure keeps its charge and its height.
     */
    @Test
    void aFailedDurableWriteUnchargesTheRecord() {
        OneShotFault fault = new OneShotFault();
        AppLedgerStore store = open(fault);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        commit(store, one(1));

        fault.arm(StateCommitFaultInjector.FaultPoint.BEFORE_DURABLE_WRITE);
        assertThatThrownBy(() -> commit(store, one(2))).hasMessageContaining("injected");
        assertThat(store.tipHeight()).isEqualTo(1);
        assertThat(queue.queuedBytes()).isEqualTo(RECORD_BYTES);
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 1});

        fault.arm(StateCommitFaultInjector.FaultPoint.AFTER_DURABLE_WRITE);
        assertThatThrownBy(() -> commit(store, one(2))).hasMessageContaining("injected");
        assertThat(store.tipHeight()).isEqualTo(2);
        assertThat(queue.queuedBytes()).isEqualTo(2 * RECORD_BYTES);
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 2});

        fault.arm(StateCommitFaultInjector.FaultPoint.AFTER_BACKEND_STAGE);
        assertThatThrownBy(() -> commit(store, one(3))).hasMessageContaining("injected");
        assertThat(queue.queuedBytes()).isEqualTo(2 * RECORD_BYTES);
        commit(store, one(3));
        assertThat(queue.queuedBytes()).isEqualTo(3 * RECORD_BYTES);
        assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 3});
    }

    /** T16: the largest key we try (the MPF backend sets no bound), a 1 MiB value and a record of several parts. */
    @Test
    void largeKeysValuesAndMultiPartRecordsRoundTrip() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        byte[] largeKey = new byte[64 * 1024];
        Arrays.fill(largeKey, (byte) 7);
        byte[] mebibyte = new byte[1 << 20];
        new java.util.Random(16).nextBytes(mebibyte);
        long height = 1;
        CandidateState candidate = candidate(store);
        candidate.put(largeKey, "large-key".getBytes(StandardCharsets.UTF_8));
        candidate.put("one-mebibyte".getBytes(StandardCharsets.UTF_8), mebibyte);
        for (int index = 0; index < 9; index++) {
            byte[] value = mebibyte.clone();
            value[0] = (byte) index;
            candidate.put(("part-spanning-" + index).getBytes(StandardCharsets.UTF_8), value);
        }
        commit(store, candidate);

        List<byte[]> parts = store.stateChangeRecordParts(height);
        assertThat(parts).hasSize(3);
        assertThat(parts.get(0)).hasSize(StateChangeRecordCodec.PART_BYTES);
        Map<String, byte[]> decoded = new LinkedHashMap<>();
        for (StateChangeRecordCodec.Entry entry : StateChangeRecordCodec.decode(parts)) {
            decoded.put(java.util.HexFormat.of().formatHex(entry.key()), entry.value());
        }
        assertThat(decoded).hasSize(11);
        assertThat(decoded.get(java.util.HexFormat.of().formatHex(largeKey)))
                .isEqualTo("large-key".getBytes(StandardCharsets.UTF_8));
        assertThat(decoded.get(java.util.HexFormat.of().formatHex(
                "one-mebibyte".getBytes(StandardCharsets.UTF_8)))).isEqualTo(mebibyte);
        long partBytes = parts.stream().mapToLong(part -> part.length).sum();
        assertThat(queue.queuedBytes()).isEqualTo(partBytes);
        for (StateChangeRecordCodec.Entry entry : StateChangeRecordCodec.decode(parts)) {
            assertThat(store.stateBackend().get(height, entry.key()).orElseThrow()).isEqualTo(entry.value());
        }
    }

    /** D1: the capture is MPF-only. */
    @Test
    void aJmtLedgerCannotCapture() {
        AppLedgerStore jmt = new AppLedgerStore(directory.resolve("jmt").toString(),
                LoggerFactory.getLogger("state-history-jmt"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.CLASSIC_JMT, new byte[32]));
        opened.add(jmt);
        assertThatThrownBy(() -> jmt.enableStateHistory(StateHistorySettings.DEFAULTS, "jmt"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("MPF");
        assertThatThrownBy(() -> enable(jmt, StateHistorySettings.DEFAULTS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("MPF");
    }

    /** Capture is turned on once per open ledger, on every path. */
    @Test
    void captureIsTurnedOnOnce() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        enable(store, StateHistorySettings.DEFAULTS);
        assertThatThrownBy(() -> enable(store, StateHistorySettings.DEFAULTS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already on");
        assertThatThrownBy(() -> store.enableStateHistory(StateHistorySettings.DEFAULTS, "again"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already on");
    }

    /**
     * D6: a height whose commit is staged and not yet settled is not judged, so a status read between the batch write
     * and the memory update shows no gap. A commit that did not land is judged once it settles.
     */
    @Test
    void anUnsettledCommitIsNotAGap() throws Exception {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        commit(store, one(1));
        StateChangeRecordCodec.Writes writes = visitor -> visitor.accept(
                "key-0002".getBytes(StandardCharsets.UTF_8), new byte[VALUE_BYTES]);
        try (WriteBatch batch = new WriteBatch()) {
            StateHistoryQueue.Ticket ticket = queue.stage(batch, 2, writes);
            assertThat(queue.gaps(2)).isEmpty();
            assertThat(queue.status(2)).containsEntry("state", "OK").containsEntry("gapCount", 0);
            queue.durable(ticket);
            assertThat(queue.queuedRanges()).containsExactly(new long[]{1, 2});
            assertThat(queue.gaps(2)).isEmpty();
        }
        try (WriteBatch batch = new WriteBatch()) {
            StateHistoryQueue.Ticket ticket = queue.stage(batch, 3, writes);
            assertThat(queue.gaps(3)).isEmpty();
            queue.commitFailed(ticket); // the batch was never written
            assertThat(queue.gaps(3)).containsExactly(new long[]{3, 3});
        }
    }

    /** D3: an internal failure while staging still writes the start and a skip note with reason internal. */
    @Test
    void anInternalStageFailureLeavesTheStartAndAnInternalNote() throws Exception {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, StateHistorySettings.DEFAULTS);
        StateChangeRecordCodec.Writes failing = visitor -> {
            throw new IllegalStateException("write set unreadable");
        };
        try (WriteBatch batch = new WriteBatch()) {
            batch.put(new byte[]{1}, new byte[]{1});
            StateHistoryQueue.Ticket ticket = queue.stage(batch, 1, failing);

            assertThat(ticket.captured()).isFalse();
            assertThat(ticket.note()).isEqualTo(new StateHistoryQueue.SkipNote(1, 1, "internal"));
            // The earlier write, the start and the note.
            assertThat(batch.count()).isEqualTo(3);
            assertThat(queue.status(0).get("lastError").toString()).contains("write set unreadable");
            queue.durable(ticket);
            assertThat(queue.start()).hasValue(1);
        }
    }

    /** D6: the skip notes of a range start from the newest note at or below its first height. */
    @Test
    void skipNotesStartFromTheNoteReachingIntoTheRange() throws Exception {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, 0, RECORD_BYTES, Optional.empty()));
        commit(store, large(1)); // note [1, 2]
        commit(store, large(2));
        commit(store, one(3));   // captured
        commit(store, large(4)); // note [4, 6]
        commit(store, large(5));
        commit(store, large(6));
        commit(store, one(7));   // captured

        assertThat(queue.skipNotes(5, 5)).containsExactly(new StateHistoryQueue.SkipNote(4, 6, "record-too-large"));
        assertThat(queue.skipNotes(3, 3)).isEmpty();
        assertThat(queue.skipNotes(2, 4)).containsExactly(new StateHistoryQueue.SkipNote(1, 2, "record-too-large"),
                new StateHistoryQueue.SkipNote(4, 6, "record-too-large"));
        assertThat(queue.skipNotes(7, 7)).isEmpty();
    }

    /** D6: the status lists the oldest 100 gap ranges and says when there are more. */
    @Test
    void theStatusSaysWhenTheGapListIsTruncated() {
        AppLedgerStore store = open(StateCommitFaultInjector.NONE);
        StateHistoryQueue queue = enable(store, new StateHistorySettings(GIB, 0, RECORD_BYTES, Optional.empty()));
        int ranges = StateHistoryQueue.STATUS_MAX_GAPS + 1;
        for (int i = 0; i < ranges; i++) {
            commit(store, large(2 * i + 1));
            commit(store, one(2 * i + 2));
        }
        long tip = store.tipHeight();
        Map<String, Object> status = queue.status(tip);
        assertThat(status).containsEntry("gapCount", ranges).containsEntry("gapHeights", (long) ranges)
                .containsEntry("gapsTruncated", true);
        assertThat((List<?>) status.get("gaps")).hasSize(StateHistoryQueue.STATUS_MAX_GAPS);
        assertThat(queue.status(tip - 2)).doesNotContainKey("gapsTruncated");
    }

    private AppLedgerStore open(StateCommitFaultInjector faults) {
        return openAt(directory.resolve("ledger"), faults);
    }

    private AppLedgerStore openAt(Path path, StateCommitFaultInjector faults) {
        AppLedgerStore store = new AppLedgerStore(path.toString(), LoggerFactory.getLogger("state-history"),
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, new byte[32]), faults);
        opened.add(store);
        return store;
    }

    private StateHistoryQueue enable(AppLedgerStore store, StateHistorySettings settings) {
        return store.enableStateHistoryForTesting(settings, free::get, clock::get);
    }

    @SuppressWarnings("unchecked")
    static List<List<Object>> gapNotes(Map<String, Object> status) {
        List<List<Object>> notes = new ArrayList<>();
        for (Map<String, Object> gap : (List<Map<String, Object>>) status.get("gaps")) {
            for (Map<String, Object> note : (List<Map<String, Object>>) gap.get("skipNotes")) {
                List<Object> row = List.of(note.get("from"), note.get("to"), note.get("reason"));
                if (!notes.contains(row)) {
                    notes.add(row);
                }
            }
        }
        return notes;
    }

    /** A write record above {@link #RECORD_BYTES}. */
    private static Map<String, byte[]> large(int height) {
        return Map.of(String.format("large-%04d", height), new byte[2 * VALUE_BYTES]);
    }

    private static Map<String, byte[]> one(int height) {
        return Map.of(String.format("key-%04d", height), new byte[VALUE_BYTES]);
    }

    static CandidateState candidate(AppLedgerStore store) {
        long base = store.tipHeight();
        byte[] root = store.stateRoot();
        return store.stateBackend().beginCandidate(base, root != null ? root : new byte[32], base + 1);
    }

    private static void commit(AppLedgerStore store, Map<String, byte[]> writes) {
        CandidateState candidate = candidate(store);
        writes.forEach((key, value) -> {
            if (value == null) {
                candidate.delete(key.getBytes(StandardCharsets.UTF_8));
            } else {
                candidate.put(key.getBytes(StandardCharsets.UTF_8), value);
            }
        });
        commit(store, candidate);
    }

    static void commit(AppLedgerStore store, CandidateState candidate) {
        long height = candidate.targetHeight();
        try (StagedStateCommit prepared = (StagedStateCommit) candidate.prepare();
             WriteBatch batch = new WriteBatch()) {
            byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : store.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "state-history", height, previous, 0,
                    new byte[0], 1_700_000_000_000L + height, AppBlockCodec.messagesRoot(List.of()),
                    prepared.stateRoot(), List.of(), new byte[32], FinalityCert.empty());
            store.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        }
    }

    private static byte[] u64(long value) {
        return java.nio.ByteBuffer.allocate(8).putLong(value).array();
    }

    private static final class OneShotFault implements StateCommitFaultInjector {
        private volatile FaultPoint armed;

        void arm(FaultPoint point) {
            armed = point;
        }

        @Override
        public void at(FaultPoint point) {
            if (point == armed) {
                armed = null;
                throw new IllegalStateException("injected fault at " + point);
            }
        }
    }
}
