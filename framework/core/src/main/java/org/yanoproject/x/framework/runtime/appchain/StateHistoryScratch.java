package org.yanoproject.x.framework.runtime.appchain;

import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.Checkpoint;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * A throwaway RocksDB of the state history archive's off-node work (ADR-076 D5, D8): a fold's net delta, ordered by
 * key, or a rebuild's disk-backed trie nodes. Its memory is bounded (small write buffers and block cache) whatever it
 * holds; nothing in it is durable, so writes skip the WAL. {@link #close()} deletes its directory.
 */
final class StateHistoryScratch implements AutoCloseable {
    static final long WRITE_BUFFER_BYTES = 16L * 1024 * 1024;
    static final long BLOCK_CACHE_BYTES = 16L * 1024 * 1024;
    /** A write batch is written once it holds this many bytes. */
    static final long BATCH_BYTES = 4L * 1024 * 1024;

    static {
        RocksDB.loadLibrary();
    }

    private final Path directory;
    private final LRUCache cache;
    private final Options options;
    private final WriteOptions writeOptions;
    private final RocksDB db;
    private final boolean deleteOnClose;

    private StateHistoryScratch(Path directory, boolean deleteOnClose) throws RocksDBException {
        this.directory = directory;
        this.deleteOnClose = deleteOnClose;
        this.cache = new LRUCache(BLOCK_CACHE_BYTES);
        this.options = new Options().setCreateIfMissing(true)
                .setWriteBufferSize(WRITE_BUFFER_BYTES)
                .setMaxWriteBufferNumber(2)
                .setMaxOpenFiles(256)
                .setMaxBackgroundJobs(2)
                .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache));
        this.writeOptions = new WriteOptions().setDisableWAL(true);
        RocksDB opened;
        try {
            opened = RocksDB.open(options, directory.toString());
        } catch (RocksDBException failure) {
            options.close();
            writeOptions.close();
            cache.close();
            throw failure;
        }
        this.db = opened;
    }

    /** Opens a new scratch store in {@code directory}, which must not exist yet; it is deleted on close. */
    static StateHistoryScratch create(Path directory) throws IOException, RocksDBException {
        Files.createDirectories(directory.getParent());
        if (Files.exists(directory)) {
            throw new IOException(directory + " exists");
        }
        return new StateHistoryScratch(directory, true);
    }

    /** Opens a store in {@code directory} (a checkpoint, or a kept base); {@code delete} decides close. */
    static StateHistoryScratch open(Path directory, boolean delete) throws RocksDBException {
        return new StateHistoryScratch(Objects.requireNonNull(directory, "directory"), delete);
    }

    RocksDB db() {
        return db;
    }

    Path directory() {
        return directory;
    }

    void write(WriteBatch batch) throws RocksDBException {
        if (batch.count() > 0) {
            db.write(writeOptions, batch);
            batch.clear();
        }
    }

    /** Flushes the memtables, then hard-links a checkpoint of this store into {@code target}. */
    void checkpoint(Path target) throws RocksDBException {
        db.flushWal(true);
        try (org.rocksdb.FlushOptions flush = new org.rocksdb.FlushOptions().setWaitForFlush(true)) {
            db.flush(flush);
        }
        try (Checkpoint checkpoint = Checkpoint.create(db)) {
            checkpoint.createCheckpoint(target.toString());
        }
    }

    @Override
    public void close() {
        db.close();
        writeOptions.close();
        options.close();
        cache.close();
        if (deleteOnClose) {
            try {
                StateHistorySegment.deleteTree(directory);
            } catch (IOException ignored) {
                // Scratch directories left behind are deleted at the next start.
            }
        }
    }
}
