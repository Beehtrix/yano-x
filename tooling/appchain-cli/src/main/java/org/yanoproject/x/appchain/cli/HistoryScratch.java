package org.yanoproject.x.appchain.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The scratch space of {@code appchain history}: one directory per process, {@code <pid>-<n>}, under
 * {@code <work>/yano-history-scratch}, which holds the rebuilder's directories and the store cache. Next to it the
 * process holds an exclusive lock on {@code <pid>-<n>.lock} while it runs; the operating system releases the lock when
 * the process ends, however it ends. A JVM shutdown hook deletes exactly the directory this process made. A run
 * deletes the directories in {@code yano-history-scratch} whose lock no process holds (a run that was killed), whatever
 * their process id. A sweep and the making of a directory run under a lock on {@code .sweep}, so they never interleave
 * across processes. Nothing outside {@code yano-history-scratch} is touched.
 */
final class HistoryScratch {
    static final String DIRECTORY = "yano-history-scratch";
    static final String LOCK = ".lock";
    /** Held while a process sweeps and makes its directory; never swept itself (it matches no directory name). */
    static final String GUARD = ".sweep";
    private static final Pattern NAME = Pattern.compile("\\d+-\\d+");
    /** This process's directory and its held lock, by its {@code yano-history-scratch}. */
    private static final Map<Path, Own> OWN = new ConcurrentHashMap<>();

    private record Own(Path directory, Path lockFile, FileChannel channel) {
        void delete() {
            deleteQuietly(directory);
            try {
                channel.close(); // releases the lock
            } catch (IOException ignored) {
                // Closing releases the lock whatever it reports.
            }
            deleteFileQuietly(lockFile);
        }
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> OWN.values().forEach(Own::delete),
                "appchain-history-scratch"));
    }

    private HistoryScratch() {
    }

    /**
     * This process's scratch directory under {@code <root>/yano-history-scratch}, made on first use, after deleting
     * the directories there whose lock no process holds.
     */
    static synchronized Path prepare(Path root) throws IOException {
        Path scratch = root.toAbsolutePath().normalize().resolve(DIRECTORY);
        Own own = OWN.get(scratch);
        if (own != null) {
            if (Files.isDirectory(own.directory(), LinkOption.NOFOLLOW_LINKS)) {
                return own.directory();
            }
            own.delete(); // its directory was removed from outside: start over with a new one
            OWN.remove(scratch);
        }
        Files.createDirectories(scratch);
        if (!Files.isDirectory(scratch, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(scratch + " is not a directory");
        }
        // Sweeping and making a directory exclude each other across processes: a sweep never probes a lock file that
        // is made but not locked yet, nor deletes one that is about to be locked.
        try (FileChannel guard = FileChannel.open(scratch.resolve(GUARD), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock ignored = guard.lock()) {
            sweep(scratch);
            // The lock is taken before the directory exists and released after it is gone, so a directory without a
            // held lock is never one in use.
            Path lockFile = Files.createTempFile(scratch, ProcessHandle.current().pid() + "-", LOCK);
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
            try {
                if (channel.tryLock() == null) {
                    throw new IOException(lockFile + " is locked by another process");
                }
                String name = lockFile.getFileName().toString();
                Path directory = Files.createDirectory(
                        scratch.resolve(name.substring(0, name.length() - LOCK.length())));
                OWN.put(scratch, new Own(directory, lockFile, channel));
                return directory;
            } catch (IOException | RuntimeException failure) {
                channel.close();
                Files.deleteIfExists(lockFile);
                throw failure;
            }
        }
    }

    /** A new store cache directory in this process's scratch directory {@code own}. */
    static Path fetchDirectory(Path own) throws IOException {
        return Files.createTempDirectory(own, "fetch-");
    }

    /**
     * Deletes the directories in {@code scratch}, and their lock files, whose lock no process holds. A process locks
     * its lock file before it makes its directory and releases it after deleting it, so a directory or lock file whose
     * lock is free belongs to a run that ended, whatever its process id.
     */
    private static void sweep(Path scratch) {
        try (var entries = Files.list(scratch)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                String base = name.endsWith(LOCK) ? name.substring(0, name.length() - LOCK.length()) : name;
                if (!NAME.matcher(base).matches()) {
                    continue;
                }
                Path directory = scratch.resolve(base);
                Path lockFile = scratch.resolve(base + LOCK);
                if (held(lockFile)) {
                    continue;
                }
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    if (!deleteQuietly(directory)) {
                        continue;
                    }
                    System.err.println("appchain history: deleted " + directory + ", left by a run that ended");
                }
                if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    deleteFileQuietly(lockFile);
                }
            }
        } catch (IOException | UncheckedIOException unreadable) {
            // Nothing to clean that can be read.
        }
    }

    private static void deleteFileQuietly(Path file) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
            // A later run deletes it.
        }
    }

    /** True when a process holds the lock in {@code lockFile}, a regular file; false when it is missing or free. */
    private static boolean held(Path lockFile) {
        if (!Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                return true;
            }
            lock.release();
            return false;
        } catch (OverlappingFileLockException heldInThisProcess) {
            return true;
        } catch (IOException unreadable) {
            return true; // keep what cannot be judged
        }
    }

    /** Deletes a tree without following links; true when it is gone. */
    static boolean deleteQuietly(Path directory) {
        if (directory == null) {
            return true;
        }
        try (var walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | UncheckedIOException ignored) {
            // Scratch space only: what is left is deleted by a later run.
        }
        return !Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
    }

    /** Runs what the shutdown hook runs (tests). */
    static void deleteOwnForTesting() {
        OWN.values().forEach(Own::delete);
        OWN.clear();
    }
}
