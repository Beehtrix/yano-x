package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRebuilder;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRefusal;
import org.yanoproject.x.framework.runtime.appchain.StateHistorySource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code yano.sh appchain history}: historical state from a state history archive (ADR-076 D8), in a process of its
 * own. Every answer is rebuilt from the archive and checked against the state root the trusted node serves for its
 * height; the archive's own roots are hints only. Nothing here writes to a node.
 */
final class HistoryCommand {
    static final String USAGE = """
            yano.sh appchain history <prove|state|verify|serve> --archive <dir> --chain <id> --trust <node-url> [options]
              prove  --height <h> (--key <hex> | --key-text <text>)
                                       the value and MPF proof of a key at a height, checked against the trusted root
              state  --height <h> (--key <hex> | --key-text <text>)
                                       the value only, with the same check
              verify [--from <h>] [--to <h>]
                                       check every height and every snapshot in range against the trusted roots;
                                       writes markers/verified for what passed and markers/bad for bad snapshots
              serve  [--bind 127.0.0.1] [--port 7690]
                                       answer GET /api/v1/app-chain/chains/<id>/state/proof/<keyHex>?height=<h>
            Options:
              --trust <node-url>       the operator's own node: header roots and the chain identity come from it
              --api-key <key>          API key of the trusted node, if it requires one
              --memory-mb <n>          DuckDB memory limit per query (default 256, at least 64)
              --bases <n>              materialized snapshots kept for reuse (default 2)
              --work <dir>             scratch space, deleted on exit (default: a temporary directory)""";

    static final int DEFAULT_PORT = 7690;
    private static final String PROOF_PATH = "/api/v1/app-chain/chains/";
    private static final Pattern PROOF = Pattern.compile("/api/v1/app-chain/chains/([^/]+)/state/proof/([0-9a-fA-F]+)");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    private final Terminal terminal;
    private final PrintStream err;

    HistoryCommand(Terminal terminal, PrintStream err) {
        this.terminal = terminal;
        this.err = err;
    }

    int run(String[] arguments) throws IOException {
        Args args = new Args(arguments, Set.of("archive", "chain", "trust", "api-key", "height", "key", "key-text",
                "from", "to", "bind", "port", "memory-mb", "bases", "work"), Set.of());
        args.maxPositionals(1, USAGE);
        String action = args.positional(0);
        if (action == null) {
            throw CliException.usage("Usage: " + USAGE);
        }
        return switch (action) {
            case "prove", "state" -> query(args, "prove".equals(action));
            case "verify" -> verify(args);
            case "serve" -> serve(args);
            default -> throw CliException.usage("'" + action + "' is not a history command. Usage: " + USAGE);
        };
    }

    // ---- prove / state ------------------------------------------------------------------------------------------

