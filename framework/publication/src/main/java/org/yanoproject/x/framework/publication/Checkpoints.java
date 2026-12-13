package org.yanoproject.x.framework.publication;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Writer and strict reader of checkpoints: a {@link CheckpointManifest} plus its parts,
 * {@code ["yano-x/state-checkpoint-part", 1, [state-root, index], [+ entry]]}.
 *
 * <p>The writer walks the entries twice: once to cut the parts ({@link PublicationFormat#PART_TARGET_BYTES}), once
 * to write them. The cut is a pure function of the entries, so every exporter writes the same parts and the same
 * manifest.</p>
 */
public final class Checkpoints {

    /** Where part bytes go. The writer closes each stream it opens. */
    @FunctionalInterface
    public interface PartSink {
        OutputStream open(int index) throws IOException;
    }

    private Checkpoints() {
    }

    /** Writes every part of a checkpoint of {@code entries} and returns its manifest. */
    public static CheckpointManifest write(PublicationIdentity identity, byte[] stateRoot,
                                           DisclosureRules disclosure, StateEntrySource entries, PartSink sink) {
        return write(identity, stateRoot, disclosure, entries, sink, PublicationFormat.PART_TARGET_BYTES);
    }

    static CheckpointManifest write(PublicationIdentity identity, byte[] stateRoot, DisclosureRules disclosure,
                                    StateEntrySource entries, PartSink sink, long partTargetBytes) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(disclosure, "disclosure");
        Objects.requireNonNull(sink, "sink");
        byte[] root = stateRoot.clone();
        // Pass 1: cut.
        List<Cut> cuts = new ArrayList<>();
        ChangeSets.EntryOrder order = new ChangeSets.EntryOrder(disclosure, false);
        long[] entryBytes = {0};
        Cut[] open = {null};
        entries.forEach(entry -> {
            order.check(entry);
            if (open[0] == null) {
                open[0] = new Cut(entry.path());
            }
            open[0].count++;
            open[0].last = entry.path();
            entryBytes[0] += entry.encode().length;
            // The cut counts the whole encoded part: its headers and its entries array head included.
            long partBytes = partPrefixBytes(root, cuts.size()) + uintHeadBytes(open[0].count) + entryBytes[0];
            if (partBytes >= partTargetBytes) {
                cuts.add(open[0]);
                open[0] = null;
                entryBytes[0] = 0;
            }
        });
        if (open[0] != null) {
            cuts.add(open[0]);
        }
        if (cuts.isEmpty()) {
            throw new IllegalArgumentException("a checkpoint of an empty state has no parts");
        }
        // Pass 2: write.
        List<CheckpointManifest.PartRef> refs = new ArrayList<>();
        PartWriter[] writer = {null};
        int[] partIndex = {-1};
        long[] seen = {0};
        try {
            writeParts(entries, cuts, sink, root, refs, writer, partIndex, seen);
        } finally {
            if (writer[0] != null) {
                writer[0].abandon();
            }
        }
        if (refs.size() != cuts.size()) {
            throw new IllegalStateException("checkpoint entries changed between passes");
        }
        return new CheckpointManifest(identity, root, disclosure, seen[0], refs);
    }

    private static void writeParts(StateEntrySource entries, List<Cut> cuts, PartSink sink, byte[] root,
                                   List<CheckpointManifest.PartRef> refs, PartWriter[] writer, int[] partIndex,
                                   long[] seen) {
        entries.forEach(entry -> {
            if (writer[0] == null) {
                partIndex[0]++;
                if (partIndex[0] >= cuts.size() || !Arrays.equals(cuts.get(partIndex[0]).first, entry.path())) {
                    throw new IllegalStateException("checkpoint entries changed between passes");
                }
                writer[0] = new PartWriter(sink, root, partIndex[0], cuts.get(partIndex[0]).count);
            }
            writer[0].write(entry);
            seen[0]++;
            if (writer[0].complete()) {
                Cut cut = cuts.get(partIndex[0]);
                if (!Arrays.equals(cut.last, entry.path())) {
                    throw new IllegalStateException("checkpoint entries changed between passes");
                }
                ObjectDigest digest = writer[0].finish();
                refs.add(new CheckpointManifest.PartRef(cut.first, cut.last, cut.count, digest.contentHash(),
                        digest.size(), digest.cid()));
                writer[0] = null;
            }
        });
        if (writer[0] != null) {
            throw new IllegalStateException("checkpoint entries changed between passes");
        }
    }

    /** Bytes of a part before its entries array head: {@code [tag, version, [root, index], ...}. */
    static long partPrefixBytes(byte[] root, int index) {
        return CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(4)
                .writeText(PublicationFormat.CHECKPOINT_PART_TAG).writeUint(PublicationFormat.VERSION)
                .writeArrayHeader(2).writeBytes(root).writeUint(index)).length;
    }

    /** Bytes of a CBOR head carrying {@code argument}. */
    static int uintHeadBytes(long argument) {
        return argument < 24 ? 1 : argument <= 0xffL ? 2 : argument <= 0xffffL ? 3 : argument <= 0xffff_ffffL ? 5 : 9;
    }

    /** Opens a strict reader of one part; the header must name {@code stateRoot} and {@code index}. */
    public static PartReader readPart(InputStream in, long maxBytes, CheckpointManifest manifest, int index) {
        return new PartReader(new CanonicalCborReader(in, Math.min(maxBytes, PublicationFormat.MAX_OBJECT_BYTES)),
                manifest, index);
    }

    /** Strict streaming reader of one part. */
    public static final class PartReader implements Iterator<StateEntry> {
        private final CanonicalCborReader cbor;
        private final ChangeSets.EntryOrder order;
        private final CheckpointManifest.PartRef ref;
        private long remaining;
        private long entryBytes;
        private long lastEntryBytes;
        private long headerBytes;

        private PartReader(CanonicalCborReader cbor, CheckpointManifest manifest, int index) {
            this.cbor = cbor;
            this.ref = manifest.parts().get(index);
            cbor.expectArray(4);
            if (!PublicationFormat.CHECKPOINT_PART_TAG.equals(cbor.readText(1, 64))) {
                throw new IllegalArgumentException("not a state checkpoint part");
            }
            if (cbor.readUint() != PublicationFormat.VERSION) {
                throw new IllegalArgumentException("unsupported checkpoint part version");
            }
            cbor.expectArray(2);
            if (!Arrays.equals(cbor.readBytesExact(32), manifest.stateRoot()) || cbor.readUint() != index) {
                throw new IllegalArgumentException("checkpoint part header differs from its manifest");
            }
            long count = cbor.readArrayHeader();
            if (count != ref.entryCount()) {
                throw new IllegalArgumentException("checkpoint part entry count differs from its manifest");
            }
            this.headerBytes = cbor.position();
            byte[] previous = index == 0 ? null : manifest.parts().get(index - 1).lastPath();
            this.order = new ChangeSets.EntryOrder(manifest.disclosure(), false, previous);
            this.remaining = count;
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
            boolean first = remaining == ref.entryCount();
            long start = cbor.position();
            StateEntry entry = StateEntry.read(cbor, false);
            lastEntryBytes = cbor.position() - start;
            entryBytes += lastEntryBytes;
            order.check(entry);
            if (first && !Arrays.equals(entry.path(), ref.firstPath())) {
                throw new IllegalArgumentException("checkpoint part does not start at its first path");
            }
            if (--remaining == 0) {
                if (!Arrays.equals(entry.path(), ref.lastPath())) {
                    throw new IllegalArgumentException("checkpoint part does not end at its last path");
                }
                cbor.requireEnd();
            }
            return entry;
        }

        /**
         * After the last entry: true when this part was cut where {@link #write} cuts it, at the first entry
         * boundary where the whole encoded part, headers included, reaches the part target ({@code last} is true for
         * the checkpoint's last part).
         */
        public boolean canonicalCut(boolean last) {
            return canonicalCut(last, PublicationFormat.PART_TARGET_BYTES);
        }

        boolean canonicalCut(boolean last, long partTargetBytes) {
            if (remaining != 0) {
                throw new IllegalStateException("the part is not fully read");
            }
            long count = ref.entryCount();
            long total = headerBytes + entryBytes;
            long beforeLast = headerBytes - uintHeadBytes(count) + uintHeadBytes(count - 1)
                    + entryBytes - lastEntryBytes;
            boolean belowBeforeLast = beforeLast < partTargetBytes;
            return last ? belowBeforeLast : belowBeforeLast && total >= partTargetBytes;
        }
    }

    private static final class Cut {
        private final byte[] first;
        private byte[] last;
        private long count;

        private Cut(byte[] first) {
            this.first = first;
        }
    }

    private static final class PartWriter {
        private final OutputStream stream;
        private final ObjectDigest.Digester digester;
        private final CanonicalCborWriter writer;
        private final long count;
        private long written;

        private PartWriter(PartSink sink, byte[] root, int index, long count) {
            try {
                this.stream = Objects.requireNonNull(sink.open(index), "part stream");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.digester = new ObjectDigest.Digester(stream);
            this.writer = new CanonicalCborWriter(digester);
            this.count = count;
            try {
                writer.writeArrayHeader(4).writeText(PublicationFormat.CHECKPOINT_PART_TAG)
                        .writeUint(PublicationFormat.VERSION).writeArrayHeader(2).writeBytes(root).writeUint(index)
                        .writeArrayHeader(count);
            } catch (RuntimeException failure) {
                abandon();
                throw failure;
            }
        }

        void write(StateEntry entry) {
            entry.write(writer);
            written++;
            if (digester.size() > PublicationFormat.MAX_OBJECT_BYTES) {
                throw new IllegalArgumentException("checkpoint part exceeds the 4 GiB format limit");
            }
        }

        boolean complete() {
            return written == count;
        }

        /** Closes the stream of a part that failed mid-way; the caller sees the original failure. */
        void abandon() {
            try {
                stream.close();
            } catch (IOException | RuntimeException ignored) {
                // the export already failed
            }
        }

        ObjectDigest finish() {
            try {
                stream.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return digester.digest();
        }
    }
}
