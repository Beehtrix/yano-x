package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.*;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.MessageRef;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcome;
import org.yanoproject.x.framework.api.appchain.effects.EffectProof;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofLookup;
import org.yanoproject.x.framework.api.appchain.effects.EffectRecord;
import org.yanoproject.x.framework.api.appchain.effects.FxKeys;
import org.yanoproject.x.framework.api.appchain.effects.ListCommitment;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.observation.ObservationAnchorType;
import org.yanoproject.x.framework.api.appchain.observation.ObservationKeys;
import org.yanoproject.x.framework.api.appchain.observation.ObservationResult;
import org.yanoproject.x.framework.api.appchain.observation.ObservationRound;
import org.yanoproject.x.framework.api.appchain.observation.ObservationSubscription;
import org.yanoproject.x.framework.api.appchain.observation.ObservationSubscriptionStatus;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Durable app-chain ledger: hash-linked blocks, tip metadata, per-height vote
 * locks, an included-message index, and the authenticated-state backend — all in one
 * RocksDB instance so a finalized block commits in a single atomic WriteBatch
 * (block + tip + message index + backend nodes + state root). The ledger is
 * append-only after APP_FINAL: there is no rollback path by construction
 * (ADR app-layer/005, risk table).
 *
 * <p>Public for the optional Cardano module within this framework release.
 * This is an implementation collaboration surface, not the Yano Host API
 * or a plugin extension contract.</p>
 */
public final class AppLedgerStore implements AutoCloseable {
    private static final byte[] CF_BLOCKS = "app_blocks".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_META = "app_meta".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_MSGS = "app_msgs".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_MPF_NODES = "mpf_nodes".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_QUERY_INDEX = "app_query_index".getBytes(StandardCharsets.UTF_8);
    /** Effect outbox (ADR app-layer/010 F3): consensus-derived, atomic with the block, NOT in the root. */
    private static final byte[] CF_FX_RECORDS = "app_fx_records".getBytes(StandardCharsets.UTF_8);
    /** Effect runtime tier (ADR-010 F3): node-local execution progress — never replicated, disposable. */
    private static final byte[] CF_FX_RUNTIME = "app_fx_runtime".getBytes(StandardCharsets.UTF_8);
    /** Replicated observation scheduler records, rebuilt by finalized-block replay. */
    private static final byte[] CF_OBSERVATIONS =
            "app_observations_v1".getBytes(StandardCharsets.UTF_8);
    /** Node-local observation reports/certificates and acquisition progress. */
    private static final byte[] CF_OBSERVATION_RUNTIME =
            "app_observation_runtime_v1".getBytes(StandardCharsets.UTF_8);
    /** Durable ADR-028 epoch-observation generation/outbox state (node local). */
    private static final byte[] CF_EPOCH_OBSERVATIONS =
            "app_epoch_observations_v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_SNAPSHOT_NODES =
            "app_snapshot_nodes_v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_SNAPSHOT_ROOTS =
            "app_snapshot_roots_v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_SNAPSHOT_BUILDS =
            "app_snapshot_builds_v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CF_SNAPSHOT_LIFECYCLE =
            "app_snapshot_lifecycle_v1".getBytes(StandardCharsets.UTF_8);
    /**
     * Outcome records and their lookup index (ADR-059 addition 15): consensus-derived, committed atomically with the
     * block, rebuildable by replay, never in any root.
     */
    private static final byte[] CF_OUTCOMES = "app_outcomes".getBytes(StandardCharsets.UTF_8);
    /**
     * The E2 dedupe set (ADR-071 D5): the finalized envelope ids a block may not carry again, retained by block time,
     * committed atomically with each block and carried by snapshots. Never in any root.
     */
    private static final byte[] CF_ENVELOPE_DEDUPE = "app_envelope_dedupe_v1".getBytes(StandardCharsets.UTF_8);
    /**
     * ADR-076 D3: the state history queue, each committed block's write record under
     * {@code u64be(height) ‖ u32be(part)}, written in the block's batch while capture is on.
     */
    private static final byte[] CF_STATE_CHANGES = "app_state_changes".getBytes(StandardCharsets.UTF_8);
    /** Dedupe-set key tag: {@code 0x00 ‖ messageId} → {@code u64be(expiresAt)}, one per retained id. */
    private static final byte DEDUPE_ID = 0;
    /** Dedupe-set key tag: {@code 0x01 ‖ u64be(expiresAt) ‖ messageId} → empty, the expiry order of non-durable ids. */
    private static final byte DEDUPE_EXPIRY = 1;
    /** CCL's temporary MPF GC mark sets: {@code __vds_gc_marks_<digits>}, and 0.8.0-pre6's {@code marks_<nanoTime>}. */
    private static final List<String> CF_MPF_GC_MARKS_PREFIXES = List.of("__vds_gc_marks_", "marks_");
    /** Our own temporary mark set ({@link MpfReachableMarks}), left by an interrupted prune: matched exactly. */
    private static final Pattern MPF_PRUNE_MARKS =
            Pattern.compile(Pattern.quote(MpfReachableMarks.CF_PREFIX) + "[0-9]+");
    private static final int STANDARD_COLUMN_FAMILY_COUNT = 23;
    /**
     * Total write-ahead-log size above which RocksDB flushes the column families that hold the oldest log. The
     * column families share one log, and a log file is kept until every family with data in it has flushed, so a
     * rarely written family would otherwise keep gigabytes of logs alive (RocksDB's default limit is four times the
     * total memtable size).
     */
    static final long MAX_TOTAL_WAL_BYTES = 512L * 1024 * 1024;

    private static final byte[] KEY_TIP_HEIGHT = "tip_height".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEY_TIP_HASH = "tip_hash".getBytes(StandardCharsets.UTF_8);
    /** The committed tip block's timestamp (ADR-059 addition 16), written with the tip, backfilled on open. */
    private static final byte[] KEY_TIP_TIMESTAMP = "tip_timestamp".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEY_STATE_ROOT = "state_root".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEY_STATE_PROFILE =
            "state_commitment_profile".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEY_STATE_FINGERPRINT =
            "state_commitment_fingerprint".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEY_STATE_GENESIS_ID =
            "state_commitment_genesis_id".getBytes(StandardCharsets.UTF_8);
    /** The ledger format this build writes and reads ({@link #LEDGER_FORMAT}), stamped when the store is created. */
    static final byte[] KEY_LEDGER_FORMAT = "ledger_format".getBytes(StandardCharsets.UTF_8);
    /**
     * The one ledger format id of this build: changed when the stored formats change (ADR-071 §7). There is no
     * upgrade path: a store with another id, or none, was written before the current formats and is refused at open.
     */
    static final byte[] LEDGER_FORMAT = "yano-x-app-ledger/adr-071".getBytes(StandardCharsets.US_ASCII);
    private static final String KEY_MPF_PROOF_PRUNE_WATERMARK =
            "mpf_proof_prune_watermark";
    private static final String KEY_MPF_PROOF_GC_COMPLETED_WATERMARK =
            "mpf_proof_gc_completed_watermark";
    /** When the last completed proof-pruning pass ended: epoch milliseconds, node-local (a restart schedules from it). */
    private static final String KEY_MPF_PROOF_GC_COMPLETED_AT = "mpf_proof_gc_completed_at_ms";
    /**
     * The anchored heights below the prune watermark whose trie versions are retained (ADR-071 D9, I14): ascending
     * {@code u64be} heights, concatenated.
     */
    private static final String KEY_MPF_PROOF_PINNED_HEIGHTS = "mpf_proof_pinned_heights";

    private final RocksDB db;
    private final DBOptions dbOptions;
    private final List<ColumnFamilyHandle> cfHandles = new ArrayList<>();
    private final ColumnFamilyHandle blocksCf;
    private final ColumnFamilyHandle metaCf;
    /** In-memory copy of the durable {@link #KEY_MPF_PROOF_PRUNE_WATERMARK}; see {@link #mpfProofPruneWatermark()}. */
    private volatile long mpfProofPruneWatermark;
    /** In-memory copy of the durable {@link #KEY_MPF_PROOF_PINNED_HEIGHTS}, ascending. */
    private volatile long[] mpfProofPinnedHeights;
    private final ColumnFamilyHandle msgsCf;
    private final ColumnFamilyHandle queryIndexCf;
    private final ColumnFamilyHandle fxRecordsCf;
    private final ColumnFamilyHandle fxRuntimeCf;
    private final ColumnFamilyHandle observationsCf;
    private final ColumnFamilyHandle observationRuntimeCf;
    private final ColumnFamilyHandle epochObservationsCf;
    private final ColumnFamilyHandle snapshotNodesCf;
    private final ColumnFamilyHandle snapshotRootsCf;
    private final ColumnFamilyHandle snapshotBuildsCf;
    private final ColumnFamilyHandle snapshotLifecycleCf;
    private final ColumnFamilyHandle outcomesCf;
    private final ColumnFamilyHandle envelopeDedupeCf;
    private final ColumnFamilyHandle stateChangesCf;
    /** ADR-076 D3: the state history queue while capture is on for this ledger; {@code null} otherwise. */
    private volatile StateHistoryQueue stateHistory;
    private volatile StateHistorySealer stateHistorySealer;
    private volatile StateHistoryFolder stateHistoryFolder;
    private volatile StateHistoryUploader stateHistoryUploader;
    private final String path;
    private final RocksDbNodeStore mpfNodeStore;
    private final SharedRocksDbJmtStore jmtStore;
    private final StateCommitmentIdentity stateCommitmentIdentity;
    private final AuthenticatedStateBackend stateBackend;
    /** The node's parallel-execution pool (ADR-067 D11), as selected by {@link #useParallelExecution}. */
    private volatile ParallelExecution parallelExecution = ParallelExecution.SERIAL;
    private final StateCommitFaultInjector stateCommitFaults;
    private final Logger log;
    /** The last committed height whose block root was resolved; see {@link #committedStateRoot(long)}. */
    private volatile CommittedRoot lastCommittedRoot;

