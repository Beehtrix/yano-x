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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

    @TempDir
    Path directory;

    private StateHistoryArchiveFixture.Archive archive;
    private HttpServer node;
    private final Map<Long, byte[]> forgedRoots = new ConcurrentHashMap<>();
    /** The node serves empty block pages, as while it restarts. */
    private volatile boolean noBlocks;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void archiveAndNode() throws Exception {
        archive = StateHistoryArchiveFixture.write(directory.resolve("ledger"), 23, 5, 10, 76);
        node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String chain = "/api/v1/app-chain/chains/" + archive.chainId();
        node.createContext("/api/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            Object body;
            if (path.equals(chain + "/state/identity")) {
                body = Map.of("genesisId", archive.genesisIdHex(), "profile", archive.stateProfile(),
                        "proofEncodingId", "mpf-proof-wire");
            } else if (path.equals(chain + "/tip")) {
                body = Map.of("height", archive.tipHeight());
            } else if (path.equals(chain + "/blocks")) {
                long from = Long.parseLong(exchange.getRequestURI().getQuery().replaceAll(".*from=(\\d+).*", "$1"));
                List<Map<String, Object>> blocks = new ArrayList<>();
                for (long height = from; !noBlocks && height < from + 200 && height <= archive.tipHeight();
                     height++) {
                    byte[] root = forgedRoots.getOrDefault(height, archive.roots().get(height));
                    blocks.add(Map.of("height", height, "stateRoot", HEX.formatHex(root)));
                }
                body = Map.of("tipHeight", archive.tipHeight(), "blocks", blocks);
            } else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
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
        try (var left = Files.list(work)) {
            assertThat(left.toList()).containsExactly(other);
        }
        assertThat(other).hasContent("keep");
    }

    @Test
    void serveAnswersTheProofRoute() throws Exception {
        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort(), "--memory-mb", "64"},
                Set.of("archive", "chain", "trust", "memory-mb"), Set.of());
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

    /** One rebuild at a time: while one runs, others are told to come back, and nothing queues behind it. */
    @Test
    void serveAnswersBusyWhileARebuildRuns() throws Exception {
        Args args = new Args(new String[]{"serve", "--archive", archive.directory().toString(), "--chain",
                archive.chainId(), "--trust", "http://127.0.0.1:" + node.getAddress().getPort(), "--memory-mb", "64"},
                Set.of("archive", "chain", "trust", "memory-mb"), Set.of());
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

    private static HttpResponse<String> get(String url) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private int run(String... arguments) {
        List<String> all = new ArrayList<>(List.of("history"));
        all.addAll(List.of(arguments));
        if (!List.of(arguments).isEmpty() && !"rebuild".equals(arguments[0])) {
            all.addAll(List.of("--archive", archive.directory().toString(), "--chain", archive.chainId(), "--trust",
                    "http://127.0.0.1:" + node.getAddress().getPort(), "--memory-mb", "64"));
        }
        return AppChainCli.run(all.toArray(String[]::new),
                new Terminal(null, new PrintStream(out, true, StandardCharsets.UTF_8), false),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }
}
