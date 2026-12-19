package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.HashFunction;
import com.bloxbean.cardano.vds.core.hash.Blake2b256;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Node-local cost counters of the MPF state backend (ADR-071 M0, D13): what one trie update costs in hashes and time,
 * and what a state read costs. They change no root and no stored byte; they count work the backend already does.
 *
 * <ul>
 *   <li>{@code flushes}, {@code updates}: candidate flushes and the keys they applied (puts and deletes).</li>
 *   <li>{@code updateHashes}: Blake2b-256 calls a flush made, key hashing included; divided by {@code updates} it is
 *       the per-update hash count of ADR-071 §9.</li>
 *   <li>{@code flushNanos}: wall time of those flushes (the state-root computation), serial or batch.</li>
 *   <li>{@code stateReads}, {@code stateReadNanos}: candidate reads that went to the trie (a value not written or read
 *       ahead in the block), on the applying thread or through a parallel executor's frozen reader, and their wall
 *       time.</li>
 * </ul>
 * <p>Store read latency and the cache hit rate are the node cache's ({@link MpfNodeCache.Stats}).</p>
 */
public final class MpfCostCounters {
    private final LongAdder flushes = new LongAdder();
    private final LongAdder updates = new LongAdder();
    private final LongAdder updateHashes = new LongAdder();
    private final LongAdder flushNanos = new LongAdder();
    private final LongAdder stateReads = new LongAdder();
    private final LongAdder stateReadNanos = new LongAdder();

    /** One candidate's hash function: Blake2b-256, counted into {@code counter}. */
    static HashFunction counting(LongAdder counter) {
        return input -> {
            counter.increment();
            return Blake2b256.digest(input);
        };
    }

    void flushed(int keys, long hashes, long nanos) {
        flushes.increment();
        updates.add(keys);
        updateHashes.add(hashes);
        flushNanos.add(nanos);
    }

    void stateRead(long nanos) {
        stateReads.increment();
        stateReadNanos.add(nanos);
    }

    public Snapshot snapshot() {
        return new Snapshot(flushes.sum(), updates.sum(), updateHashes.sum(), flushNanos.sum(), stateReads.sum(),
                stateReadNanos.sum());
    }

    /** Totals since the store opened. */
    public record Snapshot(long flushes, long updates, long updateHashes, long flushNanos, long stateReads,
                           long stateReadNanos) {
        /** The counts between {@code earlier} and this snapshot. */
        public Snapshot minus(Snapshot earlier) {
            return new Snapshot(flushes - earlier.flushes, updates - earlier.updates,
                    updateHashes - earlier.updateHashes, flushNanos - earlier.flushNanos,
                    stateReads - earlier.stateReads, stateReadNanos - earlier.stateReadNanos);
        }

        public double hashesPerUpdate() {
            return updates == 0 ? 0 : (double) updateHashes / updates;
        }

        public double nanosPerUpdate() {
            return updates == 0 ? 0 : (double) flushNanos / updates;
        }

        public double nanosPerStateRead() {
            return stateReads == 0 ? 0 : (double) stateReadNanos / stateReads;
        }

        Map<String, Object> toStatus() {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("flushes", flushes);
            status.put("updates", updates);
            status.put("updateHashes", updateHashes);
            status.put("flushNanos", flushNanos);
            status.put("stateReads", stateReads);
            status.put("stateReadNanos", stateReadNanos);
            status.put("hashesPerUpdate", Math.round(hashesPerUpdate() * 100) / 100.0);
            status.put("nanosPerUpdate", Math.round(nanosPerUpdate()));
            status.put("nanosPerStateRead", Math.round(nanosPerStateRead()));
            return status;
        }
    }
}
