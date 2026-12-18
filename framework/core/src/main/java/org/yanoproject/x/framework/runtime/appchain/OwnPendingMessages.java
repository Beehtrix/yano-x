package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The messages this node accepted (answered 202 for, or injected itself) and pooled, until they are finalized, expire
 * or are given up (ADR 008.1.1, I1.2b). In memory only: a restart of this node forgets them.
 *
 * <p>A message whose seq falls at or below this node's finalized floor without being finalized is an orphan: no
 * honest proposer can include it any more. The runtime then signs the same topic, body and expiry again under a new
 * seq and records an alias from the old id to the new one.
 *
 * <p>Aliases and dropped-stale tombstones are best effort: per node and in memory, gone on a restart, and bounded
 * (oldest out first once {@code pending capacity x max attempts} is exceeded). They outlive the message's expiry: an
 * old id keeps resolving to the copy that was finalized, and a dropped id keeps answering that it was dropped.
 *
 * <p>Every method holds this object's monitor briefly and never calls out. The runtime may call {@link #track} while
 * it holds its own-sequence lock; it never takes that lock while holding this monitor.
 */
final class OwnPendingMessages {

    /** A tracked message and how many times it was already sequenced again. */
    record Pending(AppMessage message, int resequenced) { }

    /** What this node knows about one id, read in one step. */
    enum State { PENDING, RESEQUENCED, DROPPED_STALE }

    /** @param currentIdHex the id now carrying the message (the asked id unless it was re-sequenced) */
    record Lookup(State state, String currentIdHex) { }

    /** Bound on alias hops a lookup follows, and so on re-sequencings of one message. */
    static final int MAX_ALIAS_HOPS = 16;

    private final int capacity;
    private final int aliasCapacity;
    private final TreeMap<Long, Pending> bySeq = new TreeMap<>();
    private final Map<String, Long> seqById = new HashMap<>();
    private final LinkedHashMap<String, String> aliases = new LinkedHashMap<>();
    private final Set<String> droppedStale = new LinkedHashSet<>();
    /** The highest seq tracked at the previous {@link #reofferable} call: entries at or below it waited a full tick. */
    private long reofferMark = Long.MIN_VALUE;

    /**
     * @param capacity    pending messages tracked at most; a full tracker refuses new local messages (never evicts)
     * @param maxAttempts re-sequencings per message; aliases and tombstones are bounded at
     *                    {@code capacity x max(1, maxAttempts)}
     */
    OwnPendingMessages(int capacity, int maxAttempts) {
        this.capacity = Math.max(1, capacity);
        this.aliasCapacity = (int) Math.min(Integer.MAX_VALUE, (long) this.capacity * Math.max(1, maxAttempts));
    }

    /** True while another message can be tracked; a replacement reuses its predecessor's slot. */
    synchronized boolean hasRoom() {
        return bySeq.size() < capacity;
    }

    /**
     * Track a newly pooled own message. With {@code replaces}, the message carries {@code replaces} again under a
     * new seq: the old entry is dropped and an alias from its id to the new id is kept.
     */
    synchronized void track(AppMessage message, AppMessage replaces) {
        int resequenced = 0;
        if (replaces != null) {
            Pending old = removeLocked(replaces.getMessageIdHex());
            resequenced = (old == null ? 0 : old.resequenced()) + 1;
            aliases.put(replaces.getMessageIdHex(), message.getMessageIdHex());
            trim(aliases.keySet(), aliasCapacity);
        }
        bySeq.put(message.getSenderSeq(), new Pending(message, resequenced));
        seqById.put(message.getMessageIdHex(), message.getSenderSeq());
    }

    /** Forget finalized ids (any sender; ids of other senders are simply absent). */
    synchronized void finalized(List<AppMessage> messages) {
        if (bySeq.isEmpty()) {
            return;
        }
        for (AppMessage message : messages) {
            removeLocked(message.getMessageIdHex());
        }
    }

