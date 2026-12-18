package org.yanoproject.x.framework.rest;

import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.AppChainGateways;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfile;
import org.yanoproject.x.framework.config.AppChainPropertyKeys;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * App-chain Micrometer metrics (ADR app-layer/006 E5.1), exposed with the
 * standard Quarkus Prometheus endpoint ({@code /q/metrics}). Registered only
 * when the app chain is enabled; per-chain tag {@code chain}.
 *
 * <pre>
 *   yano_appchain_tip_height{chain}          gauge
 *   yano_appchain_state_commitment_info{chain,profile,backend,...} gauge
 *   yano_appchain_state_version{chain,profile,backend} gauge
 *   yano_appchain_state_root_word{chain,profile,backend,word} gauge (8 x u32)
 *   yano_appchain_state_oldest_provable_height{chain,profile,backend} gauge
 *   yano_appchain_mpf_node_cache_hits_total{chain}      function counter (MPF backend only; node-local,
 *                                                      since the state store opened)
 *   yano_appchain_mpf_node_cache_misses_total{chain}    function counter
 *   yano_appchain_mpf_node_cache_evictions_total{chain} function counter
 *   yano_appchain_mpf_node_cache_bytes{chain}           gauge (estimated heap held by cached nodes)
 *   yano_appchain_mpf_node_cache_max_bytes{chain}       gauge (state.mpf-node-cache.max-bytes; 0 = disabled)
 *   yano_appchain_mpf_node_cache_miss_nanos_total{chain} function counter (store-read time of misses)
 *   yano_appchain_mpf_updates_total{chain}              function counter (ADR-071 M0 cost counters: keys flushed,
 *   yano_appchain_mpf_update_hashes_total{chain}         their Blake2b-256 calls and wall time; trie reads and
 *   yano_appchain_mpf_update_nanos_total{chain}          their wall time; MPF backend only, node-local)
 *   yano_appchain_mpf_state_reads_total{chain}
 *   yano_appchain_mpf_state_read_nanos_total{chain}
 *   yano_appchain_pool_size{chain}           gauge
 *   yano_appchain_peers_connected{chain}     gauge
 *   yano_appchain_engine_slow_tasks_total{chain} function counter (engine tasks over 1 s, each logged at WARN)
 *   yano_appchain_engine_slowest_task_ms{chain} gauge
 *   yano_appchain_peer_agent_queue{chain,peer} gauge (protocol-100 agent ordinary lane; ADR-060)
 *   yano_appchain_peer_priority_queue{chain,peer} gauge (consensus/anchor priority lane; ADR-060 D2)
 *   yano_appchain_peer_held_back{chain,peer} gauge (ordinary messages waiting for agent room, in order)
 *   yano_appchain_stalled{chain}             gauge (0/1 — peer ahead, no progress)
 *   yano_appchain_anchor_lag_blocks{chain}   gauge (tip − newest canonical anchored height)
 *   yano_appchain_anchor_wallet_balance_lovelace{chain} gauge (anchor leader: spendable wallet balance; NaN unknown)
 *   yano_appchain_anchor_fee_avg_lovelace{chain} gauge (average fee of the recent anchor txs; NaN unknown)
 *   yano_appchain_anchor_runway_hours{chain} gauge (balance / fee × interval at the recent cadence; NaN unknown)
 *   yano_appchain_anchor_funding_state{chain} gauge (0 OK, 1 LOW runway under 24 h, 2 STALLED for funds)
 *   yano_appchain_anchor_insufficient_funds_total{chain} function counter (builds that failed for funds)
 *   yano_appchain_sink_lag_blocks{chain,sink} gauge (tip − sink cursor)
 *   yano_appchain_composite_profile_epoch{chain} gauge
 *   yano_appchain_composite_governance_proposal_state{chain} gauge
 *   yano_appchain_composite_governance_local_ready{chain} gauge
 *   yano_appchain_messages_dropped_total{chain,reason} counter (pool_full, pool_soft_limit, stale_seq,
 *                                         stale_purged, own_orphaned, own_dropped_stale, own_expired, ...)
 *   yano_appchain_messages_resequenced_total{chain} function counter (own orphans sequenced again)
 *   yano_appchain_own_pending{chain}         gauge (own accepted messages not yet final)
 *   yano_appchain_parallel_threads{chain}    gauge (execution.parallel.threads in effect; 0 = serial)
 *   yano_appchain_parallel_flush_total{chain,outcome} function counter (batch, fallback; ADR-067 D14)
 *   yano_appchain_parallel_pool_tasks_total{chain,outcome} function counter (worker, rejected; node-wide pool)
 *   yano_appchain_parallel_admission_total{chain,outcome} function counter (prepass, reused, failure; ADR-067 D9.1)
 *   yano_appchain_admission_rejected_total{chain,code} function counter (APPLICATION_REJECTED)
 *   yano_appchain_admission_unavailable_total{chain,code} function counter (CALLBACK_FAILED, STATE_UNAVAILABLE)
 *   yano_appchain_blocks_finalized_total     counter
 *   yano_appchain_messages_finalized_total   counter
 *   yano_appchain_block_interval_seconds     timer (time between finalized blocks)
 *   yano_appchain_effects_open                gauge
 *   yano_appchain_effects_queue_depth         gauge
 *   yano_appchain_effects_runtime_status      gauge (tag: status)
 *   yano_appchain_effects_result_backlog      gauge
 *   yano_appchain_effects_execution_total     function counter (tag: outcome)
 *   yano_appchain_effects_expired_total       function counter
 *   yano_appchain_effects_execution_latency_seconds function timer (tag: type)
 *   yano_appchain_effects_executor_readiness  gauge (tags: executor, slot, state)
 *   yano_appchain_effects_executor_attempts_total function counter
 *   yano_appchain_compact_{received,rebuilt,bodies_missing,bodies_missing_bytes,bodies_arrived_during_wait,
 *       auth_digest_mismatches,need_full_sent,completed_by_full,prepares,sent,format_fallbacks,
 *       egress_compact_bytes,egress_prefilled_bytes,egress_need_full_bytes,need_full_received,
 *       need_full_answered}_total{chain} function counters (ADR-070 D14)
 *   yano_appchain_compact_{rebuild,proposal_to_prepare}_milliseconds_total{chain} function counters (ADR-070 D14)
 *   yano_appchain_compact_rejected_total{chain,reason} function counter (ADR-070 D3, D4)
 *   yano_appchain_compact_early_votes_{buffered,replayed}_total{chain} function counters (ADR-070 D4)
 *   yano_appchain_compact_last_block_{bodies_missing,rebuild_milliseconds}{chain} gauges (ADR-070 D14, per block)
 * </pre>
 *
 * Status-backed gauges read ONE memoized {@code status()} snapshot (~1s TTL)
 * per scrape instead of rebuilding it per gauge (008.1 I1.8).
 */
@ApplicationScoped
public class AppChainMetrics {

    private static final Logger log = Logger.getLogger(AppChainMetrics.class);

    @Inject
    MeterRegistry registry;

    @Inject
    AppChainGateways appChainGateways;

    @ConfigProperty(name = AppChainPropertyKeys.ENABLED, defaultValue = "false")
    boolean appChainEnabled;

    // Multi-chain config (chains[0].chain-id) auto-enables the app chain without
    // the flat enabled flag — the metrics gate must see that too.
    @ConfigProperty(name = "yano.app-chain.chains[0].chain-id")
    java.util.Optional<String> firstChainId;

