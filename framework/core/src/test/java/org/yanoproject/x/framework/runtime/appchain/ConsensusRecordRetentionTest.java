package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Per-height consensus records are kept for the open height and the two newest committed heights only. */
class ConsensusRecordRetentionTest {
    private static final String SIGNER = "aa".repeat(32);
    private static final Map<String, byte[]> UNRELATED = Map.of(
            "consensus_current_height", longBytes(99),
            "consensus_current_view", longBytes(3),
            "consensus_current_justification", bytes("new-view"),
            "vote_lock_012", bytes("leading zero is not a form the engine writes"),
            "vote_lock_5x", bytes("not a height"),
            "consensus_timeout_note", bytes("no height"),
            "consensus_prepared_value_", bytes("no height"),
            "sender_seq_note", bytes("unrelated"));

    @Test
    void keyFormsMatchTheEngineAndParseOnlyWhatTheyWrite() {
        assertThat(new String(ConsensusRecordKeys.voteLock(12), StandardCharsets.UTF_8)).isEqualTo("vote_lock_12");
        assertThat(new String(ConsensusRecordKeys.voteLockView(12), StandardCharsets.UTF_8))
                .isEqualTo("vote_lock_view_12");
        assertThat(new String(ConsensusRecordKeys.voteLockEnvelope(12), StandardCharsets.UTF_8))
                .isEqualTo("vote_lock_env_12");
        assertThat(ConsensusRecordKeys.highestPrepared(12)).isEqualTo("consensus_highest_prepared_12");
        assertThat(ConsensusRecordKeys.preparedValue(12)).isEqualTo("consensus_prepared_value_12");
        assertThat(ConsensusRecordKeys.commitVote(12, 3)).isEqualTo("consensus_commit_vote_12_3");
        assertThat(ConsensusRecordKeys.timeout(12, 3, SIGNER)).isEqualTo("consensus_timeout_12_3_" + SIGNER);

        ConsensusRecordKeys.Family lock = family(ConsensusRecordKeys.VOTE_LOCK);
        ConsensusRecordKeys.Family timeout = family(ConsensusRecordKeys.TIMEOUT);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_120"))).isEqualTo(120);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_012"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_0"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_5x"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_5_1"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(lock, bytes("vote_lock_"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(timeout, bytes(ConsensusRecordKeys.timeout(7, 2, SIGNER))))
                .isEqualTo(7);
        assertThat(ConsensusRecordKeys.height(timeout, bytes("consensus_timeout_7"))).isEqualTo(-1);
        assertThat(ConsensusRecordKeys.height(timeout, bytes("consensus_timeout_9999999999999999999_1")))
                .isEqualTo(-1);

        // The vote-lock scan range holds "vote_lock_<digit>..." only: never the envelope or view families.
        assertThat(Arrays.compare(bytes("vote_lock_env_1"), lock.upper())).isPositive();
        assertThat(Arrays.compare(bytes("vote_lock_view_1"), lock.upper())).isPositive();
        assertThat(Arrays.compare(bytes("vote_lock_9999"), lock.upper())).isNegative();
        // "<family><h>_" never prefixes a key of another height: "1_" vs "12_", "10_".
        assertThat(startsWith(bytes(ConsensusRecordKeys.commitVote(12, 0)),
                ConsensusRecordKeys.suffixedPrefixes(1).getFirst())).isFalse();
        assertThat(startsWith(bytes(ConsensusRecordKeys.commitVote(1, 12)),
                ConsensusRecordKeys.suffixedPrefixes(1).getFirst())).isTrue();
    }

