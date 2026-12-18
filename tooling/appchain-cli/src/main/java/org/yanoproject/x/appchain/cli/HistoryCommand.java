package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryImport;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRebuilder;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRefusal;
import org.yanoproject.x.framework.runtime.appchain.StateHistorySource;
import org.yanoproject.x.framework.runtime.appchain.StoreStateHistorySource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code yano.sh appchain history}: historical state from a state history archive (ADR-076 D8), in a process of its
 * own. Every answer is rebuilt from the archive and checked against the state root the trusted node serves for its
 * height; the archive's own roots are hints only. Nothing here writes to a node or its ledger; {@code import} (D9)
 * only adds checked segments and snapshots to the node's archive directory.
 */
final class HistoryCommand {
    static final String USAGE = """
            yano.sh appchain history <prove|state|verify|block|serve|import> (--archive <dir> | <store>) --chain <id>
                                     --trust <node-url> [options]
              prove  --height <h> (--key <hex> | --key-text <text>) [--anchor <height> | --anchor latest]
                                       the value and MPF proof of a key at a height, checked against the trusted root,
                                       with the ADR-071 Q-A package: a trusted root at a height A >= h (the certified
                                       header of the node's tip, or an L1 anchor the node confirmed) and the proof of
                                       entry(h+1) under it, whose parentStateRoot is the state root of h
              state  --height <h> (--key <hex> | --key-text <text>)
                                       the value only, with the same check
              verify [--from <h>] [--to <h>]
                                       check every height and every snapshot in range against the trusted roots, and
                                       the archived messages of segments with a body part against the trusted
                                       blocks; writes markers/verified for what passed and markers/bad for bad
                                       snapshots
              block  --height <h>      block h's messages from the archive's body part (storage.history.archive-bodies),
                                       accepted only if they match the trusted node's messages of h exactly and each id
                                       and signature checks
              serve  [--bind 127.0.0.1] [--port 7690]
                                       answer GET /api/v1/app-chain/chains/<id>/state/proof/<keyHex>?height=<h>
                                       [&anchor=<height>|latest] with prove's Q-A package,
                                       and GET /api/v1/app-chain/chains/<id>/blocks/<h>
                                       (put a proxy or rate limit in front of a public one)
              import --archive <node's archive dir> (--from <dir> | <store>)
                                       fill the trusted node's gaps from a replay archive node's archive: copies its
                                       segments and snapshots that overlap them, after checking every height they
                                       hold against the trusted roots; installs nothing if any check fails
            Needs the Yano X JVM distribution: run it as ./yano.sh appchain history ...
            The archive: a local directory (--archive), an object store the node uploads to, or both (the directory
            first, the store for what it lacks; markers are kept in the directory). For import, --archive is the
            node's archive directory, written, and the store is the one imported from:
              --store-dir <dir>        a file store's directory
              --store <type>           a store of this type (s3, file), with its fields as the node's
              --store-setting <f>=<v>  state-publication-stores.<type>.targets.<alias>.<f> settings, repeated, such as
                                       endpoint=https://s3.example.org bucket=archive prefix=yano
                                       access-key-file=/etc/yano/s3-access secret-key-file=/etc/yano/s3-secret
              --namespace <hex>        the chain's store namespace (default: storage.history.storeNamespace from
                                       the trusted node's status)
              --cache-mb <n>           files fetched from the store kept on --work at once (default 4096)
            Options:
              --trust <node-url>       the operator's own node: header roots and the chain identity come from it
              --api-key <key>          API key of the trusted node, if it requires one
              --bases <n>              materialized snapshots kept for reuse (default 2)
              --max-record-mb <n>      the node's storage.history.max-record-mb: a height holding more is refused
                                       (default 64)
              --work <dir>             where scratch space is made, in yano-history-scratch/, and deleted on
                                       exit; what a killed run left is deleted by the next run. A local disk,
                                       not shared between hosts or containers (default: the system temporary
                                       directory)""";

