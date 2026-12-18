package org.yanoproject.x.framework.runtime.appchain;

import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The optional body archive's node side (ADR-076 D11, H11): which heights' message bodies the node may strip from
 * RocksDB because the archive holds a checked durable copy of them.
 *
 * <p>On every coverage pass of the sealer, on the sealer thread, {@link #pass()} recomputes <b>archived-through</b> from
 * scratch: the highest height such that every height from the body cursor + 1 to it is in a sealed segment that</p>
 * <ul>
 *   <li>has a body part;</li>
 *   <li>passed the node-side check in this run: its local body chunks, read one at a time, match the manifest by
 *       compressed and by decoded SHA-256, and their records equal this node's own blocks record by record (an exact
 *       stub match of every message, in block order) for every height above the body cursor. A segment with no local
 *       copy is fetched whole from a store into the archive first, then checked like any local segment; and</li>
 *   <li>is held by every configured store (at least one): listed in each, and freshly checked there by compressed
 *       checksum (an authenticated read-back) once, as the segment entered the horizon of rules 1 and 2.</li>
 * </ul>
 * <p>The walk is contiguous from the body cursor and stops at the first height without such a segment (a gap, a
 * segment without a body part, a check that failed or is not yet made), and it only looks at segments the horizon of
 * rules 1 and 2 has reached, so the checks run as segments enter it; a pass checks new segments for at most
 * {@link #PASS_BUDGET_NANOS} (at least one), weighed once per height so each height's candidates are all tried in
 * one pass, and the next pass continues where it stopped. It never passes a height
 * this node still has queued for sealing (it stops below the oldest one, whatever a store holds), and a segment that
 * ends above this node's tip is not yet a candidate. Where a local copy covers a height only local copies are tried;
 * a segment is fetched only for a height no local copy covers. Nothing is persisted: after a restart
 * archived-through starts at the body cursor. The value is published with its monotonic time; the retention tick
 * ignores one older than two coverage passes ({@link #strippableThrough}). Nothing here strips: the tick does, on
 * the runtime's executor.</p>
 */
final class StateHistoryBodyArchive {
    /** What the stores hold and can fetch (the uploader); none without stores. */
    interface Stores extends StateHistoryFolder.StoreCopies {
        Stores NONE = new Stores() {
            @Override
            public java.util.Collection<StateHistoryArchiveView.Segment> segments() {
                return List.of();
            }

            @Override
            public boolean listedInEveryStore(StateHistorySource.Kind kind, String name) {
                return false;
            }

            @Override
            public Optional<Problem> confirmEveryStore(StateHistorySource.Kind kind, String name,
                                                       List<CopyFile> files) {
                return Optional.of(Problem.differs("no store is configured"));
            }

            @Override
            public void fetchSegment(String name, Path directory) throws IOException {
                throw new java.nio.file.NoSuchFileException("no store is configured");
            }

            @Override
            public boolean configured() {
                return false;
            }
        };

        /**
         * Copies segment {@code name} whole from a store that holds it into {@code directory} (created): every file
         * checked against the manifest its name binds, by size and SHA-256, each file and the directory fsynced.
         */
        void fetchSegment(String name, Path directory) throws IOException;

        /** Whether at least one store is configured. */
        boolean configured();
    }

    /**
     * The value the retention tick reads: archived-through as of {@code atNanos} (monotonic, its age) and {@code atMs}
     * (wall clock, status only), and why it stops where it does.
     */
    record Published(long cursor, long through, long atMs, long atNanos, String heldBy) {
    }

    /**
     * The time one coverage pass may spend on segments it has not checked yet (fetches, node-side and store checks):
     * once spent, the pass publishes what it reached and the next pass continues, so a large backlog is checked over
     * several passes and the sealer thread goes on sealing. A pass always makes at least one such check.
     */
    static final long PASS_BUDGET_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);

    static final String NO_STORE = "no history store is configured (storage.history.stores): with the body archive, "
            + "bodies are stripped only once every store holds a checked copy";

    private final AppLedgerStore ledger;
    private final StateHistorySegment.ChainIdentity chain;
    private final Path segmentsDir;
    private final LocalStateHistorySource local;
    private final LongSupplier clockMs;
    /** The oldest height still queued for sealing on this node; {@link Long#MAX_VALUE} when none is. */
    private final LongSupplier oldestQueued;
    private final long maxAgeNanos;
    /** Monotonic time for a published value's age; {@link System#nanoTime} unless a test sets another. */
    private volatile LongSupplier nanoClock = System::nanoTime;
    private final Logger log;
    private final StateHistoryArchiveView.Manifests manifests = new StateHistoryArchiveView.Manifests();
    private volatile Stores stores = Stores.NONE;
    /** The horizon of rules 1 and 2 (anchor less keep-blocks, sinks, cutover cap); the runtime provides it. */
    private volatile LongSupplier horizon = () -> Long.MIN_VALUE;
    private volatile boolean stopping;

    // Sealer thread only (refused is also counted by status).
    private final Set<String> nodeChecked = new HashSet<>();
    private final Set<String> storeChecked = new HashSet<>();
    private final Map<String, String> refused = new java.util.concurrent.ConcurrentHashMap<>();

    // Written by the sealer thread; read by the tick and status.
    private volatile Published published;
    /** The merged ranges of known segments with a body part, as of the last pass (status). */
    private volatile List<long[]> bodyRuns = List.of();
    private volatile int nodeChecks;
    private volatile int storeChecks;
    private volatile int fetched;
    private volatile String lastError;

    /**
     * @param oldestQueued the oldest height still queued for sealing on this node, {@link Long#MAX_VALUE} when none
     * @param maxAgeMs     the age at which a published value is stale: two coverage passes
     */
    StateHistoryBodyArchive(AppLedgerStore ledger, StateHistorySegment.ChainIdentity chain, Path directory,
                            LongSupplier clockMs, LongSupplier oldestQueued, long maxAgeMs, Logger log) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.chain = Objects.requireNonNull(chain, "chain");
        this.segmentsDir = directory.resolve(StateHistorySegment.SEGMENTS);
        this.local = new LocalStateHistorySource(directory);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.oldestQueued = Objects.requireNonNull(oldestQueued, "oldestQueued");
        this.maxAgeNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxAgeMs);
        this.log = Objects.requireNonNull(log, "log");
    }

    void stores(Stores stores) {
        this.stores = Objects.requireNonNull(stores, "stores");
    }

    void horizon(LongSupplier rules) {
        this.horizon = Objects.requireNonNull(rules, "rules");
    }

    void stop() {
        stopping = true;
    }

    /** The monotonic clock a published value's age is measured with (tests). */
    void nanoClock(LongSupplier nanos) {
        this.nanoClock = Objects.requireNonNull(nanos, "nanos");
    }

    /**
     * The highest height the tick may strip through by rule 3: archived-through, if it was published within two
     * coverage passes and is above the body cursor; otherwise {@link Long#MIN_VALUE} (nothing). The age is monotonic,
     * so a wall clock that moves does not change it.
     */
    long strippableThrough() {
        Published value = published;
        if (value == null || nanoClock.getAsLong() - value.atNanos() > maxAgeNanos) {
            return Long.MIN_VALUE;
        }
        return value.through();
    }

    Optional<Published> published() {
        return Optional.ofNullable(published);
    }

    /** Publishes "nothing archived" (a failed archive check): the tick strips nothing on this value. */
    void hold(String reason) {
        long cursor = ledger.pruneCursor();
        published = new Published(cursor, cursor, clockMs.getAsLong(), nanoClock.getAsLong(), reason);
    }

    /** One recomputation of archived-through (the sealer's coverage pass). */
    void pass() throws IOException {
        long cursor = ledger.pruneCursor();
        long now = clockMs.getAsLong();
        long nowNanos = nanoClock.getAsLong();
        Stores current = stores;
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(local, chain, manifests);
        Map<String, StateHistoryArchiveView.Segment> localSegments = new HashMap<>();
        view.segments().forEach(segment -> localSegments.put(segment.name(), segment));
        // A segment checked earlier in this run counts only while its local copy is there: one that went is fetched
        // and checked again, its store check included.
        for (java.util.Iterator<String> names = nodeChecked.iterator(); names.hasNext(); ) {
            String name = names.next();
            if (!localSegments.containsKey(name)) {
                names.remove();
                storeChecked.remove(name);
            }
        }
        Map<String, StateHistoryArchiveView.Segment> known = new LinkedHashMap<>(localSegments);
        current.segments().forEach(segment -> known.putIfAbsent(segment.name(), segment));
        bodyRuns = runs(known.values());
        if (!current.configured()) {
            published = new Published(cursor, cursor, now, nowNanos, NO_STORE);
            return;
        }
        long rules = horizon.getAsLong();
        long tip = ledger.tipHeight();
        // Never past a height this node still has to seal: its seal reads that height's bodies from the ledger.
        long sealedBelow = oldestQueued.getAsLong();
        long at = cursor;
        String heldBy = null;
        boolean checked = false;
        while (!stopping) {
            long next = at + 1;
            if (next > tip || next > rules) {
                break;
            }
            if (next >= sealedBelow) {
                heldBy = "height " + next + " is not sealed here yet";
                break;
            }
            List<StateHistoryArchiveView.Segment> localCandidates = new ArrayList<>();
            List<StateHistoryArchiveView.Segment> storeCandidates = new ArrayList<>();
            StateHistoryArchiveView.Segment ahead = null;
            StateHistoryArchiveView.Segment withoutBodies = null;
            for (StateHistoryArchiveView.Segment segment : known.values()) {
                if (segment.from() <= next && segment.to() >= next) {
                    if (segment.to() > tip) {
                        ahead = segment; // not yet: this node has not reached its end
                    } else if (localSegments.containsKey(segment.name())) {
                        if (segment.hasBodies()) {
                            localCandidates.add(segment);
                        } else {
                            withoutBodies = segment; // a store segment with a body part may still cover the height
                        }
                    } else {
                        storeCandidates.add(segment);
                    }
                }
            }
            // A segment is fetched only for a height no local copy covers.
            List<StateHistoryArchiveView.Segment> candidates = localCandidates.isEmpty() ? storeCandidates
                    : localCandidates;
            if (candidates.isEmpty()) {
                heldBy = ahead != null
                        ? "segment " + ahead.name() + " ends above this node's tip " + tip + ": not yet"
                        : withoutBodies != null ? noBodyPart(withoutBodies)
                        : "height " + next + " is in no sealed segment yet (a gap, or not sealed)";
                break;
            }
            // The budget is weighed once per height, so every candidate of a height is tried in the same pass.
            boolean unchecked = candidates.stream().anyMatch(candidate -> !nodeChecked.contains(candidate.name())
                    || !storeChecked.contains(candidate.name()));
            if (unchecked && checked && nanoClock.getAsLong() - nowNanos > PASS_BUDGET_NANOS) {
                heldBy = "this coverage pass's time budget is spent at height " + next + "; the next pass continues";
                break;
            }
            checked |= unchecked;
            candidates.sort(Comparator.comparingLong(StateHistoryArchiveView.Segment::to).reversed());
            String reason = null;
            StateHistoryArchiveView.Segment passed = null;
            for (StateHistoryArchiveView.Segment candidate : candidates) {
                String why = qualify(candidate, localSegments, cursor, current);
                if (why == null) {
                    passed = candidate;
                    break;
                }
                reason = reason == null ? why : reason;
                if (candidates == storeCandidates && nodeChecked.contains(candidate.name())) {
                    break; // fetched, checked, and only waiting (its store marker or check): no second fetch here
                }
            }
            if (passed == null) {
                heldBy = reason;
                break;
            }
            at = Math.min(passed.to(), sealedBelow - 1);
        }
        published = new Published(cursor, Math.max(cursor, at), now, nowNanos, heldBy);
    }

    /** {@code null} when {@code segment} counts for archived-through now; otherwise why not. */
    private String qualify(StateHistoryArchiveView.Segment segment,
                           Map<String, StateHistoryArchiveView.Segment> localSegments, long cursor, Stores current) {
        String name = segment.name();
        if (!segment.hasBodies()) {
            return noBodyPart(segment);
        }
        String failed = refused.get(name);
        if (failed != null) {
            return failed;
        }
        if (!nodeChecked.contains(name)) {
            StateHistoryArchiveView.Segment localCopy = localSegments.get(name);
            if (localCopy == null) {
                try {
                    localCopy = fetch(segment, current);
                    localSegments.put(name, localCopy);
                } catch (IOException | RuntimeException failure) {
                    lastError = "fetching segment " + name + " from a store failed: "
                            + StateHistoryArchiveView.describe(failure);
                    return lastError;
                }
            }
            try {
                nodeCheck(localCopy, cursor);
                nodeChecked.add(name);
                nodeChecks++;
            } catch (StateHistoryRefusal mismatch) {
                String reason = "segment " + name + "'s body part does not match this node's blocks: "
                        + mismatch.getMessage();
                refused.put(name, reason);
                lastError = reason;
                log.error("State history: {}; bodies are not stripped there", reason);
                return reason;
            } catch (Exception failure) {
                lastError = "checking segment " + name + "'s body part failed: "
                        + StateHistoryArchiveView.describe(failure);
                return lastError;
            }
        }
        if (!current.listedInEveryStore(StateHistorySource.Kind.SEGMENT, name)) {
            return "segment " + name + " is not yet held by every history store";
        }
        if (!storeChecked.contains(name)) {
            // The fresh store check: once, as the segment enters the horizon; a size listing never counts.
            List<StateHistoryFolder.StoreCopies.CopyFile> files = segment.bodyFiles().stream()
                    .map(file -> new StateHistoryFolder.StoreCopies.CopyFile(file.name(), file.bytes(),
                            file.sha256())).toList();
            Optional<StateHistoryFolder.StoreCopies.Problem> problem = current.confirmEveryStore(
                    StateHistorySource.Kind.SEGMENT, name, files);
            if (problem.isPresent()) {
                lastError = "segment " + name + "'s body objects are not confirmed in every store: "
                        + problem.get().reason();
                return lastError;
            }
            storeChecked.add(name);
            storeChecks++;
        }
        return null;
    }

    private static String noBodyPart(StateHistoryArchiveView.Segment segment) {
        return "segment " + segment.name() + " has no body part (sealed before storage.history.archive-bodies was on)";
    }

    /**
     * The node-side check: the local body chunks of {@code segment}, one at a time, by compressed and decoded SHA-256
     * against the manifest, and record by record against this node's blocks above the body cursor (below it the
     * blocks are already stubs). A difference is a refusal naming the height.
     */
    void nodeCheck(StateHistoryArchiveView.Segment segment, long cursor) throws Exception {
        StateHistoryArchiveView view = StateHistoryArchiveView.ofSegments(local, List.of(segment));
        view.readBodies(segment, segment.from(), segment.to(), () -> stopping, (height, messages) -> {
            // The tick may strip while this runs, but only heights an earlier checked segment covers.
            if (height <= cursor || height <= ledger.pruneCursor()) {
                return;
            }
            AppBlock block = ledger.block(height).orElseThrow(() -> new StateHistoryRefusal(height,
                    "this node has no block at height " + height));
            List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> own = block.messages();
            if (equal(own, messages) || height <= ledger.pruneCursor()) {
                return; // equal, or stripped since the cursor was read (a block and its cursor go together)
            }
            if (own.size() != messages.size()) {
                throw new StateHistoryRefusal(height, "the body part holds " + messages.size()
                        + " messages of height " + height + ", the block " + own.size());
            }
            for (int ordinal = 0; ordinal < own.size(); ordinal++) {
                if (!Arrays.equals(messages.get(ordinal), StateHistoryChunks.encodeMessage(own.get(ordinal)))) {
                    throw new StateHistoryRefusal(height, "the archived message at ordinal " + ordinal
                            + " of height " + height + " differs from the block's");
                }
            }
        });
    }

    private static boolean equal(List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> own,
                                 List<byte[]> archived) {
        if (own.size() != archived.size()) {
            return false;
        }
        for (int ordinal = 0; ordinal < own.size(); ordinal++) {
            if (!Arrays.equals(archived.get(ordinal), StateHistoryChunks.encodeMessage(own.get(ordinal)))) {
                return false;
            }
        }
        return true;
    }

    /** Fetches a segment no local copy holds into the archive, as import does: whole, checked, then renamed in. */
    private StateHistoryArchiveView.Segment fetch(StateHistoryArchiveView.Segment segment, Stores current)
            throws IOException {
        Path target = segmentsDir.resolve(segment.name());
        if (Files.exists(target)) {
            throw new IOException("segments/" + segment.name() + " is in the archive but incomplete; it is not "
                    + "replaced");
        }
        Files.createDirectories(segmentsDir);
        Path temporary = segmentsDir.resolve(StateHistorySegment.TEMP_PREFIX + "fetch-" + segment.name());
        StateHistorySegment.deleteTree(temporary);
        try {
            current.fetchSegment(segment.name(), temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            StateHistorySegment.fsync(segmentsDir);
        } finally {
            StateHistorySegment.deleteTree(temporary);
        }
        fetched++;
        log.info("State history: fetched segment {} from a store to check its body part", segment.name());
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(local, chain, manifests);
        return view.segments().stream().filter(found -> found.name().equals(segment.name())).findFirst()
                .orElseThrow(() -> new IOException("segment " + segment.name() + " is not complete after its fetch"));
    }

    /** The merged ranges of {@code segments} with a body part, in height order. */
    private static List<long[]> runs(java.util.Collection<StateHistoryArchiveView.Segment> segments) {
        List<StateHistoryArchiveView.Segment> withBodies = new ArrayList<>(segments.stream()
                .filter(StateHistoryArchiveView.Segment::hasBodies).toList());
        withBodies.sort(Comparator.comparingLong(StateHistoryArchiveView.Segment::from));
        List<long[]> runs = new ArrayList<>();
        for (StateHistoryArchiveView.Segment segment : withBodies) {
            long[] last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            if (last != null && segment.from() <= last[1] + 1) {
                last[1] = Math.max(last[1], segment.to());
            } else {
                runs.add(new long[]{segment.from(), segment.to()});
            }
        }
        return List.copyOf(runs);
    }

    /**
     * The lowest height from which every height up to the body cursor is in a known segment with a body part; the
     * cursor + 1 when the cursor's height is in none.
     */
    private static long archivedFrom(List<long[]> runs, long cursor) {
        for (long[] run : runs) {
            if (run[0] <= cursor && run[1] >= cursor) {
                return run[0];
            }
        }
        return cursor + 1;
    }

    /** The body archive's part of {@code storage.history} (D11); a store-less archive is {@code DEGRADED}. */
    void addStatus(Map<String, Object> status) {
        long cursor = ledger.pruneCursor();
        status.put("archiveBodies", true);
        status.put("bodyCursor", cursor);
        Published value = published;
        status.put("archivedThrough", value == null ? cursor : Math.max(cursor, value.through()));
        status.put("archivedThroughAtMs", value == null ? 0L : value.atMs());
        if (cursor > 0) {
            long from = archivedFrom(bodyRuns, cursor);
            status.put("bodiesArchivedFrom", from);
            if (from > 1) {
                Map<String, Object> notArchived = new LinkedHashMap<>();
                notArchived.put("from", 1L);
                notArchived.put("to", from - 1);
                status.put("bodiesNotArchived", notArchived);
            }
        }
        status.put("bodySegmentsChecked", nodeChecks);
        status.put("bodySegmentsStoreChecked", storeChecks);
        status.put("bodySegmentsFetched", fetched);
        status.put("bodySegmentsRefused", refused.size());
        String error = lastError;
        if (error != null) {
            status.put("bodyLastError", error);
        }
        if (!stores.configured()) {
            status.put("bodyArchiveDegraded", NO_STORE);
            Object state = status.get("state");
            if ("OK".equals(state) || "LAGGING".equals(state)) {
                status.put("state", "DEGRADED");
            }
        }
    }
}
