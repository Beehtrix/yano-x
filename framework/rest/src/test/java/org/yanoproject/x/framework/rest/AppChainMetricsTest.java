package org.yanoproject.x.framework.rest;

import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.AppChainGateways;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppChainMetricsTest {

    @Test
    void admissionCountersUseOnlyFixedCodesAndSurviveStatusFailure() throws Exception {
        String prose = "private payload / token=secret\ninvalid field";
        AtomicBoolean fail = new AtomicBoolean();
        AppChainGateway gateway = gateway("chain-admission", Map::of, () -> {
            if (fail.get()) throw new IllegalStateException("private callback exception");
            return Map.of(
                    "admissionRejections", Map.of("APPLICATION_REJECTED", 1L,
                            prose, 100L, "PLUGIN_CHOSEN_SYMBOL", 200L),
                    "admissionUnavailable", Map.of("CALLBACK_FAILED", 2L, "STATE_UNAVAILABLE", 3L,
                            prose, 400L));
        });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            AppChainMetrics metrics = metrics(registry, gateway);
            metrics.onStart(null);
            try {
                var rejected = registry.get("yano.appchain.admission.rejected")
                        .tags("chain", "chain-admission", "code", "APPLICATION_REJECTED").functionCounter();
                assertEquals(1d, rejected.count());
                assertEquals(1, registry.find("yano.appchain.admission.rejected").functionCounters().size());
                assertEquals(2, registry.find("yano.appchain.admission.unavailable").functionCounters().size());
                assertEquals(2d, registry.get("yano.appchain.admission.unavailable")
                        .tags("chain", "chain-admission", "code", "CALLBACK_FAILED").functionCounter().count());
                assertEquals(3d, registry.get("yano.appchain.admission.unavailable")
                        .tags("chain", "chain-admission", "code", "STATE_UNAVAILABLE").functionCounter().count());
                assertTrue(registry.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                        .noneMatch(tag -> tag.getValue().equals(prose)
                                || tag.getValue().equals("PLUGIN_CHOSEN_SYMBOL")));
                fail.set(true);
                Thread.sleep(1_050);
                assertEquals(1d, rejected.count());
            } finally {
                metrics.onStop(null);
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void exposesBoundedProfileVersionRetentionAndLosslessRootWords() {
        byte[] root = new byte[32];
        root[0] = (byte) 0xff;
        root[1] = (byte) 0xff;
        root[2] = (byte) 0xff;
        root[3] = (byte) 0xff;
        root[31] = 7;
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.CLASSIC_JMT, new byte[32]);
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> "chain-state";
                    case "tipHeight" -> 12L;
                    case "stateRoot" -> root;
                    case "oldestProvableHeight" -> 5L;
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "status" -> Map.of("poolSize", 0, "peers", Map.of(),
                            "drops", Map.of(), "stalled", false);
                    case "effectStats" -> Map.of();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> "state-metrics-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway);

        metrics.onStart(null);

        assertEquals(1d, registry.get("yano.appchain.state.commitment.info")
                .tags("chain", "chain-state", "profile", "jmt-blake2b256-v1",
                        "backend", "jmt").gauge().value(), 0.0001d);
        assertEquals(12d, registry.get("yano.appchain.state.version")
                .tags("chain", "chain-state", "profile", "jmt-blake2b256-v1",
                        "backend", "jmt").gauge().value(), 0.0001d);
        assertEquals(5d, registry.get("yano.appchain.state.oldest.provable.height")
                .tags("chain", "chain-state", "profile", "jmt-blake2b256-v1",
                        "backend", "jmt").gauge().value(), 0.0001d);
        assertEquals(4_294_967_295d, registry.get("yano.appchain.state.root.word")
                .tags("chain", "chain-state", "profile", "jmt-blake2b256-v1",
                        "backend", "jmt", "word", "0").gauge().value(), 0.0001d);
        assertEquals(7d, registry.get("yano.appchain.state.root.word")
                .tags("chain", "chain-state", "profile", "jmt-blake2b256-v1",
                        "backend", "jmt", "word", "7").gauge().value(), 0.0001d);
        assertEquals(8, registry.find("yano.appchain.state.root.word")
                .tag("chain", "chain-state").gauges().size());
        metrics.onStop(null);
    }

    @Test
    @SuppressWarnings("deprecation") // the simpleclient Prometheus registry is the one Quarkus serves
    void exposesMpfNodeCacheCountersThatGrowWithStateReads() throws Exception {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, new byte[32]);
        AtomicReference<Map<String, Object>> status = new AtomicReference<>(nodeCacheStatus(4, 6, 0, 2_048));
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> "chain-cache";
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "status" -> {
                        Map<String, Object> current = status.get();
                        if (current == null) throw new IllegalStateException("status unavailable");
                        yield current;
                    }
                    case "effectStats" -> Map.of();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> "node-cache-metrics-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        AppChainMetrics metrics = metrics(registry, gateway);
        try {
            metrics.onStart(null);
            assertEquals(4d, cacheCounter(registry, "hits"));
            assertEquals(6d, cacheCounter(registry, "misses"));
            assertEquals(0d, cacheCounter(registry, "evictions"));
            assertEquals(2_048d, registry.get("yano.appchain.mpf.node.cache.bytes")
                    .tag("chain", "chain-cache").gauge().value());
            assertEquals(268_435_456d, registry.get("yano.appchain.mpf.node.cache.max.bytes")
                    .tag("chain", "chain-cache").gauge().value());

            // State reads through the cache raise the counters on the next status snapshot.
            status.set(nodeCacheStatus(40, 9, 3, 8_192));
            Thread.sleep(1_050);
            assertEquals(40d, cacheCounter(registry, "hits"));
            assertEquals(9d, cacheCounter(registry, "misses"));
            assertEquals(3d, cacheCounter(registry, "evictions"));

            String scrape = registry.scrape();
            for (String series : List.of(
                    "yano_appchain_mpf_node_cache_hits_total{chain=\"chain-cache\",} 40.0",
                    "yano_appchain_mpf_node_cache_misses_total{chain=\"chain-cache\",} 9.0",
                    "yano_appchain_mpf_node_cache_evictions_total{chain=\"chain-cache\",} 3.0",
                    "yano_appchain_mpf_node_cache_bytes{chain=\"chain-cache\",} 8192.0",
                    "yano_appchain_mpf_node_cache_max_bytes{chain=\"chain-cache\",} 2.68435456E8")) {
                assertTrue(scrape.contains(series), () -> "missing " + series + " in\n" + scrape);
            }

            // A failed status read keeps the last values: a counter never dips to zero and back.
            status.set(null);
            Thread.sleep(1_050);
            assertEquals(40d, cacheCounter(registry, "hits"));
        } finally {
            metrics.onStop(null);
            registry.close();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void mpfNodeCacheMetersStayLiveAfterGarbageCollection() throws Exception {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, new byte[32]);
        AtomicReference<Map<String, Object>> status = new AtomicReference<>(nodeCacheStatus(4, 6, 0, 2_048));
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> "chain-cache";
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "status" -> status.get();
                    case "effectStats" -> Map.of();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> "node-cache-gc-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        AppChainMetrics metrics = metrics(registry, gateway);
        try {
            metrics.onStart(null);
            assertEquals(4d, cacheCounter(registry, "hits"));

            // Micrometer holds meter state weakly: only the metrics bean's own reference keeps it alive.
            for (int round = 0; round < 5; round++) {
                List<byte[]> garbage = new java.util.ArrayList<>();
                for (int chunk = 0; chunk < 64; chunk++) {
                    garbage.add(new byte[1 << 20]);
                }
                garbage.clear();
                System.gc();
                Thread.sleep(50);
            }

            status.set(nodeCacheStatus(40, 9, 3, 8_192));
            Thread.sleep(1_050);
            assertEquals(40d, cacheCounter(registry, "hits"));
            assertEquals(9d, cacheCounter(registry, "misses"));
            assertEquals(8_192d, registry.get("yano.appchain.mpf.node.cache.bytes")
                    .tag("chain", "chain-cache").gauge().value());
            String scrape = registry.scrape();
            assertTrue(scrape.contains("yano_appchain_mpf_node_cache_hits_total{chain=\"chain-cache\",} 40.0"),
                    scrape);
            assertTrue(scrape.contains("yano_appchain_mpf_node_cache_bytes{chain=\"chain-cache\",} 8192.0"),
                    scrape);
        } finally {
            metrics.onStop(null);
            registry.close();
        }
    }

    @Test
    void noMpfNodeCacheMetersForAJmtChain() {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.CLASSIC_JMT, new byte[32]);
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> "chain-jmt";
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "status" -> Map.of("poolSize", 0);
                    case "effectStats" -> Map.of();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> "jmt-metrics-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway);
        metrics.onStart(null);
        assertTrue(registry.getMeters().stream()
                .noneMatch(meter -> meter.getId().getName().startsWith("yano.appchain.mpf.node.cache")));
        metrics.onStop(null);
    }

    private static Map<String, Object> nodeCacheStatus(long hits, long misses, long evictions, long bytes) {
        Map<String, Object> cache = new LinkedHashMap<>();
        cache.put("enabled", true);
        cache.put("maxBytes", 268_435_456L);
        cache.put("bytes", bytes);
        cache.put("hits", hits);
        cache.put("misses", misses);
        cache.put("evictions", evictions);
        return Map.of("poolSize", 0, "peers", Map.of(), "drops", Map.of(), "stalled", false,
                "stateCommitment", Map.of("profile", "mpf-blake2b256-v1", "mpfNodeCache", cache));
    }

    private static double cacheCounter(MeterRegistry registry, String name) {
        return registry.get("yano.appchain.mpf.node.cache." + name)
                .tag("chain", "chain-cache").functionCounter().count();
    }

    @Test
    void registersEffectGaugesCountersAndBoundedTypeTimers() {
        Map<String, Object> latencyByType = new LinkedHashMap<>();
        latencyByType.put("cardano.payment", Map.of("count", 2L, "totalMillis", 1_250L));
        latencyByType.put("webhook/post:v2", Map.of("count", 4L, "totalMillis", 800L));

        Map<String, Object> effectStats = new LinkedHashMap<>();
        effectStats.put("openOnChain", 7L);
        effectStats.put("queueDepth", 5L);
        effectStats.put("inFlight", 2L);
        effectStats.put("statusCounts", Map.of(
                "PENDING", 3L,
                "RETRY", 1L,
                "SUBMITTED", 2L,
                "EXTERNAL", 1L,
                "PARKED", 4L,
                "QUARANTINED", 6L));
        effectStats.put("resultBacklog", 2L);
        effectStats.put("resultBacklogByType", Map.of(
                "cardano.payment", 2L,
                "webhook/post:v2", 0L));
        effectStats.put("oldestPending", Map.of("ageBlocks", 19L, "ageSeconds", 42.5d));
        effectStats.put("executionTotals", Map.of(
                "confirmed", 11L,
                "failed", 3L,
                "parked", 4L));
        effectStats.put("expiredTotal", 9L);
        effectStats.put("latencyByType", latencyByType);
        effectStats.put("executorOperations", List.of(Map.ofEntries(
                Map.entry("id", "kafka-publish"),
                Map.entry("readiness", "READY"),
                Map.entry("attempts", 8L),
                Map.entry("successes", 7L),
                Map.entry("retryableFailures", 1L),
                Map.entry("terminalFailures", 0L),
                Map.entry("inFlight", 1),
                Map.entry("lastSuccessAge", "LESS_THAN_ONE_MINUTE"),
                Map.entry("lastFailureAge", "LESS_THAN_FIVE_MINUTES"))));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway("chain-a", effectStats));
        metrics.onStart(null);

        assertEquals(7d, gauge(registry, "yano.appchain.effects.open"), 0.0001d);
        assertEquals(5d, gauge(registry, "yano.appchain.effects.queue.depth"), 0.0001d);
        assertEquals(2d, gauge(registry, "yano.appchain.effects.in.flight"), 0.0001d);
        assertEquals(2d, gauge(registry, "yano.appchain.effects.result.backlog"), 0.0001d);
        assertEquals(2d, registry.get("yano.appchain.effects.result.backlog.by.type")
                .tags("chain", "chain-a", "type", "cardano.payment")
                .gauge().value(), 0.0001d);
        assertEquals(19d, gauge(registry,
                "yano.appchain.effects.oldest.pending.age.blocks"), 0.0001d);
        assertEquals(42.5d, gauge(registry,
                "yano.appchain.effects.oldest.pending.age"), 0.0001d);

        assertEquals(3d, registry.get("yano.appchain.effects.runtime.status")
                .tags("chain", "chain-a", "status", "pending").gauge().value(), 0.0001d);
        assertEquals(4d, registry.get("yano.appchain.effects.runtime.status")
                .tags("chain", "chain-a", "status", "parked").gauge().value(), 0.0001d);
        assertEquals(0d, registry.get("yano.appchain.effects.runtime.status")
                .tags("chain", "chain-a", "status", "done").gauge().value(), 0.0001d);
        assertEquals(8, registry.find("yano.appchain.effects.runtime.status")
                .tag("chain", "chain-a").gauges().size());

        assertEquals(11d, registry.get("yano.appchain.effects.execution")
                .tags("chain", "chain-a", "outcome", "confirmed")
                .functionCounter().count(), 0.0001d);
        assertEquals(3d, registry.get("yano.appchain.effects.execution")
                .tags("chain", "chain-a", "outcome", "failed")
                .functionCounter().count(), 0.0001d);
        assertEquals(9d, registry.get("yano.appchain.effects.expired")
                .tag("chain", "chain-a").functionCounter().count(), 0.0001d);

        FunctionTimer paymentLatency = registry.get("yano.appchain.effects.execution.latency")
                .tags("chain", "chain-a", "type", "cardano.payment").functionTimer();
        assertEquals(2d, paymentLatency.count(), 0.0001d);
        assertEquals(1_250d, paymentLatency.totalTime(TimeUnit.MILLISECONDS), 0.0001d);
        FunctionTimer webhookLatency = registry.get("yano.appchain.effects.execution.latency")
                .tags("chain", "chain-a", "type", "webhook/post:v2").functionTimer();
        assertEquals(4d, webhookLatency.count(), 0.0001d);
        assertEquals(800d, webhookLatency.totalTime(TimeUnit.MILLISECONDS), 0.0001d);

        assertEquals(1d, registry.get("yano.appchain.effects.executor.readiness")
                .tags("chain", "chain-a", "executor", "kafka-publish",
                        "slot", "0", "state", "ready").gauge().value(), 0.0001d);
        assertEquals(0d, registry.get("yano.appchain.effects.executor.readiness")
                .tags("chain", "chain-a", "executor", "kafka-publish",
                        "slot", "0", "state", "degraded").gauge().value(), 0.0001d);
        assertEquals(1d, registry.get("yano.appchain.effects.executor.in.flight")
                .tags("chain", "chain-a", "executor", "kafka-publish", "slot", "0")
                .gauge().value(), 0.0001d);
        assertEquals(8d, registry.get("yano.appchain.effects.executor.attempts")
                .tags("chain", "chain-a", "executor", "kafka-publish", "slot", "0")
                .functionCounter().count(), 0.0001d);
        assertEquals(60d, registry.get("yano.appchain.effects.executor.age.bucket")
                .tags("chain", "chain-a", "executor", "kafka-publish",
                        "slot", "0", "event", "success").gauge().value(), 0.0001d);

        // Meter cardinality is fixed at startup. A later stats key is readable
        // data, but it cannot create a new Micrometer series dynamically.
        latencyByType.put("late.dynamic", Map.of("count", 1L, "totalMillis", 5L));
        assertNull(registry.find("yano.appchain.effects.execution.latency")
                .tags("chain", "chain-a", "type", "late.dynamic").functionTimer());
        assertEquals(2, registry.find("yano.appchain.effects.execution.latency")
                .tag("chain", "chain-a").functionTimers().size());
        metrics.onStop(null);
    }

    @Test
    void executorMetersFreezeWhenRuntimeInventoryAppearsAfterStartup() throws Exception {
        AtomicReference<Map<String, Object>> effectStats = new AtomicReference<>(Map.of());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway("chain-late", effectStats::get));
        metrics.onStart(null);

        assertTrue(registry.find("yano.appchain.effects.executor.readiness")
                .tag("chain", "chain-late").gauges().isEmpty());

        effectStats.set(Map.of("executorOperations", List.of(Map.ofEntries(
                Map.entry("id", "kafka-publish"),
                Map.entry("readiness", "READY"),
                Map.entry("attempts", 1L),
                Map.entry("successes", 1L),
                Map.entry("retryableFailures", 0L),
                Map.entry("terminalFailures", 0L),
                Map.entry("inFlight", 0),
                Map.entry("lastSuccessAge", "LESS_THAN_ONE_MINUTE"),
                Map.entry("lastFailureAge", "NEVER")))));
        Thread.sleep(1_050);
        metrics.refreshExecutorMeters();

        assertEquals(4, registry.find("yano.appchain.effects.executor.readiness")
                .tags("chain", "chain-late", "executor", "kafka-publish")
                .gauges().size());

        effectStats.set(Map.of("executorOperations", List.of(
                Map.of("id", "kafka-publish"), Map.of("id", "late-dynamic"))));
        metrics.refreshExecutorMeters();
        assertTrue(registry.find("yano.appchain.effects.executor.readiness")
                .tags("chain", "chain-late", "executor", "late-dynamic")
                .gauges().isEmpty());
        metrics.onStop(null);
    }

    @Test
    void missingEffectRuntimeValuesRemainZeroWithoutCreatingTypeMeters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway("chain-empty", Map.of(
                "openOnChain", 0L,
                "latencyByType", Map.of())));
        metrics.onStart(null);

        assertEquals(0d, registry.get("yano.appchain.effects.open")
                .tag("chain", "chain-empty").gauge().value(), 0.0001d);
        assertEquals(0d, registry.get("yano.appchain.effects.queue.depth")
                .tag("chain", "chain-empty").gauge().value(), 0.0001d);
        assertEquals(0d, registry.get("yano.appchain.effects.runtime.status")
                .tags("chain", "chain-empty", "status", "quarantined")
                .gauge().value(), 0.0001d);
        assertTrue(registry.find("yano.appchain.effects.execution.latency")
                .tag("chain", "chain-empty").functionTimers().isEmpty());
        metrics.onStop(null);
    }

    /** Run-7 diagnosis: engine tasks over one second are counted, with the slowest one's duration. */
    @Test
    void slowEngineTasksComeFromTheSequencerStatus() {
        AppChainGateway gateway = gateway("chain-slow", Map::of, () -> Map.of(
                "sequencer", Map.of("slowTasks", 3L, "slowestTaskMs", 7_400L)));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            AppChainMetrics metrics = metrics(registry, gateway);
            metrics.onStart(null);
            try {
                assertEquals(3d, registry.get("yano.appchain.engine.slow.tasks")
                        .tag("chain", "chain-slow").functionCounter().count());
                assertEquals(7_400d, registry.get("yano.appchain.engine.slowest.task.ms")
                        .tag("chain", "chain-slow").gauge().value(), 0.0001d);
            } finally {
                metrics.onStop(null);
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void anchorWalletFundingMetersComeFromTheAnchorStatus() {
        withMetrics(gateway("chain-funded", Map::of, () -> Map.of(
                "anchor", Map.of("funding", "STALLED", "walletBalanceLovelace", 400_000L,
                        "avgAnchorFeeLovelace", 250_000L, "runwayHours", 0d, "insufficientFundsFailures", 4L))),
                registry -> {
                    assertEquals(400_000d, registry.get("yano.appchain.anchor.wallet.balance.lovelace")
                            .tag("chain", "chain-funded").gauge().value(), 0.0001d);
                    assertEquals(250_000d, registry.get("yano.appchain.anchor.fee.avg.lovelace")
                            .tag("chain", "chain-funded").gauge().value(), 0.0001d);
                    assertEquals(0d, registry.get("yano.appchain.anchor.runway.hours")
                            .tag("chain", "chain-funded").gauge().value(), 0.0001d);
                    assertEquals(2d, registry.get("yano.appchain.anchor.funding.state")
                            .tag("chain", "chain-funded").gauge().value(), 0.0001d);
                    assertEquals(4d, registry.get("yano.appchain.anchor.insufficient.funds")
                            .tag("chain", "chain-funded").functionCounter().count());
                });
        // Not known yet: NaN, never a zero runway that would page an operator.
        withMetrics(gateway("chain-new", Map::of, () -> Map.of("anchor", Map.of("funding", "OK"))),
                registry -> {
                    assertTrue(Double.isNaN(registry.get("yano.appchain.anchor.runway.hours")
                            .tag("chain", "chain-new").gauge().value()));
                    assertTrue(Double.isNaN(registry.get("yano.appchain.anchor.wallet.balance.lovelace")
                            .tag("chain", "chain-new").gauge().value()));
                    assertEquals(0d, registry.get("yano.appchain.anchor.funding.state")
                            .tag("chain", "chain-new").gauge().value(), 0.0001d);
                });
        // A failed status read, or a member without anchor funding: no state rather than 0 (OK).
        withMetrics(gateway("chain-member", Map::of, () -> {
                    throw new IllegalStateException("status unavailable");
                }),
                registry -> assertTrue(Double.isNaN(registry.get("yano.appchain.anchor.funding.state")
                        .tag("chain", "chain-member").gauge().value())));
    }

    @Test
    void anchorInsufficientFundsCounterKeepsTheLastValueOnlyAcrossAFailedRead() throws Exception {
        AtomicReference<Map<String, Object>> status = new AtomicReference<>(Map.of(
                "anchor", Map.of("funding", "STALLED", "insufficientFundsFailures", 5L)));
        withMetrics(gateway("chain-counted", Map::of, status::get), registry -> {
            java.util.function.DoubleSupplier counter = () -> registry.get("yano.appchain.anchor.insufficient.funds")
                    .tag("chain", "chain-counted").functionCounter().count();
            assertEquals(5d, counter.getAsDouble());

            status.set(Map.of()); // a failed or empty status read: the last value stays
            expireSnapshot();
            assertEquals(5d, counter.getAsDouble());
            assertTrue(Double.isNaN(registry.get("yano.appchain.anchor.funding.state")
                    .tag("chain", "chain-counted").gauge().value()));

            // An in-process restart counts from 0 again: exported as is, a counter reset for Prometheus.
            status.set(Map.of("anchor", Map.of("funding", "OK", "insufficientFundsFailures", 0L)));
            expireSnapshot();
            assertEquals(0d, counter.getAsDouble());

            status.set(Map.of("anchor", Map.of("funding", "STALLED", "insufficientFundsFailures", 2L)));
            expireSnapshot();
            assertEquals(2d, counter.getAsDouble());
        });
    }

    /** Waits out the status snapshot's 1 s cache, so the next meter read sees the new status. */
    private static void expireSnapshot() {
        try {
            Thread.sleep(1_100);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void withMetrics(AppChainGateway gateway, java.util.function.Consumer<SimpleMeterRegistry> check) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            AppChainMetrics metrics = metrics(registry, gateway);
            metrics.onStart(null);
            try {
                check.accept(registry);
            } finally {
                metrics.onStop(null);
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void parallelExecutionCountersComeFromTheStatusSnapshot() {
        AppChainGateway gateway = gateway("chain-parallel", Map::of, () -> Map.of(
                "parallelExecution", Map.of("threads", 8, "batchFlushes", 120L, "flushFallbacks", 2L,
                        "workerTasks", 700L, "rejectedTasks", 5L, "admissionPrePasses", 40L,
                        "admissionPrePassFailures", 1L, "admissionReused", 2_500L)));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            AppChainMetrics metrics = metrics(registry, gateway);
            metrics.onStart(null);
            try {
                assertEquals(8d, registry.get("yano.appchain.parallel.threads")
                        .tag("chain", "chain-parallel").gauge().value(), 0.0001d);
                assertEquals(120d, registry.get("yano.appchain.parallel.flush")
                        .tags("chain", "chain-parallel", "outcome", "batch").functionCounter().count());
                assertEquals(2d, registry.get("yano.appchain.parallel.flush")
                        .tags("chain", "chain-parallel", "outcome", "fallback").functionCounter().count());
                assertEquals(700d, registry.get("yano.appchain.parallel.pool.tasks")
                        .tags("chain", "chain-parallel", "outcome", "worker").functionCounter().count());
                assertEquals(5d, registry.get("yano.appchain.parallel.pool.tasks")
                        .tags("chain", "chain-parallel", "outcome", "rejected").functionCounter().count());
                assertEquals(40d, registry.get("yano.appchain.parallel.admission")
                        .tags("chain", "chain-parallel", "outcome", "prepass").functionCounter().count());
                assertEquals(1d, registry.get("yano.appchain.parallel.admission")
                        .tags("chain", "chain-parallel", "outcome", "failure").functionCounter().count());
                assertEquals(2_500d, registry.get("yano.appchain.parallel.admission")
                        .tags("chain", "chain-parallel", "outcome", "reused").functionCounter().count());
            } finally {
                metrics.onStop(null);
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void peerQueueGaugesComeFromTheStatusAndPeersAppearingLaterAreRegistered() throws Exception {
        AtomicReference<Map<String, Object>> status = new AtomicReference<>(Map.of("peerQueues", Map.of(
                "10.0.0.2:13337", Map.of("agentQueue", 812, "priorityLane", 3, "heldBack", 40, "replayQueue", 9_000,
                        "rejectedQueueFull", 7L))));
        AppChainGateway gateway = gateway("chain-peers", Map::of, status::get);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            AppChainMetrics metrics = metrics(registry, gateway);
            metrics.onStart(null);
            try {
                assertEquals(812d, registry.get("yano.appchain.peer.agent.queue")
                        .tags("chain", "chain-peers", "peer", "10.0.0.2:13337").gauge().value(), 0.0001d);
                assertEquals(3d, registry.get("yano.appchain.peer.priority.queue")
                        .tags("chain", "chain-peers", "peer", "10.0.0.2:13337").gauge().value(), 0.0001d);
                assertEquals(40d, registry.get("yano.appchain.peer.held.back")
                        .tags("chain", "chain-peers", "peer", "10.0.0.2:13337").gauge().value(), 0.0001d);

                status.set(Map.of("peerQueues", Map.of(
                        "10.0.0.2:13337", Map.of("agentQueue", 0, "priorityLane", 0, "heldBack", 0),
                        "10.0.0.3:13337", Map.of("agentQueue", 5, "priorityLane", 1, "heldBack", 0))));
                Thread.sleep(1_050); // past the status cache
                metrics.refreshExecutorMeters();
                assertEquals(1d, registry.get("yano.appchain.peer.priority.queue")
                        .tags("chain", "chain-peers", "peer", "10.0.0.3:13337").gauge().value(), 0.0001d);
                assertEquals(0d, registry.get("yano.appchain.peer.agent.queue")
                        .tags("chain", "chain-peers", "peer", "10.0.0.2:13337").gauge().value(), 0.0001d);
            } finally {
                metrics.onStop(null);
            }
        } finally {
            registry.close();
        }
    }
    @Test
    void registersBoundedCompositeGovernanceGaugesFromStatusSnapshot() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainGateway gateway = gateway("chain-governed", Map.of());
        AppChainGateway governed = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> "chain-governed";
                    case "tipHeight" -> 8L;
                    case "status" -> Map.of(
                            "poolSize", 0,
                            "peers", Map.of(),
                            "drops", Map.of(),
                            "stalled", false,
                            "stateMachineStatus", Map.of(
                                    "currentEpoch", 2L,
                                    "proposalStatus", "SCHEDULED",
                                    "approvals", 2,
                                    "readiness", 3,
                                    "locallyReady", true,
                                    "retiredDrains", 1));
                    case "effectStats" -> Map.of();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> gateway.toString();
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        AppChainMetrics metrics = metrics(registry, governed);
        metrics.onStart(null);

        assertEquals(2d, registry.get("yano.appchain.composite.profile.epoch")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        assertEquals(3d, registry.get("yano.appchain.composite.governance.proposal.state")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        assertEquals(2d, registry.get("yano.appchain.composite.governance.approvals")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        assertEquals(3d, registry.get("yano.appchain.composite.governance.readiness")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        assertEquals(1d, registry.get("yano.appchain.composite.governance.local.ready")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        assertEquals(1d, registry.get("yano.appchain.composite.governance.retired.drains")
                .tag("chain", "chain-governed").gauge().value(), 0.0001d);
        metrics.onStop(null);
    }

    @Test
    void cumulativeMetersSurviveTransientFailuresAndRuntimeCounterResets() throws Exception {
        Map<String, Object> initial = Map.of(
                "metricsGeneration", "generation-a",
                "executionTotals", Map.of("confirmed", 11L, "failed", 3L, "parked", 4L),
                "expiredTotal", 9L,
                "latencyByType", Map.of("all", Map.of(
                        "count", 2L, "totalMillis", 1_250L)));
        AtomicReference<Map<String, Object>> stats = new AtomicReference<>(initial);
        AtomicBoolean fail = new AtomicBoolean();
        AppChainGateway gateway = gateway("chain-reset", () -> {
            if (fail.get()) {
                throw new IllegalStateException("temporary stats failure");
            }
            return stats.get();
        });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AppChainMetrics metrics = metrics(registry, gateway);
        metrics.onStart(null);

        var confirmed = registry.get("yano.appchain.effects.execution")
                .tags("chain", "chain-reset", "outcome", "confirmed").functionCounter();
        var expired = registry.get("yano.appchain.effects.expired")
                .tag("chain", "chain-reset").functionCounter();
        var latency = registry.get("yano.appchain.effects.execution.latency")
                .tags("chain", "chain-reset", "type", "all").functionTimer();
        assertEquals(11d, confirmed.count(), 0.0001d);
        assertEquals(9d, expired.count(), 0.0001d);
        assertEquals(2d, latency.count(), 0.0001d);

        fail.set(true);
        Thread.sleep(1_050);
        assertEquals(11d, confirmed.count(), 0.0001d);
        assertEquals(9d, expired.count(), 0.0001d);
        assertEquals(1_250d, latency.totalTime(TimeUnit.MILLISECONDS), 0.0001d);

        // AppChainSubsystem can briefly expose this sparse snapshot while an
        // EffectRuntime is closing. Missing cumulative fields must not be
        // interpreted as a reset to zero.
        fail.set(false);
        stats.set(Map.of("closed", true));
        Thread.sleep(1_050);
        assertEquals(11d, confirmed.count(), 0.0001d);
        assertEquals(9d, expired.count(), 0.0001d);
        assertEquals(2d, latency.count(), 0.0001d);
        stats.set(Map.of(
                "metricsGeneration", "generation-b",
                "executionTotals", Map.of("confirmed", 2L, "failed", 3L, "parked", 4L),
                "expiredTotal", 1L,
                "latencyByType", Map.of("all", Map.of(
                        "count", 1L, "totalMillis", 100L))));
        Thread.sleep(1_050);
        assertEquals(13d, confirmed.count(), 0.0001d);
        assertEquals(10d, expired.count(), 0.0001d);
        assertEquals(3d, latency.count(), 0.0001d);
        assertEquals(1_350d, latency.totalTime(TimeUnit.MILLISECONDS), 0.0001d);
        metrics.onStop(null);
    }

    private static double gauge(SimpleMeterRegistry registry, String name) {
        return registry.get(name).tag("chain", "chain-a").gauge().value();
    }

    private static AppChainMetrics metrics(MeterRegistry registry, AppChainGateway gateway) {
        AppChainMetrics metrics = new AppChainMetrics();
        metrics.registry = registry;
        metrics.appChainGateways = new AppChainGateways() {
            @Override
            public Optional<AppChainGateway> byId(String chainId) {
                return gateway.chainId().equals(chainId) ? Optional.of(gateway) : Optional.empty();
            }

            @Override
            public Collection<AppChainGateway> all() {
                return List.of(gateway);
            }
        };
        metrics.appChainEnabled = true;
        metrics.firstChainId = Optional.empty();
        return metrics;
    }

    private static AppChainGateway gateway(String chainId, Map<String, Object> effectStats) {
        return gateway(chainId, () -> effectStats);
    }

    private static AppChainGateway gateway(String chainId,
                                           Supplier<Map<String, Object>> effectStats) {
        return gateway(chainId, effectStats, () -> Map.of(
                "poolSize", 0, "peers", Map.of(), "drops", Map.of(), "stalled", false));
    }

    private static AppChainGateway gateway(String chainId,
                                           Supplier<Map<String, Object>> effectStats,
                                           Supplier<Map<String, Object>> status) {
        return (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "chainId" -> chainId;
                    case "tipHeight" -> 0L;
                    case "status" -> status.get();
                    case "effectStats" -> effectStats.get();
                    case "subscribeFinalized" -> (AutoCloseable) () -> { };
                    case "toString" -> "TestAppChainGateway[" + chainId + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == byte[].class) return new byte[0];
        if (Optional.class.isAssignableFrom(type)) return Optional.empty();
        if (List.class.isAssignableFrom(type)) return List.of();
        if (Set.class.isAssignableFrom(type)) return Set.of();
        if (Map.class.isAssignableFrom(type)) return Map.of();
        return null;
    }
}
