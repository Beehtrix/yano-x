package org.yanoproject.x.assetpayments.ledger;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Node-local diagnostics of the {@code asset-payments} ledger (ADR-059 D15a), exposed through
 * {@code operationalStatus()} and never read by any transition. Every count is of what this node executed: a block
 * height that runs again (a round that did not finalize, then the finalized one) replaces its counts instead of adding
 * to them, and a restart starts from zero.
 *
 * <p>Counters are keyed {@code <area>.<what>[.<reason>]}, for example {@code deposits.uncredited.DEPOSITS_PAUSED},
 * {@code payouts.mismatch.RECIPIENT} or {@code dropped.deposit}; reasons are the contracts' enum names, so the key set
 * is bounded. {@code paidLatencyMs} is the reservation-to-{@code PAID} time of each confirmed claim, from the claim
 * leaf's {@code reservedAtMs} to the confirming block's timestamp (both block times). The per-vault backlog and the
 * domain status are read from state after each executed block.
 *
 * <p><b>Executor attempts</b> (ADR-067 D13, P1). Under the parallel executor the runtime may discard an attempt at a
 * block (one that aborts and is applied again serially, or the parallel attempt of {@code shadow} mode). Such an
 * attempt's counts, latencies, end state and log events are buffered ({@link #beginAttempt}) and published only when
 * the runtime keeps it; a serial attempt that begins meanwhile discards the buffer. Every attempt with the executor off
 * records directly, as before.</p>
 */
final class LedgerDiagnostics {
    private final TreeMap<String, Long> totals = new TreeMap<>();
    private final TreeMap<String, Long> pending = new TreeMap<>();
    private final long[] latencyTotals = new long[3];
    private final long[] latencyPending = new long[3];
    private long pendingHeight = -1;
    private boolean sealed;
    private Map<String, Object> vaults = Map.of();
    private String domainStatus = "UNKNOWN";
    /** The executor attempt being recorded, until the runtime keeps it; null while an attempt records directly. */
    private Attempt recording;
    /**
     * ADR-067 D13 (P1): the current application is a verification-only replay, whose diagnostic updates are discarded:
     * nothing of it (no count, no event, no context) is kept.
     */
    private boolean suppressed;
    /** Log events run so far (published), for tests. */
    private long eventsRun;

    /** One executor attempt's diagnostics, held back until the runtime keeps the attempt. */
    private static final class Attempt {
        final long height;
        /** The executor attempt number. */
        final long id;
        final TreeMap<String, Long> counts = new TreeMap<>();
        final long[] latency = new long[3];
        final List<Runnable> events = new ArrayList<>();
        Map<String, Object> vaults;
        String domain;

        Attempt(long height, long id) {
            this.height = height;
            this.id = id;
        }
    }

    /**
     * Starts (or continues) the counts of one block height; a height that already completed runs anew. An executor
     * attempt still unkept is discarded: the runtime applies a block serially only after it discarded one.
     */
    synchronized void begin(long height) {
        recording = null;
        suppressed = false;
        beginHeight(height);
    }

    /**
     * ADR-067 D13 (P1): starts, or continues, recording executor attempt {@code attempt} at {@code height}; its
     * diagnostics are published when the runtime keeps it, through the action this registers with {@code whenKept}.
     */
    synchronized void beginAttempt(long height, long attempt, Consumer<Runnable> whenKept) {
        suppressed = false;
        if (recording != null && recording.id == attempt) {
            return; // the same attempt: its effect-result callbacks, then apply
        }
        Attempt started = new Attempt(height, attempt);
        recording = started;
        whenKept.accept(() -> publish(started));
    }

    /**
     * ADR-067 D13 (P1): the runtime's verification-only replay of a block begins (or continues): every diagnostic
     * update is discarded until the next application begins. Nothing of the replay is held.
     */
    synchronized void beginSuppressed() {
        recording = null;
        suppressed = true;
    }

