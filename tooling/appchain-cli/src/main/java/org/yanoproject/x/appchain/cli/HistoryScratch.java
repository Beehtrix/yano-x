package org.yanoproject.x.appchain.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The scratch directories {@code appchain history} makes under {@code --work}: the rebuilder's
 * {@code yano-history-<pid>-<n>} and the store cache's {@code yano-history-fetch-<pid>-<n>}, each named with the
 * process that made it. A process deletes its own on exit, including from a JVM shutdown hook when it is stopped, and
 * on start deletes those whose process is gone (one that was killed). Nothing else under {@code --work} is touched:
 * only directories (never a link) whose name has exactly this form.
 */
final class HistoryScratch {
    private static final Pattern NAME = Pattern.compile("yano-history-(?:fetch-)?(\\d+)--?\\d+");
    private static final Set<Path> ROOTS = ConcurrentHashMap.newKeySet();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Path root : ROOTS) {
                deleteOwn(root);
            }
        }, "appchain-history-scratch"));
    }

    private HistoryScratch() {
    }

    /**
     * Returns {@code root} after deleting the scratch directories there of processes that are gone; this process's
     * own are deleted when it exits.
     */
    static Path prepare(Path root) {
        ROOTS.add(root.toAbsolutePath().normalize());
        long self = ProcessHandle.current().pid();
        for (Path directory : owned(root)) {
            long pid = pid(directory).orElseThrow();
            if (pid != self && ProcessHandle.of(pid).map(process -> !process.isAlive()).orElse(true)) {
                if (deleteQuietly(directory)) {
                    System.err.println("appchain history: deleted " + directory + ", left by process " + pid
                            + " that is gone");
                }
            }
        }
        return root;
    }

    /** A new store cache directory of this process under {@code root}. */
    static Path fetchDirectory(Path root) throws IOException {
        Files.createDirectories(root);
        return Files.createTempDirectory(root, "yano-history-fetch-" + ProcessHandle.current().pid() + "-");
    }

    /** Deletes this process's scratch directories under {@code root} (the shutdown hook). */
    static void deleteOwn(Path root) {
        long self = ProcessHandle.current().pid();
        for (Path directory : owned(root)) {
            if (pid(directory).orElseThrow() == self) {
                deleteQuietly(directory);
            }
        }
    }

    /** The scratch directories under {@code root}: real directories whose name has the scratch form. */
    private static List<Path> owned(Path root) {
        List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return found;
        }
        try (var entries = Files.list(root)) {
            for (Path entry : entries.toList()) {
                if (pid(entry).isPresent() && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    found.add(entry);
                }
            }
        } catch (IOException | UncheckedIOException unreadable) {
            // Nothing to clean that can be read.
        }
        return found;
    }

    private static OptionalLong pid(Path directory) {
        Matcher matcher = NAME.matcher(directory.getFileName().toString());
        if (!matcher.matches()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException outOfRange) {
            return OptionalLong.empty();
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
            // Scratch space only: what is left is deleted by the next run.
        }
        return !Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
    }
}
