package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * ADR-068 D7 offline cutover tool. It reads stopped stores only (RocksDB read-only) and writes nothing but the marker
 * file beside a store.
 *
 * <ol>
 *   <li>{@code report}: one stopped store's tip, its prepared records and commit votes above the tip, its
 *       body-retention floor and membership epochs, and the build the tool runs from.</li>
 *   <li>{@code plan}: from every member's report, the target tip {@code T}, the class of each member (a: on
 *       {@code T}; b: an ancestor of {@code T}; c: on a conflicting certified tip), the legacy-height commit-vote
 *       check, the D11 floor check and the build check. Any failure halts: the plan carries no target and no marker
 *       can be written from it.</li>
 *   <li>{@code mark}: re-reads the store, requires it to be exactly what its report said, and writes the marker.</li>
 * </ol>
 *
 * <p>The chain's static facts (genesis members and threshold, {@code block.max-bytes}, {@code max-message-bytes})
 * come from the operator. The marker records them, and the node refuses its first start when its configuration
 * differs.</p>
 */
public final class AppChainCutover {
    static final String REPORT_FORMAT = "yano-x.app-chain.cutover-report";
    static final String PLAN_FORMAT = "yano-x.app-chain.cutover-plan";
    static final int FORMAT_VERSION = 1;
    static final String STATUS_READY = "READY";
    static final String STATUS_HALTED = "HALTED";
    static final String CLASS_ON_TARGET = "a";
    static final String CLASS_PREFIX = "b";
    static final String CLASS_STRANDED = "c";
    static final String CLASS_NEEDS_SNAPSHOT = "b-needs-snapshot-resync";
    private static final int MAX_DOCUMENT_BYTES = 256 * 1024 * 1024;
    /**
     * Reports and plans carry hex fields of up to {@code 2 * MAX_PERSISTED_PROPOSAL_BYTES} characters (a legacy
     * re-proposal envelope), above Jackson's default string limit.
     */
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder()
                    .maxStringLength(2 * ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES + 1_048_576).build())
            .build()).enable(SerializationFeature.INDENT_OUTPUT);
    private static final String HIGHEST_PREPARED = "consensus_highest_prepared_";
    private static final String PREPARED_VALUE = "consensus_prepared_value_";
    private static final String COMMIT_VOTE = "consensus_commit_vote_";
    private static final String VOTE_LOCK_ENVELOPE = "vote_lock_env_";
    private static final String MEMBER_EPOCHS = "member_epochs";
    private static final String PRUNE_CURSOR = "prune_body_cursor";

    private AppChainCutover() {
    }

    /** The chain's static facts, as configured on every member. */
    record ChainFacts(String chainId, Set<String> genesisMembers, int genesisThreshold, long blockMaxBytes,
                      int maxMessageBytes) {
        ChainFacts {
            Objects.requireNonNull(chainId, "chainId");
            genesisMembers = Set.copyOf(new TreeSet<>(genesisMembers.stream()
                    .map(key -> key.toLowerCase(Locale.ROOT)).toList()));
            if (chainId.isBlank() || blockMaxBytes <= AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES
                    || maxMessageBytes <= 0) {
                throw new IllegalArgumentException("Invalid chain facts");
            }
            new MemberGroup(genesisMembers, genesisThreshold); // validates the genesis epoch
        }

        long proposalMaxBytes() {
            return blockMaxBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        }

        MemberGroup group(String memberEpochs) {
            MemberGroup group = new MemberGroup(genesisMembers, genesisThreshold);
            if (memberEpochs != null && !memberEpochs.isBlank()) {
                group.load(MemberGroup.decode(memberEpochs));
            }
            return group;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("chainId", chainId);
            ArrayNode members = node.putArray("genesisMembers");
            new TreeSet<>(genesisMembers).forEach(members::add);
            node.put("genesisThreshold", genesisThreshold);
            node.put("blockMaxBytes", blockMaxBytes);
            node.put("maxMessageBytes", maxMessageBytes);
            return node;
        }

        static ChainFacts fromJson(JsonNode node) {
            Set<String> members = new TreeSet<>();
            node.path("genesisMembers").forEach(member -> members.add(member.asText()));
            return new ChainFacts(node.path("chainId").asText(), members, node.path("genesisThreshold").asInt(),
                    node.path("blockMaxBytes").asLong(), node.path("maxMessageBytes").asInt());
        }
    }

    // ==================================================================
    // Read-only store access
    // ==================================================================

    /** A stopped store opened read-only: blocks and meta records only. Never creates, repairs or writes. */
    static final class StoreReader implements AutoCloseable {
        private final RocksDB db;
        private final DBOptions options;
        private final ColumnFamilyOptions columnOptions;
        private final List<ColumnFamilyHandle> handles = new ArrayList<>();
        private final ColumnFamilyHandle blocks;
        private final ColumnFamilyHandle meta;
        /** The observation journal, or null for a store without one. */
        private final ColumnFamilyHandle observations;
        /** Null for a store nothing has opened read-write (a checkpoint has no LOCK file). */
        private final java.nio.channels.FileChannel lockChannel;
        private final java.nio.channels.FileLock lock;

        StoreReader(Path storeDir) {
            if (!Files.isRegularFile(storeDir.resolve("CURRENT"))) {
                throw new IllegalArgumentException("Not an app-chain store (no CURRENT file): " + storeDir);
            }
            // A stopped store: the RocksDB LOCK a running node holds must be free, and stays held by this read so
            // the node cannot start under it. A read-only open alone does not take it. A checkpoint that nothing
            // has opened yet has no LOCK file; it is read as it is, and no LOCK is created (a restored snapshot's
            // manifest hashes every file in the directory).
            if (Files.exists(storeDir.resolve("LOCK"))) {
                this.lockChannel = openLockFile(storeDir);
                java.nio.channels.FileLock acquired;
                try {
                    acquired = lockChannel.tryLock();
                } catch (java.nio.channels.OverlappingFileLockException | IOException held) {
                    acquired = null;
                }
                if (acquired == null) {
                    closeQuietly(lockChannel);
                    throw new IllegalStateException("The store at " + storeDir + " is open in a running node (its "
                            + "RocksDB LOCK is held); stop every member first");
                }
                this.lock = acquired;
            } else {
                this.lockChannel = null;
                this.lock = null;
            }
            RocksDB.loadLibrary();
            this.options = new DBOptions();
            this.columnOptions = new ColumnFamilyOptions();
            List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(List.of(
                    new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, columnOptions),
                    new ColumnFamilyDescriptor("app_blocks".getBytes(StandardCharsets.UTF_8), columnOptions),
                    new ColumnFamilyDescriptor("app_meta".getBytes(StandardCharsets.UTF_8), columnOptions)));
            boolean withObservations = hasColumnFamily(storeDir, OBSERVATION_JOURNAL);
            if (withObservations) {
                descriptors.add(new ColumnFamilyDescriptor(OBSERVATION_JOURNAL.getBytes(StandardCharsets.UTF_8),
                        columnOptions));
            }
            try {
                this.db = RocksDB.openReadOnly(options, storeDir.toString(), descriptors, handles);
            } catch (RocksDBException failure) {
                handles.forEach(ColumnFamilyHandle::close);
                columnOptions.close();
                options.close();
                releaseLock();
                throw new IllegalStateException("Cannot open the store read-only at " + storeDir, failure);
            }
            this.blocks = handles.get(1);
            this.meta = handles.get(2);
            this.observations = withObservations ? handles.get(3) : null;
            // ADR-071 §7: a source store written before the current ledger format is refused before anything is
            // copied, verified or exported, as the node's own open refuses it. A store with no block is new.
            byte[] format = meta(new String(AppLedgerStore.KEY_LEDGER_FORMAT, StandardCharsets.UTF_8));
            if (format != null || tipHeight() != 0) {
                try {
                    AppLedgerStore.requireLedgerFormat(format, storeDir.toString());
                } catch (RuntimeException refused) {
                    close();
                    throw refused;
                }
            }
        }

        private static final String OBSERVATION_JOURNAL = "app_observation_runtime_v1";

        private static boolean hasColumnFamily(Path storeDir, String name) {
            try (org.rocksdb.Options listing = new org.rocksdb.Options()) {
                return RocksDB.listColumnFamilies(listing, storeDir.toString()).stream()
                        .anyMatch(family -> name.equals(new String(family, StandardCharsets.UTF_8)));
            } catch (RocksDBException failure) {
                throw new IllegalStateException("Cannot list the column families of " + storeDir, failure);
            }
        }

        /** Each meta record under {@code prefix}: its key and a reader for its value (read only when asked). */
        void forEachMeta(String prefix, java.util.function.BiConsumer<String, java.util.function.Supplier<byte[]>>
                action) {
            byte[] start = prefix.getBytes(StandardCharsets.UTF_8);
            try (RocksIterator iterator = db.newIterator(meta)) {
                for (iterator.seek(start); iterator.isValid(); iterator.next()) {
                    String key = new String(iterator.key(), StandardCharsets.UTF_8);
                    if (!key.startsWith(prefix)) {
                        break;
                    }
                    action.accept(key, iterator::value);
                }
            }
        }

        /** Each observation journal entry. */
        void forEachObservation(java.util.function.BiConsumer<byte[], byte[]> action) {
            if (observations == null) {
                return;
            }
            try (RocksIterator iterator = db.newIterator(observations)) {
                for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                    action.accept(iterator.key(), iterator.value());
                }
            }
        }

        long tipHeight() {
            byte[] value = meta("tip_height");
            return value != null ? ByteBuffer.wrap(value).getLong() : 0L;
        }

        byte[] tipHash() {
            byte[] value = meta("tip_hash");
            return value != null ? value : AppBlock.GENESIS_PREV_HASH;
        }

        /** The store's retained state-commitment identity; an empty store has none. */
        StateCommitmentIdentity stateCommitmentIdentity() {
            byte[] profile = meta("state_commitment_profile");
            byte[] fingerprint = meta("state_commitment_fingerprint");
            byte[] genesis = meta("state_commitment_genesis_id");
            if (profile == null || fingerprint == null || genesis == null) {
                throw new IllegalStateException("The store has no state-commitment identity (an empty store)");
            }
            StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                    StateCommitmentProfiles.require(new String(profile, StandardCharsets.US_ASCII)), genesis);
            if (!Arrays.equals(identity.profile().formatFingerprint(), fingerprint)) {
                throw new IllegalStateException("The store's state-commitment fingerprint is not its profile's");
            }
            return identity;
        }

        byte[] blockBytes(long height) {
            try {
                return db.get(blocks, ByteBuffer.allocate(8).putLong(height).array());
            } catch (RocksDBException failure) {
                throw new IllegalStateException("Cannot read block " + height, failure);
            }
        }

        byte[] meta(String key) {
            try {
                return db.get(meta, key.getBytes(StandardCharsets.UTF_8));
            } catch (RocksDBException failure) {
                throw new IllegalStateException("Cannot read meta " + key, failure);
            }
        }

        /**
         * Each meta record under {@code prefix} whose key suffix starts with a height above {@code tip}, in key order.
         * Per-height consensus records stay in the store after their height finalizes, so only the keys are scanned
         * and a value is read only for a height above the tip.
         */
        void forEachAbove(String prefix, long tip, java.util.function.BiConsumer<String, byte[]> action) {
            byte[] start = prefix.getBytes(StandardCharsets.UTF_8);
            try (RocksIterator iterator = db.newIterator(meta)) {
                for (iterator.seek(start); iterator.isValid(); iterator.next()) {
                    String key = new String(iterator.key(), StandardCharsets.UTF_8);
                    if (!key.startsWith(prefix)) {
                        break;
                    }
                    String suffix = key.substring(prefix.length());
                    int end = suffix.indexOf('_');
                    if (parseHeight(end < 0 ? suffix : suffix.substring(0, end)) > tip) {
                        action.accept(suffix, iterator.value());
                    }
                }
            }
        }

        @Override
        public void close() {
            handles.forEach(ColumnFamilyHandle::close);
            db.close();
            columnOptions.close();
            options.close();
            releaseLock();
        }

        private void releaseLock() {
            if (lockChannel == null) {
                return;
            }
            try {
                lock.release();
            } catch (IOException ignored) {
                // closing the channel releases it
            }
            closeQuietly(lockChannel);
        }


        private static java.nio.channels.FileChannel openLockFile(Path storeDir) {
            try {
                return java.nio.channels.FileChannel.open(storeDir.resolve("LOCK"),
                        java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot open the store's RocksDB LOCK file in " + storeDir, failure);
            }
        }

        private static void closeQuietly(java.nio.channels.FileChannel channel) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // nothing to release
            }
        }
    }

    // ==================================================================
    // report
    // ==================================================================

    /** The report of one stopped store, as JSON. Deterministic: the same store gives the same bytes. */
    static ObjectNode report(Path storeDir, String chainId, String member, BuildIdentity build) {
        String memberKey = requireKey(member, "member");
        if (!Files.isRegularFile(storeDir.resolve("CURRENT")) && emptyOrMissing(storeDir)) {
            return emptyReport(chainId, memberKey, build); // a member that never created its store: tip 0
        }
        try (StoreReader store = new StoreReader(storeDir)) {
            long tip = store.tipHeight();
            ObjectNode report = JSON.createObjectNode();
            report.put("format", REPORT_FORMAT);
            report.put("version", FORMAT_VERSION);
            report.put("chainId", chainId);
            report.put("member", memberKey);
            report.set("build", build.toJson(JSON));
            byte[] genesis = store.meta("state_commitment_genesis_id");
            report.put("genesisId", genesis == null ? "" : HexUtil.encodeHexString(genesis));
            report.put("tipHeight", tip);
            report.put("tipHash", tip == 0 ? "" : HexUtil.encodeHexString(store.tipHash()));
            byte[] tipBlock = tip == 0 ? null : store.blockBytes(tip);
            if (tip > 0 && tipBlock == null) {
                throw new IllegalStateException("The tip block " + tip + " is missing from " + storeDir);
            }
            report.put("tipBlock", tipBlock == null ? "" : HexUtil.encodeHexString(tipBlock));
            byte[] cursor = store.meta(PRUNE_CURSOR);
            report.put("pruneCursor", cursor == null ? 0L : ByteBuffer.wrap(cursor).getLong());
            byte[] epochs = store.meta(MEMBER_EPOCHS);
            report.put("memberEpochs", epochs == null ? "" : new String(epochs, StandardCharsets.UTF_8));
            // ADR-059 D8b: a committed handoff waiting for its anchor activates later without a floor check.
            byte[] handoff = store.meta(GovernedMembership.META_HANDOFF);
            if (handoff != null && handoff.length > 0) {
                MembershipHandoff pending = GovernedMembership.decodeHandoff(handoff);
                report.putObject("pendingHandoff").put("committedHeight", pending.committedHeight())
                        .put("members", pending.members().size());
            }
            ArrayNode prepared = report.putArray("preparedCertificates");
            store.forEachAbove(HIGHEST_PREPARED, tip, (suffix, value) -> prepared.addObject()
                    .put("height", parseHeight(suffix)).put("qc", HexUtil.encodeHexString(value)));
            ArrayNode values = report.putArray("preparedValues");
            store.forEachAbove(PREPARED_VALUE, tip, (suffix, value) -> values.addObject()
                    .put("height", parseHeight(suffix)).put("block", HexUtil.encodeHexString(value)));
            // ADR-070 D10: the full bytes a compact vote lock voted for.
            ArrayNode lockedValues = report.putArray("lockedValues");
            store.forEachAbove(AppLedgerStore.LOCKED_VALUE_PREFIX, tip, (suffix, value) -> lockedValues.addObject()
                    .put("height", parseHeight(suffix)).put("block", HexUtil.encodeHexString(value)));
            ArrayNode locked = report.putArray("voteLockedProposals");
            store.forEachAbove(VOTE_LOCK_ENVELOPE, tip, (suffix, value) -> locked.addObject()
                    .put("height", parseHeight(suffix)).put("envelope", HexUtil.encodeHexString(value)));
            ArrayNode commits = report.putArray("commitVotes");
            store.forEachAbove(COMMIT_VOTE, tip, (suffix, value) -> {
                String[] parts = suffix.split("_", 2);
                commits.addObject().put("height", parseHeight(parts[0]))
                        .put("view", parts.length > 1 ? parseHeight(parts[1]) : -1)
                        .put("blockHash", HexUtil.encodeHexString(value));
            });
            return report;
        }
    }

    /**
     * ADR-070 §9: the heights above the committed tip whose vote-lock envelope is a compact proposal, in a stopped
     * store (read-only). A build without ADR-070 cannot decode such an envelope as a block, so a downgrade waits until
     * these heights commit. The topic decides, not the full bytes, which a leader keeps for a full fallback too. An
     * undecodable envelope counts as outstanding. Empty for a store that does not exist yet.
     */
    static List<Long> outstandingCompactVoteLocks(Path storeDir) {
        if (!Files.isRegularFile(storeDir.resolve("CURRENT"))) {
            return List.of();
        }
        try (StoreReader store = new StoreReader(storeDir)) {
            List<Long> heights = new ArrayList<>();
            store.forEachAbove(VOTE_LOCK_ENVELOPE, store.tipHeight(), (suffix, value) -> {
                boolean compact;
                try {
                    String topic = ConsensusCodec.decodeEnvelope(value).getTopic();
                    compact = !ConsensusCodec.TOPIC_PROPOSE.equals(topic)
                            && !ConsensusCodec.TOPIC_REPROPOSE.equals(topic);
                } catch (RuntimeException undecodable) {
                    compact = true;
                }
                if (compact) {
                    heights.add(parseHeight(suffix));
                }
            });
            return List.copyOf(heights);
        }
    }

    private static boolean emptyOrMissing(Path storeDir) {
        if (!Files.exists(storeDir)) {
            return true;
        }
        try (var entries = Files.list(storeDir)) {
            return entries.findAny().isEmpty();
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static ObjectNode emptyReport(String chainId, String memberKey, BuildIdentity build) {
        ObjectNode report = JSON.createObjectNode();
        report.put("format", REPORT_FORMAT);
        report.put("version", FORMAT_VERSION);
        report.put("chainId", chainId);
        report.put("member", memberKey);
        report.set("build", build.toJson(JSON));
        report.put("genesisId", "");
        report.put("tipHeight", 0L);
        report.put("tipHash", "");
        report.put("tipBlock", "");
        report.put("pruneCursor", 0L);
        report.put("memberEpochs", "");
        for (String list : List.of("preparedCertificates", "preparedValues", "voteLockedProposals", "commitVotes")) {
            report.putArray(list);
        }
        return report;
    }

    // ==================================================================
    // plan
    // ==================================================================

    /** The plan over every member's report (see the class comment). Never throws for a halt: it records it. */
    static ObjectNode plan(ChainFacts facts, List<JsonNode> reports, Path referenceStore, BuildIdentity build) {
        ObjectNode plan = JSON.createObjectNode();
        plan.put("format", PLAN_FORMAT);
        plan.put("version", FORMAT_VERSION);
        plan.set("facts", facts.toJson());
        plan.set("build", build.toJson(JSON));
        ArrayNode halts = JSON.createArrayNode();
        ObjectNode classes = JSON.createObjectNode();
        ArrayNode embedded = JSON.createArrayNode();
        reports.forEach(embedded::add);
        try {
            planInto(plan, facts, reports, referenceStore, build, halts, classes);
        } catch (RuntimeException failure) {
            halts.add("the reports cannot be evaluated: " + failure.getMessage());
        }
        plan.put("status", halts.isEmpty() ? STATUS_READY : STATUS_HALTED);
        plan.set("halts", halts);
        plan.set("classes", classes);
        plan.set("reports", embedded);
        if (!halts.isEmpty()) {
            for (String field : List.of("targetHeight", "targetHash", "legacyHeight", "legacyBlockHash",
                    "legacyReproposeMaxBytes", "pruningFloor", "membersAfterTarget", "thresholdAfterTarget")) {
                plan.remove(field);
            }
        }
        return plan;
    }

    private static void planInto(ObjectNode plan, ChainFacts facts, List<JsonNode> reports, Path referenceStore,
                                 BuildIdentity build, ArrayNode halts, ObjectNode classes) {
        if (reports.isEmpty()) {
            halts.add("no member reports");
            return;
        }
        Map<String, JsonNode> byMember = new TreeMap<>();
        String genesisId = null;
        for (JsonNode report : reports) {
            if (!REPORT_FORMAT.equals(report.path("format").asText())
                    || report.path("version").asInt() != FORMAT_VERSION) {
                halts.add("a report is not a version-" + FORMAT_VERSION + " cutover report");
                return;
            }
            String member = report.path("member").asText();
            if (byMember.put(member, report) != null) {
                halts.add("two reports for member " + member);
            }
            if (!facts.chainId().equals(report.path("chainId").asText())) {
                halts.add("member " + member + " reported chain '" + report.path("chainId").asText() + "'");
            }
            // ADR-068 D7 build check: every member installed the build that plans the cutover.
            BuildIdentity reported = BuildIdentity.fromJson(report.path("build"));
            if (!reported.equals(build)) {
                halts.add("member " + member + " reported build " + reported + ", not " + build);
            }
            String reportedGenesis = report.path("genesisId").asText();
            if (!reportedGenesis.isEmpty()) {
                if (genesisId != null && !genesisId.equals(reportedGenesis)) {
                    halts.add("member " + member + " holds another chain's store (genesis id " + reportedGenesis + ")");
                }
                genesisId = reportedGenesis;
            }
        }
        if (!halts.isEmpty()) {
            return;
        }

        // Every tip must carry a valid certificate for the membership at its height.
        for (JsonNode report : byMember.values()) {
            String invalid = invalidTip(facts, report);
            if (invalid != null) {
                halts.add("member " + report.path("member").asText() + ": " + invalid);
            }
        }
        if (!halts.isEmpty()) {
            return;
        }
        long target = byMember.values().stream().mapToLong(report -> report.path("tipHeight").asLong()).max()
                .orElseThrow();
        Set<String> targetHashes = new TreeSet<>();
        JsonNode targetReport = null;
        for (JsonNode report : byMember.values()) {
            if (report.path("tipHeight").asLong() == target) {
                targetHashes.add(report.path("tipHash").asText());
                targetReport = report;
            }
        }
        if (targetHashes.size() > 1) {
            for (JsonNode report : byMember.values()) {
                if (report.path("tipHeight").asLong() == target) {
                    classes.put(report.path("member").asText(), CLASS_STRANDED);
                }
            }
            halts.add("conflicting certified tips at height " + target + " (case c): a stranded member needs the "
                    + "§8 resync before the cutover");
            return;
        }
        String targetHash = targetHashes.iterator().next();
        // Every store on T must agree on the membership the checks below use: the epoch in effect after T and
        // every epoch scheduled after it. The encoding's member order, and a past epoch's start height (static
        // admin epochs start at each node's own tip), may differ between stores.
        Set<String> targetMemberships = new TreeSet<>();
        for (JsonNode report : byMember.values()) {
            if (report.path("tipHeight").asLong() == target) {
                targetMemberships.add(membershipFrom(facts.group(report.path("memberEpochs").asText()), target + 1));
            }
        }
        if (targetMemberships.size() > 1) {
            halts.add("the members on the target tip hold different memberships after it (in effect at T + 1 or "
                    + "scheduled later); resolve them before the cutover");
            return;
        }
        MemberGroup group = facts.group(targetReport.path("memberEpochs").asText());

        // Every member at T + 1 reports (a missing report halts the cutover).
        Set<String> missing = new TreeSet<>(group.membersAt(target + 1));
        missing.removeAll(byMember.keySet());
        if (!missing.isEmpty()) {
            halts.add("missing report(s) from member(s) " + missing);
        }

        // Classification (a), (b), (c); (b) needs an (a) store that still holds every body above its tip.
        try (StoreReader reference = referenceStore == null ? null : new StoreReader(referenceStore)) {
            if (reference != null && target > 0 && (reference.tipHeight() < target || !targetHash.equals(
                    HexUtil.encodeHexString(AppBlockCodec.blockHash(
                            AppBlockCodec.deserialize(reference.blockBytes(target))))))) {
                halts.add("the reference store is not on the target tip " + target);
                return;
            }
            long lowestLaggard = Long.MAX_VALUE;
            for (JsonNode report : byMember.values()) {
                String member = report.path("member").asText();
                long tip = report.path("tipHeight").asLong();
                if (tip == target) {
                    classes.put(member, CLASS_ON_TARGET);
                    continue;
                }
                if (tip > 0 && reference == null) {
                    halts.add("member " + member + " is behind the target (tip " + tip + " < " + target + "): run "
                            + "the plan with --reference-store on a stopped store at the target tip");
                    continue;
                }
                boolean ancestor = tip == 0 || report.path("tipHash").asText().equals(HexUtil.encodeHexString(
                        AppBlockCodec.blockHash(AppBlockCodec.deserialize(reference.blockBytes(tip)))));
                if (!ancestor) {
                    classes.put(member, CLASS_STRANDED);
                    halts.add("member " + member + " is on a conflicting certified tip at height " + tip
                            + " (case c): a stranded member needs the §8 resync before the cutover");
                    continue;
                }
                boolean servable = byMember.values().stream()
                        .filter(source -> source.path("tipHeight").asLong() == target)
                        .anyMatch(source -> source.path("pruneCursor").asLong() <= tip);
                if (!servable) {
                    classes.put(member, CLASS_NEEDS_SNAPSHOT);
                    halts.add("member " + member + " (tip " + tip + ") needs a snapshot resync: every store on the "
                            + "target has pruned bodies it would catch up over");
                    continue;
                }
                classes.put(member, CLASS_PREFIX);
                lowestLaggard = Math.min(lowestLaggard, tip);
            }
            if (lowestLaggard != Long.MAX_VALUE) {
                plan.put("pruningFloor", lowestLaggard);
            } else {
                plan.put("pruningFloor", -1L);
            }
        }

        // Legacy height: the commit-vote check at T + 1 (D7 step 3).
        long legacyHeight = target + 1;
        CertifiedConsensusCodec.QuorumCertificate highest = null;
        for (JsonNode report : byMember.values()) {
            for (JsonNode entry : report.path("preparedCertificates")) {
                long height = entry.path("height").asLong();
                if (height > legacyHeight) {
                    halts.add("member " + report.path("member").asText() + " holds a prepared certificate at height "
                            + height + ", above T + 1");
                    continue;
                }
                if (height != legacyHeight) {
                    continue; // a (b) member's record at a height the certified history already decides
                }
                CertifiedConsensusCodec.QuorumCertificate qc =
                        CertifiedConsensusCodec.decodeQc(HexUtil.decodeHexString(entry.path("qc").asText()));
                if (qc.height() != legacyHeight || !validPrepared(qc, group)) {
                    halts.add("member " + report.path("member").asText() + " holds an invalid prepared certificate "
                            + "at height " + legacyHeight);
                    continue;
                }
                if (highest == null || qc.view() > highest.view()) {
                    highest = qc;
                } else if (qc.view() == highest.view() && !Arrays.equals(qc.blockHash(), highest.blockHash())) {
                    halts.add("two prepared certificates for different blocks in view " + qc.view()
                            + " at height " + legacyHeight);
                }
            }
            for (JsonNode entry : report.path("preparedValues")) {
                if (entry.path("height").asLong() > legacyHeight) {
                    halts.add("member " + report.path("member").asText() + " holds a prepared value at height "
                            + entry.path("height").asLong() + ", above T + 1");
                }
            }
        }
        List<String> commitVotes = new ArrayList<>();
        for (JsonNode report : byMember.values()) {
            for (JsonNode vote : report.path("commitVotes")) {
                if (vote.path("height").asLong() == legacyHeight) {
                    commitVotes.add(report.path("member").asText() + "@view" + vote.path("view").asLong() + "="
                            + vote.path("blockHash").asText());
                }
            }
        }
        Set<String> membersAfter = group.membersAt(legacyHeight);
        int threshold = group.thresholdAt(legacyHeight);
        int largestMembership = membersAfter.size();
        if (highest == null) {
            if (!commitVotes.isEmpty()) {
                halts.add("commit votes at height " + legacyHeight + " but no prepared certificate: " + commitVotes);
            }
        } else {
            String qcHash = HexUtil.encodeHexString(highest.blockHash());
            List<String> others = commitVotes.stream().filter(vote -> !vote.endsWith("=" + qcHash)).toList();
            if (!others.isEmpty()) {
                halts.add("commit vote(s) at height " + legacyHeight + " name another block than the highest prepared "
                        + "certificate (view " + highest.view() + ", " + qcHash + "): " + others
                        + ". The chain stays halted; abandoning a prepared value needs a consensus-context change.");
            }
            AppBlock legacy = heldValue(byMember.values(), highest, facts.proposalMaxBytes());
            if (legacy == null) {
                halts.add("no store holds the bytes of the prepared value at height " + legacyHeight + " ("
                        + qcHash + ") within the block bound; it cannot be carried");
            } else {
                long bound = facts.proposalMaxBytes() + AppChainEngine.newViewReserve(membersAfter.size())
                        + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES;
                plan.put("legacyHeight", legacyHeight);
                plan.put("legacyBlockHash", qcHash);
                plan.put("legacyReproposeMaxBytes", bound);
                // The legacy block's membership effect: each governed add may activate (an over-approximation).
                Set<String> added = new TreeSet<>();
                for (AppMessage message : legacy.messages()) {
                    if (GovernedMembership.TOPIC.equals(message.getTopic())) {
                        try {
                            GovernedMembership.Command command = GovernedMembership.decodeCommand(message.getBody());
                            if (command.op() == GovernedMembership.OP_ADD) {
                                String key = HexUtil.encodeHexString(command.memberKey()).toLowerCase(Locale.ROOT);
                                if (!membersAfter.contains(key)) {
                                    added.add(key);
                                }
                            }
                        } catch (RuntimeException undecodable) {
                            // An undecodable command activates nothing.
                        }
                    }
                }
                largestMembership = Math.min(AppChainConfig.MAX_MEMBERS, membersAfter.size() + added.size());
            }
        }

        // D11 floor: the membership after T, every scheduled epoch, and the legacy block's membership effect.
        Set<Integer> sizes = new TreeSet<>();
        sizes.add(membersAfter.size());
        sizes.add(largestMembership);
        group.history().stream().filter(epoch -> epoch.fromHeight() > legacyHeight)
                .forEach(epoch -> sizes.add(epoch.members().size()));
        for (int size : sizes) {
            String violation = AppChainEngine.reserveFloorViolation(facts.proposalMaxBytes(), facts.maxMessageBytes(),
                    size);
            if (violation != null) {
                halts.add(violation);
            }
        }
        // A pending anchor handoff (ADR-059 D8b) activates without a floor check once its anchor is final. Every
        // store on T is checked: any one that holds a floor-breaking handoff halts the plan.
        Set<String> handoffHalts = new TreeSet<>();
        for (JsonNode report : byMember.values()) {
            JsonNode handoff = report.path("pendingHandoff");
            if (report.path("tipHeight").asLong() != target || !handoff.isObject()) {
                continue;
            }
            String violation = AppChainEngine.reserveFloorViolation(facts.proposalMaxBytes(), facts.maxMessageBytes(),
                    handoff.path("members").asInt());
            if (violation != null) {
                handoffHalts.add(AppChainEngine.pendingHandoffHalt(violation,
                        handoff.path("committedHeight").asLong()));
            }
        }
        handoffHalts.forEach(halts::add);

        plan.put("targetHeight", target);
        plan.put("targetHash", target == 0 ? "" : targetHash);
        ArrayNode members = plan.putArray("membersAfterTarget");
        new TreeSet<>(membersAfter).forEach(members::add);
        plan.put("thresholdAfterTarget", threshold);
        if (!plan.has("legacyHeight")) {
            plan.put("legacyHeight", 0L);
            plan.put("legacyBlockHash", "");
            plan.put("legacyReproposeMaxBytes", 0L);
        }
    }

    /** The membership in effect at {@code height} and every epoch scheduled after it, in a canonical form. */
    private static String membershipFrom(MemberGroup group, long height) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(group.thresholdAt(height)).append('|').append(new TreeSet<>(group.membersAt(height)));
        for (MemberGroup.Epoch epoch : group.history()) {
            if (epoch.fromHeight() > height) {
                canonical.append(';').append(epoch.fromHeight()).append('|').append(epoch.threshold()).append('|')
                        .append(new TreeSet<>(epoch.members()));
            }
        }
        return canonical.toString();
    }

    /** Why a report's tip is not a certified tip of this chain, or null. */
    private static String invalidTip(ChainFacts facts, JsonNode report) {
        long tip = report.path("tipHeight").asLong();
        if (tip == 0) {
            return null;
        }
        AppBlock block;
        try {
            block = AppBlockCodec.deserialize(HexUtil.decodeHexString(report.path("tipBlock").asText()));
        } catch (RuntimeException malformed) {
            return "the tip block does not decode";
        }
        if (block.height() != tip
                || !HexUtil.encodeHexString(AppBlockCodec.blockHash(block)).equals(report.path("tipHash").asText())) {
            return "the tip block does not recompute to the tip hash";
        }
        MemberGroup group;
        try {
            group = facts.group(report.path("memberEpochs").asText());
        } catch (RuntimeException invalidEpochs) {
            return "its membership epochs are invalid";
        }
        byte[] digest;
        try {
            digest = ConsensusDigests.certifiedCommit(block);
        } catch (IllegalArgumentException unsupported) {
            return "the tip certificate has an unsupported scheme";
        }
        Set<String> seen = new HashSet<>();
        for (FinalityCert.Signature signature : block.cert().signatures()) {
            String signer = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            if (!group.containsAt(signer, tip) || !seen.add(signer)
                    || !AppMessageSigner.verify(signature.signature(), digest, signature.signer())) {
                return "the tip certificate has an invalid, duplicate or non-member signature";
            }
        }
        return seen.size() < group.thresholdAt(tip)
                ? "the tip certificate has " + seen.size() + " signature(s), below the threshold" : null;
    }

    private static boolean validPrepared(CertifiedConsensusCodec.QuorumCertificate qc, MemberGroup group) {
        if (qc.phase() != CertifiedConsensusCodec.Phase.PREPARE) {
            return false;
        }
        byte[] digest = CertifiedConsensusCodec.signingDigest(qc.phase(), qc.height(), qc.view(), qc.contextDigest(),
                qc.blockHash(), qc.valueHash());
        Set<String> seen = new HashSet<>();
        for (FinalityCert.Signature signature : qc.signatures()) {
            String signer = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            if (!group.containsAt(signer, qc.height()) || !seen.add(signer)
                    || !AppMessageSigner.verify(signature.signature(), digest, signature.signer())) {
                return false;
            }
        }
        return seen.size() >= group.thresholdAt(qc.height());
    }

    /**
     * The exact bytes of {@code qc}'s value from any store (stored value, a compact vote lock's full bytes, or a
     * vote-locked proposal), or null.
     */
    private static AppBlock heldValue(Iterable<JsonNode> reports, CertifiedConsensusCodec.QuorumCertificate qc,
                                      long proposalMaxBytes) {
        for (JsonNode report : reports) {
            for (String values : List.of("preparedValues", "lockedValues")) {
                for (JsonNode entry : report.path(values)) {
                    AppBlock block = decodeHeld(() -> AppBlockCodec.deserializeCanonical(
                            HexUtil.decodeHexString(entry.path("block").asText()), proposalMaxBytes));
                    if (block != null && certifies(qc, block)) {
                        return block;
                    }
                }
            }
            for (JsonNode entry : report.path("voteLockedProposals")) {
                AppBlock block = decodeHeld(() -> {
                    AppMessage envelope = ConsensusCodec.decodeEnvelope(
                            HexUtil.decodeHexString(entry.path("envelope").asText()));
                    if (ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
                        return AppBlockCodec.deserializeCanonical(envelope.getBody(), proposalMaxBytes);
                    }
                    if (ConsensusCodec.TOPIC_REPROPOSE.equals(envelope.getTopic())) {
                        return CertifiedConsensusCodec.decodeRepropose(envelope.getBody(),
                                ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES, proposalMaxBytes).block();
                    }
                    return null;
                });
                if (block != null && certifies(qc, block)) {
                    return block;
                }
            }
        }
        return null;
    }

    private static AppBlock decodeHeld(java.util.function.Supplier<AppBlock> decoder) {
        try {
            return decoder.get();
        } catch (RuntimeException undecodable) {
            return null;
        }
    }

    private static boolean certifies(CertifiedConsensusCodec.QuorumCertificate qc, AppBlock block) {
        return block.height() == qc.height() && block.cert().signatures().isEmpty()
                && Arrays.equals(AppBlockCodec.blockHash(block), qc.blockHash())
                && Arrays.equals(AppBlockCodec.valueHash(block), qc.valueHash());
    }

    // ==================================================================
    // mark, adopt, release
    // ==================================================================

    /**
     * Write the marker beside {@code storeDir} from a READY plan, after re-reading the store: it must be exactly what
     * this member's report in the plan said, and the member must be in class (a) or (b).
     */
    static CutoverMarker mark(Path storeDir, JsonNode plan, String member, BuildIdentity build) {
        String memberKey = requireKey(member, "member");
        if (!PLAN_FORMAT.equals(plan.path("format").asText()) || plan.path("version").asInt() != FORMAT_VERSION) {
            throw new IllegalArgumentException("Not a version-" + FORMAT_VERSION + " cutover plan");
        }
        if (!STATUS_READY.equals(plan.path("status").asText())) {
            throw new IllegalStateException("The plan is " + plan.path("status").asText() + ": " + plan.path("halts"));
        }
        BuildIdentity planned = BuildIdentity.fromJson(plan.path("build"));
        if (!planned.equals(build)) {
            throw new IllegalStateException("This build (" + build + ") is not the build the plan was made with ("
                    + planned + ")");
        }
        String memberClass = plan.path("classes").path(memberKey).asText("");
        if (!CLASS_ON_TARGET.equals(memberClass) && !CLASS_PREFIX.equals(memberClass)) {
            throw new IllegalStateException("Member " + memberKey + " is not in class (a) or (b) in the plan");
        }
        ChainFacts facts = ChainFacts.fromJson(plan.path("facts"));
        JsonNode reported = null;
        for (JsonNode report : plan.path("reports")) {
            if (memberKey.equals(report.path("member").asText())) {
                reported = report;
            }
        }
        JsonNode now = normalized(report(storeDir, facts.chainId(), memberKey, build));
        if (reported == null || !normalized(reported).equals(now)) {
            throw new IllegalStateException("The store at " + storeDir + " is not the store member " + memberKey
                    + " reported (it changed, or it belongs to another member); report and plan again");
        }
        CutoverMarker existing = CutoverMarker.read(storeDir);
        String digest = digest(plan);
        if (existing != null && !digest.equals(existing.planDigest)) {
            throw new IllegalStateException("The store already has a cutover marker "
                    + CutoverMarker.pathFor(storeDir) + " from another plan. To plan again, remove the markers "
                    + "beside every stopped member's store, then report, plan and mark again");
        }
        Set<String> members = new TreeSet<>();
        plan.path("membersAfterTarget").forEach(node -> members.add(node.asText()));
        long target = plan.path("targetHeight").asLong();
        long pruningFloor = plan.path("pruningFloor").asLong(-1);
        CutoverMarker marker = new CutoverMarker(facts.chainId(), CutoverMarker.ORIGIN_CUTOVER, memberKey, target,
                HexUtil.decodeHexString(plan.path("targetHash").asText()), plan.path("legacyHeight").asLong(),
                HexUtil.decodeHexString(plan.path("legacyBlockHash").asText()),
                plan.path("legacyReproposeMaxBytes").asLong(), pruningFloor, members,
                plan.path("thresholdAfterTarget").asInt(), facts.blockMaxBytes(), facts.maxMessageBytes(), build,
                digest);
        marker.write(storeDir);
        return marker;
    }

    /**
     * ADR-068 D7/D11 join: write this member's marker from a donor's marker, beside an empty store (a node that
     * joins from height 0) or beside a restored snapshot on the donor's target. A donor created on this release
     * holds a genesis marker, which carries over unchanged.
     */
    static CutoverMarker adopt(Path storeDir, CutoverMarker donor, String member) {
        String memberKey = requireKey(member, "member");
        if (CutoverMarker.ORIGIN_GENESIS.equals(donor.origin)) {
            // A chain created on this release: the marker names no member or target, so it travels as it is.
            CutoverMarker genesis = CutoverMarker.genesis(donor.chainId);
            if (alreadyWritten(storeDir, genesis)) {
                return genesis;
            }
            genesis.write(storeDir);
            return genesis;
        }
        if (Files.isRegularFile(storeDir.resolve("CURRENT"))) {
            try (StoreReader store = new StoreReader(storeDir)) {
                long tip = store.tipHeight();
                if (tip < donor.targetHeight) {
                    throw new IllegalStateException("The store's tip " + tip + " is below the donor's target "
                            + donor.targetHeight + "; restore a snapshot at or above it, or start from an empty store");
                }
                byte[] targetBlock = donor.targetHeight == 0 ? null : store.blockBytes(donor.targetHeight);
                if (donor.targetHeight > 0 && targetBlock == null) {
                    throw new IllegalStateException("The store holds no block at the donor's target height "
                            + donor.targetHeight + "; restore a snapshot that includes it");
                }
                byte[] atTarget = targetBlock == null ? new byte[0]
                        : AppBlockCodec.blockHash(AppBlockCodec.deserialize(targetBlock));
                if (!Arrays.equals(atTarget, donor.targetHash)) {
                    throw new IllegalStateException("The store is not on the donor's target block");
                }
            }
        }
        // The legacy height carries over: a node joining before it finalizes needs its bound too. The node drops it
        // once its tip reaches that height. A join holds no pruning hold.
        CutoverMarker marker = new CutoverMarker(donor.chainId, CutoverMarker.ORIGIN_JOIN, memberKey,
                donor.targetHeight, donor.targetHash, donor.legacyHeight, donor.legacyBlockHash,
                donor.legacyReproposeMaxBytes, -1, donor.membersAfterTarget, donor.thresholdAfterTarget,
                donor.blockMaxBytes, donor.maxMessageBytes, donor.build, donor.planDigest);
        if (alreadyWritten(storeDir, marker)) {
            return marker;
        }
        marker.write(storeDir);
        return marker;
    }

    /**
     * An {@code adopt} retried after a write that renamed its marker but failed to force the directory: the marker
     * beside the store is exactly the one this call would write, so it is forced to disk again and kept. Any other
     * marker there refuses.
     */
    private static boolean alreadyWritten(Path storeDir, CutoverMarker marker) {
        Path path = CutoverMarker.pathFor(storeDir);
        if (!Files.exists(path)) {
            return false;
        }
        byte[] existing;
        try {
            existing = Files.readAllBytes(path);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read the cutover marker " + path, failure);
        }
        if (!Arrays.equals(existing, marker.toJson())) {
            throw new IllegalStateException("The store already has a different cutover marker " + path);
        }
        marker.forceExisting(storeDir);
        return true;
    }

    /** Lift the body-pruning hold once every member is at or above the target (the operator checks status). */
    static CutoverMarker releasePruningHold(Path storeDir) {
        CutoverMarker marker = CutoverMarker.read(storeDir);
        if (marker == null) {
            throw new IllegalStateException("No cutover marker beside " + storeDir);
        }
        CutoverMarker released = marker.withoutPruningHold();
        released.write(storeDir);
        return released;
    }

    /** The document as it reads back from its file, so numbers compare by value. */
    private static JsonNode normalized(JsonNode document) {
        try {
            return JSON.readTree(JSON.writeValueAsBytes(document));
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // ==================================================================
    // §8 resync: offline snapshot, sidecar export, snapshot check
    // ==================================================================

    /**
     * The files a snapshot carries: the store's RocksDB files only. Anything else in the store directory (its lock,
     * its info log, an earlier restore's manifest and markers, or a file an operator left there) is not copied.
     */
    private static boolean rocksDbFile(String name) {
        return name.equals("CURRENT") || name.equals("IDENTITY") || name.matches("MANIFEST-[0-9]+")
                || name.matches("OPTIONS-[0-9]+") || name.matches("[0-9]+\\.(sst|log|blob)");
    }

    /**
     * ADR-068 §8 offline snapshot of a stopped store: its files (held under the store's LOCK, by the same rule as
     * {@code report}), then the manifest #147 writes, built from the copy itself and signed with this member's key.
     * A stopped store is a consistent checkpoint.
     *
     * @return the snapshot height
     */
    static long snapshot(Path storeDir, Path outDir, String chainId, AppMessageSigner signer) {
        Path target = outDir.toAbsolutePath().normalize();
        if (Files.exists(target)) {
            throw new IllegalArgumentException(outDir + " exists; a snapshot goes into a new directory");
        }
        // Written beside its final name and renamed once its manifest is written: a snapshot directory under the
        // final name is always complete.
        Path partial = target.resolveSibling(target.getFileName() + ".partial");
        if (Files.exists(partial)) {
            throw new IllegalArgumentException(partial + " exists (an interrupted snapshot); remove it first");
        }
        StateCommitmentIdentity identity;
        try (StoreReader store = new StoreReader(storeDir)) {
            // The marker binds the store to its member until the tip passes the target (as the node's start does;
            // a documented key rotation after the target changes the key). A genesis marker names no member.
            CutoverMarker marker = CutoverMarker.read(storeDir);
            if (marker != null && !marker.member.isEmpty() && store.tipHeight() <= marker.targetHeight
                    && !marker.member.equalsIgnoreCase(signer.publicKeyHex())) {
                throw new IllegalArgumentException("The store's cutover marker names member " + marker.member
                        + ", not the signing key's " + signer.publicKeyHex() + ": an offline snapshot is signed "
                        + "with the key of the member whose store it is");
            }
            identity = store.stateCommitmentIdentity();
            try (var files = Files.list(storeDir)) {
                Files.createDirectories(partial);
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    if (rocksDbFile(name)) {
                        Files.copy(file, partial.resolve(name));
                    }
                }
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot copy the store " + storeDir + " to " + partial, failure);
            }
        }
        AppLedgerStore.CheckpointTip tip = AppLedgerStore.readCheckpointTip(partial.toString(),
                List.of(MEMBER_EPOCHS, "anchor_last_tx", "anchor_last_height"));
        SnapshotManifest.write(partial, chainId, tip.height(), tip.blockHash(), tip.stateRoot(),
                tip.metaBytes(MEMBER_EPOCHS), tip.metaString("anchor_last_tx"),
                tip.metaLong("anchor_last_height", 0L), tip.columnFamilies(), identity, signer);
        try {
            Files.move(partial, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot rename the snapshot " + partial + " to " + target, failure);
        }
        return tip.height();
    }

    /**
     * ADR-068 §8 step 4, before the restored member starts: the copied snapshot's signature (by a member key) and
     * file hashes, then the copy opened read-only and compared with the manifest (height, tip hash, chain id, state
     * root, membership epochs, last anchor). Writes nothing.
     */
    static long verifySnapshot(Path snapshotDir, String chainId, Set<String> members) {
        Set<String> trusted = new TreeSet<>();
        members.forEach(key -> trusted.add(requireKey(key, "members")));
        SnapshotManifest.PreOpen verified = SnapshotManifest.verifyPreOpen(snapshotDir, trusted, chainId,
                org.slf4j.helpers.NOPLogger.NOP_LOGGER, false);
        if (verified == null) {
            throw new IllegalStateException("No snapshot to check in " + snapshotDir
                    + " (no manifest, or the restore already completed)");
        }
        try (StoreReader store = new StoreReader(snapshotDir)) {
            long tip = store.tipHeight();
            byte[] tipBlock = tip == 0 ? null : store.blockBytes(tip);
            AppBlock block = tipBlock == null ? null : AppBlockCodec.deserialize(tipBlock);
            byte[] anchorHeight = store.meta("anchor_last_height");
            byte[] anchorTx = store.meta("anchor_last_tx");
            SnapshotManifest.verifyPostOpen(verified.manifest(), tip,
                    block == null ? null : AppBlockCodec.blockHash(block), block == null ? null : block.chainId(),
                    store.meta("state_root"), store.meta(MEMBER_EPOCHS),
                    anchorTx == null ? null : new String(anchorTx, StandardCharsets.UTF_8),
                    anchorHeight == null ? 0L : ByteBuffer.wrap(anchorHeight).getLong(),
                    store.stateCommitmentIdentity());
            return tip;
        }
    }

    /**
     * ADR-068 §8 step 3: the stranded member's own records, from its stopped store, against the snapshot that will
     * replace it (the records above its tip, its tip hash, the fork height), into the sidecar beside the store.
     */
    static ResyncSidecar exportSidecar(Path storeDir, String chainId, String member, Path snapshotDir) {
        return exportSidecar(storeDir, chainId, member, snapshotDir, Set.of());
    }

    /** As {@link #exportSidecar(Path, String, String, Path)}, leaving out the named sink cursors. */
    static ResyncSidecar exportSidecar(Path storeDir, String chainId, String member, Path snapshotDir,
                                       Set<String> droppedSinkCursors) {
        String memberKey = requireKey(member, "member");
        ResyncSidecar sidecar;
        try (StoreReader store = new StoreReader(storeDir); StoreReader snapshot = new StoreReader(snapshotDir)) {
            sidecar = ResyncSidecar.export(store, snapshot, chainId, memberKey, droppedSinkCursors);
        }
        sidecar.write(storeDir);
        return sidecar;
    }

    static String digest(JsonNode document) {
        try {
            byte[] canonical = new ObjectMapper().writeValueAsBytes(document);
            return HexUtil.encodeHexString(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (IOException | NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long parseHeight(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException other) {
            return -1;
        }
    }

    private static String requireKey(String key, String what) {
        String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("--" + what + " must be a 64-hex member public key");
        }
        return normalized;
    }

    // ==================================================================
    // CLI
    // ==================================================================

    static final String USAGE = """
            Usage: yano.sh appchain cutover <command> [options]     (ADR-068 D7; run on stopped stores only)

              build                                   print this build's version and digest
              report --store <dir> --chain <id> --member <hex> --out <file>
                                                      read one stopped store (read-only)
              plan   --chain <id> --members <hex,...> --threshold <n> --block-max-bytes <n>
                     --max-message-bytes <n> --reports <file,...> [--reference-store <dir>] --out <file>
                                                      check every member's report; exit 2 when halted
              mark   --store <dir> --plan <file> --member <hex>
                                                      write the cutover marker beside the store
              adopt  --store <dir> --from-marker <file> --member <hex>
                                                      join: a marker for an empty or restored store
              release-pruning-hold --store <dir>      lift the body-pruning hold once every member is at T
              show   --store <dir>                    print the marker beside a store

            Resync (§8), every store stopped:
              snapshot --store <dir> --chain <id> --signing-key-file <file> --out <new dir>
                                                      offline snapshot of a stopped (healthy) store
              verify-snapshot --store <copied snapshot> --chain <id> --members <hex,...>
                                                      check a copied snapshot before its first start
              export-sidecar --store <dir> --chain <id> --member <hex> --snapshot <snapshot dir>
                             [--drop-sink-cursor <key>[,<key>...]]
                                                      the stranded member's own records above the snapshot's
                                                      tip, and its fork height, beside its store (a cursor
                                                      of a sink no longer configured can be left out)

            Downgrade below compact proposals (ADR-070 §9), every node stopped:
              downgrade-check --store <dir>           exit 2 while a compact vote lock is outstanding above the
                                                      tip: a build without ADR-070 cannot read it and would time
                                                      out at that height

            The members, threshold and sizes are the chain's genesis configuration. The node refuses to start on a
            marker whose member, sizes or build differ from its own.
            """.stripTrailing();

    public static void main(String[] args) {
        PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        PrintWriter err = new PrintWriter(System.err, true, StandardCharsets.UTF_8);
        int code = run(args, out, err);
        out.flush();
        err.flush();
        System.exit(code);
    }

    /** The CLI without exiting the JVM; the exit code is returned. */
    public static int run(String[] args, PrintWriter out, PrintWriter err) {
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0])) {
            out.println(USAGE);
            return args.length == 0 ? 64 : 0;
        }
        try {
            Map<String, String> options = options(args);
            BuildIdentity build = BuildIdentity.current();
            switch (args[0]) {
                case "build" -> out.println(JSON.writeValueAsString(build.toJson(JSON)));
                case "report" -> {
                    Path store = Path.of(required(options, "store"));
                    ObjectNode report = report(store, required(options, "chain"), required(options, "member"), build);
                    writeDocument(Path.of(required(options, "out")), report);
                    if (!Files.isRegularFile(store.resolve("CURRENT"))) {
                        out.println("No store at " + store + ": reported as tip 0");
                    }
                    out.println("Report written: tip " + report.path("tipHeight").asLong() + ", "
                            + report.path("preparedCertificates").size() + " prepared certificate(s) and "
                            + report.path("commitVotes").size() + " commit vote(s) above the tip");
                }
                case "plan" -> {
                    ChainFacts facts = new ChainFacts(required(options, "chain"),
                            Set.of(required(options, "members").split(",")),
                            Integer.parseInt(required(options, "threshold")),
                            Long.parseLong(required(options, "block-max-bytes")),
                            Integer.parseInt(required(options, "max-message-bytes")));
                    List<JsonNode> reports = new ArrayList<>();
                    for (String file : required(options, "reports").split(",")) {
                        reports.add(readDocument(Path.of(file.trim())));
                    }
                    String reference = options.get("reference-store");
                    ObjectNode plan = plan(facts, reports, reference == null ? null : Path.of(reference), build);
                    writeDocument(Path.of(required(options, "out")), plan);
                    if (!STATUS_READY.equals(plan.path("status").asText())) {
                        err.println("Cutover HALTED; no marker may be written:");
                        plan.path("halts").forEach(halt -> err.println("  - " + halt.asText()));
                        return 2;
                    }
                    out.println("Cutover READY: target height " + plan.path("targetHeight").asLong()
                            + (plan.path("legacyHeight").asLong() > 0
                            ? ", legacy height " + plan.path("legacyHeight").asLong() : ", clean")
                            + (plan.path("pruningFloor").asLong() >= 0
                            ? ", body pruning held at " + plan.path("pruningFloor").asLong() : "")
                            + "; classes " + plan.path("classes"));
                }
                case "mark" -> {
                    CutoverMarker marker = mark(Path.of(required(options, "store")),
                            readDocument(Path.of(required(options, "plan"))), required(options, "member"), build);
                    out.println("Marker written: " + CutoverMarker.pathFor(Path.of(required(options, "store")))
                            + " (target height " + marker.targetHeight + ")");
                }
                case "adopt" -> {
                    Path donorFile = Path.of(required(options, "from-marker"));
                    CutoverMarker donor = CutoverMarker.fromJson(Files.readAllBytes(donorFile));
                    CutoverMarker marker = adopt(Path.of(required(options, "store")), donor,
                            required(options, "member"));
                    out.println("Marker written: " + CutoverMarker.pathFor(Path.of(required(options, "store")))
                            + " (target height " + marker.targetHeight + ")");
                }
                case "release-pruning-hold" -> {
                    releasePruningHold(Path.of(required(options, "store")));
                    out.println("Body-pruning hold released");
                }
                case "snapshot" -> {
                    String key = signingKeyFile(Path.of(required(options, "signing-key-file")));
                    long height = snapshot(Path.of(required(options, "store")), Path.of(required(options, "out")),
                            required(options, "chain"), new AppMessageSigner(key));
                    out.println("Snapshot written to " + required(options, "out") + " at height " + height);
                }
                case "verify-snapshot" -> {
                    long height = verifySnapshot(Path.of(required(options, "store")), required(options, "chain"),
                            Set.of(required(options, "members").split(",")));
                    out.println("Snapshot verified: height " + height + "; its manifest, files and contents agree");
                }
                case "export-sidecar" -> {
                    String dropped = options.getOrDefault("drop-sink-cursor", "");
                    ResyncSidecar sidecar = exportSidecar(Path.of(required(options, "store")),
                            required(options, "chain"), required(options, "member"),
                            Path.of(required(options, "snapshot")), dropped.isBlank() ? Set.of()
                                    : Set.of(dropped.split(",")));
                    if (sidecar.forkHeight > 0) {
                        out.println("The store forked from the snapshot at height " + sidecar.forkHeight
                                + "; its sinks resume before it");
                    }
                    out.println("Sidecar written: " + ResyncSidecar.pathFor(Path.of(required(options, "store")))
                            + " (" + sidecar.meta.size() + " consensus records, " + sidecar.observations.size()
                            + " observation journal entries, " + sidecar.sinkCursors.size() + " sink cursors)");
                }
                case "downgrade-check" -> {
                    List<Long> compactLocks = outstandingCompactVoteLocks(Path.of(required(options, "store")));
                    if (!compactLocks.isEmpty()) {
                        err.println("Downgrade REFUSED: compact vote lock(s) outstanding at height(s) " + compactLocks
                                + " (ADR-070); a build without compact proposals cannot read them. Let the height "
                                + "commit on this build first");
                        return 2;
                    }
                    out.println("No compact vote lock outstanding: a build without compact proposals can read "
                            + "this store");
                }
                case "show" -> {
                    CutoverMarker marker = CutoverMarker.read(Path.of(required(options, "store")));
                    out.println(marker == null ? "No cutover marker" : marker.toString());
                }
                default -> {
                    err.println("Unknown cutover command: " + args[0]);
                    err.println(USAGE);
                    return 64;
                }
            }
            return 0;
        } catch (IllegalArgumentException invalid) {
            err.println("Invalid cutover command: " + invalid.getMessage());
            return 64;
        } catch (RuntimeException | IOException failure) {
            err.println("Cutover command failed: " + failure.getMessage());
            return 1;
        }
    }

    /**
     * The signing seed from a key file: exactly 64 hex characters after trimming. Validate the key file; never echo
     * its contents (no message, exception or log line carries them).
     */
    private static String signingKeyFile(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) > 1024) {
            throw new IllegalArgumentException("the signing-key file does not hold a 32-byte hex seed");
        }
        String key = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (!key.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("the signing-key file does not hold a 32-byte hex seed");
        }
        return key.toLowerCase(Locale.ROOT);
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int index = 1; index < args.length; index += 2) {
            if (!args[index].startsWith("--") || index + 1 >= args.length) {
                throw new IllegalArgumentException("expected --option value pairs, got " + args[index]);
            }
            if (options.put(args[index].substring(2), args[index + 1]) != null) {
                throw new IllegalArgumentException("repeated " + args[index]);
            }
        }
        return options;
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return value;
    }

    static void writeDocument(Path path, JsonNode document) throws IOException {
        if (Files.exists(path)) {
            throw new IllegalArgumentException(path + " exists; choose a new file");
        }
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(path, JSON.writeValueAsBytes(document));
    }

    static JsonNode readDocument(Path path) throws IOException {
        if (Files.size(path) > MAX_DOCUMENT_BYTES) {
            throw new IllegalArgumentException(path + " is too large");
        }
        return JSON.readTree(Files.readAllBytes(path));
    }
}
