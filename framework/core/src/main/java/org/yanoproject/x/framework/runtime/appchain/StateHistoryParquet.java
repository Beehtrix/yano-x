package org.yanoproject.x.framework.runtime.appchain;

import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.duckdb.DuckDBDriver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

/**
 * One throwaway in-memory DuckDB instance that writes or reads a segment's Parquet files (ADR-076 D4). DuckDB is a
 * Parquet writer here and nothing else: one thread, {@code memory_limit} from the settings, a temporary directory
 * inside the archive directory with a bounded size, and no extension installed or loaded (Parquet is built into the
 * driver). Change rows are appended through the appender into a table that holds at most one part, which is then
 * copied to its own Parquet file, ZSTD level 3, and dropped; so a seal's memory does not grow with the segment.
 *
 * <p>Owned by one sealer thread; {@link #cancel} may be called from another thread to abandon a statement in progress
 * when the runtime stops.</p>
 */
final class StateHistoryParquet implements AutoCloseable {
    /** Largest part of change rows, in raw key and value bytes (ADR-076 D4), when the memory limit allows it. */
    static final long PART_MAX_BYTES = 64L * 1024 * 1024;
    /** A part holds at most this fraction of the memory limit, so its {@code COPY} fits in it. */
    static final long PARTS_PER_MEMORY_LIMIT = 8;
    /** Raw bytes counted per row besides its key and value. */
    static final long ROW_OVERHEAD_BYTES = 16;
    private static final String CHANGES_TABLE = "changes";
    private static final String BLOCKS_TABLE = "blocks";
    private static final String ENTRIES_TABLE = "entries";

    /** A change row (ADR-076 D2): {@code value} is {@code null} for a delete. */
    record ChangeRow(long height, int ordinal, byte[] key, byte[] value) {
    }

    /** A block row (ADR-076 D2). */
    record BlockRow(long height, byte[] blockHash, long timestamp, byte[] stateRoot, byte[] prevStateRoot, long rows,
                    byte[] digest) {
    }

    /** Receives change rows read back from a segment, in file order. */
    @FunctionalInterface
    interface ChangeRowSink {
        void accept(ChangeRow row) throws Exception;
    }

    /** Receives the entries of a snapshot part, in file order. */
    @FunctionalInterface
    interface EntrySink {
        void accept(byte[] key, byte[] value) throws Exception;
    }

    /** A snapshot part written by {@link #finishEntries}: its file name and row count. */
    record WrittenPart(String name, long rows) {
    }

    private final DuckDBConnection connection;
    private final Path directory;
    private final long partMaxBytes;
    private volatile Statement running;
    private DuckDBAppender changes;
    private DuckDBAppender blocks;
    private DuckDBAppender entries;
    private final List<WrittenPart> entryParts = new ArrayList<>();
    private long partBytes;
    private int partRows;
    private int parts;

    private StateHistoryParquet(DuckDBConnection connection, Path directory, long partMaxBytes) {
        this.connection = connection;
        this.directory = directory;
        this.partMaxBytes = partMaxBytes;
    }

    /**
     * Whether DuckDB must not be loaded because this is a Linux JVM not positively running on glibc. The DuckDB jar
     * carries glibc builds only; on musl (for example Alpine) the library may load and then crash the JVM (seen on
     * Alpine arm64), so it is loaded only when the running process maps glibc's {@code libc.so.6} (or an older
     * {@code libc-2.x.so}) or its {@code ld-linux-*} loader, also when replaced on disk by an upgrade (ADR-076 T3).
     * Unreadable mappings also refuse.
     */
    private static final java.util.regex.Pattern GLIBC_MAPPING =
            java.util.regex.Pattern.compile("/(libc\\.so\\.6|libc-2\\.\\d+\\.so|ld-linux-[^/]+\\.so\\.\\d+)(?: \\(deleted\\))?$");

    private static final boolean NOT_GLIBC = !linuxOnGlibcOrNotLinux();

