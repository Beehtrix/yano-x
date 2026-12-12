package org.yanoproject.x.eutxo.indexer;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.eutxo.contracts.EutxoQueryCodec;
import org.yanoproject.x.eutxo.contracts.EutxoTransactionSummary;
import org.yanoproject.x.eutxo.indexer.memory.InMemoryEutxoIndexStore;
import org.yanoproject.x.eutxo.indexer.testing.EutxoIndexFixtures;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.plugin.domain.FinalizedChainView;

import java.lang.reflect.Proxy;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class EutxoIndexCoordinatorTest {
    @Test
    void retainedCatchUpProjectsFinalizedBlocksWithoutBlockingCallbacks()
            throws Exception {
        List<List<EutxoIndexEvent>> fixture =
                EutxoIndexFixtures.splitMergeEvents();
        EutxoIndexEvent.Transaction firstTransaction =
                (EutxoIndexEvent.Transaction) fixture.getFirst().get(0);
        EutxoIndexEvent.Transaction secondTransaction =
                (EutxoIndexEvent.Transaction) fixture.getFirst().get(1);
        EutxoIndexEvent.Transaction thirdTransaction =
                (EutxoIndexEvent.Transaction) fixture.getLast().getFirst();
        Map<String, EutxoTransactionSummary> byMessage = Map.of(
                firstTransaction.summary().messageId(),
                firstTransaction.summary(),
                secondTransaction.summary().messageId(),
                secondTransaction.summary(),
                thirdTransaction.summary().messageId(),
                thirdTransaction.summary());
        AppBlock first = block(1, fixture.getFirst().stream()
                .map(EutxoIndexEvent.Transaction.class::cast)
                .map(EutxoIndexCoordinatorTest::message).toList());
        AppBlock second = block(2, fixture.getLast().stream()
                .map(EutxoIndexEvent.Transaction.class::cast)
                .map(EutxoIndexCoordinatorTest::message).toList());
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(1L, first, 2L, second), byMessage, listener);
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (store.checkpoint().source().appHeight() < 2
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(store.checkpoint().source().appHeight()).isEqualTo(2);
            assertThat(store.reader().transactions(0, 10).items()).hasSize(3);
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.READY);
            assertThat(listener.get()).isNotNull();
        }
    }

    @Test
    void committedBridgeHaltIsExposedWithoutDeletingAcceptedHistory()
            throws Exception {
        List<EutxoIndexEvent> fixture =
                EutxoIndexFixtures.splitMergeEvents().getFirst();
        Map<String, EutxoTransactionSummary> byMessage =
                fixture.stream()
                        .map(EutxoIndexEvent.Transaction.class::cast)
                        .collect(java.util.stream.Collectors.toMap(
                                event -> event.summary().messageId(),
                                EutxoIndexEvent.Transaction::summary));
        AppBlock block = block(
                1,
                fixture.stream()
                        .map(EutxoIndexEvent.Transaction.class::cast)
                        .map(EutxoIndexCoordinatorTest::message)
                        .toList());
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(1L, block), byMessage, listener,
                "DEEP_ROLLBACK_BELOW_CREDITED_DEPOSIT");
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (store.checkpoint().source().appHeight() < 1
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(coordinator.health().diagnostic())
                    .isEqualTo(
                            "DEEP_ROLLBACK_BELOW_CREDITED_DEPOSIT");
            assertThat(store.reader().transactions(0, 10).items())
                    .hasSize(2);
        }
    }

    @Test
    void slowStoreCoalescesNotificationBurstsWithoutBlockingFinality()
            throws Exception {
        AppBlock first = block(1, List.of());
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(1L, first), Map.of(), listener);
        InMemoryEutxoIndexStore delegate =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SlowStore slow = new SlowStore(
                delegate, entered, release);
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, slow)) {
            coordinator.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            for (int notification = 0;
                 notification < 10_000;
                 notification++) {
                listener.get().onFinalized(first, new byte[32]);
            }
            long elapsed = System.nanoTime() - started;
            assertThat(elapsed)
                    .isLessThan(TimeUnit.SECONDS.toNanos(1));
            assertThat(coordinator.queueDepth()).isLessThanOrEqualTo(1);
            release.countDown();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);
            while (delegate.checkpoint().source().appHeight() < 1
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(delegate.checkpoint().source().appHeight())
                    .isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void missingRetainedHistoryFailsTheIndexWithoutConsensusImpact()
            throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(2L, block(2, List.of())),
                Map.of(),
                listener);
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.health().status()
                    != IndexHealth.Status.FAILED
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.FAILED);
            assertThat(store.checkpoint().source().appHeight())
                    .isZero();
        }
    }

    /**
     * ADR-071 D9: a block below the node's history horizon (its storage tier
     * dropped message ids) keeps its header but not its messages; the index
     * fails instead of recording it with no transactions.
     */
    @Test
    void aBlockBelowTheHistoryHorizonFailsTheIndexInsteadOfSkippingIt()
            throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(1L, block(1, List.of()), 2L, block(2, List.of())),
                Map.of(),
                listener,
                "",
                2);
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.health().status()
                    != IndexHealth.Status.FAILED
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.FAILED);
            assertThat(coordinator.health().diagnostic())
                    .contains("rebuild the index from an archive");
            assertThat(store.checkpoint().source().appHeight())
                    .isZero();
        }
    }

    /**
     * A block below the history horizon is permanent on this node: no
     * delayed retry re-reads it; only a new block notification drains again.
     */
    @Test
    void aFailedDrainWaitsForTheNextBlockInsteadOfSpinning()
            throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView pruned = gateway(
                Map.of(1L, block(1, List.of()), 2L, block(2, List.of())),
                Map.of(),
                listener,
                "",
                2);
        java.util.concurrent.atomic.AtomicLong drains =
                new java.util.concurrent.atomic.AtomicLong();
        FinalizedChainView gateway = (FinalizedChainView) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{FinalizedChainView.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("historyRetainedFrom")) {
                        drains.incrementAndGet();
                    }
                    try {
                        return method.invoke(pruned, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store,
                             new EutxoIndexMetrics(), 20, 200)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.health().status()
                    != IndexHealth.Status.FAILED
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.FAILED);
            Thread.sleep(300);
            long settled = drains.get();
            Thread.sleep(300);
            assertThat(drains.get()).as("drain attempts while idle")
                    .isEqualTo(settled);
            assertThat(settled).isLessThanOrEqualTo(2);
        }
    }

    /**
     * A block finalized during a drain finds the drain scheduled. If that
     * drain then fails once, the block's notification still retries: the
     * index reaches READY without another block.
     */
    @Test
    void aBlockFinalizedDuringAFailedDrainIsStillIndexed()
            throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        Map<Long, AppBlock> blocks =
                new java.util.concurrent.ConcurrentHashMap<>();
        blocks.put(1L, block(1, List.of()));
        FinalizedChainView chain = gateway(blocks, Map.of(), listener);
        java.util.concurrent.atomic.AtomicBoolean failOnce =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        FinalizedChainView gateway = (FinalizedChainView) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{FinalizedChainView.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("query")
                            && failOnce.getAndSet(false)) {
                        // Block 2 finalizes while this drain is running, and
                        // the drain's query then fails once.
                        AppBlock second = block(2, List.of());
                        blocks.put(2L, second);
                        listener.get().onFinalized(second, new byte[32]);
                        throw new IllegalStateException("query timed out");
                    }
                    try {
                        return method.invoke(chain, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        InMemoryEutxoIndexStore store =
                new InMemoryEutxoIndexStore(
                        EutxoIndexFixtures.identity());
        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            coordinator.start();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.health().status() != IndexHealth.Status.READY
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(failOnce).isFalse();
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.READY);
            assertThat(store.checkpoint().source().appHeight()).isEqualTo(2);
        }
    }

    /**
     * N1: start() reads the tip before the block's callback arrives, so the
     * callback raises nothing. One query then fails on an idle chain; the
     * delayed retry still brings the index to READY.
     */
    @Test
    void aFailedQueryAtStartupIsRetriedOnAnIdleChain() throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        Map<Long, AppBlock> blocks = Map.of(
                1L, block(1, List.of()), 2L, block(2, List.of()));
        FinalizedChainView chain = gateway(blocks, Map.of(), listener);
        java.util.concurrent.atomic.AtomicBoolean failOnce =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        FinalizedChainView gateway = intercepting(chain, (method, arguments) -> {
            if (method.equals("query") && failOnce.getAndSet(false)) {
                // The callback for block 2 arrives now: start() already read tip 2.
                listener.get().onFinalized(blocks.get(2L), new byte[32]);
                throw new IllegalStateException("query timed out");
            }
            return null;
        });
        try (EutxoIndexCoordinator coordinator = coordinator(gateway, 20, 200)) {
            coordinator.start();
            awaitStatus(coordinator, IndexHealth.Status.READY);
            assertThat(failOnce).isFalse();
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.READY);
            assertThat(coordinator.health().checkpoint().source().appHeight())
                    .isEqualTo(2);
        }
    }

    /**
     * E1: a drain that indexed through the target it read is not followed by
     * another, even when a block was notified during it.
     */
    @Test
    void aCaughtUpDrainIsNotFollowedByAnother() throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        Map<Long, AppBlock> blocks =
                new java.util.concurrent.ConcurrentHashMap<>();
        blocks.put(1L, block(1, List.of()));
        FinalizedChainView chain = gateway(blocks, Map.of(), listener);
        java.util.concurrent.atomic.AtomicBoolean firstWorkerTip =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger drains =
                new java.util.concurrent.atomic.AtomicInteger();
        FinalizedChainView gateway = intercepting(chain, (method, arguments) -> {
            boolean worker = Thread.currentThread().getName()
                    .equals("eutxo-index-payments");
            if (method.equals("tipHeight") && worker
                    && firstWorkerTip.getAndSet(false)) {
                // Block 2 finalizes and is notified before the drain reads the tip.
                AppBlock second = block(2, List.of());
                blocks.put(2L, second);
                listener.get().onFinalized(second, new byte[32]);
            }
            if (method.equals("query")
                    && EutxoQueryCodec.BRIDGE_HALT_PATH.equals(arguments[0])
                    && drains.incrementAndGet() > 1) {
                throw new IllegalStateException("query timed out");
            }
            return null;
        });
        try (EutxoIndexCoordinator coordinator = coordinator(gateway, 20, 200)) {
            coordinator.start();
            awaitStatus(coordinator, IndexHealth.Status.READY);
            Thread.sleep(300);
            assertThat(drains).hasValue(1);
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.READY);
            assertThat(coordinator.health().checkpoint().source().appHeight())
                    .isEqualTo(2);
        }
    }

    /** E2: closing during a query leaves the worker without an uncaught failure. */
    @Test
    void closingDuringAQueryDoesNotThrowFromTheWorker() throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView chain = gateway(
                Map.of(1L, block(1, List.of())), Map.of(), listener);
        java.util.concurrent.CountDownLatch inQuery =
                new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch released =
                new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finished =
                new java.util.concurrent.CountDownLatch(1);
        FinalizedChainView gateway = intercepting(chain, (method, arguments) -> {
            if (method.equals("query")) {
                inQuery.countDown();
                try {
                    released.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                finished.countDown();
                throw new java.util.concurrent.CancellationException("query cancelled");
            }
            return null;
        });
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
        // Counts every store read after close: a closed coordinator touches no store.
        java.util.concurrent.atomic.AtomicBoolean storeClosed =
                new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger readsAfterClose =
                new java.util.concurrent.atomic.AtomicInteger();
        EutxoIndexStore inner = new InMemoryEutxoIndexStore(EutxoIndexFixtures.identity());
        EutxoIndexStore store = (EutxoIndexStore) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{EutxoIndexStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("close")) {
                        storeClosed.set(true);
                    } else if (storeClosed.get()) {
                        readsAfterClose.incrementAndGet();
                    }
                    try {
                        return method.invoke(inner, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        try {
            EutxoIndexCoordinator coordinator = new EutxoIndexCoordinator(gateway, store,
                    new EutxoIndexMetrics(), 20, 200);
            coordinator.start();
            assertThat(inQuery.await(5, TimeUnit.SECONDS)).isTrue();
            coordinator.close();
            released.countDown();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200);
            assertThat(uncaught.get()).isNull();
            assertThat(readsAfterClose).hasValue(0);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    /**
     * E2: a close that lands just after a drain succeeded leaves the store
     * untouched: the follow-up decision returns before reading it.
     */
    @Test
    void aCloseAfterASuccessfulDrainReadsNoStore() throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView gateway = gateway(
                Map.of(1L, block(1, List.of())), Map.of(), listener);
        AtomicReference<EutxoIndexCoordinator> self = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean storeClosed =
                new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger readsAfterClose =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch committed =
                new java.util.concurrent.CountDownLatch(1);
        EutxoIndexStore inner = new InMemoryEutxoIndexStore(EutxoIndexFixtures.identity());
        EutxoIndexStore store = (EutxoIndexStore) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{EutxoIndexStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("close")) {
                        storeClosed.set(true);
                    } else if (storeClosed.get()) {
                        readsAfterClose.incrementAndGet();
                    }
                    Object result;
                    try {
                        result = method.invoke(inner, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("begin")) {
                        EutxoIndexWrite write = (EutxoIndexWrite) result;
                        return new EutxoIndexWrite() {
                            @Override
                            public void apply(EutxoIndexEvent event) {
                                write.apply(event);
                            }

                            @Override
                            public void commit(IndexCheckpoint checkpoint) {
                                write.commit(checkpoint);
                            }

                            @Override
                            public void abort() {
                                write.abort();
                            }

                            @Override
                            public void close() {
                                write.close();
                                // The drain's last write is done: close now, before the drain returns.
                                self.get().close();
                                committed.countDown();
                            }
                        };
                    }
                    return result;
                });
        EutxoIndexCoordinator coordinator = new EutxoIndexCoordinator(gateway, store,
                new EutxoIndexMetrics(), 20, 200);
        self.set(coordinator);
        coordinator.start();
        assertThat(committed.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        assertThat(readsAfterClose).hasValue(0);
    }

    /** A failure that never clears is retried with backoff: a bounded number of drains. */
    @Test
    void aPermanentFailureIsRetriedABoundedNumberOfTimes() throws Exception {
        AtomicReference<FinalizedChainView.FinalizedBlockListener>
                listener = new AtomicReference<>();
        FinalizedChainView chain = gateway(
                Map.of(1L, block(1, List.of())), Map.of(), listener);
        java.util.concurrent.atomic.AtomicInteger drains =
                new java.util.concurrent.atomic.AtomicInteger();
        FinalizedChainView gateway = intercepting(chain, (method, arguments) -> {
            if (method.equals("query")) {
                drains.incrementAndGet();
                throw new IllegalStateException("query unavailable");
            }
            return null;
        });
        try (EutxoIndexCoordinator coordinator = coordinator(gateway, 20, 160)) {
            coordinator.start();
            Thread.sleep(1_000);
            // Retries at 20, 40, 80, then every 160 ms: about nine drains in a second.
            assertThat(drains.get()).isBetween(3, 12);
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.FAILED);
        }
    }

    /** Hook for {@link #intercepting}: returns null to let the call through. */
    private interface Interception {
        Object intercept(String method, Object[] arguments) throws Throwable;
    }

    private static FinalizedChainView intercepting(
            FinalizedChainView chain, Interception interception) {
        return (FinalizedChainView) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{FinalizedChainView.class},
                (proxy, method, arguments) -> {
                    Object answer = interception.intercept(method.getName(),
                            arguments == null ? new Object[0] : arguments);
                    if (answer != null) {
                        return answer;
                    }
                    try {
                        return method.invoke(chain, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static EutxoIndexCoordinator coordinator(
            FinalizedChainView gateway, long retryInitialMs, long retryMaxMs) {
        return new EutxoIndexCoordinator(gateway,
                new InMemoryEutxoIndexStore(EutxoIndexFixtures.identity()),
                new EutxoIndexMetrics(), retryInitialMs, retryMaxMs);
    }

    private static void awaitStatus(EutxoIndexCoordinator coordinator,
                                    IndexHealth.Status status)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (coordinator.health().status() != status
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    @Test
    void checkpointAheadOfAuthoritativeTipFailsClosed() {
        AtomicReference<FinalizedChainView.FinalizedBlockListener> listener =
                new AtomicReference<>();
        FinalizedChainView gateway = gateway(Map.of(), Map.of(), listener);
        InMemoryEutxoIndexStore store = new InMemoryEutxoIndexStore(
                EutxoIndexFixtures.identity());
        new EutxoProjector(store).apply(
                EutxoIndexFixtures.point(1), List.of(), IndexCoverage.FULL);

        try (EutxoIndexCoordinator coordinator =
                     new EutxoIndexCoordinator(gateway, store)) {
            assertThat(coordinator.health().status())
                    .isEqualTo(IndexHealth.Status.FAILED);
            assertThat(coordinator.health().diagnostic())
                    .contains("ahead of authoritative app-chain tip");
        }
    }

    private static FinalizedChainView gateway(
        Map<Long, AppBlock> blocks,
            Map<String, EutxoTransactionSummary> summaries,
            AtomicReference<FinalizedChainView.FinalizedBlockListener>
                    listener
    ) {
        return gateway(blocks, summaries, listener, "");
    }

    private static FinalizedChainView gateway(
            Map<Long, AppBlock> blocks,
            Map<String, EutxoTransactionSummary> summaries,
            AtomicReference<FinalizedChainView.FinalizedBlockListener>
                    listener,
            String bridgeHalt
    ) {
        return gateway(blocks, summaries, listener, bridgeHalt, 1);
    }

    private static FinalizedChainView gateway(
            Map<Long, AppBlock> blocks,
            Map<String, EutxoTransactionSummary> summaries,
            AtomicReference<FinalizedChainView.FinalizedBlockListener>
                    listener,
            String bridgeHalt,
            long historyRetainedFrom
    ) {
        return (FinalizedChainView) Proxy.newProxyInstance(
                EutxoIndexCoordinatorTest.class.getClassLoader(),
                new Class<?>[]{FinalizedChainView.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "chainId" -> "payments";
                    case "tipHeight" -> blocks.keySet().stream()
                            .mapToLong(Long::longValue)
                            .max()
                            .orElse(0L);
                    case "block" -> Optional.ofNullable(
                            blocks.get((Long) arguments[0]));
                    case "historyRetainedFrom" -> historyRetainedFrom;
                    case "subscribe" -> {
                        listener.set((FinalizedChainView.FinalizedBlockListener)
                                arguments[0]);
                        yield (AutoCloseable) () -> listener.set(null);
                    }
                    case "query" -> query(
                            (String) arguments[0],
                            (byte[]) arguments[1],
                            summaries,
                            bridgeHalt);
                    case "toString" -> "EutxoIndexCoordinatorTestGateway";
                    default -> throw new UnsupportedOperationException(
                            method.getName());
                });
    }

    private static AppQueryResult query(
            String path,
            byte[] request,
            Map<String, EutxoTransactionSummary> summaries,
            String bridgeHalt
    ) {
        byte[] payload = switch (path) {
            case EutxoQueryCodec.DEPOSIT_COUNT_PATH,
                    EutxoQueryCodec.WITHDRAWAL_COUNT_PATH ->
                    EutxoQueryCodec.count(0);
            case EutxoQueryCodec.BRIDGE_HALT_PATH ->
                    EutxoQueryCodec.bridgeHalt(bridgeHalt);
            case EutxoQueryCodec.MESSAGE_SUMMARY_PATH -> {
                String id = HexFormat.of().formatHex(request);
                EutxoTransactionSummary summary = summaries.get(id);
                yield summary == null ? new byte[0] : summary.encode();
            }
            default -> throw new UnsupportedOperationException(path);
        };
        return new AppQueryResult(
                "payments", "eutxo-ledger", 2,
                new byte[32], payload);
    }

    private static AppMessage message(EutxoIndexEvent.Transaction event) {
        return AppMessage.builder()
                .version(1)
                .messageId(HexFormat.of().parseHex(
                        event.summary().messageId()))
                .chainId("payments")
                .topic("eutxo.tx")
                .body(new byte[]{1})
                .sender(new byte[32])
                .senderSeq(event.sequence())
                .authScheme(0)
                .authProof(new byte[64])
                .build();
    }

    private static AppBlock block(long height, List<AppMessage> messages) {
        return new AppBlock(
                1, "payments", height,
                height == 1 ? new byte[32]
                        : HexFormat.of().parseHex(
                        EutxoIndexFixtures.hex(height - 1)),
                100 + height,
                HexFormat.of().parseHex(
                        EutxoIndexFixtures.hex(100 + height)),
                1_000 + height,
                org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec
                        .messagesRoot(messages),
                new byte[32],
                messages,
                new byte[32],
                FinalityCert.empty());
    }

    private record SlowStore(
            EutxoIndexStore delegate,
            CountDownLatch entered,
            CountDownLatch release
    ) implements EutxoIndexStore {
        @Override
        public IndexIdentity identity() {
            return delegate.identity();
        }

        @Override
        public EutxoIndexWrite begin(SourcePoint source) {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(
                            "slow store test timed out");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
            return delegate.begin(source);
        }

        @Override
        public IndexCheckpoint checkpoint() {
            return delegate.checkpoint();
        }

        @Override
        public void rollbackTo(SourcePoint source) {
            delegate.rollbackTo(source);
        }

        @Override
        public EutxoIndexReader reader() {
            return delegate.reader();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
