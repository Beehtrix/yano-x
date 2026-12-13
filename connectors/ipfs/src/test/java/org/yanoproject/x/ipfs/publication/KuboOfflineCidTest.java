package org.yanoproject.x.ipfs.publication;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import org.yanoproject.x.framework.publication.UnixFsCid;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR-059 §3.3 (R4): the in-house UnixFS CIDs equal what a local, offline Kubo reports for the fixed {@code add}
 * flags, through the real store. Runs only where a Kubo binary is available ({@code -Dyano.ipfs.binary}, or a
 * non-script {@code ipfs} on the PATH), in a fresh temporary repository; the network gate compares the golden vectors
 * against both pinned Kubo versions.
 */
class KuboOfflineCidTest {
    private static Process daemon;
    private static Path repo;
    private static int apiPort;
    private static int gatewayPort;

    @BeforeAll
    static void startKubo() throws Exception {
        Optional<Path> binary = ipfs();
        assumeTrue(binary.isPresent(), "no ipfs binary on the PATH");
        repo = Files.createTempDirectory("yano-kubo-");
        apiPort = freePort();
        gatewayPort = freePort();
        run(binary.get(), "init", "--profile=test", "--empty-repo");
        // Only ever configure the repository this test created.
        assumeTrue(Files.isRegularFile(repo.resolve("config")), "Kubo did not honor IPFS_PATH");
        run(binary.get(), "config", "Addresses.API", "/ip4/127.0.0.1/tcp/" + apiPort);
        run(binary.get(), "config", "Addresses.Gateway", "/ip4/127.0.0.1/tcp/" + gatewayPort);
        ProcessBuilder builder = new ProcessBuilder(binary.get().toString(), "daemon", "--offline")
                .redirectErrorStream(true);
        builder.environment().put("IPFS_PATH", repo.toString());
        daemon = builder.start();
        BufferedReader out = new BufferedReader(new InputStreamReader(daemon.getInputStream(),
                StandardCharsets.UTF_8));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        for (String line = out.readLine(); line != null; line = out.readLine()) {
            if (line.contains("Daemon is ready")) {
                break;
            }
            assumeTrue(System.nanoTime() < deadline, "Kubo did not start");
        }
        Thread drain = new Thread(() -> {
            try {
                while (out.readLine() != null) {
                    // keep the pipe flowing
                }
            } catch (IOException ignored) {
                // the daemon stopped
            }
        });
        drain.setDaemon(true);
        drain.start();
    }

    @AfterAll
    static void stopKubo() throws Exception {
        if (daemon != null) {
            daemon.destroy();
            daemon.waitFor(10, TimeUnit.SECONDS);
            daemon.destroyForcibly();
        }
        if (repo != null) {
            try (var files = Files.walk(repo)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    @Test
    void kuboReportsTheInHouseCidAtTheChunkAndLinkBoundaries() throws Exception {
        int mib = 1024 * 1024;
        Random random = new Random(7);
        try (StatePublicationStore store = new IpfsPublicationStoreFactory().create(new StoreTarget("c", "ipfs", "k",
                "ipfs/k", false, Map.of("api-url", "http://127.0.0.1:" + apiPort,
                "gateway-url", "http://127.0.0.1:" + gatewayPort)))) {
            for (int size : new int[] {0, 1, mib, mib + 1, 3 * mib + 17}) {
                byte[] bytes = new byte[size];
                random.nextBytes(bytes);
                Path file = Files.createTempFile(repo, "object", ".bin");
                Files.write(file, bytes);
                byte[] cid = UnixFsCid.of(bytes);
                StatePublicationStore.PutResult result = store.put("v1/ns/cs/x-" + size + ".ysnap", file,
                        new byte[32], size, cid);
                assertThat(result.reportedCid()).as("size " + size).contains(UnixFsCid.toText(cid));
                try (InputStream in = store.open("v1/ns/cs/x-" + size + ".ysnap", Optional.of(cid), size)
                        .orElseThrow()) {
                    assertThat(in.readAllBytes()).isEqualTo(bytes);
                }
            }
        }
    }

    /**
     * G18: the library's golden boundary vectors (the pattern {@code i mod 251}), streamed through the real store and
     * Kubo; Kubo's reported CID must be the golden one. Objects above 200 MiB run only with
     * {@code -Dyano.publication.cid.large=true}.
     */
    @Test
    void kuboReportsTheGoldenBoundaryCids() throws Exception {
        Path vectors = Path.of("../../framework/publication/src/test/resources/unixfs-cid-vectors.txt");
        assumeTrue(Files.isRegularFile(vectors), "no golden vector file");
        boolean large = "true".equals(System.getProperty("yano.publication.cid.large"));
        byte[] block = new byte[251 * 4096];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (i % 251);
        }
        int checked = 0;
        try (StatePublicationStore store = new IpfsPublicationStoreFactory().create(new StoreTarget("c", "ipfs", "k",
                "ipfs/k", false, Map.of("api-url", "http://127.0.0.1:" + apiPort)))) {
            for (String line : Files.readAllLines(vectors)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.trim().split("\\s+");
                long size = Long.parseLong(fields[0]);
                if (size > 200L * 1024 * 1024 && !large) {
                    continue;
                }
                Path file = Files.createTempFile(repo, "golden", ".bin");
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(file))) {
                    for (long written = 0; written < size; ) {
                        int length = (int) Math.min(block.length, size - written);
                        out.write(block, 0, length);
                        written += length;
                    }
                }
                StatePublicationStore.PutResult result = store.put("v1/ns/cs/golden-" + size + ".ysnap", file,
                        new byte[32], size, new byte[36]);
                assertThat(result.reportedCid()).as("size " + size).contains(fields[1]);
                Files.delete(file);
                checked++;
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(6);
    }

    private static void run(Path binary, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 1];
        command[0] = binary.toString();
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("IPFS_PATH", repo.toString());
        Process process = builder.start();
        process.getInputStream().readAllBytes();
        assumeTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "ipfs " + arguments[0]);
    }

    /**
     * The Kubo binary: {@code -Dyano.ipfs.binary}, else an {@code ipfs} executable on the PATH that is not a script.
     * Wrapper scripts (such as IPFS Desktop's) may redirect {@code IPFS_PATH} to a user's own repository, which this
     * test must never touch.
     */
    private static Optional<Path> ipfs() {
        String configured = System.getProperty("yano.ipfs.binary", "");
        if (!configured.isBlank()) {
            Path candidate = Path.of(configured);
            return Files.isExecutable(candidate) && !script(candidate) ? Optional.of(candidate) : Optional.empty();
        }
        for (String entry : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            Path candidate = Path.of(entry, "ipfs");
            if (Files.isExecutable(candidate) && !script(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static boolean script(Path candidate) {
        try (InputStream in = Files.newInputStream(candidate)) {
            byte[] head = in.readNBytes(2);
            return head.length == 2 && head[0] == '#' && head[1] == '!';
        } catch (IOException unreadable) {
            return true;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
