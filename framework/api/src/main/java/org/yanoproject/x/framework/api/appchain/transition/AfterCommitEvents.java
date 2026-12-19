package org.yanoproject.x.framework.api.appchain.transition;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * ADR-066 D8, framework item 7: the after-commit event queue of one composite component.
 *
 * <p>A component whose own {@code apply} records an L1-driven step (a deposit, a payout confirmation, a forced
 * request) may expose the step as an <em>after-commit event</em>. It does so only in component mode, and only for an
 * event that a binding of the composite's active profile subscribes to: the composite passes those event ids to
 * {@code apply} for each block as a {@link Subscription} in the routed execution context. A standalone machine never
 * receives one and therefore never writes the queue. The step writes its event to the queue in its own namespace, in
 * the same block write set as the step; the event-binding workflow drains the queue later, so a binding can never undo
 * the step that produced its event.
 *
 * <p><b>Layout.</b> The queue is dense. The header {@code ~after/head} ({@link Header}) holds {@code head},
 * {@code tail} and {@code count} (always {@code tail - head}), the overflow counter and the last dropped event id.
 * Entry {@code i} (a position, {@code head <= i < tail}) is stored at slot {@code ~after/slot/} followed by the
 * two-byte big-endian {@code i mod 4096}. Each {@link Entry} carries a monotonic event id, separate from its slot:
 * the id of a new event is {@code tail + overflow}, the number of events offered before it, so dropped events consume
 * ids too and ids never repeat. An entry also carries its authenticated origin (the sender, height and block index of
 * the message whose step produced it, kept as provenance apart from any execution context) and the workflow
 * generation it was enqueued under, whose bindings drain it even after a profile change.
 *
 * <p><b>Overflow.</b> The step's commit never depends on the queue: when {@value #CAPACITY} entries are queued, or the
 * event cannot be encoded, the event is not queued, the header's overflow counter advances and its last dropped id
 * records the event's id. Nothing is thrown.
 *
 * <p>Keys starting with {@code ~after/} are reserved to this queue in a component's namespace; a kernel plan may never
 * write them. Every value here is canonical {@link TransitionScalars} CBOR, decoded strictly: a malformed queue is an
 * infrastructure failure, never a business outcome.
 */
public final class AfterCommitEvents {
    /** Entries the queue holds at most; the slot of position {@code i} is {@code i mod CAPACITY}. */
    public static final int CAPACITY = 4096;
    /** Reserved key prefix of the queue within a component namespace. */
    public static final String PREFIX = "~after/";
    private static final byte[] HEADER_KEY = (PREFIX + "head").getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SLOT_PREFIX = (PREFIX + "slot/").getBytes(StandardCharsets.US_ASCII);
    /** The largest event payload an entry carries, leaving room for the entry's own fields. */
    public static final int MAX_EVENT_PAYLOAD_BYTES = TransitionEvent.MAX_PAYLOAD_BYTES - 1024;

    private AfterCommitEvents() { }

    /**
     * The active profile's subscriptions for one component and block: the after-commit event ids some binding
     * subscribes to, and the generation (the {@code fromHeight}) of the workflow that holds those bindings.
     *
     * @param eventIds subscribed event ids; never empty (a component without subscriptions receives none)
     * @param workflowGeneration the subscribing workflow generation, at least 1
     */
    public record Subscription(Set<String> eventIds, long workflowGeneration) {
        public Subscription {
            eventIds = Collections.unmodifiableSet(new TreeSet<>(Objects.requireNonNull(eventIds, "eventIds")));
            if (eventIds.isEmpty() || workflowGeneration < 1) {
                throw new IllegalArgumentException("after-commit subscription needs event ids and a generation");
            }
        }

        public boolean subscribes(String eventId) {
            return eventIds.contains(eventId);
        }
    }

    /**
     * The authenticated origin of a queued event: the sender, block height and original block index of the message
     * whose step produced it. It is provenance only; every execution-time check uses the draining block.
     */
    public record Origin(byte[] sender, long height, int index) {
        public Origin {
            sender = Objects.requireNonNull(sender, "sender").clone();
            if (sender.length == 0 || sender.length > 64 || height < 1 || index < 0) {
                throw new IllegalArgumentException("invalid after-commit origin");
            }
        }

        @Override public byte[] sender() { return sender.clone(); }
    }

    /** The queue header; {@code lastDroppedId} is {@code -1} until an event is dropped. */
    public record Header(long head, long tail, long count, long overflow, long lastDroppedId) {
        public static final Header EMPTY = new Header(0, 0, 0, 0, -1);

        public Header {
            if (head < 0 || tail < head || count != tail - head || count > CAPACITY || overflow < 0
                    || lastDroppedId < -1 || (overflow == 0) != (lastDroppedId == -1)) {
                throw new IllegalStateException("malformed after-commit queue header");
            }
        }

        /** The id the next offered event receives. */
        public long nextEventId() { return Math.addExact(tail, overflow); }

        byte[] encode() {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("head", head);
            fields.put("tail", tail);
            fields.put("count", count);
            fields.put("overflow", overflow);
            fields.put("lastDroppedId", lastDroppedId);
            return TransitionScalars.encode(fields);
        }

        static Header decode(byte[] encoded) {
            try {
                Map<String, Object> fields = TransitionScalars.decode(encoded);
                if (fields.size() != 5) throw new IllegalArgumentException("header fields");
                return new Header((Long) fields.get("head"), (Long) fields.get("tail"), (Long) fields.get("count"),
                        (Long) fields.get("overflow"), (Long) fields.get("lastDroppedId"));
            } catch (RuntimeException malformed) {
                throw new IllegalStateException("malformed after-commit queue header", malformed);
            }
        }
    }