    AppLedgerStore(String path, Logger log) {
        this(path, log, StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, new byte[32]));
    }

    AppLedgerStore(String path, Logger log, StateCommitmentIdentity identity) {
        this(path, log, identity, StateCommitFaultInjector.NONE);
    }

    AppLedgerStore(String path, Logger log, StateCommitmentIdentity identity,
                   StateCommitFaultInjector stateCommitFaults) {
        this.log = Objects.requireNonNull(log, "log");
        this.path = Objects.requireNonNull(path, "path");
        this.stateCommitmentIdentity = Objects.requireNonNull(identity, "identity");
        this.stateCommitFaults = Objects.requireNonNull(stateCommitFaults, "stateCommitFaults");
        String profileId = stateCommitmentIdentity.profile().id();
        if (!StateCommitmentProfiles.MPF.id().equals(profileId)
                && !StateCommitmentProfiles.CLASSIC_JMT.id().equals(profileId)) {
            throw new IllegalArgumentException(
                    "Runtime state commitment profile is not released: " + profileId);
        }
        RocksDB.loadLibrary();
        new File(path).mkdirs();
        DBOptions openedOptions = new DBOptions()
                .setCreateIfMissing(true)
                .setCreateMissingColumnFamilies(true)
                .setMaxTotalWalSize(MAX_TOTAL_WAL_BYTES);
        RocksDB openedDb;
        try (ColumnFamilyOptions defaultCfOptions = new ColumnFamilyOptions();
             ColumnFamilyOptions mpfCfOptions = new ColumnFamilyOptions()
                     .useFixedLengthPrefixExtractor(1);
             ColumnFamilyOptions stateChangesCfOptions = stateChangesOptions();
             ColumnFamilyOptions blockDataCfOptions = blockDataOptions()) {
            List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(List.of(
                    new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_BLOCKS, blockDataCfOptions),
                    new ColumnFamilyDescriptor(CF_META, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_MSGS, blockDataCfOptions),
                    new ColumnFamilyDescriptor(CF_MPF_NODES, mpfCfOptions),
                    new ColumnFamilyDescriptor(CF_QUERY_INDEX, blockDataCfOptions),
                    new ColumnFamilyDescriptor(CF_FX_RECORDS, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_FX_RUNTIME, defaultCfOptions),
                    new ColumnFamilyDescriptor(SharedRocksDbJmtStore.CF_NODES, defaultCfOptions),
                    new ColumnFamilyDescriptor(SharedRocksDbJmtStore.CF_VALUES, defaultCfOptions),
                    new ColumnFamilyDescriptor(SharedRocksDbJmtStore.CF_ROOTS, defaultCfOptions),
                    new ColumnFamilyDescriptor(SharedRocksDbJmtStore.CF_STALE, defaultCfOptions),
                    new ColumnFamilyDescriptor(SharedRocksDbJmtStore.CF_METADATA, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_EPOCH_OBSERVATIONS, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_SNAPSHOT_NODES, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_SNAPSHOT_ROOTS, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_SNAPSHOT_BUILDS, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_SNAPSHOT_LIFECYCLE, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_OBSERVATIONS, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_OBSERVATION_RUNTIME, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_OUTCOMES, blockDataCfOptions),
                    new ColumnFamilyDescriptor(CF_ENVELOPE_DEDUPE, defaultCfOptions),
                    new ColumnFamilyDescriptor(CF_STATE_CHANGES, stateChangesCfOptions)));
            for (byte[] staleMarks : staleMpfGcColumnFamilies(path)) {
                descriptors.add(new ColumnFamilyDescriptor(staleMarks, defaultCfOptions));
            }
            try {
                openedDb = RocksDB.open(openedOptions, path, descriptors, cfHandles);
            } catch (RocksDBException failure) {
                closeHandlesAfterFailedOpen(failure, cfHandles, openedOptions);
                throw new RuntimeException("Failed to open app ledger at " + path, failure);
            }
        }
        this.dbOptions = openedOptions;
        this.db = openedDb;
        try {
            this.blocksCf = cfHandles.get(1);
            this.metaCf = cfHandles.get(2);
            this.msgsCf = cfHandles.get(3);
            this.mpfNodeStore = new RocksDbNodeStore(db, cfHandles.get(4));
            this.queryIndexCf = cfHandles.get(5);
            this.fxRecordsCf = cfHandles.get(6);
            this.fxRuntimeCf = cfHandles.get(7);
            this.jmtStore = new SharedRocksDbJmtStore(db,
                    cfHandles.get(8), cfHandles.get(9), cfHandles.get(10),
                    cfHandles.get(11), cfHandles.get(12));
            this.epochObservationsCf = cfHandles.get(13);
            this.snapshotNodesCf = cfHandles.get(14);
            this.snapshotRootsCf = cfHandles.get(15);
            this.snapshotBuildsCf = cfHandles.get(16);
            this.snapshotLifecycleCf = cfHandles.get(17);
            this.observationsCf = cfHandles.get(18);
            this.observationRuntimeCf = cfHandles.get(19);
            this.outcomesCf = cfHandles.get(20);
            this.envelopeDedupeCf = cfHandles.get(21);
            this.stateChangesCf = cfHandles.get(22);
            this.mpfProofPruneWatermark = metaLong(KEY_MPF_PROOF_PRUNE_WATERMARK, 1);
            this.mpfProofPinnedHeights = decodeHeights(getMeta(KEY_MPF_PROOF_PINNED_HEIGHTS.getBytes(StandardCharsets.UTF_8)));
            dropStaleMpfGcColumnFamilies();
            this.stateBackend = StateCommitmentProfiles.MPF.id().equals(profileId)
                    ? new MpfAuthenticatedStateBackend(
                    this, mpfNodeStore, stateCommitmentIdentity, stateCommitFaults)
                    : new ClassicJmtAuthenticatedStateBackend(
                    this, jmtStore, stateCommitmentIdentity, stateCommitFaults);
            stateCommitFaults.at(
                    StateCommitFaultInjector.FaultPoint.BEFORE_RESTART_VERIFICATION);
            verifyLedgerFormat(path);
            verifyRetainedStateIdentity();
            backfillTipTimestamp();
            stateCommitFaults.at(
                    StateCommitFaultInjector.FaultPoint.AFTER_RESTART_VERIFICATION);
            log.info("App ledger opened at {} (tip height: {})", path, tipHeight());
        } catch (RuntimeException failure) {
            closeDatabaseAfterFailedInitialization(failure);
            throw failure;
        }
    }

    RocksDbNodeStore mpfNodeStore() {
        return mpfNodeStore;
    }

    /**
     * Options of the block-data column families ({@code app_blocks}, {@code app_msgs}, {@code app_query_index},
     * {@code app_outcomes}; ADR-076 D10): ZSTD at its default level (3) and 16 KiB blocks. Measured on payment blocks (T11), this keeps
     * about 11 % fewer bytes than Snappy with 4 KiB blocks, at less compaction CPU and faster block reads. A node-local
     * storage option, not a format: files written with the old options are read as they are and rewritten by
     * compaction.
     */
    private static ColumnFamilyOptions blockDataOptions() {
        return new ColumnFamilyOptions()
                .setCompressionType(CompressionType.ZSTD_COMPRESSION)
                .setBottommostCompressionType(CompressionType.ZSTD_COMPRESSION)
                .setTableFormatConfig(new BlockBasedTableConfig().setBlockSize(16 * 1024));
    }

    /**
     * The queue's column family options (ADR-076 D3): ZSTD, no bloom filter, and the L0 and pending-compaction write
     * stalls disabled, so this family alone can never stop the database's writes; its size is bounded by the queue
     * bound instead.
     */
    private static ColumnFamilyOptions stateChangesOptions() {
        return new ColumnFamilyOptions()
                .setCompressionType(CompressionType.ZSTD_COMPRESSION)
                .setTableFormatConfig(new BlockBasedTableConfig()) // no filter policy: no bloom filter
                .setLevel0SlowdownWritesTrigger(Integer.MAX_VALUE)
                .setLevel0StopWritesTrigger(Integer.MAX_VALUE)
                .setSoftPendingCompactionBytesLimit(0)
                .setHardPendingCompactionBytesLimit(0);
    }

    /**
     * Turns on write-record capture for this ledger (ADR-076 D3): the runtime's own ledger in the {@code archive} tier
     * on the MPF backend. Its later winning commits stage their write records, or skip notes, into their batches.
     * Rebuilds the queue's memory from the column family and starts its free-space timer. Offline destination stores
     * never call it.
     */
    synchronized StateHistoryQueue enableStateHistory(StateHistorySettings settings, String name) {
        return enableStateHistory(settings, name,
                StateHistoryQueue.volumeFreeSpace(java.nio.file.Path.of(path)), System::currentTimeMillis, true);
    }

    /** As {@link #enableStateHistory(StateHistorySettings, String)}, with the free space and clock given (tests). */
    synchronized StateHistoryQueue enableStateHistoryForTesting(StateHistorySettings settings,
                                                               java.util.function.LongSupplier freeSpace,
                                                               java.util.function.LongSupplier clockMs) {
        return enableStateHistory(settings, "test", freeSpace, clockMs, false);
    }

    /**
     * The one way capture is turned on: MPF only, once per open ledger. With {@code timer} the free space is sampled
     * once a second on a daemon thread; without, only when the caller asks.
     */
    synchronized StateHistoryQueue enableStateHistory(StateHistorySettings settings, String name,
                                                      java.util.function.LongSupplier freeSpace,
                                                      java.util.function.LongSupplier clockMs, boolean timer) {
        if (!(stateBackend instanceof MpfAuthenticatedStateBackend)) {
            throw new IllegalStateException("the state history archive needs the MPF backend");
        }
        if (stateHistory != null) {
            throw new IllegalStateException("state history capture is already on");
        }
        StateHistoryQueue queue = new StateHistoryQueue(db, stateChangesCf, metaCf, settings, freeSpace, clockMs,
                timer, name, log);
        this.stateHistory = queue;
        return queue;
    }

    /** The state history queue while capture is on for this ledger (ADR-076 D3). */
    Optional<StateHistoryQueue> stateHistory() {
        return Optional.ofNullable(stateHistory);
    }

    /**
     * Starts the state history sealer of this ledger's queue (ADR-076 D4, D6) on its own thread, writing segments to
     * {@code settings}' directory. It is stopped and joined before the ledger closes.
     */
    synchronized StateHistorySealer startStateHistorySealer(StateHistorySettings settings, String chainId) {
        StateHistorySealer sealer = stateHistorySealer(settings, chainId, System::currentTimeMillis,
                StateHistorySealer.Faults.NONE);
        sealer.start(chainId);
        return sealer;
    }

    /** As {@link #startStateHistorySealer}, without starting its thread: the caller runs its passes (tests). */
    synchronized StateHistorySealer stateHistorySealer(StateHistorySettings settings, String chainId,
                                                       java.util.function.LongSupplier clockMs,
                                                       StateHistorySealer.Faults faults) {
        StateHistoryQueue queue = stateHistory;
        if (queue == null) {
            throw new IllegalStateException("state history capture is off");
        }
        if (stateHistorySealer != null) {
            throw new IllegalStateException("the state history sealer already exists");
        }
        StateHistorySealer sealer = new StateHistorySealer(queue, this,
                StateHistorySegment.ChainIdentity.of(chainId, stateCommitmentIdentity), settings,
                settings.directory(path), clockMs, faults, log);
        this.stateHistorySealer = sealer;
        return sealer;
    }

    /** The state history sealer, once started. */
    Optional<StateHistorySealer> stateHistorySealer() {
        return Optional.ofNullable(stateHistorySealer);
    }

    /**
     * Starts the state history folder of this ledger's archive (ADR-076 D5, D6) on its own thread, writing snapshots
     * to {@code settings}' directory. It is stopped and joined before the ledger closes.
     */
    synchronized StateHistoryFolder startStateHistoryFolder(StateHistorySettings settings, String chainId) {
        StateHistoryFolder folder = stateHistoryFolder(settings, chainId, System::currentTimeMillis,
                StateHistoryFolder.Faults.NONE);
        folder.start(chainId);
        return folder;
    }

    /** As {@link #startStateHistoryFolder}, without starting its thread: the caller runs its passes (tests). */
    synchronized StateHistoryFolder stateHistoryFolder(StateHistorySettings settings, String chainId,
                                                       java.util.function.LongSupplier clockMs,
                                                       StateHistoryFolder.Faults faults) {
        java.nio.file.Path archive = settings.directory(path);
        return stateHistoryFolder(settings, chainId, clockMs, () -> StateHistoryFolder.usableSpace(archive), faults);
    }

    /** As above, with the archive volume's free space given (tests). */
    synchronized StateHistoryFolder stateHistoryFolder(StateHistorySettings settings, String chainId,
                                                       java.util.function.LongSupplier clockMs,
                                                       java.util.function.LongSupplier freeSpace,
                                                       StateHistoryFolder.Faults faults) {
        StateHistoryQueue queue = stateHistory;
        if (queue == null) {
            throw new IllegalStateException("state history capture is off");
        }
        if (stateHistoryFolder != null) {
            throw new IllegalStateException("the state history folder already exists");
        }
        StateHistoryFolder folder = new StateHistoryFolder(queue, this,
                StateHistorySegment.ChainIdentity.of(chainId, stateCommitmentIdentity), settings,
                settings.directory(path), clockMs, freeSpace, faults, log);
        this.stateHistoryFolder = folder;
        return folder;
    }

    /** The state history folder, once started. */
    Optional<StateHistoryFolder> stateHistoryFolder() {
        return Optional.ofNullable(stateHistoryFolder);
    }

    /**
     * Starts the state history uploader of this ledger's archive (ADR-076 D6, D7) on its own thread, uploading to
     * {@code stores}, which it closes. The sealer counts the segments the stores hold as covered and the folder's
     * retention asks it what every store holds; both must exist. It is stopped before the ledger closes.
     */
    synchronized StateHistoryUploader startStateHistoryUploader(StateHistorySettings settings, String chainId,
                                                               StateHistoryStores stores) {
        StateHistoryUploader uploader = stateHistoryUploader(settings, chainId, stores, System::currentTimeMillis,
                StateHistoryUploader.Faults.NONE);
        uploader.start(chainId);
        return uploader;
    }

    /** As {@link #startStateHistoryUploader}, without starting its thread: the caller runs its passes (tests). */
    synchronized StateHistoryUploader stateHistoryUploader(StateHistorySettings settings, String chainId,
                                                           StateHistoryStores stores,
                                                           java.util.function.LongSupplier clockMs,
                                                           StateHistoryUploader.Faults faults) {
        StateHistorySealer sealer = stateHistorySealer;
        StateHistoryFolder folder = stateHistoryFolder;
        if (sealer == null || folder == null) {
            throw new IllegalStateException("the state history sealer and folder must exist before the uploader");
        }
        if (stateHistoryUploader != null) {
            throw new IllegalStateException("the state history uploader already exists");
        }
        StateHistoryUploader uploader = new StateHistoryUploader(stores,
                StateHistorySegment.ChainIdentity.of(chainId, stateCommitmentIdentity), settings,
                settings.directory(path), clockMs, faults, log);
        sealer.storeCoverage(uploader::coverage);
        folder.storeCopies(uploader);
        this.stateHistoryUploader = uploader;
        return uploader;
    }

    /** The state history uploader, once started (only with stores configured). */
    Optional<StateHistoryUploader> stateHistoryUploader() {
        return Optional.ofNullable(stateHistoryUploader);
    }

    /** Stops and forgets the uploader, closing its stores (tests). */
    synchronized void stopStateHistoryUploaderForTesting() {
        StateHistoryUploader uploader = stateHistoryUploader;
        stateHistoryUploader = null;
        if (uploader != null) {
            uploader.close();
        }
    }

    /** Stops and forgets the folder, so another can be made over the same archive (tests). */
    synchronized void stopStateHistoryFolderForTesting() {
        StateHistoryFolder folder = stateHistoryFolder;
        stateHistoryFolder = null;
        if (folder != null) {
            folder.close();
        }
    }

    /** Stops and forgets the sealer, so another can be made over the same queue (tests). */
    synchronized void stopStateHistorySealerForTesting() {
        StateHistorySealer sealer = stateHistorySealer;
        stateHistorySealer = null;
        if (sealer != null) {
            sealer.close();
        }
    }

    /** The parts of height {@code height}'s queued write record, in part order; empty when it is not queued. */
    List<byte[]> stateChangeRecordParts(long height) {
        List<byte[]> parts = new ArrayList<>();
        try (RocksIterator iterator = db.newIterator(stateChangesCf)) {
            for (iterator.seek(StateChangeRecordCodec.key(height, 0));
                 iterator.isValid() && StateChangeRecordCodec.height(iterator.key()) == height; iterator.next()) {
                parts.add(iterator.value());
            }
            iterator.status();
        } catch (RocksDBException failure) {
            throw new IllegalStateException("state history queue unreadable at height " + height, failure);
        }
        return parts;
    }

    AuthenticatedStateBackend stateBackend() {
        return stateBackend;
    }

    /** The MPF backend's cross-block node cache; empty on another state commitment profile. */
    Optional<MpfNodeCache> mpfNodeCache() {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf ? Optional.of(mpf.nodeCache())
                : Optional.empty();
    }

    /**
     * A RocksDB integer property ({@code rocksdb.total-sst-files-size}, {@code rocksdb.estimate-pending-compaction-bytes}
     * and the like) of each column family, by family name; a family that does not report it is left out. Measurement
     * only (ADR-071 M0).
     */
    Map<String, Long> rocksLongProperty(String property) {
        Map<String, Long> values = new LinkedHashMap<>();
        for (ColumnFamilyHandle handle : cfHandles) {
            try {
                values.put(new String(handle.getName(), StandardCharsets.UTF_8), db.getLongProperty(handle, property));
            } catch (RocksDBException unavailable) {
                // a property this family does not report
            }
        }
        return values;
    }

    /** Every key of the MPF trie at the tip, counted by a walk of the committed nodes. Measurement only (ADR-071 T16). */
    long liveMpfKeyCount() {
        if (!(stateBackend instanceof MpfAuthenticatedStateBackend mpf)) {
            throw new IllegalStateException("live keys are counted on the MPF backend");
        }
        byte[] root = stateRoot();
        long[] count = {0};
        new MpfTrieWalker(mpf.nodes()).entries(root != null ? root : new byte[32], entry -> count[0]++);
        return count[0];
    }

    /** A RocksDB string property ({@code rocksdb.cfstats} and the like) of the MPF node column family. */
    String mpfNodesRocksProperty(String property) {
        for (ColumnFamilyHandle handle : cfHandles) {
            try {
                if (Arrays.equals(handle.getName(), CF_MPF_NODES)) {
                    return db.getProperty(handle, property);
                }
            } catch (RocksDBException unavailable) {
                return "";
            }
        }
        return "";
    }

    /** The MPF backend's cost counters (ADR-071 M0); empty on another state commitment profile. */
    Optional<MpfCostCounters> mpfCost() {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf ? Optional.of(mpf.cost()) : Optional.empty();
    }

    /** Bounds the MPF node cache ({@code state.mpf-node-cache.max-bytes}, node-local); {@code 0} disables it. */
    void mpfNodeCacheMaxBytes(long maxBytes) {
        mpfNodeCache().ifPresent(cache -> cache.resize(maxBytes));
    }

    /**
     * Selects the node's parallel-execution pool for this ledger's later state candidates (ADR-067 D11, D14). Only the
     * MPF profile has a parallel flush; the other profiles ignore it.
     */
    void useParallelExecution(ParallelExecution parallel) {
        Objects.requireNonNull(parallel, "parallel");
        this.parallelExecution = parallel;
        if (stateBackend instanceof MpfAuthenticatedStateBackend mpf) {
            mpf.useParallelExecution(parallel);
        }
    }

    /** The node's parallel-execution pool selected for this ledger ({@link ParallelExecution#SERIAL} by default). */
    ParallelExecution parallelExecution() {
        return parallelExecution;
    }

    /**
     * Whether the runtime binds the ADR-067 executor for this ledger's blocks (D2 condition 3, D6): the MPF profile,
     * whose candidates serve concurrent reads, with a pool of at least two threads. With one thread the executor has no
     * worker, so it could only run every task in order, with its own overhead and without the read-ahead; mode
     * {@code on} or {@code shadow} then runs today's serial path, read-ahead included. The ClassicJmt backend cannot.
     */
    boolean supportsParallelExecutor() {
        return stateBackend instanceof MpfAuthenticatedStateBackend && parallelExecution.threads() >= 2;
    }

    /**
     * A candidate on the explicit serial path (ADR-067 D7, D8: {@code threads = 0}, so the per-key flush and no
     * read-ahead), whatever pool the ledger uses. Other profiles have no parallel path and open their usual candidate.
     */
    CandidateState beginSerialCandidate(long baseHeight, byte[] baseRoot, long targetHeight) {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf
                ? mpf.beginCandidate(baseHeight, baseRoot, targetHeight, ParallelExecution.SERIAL)
                : stateBackend.beginCandidate(baseHeight, baseRoot, targetHeight);
    }

    /** Whether this ledger's candidates read ahead on {@code prefetch} (ADR-067 D6): MPF with {@code threads > 0}. */
    boolean prefetches() {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf && mpf.prefetches();
    }

    /** {@code [keys queued, keys read ahead, reads a read cache answered]} of this ledger's MPF candidates. */
    long[] prefetchCounts() {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf ? mpf.prefetchCounts() : new long[3];
    }

    /** {@code [batch flushes, flush fallbacks]} of this ledger's MPF candidates; zeros for other profiles. */
    long[] parallelFlushCounts() {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf
                ? new long[]{mpf.batchFlushes(), mpf.flushFallbacks()}
                : new long[2];
    }

    /**
     * The exporter of this ledger's published state (ADR-059 addition 14): change sets, checkpoints and export
     * leases. Only the MPF profile publishes state.
     *
     * @throws UnsupportedOperationException on another state commitment profile
     */
    public StateExporter stateExporter() {
        if (!(stateBackend instanceof MpfAuthenticatedStateBackend mpf)) {
            throw new UnsupportedOperationException("state publication needs the mpf-blake2b256-v1 profile");
        }
        return new StateExporter(this, mpf);
    }

    byte[] snapshotNode(byte[] key) {
        return get(snapshotNodesCf, key, "read authenticated snapshot node");
    }

    byte[] snapshotRootMetadata(byte[] key) {
        return get(snapshotRootsCf, key, "read authenticated snapshot root metadata");
    }

    byte[] snapshotLifecycle(byte[] key) {
        return get(snapshotLifecycleCf, key, "read authenticated snapshot lifecycle");
    }

    void stageSnapshotNode(WriteBatch batch, byte[] key, byte[] value) {
        stagePut(batch, snapshotNodesCf, key, value, "snapshot node");
    }

    void stageDeleteSnapshotNode(WriteBatch batch, byte[] key) {
        stageDelete(batch, snapshotNodesCf, key, "snapshot node");
    }

    SnapshotNodeRecord snapshotFloor(byte[] prefix, byte[] seekKey) {
        return snapshotFloor(prefix, seekKey, true);
    }

    SnapshotNodeRecord snapshotFloorBefore(byte[] prefix, byte[] exclusiveKey) {
        return snapshotFloor(prefix, exclusiveKey, false);
    }

    private SnapshotNodeRecord snapshotFloor(byte[] prefix, byte[] seekKey, boolean inclusive) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(seekKey, "seekKey");
        try (ReadOptions options = new ReadOptions().setTotalOrderSeek(true);
             RocksIterator iterator = db.newIterator(snapshotNodesCf, options)) {
            iterator.seekForPrev(seekKey);
            if (!inclusive && iterator.isValid() && Arrays.equals(iterator.key(), seekKey)) {
                iterator.prev();
            }
            if (!iterator.isValid() || !startsWith(iterator.key(), prefix)) return null;
            iterator.status();
            return new SnapshotNodeRecord(
                    Arrays.copyOfRange(iterator.key(), prefix.length, iterator.key().length),
                    iterator.value());
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to seek authenticated snapshot node", failure);
        }
    }

    void stageSnapshotRoot(WriteBatch batch, byte[] key, byte[] value) {
        stagePut(batch, snapshotRootsCf, key, value, "snapshot root");
    }

    void stageSnapshotBuild(WriteBatch batch, byte[] key, byte[] value) {
        stagePut(batch, snapshotBuildsCf, key, value, "snapshot build");
    }

    void stageDeleteSnapshotBuild(WriteBatch batch, byte[] key) {
        stageDelete(batch, snapshotBuildsCf, key, "snapshot build");
    }

    void stageSnapshotLifecycle(WriteBatch batch, byte[] key, byte[] value) {
        stagePut(batch, snapshotLifecycleCf, key, value, "snapshot lifecycle");
    }

    record SnapshotNodeRecord(byte[] key, byte[] value) {
        SnapshotNodeRecord {
            key = key.clone();
            value = value.clone();
        }
        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
    }

    record SnapshotNodeStats(long nodeCount, long bytes) { }

    SnapshotNodeStats forEachSnapshotNode(byte[] prefix, long maximumNodes, long maximumBytes,
                                          java.util.function.BiConsumer<byte[], byte[]> consumer) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(consumer, "consumer");
        long nodes = 0;
        long bytes = 0;
        try (RocksIterator iterator = db.newIterator(snapshotNodesCf)) {
            iterator.seek(prefix);
            while (iterator.isValid() && startsWith(iterator.key(), prefix)) {
                byte[] fullKey = iterator.key();
                byte[] value = iterator.value();
                nodes = Math.addExact(nodes, 1);
                bytes = Math.addExact(bytes, fullKey.length - prefix.length + value.length);
                if (nodes > maximumNodes || bytes > maximumBytes) {
                    throw new IllegalStateException("authenticated snapshot exceeds archive limits");
                }
                consumer.accept(Arrays.copyOfRange(fullKey, prefix.length, fullKey.length), value);
                iterator.next();
            }
            iterator.status();
            return new SnapshotNodeStats(nodes, bytes);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to enumerate authenticated snapshot nodes", failure);
        }
    }

    List<SnapshotNodeRecord> snapshotNodes(byte[] prefix, long maximumNodes, long maximumBytes) {
        List<SnapshotNodeRecord> records = new ArrayList<>();
        forEachSnapshotNode(prefix, maximumNodes, maximumBytes,
                (key, value) -> records.add(new SnapshotNodeRecord(key, value)));
        return List.copyOf(records);
    }

    int deleteSnapshotNodesExcept(byte[] prefix, java.util.function.Predicate<byte[]> retained,
                                  long maximumNodes, long maximumBytes) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(retained, "retained");
        long visited = 0;
        long bytes = 0;
        long deleted = 0;
        Snapshot snapshot = db.getSnapshot();
        try (ReadOptions readOptions = new ReadOptions().setSnapshot(snapshot);
             RocksIterator iterator = db.newIterator(snapshotNodesCf, readOptions);
             WriteOptions writeOptions = new WriteOptions().setSync(true)) {
            WriteBatch batch = new WriteBatch();
            try {
                iterator.seek(prefix);
                int pending = 0;
                while (iterator.isValid() && startsWith(iterator.key(), prefix)) {
                    byte[] fullKey = iterator.key();
                    byte[] relative = Arrays.copyOfRange(fullKey, prefix.length, fullKey.length);
                    visited = Math.addExact(visited, 1);
                    bytes = Math.addExact(bytes, relative.length + iterator.value().length);
                    if (visited > maximumNodes || bytes > maximumBytes) {
                        throw new IllegalStateException("authenticated snapshot exceeds pruning limits");
                    }
                    if (!retained.test(relative)) {
                        batch.delete(snapshotNodesCf, fullKey);
                        deleted = Math.addExact(deleted, 1);
                        pending++;
                        if (pending == 10_000) {
                            db.write(writeOptions, batch);
                            batch.close();
                            batch = new WriteBatch();
                            pending = 0;
                        }
                    }
                    iterator.next();
                }
                iterator.status();
                if (pending > 0) db.write(writeOptions, batch);
            } finally {
                batch.close();
            }
            byte[] upper = prefixUpperBound(prefix);
            if (upper != null) db.compactRange(snapshotNodesCf, prefix, upper);
            return deleted > Integer.MAX_VALUE ? Integer.MAX_VALUE : Math.toIntExact(deleted);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to prune authenticated snapshot nodes", failure);
        } finally {
            db.releaseSnapshot(snapshot);
        }
    }

    void updateSnapshotLifecycle(byte[] prefix, String state) {
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(snapshotLifecycleCf, options, prefix, state.getBytes(StandardCharsets.US_ASCII));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to update snapshot lifecycle", failure);
        }
    }

    void beginSnapshotRestore(byte[] prefix) {
        byte[] upper = prefixUpperBound(prefix);
        if (upper == null) throw new IllegalArgumentException("snapshot prefix has no upper bound");
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            batch.deleteRange(snapshotNodesCf, prefix, upper);
            stageSnapshotLifecycle(batch, prefix, "RESTORING".getBytes(StandardCharsets.US_ASCII));
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to begin authenticated snapshot restore", failure);
        }
    }

    void importSnapshotNodeBatch(byte[] prefix, List<SnapshotNodeRecord> records) {
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            for (SnapshotNodeRecord record : records) {
                stageSnapshotNode(batch, ByteBuffer.allocate(prefix.length + record.key().length)
                        .put(prefix).put(record.key()).array(), record.value());
            }
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to import authenticated snapshot node batch", failure);
        }
    }

    int evictSnapshotNodes(byte[] prefix) {
        SnapshotNodeStats stats = forEachSnapshotNode(prefix, Integer.MAX_VALUE, Long.MAX_VALUE,
                (ignoredKey, ignoredValue) -> { });
        byte[] upper = prefixUpperBound(prefix);
        if (upper == null) throw new IllegalArgumentException("snapshot prefix has no upper bound");
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            batch.deleteRange(snapshotNodesCf, prefix, upper);
            stageSnapshotLifecycle(batch, prefix, "ARCHIVED_ONLY".getBytes(StandardCharsets.US_ASCII));
            db.write(options, batch);
            db.compactRange(snapshotNodesCf, prefix, upper);
            return Math.toIntExact(stats.nodeCount());
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to evict authenticated snapshot nodes", failure);
        }
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        if (value.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (value[i] != prefix[i]) return false;
        return true;
    }

    private static byte[] prefixUpperBound(byte[] prefix) {
        byte[] upper = prefix.clone();
        for (int index = upper.length - 1; index >= 0; index--) {
            if ((upper[index] & 0xff) != 0xff) {
                upper[index]++;
                return Arrays.copyOf(upper, index + 1);
            }
        }
        throw new IllegalArgumentException("snapshot prefix has no upper bound");
    }

    private byte[] get(ColumnFamilyHandle handle, byte[] key, String operation) {
        try {
            byte[] value = db.get(handle, key);
            return value != null ? value.clone() : null;
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to " + operation, failure);
        }
    }

    private static void stagePut(WriteBatch batch, ColumnFamilyHandle handle,
                                 byte[] key, byte[] value, String subject) {
        try {
            batch.put(handle, key, value);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to stage " + subject, failure);
        }
    }

    private static void stageDelete(WriteBatch batch, ColumnFamilyHandle handle,
                                    byte[] key, String subject) {
        try {
            batch.delete(handle, key);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to delete staged " + subject, failure);
        }
    }

    int pruneStateProofsBefore(long retainFromHeight) {
        return stateBackend.pruneBefore(retainFromHeight);
    }

    /**
     * {@link #pruneStateProofsBefore(long)} with a retention recheck under the MPF backend's write lock, keeping the
     * versions of the {@code pinned} anchored heights below the window (ADR-071 D9, I14); an MPF pass marks with
     * {@code markThreads} workers.
     */
    int pruneStateProofsBefore(long retainFromHeight, MpfAuthenticatedStateBackend.LockedRetention recheck,
                               long[] pinned, int markThreads) {
        long[] fixed = pinned.clone();
        return pruneStateProofsBefore(retainFromHeight, recheck, () -> fixed, markThreads);
    }

    /**
     * {@link #pruneStateProofsBefore(long, MpfAuthenticatedStateBackend.LockedRetention, long[], int)} with the pins
     * read under the MPF backend's write lock (ADR-071 I14).
     */
    int pruneStateProofsBefore(long retainFromHeight, MpfAuthenticatedStateBackend.LockedRetention recheck,
                               Supplier<long[]> pinned, int markThreads) {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf
                ? mpf.pruneBefore(retainFromHeight, recheck, pinned, markThreads)
                : stateBackend.pruneBefore(retainFromHeight);
    }

    /** Whether the trie version of {@code height} is stored (ADR-071 D9): in the window or pinned below it. */
    boolean stateRetained(long height) {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf
                ? mpf.retained(height) : height >= stateBackend.oldestProvableHeight();
    }

    /**
     * The oldest height whose trie version is stored in the window (ADR-071 D9): the prune watermark; earlier versions
     * are stored only as pins. {@code 0} before the first block.
     */
    public long oldestProvableStateHeight() {
        return stateBackend.oldestProvableHeight();
    }

    /**
     * {@link #stateRetained(long)} for a caller that has just registered {@code height} as an anchored height to keep
     * (ADR-071 I14): read under the MPF backend's state lock, so {@code true} means the version is stored and every
     * later prune pass reads the registration with its pins.
     */
    public boolean stateRetainedNow(long height) {
        return stateBackend instanceof MpfAuthenticatedStateBackend mpf
                ? mpf.retainedNow(height) : height >= stateBackend.oldestProvableHeight();
    }

    /**
     * The oldest height whose MPF state is still retained. Every committed-state read checks it, so it is served
     * from memory: the durable value is loaded once at open and changes only through
     * {@link #advanceMpfProofPruneWatermark(long)}.
     */
    long mpfProofPruneWatermark() {
        return mpfProofPruneWatermark;
    }

    long mpfProofGcCompletedWatermark() {
        return metaLong(KEY_MPF_PROOF_GC_COMPLETED_WATERMARK, 0);
    }

    void advanceMpfProofPruneWatermark(long retainFromHeight) {
        long current = mpfProofPruneWatermark();
        if (retainFromHeight < current) {
            throw new IllegalArgumentException(
                    "MPF proof prune watermark cannot move backwards");
        }
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(metaCf, options,
                    KEY_MPF_PROOF_PRUNE_WATERMARK.getBytes(StandardCharsets.UTF_8),
                    longBytes(retainFromHeight));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to durably advance MPF proof watermark", failure);
        }
        mpfProofPruneWatermark = retainFromHeight;
    }

    /**
     * The anchored heights below the prune watermark whose trie versions pruning kept (ADR-071 D9, I14), ascending.
     * Served from memory like the watermark.
     */
    long[] mpfProofPinnedHeights() {
        return mpfProofPinnedHeights.clone();
    }

    /** Whether {@code height}'s trie version is pinned below the watermark. */
    boolean mpfProofPinned(long height) {
        return Arrays.binarySearch(mpfProofPinnedHeights, height) >= 0;
    }

    /**
     * Durably replaces the pinned set. Pruning calls it before its sweep, with only heights whose versions are still
     * stored, so the set never names a version the sweep removed.
     */
    void replaceMpfProofPinnedHeights(long[] heights) {
        long[] sorted = Arrays.stream(heights).sorted().distinct().toArray();
        ByteBuffer encoded = ByteBuffer.allocate(sorted.length * Long.BYTES);
        for (long height : sorted) {
            if (height < 1) {
                throw new IllegalArgumentException("a pinned height must be positive");
            }
            encoded.putLong(height);
        }
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(metaCf, options, KEY_MPF_PROOF_PINNED_HEIGHTS.getBytes(StandardCharsets.UTF_8),
                    encoded.array());
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to durably record the pinned MPF versions", failure);
        }
        mpfProofPinnedHeights = sorted;
    }

    private static long[] decodeHeights(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return new long[0];
        }
        if (encoded.length % Long.BYTES != 0) {
            throw new IllegalStateException("Invalid pinned MPF version list");
        }
        ByteBuffer buffer = ByteBuffer.wrap(encoded);
        long[] heights = new long[encoded.length / Long.BYTES];
        for (int index = 0; index < heights.length; index++) {
            heights[index] = buffer.getLong();
            if (heights[index] < 1 || index > 0 && heights[index] <= heights[index - 1]) {
                throw new IllegalStateException("Invalid pinned MPF version list");
            }
        }
        return heights;
    }

    /** When the last completed proof-pruning pass ended (epoch milliseconds), or {@code 0} when none has. */
    long mpfProofGcCompletedAtMillis() {
        return metaLong(KEY_MPF_PROOF_GC_COMPLETED_AT, 0);
    }

    /** Records a completed pass: its retained height and, in the same write, the time it ended. */
    void completeMpfProofGc(long retainFromHeight) {
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            batch.put(metaCf, KEY_MPF_PROOF_GC_COMPLETED_WATERMARK.getBytes(StandardCharsets.UTF_8),
                    longBytes(retainFromHeight));
            batch.put(metaCf, KEY_MPF_PROOF_GC_COMPLETED_AT.getBytes(StandardCharsets.UTF_8),
                    longBytes(System.currentTimeMillis()));
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to durably complete MPF proof GC", failure);
        }
    }

    public StateCommitmentIdentity stateCommitmentIdentity() {
        return stateCommitmentIdentity;
    }

    /** Committed state root, or null before the first block. */
    byte[] stateRoot() {
        return getMeta(KEY_STATE_ROOT);
    }

    /**
     * ADR-071 §7: stores written before the ADR-071 formats are refused at open. A store without any block and without
     * a format id is new and is stamped with {@link #LEDGER_FORMAT}; every other store must carry exactly that id.
     * The state root, the genesis identity and every on-chain digest are untouched: the id is node-local meta.
     */
    private void verifyLedgerFormat(String path) {
        byte[] retained = getMeta(KEY_LEDGER_FORMAT);
        if (retained == null && tipHeight() == 0 && getMeta(KEY_STATE_PROFILE) == null) {
            try (WriteOptions options = new WriteOptions().setSync(true)) {
                db.put(metaCf, options, KEY_LEDGER_FORMAT, LEDGER_FORMAT);
            } catch (RocksDBException failure) {
                throw new RuntimeException("Failed to record the app ledger format", failure);
            }
            return;
        }
        requireLedgerFormat(retained, path);
    }

    /**
     * Refuses a store whose ledger format id ({@code retained}, null when it has none) is not {@link #LEDGER_FORMAT}:
     * the node's open and the offline cutover tools ({@code AppChainCutover}) give the same answer.
     */
    static void requireLedgerFormat(byte[] retained, String path) {
        if (!Arrays.equals(retained, LEDGER_FORMAT)) {
            throw new IllegalStateException("The app ledger at " + path + " was written in "
                    + (retained == null ? "an unmarked format" : "format '"
                    + new String(retained, StandardCharsets.US_ASCII) + "'") + ", not '"
                    + new String(LEDGER_FORMAT, StandardCharsets.US_ASCII) + "': stores written before the ADR-071"
                    + " formats are refused at open. Wipe the store and redeploy the chain.");
        }
    }

    /** Fail closed if this RocksDB belongs to another ADR-025 chain generation. */
    private void verifyRetainedStateIdentity() {
        byte[] retainedProfile = getMeta(KEY_STATE_PROFILE);
        byte[] retainedFingerprint = getMeta(KEY_STATE_FINGERPRINT);
        byte[] retainedGenesis = getMeta(KEY_STATE_GENESIS_ID);
        boolean anyRetained = retainedProfile != null
                || retainedFingerprint != null || retainedGenesis != null;
        long height = tipHeight();
        if (height == 0) {
            if (anyRetained) {
                throw new IllegalStateException(
                        "Empty app ledger contains partial state-commitment identity metadata");
            }
            return;
        }
        if (retainedProfile == null || retainedFingerprint == null || retainedGenesis == null) {
            throw new IllegalStateException(
                    "ADR-025 configuration cannot open an unmarked or partial ledger");
        }
        String profile = new String(retainedProfile, StandardCharsets.US_ASCII);
        if (!stateCommitmentIdentity.profile().id().equals(profile)
                || !Arrays.equals(stateCommitmentIdentity.profile().formatFingerprint(),
                retainedFingerprint)
                || !Arrays.equals(stateCommitmentIdentity.genesisId(), retainedGenesis)) {
            throw new IllegalStateException(
                    "Retained state-commitment profile, fingerprint, or genesis id is incompatible");
        }
    }

    private static List<byte[]> staleMpfGcColumnFamilies(String path) {
        File current = new File(path, "CURRENT");
        if (!current.isFile()) {
            return List.of();
        }
        try (Options options = new Options()) {
            return RocksDB.listColumnFamilies(options, path).stream()
                    .filter(name -> isMpfGcMarksColumnFamily(new String(name, StandardCharsets.UTF_8)))
                    .map(byte[]::clone)
                    .toList();
        } catch (RocksDBException failure) {
            throw new RuntimeException(
                    "Failed to inspect app ledger column families at " + path, failure);
        }
    }

    private static boolean isMpfGcMarksColumnFamily(String name) {
        return MPF_PRUNE_MARKS.matcher(name).matches()
                || CF_MPF_GC_MARKS_PREFIXES.stream().anyMatch(name::startsWith);
    }

    /** Recover a process death during CCL's on-disk mark phase before normal use. */
    private void dropStaleMpfGcColumnFamilies() {
        while (cfHandles.size() > STANDARD_COLUMN_FAMILY_COUNT) {
            ColumnFamilyHandle handle = cfHandles.removeLast();
            try {
                db.dropColumnFamily(handle);
            } catch (RocksDBException failure) {
                db.destroyColumnFamilyHandle(handle);
                throw new RuntimeException(
                        "Failed to remove an interrupted MPF GC mark column family", failure);
            }
            db.destroyColumnFamilyHandle(handle);
            log.warn("Removed an interrupted MPF GC mark column family during app-ledger startup");
        }
    }

    public long tipHeight() {
        tipReadFault.run();
        byte[] value = getMeta(KEY_TIP_HEIGHT);
        return value != null ? ByteBuffer.wrap(value).getLong() : 0L;
    }

    /**
     * Capture the finalized height and its block-bound state root from one
     * RocksDB snapshot. The snapshot is released immediately: historical MPF
     * nodes are immutable, so query reads can subsequently remain fixed to the
     * captured root while new blocks commit.
     */
    /** The committed tip block's timestamp, 0 before the first block; one meta read. */
    long tipTimestamp() {
        byte[] value = getMeta(KEY_TIP_TIMESTAMP);
        return value != null ? ByteBuffer.wrap(value).getLong() : 0L;
    }

    /**
     * On open, the tip timestamp is made equal to the tip block's: written for ledgers committed before it was
     * kept, and repaired when it no longer matches (a tip committed by a build that did not maintain it).
     */
    private void backfillTipTimestamp() {
        long tip = tipHeight();
        if (tip > 0) {
            AppBlock block = block(tip).orElseThrow(() -> new IllegalStateException(
                    "Committed app-chain tip block is unavailable at height " + tip));
            byte[] stored = getMeta(KEY_TIP_TIMESTAMP);
            byte[] expected = longBytes(Math.max(0L, block.timestamp()));
            if (stored != null && Arrays.equals(stored, expected)) {
                return;
            }
            try (WriteOptions options = new WriteOptions().setSync(true)) {
                db.put(metaCf, options, KEY_TIP_TIMESTAMP, expected);
            } catch (RocksDBException e) {
                throw new RuntimeException("Failed to record the committed tip timestamp", e);
            }
        }
    }

    CommittedStateSnapshot captureCommittedState() {
        Snapshot snapshot = db.getSnapshot();
        try (ReadOptions readOptions = new ReadOptions().setSnapshot(snapshot)) {
            byte[] heightBytes = db.get(metaCf, readOptions, KEY_TIP_HEIGHT);
            if (heightBytes == null) {
                return new CommittedStateSnapshot(0L, new byte[32], 0L);
            }
            if (heightBytes.length != Long.BYTES) {
                throw new IllegalStateException("Committed app-chain height is malformed");
            }
            long height = ByteBuffer.wrap(heightBytes).getLong();
            if (height <= 0) {
                throw new IllegalStateException("Committed app-chain height must be positive");
            }
            // The snapshot fixes the committed tip; a committed height's block root never changes, so it may
            // come from the cache instead of decoding the whole tip block on every admission.
            byte[] blockRoot = committedStateRoot(height).orElseThrow(() -> new IllegalStateException(
                    "Committed app-chain tip block is unavailable at height " + height));
            if (blockRoot.length != 32) {
                throw new IllegalStateException(
                        "Committed app-chain tip block identity is malformed at height " + height);
            }
            byte[] metaRoot = db.get(metaCf, readOptions, KEY_STATE_ROOT);
            if (metaRoot == null || !Arrays.equals(metaRoot, blockRoot)) {
                throw new IllegalStateException(
                        "Committed app-chain tip block and state root disagree at height " + height);
            }
            byte[] timestamp = db.get(metaCf, readOptions, KEY_TIP_TIMESTAMP);
            if (timestamp == null || timestamp.length != Long.BYTES) {
                throw new IllegalStateException("Committed app-chain tip timestamp is missing at height " + height);
            }
            return new CommittedStateSnapshot(height, blockRoot, ByteBuffer.wrap(timestamp).getLong());
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to capture committed app-chain state", e);
        } finally {
            db.releaseSnapshot(snapshot);
        }
    }

    /**
     * @param tipTimestampMs the committed tip block's timestamp, 0 before the first block
     */
    record CommittedStateSnapshot(long height, byte[] stateRoot, long tipTimestampMs) {
        CommittedStateSnapshot {
            if (height < 0 || stateRoot == null || stateRoot.length != 32 || tipTimestampMs < 0) {
                throw new IllegalArgumentException("Invalid committed app-chain state snapshot");
            }
            stateRoot = stateRoot.clone();
        }

        @Override
        public byte[] stateRoot() {
            return stateRoot.clone();
        }
    }

    byte[] tipHash() {
        tipReadFault.run();
        byte[] value = getMeta(KEY_TIP_HASH);
        return value != null ? value : AppBlock.GENESIS_PREV_HASH;
    }

    /**
     * The state root committed at {@code height}, without decoding the block on repeated reads. Committed blocks are
     * append-only after APP_FINAL and a retention rewrite keeps the header, so a height's root never changes; the
     * last resolved height is remembered because state reads at the tip are made once per pooled message.
     */
    Optional<byte[]> committedStateRoot(long height) {
        CommittedRoot cached = lastCommittedRoot;
        if (cached != null && cached.height() == height) {
            return Optional.of(cached.root().clone());
        }
        Optional<AppBlock> block = block(height);
        if (block.isEmpty()) {
            return Optional.empty();
        }
        if (block.get().height() != height) {
            throw new IllegalStateException("Committed app-chain block identity is malformed at height " + height);
        }
        byte[] root = block.get().stateRoot();
        lastCommittedRoot = new CommittedRoot(height, root.clone());
        return Optional.of(root);
    }

    private record CommittedRoot(long height, byte[] root) {
    }

    public Optional<AppBlock> block(long height) {
        try {
            byte[] bytes = db.get(blocksCf, heightKey(height));
            return bytes != null ? Optional.of(AppBlockCodec.deserialize(bytes)) : Optional.empty();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read app block " + height, e);
        }
    }

    /**
     * The message under {@code messageId} in the block at {@code height}, read without decoding the block's other
     * messages; empty when no block is stored there. A lookup by id (message status, inclusion proof) costs one pass
     * over the block's bytes, not a full decode of every message.
     */
    Optional<AppBlockCodec.MessageLookup> blockMessage(long height, byte[] messageId) {
        try {
            byte[] bytes = db.get(blocksCf, heightKey(height));
            return bytes != null ? Optional.of(AppBlockCodec.lookupMessage(bytes, messageId)) : Optional.empty();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read app block " + height, e);
        }
    }

    /**
     * Raw block CBOR for a height range (inclusive), for catch-up serving. A block whose bodies or message ids were
     * pruned (ADR-071 D9) cannot be re-executed by a peer, so a range that starts at or below either prune cursor is
     * answered with no blocks; the peer catches up from an archive peer or a snapshot instead.
     */
    List<byte[]> blockBytesRange(long fromHeight, long toHeight) {
        List<byte[]> blocks = new ArrayList<>();
        if (!replayableFrom(fromHeight)) {
            return blocks;
        }
        try {
            for (long h = fromHeight; h <= toHeight; h++) {
                byte[] bytes = db.get(blocksCf, heightKey(h));
                if (bytes == null) {
                    break;
                }
                blocks.add(bytes);
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read app block range", e);
        }
        // A prune that ran during the read may have stripped a block already read.
        if (!replayableFrom(fromHeight)) {
            return new ArrayList<>();
        }
        return blocks;
    }

    /** Whether every block from {@code fromHeight} on still carries its bodies and message ids (ADR-071 D9). */
    private boolean replayableFrom(long fromHeight) {
        return fromHeight > Math.max(pruneCursor(), historyPruneCursor());
    }

    private static final String PRUNE_CURSOR = "prune_body_cursor";

    public long pruneCursor() {
        return metaLong(PRUNE_CURSOR, 0L);
    }

    /**
     * Atomic snapshot of the app ledger via RocksDB Checkpoint (hard links —
     * fast, space-efficient), for fast member onboarding (ADR 006 E5.3). Copy
     * the resulting directory to a new node's ledger path; it restores the full
     * state (blocks, MPF trie, message index) with no replay. The new member
     * then catches up any blocks after the snapshot over protocol 103.
     *
     * <p>The returned tip is read back from the checkpoint itself, not from the
     * live ledger: blocks keep committing while the snapshot is taken, so only
     * the checkpoint's own contents can describe it.
     *
     * @param snapshotPath directory to create the checkpoint in (must not exist)
     * @return the tip and state root the checkpoint holds
     */
    CheckpointTip createSnapshot(String snapshotPath) {
        return createSnapshot(snapshotPath, List.of());
    }

    /** As {@link #createSnapshot(String)}, also reading {@code metaKeys} from the checkpoint. */
    CheckpointTip createSnapshot(String snapshotPath, Collection<String> metaKeys) {
        try (Checkpoint checkpoint = Checkpoint.create(db)) {
            checkpoint.createCheckpoint(snapshotPath);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to snapshot app ledger to " + snapshotPath, e);
        }
        afterSnapshotCheckpoint.run();
        CheckpointTip tip = readCheckpointTip(snapshotPath, metaKeys);
        log.info("App-chain ledger snapshot created at {} (tip height {})", snapshotPath, tip.height());
        return tip;
    }

    /**
     * Test hook between the checkpoint and reading it back, inert in production;
     * it lets a test commit a block exactly inside that window.
     */
    private volatile Runnable afterSnapshotCheckpoint = () -> { };

    void injectAfterSnapshotCheckpoint(Runnable hook) {
        this.afterSnapshotCheckpoint = hook != null ? hook : () -> { };
    }

    /**
     * Open a checkpoint read-only and read its tip. A read-only open writes no
     * file (not even the info log), so the files the manifest hashes are exactly
     * the checkpoint's.
     */
    static CheckpointTip readCheckpointTip(String checkpointPath, Collection<String> metaKeys) {
        List<ColumnFamilyHandle> handles = new ArrayList<>();
        try (Options listOptions = new Options();
             DBOptions options = new DBOptions();
             ColumnFamilyOptions cfOptions = new ColumnFamilyOptions()) {
            List<String> columnFamilies = RocksDB.listColumnFamilies(listOptions, checkpointPath).stream()
                    .map(name -> new String(name, StandardCharsets.UTF_8))
                    .toList();
            // Read-only open may name a subset of the column families
            List<ColumnFamilyDescriptor> descriptors = List.of(
                    new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions),
                    new ColumnFamilyDescriptor(CF_BLOCKS, cfOptions),
                    new ColumnFamilyDescriptor(CF_META, cfOptions));
            RocksDB checkpointDb = RocksDB.openReadOnly(options, checkpointPath, descriptors, handles);
            try {
                ColumnFamilyHandle blocks = handles.get(1);
                ColumnFamilyHandle meta = handles.get(2);
                byte[] heightBytes = checkpointDb.get(meta, KEY_TIP_HEIGHT);
                long height = heightBytes != null ? ByteBuffer.wrap(heightBytes).getLong() : 0L;
                byte[] blockHash = null;
                if (height > 0) {
                    byte[] blockBytes = checkpointDb.get(blocks, heightKey(height));
                    if (blockBytes == null) {
                        throw new IllegalStateException(
                                "Snapshot checkpoint has no block at its tip height " + height);
                    }
                    blockHash = AppBlockCodec.blockHash(AppBlockCodec.deserialize(blockBytes));
                }
                Map<String, byte[]> metaValues = new LinkedHashMap<>();
                for (String key : metaKeys) {
                    byte[] value = checkpointDb.get(meta, key.getBytes(StandardCharsets.UTF_8));
                    if (value != null) {
                        metaValues.put(key, value);
                    }
                }
                return new CheckpointTip(height, blockHash,
                        checkpointDb.get(meta, KEY_STATE_ROOT), metaValues, columnFamilies);
            } finally {
                handles.forEach(ColumnFamilyHandle::close);
                checkpointDb.close();
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read the tip of app ledger snapshot " + checkpointPath, e);
        }
    }

    /**
     * The finalized blocks of another ledger, opened read-only: the archive a node replays from after restoring a
     * snapshot (ADR-071 D9). A read-only open takes no lock and writes no file, so the source can be an archive
     * node's snapshot or a stopped archive store. Blocks at or below either of the source's prune cursors are not
     * served: they cannot be re-executed.
     */
    static final class ArchiveBlocks implements AutoCloseable {
        private final RocksDB db;
        private final ColumnFamilyHandle blocks;
        private final ColumnFamilyHandle meta;
        private final List<ColumnFamilyHandle> handles;
        private final DBOptions options;
        private final ColumnFamilyOptions cfOptions;

        private ArchiveBlocks(RocksDB db, List<ColumnFamilyHandle> handles, DBOptions options,
                              ColumnFamilyOptions cfOptions) {
            this.db = db;
            this.handles = handles;
            this.blocks = handles.get(1);
            this.meta = handles.get(2);
            this.options = options;
            this.cfOptions = cfOptions;
        }

        static ArchiveBlocks open(String path) {
            if (!new File(path, "CURRENT").isFile()) {
                throw new IllegalArgumentException("No app ledger at " + path);
            }
            DBOptions options = new DBOptions();
            ColumnFamilyOptions cfOptions = new ColumnFamilyOptions();
            List<ColumnFamilyHandle> handles = new ArrayList<>();
            try {
                RocksDB db = RocksDB.openReadOnly(options, path, List.of(
                        new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions),
                        new ColumnFamilyDescriptor(CF_BLOCKS, cfOptions),
                        new ColumnFamilyDescriptor(CF_META, cfOptions)), handles);
                ArchiveBlocks archive = new ArchiveBlocks(db, handles, options, cfOptions);
                try {
                    archive.checkLedgerFormat(path);
                } catch (RuntimeException refused) {
                    archive.close();
                    throw refused;
                }
                return archive;
            } catch (RocksDBException e) {
                handles.forEach(ColumnFamilyHandle::close);
                cfOptions.close();
                options.close();
                throw new IllegalStateException("Cannot open the archive ledger at " + path + ": " + e.getMessage(), e);
            }
        }

        long tipHeight() {
            return metaLong(KEY_TIP_HEIGHT);
        }

        /**
         * ADR-071 §7: a source written before the current ledger format is refused before any block is read, as the
         * node's own open and the cutover tools refuse it. A store with no block is new.
         */
        private void checkLedgerFormat(String path) {
            byte[] format;
            try {
                format = db.get(meta, KEY_LEDGER_FORMAT);
            } catch (RocksDBException e) {
                throw new IllegalStateException("Cannot read the archive ledger: " + e.getMessage(), e);
            }
            if (format != null || tipHeight() != 0) {
                AppLedgerStore.requireLedgerFormat(format, path);
            }
        }

        /** The lowest height whose block still carries its bodies and message ids. */
        long firstReplayableHeight() {
            return Math.max(metaLong(PRUNE_CURSOR.getBytes(StandardCharsets.UTF_8)),
                    metaLong(HISTORY_PRUNE_CURSOR.getBytes(StandardCharsets.UTF_8))) + 1;
        }

        /**
         * The hash of the source's block at {@code height}, from its header: a pruned body leaves the header, so this
         * answers at any height the source holds.
         */
        Optional<byte[]> blockHash(long height) {
            try {
                byte[] bytes = db.get(blocks, heightKey(height));
                return bytes == null ? Optional.empty()
                        : Optional.of(AppBlockCodec.blockHash(AppBlockCodec.deserialize(bytes)));
            } catch (RocksDBException e) {
                throw new IllegalStateException("Cannot read the archive ledger: " + e.getMessage(), e);
            }
        }

        /** Raw block CBOR for heights [from, to], stopping at the first missing block; none below the cursors. */
        List<byte[]> blockBytesRange(long from, long to) {
            List<byte[]> range = new ArrayList<>();
            if (from < firstReplayableHeight()) {
                return range;
            }
            try {
                for (long h = from; h <= to; h++) {
                    byte[] bytes = db.get(blocks, heightKey(h));
                    if (bytes == null) {
                        break;
                    }
                    range.add(bytes);
                }
            } catch (RocksDBException e) {
                throw new IllegalStateException("Cannot read the archive ledger: " + e.getMessage(), e);
            }
            return range;
        }

        private long metaLong(byte[] key) {
            try {
                byte[] value = db.get(meta, key);
                return value != null && value.length == Long.BYTES ? ByteBuffer.wrap(value).getLong() : 0L;
            } catch (RocksDBException e) {
                throw new IllegalStateException("Cannot read the archive ledger: " + e.getMessage(), e);
            }
        }

        @Override
        public void close() {
            handles.forEach(ColumnFamilyHandle::close);
            db.close();
            cfOptions.close();
            options.close();
        }
    }

    /**
     * Tip of a snapshot checkpoint and the column families it carries;
     * {@code blockHash} and {@code stateRoot} are null for an empty ledger.
     */
    record CheckpointTip(long height, byte[] blockHash, byte[] stateRoot, Map<String, byte[]> meta,
                         List<String> columnFamilies) {
        CheckpointTip {
            meta = Map.copyOf(meta);
            columnFamilies = List.copyOf(columnFamilies);
        }

        byte[] metaBytes(String key) {
            return meta.get(key);
        }

        String metaString(String key) {
            byte[] value = meta.get(key);
            return value != null ? new String(value, StandardCharsets.UTF_8) : null;
        }

        long metaLong(String key, long defaultValue) {
            byte[] value = meta.get(key);
            return value != null ? ByteBuffer.wrap(value).getLong() : defaultValue;
        }
    }

    /**
     * Integrity check after a restore: the tip block's recorded state-root must
     * equal the committed MPF root. A mismatch means a corrupt/partial snapshot.
     */
    boolean verifyIntegrity() {
        long tip = tipHeight();
        if (tip == 0) {
            return true; // empty ledger
        }
        byte[] committedRoot = stateRoot();
        byte[] tipBlockRoot = block(tip).map(AppBlock::stateRoot).orElse(null);
        return committedRoot != null && tipBlockRoot != null
                && java.util.Arrays.equals(committedRoot, tipBlockRoot);
    }

    /**
     * Strip message BODIES from finalized blocks in (pruneCursor, toHeight]
     * (retention / data-minimization, ADR 006 E4.4). Headers, message ids,
     * messages-root, state-root and finality certs are kept, so block hashes,
     * the prev-hash chain, inclusion proofs and evidence remain verifiable —
     * only the (large / possibly sensitive) payloads are dropped. With encrypted
     * bodies this is crypto-shredding.
     * <p>
     * Note: from-genesis catch-up past the prune horizon is no longer possible
     * (replay needs bodies) — new members onboard from a snapshot (E5.3).
     *
     * @return number of blocks pruned
     */
    int pruneBodiesBelow(long toHeight) {
        long from = pruneCursor() + 1;
        int pruned = 0;
        try {
            for (long h = from; h <= toHeight; h++) {
                byte[] bytes = db.get(blocksCf, heightKey(h));
                if (bytes == null) {
                    continue;
                }
                AppBlock block = AppBlockCodec.deserialize(bytes);
                boolean hasBodies = block.messages().stream().anyMatch(m -> m.getSize() > 0);
                if (hasBodies) {
                    AppBlock stripped = stripBodies(block);
                    try (WriteBatch batch = new WriteBatch();
                         WriteOptions writeOptions = new WriteOptions()) {
                        batch.put(blocksCf, heightKey(h), AppBlockCodec.serialize(stripped));
                        batch.put(metaCf, PRUNE_CURSOR.getBytes(StandardCharsets.UTF_8), longBytes(h));
                        db.write(writeOptions, batch);
                    }
                    pruned++;
                } else {
                    metaPutLong(PRUNE_CURSOR, h);
                }
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to prune app block bodies up to " + toHeight, e);
        }
        if (pruned > 0) {
            log.info("Pruned bodies from {} app block(s) up to height {}", pruned, toHeight);
        }
        return pruned;
    }

    private static final String HISTORY_PRUNE_CURSOR = "prune_history_cursor";

    /** The highest height whose message ids and outcome records were dropped (ADR-071 D9); 0 when none were. */
    public long historyPruneCursor() {
        return metaLong(HISTORY_PRUNE_CURSOR, 0L);
    }

    /**
     * The {@code prune-history} tier's history pruning (ADR-071 D9) for blocks in (cursor, toHeight]: drops each
     * block's message ids (the stored block keeps its header, roots and certificate, with no messages), the id → height
     * index rows, the topic and sender index rows, and the block's outcome records with their metadata and the lookup
     * rows that name them. The header's {@code messagesRoot} and the permanent per-block entry still commit to what
     * was dropped, so a proof issued earlier stays valid; the E2 dedupe set is never touched (D5). One atomic batch
     * per block, with the cursor.
     *
     * @return number of blocks pruned
     */
    int pruneHistoryBelow(long toHeight) {
        long from = historyPruneCursor() + 1;
        int pruned = 0;
        try {
            for (long h = from; h <= toHeight; h++) {
                byte[] bytes = db.get(blocksCf, heightKey(h));
                try (WriteBatch batch = new WriteBatch();
                     WriteOptions writeOptions = new WriteOptions()) {
                    if (bytes != null) {
                        AppBlock block = AppBlockCodec.deserialize(bytes);
                        byte[] heightBytes = longBytes(h);
                        int index = 0;
                        for (var message : block.messages()) {
                            byte[] id = message.getMessageId();
                            if (Arrays.equals(db.get(msgsCf, id), heightBytes)) {
                                batch.delete(msgsCf, id);
                            }
                            batch.delete(queryIndexCf, topicIndexKey(message.getTopic(), h, index));
                            batch.delete(queryIndexCf, senderIndexKey(message.getSender(), h, index));
                            index++;
                        }
                        stageOutcomePrune(batch, h);
                        if (!block.messages().isEmpty()) {
                            batch.put(blocksCf, heightKey(h), AppBlockCodec.serialize(withoutMessages(block)));
                        }
                        pruned++;
                    }
                    batch.put(metaCf, HISTORY_PRUNE_CURSOR.getBytes(StandardCharsets.UTF_8), longBytes(h));
                    db.write(writeOptions, batch);
                }
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to prune app history up to " + toHeight, e);
        }
        if (pruned > 0) {
            log.info("Pruned message ids and outcome records of {} app block(s) up to height {}", pruned, toHeight);
        }
        return pruned;
    }

    private void stageOutcomePrune(WriteBatch batch, long height) throws RocksDBException {
        byte[] prefix = ByteBuffer.allocate(9).put((byte) 'r').putLong(height).array();
        try (RocksIterator rows = db.newIterator(outcomesCf)) {
            for (rows.seek(prefix); rows.isValid() && startsWith(rows.key(), prefix); rows.next()) {
                OutcomeRecordV1 record = OutcomeRecordV1.decode(rows.value());
                byte[] indexKey = outcomeIndexKey(record.source(), record.lookupKey());
                if (Arrays.equals(db.get(outcomesCf, indexKey), encodePosition(record.height(), record.ordinal()))) {
                    batch.delete(outcomesCf, indexKey);
                }
                batch.delete(outcomesCf, rows.key());
            }
            rows.status();
        }
        batch.delete(outcomesCf, outcomeMetaKey(height));
    }

    private static AppBlock withoutMessages(AppBlock block) {
        return new AppBlock(block.version(), block.chainId(), block.height(),
                block.consensusContextDigest(), block.view(), block.prevHash(),
                block.l1Slot(), block.l1BlockHash(), block.timestamp(), block.messagesRoot(),
                block.stateRoot(), List.of(), block.proposer(), block.justification(), block.cert());
    }

    private static AppBlock stripBodies(AppBlock block) {
        List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> stripped =
                new ArrayList<>(block.messages().size());
        for (var message : block.messages()) {
            stripped.add(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.builder()
                    .version(message.getVersion())
                    .messageId(message.getMessageId())   // keep id → messages-root + inclusion still verify
                    .chainId(message.getChainId())
                    .topic(message.getTopic())
                    .sender(message.getSender())
                    .senderSeq(message.getSenderSeq())
                    .expiresAt(message.getExpiresAt())
                    .body(new byte[0])                    // drop the payload
                    .authScheme(message.getAuthScheme())
                    .authProof(new byte[0])
                    .build());
        }
        return new AppBlock(block.version(), block.chainId(), block.height(),
                block.consensusContextDigest(), block.view(), block.prevHash(),
                block.l1Slot(), block.l1BlockHash(), block.timestamp(), block.messagesRoot(),
                block.stateRoot(), stripped, block.proposer(), block.justification(), block.cert());
    }

    private static final byte[] SENDER_SEQ_PREFIX = "sender_seq_".getBytes(StandardCharsets.UTF_8);

    /**
     * Highest finalized sender-seq for a member key — the replay floor
     * (ADR app-layer/008.1 I1.2). 0 = sender never finalized a message.
     */
    long senderSeq(byte[] sender) {
        byte[] value = getMeta(senderSeqKey(sender));
        return value != null ? ByteBuffer.wrap(value).getLong() : 0L;
    }

    long observationSenderSeq(byte[] sender, String topic) {
        byte[] value = getMeta(senderSeqKey(sender, topic));
        return value == null ? 0 : ByteBuffer.wrap(value).getLong();
    }

    // Generic system inputs have independent replay domains. Proposal-time
    // certificates must never retire a member's pending effect/governance work.
    /** True when a topic's messages share their sender's ordinary replay domain (all but results and ticks). */
    static boolean ordinarySeqDomain(String topic) {
        return !ObservationTopics.RESULT.equals(topic) && !ObservationTopics.TICK.equals(topic);
    }

    static String senderSeqDomain(AppMessage message) {
        String topic = message.getTopic();
        return HexUtil.encodeHexString(message.getSender())
                + (ObservationTopics.RESULT.equals(topic) || ObservationTopics.TICK.equals(topic) ? topic : "");
    }

    long senderSeq(AppMessage message) {
        byte[] value = getMeta(senderSeqKey(message));
        return value == null ? 0 : ByteBuffer.wrap(value).getLong();
    }

    private static byte[] senderSeqKey(AppMessage message) {
        return senderSeqKey(message.getSender(), message.getTopic());
    }

    private static byte[] senderSeqKey(byte[] sender, String topic) {
        byte[] base = senderSeqKey(sender);
        if (!ObservationTopics.RESULT.equals(topic) && !ObservationTopics.TICK.equals(topic)) return base;
        byte[] domain = topic.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(base.length + domain.length).put(base).put(domain).array();
    }

    private static byte[] senderSeqKey(byte[] sender) {
        ByteBuffer buffer = ByteBuffer.allocate(SENDER_SEQ_PREFIX.length + sender.length);
        buffer.put(SENDER_SEQ_PREFIX).put(sender);
        return buffer.array();
    }

    /**
     * Whether {@code messageId} was finalized as far as this node can tell: in the E2 dedupe set (ADR-071 D5) or in
     * the id → height index. Admission uses it to drop envelopes already in a block; the {@code prune-history} tier
     * drops old index rows (D9), and the dedupe set covers every id a block could still carry.
     */
    boolean finalizedId(byte[] messageId) {
        return envelopeIdRetained(messageId) || messageHeight(messageId).isPresent();
    }

    /** Height the message id was finalized at, or empty if never included. */
    Optional<Long> messageHeight(byte[] messageId) {
        try {
            byte[] value = db.get(msgsCf, messageId);
            return value != null ? Optional.of(ByteBuffer.wrap(value).getLong()) : Optional.empty();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read message index", e);
        }
    }

    /**
     * True when {@code messageId} is in the E2 dedupe set (ADR-071 D5): a finalized id that no block may carry again,
     * kept until a block with {@code ts > expiresAt} is finalized (durable ids forever). This, not the id → height
     * index, is the consensus duplicate check.
     */
    boolean envelopeIdRetained(byte[] messageId) {
        try {
            return db.get(envelopeDedupeCf, dedupeIdKey(messageId)) != null;
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read the envelope dedupe set", e);
        }
    }

    /** The E2 dedupe set, id (hex) → expiresAt, in id order; for parity checks and diagnostics. */
    SortedMap<String, Long> envelopeDedupeSet() {
        SortedMap<String, Long> out = new TreeMap<>();
        try (RocksIterator iterator = db.newIterator(envelopeDedupeCf)) {
            for (iterator.seek(new byte[]{DEDUPE_ID}); iterator.isValid() && iterator.key()[0] == DEDUPE_ID;
                 iterator.next()) {
                out.put(HexUtil.encodeHexString(Arrays.copyOfRange(iterator.key(), 1, iterator.key().length)),
                        ByteBuffer.wrap(iterator.value()).getLong());
            }
        }
        return out;
    }

    private static byte[] dedupeIdKey(byte[] messageId) {
        return ByteBuffer.allocate(1 + messageId.length).put(DEDUPE_ID).put(messageId).array();
    }

    private static byte[] dedupeExpiryKey(long expiresAt, byte[] messageId) {
        return ByteBuffer.allocate(1 + Long.BYTES + messageId.length)
                .put(DEDUPE_EXPIRY).putLong(expiresAt).put(messageId).array();
    }

    /**
     * E2 (ADR-071 D5), staged with the block: drop every non-durable id with {@code expiresAt < ts(block)} (E1 now
     * refuses it in this and every later block), then add the block's ids, non-durable ones in expiry order and
     * durable ones without an expiry. The scan reads committed state only, and none of the block's own ids expire
     * at its own time (E1), so the two steps never touch the same key.
     */
    private void stageEnvelopeDedupe(WriteBatch batch, AppBlock block) throws RocksDBException {
        long ts = EnvelopeExpiry.blockSeconds(block.timestamp());
        try (RocksIterator iterator = db.newIterator(envelopeDedupeCf)) {
            for (iterator.seek(new byte[]{DEDUPE_EXPIRY}); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key[0] != DEDUPE_EXPIRY) {
                    break;
                }
                ByteBuffer parsed = ByteBuffer.wrap(key, 1, key.length - 1);
                long expiresAt = parsed.getLong();
                if (expiresAt >= ts) {
                    break;
                }
                byte[] messageId = new byte[parsed.remaining()];
                parsed.get(messageId);
                batch.delete(envelopeDedupeCf, key);
                batch.delete(envelopeDedupeCf, dedupeIdKey(messageId));
            }
            // An iterator that stopped on an I/O error is not the end of the set: fail the commit, prune nothing.
            iterator.status();
        }
        for (var message : block.messages()) {
            byte[] messageId = message.getMessageId();
            batch.put(envelopeDedupeCf, dedupeIdKey(messageId), longBytes(message.getExpiresAt()));
            if (!EnvelopeExpiry.durable(message.getTopic())) {
                batch.put(envelopeDedupeCf, dedupeExpiryKey(message.getExpiresAt(), messageId), new byte[0]);
            }
        }
    }

    Optional<MessageInclusionProof> messageInclusionProof(byte[] messageId) {
        return messageHeight(messageId)
                .flatMap(height -> blockMessage(height, messageId))
                .flatMap(lookup -> MessageInclusionProof.fromLookup(lookup, messageId));
    }

    /** Read a key from the committed authenticated-state backend. */
    public Optional<byte[]> stateGet(byte[] key) {
        long height = tipHeight();
        if (height == 0) {
            return Optional.empty();
        }
        return stateBackend.get(height, key);
    }

    /** Native inclusion/exclusion proof for a key against the committed root. */
    Optional<byte[]> stateProofWire(byte[] key) {
        long height = tipHeight();
        if (height == 0) {
            return Optional.empty();
        }
        return stateBackend.prove(height, key).map(proof -> proof.nativeProof());
    }

    Optional<byte[]> stateGetAtHeight(long height, byte[] root, byte[] key) {
        if (!rootMatchesHeight(height, root)) {
            return Optional.empty();
        }
        return stateBackend.get(height, key);
    }

    Optional<byte[]> stateProofWireAtHeight(long height, byte[] root, byte[] key) {
        if (!rootMatchesHeight(height, root)) {
            return Optional.empty();
        }
        return stateBackend.prove(height, key).map(proof -> proof.nativeProof());
    }

    private boolean rootMatchesHeight(long height, byte[] root) {
        return height > 0 && root != null
                && committedStateRoot(height).filter(blockRoot -> Arrays.equals(blockRoot, root)).isPresent();
    }

    Optional<StateProofEnvelope> stateProofEnvelope(String chainId, byte[] key) {
        CommittedStateSnapshot committed = captureCommittedState();
        return committed.height() > 0
                ? stateProofEnvelopeAtHeight(chainId, committed.height(), key)
                : Optional.empty();
    }

    Optional<StateProofEnvelope> stateProofEnvelopeAtHeight(
            String chainId,
            long height,
            byte[] key
    ) {
        if (height <= 0) {
            return Optional.empty();
        }
        return block(height).flatMap(block -> stateBackend.prove(height, key)
                .filter(proof -> Arrays.equals(proof.snapshot().stateRoot(), block.stateRoot()))
                .map(proof -> new StateProofEnvelope(
                        StateProofEnvelope.PROOF_SCHEMA_VERSION,
                        chainId,
                        AppBlockCodec.blockHash(block),
                        proof,
                        block.cert())));
    }

    /**
     * Atomically read the confirmed-anchor marker and its referenced app block.
     * Anchor metadata is written in one RocksDB batch; a snapshot prevents a
     * reader from combining fields from consecutive confirmations.
     */
    public Optional<ConfirmedAnchorSnapshot> confirmedAnchorSnapshot() {
        Snapshot snapshot = db.getSnapshot();
        try (ReadOptions readOptions = new ReadOptions().setSnapshot(snapshot)) {
            byte[] heightBytes = db.get(metaCf, readOptions,
                    "anchor_last_height".getBytes(StandardCharsets.UTF_8));
            byte[] blockHash = db.get(metaCf, readOptions,
                    "anchor_last_block_hash".getBytes(StandardCharsets.UTF_8));
            byte[] txBytes = db.get(metaCf, readOptions,
                    "anchor_last_tx".getBytes(StandardCharsets.UTF_8));
            byte[] slotBytes = db.get(metaCf, readOptions,
                    "anchor_last_slot".getBytes(StandardCharsets.UTF_8));
            if (heightBytes == null || heightBytes.length != Long.BYTES
                    || slotBytes == null || slotBytes.length != Long.BYTES
                    || blockHash == null || blockHash.length != 32
                    || txBytes == null || txBytes.length == 0) {
                return Optional.empty();
            }
            long height = ByteBuffer.wrap(heightBytes).getLong();
            long slot = ByteBuffer.wrap(slotBytes).getLong();
            if (height <= 0 || slot < 0) {
                return Optional.empty();
            }
            String transactionHash = new String(txBytes, StandardCharsets.UTF_8);
            if (transactionHash.isBlank()) {
                return Optional.empty();
            }
            byte[] blockBytes = db.get(blocksCf, readOptions, heightKey(height));
            if (blockBytes == null) {
                return Optional.empty();
            }
            AppBlock block = AppBlockCodec.deserialize(blockBytes);
            return Optional.of(new ConfirmedAnchorSnapshot(
                    height, blockHash, transactionHash, slot, block));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read confirmed app-chain anchor", e);
        } finally {
            db.releaseSnapshot(snapshot);
        }
    }

    public record ConfirmedAnchorSnapshot(
            long height, byte[] blockHash, String transactionHash, long l1Slot, AppBlock block) {
        public ConfirmedAnchorSnapshot {
            blockHash = blockHash.clone();
        }

        @Override
        public byte[] blockHash() {
            return blockHash.clone();
        }
    }

    record PrepareVoteLock(long view, byte[] blockHash) {
        PrepareVoteLock {
            if (view < 0 || blockHash == null || blockHash.length != 32) {
                throw new IllegalArgumentException("Invalid prepare-vote lock");
            }
            blockHash = blockHash.clone();
        }

        @Override
        public byte[] blockHash() {
            return blockHash.clone();
        }
    }

    /** Persisted at-most-one-prepare lock for one height and view. */
    Optional<PrepareVoteLock> prepareVoteLock(long height) {
        byte[] hash = getMeta(voteLockKey(height));
        byte[] encodedView = getMeta(voteLockViewKey(height));
        if (hash == null || encodedView == null || encodedView.length != Long.BYTES) {
            return Optional.empty();
        }
        return Optional.of(new PrepareVoteLock(ByteBuffer.wrap(encodedView).getLong(), hash));
    }

    void putVoteLock(long height, long view, byte[] blockHash) {
        try {
            try (WriteBatch batch = new WriteBatch();
                 WriteOptions options = new WriteOptions().setSync(true)) {
                batch.put(metaCf, voteLockKey(height), blockHash);
                batch.put(metaCf, voteLockViewKey(height),
                        ByteBuffer.allocate(Long.BYTES).putLong(view).array());
                db.write(options, batch);
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to persist vote lock at height " + height, e);
        }
    }

    /**
     * A member's vote lock and the proposer-signed envelope it voted for, in one synced batch (as
     * {@link #putVoteLockWithValue} does for a compact lock). ADR-073 D9: at tip 0 the envelope carries the consensus
     * context of the lock; a lock persisted without it would leave height-1 records that carry no context.
     */
    void putVoteLockWithEnvelope(long height, long view, byte[] blockHash, byte[] envelopeCbor) {
        Objects.requireNonNull(envelopeCbor, "envelopeCbor");
        checkMetaKeysWriteFault(Set.of(ConsensusRecordKeys.VOTE_LOCK + height,
                ConsensusRecordKeys.VOTE_LOCK_VIEW + height, ConsensusRecordKeys.VOTE_LOCK_ENVELOPE + height));
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            batch.put(metaCf, voteLockKey(height), blockHash);
            batch.put(metaCf, voteLockViewKey(height), ByteBuffer.allocate(Long.BYTES).putLong(view).array());
            batch.put(metaCf, voteLockEnvelopeKey(height), envelopeCbor);
            db.write(options, batch);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to persist vote lock and locked proposal at height " + height, e);
        }
    }

    /** ADR-070 D10: the full canonical bytes of the block a compact vote lock names, kept until the height commits. */
    static final String LOCKED_VALUE_PREFIX = "consensus_locked_value_";

    static String lockedValueKey(long height) {
        return LOCKED_VALUE_PREFIX + height;
    }

    /**
     * ADR-070 D10: the vote lock, the locked envelope (a member's; null for a leader, whose envelope is written after
     * its broadcast as today) and the full block bytes, in one synced batch. With no envelope, the batch deletes the
     * envelope key: a full envelope locked in an earlier view must never describe this lock (need-full answers).
     */
    void putVoteLockWithValue(long height, long view, byte[] blockHash, byte[] envelopeCbor, byte[] lockedValue) {
        Objects.requireNonNull(lockedValue, "lockedValue");
        Set<String> keys = new LinkedHashSet<>(List.of(lockedValueKey(height)));
        checkMetaKeysWriteFault(keys);
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            batch.put(metaCf, voteLockKey(height), blockHash);
            batch.put(metaCf, voteLockViewKey(height), ByteBuffer.allocate(Long.BYTES).putLong(view).array());
            if (envelopeCbor != null) {
                batch.put(metaCf, voteLockEnvelopeKey(height), envelopeCbor);
            } else {
                batch.delete(metaCf, voteLockEnvelopeKey(height));
            }
            batch.put(metaCf, lockedValueKey(height).getBytes(StandardCharsets.UTF_8), lockedValue);
            db.write(options, batch);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to persist vote lock and locked value at height " + height, e);
        }
    }

    /**
     * The original proposer-signed proposal ENVELOPE this member voted for
     * (ADR 008.2 §2.3) — re-gossiped to finish partial rounds after timeouts
     * or restarts. Stored alongside the vote-lock hash.
     */
    void putVoteLockEnvelope(long height, byte[] envelopeCbor) {
        checkMetaKeysWriteFault(Set.of(ConsensusRecordKeys.VOTE_LOCK_ENVELOPE + height));
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(metaCf, options, voteLockEnvelopeKey(height), envelopeCbor);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to persist locked proposal at height " + height, e);
        }
    }

    Optional<byte[]> voteLockEnvelope(long height) {
        return Optional.ofNullable(getMeta(voteLockEnvelopeKey(height)));
    }

    private static byte[] voteLockEnvelopeKey(long height) {
        return ConsensusRecordKeys.voteLockEnvelope(height);
    }

    private static byte[] voteLockViewKey(long height) {
        return ConsensusRecordKeys.voteLockView(height);
    }

    /**
     * Stage the removal of every per-height consensus record of {@code height} without reading: deletes of the exact
     * keys, and one range delete of each {@code <family><height>_} interval that holds that height's view-suffixed
     * records (no other height's key falls in it).
     */
    private void stageConsensusRecordDeletes(WriteBatch batch, long height) throws RocksDBException {
        for (byte[] key : ConsensusRecordKeys.exactKeys(height)) {
            batch.delete(metaCf, key);
        }
        for (byte[] prefix : ConsensusRecordKeys.suffixedPrefixes(height)) {
            batch.deleteRange(metaCf, prefix, ConsensusRecordKeys.upperBound(prefix));
        }
    }

    private final Object consensusRecordSweepLock = new Object();
    private int consensusRecordSweepFamily;
    private byte[] consensusRecordSweepResume;
    private long consensusRecordSweepCleaned;

    /**
     * One bounded step of the startup sweep that removes the per-height consensus records of committed heights
     * that commit-time removal never saw: records written before it existed, or carried in a ledger copied from
     * another node. Only heights at most {@code tip - RETAINED_HEIGHTS} are touched, so the open height's vote lock
     * and every record a reader can ask for stay. Each family is scanned once in key order from an in-memory
     * position; a height skipped because it was still recent is removed by a later commit. Safe to repeat.
     *
     * @param maxHeights the most heights cleaned by this step
     * @param maxKeys the most keys this step examines, whatever heights they name
     * @return true while families remain to be scanned
     */
    boolean sweepConsensusRecords(int maxHeights, int maxKeys) {
        if (maxHeights <= 0 || maxKeys <= 0) {
            throw new IllegalArgumentException("sweep bounds must be positive");
        }
        synchronized (consensusRecordSweepLock) {
            List<ConsensusRecordKeys.Family> families = ConsensusRecordKeys.SWEEP_FAMILIES;
            long bound = tipHeight() - ConsensusRecordKeys.RETAINED_HEIGHTS;
            TreeSet<Long> heights = new TreeSet<>();
            int[] visited = {0};
            try {
                while (consensusRecordSweepFamily < families.size()
                        && heights.size() < maxHeights && visited[0] < maxKeys) {
                    if (scanConsensusRecordFamily(families.get(consensusRecordSweepFamily), bound, heights,
                            maxHeights, visited, maxKeys)) {
                        consensusRecordSweepFamily++;
                        consensusRecordSweepResume = null;
                    }
                }
                if (!heights.isEmpty()) {
                    try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions()) {
                        for (long height : heights) {
                            stageConsensusRecordDeletes(batch, height);
                        }
                        db.write(options, batch);
                    }
                    consensusRecordSweepCleaned += heights.size();
                }
            } catch (RocksDBException failure) {
                throw new RuntimeException("Failed to sweep committed consensus records", failure);
            }
            boolean more = consensusRecordSweepFamily < families.size();
            if (!more && consensusRecordSweepCleaned > 0) {
                log.info("Removed the consensus records of {} committed app-chain height(s)",
                        consensusRecordSweepCleaned);
                consensusRecordSweepCleaned = 0;
            }
            return more;
        }
    }

    /** Collect collectible heights from one family within the step's budgets; true when the family is exhausted. */
    private boolean scanConsensusRecordFamily(ConsensusRecordKeys.Family family, long bound, TreeSet<Long> heights,
                                              int maxHeights, int[] visited, int maxKeys) throws RocksDBException {
        try (Slice upper = new Slice(family.upper());
             ReadOptions options = new ReadOptions().setIterateUpperBound(upper);
             RocksIterator iterator = db.newIterator(metaCf, options)) {
            byte[] resume = consensusRecordSweepResume;
            iterator.seek(resume != null ? resume : family.lower());
            if (resume != null && iterator.isValid() && Arrays.equals(iterator.key(), resume)) {
                iterator.next();
            }
            while (iterator.isValid() && heights.size() < maxHeights && visited[0] < maxKeys) {
                byte[] key = iterator.key();
                long height = ConsensusRecordKeys.height(family, key);
                if (height >= 1 && height <= bound) {
                    heights.add(height);
                }
                consensusRecordSweepResume = key;
                visited[0]++;
                iterator.next();
            }
            iterator.status();
            return !iterator.isValid();
        }
    }

    /**
     * Atomically commit a finalized block: block bytes (with cert), tip, message index, the frozen authenticated-state
     * update and everything already staged in {@code batch}, plus {@code metaWrites} (chain-governed membership, ADR
     * 008.3), in one durable batch. This is the one commit point of every block (ADR-076 D3): the state commit stages
     * its write record, when capture is on, into the same batch.
     */
    void commitBlock(AppBlock block, byte[] blockHash, StagedStateCommit stateCommit,
                     WriteBatch batch, List<GovernedMembership.MetaWrite> metaWrites) {
        Objects.requireNonNull(stateCommit, "stateCommit");
        validatePreparedStateCommit(block, stateCommit);
        try {
            stateCommit.stage(batch);
            stateCommitFaults.at(StateCommitFaultInjector.FaultPoint.BEFORE_LEDGER_STAGE);
            commitBlockWrites(block, blockHash, stateCommit.stateRoot(), batch, metaWrites);
        } catch (RuntimeException | Error failure) {
            try {
                stateCommit.commitFailed();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        stateCommit.durable();
    }

    /**
     * Tests only: replaces the stored tip block with {@code block}, which must be the same block (same height and hash)
     * with another certificate. Writes the block bytes only; nothing else of the commit changes.
     */
    void rewriteTipBlockForTesting(AppBlock block) {
        if (block.height() != tipHeight() || !Arrays.equals(AppBlockCodec.blockHash(block), tipHash())) {
            throw new IllegalArgumentException("not the tip block");
        }
        try (WriteOptions writeOptions = new WriteOptions().setSync(true)) {
            db.put(blocksCf, writeOptions, heightKey(block.height()), AppBlockCodec.serialize(block));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to rewrite the tip block", failure);
        }
    }

    private void validatePreparedStateCommit(AppBlock block, StagedStateCommit stateCommit) {
        long committedHeight = tipHeight();
        byte[] committedRoot = stateRoot();
        byte[] normalizedRoot = committedRoot != null ? committedRoot : new byte[32];
        StateCommitmentIdentity preparedIdentity = stateCommit.identity();
        if (preparedIdentity.schemaVersion() != stateCommitmentIdentity.schemaVersion()
                || !preparedIdentity.profile().equals(stateCommitmentIdentity.profile())
                || !Arrays.equals(preparedIdentity.genesisId(), stateCommitmentIdentity.genesisId())) {
            throw new IllegalArgumentException("prepared state commit belongs to another profile or genesis");
        }
        if (stateCommit.baseHeight() != committedHeight
                || !Arrays.equals(stateCommit.baseRoot(), normalizedRoot)) {
            throw new IllegalStateException("prepared state commit is stale");
        }
        if (stateCommit.targetHeight() != block.height()
                || block.height() != Math.addExact(committedHeight, 1)) {
            throw new IllegalArgumentException("prepared state commit target differs from block height");
        }
        if (!Arrays.equals(stateCommit.stateRoot(), block.stateRoot())) {
            throw new IllegalArgumentException("prepared state root differs from finalized block");
        }
    }

    private void commitBlockWrites(AppBlock block, byte[] blockHash, byte[] newStateRoot,
                                   WriteBatch batch,
                                   List<GovernedMembership.MetaWrite> metaWrites) {
        try {
            batch.put(metaCf, KEY_STATE_PROFILE,
                    stateCommitmentIdentity.profile().id().getBytes(StandardCharsets.US_ASCII));
            batch.put(metaCf, KEY_STATE_FINGERPRINT,
                    stateCommitmentIdentity.profile().formatFingerprint());
            batch.put(metaCf, KEY_STATE_GENESIS_ID, stateCommitmentIdentity.genesisId());
            for (GovernedMembership.MetaWrite write : metaWrites) {
                batch.put(metaCf, write.key().getBytes(StandardCharsets.UTF_8), write.value());
            }
            batch.put(blocksCf, heightKey(block.height()), AppBlockCodec.serialize(block));
            batch.put(metaCf, KEY_TIP_HEIGHT, longBytes(block.height()));
            batch.put(metaCf, KEY_TIP_HASH, blockHash);
            batch.put(metaCf, KEY_TIP_TIMESTAMP, longBytes(Math.max(0L, block.timestamp())));
            batch.put(metaCf, KEY_STATE_ROOT, newStateRoot);
            byte[] heightBytes = longBytes(block.height());
            int index = 0;
            Map<ByteBuffer, Long> senderMaxSeq = new LinkedHashMap<>();
            for (var message : block.messages()) {
                batch.put(msgsCf, message.getMessageId(), heightBytes);
                // Query index (ADR 006 E3.3): topic/sender -> message refs, same atomic batch
                batch.put(queryIndexCf, topicIndexKey(message.getTopic(), block.height(), index),
                        message.getMessageId());
                batch.put(queryIndexCf, senderIndexKey(message.getSender(), block.height(), index),
                        message.getMessageId());
                byte[] sender = message.getSender();
                if (sender != null && sender.length > 0 && message.getSenderSeq() > 0) {
                    senderMaxSeq.merge(ByteBuffer.wrap(senderSeqKey(message)), message.getSenderSeq(), Math::max);
                }
                index++;
            }
            stageEnvelopeDedupe(batch, block);
            // Per-sender replay floor (ADR 008.1 I1.2), same atomic batch. Max with
            // the committed value so the floor never regresses (db.get sees only
            // committed state — one write per sender per block avoids the
            // WriteBatch read-visibility trap).
            for (var seqEntry : senderMaxSeq.entrySet()) {
                byte[] key = seqEntry.getKey().array();
                byte[] committed = getMeta(key);
                long floor = Math.max(committed == null ? 0 : ByteBuffer.wrap(committed).getLong(), seqEntry.getValue());
                batch.put(metaCf, key, longBytes(floor));
            }
            // The per-height consensus records of a committed height are never read again (see
            // ConsensusRecordKeys); remove an older height's records atomically with this commit.
            long collectible = block.height() - ConsensusRecordKeys.RETAINED_HEIGHTS;
            if (collectible >= 1) {
                stageConsensusRecordDeletes(batch, collectible);
            }
            stateCommitFaults.at(StateCommitFaultInjector.FaultPoint.BEFORE_DURABLE_WRITE);
            try (WriteOptions writeOptions = new WriteOptions().setSync(true)) {
                db.write(writeOptions, batch);
            }
            stateCommitFaults.at(StateCommitFaultInjector.FaultPoint.AFTER_DURABLE_WRITE);
            verifyCommittedBlock(block, blockHash, newStateRoot);
            stateCommitFaults.at(StateCommitFaultInjector.FaultPoint.AFTER_COMMIT_VERIFICATION);
            log.info("App block committed: height={}, hash={}, msgs={}, stateRoot={}",
                    block.height(), com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(blockHash),
                    block.messages().size(),
                    com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(newStateRoot));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to commit app block " + block.height(), e);
        }
    }

    private void verifyCommittedBlock(AppBlock block, byte[] blockHash, byte[] stateRoot) {
        boolean blockMatches = block(block.height())
                .map(stored -> Arrays.equals(
                        AppBlockCodec.serialize(stored), AppBlockCodec.serialize(block)))
                .orElse(false);
        if (tipHeight() != block.height()
                || !Arrays.equals(tipHash(), blockHash)
                || !Arrays.equals(stateRoot(), stateRoot)
                || !blockMatches
                || stateBackend.snapshot(block.height())
                .filter(snapshot -> Arrays.equals(snapshot.stateRoot(), stateRoot))
                .isEmpty()) {
            throw new IllegalStateException(
                    "Atomic app block/state commit verification failed at height " + block.height());
        }
        verifyRetainedStateIdentity();
    }

    // ------------------------------------------------------------------
    // Effect outbox (ADR app-layer/010 F3): consensus-derived records,
    // committed atomically with the block; rebuildable by replay.
    // Key tags: 'r'+h(8BE)+ord(4BE) → record CBOR; 'n'+h(8BE) → count+root;
    //           'x'+h(8BE) → expiry bucket (12-byte entries);
    //           'c'+h(8BE)+ord(4BE) → incorporated outcome envelope.
    // ------------------------------------------------------------------

    private static final String FX_OPEN_COUNT = "fx_open_count";
    private static final String FX_EXPIRED_COUNT = "fx_expired_count";

    /**
     * Stage one block's effect writes into the commit batch (same atomicity as
     * the block). Pure writes — every read (bucket merges, open count) already
     * happened in {@link FxKernel#apply} at apply time.
     */
    void stageFx(WriteBatch batch, long height, FxKernel.Result fx) {
        if (fx == null || fx.isEmpty()) {
            return;
        }
        try {
            for (FxKernel.StagedEffect staged : fx.emitted()) {
                batch.put(fxRecordsCf,
                        fxRecordKey(staged.record().height(), staged.record().ordinal()),
                        staged.encoded());
            }
            if (!fx.emitted().isEmpty() && fx.effectsRoot() != null) {
                ByteBuffer meta = ByteBuffer.allocate(4 + fx.effectsRoot().length);
                meta.putInt(fx.emitted().size()).put(fx.effectsRoot());
                batch.put(fxRecordsCf, fxBlockMetaKey(height), meta.array());
            }
            for (var bucketPut : fx.bucketPuts().entrySet()) {
                batch.put(fxRecordsCf, fxExpiryKey(bucketPut.getKey()), bucketPut.getValue());
            }
            for (var result : fx.incorporated()) {
                batch.put(fxRecordsCf,
                        fxClosureKey(result.effectId().height(), result.effectId().ordinal()),
                        result.encodeEnvelope());
                // Runtime rows are disposable and may not exist on every
                // member. Removing these local indexes in the same commit as
                // the consensus closure prevents stale queue/backlog gauges.
                batch.delete(fxRuntimeCf,
                        fxQueueKey(result.effectId().height(), result.effectId().ordinal()));
                batch.delete(fxRuntimeCf,
                        fxResultReadyKey(result.effectId().height(), result.effectId().ordinal()));
            }
            if (fx.consumedExpiryBucket() >= 0) {
                batch.delete(fxRecordsCf, fxExpiryKey(fx.consumedExpiryBucket()));
            }
            batch.put(metaCf, FX_OPEN_COUNT.getBytes(StandardCharsets.UTF_8),
                    longBytes(fx.newOpenCount()));
            long expired = fx.incorporated().stream()
                    .filter(result -> result.outcome()
                            == EffectOutcome.EXPIRED)
                    .count();
            if (expired > 0) {
                batch.put(metaCf, FX_EXPIRED_COUNT.getBytes(StandardCharsets.UTF_8),
                        longBytes(fx.newExpiredCount()));
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to stage effect writes at height " + height, e);
        }
    }

    /** The kernel's consensus-tier read surface over this ledger — one adapter for all callers. */
    FxKernel.FxReader fxReader() {
        return new FxKernel.FxReader() {
            @Override
            public List<long[]> expiryBucket(long height) {
                return fxExpiryBucket(height);
            }

            @Override
            public Optional<EffectRecord> record(long height, int ordinal) {
                return fxRecord(height, ordinal);
            }

            @Override
            public boolean closed(long height, int ordinal) {
                return fxClosed(height, ordinal);
            }

            @Override
            public long openCount() {
                return fxOpenCount();
            }

            @Override
            public long expiredCount() {
                return fxExpiredCount();
            }
        };
    }

    // ------------------------------------------------------------------
    // Outcome records (ADR-059 addition 15, ADR-071 D2), CF app_outcomes:
    //   'r'+h(8BE)+ord(4BE)              → OutcomeRecordV1 bytes
    //   'm'+h(8BE)                       → [count, root]
    //   'i'+len(source)+source+lookupKey → [height, ordinal], the first record of that key
    // The root and count are also fields of the block's permanent entry; every row is kept.
    // ------------------------------------------------------------------

    /**
     * Stage one block's outcome rows into its commit batch. Reads only the index rows of this block's keys, to keep a
     * key's first record.
     */
    void stageOutcomes(WriteBatch batch, long height, OutcomeKernel.Result outcomes) {
        if (outcomes == null || outcomes.isEmpty()) {
            return;
        }
        try {
            Set<ByteBuffer> indexedThisBlock = new HashSet<>();
            for (OutcomeRecordV1 record : outcomes.records()) {
                batch.put(outcomesCf, outcomeRecordKey(record.height(), record.ordinal()), record.encode());
                byte[] indexKey = outcomeIndexKey(record.source(), record.lookupKey());
                if (indexedThisBlock.add(ByteBuffer.wrap(indexKey)) && db.get(outcomesCf, indexKey) == null) {
                    batch.put(outcomesCf, indexKey, encodePosition(record.height(), record.ordinal()));
                }
            }
            byte[] root = outcomes.root();
            int count = outcomes.count();
            batch.put(outcomesCf, outcomeMetaKey(height), CanonicalCborWriter.encode(writer ->
                    writer.writeArrayHeader(2).writeUint(count).writeBytes(root)));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to stage outcome rows at height " + height, e);
        }
    }

    /** The records committed at {@code height}, in ordinal order. */
    List<OutcomeRecordV1> outcomeRecordsAt(long height) {
        List<OutcomeRecordV1> records = new ArrayList<>();
        byte[] prefix = ByteBuffer.allocate(9).put((byte) 'r').putLong(height).array();
        try (RocksIterator iterator = db.newIterator(outcomesCf)) {
            for (iterator.seek(prefix); iterator.isValid() && startsWith(iterator.key(), prefix);
                    iterator.next()) {
                records.add(OutcomeRecordV1.decode(iterator.value()));
            }
        }
        return records;
    }

    /** The {@code (height, ordinal)} the index holds for a source and key. */
    Optional<long[]> outcomeIndex(String source, byte[] lookupKey) {
        try {
            byte[] position = db.get(outcomesCf, outcomeIndexKey(source, lookupKey));
            if (position == null) {
                return Optional.empty();
            }
            CanonicalCborReader reader = CanonicalCborReader.of(position);
            reader.expectArray(2);
            long height = reader.readUint();
            long ordinal = reader.readUint(OutcomeKeys.MAX_OUTCOMES_PER_BLOCK - 1L);
            reader.requireEnd();
            return Optional.of(new long[]{height, ordinal});
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read the outcome index", e);
        }
    }

    /**
     * The composed proof of a record against the state root at {@code rootHeight} (ADR-059 D14, R13, R28; ADR-071
     * D2: the record's block entry carries the list root). The store classifies every outcome; the REST route only
     * maps it:
     * <ul>
     *   <li>{@code NO_ROOT}: no committed block at {@code rootHeight}; {@code STATE_PRUNED}: its proofs are gone,
     *       including when they go mid-read;</li>
     *   <li>{@code NOT_INDEXED}: no index row for an id-only lookup, a height or ordinal outside the block, or a
     *       saved position that names another record;</li>
     *   <li>{@code NOT_IN_ROOT}: the requested root precedes the record.</li>
     * </ul>
     * The authenticated entry and its outcome count are read first, with the entry's proof in one backend operation.
     * A missing row that the entry says must exist is an integrity failure, raised as an
     * {@link IllegalStateException}. The proof keeps only the requested record and the hashes on its path.
     */
    /** Test seam: runs after a history read takes its first cursor, so a test can prune in between. */
    volatile Runnable afterHistoryCursorReadForTesting = () -> { };

    OutcomeProofLookup outcomeProof(String source, byte[] lookupKey, OptionalLong recordHeight,
                                    OptionalInt recordOrdinal, long rootHeight) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(lookupKey, "lookupKey");
        long tip = tipHeight();
        if (rootHeight < 1 || rootHeight > tip) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.NO_ROOT);
        }
        if (!stateRetained(rootHeight)) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.STATE_PRUNED);
        }
        long historyPrunedThrough = historyPruneCursor();
        afterHistoryCursorReadForTesting.run();
        boolean explicit = recordHeight.isPresent();
        long height;
        int ordinal;
        if (explicit) {
            height = recordHeight.getAsLong();
            ordinal = recordOrdinal.orElseThrow(() -> new IllegalArgumentException(
                    "a record height needs its ordinal"));
        } else {
            Optional<long[]> position = outcomeIndex(source, lookupKey);
            if (position.isEmpty()) {
                // In the prune-history tier a miss cannot tell an older record from none (ADR-071 D9). The cursor is
                // read again: a first prune may have dropped the row after the read above.
                return OutcomeProofLookup.of(historyPruneCursor() > 0
                        ? OutcomeProofLookup.Status.PRUNED : OutcomeProofLookup.Status.NOT_INDEXED);
            }
            height = position.get()[0];
            ordinal = (int) position.get()[1];
        }
        if (height < 1 || height > tip || ordinal < 0) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
        }
        if (historyPruned(height, historyPrunedThrough)) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.PRUNED);
        }
        if (rootHeight < height) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_IN_ROOT);
        }
        // The authenticated entry and its proof, read together.
        Optional<StateProof> entryProof = stateBackend.prove(rootHeight, FinalizedBlockMessageRootIndex.blockKey(
                height));
        if (entryProof.isEmpty()) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.STATE_PRUNED);
        }
        StateProof proven = entryProof.get();
        if (proven.value() == null) {
            throw new IllegalStateException("the state root at " + rootHeight + " holds no entry of block " + height);
        }
        FinalizedBlockMessageRootIndex.BlockRecord entry = FinalizedBlockMessageRootIndex.decode(proven.value());
        if (ordinal >= entry.outcomeCount()) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
        }
        Optional<byte[]> meta = outcomeMeta(height);
        if (meta.isEmpty()) {
            return missingRows(height, "metadata");
        }
        CanonicalCborReader metaReader = CanonicalCborReader.of(meta.get());
        metaReader.expectArray(2);
        int count = (int) metaReader.readUint(OutcomeKeys.MAX_OUTCOMES_PER_BLOCK);
        byte[] committedRoot = metaReader.readBytesExact(32);
        metaReader.requireEnd();
        if (count != entry.outcomeCount() || !Arrays.equals(committedRoot, entry.outcomesRoot())) {
            throw new IllegalStateException("outcome metadata does not match the entry of block " + height);
        }
        // Stream the block's rows: keep only the requested record and the path's hashes.
        ListCommitment.Streaming path = OutcomeKeys.streamingProof(count, ordinal);
        OutcomeRecordV1 record = null;
        int seen = 0;
        byte[] prefix = ByteBuffer.allocate(9).put((byte) 'r').putLong(height).array();
        try (RocksIterator rows = db.newIterator(outcomesCf)) {
            for (rows.seek(prefix); rows.isValid() && startsWith(rows.key(), prefix); rows.next()) {
                OutcomeRecordV1 each = OutcomeRecordV1.decode(rows.value());
                if (each.height() != height || each.ordinal() != seen || seen >= count) {
                    throw new IllegalStateException("non-contiguous outcome records at height " + height);
                }
                path.add(each.hash());
                if (seen == ordinal) {
                    record = each;
                }
                seen++;
            }
            rows.status();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read outcome records at height " + height, e);
        }
        if (seen != count) {
            return missingRows(height, "records");
        }
        if (!Arrays.equals(path.root(), committedRoot)) {
            throw new IllegalStateException("outcome records do not match their metadata at height " + height);
        }
        if (!record.source().equals(source) || !Arrays.equals(record.lookupKey(), lookupKey)) {
            if (!explicit) {
                throw new IllegalStateException("outcome index row for " + source
                        + " points at another record at " + height + "/" + ordinal);
            }
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
        }
        return OutcomeProofLookup.available(new OutcomeProof(record.encode(), count, path.path(), proven.value(),
                rootHeight, proven.snapshot().stateRoot(), proven.nativeProof()));
    }

    /**
     * Rows the entry says exist are missing: pruned by a history prune that ran during the read (ADR-071 D9), or else
     * the side store is damaged.
     */
    private OutcomeProofLookup missingRows(long height, String what) {
        if (historyPruned(height, historyPruneCursor())) {
            return OutcomeProofLookup.of(OutcomeProofLookup.Status.PRUNED);
        }
        throw new IllegalStateException("the entry of block " + height + " names outcome records without their"
                + " side-store " + what + "; rebuild app_outcomes by replay");
    }

    /** Whether a history prune through {@code prunedThrough} dropped block {@code height}'s outcome records. */
    private static boolean historyPruned(long height, long prunedThrough) {
        return height <= prunedThrough;
    }

    private Optional<byte[]> outcomeMeta(long height) {
        try {
            return Optional.ofNullable(db.get(outcomesCf, outcomeMetaKey(height)));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read outcome metadata at height " + height, e);
        }
    }

    private static byte[] outcomeRecordKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 'r').putLong(height).putInt(ordinal).array();
    }

    private static byte[] outcomeMetaKey(long height) {
        return ByteBuffer.allocate(9).put((byte) 'm').putLong(height).array();
    }

    private static byte[] outcomeIndexKey(String source, byte[] lookupKey) {
        byte[] id = source.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(2 + id.length + lookupKey.length).put((byte) 'i').put((byte) id.length).put(id)
                .put(lookupKey).array();
    }

    private static byte[] encodePosition(long height, int ordinal) {
        return CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(2).writeUint(height).writeUint(ordinal));
    }

    // ------------------------------------------------------------------
    // Generic observation consensus tier (ADR-037). These records are not
    // node-local worker state: every mutation is staged with the finalized
    // block and each logical record also has an authenticated-state leaf.
    // ------------------------------------------------------------------

    private static final byte[] OBS_ACTIVE_COUNT = new byte[]{'m', 'a'};
    private static final byte[] OBS_LAST_STAGED_HEIGHT = new byte[]{'m', 'v'};
    private static final byte[] OBS_OPEN_ROUND_COUNT = new byte[]{'m', 'o'};
    private static final byte[] OBS_HIGH_WATER_SLOT = new byte[]{'m', 'h'};
    static final String OBS_REBUILD_CANDIDATE = "observation_rebuild_candidate";
    private static final String OBS_INDEX_INSTALLING = "observation_index_installing";

    void requireObservationLedgerRunnable() {
        if (metaBytes(OBS_REBUILD_CANDIDATE) != null
                || Arrays.equals(metaBytes(OBS_INDEX_INSTALLING), new byte[]{1})) {
            throw new IllegalStateException("Observation index-repair artifact or interrupted install; not a runnable ledger");
        }
    }

    /** Offline only: crash-fenced, bounded copy of the derived consensus index CF. */
    void replaceObservationIndexesFrom(AppLedgerStore candidate) {
        metaPutBytesSync(OBS_INDEX_INSTALLING, new byte[]{1});
        try (WriteOptions options = new WriteOptions().setSync(true);
             WriteBatch batch = new WriteBatch();
             RocksIterator iterator = candidate.db.newIterator(candidate.observationsCf)) {
            // All observation index keys are in the ASCII-tag namespace.
            batch.deleteRange(observationsCf, new byte[]{0}, new byte[]{(byte) 0xff});
            db.write(options, batch);
            batch.clear();
            int pending = 0;
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                batch.put(observationsCf, iterator.key(), iterator.value());
                if (++pending == 16) {
                    db.write(options, batch);
                    batch.clear();
                    pending = 0;
                }
            }
            iterator.status();
            if (pending > 0) db.write(options, batch);
            verifyObservationIndexes();
            metaPutBytesSync(OBS_INDEX_INSTALLING, new byte[]{0});
        } catch (RocksDBException failure) {
            throw new RuntimeException("Observation index install interrupted; resume offline repair", failure);
        }
    }

    void stageObservations(WriteBatch batch, long height, ObservationKernel.Result result) {
        try {
            // Include even idle/disabled blocks in the same durable batch as the
            // ledger tip. A recreated CF must not pass a vacuous zero-count audit.
            batch.put(observationsCf, OBS_LAST_STAGED_HEIGHT, longBytes(height));
            if (result == null || result.isEmpty()) return;
            Map<ByteBuffer, Long> counterDeltas = new LinkedHashMap<>();
            for (ObservationSubscription subscription : result.subscriptions()) {
                ObservationSubscription prior = observationReader()
                        .subscription(subscription.subscriptionId()).orElse(null);
                if (prior != null && prior.status() == ObservationSubscriptionStatus.ACTIVE) {
                    adjustObservationCounters(counterDeltas, prior, -1);
                }
                byte[] openKey = observationOpenKey(subscription.subscriptionId());
                batch.delete(observationsCf, openKey);
                if (subscription.status() == ObservationSubscriptionStatus.ACTIVE) {
                    adjustObservationCounters(counterDeltas, subscription, 1);
                    if (subscription.nextDueAnchor() == 0) {
                        batch.put(observationsCf, openKey,
                                longBytes(subscription.nextRoundNumber()));
                    }
                }
                batch.put(observationsCf, observationSubscriptionKey(
                        subscription.subscriptionId()), subscription.encode());
            }
            for (var entry : counterDeltas.entrySet()) {
                byte[] key = entry.getKey().array();
                long count = Math.addExact(observationCounter(key), entry.getValue());
                if (count < 0) throw new IllegalStateException("Negative observation quota index");
                if (count == 0) batch.delete(observationsCf, key);
                else batch.put(observationsCf, key, longBytes(count));
            }
            for (ObservationRound round : result.rounds()) {
                batch.put(observationsCf, observationRoundKey(
                        round.subscriptionId(), round.roundNumber()), round.encode());
            }
            for (ObservationKernel.DueEntry due : result.dueDeletes()) {
                batch.delete(observationsCf, observationDueKey(due));
            }
            for (ObservationKernel.DueEntry due : result.dueAdds()) {
                batch.put(observationsCf, observationDueKey(due), new byte[0]);
            }
            for (ObservationResult observationResult : result.results()) {
                batch.put(observationsCf, observationResultKey(
                        observationResult.resultId()), observationResult.encode());
            }
            batch.put(observationsCf, OBS_ACTIVE_COUNT, longBytes(result.activeCount()));
            batch.put(observationsCf, OBS_OPEN_ROUND_COUNT, longBytes(result.openRoundCount()));
            if (result.highWaterSlot() >= 0) {
                batch.put(observationsCf, OBS_HIGH_WATER_SLOT, longBytes(result.highWaterSlot()));
            }
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to stage observation records", failure);
        }
    }

    ObservationKernel.Reader observationReader() {
        return new ObservationKernel.Reader() {
            @Override
            public Optional<ObservationSubscription> subscription(byte[] subscriptionId) {
                try {
                    byte[] encoded = db.get(observationsCf,
                            observationSubscriptionKey(subscriptionId));
                    return encoded == null ? Optional.empty()
                            : Optional.of(ObservationSubscription.decode(encoded));
                } catch (RocksDBException failure) {
                    throw new RuntimeException("Failed to read observation subscription", failure);
                }
            }

            @Override
            public Optional<ObservationRound> round(byte[] subscriptionId, long roundNumber) {
                try {
                    byte[] encoded = db.get(observationsCf,
                            observationRoundKey(subscriptionId, roundNumber));
                    return encoded == null ? Optional.empty()
                            : Optional.of(ObservationRound.decode(encoded));
                } catch (RocksDBException failure) {
                    throw new RuntimeException("Failed to read observation round", failure);
                }
            }

            @Override
            public List<ObservationKernel.DueEntry> dueAtOrBefore(
                    ObservationAnchorType anchorType, long anchor, int limit) {
                List<ObservationKernel.DueEntry> due = new ArrayList<>();
                byte[] prefix = new byte[]{'d', (byte) anchorType.code()};
                try (RocksIterator iterator = db.newIterator(observationsCf)) {
                    for (iterator.seek(prefix); iterator.isValid() && due.size() < limit;
                         iterator.next()) {
                        byte[] key = iterator.key();
                        if (key.length != 42 || key[0] != 'd'
                                || key[1] != (byte) anchorType.code()) {
                            break;
                        }
                        ByteBuffer decoded = ByteBuffer.wrap(key);
                        decoded.position(2);
                        long dueAnchor = decoded.getLong();
                        if (dueAnchor > anchor) {
                            break;
                        }
                        byte[] id = new byte[32];
                        decoded.get(id);
                        due.add(new ObservationKernel.DueEntry(anchorType, dueAnchor, id));
                    }
                }
                return due;
            }

            @Override
            public List<ObservationRound> openRounds(int limit) {
                List<ObservationRound> rounds = new ArrayList<>();
                try (RocksIterator iterator = db.newIterator(observationsCf)) {
                    for (iterator.seek(new byte[]{'o'}); iterator.isValid()
                            && rounds.size() < limit; iterator.next()) {
                        byte[] key = iterator.key();
                        if (key.length != 33 || key[0] != 'o') {
                            break;
                        }
                        byte[] id = Arrays.copyOfRange(key, 1, 33);
                        long number = ByteBuffer.wrap(iterator.value()).getLong();
                        ObservationRound round = round(id, number).orElseThrow(() ->
                                new IllegalStateException("Observation open index has no round"));
                        ObservationSubscription subscription = subscription(
                                round.subscriptionId()).orElseThrow(() ->
                                new IllegalStateException("Observation round has no subscription"));
                        if (subscription.status() == ObservationSubscriptionStatus.ACTIVE
                                && subscription.nextDueAnchor() == 0
                                && subscription.nextRoundNumber() == round.roundNumber()) {
                            rounds.add(round);
                        } else {
                            throw new IllegalStateException("Observation open index is inconsistent");
                        }
                    }
                }
                return rounds;
            }

            @Override public long activeCount() {
                return observationCounter(OBS_ACTIVE_COUNT);
            }

            @Override public long openRoundCount() {
                return observationCounter(OBS_OPEN_ROUND_COUNT);
            }

            @Override public long highWaterSlot() {
                return observationCounter(OBS_HIGH_WATER_SLOT);
            }

            @Override
            public long activeCount(byte[] definitionDigest) {
                return observationCounter(observationQuotaKey('t', definitionDigest));
            }

            @Override
            public long activeCount(String applicationId) {
                return observationCounter(observationQuotaKey('a',
                        applicationId.getBytes(StandardCharsets.UTF_8)));
            }
        };
    }

    private static byte[] observationQuotaKey(char kind, byte[] identity) {
        return ByteBuffer.allocate(1 + identity.length).put((byte) kind).put(identity).array();
    }

    private static byte[] observationOpenKey(byte[] subscriptionId) {
        return observationQuotaKey('o', fixedObservationId(subscriptionId));
    }

    private static void adjustObservationCounters(Map<ByteBuffer, Long> deltas,
                                                   ObservationSubscription subscription,
                                                   long delta) {
        deltas.merge(ByteBuffer.wrap(observationQuotaKey('t', subscription.definitionDigest())),
                delta, Math::addExact);
        deltas.merge(ByteBuffer.wrap(observationQuotaKey('a',
                subscription.applicationId().getBytes(StandardCharsets.UTF_8))),
                delta, Math::addExact);
    }

    private long observationCounter(byte[] key) {
        try {
            byte[] encoded = db.get(observationsCf, key);
            return encoded == null ? 0 : ByteBuffer.wrap(encoded).getLong();
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to read observation counter", failure);
        }
    }

    /** Read-only startup audit. Run with finalized-block writes stopped. */
    void verifyObservationIndexes() {
        if (tipHeight() > 0 && stateGet(ObservationKeys.profile()).isPresent()
                && observationCounter(OBS_LAST_STAGED_HEIGHT) != tipHeight()) {
            throw new IllegalStateException("Observation index height mismatch or missing watermark; rebuild by replay");
        }
        Map<ByteBuffer, Long> quotas = new LinkedHashMap<>();
        long active = 0;
        long open = 0;
        long due = 0;
        try (RocksIterator iterator = db.newIterator(observationsCf)) {
            for (iterator.seek(new byte[]{'s'}); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key[0] != 's') break;
                if (key.length != 33) throw new IllegalStateException("Invalid observation subscription key");
                byte[] encoded = iterator.value();
                ObservationSubscription subscription = ObservationSubscription.decode(encoded);
                requireObservationCommitment(ObservationKeys.subscription(subscription.subscriptionId()), encoded);
                if (!Arrays.equals(key, observationSubscriptionKey(subscription.subscriptionId()))) {
                    throw new IllegalStateException("Observation subscription key mismatch");
                }
                if (subscription.status() != ObservationSubscriptionStatus.ACTIVE) continue;
                active++;
                adjustObservationCounters(quotas, subscription, 1);
                if (subscription.nextDueAnchor() > 0) {
                    due++;
                    byte[] dueKey = observationDueKey(new ObservationKernel.DueEntry(
                            subscription.anchorType(), subscription.nextDueAnchor(), subscription.subscriptionId()));
                    byte[] indexed = db.get(observationsCf, dueKey);
                    if (indexed == null || indexed.length != 0) {
                        throw new IllegalStateException("Missing or invalid observation due index; rebuild by replay");
                    }
                } else {
                    open++;
                    byte[] number = db.get(observationsCf, observationOpenKey(subscription.subscriptionId()));
                    if (!Arrays.equals(number, longBytes(subscription.nextRoundNumber()))) {
                        throw new IllegalStateException("Missing observation open index; rebuild by replay");
                    }
                    ObservationRound round = observationReader().round(subscription.subscriptionId(),
                            subscription.nextRoundNumber()).orElseThrow(() ->
                            new IllegalStateException("Missing open observation round"));
                    requireObservationCommitment(ObservationKeys.round(round.subscriptionId(),
                            round.roundNumber()), round.encode());
                }
            }
            iterator.status();
            if (active != observationCounter(OBS_ACTIVE_COUNT)
                    || open != observationCounter(OBS_OPEN_ROUND_COUNT)
                    || open != observationPrefixCount('o') || due != observationPrefixCount('d')) {
                throw new IllegalStateException("Observation index counts mismatch; rebuild by replay");
            }
            for (var entry : quotas.entrySet()) {
                if (entry.getValue() != observationCounter(entry.getKey().array())) {
                    throw new IllegalStateException("Observation quota index mismatch; rebuild by replay");
                }
            }
            if (quotas.size() != observationPrefixCount('a') + observationPrefixCount('t')) {
                throw new IllegalStateException("Extraneous observation quota index");
            }
            Optional<byte[]> summary = stateGet(ObservationKeys.schedulerCounts());
            if (summary.isPresent() && !Arrays.equals(summary.get(),
                    ByteBuffer.allocate(16).putLong(active).putLong(open).array())) {
                throw new IllegalStateException("Observation scheduler commitment mismatch");
            }
            long highWater = observationCounter(OBS_HIGH_WATER_SLOT);
            Optional<byte[]> committedHighWater = stateGet(ObservationKeys.highWaterSlot());
            if (committedHighWater.isPresent() || highWater != 0) {
                requireObservationCommitment(ObservationKeys.highWaterSlot(), longBytes(highWater));
            }
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to audit observation indexes", failure);
        }
    }

    private void requireObservationCommitment(byte[] key, byte[] expected) {
        if (!Arrays.equals(stateGet(key).orElse(null), expected)) {
            throw new IllegalStateException("Observation record commitment mismatch; rebuild by replay");
        }
    }

    private long observationPrefixCount(char prefix) throws RocksDBException {
        long count = 0;
        try (RocksIterator iterator = db.newIterator(observationsCf)) {
            for (iterator.seek(new byte[]{(byte) prefix}); iterator.isValid()
                    && iterator.key()[0] == (byte) prefix; iterator.next()) count++;
            iterator.status();
        }
        return count;
    }

    private static byte[] observationSubscriptionKey(byte[] subscriptionId) {
        ByteBuffer key = ByteBuffer.allocate(33);
        key.put((byte) 's').put(fixedObservationId(subscriptionId));
        return key.array();
    }

    private static byte[] observationRoundKey(byte[] subscriptionId, long roundNumber) {
        if (roundNumber < 0) {
            throw new IllegalArgumentException("round number must be nonnegative");
        }
        ByteBuffer key = ByteBuffer.allocate(41);
        key.put((byte) 'r').put(fixedObservationId(subscriptionId)).putLong(roundNumber);
        return key.array();
    }

    private static byte[] observationDueKey(ObservationKernel.DueEntry due) {
        ByteBuffer key = ByteBuffer.allocate(42);
        key.put((byte) 'd').put((byte) due.anchorType().code())
                .putLong(due.dueAnchor()).put(due.subscriptionId());
        return key.array();
    }

    private static byte[] observationResultKey(byte[] resultId) {
        ByteBuffer key = ByteBuffer.allocate(33);
        key.put((byte) 'v').put(fixedObservationId(resultId));
        return key.array();
    }

    private static byte[] fixedObservationId(byte[] id) {
        if (id == null || id.length != 32) {
            throw new IllegalArgumentException("observation id must be 32 bytes");
        }
        return id;
    }

    record ObservationRuntimeEntry(byte[] key, byte[] value) {
        ObservationRuntimeEntry {
            key = key.clone();
            value = value.clone();
        }

        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
    }

    byte[] observationRuntimeGet(byte[] key) {
        try {
            return db.get(observationRuntimeCf, key);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to read observation runtime journal", failure);
        }
    }

    void observationRuntimePutSync(byte[] key, byte[] value) {
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(observationRuntimeCf, options, key, value);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to persist observation runtime journal", failure);
        }
    }

    void observationRuntimeWriteSync(List<ObservationRuntimeEntry> puts,
                                     List<byte[]> deletes) {
        try (WriteBatch batch = new WriteBatch();
             WriteOptions options = new WriteOptions().setSync(true)) {
            for (ObservationRuntimeEntry entry : puts) {
                batch.put(observationRuntimeCf, entry.key(), entry.value());
            }
            for (byte[] key : deletes) {
                batch.delete(observationRuntimeCf, key);
            }
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to update observation runtime journal", failure);
        }
    }

    void observationRuntimeDeleteSync(byte[] key) {
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.delete(observationRuntimeCf, options, key);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to delete observation runtime journal entry", failure);
        }
    }

    List<ObservationRuntimeEntry> observationRuntimeScan(byte[] prefix, int limit) {
        List<ObservationRuntimeEntry> entries = new ArrayList<>();
        try (RocksIterator iterator = db.newIterator(observationRuntimeCf)) {
            for (iterator.seek(prefix); iterator.isValid() && entries.size() < limit;
                 iterator.next()) {
                byte[] key = iterator.key();
                if (!startsWith(key, prefix)) {
                    break;
                }
                entries.add(new ObservationRuntimeEntry(key, iterator.value()));
            }
        }
        return entries;
    }

    Optional<EffectRecord> fxRecord(long height, int ordinal) {
        try {
            byte[] bytes = db.get(fxRecordsCf, fxRecordKey(height, ordinal));
            return bytes != null ? Optional.of(EffectRecord.decode(bytes)) : Optional.empty();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect record " + height + "/" + ordinal, e);
        }
    }

    /** Emission records in (height, ordinal) order starting at fromHeight. */
    List<EffectRecord> fxRecordsFrom(long fromHeight, int limit) {
        List<EffectRecord> records = new ArrayList<>();
        ByteBuffer seek = ByteBuffer.allocate(1 + 8);
        seek.put((byte) 'r').putLong(Math.max(0, fromHeight));
        try (RocksIterator iterator = db.newIterator(fxRecordsCf)) {
            for (iterator.seek(seek.array()); iterator.isValid() && records.size() < limit; iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 13 || key[0] != 'r') {
                    break;
                }
                records.add(EffectRecord.decode(iterator.value()));
            }
        }
        return records;
    }

    /** Expiry-bucket entries {@code (height, ordinal)} registered at this height. */
    List<long[]> fxExpiryBucket(long height) {
        try {
            return FxBucketCodec.decode(db.get(fxRecordsCf, fxExpiryKey(height)));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect expiry bucket " + height, e);
        }
    }

    /** True when a terminal outcome for this effect has been incorporated. */
    boolean fxClosed(long height, int ordinal) {
        try {
            return db.get(fxRecordsCf, fxClosureKey(height, ordinal)) != null;
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect closure " + height + "/" + ordinal, e);
        }
    }

    /** Incorporated outcome envelope, if any. */
    Optional<byte[]> fxClosure(long height, int ordinal) {
        try {
            return Optional.ofNullable(db.get(fxRecordsCf, fxClosureKey(height, ordinal)));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect closure " + height + "/" + ordinal, e);
        }
    }

    /** Per-block emission meta: {@code count(4BE) + effectsRoot(32)}, if the block emitted. */
    Optional<byte[]> fxBlockMeta(long height) {
        try {
            return Optional.ofNullable(db.get(fxRecordsCf, fxBlockMetaKey(height)));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect block meta " + height, e);
        }
    }

    /**
     * Build the composed effect proof against the state root at {@code height},
     * never against the current tip. The compact per-block metadata row is
     * retained after record pruning, so callers can distinguish NOT_FOUND
     * from PRUNED. All three roots (records, metadata, historical trie leaf)
     * are cross-checked before any proof is returned.
     */
    EffectProofLookup fxEffectProof(long height, int ordinal) {
        if (height <= 0 || ordinal < 0) {
            return EffectProofLookup.notFound(0);
        }
        Optional<byte[]> encodedMeta = fxBlockMeta(height);
        if (encodedMeta.isEmpty()) {
            // A retained authenticated leaf without its local lookup metadata
            // is corruption, not an ordinary 404.
            block(height).ifPresent(emissionBlock -> {
                if (stateGetAtHeight(height, emissionBlock.stateRoot(),
                        FxKeys.effectsRootKey(height))
                        .isPresent()) {
                    throw new IllegalStateException(
                            "Historical effect root exists without metadata at height " + height);
                }
            });
            return EffectProofLookup.notFound(0);
        }
        byte[] meta = encodedMeta.get();
        if (meta.length != 36) {
            throw new IllegalStateException("Malformed effect metadata at height " + height);
        }
        ByteBuffer metaBuffer = ByteBuffer.wrap(meta);
        int count = metaBuffer.getInt();
        byte[] committedEffectsRoot = new byte[32];
        metaBuffer.get(committedEffectsRoot);
        if (count <= 0 || count > FxKeys.MAX_EFFECTS_PER_BLOCK) {
            throw new IllegalStateException("Invalid effect count " + count + " at height " + height);
        }
        // The retained block metadata is sufficient to reject an ordinal
        // outside the committed emission range. Do this before consulting
        // historical block/trie material so pruning does not turn a provable
        // 404 into a node-local 410.
        if (ordinal >= count) {
            return EffectProofLookup.notFound(count);
        }

        AppBlock emissionBlock = block(height).orElse(null);
        if (emissionBlock == null) {
            return EffectProofLookup.pruned(count);
        }
        byte[] historicalStateRoot = emissionBlock.stateRoot();
        byte[] stateKey = FxKeys.effectsRootKey(height);
        byte[] trieValue = stateGetAtHeight(height, historicalStateRoot, stateKey)
                .orElseThrow(() -> new IllegalStateException(
                        "Historical state omits effect root at height " + height));
        if (!java.util.Arrays.equals(trieValue, committedEffectsRoot)) {
            throw new IllegalStateException("Effect metadata does not match historical state at height "
                    + height);
        }

        List<byte[]> hashes = new ArrayList<>(count);
        EffectRecord target = null;
        for (int i = 0; i < count; i++) {
            Optional<EffectRecord> candidate = fxRecord(height, i);
            if (candidate.isEmpty()) {
                return EffectProofLookup.pruned(count);
            }
            EffectRecord record = candidate.get();
            if (record.height() != height || record.ordinal() != i) {
                throw new IllegalStateException("Non-contiguous effect record at height "
                        + height + ", ordinal " + i);
            }
            if (i == ordinal) {
                target = record;
            }
            hashes.add(record.effectHash());
        }
        byte[] recomputedRoot = FxKeys.effectsRoot(hashes);
        if (!java.util.Arrays.equals(recomputedRoot, committedEffectsRoot)) {
            throw new IllegalStateException("Effect records do not match metadata root at height " + height);
        }

        byte[] stateProof = stateProofWireAtHeight(height, historicalStateRoot, stateKey)
                .orElseThrow(() -> new IllegalStateException(
                        "Historical effect-root proof unavailable at height " + height));
        EffectProof proof = new EffectProof(EffectProof.PROOF_VERSION,
                java.util.Objects.requireNonNull(target), count,
                FxKeys.effectsProof(hashes, ordinal), committedEffectsRoot,
                historicalStateRoot, stateProof);
        return EffectProofLookup.available(proof);
    }

    /** Committed count of open CHAIN effects. */
    long fxOpenCount() {
        return metaLong(FX_OPEN_COUNT, 0L);
    }

    /** Monotonic committed count of deterministic EXPIRED outcomes. */
    long fxExpiredCount() {
        return metaLong(FX_EXPIRED_COUNT, 0L);
    }

    private static byte[] fxRecordKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 'r').putLong(height).putInt(ordinal).array();
    }

    private static byte[] fxBlockMetaKey(long height) {
        return ByteBuffer.allocate(9).put((byte) 'n').putLong(height).array();
    }

    private static byte[] fxExpiryKey(long height) {
        return ByteBuffer.allocate(9).put((byte) 'x').putLong(height).array();
    }

    private static byte[] fxClosureKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 'c').putLong(height).putInt(ordinal).array();
    }

    // ------------------------------------------------------------------
    // Effect runtime tier (ADR-010 F3): node-local execution progress in
    // CF app_fx_runtime — plain puts, never in any root, disposable.
    // Key tags: 'o' → runtime owner identity;
    //           's'+h(8BE)+ord(4BE) → FxStatusRecord CBOR;
    //           'q'+h(8BE)+ord(4BE) → (empty) pending-queue row;
    //           'i'+h(8BE)+ord(4BE) → (empty) CHAIN result-ready row;
    //           'd'/'e'/'u' → dispatch/claim/result-injection scan cursors;
    //           'v' → runtime schema/index version.
    // Wall clock is FINE here — this is the execution plane.
    // ------------------------------------------------------------------

    private static final String FX_INTAKE_CURSOR = "fx_intake_cursor";
    private static final byte[] FX_RUNTIME_OWNER = new byte[]{'o'};
    private static final byte[] FX_RUNTIME_SCHEMA = new byte[]{'v'};
    private static final byte[] FX_RESULT_INJECTION_CURSOR = new byte[]{'u'};
    private static final byte[] FX_DISPATCH_CURSOR = new byte[]{'d'};
    private static final byte[] FX_CLAIM_CURSOR = new byte[]{'e'};
    private static final byte[] FX_RUNTIME_SCHEMA_V2 = new byte[]{2};
    private static final byte[] FX_RUNTIME_RANGE_START = new byte[]{0};
    private static final byte[] FX_RUNTIME_RANGE_END = new byte[]{(byte) 0xff};

    /** Result of binding the disposable execution tier to one executor identity. */
    record FxRuntimeBinding(boolean ownerChanged, boolean discardedState, String previousOwner) {
    }

    /** Current owner of the node-local execution tier, or null on a legacy/fresh ledger. */
    String fxRuntimeOwner() {
        try {
            byte[] value = db.get(fxRuntimeCf, FX_RUNTIME_OWNER);
            return value != null ? new String(value, StandardCharsets.UTF_8) : null;
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect runtime owner", e);
        }
    }

    /**
     * Bind node-local execution progress to {@code owner}. A copied snapshot,
     * a changed executor partition, or a pre-owner legacy runtime must never
     * inherit another worker's attempts, leases, submitted refs or cursor.
     * Reset is one synchronous cross-CF batch and deliberately leaves the
     * consensus-derived {@code app_fx_records} tier untouched.
     */
    FxRuntimeBinding bindFxRuntimeOwner(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 512) {
            throw new IllegalArgumentException("Effect runtime owner must be 1..512 characters");
        }
        String encodedOwner = "v1:" + owner.trim();
        String previous = fxRuntimeOwner();
        if (encodedOwner.equals(previous)) {
            return new FxRuntimeBinding(false, false, previous);
        }

        boolean hadRuntimeState = previous != null || fxIntakeCursor(-1) >= 0;
        if (!hadRuntimeState) {
            try (RocksIterator iterator = db.newIterator(fxRuntimeCf)) {
                iterator.seekToFirst();
                hadRuntimeState = iterator.isValid();
            }
        }
        try (WriteBatch batch = new WriteBatch();
             WriteOptions writeOptions = new WriteOptions().setSync(true)) {
            // All runtime keys use ASCII tags, hence this range covers the
            // whole disposable CF while allowing the owner put later in the
            // same ordered batch to survive the tombstone.
            batch.deleteRange(fxRuntimeCf, FX_RUNTIME_RANGE_START, FX_RUNTIME_RANGE_END);
            batch.delete(metaCf, FX_INTAKE_CURSOR.getBytes(StandardCharsets.UTF_8));
            batch.put(fxRuntimeCf, FX_RUNTIME_OWNER, encodedOwner.getBytes(StandardCharsets.UTF_8));
            db.write(writeOptions, batch);
            return new FxRuntimeBinding(true, hadRuntimeState, previous);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to bind/reset effect runtime owner", e);
        }
    }

    long fxIntakeCursor(long defaultValue) {
        return metaLong(FX_INTAKE_CURSOR, defaultValue);
    }

    void fxPutIntakeCursor(long height) {
        metaPutLong(FX_INTAKE_CURSOR, height);
    }

    void fxRuntimePutStatus(long height, int ordinal, FxStatusRecord status) {
        try {
            db.put(fxRuntimeCf, fxRuntimeStatusKey(height, ordinal), status.encode());
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write effect runtime status", e);
        }
    }

    /**
     * Atomically publish a local terminal, remove it from dispatch, and add it
     * to the durable result-ready index when a CHAIN outcome must be injected.
     */
    void fxRuntimeComplete(long height, int ordinal, FxStatusRecord status,
                           boolean resultReady) {
        try (WriteBatch batch = new WriteBatch();
             WriteOptions writeOptions = new WriteOptions()) {
            batch.put(fxRuntimeCf, fxRuntimeStatusKey(height, ordinal), status.encode());
            batch.delete(fxRuntimeCf, fxQueueKey(height, ordinal));
            if (resultReady) {
                batch.put(fxRuntimeCf, fxResultReadyKey(height, ordinal), new byte[0]);
            } else {
                batch.delete(fxRuntimeCf, fxResultReadyKey(height, ordinal));
            }
            db.write(writeOptions, batch);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to complete effect runtime transition", e);
        }
    }

    /**
     * One-time v1→v2 backfill for DONE CHAIN outcomes created before the
     * result-ready index existed. The marker is written only with the complete
     * rebuilt index, so a crash retries safely on startup.
     */
    void fxEnsureResultReadyIndex() {
        try {
            if (java.util.Arrays.equals(db.get(fxRuntimeCf, FX_RUNTIME_SCHEMA),
                    FX_RUNTIME_SCHEMA_V2)) {
                return;
            }
            // Clear any partial prior rebuild first. Chunk writes keep startup
            // memory bounded; the v2 marker remains the commit point. A crash
            // before it is published simply repeats this delete+rebuild.
            try (WriteBatch batch = new WriteBatch();
                 WriteOptions writeOptions = new WriteOptions().setSync(true)) {
                batch.deleteRange(fxRuntimeCf, new byte[]{'i'}, new byte[]{'j'});
                batch.delete(fxRuntimeCf, FX_RESULT_INJECTION_CURSOR);
                db.write(writeOptions, batch);
            }

            List<long[]> chunk = new ArrayList<>(10_000);
            try (RocksIterator iterator = db.newIterator(fxRuntimeCf)) {
                for (iterator.seek(new byte[]{'s'}); iterator.isValid(); iterator.next()) {
                    byte[] key = iterator.key();
                    if (key.length != 13 || key[0] != 's') {
                        break;
                    }
                    FxStatusRecord status = FxStatusRecord.decode(iterator.value());
                    if (status.status() != FxStatusRecord.DONE
                            || status.outcomeCode() == FxStatusRecord.OUTCOME_NONE) {
                        continue;
                    }
                    ByteBuffer position = ByteBuffer.wrap(key, 1, 12);
                    long height = position.getLong();
                    int ordinal = position.getInt();
                    EffectRecord record = fxRecord(height, ordinal).orElse(null);
                    if (record != null && record.result()
                            == ResultPolicy.CHAIN
                            && !fxClosed(height, ordinal)) {
                        chunk.add(new long[]{height, ordinal});
                        if (chunk.size() == 10_000) {
                            writeResultReadyChunk(chunk);
                            chunk.clear();
                        }
                    }
                }
            }
            if (!chunk.isEmpty()) {
                writeResultReadyChunk(chunk);
            }
            try (WriteBatch batch = new WriteBatch();
                 WriteOptions writeOptions = new WriteOptions().setSync(true)) {
                batch.put(fxRuntimeCf, FX_RUNTIME_SCHEMA, FX_RUNTIME_SCHEMA_V2);
                db.write(writeOptions, batch);
            }
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to rebuild effect result-ready index", e);
        }
    }

    private void writeResultReadyChunk(List<long[]> entries) throws RocksDBException {
        try (WriteBatch batch = new WriteBatch();
             WriteOptions writeOptions = new WriteOptions()) {
            for (long[] entry : entries) {
                batch.put(fxRuntimeCf,
                        fxResultReadyKey(entry[0], Math.toIntExact(entry[1])), new byte[0]);
            }
            db.write(writeOptions, batch);
        }
    }

    Optional<FxStatusRecord> fxRuntimeStatus(long height, int ordinal) {
        try {
            byte[] bytes = db.get(fxRuntimeCf, fxRuntimeStatusKey(height, ordinal));
            return bytes != null ? Optional.of(FxStatusRecord.decode(bytes)) : Optional.empty();
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect runtime status", e);
        }
    }

    void fxQueuePut(long height, int ordinal) {
        try {
            db.put(fxRuntimeCf, fxQueueKey(height, ordinal), new byte[0]);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write effect queue row", e);
        }
    }

    void fxQueueDelete(long height, int ordinal) {
        try {
            db.delete(fxRuntimeCf, fxQueueKey(height, ordinal));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to delete effect queue row", e);
        }
    }

    /** Queue rows in (height, ordinal) order — the runtime's work list. */
    List<long[]> fxQueueScan(int limit) {
        return fxQueueScanAfter(limit, null);
    }

    /**
     * At most {@code limit} queue rows strictly after {@code cursor}, wrapping
     * once to the head. This keeps work selection bounded without permanently
     * pinning it to the oldest ineligible prefix.
     */
    List<long[]> fxQueueScanAfter(int limit, long[] cursor) {
        List<long[]> entries = new ArrayList<>(Math.min(limit, 256));
        if (limit <= 0) {
            return entries;
        }
        try (RocksIterator iterator = db.newIterator(fxRuntimeCf)) {
            byte[] cursorKey = cursor != null
                    ? fxQueueKey(cursor[0], Math.toIntExact(cursor[1])) : null;
            iterator.seek(cursorKey != null ? cursorKey : new byte[]{'q'});
            if (cursorKey != null && iterator.isValid()
                    && java.util.Arrays.equals(iterator.key(), cursorKey)) {
                iterator.next(); // cursor is exclusive
            }
            collectPositionRows(iterator, entries, limit, null, (byte) 'q');
            if (cursorKey != null && entries.size() < limit) {
                iterator.seek(new byte[]{'q'});
                collectPositionRows(iterator, entries, limit, cursorKey, (byte) 'q');
            }
        }
        return entries;
    }

    private static void collectPositionRows(RocksIterator iterator, List<long[]> entries,
                                            int limit, byte[] inclusiveEnd, byte tag) {
        while (iterator.isValid() && entries.size() < limit) {
            byte[] key = iterator.key();
            if (key.length != 13 || key[0] != tag) {
                break;
            }
            if (inclusiveEnd != null
                    && java.util.Arrays.compareUnsigned(key, inclusiveEnd) > 0) {
                break;
            }
            ByteBuffer buffer = ByteBuffer.wrap(key, 1, 12);
            entries.add(new long[]{buffer.getLong(), buffer.getInt()});
            iterator.next();
        }
    }

    /** Every queue row; intended for memoized operational snapshots, not dispatch. */
    List<long[]> fxQueueScanAll() {
        return fxQueueScan(Integer.MAX_VALUE);
    }

    /** Durable local CHAIN outcomes awaiting incorporation, in chain order. */
    List<long[]> fxResultReadyScan() {
        return fxResultReadyScanAfter(Integer.MAX_VALUE, null);
    }

    /** Bounded, wrapping result-ready scan used by the fair injection loop. */
    List<long[]> fxResultReadyScanAfter(int limit, long[] cursor) {
        List<long[]> entries = new ArrayList<>(Math.min(limit, 256));
        if (limit <= 0) {
            return entries;
        }
        try (RocksIterator iterator = db.newIterator(fxRuntimeCf)) {
            byte[] cursorKey = cursor != null
                    ? fxResultReadyKey(cursor[0], Math.toIntExact(cursor[1])) : null;
            iterator.seek(cursorKey != null ? cursorKey : new byte[]{'i'});
            if (cursorKey != null && iterator.isValid()
                    && java.util.Arrays.equals(iterator.key(), cursorKey)) {
                iterator.next();
            }
            collectPositionRows(iterator, entries, limit, null, (byte) 'i');
            if (cursorKey != null && entries.size() < limit) {
                iterator.seek(new byte[]{'i'});
                collectPositionRows(iterator, entries, limit, cursorKey, (byte) 'i');
            }
        }
        return entries;
    }

    /** Last result-ready position visited by the fair injection scanner. */
    Optional<long[]> fxResultInjectionCursor() {
        try {
            byte[] value = db.get(fxRuntimeCf, FX_RESULT_INJECTION_CURSOR);
            if (value == null) {
                return Optional.empty();
            }
            if (value.length != Long.BYTES + Integer.BYTES) {
                throw new IllegalStateException("Malformed effect result injection cursor");
            }
            ByteBuffer buffer = ByteBuffer.wrap(value);
            return Optional.of(new long[]{buffer.getLong(), buffer.getInt()});
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect result injection cursor", e);
        }
    }

    void fxPutResultInjectionCursor(long height, int ordinal) {
        fxPutRuntimeCursor(FX_RESULT_INJECTION_CURSOR, height, ordinal,
                "effect result injection cursor");
    }

    Optional<long[]> fxDispatchCursor() {
        return fxRuntimeCursor(FX_DISPATCH_CURSOR, "effect dispatch cursor");
    }

    void fxPutDispatchCursor(long height, int ordinal) {
        fxPutRuntimeCursor(FX_DISPATCH_CURSOR, height, ordinal, "effect dispatch cursor");
    }

    Optional<long[]> fxClaimCursor() {
        return fxRuntimeCursor(FX_CLAIM_CURSOR, "effect claim cursor");
    }

    void fxPutClaimCursor(long height, int ordinal) {
        fxPutRuntimeCursor(FX_CLAIM_CURSOR, height, ordinal, "effect claim cursor");
    }

    private Optional<long[]> fxRuntimeCursor(byte[] key, String label) {
        try {
            byte[] value = db.get(fxRuntimeCf, key);
            if (value == null) {
                return Optional.empty();
            }
            if (value.length != Long.BYTES + Integer.BYTES) {
                throw new IllegalStateException("Malformed " + label);
            }
            ByteBuffer buffer = ByteBuffer.wrap(value);
            return Optional.of(new long[]{buffer.getLong(), buffer.getInt()});
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read " + label, e);
        }
    }

    private void fxPutRuntimeCursor(byte[] key, long height, int ordinal, String label) {
        byte[] value = ByteBuffer.allocate(Long.BYTES + Integer.BYTES)
                .putLong(height).putInt(ordinal).array();
        try {
            db.put(fxRuntimeCf, key, value);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write " + label, e);
        }
    }

    boolean fxResultReadyExists(long height, int ordinal) {
        try {
            return db.get(fxRuntimeCf, fxResultReadyKey(height, ordinal)) != null;
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect result-ready row", e);
        }
    }

    void fxResultReadyDelete(long height, int ordinal) {
        try {
            db.delete(fxRuntimeCf, fxResultReadyKey(height, ordinal));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to delete effect result-ready row", e);
        }
    }

    /**
     * Prune consensus-tier fx rows of RESOLVED effects below the horizon
     * (ADR-010 F3 retention; FX-M1/M2 review hardening). Prunable iff ALL of:
     * <ul>
     *   <li>resolved: a closure row exists (chain-recorded outcome), the
     *       runtime tier holds a local terminal, or the effect is
     *       {@code ResultPolicy.NONE} with NO runtime status at all (nothing
     *       will ever run it on this node — a live PENDING/RETRY/PARKED/
     *       QUARANTINED status is an obligation and blocks pruning);</li>
     *   <li>expiry-safe: {@code expiryHeight == 0} or {@code expiryHeight <=
     *       tip} — a record referenced by a FUTURE expiry bucket must survive
     *       until the deterministic sweep consumes that bucket, or the sweep
     *       hard-fails on the pruning node only (fork).</li>
     * </ul>
     *
     * @return number of effect records pruned
     */
    int fxPruneBelow(long horizon) {
        long tip = tipHeight();
        int pruned = 0;
        List<byte[]> deletions = new ArrayList<>();
        try (RocksIterator iterator = db.newIterator(fxRecordsCf)) {
            for (iterator.seek(new byte[]{'r'}); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 13 || key[0] != 'r') {
                    break;
                }
                ByteBuffer buffer = ByteBuffer.wrap(key, 1, 12);
                long height = buffer.getLong();
                int ordinal = buffer.getInt();
                if (height >= horizon) {
                    break; // ascending order — nothing further is below the horizon
                }
                Optional<FxStatusRecord> status = fxRuntimeStatus(height, ordinal);
                boolean resolved = fxClosed(height, ordinal)
                        || status.map(FxStatusRecord::locallyTerminal).orElse(false)
                        || (status.isEmpty()
                                && EffectRecord.decode(iterator.value()).result()
                                        == ResultPolicy.NONE);
                if (!resolved) {
                    continue;
                }
                long expiryHeight = EffectRecord.decode(iterator.value()).expiryHeight();
                if (expiryHeight > 0 && expiryHeight > tip) {
                    continue; // future expiry bucket still references this record
                }
                deletions.add(key.clone());
                deletions.add(fxClosureKey(height, ordinal));
                deletions.add(fxRuntimeStatusKey(height, ordinal));
                deletions.add(fxQueueKey(height, ordinal));
                deletions.add(fxResultReadyKey(height, ordinal));
                pruned++;
            }
        }
        if (!deletions.isEmpty()) {
            try (WriteBatch batch = new WriteBatch();
                 WriteOptions writeOptions = new WriteOptions()) {
                for (int i = 0; i < deletions.size(); i += 5) {
                    batch.delete(fxRecordsCf, deletions.get(i));
                    batch.delete(fxRecordsCf, deletions.get(i + 1));
                    batch.delete(fxRuntimeCf, deletions.get(i + 2));
                    batch.delete(fxRuntimeCf, deletions.get(i + 3));
                    batch.delete(fxRuntimeCf, deletions.get(i + 4));
                }
                db.write(writeOptions, batch);
            } catch (RocksDBException e) {
                throw new RuntimeException("Failed to prune effect records below " + horizon, e);
            }
        }
        return pruned;
    }

    /** Emission records of exactly one height (prefix-bounded — no tail scan). */
    List<EffectRecord> fxRecordsAt(long height) {
        List<EffectRecord> records = new ArrayList<>();
        ByteBuffer seek = ByteBuffer.allocate(9);
        seek.put((byte) 'r').putLong(height);
        try (RocksIterator iterator = db.newIterator(fxRecordsCf)) {
            for (iterator.seek(seek.array()); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 13 || key[0] != 'r'
                        || ByteBuffer.wrap(key, 1, 8).getLong() != height) {
                    break;
                }
                records.add(EffectRecord.decode(iterator.value()));
            }
        }
        return records;
    }

    /** Keys (height, ordinal) of OPEN effects up to {@code tip} — no value decode. */
    List<long[]> fxOpenRecordKeysUpTo(long tip) {
        List<long[]> keys = new ArrayList<>();
        try (RocksIterator iterator = db.newIterator(fxRecordsCf)) {
            for (iterator.seek(new byte[]{'r'}); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 13 || key[0] != 'r') {
                    break;
                }
                ByteBuffer buffer = ByteBuffer.wrap(key, 1, 12);
                long height = buffer.getLong();
                int ordinal = buffer.getInt();
                if (height > tip) {
                    break;
                }
                if (!fxClosed(height, ordinal)) {
                    keys.add(new long[]{height, ordinal});
                }
            }
        }
        return keys;
    }

    boolean fxQueueExists(long height, int ordinal) {
        try {
            return db.get(fxRuntimeCf, fxQueueKey(height, ordinal)) != null;
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read effect queue row", e);
        }
    }

    /** Runtime status rows in (height, ordinal) order: {@code [height, ordinal, record]}. */
    List<Object[]> fxRuntimeStatusScan(int limit) {
        List<Object[]> entries = new ArrayList<>(Math.min(limit, 256));
        try (RocksIterator iterator = db.newIterator(fxRuntimeCf)) {
            for (iterator.seek(new byte[]{'s'}); iterator.isValid() && entries.size() < limit;
                 iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 13 || key[0] != 's') {
                    break;
                }
                ByteBuffer buffer = ByteBuffer.wrap(key, 1, 12);
                entries.add(new Object[]{buffer.getLong(), buffer.getInt(),
                        FxStatusRecord.decode(iterator.value())});
            }
        }
        return entries;
    }

    /** Every status row; intended for memoized operational snapshots. */
    List<Object[]> fxRuntimeStatusScanAll() {
        return fxRuntimeStatusScan(Integer.MAX_VALUE);
    }

    private static byte[] fxRuntimeStatusKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 's').putLong(height).putInt(ordinal).array();
    }

    private static byte[] fxQueueKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 'q').putLong(height).putInt(ordinal).array();
    }

    private static byte[] fxResultReadyKey(long height, int ordinal) {
        return ByteBuffer.allocate(13).put((byte) 'i').putLong(height).putInt(ordinal).array();
    }

    // ------------------------------------------------------------------
    // Query surface (ADR 006 E3.3): topic/sender secondary indexes
    // ------------------------------------------------------------------

    /** {@code 't' + topicUtf8 + 0x00 + height(8BE) + index(4BE)} → messageId */
    private static byte[] topicIndexKey(String topic, long height, int index) {
        byte[] topicBytes = (topic != null ? topic : "").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(1 + topicBytes.length + 1 + 8 + 4);
        buffer.put((byte) 't').put(topicBytes).put((byte) 0).putLong(height).putInt(index);
        return buffer.array();
    }

    /** {@code 's' + sender(32B) + height(8BE) + index(4BE)} → messageId */
    private static byte[] senderIndexKey(byte[] sender, long height, int index) {
        byte[] senderBytes = sender != null ? sender : new byte[0];
        ByteBuffer buffer = ByteBuffer.allocate(1 + senderBytes.length + 8 + 4);
        buffer.put((byte) 's').put(senderBytes).putLong(height).putInt(index);
        return buffer.array();
    }

    List<MessageRef> messagesByTopic(
            String topic, long fromHeight, int limit) {
        byte[] topicBytes = (topic != null ? topic : "").getBytes(StandardCharsets.UTF_8);
        ByteBuffer prefixBuffer = ByteBuffer.allocate(1 + topicBytes.length + 1);
        prefixBuffer.put((byte) 't').put(topicBytes).put((byte) 0);
        return scanIndex(prefixBuffer.array(), fromHeight, limit);
    }

    List<MessageRef> messagesBySender(
            byte[] sender, long fromHeight, int limit) {
        ByteBuffer prefixBuffer = ByteBuffer.allocate(1 + sender.length);
        prefixBuffer.put((byte) 's').put(sender);
        return scanIndex(prefixBuffer.array(), fromHeight, limit);
    }

    private List<MessageRef> scanIndex(
            byte[] prefix, long fromHeight, int limit) {
        List<MessageRef> refs = new ArrayList<>();
        // Seek directly to (prefix, fromHeight) — height is big-endian, so
        // iteration order is ascending height/index.
        ByteBuffer seekBuffer = ByteBuffer.allocate(prefix.length + 8);
        seekBuffer.put(prefix).putLong(Math.max(0, fromHeight));
        try (RocksIterator iterator = db.newIterator(queryIndexCf)) {
            for (iterator.seek(seekBuffer.array()); iterator.isValid() && refs.size() < limit; iterator.next()) {
                byte[] key = iterator.key();
                if (!hasPrefix(key, prefix)) {
                    break;
                }
                ByteBuffer tail = ByteBuffer.wrap(key, prefix.length, 12);
                long height = tail.getLong();
                int index = tail.getInt();
                refs.add(new MessageRef(height, index,
                        com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(iterator.value())));
            }
        }
        return refs;
    }

    private static boolean hasPrefix(byte[] key, byte[] prefix) {
        if (key.length < prefix.length + 12) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (key[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** Generic long-valued meta entry (anchor markers etc.). */
    public long metaLong(String key, long defaultValue) {
        byte[] value = getMeta(key.getBytes(StandardCharsets.UTF_8));
        return value != null ? ByteBuffer.wrap(value).getLong() : defaultValue;
    }

    public void metaPutLong(String key, long value) {
        try {
            db.put(metaCf, key.getBytes(StandardCharsets.UTF_8), longBytes(value));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write app ledger meta " + key, e);
        }
    }

    /** Like {@link #metaPutLong}, but synced to disk before it returns (durable allocation marks). */
    void metaPutLongSync(String key, long value) {
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(metaCf, options, key.getBytes(StandardCharsets.UTF_8), longBytes(value));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write app ledger meta " + key, e);
        }
    }

    /** Atomically initialize a group of long-valued metadata entries. */
    void metaPutLongs(Map<String, Long> values) {
        metaPutAll(values, Map.of());
    }

    /**
     * Deterministic meta-write failure for the ADR-038 storage-failure tests, inert in production. Like
     * {@link StateCommitFaultInjector}, it exists because this final store is shared by value and RocksDB offers no
     * other way to fail one write on demand.
     */
    private volatile Runnable metaWriteFault = () -> { };

    /** Test seam, inert in production: runs before each tip height or hash read, which it may fail. */
    private volatile Runnable tipReadFault = () -> { };

    void injectTipReadFault(Runnable fault) {
        this.tipReadFault = fault != null ? fault : () -> { };
    }

    void injectMetaWriteFault(Runnable fault) {
        this.metaWriteFault = fault != null ? fault : () -> { };
    }

    /**
     * The keyed form of {@link #metaWriteFault} for the consensus storage-failure tests, inert in production: it
     * sees the keys of every batched or synchronous metadata write before the write and may throw to fail it.
     */
    private volatile Consumer<Set<String>> metaKeysWriteFault = keys -> { };

    void injectMetaKeysWriteFault(Consumer<Set<String>> fault) {
        this.metaKeysWriteFault = fault != null ? fault : keys -> { };
    }

    private void checkMetaKeysWriteFault(Set<String> keys) {
        metaKeysWriteFault.accept(Collections.unmodifiableSet(keys));
    }

    /** Atomically write a mixed group of long and byte-valued metadata. */
    public void metaPutAll(Map<String, Long> longValues, Map<String, byte[]> byteValues) {
        writeMetaGroup(longValues, byteValues, false);
    }

    /** Like {@link #metaPutAll}, but the write is synced to disk before this method returns. */
    void metaPutAllSync(Map<String, Long> longValues, Map<String, byte[]> byteValues) {
        writeMetaGroup(longValues, byteValues, true);
    }

    private void writeMetaGroup(Map<String, Long> longValues, Map<String, byte[]> byteValues, boolean sync) {
        Objects.requireNonNull(longValues, "longValues");
        Objects.requireNonNull(byteValues, "byteValues");
        if (longValues.isEmpty() && byteValues.isEmpty()) {
            return;
        }
        if (!sync) {
            // Sync writes bypass the unkeyed hook: its tests count the unsynced group writes they fail. The keyed
            // hook below sees every group write, synced or not.
            metaWriteFault.run();
        }
        Set<String> keys = new LinkedHashSet<>(longValues.keySet());
        keys.addAll(byteValues.keySet());
        checkMetaKeysWriteFault(keys);
        try (WriteBatch batch = new WriteBatch();
             WriteOptions writeOptions = new WriteOptions().setSync(sync)) {
            for (var entry : longValues.entrySet()) {
                batch.put(metaCf, entry.getKey().getBytes(StandardCharsets.UTF_8),
                        longBytes(entry.getValue()));
            }
            for (var entry : byteValues.entrySet()) {
                batch.put(metaCf, entry.getKey().getBytes(StandardCharsets.UTF_8),
                        Objects.requireNonNull(entry.getValue(), "metadata value"));
            }
            db.write(writeOptions, batch);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write app ledger metadata", e);
        }
    }

    /** Generic byte[] / UTF-8 string meta entries (anchor records etc.). */
    public byte[] metaBytes(String key) {
        return getMeta(key.getBytes(StandardCharsets.UTF_8));
    }

    void metaPutBytes(String key, byte[] value) {
        try {
            db.put(metaCf, key.getBytes(StandardCharsets.UTF_8), value);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to write app ledger meta " + key, e);
        }
    }

    void metaPutBytesSync(String key, byte[] value) {
        checkMetaKeysWriteFault(Set.of(key));
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.put(metaCf, options, key.getBytes(StandardCharsets.UTF_8), value);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to durably write app ledger meta " + key, e);
        }
    }

    void metaPutBytesAllSync(Map<String, byte[]> values) {
        if (values.isEmpty()) return;
        checkMetaKeysWriteFault(new LinkedHashSet<>(values.keySet()));
        try (WriteBatch batch = new WriteBatch(); WriteOptions options = new WriteOptions().setSync(true)) {
            for (var entry : values.entrySet()) {
                batch.put(metaCf, entry.getKey().getBytes(StandardCharsets.UTF_8),
                        Objects.requireNonNull(entry.getValue(), "metadata value"));
            }
            db.write(options, batch);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to durably write app ledger metadata", e);
        }
    }

    /** Deletes a meta entry without forcing it to disk (cleanup a crash may lose harmlessly). */
    void metaDelete(String key) {
        try {
            db.delete(metaCf, key.getBytes(StandardCharsets.UTF_8));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to delete app ledger meta " + key, e);
        }
    }

    void metaDeleteSync(String key) {
        try (WriteOptions options = new WriteOptions().setSync(true)) {
            db.delete(metaCf, options, key.getBytes(StandardCharsets.UTF_8));
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to durably delete app ledger meta " + key, e);
        }
    }

    /** Every meta key under {@code prefix}, in key order; values are not read. */
    List<String> metaKeys(String prefix) {
        byte[] keyPrefix = prefix.getBytes(StandardCharsets.UTF_8);
        List<String> keys = new ArrayList<>();
        try (RocksIterator iterator = db.newIterator(metaCf)) {
            for (iterator.seek(keyPrefix); iterator.isValid() && startsWith(iterator.key(), keyPrefix);
                 iterator.next()) {
                keys.add(new String(iterator.key(), StandardCharsets.UTF_8));
            }
            iterator.status();
            return keys;
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to scan app ledger metadata keys", failure);
        }
    }

    /**
     * ADR-068 §8 first start of a restored store, as one synchronous batch: remove the donor's records (meta keys
     * and its observation journal) and write this member's own from its sidecar. Either all of it reaches disk or
     * none.
     */
    void resyncReplace(Collection<String> metaDeletes, Map<String, byte[]> metaPuts,
                       Collection<byte[]> observationDeletes, List<ObservationRuntimeEntry> observationPuts) {
        try (WriteBatch batch = new WriteBatch();
             WriteOptions options = new WriteOptions().setSync(true)) {
            for (String key : metaDeletes) {
                batch.delete(metaCf, key.getBytes(StandardCharsets.UTF_8));
            }
            for (byte[] key : observationDeletes) {
                batch.delete(observationRuntimeCf, key);
            }
            for (Map.Entry<String, byte[]> entry : metaPuts.entrySet()) {
                batch.put(metaCf, entry.getKey().getBytes(StandardCharsets.UTF_8), entry.getValue());
            }
            for (ObservationRuntimeEntry entry : observationPuts) {
                batch.put(observationRuntimeCf, entry.key(), entry.value());
            }
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to replace the donor's records with this member's own", failure);
        }
    }

    Map<String, byte[]> metaEntries(String prefix, int limit) {
        if (prefix == null || prefix.isEmpty() || limit <= 0) {
            throw new IllegalArgumentException("invalid metadata prefix scan");
        }
        byte[] keyPrefix = prefix.getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> result = new LinkedHashMap<>();
        try (RocksIterator iterator = db.newIterator(metaCf)) {
            iterator.seek(keyPrefix);
            while (iterator.isValid() && startsWith(iterator.key(), keyPrefix)) {
                if (result.size() >= limit) {
                    throw new IllegalStateException("metadata prefix scan exceeds configured limit");
                }
                result.put(new String(iterator.key(), StandardCharsets.UTF_8), iterator.value());
                iterator.next();
            }
            iterator.status();
            return Map.copyOf(result);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to scan app ledger metadata", failure);
        }
    }

    Map<String, byte[]> metaEntriesAfter(String prefix, String afterExclusive, int limit) {
        if (prefix == null || prefix.isEmpty() || limit <= 0) {
            throw new IllegalArgumentException("invalid metadata prefix scan");
        }
        byte[] keyPrefix = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] cursor = afterExclusive == null ? null
                : afterExclusive.getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> result = new LinkedHashMap<>();
        try (RocksIterator iterator = db.newIterator(metaCf)) {
            iterator.seek(cursor != null ? cursor : keyPrefix);
            if (cursor != null && iterator.isValid()
                    && java.util.Arrays.equals(iterator.key(), cursor)) {
                iterator.next();
            }
            while (iterator.isValid() && startsWith(iterator.key(), keyPrefix)
                    && result.size() < limit) {
                result.put(new String(iterator.key(), StandardCharsets.UTF_8), iterator.value());
                iterator.next();
            }
            iterator.status();
            return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(result));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to page app ledger metadata", failure);
        }
    }

    public String metaString(String key) {
        byte[] value = metaBytes(key);
        return value != null ? new String(value, StandardCharsets.UTF_8) : null;
    }

    public void metaPutString(String key, String value) {
        metaPutBytes(key, value.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] getMeta(byte[] key) {
        try {
            return db.get(metaCf, key);
        } catch (RocksDBException e) {
            throw new RuntimeException("Failed to read app ledger meta", e);
        }
    }

    public record EpochSpoolEntry(byte[] key, byte[] value) {
        public EpochSpoolEntry {
            key = key.clone();
            value = value.clone();
        }

        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
    }

    public record EpochSpoolMutation(byte[] key, byte[] value) {
        public EpochSpoolMutation {
            key = key.clone();
            value = value != null ? value.clone() : null;
        }

        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value != null ? value.clone() : null; }

        public static EpochSpoolMutation put(byte[] key, byte[] value) {
            return new EpochSpoolMutation(key, Objects.requireNonNull(value, "value"));
        }

        public static EpochSpoolMutation delete(byte[] key) {
            return new EpochSpoolMutation(key, null);
        }
    }

    public byte[] epochSpoolGet(byte[] key) {
        try {
            return db.get(epochObservationsCf, Objects.requireNonNull(key, "key"));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to read epoch-observation spool", failure);
        }
    }

    public void epochSpoolWrite(List<EpochSpoolMutation> mutations) {
        if (mutations.isEmpty()) {
            return;
        }
        try (WriteBatch batch = new WriteBatch();
             WriteOptions options = new WriteOptions().setSync(true)) {
            for (EpochSpoolMutation mutation : mutations) {
                byte[] value = mutation.value();
                if (value == null) {
                    batch.delete(epochObservationsCf, mutation.key());
                } else {
                    batch.put(epochObservationsCf, mutation.key(), value);
                }
            }
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to update epoch-observation spool", failure);
        }
    }

    /** Stages one metadata value into a caller's batch (app-layer ADR-038, D8b rule 7). */
    public void stageMetaBytes(WriteBatch batch, String key, byte[] value) {
        Objects.requireNonNull(batch, "batch");
        try {
            batch.put(metaCf, key.getBytes(StandardCharsets.UTF_8), Objects.requireNonNull(value, "value"));
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to stage app ledger metadata", failure);
        }
    }

    /** Stages one long metadata value into a caller's batch (app-layer ADR-038, D8b rule 7). */
    public void stageMetaLong(WriteBatch batch, String key, long value) {
        stageMetaBytes(batch, key, longBytes(value));
    }

    /** Writes everything {@code stager} puts into one batch atomically and durably. */
    public void writeAtomically(Consumer<WriteBatch> stager) {
        Objects.requireNonNull(stager, "stager");
        try (WriteBatch batch = new WriteBatch();
             WriteOptions options = new WriteOptions().setSync(true)) {
            stager.accept(batch);
            db.write(options, batch);
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to write app ledger batch", failure);
        }
    }

    public void stageEpochSpoolMutations(WriteBatch batch, List<EpochSpoolMutation> mutations) {
        Objects.requireNonNull(batch, "batch");
        try {
            for (EpochSpoolMutation mutation : mutations) {
                byte[] value = mutation.value();
                if (value == null) {
                    batch.delete(epochObservationsCf, mutation.key());
                } else {
                    batch.put(epochObservationsCf, mutation.key(), value);
                }
            }
        } catch (RocksDBException failure) {
            throw new RuntimeException("Failed to stage epoch-observation mutations", failure);
        }
    }

    public List<EpochSpoolEntry> epochSpoolScan(byte[] prefix, int limit) {
        Objects.requireNonNull(prefix, "prefix");
        if (limit <= 0) {
            return List.of();
        }
        List<EpochSpoolEntry> result = new ArrayList<>(Math.min(limit, 256));
        try (RocksIterator iterator = db.newIterator(epochObservationsCf)) {
            for (iterator.seek(prefix); iterator.isValid() && result.size() < limit;
                 iterator.next()) {
                byte[] key = iterator.key();
                if (!plainPrefix(key, prefix)) {
                    break;
                }
                result.add(new EpochSpoolEntry(key, iterator.value()));
            }
        }
        return List.copyOf(result);
    }

    private static boolean plainPrefix(byte[] key, byte[] prefix) {
        if (key.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (key[index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] voteLockKey(long height) {
        return ConsensusRecordKeys.voteLock(height);
    }

    private static byte[] heightKey(long height) {
        return longBytes(height);
    }

    private static byte[] longBytes(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    private static void closeHandlesAfterFailedOpen(
            Throwable primary,
            List<ColumnFamilyHandle> handles,
            DBOptions options
    ) {
        for (ColumnFamilyHandle handle : handles) {
            try {
                handle.close();
            } catch (Throwable closeFailure) {
                primary.addSuppressed(closeFailure);
            }
        }
        try {
            options.close();
        } catch (Throwable closeFailure) {
            primary.addSuppressed(closeFailure);
        }
    }

    private void closeDatabaseAfterFailedInitialization(Throwable primary) {
        for (ColumnFamilyHandle handle : cfHandles) {
            try {
                handle.close();
            } catch (Throwable closeFailure) {
                primary.addSuppressed(closeFailure);
            }
        }
        try {
            db.close();
        } catch (Throwable closeFailure) {
            primary.addSuppressed(closeFailure);
        }
        try {
            dbOptions.close();
        } catch (Throwable closeFailure) {
            primary.addSuppressed(closeFailure);
        }
    }

    @Override
    public void close() {
        Throwable closeFailure = null;
        StateHistoryFolder folder = stateHistoryFolder;
        if (folder != null) {
            try {
                // The folder is joined first: its retention reads the stores back before it deletes, so it stops
                // before the uploader closes them (ADR-076 D6, D7, H6).
                folder.close();
            } catch (Throwable failure) {
                closeFailure = mergeCloseFailure(closeFailure, failure);
            }
        }
        StateHistoryUploader uploader = stateHistoryUploader;
        if (uploader != null) {
            try {
                // The uploader stops and closes its stores before the sealer and the queue (ADR-076 D6).
                uploader.close();
            } catch (Throwable failure) {
                closeFailure = mergeCloseFailure(closeFailure, failure);
            }
        }
        StateHistorySealer sealer = stateHistorySealer;
        if (sealer != null) {
            try {
                // The sealer is joined before the queue and the ledger close (ADR-076 D6, H6).
                sealer.close();
            } catch (Throwable failure) {
                closeFailure = mergeCloseFailure(closeFailure, failure);
            }
        }
        StateHistoryQueue history = stateHistory;
        if (history != null) {
            try {
                // Its timer is joined before the ledger closes (ADR-076 D6).
                history.close();
            } catch (Throwable failure) {
                closeFailure = mergeCloseFailure(closeFailure, failure);
            }
        }
        try {
            stateBackend.close();
        } catch (Throwable failure) {
            closeFailure = mergeCloseFailure(closeFailure, failure);
        }
        for (ColumnFamilyHandle handle : cfHandles) {
            try {
                handle.close();
            } catch (Throwable failure) {
                closeFailure = mergeCloseFailure(closeFailure, failure);
            }
        }
        try {
            db.close();
        } catch (Throwable failure) {
            closeFailure = mergeCloseFailure(closeFailure, failure);
        }
        try {
            dbOptions.close();
        } catch (Throwable failure) {
            closeFailure = mergeCloseFailure(closeFailure, failure);
        }
        if (closeFailure instanceof Error error) {
            throw error;
        }
        if (closeFailure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (closeFailure != null) {
            throw new IllegalStateException("App ledger close failed", closeFailure);
        }
    }

    /** Close every native resource while preserving the strongest failure. */
    private static Throwable mergeCloseFailure(Throwable aggregate, Throwable next) {
        return LifecycleFailures.merge(aggregate, next);
    }
}
