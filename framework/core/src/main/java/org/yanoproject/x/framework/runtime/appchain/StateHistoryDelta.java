package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The net delta of a height range (ADR-076 D5, D8): the last write of each key over the heights, applied in height
 * order into a scratch RocksDB, so the last write per key wins and a delete is kept as a delete. Its keys are then
 * read back in key order. Memory stays bounded at any range size.
 */
final class StateHistoryDelta implements AutoCloseable {
    private static final byte DELETE = 0;
    private static final byte PUT = 1;

    /** Receives the delta in key order; {@code value} is {@code null} for a delete. */
    @FunctionalInterface
    interface Sink {
        void accept(byte[] key, byte[] value) throws Exception;
    }

    /** Receives each height's per-block entry put, in height order. */
    @FunctionalInterface
    interface BlockEntrySink {
        void accept(long height, byte[] key, byte[] value) throws Exception;
    }

    private final StateHistoryScratch store;
    private long rows;

    private StateHistoryDelta(StateHistoryScratch store) {
        this.store = store;
    }

    /**
     * Folds the write records of {@code pieces} into a new scratch store at {@code directory}. {@code stopping} is
     * checked every 4096 records of a chunk and after each scratch batch (about 4 MiB) is written.
     */
    static StateHistoryDelta build(StateHistoryArchiveView view, List<StateHistoryArchiveView.Piece> pieces,
                                   long maxHeightBytes, Path directory, BooleanSupplier stopping) throws Exception {
        return build(view, pieces, maxHeightBytes, directory, stopping, null);
    }

    /**
     * As {@link #build(StateHistoryArchiveView, List, long, Path, BooleanSupplier)}; with {@code blockEntries}, each
     * height's per-block entry put (its one write under the entry prefix, which the reader checked) goes to it in
     * height order instead of into the delta: a fold writes those to entry parts (D5, r16).
     */
    static StateHistoryDelta build(StateHistoryArchiveView view, List<StateHistoryArchiveView.Piece> pieces,
                                   long maxHeightBytes, Path directory, BooleanSupplier stopping,
                                   BlockEntrySink blockEntries) throws Exception {
        StateHistoryDelta delta = new StateHistoryDelta(StateHistoryScratch.create(directory));
        try (WriteBatch batch = new WriteBatch()) {
            view.readHeights(pieces, maxHeightBytes, stopping, (height, entries) -> {
                for (StateChangeRecordCodec.Entry entry : entries) {
                    if (blockEntries != null && StateHistorySnapshot.isEntryKey(entry.key())) {
                        blockEntries.accept(height, entry.key(), entry.value());
                        continue;
                    }
                    byte[] value = entry.value();
                    byte[] tagged = new byte[value == null ? 1 : value.length + 1];
                    tagged[0] = value == null ? DELETE : PUT;
                    if (value != null) {
                        System.arraycopy(value, 0, tagged, 1, value.length);
                    }
                    batch.put(entry.key(), tagged);
                    delta.rows++;
                    if (batch.getDataSize() >= StateHistoryScratch.BATCH_BYTES) {
                        delta.store.write(batch);
                        // Checked by bytes as well as by rows: a few large values make few rows.
                        if (stopping.getAsBoolean()) {
                            throw new InterruptedException("stopping");
                        }
                    }
                }
            });
            delta.store.write(batch);
        } catch (Exception | Error failure) {
            delta.close();
            throw failure;
        }
        return delta;
    }

    /** The rows read into the delta. */
    long rows() {
        return rows;
    }

    /** An iterator over the delta in key order; {@link #value} decodes its values. The caller closes it. */
    RocksIterator iterator() {
        return store.db().newIterator();
    }

    /** The value of a stored delta entry; {@code null} for a delete. */
    static byte[] value(byte[] tagged) {
        return tagged[0] == DELETE ? null : Arrays.copyOfRange(tagged, 1, tagged.length);
    }

    /** Every key of the delta in key order (bytewise) with its last value; returns the number of keys. */
    long forEach(Sink sink) throws Exception {
        long keys = 0;
        try (RocksIterator iterator = store.db().newIterator()) {
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                byte[] tagged = iterator.value();
                sink.accept(iterator.key(), value(tagged));
                keys++;
            }
            iterator.status();
        }
        return keys;
    }

    @Override
    public void close() {
        store.close();
    }
}
