package org.yanoproject.x.framework.api.appchain.replay;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * ADR-071 D6: a bounded replay window for application replay ids, kept in the calling component's own state.
 *
 * <p>A machine or composite component whose replay guard is a per-statement record calls this library inside its own
 * block work, with keys under its own namespace {@code ns}. There is no reserved prefix, genesis declaration or
 * framework sweep. Each window has an id and an {@link ExpiryDomain}: {@code TIME_MS} compares expiries with the
 * block timestamp, {@code HEIGHT} with the block height. The replay id is the 32-byte digest of the complete signed
 * statement, and that digest covers the field the expiry is read from. Each window also has a {@code maxSpan}: a
 * statement whose expiry is more than {@code maxSpan} after {@code now} is refused ({@link Admission#TOO_FAR}), so
 * every marker the window holds expires within {@code maxSpan} of the block that inserted it.
 *
 * <p>Keys:
 * <ul>
 *   <li>marker {@code ns ‖ rw/<windowId>/m/<id32>} → {@code cbor[expiry]};</li>
 *   <li>bucket {@code ns ‖ rw/<windowId>/b/<u64be seq>} → {@code cbor[maxExpiry, [id32 …]]}, one per block that
 *       inserted at least one id, numbered densely;</li>
 *   <li>meta {@code ns ‖ rw/<windowId>/meta} → {@code cbor[headSeq, headOffset, tailSeq]}.</li>
 * </ul>
 *
 * <p>Use one {@link BlockWork} per window per block: {@link #open(Store, long)} at the start of the component's block
 * work, {@link BlockWork#insert(byte[], long)} for every statement (including those of derived commands), and
 * {@link BlockWork#close()} once at the end. Call {@code insert} only once the statement's other checks have passed and
 * its staged writes are final: an admitted id is recorded at once, so a statement refused after its insert would still
 * consume its id. Closing writes the block's ids sorted by their bytes, so the bucket does not depend on insertion
 * order. Closing sweeps expired buckets from the head, deleting markers only while
 * {@code bucket.maxExpiry < now}, at most {@code max(64, 2 × ids inserted in this block)} markers per block, with a
 * resumable offset inside a bucket; it then writes this block's bucket and the meta once.
 *
 * <p>A window whose writes travel in a transition plan (the authenticated map's direct-authorization window) instead
 * opens and closes one {@code BlockWork} per committing command, so its writes commit only with that command. Such a
 * plan-carried window closes per committing command; the budget is per close; idle blocks do not sweep; residue is
 * bounded by ADR-071 I7. Every close sweeps at least twice what it inserted, and state changes only at those closes.
 *
 * <p>Replay safety (ADR-071 I5) rests only on two rules: an insert refuses {@code expiry < now}, and a marker is
 * deleted only when its bucket's {@code maxExpiry < now}. Every later block has {@code now} at least as large, so
 * once a marker is gone the statement's own expiry refuses it. {@code maxSpan} and the sweep budget bound state size
 * only: live markers are the ids inserted within one {@code maxSpan} plus a swept-behind backlog that each block's
 * budget drains, at most about two spans of ids after the insert rate drops.
 *
 * <p>Every decision reads only the arguments and committed state; nothing here reads a clock (ADR-071 I6).
 */
public final class ReplayWindow {
    /** Bytes in a replay id: the digest of the complete signed statement. */
    public static final int ID_BYTES = 32;
    /** The smallest per-block sweep budget, in markers. */
    public static final int MIN_SWEEP_BUDGET = 64;

    private static final Pattern WINDOW_ID = Pattern.compile("[a-z0-9._-]{1,64}");
    private static final byte[] MARKER = ascii("m/");
    private static final byte[] BUCKET = ascii("b/");
    private static final byte[] META = ascii("meta");
    private static final int MAX_META_BYTES = 64;

    /** What an expiry is compared with. */
    public enum ExpiryDomain {
        /** Expiries are milliseconds, compared with the block timestamp. */
        TIME_MS,
        /** Expiries are block heights, compared with the block height. */
        HEIGHT;

        /** {@code now} for a block: its timestamp in {@code TIME_MS}, its height in {@code HEIGHT}. */
        public long now(long blockTimestampMs, long blockHeight) {
            return this == TIME_MS ? blockTimestampMs : blockHeight;
        }
    }

    /** The window's answer for one statement. */
    public enum Admission {
        /** Not seen in the window and not expired; an insert has recorded it. */
        ADMITTED,
        /** {@code expiry < now}: refused whether or not the window still holds it. */
        EXPIRED,
        /** {@code expiry - now > maxSpan}: refused, and not recorded. */
        TOO_FAR,
        /** The window holds the id: a replay. */
        REPLAYED
    }

    /** Read access to the component's committed state. */
    @FunctionalInterface
    public interface Reader {
        Optional<byte[]> get(byte[] key);
    }

    /** Read and write access to the component's state within one block; a read sees this block's earlier writes. */
    public interface Store extends Reader {
        void put(byte[] key, byte[] value);

        void delete(byte[] key);

        /** A store over a state machine's block writer. */
        static Store of(AppStateWriter writer) {
            Objects.requireNonNull(writer, "writer");
            return new Store() {
                @Override
                public Optional<byte[]> get(byte[] key) {
                    return writer.get(key);
                }

                @Override
                public void put(byte[] key, byte[] value) {
                    writer.put(key, value);
                }

                @Override
                public void delete(byte[] key) {
                    writer.delete(key);
                }
            };
        }
    }

    /** The window's position: the next bucket to sweep, the offset inside it, and the next bucket to write. */
    public record Meta(long headSeq, long headOffset, long tailSeq) {
        public Meta {
            if (headSeq < 0 || headOffset < 0 || tailSeq < headSeq || headSeq == tailSeq && headOffset != 0) {
                throw new IllegalStateException("replay window meta is inconsistent");
            }
        }
    }

    /** What closing one block did. */
    public record SweepReport(int inserted, int budget, int markersDeleted, int bucketsDeleted, Meta meta) {
    }

    private final String windowId;
    private final ExpiryDomain domain;
    private final long maxSpan;
    private final byte[] prefix;

    private ReplayWindow(byte[] namespace, String windowId, ExpiryDomain domain, long maxSpan) {
        this.windowId = windowId;
        this.domain = domain;
        this.maxSpan = maxSpan;
        this.prefix = concat(namespace, ascii("rw/"), ascii(windowId), ascii("/"));
    }

    /**
     * The window {@code windowId} under {@code namespace}, the calling component's own key prefix. The window id is
     * 1-64 characters of {@code [a-z0-9._-]}. {@code maxSpan} (positive, in the domain's unit) is the furthest an
     * admitted statement's expiry may lie after {@code now}; it bounds how long a marker lives.
     */
    public static ReplayWindow of(byte[] namespace, String windowId, ExpiryDomain domain, long maxSpan) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(windowId, "windowId");
        Objects.requireNonNull(domain, "domain");
        if (!WINDOW_ID.matcher(windowId).matches()) {
            throw new IllegalArgumentException("windowId must be 1-64 characters of [a-z0-9._-]");
        }
        if (maxSpan <= 0) {
            throw new IllegalArgumentException("maxSpan must be positive");
        }
        return new ReplayWindow(namespace.clone(), windowId, domain, maxSpan);
    }

    public String windowId() {
        return windowId;
    }

    public ExpiryDomain domain() {
        return domain;
    }

    public long maxSpan() {
        return maxSpan;
    }

    public byte[] markerKey(byte[] id) {
        return concat(prefix, MARKER, requireId(id));
    }

    public byte[] bucketKey(long seq) {
        if (seq < 0) {
            throw new IllegalArgumentException("bucket sequence must not be negative");
        }
        return concat(prefix, BUCKET, ByteBuffer.allocate(Long.BYTES).putLong(seq).array());
    }

    public byte[] metaKey() {
        return concat(prefix, META);
    }

    /**
     * The window's answer for a statement without recording it, for admission checks against committed state:
     * {@link Admission#EXPIRED} if {@code expiry < now}, {@link Admission#TOO_FAR} if {@code expiry - now > maxSpan},
     * {@link Admission#REPLAYED} if the window holds {@code id}, otherwise {@link Admission#ADMITTED}.
     */
    public Admission check(Reader state, byte[] id, long expiry, long now) {
        requireNow(now);
        byte[] key = markerKey(id);
        Admission bound = bound(expiry, now);
        if (bound != null) {
            return bound;
        }
        return state.get(key).isPresent() ? Admission.REPLAYED : Admission.ADMITTED;
    }

    /** The window's stored position; an absent meta reads as {@code [0, 0, 0]}. */
    public Meta meta(Reader state) {
        return state.get(metaKey()).map(ReplayWindow::decodeMeta).orElse(new Meta(0, 0, 0));
    }

    /** The expiry recorded for {@code id}, if the window holds it. */
    public Optional<Long> expiryOf(Reader state, byte[] id) {
        return state.get(markerKey(id)).map(ReplayWindow::decodeMarker);
    }

    /** Starts this window's work for a block whose {@code now} (in this window's domain) is {@code now}. */
    public BlockWork open(Store state, long now) {
        return new BlockWork(Objects.requireNonNull(state, "state"), requireNow(now));
    }

    /** One block's inserts into the window and the closing sweep. Not thread-safe; use it from one block's work. */
    public final class BlockWork {
        private final Store state;
        private final long now;
        private final List<byte[]> inserted = new ArrayList<>();
        private long maxExpiry = -1;
        private boolean closed;

        private BlockWork(Store state, long now) {
            this.state = state;
            this.now = now;
        }

        public long now() {
            return now;
        }

        /** Ids inserted so far in this block. */
        public int inserted() {
            return inserted.size();
        }

        /**
         * Records {@code id} with {@code expiry} unless {@code expiry < now} ({@link Admission#EXPIRED}),
         * {@code expiry - now > maxSpan} ({@link Admission#TOO_FAR}) or the window already holds it, from an earlier
         * block or earlier in this one ({@link Admission#REPLAYED}). An admitted id gets its marker now and joins this
         * block's bucket on {@link #close()}. Call it only once the statement's staged writes are final.
         */
        public Admission insert(byte[] id, long expiry) {
            requireOpen();
            byte[] key = markerKey(id);
            Admission bound = bound(expiry, now);
            if (bound != null) {
                return bound;
            }
            if (state.get(key).isPresent()) {
                return Admission.REPLAYED;
            }
            state.put(key, CanonicalCborWriter.encode(w -> w.writeArrayHeader(1).writeUint(expiry)));
            inserted.add(id.clone());
            maxExpiry = Math.max(maxExpiry, expiry);
            return Admission.ADMITTED;
        }

        /**
         * Sweeps expired buckets from the head, within this block's budget, then writes this block's bucket (if it
         * inserted any id) and the meta (if it changed). Call once, at the end of the component's block work.
         */
        public SweepReport close() {
            requireOpen();
            closed = true;
            Meta before = meta(state);
            int budget = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(MIN_SWEEP_BUDGET, 2L * inserted.size()));
            long head = before.headSeq();
            long offset = before.headOffset();
            int markersDeleted = 0;
            int bucketsDeleted = 0;
            while (head < before.tailSeq() && markersDeleted < budget) {
                byte[] bucketKey = bucketKey(head);
                Bucket bucket = decodeBucket(state.get(bucketKey)
                        .orElseThrow(() -> new IllegalStateException("replay window bucket is missing")));
                if (bucket.maxExpiry() >= now) {
                    break;
                }
                List<byte[]> ids = bucket.ids();
                if (offset >= ids.size()) {
                    throw new IllegalStateException("replay window meta offset is past its bucket");
                }
                while (offset < ids.size() && markersDeleted < budget) {
                    state.delete(markerKey(ids.get((int) offset)));
                    offset++;
                    markersDeleted++;
                }
                if (offset == ids.size()) {
                    state.delete(bucketKey);
                    bucketsDeleted++;
                    head++;
                    offset = 0;
                }
            }
            long tail = before.tailSeq();
            if (!inserted.isEmpty()) {
                if (tail == Long.MAX_VALUE) {
                    throw new IllegalStateException("replay window bucket sequence is exhausted");
                }
                long bucketMaxExpiry = maxExpiry;
                List<byte[]> ids = new ArrayList<>(inserted);
                ids.sort(Arrays::compareUnsigned);
                state.put(bucketKey(tail), CanonicalCborWriter.encode(w -> {
                    w.writeArrayHeader(2).writeUint(bucketMaxExpiry).writeArrayHeader(ids.size());
                    ids.forEach(w::writeBytes);
                }));
                tail++;
            }
            Meta after = new Meta(head, offset, tail);
            if (!after.equals(before)) {
                state.put(metaKey(), CanonicalCborWriter.encode(w -> w.writeArrayHeader(3)
                        .writeUint(after.headSeq()).writeUint(after.headOffset()).writeUint(after.tailSeq())));
            }
            return new SweepReport(inserted.size(), budget, markersDeleted, bucketsDeleted, after);
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("replay window block work is closed");
            }
        }
    }

    private record Bucket(long maxExpiry, List<byte[]> ids) {
    }

    /** EXPIRED or TOO_FAR, or null within bounds. The subtraction runs only once {@code expiry >= now >= 0}. */
    private Admission bound(long expiry, long now) {
        if (expiry < now) {
            return Admission.EXPIRED;
        }
        return expiry - now > maxSpan ? Admission.TOO_FAR : null;
    }

    private static Bucket decodeBucket(byte[] encoded) {
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(2);
        long maxExpiry = reader.readUint();
        long count = reader.readArrayHeader();
        if (count < 1 || count > encoded.length / ID_BYTES) {
            throw new IllegalStateException("replay window bucket is malformed");
        }
        List<byte[]> ids = new ArrayList<>((int) count);
        for (long i = 0; i < count; i++) {
            ids.add(reader.readBytesExact(ID_BYTES));
        }
        reader.requireEnd();
        return new Bucket(maxExpiry, ids);
    }

    private static Meta decodeMeta(byte[] encoded) {
        if (encoded.length > MAX_META_BYTES) {
            throw new IllegalStateException("replay window meta is malformed");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(3);
        Meta meta = new Meta(reader.readUint(), reader.readUint(), reader.readUint());
        reader.requireEnd();
        return meta;
    }

    private static long decodeMarker(byte[] encoded) {
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(1);
        long expiry = reader.readUint();
        reader.requireEnd();
        return expiry;
    }

    private static byte[] requireId(byte[] id) {
        Objects.requireNonNull(id, "id");
        if (id.length != ID_BYTES) {
            throw new IllegalArgumentException("replay id must be " + ID_BYTES + " bytes");
        }
        return id;
    }

    private static long requireNow(long now) {
        if (now < 0) {
            throw new IllegalArgumentException("now must not be negative");
        }
        return now;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    @Override
    public String toString() {
        return "ReplayWindow[" + windowId + ", " + domain + ", maxSpan=" + maxSpan + "]";
    }
}