    private int query(Args args, boolean withProof) throws IOException {
        long height = positiveLong(args, "height");
        byte[] key = key(args);
        try (Session session = Session.open(args)) {
            StateHistoryRebuilder.Answer answer = answer(session, height, key);
            Map<String, Object> view = view(session, answer);
            if (!withProof) {
                view.remove("proofWireHex");
                view.remove("proofEncodingId");
            }
            terminal.out().println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(view));
            return 0;
        }
    }

    private static StateHistoryRebuilder.Answer answer(Session session, long height, byte[] key) throws IOException {
        StateHistoryRebuilder.Answer answer;
        try {
            answer = session.rebuilder.state(height, key);
        } catch (StateHistoryRefusal refused) {
            throw CliException.failure("Refused: " + refused.getMessage());
        }
        return switch (answer.status()) {
            case ANSWERED -> answer;
            case PENDING -> throw CliException.notReady(answer.detail() + ". Try again after the next seal.");
            case NOT_ARCHIVED -> throw CliException.failure("Not in the archive: " + answer.detail());
        };
    }

    private static Map<String, Object> view(Session session, StateHistoryRebuilder.Answer answer) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("chainId", session.chainId);
        view.put("height", answer.height());
        view.put("stateRoot", HEX.formatHex(answer.stateRoot()));
        view.put("keyHex", HEX.formatHex(answer.key()));
        view.put("presence", answer.present() ? "PRESENT" : "ABSENT");
        view.put("valueHex", answer.present() ? HEX.formatHex(answer.value()) : null);
        view.put("proofEncodingId", session.proofEncodingId);
        view.put("proofWireHex", HEX.formatHex(answer.proofWire()));
        view.put("baseHeight", answer.baseHeight());
        view.put("verifiedAgainst", session.trust.describe());
        StateHistoryRebuilder.Timings timings = answer.timings();
        Map<String, Object> times = new LinkedHashMap<>();
        times.put("materializeMs", timings.materializeMs());
        times.put("checkpointMs", timings.checkpointMs());
        times.put("foldMs", timings.foldMs());
        times.put("applyMs", timings.applyMs());
        times.put("proveMs", timings.proveMs());
        times.put("deltaRows", timings.deltaRows());
        times.put("deltaKeys", timings.deltaKeys());
        view.put("timings", times);
        return view;
    }

    // ---- verify -------------------------------------------------------------------------------------------------

    private int verify(Args args) throws IOException {
        long from = args.value("from") == null ? 1 : positiveLong(args, "from");
        long to = args.value("to") == null ? Long.MAX_VALUE : positiveLong(args, "to");
        if (to < from) {
            throw CliException.usage("--to must not be below --from");
        }
        try (Session session = Session.open(args)) {
            session.rebuilder.problems().forEach(problem -> err.println("Ignored: " + problem));
            StateHistoryRebuilder.VerifyReport report = session.rebuilder.verify(from, to,
                    message -> err.println(message));
            terminal.say("Checked heights " + report.from() + ".." + report.to() + " against "
                    + session.trust.describe() + ": " + report.heightsVerified() + " heights verified");
            terminal.say("Segments verified: " + report.segmentsVerified().size() + "; snapshots verified: "
                    + report.snapshotsVerified().size());
            for (String bad : report.snapshotsBad()) {
                terminal.warn("Snapshot " + bad + " does not rebuild its trusted root; marked bad");
            }
            if (report.failedHeight() >= 0) {
                throw CliException.failure("Refused at height " + report.failedHeight() + ": " + report.failure());
            }
            if (report.gapAt() >= 0) {
                throw CliException.failure("Height " + report.gapAt() + " is in no present segment of the archive");
            }
            if (!report.snapshotsBad().isEmpty()) {
                return CliException.FAILURE;
            }
            terminal.ok("The archive matches the trusted roots");
            return 0;
        }
    }

    // ---- serve --------------------------------------------------------------------------------------------------

    private int serve(Args args) throws IOException {
        String bind = args.value("bind", "127.0.0.1");
        Integer port = args.integer("port");
        Session session = Session.open(args);
        Server server;
        try {
            server = Server.start(session, bind, port == null ? DEFAULT_PORT : port);
        } catch (IOException | RuntimeException failure) {
            session.close();
            throw failure;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            stopped.countDown();
        }, "appchain-history-stop"));
        terminal.say("Serving historical state proofs of " + session.chainId + " on http://" + bind + ":"
                + server.port() + PROOF_PATH + session.chainId + "/state/proof/<keyHex>?height=<h>");
        terminal.say("Roots are checked against " + session.trust.describe() + ". Stop with Ctrl-C.");
        try {
            stopped.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            server.close();
        }
        return 0;
    }

    /**
     * The read-only HTTP server: one query at a time, so memory stays that of one rebuild. Each request is its own
     * checkpoint of a materialized base, so no request sees another's state.
     */
    static final class Server implements AutoCloseable {
        private final HttpServer http;
        private final ExecutorService executor;
        private final Session session;

        private Server(HttpServer http, ExecutorService executor, Session session) {
            this.http = http;
            this.executor = executor;
            this.session = session;
        }

        static Server start(Session session, String bind, int port) throws IOException {
            HttpServer http = HttpServer.create(new InetSocketAddress(bind, port), 16);
            ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "appchain-history-serve");
                thread.setDaemon(true);
                return thread;
            });
            Server server = new Server(http, executor, session);
            http.createContext("/", server::handle);
            http.setExecutor(executor);
            http.start();
            return server;
        }

        int port() {
            return http.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod())) {
                    reply(exchange, 405, Map.of("code", "METHOD_NOT_ALLOWED", "error", "Only GET is served"));
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                if ("/health".equals(path)) {
                    reply(exchange, 200, Map.of("status", "UP", "chainId", session.chainId));
                    return;
                }
                Matcher matcher = PROOF.matcher(path);
                if (!matcher.matches()) {
                    reply(exchange, 404, Map.of("code", "NOT_FOUND", "error", "Not a history route"));
                    return;
                }
                if (!session.chainId.equals(matcher.group(1))) {
                    reply(exchange, 404, Map.of("code", "UNKNOWN_CHAIN", "error", "This archive serves "
                            + session.chainId));
                    return;
                }
                if (matcher.group(2).length() % 2 != 0) {
                    reply(exchange, 400, Map.of("code", "BAD_REQUEST", "error", "Invalid key hex"));
                    return;
                }
                Optional<Long> height = queryHeight(exchange.getRequestURI().getRawQuery());
                if (height.isEmpty()) {
                    reply(exchange, 400, Map.of("code", "BAD_REQUEST", "error",
                            "A positive height query parameter is required"));
                    return;
                }
                answer(exchange, height.get(), HEX.parseHex(matcher.group(2)));
            }
        }

        private void answer(HttpExchange exchange, long height, byte[] key) throws IOException {
            StateHistoryRebuilder.Answer answer;
            try {
                answer = session.rebuilder.state(height, key);
            } catch (StateHistoryRefusal refused) {
                reply(exchange, 409, Map.of("code", "REFUSED", "height", refused.height(), "error",
                        refused.getMessage()));
                return;
            } catch (CliException unreachable) {
                reply(exchange, 502, Map.of("code", "TRUST_UNAVAILABLE", "error", unreachable.getMessage()));
                return;
            } catch (IOException | RuntimeException failure) {
                reply(exchange, 500, Map.of("code", "REBUILD_FAILED", "error", String.valueOf(failure.getMessage())));
                return;
            }
            switch (answer.status()) {
                case ANSWERED -> reply(exchange, 200, view(session, answer));
                case PENDING -> {
                    exchange.getResponseHeaders().add("Retry-After", "60");
                    reply(exchange, 503, Map.of("code", "PENDING", "height", height, "error", answer.detail()));
                }
                case NOT_ARCHIVED -> reply(exchange, 404, Map.of("code", "NOT_ARCHIVED", "height", height,
                        "error", answer.detail()));
            }
        }

        private static Optional<Long> queryHeight(String query) {
            if (query == null) {
                return Optional.empty();
            }
            for (String pair : query.split("&")) {
                int equals = pair.indexOf('=');
                if (equals > 0 && "height".equals(pair.substring(0, equals))) {
                    try {
                        long height = Long.parseLong(URLDecoder.decode(pair.substring(equals + 1),
                                StandardCharsets.UTF_8));
                        return height >= 1 ? Optional.of(height) : Optional.empty();
                    } catch (NumberFormatException invalid) {
                        return Optional.empty();
                    }
                }
            }
            return Optional.empty();
        }

        private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            http.stop(0);
            executor.shutdownNow();
            session.close();
        }
    }

    // ---- session ------------------------------------------------------------------------------------------------

    /** The trusted node, the archive and the rebuilder over them. */
    static final class Session implements AutoCloseable {
        final String chainId;
        final NodeTrust trust;
        final String proofEncodingId;
        final StateHistoryRebuilder rebuilder;
        private final Path work;
        private final boolean ownWork;

        private Session(String chainId, NodeTrust trust, String proofEncodingId, StateHistoryRebuilder rebuilder,
                        Path work, boolean ownWork) {
            this.chainId = chainId;
            this.trust = trust;
            this.proofEncodingId = proofEncodingId;
            this.rebuilder = rebuilder;
            this.work = work;
            this.ownWork = ownWork;
        }

        static Session open(Args args) throws IOException {
            Path archive = Path.of(required(args, "archive"));
            if (!Files.isDirectory(archive)) {
                throw CliException.usage("--archive " + archive + " is not a directory");
            }
            String chainId = required(args, "chain");
            NodeTrust trust = new NodeTrust(new NodeClient(required(args, "trust"), args.value("api-key")), chainId);
            JsonNode identity = trust.identity();
            String genesis = identity.path("genesisId").asText("");
            String profile = identity.path("profile").asText("");
            if (genesis.isEmpty() || profile.isEmpty()) {
                throw CliException.failure("The trusted node does not report a state commitment identity for "
                        + chainId);
            }
            long memoryMb = args.value("memory-mb") == null ? 256 : positiveLong(args, "memory-mb");
            if (memoryMb < 64) {
                throw CliException.usage("--memory-mb must be at least 64");
            }
            int bases = args.value("bases") == null ? 2 : (int) positiveLong(args, "bases");
            boolean ownWork = args.value("work") == null;
            Path work = ownWork ? Files.createTempDirectory("yano-history-") : Path.of(args.value("work"));
            StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(StateHistorySource.local(archive), chainId,
                    genesis, profile, trust, work, memoryMb * 1024 * 1024, bases);
            return new Session(chainId, trust, identity.path("proofEncodingId").asText(null), rebuilder, work,
                    ownWork);
        }

        @Override
        public void close() {
            try {
                rebuilder.close();
                if (ownWork) {
                    Files.deleteIfExists(work);
                }
            } catch (IOException ignored) {
                // Scratch space under the temporary directory; nothing to keep.
            }
        }
    }

    // ---- arguments ----------------------------------------------------------------------------------------------

    private static String required(Args args, String name) {
        String value = args.value(name);
        if (value == null || value.isBlank()) {
            throw CliException.usage("--" + name + " is required. Usage: " + USAGE);
        }
        return value;
    }

    private static long positiveLong(Args args, String name) {
        try {
            long value = Long.parseLong(required(args, name));
            if (value < 1) {
                throw CliException.usage("--" + name + " must be positive");
            }
            return value;
        } catch (NumberFormatException invalid) {
            throw CliException.usage("--" + name + " must be a number");
        }
    }

    private static byte[] key(Args args) {
        String hex = args.value("key");
        String text = args.value("key-text");
        if ((hex == null) == (text == null)) {
            throw CliException.usage("Give one of --key <hex> or --key-text <text>");
        }
        if (text != null) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        try {
            byte[] key = HEX.parseHex(hex);
            if (key.length == 0) {
                throw CliException.usage("--key must not be empty");
            }
            return key;
        } catch (IllegalArgumentException invalid) {
            throw CliException.usage("--key must be hex");
        }
    }
}
