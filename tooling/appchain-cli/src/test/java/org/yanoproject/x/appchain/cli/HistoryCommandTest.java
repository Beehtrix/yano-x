package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryArchiveFixture;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code yano.sh appchain history} (ADR-076 D8) over an archive written by the real sealer and folder, with a stub
 * node as the trust source: answers carry the node's root, unsealed heights are not ready, a root that differs is
 * refused naming its height, verify writes markers, and serve answers the node's proof route read-only.
 */
@Timeout(180)
class HistoryCommandTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();
    private static final String NAMESPACE = "cd".repeat(32);

    @TempDir
    Path directory;

    private StateHistoryArchiveFixture.Archive archive;
    private HttpServer node;
    private final Map<Long, byte[]> forgedRoots = new ConcurrentHashMap<>();
    /** ADR-076 D11: heights whose first message the node reports with another sender sequence. */
    private final Set<Long> forgedStubs = ConcurrentHashMap.newKeySet();
    /** Heights below this had their messages dropped by the node ({@code prune-history}, ADR-071 D9). */
    private volatile long messagesKeptFrom = 1;
    /** The node serves empty block pages, as while it restarts. */
    private volatile boolean noBlocks;
    /** {@code storage.history} of the node's status. */
    private volatile Map<String, Object> history = Map.of("storeNamespace", NAMESPACE);
    /** The node's L1-confirmed anchors, by height: their state root. */
    private final Map<Long, byte[]> anchors = new ConcurrentHashMap<>();
    /** When set, the node answers every anchor request with the anchor at this height. */
    private volatile Long anchorAnswered;
    /** Heights below this are outside the node's trie-version window (410 STATE_PRUNED). */
    private volatile long windowStart = 1;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void archiveAndNode() throws Exception {
        archive = StateHistoryArchiveFixture.write(directory.resolve("ledger"), 23, 5, 10, 76, true, true);
        node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String chain = "/api/v1/app-chain/chains/" + archive.chainId();
        node.createContext("/api/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();
            Object body;
            int status = 200;
            if (path.startsWith(chain + "/state/proof/")) {
                long height = Long.parseLong(query.replaceAll(".*height=(\\d+).*", "$1"));
                if (height < windowStart) {
                    status = 410;
                    body = Map.of("code", "STATE_PRUNED", "height", height);
                } else {
                    byte[] key = HEX.parseHex(path.substring((chain + "/state/proof/").length()));
                    StateHistoryArchiveFixture.Proved proved = archive.prover().prove(height, key);
                    String root = HEX.formatHex(archive.roots().get(height));
                    Map<String, Object> proof = new java.util.LinkedHashMap<>();
                    proof.put("committedHeight", height);
                    proof.put("stateRoot", root);
                    proof.put("key", HEX.formatHex(key));
                    proof.put("presence", proved.value() == null ? "ABSENT" : "PRESENT");
                    if (proved.value() != null) {
                        proof.put("valueHex", HEX.formatHex(proved.value()));
                    }
                    proof.put("proofWireHex", HEX.formatHex(proved.proofWire()));
                    proof.put("block", Map.of("height", height, "stateRoot", root));
                    proof.put("finalityCertificate", Map.of("scheme", "test", "signatures", List.of()));
                    body = proof;
                }
            } else if (path.equals(chain + "/anchor/commitment")) {
                Long height = query == null ? anchors.keySet().stream().max(Long::compare).orElse(null)
                        : Long.valueOf(query.replaceAll(".*height=(\\d+).*", "$1"));
                if (anchorAnswered != null) {
                    height = anchorAnswered;
                }
                if (height == null || !anchors.containsKey(height)) {
                    status = 404;
                    body = Map.of("code", "CONFIRMED_ANCHOR_UNAVAILABLE");
                } else {
                    body = Map.of("chainId", archive.chainId(), "mode", "script", "anchoredHeight", height,
                            "stateRoot", HEX.formatHex(anchors.get(height)), "blockHash", "bb".repeat(32),
                            "transactionHash", "cc".repeat(32), "l1Slot", 1234);
                }
            } else if (path.equals(chain + "/state/identity")) {
                body = Map.of("genesisId", archive.genesisIdHex(), "profile", archive.stateProfile(),
                        "proofEncodingId", "mpf-proof-wire");
            } else if (path.equals(chain + "/status")) {
                body = Map.of("storage", Map.of("history", history));
            } else if (path.equals(chain + "/tip")) {
                body = Map.of("height", archive.tipHeight());
            } else if (path.startsWith(chain + "/blocks/")) {
                long height = Long.parseLong(path.substring((chain + "/blocks/").length()));
                if (height > archive.tipHeight()) {
                    status = 404;
                    body = Map.of("error", "No app block at height " + height);
                } else {
                    // The stubs of a stripped block: bodies and proofs gone, every other field kept.
                    List<Map<String, Object>> messages = new ArrayList<>();
                    boolean dropped = height < messagesKeptFrom;
                    for (var message : dropped
                            ? List.<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage>of()
                            : archive.messages().get(height)) {
                        Map<String, Object> stub = new java.util.LinkedHashMap<>();
                        stub.put("messageId", message.getMessageIdHex());
                        stub.put("topic", message.getTopic());
                        stub.put("sender", HEX.formatHex(message.getSender()));
                        stub.put("senderSeq", message.getSenderSeq()
                                + (messages.isEmpty() && forgedStubs.contains(height) ? 1 : 0));
                        stub.put("bodyHex", "");
                        stub.put("version", message.getVersion());
                        stub.put("chainId", message.getChainId());
                        stub.put("expiresAt", message.getExpiresAt());
                        stub.put("authScheme", message.getAuthScheme());
                        messages.add(stub);
                    }
                    body = dropped
                            ? Map.of("height", height, "messages", messages, "bodiesPruned", true, "messagesPruned",
                            true)
                            : Map.of("height", height, "messages", messages, "bodiesPruned", true);
                }
            } else if (path.equals(chain + "/blocks")) {
                long from = Long.parseLong(exchange.getRequestURI().getQuery().replaceAll(".*from=(\\d+).*", "$1"));
                List<Map<String, Object>> blocks = new ArrayList<>();
                for (long height = from; !noBlocks && height < from + 200 && height <= archive.tipHeight();
                     height++) {
                    byte[] root = forgedRoots.getOrDefault(height, archive.roots().get(height));
                    // A block whose messages were dropped counts them from its entry: 0 where it has none.
                    blocks.add(height < messagesKeptFrom
                            ? Map.of("height", height, "stateRoot", HEX.formatHex(root), "messageCount", 0,
                            "messagesPruned", true)
                            : Map.of("height", height, "stateRoot", HEX.formatHex(root), "messageCount",
                            archive.messages().get(height).size()));
                }
                body = Map.of("tipHeight", archive.tipHeight(), "blocks", blocks);
            } else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        node.start();
    }

    @AfterEach
    void stopNode() {
        node.stop(0);
    }

    @Test
    void proveAndStateAnswerWithTheTrustedRoot() throws Exception {
        for (long height : new long[]{3, 10, 13, 20}) {
            for (int account = 0; account < 20; account += 7) {
                String key = "acct/" + account;
                out.reset();
                assertThat(run("prove", "--height", Long.toString(height), "--key-text", key)).as(err.toString())
                        .isZero();
                JsonNode answer = JSON.readTree(out.toString(StandardCharsets.UTF_8));
                assertThat(answer.path("stateRoot").asText()).isEqualTo(HEX.formatHex(archive.roots().get(height)));
                String expected = archive.states().get(height).get(key);
                assertThat(answer.path("presence").asText()).isEqualTo(expected == null ? "ABSENT" : "PRESENT");
                if (expected != null) {
                    assertThat(answer.path("valueHex").asText())
                            .isEqualTo(HEX.formatHex(expected.getBytes(StandardCharsets.UTF_8)));
                }
                assertThat(answer.path("proofWireHex").asText()).isNotEmpty();
                assertThat(answer.path("key").asText())
                        .isEqualTo(HEX.formatHex(key.getBytes(StandardCharsets.UTF_8)));
                assertThat(answer.path("committedHeight").asLong()).isEqualTo(height);
                assertThat(answer.has("keyHex")).isFalse();
                assertThat(answer.has("valueHex")).isEqualTo(expected != null);
                assertThat(answer.path("baseHeight").asLong()).isEqualTo(height / 10 * 10);
            }
        }
        out.reset();
        assertThat(run("state", "--height", "7", "--key", HEX.formatHex("acct/1".getBytes(StandardCharsets.UTF_8))))
                .isZero();
        assertThat(JSON.readTree(out.toString(StandardCharsets.UTF_8)).has("proofWireHex")).isFalse();
    }

    @Test
    void unsealedHeightsAreNotReadyAndUnknownHeightsFail() {
        assertThat(run("prove", "--height", "22", "--key-text", "acct/1")).isEqualTo(CliException.NOT_READY);
        assertThat(err.toString()).contains("not sealed yet");
        assertThat(run("prove", "--height", "40", "--key-text", "acct/1")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("above the trusted tip");
        assertThat(run("prove", "--height", "4")).isEqualTo(CliException.USAGE);
        assertThat(run("rebuild")).isEqualTo(CliException.USAGE);
    }

    /** H3: a trusted root the archive does not rebuild is refused, naming the height; verify stops there. */
    @Test
    void aRootThatDiffersIsRefusedAtItsHeight() throws Exception {
        forgedRoots.put(14L, new byte[32]);
        assertThat(run("prove", "--height", "14", "--key-text", "acct/1")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("refused at height 14");
        assertThat(run("prove", "--height", "15", "--key-text", "acct/1")).isZero();
        assertThat(run("verify")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Refused at height 14");
    }

    @Test
    void verifyWritesMarkersForWhatPassed() throws Exception {
        assertThat(run("verify")).as(err.toString()).isZero();
        assertThat(out.toString()).contains("20 heights verified").contains("Segments verified: 4")
                .contains("snapshots verified: 2");
        try (var segments = Files.list(archive.directory().resolve("markers/verified/segments"));
             var snapshots = Files.list(archive.directory().resolve("markers/verified/snapshots"))) {
            assertThat(segments.count()).isEqualTo(4);
            assertThat(snapshots.count()).isEqualTo(2);
        }
    }

    /** Nothing checked, or less than the range asked for, is a failure, never a pass. */
    @Test
    void verifyFailsWhenNothingOrLessThanAskedIsChecked() {
        assertThat(run("verify", "--from", "30")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Nothing checked");
        err.reset();
        assertThat(run("verify", "--from", "11", "--to", "22")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Incomplete: checked 11..20 of the requested 11..22");
        err.reset();
        assertThat(run("verify", "--from", "11", "--to", "20")).as(err.toString()).isZero();
    }

    /** A node that serves no root for a height stops the command; nothing is marked bad. */
    @Test
    void aNodeWithoutTheRootStopsTheCommandAndMarksNothing() throws Exception {
        noBlocks = true;
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Stopped: the trusted node gave no state root");
        assertThat(run("verify")).isEqualTo(CliException.FAILURE);
        assertThat(archive.directory().resolve("markers/bad")).doesNotExist();
        noBlocks = false;
        out.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1")).as(err.toString()).isZero();
        assertThat(JSON.readTree(out.toString(StandardCharsets.UTF_8)).path("baseHeight").asLong()).isEqualTo(10);
    }

    /** --work names a parent: the tool makes and deletes a directory of its own there and touches nothing else. */
    @Test
    void theWorkOptionIsAParentTheToolOnlyAddsTo() throws Exception {
        Path work = Files.createDirectories(directory.resolve("shared"));
        Path other = Files.writeString(work.resolve("notes.txt"), "keep");
        assertThat(run("prove", "--height", "12", "--key-text", "acct/3", "--work", work.toString()))
                .as(err.toString()).isZero();
        assertThat(names(work)).containsExactlyInAnyOrder("notes.txt", HistoryScratch.DIRECTORY);
        assertThat(other).hasContent("keep");
        assertThat(emptyScratch(work)).as("the rebuild's directory is deleted when the command ends").isTrue();
    }

    /**
     * A killed run leaves its scratch directory behind: the next run deletes those in yano-history-scratch whose lock no
     * process holds, and nothing else (a live process's, other names, links and what they point to, and anything
     * directly under --work, such as an archive whose name looks like scratch).
     */
    @Test
    void aRunDeletesTheScratchLeftByAProcessThatIsGone() throws Exception {
        Path work = Files.createDirectories(directory.resolve("left"));
        Path scratch = Files.createDirectories(work.resolve(HistoryScratch.DIRECTORY));
        long gone = goneProcessId();
        long alive = ProcessHandle.current().parent().orElseThrow().pid();
        Path dead = Files.createDirectories(scratch.resolve(gone + "-123/yano-history-" + gone + "-1/base-1"));
        Files.writeString(dead.resolve("000001.sst"), "materialized");
        Files.createFile(scratch.resolve(gone + "-123" + HistoryScratch.LOCK));
        Files.createFile(scratch.resolve(gone + "-127" + HistoryScratch.LOCK));
        Files.createDirectories(scratch.resolve(alive + "-124"));
        Files.createDirectories(scratch.resolve("notes-" + gone));
        Path outside = Files.createDirectories(directory.resolve("outside"));
        Path kept = Files.writeString(outside.resolve("keep.txt"), "keep");
        Files.createSymbolicLink(scratch.resolve(gone + "-125"), outside);
        Path archive = Files.createDirectories(work.resolve("yano-history-2025-12"));
        Path archived = Files.writeString(archive.resolve("segment"), "keep");
        Path deadLookalike = Files.createDirectories(work.resolve("yano-history-" + gone + "-126"));

        try (FileChannel live = locked(scratch.resolve(alive + "-124" + HistoryScratch.LOCK))) {
            assertThat(run("prove", "--height", "12", "--key-text", "acct/3", "--work", work.toString()))
                    .as(err.toString()).isZero();
        }

        assertThat(names(scratch)).contains(alive + "-124", alive + "-124" + HistoryScratch.LOCK, "notes-" + gone,
                gone + "-125").doesNotContain(gone + "-123", gone + "-123" + HistoryScratch.LOCK,
                gone + "-127" + HistoryScratch.LOCK);
        assertThat(kept).hasContent("keep");
        assertThat(archived).hasContent("keep");
        assertThat(deadLookalike).isDirectory();
    }

    /**
     * A restarted container runs as the same process id as the one that was killed (PID 1): the directory that one
     * left carries this process's id, but its lock is free, so it is deleted.
     */
    @Test
    void aRunDeletesTheScratchLeftByAKilledProcessWithItsProcessId() throws Exception {
        Path work = Files.createDirectories(directory.resolve("restarted"));
        long self = ProcessHandle.current().pid();
        Path scratch = Files.createDirectories(work.resolve(HistoryScratch.DIRECTORY));
        Path left = Files.createDirectories(scratch.resolve(self + "-1/yano-history-" + self + "-2/base-1"));
        Files.writeString(left.resolve("000001.sst"), "materialized");
        Files.createFile(scratch.resolve(self + "-1" + HistoryScratch.LOCK));
        Files.createDirectories(scratch.resolve(self + "-3"));

        Path own = HistoryScratch.prepare(work);

        assertThat(names(scratch)).containsExactlyInAnyOrder(own.getFileName().toString(),
                own.getFileName() + HistoryScratch.LOCK, HistoryScratch.GUARD);
        HistoryScratch.deleteOwnForTesting();
        assertThat(names(scratch)).containsExactly(HistoryScratch.GUARD);
    }

    /**
     * On exit (the shutdown hook) a process deletes exactly the scratch directory it made: not another one with its
     * process id, and not one of another process.
     */
    @Test
    void exitDeletesOnlyTheDirectoryThisProcessMade() throws Exception {
        Path work = Files.createDirectories(directory.resolve("exit"));
        long self = ProcessHandle.current().pid();
        long other = ProcessHandle.current().parent().orElseThrow().pid();
        Path scratch = Files.createDirectories(work.resolve(HistoryScratch.DIRECTORY));
        Path otherProcess = Files.createDirectories(scratch.resolve(other + "-2"));
        try (FileChannel live = locked(scratch.resolve(other + "-2" + HistoryScratch.LOCK))) {
            Path own = HistoryScratch.prepare(work);
            Path samePid = Files.createDirectories(scratch.resolve(self + "-1"));
            Files.writeString(Files.createDirectories(own.resolve("yano-history-" + self + "-3/base-1"))
                    .resolve("000001.sst"), "materialized");
            Path fetched = HistoryScratch.fetchDirectory(own);

            HistoryScratch.deleteOwnForTesting();

            assertThat(own).doesNotExist();
            assertThat(fetched).doesNotExist();
            assertThat(Path.of(own + HistoryScratch.LOCK)).doesNotExist();
            assertThat(samePid).isDirectory();
            assertThat(otherProcess).isDirectory();
        }
    }

    /**
     * Sweeping and making a directory wait for another process that is doing so: while one holds the lock on
     * {@code .sweep}, a prepare neither probes nor makes anything.
     */
    @Test
    void prepareWaitsForAnotherProcessThatIsSweeping() throws Exception {
        Path work = Files.createDirectories(directory.resolve("guarded"));
        Path scratch = Files.createDirectories(work.resolve(HistoryScratch.DIRECTORY));
        Path left = Files.createDirectories(scratch.resolve(goneProcessId() + "-1"));
        Path holder = Files.writeString(directory.resolve("Hold.java"), """
                import java.nio.channels.FileChannel;
                import java.nio.file.*;
                public class Hold {
                    public static void main(String[] args) throws Exception {
                        try (FileChannel channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE); var lock = channel.lock()) {
                            System.out.println("locked");
                            System.out.flush();
                            System.in.read();
                        }
                    }
                }
                """);
        String javaCommand = ProcessHandle.current().info().command().orElseThrow();
        // stderr stays apart (the JVM may print notices there, such as "Picked up JAVA_TOOL_OPTIONS")
        Process other = new ProcessBuilder(javaCommand, holder.toString(),
                scratch.resolve(HistoryScratch.GUARD).toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var output = new java.io.BufferedReader(new java.io.InputStreamReader(other.getInputStream(),
                    StandardCharsets.UTF_8));
            String line;
            do {
                line = output.readLine();
            } while (line != null && !line.equals("locked"));
            assertThat(line).as("the other process holds the guard").isEqualTo("locked");
            var prepared = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return HistoryScratch.prepare(work);
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            Thread.sleep(500);
            assertThat(prepared).as("waits for the other process").isNotDone();
            assertThat(left).as("not swept while the other process holds the guard").isDirectory();
            other.getOutputStream().close(); // the other process releases the guard and exits
            Path own = prepared.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(own).isDirectory();
            assertThat(left).doesNotExist();
        } finally {
            other.destroy();
            HistoryScratch.deleteOwnForTesting();
        }
    }

    /** A lock file held as a running process holds its own. */
    private static FileChannel locked(Path lockFile) throws Exception {
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        assertThat(channel.tryLock()).isNotNull();
        return channel;
    }

    /** Only this process's own (empty) scratch directory is left under {@code work}'s yano-history-scratch. */
    private static boolean emptyScratch(Path work) throws Exception {
        Path scratch = work.resolve(HistoryScratch.DIRECTORY);
        try (var entries = Files.walk(scratch)) {
            return entries.allMatch(path -> path.equals(scratch) || path.getParent().equals(scratch)
                    && path.getFileName().toString().startsWith(ProcessHandle.current().pid() + "-")
                    && (Files.isDirectory(path) || path.getFileName().toString().endsWith(HistoryScratch.LOCK))
                    || path.equals(scratch.resolve(HistoryScratch.GUARD)));
        }
    }

    private static long goneProcessId() throws Exception {
        Process process = new ProcessBuilder("true").start();
        process.waitFor();
        return process.pid();
    }

    @Test
    void serveAnswersTheProofRoute() throws Exception {
        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort()},
                Set.of("archive", "chain", "trust"), Set.of());
        try (HistoryCommand.Server server = HistoryCommand.Server.start(HistoryCommand.Session.open(args),
                "127.0.0.1", 0)) {
            String base = "http://127.0.0.1:" + server.port() + "/api/v1/app-chain/chains/" + archive.chainId()
                    + "/state/proof/" + HEX.formatHex("acct/2".getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> answered = get(base + "?height=12");
            assertThat(answered.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(answered.body()).path("stateRoot").asText())
                    .isEqualTo(HEX.formatHex(archive.roots().get(12L)));
            assertThat(get(base + "?height=22").statusCode()).isEqualTo(503);
            assertThat(get(base).statusCode()).isEqualTo(400);
            assertThat(get(base.replace(archive.chainId(), "other") + "?height=3").statusCode()).isEqualTo(404);
            forgedRoots.put(9L, new byte[32]);
            HttpResponse<String> refused = get(base + "?height=9");
            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(JSON.readTree(refused.body()).path("height").asLong()).isEqualTo(9);
        }
    }

    /**
     * ADR-076 D11, T20: {@code block} returns a height's archived messages checked against the node's stubs, and
     * refuses one the node's stubs contradict with the height, as {@code verify} does; {@code serve} answers the same.
     */
    @Test
    void blockAnswersTheArchivedMessagesCheckedAgainstTheNodesStubs() throws Exception {
        assertThat(run("block", "--height", "7")).as(err.toString()).isZero();
        JsonNode answer = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(answer.path("height").asLong()).isEqualTo(7);
        assertThat(answer.path("messages")).hasSize(2);
        var expected = archive.messages().get(7L).get(1);
        assertThat(answer.path("messages").get(1).path("messageId").asText()).isEqualTo(expected.getMessageIdHex());
        assertThat(answer.path("messages").get(1).path("bodyHex").asText()).isEqualTo(HEX.formatHex(
                expected.getBody()));
        assertThat(answer.path("messages").get(1).path("authProofHex").asText()).hasSize(128);

        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort()},
                Set.of("archive", "chain", "trust"), Set.of());
        try (HistoryCommand.Server server = HistoryCommand.Server.start(HistoryCommand.Session.open(args),
                "127.0.0.1", 0)) {
            String base = "http://127.0.0.1:" + server.port() + "/api/v1/app-chain/chains/" + archive.chainId()
                    + "/blocks/";
            HttpResponse<String> served = get(base + "7");
            assertThat(served.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(served.body()).path("messages").get(0).path("messageId").asText())
                    .isEqualTo(archive.messages().get(7L).get(0).getMessageIdHex());
            assertThat(get(base + "22").statusCode()).as("committed, not sealed").isEqualTo(503);
            forgedStubs.add(7L);
            HttpResponse<String> refused = get(base + "7");
            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(JSON.readTree(refused.body()).path("height").asLong()).isEqualTo(7);
        }

        err.reset();
        assertThat(run("block", "--height", "7")).isNotZero();
        assertThat(err.toString()).contains("height 7");
        out.reset();
        assertThat(run("verify")).isNotZero();
        assertThat(out.toString() + err).contains("height 7");
    }

    /**
     * ADR-076 D11: a trust node that dropped a height's messages is unavailable for it, not an empty block: {@code
     * block} and {@code verify} stop, for a good archive and for one that lost that height's messages, and no verified
     * marker goes.
     */
    @Test
    void aTrustNodeThatDroppedTheMessagesIsUnavailableNotAnEmptyBlock() throws Exception {
        assertThat(run("verify")).as(err.toString()).isZero();
        List<String> verified = verifiedMarkers();
        assertThat(verified).hasSize(4);
        messagesKeptFrom = 8;
        for (boolean lostMessages : new boolean[]{false, true}) {
            if (lostMessages) {
                StateHistoryArchiveFixture.dropMessages(archive.directory(), 7);
            }
            err.reset();
            assertThat(run("block", "--height", "7")).as(err.toString()).isEqualTo(CliException.FAILURE);
            assertThat(err.toString()).contains("Stopped").contains("messages of height 7");
            err.reset();
            assertThat(run("verify")).as(err.toString()).isEqualTo(CliException.FAILURE);
            assertThat(err.toString()).contains("Stopped").contains("no longer holds the messages");
            assertThat(verifiedMarkers()).isEqualTo(verified);
            assertThat(archive.directory().resolve("markers/bad")).doesNotExist();
        }
        messagesKeptFrom = 1;
        out.reset();
        assertThat(run("block", "--height", "8")).as(err.toString()).isZero();
    }

    private List<String> verifiedMarkers() throws Exception {
        try (var markers = Files.list(archive.directory().resolve("markers/verified/segments"))) {
            return markers.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    /** T20: {@code block} from a bucket alone, with no local archive. */
    @Test
    void blockWorksFromTheStoreAlone() throws Exception {
        Path bucket = directory.resolve("bucket");
        Path prefix = bucket.resolve("v1/" + NAMESPACE + "/history");
        copyTree(archive.directory().resolve("segments"), prefix.resolve("segments"));
        List<String> storeOnly = List.of("--store-dir", bucket.toString(), "--chain", archive.chainId(), "--trust",
                "http://127.0.0.1:" + node.getAddress().getPort(), "--work", directory.resolve("work").toString(),
                "--namespace", NAMESPACE);
        assertThat(runRaw(storeOnly, "block", "--height", "13")).as(err.toString()).isZero();
        JsonNode answer = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(answer.path("messages").get(0).path("messageId").asText())
                .isEqualTo(archive.messages().get(13L).get(0).getMessageIdHex());
    }

    /** One rebuild at a time: while one runs, others are told to come back, and nothing queues behind it. */
    @Test
    void serveAnswersBusyWhileARebuildRuns() throws Exception {
        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort()},
                Set.of("archive", "chain", "trust"), Set.of());
        try (HistoryCommand.Server server = HistoryCommand.Server.start(HistoryCommand.Session.open(args),
                "127.0.0.1", 0)) {
            String url = "http://127.0.0.1:" + server.port() + "/api/v1/app-chain/chains/" + archive.chainId()
                    + "/state/proof/" + HEX.formatHex("acct/2".getBytes(StandardCharsets.UTF_8)) + "?height=12";
            assertThat(server.holdRebuildForTesting()).isTrue();
            HttpResponse<String> busy = get(url);
            assertThat(busy.statusCode()).isEqualTo(503);
            assertThat(busy.headers().firstValue("Retry-After")).contains("5");
            assertThat(JSON.readTree(busy.body()).path("code").asText()).isEqualTo("BUSY");
            server.releaseRebuildForTesting();
            assertThat(get(url).statusCode()).isEqualTo(200);
        }
    }

    /**
     * T12 (ADR-076 D7): with the local archive gone, verify and prove work from a bucket alone (a file store here),
     * the namespace given or read from the trusted node; with a partial local archive the two are layered and
     * markers stay local.
     */
    @Test
    void verifyAndProveWorkFromTheStoreAlone() throws Exception {
        Path bucket = directory.resolve("bucket");
        Path prefix = bucket.resolve("v1/" + NAMESPACE + "/history");
        copyTree(archive.directory().resolve("segments"), prefix.resolve("segments"));
        copyTree(archive.directory().resolve("snapshots"), prefix.resolve("snapshots"));
        copyTree(archive.directory().resolve("entries"), prefix.resolve("entries"));
        String trust = "http://127.0.0.1:" + node.getAddress().getPort();
        List<String> storeOnly = List.of("--store-dir", bucket.toString(), "--chain", archive.chainId(), "--trust",
                trust, "--work", directory.resolve("work").toString());

        out.reset();
        assertThat(runRaw(storeOnly, "verify", "--namespace", NAMESPACE)).as(err.toString()).isZero();
        assertThat(out.toString()).contains("20 heights verified");
        out.reset();
        assertThat(runRaw(storeOnly, "prove", "--height", "13", "--key-text", "acct/1")).as(err.toString()).isZero();
        JsonNode answer = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(answer.path("stateRoot").asText()).isEqualTo(HEX.formatHex(archive.roots().get(13L)));
        assertThat(emptyScratch(directory.resolve("work"))).as("fetched files are deleted").isTrue();

        // Layered: the local archive lost its segments below 11; markers go to the local archive.
        Path local = archive.directory();
        try (var segments = Files.list(local.resolve("segments"))) {
            for (Path segment : segments.toList()) {
                if (Long.parseLong(segment.getFileName().toString().split("-")[0]) < 11) {
                    deleteTree(segment);
                }
            }
        }
        deleteTree(local.resolve("markers"));
        out.reset();
        List<String> layered = new ArrayList<>(storeOnly);
        layered.addAll(List.of("--archive", local.toString()));
        assertThat(runRaw(layered, "verify")).as(err.toString()).isZero();
        assertThat(out.toString()).contains("20 heights verified").contains("Segments verified: 4");
        try (var markers = Files.list(local.resolve("markers/verified/segments"))) {
            assertThat(markers.count()).isEqualTo(4);
        }

        // A part removed from the bucket while the local copy is gone is a gap.
        try (var segments = Files.list(prefix.resolve("segments"))) {
            Path first = segments.filter(path -> path.getFileName().toString().startsWith("1-")).findFirst()
                    .orElseThrow();
            try (var files = Files.list(first)) {
                Files.delete(files.filter(file -> !file.getFileName().toString().equals("manifest.json"))
                        .findFirst().orElseThrow());
            }
        }
        err.reset();
        assertThat(runRaw(layered, "prove", "--height", "3", "--key-text", "acct/1")).isNotZero();

        // A store type that is not on the class path, and a store without a namespace, are refused.
        err.reset();
        assertThat(runRaw(List.of("--store", "nowhere", "--chain", archive.chainId(), "--trust", trust), "verify"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("No store type 'nowhere'");
        err.reset();
        assertThat(runRaw(storeOnly, "verify", "--namespace", "nothex")).isEqualTo(CliException.USAGE);
    }

    // ---- the Q-A package (D8) ------------------------------------------------------------------------------------

    /**
     * ADR-071 Q-A rooted at the certified header of the node's tip: entry(H+1) proven under the tip's root carries
     * stateRoot(H), and the state proof verifies under it; a verifier re-checks both with the release-matched verifier.
     */
    @Test
    void proveCarriesTheQaPackageRootedAtTheCertifiedTip() throws Exception {
        out.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1")).as(err.toString()).isZero();
        JsonNode answer = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        JsonNode root = answer.path("trustedRoot");
        assertThat(root.path("source").asText()).isEqualTo("certified-header");
        assertThat(root.path("height").asLong()).isEqualTo(23);
        assertThat(root.path("stateRoot").asText()).isEqualTo(HEX.formatHex(archive.roots().get(23L)));
        assertThat(root.path("block").path("height").asLong()).isEqualTo(23);
        assertThat(root.has("finalityCertificate")).isTrue();
        verifyPackage(answer, 13);
        assertThat(answer.path("nextEntry").path("provenBy").asText()).isEqualTo("node");
    }

    /** Anchor trust: the entry chain ends at an L1 anchor the node confirmed; the package names its transaction. */
    @Test
    void proveWithAnAnchorChainsTheEntryToTheAnchoredRoot() throws Exception {
        anchors.put(20L, archive.roots().get(20L));
        anchors.put(15L, archive.roots().get(15L));
        out.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "15")).as(err.toString())
                .isZero();
        JsonNode at15 = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(at15.path("trustedRoot").path("source").asText()).isEqualTo("l1-anchor");
        assertThat(at15.path("trustedRoot").path("height").asLong()).isEqualTo(15);
        assertThat(at15.path("trustedRoot").path("anchor").path("transactionHash").asText())
                .isEqualTo("cc".repeat(32));
        verifyPackage(at15, 13);

        out.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "latest")).as(err.toString())
                .isZero();
        JsonNode latest = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(latest.path("trustedRoot").path("height").asLong()).isEqualTo(20);
        verifyPackage(latest, 13);
        String fromNode = latest.path("nextEntry").path("proofWireHex").asText();

        // The anchored height has left the node's trie-version window: a second rebuild at A from the archive
        // gives the same entry proof (H4).
        windowStart = 21;
        out.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "20")).as(err.toString())
                .isZero();
        JsonNode rebuilt = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(rebuilt.path("nextEntry").path("provenBy").asText()).isEqualTo("archive");
        assertThat(rebuilt.path("nextEntry").path("proofWireHex").asText()).isEqualTo(fromNode);
        verifyPackage(rebuilt, 13);

        // H = A: the anchor holds stateRoot(H) itself; no entry step.
        out.reset();
        assertThat(run("prove", "--height", "20", "--key-text", "acct/1", "--anchor", "20")).as(err.toString())
                .isZero();
        JsonNode same = JSON.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(same.has("nextEntry")).isFalse();
        assertThat(same.path("trustedRoot").path("stateRoot").asText()).isEqualTo(same.path("stateRoot").asText());
    }

    /** A missing anchor, one below H, and one whose root the node's header does not carry are refused. */
    @Test
    void aMissingLowOrWrongAnchorIsRefused() {
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "latest"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("No anchor");
        anchors.put(10L, archive.roots().get(10L));
        err.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "17"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("No anchor").contains("at height 17");
        err.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "10"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("below height 13");
        anchors.put(20L, new byte[32]);
        err.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "20"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("anchor's state root differs");
        err.reset();
        assertThat(run("state", "--height", "13", "--key-text", "acct/1", "--anchor", "20"))
                .isEqualTo(CliException.USAGE);
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "soon"))
                .isEqualTo(CliException.USAGE);
    }

    /** Codex 11: an anchor record for another height than the one asked for is refused. */
    @Test
    void anAnchorForAnotherHeightIsRefused() {
        anchors.put(15L, archive.roots().get(15L));
        anchors.put(20L, archive.roots().get(20L));
        anchorAnswered = 20L;
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "15"))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("asked for the anchor at height 15").contains("at height 20");
        err.reset();
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1", "--anchor", "latest")).as(err.toString())
                .isZero();
    }

    /** Codex 9: without --anchor the root is the tip, always in the node's window; a 410 means the tip moved. */
    @Test
    void aTipThatLeftTheWindowAsksForARerun() {
        windowStart = archive.tipHeight() + 1;
        assertThat(run("prove", "--height", "13", "--key-text", "acct/1")).isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("the tip moved, run again");
    }

    /** {@code serve} answers with {@code prove}'s Q-A package, with the same anchor choices and refusals. */
    @Test
    void serveAnswersWithTheQaPackage() throws Exception {
        anchors.put(15L, archive.roots().get(15L));
        anchors.put(10L, archive.roots().get(10L));
        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort()},
                Set.of("archive", "chain", "trust"), Set.of());
        try (HistoryCommand.Server server = HistoryCommand.Server.start(HistoryCommand.Session.open(args),
                "127.0.0.1", 0)) {
            String base = "http://127.0.0.1:" + server.port() + "/api/v1/app-chain/chains/" + archive.chainId()
                    + "/state/proof/" + HEX.formatHex("acct/1".getBytes(StandardCharsets.UTF_8)) + "?height=13";
            HttpResponse<String> tip = get(base);
            assertThat(tip.statusCode()).as(tip.body()).isEqualTo(200);
            JsonNode atTip = JSON.readTree(tip.body());
            assertThat(atTip.path("trustedRoot").path("source").asText()).isEqualTo("certified-header");
            assertThat(atTip.path("trustedRoot").path("height").asLong()).isEqualTo(23);
            verifyPackage(atTip, 13);

            HttpResponse<String> anchored = get(base + "&anchor=15");
            assertThat(anchored.statusCode()).as(anchored.body()).isEqualTo(200);
            JsonNode at15 = JSON.readTree(anchored.body());
            assertThat(at15.path("trustedRoot").path("source").asText()).isEqualTo("l1-anchor");
            assertThat(at15.path("trustedRoot").path("height").asLong()).isEqualTo(15);
            verifyPackage(at15, 13);

            assertThat(get(base + "&anchor=17").statusCode()).isEqualTo(404);
            assertThat(get(base + "&anchor=10").statusCode()).isEqualTo(409);
            assertThat(get(base + "&anchor=soon").statusCode()).isEqualTo(400);
        }
    }

    /** Checks a package as an independent verifier does, from its fields alone. */
    private void verifyPackage(JsonNode answer, long height) {
        byte[] trusted = HEX.parseHex(answer.path("trustedRoot").path("stateRoot").asText());
        JsonNode entry = answer.path("nextEntry");
        assertThat(entry.path("height").asLong()).isEqualTo(height + 1);
        byte[] entryKey = org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .blockKey(height + 1);
        assertThat(entry.path("key").asText()).isEqualTo(HEX.formatHex(entryKey));
        byte[] entryValue = HEX.parseHex(entry.path("valueHex").asText());
        assertThat(org.yanoproject.x.framework.proof.AppChainProofVerifier.verify(archive.stateProfile(),
                org.yanoproject.x.framework.proof.AppChainProofVerifier.Presence.PRESENT, trusted, entryKey,
                entryValue, HEX.parseHex(entry.path("proofWireHex").asText()))).isTrue();
        byte[] parent = org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .decode(entryValue).parentStateRoot();
        assertThat(HEX.formatHex(parent)).isEqualTo(answer.path("stateRoot").asText())
                .isEqualTo(entry.path("parentStateRoot").asText())
                .isEqualTo(HEX.formatHex(archive.roots().get(height)));
        byte[] value = answer.has("valueHex") ? HEX.parseHex(answer.path("valueHex").asText()) : null;
        assertThat(org.yanoproject.x.framework.proof.AppChainProofVerifier.verify(archive.stateProfile(),
                value == null ? org.yanoproject.x.framework.proof.AppChainProofVerifier.Presence.ABSENT
                        : org.yanoproject.x.framework.proof.AppChainProofVerifier.Presence.PRESENT, parent,
                HEX.parseHex(answer.path("key").asText()), value,
                HEX.parseHex(answer.path("proofWireHex").asText()))).isTrue();
    }

    // ---- import (D9) --------------------------------------------------------------------------------------------

    /**
     * The node's archive lost heights 6..10 (its status reports the gap); a replay archive node's archive holds them.
     * Import copies the overlapping segment and snapshot under their own names after checking them, and the node's
     * archive answers there again.
     */
    @Test
    void importFillsTheNodesGapFromAReplayArchive() throws Exception {
        Path nodeArchive = nodeArchiveWithGap();
        out.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", archive.directory().toString()))
                .as(err.toString()).isZero();
        assertThat(out.toString()).contains("Gaps to fill: 6..10").contains("Imported 1 segment(s) and 1 snapshot(s)")
                .contains("The gaps are covered");
        assertThat(names(nodeArchive.resolve("segments"))).isEqualTo(names(archive.directory().resolve("segments")));
        assertThat(names(nodeArchive.resolve("snapshots"))).isEqualTo(names(archive.directory().resolve("snapshots")));
        try (var left = Files.list(nodeArchive)) {
            // No staging directory is left; the lock file stays (deleting it could race another import).
            assertThat(left.map(path -> path.getFileName().toString())).noneMatch(name -> name.startsWith(".import-"));
        }
        out.reset();
        List<String> query = new ArrayList<>(importArgs(nodeArchive));
        assertThat(runRaw(query, "prove", "--height", "8", "--key-text", "acct/1")).as(err.toString()).isZero();
        assertThat(JSON.readTree(out.toString(StandardCharsets.UTF_8)).path("stateRoot").asText())
                .isEqualTo(HEX.formatHex(archive.roots().get(8L)));
        out.reset();
        assertThat(runRaw(query, "verify")).as(err.toString()).isZero();
        assertThat(out.toString()).contains("20 heights verified");

        // A node without gaps: nothing to do.
        history = Map.of("state", "OK", "start", 1, "gaps", List.of());
        out.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", archive.directory().toString())).isZero();
        assertThat(out.toString()).contains("Nothing to import or restore");
    }

    /**
     * T6, D9 (r16a): with no gap, import restores in place a shared entry part the node's snapshots reference that is
     * missing or damaged, fetched by name and checked against the local manifest; one the source cannot give fails the
     * command and names it.
     */
    @Test
    void importRestoresADamagedEntryPartWithoutAGap() throws Exception {
        Path nodeArchive = directory.resolve("node-archive");
        for (String kind : new String[]{"segments", "snapshots", "entries"}) {
            copyTree(archive.directory().resolve(kind), nodeArchive.resolve(kind));
        }
        history = Map.of("state", "DEGRADED", "start", 1, "storeNamespace", NAMESPACE, "gaps", List.of());
        String part = names(nodeArchive.resolve("entries")).getFirst();
        Path local = nodeArchive.resolve("entries").resolve(part);
        byte[] original = Files.readAllBytes(local);
        byte[] damaged = original.clone();
        damaged[damaged.length / 2] ^= 0x10;
        Files.write(local, damaged);
        out.reset();
        assertThat(runRaw(importArgs(nodeArchive), "verify")).isEqualTo(CliException.FAILURE);
        assertThat(out.toString()).contains("entries/" + part).contains("its verified marker is removed");

        out.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", archive.directory().toString()))
                .as(err.toString()).isZero();
        assertThat(out.toString()).contains("Restored entries/" + part).contains("The entry parts are restored");
        assertThat(Files.readAllBytes(local)).isEqualTo(original);
        out.reset();
        assertThat(runRaw(importArgs(nodeArchive), "verify")).as(err.toString()).isZero();

        Files.delete(local);
        Path source = directory.resolve("source-without-part");
        for (String kind : new String[]{"segments", "snapshots", "entries"}) {
            copyTree(archive.directory().resolve(kind), source.resolve(kind));
        }
        Files.delete(source.resolve("entries").resolve(part));
        out.reset();
        err.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", source.toString()))
                .isEqualTo(CliException.FAILURE);
        assertThat(out.toString()).contains("Not restored: entries/" + part).contains("the source does not hold it");
        assertThat(err.toString()).contains("still missing");
        assertThat(local).doesNotExist();
    }

    /** A root that differs from the trusted one, a damaged file, and a source without the gap install nothing. */
    @Test
    void importRefusesAWrongRootOrADamagedArchiveAndInstallsNothing() throws Exception {
        Path nodeArchive = nodeArchiveWithGap();
        List<String> before = names(nodeArchive.resolve("segments"));

        forgedRoots.put(7L, new byte[32]);
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", archive.directory().toString()))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Refused at height 7").contains("Nothing was imported");
        assertThat(names(nodeArchive.resolve("segments"))).isEqualTo(before);
        forgedRoots.clear();

        Path source = directory.resolve("replay");
        copyTree(archive.directory().resolve("segments"), source.resolve("segments"));
        Path segment;
        try (var segments = Files.list(source.resolve("segments"))) {
            segment = segments.filter(path -> path.getFileName().toString().startsWith("6-")).findFirst()
                    .orElseThrow();
        }
        Path chunk;
        try (var files = Files.list(segment)) {
            chunk = files.filter(path -> path.getFileName().toString().startsWith("changes-")).findFirst()
                    .orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(chunk);
        bytes[bytes.length / 2] ^= 0x33;
        Files.write(chunk, bytes);
        err.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", source.toString()))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("does not match its manifest");
        assertThat(names(nodeArchive.resolve("segments"))).isEqualTo(before);

        deleteTree(segment);
        err.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", source.toString()))
                .isEqualTo(CliException.FAILURE);
        assertThat(err.toString()).contains("Still a gap: 6..10");
        assertThat(names(nodeArchive.resolve("segments"))).isEqualTo(before);

        err.reset();
        assertThat(runRaw(importArgs(nodeArchive), "import")).isEqualTo(CliException.USAGE);
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", source.toString(), "--store-dir",
                source.toString())).isEqualTo(CliException.USAGE);
        assertThat(runRaw(importArgs(nodeArchive), "import", "--from", nodeArchive.toString()))
                .isEqualTo(CliException.USAGE);
    }

    /** Codex 7: an import while another holds the archive's lock is refused and installs nothing. */
    @Test
    void importIsRefusedWhileAnotherHoldsTheLock() throws Exception {
        Path nodeArchive = nodeArchiveWithGap();
        List<String> before = names(nodeArchive.resolve("segments"));
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                nodeArchive.resolve(".import.lock"), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock held = channel.lock()) {
            assertThat(runRaw(importArgs(nodeArchive), "import", "--from", archive.directory().toString()))
                    .isEqualTo(CliException.FAILURE);
        }
        assertThat(err.toString()).contains("another import is running").contains("Run import again")
                .doesNotContain("Nothing was imported");
        assertThat(names(nodeArchive.resolve("segments"))).isEqualTo(before);
    }

    /** A copy of the archive without segment 6-10 and snapshot 10, and a node status that reports the gap. */
    private Path nodeArchiveWithGap() throws Exception {
        Path nodeArchive = directory.resolve("node-archive");
        copyTree(archive.directory().resolve("segments"), nodeArchive.resolve("segments"));
        copyTree(archive.directory().resolve("snapshots"), nodeArchive.resolve("snapshots"));
        copyTree(archive.directory().resolve("entries"), nodeArchive.resolve("entries"));
        for (String kind : new String[]{"segments", "snapshots"}) {
            try (var objects = Files.list(nodeArchive.resolve(kind))) {
                for (Path object : objects.toList()) {
                    String name = object.getFileName().toString();
                    if (name.startsWith("6-10-") || name.startsWith("10-")) {
                        deleteTree(object);
                    }
                }
            }
        }
        history = Map.of("state", "DEGRADED", "start", 1, "storeNamespace", NAMESPACE,
                "gaps", List.of(Map.of("from", 6, "to", 10, "skipNotes", List.of())));
        return nodeArchive;
    }

    private List<String> importArgs(Path nodeArchive) {
        return List.of("--archive", nodeArchive.toString(), "--chain", archive.chainId(), "--trust",
                "http://127.0.0.1:" + node.getAddress().getPort(), "--work", directory.resolve("work").toString());
    }

    private static List<String> names(Path directory) throws Exception {
        try (var entries = Files.list(directory)) {
            return entries.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private int runRaw(List<String> common, String... arguments) {
        List<String> all = new ArrayList<>(List.of("history"));
        all.addAll(List.of(arguments));
        all.addAll(common);
        return AppChainCli.run(all.toArray(String[]::new),
                new Terminal(null, new PrintStream(out, true, StandardCharsets.UTF_8), false),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (var paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private int run(String... arguments) {
        List<String> all = new ArrayList<>(List.of("history"));
        all.addAll(List.of(arguments));
        if (!List.of(arguments).isEmpty() && !"rebuild".equals(arguments[0])) {
            all.addAll(List.of("--archive", archive.directory().toString(), "--chain", archive.chainId(), "--trust",
                    "http://127.0.0.1:" + node.getAddress().getPort()));
        }
        return AppChainCli.run(all.toArray(String[]::new),
                new Terminal(null, new PrintStream(out, true, StandardCharsets.UTF_8), false),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }
}
