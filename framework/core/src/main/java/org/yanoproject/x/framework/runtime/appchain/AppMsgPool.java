package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTick;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Pending verified app messages awaiting sequencing (FIFO by arrival).
 * Dedup against the pool itself is by message id; dedup against finalized
 * history is the caller's job (ledger message index). TTL expiry is swept
 * on drain and on a periodic tick.
 */
final class AppMsgPool {
    private final LinkedHashMap<String, AppMessage> pending = new LinkedHashMap<>();
    /** When each pending message entered this pool, on {@link #tickClock} (removed with the message). */
    private final Map<String, Long> arrivedAt = new HashMap<>();
    private final int maxSize;
    private final int maxTicks;
    private final LongSupplier tickClock;
    private final Map<String, TickEntry> ticksBySender = new LinkedHashMap<>();
    private record TickEntry(long anchor, String messageId, long retainedUntil) { }

    /**
     * Outcome of {@link #add} — callers surface FULL (backpressure) vs DUPLICATE; STALE from
     * {@link #addAboveFloor}, or for an observation tick at or below its sender's committed tick floor.
     */
    enum AddResult { ADDED, FULL, DUPLICATE, STALE }

    /**
     * Highest committed observation-tick seq per sender (lowercase hex), raised by {@link #removeFinalized}. Ticks
     * keep their own replay domain; every tick insert ({@link #add} and {@link #addAboveFloor}, local heartbeats
     * included) refuses a tick a block already passed, even when a caller's floor, read before the commit, is
     * stale. Guarded by this pool's monitor; never read from the ledger here (I1.2c).
     */
    private final LinkedHashMap<String, Long> tickFloors = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > FLOOR_CACHE_LIMIT;
        }
    };

    /** Bound of the per-sender floor cache; a sender it no longer holds is read from the ledger again. */
    static final int FLOOR_CACHE_LIMIT = 65_536;

    /**
     * Ordinary-domain finalized floor per sender (ADR 008.1 I1.2), cached so admission does not read the ledger
     * metadata under the inbound sender stripe (ADR 008.1.1, I1.2c). Least recently used first out. Guarded by this
     * pool's monitor, like the pool itself, so a floor check and its insert are one step and a commit's purge
     * cannot interleave with them.
     */
    private final LinkedHashMap<ByteBuffer, Long> floors = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ByteBuffer, Long> eldest) {
            return size() > FLOOR_CACHE_LIMIT;
        }
    };

    AppMsgPool(int maxSize) {
        this(maxSize, 0);
    }

    AppMsgPool(int maxSize, int maxTicks) {
        this(maxSize, maxTicks, System::nanoTime);
    }

    AppMsgPool(int maxSize, int maxTicks, LongSupplier tickClock) {
        if (maxTicks < 0 || (maxTicks > 0 && maxSize < 4)) {
            throw new IllegalArgumentException("A tick-capable message pool requires at least four entries");
        }
        this.maxSize = Math.max(1, maxSize);
        this.maxTicks = Math.min(maxTicks, Math.max(0, this.maxSize / 4));
        this.tickClock = tickClock;
    }

    synchronized AddResult add(AppMessage message) {
        return add(message, maxSize);
    }

    /**
     * Add unless the pool already holds {@code limit} messages (capped at the capacity). Local submissions pass a
     * soft limit below the capacity, so relayed copies keep headroom (ADR 008.1.1, I1.2b).
     */
    synchronized AddResult add(AppMessage message, int limit) {
        if (ObservationTopics.TICK.equals(message.getTopic())) return addTick(message);
        if (pending.containsKey(message.getMessageIdHex())) {
            return AddResult.DUPLICATE;
        }
        if (pending.size() >= Math.min(limit, maxSize)) {
            return AddResult.FULL;
        }
        pending.put(message.getMessageIdHex(), message);
        arrivedAt.put(message.getMessageIdHex(), tickClock.getAsLong());
        return AddResult.ADDED;
    }

    private AddResult addTick(AppMessage message) {
        sweepExpired();
        final ObservationTick tick;
        try {
            tick = ObservationTick.decode(message.getBody());
        } catch (IllegalArgumentException malformed) {
            return AddResult.FULL;
        }
        String sender = HexUtil.encodeHexString(message.getSender());
        Long committed = tickFloors.get(sender);
        if (committed != null && message.getSenderSeq() <= committed) {
            return AddResult.STALE; // a block already carried this sender's tick at this seq or later
        }
        TickEntry previous = ticksBySender.get(sender);
        // Only the latest hint per member is useful. Retain the dedup watermark
        // briefly after finalization too; changing the envelope seq is no escape.
        if (previous != null && tick.anchorValue() <= previous.anchor()) return AddResult.DUPLICATE;
        if (maxTicks == 0 || (previous == null && ticksBySender.size() >= maxTicks)) return AddResult.FULL;
        if (pending.size() >= maxSize && (previous == null || !pending.containsKey(previous.messageId()))) {
            return AddResult.FULL;
        }
        // A newer hint that replaces a still-pooled one inherits its arrival: the work it stands for has waited
        // since the first hint, and a stream of replacements must not keep it looking young to a round timer.
        Long inherited = previous != null && pending.containsKey(previous.messageId())
                ? arrivedAt.get(previous.messageId()) : null;
        if (previous != null) removePending(previous.messageId());
        pending.put(message.getMessageIdHex(), message);
        arrivedAt.put(message.getMessageIdHex(), inherited != null ? inherited : tickClock.getAsLong());
        ticksBySender.put(sender, new TickEntry(tick.anchorValue(), message.getMessageIdHex(),
                tickClock.getAsLong() + 60_000_000_000L));
        return AddResult.ADDED;
    }

    int capacity() {
        return maxSize;
    }

    /** The cached ordinary-domain floor of {@code sender}, if this pool holds one. */
    synchronized OptionalLong cachedFloor(byte[] sender) {
        Long floor = floors.get(ByteBuffer.wrap(sender));
        return floor == null ? OptionalLong.empty() : OptionalLong.of(floor);
    }

    /** Remember a floor read from the ledger; a cached floor never goes down. */
    synchronized void rememberFloor(byte[] sender, long floor) {
        floors.merge(ByteBuffer.wrap(sender.clone()), floor, Math::max);
    }

    /**
     * Add an inbound copy unless its seq is at or below its sender's floor: {@code knownFloor} (read before) or the
     * cached ordinary-domain floor, whichever is higher. Check and insert are one step under this monitor, which
     * {@link #commitFloors} also takes, so a stale copy cannot slip in just after a commit's purge.
     */
    synchronized AddResult addAboveFloor(AppMessage message, long knownFloor) {
        long seq = message.getSenderSeq();
        if (seq > 0) {
            long floor = knownFloor;
            if (AppLedgerStore.ordinarySeqDomain(message.getTopic())) {
                Long cached = floors.get(ByteBuffer.wrap(message.getSender()));
                if (cached != null) {
                    floor = Math.max(floor, cached);
                }
            }
            if (seq <= floor) {
                return AddResult.STALE;
            }
        }
        return add(message);
    }

    /**
     * After a block commits: raise each sender's cached floor to the block's own highest seq for that sender, then
     * remove the pooled messages at or below those floors (ADR 008.1.1, I1.2b). No ledger read: the block's highest
     * seq never exceeds the new durable floor, so the purge only removes messages no honest proposer can include.
     *
     * @param blockMaxBySender the block's highest ordinary-domain seq per sender, keyed by
     *                         {@code ByteBuffer.wrap(sender)}
     * @return the removed messages, oldest first
     */
    synchronized List<AppMessage> commitFloors(Map<ByteBuffer, Long> blockMaxBySender) {
        Map<ByteBuffer, Long> raised = new HashMap<>();
        blockMaxBySender.forEach((sender, max) -> {
            // Only a cached floor is raised: on a miss the next admission reads the durable floor, which a block
            // with lower seqs (catch-up of an older block) must not undercut in the cache.
            Long cached = floors.computeIfPresent(sender, (key, floor) -> Math.max(floor, max));
            raised.put(sender, cached != null ? cached : max);
        });
        return removeAtOrBelowFloors(raised);
    }

    /** Forget every cached floor (a ledger was opened or restored). */
    synchronized void clearFloors() {
        floors.clear();
        tickFloors.clear();
    }

    synchronized boolean contains(String messageIdHex) {
        return pending.containsKey(messageIdHex);
    }

    /** ADR-070 D5: the pending message with this id, or null. A read: nothing is removed. */
    synchronized AppMessage get(String messageIdHex) {
        return pending.get(messageIdHex);
    }

    /**
     * Per-message serialized-envelope overhead beyond the body (message-id 32B,
     * sender 32B, auth proof 64B, chain-id, topic, seqs, CBOR framing). Used to
     * ESTIMATE the serialized block size so selection tracks the wire size, not
     * just summed bodies. The engine still serializes-and-trims for the exact
     * guarantee (block-bytes fix).
     */
    static final int ENVELOPE_OVERHEAD_BYTES = 220;

    /**
     * Oldest-first snapshot of up to {@code maxMessages} messages whose estimated
     * serialized size (body + envelope overhead) stays within {@code maxBytes},
     * skipping expired ones and, without removing them, those {@code selectable}
     * rejects (so a message that is not yet includable cannot block the queue).
     */
    synchronized List<AppMessage> drainCandidates(int maxMessages, long maxBytes,
                                                  Predicate<AppMessage> selectable) {
        sweepExpired();
        List<AppMessage> selected = new ArrayList<>();
        long bytes = 0;
        for (AppMessage message : pending.values()) {
            if (selected.size() >= maxMessages) {
                break;
            }
            if (!selectable.test(message)) {
                continue;
            }
            long cost = message.getSize() + ENVELOPE_OVERHEAD_BYTES;
            if (bytes + cost > maxBytes && !selected.isEmpty()) {
                break;
            }
            selected.add(message);
            bytes += cost;
        }
        return selected;
    }

    /** Remove these messages by id. @return how many were pooled and are now removed */
    synchronized int remove(List<AppMessage> messages) {
        int removed = 0;
        for (AppMessage message : messages) {
            if (removePending(message.getMessageIdHex())) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Remove a committed block's messages, and for each sender whose observation tick the block carries, that
     * sender's still-pooled tick at or below the committed seq. Ticks have their own replay domain and are not
     * purged by {@link #commitFloors}; an older tick left behind would otherwise hand its arrival time to the
     * next tick that replaces it.
     */
    synchronized void removeFinalized(List<AppMessage> blockMessages) {
        Map<String, Long> committedTicks = new HashMap<>();
        for (AppMessage message : blockMessages) {
            removePending(message.getMessageIdHex());
            if (ObservationTopics.TICK.equals(message.getTopic()) && message.getSender() != null) {
                committedTicks.merge(HexUtil.encodeHexString(message.getSender()), message.getSenderSeq(),
                        Math::max);
            }
        }
        committedTicks.forEach((sender, floor) -> {
            tickFloors.merge(sender, floor, Math::max);
            TickEntry entry = ticksBySender.get(sender);
            AppMessage pooled = entry != null ? pending.get(entry.messageId()) : null;
            if (pooled != null && pooled.getSenderSeq() <= floor) {
                removePending(entry.messageId());
            }
        });
    }

    /**
     * Remove every message whose sender-seq is at or below its sender's finalized floor (called after a block
     * commits, holding this monitor). Such a message can never be finalized: the proposer drops it and enforcing
     * followers reject it (ADR 008.1 I1.2), so keeping it only takes room from live messages (ADR 008.1.1, I1.2b).
     * Ticks keep their own replay domain and dedup watermark and are left to the proposer.
     *
     * @param floorsBySender the ordinary-domain finalized floor of each sender whose floor the block raised, keyed
     *                       by {@code ByteBuffer.wrap(sender)}
     * @return the removed messages, oldest first
     */
    private List<AppMessage> removeAtOrBelowFloors(Map<ByteBuffer, Long> floorsBySender) {
        if (floorsBySender.isEmpty() || pending.isEmpty()) {
            return List.of();
        }
        List<AppMessage> removed = new ArrayList<>();
        for (var iterator = pending.values().iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next();
            if (message.getSenderSeq() <= 0 || !AppLedgerStore.ordinarySeqDomain(message.getTopic())) {
                continue;
            }
            Long floor = floorsBySender.get(ByteBuffer.wrap(message.getSender()));
            if (floor != null && message.getSenderSeq() <= floor) {
                iterator.remove();
                arrivedAt.remove(message.getMessageIdHex());
                removed.add(message);
            }
        }
        return removed;
    }

    synchronized void sweepExpired() {
        long now = System.currentTimeMillis() / 1000;
        pending.values().removeIf(m -> {
            if (!m.isExpired(now)) {
                return false;
            }
            arrivedAt.remove(m.getMessageIdHex());
            return true;
        });
        long monotonicNow = tickClock.getAsLong();
        ticksBySender.values().removeIf(tick -> {
            if (monotonicNow - tick.retainedUntil() < 0) return false;
            removePending(tick.messageId());
            return true;
        });
    }

    /** Drop everything pending (admin drain, ADR 006 E5.4). @return dropped count */
    synchronized int clear() {
        int dropped = pending.size();
        pending.clear();
        arrivedAt.clear();
        ticksBySender.clear();
        return dropped;
    }

    synchronized int size() {
        return pending.size();
    }

    /**
     * How long the longest-pooled of {@code messages} has been in this pool, in milliseconds; -1 when none of them
     * is pooled. A follower's round timer uses it so a message that only just arrived never counts against a leader.
     */
    synchronized long oldestAgeMillis(List<AppMessage> messages) {
        long now = tickClock.getAsLong();
        long oldest = -1;
        for (AppMessage message : messages) {
            Long arrived = arrivedAt.get(message.getMessageIdHex());
            if (arrived != null) {
                oldest = Math.max(oldest, (now - arrived) / 1_000_000L);
            }
        }
        return oldest;
    }

    private boolean removePending(String messageIdHex) {
        arrivedAt.remove(messageIdHex);
        return pending.remove(messageIdHex) != null;
    }
}