    /**
     * One queued event.
     *
     * @param eventId monotonic id within the component's queue
     * @param event the event id ({@code TransitionEvent#eventId()})
     * @param payload the event's canonical {@link TransitionScalars} payload
     * @param origin the producing message's authenticated origin
     * @param workflowGeneration the workflow generation whose bindings drain this entry
     */
    public record Entry(long eventId, String event, byte[] payload, Origin origin, long workflowGeneration) {
        public Entry {
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(origin, "origin");
            payload = Objects.requireNonNull(payload, "payload").clone();
            if (eventId < 0 || workflowGeneration < 1 || payload.length > MAX_EVENT_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("invalid after-commit entry");
            }
            new TransitionEvent(event, payload);
        }

        @Override public byte[] payload() { return payload.clone(); }

        public TransitionEvent transitionEvent() { return new TransitionEvent(event, payload); }

        byte[] encode() {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("eventId", eventId);
            fields.put("event", event);
            fields.put("payload", payload);
            fields.put("sender", origin.sender());
            fields.put("height", origin.height());
            fields.put("index", (long) origin.index());
            fields.put("generation", workflowGeneration);
            return TransitionScalars.encode(fields);
        }

        static Entry decode(byte[] encoded) {
            try {
                Map<String, Object> fields = TransitionScalars.decode(encoded);
                if (fields.size() != 7) throw new IllegalArgumentException("entry fields");
                return new Entry((Long) fields.get("eventId"), (String) fields.get("event"),
                        (byte[]) fields.get("payload"), new Origin((byte[]) fields.get("sender"),
                        (Long) fields.get("height"), Math.toIntExact((Long) fields.get("index"))),
                        (Long) fields.get("generation"));
            } catch (RuntimeException malformed) {
                throw new IllegalStateException("malformed after-commit queue entry", malformed);
            }
        }
    }

    /** Minimal namespace-local store the queue is kept in; a component adapts its own writer. */
    public interface Store {
        Optional<byte[]> get(byte[] key);

        void put(byte[] key, byte[] value);

        void delete(byte[] key);

        static Store of(AppStateWriter writer) {
            Objects.requireNonNull(writer, "writer");
            return new Store() {
                @Override public Optional<byte[]> get(byte[] key) { return writer.get(key); }
                @Override public void put(byte[] key, byte[] value) { writer.put(key, value); }
                @Override public void delete(byte[] key) { writer.delete(key); }
            };
        }
    }

    /** The header key, {@code ~after/head}. */
    public static byte[] headerKey() { return HEADER_KEY.clone(); }

    /** The slot key of queue position {@code position}: {@code ~after/slot/} then {@code u16(position mod 4096)}. */
    public static byte[] slotKey(long position) {
        if (position < 0) throw new IllegalArgumentException("negative queue position");
        return ByteBuffer.allocate(SLOT_PREFIX.length + 2).put(SLOT_PREFIX)
                .putShort((short) (position % CAPACITY)).array();
    }

    /** Whether a component-local key is reserved to the queue. */
    public static boolean reserved(byte[] key) {
        byte[] prefix = PREFIX.getBytes(StandardCharsets.US_ASCII);
        if (key == null || key.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) if (key[index] != prefix[index]) return false;
        return true;
    }

    /** The stored header, or {@link Header#EMPTY}. */
    public static Header header(Store store) {
        return store.get(HEADER_KEY).map(Header::decode).orElse(Header.EMPTY);
    }

    /**
     * Offers one event for a subscription: queues it when it is subscribed, or records it as dropped when the queue
     * is full or the entry cannot be built. Never throws for the event's own content.
     *
     * @return the queued entry, or empty when the event is not subscribed or was dropped
     */
    public static Optional<Entry> offer(Store store, Subscription subscription, String eventId, byte[] payload,
                                        Origin origin) {
        Objects.requireNonNull(store, "store");
        if (subscription == null || eventId == null || !subscription.subscribes(eventId)) return Optional.empty();
        Header header = header(store);
        long id = header.nextEventId();
        Entry entry = null;
        if (header.count() < CAPACITY && payload != null && origin != null) {
            try {
                entry = new Entry(id, eventId, payload, origin, subscription.workflowGeneration());
                byte[] encoded = entry.encode();
                store.put(slotKey(header.tail()), encoded);
            } catch (IllegalArgumentException unencodable) {
                entry = null;
            }
        }
        if (entry == null) {
            store.put(HEADER_KEY, new Header(header.head(), header.tail(), header.count(),
                    Math.addExact(header.overflow(), 1), id).encode());
            return Optional.empty();
        }
        store.put(HEADER_KEY, new Header(header.head(), header.tail() + 1, header.count() + 1, header.overflow(),
                header.lastDroppedId()).encode());
        return Optional.of(entry);
    }

    /** The entry at the head of the queue, or empty when the queue is empty. */
    public static Optional<Entry> peek(Store store) {
        Header header = header(store);
        if (header.count() == 0) return Optional.empty();
        byte[] encoded = store.get(slotKey(header.head())).orElseThrow(() ->
                new IllegalStateException("after-commit queue slot is missing"));
        return Optional.of(Entry.decode(encoded));
    }

    /** Removes the head entry, which must be {@code expected}; the header keeps its overflow record. */
    public static void remove(Store store, Entry expected) {
        Header header = header(store);
        Entry head = peek(store).orElseThrow(() -> new IllegalStateException("after-commit queue is empty"));
        if (head.eventId() != expected.eventId()) {
            throw new IllegalStateException("after-commit queue head moved");
        }
        store.delete(slotKey(header.head()));
        store.put(HEADER_KEY, new Header(header.head() + 1, header.tail(), header.count() - 1, header.overflow(),
                header.lastDroppedId()).encode());
    }
}
