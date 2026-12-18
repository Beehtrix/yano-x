package org.yanoproject.x.appchain.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The scratch space of {@code appchain history}: one directory per process, {@code <pid>-<n>}, under
 * {@code <work>/yano-history-scratch}, which holds the rebuilder's directories and the store cache. A JVM shutdown hook
 * deletes exactly the directory this process made. A run deletes the directories in {@code yano-history-scratch} of
 * processes that are gone (a run that was killed). Nothing outside {@code yano-history-scratch} is touched.
 */
final class HistoryScratch {
    static final String DIRECTORY = "yano-history-scratch";
    private static final Pattern NAME = Pattern.compile("(\\d+)-\\d+");
    /** This process's directory, by its {@code yano-history-scratch}. */
    private static final Map<Path, Path> OWN = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> OWN.values().forEach(HistoryScratch::deleteQuietly),
                "appchain-history-scratch"));
    }

    private HistoryScratch() {
    }

    /**
     * This process's scratch directory under {@code <root>/yano-history-scratch}, made on first use, after deleting
     * the directories there of processes that are gone.
     */
    static synchronized Path prepare(Path root) throws IOException {
        Path scratch = root.toAbsolutePath().normalize().resolve(DIRECTORY);
        Path own = OWN.get(scratch);
        if (own != null && Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS)) {
            return own;
        }
        Files.createDirectories(scratch);
        if (!Files.isDirectory(scratch, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(scratch + " is not a directory");
        }
        sweep(scratch);
        own = Files.createTempDirectory(scratch, ProcessHandle.current().pid() + "-");
        OWN.put(scratch, own);
        return own;
    }

    /** A new store cache directory in this process's scratch directory {@code own}. */
    static Path fetchDirectory(Path own) throws IOException {
        return Files.createTempDirectory(own, "fetch-");
    }

    /**
     * Deletes the directories in {@code scratch} of processes that are gone. It runs before this process makes its
     * own, so one with this process's id is another process's (container ids repeat) and is judged the same way.
     */
    private static void sweep(Path scratch) {
        try (var entries = Files.list(scratch)) {
            for (Path entry : entries.toList()) {
                Matcher matcher = NAME.matcher(entry.getFileName().toString());
                if (!matcher.matches() || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                long pid;
                try {
                    pid = Long.parseLong(matcher.group(1));
                } catch (NumberFormatException outOfRange) {
                    continue;
                }
                if (ProcessHandle.of(pid).map(process -> !process.isAlive()).orElse(true)
                        && deleteQuietly(entry)) {
                    System.err.println("appchain history: deleted " + entry + ", left by process " + pid
                            + " that is gone");
                }
            }
        } catch (IOException | UncheckedIOException unreadable) {
            // Nothing to clean that can be read.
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
        OWN.values().forEach(HistoryScratch::deleteQuietly);
    }
}
