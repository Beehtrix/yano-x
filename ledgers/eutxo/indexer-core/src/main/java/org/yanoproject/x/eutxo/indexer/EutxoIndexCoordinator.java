package org.yanoproject.x.eutxo.indexer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.eutxo.contracts.EutxoDepositRecord;
import org.yanoproject.x.eutxo.contracts.EutxoQueryCodec;
import org.yanoproject.x.eutxo.contracts.EutxoTransactionSummary;
import org.yanoproject.x.eutxo.contracts.EutxoWithdrawalRecord;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.plugin.domain.FinalizedChainView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Non-blocking finalized-block listener with durable checkpoint catch-up.
 * Notifications are hints; retained blocks and committed records are truth.
 */
public final class EutxoIndexCoordinator implements AutoCloseable {
    private static final Logger log =
            LoggerFactory.getLogger(EutxoIndexCoordinator.class);
    private static final long RETRY_INITIAL_MS = 1_000;
    private static final long RETRY_MAX_MS = 30_000;

    private final FinalizedChainView gateway;
    private final EutxoIndexStore store;
    private final EutxoProjector projector;
    private final EutxoIndexMetrics metrics;
    private final ThreadPoolExecutor worker;
    /** Fires the one delayed retry after a failed drain; the drain itself runs on {@link #worker}. */
    private final ScheduledExecutorService retryTimer;
    private final long retryInitialMs;
    private final long retryMaxMs;
    private final Object retryLock = new Object();
    private ScheduledFuture<?> pendingRetry;
    private long retryDelayMs;
    private final AtomicLong requestedHeight = new AtomicLong();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private volatile AutoCloseable subscription;
    private volatile Throwable failure;
    private volatile String bridgeDiagnostic = "";
    private volatile boolean closed;

    public EutxoIndexCoordinator(
            FinalizedChainView gateway,
            EutxoIndexStore store
    ) {
        this(gateway, store, new EutxoIndexMetrics());
    }

    public EutxoIndexCoordinator(
            FinalizedChainView gateway,
            EutxoIndexStore store,
            EutxoIndexMetrics metrics
    ) {
        this(gateway, store, metrics, RETRY_INITIAL_MS, RETRY_MAX_MS);
    }

