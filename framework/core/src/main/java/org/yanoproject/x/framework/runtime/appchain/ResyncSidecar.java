package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * ADR-068 §8 resync sidecar, version 2: the stranded member's own signer-specific records, carried across a resync
 * from a healthy member's snapshot. It sits beside the store directory, outside the snapshot manifest's file set,
 * like the cutover marker.
 *
 * <ul>
 *   <li>Its own {@code consensus_timeout_*} records above the snapshot's tip (D10: a member that timed out a view
 *       never commits in it), its {@code vote_lock_*} records (never two prepares in one view), and its prepared
 *       certificates and values and commit votes (a member that prepared still reports that certificate, so no
 *       fresh value can be proposed beside it).</li>
 *   <li>Its observation journal, bound to its own reporter key (it never signs two reports for one round).</li>
 *   <li>Its webhook and stream sink cursors, so its own consumers miss no block.</li>
 *   <li>Its own-sequence allocation mark, so it never signs a second message under a seq it already used.</li>
 * </ul>
 *
 * <p>On the first start of a restored store, after the manifest is verified and bound, {@link #apply} removes the
 * donor's counterparts (its consensus and vote-lock records above the tip, its observation journal, its sink
 * cursors and legacy webhook cursors, its pending anchor round: the donor's promises and progress, not this
 * member's) and writes this member's own, in one synchronous
 * batch, before the verified marker is written.</p>
 */
final class ResyncSidecar {
    static final String FORMAT = "yano-x.app-chain.resync-sidecar";
    /** Version 2 adds the required own-sequence mark ({@code ownSeqMark}). */
    static final int VERSION = 2;
    static final String SUFFIX = ".resync-sidecar.json";
    private static final String TIMEOUT = "consensus_timeout_";
    private static final String VOTE_LOCK = "vote_lock_";
    private static final String SINK_CURSOR = "sink_cursor_";
    /** The durable own-sequence allocation mark (the highest own seq this member may have signed). */
    static final String OWN_SEQ_MARK = "own_seq_mark_";
    private static final String REEXPORT = "export the sidecar again from the stranded member's stopped store "
            + "with this build (appchain cutover export-sidecar)";
    /** Earlier delivery cursors and the pending anchor round: the donor's own progress, never this member's. */
    private static final String WEBHOOK_CURSOR = "webhook_cursor_";
    private static final String ANCHOR_PENDING = "anchor_pending_v1";
    /** ADR-070 D10: {@code consensus_locked_value_<h>}, a compact vote lock's full bytes, travels with the lock. */
    private static final List<String> OWN_ROUND = List.of("consensus_highest_prepared_",
            "consensus_prepared_value_", "consensus_commit_vote_", AppLedgerStore.LOCKED_VALUE_PREFIX);
    private static final List<String> HEIGHTED_CONSENSUS = List.of("consensus_highest_prepared_",
            "consensus_prepared_value_", "consensus_commit_vote_", AppLedgerStore.LOCKED_VALUE_PREFIX, TIMEOUT);
    private static final List<String> VIEW_STATE = List.of("consensus_current_height", "consensus_current_view",
            "consensus_current_justification");
    /** Vote-locked envelopes carry a proposal; the hex of the largest is far above Jackson's default limit. */
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(2 * ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES + 1_048_576).build())
            .build());

    final String chainId;
    final String member;
    /** The snapshot these records were exported against: its tip height (the records lie above it) and tip hash. */
    final long aboveHeight;
    final byte[] aboveHash;
    /**
     * The first height at which the stranded store's block differs from the snapshot's, or 0 when its blocks are a
     * prefix of the snapshot's. Its sinks delivered a block there that the group never finalized.
     */
    final long forkHeight;
    /** Own round records above {@link #aboveHeight}: timeouts, vote locks, prepared certificates and values, commit votes. */
    final Map<String, byte[]> meta;
    /** Own observation journal, key to value. */
    final Map<String, byte[]> observations;
    /** Own sink cursors (the last height each sink delivered). */
    final Map<String, Long> sinkCursors;
    /**
     * The stranded store's own-sequence allocation mark ({@code own_seq_mark_<member>}), 0 when it had none. A
     * restored store carries the donor's view of this member's seqs only, so without it the member could sign a
     * second message under a seq it already used but the group never finalized.
     */
    final long ownSeqMark;

    ResyncSidecar(String chainId, String member, long aboveHeight, byte[] aboveHash, long forkHeight,
                  Map<String, byte[]> meta, Map<String, byte[]> observations, Map<String, Long> sinkCursors) {
        this(chainId, member, aboveHeight, aboveHash, forkHeight, meta, observations, sinkCursors, 0L);
    }

    ResyncSidecar(String chainId, String member, long aboveHeight, byte[] aboveHash, long forkHeight,
                  Map<String, byte[]> meta, Map<String, byte[]> observations, Map<String, Long> sinkCursors,
                  long ownSeqMark) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.member = Objects.requireNonNull(member, "member").toLowerCase(Locale.ROOT);
        this.aboveHash = aboveHash == null ? new byte[0] : aboveHash.clone();
        if (chainId.isBlank() || !this.member.matches("[0-9a-f]{64}") || aboveHeight < 0 || forkHeight < 0
                || forkHeight > aboveHeight + 1 || (aboveHeight > 0 ? this.aboveHash.length != 32
                : this.aboveHash.length != 0)) {
            throw new IllegalArgumentException("Invalid resync sidecar");
        }
        this.aboveHeight = aboveHeight;
        this.forkHeight = forkHeight;
        this.meta = Map.copyOf(meta);
        this.observations = Map.copyOf(observations);
        this.sinkCursors = Map.copyOf(sinkCursors);
        if (ownSeqMark < 0) {
            throw new IllegalArgumentException("Invalid resync sidecar own-sequence mark");
        }
        this.ownSeqMark = ownSeqMark;
        for (String key : this.meta.keySet()) {
            long height = recordHeight(key);
            boolean ownRound = OWN_ROUND.stream().anyMatch(key::startsWith);
            if (height <= aboveHeight || !(key.startsWith(VOTE_LOCK) || ownRound || key.startsWith(TIMEOUT)
                    && key.endsWith("_" + this.member))) {
                throw new IllegalArgumentException("Invalid resync sidecar record " + key);
            }
        }
        for (String key : this.sinkCursors.keySet()) {
            if (!key.startsWith(SINK_CURSOR)) {
                throw new IllegalArgumentException("Invalid resync sidecar sink cursor " + key);
            }
        }
    }

    static Path pathFor(Path storeDir) {
        Path normalized = storeDir.toAbsolutePath().normalize();
        return normalized.resolveSibling(normalized.getFileName() + SUFFIX);
    }

    // ------------------------------------------------------------------ export (offline, stopped store)

    /**
     * The stranded member's own records from its stopped store, against the snapshot that will replace it: its
     * timeouts (keys end with its key), vote locks, prepared certificates and values and commit votes above the
     * snapshot's tip, its whole observation journal and its sink cursors; with the snapshot's tip hash and the fork
     * height (the first height where the store's block differs from the snapshot's).
     *
     * @throws IllegalStateException when a sink would resume below the bodies the snapshot keeps
     */
    static ResyncSidecar export(AppChainCutover.StoreReader store, AppChainCutover.StoreReader snapshot,
                                String chainId, String member) {
        return export(store, snapshot, chainId, member, java.util.Set.of());
    }

    /**
     * As {@link #export(AppChainCutover.StoreReader, AppChainCutover.StoreReader, String, String)}, leaving out the
     * named sink cursors (sinks that are no longer configured).
     *
     * @throws IllegalStateException when the store is neither forked from the snapshot nor behind it: a member at or
     *                               above the snapshot's tip on the same branch is not stranded and needs no resync;
     *                               or when the snapshot's tip is below this store's tip minus
     *                               {@link ConsensusRecordKeys#RETAINED_HEIGHTS}, whose own records are gone (#137)
     */
    static ResyncSidecar export(AppChainCutover.StoreReader store, AppChainCutover.StoreReader snapshot,
                                String chainId, String member, java.util.Set<String> droppedSinkCursors) {
        String own = member.toLowerCase(Locale.ROOT);
        long above = snapshot.tipHeight();
        byte[] aboveHash = above == 0 ? new byte[0] : snapshot.tipHash();
        long common = Math.min(store.tipHeight(), above);
        long fork = 0;
        for (long height = 1; height <= common; height++) {
            byte[] mine = store.blockBytes(height);
            byte[] group = snapshot.blockBytes(height);
            if (mine == null || group == null || !Arrays.equals(blockHash(mine), blockHash(group))) {
                fork = height;
                break;
            }
        }
        if (fork == 0 && store.tipHeight() >= above) {
            throw new IllegalStateException("This store is not forked from or behind this snapshot (its tip "
                    + store.tipHeight() + ", the snapshot's " + above + ", the same blocks up to the snapshot's "
                    + "tip). On a chain that has already cut over: restart the member, or choose a donor at or above "
                    + "its tip. During a stop-all cutover: leave the member stopped and go on with report, plan and "
                    + "mark (it is on the target or a prefix of it); if the donor's snapshot may predate a suspected "
                    + "divergence, take one from a donor at or above this store's tip");
        }
        // The store keeps its own consensus records only for its open height and its two newest committed heights
        // (ConsensusRecordKeys, #137). The sidecar must carry every own record above the snapshot's tip, so a
        // snapshot more than RETAINED_HEIGHTS below this store's tip would silently omit a lock or a timeout at a
        // height the restore reopens. At exactly tip - RETAINED_HEIGHTS the first height it needs is still kept.
        long lowestComplete = store.tipHeight() - ConsensusRecordKeys.RETAINED_HEIGHTS;
        if (above < lowestComplete) {
            throw new IllegalStateException("This store keeps its own consensus records only above height "
                    + (lowestComplete) + " (its tip " + store.tipHeight() + " minus "
                    + ConsensusRecordKeys.RETAINED_HEIGHTS + "), but the snapshot's tip is " + above + ": the "
                    + "sidecar would omit this member's own votes or timeouts at heights the restore reopens. Take "
                    + "the snapshot from a donor at or above this store's tip - 2. If no such donor exists, the "
                    + "group is behind this member's certified branch; stop and investigate");
        }
        Map<String, byte[]> meta = new TreeMap<>();
        store.forEachMeta(TIMEOUT, (key, value) -> {
            if (key.endsWith("_" + own) && recordHeight(key) > above) {
                meta.put(key, value.get());
            }
        });
        for (String prefix : OWN_ROUND) {
            store.forEachMeta(prefix, (key, value) -> {
                if (recordHeight(key) > above) {
                    meta.put(key, value.get());
                }
            });
        }
        store.forEachMeta(VOTE_LOCK, (key, value) -> {
            if (recordHeight(key) > above) {
                meta.put(key, value.get());
            }
        });
        Map<String, Long> cursors = new TreeMap<>();
        store.forEachMeta(SINK_CURSOR, (key, value) -> {
            if (!droppedSinkCursors.contains(key)) {
                cursors.put(key, ByteBuffer.wrap(value.get()).getLong());
            }
        });
        byte[] pruned = snapshot.meta("prune_body_cursor");
        long prunedThrough = pruned == null ? 0 : ByteBuffer.wrap(pruned).getLong();
        for (Map.Entry<String, Long> cursor : cursors.entrySet()) {
            long resume = resumeHeight(cursor.getValue(), above, fork);
            if (resume < prunedThrough) {
                throw new IllegalStateException("The sink " + cursor.getKey() + " would resume after height "
                        + resume + ", but the snapshot keeps message bodies only above height " + prunedThrough
                        + ": its consumer would receive blocks without bodies. Take the snapshot from a donor that "
                        + "keeps those bodies; on a chain that has already cut over, the stranded node can instead "
                        + "be started alone until its sinks have delivered. A cursor of a sink that is no longer "
                        + "configured can be left out with --drop-sink-cursor " + cursor.getKey() + ". Then export "
                        + "again");
            }
        }
        Map<String, byte[]> observations = new TreeMap<>();
        store.forEachObservation((key, value) -> observations.put(HexUtil.encodeHexString(key), value));
        byte[] mark = store.meta(OWN_SEQ_MARK + own);
        long ownSeqMark = mark != null && mark.length == Long.BYTES ? ByteBuffer.wrap(mark).getLong() : 0L;
        return new ResyncSidecar(chainId, own, above, aboveHash, fork, meta, observations, cursors,
                Math.max(0L, ownSeqMark));
    }

    /**
     * Where a sink resumes after the restore: never past the snapshot's tip, nor past the last height before the
     * fork (the sink delivered a block at the fork height that the group never finalized).
     */
    static long resumeHeight(long ownCursor, long tip, long forkHeight) {
        long resume = Math.min(ownCursor, tip);
        return forkHeight > 0 ? Math.min(resume, forkHeight - 1) : resume;
    }

    private static byte[] blockHash(byte[] block) {
        return org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec.blockHash(
                org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec.deserialize(block));
    }

    // ------------------------------------------------------------------ first start

    /**
     * Discard the donor's records and import this member's own, as one synchronous batch. Nothing is written when
     * a sidecar record conflicts with a record the store keeps (same key, other value): the start aborts. (A
     * sidecar bound to this snapshot carries only keys above its tip, which this step discards first.)
     *
     * @param sidecar this member's sidecar, or null when it brings none (a member with no stranded state)
     */
    static void apply(AppLedgerStore ledger, long tip, ResyncSidecar sidecar) {
        List<String> metaDeletes = new ArrayList<>();
        for (String prefix : HEIGHTED_CONSENSUS) {
            for (String key : ledger.metaKeys(prefix)) {
                if (recordHeight(key) > tip) {
                    metaDeletes.add(key);
                }
            }
        }
        for (String key : VIEW_STATE) {
            if (ledger.metaBytes(key) != null) {
                metaDeletes.add(key); // the donor's view at its open height
            }
        }
        for (String key : ledger.metaKeys(VOTE_LOCK)) {
            if (recordHeight(key) > tip) {
                metaDeletes.add(key);
            }
        }
        metaDeletes.addAll(ledger.metaKeys(SINK_CURSOR));
        metaDeletes.addAll(ledger.metaKeys(WEBHOOK_CURSOR));
        if (ledger.metaBytes(ANCHOR_PENDING) != null) {
            metaDeletes.add(ANCHOR_PENDING);
        }
        List<byte[]> observationDeletes = new ArrayList<>();
        for (AppLedgerStore.ObservationRuntimeEntry entry : ledger.observationRuntimeScan(new byte[0],
                Integer.MAX_VALUE)) {
            observationDeletes.add(entry.key());
        }

        Map<String, byte[]> metaPuts = new LinkedHashMap<>();
        List<AppLedgerStore.ObservationRuntimeEntry> observationPuts = new ArrayList<>();
        if (sidecar != null) {
            for (Map.Entry<String, byte[]> entry : sidecar.meta.entrySet()) {
                byte[] kept = metaDeletes.contains(entry.getKey()) ? null : ledger.metaBytes(entry.getKey());
                if (kept != null && !Arrays.equals(kept, entry.getValue())) {
                    throw new IllegalStateException("The resync sidecar record " + entry.getKey()
                            + " conflicts with a record the restored store holds; the start is aborted. Re-copy "
                            + "the snapshot and check the sidecar belongs to this member and snapshot");
                }
                metaPuts.put(entry.getKey(), entry.getValue());
            }
            metaPuts.putAll(timeoutHighWaterMarks(sidecar));
            // The higher of the restored store's mark for this member and the stranded store's: never reuse a seq.
            String markKey = OWN_SEQ_MARK + sidecar.member;
            long retained = ledger.metaLong(markKey, 0L);
            if (sidecar.ownSeqMark > retained) {
                metaPuts.put(markKey, ByteBuffer.allocate(Long.BYTES).putLong(sidecar.ownSeqMark).array());
            }
            long prunedThrough = ledger.pruneCursor();
            for (Map.Entry<String, Long> cursor : sidecar.sinkCursors.entrySet()) {
                long resume = resumeHeight(cursor.getValue(), tip, sidecar.forkHeight);
                if (resume < prunedThrough) {
                    throw new IllegalStateException("The resync sidecar's sink " + cursor.getKey() + " would resume "
                            + "after height " + resume + ", but the restored store keeps message bodies only above "
                            + "height " + prunedThrough + "; the start is aborted. Export the sidecar again against "
                            + "this snapshot");
                }
                metaPuts.put(cursor.getKey(), ByteBuffer.allocate(Long.BYTES).putLong(resume).array());
            }
            sidecar.observations.forEach((key, value) -> observationPuts.add(
                    new AppLedgerStore.ObservationRuntimeEntry(HexUtil.decodeHexString(key), value)));
        }
        ledger.resyncReplace(metaDeletes, metaPuts, observationDeletes, observationPuts);
    }

    /**
     * The timeout high-water record of every height the sidecar carries own timeouts for: the highest target view
     * among them, and never below a mark the sidecar itself carries. The engine restores the mark only for its open
     * height when it starts, and its commit gate reads the mark, so an imported timeout toward view 2 or above with
     * no record for view 1 (as an earlier build left it) must still forbid a view-0 commit at a height that catch-up
     * opens later.
     */
    static Map<String, byte[]> timeoutHighWaterMarks(ResyncSidecar sidecar) {
        String suffix = "_" + sidecar.member;
        Map<Long, Long> highest = new TreeMap<>();
        for (Map.Entry<String, byte[]> entry : sidecar.meta.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(TIMEOUT) || !key.endsWith(suffix)) {
                continue;
            }
            long height = recordHeight(key);
            String middle = key.substring(TIMEOUT.length() + Long.toString(height).length() + 1,
                    key.length() - suffix.length());
            long target;
            if (middle.equals("high")) {
                if (entry.getValue() == null || entry.getValue().length != Long.BYTES) {
                    continue;
                }
                target = ByteBuffer.wrap(entry.getValue()).getLong();
            } else if (!middle.isEmpty() && middle.chars().allMatch(Character::isDigit)) {
                try {
                    target = Long.parseLong(middle);
                } catch (NumberFormatException outOfRange) {
                    continue; // above Long.MAX_VALUE: not a view this member could have timed out toward
                }
            } else {
                continue;
            }
            highest.merge(height, target, Math::max);
        }
        Map<String, byte[]> marks = new LinkedHashMap<>();
        highest.forEach((height, target) -> marks.put(TIMEOUT + height + "_high" + suffix,
                ByteBuffer.allocate(Long.BYTES).putLong(target).array()));
        return marks;
    }

    /**
     * Height of a per-height consensus or vote-lock record key, or -1. {@code consensus_<kind>_<h>[_...]};
     * {@code vote_lock_<h>}, {@code vote_lock_view_<h>}, {@code vote_lock_env_<h>}.
     */
    static long recordHeight(String key) {
        String rest = null;
        for (String prefix : HEIGHTED_CONSENSUS) {
            if (key.startsWith(prefix)) {
                rest = key.substring(prefix.length());
            }
        }
        if (rest == null && key.startsWith(VOTE_LOCK)) {
            rest = key.substring(VOTE_LOCK.length());
            if (rest.startsWith("view_")) {
                rest = rest.substring("view_".length());
            } else if (rest.startsWith("env_")) {
                rest = rest.substring("env_".length());
            }
        }
        if (rest == null) {
            return -1;
        }
        int end = rest.indexOf('_');
        try {
            return Long.parseLong(end < 0 ? rest : rest.substring(0, end));
        } catch (NumberFormatException notAHeight) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ file

    byte[] toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("chainId", chainId);
        root.put("member", member);
        root.put("aboveHeight", aboveHeight);
        root.put("aboveHash", HexUtil.encodeHexString(aboveHash));
        root.put("forkHeight", forkHeight);
        ObjectNode metaNode = root.putObject("meta");
        new TreeMap<>(meta).forEach((key, value) -> metaNode.put(key, HexUtil.encodeHexString(value)));
        ObjectNode observationNode = root.putObject("observations");
        new TreeMap<>(observations).forEach((key, value) -> observationNode.put(key, HexUtil.encodeHexString(value)));
        ObjectNode cursorNode = root.putObject("sinkCursors");
        new TreeMap<>(sinkCursors).forEach(cursorNode::put);
        root.put("ownSeqMark", ownSeqMark);
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static ResyncSidecar fromJson(byte[] bytes) {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException malformed) {
            throw new IllegalArgumentException("Invalid resync sidecar: not JSON");
        }
        if (root != null && FORMAT.equals(root.path("format").asText()) && root.path("version").isIntegralNumber()
                && root.path("version").asInt() < VERSION) {
            throw new IllegalArgumentException("Invalid resync sidecar: version " + root.path("version").asInt()
                    + " carries no own-sequence mark; " + REEXPORT);
        }
        if (root == null || !FORMAT.equals(root.path("format").asText())
                || !root.path("version").isIntegralNumber() || root.path("version").asInt() != VERSION
                || !root.path("aboveHeight").isIntegralNumber()) {
            throw new IllegalArgumentException("Invalid resync sidecar: not a version-" + VERSION + " sidecar");
        }
        Map<String, byte[]> meta = new TreeMap<>();
        root.path("meta").fields().forEachRemaining(field -> meta.put(field.getKey(), hex(field.getValue())));
        Map<String, byte[]> observations = new TreeMap<>();
        root.path("observations").fields().forEachRemaining(field -> {
            hex(new com.fasterxml.jackson.databind.node.TextNode(field.getKey()));
            observations.put(field.getKey(), hex(field.getValue()));
        });
        Map<String, Long> cursors = new TreeMap<>();
        root.path("sinkCursors").fields().forEachRemaining(field -> {
            if (!field.getValue().isIntegralNumber()) {
                throw new IllegalArgumentException("Invalid resync sidecar sink cursor " + field.getKey());
            }
            cursors.put(field.getKey(), field.getValue().asLong());
        });
        if (!root.path("forkHeight").isIntegralNumber()) {
            throw new IllegalArgumentException("Invalid resync sidecar: no fork height");
        }
        JsonNode mark = root.path("ownSeqMark");
        if (!mark.isIntegralNumber() || mark.asLong() < 0) {
            throw new IllegalArgumentException("Invalid resync sidecar: no valid own-sequence mark (ownSeqMark); "
                    + REEXPORT);
        }
        return new ResyncSidecar(root.path("chainId").asText(), root.path("member").asText(),
                root.path("aboveHeight").asLong(), hex(root.path("aboveHash")), root.path("forkHeight").asLong(),
                meta, observations, cursors, mark.asLong());
    }

    private static byte[] hex(JsonNode node) {
        String text = node.asText();
        if (!node.isTextual() || !text.matches("([0-9a-f]{2})*")) {
            throw new IllegalArgumentException("Invalid resync sidecar: not lower-case hex");
        }
        return HexUtil.decodeHexString(text);
    }

    /** The sidecar beside {@code storeDir}, or null. */
    static ResyncSidecar read(Path storeDir) {
        Path path = pathFor(storeDir);
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return fromJson(Files.readAllBytes(path));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read the resync sidecar " + path, failure);
        }
    }

    /** Write beside {@code storeDir}: a temporary file forced to disk, renamed, then the directory forced. */
    void write(Path storeDir) {
        Path path = pathFor(storeDir);
        try {
            Files.createDirectories(path.getParent());
            if (Files.exists(path)) {
                throw new IllegalStateException("A resync sidecar already exists at " + path);
            }
            Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
            try {
                try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer bytes = ByteBuffer.wrap(toJson());
                    while (bytes.hasRemaining()) {
                        out.write(bytes);
                    }
                    out.force(true);
                }
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            FileChannel directory;
            try {
                directory = FileChannel.open(path.getParent(), StandardOpenOption.READ);
            } catch (IOException | UnsupportedOperationException cannotOpen) {
                return; // a platform that cannot open a directory as a channel
            }
            try (directory) {
                directory.force(true);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot write the resync sidecar " + path, failure);
        }
    }
}
