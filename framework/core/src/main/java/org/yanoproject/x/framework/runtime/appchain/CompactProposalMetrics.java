package org.yanoproject.x.framework.runtime.appchain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * ADR-070 D14: node-local counters of compact proposals, read by engine status and metrics from any thread. Every
 * reason is a fixed label, so the key set stays bounded. Cumulative counters, plus the values of the last block this
 * node rebuilt or proposed ({@code lastBlock}), so a per-block series can be sampled.
 *
 * <ul>
 *   <li>Member: {@code received}; {@code rebuilt} (completed from its own sources); {@code bodiesMissing} and
 *       {@code bodiesMissingBytes} after the first lookup; {@code bodiesArrivedDuringWait};
 *       {@code rebuildMs} (compact proposal to rebuilt); {@code authDigestMismatches}; {@code needFullSent};
 *       {@code completedByFull} (a full proposal completed the rebuild: the fallback); {@code rejected{reason}};
 *       {@code proposalToPrepareMs}; {@code earlyVotes.buffered} and {@code earlyVotes.replayed}.</li>
 *   <li>Leader: {@code sent}; {@code formatFallbacks} (compact not smaller than the block, sent full);
 *       {@code egressCompactBytes}, {@code egressPrefilledBytes} and {@code egressNeedFullBytes}, per send (the
 *       transport multiplies by the links); {@code needFullReceived} and {@code needFullAnswered}.</li>
 * </ul>
 */
final class CompactProposalMetrics {
    private long received;
    private long rebuilt;
    private long bodiesMissing;
    private long bodiesMissingBytes;
    private long bodiesArrivedDuringWait;
    private long rebuildNanos;
    private long authDigestMismatches;
    private long needFullSent;
    private long completedByFull;
    private final TreeMap<String, Long> rejected = new TreeMap<>();
    private long prepares;
    private long proposalToPrepareNanos;
    private long earlyVotesBuffered;
    private long earlyVotesReplayed;
    private long sent;
    private long formatFallbacks;
    private long egressCompactBytes;
    private long egressPrefilledBytes;
    private long egressNeedFullBytes;
    private long needFullReceived;
    private long needFullAnswered;
    private Map<String, Object> lastBlock = Map.of();

    synchronized void received() {
        received++;
    }

    /** The first lookup over every source found all but {@code missing} bodies ({@code bytes} by the sizes). */
    synchronized void firstLookup(long height, long view, int messages, int missing, long bytes) {
        bodiesMissing += missing;
        bodiesMissingBytes += bytes;
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("height", height);
        block.put("view", view);
        block.put("messages", messages);
        block.put("bodiesMissing", missing);
        block.put("bodiesMissingBytes", bytes);
        lastBlock = block;
    }

    synchronized void rebuilt(long height, int arrivedDuringWait, long nanos) {
        rebuilt++;
        bodiesArrivedDuringWait += arrivedDuringWait;
        rebuildNanos += nanos;
        lastBlockPut(height, "rebuildMs", TimeUnit.NANOSECONDS.toMillis(nanos));
        lastBlockPut(height, "arrivedDuringWait", arrivedDuringWait);
    }

    synchronized void authDigestMismatch() {
        authDigestMismatches++;
    }

    synchronized void needFullSent(long height) {
        needFullSent++;
        lastBlockPut(height, "needFullSent", true);
    }

    synchronized void completedByFull(long height) {
        completedByFull++;
        lastBlockPut(height, "completedByFull", true);
    }

    synchronized void rejected(String reason) {
        rejected.merge(reason, 1L, Long::sum);
    }

    synchronized void prepared(long height, long nanos) {
        prepares++;
        proposalToPrepareNanos += nanos;
        lastBlockPut(height, "proposalToPrepareMs", TimeUnit.NANOSECONDS.toMillis(nanos));
    }

    synchronized void earlyVoteBuffered() {
        earlyVotesBuffered++;
    }

    synchronized void earlyVotesReplayed(int count) {
        earlyVotesReplayed += count;
    }

    synchronized void sent(long height, long view, int messages, long compactBytes, long prefilledBytes,
                           long fullBytes) {
        sent++;
        egressCompactBytes += compactBytes;
        egressPrefilledBytes += prefilledBytes;
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("height", height);
        block.put("view", view);
        block.put("messages", messages);
        block.put("compactBytes", compactBytes);
        block.put("prefilledBytes", prefilledBytes);
        block.put("fullBytes", fullBytes);
        lastBlock = block;
    }

    synchronized void formatFallback() {
        formatFallbacks++;
    }

    synchronized void needFullReceived() {
        needFullReceived++;
    }

    synchronized void needFullAnswered(long height, long bytes) {
        needFullAnswered++;
        egressNeedFullBytes += bytes;
        lastBlockPut(height, "needFullAnsweredBytes", bytes);
    }

    private void lastBlockPut(long height, String key, Object value) {
        if (Long.valueOf(height).equals(lastBlock.get("height"))) {
            Map<String, Object> block = new LinkedHashMap<>(lastBlock);
            block.put(key, value);
            lastBlock = block;
        }
    }

    synchronized Map<String, Object> snapshot(String format) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("format", format);
        status.put("received", received);
        status.put("rebuilt", rebuilt);
        status.put("bodiesMissing", bodiesMissing);
        status.put("bodiesMissingBytes", bodiesMissingBytes);
        status.put("bodiesArrivedDuringWait", bodiesArrivedDuringWait);
        status.put("rebuildMs", TimeUnit.NANOSECONDS.toMillis(rebuildNanos));
        status.put("authDigestMismatches", authDigestMismatches);
        status.put("needFullSent", needFullSent);
        status.put("completedByFull", completedByFull);
        status.put("rejected", new TreeMap<>(rejected));
        status.put("prepares", prepares);
        status.put("proposalToPrepareMs", TimeUnit.NANOSECONDS.toMillis(proposalToPrepareNanos));
        status.put("earlyVotes", Map.of("buffered", earlyVotesBuffered, "replayed", earlyVotesReplayed));
        status.put("sent", sent);
        status.put("formatFallbacks", formatFallbacks);
        status.put("egressCompactBytes", egressCompactBytes);
        status.put("egressPrefilledBytes", egressPrefilledBytes);
        status.put("egressNeedFullBytes", egressNeedFullBytes);
        status.put("needFullReceived", needFullReceived);
        status.put("needFullAnswered", needFullAnswered);
        status.put("lastBlock", lastBlock);
        return status;
    }

    synchronized long counter(String key) {
        Object value = snapshot("").get(key);
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
