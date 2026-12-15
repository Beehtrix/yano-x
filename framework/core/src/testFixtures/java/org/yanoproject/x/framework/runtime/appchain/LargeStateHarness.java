package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * ADR-071 M0 (T1, T15): applies blocks through the production commit path ({@code SystemInputKernel}, the MPF backend
 * on RocksDB, the parallel flush at {@code threads}) to a store on disk that survives the run, and reads what a block
 * costs: the MPF cost counters, the node cache, disk use and compaction. It signs nothing and runs no consensus:
 * envelopes carry zero signatures, which {@code apply} never re-verifies, as in {@link StateMachineConformance}.
 */
public final class LargeStateHarness implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LargeStateHarness.class);
    private static final Pattern CUMULATIVE_COMPACTION =
            Pattern.compile("Cumulative compaction: ([0-9.]+) GB write, [0-9.]+ MB/s write, ([0-9.]+) GB read");

    private final Path dir;
    private final String chainId;
    private final Map<String, String> settings;
    private final AppChainConsensusProfile profile;
    private final StateCommitmentIdentity identity;
    private final String member;
    private final byte[] sender;
    private final int maxBlockMessages;
    private final ParallelExecution parallel;
    private final AppLedgerStore store;
    private long senderSeq;
    private long entriesCounted;
    private long entriesCountedThrough;

    private LargeStateHarness(Path dir, String chainId, Map<String, String> settings, int threads,
                              int maxBlockMessages) {
        this.dir = dir;
        this.chainId = chainId;
        // The conformance identity (MPF, a genesis id of the chain id) unless the settings select one.
        this.settings = StateMachineConformance.conformanceSettings(settings, chainId);
        this.maxBlockMessages = maxBlockMessages;
        this.member = "11".repeat(32);
        // The harness's single member is the chain's fixed proposer (ADR-073 D9 binds it in the profile).
        this.profile = StateMachineConformance.profileFor(chainId, this.settings, member, maxBlockMessages);
        this.identity = StateCommitmentIdentity.fromSettings(this.settings);
        this.sender = HexFormat.of().parseHex(member);
        this.parallel = threads == 0 ? ParallelExecution.SERIAL : new ParallelExecution(threads);
        this.store = new AppLedgerStore(dir.toString(), log, identity);
        store.useParallelExecution(parallel);
        store.mpfNodeCacheMaxBytes(MpfNodeCache.maxBytes(this.settings));
        new ConsensusProfileGuard(profile).verifyRetained(store, chainId);
        new StateCommitmentGuard(identity).verifyRetained(store, chainId);
        // Envelope sequence numbers continue across a reopen: one per message ever applied is enough for uniqueness.
        this.senderSeq = store.tipHeight() * (long) maxBlockMessages;
    }

    /** Opens (or creates) the store at {@code dir}. */
    public static LargeStateHarness open(Path dir, String chainId, Map<String, String> settings, int threads,
                                         int maxBlockMessages) {
        return new LargeStateHarness(dir, chainId, settings, threads, maxBlockMessages);
    }

    /**
     * Copies the store at {@code source} to {@code target} as a RocksDB checkpoint (hard-linked files where the file
     * system allows), so one prefilled fixture serves many runs.
     */
    public static void checkpoint(Path source, Path target, String chainId, Map<String, String> settings,
                                  int maxBlockMessages) {
        try (LargeStateHarness harness = open(source, chainId, settings, 0, maxBlockMessages)) {
            harness.store.createSnapshot(target.toString());
        }
    }

    /** A machine of {@code provider} over this store, initialized as a node would. */
    public AppStateMachine machine(AppStateMachineProvider provider) {
        AppStateMachine machine = provider.create(
                StateMachineConformance.contextFor(chainId, settings, profile, identity, member));
        machine.init(StateMachineConformance.readerFor(store), new AppChainInfo(chainId, member, 1));
        return machine;
    }

    public long tipHeight() {
        return store.tipHeight();
    }

    public byte[] stateRoot() {
        byte[] root = store.stateRoot();
        return root != null ? root : new byte[32];
    }

    public Optional<byte[]> get(byte[] key) {
        return store.stateGet(key);
    }

    /**
     * Applies and commits the next block, of {@code messages} in order, at {@code timestampMs}; returns its state
     * root.
     */
    public byte[] apply(AppStateMachine machine, List<StateMachineConformance.CorpusMessage> messages,
                        long timestampMs) {
        if (messages.isEmpty() || messages.size() > maxBlockMessages) {
            throw new IllegalArgumentException("a block holds 1 to " + maxBlockMessages + " messages");
        }
        long height = store.tipHeight() + 1;
        long expiresAt = 4_000_000_000L; // as the conformance harness: never expires
        List<AppMessage> envelopes = new ArrayList<>(messages.size());
        for (StateMachineConformance.CorpusMessage message : messages) {
            long sequence = ++senderSeq;
            byte[] body = message.body();
            envelopes.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(chainId, message.topic(), sender, sequence, expiresAt,
                            body))
                    .chainId(chainId)
                    .topic(message.topic())
                    .sender(sender)
                    .senderSeq(sequence)
                    .expiresAt(expiresAt)
                    .body(body)
                    .authScheme(AuthScheme.ED25519.getValue())
                    .authProof(new byte[64])
                    .build());
        }
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, chainId, height, store.tipHash(), 0, new byte[0],
                timestampMs, AppBlockCodec.messagesRoot(envelopes), new byte[32], envelopes, sender,
                FinalityCert.empty());
        TopicRegistryKernel topics = TopicRegistryKernel.forChain(chainId, settings,
                () -> HexFormat.of().formatHex(identity.digest()), new MemberGroup(Set.of(member), 1),
                profile.maxMessageBytes(), maxBlockMessages);
        SystemInputKernel kernel = new SystemInputKernel(EffectsSettings.fromSettings(settings),
                new ConsensusProfileGuard(profile), new ObservationProfileGuard(ObservationProfileV1.disabled()),
                null, topics);
        return FxBlockApplier.applyAndCommit(store, kernel, machine, block, ParallelBlockExecution.OFF)
                .block().stateRoot();
    }

    /**
     * ADR-071 D9: prunes trie versions below {@code retainFrom}, keeping the versions of {@code pinned} anchored
     * heights; returns the deleted node count.
     */
    public int pruneTrieVersions(long retainFrom, long[] pinned) {
        return store.pruneStateProofsBefore(retainFrom, null, pinned, StorageTierSettings.DEFAULT_MARK_THREADS);
    }

    /** ADR-071 D9: strips message bodies through {@code height} (the {@code prune-history} tier). */
    public int pruneBodies(long height) {
        return store.pruneBodiesBelow(height);
    }

    /** ADR-071 D9: drops message ids and outcome records through {@code height} (the {@code prune-history} tier). */
    public int pruneHistory(long height) {
        return store.pruneHistoryBelow(height);
    }

    /** The oldest height whose trie version is in the window. */
    public long oldestProvableHeight() {
        return store.stateBackend().oldestProvableHeight();
    }

    /**
     * The live keys of the tip's trie (ADR-071 I7): the per-block entries, which grow by one per block, and every
     * other key, which should plateau. Walks the whole trie, so it costs a pass over the live state. Entries are never
     * deleted, so each call reads only the entries of the blocks applied since the previous one.
     */
    public LiveKeys liveKeys() {
        long total = store.liveMpfKeyCount();
        long tip = store.tipHeight();
        for (long height = entriesCountedThrough + 1; height <= tip; height++) {
            if (store.stateGet(FinalizedBlockMessageRootIndex.blockKey(height)).isPresent()) {
                entriesCounted++;
            }
        }
        entriesCountedThrough = tip;
        return new LiveKeys(entriesCounted, total - entriesCounted);
    }

    /** Live MPF keys at the tip: per-block entries and the rest. */
    public record LiveKeys(long entries, long others) {
    }

    /**
     * Bytes per column family (SST files plus memtables), by family name: where retained history lives (blocks,
     * message ids, outcome records, trie nodes).
     */
    public Map<String, Long> columnFamilyBytes() {
        Map<String, Long> bytes = new java.util.TreeMap<>(store.rocksLongProperty("rocksdb.total-sst-files-size"));
        store.rocksLongProperty("rocksdb.cur-size-all-mem-tables").forEach((family, memtable) ->
                bytes.merge(family, memtable, Long::sum));
        return bytes;
    }

    /** What the store has cost so far. */
    public Reading read() {
        MpfCostCounters.Snapshot cost = store.mpfCost().map(MpfCostCounters::snapshot)
                .orElse(new MpfCostCounters.Snapshot(0, 0, 0, 0, 0, 0));
        MpfNodeCache.Stats cache = store.mpfNodeCache().map(MpfNodeCache::stats)
                .orElse(new MpfNodeCache.Stats(0, 0, 0, 0, 0, 0, 0, 0, 0));
        Map<String, Long> totalSst = store.rocksLongProperty("rocksdb.total-sst-files-size");
        Map<String, Long> pending = store.rocksLongProperty("rocksdb.estimate-pending-compaction-bytes");
        Map<String, Long> running = store.rocksLongProperty("rocksdb.num-running-compactions");
        double[] compaction = {0, 0};
        Matcher matcher = CUMULATIVE_COMPACTION.matcher(store.mpfNodesRocksProperty("rocksdb.cfstats"));
        if (matcher.find()) {
            compaction[0] = Double.parseDouble(matcher.group(1));
            compaction[1] = Double.parseDouble(matcher.group(2));
        }
        return new Reading(store.tipHeight(), cost, cache.hits(), cache.misses(), cache.missNanos(),
                directoryBytes(dir), totalSst.getOrDefault("mpf_nodes", 0L),
                totalSst.values().stream().mapToLong(Long::longValue).sum(),
                pending.values().stream().mapToLong(Long::longValue).sum(),
                // A database-wide property: every column family reports the same count, so read it once.
                running.values().stream().mapToLong(Long::longValue).max().orElse(0), compaction[0], compaction[1]);
    }

    /**
     * One reading.
     *
     * @param height                    the store's tip
     * @param cost                      the MPF cost counters
     * @param cacheHits                 MPF node cache hits
     * @param cacheMisses               MPF node cache misses (store reads)
     * @param cacheMissNanos            wall time of those store reads
     * @param diskBytes                 bytes of every file under the store directory
     * @param mpfSstBytes               SST bytes of the MPF node column family
     * @param sstBytes                  SST bytes of every column family
     * @param pendingCompactionBytes    RocksDB's estimate of bytes compaction still has to rewrite
     * @param runningCompactions        compactions running when read
     * @param mpfCompactionWriteGb      cumulative compaction writes of the MPF node column family, GB
     * @param mpfCompactionReadGb       cumulative compaction reads of the MPF node column family, GB
     */
    public record Reading(long height, MpfCostCounters.Snapshot cost, long cacheHits, long cacheMisses,
                          long cacheMissNanos, long diskBytes, long mpfSstBytes, long sstBytes,
                          long pendingCompactionBytes, long runningCompactions, double mpfCompactionWriteGb,
                          double mpfCompactionReadGb) {
        public Reading {
            Objects.requireNonNull(cost, "cost");
        }

        public double cacheHitRate() {
            long reads = cacheHits + cacheMisses;
            return reads == 0 ? 0 : (double) cacheHits / reads;
        }

        public double nanosPerStoreRead() {
            return cacheMisses == 0 ? 0 : (double) cacheMissNanos / cacheMisses;
        }
    }

    /** Bytes of every regular file under {@code root}. */
    public static long directoryBytes(Path root) {
        if (!Files.exists(root)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> {
                try {
                    return Files.size(file);
                } catch (IOException vanished) {
                    return 0; // a file compaction removed while walking
                }
            }).sum();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void close() {
        try {
            store.close();
        } finally {
            if (parallel != ParallelExecution.SERIAL) {
                parallel.close();
            }
        }
    }
}