    /** Up to {@code limit} tracked messages with a seq at or below {@code floor}, lowest seq first. */
    synchronized List<Pending> atOrBelow(long floor, int limit) {
        List<Pending> result = new ArrayList<>();
        for (Pending pending : bySeq.headMap(floor, true).values()) {
            if (result.size() >= limit) {
                break;
            }
            result.add(pending);
        }
        return result;
    }

    /**
     * Up to {@code limit} tracked messages above {@code floor} that were already tracked at the previous call (pending
     * for at least one full tick), lowest seq first; then marks the highest seq tracked now for the next call. The
     * first call returns nothing.
     */
    synchronized List<AppMessage> reofferable(long floor, int limit) {
        List<AppMessage> result = new ArrayList<>();
        if (floor < reofferMark) {
            for (Pending pending : bySeq.subMap(floor, false, reofferMark, true).values()) {
                if (result.size() >= limit) {
                    break;
                }
                result.add(pending.message());
            }
        }
        if (!bySeq.isEmpty()) {
            reofferMark = bySeq.lastKey();
        }
        return result;
    }

    /** Stop tracking an id (finalized, expired or given up). */
    synchronized void forget(String messageIdHex) {
        removeLocked(messageIdHex);
    }

    /** Stop tracking a still-tracked id and remember that it can never be finalized. */
    synchronized void dropStale(AppMessage message) {
        if (removeLocked(message.getMessageIdHex()) == null) {
            return; // drained or settled meanwhile: no tombstone for an id this node no longer holds
        }
        droppedStale.add(message.getMessageIdHex());
        trim(droppedStale, aliasCapacity);
    }

    /** Forget everything pending (admin drain): nothing drained is sequenced again. Aliases stay. */
    synchronized int clearPending() {
        int dropped = bySeq.size();
        bySeq.clear();
        seqById.clear();
        return dropped;
    }

    /**
     * Drop expired pending entries. Aliases and tombstones stay (bounded): the copy an alias names may have been
     * finalized, and expiry must not turn its old id into an unknown one. @return pending entries that expired
     */
    synchronized int sweepExpired(long nowSeconds) {
        int expired = 0;
        for (Iterator<Pending> iterator = bySeq.values().iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next().message();
            if (message.isExpired(nowSeconds)) {
                iterator.remove();
                seqById.remove(message.getMessageIdHex());
                expired++;
            }
        }
        return expired;
    }

    /** The id now carrying {@code messageIdHex}: itself unless it was re-sequenced (alias chain followed). */
    synchronized String currentId(String messageIdHex) {
        String current = messageIdHex;
        for (int hop = 0; hop < MAX_ALIAS_HOPS; hop++) {
            String next = aliases.get(current);
            if (next == null) {
                break;
            }
            current = next;
        }
        return current;
    }

    /**
     * Alias, tombstone and pending state of one id in one step, so a concurrent re-sequencing cannot make a known id
     * look unknown. Null when this tracker knows nothing about it.
     */
    synchronized Lookup lookup(String messageIdHex) {
        String current = currentId(messageIdHex);
        if (droppedStale.contains(current)) {
            return new Lookup(State.DROPPED_STALE, current);
        }
        if (!current.equals(messageIdHex)) {
            return new Lookup(State.RESEQUENCED, current);
        }
        return seqById.containsKey(messageIdHex) ? new Lookup(State.PENDING, messageIdHex) : null;
    }

    synchronized boolean isPending(String messageIdHex) {
        return seqById.containsKey(messageIdHex);
    }

    synchronized boolean isDroppedStale(String messageIdHex) {
        return droppedStale.contains(messageIdHex);
    }

    synchronized int pendingCount() {
        return bySeq.size();
    }

    synchronized int aliasCount() {
        return aliases.size();
    }

    synchronized int droppedStaleCount() {
        return droppedStale.size();
    }

    private Pending removeLocked(String messageIdHex) {
        Long seq = seqById.remove(messageIdHex);
        return seq == null ? null : bySeq.remove(seq);
    }

    private static void trim(Collection<String> insertionOrdered, int bound) {
        while (insertionOrdered.size() > bound) {
            Iterator<String> oldest = insertionOrdered.iterator();
            oldest.next();
            oldest.remove();
        }
    }
}
