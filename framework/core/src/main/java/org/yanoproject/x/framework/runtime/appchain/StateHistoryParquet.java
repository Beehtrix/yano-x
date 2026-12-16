package org.yanoproject.x.framework.runtime.appchain;

import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.duckdb.DuckDBDriver;

import java.io.File;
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

    private final DuckDBConnection connection;
    private final Path directory;
    private final long partMaxBytes;
    private volatile Statement running;
    private DuckDBAppender changes;
    private DuckDBAppender blocks;
    private long partBytes;
    private int partRows;
    private int parts;

    private StateHistoryParquet(DuckDBConnection connection, Path directory, long partMaxBytes) {
        this.connection = connection;
        this.directory = directory;
        this.partMaxBytes = partMaxBytes;
    }

    /**
     * Whether this JVM runs on musl (for example Alpine). The DuckDB jar carries glibc builds only; on musl the library
     * may load and then crash the JVM (seen on Alpine arm64), so it is never loaded there (ADR-076 T3). The running
     * process's own mappings decide, so a glibc host that merely has musl installed is not refused; if they cannot be
     * read, the presence of musl's loader decides.
     */
    private static final boolean MUSL = muslLinux();

    private static boolean muslLinux() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("linux")) {
            return false;
        }
        try (java.util.stream.Stream<String> maps = Files.lines(Path.of("/proc/self/maps"))) {
            return maps.anyMatch(line -> line.contains("/ld-musl-"));
        } catch (IOException | java.io.UncheckedIOException | SecurityException unreadable) {
            for (String dir : new String[]{"/lib", "/usr/lib"}) {
                String[] names = new File(dir).list((parent, name) -> name.startsWith("ld-musl-"));
                if (names == null || names.length > 0) {
                    return true; // musl's loader is present, or the library directory cannot be listed
                }
            }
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
        Objects.requireNonNull(directory, "directory");
        try {
            Files.createDirectories(tempDirectory);
        } catch (IOException failure) {
            throw new SQLException("cannot create the DuckDB temporary directory " + tempDirectory, failure);
        }
        if (MUSL) {
            throw new SQLException("DuckDB is not loaded: this JVM runs on musl (for example Alpine) or its C library"
                    + " could not be identified, and there the DuckDB native library can crash the process instead of"
                    + " failing to load. Run the node on a glibc base image to archive state history");
        }
        Connection opened;
        try {
            opened = new DuckDBDriver().connect("jdbc:duckdb:", new Properties());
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
        return new StateHistoryParquet(duck, directory, partMaxBytes(memoryLimitBytes));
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
        String query = "SELECT height, ordinal, key, value FROM read_parquet('"
                + sql(directory.resolve(file).toAbsolutePath().toString()) + "')";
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
        for (DuckDBAppender appender : new DuckDBAppender[]{changes, blocks}) {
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
