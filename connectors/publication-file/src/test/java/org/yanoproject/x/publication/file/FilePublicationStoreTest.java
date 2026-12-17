package org.yanoproject.x.publication.file;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore.PutResult;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 D8g §7, design A.3: the local {@code file} store. */
class FilePublicationStoreTest {
    private static final String KEY = "v1/" + "ab".repeat(32) + "/cs/" + "00".repeat(32) + "-" + "11".repeat(32)
            + ".ysnap";
    private static final byte[] HASH = new byte[32];
    private static final byte[] CID = new byte[36];

    @TempDir
    Path dir;

    @Test
    void putIsCreateOnlyAndTheSameBytesCountAsSuccess() throws Exception {
        try (StatePublicationStore store = store(dir.resolve("a"))) {
            Path source = source("one", "change set bytes");
            assertThat(store.canWrite()).isTrue();
            assertThat(store.put(KEY, source, HASH, Files.size(source), CID).outcome())
                    .isEqualTo(PutResult.Outcome.CREATED);
            assertThat(store.put(KEY, source, HASH, Files.size(source), CID).outcome())
                    .isEqualTo(PutResult.Outcome.ALREADY_PRESENT);
            assertThat(read(store, KEY)).isEqualTo("change set bytes");

            Path other = source("two", "different bytes!");
            assertThatThrownBy(() -> store.put(KEY, other, HASH, Files.size(other), CID))
                    .isInstanceOf(IOException.class).hasMessageContaining("different bytes");
            assertThat(read(store, KEY)).isEqualTo("change set bytes");
            // No temporary file is left behind.
            try (Stream<Path> files = Files.walk(dir.resolve("a"))) {
                assertThat(files.filter(Files::isRegularFile).map(Path::getFileName).map(Path::toString))
                        .containsExactly(KEY.substring(KEY.lastIndexOf('/') + 1));
            }
        }
    }

    @Test
    void concurrentWritersOfTheSameBytesAllSucceedAndExactlyOneCreates() throws Exception {
        try (StatePublicationStore store = store(dir.resolve("shared"))) {
            Path source = source("same", "x".repeat(200_000));
            List<PutResult> results = race(8, writer -> store.put(KEY, source, HASH, Files.size(source), CID));
            assertThat(results).hasSize(8);
            assertThat(results).filteredOn(r -> r.outcome() == PutResult.Outcome.CREATED).hasSize(1);
            assertThat(read(store, KEY)).hasSize(200_000);
        }
    }

    @Test
    void concurrentWritersOfDifferentBytesNeverReplaceTheWinner() throws Exception {
        try (StatePublicationStore store = store(dir.resolve("contended"))) {
            List<Path> sources = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                sources.add(source("w" + i, String.valueOf(i).repeat(100_000)));
            }
            List<Object> outcomes = raceOutcomes(6, writer -> store.put(KEY, sources.get(writer), HASH,
                    Files.size(sources.get(writer)), CID));
            assertThat(outcomes).filteredOn(PutResult.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(IOException.class::isInstance).hasSize(5);
            String stored = read(store, KEY);
            assertThat(stored).hasSize(100_000);
            assertThat(stored.chars().distinct().count()).isEqualTo(1);
        }
    }