    /** The runtime kept {@code kept}: its diagnostics count as the attempt's height running, and its events run. */
    private synchronized void publish(Attempt kept) {
        if (recording != kept) {
            return; // superseded: never kept after another attempt began
        }
        recording = null;
        beginHeight(kept.height);
        kept.counts.forEach((key, value) -> pending.merge(key, value, LedgerDiagnostics::saturatedAdd));
        latencyPending[0] += kept.latency[0];
        latencyPending[1] = saturatedAdd(latencyPending[1], kept.latency[1]);
        latencyPending[2] = Math.max(latencyPending[2], kept.latency[2]);
        if (kept.vaults != null) {
            end(kept.vaults, kept.domain);
        }
        eventsRun += kept.events.size();
        kept.events.forEach(Runnable::run);
    }

    /** A node-local log event of the current attempt: run now, or with the attempt's publication. */
    void event(Runnable event) {
        synchronized (this) {
            if (suppressed) {
                return;
            }
            if (recording != null) {
                recording.events.add(event);
                return;
            }
            eventsRun++;
        }
        event.run();
    }

    /** How many log events ran (were published) so far. */
    synchronized long eventsRun() {
        return eventsRun;
    }

    private void beginHeight(long height) {
        if (height > pendingHeight) {
            fold();
        } else if (sealed || height < pendingHeight) {
            pending.clear();
            java.util.Arrays.fill(latencyPending, 0);
        }
        pendingHeight = height;
        sealed = false;
    }

    /** The block finished; its backlog and domain status as of its end. */
    synchronized void end(Map<String, Object> vaultBacklog, String domain) {
        if (suppressed) {
            return;
        }
        if (recording != null) {
            recording.vaults = Map.copyOf(vaultBacklog);
            recording.domain = domain;
            return;
        }
        sealed = true;
        vaults = Map.copyOf(vaultBacklog);
        domainStatus = domain;
    }

    synchronized void count(String key) {
        if (suppressed) {
            return;
        }
        (recording != null ? recording.counts : pending).merge(key, 1L, Long::sum);
    }

    synchronized void paidAfter(long latencyMs) {
        if (suppressed) {
            return;
        }
        long latency = Math.max(0, latencyMs);
        long[] into = recording != null ? recording.latency : latencyPending;
        into[0]++;
        into[1] = saturatedAdd(into[1], latency);
        into[2] = Math.max(into[2], latency);
    }

    synchronized Map<String, Object> snapshot() {
        TreeMap<String, Long> counters = new TreeMap<>(totals);
        pending.forEach((key, value) -> counters.merge(key, value, LedgerDiagnostics::saturatedAdd));
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("scope", "node-local; counts of executed blocks since start, a re-executed height replaces its own");
        status.put("height", pendingHeight);
        status.put("counters", Map.copyOf(counters));
        status.put("paidLatencyMs", Map.of(
                "count", latencyTotals[0] + latencyPending[0],
                "sum", saturatedAdd(latencyTotals[1], latencyPending[1]),
                "max", Math.max(latencyTotals[2], latencyPending[2])));
        status.put("domainStatus", domainStatus);
        status.put("vaults", vaults);
        return status;
    }

    /** {@code reserved} and {@code reservedLovelace} as strings, so u128 values survive JSON. */
    static Map<String, Object> backlog(String ticker, BigInteger reserved, BigInteger reservedLovelace,
                                       BigInteger available, long queuedClaims) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ticker", ticker);
        entry.put("reserved", reserved.toString());
        entry.put("reservedLovelace", reservedLovelace.toString());
        entry.put("available", available.toString());
        entry.put("queuedClaims", queuedClaims);
        return entry;
    }

    private void fold() {
        pending.forEach((key, value) -> totals.merge(key, value, LedgerDiagnostics::saturatedAdd));
        pending.clear();
        latencyTotals[0] += latencyPending[0];
        latencyTotals[1] = saturatedAdd(latencyTotals[1], latencyPending[1]);
        latencyTotals[2] = Math.max(latencyTotals[2], latencyPending[2]);
        java.util.Arrays.fill(latencyPending, 0);
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }
}
