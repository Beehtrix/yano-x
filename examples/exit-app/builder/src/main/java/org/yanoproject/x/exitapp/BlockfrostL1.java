package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link L1} over a Blockfrost-compatible L1 indexer with the full transaction history: Blockfrost or Yaci Store. A
 * Yano node's L1 API ({@code /api/v1/}) is not enough: it resolves a transaction's inputs from the spent outputs it
 * still retains and prunes those after a window, so it cannot guarantee the complete history of the vault's
 * transactions, which the builder reads to rebuild each shard's paid set. The optional project id is sent as
 * Blockfrost's {@code project_id} header and never logged. Address listings are taken at one L1 point (the latest
 * block hash is read before and after the paged scan), as the QA tool does.
 *
 * <p>A reference script's size sets the Conway reference-script fee. An API that serves the output's
 * {@code script_ref} gives the size with the output; Blockfrost serves only its {@code reference_script_hash}, so the
 * size is read once per script from {@code scripts/{hash}/cbor} (a native script's from {@code scripts/{hash}/json})
 * and cached, with the same meaning: the bytes of the output's script reference {@code [type, script]}. A size that
 * cannot be read fails the request: a size of zero would build a transaction whose fee L1 rejects.
 */
public final class BlockfrostL1 implements L1 {
    private static final Logger LOG = LoggerFactory.getLogger(BlockfrostL1.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int PAGE = 100;
    static final int MAX_PAGES = 1_000;
    static final int LISTING_ATTEMPTS = 5;
    private static final long PARAMS_TTL_MS = 60_000;

    private final String base;
    private final String projectId;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final BFBackendService backend;
    private volatile ProtocolParams params;
    private volatile long paramsAt;
    /** The script-reference size of each script resolved by hash (bounded; a full cache just stops adding). */
    private final Map<String, Integer> scriptSizes = new ConcurrentHashMap<>();
    static final int MAX_CACHED_SCRIPTS = 4_096;

    public BlockfrostL1(String baseUrl, String projectId) {
        this.base = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.projectId = projectId == null || projectId.isBlank() ? null : projectId;
        this.backend = new BFBackendService(base, this.projectId == null ? "exit-app" : this.projectId);
    }

    @Override
    public Tip tip() {
        JsonNode block = json(get("blocks/latest"), "blocks/latest");
        if (!block.hasNonNull("slot") || !block.hasNonNull("hash")) {
            throw new Unavailable("the L1 API does not report its latest block");
        }
        return new Tip(block.path("slot").asLong(), block.path("time").asLong() * 1000, block.path("hash").asText());
    }

    @Override
    public List<ResolvedOutput> outputsAt(byte[] address) {
        String bech32 = Codec.bech32(address);
        for (int attempt = 0; attempt < LISTING_ATTEMPTS; attempt++) {
            String before = tip().hash();
            List<ResolvedOutput> listed = scan(bech32);
            if (before.equals(tip().hash())) return listed;
        }
        throw new Unavailable("the L1 listing of " + bech32 + " did not stabilize: a block landed during each of "
                + LISTING_ATTEMPTS + " scans; retry");
    }

    private List<ResolvedOutput> scan(String bech32) {
        List<ResolvedOutput> out = new ArrayList<>();
        for (int page = 1; ; page++) {
            if (page > MAX_PAGES) {
                throw new Unavailable("address " + bech32 + " holds more than " + MAX_PAGES * PAGE + " outputs");
            }
            HttpResponse<String> response = get("addresses/" + bech32 + "/utxos?count=" + PAGE + "&page=" + page);
            if (response.statusCode() == 404 && page == 1) return out;
            JsonNode list = json(response, "the listing of " + bech32);
            if (!list.isArray()) throw new Unavailable("the L1 listing of " + bech32 + " is not a list");
            for (JsonNode node : list) out.add(resolve(node, null));
            if (list.size() < PAGE) return out;
        }
    }

    @Override
    public Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint) {
        HttpResponse<String> response = get("utxos/" + outpoint.txIdHex() + "/" + outpoint.index());
        if (response.statusCode() == 200) return Optional.of(resolve(json(response, "utxos"), null));
        // Blockfrost has no outpoint route: the transaction's outputs say whether one is consumed.
        HttpResponse<String> tx = get("txs/" + outpoint.txIdHex() + "/utxos");
        if (tx.statusCode() == 404) return Optional.empty();
        for (JsonNode output : json(tx, "txs/utxos").path("outputs")) {
            if (output.path("output_index").asInt(-1) != outpoint.index()) continue;
            boolean known = output.has("consumed_by_tx");
            if (!known || !output.get("consumed_by_tx").isNull()) return Optional.empty();
            return Optional.of(resolve(output, outpoint.txIdHex()));
        }
        return Optional.empty();
    }

    @Override
    public ProtocolParams protocolParams() {
        ProtocolParams cached = params;
        if (cached != null && System.currentTimeMillis() - paramsAt < PARAMS_TTL_MS) return cached;
        try {
            Result<ProtocolParams> result = backend.getEpochService().getProtocolParameters();
            if (!result.isSuccessful() || result.getValue() == null) {
                throw new Unavailable("the L1 API serves no protocol parameters: " + result.getResponse());
            }
            params = result.getValue();
            paramsAt = System.currentTimeMillis();
            return params;
        } catch (Unavailable unavailable) {
            throw unavailable;
        } catch (Exception failure) {
            throw new Unavailable("the L1 API serves no protocol parameters", failure);
        }
    }

    @Override
    public TransactionEvaluator evaluator() {
        return (cbor, utxos) -> backend.getTransactionService().evaluateTx(cbor);
    }

    @Override
    public Optional<BigInteger> rewardBalance(byte[] rewardAddress) {
        HttpResponse<String> response = get("accounts/" + Codec.bech32(rewardAddress));
        if (response.statusCode() == 404) return Optional.empty();
        String amount = json(response, "accounts").path("withdrawable_amount").asText("");
        if (!amount.matches("\\d+")) throw new Unavailable("the L1 API reports no withdrawable amount");
        return Optional.of(new BigInteger(amount));
    }

    @Override
    public Optional<TxIo> transaction(Hash32 txId) {
        HttpResponse<String> response = get("txs/" + txId.hex() + "/utxos");
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode tx = json(response, "txs/utxos");
        List<ResolvedOutput> inputs = new ArrayList<>();
        for (JsonNode input : tx.path("inputs")) {
            if (input.path("reference").asBoolean(false) || input.path("collateral").asBoolean(false)) continue;
            inputs.add(resolve(input, null));
        }
        List<ResolvedOutput> outputs = new ArrayList<>();
        for (JsonNode output : tx.path("outputs")) {
            if (output.path("collateral").asBoolean(false)) continue;
            outputs.add(resolve(output, txId.hex()));
        }
        return Optional.of(new TxIo(inputs, outputs));
    }

    @Override
    public Optional<List<ResolvedOutput>> referenceInputs(Hash32 txId) {
        HttpResponse<String> response = get("txs/" + txId.hex() + "/utxos");
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode tx = json(response, "txs/utxos");
        List<ResolvedOutput> out = new ArrayList<>();
        for (JsonNode input : tx.path("inputs")) {
            if (input.path("reference").asBoolean(false)) out.add(resolve(input, null));
        }
        return Optional.of(out);
    }

    /**
     * {@code txs/{hash}/metadata/cbor}: each row's {@code metadata} (CBOR hex), or the older {@code cbor_metadata}
     * ({@code \\x}-prefixed hex). Empty when the API does not serve the route.
     */
    @Override
    public Optional<List<Metadatum>> transactionMetadata(Hash32 txId) {
        try {
            HttpResponse<String> response = get("txs/" + txId.hex() + "/metadata/cbor");
            if (response.statusCode() != 200) return Optional.empty();
            List<Metadatum> rows = new ArrayList<>();
            for (JsonNode row : JSON.readTree(response.body())) {
                String hex = row.hasNonNull("metadata") ? row.get("metadata").asText()
                        : row.path("cbor_metadata").asText("");
                if (hex.startsWith("\\x")) hex = hex.substring(2);
                rows.add(new Metadatum(row.path("label").asText(), Codec.HEX.parseHex(hex)));
            }
            return Optional.of(rows);
        } catch (RuntimeException | java.io.IOException unavailable) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<byte[]> transactionCbor(Hash32 txId) {
        try {
            // A non-200 answer (404 from an API without the route, or for a transaction it does not have yet) means
            // the build goes out without these bytes and the page warns.
            HttpResponse<String> response = get("txs/" + txId.hex() + "/cbor");
            if (response.statusCode() != 200) return Optional.empty();
            return Optional.of(Codec.HEX.parseHex(JSON.readTree(response.body()).path("cbor").asText()));
        } catch (RuntimeException | java.io.IOException unavailable) {
            return Optional.empty();
        }
    }

    @Override
    public Hash32 submit(byte[] signedCbor) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "tx/submit"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(signedCbor));
        if (projectId != null) request.header("project_id", projectId);
        HttpResponse<String> response = send(request.build());
        if (response.statusCode() >= 300) {
            throw new Rejected("L1 rejected the transaction (HTTP " + response.statusCode() + "): "
                    + abbreviate(response.body()));
        }
        String id = response.body().replace("\"", "").trim();
        if (!id.matches("[0-9a-f]{64}")) throw new Unavailable("the L1 API answered the submission with no tx id");
        return Hash32.ofHex(id);
    }

    /** L1 refused a submitted transaction (HTTP 400 to the browser, with L1's reason). */
    public static final class Rejected extends RuntimeException {
        public Rejected(String message) {
            super(message);
        }
    }

    @Override
    public Optional<Long> confirmedSlot(Hash32 txId) {
        HttpResponse<String> response = get("txs/" + txId.hex());
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode tx = json(response, "txs");
        return tx.hasNonNull("slot") ? Optional.of(tx.get("slot").asLong()) : Optional.empty();
    }

    /**
     * What this L1 API serves of what the builder needs (B5), as {@code capability -> served}; logged at startup.
     * {@code probeAddress} is an address with outputs (the exit-mode thread's), so a transaction can be followed.
     */
    public Map<String, Boolean> probe(byte[] probeAddress, Optional<byte[]> rewardAddress) {
        Map<String, Boolean> served = new LinkedHashMap<>();
        served.put("blocks/latest", ok(this::tip));
        served.put("protocol parameters", ok(this::protocolParams));
        List<ResolvedOutput> outputs = new ArrayList<>();
        served.put("addresses/{a}/utxos", ok(() -> outputs.addAll(outputsAt(probeAddress))));
        if (!outputs.isEmpty()) {
            ResolvedOutput sample = outputs.getFirst();
            served.put("utxos/{tx}/{ix} or consumed_by_tx", ok(() -> unspent(sample.outpoint()).orElseThrow()));
            served.put("txs/{h}/utxos", ok(() -> transaction(sample.outpoint().txId()).orElseThrow()));
            served.put("txs/{h}/cbor", ok(() -> transactionCbor(sample.outpoint().txId()).orElseThrow()));
            served.put("txs/{h}", ok(() -> confirmedSlot(sample.outpoint().txId()).orElseThrow()));
        }
        rewardAddress.ifPresent(reward -> served.put("accounts/{reward}", ok(() -> rewardBalance(reward))));
        served.forEach((capability, ok) -> {
            if (!ok) LOG.warn("L1 API at {} does not serve {}", base, capability);
        });
        LOG.info("L1 API probe at {}: {} (evaluate and tx/submit are not probed: they would need a transaction)",
                base, served);
        return served;
    }

    private static boolean ok(java.util.function.Supplier<?> read) {
        try {
            read.get();
            return true;
        } catch (RuntimeException missing) {
            return false;
        }
    }

    // ------------------------------------------------------------------ JSON

    /** The script-reference size of a reference script known only by its hash. */
    @FunctionalInterface
    interface ScriptSizes {
        int of(String scriptHashHex);
    }

    /**
     * The size of script {@code hashHex}'s script reference ({@code [type, script]}, as {@code script_ref} carries
     * it), read from the L1 API once and cached.
     *
     * @throws Unavailable when the L1 API serves neither the script's CBOR nor its native-script JSON
     */
    int referenceScriptSize(String hashHex) {
        Integer cached = scriptSizes.get(hashHex);
        if (cached != null) return cached;
        int size = fetchScriptSize(hashHex);
        if (scriptSizes.size() < MAX_CACHED_SCRIPTS) scriptSizes.put(hashHex, size);
        return size;
    }

    private int fetchScriptSize(String hashHex) {
        if (!hashHex.matches("[0-9a-f]{56}")) {
            throw new Unavailable("the L1 API reports a malformed reference script hash");
        }
        HttpResponse<String> cbor = get("scripts/" + hashHex + "/cbor");
        if (cbor.statusCode() == 200) {
            String hex = json(cbor, "scripts/{hash}/cbor").path("cbor").asText("");
            if (!hex.isEmpty() && hex.length() % 2 == 0 && hex.matches("[0-9a-fA-F]+")) {
                return plutusScriptRefSize(Codec.HEX.parseHex(hex.toLowerCase(java.util.Locale.ROOT)));
            }
        }
        HttpResponse<String> json = get("scripts/" + hashHex + "/json");
        if (json.statusCode() == 200) {
            JsonNode script = json(json, "scripts/{hash}/json").path("json");
            if (script.isObject()) {
                try {
                    return NativeScript.deserializeJson(script.toString()).scriptRefBytes().length;
                } catch (Exception malformed) {
                    // Falls through to the refusal below.
                }
            }
        }
        throw new Unavailable("the L1 API serves no script " + hashHex + " (scripts/{hash}/cbor or /json): its size"
                + " sets the reference-script fee, so no transaction reading it is built");
    }

    /**
     * The script-reference size of a Plutus script from its CBOR as Blockfrost serves it: {@code [3, script]} where
     * {@code script} is the script's CBOR byte string. Blockfrost's {@code cbor} is that byte string (the flat
     * program wrapped twice); a single-wrapped answer is wrapped once more, as the script reference would carry it.
     */
    static int plutusScriptRefSize(byte[] cbor) {
        int inner = byteStringPayload(cbor);
        boolean doubleWrapped = inner >= 0 && byteStringPayload(Arrays.copyOfRange(cbor, cbor.length - inner,
                cbor.length)) >= 0;
        int script = doubleWrapped ? cbor.length : headerLength(cbor.length) + cbor.length;
        return 2 + script;
    }

    /** The payload length when {@code bytes} is exactly one definite CBOR byte string; -1 otherwise. */
    private static int byteStringPayload(byte[] bytes) {
        if (bytes.length == 0 || (bytes[0] & 0xe0) != 0x40) return -1;
        int info = bytes[0] & 0x1f;
        long length;
        int header;
        if (info < 24) {
            length = info;
            header = 1;
        } else if (info <= 27) {
            header = 1 + (1 << (info - 24));
            if (bytes.length < header) return -1;
            length = 0;
            for (int i = 1; i < header; i++) length = (length << 8) | (bytes[i] & 0xff);
        } else {
            return -1;
        }
        return header + length == bytes.length ? (int) length : -1;
    }

    private static int headerLength(int length) {
        return length < 24 ? 1 : length < 256 ? 2 : length < 65_536 ? 3 : 5;
    }

    private ResolvedOutput resolve(JsonNode node, String txIdHex) {
        return resolved(node, txIdHex, this::referenceScriptSize);
    }

    static ResolvedOutput resolved(JsonNode node, String txIdHex, ScriptSizes sizes) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace = BigInteger.ZERO;
        for (JsonNode amount : node.path("amount")) {
            String unit = amount.path("unit").asText();
            BigInteger quantity = new BigInteger(amount.path("quantity").asText());
            if (unit.equals("lovelace")) {
                lovelace = quantity;
            } else if (unit.length() >= 56) {
                assets.merge(AssetId.ofHex(unit.substring(0, 56), unit.substring(56)), quantity, BigInteger::add);
            }
        }
        Optional<byte[]> datum = node.hasNonNull("inline_datum")
                ? Optional.of(Codec.HEX.parseHex(node.get("inline_datum").asText())) : Optional.empty();
        Optional<ResolvedOutput.ReferenceScript> script = Optional.empty();
        if (node.hasNonNull("reference_script_hash")) {
            String hash = node.get("reference_script_hash").asText();
            String ref = node.path("script_ref").asText("");
            int size = ref.isEmpty() ? sizes.of(hash) : ref.length() / 2;
            script = Optional.of(new ResolvedOutput.ReferenceScript(Codec.HEX.parseHex(hash), size,
                    Optional.empty()));
        }
        String tx = node.hasNonNull("tx_hash") ? node.get("tx_hash").asText() : txIdHex;
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex(tx), node.path("output_index").asInt()),
                Codec.bech32(node.path("address").asText(), "address"), lovelace, assets, datum, script);
    }

    // ------------------------------------------------------------------ HTTP

    private HttpResponse<String> get(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .GET();
        if (projectId != null) request.header("project_id", projectId);
        return send(request.build());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted");
        } catch (java.io.IOException unreachable) {
            throw new Unavailable("the L1 API is unreachable: " + unreachable.getMessage(), unreachable);
        }
    }

    private static JsonNode json(HttpResponse<String> response, String what) {
        if (response.statusCode() != 200) {
            throw new Unavailable("the L1 API answered " + what + " with HTTP " + response.statusCode());
        }
        try {
            return JSON.readTree(response.body());
        } catch (java.io.IOException malformed) {
            throw new Unavailable("the L1 API answered " + what + " with malformed JSON");
        }
    }

    private static String abbreviate(String body) {
        return body == null ? "" : body.length() > 2_000 ? body.substring(0, 2_000) + "…" : body;
    }
}
