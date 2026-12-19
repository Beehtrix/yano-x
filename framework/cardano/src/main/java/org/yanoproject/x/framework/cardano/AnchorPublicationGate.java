package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Export;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Point;
import org.yanoproject.x.framework.publication.FormatLimitExceededException;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationFormat;
import org.yanoproject.x.framework.publication.PublicationPointerV1;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * The anchor's publish-before-anchoring rules (ADR-059 D8g §7, design §5): target selection on the leader and the
 * sign-time check on every co-signing member. It runs inside {@link ScriptAnchorService} and drives the
 * {@link StatePublicationWorker}; it never blocks the anchor lock: every export, write and read runs on its executor,
 * and a member that has not finished answers PENDING (no signature) and is asked again by the leader's next nudge.
 *
 * <p><b>Leader (D1, G1, trigger c).</b> One pinned target until its advance is L1-confirmed or abandoned after
 * {@code 2 × verify-timeout-ms}. The target is the machine's hint (the resume height) when it names one, else the tip,
 * capped at {@value #STEP_CAP_BYTES} bytes: when the change set to it is larger (or passes the 4 GiB format limit),
 * the leader interpolates {@code base + span × cap / size × 0.8}, measures that height once, and halves the distance
 * to the base on a miss. The leader anchors only a target it published and read back from as many stores as the
 * floor in force when it signs; meanwhile, and after a failed round, the anchor service sends pure heartbeats. Every
 * job is bounded by {@code publish-timeout-ms} and cancelled on timeout or abandonment.</p>
 *
 * <p><b>Members (option B, D4).</b> A member compares the pointer with its own change set (hash, size, base and
 * CIDs): a mismatch is REFUSED ({@code PUBLICATION_MISMATCH}), recomputed every time. Then it reads the change set
 * from distinct stores, its own mirror included. Only a successful read is cached, with the floor it met; a lower
 * floor (the override) never turns an earlier failure into a signature without a fresh read. A failed read stays
 * PENDING with a backoff from 30 s doubling to 5 min; each read is bounded by {@code verify-timeout-ms}.</p>
 *
 * <p><b>Attestation (G8).</b> Only after the leader's own publication and read-back of the checkpoint, only on change
 * sets of at most 64 MiB that are not catch-up steps, only in the first two co-sign rounds of a target (every round
 * counts, with or without field 7), and given up after three targets. An attestation counts only when the exact
 * transaction that carried field 7 confirms.</p>
 *
 * <p><b>Override (design A.6).</b> A per-member, persisted, time-boxed (at most 24 h) floor of one store, never zero,
 * and only for a pointer that matches the member's own change set. Every overridden signature is logged.</p>
 */
final class AnchorPublicationGate implements AutoCloseable {
    /** G1: the leader's step cap; members check only the 4 GiB format limit. */
    static final long STEP_CAP_BYTES = 1L << 30;
    /** G8: field 7 only on change sets of at most this size. */
    static final long ATTESTATION_MAX_CHANGE_SET_BYTES = 64L << 20;
    static final int ATTESTATION_ROUNDS_PER_TARGET = 2;
    static final int ATTESTATION_MAX_TARGETS = 3;
    static final long BACKOFF_MIN_MS = 30_000;
    static final long BACKOFF_MAX_MS = 300_000;
    static final long OVERRIDE_MAX_MS = 24L * 60 * 60 * 1000;
    static final String META_OVERRIDE_UNTIL = "anchor_publication_override_until_ms";
    static final String META_OVERRIDE_REASON = "anchor_publication_override_reason";
    private static final int MAX_CACHED = 256;
    private static final HexFormat HEX = HexFormat.of();

    /** Durable node-local meta (the ledger's), for the override. */
    interface Meta {
        long getLong(String key, long fallback);

        byte[] getBytes(String key);

        void put(Map<String, Long> longs, Map<String, byte[]> bytes);
    }

    enum Verdict { SIGN, PENDING, REFUSED, NO_EXPORT }

    /** A member's answer, with a reason for refusals and local reasons. */
    record Check(Verdict verdict, String reason) {
        static Check sign() {
            return new Check(Verdict.SIGN, "");
        }

        static Check pending(String reason) {
            return new Check(Verdict.PENDING, reason);
        }
    }

    /**
     * A published target the leader may anchor.
     *
     * @param counted the distinct stores its read-back verified; the leader signs only while it meets the floor
     */
    record Ready(Point base, Point target, Export export, boolean catchUp, int counted) {
    }

    private final String chainId;
    private final StatePublicationWorker worker;
    private final AnchorPublicationSettings settings;
    private final ExecutorService executor;
    private final LongSupplier clock;
    private final LongFunction<byte[]> rootAt;
    private final Meta meta;
    private final Logger log;
    private final long stepCapBytes;

    // leader
    private volatile Pinned pinned;
    private volatile boolean lastRoundFailed;
    private volatile byte[] previousHash;
    private volatile byte[] previousTargetRoot;
    private volatile AttestationPlan attestation;
    private volatile long roundsTargetHeight = -1;
    private volatile int roundsOnTarget;
    private final AtomicLong publicationFailures = new AtomicLong();
    /** Transactions whose pointer carried field 7, by transaction hash; and the transaction built per height. */
    private final Map<String, Point> attestingTx = new ConcurrentHashMap<>();
    private final Map<Long, String> attestingTxByHeight = new ConcurrentHashMap<>();
    /** The spent anchor (pointer base) of each round's transaction this node built or signed (V-4). */
    private final Map<String, Point> roundBases = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Point> eldest) {
            return size() > MAX_CACHED;
        }
    });

    // member
    private final Map<String, MemberJob> jobs = new ConcurrentHashMap<>();
    /** Successful reads only: the change set key and hash, and how many distinct stores served it. */
    private final Map<String, Integer> verified = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_CACHED;
                }
            });
    private final Map<String, Long> checkpointHeights = new ConcurrentHashMap<>();
    private volatile String lastRefusal;
    private volatile String lastNoExport;
    /** The latest PENDING answer still standing (cleared by the next SIGN or REFUSED), for status and the log. */
    private volatile Pending lastPending;
    private final AtomicLong mismatches = new AtomicLong();
    private final AtomicLong overriddenSignatures = new AtomicLong();

    AnchorPublicationGate(String chainId, StatePublicationWorker worker, AnchorPublicationSettings settings,
                          ExecutorService executor, LongSupplier clock, LongFunction<byte[]> rootAt,
                          Meta meta, Logger log) {
        this(chainId, worker, settings, executor, clock, rootAt, meta, log, STEP_CAP_BYTES);
    }

    AnchorPublicationGate(String chainId, StatePublicationWorker worker, AnchorPublicationSettings settings,
                          ExecutorService executor, LongSupplier clock, LongFunction<byte[]> rootAt,
                          Meta meta, Logger log, long stepCapBytes) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.rootAt = Objects.requireNonNull(rootAt, "rootAt");
        this.meta = Objects.requireNonNull(meta, "meta");
        this.log = Objects.requireNonNull(log, "log");
        if (stepCapBytes < 1) {
            throw new IllegalArgumentException("step cap");
        }
        this.stepCapBytes = stepCapBytes;
    }

    StatePublicationWorker worker() {
        return worker;
    }

    /** How the step search measures a change set (tests replace it to model a backlog past 4 GiB). */
    @FunctionalInterface
    interface ChangeSetSizer {
        long size(Point base, Point target) throws Exception;
    }

    private volatile ChangeSetSizer sizer;

    void measureWith(ChangeSetSizer measuring) {
        this.sizer = measuring;
    }

    // ================================================================== leader

    /**
     * The leader's published target, or empty while none is ready. Pins a new target when none is pinned and
     * {@code due}; keeps a pinned one until it is anchored or abandoned (D1); re-measures it when the spent anchor
     * changed underneath (an L1 rollback of the base); cancels a job that overran {@code publish-timeout-ms}; and
     * re-reads the stores when the floor rose since the read-back.
     */
    Optional<Ready> leaderTarget(Point spent, long anchoredHeight, long tip, boolean due, OptionalLong hint) {
        long now = clock.getAsLong();
        Pinned current = pinned;
        if (current != null) {
            if (anchoredHeight >= current.target.height()) {
                drop(current);
                current = null;
            } else if (now - current.pinnedAt > 2 * settings.verifyTimeoutMs()) {
                log.warn("App-chain '{}': pinned anchor target {} abandoned after 2 x verify-timeout-ms", chainId,
                        current.target.height());
                drop(current);
                current = null;
            } else if (spent.height() != current.base.height() || !Arrays.equals(spent.root(),
                    current.base.root())) {
                drop(current);
                if (spent.height() < current.target.height()) {
                    log.warn("App-chain '{}': the spent anchor moved; re-measuring and re-publishing target {}"
                            + " against the new base {}", chainId, current.target.height(), spent.height());
                    current = new Pinned(spent, current.target, current.pinnedAt);
                    pinned = current;
                    start(current);
                } else {
                    current = null;
                }
            }
        }
        if (current == null) {
            if (!due || tip <= spent.height()) {
                return Optional.empty();
            }
            long goal = hint.isPresent() && hint.getAsLong() > spent.height() && hint.getAsLong() <= tip
                    ? hint.getAsLong() : tip;
            byte[] root = rootAt.apply(goal);
            if (root == null) {
                return Optional.empty();
            }
            current = new Pinned(spent, new Point(goal, root), now);
            pinned = current;
            lastRoundFailed = false;
            start(current);
        }
        if (current.state == State.WORKING && now - current.startedAt > settings.publishTimeoutMs()) {
            cancel(current, "it passed publish-timeout-ms");
        }
        if (current.state == State.READY && current.counted < effectiveMinRetrievable()) {
            // The floor rose since the read-back (an override ended): read the stores again first (G1).
            current.state = State.FAILED;
            current.nextAttemptAt = now;
        }
        if (current.state == State.FAILED && now >= current.nextAttemptAt) {
            start(current);
        }
        Pinned ready = pinned;
        return ready != null && ready.state == State.READY && ready.counted >= effectiveMinRetrievable()
                ? Optional.of(new Ready(ready.base, ready.target, ready.export, ready.catchUp, ready.counted))
                : Optional.empty();
    }

    /** G1: true while {@code ready}'s read-back meets the floor in force now; checked before every signature. */
    boolean floorHolds(Ready ready) {
        return ready.counted() >= effectiveMinRetrievable();
    }

    /** The pinned target, for status and tests. */
    Optional<Point> pinnedTarget() {
        Pinned current = pinned;
        return current == null ? Optional.empty() : Optional.of(current.target);
    }

    private void start(Pinned job) {
        synchronized (job) {
            if (job.state == State.WORKING || job.state == State.READY) {
                return;
            }
            job.state = State.WORKING;
            job.startedAt = clock.getAsLong();
            try {
                job.future = executor.submit(() -> runLeaderJob(job));
            } catch (RuntimeException rejected) {
                job.state = State.FAILED;
                job.nextAttemptAt = clock.getAsLong() + backoff(++job.failures);
            }
        }
    }

    private void drop(Pinned job) {
        if (pinned == job) {
            pinned = null;
        }
        Future<?> future = job.future;
        if (future != null) {
            future.cancel(true);
        }
    }

    private void cancel(Pinned job, String reason) {
        Future<?> future = job.future;
        if (future != null) {
            future.cancel(true);
        }
        failed(job, reason);
    }

    private void runLeaderJob(Pinned job) {
        try {
            if (!job.sized) {
                Point target = stepTarget(job.base, job.target);
                job.catchUp = job.catchUp || target.height() != job.target.height();
                job.target = target;
                job.sized = true;
            }
            long exportStart = System.nanoTime();
            Export export = worker.exportChangeSet(job.base, job.target);
            long exportMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exportStart);
            if (export.digest().size() > PublicationFormat.MAX_OBJECT_BYTES) {
                throw new IllegalStateException("the change set exceeds the 4 GiB format limit");
            }
            job.export = export;
            if (worker.checkpointRoot(job.base.height(), job.target.height())) {
                worker.leaseCheckpoint(job.target.height(), job.target.root());
            }
            long publishStart = System.nanoTime();
            StatePublicationWorker.Readback readback = worker.publish(export, true, effectiveMinRetrievable(),
                    remaining(job.startedAt, settings.publishTimeoutMs()));
            long publishMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - publishStart);
            if (Thread.currentThread().isInterrupted() || job.state != State.WORKING) {
                return;
            }
            int required = effectiveMinRetrievable();
            if (readback.counted() >= required) {
                worker.record(export);
                job.counted = readback.counted();
                job.failures = 0;
                job.state = State.READY;
                log.info("App-chain '{}': change set {}..{} ({} bytes) published and read back from {} stores"
                        + " (export {} ms, write and read-back {} ms)", chainId, job.base.height(),
                        job.target.height(), export.digest().size(), readback.counted(), exportMs, publishMs);
            } else {
                failed(job, "read back from " + readback.counted() + " of " + required + " required stores"
                        + unreadable(readback));
            }
        } catch (Exception failure) {
            if (job.state == State.WORKING) {
                failed(job, failure.getClass().getSimpleName());
            }
        }
    }

    private void failed(Pinned job, String reason) {
        job.failures++;
        job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
        job.state = State.FAILED;
        publicationFailures.incrementAndGet();
        worker.requestBackfill();
        log.warn("App-chain '{}': publication of anchor target {} failed ({}); heartbeats continue", chainId,
                job.target.height(), reason);
    }

    private static String unreadable(StatePublicationWorker.Readback readback) {
        return readback.unreadable().isEmpty() ? "" : " (unreadable: " + String.join(", ", readback.unreadable())
                + ")";
    }

    /**
     * G1: the highest-fitting target is not needed, only one that fits. Interpolates once from the size of the change
     * set to the goal, measures that height, and halves the distance to the base on a miss; a measurement past the
     * 4 GiB format limit is a miss too. A single block is the floor.
     */
    Point stepTarget(Point base, Point goal) throws Exception {
        long size = measure(base, goal);
        if (size <= stepCapBytes) {
            return goal;
        }
        long span = goal.height() - base.height();
        long height = base.height() + Math.max(1, (long) (span * ((double) stepCapBytes / size) * 0.8));
        while (true) {
            Point candidate = point(height);
            if (height == base.height() + 1 || measure(base, candidate) <= stepCapBytes) {
                log.warn("App-chain '{}': the change set to {} is over the step cap; catching up to {} first",
                        chainId, goal.height(), height);
                return candidate;
            }
            height = base.height() + Math.max(1, (height - base.height()) / 2);
        }
    }

    /** The change set's size, or {@code Long.MAX_VALUE} when it would pass the 4 GiB format limit. */
    private long measure(Point base, Point target) throws Exception {
        try {
            ChangeSetSizer measuring = sizer;
            return measuring != null ? measuring.size(base, target) : worker.changeSetSize(base, target);
        } catch (FormatLimitExceededException oversized) {
            return Long.MAX_VALUE;
        }
    }

    private Point point(long height) {
        byte[] root = rootAt.apply(height);
        if (root == null) {
            throw new IllegalStateException("no committed block at height " + height);
        }
        return new Point(height, root);
    }

    /**
     * The pointer of one co-sign round for {@code ready}. Every call is a round on the pinned target. Field 7 follows
     * G8: only a checkpoint the leader published and read back, only for a change set of at most 64 MiB that is not a
     * catch-up step, only in the first two rounds of a target, and at most three targets per checkpoint.
     */
    PublicationPointerV1 pointerForRound(Ready ready) {
        PublicationPointerV1 pointer = PublicationPointerV1.of(ready.export().digest(), ready.base().root(),
                worker.anyIpfs());
        byte[] previous = previousHash;
        byte[] previousRoot = previousTargetRoot;
        if (previous != null && previousRoot != null && Arrays.equals(previousRoot, ready.base().root())) {
            pointer = pointer.withPreviousHash(previous);
        }
        long targetHeight = ready.target().height();
        if (roundsTargetHeight != targetHeight) {
            roundsTargetHeight = targetHeight;
            roundsOnTarget = 0;
        }
        int round = ++roundsOnTarget;
        Optional<StatePublicationWorker.Checkpoint> checkpoint = worker.newestReadyCheckpoint();
        if (checkpoint.isEmpty()) {
            return pointer;
        }
        AttestationPlan plan = attestation;
        if (plan == null || !Arrays.equals(plan.root, checkpoint.get().root())) {
            plan = new AttestationPlan(checkpoint.get().root(), checkpoint.get().height());
            attestation = plan;
        }
        if (plan.givenUp || ready.catchUp() || round > ATTESTATION_ROUNDS_PER_TARGET
                || ready.export().digest().size() > ATTESTATION_MAX_CHANGE_SET_BYTES) {
            return pointer;
        }
        if (plan.targetHeight != targetHeight) {
            plan.targetHeight = targetHeight;
            plan.targets++;
            if (plan.targets > ATTESTATION_MAX_TARGETS) {
                plan.givenUp = true;
                log.warn("App-chain '{}': checkpoint at height {} was not attested within {} targets; given up, the"
                        + " next checkpoint supersedes it", chainId, plan.height, ATTESTATION_MAX_TARGETS);
                return pointer;
            }
        }
        return pointer.withAttestation(PublicationPointerV1.Attestation.of(checkpoint.get().manifest()));
    }

    /**
     * A round's transaction was built (leader) or signed (member) with {@code pointer}: field 7 binds the attestation
     * to exactly this transaction; a round without it clears any earlier binding at that height (P4-1).
     */
    void roundBound(long targetHeight, String txHash, PublicationPointerV1 pointer, Point base) {
        if (base != null && Arrays.equals(base.root(), pointer.baseRoot())) {
            roundBases.put(txHash, base);
        }
        String previous = attestingTxByHeight.remove(targetHeight);
        if (previous != null) {
            attestingTx.remove(previous);
        }
        Optional<PublicationPointerV1.Attestation> attested = pointer.attestation();
        if (attested.isEmpty()) {
            return;
        }
        Long height = checkpointHeights.get(HEX.formatHex(attested.get().root()));
        AttestationPlan plan = attestation;
        if (height == null && plan != null && Arrays.equals(plan.root, attested.get().root())) {
            height = plan.height;
        }
        if (height != null) {
            attestingTx.put(txHash, new Point(height, attested.get().root()));
            attestingTxByHeight.put(targetHeight, txHash);
        }
    }

    /** A target round ended without a submission: the next due anchor may be a heartbeat. */
    void roundFailed() {
        lastRoundFailed = true;
    }

    boolean lastRoundFailed() {
        return lastRoundFailed;
    }

    void heartbeatSent() {
        lastRoundFailed = false;
    }

    // ================================================================== member

    /**
     * {@code verifyAdvance} passed for the non-heartbeat advance from {@code spentHeight} to {@code target}: a
     * checkpoint root is leased now (G10), so its export survives pruning until it is L1-stable.
     */
    void advanceVerified(long spentHeight, Point target) {
        if (worker.checkpointRoot(spentHeight, target.height())) {
            checkpointHeights.put(target.hex(), target.height());
            worker.leaseCheckpoint(target.height(), target.root());
        }
    }

    /** A PENDING answer: its reason, the target it was for, and when it was first given with that reason. */
    private record Pending(String reason, long targetHeight, long sinceMs) {
    }

    /**
     * The sign-time check of a non-heartbeat advance (option B). The pointer's base already equals the spent anchor's
     * root (the caller checks it with the auxiliary-data rules). A PENDING answer is kept for status
     * ({@code lastPendingReason}) and logged at INFO whenever its reason changes; the next SIGN or REFUSED clears it.
     */
    Check check(Point spent, Point target, PublicationPointerV1 pointer) {
        Check check = evaluate(spent, target, pointer);
        switch (check.verdict()) {
            case PENDING -> {
                Pending previous = lastPending;
                if (previous == null || !previous.reason().equals(check.reason())
                        || previous.targetHeight() != target.height()) {
                    lastPending = new Pending(check.reason(), target.height(), clock.getAsLong());
                    log.info("App-chain '{}': publication check pending for target {}, not signing yet: {}", chainId,
                            target.height(), check.reason());
                }
            }
            case SIGN, REFUSED -> lastPending = null;
            case NO_EXPORT -> {
            }
        }
        return check;
    }

    private Check evaluate(Point spent, Point target, PublicationPointerV1 pointer) {
        String key = worker.identity().namespaceHex() + ":" + spent.hex() + "-" + target.hex();
        MemberJob job = jobs.computeIfAbsent(key, ignored -> new MemberJob(spent, target));
        long now = clock.getAsLong();
        expireIfOverdue(job, now);
        if (job.export == null) {
            if (!job.running && now >= job.nextAttemptAt) {
                runMember(job, effectiveMinRetrievable());
            }
            if (job.export == null) {
                return Check.pending("own change set " + (job.running ? "being exported" : "not exported yet"));
            }
        }
        ObjectDigest own = job.export.digest();
        if (!pointer.names(own) || !Arrays.equals(pointer.baseRoot(), spent.root())) {
            return refused("PUBLICATION_MISMATCH: the pointer names other bytes than this member's own change set");
        }
        for (byte[] cid : pointer.cids()) {
            if (!Arrays.equals(cid, own.cid())) {
                return refused("PUBLICATION_MISMATCH: the pointer's CID differs from this member's in-house CID");
            }
        }
        Optional<PublicationPointerV1.Attestation> attested = pointer.attestation();
        if (attested.isPresent()) {
            Check attestationCheck = checkAttestation(attested.get());
            if (attestationCheck.verdict() != Verdict.SIGN) {
                return attestationCheck;
            }
        }
        String verifiedKey = key + ":" + HEX.formatHex(own.contentHash());
        int floor = effectiveMinRetrievable();
        Integer served = verified.get(verifiedKey);
        if (served == null || served < floor) {
            // Only a successful read at this floor authorizes a signature: a fresh read, never a stale failure (G2).
            if (!job.running && now >= job.nextAttemptAt) {
                runMember(job, floor);
            }
            served = verified.get(verifiedKey);
            if (served == null || served < floor) {
                String last = "read back from " + job.lastCounted + " of " + floor + " stores"
                        + (job.lastUnreadable.isEmpty() ? "" : " (unreadable: " + String.join(", ",
                        job.lastUnreadable) + ")");
                // Before the first read-back finishes there is no count to report: 0 of N would read as an outage.
                String reason;
                if (job.readBackDone) {
                    // A retry keeps the last count, so the standing reason (and its sinceMs) stays put while it runs.
                    reason = last;
                } else {
                    reason = job.running || job.lastError == null ? "read-back in progress"
                            : "read-back failed (" + job.lastError + ")";
                }
                return Check.pending(reason);
            }
        }
        if (served < settings.minRetrievable()) {
            overriddenSignatures.incrementAndGet();
            worker.requestBackfill();
            log.warn("App-chain '{}': signing anchor target {} under the publication override (read back from {}"
                    + " store, override until {} ms)", chainId, target.height(), served,
                    overrideUntil().isPresent() ? overrideUntil().getAsLong() : "expired");
        }
        job.recorded = true;
        worker.record(job.export);
        return Check.sign();
    }

    private void expireIfOverdue(MemberJob job, long now) {
        Future<?> future = job.future;
        if (job.running && future != null && now - job.startedAt > settings.verifyTimeoutMs()) {
            future.cancel(true);
            job.running = false;
            job.lastError = "passed verify-timeout-ms";
            job.failures++;
            job.nextAttemptAt = now + backoff(job.failures);
            log.warn("App-chain '{}': verification of {}..{} passed verify-timeout-ms and was cancelled", chainId,
                    job.base.height(), job.target.height());
        }
    }

    private void runMember(MemberJob job, int floor) {
        synchronized (job) {
            if (job.running) {
                return;
            }
            job.running = true;
            job.startedAt = clock.getAsLong();
            String vkeyPrefix = worker.identity().namespaceHex() + ":" + job.base.hex() + "-" + job.target.hex()
                    + ":";
            try {
                job.future = executor.submit(() -> {
                    try {
                        long exportStart = System.nanoTime();
                        if (job.export == null) {
                            job.export = worker.exportChangeSet(job.base, job.target);
                        }
                        long exportMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exportStart);
                        long readStart = System.nanoTime();
                        StatePublicationWorker.Readback readback = worker.publish(job.export, settings.mirror(),
                                effectiveMinRetrievable(), remaining(job.startedAt, settings.verifyTimeoutMs()));
                        long readMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStart);
                        if (Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        job.lastCounted = readback.counted();
                        job.lastUnreadable = Set.copyOf(readback.unreadable());
                        job.readBackDone = true;
                        if (readback.counted() >= floor) {
                            verified.put(vkeyPrefix + HEX.formatHex(job.export.digest().contentHash()),
                                    readback.counted());
                            job.failures = 0;
                            log.info("App-chain '{}': own change set {}..{} ({} bytes) read back from {} stores"
                                    + " (export {} ms, read-back {} ms)", chainId, job.base.height(),
                                    job.target.height(), job.export.digest().size(), readback.counted(), exportMs,
                                    readMs);
                        } else {
                            job.failures++;
                            job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
                        }
                    } catch (Exception failure) {
                        job.failures++;
                        job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
                        job.lastError = failure.getClass().getSimpleName();
                        log.warn("App-chain '{}': own change set {}..{} unavailable (errorType={})", chainId,
                                job.base.height(), job.target.height(), failure.getClass().getSimpleName());
                    } finally {
                        job.running = false;
                    }
                });
            } catch (RuntimeException rejected) {
                job.running = false;
                job.nextAttemptAt = clock.getAsLong() + backoff(++job.failures);
            }
        }
    }

    private Check checkAttestation(PublicationPointerV1.Attestation attestation) {
        byte[] root = attestation.root();
        Optional<StatePublicationWorker.Checkpoint> own = worker.checkpoint(root);
        if (own.isEmpty()) {
            return noExport("no lease or record of the attested checkpoint " + HEX.formatHex(root));
        }
        return switch (own.get().state()) {
            case READY -> matchesOwn(own.get(), attestation);
            case LEASED -> {
                worker.exportCheckpointNow(root);
                Optional<StatePublicationWorker.Checkpoint> now = worker.checkpoint(root);
                if (now.isPresent() && now.get().state() == StatePublicationWorker.Checkpoint.State.READY) {
                    yield matchesOwn(now.get(), attestation);
                }
                yield Check.pending("own checkpoint export started");
            }
            case EXPORTING -> Check.pending("own checkpoint export running");
            case FAILED -> noExport("this member cannot export the attested checkpoint at height "
                    + own.get().height());
        };
    }

    private Check matchesOwn(StatePublicationWorker.Checkpoint own, PublicationPointerV1.Attestation attestation) {
        return PublicationPointerV1.Attestation.of(own.manifest()).equals(attestation) ? Check.sign()
                : refused("PUBLICATION_MISMATCH: the attested checkpoint manifest differs from this member's own"
                + " export");
    }

    private Check refused(String reason) {
        mismatches.incrementAndGet();
        lastRefusal = reason;
        log.warn("App-chain '{}': co-sign refused: {}", chainId, reason);
        return new Check(Verdict.REFUSED, reason);
    }

    private Check noExport(String reason) {
        lastNoExport = reason;
        log.warn("App-chain '{}': NO_EXPORT (no signature): {}", chainId, reason);
        return new Check(Verdict.NO_EXPORT, reason);
    }

    // ================================================================== confirmations, override, status

    /**
     * An advance from {@code fromHeight - 1} to {@code height} with {@code root} is confirmed on L1 by {@code txHash}
     * (leader or follower). It becomes a backfill obligation (G7), confirms the checkpoint it produced (G6), and
     * attests a checkpoint only if that exact transaction carried field 7 (P4-1).
     */
    void anchored(long fromHeight, long height, byte[] root, String txHash, long l1Slot) {
        worker.anchored(height, root, l1Slot);
        // V-4: the base is the confirmed pointer's base when this node built or signed the round. Otherwise it is
        // the previous anchored height, which spans two advances when this node missed one.
        // TODO(P5): read base-root from the confirmed transaction's label-7015 pointer for advances never seen.
        Point bound = txHash == null ? null : roundBases.remove(txHash);
        long baseHeight = bound != null ? bound.height() : Math.max(0, fromHeight - 1);
        byte[] baseRoot = bound != null ? bound.root() : baseHeight == 0 ? new byte[32] : rootAt.apply(baseHeight);
        if (baseRoot != null && height > baseHeight) {
            worker.confirmedAdvance(new Point(baseHeight, baseRoot), new Point(height, root));
        }
        Point checkpoint = txHash == null ? null : attestingTx.remove(txHash);
        if (checkpoint != null) {
            worker.attestationConfirmed(checkpoint, txHash, height, l1Slot);
            AttestationPlan plan = attestation;
            if (plan != null && Arrays.equals(plan.root, checkpoint.root())) {
                attestation = null;
            }
        }
        attestingTxByHeight.keySet().removeIf(pending -> pending <= height);
        Pinned current = pinned;
        if (current != null && current.export != null && current.target.height() == height) {
            previousHash = current.export.digest().contentHash();
            previousTargetRoot = current.target.root();
        }
        jobs.values().removeIf(job -> {
            if (job.target.height() > height) {
                return false;
            }
            Future<?> future = job.future;
            if (future != null) {
                future.cancel(true);
            }
            if (!job.recorded && job.export != null) {
                worker.discard(job.export); // P4-3
            }
            return true;
        });
    }

    /** An L1 rollback to {@code slot}. */
    void onL1Rollback(long slot) {
        worker.onL1Rollback(slot);
    }

    int effectiveMinRetrievable() {
        return overrideUntil().isPresent() ? 1 : settings.minRetrievable();
    }

    OptionalLong overrideUntil() {
        long until = meta.getLong(META_OVERRIDE_UNTIL, 0L);
        return until > clock.getAsLong() ? OptionalLong.of(until) : OptionalLong.empty();
    }

    /** Sets this member's override (design A.6): at most 24 h ahead, a reason required, replaces any earlier one. */
    void setOverride(long untilMs, String reason) {
        long now = clock.getAsLong();
        if (untilMs <= now || untilMs > now + OVERRIDE_MAX_MS) {
            throw new IllegalArgumentException("untilMs must be in the next 24 hours");
        }
        if (reason == null || reason.isBlank() || reason.length() > 256) {
            throw new IllegalArgumentException("a reason of at most 256 characters is required");
        }
        meta.put(Map.of(META_OVERRIDE_UNTIL, untilMs),
                Map.of(META_OVERRIDE_REASON, reason.trim().getBytes(StandardCharsets.UTF_8)));
        // A lower floor is checked with fresh reads at once, never with an earlier failure.
        jobs.values().forEach(job -> job.nextAttemptAt = 0);
        Pinned current = pinned;
        if (current != null && current.state == State.FAILED) {
            current.nextAttemptAt = 0;
        }
        worker.requestBackfill();
        log.warn("App-chain '{}': publication override set until {}: min-retrievable is 1 for this member"
                + " (reason: {})", chainId, untilMs, reason.trim());
    }

    boolean clearOverride() {
        boolean active = overrideUntil().isPresent();
        meta.put(Map.of(META_OVERRIDE_UNTIL, 0L), Map.of(META_OVERRIDE_REASON, new byte[0]));
        worker.requestBackfill();
        log.warn("App-chain '{}': publication override cleared", chainId);
        return active;
    }

    AnchorPublicationStatus status() {
        return worker.status(overrideUntil());
    }

    Map<String, Object> statusMap() {
        Map<String, Object> status = new LinkedHashMap<>(worker.statusMap());
        status.put("minRetrievable", settings.minRetrievable());
        status.put("effectiveMinRetrievable", effectiveMinRetrievable());
        overrideUntil().ifPresent(until -> {
            status.put("overrideActive", true);
            status.put("overrideUntilMs", until);
            byte[] reason = meta.getBytes(META_OVERRIDE_REASON);
            if (reason != null && reason.length > 0) {
                status.put("overrideReason", new String(reason, StandardCharsets.UTF_8));
            }
        });
        status.put("overriddenSignatures", overriddenSignatures.get());
        status.put("publicationMismatches", mismatches.get());
        status.put("publicationFailures", publicationFailures.get());
        Pinned current = pinned;
        if (current != null) {
            status.put("targetHeight", current.target.height());
            status.put("targetState", current.state.name());
            status.put("targetCatchUp", current.catchUp);
        }
        String refusal = lastRefusal;
        if (refusal != null) {
            status.put("lastPublicationRefusal", refusal);
        }
        String noExport = lastNoExport;
        if (noExport != null) {
            status.put("lastNoExport", noExport);
        }
        Pending pending = lastPending;
        if (pending != null) {
            status.put("lastPendingReason", pending.reason());
            status.put("lastPendingTargetHeight", pending.targetHeight());
            status.put("lastPendingSinceMs", pending.sinceMs());
        }
        return status;
    }

    void tick(long stableAnchoredHeight) {
        worker.tick(stableAnchoredHeight);
    }

    /** Cancels every job and waits (bounded) for its executor, then closes the worker (which waits for exports). */
    @Override
    public void close() {
        Pinned current = pinned;
        if (current != null) {
            drop(current);
        }
        jobs.values().forEach(job -> {
            Future<?> future = job.future;
            if (future != null) {
                future.cancel(true);
            }
        });
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        worker.close();
    }

    /**
     * V-3: the time a job's read-back may still take before the outer timeout cancels the job, less a margin, so a
     * good read is kept instead of being discarded by the cancel.
     */
    long remaining(long startedAt, long timeoutMs) {
        long margin = Math.min(5_000, timeoutMs / 10);
        return Math.max(1, timeoutMs - (clock.getAsLong() - startedAt) - margin);
    }

    static long backoff(int failures) {
        long delay = BACKOFF_MIN_MS;
        for (int i = 1; i < failures && delay < BACKOFF_MAX_MS; i++) {
            delay *= 2;
        }
        return Math.min(delay, BACKOFF_MAX_MS);
    }

    private enum State { NEW, WORKING, READY, FAILED }

    private static final class Pinned {
        final Point base;
        volatile Point target;
        volatile boolean catchUp;
        final long pinnedAt;
        volatile boolean sized;
        volatile Export export;
        volatile State state = State.NEW;
        volatile int failures;
        volatile long nextAttemptAt;
        volatile long startedAt;
        volatile int counted;
        volatile Future<?> future;

        /** A new pin, or a re-measured one after a base rollback: the step search runs again (G3). */
        Pinned(Point base, Point target, long pinnedAt) {
            this.base = base;
            this.target = target;
            this.pinnedAt = pinnedAt;
        }
    }

    private static final class MemberJob {
        final Point base;
        final Point target;
        volatile Export export;
        volatile boolean running;
        volatile boolean recorded;
        volatile int lastCounted;
        volatile Set<String> lastUnreadable = Set.of();
        /** Whether a read-back of this job has finished: until then there is no count to report. */
        volatile boolean readBackDone;
        /** Why the latest attempt ended without a read-back, when it did. */
        volatile String lastError;
        volatile int failures;
        volatile long nextAttemptAt;
        volatile long startedAt;
        volatile Future<?> future;

        MemberJob(Point base, Point target) {
            this.base = base;
            this.target = target;
        }
    }

    private static final class AttestationPlan {
        final byte[] root;
        final long height;
        long targetHeight = -1;
        int targets;
        boolean givenUp;

        AttestationPlan(byte[] root, long height) {
            this.root = root;
            this.height = height;
        }
    }
}
