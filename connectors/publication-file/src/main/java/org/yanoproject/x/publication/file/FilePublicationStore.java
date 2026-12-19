package org.yanoproject.x.publication.file;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * One {@code file} target: a directory written create-only, read from the same directory or from an optional
 * {@code read-base-url} where a static HTTP server exposes it.
 *
 * <p><b>Writes are create-only and crash-safe.</b> The bytes go to a temporary file in the target's own directory,
 * which is fsynced, then linked atomically to the key's path and the directory is fsynced. A hard link, unlike a
 * rename, fails when the key already exists, so two writers can never replace each other's object: the loser compares
 * bytes, and the same bytes count as success while different bytes are an error. Where the file system has no hard
 * links, an atomic rename that refuses an existing target is used instead.</p>
 *
 * <p>A target with a {@code directory} also lists and reads its objects there ({@link #list}, {@link #get}), as the
 * state history archive needs (ADR-076 D7). Temporary files and symbolic links are never listed or read.</p>
 */
final class FilePublicationStore implements StatePublicationStore {
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);
    private static final int COMPARE_BUFFER = 64 * 1024;

    private final Path directory;
    private final URI readBase;
    private final HttpClient http;

    private FilePublicationStore(Path directory, URI readBase) {
        this.directory = directory;
        this.readBase = readBase;
        this.http = readBase == null ? null : HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static FilePublicationStore of(StoreTarget target) {
        Path directory = target.setting("directory").map(value -> Path.of(value).toAbsolutePath().normalize())
                .orElse(null);
        URI readBase = target.setting("read-base-url").map(value -> readBase(target, value)).orElse(null);
        if (directory == null && readBase == null) {
            throw new IllegalArgumentException("a file store needs " + target.property("directory")
                    + " (or " + target.property("read-base-url") + " for a read-only target)");
        }
        // The directory is created by the first put, not here: a volume that is unavailable at start is a failing
        // store (retried by its callers), not a refused start.
        return new FilePublicationStore(directory, readBase);
    }

    private static URI readBase(StoreTarget target, String value) {
        try {
            URI uri = new URI(value.endsWith("/") ? value : value + "/");
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new URISyntaxException(value, "not a plain http(s) base URL");
            }
            return uri;
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException(target.property("read-base-url")
                    + " must be a plain http(s) URL without credentials, query or fragment");
        }
    }

    @Override
    public boolean canWrite() {
        return directory != null;
    }

    @Override
    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
        if (directory == null) {
            throw new IOException("this file store target is read-only");
        }
        Path target = resolve(key);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return existing(target, file);
        }
        Path parent = target.getParent();
        Files.createDirectories(parent);
        noSymlinks(target);
        Path temporary = parent.resolve(".tmp-" + UUID.randomUUID() + ".part");
        try {
            Files.copy(file, temporary, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (Files.size(temporary) != size) {
                throw new IOException("the source changed size while it was copied");
            }
            try {
                link(temporary, target);
            } catch (FileAlreadyExistsException raced) {
                return existing(target, file);
            }
            syncDirectory(parent);
            return PutResult.created();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void link(Path temporary, Path target) throws IOException {
        try {
            Files.createLink(target, temporary);
        } catch (FileAlreadyExistsException exists) {
            throw exists;
        } catch (IOException | UnsupportedOperationException noHardLinks) {
            // No hard links here (or not on this file system): a rename without REPLACE_EXISTING refuses an
            // existing target.
            Files.move(temporary, target);
        }
    }

    private static PutResult existing(Path target, Path file) throws IOException {
        if (sameBytes(target, file)) {
            return PutResult.alreadyPresent();
        }
        throw new IOException("the object already exists with different bytes");
    }

    private static boolean sameBytes(Path first, Path second) throws IOException {
        if (Files.size(first) != Files.size(second)) {
            return false;
        }
        try (InputStream a = new BufferedInputStream(Files.newInputStream(first));
             InputStream b = new BufferedInputStream(Files.newInputStream(second))) {
            byte[] left = new byte[COMPARE_BUFFER];
            byte[] right = new byte[COMPARE_BUFFER];
            while (true) {
                int n = a.readNBytes(left, 0, left.length);
                int m = b.readNBytes(right, 0, n == 0 ? right.length : n);
                if (n != m || !Arrays.equals(left, 0, n, right, 0, m)) {
                    return false;
                }
                if (n == 0) {
                    return true;
                }
            }
        }
    }

    private static void syncDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException notSupported) {
            // Some platforms cannot fsync a directory; the linked file itself is already durable.
        }
    }

    @Override
    public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (readBase != null) {
            return openHttp(key, maxBytes);
        }
        try {
            Path target = resolve(key);
            return Optional.of(new BoundedInputStream(Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS),
                    maxBytes));
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
    }

    @Override
    public boolean canList() {
        return directory != null;
    }

    @Override
    public List<Listed> list(String prefix) throws IOException {
        StatePublicationStore.requirePrefix(prefix);
        if (directory == null) {
            throw new UnsupportedOperationException("this file store target has no directory to list");
        }
        // The deepest directory the prefix names in full; keys below it are filtered by the prefix itself.
        int slash = prefix.lastIndexOf('/');
        Path start = directory.resolve(prefix.substring(0, slash < 0 ? 0 : slash)).normalize();
        List<Listed> listed = new ArrayList<>();
        if (!start.startsWith(directory) || !Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) {
            return listed;
        }
        if (!start.equals(directory)) {
            noSymlinks(start);
        }
        Files.walkFileTree(start, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws java.io.InterruptedIOException {
                if (Thread.currentThread().isInterrupted()) {
                    // A stopping caller does not wait for the rest of a large or stalled directory tree.
                    throw new java.io.InterruptedIOException("the listing was interrupted");
                }
                if (attributes.isRegularFile()) {
                    String key = directory.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                    if (key.startsWith(prefix) && StatePublicationStore.KEY.matcher(key).matches()) {
                        listed.add(new Listed(key, attributes.size()));
                    }
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException) {
                    // Removed while the listing ran.
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        });
        return listed;
    }

    @Override
    public Optional<InputStream> get(String key, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (directory == null) {
            throw new UnsupportedOperationException("this file store target has no directory to read");
        }
        try {
            return Optional.of(new BoundedInputStream(Files.newInputStream(resolve(key), LinkOption.NOFOLLOW_LINKS),
                    maxBytes));
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
    }

    private Optional<InputStream> openHttp(String key, long maxBytes) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(readBase.resolve(key)).timeout(HTTP_TIMEOUT).GET().build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the object");
        }
        if (response.statusCode() == 404) {
            response.body().close();
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("the read endpoint answered HTTP " + response.statusCode());
        }
        return Optional.of(new BoundedInputStream(response.body(), maxBytes,
                BoundedInputStream.deadlineFor(maxBytes)));
    }

    private Path resolve(String key) {
        StatePublicationStore.requireKey(key);
        if (directory == null) {
            throw new IllegalStateException("no directory");
        }
        Path resolved = directory.resolve(key).normalize();
        if (!resolved.startsWith(directory)) {
            throw new IllegalArgumentException("invalid publication object key");
        }
        noSymlinks(resolved);
        return resolved;
    }

    /**
     * Refuses a key whose path below the store directory passes through a symbolic link, so no link planted in a
     * shared directory can steer a read or a write elsewhere.
     */
    private void noSymlinks(Path resolved) {
        Path current = directory;
        for (Path part : directory.relativize(resolved)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("a publication object key passes through a symbolic link");
            }
        }
    }

    @Override
    public void close() {
        if (http != null) {
            http.close();
        }
    }
}