    private final Map<String, Long> lastBlockAtMillis = new ConcurrentHashMap<>();

    // Micrometer holds gauge/function-counter state WEAKLY — without a strong
    // reference the snapshot is GC'd and every gauge reads NaN (found by the
    // devnet regression run, 008.1 I1.8)
    private final List<StatusSnapshot> snapshots = new CopyOnWriteArrayList<>();
    private final List<EffectStatsSnapshot> effectSnapshots = new CopyOnWriteArrayList<>();
    private final List<StateMetricSnapshot> stateSnapshots = new CopyOnWriteArrayList<>();
    private final List<MpfNodeCacheReading> nodeCacheReadings = new CopyOnWriteArrayList<>();
    /** Strong refs for the state history gauges (ADR-076), as for the node-cache readings. */
    private final List<StateHistoryReading> stateHistoryReadings = new CopyOnWriteArrayList<>();
    private volatile ScheduledExecutorService executorMeterRefresher;

    /** Fixed runtime states: tag cardinality cannot grow with workload data. */
    private static final List<String> EFFECT_STATUSES = List.of(
            "pending", "retry", "submitted", "external",
            "done", "parked", "quarantined", "skipped");
    /** Fixed terminal outcomes exposed by the runtime's monotonic counters. */
    private static final List<String> EFFECT_OUTCOMES = List.of(
            "confirmed", "failed", "parked");
    /** Fixed executor readiness values from ADR-013.1. */
    private static final List<String> EXECUTOR_READINESS = List.of(
            "ready", "degraded", "unavailable", "unknown");

    void onStart(
            @Observes @Priority(Interceptor.Priority.APPLICATION + 100) StartupEvent event) {
        if (!appChainEnabled && firstChainId.isEmpty()) {
            return;
        }
        try {
            for (AppChainGateway gateway : appChainGateways.all()) {
                register(gateway);
            }
            startExecutorMeterRefresh();
        } catch (Exception e) {
            log.warnf("App-chain metrics registration failed: %s", e.toString());
        }
    }

    void onStop(@Observes ShutdownEvent event) {
        ScheduledExecutorService current = executorMeterRefresher;
        executorMeterRefresher = null;
        if (current != null) {
            current.shutdownNow();
        }
    }