    @Test
    void commitRemovesTheRecordsOfTheHeightTwoBelowAndKeepsTheOpenHeightAcrossRestart(@TempDir Path directory) {
        Path path = directory.resolve("ledger");
        try (AppLedgerStore ledger = ledger(path)) {
            writeUnrelated(ledger);
            for (long height = 1; height <= 12; height++) {
                writeRecords(ledger, height); // voted while open
                commit(ledger, height);
                for (long earlier = 1; earlier <= height; earlier++) {
                    assertRecords(ledger, earlier, earlier > height - ConsensusRecordKeys.RETAINED_HEIGHTS);
                }
            }
            writeRecords(ledger, 13); // voted at the open height, then the node stops
            assertRecords(ledger, 13, true);
            assertThat(ledger.metaBytes("consensus_prepared_value_1")).isNull();
            assertThat(ledger.metaBytes("vote_lock_env_1")).isNull();
            assertThat(ledger.metaBytes("consensus_prepared_value_12")).isNotNull();
            assertThat(ledger.metaBytes("vote_lock_env_12")).isNotNull();
        }
        try (AppLedgerStore reopened = ledger(path)) {
            assertThat(reopened.tipHeight()).isEqualTo(12);
            for (long height = 1; height <= 13; height++) {
                assertRecords(reopened, height, height >= 11);
            }
            // The vote-lock rule after restart still sees the lock of the open height.
            assertThat(reopened.prepareVoteLock(13)).hasValueSatisfying(lock -> {
                assertThat(lock.view()).isEqualTo(13);
                assertThat(lock.blockHash()).isEqualTo(repeated(13, 32));
            });
            assertThat(reopened.voteLockEnvelope(13)).isPresent();
            // The next commit removes height 11 only.
            commit(reopened, 13);
            assertRecords(reopened, 11, false);
            assertRecords(reopened, 12, true);
            assertRecords(reopened, 13, true);
            assertUnrelated(reopened);
        }
    }

    @Test
    void sweepRemovesLegacyRecordsBelowTheWindowInBoundedSteps(@TempDir Path directory) {
        Path path = directory.resolve("ledger");
        long tip = 130;
        try (AppLedgerStore ledger = ledger(path)) {
            for (long height = 1; height <= tip; height++) {
                commit(ledger, height);
            }
            // A ledger written by a build that kept every height's records, including the open height.
            writeUnrelated(ledger);
            for (long height = 1; height <= tip + 1; height++) {
                writeRecords(ledger, height);
            }
            int steps = 0;
            while (ledger.sweepConsensusRecords(7, 100_000)) {
                steps++;
            }
            assertThat(steps).isGreaterThan(10);
            for (long height = 1; height <= tip + 1; height++) {
                assertRecords(ledger, height, height > tip - ConsensusRecordKeys.RETAINED_HEIGHTS);
            }
            assertUnrelated(ledger);
            assertThat(ledger.metaBytes("consensus_prepared_value_1")).isNull();
            assertThat(ledger.metaBytes("vote_lock_env_1")).isNull();
            assertThat(ledger.metaBytes("consensus_prepared_value_100")).isNull();
            assertThat(ledger.metaBytes("vote_lock_env_128")).isNull();
            assertThat(ledger.metaBytes("vote_lock_env_129")).isNotNull();
            assertThat(ledger.sweepConsensusRecords(7, 100_000)).isFalse();
        }
        try (AppLedgerStore reopened = ledger(path)) {
            // A new start sweeps once more and finds nothing below the window.
            while (reopened.sweepConsensusRecords(1_000, 100_000)) {
                // keep stepping
            }
            for (long height = tip - 1; height <= tip + 1; height++) {
                assertRecords(reopened, height, true);
            }
            assertThat(reopened.prepareVoteLock(tip + 1)).isPresent();
            assertUnrelated(reopened);
        }
    }