    private static boolean linuxOnGlibcOrNotLinux() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("linux")) {
            return true;
        }
        try (java.util.stream.Stream<String> maps = Files.lines(Path.of("/proc/self/maps"))) {
            return maps.anyMatch(line -> GLIBC_MAPPING.matcher(line).find());
        } catch (IOException | java.io.UncheckedIOException | SecurityException unreadable) {
            return false;
        }
    }

    /** The part bound under {@code memoryLimitBytes}: {@code min(64 MiB, memory_limit / 8)}. */
    static long partMaxBytes(long memoryLimitBytes) {
        return Math.min(PART_MAX_BYTES, memoryLimitBytes / PARTS_PER_MEMORY_LIMIT);
    }

    /**
     * Opens an in-memory DuckDB instance limited to {@code memoryLimitBytes}, spilling to {@code tempDirectory} up to
     * {@code memoryLimitBytes}; files are written to and read from {@code directory}.
     */
    static StateHistoryParquet open(Path directory, long memoryLimitBytes, Path tempDirectory) throws SQLException {
        return open(directory, memoryLimitBytes, tempDirectory, partMaxBytes(memoryLimitBytes));
    }

    /** As {@link #open(Path, long, Path)}, with parts of at most {@code partMaxBytes} raw bytes. */
    static StateHistoryParquet open(Path directory, long memoryLimitBytes, Path tempDirectory, long partMaxBytes)
            throws SQLException {
        Objects.requireNonNull(directory, "directory");
        try {
            Files.createDirectories(tempDirectory);
        } catch (IOException failure) {
            throw new SQLException("cannot create the DuckDB temporary directory " + tempDirectory, failure);
        }
        if (NOT_GLIBC) {
            throw new SQLException("DuckDB is not loaded: this JVM runs on musl (for example Alpine) or its C library"
                    + " could not be identified, and there the DuckDB native library can crash the process instead of"
                    + " failing to load. Run the node on a glibc base image to archive state history");
        }
        Connection opened;
        try {
            Properties properties = new Properties();
            // Results are read row by row, never held whole: a read's memory does not grow with the file.
            properties.setProperty("jdbc_stream_results", "true");
            opened = new DuckDBDriver().connect("jdbc:duckdb:", properties);
        } catch (LinkageError failure) {
            throw new SQLException("the DuckDB native library did not load: " + failure, failure);
        }
        if (!(opened instanceof DuckDBConnection duck)) {
            throw new SQLException("the DuckDB driver declined an in-memory connection");
        }
        try (Statement statement = duck.createStatement()) {
            statement.execute("SET autoinstall_known_extensions = false");
            statement.execute("SET autoload_known_extensions = false");
            statement.execute("SET enable_progress_bar = false");
            statement.execute("SET threads = 1");
            statement.execute("SET preserve_insertion_order = true");
            statement.execute("SET memory_limit = '" + memoryLimitBytes + "B'");
            statement.execute("SET temp_directory = '" + sql(tempDirectory.toAbsolutePath().toString()) + "'");
            statement.execute("SET max_temp_directory_size = '" + memoryLimitBytes + "B'");
        } catch (SQLException | RuntimeException failure) {
            try {
                duck.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        return new StateHistoryParquet(duck, directory, partMaxBytes);
    }

    /** Appends one change row, closing the current part first when the row would take it past its bound. */
    void appendChange(ChangeRow row) throws SQLException {
        long bytes = row.key().length + (row.value() == null ? 0 : row.value().length) + ROW_OVERHEAD_BYTES;
        if (changes != null && partRows > 0 && partBytes + bytes > partMaxBytes) {
            finishPart();
        }
        if (changes == null) {
            execute("CREATE TABLE " + CHANGES_TABLE + " (height BIGINT, ordinal INTEGER, key BLOB, value BLOB)");
            changes = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, CHANGES_TABLE);
        }
        changes.beginRow();
        changes.append(row.height());
        changes.append(row.ordinal());
        changes.append(row.key());
        if (row.value() == null) {
            changes.appendNull();
        } else {
            changes.append(row.value());
        }
        changes.endRow();
        partBytes += bytes;
        partRows++;
    }

    void appendBlock(BlockRow row) throws SQLException {
        if (blocks == null) {
            execute("CREATE TABLE " + BLOCKS_TABLE + " (height BIGINT, block_hash BLOB, timestamp BIGINT, "
                    + "state_root BLOB, prev_state_root BLOB, row_count BIGINT, digest BLOB)");
            blocks = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, BLOCKS_TABLE);
        }
        blocks.beginRow();
        blocks.append(row.height());
        blocks.append(row.blockHash());
        blocks.append(row.timestamp());
        blocks.append(row.stateRoot());
        if (row.prevStateRoot() == null) {
            blocks.appendNull();
        } else {
            blocks.append(row.prevStateRoot());
        }
        blocks.append(row.rows());
        blocks.append(row.digest());
        blocks.endRow();
    }

    /**
     * Writes the open part and the block rows; returns the names of the files written, change parts first. A segment
     * whose heights hold no write at all still gets one (empty) change part.
     */
    List<String> finish() throws SQLException {
        if (changes != null || parts == 0) {
            if (changes == null) {
                execute("CREATE TABLE " + CHANGES_TABLE + " (height BIGINT, ordinal INTEGER, key BLOB, value BLOB)");
                changes = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, CHANGES_TABLE);
            }
            finishPart();
        }
        List<String> files = new ArrayList<>();
        for (int part = 0; part < parts; part++) {
            files.add(changesFile(part));
        }
        if (blocks == null) {
            throw new IllegalStateException("a segment holds at least one block row");
        }
        blocks.close();
        blocks = null;
        copy(BLOCKS_TABLE, StateHistorySegment.BLOCKS);
        execute("DROP TABLE " + BLOCKS_TABLE);
        files.add(StateHistorySegment.BLOCKS);
        return files;
    }

    /** Reads every change row of {@code file}, in file order. */
    void readChanges(String file, ChangeRowSink sink) throws Exception {
        readChanges(directory.resolve(file), "", sink);
    }

    /** Reads the change rows of {@code file} whose height is in {@code [from, to]}, in file order. */
    void readChanges(Path file, long from, long to, ChangeRowSink sink) throws Exception {
        readChanges(file, " WHERE height BETWEEN " + from + " AND " + to, sink);
    }

    private void readChanges(Path file, String where, ChangeRowSink sink) throws Exception {
        String query = "SELECT height, ordinal, key, value FROM read_parquet('"
                + sql(file.toAbsolutePath().toString()) + "')" + where;
        try (Statement statement = connection.createStatement()) {
            running = statement;
            try (ResultSet rows = statement.executeQuery(query)) {
                while (rows.next()) {
                    long height = rows.getLong(1);
                    int ordinal = rows.getInt(2);
                    byte[] key = rows.getBytes(3);
                    byte[] value = rows.getBytes(4);
                    if (rows.wasNull()) {
                        value = null;
                    }
                    sink.accept(new ChangeRow(height, ordinal, key, value));
                }
            } finally {
                running = null;
            }
        }
    }

    /**
     * Appends one snapshot entry ({@code value} never null), closing the current part first when the entry would take
     * it past its bound. Parts are {@code part-<n>.parquet} in this instance's directory.
     */
    void appendEntry(byte[] key, byte[] value) throws SQLException {
        long bytes = key.length + value.length + ROW_OVERHEAD_BYTES;
        if (entries != null && partRows > 0 && partBytes + bytes > partMaxBytes) {
            finishEntryPart();
        }
        if (entries == null) {
            execute("CREATE TABLE " + ENTRIES_TABLE + " (key BLOB, value BLOB)");
            entries = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, ENTRIES_TABLE);
        }
        entries.beginRow();
        entries.append(key);
        entries.append(value);
        entries.endRow();
        partBytes += bytes;
        partRows++;
    }

    /** Writes the open snapshot part; returns every part written, in order. An empty snapshot has one empty part. */
    List<WrittenPart> finishEntries() throws SQLException {
        if (entries != null || entryParts.isEmpty()) {
            if (entries == null) {
                execute("CREATE TABLE " + ENTRIES_TABLE + " (key BLOB, value BLOB)");
                entries = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, ENTRIES_TABLE);
            }
            finishEntryPart();
        }
        return List.copyOf(entryParts);
    }

    /** Reads every entry of a snapshot part, in file order. */
    void readEntries(Path file, EntrySink sink) throws Exception {
        String query = "SELECT key, value FROM read_parquet('" + sql(file.toAbsolutePath().toString()) + "')";
        try (Statement statement = connection.createStatement()) {
            running = statement;
            try (ResultSet rows = statement.executeQuery(query)) {
                while (rows.next()) {
                    byte[] key = rows.getBytes(1);
                    byte[] value = rows.getBytes(2);
                    if (key == null || value == null || rows.wasNull()) {
                        throw new IllegalArgumentException("a snapshot row of " + file.getFileName()
                                + " has no key or no value");
                    }
                    sink.accept(key, value);
                }
            } finally {
                running = null;
            }
        }
    }

    static String entryPartFile(int part) {
        return "part-" + part + ".parquet";
    }

    private void finishEntryPart() throws SQLException {
        entries.close();
        entries = null;
        String name = entryPartFile(entryParts.size());
        copy(ENTRIES_TABLE, name);
        execute("DROP TABLE " + ENTRIES_TABLE);
        entryParts.add(new WrittenPart(name, partRows));
        partBytes = 0;
        partRows = 0;
    }

    /** Reads every block row of the segment's {@code blocks.parquet}, in file order. */
    List<BlockRow> readBlocks() throws SQLException {
        String query = "SELECT height, block_hash, timestamp, state_root, prev_state_root, row_count, digest "
                + "FROM read_parquet('" + sql(directory.resolve(StateHistorySegment.BLOCKS).toAbsolutePath()
                .toString()) + "')";
        List<BlockRow> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(query)) {
            while (result.next()) {
                byte[] prev = result.getBytes(5);
                rows.add(new BlockRow(result.getLong(1), result.getBytes(2), result.getLong(3), result.getBytes(4),
                        result.wasNull() ? null : prev, result.getLong(6), result.getBytes(7)));
            }
        }
        return rows;
    }

    /** Abandons the statement in progress, if any; safe from another thread. */
    void cancel() {
        Statement statement = running;
        if (statement != null) {
            try {
                statement.cancel();
            } catch (SQLException | RuntimeException ignored) {
                // The instance is closed next anyway.
            }
        }
    }

    @Override
    public void close() throws SQLException {
        SQLException failure = null;
        for (DuckDBAppender appender : new DuckDBAppender[]{changes, blocks, entries}) {
            if (appender != null) {
                try {
                    appender.close();
                } catch (SQLException closeFailure) {
                    failure = failure == null ? closeFailure : failure;
                }
            }
        }
        changes = null;
        blocks = null;
        entries = null;
        try {
            connection.close();
        } catch (SQLException closeFailure) {
            failure = failure == null ? closeFailure : failure;
        }
        if (failure != null) {
            throw failure;
        }
    }

    static String changesFile(int part) {
        return "changes-" + part + ".parquet";
    }

    private void finishPart() throws SQLException {
        changes.close();
        changes = null;
        copy(CHANGES_TABLE, changesFile(parts));
        execute("DROP TABLE " + CHANGES_TABLE);
        parts++;
        partBytes = 0;
        partRows = 0;
    }

    private void copy(String table, String file) throws SQLException {
        execute("COPY " + table + " TO '" + sql(directory.resolve(file).toAbsolutePath().toString())
                + "' (FORMAT parquet, COMPRESSION zstd, COMPRESSION_LEVEL 3)");
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            running = statement;
            statement.execute(sql);
        } finally {
            running = null;
        }
    }

    private static String sql(String value) {
        return value.replace("'", "''");
    }
}
