package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The builder's HTTP API (JDK {@link HttpServer}, JSON): {@code GET /api/manifest}, {@code GET /api/status},
 * {@code POST /api/discover}, {@code POST /api/build}, {@code POST /api/submit}, {@code GET /api/tx/{txId}}. CORS is
 * open ({@code *}, no credentials), there is no authentication and no cookie: the service holds no key and returns
 * only unsigned transactions. Bodies are limited ({@link #MAX_BODY_BYTES}); discovery and builds run under a
 * concurrency cap; {@code /api/status} is computed by one request at a time and served from a cache for
 * {@value #STATUS_TTL_MS} ms after each refresh completes (the last status while one runs), so polling it costs no
 * upstream work per poll and holds no worker waiting. Errors are
 * {@code {"error": {"code", "message"}}}: 4xx for the request or a refusal (a refusal's message is the support
 * builder's plain reason), 5xx when L1 or the service failed.
 *
 * <p>With a {@link WebUi}, every other {@code GET} serves the exit app's web UI from this jar ({@code /} is its page),
 * so the page and the API share one origin.
 */
public final class ApiServer {
    private static final Logger LOG = LoggerFactory.getLogger(ApiServer.class);
    /** The largest request body: a snapshot and a wallet's UTxOs fit (B5). */
    public static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    /** The largest wallet UTxO list a build reads. */
    static final int MAX_WALLET_UTXOS = 500;
    /** The largest signed transaction accepted for submission (twice the protocol's limit). */
    static final int MAX_TX_BYTES = 32 * 1024;
    /** How long one computed {@code /api/status} answers every status request. */
    static final long STATUS_TTL_MS = 10_000;
    /** The trust label of this custody (ADR-059 D8g §9), shown by the web app. */
    public static final String TRUST_LABEL = "FEDERATED_COSIGNED_WITH_ESCAPE_HATCH";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Where this builder's proofs come from besides an uploaded snapshot (ADR-059 D8g §7): configured nodes, and the
     * state rebuilt from published data.
     */
    public record Sources(boolean nodes, Optional<PublishedState> published) {
    }

    /** A JSON response. */
    public record Response(int status, JsonNode body) {
    }

    /** A failure the API reports with a status and a code. */
    static final class ApiError extends RuntimeException {
        final int status;
        final String code;

        ApiError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private final ExitPlanner planner;
    private final Discovery discovery;
    private final Nodes nodes;
    private final String version;
    private final Semaphore heavy;
    private final Optional<WebUi> ui;
    private final Sources sources;
    private final Object statusLock = new Object();
    private CachedStatus statusCache;
    private CompletableFuture<JsonNode> statusInFlight;
    private HttpServer server;
    private ExecutorService executor;

    public ApiServer(ExitPlanner planner, Nodes nodes, String version, int concurrency) {
        this(planner, nodes, version, concurrency, Optional.empty());
    }

    /** {@code ui}: the web UI served at {@code /}; empty serves the API only. */
    ApiServer(ExitPlanner planner, Nodes nodes, String version, int concurrency, Optional<WebUi> ui) {
        this(planner, nodes, version, concurrency, ui, new Sources(nodes.configured(), Optional.empty()));
    }

    /** {@code sources}: what {@code nodes} reads from, for the page's trust facts. */
    ApiServer(ExitPlanner planner, Nodes nodes, String version, int concurrency, Optional<WebUi> ui,
              Sources sources) {
        this.sources = sources;
        this.ui = ui;
        this.planner = planner;
        this.discovery = new Discovery(planner);
        this.nodes = nodes;
        this.version = version;
        this.heavy = new Semaphore(concurrency);
    }

    /** Starts serving on {@code bind:port} (port 0 picks one); returns the bound port. */
    public int start(String bind, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(bind, port), 64);
        executor = Executors.newFixedThreadPool(16);
        server.setExecutor(executor);
        server.createContext("/", this::exchange);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    private void exchange(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Access-Control-Allow-Origin", "*");
            headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            headers.set("Access-Control-Allow-Headers", "Content-Type");
            headers.set("Access-Control-Max-Age", "600");
            headers.set("Cache-Control", "no-store");
            if (exchange.getRequestMethod().equals("OPTIONS")) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (ui.isPresent() && !path.startsWith("/api/") && !path.equals("/api")) {
                serveUi(exchange, ui.get(), path);
                return;
            }
            Response response;
            try {
                byte[] body = exchange.getRequestMethod().equals("POST") ? readBody(exchange) : new byte[0];
                response = handle(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body);
            } catch (ApiError error) {
                response = error(error.status, error.code, error.getMessage());
            }
            byte[] bytes = JSON.writeValueAsBytes(response.body());
            headers.set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /** A file of the web UI, or a plain 404/405. The page is never framed (it asks a wallet to sign). */
    private static void serveUi(HttpExchange exchange, WebUi ui, String path) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.remove("Access-Control-Allow-Origin");
        headers.remove("Access-Control-Allow-Methods");
        headers.remove("Access-Control-Allow-Headers");
        headers.remove("Access-Control-Max-Age");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Content-Security-Policy", "frame-ancestors 'none'");
        headers.set("Referrer-Policy", "no-referrer");
        String method = exchange.getRequestMethod();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            headers.set("Allow", "GET, HEAD");
            exchange.sendResponseHeaders(405, -1);
            return;
        }
        Optional<WebUi.Asset> asset = ui.asset(path);
        if (asset.isEmpty()) {
            byte[] missing = "not found\n".getBytes(StandardCharsets.UTF_8);
            headers.set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(404, method.equals("HEAD") ? -1 : missing.length);
            if (!method.equals("HEAD")) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(missing);
                }
            }
            return;
        }
        headers.set("Content-Type", asset.get().contentType());
        headers.set("Cache-Control", asset.get().cacheControl());
        byte[] bytes = asset.get().bytes();
        exchange.sendResponseHeaders(200, method.equals("HEAD") ? -1 : bytes.length);
        if (!method.equals("HEAD")) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null && length.matches("\\d{1,19}") && Long.parseLong(length) > MAX_BODY_BYTES) {
            throw new ApiError(413, "TOO_LARGE", "the request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        try (InputStream in = exchange.getRequestBody()) {
            byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw new ApiError(413, "TOO_LARGE", "the request body is larger than " + MAX_BODY_BYTES + " bytes");
            }
            return body;
        }
    }

    /** Routes one request; every failure becomes an error response. */
    public Response handle(String method, String path, byte[] body) {
        try {
            if (path.equals("/api/manifest")) return get(method, this::manifest);
            if (path.equals("/api/status")) return get(method, this::status);
            if (path.equals("/api/discover")) return post(method, () -> heavy(() -> discover(json(body))));
            if (path.equals("/api/build")) return post(method, () -> heavy(() -> build(json(body))));
            if (path.equals("/api/submit")) return post(method, () -> submit(json(body)));
            if (path.startsWith("/api/tx/")) return get(method, () -> tx(path.substring("/api/tx/".length())));
            return error(404, "NOT_FOUND", "no route " + path);
        } catch (ApiError error) {
            return error(error.status, error.code, error.getMessage());
        } catch (BadRequest invalid) {
            return error(400, "BAD_REQUEST", invalid.getMessage());
        } catch (PayoutTxBuilder.BuildException refused) {
            return error(422, "REFUSED", refused.getMessage());
        } catch (BlockfrostL1.Rejected rejected) {
            return error(422, "SUBMIT_REJECTED", rejected.getMessage());
        } catch (L1.Unavailable unavailable) {
            return error(502, "L1_UNAVAILABLE", unavailable.getMessage());
        } catch (IllegalArgumentException refused) {
            // The support builders and pins refuse a precondition they cannot meet with IllegalArgumentException too.
            return error(422, "REFUSED", refused.getMessage());
        } catch (RuntimeException failure) {
            LOG.error("request {} {} failed", method, path, failure);
            return error(500, "INTERNAL", "the builder failed: " + failure.getClass().getSimpleName());
        }
    }

    private record CachedStatus(long atMs, JsonNode body) {
    }

    /**
     * The status, computed by at most one request at a time and served from the cache for {@value #STATUS_TTL_MS} ms
     * after a success completes. While a refresh runs, the other requests get the last completed status at once; only
     * a cold start (no status completed yet) waits for the refresh's answer, success or failure.
     */
    private JsonNode status() {
        CompletableFuture<JsonNode> flight;
        boolean owner = false;
        synchronized (statusLock) {
            if (statusCache != null) {
                long age = planner.now() - statusCache.atMs();
                if (age >= 0 && age < STATUS_TTL_MS) return statusCache.body();
            }
            if (statusInFlight == null) {
                statusInFlight = new CompletableFuture<>();
                owner = true;
            } else if (statusCache != null) {
                return statusCache.body();
            }
            flight = statusInFlight;
        }
        if (owner) {
            try {
                JsonNode body = discovery.status(proofs(Optional.empty()));
                synchronized (statusLock) {
                    statusCache = new CachedStatus(planner.now(), body);
                    statusInFlight = null;
                }
                flight.complete(body);
            } catch (RuntimeException failure) {
                synchronized (statusLock) {
                    statusInFlight = null;
                }
                flight.completeExceptionally(failure);
            }
        }
        try {
            return flight.join();
        } catch (CompletionException failed) {
            if (failed.getCause() instanceof RuntimeException cause) throw cause;
            throw failed;
        }
    }

    private interface Handler {
        JsonNode handle();
    }

    private static Response get(String method, Handler handler) {
        if (!method.equals("GET")) throw new ApiError(405, "METHOD_NOT_ALLOWED", "use GET");
        return new Response(200, handler.handle());
    }

    private static Response post(String method, Handler handler) {
        if (!method.equals("POST")) throw new ApiError(405, "METHOD_NOT_ALLOWED", "use POST");
        return new Response(200, handler.handle());
    }

    private JsonNode heavy(Handler handler) {
        boolean acquired;
        try {
            acquired = heavy.tryAcquire(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) throw new ApiError(503, "BUSY", "the builder is busy; retry shortly");
        try {
            return handler.handle();
        } finally {
            heavy.release();
        }
    }

    static Response error(int status, String code, String message) {
        ObjectNode body = JSON.createObjectNode();
        ObjectNode error = body.putObject("error");
        error.put("code", code);
        error.put("message", message == null ? code : message);
        return new Response(status, body);
    }

    private static JsonNode json(byte[] body) {
        try {
            JsonNode node = JSON.readTree(body);
            if (node == null || !node.isObject()) throw new BadRequest("the body is a JSON object");
            return node;
        } catch (JsonProcessingException malformed) {
            throw new BadRequest("the body is not JSON");
        } catch (IOException unreadable) {
            throw new BadRequest("the body is unreadable");
        }
    }

    // ------------------------------------------------------------------ routes

    private JsonNode manifest() {
        Deployment deployment = planner.deployment();
        ObjectNode out = (ObjectNode) JSON.valueToTree(deployment.manifest());
        out.put("builderVersion", version);
        out.put("trustLabel", TRUST_LABEL);
        DataAvailabilityMode da = deployment.dataAvailability();
        ObjectNode availability = out.putObject("dataAvailabilityLabel");
        availability.put("mode", da.wire());
        availability.put("label", da.label());
        availability.put("meaning", da.meaning());
        availability.put("checkpointIntervalBlocks", deployment.checkpointIntervalBlocks());
        deployment.dataAvailabilityNotices().forEach(availability.withArray("notices")::add);
        ObjectNode proofSources = out.putObject("proofSources");
        proofSources.put("snapshot", true);
        proofSources.put("nodes", sources.nodes());
        proofSources.put("published", sources.published().isPresent());
        sources.published().ifPresent(state -> proofSources.set("publishedStatus", state.status()));
        ObjectNode allow = out.putObject("allowLists");
        hexArray(allow.putArray("scriptOutputAddresses"), deployment.scriptOutputAddresses());
        hexArray(allow.putArray("smartWalletPaymentScriptHashes"), deployment.smartWalletPaymentScriptHashes());
        allow.put("forcedInboxPolicyId", Codec.hex(deployment.forcedPins().inboxPolicyId()));
        allow.put("forcedInboxAddress", Codec.hex(deployment.exitPins().inboxAddress()));
        allow.put("exitModeThreadAddress", Codec.hex(deployment.exitPins().threadAddress()));
        hexArray(allow.putArray("withdrawalScriptHashes"), deployment.withdrawalScriptCredentials());
        List<byte[]> plb = deployment.smartWalletPaymentScriptHashes();
        if (plb.isEmpty()) out.putNull("programmableLogicBaseScriptHash");
        else out.put("programmableLogicBaseScriptHash", Codec.hex(plb.getFirst()));
        ArrayNode vaults = out.putArray("vaults");
        for (Deployment.Target target : deployment.targets()) {
            vaults.add(JSON.valueToTree(ExitAction.VaultRef.of(target)));
        }
        ObjectNode l1 = out.putObject("l1");
        l1.put("networkId", deployment.networkId());
        L1.Tip tip = planner.l1().tip();
        l1.put("tipSlot", tip.slot());
        l1.put("tipTimeMs", tip.timeMs());
        out.put("nodes", nodes.configured());
        return out;
    }

    private static void hexArray(ArrayNode array, List<byte[]> values) {
        values.forEach(value -> array.add(Codec.hex(value)));
    }

    private Proofs proofs(Optional<JsonNode> snapshot) {
        Optional<Snapshot> parsed = Optional.empty();
        if (snapshot.isPresent() && !snapshot.get().isNull()) {
            try {
                parsed = Optional.of(Snapshot.parse(snapshot.get()));
            } catch (IllegalArgumentException invalid) {
                throw new BadRequest("snapshot: " + invalid.getMessage());
            }
        }
        return new Proofs(parsed, nodes);
    }

    private JsonNode discover(JsonNode body) {
        List<byte[]> addresses = new ArrayList<>();
        JsonNode list = body.path("addresses");
        if (!list.isArray() || list.isEmpty() || list.size() > 1_000) {
            throw new BadRequest("addresses is a list of 1 to 1000 hex addresses");
        }
        for (JsonNode address : list) addresses.add(hex(address, 29, 128, "an address"));
        List<byte[]> accounts = new ArrayList<>();
        JsonNode entered = body.path("accountIds");
        if (!entered.isMissingNode() && !entered.isNull()) {
            if (!entered.isArray() || entered.size() > 16) throw new BadRequest("accountIds is a list of at most 16");
            for (JsonNode account : entered) accounts.add(hex(account, 28, 28, "an account id"));
        }
        List<Hash32> claimIds = new ArrayList<>();
        JsonNode claims = body.path("claimIds");
        if (!claims.isMissingNode() && !claims.isNull()) {
            if (!claims.isArray() || claims.size() > Discovery.MAX_ENTERED_CLAIMS) {
                throw new BadRequest("claimIds is a list of at most " + Discovery.MAX_ENTERED_CLAIMS);
            }
            for (JsonNode claim : claims) {
                Hash32 id = Hash32.of(hex(claim, 32, 32, "a claim id"));
                if (!claimIds.contains(id)) claimIds.add(id);
            }
        }
        WalletIdentity wallet = WalletIdentity.of(addresses, planner.deployment().networkId(), accounts);
        return discovery.discover(wallet, proofs(Optional.ofNullable(body.get("snapshot"))), claimIds);
    }

    private JsonNode build(JsonNode body) {
        ExitAction action;
        try {
            action = JSON.treeToValue(body.path("action"), ExitAction.class);
        } catch (JsonProcessingException | IllegalArgumentException malformed) {
            throw new BadRequest("action is not a valid exit action: " + malformed.getMessage());
        }
        JsonNode wallet = body.path("wallet");
        if (!wallet.isObject()) throw new BadRequest("wallet is required");
        JsonNode utxos = wallet.path("utxos");
        if (!utxos.isArray() || utxos.size() > MAX_WALLET_UTXOS) {
            throw new BadRequest("wallet.utxos is a list of at most " + MAX_WALLET_UTXOS + " CIP-30 UTxOs");
        }
        List<Cip30Utxo> decoded = new ArrayList<>();
        for (JsonNode utxo : utxos) {
            try {
                decoded.add(Cip30Utxo.decode(utxo.asText(null)));
            } catch (IllegalArgumentException malformed) {
                throw new BadRequest("wallet.utxos: " + malformed.getMessage());
            }
        }
        byte[] change = hex(wallet.path("changeAddress"), 29, 128, "wallet.changeAddress");
        ExitPlanner.Built built = planner.build(action, new ExitPlanner.Wallet(decoded, change),
                proofs(Optional.ofNullable(body.get("snapshot"))));
        ObjectNode out = JSON.createObjectNode();
        out.put("unsignedTxCborHex", Codec.hex(built.cbor()));
        out.put("txId", built.txId().hex());
        out.put("fee", built.fee().toString());
        out.put("validFromSlot", built.validFromSlot());
        out.put("ttlSlot", built.ttlSlot());
        hexArray(out.putArray("requiredSigners"), built.requiredSigners());
        built.expected().ifPresentOrElse(expected -> {
            ObjectNode e = out.putObject("expected");
            e.put("payTo", Codec.hex(expected.payTo()));
            ObjectNode value = e.putObject("value");
            value.put("lovelace", expected.lovelace().toString());
            ArrayNode assets = value.putArray("assets");
            for (Map.Entry<org.yanoproject.x.assets.contracts.AssetId, BigInteger> asset
                    : expected.assets().entrySet()) {
                assets.addObject().put("unit", Codec.unit(asset.getKey())).put("quantity",
                        asset.getValue().toString());
            }
        }, () -> out.putNull("expected"));
        out.set("summary", built.summary());
        ArrayNode inputTxs = out.putArray("inputTxs");
        built.inputTxs().forEach(source -> inputTxs.add(Codec.hex(source)));
        return out;
    }

    private JsonNode submit(JsonNode body) {
        byte[] signed = hex(body.path("signedTxCborHex"), 1, MAX_TX_BYTES, "signedTxCborHex");
        Hash32 txId = planner.l1().submit(signed);
        ObjectNode out = JSON.createObjectNode();
        out.put("txId", txId.hex());
        return out;
    }

    private JsonNode tx(String id) {
        if (!id.matches("[0-9a-f]{64}")) throw new BadRequest("the tx id is 32 bytes of lowercase hex");
        Optional<Long> slot = planner.l1().confirmedSlot(Hash32.ofHex(id));
        ObjectNode out = JSON.createObjectNode();
        out.put("confirmed", slot.isPresent());
        slot.ifPresent(s -> out.put("slot", s));
        return out;
    }

    private static byte[] hex(JsonNode node, int min, int max, String what) {
        if (!node.isTextual()) throw new BadRequest(what + " is a hex string");
        try {
            return Codec.hex(node.asText(), min, max, what);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest(invalid.getMessage());
        }
    }
}
