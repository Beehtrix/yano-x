package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationFormat;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.UnixFsCid;
import org.yanoproject.x.framework.runtime.appchain.StateExporter;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The state-publication worker (ADR-059 §7 framework addition 14, design §4.1 and §5.3): the publisher, the mirror,
 * checkpoints and backfill, behind a narrow interface. {@link ScriptAnchorService} keeps target selection and the
 * sign-time check ({@link AnchorPublicationGate}); this component only exports this node's own published state,
 * writes it to this node's stores and reads it back.
 *
 * <ul>
 *   <li><b>Change sets.</b> {@link #exportChangeSet} writes this node's own change set between two retained roots to
 *       a local spool file. {@link #publish} reads it back from every store in parallel, writes it only to targets
 *       that lack it (the leader publishes, members mirror), and completes as soon as {@code min-retrievable}
 *       distinct targets serve the bytes.</li>
 *   <li><b>Checkpoints.</b> A lease is taken when the advance is built or verified ({@link #leaseCheckpoint}); the
 *       export runs once that advance is confirmed on L1 and L1-stable (or on demand, for a member asked to attest);
 *       an unconfirmed lease below a confirmed advance is dropped, and a lapsed lease skips the checkpoint.</li>
 *   <li><b>Backfill.</b> Every anchored change set since the backfill cutoff (the newest checkpoint that is attested
 *       by an L1-stable advance and retrievable from {@code min-retrievable} stores) is an obligation, whether this
 *       node signed it or never saw it: it comes from the confirmed L1 anchors. Stores that lack one get it again
 *       from the local spool, a re-export, or bytes fetched and verified elsewhere. While an {@code independent}
 *       store lacks one, the trust label shows the reduced guarantee (G12).</li>
 * </ul>
 *
 * <p>Every export, write and read runs on the worker's executors and is cooperatively cancellable; {@link #close}
 * waits for running exports, so the ledger never closes under one.</p>
 *
 * <p>Developer note for the runbook ({@code docs/appchain/STATE_PUBLICATION.md}, P6): the spool directory
 * ({@code <ledger>-publication}) is a cache next to the ledger, never authoritative state. Deleting it costs
 * re-exports, and it drops the recorded backfill obligations: confirmed anchors after the deletion are recorded
 * again, earlier ones are not.</p>
 */
final class StatePublicationWorker implements AutoCloseable {
    private static final HexFormat HEX = HexFormat.of();
    private static final String INDEX = "published.idx";
    private static final String ATTESTED = "attested.idx";
    static final long BACKFILL_INTERVAL_MS = 60_000;
    /** Periodic re-reads of objects already verified on a store happen at most this often... */
    static final long REVALIDATE_INTERVAL_MS = 3_600_000;
    /** ...and read at most this many bytes per backfill run (dirty targets are not bounded by it). */
    static final long REVALIDATE_BUDGET_BYTES = 512L << 20;
    private static final long CLOSE_WAIT_MS = 60_000;

    /** A root at a height; height 0 with the zero root is the bootstrap's empty trie. */
    record Point(long height, byte[] root) {
        Point {
            Objects.requireNonNull(root, "root");
            if (root.length != 32 || height < 0) {
                throw new IllegalArgumentException("invalid point");
            }
            root = root.clone();
        }

        @Override
        public byte[] root() {
            return root.clone();
        }

        String hex() {
            return HEX.formatHex(root);
        }
    }

    /** This node's own change set (or a checkpoint object), spooled. */
    record Export(Point base, Point target, ObjectDigest digest, Path file, String key) {
    }

    /**
     * What a read-back found.
     *
     * @param counted     distinct targets, counted by target id, whose bytes match (on a mainnet domain, file
     *                    targets never count)
     * @param cidMismatch IPFS targets whose Kubo reported another CID: unavailable for this object
     * @param unreadable  targets that failed to write or read, by alias
     */
    record Readback(int counted, Set<String> matching, Set<String> cidMismatch, Set<String> unreadable) {
    }

    /** A checkpoint this node leased, and how far its export got. */
    record Checkpoint(long height, byte[] root, State state, CheckpointManifest manifest) {
        enum State { LEASED, EXPORTING, READY, FAILED }
    }

    /** Something that may fail on I/O. */
    @FunctionalInterface
    interface IoWork<T> {
        T run() throws IOException;
    }

    private final String chainId;
    private final PublicationIdentity identity;
    private final DisclosureRules rules;
    private final long checkpointInterval;
    private final StateExporter exporter;
    private final PublicationStores stores;
    private final boolean mainnet;
    private final int minRetrievable;
    private final Path spool;
    private final ExecutorService background;
    private final ExecutorService io;
    private final LongSupplier clock;
    private final long timeoutMs;
    private final Logger log;

    private final Object exportGuard = new Object();
    private int activeExports;
    private boolean closed;

    private final Map<String, Export> exports = new ConcurrentHashMap<>();
    private final Map<String, CheckpointJob> checkpoints = new ConcurrentHashMap<>();
    /** Backfill obligations since the cutoff, by key; guarded by {@code this}. */
    private final Map<String, Obligation> obligations = new LinkedHashMap<>();
    /** Attestations confirmed on L1, oldest first; guarded by {@code this}. */
    private final List<Attestation> attestations = new ArrayList<>();
    /** When each (object key, store alias) last read back correctly; 0 means it must be re-checked. */
    private final Map<String, Long> verifiedAt = new ConcurrentHashMap<>();
    /** Checkpoint roots already found retrievable from min-retrievable stores. */
    private final Set<String> retrievableCheckpoints = ConcurrentHashMap.newKeySet();
    /** Manifests fetched from a store for checkpoints this node did not export itself. */
    private final Map<String, CheckpointManifest> fetchedManifests = new ConcurrentHashMap<>();
    private final AtomicLong lastBackfillAt = new AtomicLong(Long.MIN_VALUE / 2);
    private volatile Future<?> backfillRun;
    private volatile long backfillStartedAt;
    private volatile long backfillCutoff;
    /** A stable, attested checkpoint waits only for an independent store: the guarantee stays reduced (V-1). */
    private volatile boolean independentBlocksCutoff;
    private volatile long lastRevalidationAt;
    private volatile boolean backfillPending;
    private volatile boolean independentLagging;
    private volatile long lastPublishedMs;
    private volatile long lastChangeSetBytes;
    private final Map<String, Boolean> storeUp = new ConcurrentHashMap<>();
    private final Set<String> cidMismatches = ConcurrentHashMap.newKeySet();
    /** The leader publishes checkpoints and needs them read back before it attests; members compare their own. */
    private volatile boolean checkpointLeader = true;
    private volatile boolean mirror = true;
    private volatile long stableAnchoredHeight;

    StatePublicationWorker(String chainId, PublicationIdentity identity, DisclosureRules rules,
                           long checkpointInterval, StateExporter exporter, PublicationStores stores, boolean mainnet,
                           int minRetrievable, Path spool, ExecutorService background, ExecutorService io,
                           LongSupplier clock, long timeoutMs, Logger log) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.identity = Objects.requireNonNull(identity, "identity");
        this.rules = Objects.requireNonNull(rules, "rules");
        this.checkpointInterval = checkpointInterval;
        this.exporter = Objects.requireNonNull(exporter, "exporter");
        this.stores = Objects.requireNonNull(stores, "stores");
        this.mainnet = mainnet;
        this.minRetrievable = minRetrievable;
        this.spool = Objects.requireNonNull(spool, "spool");
        this.background = Objects.requireNonNull(background, "background");
        this.io = Objects.requireNonNull(io, "io");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timeoutMs = timeoutMs;
        this.log = Objects.requireNonNull(log, "log");
        try {
            Files.createDirectories(spool);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot create the publication spool directory", failure);
        }
        loadIndexes();
        sweepSpool();
    }

    /**
     * This node's role: the leader writes checkpoints and reads them back before it may attest; a member writes only
     * when it mirrors, and compares an attestation with its own export.
     */
    void role(boolean leader, boolean mirrors) {
        this.checkpointLeader = leader;
        this.mirror = mirrors;
    }

    PublicationIdentity identity() {
        return identity;
    }

    long checkpointInterval() {
        return checkpointInterval;
    }

    boolean mainnet() {
        return mainnet;
    }

    boolean anyIpfs() {
        return stores.targets().stream().anyMatch(PublicationStores.Target::ipfs);
    }

    /** True when the advance from {@code spent} to {@code target} makes {@code target}'s root a checkpoint root. */
    boolean checkpointRoot(long spent, long target) {
        return checkpointInterval > 0 && target > spent && Math.floorDiv(target, checkpointInterval)
                > Math.floorDiv(spent, checkpointInterval);
    }

    // ------------------------------------------------------------------ guarded exports

    private <T> T exporting(IoWork<T> work) throws IOException {
        synchronized (exportGuard) {
            if (closed) {
                throw new CancellationException("the publication worker is closed");
            }
            activeExports++;
        }
        try {
            return work.run();
        } finally {
            synchronized (exportGuard) {
                activeExports--;
                exportGuard.notifyAll();
            }
        }
    }

    // ------------------------------------------------------------------ change sets

    /**
     * The size of the change set between two retained roots, without keeping its bytes (the G1 step search).
     *
     * @throws org.yanoproject.x.framework.publication.FormatLimitExceededException when it would pass 4 GiB
     */
    long changeSetSize(Point base, Point target) throws IOException {
        return exporting(() -> exporter.writeChangeSet(identity, rules, base.height(), base.root(), target.height(),
                target.root(), OutputStream.nullOutputStream()).size());
    }

    /** This node's own change set between two retained roots, spooled; cached per {@code (base, target)}. */
    Export exportChangeSet(Point base, Point target) throws IOException {
        String key = PublicationKeys.changeSet(identity, base.root(), target.root());
        Export cached = exports.get(key);
        if (cached != null && Files.isRegularFile(cached.file())) {
            return cached;
        }
        Export export = exporting(() -> {
            Path file = spoolFile(key);
            Path temporary = Files.createTempFile(spool, "export-", ".part");
            try {
                ObjectDigest digest;
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                    digest = exporter.writeChangeSet(identity, rules, base.height(), base.root(), target.height(),
                            target.root(), out);
                }
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return new Export(base, target, digest, file, key);
            } finally {
                Files.deleteIfExists(temporary);
            }
        });
        exports.put(key, export);
        lastChangeSetBytes = export.digest().size();
        return export;
    }

    /** A change set this node already spooled, or empty. */
    Optional<Export> spooled(byte[] baseRoot, byte[] targetRoot) {
        return Optional.ofNullable(exports.get(PublicationKeys.changeSet(identity, baseRoot, targetRoot)));
    }

    /** Drops a spooled change set nobody recorded (a member job removed without a signature). */
    void discard(Export export) {
        synchronized (this) {
            if (obligations.containsKey(export.key())) {
                return;
            }
        }
        exports.remove(export.key());
        deleteQuietly(export.file());
    }

    /**
     * Reads {@code export} back from every store, in parallel, and, when {@code write} (the leader publishes; a
     * member mirrors), writes it only to targets that lack it. Only distinct targets whose bytes hash and size-match
     * count; an IPFS target whose Kubo reports a different CID is unavailable for this object. Returns as soon as
     * {@code quorum} targets count (0: wait for every target), and within {@code timeoutMs}. Targets still running
     * when the quorum is reached are left to finish (each call is bounded by its store), so a slower store still gets
     * its copy and its status; targets still running at the deadline are cancelled.
     */
    Readback publish(Export export, boolean write, int quorum, long deadlineMs) {
        List<PublicationStores.Target> targets = stores.targets();
        ExecutorCompletionService<TargetOutcome> completion = new ExecutorCompletionService<>(io);
        List<Future<TargetOutcome>> futures = new ArrayList<>();
        for (PublicationStores.Target target : targets) {
            futures.add(completion.submit(() -> targetOutcome(target, export, write)));
        }
        Set<String> matching = new LinkedHashSet<>();
        Set<String> cidMismatch = new LinkedHashSet<>();
        Set<String> unreadable = new LinkedHashSet<>();
        Set<String> counted = new LinkedHashSet<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        boolean quorumReached = false;
        try {
            for (int done = 0; done < targets.size(); done++) {
                long remaining = deadline - System.nanoTime();
                Future<TargetOutcome> next = remaining <= 0 ? completion.poll()
                        : completion.poll(remaining, TimeUnit.NANOSECONDS);
                if (next == null) {
                    break;
                }
                TargetOutcome outcome;
                try {
                    outcome = next.get();
                } catch (ExecutionException | CancellationException failed) {
                    continue;
                }
                switch (outcome.result()) {
                    case MATCH -> {
                        matching.add(outcome.target().alias());
                        if (!mainnet || !outcome.target().file()) {
                            counted.add(outcome.target().targetId());
                        }
                    }
                    case CID_MISMATCH -> cidMismatch.add(outcome.target().alias());
                    case UNREADABLE -> unreadable.add(outcome.target().alias());
                }
                if (quorum > 0 && counted.size() >= quorum) {
                    quorumReached = true;
                    break;
                }
            }
        } catch (InterruptedException interrupted) {
            futures.forEach(future -> future.cancel(true));
            Thread.currentThread().interrupt();
            throw new CancellationException("publication cancelled");
        }
        if (!quorumReached) {
            futures.forEach(future -> future.cancel(true));
        }
        for (PublicationStores.Target target : targets) {
            if (!matching.contains(target.alias()) && !cidMismatch.contains(target.alias())
                    && !unreadable.contains(target.alias()) && quorum <= 0) {
                unreadable.add(target.alias()); // timed out
            }
        }
        if (write && counted.size() >= minRetrievable) {
            lastPublishedMs = clock.getAsLong();
        }
        return new Readback(counted.size(), matching, cidMismatch, unreadable);
    }

    private enum Result { MATCH, CID_MISMATCH, UNREADABLE }

    private record TargetOutcome(PublicationStores.Target target, Result result) {
    }

    private TargetOutcome targetOutcome(PublicationStores.Target target, Export export, boolean write) {
        if (readsBack(target, export.key(), export.digest())) {
            return new TargetOutcome(target, Result.MATCH);
        }
        if (!write || !target.store().canWrite()) {
            return new TargetOutcome(target, Result.UNREADABLE);
        }
        try {
            StatePublicationStore.PutResult result = target.store().put(export.key(), export.file(),
                    export.digest().contentHash(), export.digest().size(), export.digest().cid());
            String expected = UnixFsCid.toText(export.digest().cid());
            if (result.reportedCid().isPresent() && !result.reportedCid().get().equals(expected)) {
                if (cidMismatches.add(target.alias())) {
                    log.warn("App-chain '{}': store '{}' reported a CID other than the in-house one; that IPFS target"
                            + " is unavailable for published state until it matches", chainId, target.alias());
                }
                return new TargetOutcome(target, Result.CID_MISMATCH);
            } else if (result.reportedCid().isPresent()) {
                cidMismatches.remove(target.alias());
            }
        } catch (IOException | RuntimeException failure) {
            markDirty(target.alias());
            log.warn("App-chain '{}': publication write to store '{}' failed (errorType={})", chainId,
                    target.alias(), failure.getClass().getSimpleName());
            return new TargetOutcome(target, Result.UNREADABLE);
        }
        return new TargetOutcome(target, readsBack(target, export.key(), export.digest())
                ? Result.MATCH : Result.UNREADABLE);
    }

    private boolean readsBack(PublicationStores.Target target, String key, ObjectDigest expected) {
        boolean match = false;
        boolean failed = false;
        if (target.store().canRead() && !(target.ipfs() && cidMismatches.contains(target.alias()))) {
            try {
                Optional<InputStream> opened = target.store().open(key, Optional.of(expected.cid()),
                        expected.size() + 1);
                if (opened.isPresent()) {
                    try (InputStream in = opened.get()) {
                        match = ObjectDigest.of(in, expected.size()).sameBytes(expected);
                    }
                }
            } catch (IOException | RuntimeException failure) {
                failed = true;
            }
        }
        String pair = key + "|" + target.alias();
        if (match) {
            storeUp.put(target.alias(), true);
            verifiedAt.put(pair, clock.getAsLong());
        } else if (failed) {
            // V-2: only a failing store puts every object it holds back on the re-check list.
            storeUp.put(target.alias(), false);
            verifiedAt.remove(pair);
            markDirty(target.alias());
        } else {
            // A clean absence (a new object, before its write) concerns this object on this store alone.
            verifiedAt.remove(pair);
        }
        return match;
    }

    /** A failure on a target: every object it holds is re-checked by the next backfill. */
    private void markDirty(String alias) {
        verifiedAt.replaceAll((pair, at) -> pair.endsWith("|" + alias) ? 0L : at);
    }

    // ------------------------------------------------------------------ checkpoints

    /**
     * Takes the export lease of a checkpoint root, when the advance is built (leader) or {@code verifyAdvance} passes
     * (member). The lease lapses after {@code 2 × K} blocks (G10); a lease that cannot be taken skips the checkpoint.
     * The two newest are kept; an older one is superseded unless its export is running.
     */
    void leaseCheckpoint(long height, byte[] root) {
        if (checkpointInterval <= 0) {
            return;
        }
        String id = HEX.formatHex(root);
        if (checkpoints.containsKey(id)) {
            return;
        }
        StateExporter.Lease lease;
        try {
            lease = exporter.lease(height, 2 * checkpointInterval);
        } catch (RuntimeException notRetained) {
            log.warn("App-chain '{}': the checkpoint at height {} cannot be leased; it is skipped", chainId, height);
            return;
        }
        checkpoints.put(id, new CheckpointJob(height, root.clone(), lease));
        List<CheckpointJob> ordered = new ArrayList<>(checkpoints.values());
        ordered.sort((a, b) -> Long.compare(b.height, a.height));
        for (int i = 2; i < ordered.size(); i++) {
            CheckpointJob old = ordered.get(i);
            if (old.state != Checkpoint.State.EXPORTING) {
                checkpoints.remove(HEX.formatHex(old.root));
                old.drop(); // superseded: its kept parts leave the spool too
            }
        }
    }

    /** The checkpoint at {@code root}, when this node leased it. */
    Optional<Checkpoint> checkpoint(byte[] root) {
        CheckpointJob job = checkpoints.get(HEX.formatHex(root));
        return job == null ? Optional.empty() : Optional.of(job.view());
    }

    /** The newest checkpoint this node exported, published and read back, not yet attested. */
    Optional<Checkpoint> newestReadyCheckpoint() {
        OptionalLong latest = latestAttestedHeight();
        return checkpoints.values().stream()
                .filter(job -> job.state == Checkpoint.State.READY)
                .filter(job -> latest.isEmpty() || job.height > latest.getAsLong())
                .max((a, b) -> Long.compare(a.height, b.height))
                .map(CheckpointJob::view);
    }

    /** Starts the export of a leased checkpoint now (a member asked to attest it), unless it runs or ran. */
    void exportCheckpointNow(byte[] root) {
        CheckpointJob job = checkpoints.get(HEX.formatHex(root));
        if (job != null) {
            job.start();
        }
    }

    /**
     * An advance to {@code height} with {@code root} is confirmed on canonical L1 (G6): the checkpoint at exactly that
     * point is confirmed, and leases at or below it that no confirmed advance produced (abandoned targets) are
     * dropped, so they are never exported or attested.
     */
    void anchored(long height, byte[] root, long l1Slot) {
        for (CheckpointJob job : List.copyOf(checkpoints.values())) {
            if (job.height == height && Arrays.equals(job.root, root)) {
                job.confirmedAtSlot = l1Slot;
            } else if (job.height <= height && job.confirmedAtSlot < 0
                    && job.state == Checkpoint.State.LEASED) {
                checkpoints.remove(HEX.formatHex(job.root));
                job.drop();
            }
        }
    }

    /**
     * The advance whose transaction carried a checkpoint attestation is confirmed on L1. The backfill cutoff moves
     * only once that advance is L1-stable and the checkpoint is retrievable.
     */
    synchronized void attestationConfirmed(Point checkpoint, String txHash, long attestingHeight, long l1Slot) {
        for (Attestation existing : attestations) {
            if (existing.txHash.equals(txHash)) {
                return;
            }
        }
        attestations.add(new Attestation(checkpoint, txHash, attestingHeight, l1Slot));
        persistIndexes();
        log.info("App-chain '{}': checkpoint at height {} attested on L1 (tx {})", chainId, checkpoint.height(),
                txHash);
    }

    /** An L1 rollback to {@code slot}: confirmations above it no longer hold (G6). */
    synchronized void onL1Rollback(long slot) {
        boolean changed = attestations.removeIf(attestation -> attestation.l1Slot > slot);
        for (CheckpointJob job : checkpoints.values()) {
            if (job.confirmedAtSlot > slot) {
                job.confirmedAtSlot = -1;
            }
        }
        if (changed) {
            // The cutoff returns to the newest attestation still on canonical L1. It only ever moved for an
            // L1-stable attestation, so obligations retired below it stay retired.
            long previous = backfillCutoff;
            backfillCutoff = attestations.stream().mapToLong(attestation -> attestation.checkpoint.height())
                    .filter(height -> height <= previous).max().orElse(0L);
            retrievableCheckpoints.clear();
            persistIndexes();
            log.warn("App-chain '{}': L1 rolled back to slot {}; checkpoint attestations above it are withdrawn",
                    chainId, slot);
        }
    }

    synchronized OptionalLong latestAttestedHeight() {
        return attestations.stream().mapToLong(attestation -> attestation.checkpoint.height()).max();
    }

    // ------------------------------------------------------------------ backfill

    /** Records a change set this node published, verified or signed, as a backfill obligation. */
    void record(Export export) {
        record(export.base(), export.target(), export.digest());
    }

    /**
     * Records an anchored change set from a confirmed L1 advance (G7), whether or not this node signed or saw it; its
     * digest is computed from this node's own tries by the next backfill.
     */
    void confirmedAdvance(Point base, Point target) {
        record(base, target, spooled(base.root(), target.root()).map(Export::digest).orElse(null));
    }

    private synchronized void record(Point base, Point target, ObjectDigest digest) {
        if (target.height() <= backfillCutoff) {
            return;
        }
        String key = PublicationKeys.changeSet(identity, base.root(), target.root());
        Obligation existing = obligations.get(key);
        if (existing != null && (existing.digest != null || digest == null)) {
            return;
        }
        obligations.put(key, new Obligation(base, target, digest, key));
        persistIndexes();
    }

    /** Asks the next tick to re-check every store at once (after an override, an outage or a failed publication). */
    void requestBackfill() {
        verifiedAt.replaceAll((pair, at) -> 0L);
        lastBackfillAt.set(Long.MIN_VALUE / 2);
    }

    /**
     * Periodic work: exports checkpoints whose advance is confirmed and L1-stable, releases lapsed leases, cancels
     * work that overran its timeout, and runs backfill at most every {@value #BACKFILL_INTERVAL_MS} ms.
     */
    void tick(long stableAnchoredHeight) {
        this.stableAnchoredHeight = stableAnchoredHeight;
        long now = clock.getAsLong();
        for (CheckpointJob job : List.copyOf(checkpoints.values())) {
            if (!job.lease.active() && job.state != Checkpoint.State.READY) {
                job.fail("its export lease lapsed (more than two checkpoint intervals)");
            } else if (job.state == Checkpoint.State.LEASED && job.confirmedAtSlot >= 0
                    && job.height <= stableAnchoredHeight) {
                job.start();
            }
        }
        Future<?> running = backfillRun;
        if (running != null && !running.isDone() && now - backfillStartedAt > timeoutMs) {
            running.cancel(true);
            log.warn("App-chain '{}': a publication backfill run passed its timeout and was cancelled", chainId);
        }
        long last = lastBackfillAt.get();
        if (now - last >= BACKFILL_INTERVAL_MS && (running == null || running.isDone())
                && lastBackfillAt.compareAndSet(last, now)) {
            backfillStartedAt = now;
            try {
                backfillRun = background.submit(() -> {
                    try {
                        backfill();
                    } catch (CancellationException cancelled) {
                        // the next tick retries the outstanding work
                    } catch (RuntimeException failure) {
                        log.warn("App-chain '{}': publication backfill failed (errorType={})", chainId,
                                failure.getClass().getSimpleName());
                    }
                });
            } catch (RuntimeException rejected) {
                // the worker is closing
            }
        }
    }

    /**
     * Brings every outstanding obligation to every store: an object already read back correctly on a target is not
     * read again until that target fails or {@link #requestBackfill} asks, except for a periodic revalidation bounded
     * to {@value #REVALIDATE_BUDGET_BYTES} bytes a run. Moves the cutoff, then recomputes the flags.
     */
    void backfill() {
        List<Obligation> entries;
        synchronized (this) {
            entries = List.copyOf(obligations.values());
        }
        long now = clock.getAsLong();
        boolean revalidate = now - lastRevalidationAt >= REVALIDATE_INTERVAL_MS;
        long budget = REVALIDATE_BUDGET_BYTES;
        boolean writes = checkpointLeader || mirror;
        boolean pending = false;
        boolean lagging = false;
        for (Obligation entry : entries) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("backfill cancelled");
            }
            ObjectDigest digest = entry.digest;
            Path source = null;
            if (digest == null) {
                source = reexport(entry);
                digest = entry.digest;
            }
            if (digest == null) {
                pending = true; // unknown bytes: never healthy while an anchored change set may be missing
                lagging = true;
                continue;
            }
            Set<String> readable = new HashSet<>();
            for (PublicationStores.Target target : stores.targets()) {
                String pair = entry.key + "|" + target.alias();
                long checkedAt = verifiedAt.getOrDefault(pair, 0L);
                boolean due = checkedAt == 0 || revalidate && now - checkedAt >= REVALIDATE_INTERVAL_MS
                        && budget >= digest.size();
                if (!due && checkedAt > 0) {
                    readable.add(target.alias());
                    continue;
                }
                if (checkedAt > 0) {
                    budget -= digest.size();
                }
                boolean ok = readsBack(target, entry.key, digest);
                if (target.ipfs() && target.store().canWrite() && writes) {
                    ok = ok && pinned(target, digest);
                }
                if (!ok && target.store().canWrite() && writes) {
                    if (source == null) {
                        source = source(entry, digest);
                    }
                    if (source != null) {
                        ok = restore(target, entry.key, source, digest);
                    }
                }
                if (ok) {
                    readable.add(target.alias());
                }
            }
            long counted = stores.targets().stream().filter(target -> readable.contains(target.alias()))
                    .filter(target -> !mainnet || !target.file())
                    .map(PublicationStores.Target::targetId).distinct().count();
            if (counted < minRetrievable) {
                pending = true;
            }
            if (stores.targets().stream().anyMatch(target -> target.config().independent()
                    && !readable.contains(target.alias()))) {
                lagging = true;
            }
        }
        if (revalidate) {
            lastRevalidationAt = now;
        }
        // F-1: change sets first, so a large checkpoint can never starve them; then the checkpoint work.
        independentBlocksCutoff = false;
        repairCheckpointParts();
        moveCutoff();
        lagging = lagging || independentBlocksCutoff;
        if (pending != backfillPending || lagging != independentLagging) {
            log.warn("App-chain '{}': publication backfill pending={}, independent store lagging={}", chainId,
                    pending, lagging);
        }
        backfillPending = pending;
        independentLagging = lagging;
    }

    /**
     * Writes kept checkpoint parts to independent targets that lack them, and releases the parts of a checkpoint
     * every independent target holds, or that a later READY checkpoint supersedes (V-1).
     */
    private void repairCheckpointParts() {
        long newestReady = checkpoints.values().stream().filter(job -> job.state == Checkpoint.State.READY)
                .mapToLong(job -> job.height).max().orElse(-1);
        for (CheckpointJob job : List.copyOf(checkpoints.values())) {
            if (job.spooledParts.isEmpty() || job.state != Checkpoint.State.READY) {
                continue;
            }
            if (job.height < newestReady || independentsServe(job)) {
                job.releaseParts();
            }
        }
    }

    private boolean restore(PublicationStores.Target target, String key, Path source, ObjectDigest digest) {
        try {
            StatePublicationStore.PutResult result = target.store().put(key, source, digest.contentHash(),
                    digest.size(), digest.cid());
            if (target.ipfs()) {
                String expected = UnixFsCid.toText(digest.cid());
                if (result.reportedCid().isPresent() && !result.reportedCid().get().equals(expected)) {
                    return false;
                }
                if (!pinned(target, digest)) {
                    return false;
                }
            }
            return readsBack(target, key, digest);
        } catch (IOException | RuntimeException failure) {
            markDirty(target.alias());
            return false;
        }
    }

    /** G13: an IPFS mirror counts as recovered only once Kubo reports the expected CID pinned. */
    private boolean pinned(PublicationStores.Target target, ObjectDigest digest) {
        try {
            Optional<String> reported = target.store().pin(digest.cid());
            return reported.isPresent() && reported.get().equals(UnixFsCid.toText(digest.cid()));
        } catch (IOException | RuntimeException failure) {
            markDirty(target.alias());
            return false;
        }
    }

    /**
     * Moves the backfill cutoff to the newest checkpoint that an L1-stable advance attested and that is retrievable
     * from {@code min-retrievable} stores, then drops the obligations below it and their spool files.
     */
    private void moveCutoff() {
        List<Attestation> candidates;
        synchronized (this) {
            candidates = new ArrayList<>(attestations);
        }
        candidates.sort((a, b) -> Long.compare(b.checkpoint.height(), a.checkpoint.height()));
        for (Attestation attestation : candidates) {
            if (attestation.attestingHeight > stableAnchoredHeight
                    || attestation.checkpoint.height() <= backfillCutoff) {
                continue;
            }
            if (!checkpointRetrievable(attestation.checkpoint)) {
                continue;
            }
            List<Path> stale = new ArrayList<>();
            synchronized (this) {
                backfillCutoff = attestation.checkpoint.height();
                obligations.values().removeIf(entry -> {
                    if (entry.target.height() <= backfillCutoff) {
                        stale.add(spoolFile(entry.key));
                        exports.remove(entry.key);
                        return true;
                    }
                    return false;
                });
                persistIndexes();
            }
            stale.forEach(StatePublicationWorker::deleteQuietly);
            log.info("App-chain '{}': backfill cutoff moved to the checkpoint at height {}", chainId,
                    backfillCutoff);
            return;
        }
    }

    /**
     * True when every {@code independent=true} target serves the checkpoint's manifest and parts. Missing objects
     * are written again from the spool first, when this node writes.
     */
    private boolean independentsServe(CheckpointJob job) {
        CheckpointManifest manifest = job.manifest;
        if (manifest == null) {
            return false;
        }
        Path manifestFile = spool.resolve("cp-" + HEX.formatHex(job.root) + "-manifest");
        boolean writes = checkpointLeader || mirror;
        for (PublicationStores.Target target : stores.targets()) {
            if (!target.config().independent()) {
                continue;
            }
            if (!serves(target, PublicationKeys.manifest(identity, job.root), manifest.digest(), manifestFile,
                    writes)) {
                return false;
            }
            for (int i = 0; i < manifest.parts().size(); i++) {
                Path part = job.spooledParts.get(i);
                if (!serves(target, PublicationKeys.part(identity, job.root, i), manifest.parts().get(i).digest(),
                        part, writes)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * F-1: an object already read back correctly on a target counts as served without another read, until that
     * target fails or {@link #requestBackfill} asks, as in the obligation loop.
     */
    private boolean served(PublicationStores.Target target, String key, ObjectDigest digest) {
        return verifiedAt.getOrDefault(key + "|" + target.alias(), 0L) > 0 || readsBack(target, key, digest);
    }

    private boolean serves(PublicationStores.Target target, String key, ObjectDigest digest, Path source,
                           boolean writes) {
        if (served(target, key, digest)) {
            return true;
        }
        return writes && source != null && Files.isRegularFile(source) && target.store().canWrite()
                && restore(target, key, source, digest);
    }

    /** True when every independent target serves the checkpoint at {@code checkpoint}, manifest and parts. */
    private boolean independentsServe(Point checkpoint, CheckpointManifest manifest) {
        for (PublicationStores.Target target : stores.targets()) {
            if (!target.config().independent()) {
                continue;
            }
            if (!served(target, PublicationKeys.manifest(identity, checkpoint.root()), manifest.digest())) {
                return false;
            }
            for (int i = 0; i < manifest.parts().size(); i++) {
                if (!served(target, PublicationKeys.part(identity, checkpoint.root(), i),
                        manifest.parts().get(i).digest())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean checkpointRetrievable(Point checkpoint) {
        String id = checkpoint.hex();
        if (retrievableCheckpoints.contains(id)) {
            return true;
        }
        String manifestKey = PublicationKeys.manifest(identity, checkpoint.root());
        CheckpointManifest manifest = knownManifest(checkpoint, manifestKey);
        Set<String> serving = new HashSet<>();
        if (manifest != null) {
            for (PublicationStores.Target target : stores.targets()) {
                boolean parts = served(target, manifestKey, manifest.digest());
                for (int i = 0; parts && i < manifest.parts().size(); i++) {
                    parts = served(target, PublicationKeys.part(identity, checkpoint.root(), i),
                            manifest.parts().get(i).digest());
                }
                if (parts && (!mainnet || !target.file())) {
                    serving.add(target.targetId());
                }
            }
        }
        if (serving.size() >= minRetrievable && manifest != null && independentsServe(checkpoint, manifest)) {
            retrievableCheckpoints.add(id);
            return true;
        }
        if (serving.size() >= minRetrievable) {
            // Retrievable, but an independent store cannot rebuild from it yet: the cutoff stays (V-1).
            independentBlocksCutoff = true;
        }
        return false;
    }

    /**
     * The checkpoint's manifest: this node's own export when it has one, else the first one a store serves for that
     * root (remembered; every target is then checked against its digest).
     */
    private CheckpointManifest knownManifest(Point checkpoint, String manifestKey) {
        CheckpointJob job = checkpoints.get(checkpoint.hex());
        if (job != null && job.manifest != null) {
            return job.manifest;
        }
        CheckpointManifest remembered = fetchedManifests.get(checkpoint.hex());
        if (remembered != null) {
            return remembered;
        }
        for (PublicationStores.Target target : stores.targets()) {
            try {
                Optional<InputStream> opened = target.store().open(manifestKey, Optional.empty(),
                        PublicationFormat.MAX_MANIFEST_BYTES + 1L);
                if (opened.isEmpty()) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = opened.get()) {
                    bytes = in.readNBytes(PublicationFormat.MAX_MANIFEST_BYTES + 1);
                }
                CheckpointManifest decoded = CheckpointManifest.decode(bytes);
                if (Arrays.equals(decoded.stateRoot(), checkpoint.root())) {
                    fetchedManifests.put(checkpoint.hex(), decoded);
                    return decoded;
                }
            } catch (IOException | RuntimeException unreadable) {
                // try the next target
            }
        }
        return null;
    }

    private Path reexport(Obligation entry) {
        try {
            Export export = exportChangeSet(entry.base, entry.target);
            synchronized (this) {
                Obligation current = obligations.get(entry.key);
                if (current != null && current.digest == null) {
                    obligations.put(entry.key, new Obligation(entry.base, entry.target, export.digest(), entry.key));
                    persistIndexes();
                }
            }
            entry.digest = export.digest();
            return export.file();
        } catch (IOException | RuntimeException notRetained) {
            return null;
        }
    }

    /**
     * Verified bytes of an obligation: the local spool first (G8), then a re-export, then bytes fetched from a store
     * into a temporary file, hashed, and only then moved into place.
     */
    private Path source(Obligation entry, ObjectDigest digest) {
        Path local = spoolFile(entry.key);
        if (matches(local, digest)) {
            return local;
        }
        try {
            Export again = exportChangeSet(entry.base, entry.target);
            if (again.digest().sameBytes(digest)) {
                return again.file();
            }
        } catch (IOException | RuntimeException notRetained) {
            // fall through to the stores
        }
        for (PublicationStores.Target target : stores.targets()) {
            Path temporary = null;
            try {
                Optional<InputStream> opened = target.store().open(entry.key, Optional.of(digest.cid()),
                        digest.size() + 1);
                if (opened.isEmpty()) {
                    continue;
                }
                temporary = Files.createTempFile(spool, "fetch-", ".part");
                try (InputStream in = opened.get()) {
                    Files.copy(in, temporary, StandardCopyOption.REPLACE_EXISTING);
                }
                if (matches(temporary, digest)) {
                    Files.move(temporary, local, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                    return local;
                }
            } catch (IOException | RuntimeException unavailable) {
                // try the next store
            } finally {
                if (temporary != null) {
                    deleteQuietly(temporary);
                }
            }
        }
        return null;
    }

    private static boolean matches(Path file, ObjectDigest digest) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(file)) {
            return ObjectDigest.of(in, digest.size()).sameBytes(digest);
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    // ------------------------------------------------------------------ status

    AnchorPublicationStatus status(OptionalLong overrideUntilMs) {
        return new AnchorPublicationStatus(backfillPending, independentLagging, overrideUntilMs);
    }

    Map<String, Object> statusMap() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("lastPublishedMs", lastPublishedMs);
        status.put("changeSetBytes", lastChangeSetBytes);
        status.put("backfillPending", backfillPending);
        status.put("independentStoreLagging", independentLagging);
        status.put("backfillCutoffHeight", backfillCutoff);
        synchronized (this) {
            status.put("backfillObligations", obligations.size());
        }
        Map<String, Object> up = new LinkedHashMap<>();
        stores.targets().forEach(target -> up.put(target.alias(), storeUp.getOrDefault(target.alias(), true)));
        status.put("storeUp", up);
        if (!cidMismatches.isEmpty()) {
            status.put("cidMismatch", List.copyOf(cidMismatches));
        }
        latestAttestedHeight().ifPresent(height -> status.put("attestedCheckpointHeight", height));
        List<Map<String, Object>> views = new ArrayList<>();
        checkpoints.values().forEach(job -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("height", job.height);
            view.put("state", job.state.name());
            views.add(view);
        });
        status.put("checkpoints", views);
        return status;
    }

    boolean backfillPending() {
        return backfillPending;
    }

    boolean independentLagging() {
        return independentLagging;
    }

    synchronized Set<String> obligationKeys() {
        return Set.copyOf(obligations.keySet());
    }

    long backfillCutoff() {
        return backfillCutoff;
    }

    /**
     * Stops every job and waits (bounded) for running exports, so the ledger never closes under one: exports check
     * the interrupt in the trie walk.
     */
    @Override
    public void close() {
        synchronized (exportGuard) {
            closed = true;
        }
        Future<?> running = backfillRun;
        if (running != null) {
            running.cancel(true);
        }
        checkpoints.values().forEach(job -> job.cancel());
        background.shutdownNow();
        io.shutdownNow();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_WAIT_MS);
        synchronized (exportGuard) {
            while (activeExports > 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    log.warn("App-chain '{}': {} state export(s) still running at close", chainId, activeExports);
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(exportGuard, left);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        try {
            background.awaitTermination(5, TimeUnit.SECONDS);
            io.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        checkpoints.values().forEach(job -> job.lease.close());
        checkpoints.clear();
        stores.close();
    }

    /** True once no export runs and the executors stopped (tests). */
    boolean quiescent() {
        synchronized (exportGuard) {
            return activeExports == 0 && background.isTerminated();
        }
    }

    // ------------------------------------------------------------------ internals

    private Path spoolFile(String key) {
        return spool.resolve(key.replace('/', '_'));
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // a cache file; the startup sweep removes it later
        }
    }

    /** One backfill obligation; its digest is null until this node exports its own bytes. */
    private static final class Obligation {
        final Point base;
        final Point target;
        volatile ObjectDigest digest;
        final String key;

        Obligation(Point base, Point target, ObjectDigest digest, String key) {
            this.base = base;
            this.target = target;
            this.digest = digest;
            this.key = key;
        }
    }

    private record Attestation(Point checkpoint, String txHash, long attestingHeight, long l1Slot) {
    }

    private final class CheckpointJob {
        final long height;
        final byte[] root;
        final StateExporter.Lease lease;
        volatile Checkpoint.State state = Checkpoint.State.LEASED;
        volatile CheckpointManifest manifest;
        volatile long confirmedAtSlot = -1;
        /** Parts kept in the spool until every independent target holds them. */
        volatile Map<Integer, Path> spooledParts = Map.of();
        private Future<?> running;

        CheckpointJob(long height, byte[] root, StateExporter.Lease lease) {
            this.height = height;
            this.root = root;
            this.lease = lease;
        }

        Checkpoint view() {
            return new Checkpoint(height, root.clone(), state, manifest);
        }

        synchronized void start() {
            if (state != Checkpoint.State.LEASED) {
                return;
            }
            state = Checkpoint.State.EXPORTING;
            try {
                running = background.submit(this::run);
            } catch (RuntimeException rejected) {
                state = Checkpoint.State.FAILED;
                lease.close();
            }
        }

        synchronized void cancel() {
            if (running != null) {
                running.cancel(true);
            }
        }

        void drop() {
            cancel();
            lease.close();
            releaseParts();
        }

        void fail(String reason) {
            if (state == Checkpoint.State.FAILED) {
                return;
            }
            state = Checkpoint.State.FAILED;
            cancel();
            lease.close();
            log.warn("App-chain '{}': checkpoint at height {} skipped: {}", chainId, height, reason);
        }

        private void run() {
            Map<Integer, Path> parts = new LinkedHashMap<>();
            long started = System.nanoTime();
            try {
                String rootHex = HEX.formatHex(root);
                CheckpointManifest written = exporting(() -> exporter.writeCheckpoint(identity, rules, lease, root,
                        index -> {
                            Path part = spool.resolve("cp-" + rootHex + "-part-" + index);
                            parts.put(index, part);
                            return new BufferedOutputStream(Files.newOutputStream(part));
                        }));
                Path manifestFile = spool.resolve("cp-" + rootHex + "-manifest");
                Files.write(manifestFile, written.encode());
                List<CheckpointManifest.PartRef> refs = written.parts();
                boolean leads = checkpointLeader;
                boolean ok = true;
                if (leads || mirror) {
                    ok = publishObject(PublicationKeys.manifest(identity, root), manifestFile, written.digest());
                    for (int i = 0; ok && i < refs.size(); i++) {
                        ok = publishObject(PublicationKeys.part(identity, root, i), parts.get(i),
                                refs.get(i).digest());
                    }
                }
                manifest = written;
                if (!ok && leads) {
                    fail("fewer than min-retrievable stores serve it");
                    return;
                }
                if (!ok) {
                    log.warn("App-chain '{}': mirroring the checkpoint at height {} reached fewer than"
                            + " min-retrievable stores", chainId, height);
                }
                state = Checkpoint.State.READY;
                lease.close();
                log.info("App-chain '{}': checkpoint at height {} exported{} ({} parts, {} entries, {} bytes, {} ms)",
                        chainId, height, leads ? ", published and read back" : "", refs.size(), written.entryCount(),
                        refs.stream().mapToLong(CheckpointManifest.PartRef::size).sum(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            } catch (IOException | RuntimeException failure) {
                fail("its export failed (" + failure.getClass().getSimpleName() + ")");
            } finally {
                spooledParts = Map.copyOf(parts);
                // Parts are large: they leave the spool once every independent target holds the checkpoint, or
                // once a later checkpoint supersedes this one (V-1, P4-3).
                if (state != Checkpoint.State.READY || independentsServe(this)) {
                    releaseParts();
                }
            }
        }

        synchronized void releaseParts() {
            spooledParts.values().forEach(StatePublicationWorker::deleteQuietly);
            spooledParts = Map.of();
        }

        /**
         * V-1: a checkpoint object goes to every target, with no early exit at the quorum: an independent store is
         * often the slowest, and it must hold the checkpoint before the backfill cutoff can move past it.
         */
        private boolean publishObject(String key, Path file, ObjectDigest digest) {
            Export object = new Export(null, null, digest, file, key);
            return publish(object, true, 0, timeoutMs).counted() >= minRetrievable;
        }
    }

    // ------------------------------------------------------------------ persistence

    private synchronized void loadIndexes() {
        try {
            Path attestedFile = spool.resolve(ATTESTED);
            if (Files.isRegularFile(attestedFile)) {
                for (String line : Files.readAllLines(attestedFile, StandardCharsets.US_ASCII)) {
                    String[] f = line.trim().split(" ");
                    if (f.length == 6) {
                        Point checkpoint = new Point(Long.parseLong(f[0]), HEX.parseHex(f[1]));
                        attestations.add(new Attestation(checkpoint, f[2], Long.parseLong(f[3]),
                                Long.parseLong(f[4])));
                        backfillCutoff = Math.max(backfillCutoff, Long.parseLong(f[5]));
                    }
                }
            }
            Path index = spool.resolve(INDEX);
            if (Files.isRegularFile(index)) {
                for (String line : Files.readAllLines(index, StandardCharsets.US_ASCII)) {
                    String[] f = line.trim().split(" ");
                    if (f.length != 7) {
                        continue;
                    }
                    Point base = new Point(Long.parseLong(f[0]), HEX.parseHex(f[1]));
                    Point target = new Point(Long.parseLong(f[2]), HEX.parseHex(f[3]));
                    ObjectDigest digest = f[4].equals("-") ? null : new ObjectDigest(HEX.parseHex(f[4]),
                            Long.parseLong(f[5]), HEX.parseHex(f[6]));
                    String key = PublicationKeys.changeSet(identity, base.root(), target.root());
                    obligations.put(key, new Obligation(base, target, digest, key));
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            log.warn("App-chain '{}': the publication spool index is unreadable; backfill starts empty (errorType={})",
                    chainId, unreadable.getClass().getSimpleName());
            obligations.clear();
            attestations.clear();
        }
    }

    /** P4-3: removes every spool file the index does not name (interrupted exports, old checkpoint files). */
    private void sweepSpool() {
        Set<String> keep = new HashSet<>(Set.of(INDEX, ATTESTED));
        synchronized (this) {
            obligations.keySet().forEach(key -> keep.add(spoolFile(key).getFileName().toString()));
        }
        try (var files = Files.list(spool)) {
            files.filter(file -> !keep.contains(file.getFileName().toString()))
                    .forEach(StatePublicationWorker::deleteQuietly);
        } catch (IOException unreadable) {
            log.warn("App-chain '{}': the publication spool could not be swept", chainId);
        }
    }

    private void persistIndexes() {
        try {
            StringBuilder lines = new StringBuilder();
            for (Obligation entry : obligations.values()) {
                ObjectDigest digest = entry.digest;
                lines.append(entry.base.height()).append(' ').append(entry.base.hex()).append(' ')
                        .append(entry.target.height()).append(' ').append(entry.target.hex()).append(' ')
                        .append(digest == null ? "-" : HEX.formatHex(digest.contentHash())).append(' ')
                        .append(digest == null ? "-" : String.valueOf(digest.size())).append(' ')
                        .append(digest == null ? "-" : HEX.formatHex(digest.cid())).append('\n');
            }
            write(spool.resolve(INDEX), lines.toString());
            StringBuilder attested = new StringBuilder();
            for (Attestation attestation : attestations) {
                attested.append(attestation.checkpoint.height()).append(' ').append(attestation.checkpoint.hex())
                        .append(' ').append(attestation.txHash).append(' ').append(attestation.attestingHeight)
                        .append(' ').append(attestation.l1Slot).append(' ').append(backfillCutoff).append('\n');
            }
            write(spool.resolve(ATTESTED), attested.toString());
        } catch (IOException failure) {
            log.warn("App-chain '{}': the publication spool index could not be written (errorType={})", chainId,
                    failure.getClass().getSimpleName());
        }
    }

    private void write(Path file, String content) throws IOException {
        Path temporary = Files.createTempFile(spool, "index-", ".part");
        Files.writeString(temporary, content, StandardCharsets.US_ASCII);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