    @Test
    void sweepLeavesEveryRecordOfAShortLedger(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory.resolve("ledger"))) {
            writeRecords(ledger, 1);
            while (ledger.sweepConsensusRecords(10, 100_000)) {
                // keep stepping
            }
            assertRecords(ledger, 1, true); // tip 0: height 1 is open
            commit(ledger, 1);
            commit(ledger, 2);
            writeRecords(ledger, 2);
            writeRecords(ledger, 3);
            assertThat(ledger.tipHeight()).isEqualTo(2);
        }
        // A fresh store starts a new sweep pass; the first pass above already exhausted every family.
        try (AppLedgerStore ledger = ledger(directory.resolve("ledger"))) {
            while (ledger.sweepConsensusRecords(10, 100_000)) {
                // keep stepping
            }
            for (long height = 1; height <= 3; height++) {
                assertRecords(ledger, height, true);
            }
        }
    }

    /**
     * ADR-070 D10: the engine removes a compact vote lock's full bytes outside the commit batch, so a crash can leave
     * them alone at a committed height; the sweep removes them there and keeps the open height's.
     */
    @Test
    void sweepRemovesAStrayLockedValueAndKeepsTheOpenHeights(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory.resolve("ledger"))) {
            for (long height = 1; height <= 6; height++) {
                commit(ledger, height);
            }
            ledger.metaPutBytesSync("consensus_locked_value_3", repeated(0x4c, 1_024));
            ledger.metaPutBytesSync("consensus_locked_value_7", repeated(0x4c, 1_024)); // the open height
            while (ledger.sweepConsensusRecords(1_000, 1_000)) {
                // drain
            }
            assertThat(ledger.metaBytes("consensus_locked_value_3")).isNull();
            assertThat(ledger.metaBytes("consensus_locked_value_7")).isNotNull();
        }
    }

    @Test
    void sweepStepsAreBoundedByKeysVisitedAsWellAsByHeights(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory.resolve("ledger"))) {
            for (long height = 1; height <= 5; height++) {
                commit(ledger, height);
            }
            // One old height that went through many views, and the open height doing the same.
            for (int view = 1; view <= 60; view++) {
                ledger.metaPutBytesSync("consensus_timeout_2_" + view + "_" + SIGNER, repeated(0x54, 120));
                ledger.metaPutBytesSync("consensus_timeout_6_" + view + "_" + SIGNER, repeated(0x54, 120));
            }
            int steps = 0;
            while (ledger.sweepConsensusRecords(1_000, 5)) {
                steps++;
            }
            assertThat(steps).isGreaterThanOrEqualTo(12); // 60 open-height keys, 5 per step
            assertThat(ledger.metaEntries("consensus_timeout_2_", 100)).isEmpty();
            assertThat(ledger.metaEntries("consensus_timeout_6_", 100)).hasSize(60);
        }
    }

    @Test
    void recordRemovalIsAtomicWithTheCommitAcrossACrash(@TempDir Path directory) {
        for (StateCommitFaultInjector.FaultPoint point : List.of(
                StateCommitFaultInjector.FaultPoint.BEFORE_DURABLE_WRITE,
                StateCommitFaultInjector.FaultPoint.AFTER_DURABLE_WRITE)) {
            Path path = directory.resolve(point.name().toLowerCase(java.util.Locale.ROOT));
            ArmedFault fault = new ArmedFault(point);
            try (AppLedgerStore ledger = new AppLedgerStore(path.toString(),
                    LoggerFactory.getLogger("consensus-record-fault"), TestStateCommitments.MPF, fault)) {
                writeRecords(ledger, 1);
                commit(ledger, 1);
                commit(ledger, 2);
                assertRecords(ledger, 1, true);
                fault.armed = true;
                assertThatThrownBy(() -> commit(ledger, 3)).hasMessageContaining(point.name());
            }
            try (AppLedgerStore reopened = ledger(path)) {
                boolean committed = point == StateCommitFaultInjector.FaultPoint.AFTER_DURABLE_WRITE;
                assertThat(reopened.tipHeight()).isEqualTo(committed ? 3 : 2);
                assertThat(reopened.metaBytes("consensus_prepared_value_1") == null).isEqualTo(committed);
                assertThat(reopened.metaBytes("vote_lock_env_1") == null).isEqualTo(committed);
                assertRecords(reopened, 1, !committed);
            }
        }
    }

    private static final class ArmedFault implements StateCommitFaultInjector {
        private final FaultPoint point;
        private volatile boolean armed;

        private ArmedFault(FaultPoint point) {
            this.point = point;
        }

        @Override
        public void at(FaultPoint reached) {
            if (armed && reached == point) {
                armed = false;
                throw new IllegalStateException("injected crash at " + reached.name());
            }
        }
    }

    // ------------------------------------------------------------------

    /**
     * The records the engine writes for one height: lock, envelope, prepared QC and value, votes, timeouts, and the
     * ADR-068 timeout high-water mark and the ADR-070 compact locked value.
     */
    private static void writeRecords(AppLedgerStore ledger, long height) {
        ledger.putVoteLock(height, height, repeated((int) height, 32));
        ledger.putVoteLockEnvelope(height, repeated(0x45, 4_096));
        // The engine's key forms, written out by hand so the oracle does not depend on ConsensusRecordKeys.
        ledger.metaPutBytesSync("consensus_highest_prepared_" + height, repeated(0x51, 200));
        ledger.metaPutBytesSync("consensus_prepared_value_" + height, repeated(0x56, 64 * 1024));
        ledger.metaPutBytesSync("consensus_commit_vote_" + height + "_0", repeated(0x43, 32));
        ledger.metaPutBytesSync("consensus_commit_vote_" + height + "_1", repeated(0x43, 32));
        ledger.metaPutBytesSync("consensus_timeout_" + height + "_1_" + SIGNER, repeated(0x54, 120));
        ledger.metaPutBytesSync("consensus_timeout_" + height + "_12_" + SIGNER, repeated(0x54, 120));
        ledger.metaPutBytesSync("consensus_timeout_" + height + "_high_" + SIGNER, longBytes(12));
        ledger.metaPutBytesSync("consensus_locked_value_" + height, repeated(0x4c, 16 * 1024));
    }

    /** Every key {@link #writeRecords} leaves for one height, spelled out independently of the code under test. */
    private static List<String> literalKeys(long height) {
        return List.of("vote_lock_" + height, "vote_lock_view_" + height, "vote_lock_env_" + height,
                "consensus_highest_prepared_" + height, "consensus_prepared_value_" + height,
                "consensus_commit_vote_" + height + "_0", "consensus_commit_vote_" + height + "_1",
                "consensus_timeout_" + height + "_1_" + SIGNER, "consensus_timeout_" + height + "_12_" + SIGNER,
                "consensus_timeout_" + height + "_high_" + SIGNER, "consensus_locked_value_" + height);
    }

    private static void assertRecords(AppLedgerStore ledger, long height, boolean present) {
        for (String key : literalKeys(height)) {
            assertThat(ledger.metaBytes(key) != null).as("%s present", key).isEqualTo(present);
        }
        List<String> exact = ConsensusRecordKeys.exactKeys(height).stream()
                .map(key -> new String(key, StandardCharsets.UTF_8)).toList();
        for (String key : exact) {
            assertThat(ledger.metaBytes(key) != null).as("%s present", key).isEqualTo(present);
        }
        for (byte[] prefix : ConsensusRecordKeys.suffixedPrefixes(height)) {
            String text = new String(prefix, StandardCharsets.UTF_8);
            long written = literalKeys(height).stream().filter(key -> key.startsWith(text)).count();
            assertThat(ledger.metaEntries(text, 10)).as("%s* entries", text).hasSize(present ? (int) written : 0);
        }
    }

    private static void writeUnrelated(AppLedgerStore ledger) {
        UNRELATED.forEach(ledger::metaPutBytesSync);
    }

    private static void assertUnrelated(AppLedgerStore ledger) {
        UNRELATED.forEach((key, value) -> assertThat(ledger.metaBytes(key)).as(key).isEqualTo(value));
    }

    private static void commit(AppLedgerStore ledger, long height) {
        byte[] baseRoot = ledger.stateRoot() != null ? ledger.stateRoot() : new byte[32];
        CandidateState candidate = ledger.stateBackend().beginCandidate(height - 1, baseRoot, height);
        StagedStateCommit prepared = null;
        try {
            new StateCommitmentGuard(TestStateCommitments.MPF).apply(height, candidate);
            candidate.put(bytes("key-" + height), bytes("value-" + height));
            prepared = (StagedStateCommit) candidate.prepare();
            List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages = List.of();
            byte[] previousHash = height == 1 ? AppBlock.GENESIS_PREV_HASH : ledger.tipHash();
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "consensus-records", height,
                    previousHash, height, repeated((int) height, 32), 1_700_000_000_000L + height,
                    AppBlockCodec.messagesRoot(messages), prepared.stateRoot(), messages, new byte[32],
                    FinalityCert.empty());
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
            }
        } finally {
            if (prepared != null) {
                prepared.close();
            } else {
                candidate.discard();
            }
        }
    }

    private static AppLedgerStore ledger(Path path) {
        return new AppLedgerStore(path.toString(), LoggerFactory.getLogger("consensus-record-test"),
                TestStateCommitments.MPF);
    }

    private static ConsensusRecordKeys.Family family(String prefix) {
        return ConsensusRecordKeys.SWEEP_FAMILIES.stream()
                .filter(family -> family.prefix().equals(prefix)).findFirst().orElseThrow();
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        return value.length >= prefix.length && Arrays.equals(value, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] longBytes(long value) {
        return java.nio.ByteBuffer.allocate(Long.BYTES).putLong(value).array();
    }

    private static byte[] repeated(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