    @Test
    void readsAreBoundedAndAMissingObjectIsEmpty() throws Exception {
        try (StatePublicationStore store = store(dir.resolve("b"))) {
            assertThat(store.open(KEY, Optional.empty(), 100)).isEmpty();
            Path source = source("big", "y".repeat(1_000));
            store.put(KEY, source, HASH, 1_000, CID);
            try (InputStream in = store.open(KEY, Optional.empty(), 999).orElseThrow()) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class)
                        .hasMessageContaining("exceeds");
            }
        }
    }

    @Test
    void keysCannotLeaveTheDirectory() throws Exception {
        try (StatePublicationStore store = store(dir.resolve("c"))) {
            Path source = source("k", "z");
            assertThatThrownBy(() -> store.put("v1/../../etc/passwd", source, HASH, 1, CID))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.open("/etc/passwd", Optional.empty(), 10))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.put("v1/A/B", source, HASH, 1, CID))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** G17: a symbolic link planted on a key's path never steers a write or a read outside the store. */
    @Test
    void aSymlinkedParentIsRefusedForPutAndOpen() throws Exception {
        Path root = dir.resolve("linked");
        Path outside = Files.createDirectories(dir.resolve("outside"));
        try (StatePublicationStore store = store(root)) {
            String namespace = KEY.substring(0, KEY.indexOf("/cs/"));
            Files.createDirectories(root.resolve(namespace));
            Files.createSymbolicLink(root.resolve(namespace).resolve("cs"), outside);
            Path source = source("link", "bytes");
            assertThatThrownBy(() -> store.put(KEY, source, HASH, 5, CID))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("symbolic link");
            Files.writeString(outside.resolve(KEY.substring(KEY.lastIndexOf('/') + 1)), "planted");
            assertThatThrownBy(() -> store.open(KEY, Optional.empty(), 100))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("symbolic link");
            try (Stream<Path> files = Files.list(outside)) {
                assertThat(files.count()).isEqualTo(1);
            }
        }
    }

    @Test
    void readBaseUrlServesTheDirectoryOverHttp() throws Exception {
        Path root = dir.resolve("served");
        try (StatePublicationStore writer = store(root)) {
            Path source = source("http", "served bytes");
            writer.put(KEY, source, HASH, Files.size(source), CID);
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            Path file = root.resolve(exchange.getRequestURI().getPath().substring("/pub/".length()));
            try {
                byte[] body = Files.readAllBytes(file);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (NoSuchFileException | StringIndexOutOfBoundsException absent) {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/pub";
            try (StatePublicationStore reader = new FilePublicationStoreFactory().create(new StoreTarget("c", "file",
                    "ro", "file/ro", false, Map.of("read-base-url", base)))) {
                assertThat(reader.canWrite()).isFalse();
                assertThat(read(reader, KEY)).isEqualTo("served bytes");
                String absent = KEY.replace("-" + "11".repeat(32), "-" + "22".repeat(32));
                assertThat(reader.open(absent, Optional.empty(), 100)).isEmpty();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void settingsAreCheckedWithTheExactPropertyName() {
        FilePublicationStoreFactory factory = new FilePublicationStoreFactory();
        assertThat(factory.type()).isEqualTo("file");
        assertThatThrownBy(() -> factory.create(new StoreTarget("c", "file", "a", "file/a", false, Map.of())))
                .hasMessageContaining("yano.app-chain.state-publication-stores.file.targets.a.directory");
        assertThatThrownBy(() -> factory.create(new StoreTarget("c", "file", "a", "file/a", true,
                Map.of("directory", dir.toString()))))
                .hasMessageContaining("state-publication-stores.file.targets.a.independent=false");
        assertThatThrownBy(() -> factory.create(new StoreTarget("c", "file", "a", "file/a", false,
                Map.of("read-base-url", "http://user:secret@host/x"))))
                .hasMessageContaining("read-base-url").hasMessageNotContaining("secret");
    }

    /** ADR-076 D7: the history archive lists and reads back a directory target's objects; temporaries are hidden. */
    @Test
    void listsAndReadsBackItsObjects() throws Exception {
        Path root = dir.resolve("history");
        try (StatePublicationStore store = store(root)) {
            assertThat(store.canList()).isTrue();
            String prefix = "v1/" + "ab".repeat(32) + "/history/";
            String first = prefix + "segments/1-10-0123456789abcdef/changes-0.parquet";
            String second = prefix + "segments/1-10-0123456789abcdef/manifest.json";
            String other = "v1/" + "cd".repeat(32) + "/history/segments/1-1-0123456789abcdef/manifest.json";
            Path bytes = source("first", "0123456789");
            Path manifest = source("manifest", "{}");
            store.put(first, bytes, HASH, 10, CID);
            store.put(second, manifest, HASH, 2, CID);
            store.put(other, manifest, HASH, 2, CID);
            Files.writeString(root.resolve(prefix + "segments/1-10-0123456789abcdef/.tmp-x.part"), "partial");

            assertThat(store.list(prefix)).containsExactlyInAnyOrder(
                    new StatePublicationStore.Listed(first, 10), new StatePublicationStore.Listed(second, 2));
            assertThat(store.list(prefix + "segments/1-10-0123456789abcdef/manifest"))
                    .containsExactly(new StatePublicationStore.Listed(second, 2));
            assertThat(store.list(prefix + "snapshots/")).isEmpty();
            assertThat(store.list("v1/")).hasSize(3);
            try (InputStream in = store.get(first, 10).orElseThrow()) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("0123456789");
            }
            try (InputStream in = store.get(first, 5).orElseThrow()) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class);
            }
            assertThat(store.get(prefix + "segments/absent/manifest.json", 10)).isEmpty();
            assertThatThrownBy(() -> store.list("../")).isInstanceOf(IllegalArgumentException.class);
        }
        StoreTarget readOnly = new StoreTarget("c", "file", "a", "file/a", false,
                Map.of("read-base-url", "http://127.0.0.1:1/x"));
        try (StatePublicationStore store = new FilePublicationStoreFactory().create(readOnly)) {
            assertThat(store.canList()).isFalse();
        }
    }

    /**
     * ADR-076 D7: the directory is made by the first put, so a volume unavailable at start fails the puts (the
     * archive retries them) instead of the start; a listing stops when its thread is interrupted.
     */
    @Test
    void anUnavailableDirectoryFailsPutsNotTheStartAndAListingStopsOnInterrupt() throws Exception {
        Path blocker = Files.writeString(dir.resolve("not-a-directory"), "x");
        String key = "v1/" + "ab".repeat(32) + "/history/segments/1-10-0123456789abcdef/manifest.json";
        try (StatePublicationStore store = store(blocker.resolve("store"))) {
            assertThat(store.canList()).isTrue();
            assertThat(store.list("v1/")).isEmpty();
            assertThatThrownBy(() -> store.put(key, source("blocked", "{}"), HASH, 2, CID))
                    .isInstanceOf(IOException.class);
        }
        Path later = dir.resolve("later");
        try (StatePublicationStore store = store(later)) {
            assertThat(later).doesNotExist();
            store.put(key, source("later", "{}"), HASH, 2, CID);
            assertThat(store.list("v1/")).hasSize(1);
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> store.list("v1/")).isInstanceOf(java.io.InterruptedIOException.class);
            } finally {
                Thread.interrupted();
            }
        }
    }

    private StatePublicationStore store(Path directory) {
        return new FilePublicationStoreFactory().create(new StoreTarget("c", "file", "a", "file/a", false,
                Map.of("directory", directory.toString())));
    }

    private Path source(String name, String content) throws IOException {
        Path file = dir.resolve("src-" + name);
        Files.writeString(file, content);
        return file;
    }

    private static String read(StatePublicationStore store, String key) throws IOException {
        try (InputStream in = store.open(key, Optional.empty(), Long.MAX_VALUE).orElseThrow()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private interface Writer<T> {
        T write(int writer) throws Exception;
    }

    private static <T> List<T> race(int writers, Writer<T> write) throws Exception {
        List<T> results = new ArrayList<>();
        for (Object outcome : raceOutcomes(writers, write)) {
            if (outcome instanceof Exception failure) {
                throw failure;
            }
            @SuppressWarnings("unchecked") T result = (T) outcome;
            results.add(result);
        }
        return results;
    }

    private static List<Object> raceOutcomes(int writers, Writer<?> write) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                int writer = i;
                Callable<Object> task = () -> {
                    start.await();
                    try {
                        return write.write(writer);
                    } catch (Exception failure) {
                        return failure;
                    }
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> future : futures) {
                outcomes.add(future.get());
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }
}