    EutxoIndexCoordinator(
            FinalizedChainView gateway,
            EutxoIndexStore store,
            EutxoIndexMetrics metrics,
            long retryInitialMs,
            long retryMaxMs
    ) {
        if (retryInitialMs < 1 || retryMaxMs < retryInitialMs) {
            throw new IllegalArgumentException("retry delays");
        }
        this.retryInitialMs = retryInitialMs;
        this.retryMaxMs = retryMaxMs;
        this.retryDelayMs = retryInitialMs;
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.store = Objects.requireNonNull(store, "store");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        projector = new EutxoProjector(store);
        worker = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                runnable -> {
                    Thread thread = new Thread(
                            runnable,
                            "eutxo-index-" + gateway.chainId());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        retryTimer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(
                    runnable,
                    "eutxo-index-retry-" + gateway.chainId());
            thread.setDaemon(true);
            return thread;
        });
    }

    public synchronized void start() {
        if (closed || subscription != null) {
            throw new IllegalStateException(
                    "EUTxO index coordinator cannot be started");
        }
        subscription = gateway.subscribe((block, hash) -> {
            requestedHeight.accumulateAndGet(block.height(), Math::max);
            schedule();
        });
        requestedHeight.set(gateway.tipHeight());
        schedule();
    }

    public IndexHealth health() {
        IndexCheckpoint checkpoint = store.checkpoint();
        long finalized = Math.max(gateway.tipHeight(), requestedHeight.get());
        if (checkpoint.source().appHeight() > finalized) {
            return new IndexHealth(
                    IndexHealth.Status.FAILED,
                    checkpoint,
                    finalized,
                    0,
                    "index checkpoint is ahead of authoritative app-chain tip");
        }
        long lag = Math.max(0, finalized - checkpoint.source().appHeight());
        Throwable currentFailure = failure;
        if (currentFailure != null) {
            return new IndexHealth(
                    IndexHealth.Status.FAILED,
                    checkpoint,
                    finalized,
                    lag,
                    currentFailure instanceof HistoryPruned
                            ? currentFailure.getMessage()
                            : currentFailure.getClass().getSimpleName());
        }
        IndexHealth.Status status = checkpoint.coverage()
                == IndexCoverage.REBUILDING
                ? IndexHealth.Status.REBUILDING
                : lag == 0
                ? IndexHealth.Status.READY
                : IndexHealth.Status.CATCHING_UP;
        return new IndexHealth(
                status, checkpoint, finalized, lag,
                bridgeDiagnostic);
    }

    public void catchUpNow() {
        drain();
    }

    public EutxoIndexMetrics metrics() {
        return metrics;
    }

    public int queueDepth() {
        return worker.getQueue().size();
    }

    /**
     * Runs one drain on the worker unless one is already scheduled. A block
     * notification, and the delayed retry, both come through here; a drain
     * started here supersedes a pending retry.
     */
    private void schedule() {
        if (closed || !scheduled.compareAndSet(false, true)) {
            return;
        }
        cancelPendingRetry();
        try {
            worker.execute(() -> {
                try {
                    drain();
                } finally {
                    scheduled.set(false);
                    afterDrain();
                }
            });
        } catch (RuntimeException rejected) {
            scheduled.set(false);
            // The durable checkpoint remains authoritative; a later
            // notification/status catch-up retries from it.
        }
    }

    /**
     * What follows a drain. A closed coordinator does nothing, and touches
     * no store. A drain that succeeded continues only while the checkpoint is
     * below the target a drain reads now. A failed drain gets one delayed
     * retry, with backoff; a block below the history horizon is permanent on
     * this node and gets none.
     */
    private void afterDrain() {
        if (closed) {
            return;
        }
        try {
            Throwable failed = failure;
            if (failed == null) {
                synchronized (retryLock) {
                    retryDelayMs = retryInitialMs;
                }
                long target = Math.max(requestedHeight.get(), gateway.tipHeight());
                if (store.checkpoint().source().appHeight() < target) {
                    schedule();
                }
            } else if (!(failed instanceof HistoryPruned)) {
                scheduleRetry();
            }
        } catch (RuntimeException unavailable) {
            if (!closed) {
                scheduleRetry();
            }
        }
    }

    /** At most one delayed retry is pending; its delay doubles up to the maximum. */
    private void scheduleRetry() {
        synchronized (retryLock) {
            if (closed || pendingRetry != null) {
                return;
            }
            long delay = retryDelayMs;
            retryDelayMs = Math.min(retryDelayMs * 2, retryMaxMs);
            try {
                pendingRetry = retryTimer.schedule(() -> {
                    synchronized (retryLock) {
                        pendingRetry = null;
                    }
                    schedule();
                }, delay, TimeUnit.MILLISECONDS);
            } catch (RuntimeException rejected) {
                // Closed meanwhile: nothing to retry.
            }
        }
    }

    private void cancelPendingRetry() {
        synchronized (retryLock) {
            if (pendingRetry != null) {
                pendingRetry.cancel(false);
                pendingRetry = null;
            }
        }
    }

    private void drain() {
        if (closed) {
            return;
        }
        try {
            long target = Math.max(requestedHeight.get(), gateway.tipHeight());
            long checkpoint = store.checkpoint().source().appHeight();
            if (checkpoint > target) {
                throw new IllegalStateException(
                        "index checkpoint " + checkpoint
                                + " is ahead of authoritative app-chain tip "
                                + target);
            }
            CanonicalRecords records = canonicalRecords();
            for (long height = Math.addExact(
                    store.checkpoint().source().appHeight(), 1);
                 height <= target;
                 height++) {
                long currentHeight = height;
                AppBlock block = gateway.block(currentHeight).orElseThrow(() ->
                        new IllegalStateException(
                                "finalized app block " + currentHeight
                                        + " is not retained"));
                // Checked after the read: a prune that ran meanwhile left
                // the block without its message ids. Stripped bodies do not
                // matter: the index reads only the ids.
                if (currentHeight < gateway.historyRetainedFrom()) {
                    throw new HistoryPruned(currentHeight);
                }
                List<EutxoIndexEvent> events =
                        records.atHeight(height, block);
                long started = System.nanoTime();
                try {
                    projector.apply(
                            source(block),
                            events,
                            IndexCoverage.FULL);
                } finally {
                    metrics.recordApply(System.nanoTime() - started);
                }
            }
            failure = null;
        } catch (Throwable caught) {
            metrics.recordFailure();
            // The index is optional, so a projection failure must not stop the
            // node — but swallowing it silently leaves the console reporting
            // "unavailable" with nothing anywhere to explain why.
            if (failure == null
                    || !caught.getClass().equals(failure.getClass())) {
                log.warn("EUTxO lifecycle index projection failed for chain "
                        + "'{}' — the index is now serving INDEX_FAILED",
                        gateway.chainId(), caught);
            }
            failure = caught;
        }
    }

    private CanonicalRecords canonicalRecords() {
        bridgeDiagnostic = EutxoQueryCodec.decodeBridgeHalt(query(
                EutxoQueryCodec.BRIDGE_HALT_PATH, new byte[0]));
        List<SequencedDeposit> deposits = deposits();
        List<EutxoWithdrawalRecord> withdrawals = withdrawals();
        return new CanonicalRecords(deposits, withdrawals);
    }

    private List<SequencedDeposit> deposits() {
        long count = EutxoQueryCodec.decodeCount(query(
                EutxoQueryCodec.DEPOSIT_COUNT_PATH, new byte[0]));
        List<SequencedDeposit> records = new ArrayList<>();
        long before = 0;
        long sequence = count;
        while (sequence > 0) {
            List<EutxoDepositRecord> page =
                    EutxoQueryCodec.decodeDepositRecords(query(
                            EutxoQueryCodec.DEPOSITS_PATH,
                            EutxoQueryCodec.lifecyclePageRequest(before, 50)));
            if (page.isEmpty()) {
                throw new IllegalStateException(
                        "deposit replay ended before its committed count");
            }
            for (EutxoDepositRecord record : page) {
                records.add(new SequencedDeposit(sequence, record));
                before = sequence;
                sequence--;
            }
        }
        return records;
    }

    private List<EutxoWithdrawalRecord> withdrawals() {
        long count = EutxoQueryCodec.decodeCount(query(
                EutxoQueryCodec.WITHDRAWAL_COUNT_PATH, new byte[0]));
        List<EutxoWithdrawalRecord> records = new ArrayList<>();
        long before = 0;
        while (records.size() < count) {
            List<EutxoWithdrawalRecord> page =
                    EutxoQueryCodec.decodeWithdrawalRecords(query(
                            EutxoQueryCodec.WITHDRAWALS_PATH,
                            EutxoQueryCodec.lifecyclePageRequest(before, 50)));
            if (page.isEmpty()) {
                throw new IllegalStateException(
                        "withdrawal replay ended before its committed count");
            }
            records.addAll(page);
            before = page.getLast().claim().settlementSequence() + 1;
        }
        return records;
    }

    private byte[] query(String path, byte[] request) {
        try {
            var result = gateway.query(path, request);
            if (!gateway.chainId().equals(result.chainId())
                    || !"eutxo-ledger".equals(result.stateMachineId())) {
                throw new IllegalStateException(
                        "EUTxO canonical query identity mismatch");
            }
            return result.payload();
        } catch (AppQueryException failure) {
            throw new IllegalStateException(
                    "EUTxO canonical query is unavailable", failure);
        }
    }

    private static SourcePoint source(AppBlock block) {
        return new SourcePoint(
                block.height(),
                HexFormat.of().formatHex(AppBlockCodec.blockHash(block)),
                block.l1Slot(),
                block.l1BlockHash() == null
                        ? ""
                        : HexFormat.of().formatHex(block.l1BlockHash()));
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (subscription != null) {
            try {
                subscription.close();
            } catch (Exception ignored) {
                // Continue deterministic local cleanup.
            }
        }
        cancelPendingRetry();
        retryTimer.shutdownNow();
        worker.shutdownNow();
        store.close();
    }

    private record SequencedDeposit(long sequence, EutxoDepositRecord record) {
    }

    /**
     * A block below the node's history horizon (ADR-071 D9: its storage tier
     * dropped message ids) lists no messages to index; indexing it would skip
     * its transactions for good.
     */
    private static final class HistoryPruned extends IllegalStateException {
        private HistoryPruned(long height) {
            super("finalized app block " + height + " no longer carries its"
                    + " messages on this node (storage tier): rebuild the"
                    + " index from an archive");
        }
    }

    private final class CanonicalRecords {
        private final List<SequencedDeposit> deposits;
        private final List<EutxoWithdrawalRecord> withdrawals;

        private CanonicalRecords(
                List<SequencedDeposit> deposits,
                List<EutxoWithdrawalRecord> withdrawals
        ) {
            this.deposits = deposits;
            this.withdrawals = withdrawals;
        }

        private List<EutxoIndexEvent> atHeight(
                long height,
                AppBlock block
        ) {
            List<EutxoIndexEvent> events = new ArrayList<>();
            for (var message : block.messages()) {
                byte[] payload = query(
                        EutxoQueryCodec.MESSAGE_SUMMARY_PATH,
                        EutxoQueryCodec.attemptRequest(message.getMessageId()));
                if (payload.length > 0) {
                    EutxoTransactionSummary summary =
                            EutxoTransactionSummary.decode(payload);
                    events.add(new EutxoIndexEvent.Transaction(
                            summary.sequence(), summary));
                }
            }
            deposits.stream()
                    .filter(deposit ->
                            deposit.record().creditedHeight() == height)
                    .map(deposit -> new EutxoIndexEvent.Deposit(
                            deposit.sequence(), deposit.record()))
                    .forEach(events::add);
            withdrawals.stream()
                    .filter(withdrawal ->
                            withdrawal.claim().requestedHeight() == height
                                    || withdrawal.updatedHeight() == height)
                    .map(withdrawal -> new EutxoIndexEvent.Withdrawal(
                            withdrawal.claim().settlementSequence() + 1,
                            withdrawal))
                    .forEach(events::add);
            events.sort(Comparator
                    .comparing((EutxoIndexEvent event) ->
                            event.getClass().getSimpleName())
                    .thenComparingLong(EutxoIndexEvent::sequence));
            return events;
        }
    }
}
