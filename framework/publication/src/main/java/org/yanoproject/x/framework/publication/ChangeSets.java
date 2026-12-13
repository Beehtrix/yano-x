package org.yanoproject.x.framework.publication;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Codec of {@code state-change-set-v1}:
 * {@code ["yano-x/state-change-set", 1, [identity, base-root, state-root, disclosure, entry-count], [* change]]}.
 *
 * <p>Entries are strictly ascending by path, one per path. A full put must match the disclosure rules. The writer
 * refuses anything else, so two exporters of the same transition write identical bytes; the reader refuses the same
 * things, plus non-canonical CBOR, a wrong count and trailing bytes. Whether an entry is a no-op (a put of an
 * unchanged value, a delete of an absent path) is only visible against the base trie: {@link PrehashedTrie#apply}
 * refuses it there.</p>
 */
public final class ChangeSets {

    private ChangeSets() {
    }

    /**
     * Writes a change set and returns the digest of its bytes. {@code entries} must yield exactly
     * {@code header.entryCount()} entries.
     */
    public static ObjectDigest write(OutputStream out, ChangeSetHeader header, Iterable<? extends StateEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        return write(out, header, (StateEntrySource) entries::forEach);
    }

    /** {@link #write(OutputStream, ChangeSetHeader, Iterable)} over a streaming source, iterated once. */
    public static ObjectDigest write(OutputStream out, ChangeSetHeader header, StateEntrySource entries) {
        Objects.requireNonNull(header, "header");
        ObjectDigest.Digester digester = new ObjectDigest.Digester(Objects.requireNonNull(out, "out"));
        CanonicalCborWriter writer = new CanonicalCborWriter(digester);
        writer.writeArrayHeader(4).writeText(PublicationFormat.CHANGE_SET_TAG).writeUint(PublicationFormat.VERSION);
        writer.writeArrayHeader(5);
        header.identity().write(writer);
        writer.writeBytes(header.baseRoot()).writeBytes(header.stateRoot());
        header.disclosure().write(writer);
        writer.writeUint(header.entryCount());
        writer.writeArrayHeader(header.entryCount());
        EntryOrder order = new EntryOrder(header.disclosure(), true);
        long[] written = {0};
        entries.forEach(entry -> {
            if (++written[0] > header.entryCount()) {
                throw new IllegalArgumentException("more entries than the header's count");
            }
            order.check(entry);
            entry.write(writer);
            if (digester.size() > PublicationFormat.MAX_OBJECT_BYTES) {
                throw new FormatLimitExceededException("change set exceeds the 4 GiB format limit");
            }
        });
        if (written[0] != header.entryCount()) {
            throw new IllegalArgumentException("fewer entries than the header's count");
        }
        return digester.digest();
    }

    /** Encodes a change set into memory (small change sets and tests). */
    public static byte[] encode(ChangeSetHeader header, List<? extends StateEntry> entries) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        write(bytes, header, entries);
        return bytes.toByteArray();
    }

    /** Opens a strict streaming reader; the header is read at once. */
    public static Reader read(InputStream in, long maxBytes) {
        return new Reader(new CanonicalCborReader(in, Math.min(maxBytes, PublicationFormat.MAX_OBJECT_BYTES)));
    }

    /** Decodes a whole change set held in memory. */
    public static Decoded decode(byte[] encoded) {
        Reader reader = read(new ByteArrayInputStream(encoded), encoded.length);
        List<StateEntry> entries = new ArrayList<>();
        reader.forEachRemaining(entries::add);
        return new Decoded(reader.header(), List.copyOf(entries));
    }

    /** A decoded change set. */
    public record Decoded(ChangeSetHeader header, List<StateEntry> entries) {
    }

    /** Strict streaming reader of one change set. */
    public static final class Reader implements Iterator<StateEntry> {
        private final CanonicalCborReader cbor;
        private final ChangeSetHeader header;
        private final EntryOrder order;
        private long remaining;

        private Reader(CanonicalCborReader cbor) {
            this.cbor = cbor;
            cbor.expectArray(4);
            if (!PublicationFormat.CHANGE_SET_TAG.equals(cbor.readText(1, 64))) {
                throw new IllegalArgumentException("not a state change set");
            }
            if (cbor.readUint() != PublicationFormat.VERSION) {
                throw new IllegalArgumentException("unsupported change set version");
            }
            cbor.expectArray(5);
            PublicationIdentity identity = PublicationIdentity.read(cbor);
            byte[] base = cbor.readBytesExact(32);
            byte[] root = cbor.readBytesExact(32);
            DisclosureRules disclosure = DisclosureRules.read(cbor);
            long count = cbor.readUint();
            if (cbor.readArrayHeader() != count) {
                throw new IllegalArgumentException("entry count differs from the entries array");
            }
            this.header = new ChangeSetHeader(identity, base, root, disclosure, count);
            this.order = new EntryOrder(disclosure, true);
            this.remaining = count;
            if (count == 0) {
                cbor.requireEnd();
            }
        }

        public ChangeSetHeader header() {
            return header;
        }

        @Override
        public boolean hasNext() {
            return remaining > 0;
        }

        @Override
        public StateEntry next() {
            if (remaining == 0) {
                throw new NoSuchElementException();
            }
            StateEntry entry = StateEntry.read(cbor, true);
            order.check(entry);
            if (--remaining == 0) {
                cbor.requireEnd();
            }
            return entry;
        }
    }

    /** Ordering and disclosure checks shared by writers and readers of change sets and checkpoint parts. */
    static final class EntryOrder {
        private final DisclosureRules disclosure;
        private final boolean allowDelete;
        private byte[] previous;

        EntryOrder(DisclosureRules disclosure, boolean allowDelete) {
            this.disclosure = disclosure;
            this.allowDelete = allowDelete;
        }

        EntryOrder(DisclosureRules disclosure, boolean allowDelete, byte[] previous) {
            this(disclosure, allowDelete);
            this.previous = previous;
        }

        void check(StateEntry entry) {
            Objects.requireNonNull(entry, "entry");
            if (entry instanceof StateEntry.Delete && !allowDelete) {
                throw new IllegalArgumentException("a checkpoint holds no deletes");
            }
            if (entry instanceof StateEntry.Full full && !disclosure.discloses(full.key())) {
                throw new IllegalArgumentException("a full entry outside the disclosure rules");
            }
            byte[] path = entry.path();
            if (previous != null && Arrays.compareUnsigned(previous, path) >= 0) {
                throw new IllegalArgumentException("entries are not strictly ascending by path");
            }
            previous = path;
        }

        byte[] last() {
            return previous;
        }
    }
}