    private void startExecutorMeterRefresh() {
        refreshExecutorMetersSafely();
        try {
            executorMeterRefresher = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon(true)
                            .name("appchain-executor-metrics-cache").factory());
            executorMeterRefresher.scheduleWithFixedDelay(
                    this::refreshExecutorMetersSafely, 1, 1, TimeUnit.SECONDS);
        } catch (RuntimeException schedulingFailed) {
            executorMeterRefresher = null;
            log.warn("App-chain executor metrics refresh scheduling failed");
        }
    }

    private void refreshExecutorMetersSafely() {
        try {
            refreshExecutorMeters();
        } catch (RuntimeException registrationFailed) {
            // Public/log diagnostics intentionally exclude plugin-controlled text.
            log.warn("App-chain executor metrics registration failed");
        }
    }

    /**
     * Freeze the first complete non-empty executor inventory for each chain.
     * The app-chain runtime is assembled after {@link StartupEvent} observers
     * begin, so a startup-only read can legitimately be empty. This bounded
     * cache refresh never calls executor/plugin products; it reads only the
     * runtime-owned snapshot exposed by {@link AppChainGateway#effectStats()}.
     */
    void refreshExecutorMeters() {
        for (StatusSnapshot snapshot : snapshots) {
            registerPeerQueueMetrics(snapshot);
        }
        for (EffectStatsSnapshot snapshot : effectSnapshots) {
            List<EffectStatsSnapshot.ExecutorDescriptor> descriptors =
                    snapshot.executorDescriptorsToRegister();
            if (descriptors != null) {
                registerExecutorMetrics(snapshot.chain(), snapshot, descriptors);
                snapshot.markExecutorDescriptorsRegistered();
            }
        }
    }

    private void register(AppChainGateway gateway) {
        String chain = gateway.chainId();
        StatusSnapshot snapshot = new StatusSnapshot(gateway);
        snapshots.add(snapshot); // strong ref — see field comment
        EffectStatsSnapshot effectSnapshot = new EffectStatsSnapshot(chain, gateway);
        effectSnapshots.add(effectSnapshot); // Micrometer also holds these weakly

        stateIdentity(gateway).ifPresent(identity -> {
            registerStateCommitmentMetrics(chain, gateway, identity);
            if (identity.profile().backendFamily() == StateCommitmentProfile.BackendFamily.MPF) {
                MpfNodeCacheReading reading = new MpfNodeCacheReading(snapshot, "mpfNodeCache");
                nodeCacheReadings.add(reading); // strong ref — see field comment
                registerMpfNodeCacheMetrics(chain, reading);
                MpfNodeCacheReading cost = new MpfNodeCacheReading(snapshot, "mpfCost");
                nodeCacheReadings.add(cost); // strong ref — see field comment
                registerMpfCostMetrics(chain, cost);
                StateHistoryReading history = new StateHistoryReading(snapshot);
                stateHistoryReadings.add(history); // strong ref — see field comment
                registerStateHistoryMetrics(chain, history);
            }
        });

        Gauge.builder("yano.appchain.tip.height", gateway, g -> (double) g.tipHeight())
                .tag("chain", chain)
                .description("Height of the last finalized app block")
                .register(registry);
        Gauge.builder("yano.appchain.pool.size", snapshot,
                        s -> s.number("poolSize"))
                .tag("chain", chain)
                .description("Pending (unfinalized) messages in the pool")
                .register(registry);
        Gauge.builder("yano.appchain.peers.connected", snapshot,
                        StatusSnapshot::connectedPeers)
                .tag("chain", chain)
                .description("Connected app-group peers")
                .register(registry);
        Gauge.builder("yano.appchain.stalled", snapshot,
                        s -> Boolean.TRUE.equals(s.get().get("stalled")) ? 1d : 0d)
                .tag("chain", chain)
                .description("1 when a peer is ahead with no local progress")
                .register(registry);
        Gauge.builder("yano.appchain.anchor.lag.blocks", snapshot,
                        s -> s.nested("anchor", "lagBlocks"))
                .tag("chain", chain)
                .description("Finalized blocks not yet covered by a confirmed L1 anchor")
                .register(registry);
        Gauge.builder("yano.appchain.anchor.wallet.balance.lovelace", snapshot,
                        s -> s.nestedOrNaN("anchor", "walletBalanceLovelace"))
                .tag("chain", chain)
                .description("Anchor leader: spendable balance of the anchor wallet at its last read")
                .register(registry);
        Gauge.builder("yano.appchain.anchor.fee.avg.lovelace", snapshot,
                        s -> s.nestedOrNaN("anchor", "avgAnchorFeeLovelace"))
                .tag("chain", chain)
                .description("Anchor leader: average fee of its recent anchor transactions")
                .register(registry);
        Gauge.builder("yano.appchain.anchor.runway.hours", snapshot,
                        s -> s.nestedOrNaN("anchor", "runwayHours"))
                .tag("chain", chain)
                .description("Anchor leader: hours of anchoring the wallet can pay for at the recent fee and cadence")
                .register(registry);
        Gauge.builder("yano.appchain.anchor.funding.state", snapshot, StatusSnapshot::anchorFundingState)
                .tag("chain", chain)
                .description("Anchor wallet funding: 0 OK, 1 LOW (runway under 24 h), 2 STALLED (insufficient funds)")
                .register(registry);
        FunctionCounter.builder("yano.appchain.anchor.insufficient.funds", snapshot,
                        StatusSnapshot::anchorInsufficientFundsTotal)
                .tag("chain", chain)
                .description("Anchor builds that failed because the anchor wallet could not pay")
                .register(registry);
        Gauge.builder("yano.appchain.composite.profile.epoch", snapshot,
                        s -> s.nested("stateMachineStatus", "currentEpoch"))
                .tag("chain", chain)
                .description("Current authenticated composite profile epoch")
                .register(registry);
        Gauge.builder("yano.appchain.composite.governance.proposal.state", snapshot,
                        StatusSnapshot::compositeProposalState)
                .tag("chain", chain)
                .description("Composite proposal state: 0 none, 1 staging, 2 sealed, 3 scheduled")
                .register(registry);
        Gauge.builder("yano.appchain.composite.governance.approvals", snapshot,
                        s -> s.nested("stateMachineStatus", "approvals"))
                .tag("chain", chain)
                .description("Distinct approvals for the active composite profile proposal")
                .register(registry);
        Gauge.builder("yano.appchain.composite.governance.readiness", snapshot,
                        s -> s.nested("stateMachineStatus", "readiness"))
                .tag("chain", chain)
                .description("Distinct readiness attestations for the active composite proposal")
                .register(registry);
        Gauge.builder("yano.appchain.composite.governance.local.ready", snapshot,
                        s -> s.nestedBoolean("stateMachineStatus", "locallyReady"))
                .tag("chain", chain)
                .description("1 when this node has the proposal's exact executable catalog entry")
                .register(registry);
        Gauge.builder("yano.appchain.composite.governance.retired.drains", snapshot,
                        s -> s.nested("stateMachineStatus", "retiredDrains"))
                .tag("chain", chain)
                .description("Retired component generations still reserving effect-result quota")
                .register(registry);
        for (String reason : new String[]{"pool_full", "pool_soft_limit", "stale_seq", "stale_purged",
                "own_orphaned", "own_dropped_stale", "own_expired", "bad_auth", "bad_expiry", "not_member"}) {
            FunctionCounter
                    .builder("yano.appchain.messages.dropped", snapshot,
                            s -> s.drop(reason))
                    .tag("chain", chain)
                    .tag("reason", reason)
                    .description("Messages dropped before sequencing, by reason")
                    .register(registry);
        }
        FunctionCounter.builder("yano.appchain.engine.slow.tasks", snapshot,
                        s -> s.nested("sequencer", "slowTasks"))
                .tag("chain", chain)
                .description("Engine tasks that ran longer than one second (each also logged at WARN)")
                .register(registry);
        Gauge.builder("yano.appchain.engine.slowest.task.ms", snapshot,
                        s -> s.nested("sequencer", "slowestTaskMs"))
                .tag("chain", chain)
                .description("The longest engine task since start, in milliseconds, once one exceeded one second")
                .register(registry);
        FunctionCounter.builder("yano.appchain.messages.resequenced", snapshot,
                        s -> s.nested("ownMessages", "resequenced"))
                .tag("chain", chain)
                .description("Own accepted messages sequenced again after a later own message was finalized first")
                .register(registry);
        Gauge.builder("yano.appchain.own.pending", snapshot, s -> s.nested("ownMessages", "pending"))
                .tag("chain", chain)
                .description("Messages this node accepted that are not final, expired or dropped yet")
                .register(registry);
        registerCompactProposalMetrics(chain, snapshot);
        Gauge.builder("yano.appchain.parallel.threads", snapshot, s -> s.nested("parallelExecution", "threads"))
                .tag("chain", chain)
                .description("Parallel block-execution threads in effect on this node; 0 is serial")
                .register(registry);
        for (String[] flush : new String[][]{{"batch", "batchFlushes"}, {"fallback", "flushFallbacks"}}) {
            FunctionCounter.builder("yano.appchain.parallel.flush", snapshot,
                            s -> s.nested("parallelExecution", flush[1]))
                    .tag("chain", chain)
                    .tag("outcome", flush[0])
                    .description("MPF flushes applied as one parallel batch, or replayed one key at a time after"
                            + " the batch failed")
                    .register(registry);
        }
        for (String[] task : new String[][]{{"worker", "workerTasks"}, {"rejected", "rejectedTasks"}}) {
            FunctionCounter.builder("yano.appchain.parallel.pool.tasks", snapshot,
                            s -> s.nested("parallelExecution", task[1]))
                    .tag("chain", chain)
                    .tag("outcome", task[0])
                    .description("Node-wide parallel pool: helper tasks run by a worker, or rejected because no"
                            + " worker was idle (the calling thread kept that work)")
                    .register(registry);
        }
        for (String[] admission : new String[][]{{"prepass", "admissionPrePasses"},
                {"reused", "admissionReused"}, {"failure", "admissionPrePassFailures"}}) {
            FunctionCounter.builder("yano.appchain.parallel.admission", snapshot,
                            s -> s.nested("parallelExecution", admission[1]))
                    .tag("chain", chain)
                    .tag("outcome", admission[0])
                    .description("Proposals whose candidates went through the parallel admission pre-pass;"
                            + " candidates whose pre-pass verdicts were used as computed; candidates whose pre-pass"
                            + " failed and were judged in order instead")
                    .register(registry);
        }
        registerAdmissionCounter(chain, snapshot, "rejected", "admissionRejections", "APPLICATION_REJECTED");
        registerAdmissionCounter(chain, snapshot, "unavailable", "admissionUnavailable", "CALLBACK_FAILED");
        registerAdmissionCounter(chain, snapshot, "unavailable", "admissionUnavailable", "STATE_UNAVAILABLE");

        registerPeerQueueMetrics(snapshot);

        // Per-sink lag gauges for sinks known at startup (config-defined)
        Object sinks = snapshot.get().get("sinks");
        if (sinks instanceof Map<?, ?> sinkMap) {
            for (Object sinkId : sinkMap.keySet()) {
                String id = String.valueOf(sinkId);
                Gauge.builder("yano.appchain.sink.lag.blocks", snapshot,
                                s -> s.sinkLag(id))
                        .tag("chain", chain)
                        .tag("sink", id)
                        .description("Finalized blocks not yet delivered to the sink")
                        .register(registry);
            }
        }

        registerEffectMetrics(chain, effectSnapshot);

        Counter blocks = Counter.builder("yano.appchain.blocks.finalized")
                .tag("chain", chain)
                .description("Finalized app blocks")
                .register(registry);
        Counter messages = Counter.builder("yano.appchain.messages.finalized")
                .tag("chain", chain)
                .description("Messages finalized into app blocks")
                .register(registry);
        Timer blockInterval = Timer.builder("yano.appchain.block.interval")
                .tag("chain", chain)
                .description("Time between consecutive finalized blocks")
                .register(registry);

        gateway.subscribeFinalized((block, hash) -> {
            blocks.increment();
            messages.increment(block.messages().size());
            long now = System.currentTimeMillis();
            Long previous = lastBlockAtMillis.put(chain, now);
            if (previous != null) {
                blockInterval.record(java.time.Duration.ofMillis(now - previous));
            }
        });
        log.infof("App-chain metrics registered for chain '%s'", chain);
    }

    /** ADR-070 D14: the compact-proposal counters, from {@code status.sequencer.compactProposals}. */
    private void registerCompactProposalMetrics(String chain, StatusSnapshot snapshot) {
        Map<String, String> counters = new java.util.LinkedHashMap<>();
        counters.put("received", "received");
        counters.put("rebuilt", "rebuilt");
        counters.put("bodies.missing", "bodiesMissing");
        counters.put("bodies.missing.bytes", "bodiesMissingBytes");
        counters.put("bodies.arrived.during.wait", "bodiesArrivedDuringWait");
        counters.put("auth.digest.mismatches", "authDigestMismatches");
        counters.put("need.full.sent", "needFullSent");
        counters.put("completed.by.full", "completedByFull");
        counters.put("prepares", "prepares");
        counters.put("sent", "sent");
        counters.put("format.fallbacks", "formatFallbacks");
        counters.put("egress.compact.bytes", "egressCompactBytes");
        counters.put("egress.prefilled.bytes", "egressPrefilledBytes");
        counters.put("egress.need.full.bytes", "egressNeedFullBytes");
        counters.put("need.full.received", "needFullReceived");
        counters.put("need.full.answered", "needFullAnswered");
        counters.put("rebuild.milliseconds", "rebuildMs");
        counters.put("proposal.to.prepare.milliseconds", "proposalToPrepareMs");
        counters.forEach((name, key) -> FunctionCounter.builder("yano.appchain.compact." + name, snapshot,
                        s -> s.compact(key))
                .tag("chain", chain)
                .description("Compact block proposals (ADR-070 D14): " + key)
                .register(registry));
        for (String reason : COMPACT_REJECTION_REASONS) {
            FunctionCounter.builder("yano.appchain.compact.rejected", snapshot,
                            s -> s.compactNested("rejected", reason))
                    .tag("chain", chain)
                    .tag("reason", reason)
                    .description("Compact proposals not voted on, by reason (ADR-070 D3, D4)")
                    .register(registry);
        }
        for (String key : List.of("buffered", "replayed")) {
            FunctionCounter.builder("yano.appchain.compact.early.votes." + key, snapshot,
                            s -> s.compactNested("earlyVotes", key))
                    .tag("chain", chain)
                    .description("Votes and prepared certificates for a block being rebuilt, " + key + " (ADR-070 D4)")
                    .register(registry);
        }
        Gauge.builder("yano.appchain.compact.last.block.bodies.missing", snapshot,
                        s -> s.compactNested("lastBlock", "bodiesMissing"))
                .tag("chain", chain)
                .description("Bodies missing after the pool lookup, for the last compact proposal (ADR-070 D14)")
                .register(registry);
        Gauge.builder("yano.appchain.compact.last.block.rebuild.milliseconds", snapshot,
                        s -> s.compactNested("lastBlock", "rebuildMs"))
                .tag("chain", chain)
                .description("Compact proposal to rebuilt, for the last block (ADR-070 D14)")
                .register(registry);
    }

    /** ADR-070: the rejection reasons the engine reports; any other stays in status only. */
    static final List<String> COMPACT_REJECTION_REASONS = List.of("size", "decode", "profile", "sender", "view",
            "leader", "prev-hash", "context", "justification", "prepared-value", "timestamp", "messages-root",
            "prefilled-id", "fresh-limit", "judged");

    /** Registers only host-defined codes; neither status keys nor plugin prose create tags. */
    /**
     * Per-peer outbound queue gauges (ADR-060, Fable's run-7 request): the protocol-100 agent's ordinary lane, its
     * priority lane and the ordered hold-back. Peers appear in the status once the chain runs, so this registers
     * whatever peers are new at registration and on every refresh; registering a known gauge again is a no-op.
     */
    private void registerPeerQueueMetrics(StatusSnapshot snapshot) {
        String chain = snapshot.gateway.chainId();
        for (String peer : snapshot.queuedPeers()) {
            if (!snapshot.peerGauges.add(peer)) {
                continue;
            }
            Gauge.builder("yano.appchain.peer.agent.queue", snapshot, s -> s.peerQueue(peer, "agentQueue"))
                    .tag("chain", chain).tag("peer", peer)
                    .description("Ordinary-lane messages queued on the peer's protocol-100 agent")
                    .register(registry);
            Gauge.builder("yano.appchain.peer.priority.queue", snapshot, s -> s.peerQueue(peer, "priorityLane"))
                    .tag("chain", chain).tag("peer", peer)
                    .description("Consensus and anchor envelopes queued in the peer's priority lane")
                    .register(registry);
            Gauge.builder("yano.appchain.peer.held.back", snapshot, s -> s.peerQueue(peer, "heldBack"))
                    .tag("chain", chain).tag("peer", peer)
                    .description("Ordinary messages held back, in order, until the peer's agent has room")
                    .register(registry);
        }
    }
    private void registerAdmissionCounter(String chain, StatusSnapshot snapshot,
                                          String outcome, String statusKey, String code) {
        FunctionCounter.builder("yano.appchain.admission." + outcome, snapshot,
                        s -> s.admissionTotal(statusKey, code))
                .tags("chain", chain, "code", code)
                .description("Local application admission " + outcome + " decisions before pool retention")
                .register(registry);
    }

    private void registerStateCommitmentMetrics(
            String chain,
            AppChainGateway gateway,
            StateCommitmentIdentity identity
    ) {
        String profile = identity.profile().id();
        String backend = identity.profile().backendFamily().name().toLowerCase(Locale.ROOT);
        String formatFingerprint = java.util.HexFormat.of().formatHex(
                identity.profile().formatFingerprint());
        String genesisId = java.util.HexFormat.of().formatHex(identity.genesisId());
        StateMetricSnapshot state = new StateMetricSnapshot(gateway);
        stateSnapshots.add(state);

        Gauge.builder("yano.appchain.state.commitment.info", state, ignored -> 1d)
                .tags("chain", chain, "profile", profile, "backend", backend,
                        "format_fingerprint", formatFingerprint,
                        "genesis_id", genesisId)
                .description("Static authenticated-state commitment identity")
                .register(registry);
        Gauge.builder("yano.appchain.state.version", state, StateMetricSnapshot::version)
                .tags("chain", chain, "profile", profile, "backend", backend)
                .description("Finalized authenticated-state version")
                .register(registry);
        Gauge.builder("yano.appchain.state.oldest.provable.height", state,
                        StateMetricSnapshot::oldestProvableHeight)
                .tags("chain", chain, "profile", profile, "backend", backend)
                .description("Oldest finalized version with retained proof material")
                .register(registry);
        // A 256-bit root cannot be represented losslessly by one numeric gauge.
        // Eight bounded unsigned-32-bit limbs preserve it without a changing
        // root label (which would create an unbounded time-series cardinality).
        for (int word = 0; word < 8; word++) {
            int rootWord = word;
            Gauge.builder("yano.appchain.state.root.word", state,
                            snapshot -> snapshot.rootWord(rootWord))
                    .tags("chain", chain, "profile", profile, "backend", backend,
                            "word", Integer.toString(word))
                    .description("Big-endian unsigned 32-bit word of the current state root")
                    .register(registry);
        }
    }

    /**
     * The MPF node cache's counters from {@code status().stateCommitment.mpfNodeCache}, for cache sizing. Node-local
     * values: they count reads on this node since its state store opened.
     */
    private void registerMpfNodeCacheMetrics(String chain, MpfNodeCacheReading cache) {
        FunctionCounter.builder("yano.appchain.mpf.node.cache.hits", cache, c -> c.number("hits"))
                .tag("chain", chain)
                .description("MPF trie node reads answered by the node cache")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.node.cache.misses", cache, c -> c.number("misses"))
                .tag("chain", chain)
                .description("MPF trie node reads that went to the state store")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.node.cache.evictions", cache, c -> c.number("evictions"))
                .tag("chain", chain)
                .description("MPF trie nodes evicted from the node cache to stay within its bound")
                .register(registry);
        Gauge.builder("yano.appchain.mpf.node.cache.bytes", cache, c -> c.number("bytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Estimated heap held by the MPF node cache")
                .register(registry);
        Gauge.builder("yano.appchain.mpf.node.cache.max.bytes", cache, c -> c.number("maxBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("MPF node cache bound (state.mpf-node-cache.max-bytes); 0 when disabled")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.node.cache.miss.nanos", cache, c -> c.number("missNanos"))
                .tag("chain", chain)
                .description("Wall time of the state-store reads that MPF node cache misses made, in nanoseconds")
                .register(registry);
    }

    /**
     * The MPF cost counters from {@code status().stateCommitment.mpfCost} (ADR-071 M0): node-local, since the state
     * store opened.
     */
    private void registerMpfCostMetrics(String chain, MpfNodeCacheReading cost) {
        FunctionCounter.builder("yano.appchain.mpf.updates", cost, c -> c.number("updates"))
                .tag("chain", chain)
                .description("MPF keys put or deleted by state-root computation")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.update.hashes", cost, c -> c.number("updateHashes"))
                .tag("chain", chain)
                .description("Blake2b-256 calls made by state-root computation")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.update.nanos", cost, c -> c.number("flushNanos"))
                .tag("chain", chain)
                .description("Wall time of state-root computation, in nanoseconds")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.state.reads", cost, c -> c.number("stateReads"))
                .tag("chain", chain)
                .description("Block state reads answered by the MPF trie")
                .register(registry);
        FunctionCounter.builder("yano.appchain.mpf.state.read.nanos", cost, c -> c.number("stateReadNanos"))
                .tag("chain", chain)
                .description("Wall time of block state reads answered by the MPF trie, in nanoseconds")
                .register(registry);
    }

    /**
     * The state history archive's capture and queue from {@code status().storage.history} (ADR-076 D6): node-local,
     * since the ledger opened; zeros while the archive is off.
     */
    private void registerStateHistoryMetrics(String chain, StateHistoryReading history) {
        Gauge.builder("yano.appchain.storage.history.queue.bytes", history, h -> h.number("queueBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Bytes of write records queued for the state history archive")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.queue.heights", history, h -> h.number("queueHeights"))
                .tag("chain", chain)
                .description("Heights whose write records are queued for the state history archive")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.capture.suspended", history,
                        h -> h.flag("captureSuspended"))
                .tag("chain", chain)
                .description("1 while write-record capture is suspended (queue full or low free space)")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.gap.heights", history, h -> h.number("gapHeights"))
                .tag("chain", chain)
                .description("Heights from the archive start to the tip held neither in the queue nor in a segment")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.start", history, h -> h.number("start"))
                .tag("chain", chain)
                .description("First height of the state history archive; 0 before it starts")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.captured", history, h -> h.number("captured"))
                .tag("chain", chain)
                .description("Committed heights whose write record was captured")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.skipped", history, h -> h.number("skipped"))
                .tag("chain", chain)
                .description("Committed heights whose write record was not captured; the skip notes in the status give the reasons")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.stage.nanos", history, h -> h.number("stageNanos"))
                .tag("chain", chain)
                .description("Commit-path time spent admitting and encoding write records, in nanoseconds")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.sealed.newest", history, h -> h.number("newestSealedHeight"))
                .tag("chain", chain)
                .description("Newest height held in a present sealed segment; 0 when none")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.seal.lag.heights", history, h -> h.number("sealLagHeights"))
                .tag("chain", chain)
                .description("Heights from the archive start to the tip above the newest sealed height")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.lagging", history, h -> h.flag("lagging"))
                .tag("chain", chain)
                .description("1 while the oldest queued range is past twice a sealing threshold")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.failed", history,
                        h -> "FAILED".equals(h.text("state")) ? 1d : 0d)
                .tag("chain", chain)
                .description("1 while the state history archive is FAILED (start check or seal)")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.seal.last.millis", history, h -> h.number("lastSealMillis"))
                .tag("chain", chain)
                .baseUnit("milliseconds")
                .description("Duration of the last seal")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.seal.last.bytes", history, h -> h.number("lastSealBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Compressed bytes written by the last seal")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.seals", history, h -> h.number("seals"))
                .tag("chain", chain)
                .description("Segments sealed by this runtime generation")
                .register(registry);
        // ADR-076 D7: upload to object stores and local retention.
        Gauge.builder("yano.appchain.storage.history.upload.backlog.objects", history,
                        h -> h.number("uploadBacklogObjects"))
                .tag("chain", chain)
                .description("Segments and snapshots not yet uploaded to a history store, counted once per store")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.upload.backlog.bytes", history,
                        h -> h.number("uploadBacklogBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Bytes not yet uploaded to a history store, counted once per store")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.uploads", history, h -> h.number("uploads"))
                .tag("chain", chain)
                .description("Objects uploaded and verified by this runtime generation")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.uploaded.bytes", history,
                        h -> h.number("uploadedBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Bytes uploaded and verified by this runtime generation")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.upload.failing", history,
                        h -> h.text("uploadFailure").isEmpty() ? 0d : 1d)
                .tag("chain", chain)
                .description("1 while an upload to a history store fails")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.awaiting.verify.segments", history,
                        h -> h.number("awaitingVerifySegments"))
                .tag("chain", chain)
                .description("Local segments every store holds that stay until a newer snapshot is verified")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.awaiting.verify.bytes", history,
                        h -> h.number("awaitingVerifyBytes"))
                .tag("chain", chain)
                .baseUnit("bytes")
                .description("Bytes of local segments that stay until a newer snapshot is verified")
                .register(registry);
        FunctionCounter.builder("yano.appchain.storage.history.deleted.segments", history,
                        h -> h.number("deletedSegments"))
                .tag("chain", chain)
                .description("Local segments deleted by retention once every store held them")
                .register(registry);
        // ADR-076 D11: the body archive (0 on a node without storage.history.archive-bodies).
        Gauge.builder("yano.appchain.storage.history.bodies.cursor", history, h -> h.number("bodyCursor"))
                .tag("chain", chain)
                .description("Highest height whose message bodies were stripped into the state history archive")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.bodies.archived.through", history,
                        h -> h.number("archivedThrough"))
                .tag("chain", chain)
                .description("Highest height whose bodies the archive holds in a checked copy in every store")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.bodies.strip.held", history, h -> h.flag("stripHeld"))
                .tag("chain", chain)
                .description("1 while body stripping is held (see storage.history.stripHeldBy)")
                .register(registry);
        Gauge.builder("yano.appchain.storage.history.bodies.segments.refused", history,
                        h -> h.number("bodySegmentsRefused"))
                .tag("chain", chain)
                .description("Segments whose body part did not match this node's blocks in this run")
                .register(registry);
    }

    private static Optional<StateCommitmentIdentity> stateIdentity(AppChainGateway gateway) {
        try {
            Optional<StateCommitmentIdentity> identity = gateway.stateCommitmentIdentity();
            return identity != null ? identity : Optional.empty();
        } catch (UnsupportedOperationException unavailable) {
            return Optional.empty();
        }
    }

    /**
     * ADR-010 F12 effect observability. Current-state values are gauges;
     * cumulative transition values are function counters/timers. Runtime status
     * and outcome tags come from fixed lists. Effect-type timers are registered
     * only for the bounded keys present in the first stats snapshot, so a later
     * workload value can never create an unbounded meter series.
     */
    private void registerEffectMetrics(String chain, EffectStatsSnapshot snapshot) {
        Gauge.builder("yano.appchain.effects.open", snapshot,
                        s -> s.number("openOnChain"))
                .tag("chain", chain)
                .description("Open on-chain CHAIN effects")
                .register(registry);
        Gauge.builder("yano.appchain.effects.queue.depth", snapshot,
                        s -> s.number("queueDepth"))
                .tag("chain", chain)
                .description("Effects in this node's execution queue")
                .register(registry);
        Gauge.builder("yano.appchain.effects.in.flight", snapshot,
                        s -> s.number("inFlight"))
                .tag("chain", chain)
                .description("Effects currently executing on this node")
                .register(registry);
        for (String status : EFFECT_STATUSES) {
            Gauge.builder("yano.appchain.effects.runtime.status", snapshot,
                            s -> s.nestedNumber("statusCounts", status))
                    .tag("chain", chain)
                    .tag("status", status)
                    .description("Current effects tracked in a runtime state")
                    .register(registry);
        }
        Gauge.builder("yano.appchain.effects.result.backlog", snapshot,
                        s -> s.number("resultBacklog"))
                .tag("chain", chain)
                .description("Locally terminal CHAIN outcomes awaiting on-chain closure")
                .register(registry);
        for (String type : snapshot.backlogTypes()) {
            Gauge.builder("yano.appchain.effects.result.backlog.by.type", snapshot,
                            s -> s.mapNumber("resultBacklogByType", type))
                    .tag("chain", chain)
                    .tag("type", type)
                    .description("Result backlog by configured bounded effect-type bucket")
                    .register(registry);
        }
        Gauge.builder("yano.appchain.effects.oldest.pending.age.blocks", snapshot,
                        s -> s.nestedNumber("oldestPending", "ageBlocks"))
                .tag("chain", chain)
                .baseUnit("blocks")
                .description("Block age of the oldest active execution-queue entry")
                .register(registry);
        Gauge.builder("yano.appchain.effects.oldest.pending.age", snapshot,
                        s -> s.nestedNumber("oldestPending", "ageSeconds"))
                .tag("chain", chain)
                .baseUnit("seconds")
                .description("Wall-clock age in seconds of the oldest active execution-queue entry")
                .register(registry);

        for (String outcome : EFFECT_OUTCOMES) {
            FunctionCounter.builder("yano.appchain.effects.execution", snapshot,
                            s -> s.monotonicNestedNumber("executionTotals", outcome))
                    .tag("chain", chain)
                    .tag("outcome", outcome)
                    .description("Terminal effect executions on this runtime, by outcome")
                    .register(registry);
        }
        FunctionCounter.builder("yano.appchain.effects.expired", snapshot,
                        s -> s.monotonicNumber("expiredTotal"))
                .tag("chain", chain)
                .description("Effects deterministically expired in committed app blocks")
                .register(registry);

        for (String type : snapshot.latencyTypes()) {
            FunctionTimer.builder("yano.appchain.effects.execution.latency", snapshot,
                            s -> (long) s.monotonicLatencyNumber(type, "count"),
                            s -> s.monotonicLatencyNumber(type, "totalMillis"),
                            TimeUnit.MILLISECONDS)
                    .tag("chain", chain)
                    .tag("type", type)
                    .description("Emission-to-local-terminal effect latency by bounded type bucket")
                    .register(registry);
        }

        List<EffectStatsSnapshot.ExecutorDescriptor> descriptors =
                snapshot.executorDescriptorsToRegister();
        if (descriptors != null) {
            registerExecutorMetrics(chain, snapshot, descriptors);
            snapshot.markExecutorDescriptorsRegistered();
        }
    }

    private void registerExecutorMetrics(
            String chain,
            EffectStatsSnapshot snapshot,
            List<EffectStatsSnapshot.ExecutorDescriptor> descriptors
    ) {
        for (EffectStatsSnapshot.ExecutorDescriptor executor : descriptors) {
            for (String readiness : EXECUTOR_READINESS) {
                Gauge.builder("yano.appchain.effects.executor.readiness", snapshot,
                                s -> s.executorReadiness(executor.slot(), readiness))
                        .tag("chain", chain)
                        .tag("executor", executor.id())
                        .tag("slot", executor.slot())
                        .tag("state", readiness)
                        .description("One-hot cached readiness of a lifecycle-owned effect executor")
                        .register(registry);
            }
            Gauge.builder("yano.appchain.effects.executor.in.flight", snapshot,
                            s -> s.executorNumber(executor.slot(), "inFlight"))
                    .tag("chain", chain)
                    .tag("executor", executor.id())
                    .tag("slot", executor.slot())
                    .description("Work currently in flight inside the executor product")
                    .register(registry);
            for (String age : List.of("lastSuccessAge", "lastFailureAge")) {
                Gauge.builder("yano.appchain.effects.executor.age.bucket", snapshot,
                                s -> s.executorAgeBucketSeconds(executor.slot(), age))
                        .tag("chain", chain)
                        .tag("executor", executor.id())
                        .tag("slot", executor.slot())
                        .tag("event", age.equals("lastSuccessAge") ? "success" : "failure")
                        .baseUnit("seconds")
                        .description("Upper bound of the cached normalized executor event-age bucket")
                        .register(registry);
            }
            for (String counter : List.of("attempts", "successes",
                    "retryableFailures", "terminalFailures")) {
                FunctionCounter.builder("yano.appchain.effects.executor." + counter, snapshot,
                                s -> s.monotonicExecutorNumber(executor.slot(), counter))
                        .tag("chain", chain)
                        .tag("executor", executor.id())
                        .tag("slot", executor.slot())
                        .description("Cached lifecycle-owned executor counter")
                        .register(registry);
            }
        }
    }

    /** Bounded profile-tagged state gauges with no dynamic tag cardinality. */
    private static final class StateMetricSnapshot {
        private final AppChainGateway gateway;

        private StateMetricSnapshot(AppChainGateway gateway) {
            this.gateway = gateway;
        }

        double version() {
            try {
                return gateway.tipHeight();
            } catch (RuntimeException unavailable) {
                return 0d;
            }
        }

        double oldestProvableHeight() {
            try {
                return gateway.oldestProvableHeight();
            } catch (RuntimeException unavailable) {
                return 0d;
            }
        }

        double rootWord(int index) {
            try {
                byte[] root = gateway.stateRoot();
                int offset = index * Integer.BYTES;
                if (root == null || root.length != 32 || offset + Integer.BYTES > root.length) {
                    return 0d;
                }
                int word = java.nio.ByteBuffer.wrap(root, offset, Integer.BYTES).getInt();
                return Integer.toUnsignedLong(word);
            } catch (RuntimeException unavailable) {
                return 0d;
            }
        }
    }

    /**
     * The status's {@code stateCommitment.mpfNodeCache} section. A status read without it (a failed read, or a
     * ledger not open yet) keeps the last values, so a counter never dips to zero and back.
     */
    private static final class MpfNodeCacheReading {
        private final StatusSnapshot status;
        private final String section;
        private volatile Map<?, ?> last = Map.of();

        private MpfNodeCacheReading(StatusSnapshot status, String section) {
            this.status = status;
            this.section = section;
        }

        double number(String key) {
            if (status.get().get("stateCommitment") instanceof Map<?, ?> commitment
                    && commitment.get(section) instanceof Map<?, ?> cache) {
                last = cache;
            }
            return last.get(key) instanceof Number n ? n.doubleValue() : 0d;
        }
    }

    /**
     * The status's {@code storage.history} section. A status read without it keeps the last values, so a counter never
     * dips to zero and back.
     */
    private static final class StateHistoryReading {
        private final StatusSnapshot status;
        private volatile Map<?, ?> last = Map.of();

        private StateHistoryReading(StatusSnapshot status) {
            this.status = status;
        }

        double number(String key) {
            return section().get(key) instanceof Number n ? n.doubleValue() : 0d;
        }

        double flag(String key) {
            return Boolean.TRUE.equals(section().get(key)) ? 1d : 0d;
        }

        String text(String key) {
            return section().get(key) instanceof String value ? value : "";
        }

        private Map<?, ?> section() {
            if (status.get().get("storage") instanceof Map<?, ?> storage
                    && storage.get("history") instanceof Map<?, ?> history) {
                last = history;
            }
            return last;
        }
    }

    /** Memoized status() snapshot: one gateway call feeds all gauges per scrape. */
    private static final class StatusSnapshot {
        private static final long TTL_MS = 1_000;
        private final AppChainGateway gateway;
        private volatile Map<String, Object> cached = Map.of();
        private volatile long cachedAt;

        /** Three fixed series retain their last total across missing or failed status reads. */
        private final Map<String, Double> admissionTotals = new ConcurrentHashMap<>();
        /** The chain's last read anchor insufficient-funds total, kept across a failed status read. */
        private volatile double anchorInsufficientFunds;
        /** Peers whose queue gauges are registered (ADR-060). */
        private final java.util.Set<String> peerGauges = ConcurrentHashMap.newKeySet();

        StatusSnapshot(AppChainGateway gateway) {
            this.gateway = gateway;
        }

        /**
         * Synchronized: concurrent scrapes that both find the snapshot expired must not publish their reads out of
         * order, or an older read would replace a newer one and a counter would appear to reset.
         */
        synchronized Map<String, Object> get() {
            long now = System.currentTimeMillis();
            if (now - cachedAt > TTL_MS) {
                try {
                    cached = gateway.status();
                } catch (Exception e) {
                    cached = Map.of();
                }
                cachedAt = now;
            }
            return cached;
        }

        /** Cumulative admission counters never fall to zero on an observability failure. */
        double admissionTotal(String statusKey, String code) {
            double current = nested(statusKey, code);
            return admissionTotals.merge(code, Double.isFinite(current) ? Math.max(0d, current) : 0d,
                    Math::max);
        }

        double number(String key) {
            Object value = get().get(key);
            return value instanceof Number n ? n.doubleValue() : 0d;
        }

        double nested(String outer, String key) {
            Object map = get().get(outer);
            if (map instanceof Map<?, ?> m && m.get(key) instanceof Number n) {
                return n.doubleValue();
            }
            return 0d;
        }

        /** Like {@link #nested}, but NaN when the value is absent, so an unknown value never reads as zero. */
        double nestedOrNaN(String outer, String key) {
            Object map = get().get(outer);
            if (map instanceof Map<?, ?> m && m.get(key) instanceof Number n) {
                return n.doubleValue();
            }
            return Double.NaN;
        }

        /** 0 OK, 1 LOW, 2 STALLED; NaN without a funding state (a failed status read, or a member). */
        double anchorFundingState() {
            Object map = get().get("anchor");
            Object funding = map instanceof Map<?, ?> m ? m.get("funding") : null;
            if (funding == null) return Double.NaN;
            return "STALLED".equals(funding) ? 2d : "LOW".equals(funding) ? 1d : 0d;
        }

        /**
         * The insufficient-funds total as the anchor status reports it; the last value read when the status has
         * none (a failed read). A restarted service reports from 0 again, which Prometheus treats as a counter reset.
         */
        double anchorInsufficientFundsTotal() {
            Object anchor = get().get("anchor");
            if (anchor instanceof Map<?, ?> map && map.get("insufficientFundsFailures") instanceof Number n
                    && Double.isFinite(n.doubleValue())) {
                anchorInsufficientFunds = Math.max(0d, n.doubleValue());
            }
            return anchorInsufficientFunds;
        }

        double nestedBoolean(String outer, String key) {
            Object map = get().get(outer);
            return map instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get(key)) ? 1d : 0d;
        }

        double compositeProposalState() {
            Object map = get().get("stateMachineStatus");
            if (!(map instanceof Map<?, ?> status)) return 0d;
            Object raw = status.get("proposalStatus");
            if (raw == null) return 0d;
            return switch (String.valueOf(raw)) {
                case "STAGING" -> 1d;
                case "SEALED" -> 2d;
                case "SCHEDULED" -> 3d;
                default -> 0d;
            };
        }

        Object compactValue(String key) {
            return get().get("sequencer") instanceof Map<?, ?> sequencer
                    && sequencer.get("compactProposals") instanceof Map<?, ?> compact ? compact.get(key) : null;
        }

        double compact(String key) {
            return compactValue(key) instanceof Number number ? number.doubleValue() : 0d;
        }

        double compactNested(String group, String key) {
            return compactValue(group) instanceof Map<?, ?> values && values.get(key) instanceof Number n
                    ? n.doubleValue() : 0d;
        }

        double drop(String reason) {
            Object drops = get().get("drops");
            if (drops instanceof Map<?, ?> m && m.get(reason) instanceof Number n) {
                return n.doubleValue();
            }
            return 0d;
        }

        double sinkLag(String sinkId) {
            Object sinks = get().get("sinks");
            if (sinks instanceof Map<?, ?> m && m.get(sinkId) instanceof Map<?, ?> sink
                    && sink.get("lagBlocks") instanceof Number n) {
                return n.doubleValue();
            }
            return 0d;
        }

        /** {@code peerQueues[peer][key]} from the status (ADR-060); 0 when absent. */
        double peerQueue(String peer, String key) {
            return get().get("peerQueues") instanceof Map<?, ?> queues && queues.get(peer) instanceof Map<?, ?> link
                    && link.get(key) instanceof Number n ? n.doubleValue() : 0d;
        }

        /** Peer ids in the status's {@code peerQueues}. */
        List<String> queuedPeers() {
            return get().get("peerQueues") instanceof Map<?, ?> queues
                    ? queues.keySet().stream().map(String::valueOf).toList() : List.of();
        }

        double connectedPeers() {
            Object peers = get().get("peers");
            if (peers instanceof Map<?, ?> peerMap) {
                return peerMap.values().stream().filter(Boolean.TRUE::equals).count();
            }
            return 0d;
        }
    }

    /** Memoized effectStats() snapshot: one gateway call feeds every effect meter per scrape. */
    private static final class EffectStatsSnapshot {
        private static final long TTL_MS = 1_000;
        private final String chain;
        private final AppChainGateway gateway;
        private final Map<String, MonotonicReading> monotonicReadings = new ConcurrentHashMap<>();
        private volatile Map<String, Object> cached = Map.of();
        private volatile long cachedAt;
        private boolean executorDescriptorsFrozen;

        EffectStatsSnapshot(String chain, AppChainGateway gateway) {
            this.chain = chain;
            this.gateway = gateway;
        }

        String chain() {
            return chain;
        }

        Map<String, Object> get() {
            long now = System.currentTimeMillis();
            if (now - cachedAt > TTL_MS) {
                try {
                    Map<String, Object> current = gateway.effectStats();
                    if (current != null) {
                        cached = current;
                    }
                } catch (Exception e) {
                    // Preserve the last good cumulative values. Publishing a
                    // transient zero makes Micrometer function counters and
                    // timers decrease, which produces false rate spikes.
                }
                cachedAt = now;
            }
            return cached;
        }

        double number(String key) {
            return nonNegative(get().get(key));
        }

        double monotonicNumber(String key) {
            return monotonic(key, nonNegativeOrNull(get().get(key)), false);
        }

        double nestedNumber(String outer, String key) {
            Object nested = get().get(outer);
            if (!(nested instanceof Map<?, ?> map)) {
                return 0d;
            }
            return nonNegative(valueIgnoreCase(map, key));
        }

        double monotonicNestedNumber(String outer, String key) {
            Object nested = get().get(outer);
            Object raw = nested instanceof Map<?, ?> map ? valueIgnoreCase(map, key) : null;
            return monotonic(outer + "." + key, nonNegativeOrNull(raw), true);
        }

        List<String> latencyTypes() {
            Object value = get().get("latencyByType");
            if (!(value instanceof Map<?, ?> map)) {
                return List.of();
            }
            return map.entrySet().stream()
                    .filter(entry -> entry.getKey() != null && entry.getValue() instanceof Map<?, ?>)
                    .map(entry -> String.valueOf(entry.getKey()))
                    .distinct()
                    .sorted()
                    .toList();
        }

        List<String> backlogTypes() {
            Object value = get().get("resultBacklogByType");
            if (!(value instanceof Map<?, ?> map)) {
                return List.of();
            }
            return map.keySet().stream()
                    .filter(java.util.Objects::nonNull)
                    .map(String::valueOf)
                    .distinct()
                    .sorted()
                    .toList();
        }

        double mapNumber(String outer, String key) {
            Object value = get().get(outer);
            if (!(value instanceof Map<?, ?> map)) {
                return 0d;
            }
            return nonNegative(valueIgnoreCase(map, key));
        }

        double monotonicLatencyNumber(String type, String key) {
            Object value = get().get("latencyByType");
            Object raw = null;
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (type.equals(String.valueOf(entry.getKey()))
                            && entry.getValue() instanceof Map<?, ?> latency) {
                        raw = valueIgnoreCase(latency, key);
                        break;
                    }
                }
            }
            return monotonic("latency." + type + "." + key,
                    nonNegativeOrNull(raw), true);
        }

        record ExecutorDescriptor(String slot, String id) {
        }

        List<ExecutorDescriptor> executorDescriptors() {
            Object value = get().get("executorOperations");
            if (!(value instanceof List<?> list)) {
                return List.of();
            }
            List<ExecutorDescriptor> descriptors = new java.util.ArrayList<>();
            for (int index = 0; index < Math.min(list.size(), 256); index++) {
                Object entry = list.get(index);
                if (!(entry instanceof Map<?, ?> map)) {
                    continue;
                }
                Object rawId = map.get("id");
                String id = rawId != null ? String.valueOf(rawId) : "unknown";
                if (!id.matches("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")) {
                    id = "unknown";
                }
                descriptors.add(new ExecutorDescriptor(Integer.toString(index), id));
            }
            return List.copyOf(descriptors);
        }

        /** Null means already frozen or the runtime inventory is not ready yet. */
        synchronized List<ExecutorDescriptor> executorDescriptorsToRegister() {
            if (executorDescriptorsFrozen) {
                return null;
            }
            List<ExecutorDescriptor> descriptors = executorDescriptors();
            if (descriptors.isEmpty()) {
                return null;
            }
            return descriptors;
        }

        synchronized void markExecutorDescriptorsRegistered() {
            executorDescriptorsFrozen = true;
        }

        double executorNumber(String slot, String key) {
            Map<?, ?> executor = executor(slot);
            return executor != null ? nonNegative(executor.get(key)) : 0d;
        }

        double monotonicExecutorNumber(String slot, String key) {
            Map<?, ?> executor = executor(slot);
            Object raw = executor != null ? executor.get(key) : null;
            return monotonic("executor." + slot + "." + key,
                    nonNegativeOrNull(raw), true);
        }

        double executorReadiness(String slot, String expected) {
            Map<?, ?> executor = executor(slot);
            Object raw = executor != null ? executor.get("readiness") : null;
            return raw != null && expected.equalsIgnoreCase(String.valueOf(raw)) ? 1d : 0d;
        }

        double executorAgeBucketSeconds(String slot, String key) {
            Map<?, ?> executor = executor(slot);
            Object raw = executor != null ? executor.get(key) : null;
            if (raw == null) {
                return 0d;
            }
            return switch (String.valueOf(raw)) {
                case "LESS_THAN_ONE_MINUTE" -> 60d;
                case "LESS_THAN_FIVE_MINUTES" -> 300d;
                case "LESS_THAN_FIFTEEN_MINUTES" -> 900d;
                case "LESS_THAN_ONE_HOUR" -> 3_600d;
                case "LESS_THAN_SIX_HOURS", "SIX_HOURS_OR_MORE" -> 21_600d;
                default -> 0d;
            };
        }

        private Map<?, ?> executor(String slot) {
            Object value = get().get("executorOperations");
            if (!(value instanceof List<?> list)) {
                return null;
            }
            try {
                int index = Integer.parseInt(slot);
                return index >= 0 && index < list.size() && list.get(index) instanceof Map<?, ?> map
                        ? map : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private double monotonic(String key, Double raw, boolean runtimeScoped) {
            String generation = runtimeScoped
                    ? String.valueOf(get().getOrDefault("metricsGeneration", "unknown"))
                    : "consensus";
            MonotonicReading reading = monotonicReadings.computeIfAbsent(
                    key, ignored -> new MonotonicReading());
            // A shutdown race can expose the runtime's intentionally sparse
            // {closed:true} snapshot. Missing cumulative fields are not zero:
            // retain the previous reading so restart cannot double the total.
            return raw != null
                    ? reading.update(raw, generation, runtimeScoped)
                    : reading.current();
        }

        private static Object valueIgnoreCase(Map<?, ?> map, String key) {
            Object direct = map.get(key);
            if (direct != null) {
                return direct;
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null
                        && key.equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                    return entry.getValue();
                }
            }
            return null;
        }

        private static double nonNegative(Object value) {
            Double result = nonNegativeOrNull(value);
            return result != null ? result : 0d;
        }

        private static Double nonNegativeOrNull(Object value) {
            if (!(value instanceof Number number)) {
                return null;
            }
            double result = number.doubleValue();
            return Double.isFinite(result) ? Math.max(0d, result) : null;
        }

        /** Converts resettable runtime totals into process-lifetime monotonic values. */
        private static final class MonotonicReading {
            private boolean initialized;
            private double previousRaw;
            private double offset;
            private String previousGeneration;

            synchronized double update(double raw, String generation, boolean resetOnGeneration) {
                if (!initialized) {
                    initialized = true;
                } else if (resetOnGeneration
                        && !java.util.Objects.equals(generation, previousGeneration)) {
                    offset += previousRaw;
                } else if (raw < previousRaw) {
                    offset += previousRaw;
                }
                previousRaw = raw;
                previousGeneration = generation;
                return offset + raw;
            }

            synchronized double current() {
                return initialized ? offset + previousRaw : 0d;
            }
        }
    }
}