    static final int DEFAULT_PORT = 7690;
    /** Rebuilds at once in {@code serve}; further requests are answered 503 with Retry-After. */
    static final int SERVE_THREADS = 4;
    private static final String PROOF_PATH = "/api/v1/app-chain/chains/";
    private static final Pattern PROOF = Pattern.compile("/api/v1/app-chain/chains/([^/]+)/state/proof/([0-9a-fA-F]+)");
    private static final Pattern BLOCK = Pattern.compile("/api/v1/app-chain/chains/([^/]+)/blocks/([0-9]+)");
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
                "from", "to", "bind", "port", "bases", "work", "max-record-mb", "store", "store-dir",
                "store-setting", "namespace", "cache-mb", "anchor"), Set.of());
        args.maxPositionals(1, USAGE);
        String action = args.positional(0);
        if (action == null) {
            throw CliException.usage("Usage: " + USAGE);
        }
        requireRuntime();
        return switch (action) {
            case "prove", "state" -> query(args, "prove".equals(action));
            case "verify" -> verify(args);
            case "block" -> block(args);
            case "serve" -> serve(args);
            case "import" -> importArchive(args);
            default -> throw CliException.usage("'" + action + "' is not a history command. Usage: " + USAGE);
        };
    }

    /**
     * RocksDB and the MPF RocksDB store come from the JVM distribution's {@code yano.jar}, which the launcher puts on
     * the classpath for {@code history}; the standalone tooling archive does not carry them.
     */
    static void requireRuntime() {
        for (String type : new String[]{"org.rocksdb.RocksDB",
                "com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore"}) {
            try {
                Class.forName(type, false, HistoryCommand.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError missing) {
                throw CliException.failure("appchain history needs the Yano X JVM distribution, whose yano.jar carries"
                        + " RocksDB: run it there as ./yano.sh appchain history ...");
            }
        }
    }

    // ---- prove / state ------------------------------------------------------------------------------------------

    private int query(Args args, boolean withProof) throws IOException {
        long height = positiveLong(args, "height");
        byte[] key = key(args);
        String anchor = args.value("anchor");
        if (anchor != null && !withProof) {
            throw CliException.usage("--anchor goes with prove");
        }
        try (Session session = Session.open(args)) {
            StateHistoryRebuilder.Answer answer = answer(session, height, key);
            Map<String, Object> view = withProof ? proved(session, answer, anchor) : view(session, answer);
            if (!withProof) {
                view.remove("proofWireHex");
                view.remove("proofEncodingId");
            }
            terminal.out().println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(view));
            return 0;
        }
    }

    /**
     * {@code prove}'s answer, as {@code serve} also returns it: the state proof with the ADR-071 Q-A package, the
     * trusted root at A >= H and the proof of entry(H+1) under it.
     */
    static Map<String, Object> proved(Session session, StateHistoryRebuilder.Answer answer, String anchor)
            throws IOException {
        Map<String, Object> view = view(session, answer);
        Object timings = view.remove("timings");
        view.putAll(HistoryProofPackage.build(session, answer, anchor));
        view.put("timings", timings);
        return view;
    }

    private static StateHistoryRebuilder.Answer answer(Session session, long height, byte[] key) throws IOException {
        StateHistoryRebuilder.Answer answer;
        try {
            answer = session.rebuilder.state(height, key);
        } catch (StateHistoryRefusal refused) {
            throw CliException.failure("Refused: " + refused.getMessage());
        } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
            throw trustUnavailable(unavailable);
        }
        return switch (answer.status()) {
            case ANSWERED -> answer;
            case PENDING -> throw CliException.notReady(answer.detail() + ". Try again after the next seal.");
            case NOT_ARCHIVED -> throw CliException.failure("Not in the archive: " + answer.detail());
        };
    }

    private static CliException trustUnavailable(StateHistoryRebuilder.TrustUnavailable unavailable) {
        return CliException.failure("Stopped: the trusted node gave no state root to check against: "
                + unavailable.getMessage() + ". Nothing was concluded about the archive; try again.");
    }

    /**
     * The answer's fields. The key, value, presence, committed height and proof wire are the node's own proof
     * fields for that height; the certified header of the height (its block and finality certificate) is not
     * included and comes from a node.
     */
    private static Map<String, Object> view(Session session, StateHistoryRebuilder.Answer answer) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("chainId", session.chainId);
        view.put("height", answer.height());
        view.put("committedHeight", answer.height());
        view.put("stateRoot", HEX.formatHex(answer.stateRoot()));
        view.put("key", HEX.formatHex(answer.key()));
        view.put("presence", answer.present() ? "PRESENT" : "ABSENT");
        if (answer.present()) {
            view.put("valueHex", HEX.formatHex(answer.value()));
        }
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
            StateHistoryRebuilder.VerifyReport report;
            try {
                report = session.rebuilder.verify(from, to, message -> err.println(message));
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                throw trustUnavailable(unavailable);
            }
            if (report.heightsVerified() == 0 && report.failedHeight() < 0) {
                throw CliException.failure("Nothing checked: " + (report.failure() == null
                        ? "no sealed height in " + from + ".." + (to == Long.MAX_VALUE ? "the tip" : to)
                        : report.failure()) + ". An archive that does not start at height 1 cannot be verified "
                        + "until it holds a snapshot base");
            }
            terminal.say("Checked heights " + report.from() + ".." + report.to() + " against "
                    + session.trust.describe() + ": " + report.heightsVerified() + " heights verified");
            terminal.say("Segments verified: " + report.segmentsVerified().size() + "; snapshots verified: "
                    + report.snapshotsVerified().size() + "; heights whose archived messages were checked: "
                    + report.bodyHeightsChecked());
            for (String bad : report.snapshotsBad()) {
                terminal.warn("Snapshot " + bad + " does not rebuild its trusted root; marked bad");
            }
            for (String refused : report.snapshotsRefused()) {
                // A damaged or missing file (a shared entry part): restore it, nothing is marked bad.
                terminal.warn("Snapshot " + refused + "; its verified marker is removed. Restore the file with "
                        + "appchain history import --from <store | dir> (the node rewrites from its segments only a "
                        + "missing part or one of the wrong size), then verify again");
            }
            for (String refused : report.segmentsRefused()) {
                // A damaged local copy: another segment may cover its heights, but the copy itself does not pass.
                terminal.warn("Segment " + refused + ". Move it out of the archive, run appchain history import "
                        + "--from <store | dir> if no other segment covers its heights, then verify again");
            }
            if (report.failedHeight() >= 0) {
                throw CliException.failure("Refused at height " + report.failedHeight() + ": " + report.failure());
            }
            if (report.gapAt() >= 0) {
                throw CliException.failure("Height " + report.gapAt() + " is in no present segment of the archive");
            }
            if (to != Long.MAX_VALUE && report.to() < to) {
                throw CliException.failure("Incomplete: checked " + report.from() + ".." + report.to()
                        + " of the requested " + from + ".." + to + "; the heights above are not sealed or not "
                        + "served by the trusted node yet");
            }
            if (!report.snapshotsBad().isEmpty() || !report.snapshotsRefused().isEmpty()
                    || !report.segmentsRefused().isEmpty()) {
                return CliException.FAILURE;
            }
            terminal.ok("The archive matches the trusted roots");
            return 0;
        }
    }

    // ---- block (D11) --------------------------------------------------------------------------------------------

    /** Block h's archived messages, checked against the trusted node's messages of h, then by id and signature. */
    private int block(Args args) throws IOException {
        long height = positiveLong(args, "height");
        try (Session session = Session.open(args)) {
            StateHistoryRebuilder.BlockAnswer answer;
            try {
                answer = session.rebuilder.block(height);
            } catch (StateHistoryRefusal refused) {
                throw CliException.failure("Refused: " + refused.getMessage());
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                throw trustUnavailable(unavailable);
            }
            switch (answer.status()) {
                case PENDING -> throw CliException.notReady(answer.detail() + ". Try again after the next seal.");
                case NOT_ARCHIVED -> throw CliException.failure("Not in the archive: " + answer.detail());
                case ANSWERED -> terminal.out().println(JSON.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(blockView(session, answer)));
            }
            return 0;
        }
    }

    static Map<String, Object> blockView(Session session, StateHistoryRebuilder.BlockAnswer answer) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("chainId", session.chainId);
        view.put("height", answer.height());
        List<Map<String, Object>> messages = new ArrayList<>();
        int ordinal = 0;
        for (StateHistoryRebuilder.ArchivedMessage message : answer.messages()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ordinal", ordinal++);
            entry.put("messageId", HEX.formatHex(message.stub().messageId()));
            entry.put("chainId", message.stub().chainId());
            entry.put("topic", message.stub().topic());
            entry.put("sender", HEX.formatHex(message.stub().sender()));
            entry.put("senderSeq", message.stub().senderSeq());
            entry.put("expiresAt", message.stub().expiresAt());
            entry.put("authScheme", message.stub().authScheme());
            entry.put("bodyHex", HEX.formatHex(message.body()));
            entry.put("authProofHex", HEX.formatHex(message.authProof()));
            entry.put("envelopeHex", HEX.formatHex(message.envelope()));
            messages.add(entry);
        }
        view.put("messages", messages);
        view.put("segment", answer.segment());
        view.put("verifiedAgainst", session.trust.describe());
        return view;
    }

    // ---- import (D9) --------------------------------------------------------------------------------------------

    /**
     * Copies the segments and snapshots of another archive (a replay archive node's directory or store) that overlap
     * the trusted node's gaps into the node's archive directory, after checking every height they hold against the
     * trusted roots. Writes nothing else: the node's coverage counts what is present.
     */
    private int importArchive(Args args) throws IOException {
        String archiveOption = required(args, "archive");
        Path archive = Path.of(archiveOption);
        if (!Files.isDirectory(archive)) {
            throw CliException.usage("--archive " + archive + " is not a directory: give the node's archive "
                    + "directory (storage.history.dir in its status)");
        }
        Path fromDirectory = args.value("from") == null ? null : Path.of(args.value("from"));
        if ((fromDirectory == null) == !HistoryStore.named(args)) {
            throw CliException.usage("Give the archive to import from: --from <dir>, or a store (--store-dir, or "
                    + "--store with --store-setting). Usage: " + USAGE);
        }
        if (fromDirectory != null) {
            if (!Files.isDirectory(fromDirectory)) {
                throw CliException.usage("--from " + fromDirectory + " is not a directory");
            }
            if (Files.isSameFile(fromDirectory, archive)) {
                throw CliException.usage("--from and --archive are the same directory");
            }
        }
        int bases = bases(args);
        long maxRecordBytes = maxRecordBytes(args);
        Path work = work(args);
        Trusted trusted = Trusted.open(args);
        JsonNode history = trusted.client().require("/api/v1/app-chain/chains/" + trusted.chainId() + "/status")
                .path("storage").path("history");
        if (history.isMissingNode() || "OFF".equals(history.path("state").asText())) {
            throw CliException.failure("The trusted node keeps no state history archive"
                    + (history.has("reason") ? ": " + history.path("reason").asText() : ""));
        }
        List<long[]> gaps = gaps(history);
        // ADR-076 D11: a node that archives bodies takes only segments with a body part.
        boolean archiveBodies = history.path("archiveBodies").asBoolean(false);
        // With or without a gap: entry parts the archive's snapshots reference that are missing or damaged are
        // restored from the source (ADR-076 D9, r16a).
        terminal.say(gaps.isEmpty() ? "The trusted node reports no gap in its archive; checking its entry parts"
                : "Gaps to fill: " + ranges(gaps));
        StoreStateHistorySource store = null;
        Path fetched = null;
        StateHistoryImport.Report report;
        try {
            StateHistorySource from;
            if (fromDirectory != null) {
                from = StateHistorySource.local(fromDirectory);
            } else {
                fetched = HistoryScratch.fetchDirectory(work);
                store = HistoryStore.open(args, trusted.chainId(), trusted.client(), fetched);
                from = store;
            }
            report = StateHistoryImport.run(new StateHistoryImport.Request(archive, from, trusted.chainId(),
                    trusted.genesisId(), trusted.profile(), trusted.trust(), gaps, work, bases, maxRecordBytes,
                    archiveBodies), err::println);
        } catch (StateHistoryRefusal refused) {
            throw CliException.failure("Refused at height " + refused.height() + ": " + refused.getMessage()
                    + ". Nothing was imported.");
        } catch (StateHistoryImport.Refused refused) {
            // Raised during the renames it can follow objects already installed (each checked): say what to do.
            String message = refused.getMessage();
            throw CliException.failure("Refused: " + message
                    + (message.contains("run import again") ? "" : ". Run import again."));
        } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
            throw trustUnavailable(unavailable);
        } finally {
            if (store != null) {
                store.close();
            }
            HistoryScratch.deleteQuietly(fetched);
        }
        report.problems().forEach(problem -> err.println("Ignored: " + problem));
        report.aboveTip().forEach(name -> terminal.warn("Not imported: " + name + " reaches above the trusted "
                + "tip; import again once the node has committed past it"));
        report.withoutBodies().forEach(name -> terminal.warn("Not imported: " + name + " has no body part, and the "
                + "node sets storage.history.archive-bodies; its body archive could never pass these heights"));
        terminal.say("Imported " + report.segments().size() + " segment(s) and " + report.snapshots().size()
                + " snapshot(s), " + report.heightsChecked() + " heights checked against "
                + trusted.trust().describe() + (report.alreadyPresent().isEmpty() ? ""
                : "; " + report.alreadyPresent().size() + " already present"));
        report.segments().forEach(name -> terminal.say("  segments/" + name));
        report.snapshots().forEach(name -> terminal.say("  snapshots/" + name));
        report.entryPartsImported().forEach(name -> terminal.say("  entries/" + name));
        report.entryPartsRestored().forEach(path -> terminal.say("Restored " + path));
        report.entryPartsUnrestored().forEach(problem -> terminal.warn("Not restored: " + problem));
        if (history.path("gapsTruncated").asBoolean(false)) {
            terminal.warn("The node lists only its first gaps; run import again for the rest");
        }
        if (!report.uncovered().isEmpty()) {
            Set<StateHistoryImport.Report.Uncovered> causes = report.whyUncovered();
            String some = causes.size() > 1 ? "some of " : "";
            List<String> why = new ArrayList<>();
            if (causes.contains(StateHistoryImport.Report.Uncovered.NO_BODY_PART)) {
                why.add("the source's segments for " + some + "these heights have no body part (set "
                        + "storage.history.archive-bodies on the replay archive node, replay, and import again)");
            }
            if (causes.contains(StateHistoryImport.Report.Uncovered.ABOVE_TIP)) {
                why.add("the source's segments for " + some + "these heights reach above the trusted tip (import "
                        + "again once the node has committed past them)");
            }
            if (causes.contains(StateHistoryImport.Report.Uncovered.NOT_SEALED)) {
                why.add("the source holds no segment for " + some + "these heights yet (wait until the replay "
                        + "archive node has sealed past them and import again)");
            }
            String reason = String.join("; ", why);
            throw CliException.failure("Still a gap: " + ranges(report.uncovered()) + ". "
                    + Character.toUpperCase(reason.charAt(0)) + reason.substring(1));
        }
        if (!report.entryPartsUnrestored().isEmpty()) {
            throw CliException.failure(report.entryPartsUnrestored().size() + " entry part(s) are still missing or "
                    + "damaged; import them from a source that holds them");
        }
        if (gaps.isEmpty()) {
            terminal.ok(report.entryPartsRestored().isEmpty() ? "Nothing to import or restore"
                    : "The entry parts are restored; run appchain history verify to mark the snapshots verified again");
            return 0;
        }
        terminal.ok("The gaps are covered; the node reports them closed at its next archive check. Run "
                + "appchain history verify to mark the imported segments verified");
        return 0;
    }

    /** The trusted node's gaps ({@code storage.history.gaps}) and the heights below its archive start. */
    private static List<long[]> gaps(JsonNode history) {
        List<long[]> gaps = new ArrayList<>();
        long start = history.path("start").asLong(1);
        if (start > 1) {
            gaps.add(new long[]{1, start - 1});
        }
        for (JsonNode gap : history.path("gaps")) {
            gaps.add(new long[]{gap.path("from").asLong(), gap.path("to").asLong()});
        }
        return gaps;
    }

    private static String ranges(List<long[]> ranges) {
        List<String> parts = new ArrayList<>();
        for (long[] range : ranges) {
            parts.add(range[0] == range[1] ? Long.toString(range[0]) : range[0] + ".." + range[1]);
        }
        return String.join(", ", parts);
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
        private final java.util.concurrent.ThreadPoolExecutor executor;
        private final java.util.concurrent.Semaphore rebuilding = new java.util.concurrent.Semaphore(1);
        private final Session session;

        private Server(HttpServer http, java.util.concurrent.ThreadPoolExecutor executor, Session session) {
            this.http = http;
            this.executor = executor;
            this.session = session;
        }

        static Server start(Session session, String bind, int port) throws IOException {
            HttpServer http = HttpServer.create(new InetSocketAddress(bind, port), 16);
            // A few threads, so a busy rebuild still lets others be told to come back; a bounded queue.
            java.util.concurrent.ThreadPoolExecutor executor = new java.util.concurrent.ThreadPoolExecutor(
                    SERVE_THREADS, SERVE_THREADS, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64), runnable -> {
                        Thread thread = new Thread(runnable, "appchain-history-serve");
                        thread.setDaemon(true);
                        return thread;
                    }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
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
                Matcher block = BLOCK.matcher(path);
                if (block.matches()) {
                    if (!session.chainId.equals(block.group(1))) {
                        reply(exchange, 404, Map.of("code", "UNKNOWN_CHAIN", "error", "This archive serves "
                                + session.chainId));
                        return;
                    }
                    long height;
                    try {
                        height = Long.parseLong(block.group(2));
                    } catch (NumberFormatException invalid) {
                        height = 0;
                    }
                    if (height < 1) {
                        reply(exchange, 400, Map.of("code", "BAD_REQUEST", "error", "A positive height is required"));
                        return;
                    }
                    answerBlock(exchange, height);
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
                String query = exchange.getRequestURI().getRawQuery();
                Optional<Long> height = queryHeight(query);
                if (height.isEmpty()) {
                    reply(exchange, 400, Map.of("code", "BAD_REQUEST", "error",
                            "A positive height query parameter is required"));
                    return;
                }
                answer(exchange, height.get(), HEX.parseHex(matcher.group(2)), queryValue(query, "anchor"));
            }
        }

        private void answer(HttpExchange exchange, long height, byte[] key, String anchor) throws IOException {
            // One rebuild at a time: its memory is one query's. Others are told to come back.
            if (!rebuilding.tryAcquire()) {
                exchange.getResponseHeaders().add("Retry-After", "5");
                reply(exchange, 503, Map.of("code", "BUSY", "error", "A rebuild is in progress; retry shortly"));
                return;
            }
            StateHistoryRebuilder.Answer answer;
            Map<String, Object> proved = null;
            try {
                answer = session.rebuilder.state(height, key);
                if (answer.status() == StateHistoryRebuilder.Status.ANSWERED) {
                    // The package may rebuild a second height (an anchor outside the node's window): same permit.
                    proved = proved(session, answer, anchor);
                }
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                reply(exchange, 502, Map.of("code", "TRUST_UNAVAILABLE", "error", unavailable.getMessage()));
                return;
            } catch (StateHistoryRefusal refused) {
                reply(exchange, 409, Map.of("code", "REFUSED", "height", refused.height(), "error",
                        refused.getMessage()));
                return;
            } catch (CliException stopped) {
                replyStopped(exchange, height, stopped);
                return;
            } catch (IOException | RuntimeException failure) {
                reply(exchange, 500, Map.of("code", "REBUILD_FAILED", "error", String.valueOf(failure.getMessage())));
                return;
            } finally {
                rebuilding.release();
            }
            switch (answer.status()) {
                case ANSWERED -> reply(exchange, 200, proved);
                case PENDING -> {
                    exchange.getResponseHeaders().add("Retry-After", "60");
                    reply(exchange, 503, Map.of("code", "PENDING", "height", height, "error", answer.detail()));
                }
                case NOT_ARCHIVED -> reply(exchange, 404, Map.of("code", "NOT_ARCHIVED", "height", height,
                        "error", answer.detail()));
            }
        }

        /** D11: one block's archived messages, checked as {@code appchain history block} checks them. */
        private void answerBlock(HttpExchange exchange, long height) throws IOException {
            if (!rebuilding.tryAcquire()) {
                exchange.getResponseHeaders().add("Retry-After", "5");
                reply(exchange, 503, Map.of("code", "BUSY", "error", "A read is in progress; retry shortly"));
                return;
            }
            StateHistoryRebuilder.BlockAnswer answer;
            try {
                answer = session.rebuilder.block(height);
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                reply(exchange, 502, Map.of("code", "TRUST_UNAVAILABLE", "error", unavailable.getMessage()));
                return;
            } catch (StateHistoryRefusal refused) {
                reply(exchange, 409, Map.of("code", "REFUSED", "height", refused.height(), "error",
                        refused.getMessage()));
                return;
            } catch (CliException unreachable) {
                reply(exchange, 502, Map.of("code", "TRUST_UNAVAILABLE", "error", unreachable.getMessage()));
                return;
            } catch (IOException | RuntimeException failure) {
                reply(exchange, 500, Map.of("code", "READ_FAILED", "error", String.valueOf(failure.getMessage())));
                return;
            } finally {
                rebuilding.release();
            }
            switch (answer.status()) {
                case ANSWERED -> reply(exchange, 200, blockView(session, answer));
                case PENDING -> {
                    exchange.getResponseHeaders().add("Retry-After", "60");
                    reply(exchange, 503, Map.of("code", "PENDING", "height", height, "error", answer.detail()));
                }
                case NOT_ARCHIVED -> reply(exchange, 404, Map.of("code", "NOT_ARCHIVED", "height", height,
                        "error", answer.detail()));
            }
        }

        /**
         * A package that cannot be built, as {@code prove} reports it: a bad {@code anchor} is 400, no anchor 404, a
         * refusal 409, anything else (the trusted node unreachable or moved on) 502.
         */
        private static void replyStopped(HttpExchange exchange, long height, CliException stopped)
                throws IOException {
            String message = stopped.getMessage();
            if (stopped.exitCode() == CliException.USAGE) {
                reply(exchange, 400, Map.of("code", "BAD_REQUEST", "error", message));
            } else if (message.startsWith("No anchor")) {
                reply(exchange, 404, Map.of("code", "NO_ANCHOR", "height", height, "error", message));
            } else if (message.startsWith("Refused") || message.startsWith("The anchor")) {
                reply(exchange, 409, Map.of("code", "REFUSED", "height", height, "error", message));
            } else {
                reply(exchange, 502, Map.of("code", "TRUST_UNAVAILABLE", "error", message));
            }
        }

        private static Optional<Long> queryHeight(String query) {
            String value = queryValue(query, "height");
            if (value == null) {
                return Optional.empty();
            }
            try {
                long height = Long.parseLong(value);
                return height >= 1 ? Optional.of(height) : Optional.empty();
            } catch (NumberFormatException invalid) {
                return Optional.empty();
            }
        }

        private static String queryValue(String query, String name) {
            if (query == null) {
                return null;
            }
            for (String pair : query.split("&")) {
                int equals = pair.indexOf('=');
                if (equals > 0 && name.equals(pair.substring(0, equals))) {
                    return URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
                }
            }
            return null;
        }

        private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        /**
         * Stops admission, interrupts a rebuild in progress and waits for it, then closes the session. A rebuild that
         * has not stopped by then still uses the session's stores, so they are left for the process exit to release.
         */
        @Override
        public void close() {
            http.stop(0);
            executor.shutdownNow();
            boolean stopped;
            try {
                stopped = executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                stopped = false;
            }
            if (stopped) {
                session.close();
            } else {
                System.err.println("appchain history: a rebuild did not stop within 30 seconds; its scratch "
                        + "directory " + session.rebuilder.workDirectory() + " is left to delete");
            }
        }

        /** Holds the rebuild permit, as a rebuild in progress does (tests). */
        boolean holdRebuildForTesting() {
            return rebuilding.tryAcquire();
        }

        void releaseRebuildForTesting() {
            rebuilding.release();
        }
    }

    // ---- session ------------------------------------------------------------------------------------------------

    /** The trusted node, the archive and the rebuilder over them. */
    static final class Session implements AutoCloseable {
        final String chainId;
        final NodeClient client;
        final NodeTrust trust;
        final String profile;
        final String proofEncodingId;
        final StateHistoryRebuilder rebuilder;
        private final AutoCloseable store;
        private final Path fetched;

        private Session(Trusted trusted, StateHistoryRebuilder rebuilder, AutoCloseable store, Path fetched) {
            this.chainId = trusted.chainId();
            this.client = trusted.client();
            this.trust = trusted.trust();
            this.profile = trusted.profile();
            this.proofEncodingId = trusted.proofEncodingId();
            this.rebuilder = rebuilder;
            this.store = store;
            this.fetched = fetched;
        }

        static Session open(Args args) throws IOException {
            Path archive = args.value("archive") == null ? null : Path.of(args.value("archive"));
            if (archive == null && !HistoryStore.named(args)) {
                throw CliException.usage("--archive <dir> or a store (--store-dir, or --store with --store-setting) "
                        + "is required. Usage: " + USAGE);
            }
            if (archive != null && !Files.isDirectory(archive)) {
                throw CliException.usage("--archive " + archive + " is not a directory");
            }
            int bases = bases(args);
            long maxRecordBytes = maxRecordBytes(args);
            Path work = work(args);
            Trusted trusted = Trusted.open(args);
            String chainId = trusted.chainId();
            NodeClient client = trusted.client();
            NodeTrust trust = trusted.trust();
            StateHistorySource source;
            StoreStateHistorySource store = null;
            Path fetched = null;
            if (HistoryStore.named(args)) {
                fetched = HistoryScratch.fetchDirectory(work);
                try {
                    store = HistoryStore.open(args, chainId, client, fetched);
                } catch (RuntimeException failure) {
                    HistoryScratch.deleteQuietly(fetched);
                    throw failure;
                }
                source = archive == null ? store : StoreStateHistorySource.layered(archive, store);
            } else {
                source = StateHistorySource.local(archive);
            }
            StateHistoryRebuilder rebuilder;
            try {
                rebuilder = new StateHistoryRebuilder(source, chainId, trusted.genesisId(), trusted.profile(), trust,
                        work, bases, maxRecordBytes);
            } catch (IOException | RuntimeException failure) {
                if (store != null) {
                    store.close();
                }
                HistoryScratch.deleteQuietly(fetched);
                throw failure;
            }
            return new Session(trusted, rebuilder, store, fetched);
        }

        @Override
        public void close() {
            try {
                rebuilder.close();
            } catch (IOException ignored) {
                // Scratch space of this process only; nothing to keep.
            }
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // Nothing of the store is kept.
                }
            }
            HistoryScratch.deleteQuietly(fetched);
        }
    }

    /** The trusted node and the chain identity it reports. */
    record Trusted(String chainId, NodeClient client, NodeTrust trust, String genesisId, String profile,
                   String proofEncodingId) {
        static Trusted open(Args args) {
            String chainId = required(args, "chain");
            NodeClient client = new NodeClient(required(args, "trust"), args.value("api-key"));
            NodeTrust trust = new NodeTrust(client, chainId);
            JsonNode identity = trust.identity();
            String genesis = identity.path("genesisId").asText("");
            String profile = identity.path("profile").asText("");
            if (genesis.isEmpty() || profile.isEmpty()) {
                throw CliException.failure("The trusted node does not report a state commitment identity for "
                        + chainId);
            }
            return new Trusted(chainId, client, trust, genesis, profile,
                    identity.path("proofEncodingId").asText(null));
        }
    }

    // ---- arguments ----------------------------------------------------------------------------------------------

    private static int bases(Args args) {
        return args.value("bases") == null ? 2 : (int) positiveLong(args, "bases");
    }

    private static long maxRecordBytes(Args args) {
        return args.value("max-record-mb") == null ? StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES
                : positiveLong(args, "max-record-mb") * 1024 * 1024;
    }

    /**
     * This process's scratch directory under {@code <--work>/yano-history-scratch}, where the rebuilder and the store
     * cache make and delete their own; deleted on exit, and those of processes that are gone deleted now
     * ({@link HistoryScratch}).
     */
    private static Path work(Args args) throws IOException {
        return HistoryScratch.prepare(args.value("work") == null ? Path.of(System.getProperty("java.io.tmpdir"))
                : Path.of(args.value("work")));
    }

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
