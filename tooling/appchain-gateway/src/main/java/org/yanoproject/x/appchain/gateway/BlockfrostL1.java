package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.backend.model.Block;
import com.bloxbean.cardano.client.backend.model.TransactionContent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** {@link GatewayL1} over a Blockfrost-compatible API (DevKit's Yaci Store, a provider, or a Yano node's L1 API). */
public final class BlockfrostL1 implements GatewayL1 {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String baseUrl;
    private final BackendService backend;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public BlockfrostL1(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.backend = new BFBackendService(this.baseUrl, "yano-gateway");
    }

    /** The backend, for building transactions with this API's protocol parameters and script evaluation. */
    public BackendService backend() {
        return backend;
    }

    @Override
    public Tip tip() {
        Block block = value(call(() -> backend.getBlockService().getLatestBlock()), "the L1 tip");
        return new Tip(block.getHeight(), block.getSlot());
    }

    @Override
    public long blockSlot(long height) {
        return value(call(() -> backend.getBlockService().getBlockByNumber(BigInteger.valueOf(height))),
                "L1 block " + height).getSlot();
    }

    @Override
    public Optional<Transaction> transaction(String hash) {
        JsonNode content = getJsonOrNull("txs/" + hash);
        if (content == null || !content.hasNonNull("block_height")) return Optional.empty();
        // The Blockfrost model drops the inputs' outpoints, so this reads the endpoint's JSON itself.
        JsonNode utxos = getJson("txs/" + hash + "/utxos");
        List<String> inputs = new ArrayList<>();
        for (JsonNode input : utxos.path("inputs")) {
            if (input.path("collateral").asBoolean(false) || input.path("reference").asBoolean(false)) continue;
            inputs.add(input.path("tx_hash").asText() + "#" + input.path("output_index").asInt());
        }
        List<Output> outputs = new ArrayList<>();
        for (JsonNode output : utxos.path("outputs")) {
            if (output.path("collateral").asBoolean(false)) continue;
            Map<String, BigInteger> amounts = new LinkedHashMap<>();
            for (JsonNode amount : output.path("amount")) {
                amounts.merge(amount.path("unit").asText(), new BigInteger(amount.path("quantity").asText()),
                        BigInteger::add);
            }
            outputs.add(new Output(hash, output.path("output_index").asInt(), output.path("address").asText(),
                    amounts, text(output, "inline_datum"), text(output, "reference_script_hash")));
        }
        // Phase-2 failure: Blockfrost reports valid_contract false, Yaci Store invalid true.
        boolean valid = content.path("valid_contract").asBoolean(true) && !content.path("invalid").asBoolean(false);
        return Optional.of(new Transaction(hash, content.path("block_height").asLong(),
                content.path("slot").asLong(-1), List.copyOf(inputs), List.copyOf(outputs), valid));
    }

    @Override
    public List<Output> unspent(String address) {
        List<Output> outputs = new ArrayList<>();
        for (int page = 1; ; page++) {
            int current = page;
            Result<List<Utxo>> result = call(() -> backend.getUtxoService().getUtxos(address, 100, current));
            if (!result.isSuccessful()) {
                if (result.code() == 404) break;
                throw new IllegalStateException("the outputs at " + address + " could not be read from " + origin()
                        + ": " + sanitize(result.getResponse()));
            }
            List<Utxo> utxos = result.getValue();
            if (utxos == null || utxos.isEmpty()) break;
            for (Utxo utxo : utxos) {
                Map<String, BigInteger> amounts = new LinkedHashMap<>();
                for (Amount amount : utxo.getAmount()) amounts.merge(amount.getUnit(), amount.getQuantity(),
                        BigInteger::add);
                outputs.add(new Output(utxo.getTxHash(), utxo.getOutputIndex(), utxo.getAddress(), amounts,
                        utxo.getInlineDatum(), utxo.getReferenceScriptHash()));
            }
            if (utxos.size() < 100) break;
        }
        return List.copyOf(outputs);
    }

    @Override
    public String submit(byte[] signed) {
        Result<String> result = call(() -> backend.getTransactionService().submitTransaction(signed));
        if (!result.isSuccessful()) throw new SubmitRefused(sanitize(String.valueOf(result.getResponse())));
        String hash = result.getValue();
        return hash == null ? "" : hash.replace("\"", "").trim();
    }

    /** L1 refused a submission; the caller decides from L1 whether it already holds the transaction. */
    public static final class SubmitRefused extends RuntimeException {
        public SubmitRefused(String message) {
            super(message);
        }
    }

    /** The most history pages {@link #history} reads; a longer history is refused, never cut short. */
    static final int HISTORY_PAGES = 100;

    @Override
    public List<String> history(String address) {
        List<String> hashes = new ArrayList<>();
        for (int page = 1; ; page++) {
            if (page > HISTORY_PAGES) {
                throw new IllegalStateException("the history of " + address + " is longer than "
                        + HISTORY_PAGES * 100 + " transactions");
            }
            JsonNode rows = getJsonOrNull("addresses/" + address + "/transactions?count=100&page=" + page
                    + "&order=asc");
            if (rows == null) break;
            for (JsonNode row : rows) hashes.add(row.path("tx_hash").asText());
            if (rows.size() < 100) break;
        }
        return List.copyOf(hashes);
    }

    /** The endpoint's JSON, or null when it answers 404. */
    private JsonNode getJsonOrNull(String path) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) {
                throw new IllegalStateException(origin() + " /" + path.replaceAll("\\?.*", "") + " could not be read:"
                        + " HTTP " + response.statusCode());
            }
            return JSON.readTree(response.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("L1 " + origin() + " could not be reached: " + sanitize(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    private JsonNode getJson(String path) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(origin() + " /" + path.replaceAll("\\?.*", "") + " could not be read:"
                        + " HTTP " + response.statusCode());
            }
            return JSON.readTree(response.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("L1 " + origin() + " could not be reached: " + sanitize(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private interface Call<T> {
        Result<T> run() throws ApiException;
    }

    private <T> Result<T> call(Call<T> call) {
        try {
            return call.run();
        } catch (ApiException unreachable) {
            throw new IllegalStateException("L1 " + origin() + " could not be reached: "
                    + sanitize(unreachable.getMessage()));
        }
    }

    private <T> T value(Result<T> result, String what) {
        if (!result.isSuccessful() || result.getValue() == null) {
            throw new IllegalStateException(what + " could not be read from " + origin() + ": "
                    + sanitize(result.getResponse()));
        }
        return result.getValue();
    }

    /**
     * The endpoint's origin (scheme, host and port): what error messages name, since a provider URL can carry an
     * access token in its path or query.
     */
    public String origin() {
        URI uri = URI.create(baseUrl);
        return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
    }

    private String sanitize(String message) {
        if (message == null) return "";
        String trimmed = baseUrl.substring(0, baseUrl.length() - 1);
        return message.replace(baseUrl, origin() + "/").replace(trimmed, origin());
    }

    /** The network magic the endpoint reports ({@code /genesis}), checked before anything is read or signed. */
    public long networkMagic() {
        JsonNode genesis = getJson("genesis");
        if (!genesis.has("network_magic")) {
            throw new IllegalStateException("L1 " + origin() + " reports no network_magic in /genesis");
        }
        return genesis.path("network_magic").asLong();
    }
}
