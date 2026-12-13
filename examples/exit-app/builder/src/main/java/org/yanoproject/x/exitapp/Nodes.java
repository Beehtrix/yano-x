package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The app-chain nodes the hoster configured ({@code --node}, an {@code /api/v1/app-chain/} base each): committed
 * records through app queries and MPF proofs at a height, as the QA tool reads them ({@code GW_APP},
 * {@code GW_PROOFS}). Requests never name a node: a public builder fetches no browser-supplied URL. Each read asks the
 * nodes in order until one answers. Nothing a node answers is trusted for value: records only find candidates, and
 * every proof is checked against the root taken from L1.
 */
public interface Nodes {
    /** No node: proofs come from an uploaded snapshot only. */
    Nodes NONE = new Nodes() {
        @Override
        public boolean configured() {
            return false;
        }

        @Override
        public Optional<JsonNode> proof(long height, byte[] key) {
            return Optional.empty();
        }

        @Override
        public Optional<byte[]> query(String path, byte[] params) {
            return Optional.empty();
        }

        @Override
        public Optional<JsonNode> plugin(String path) {
            return Optional.empty();
        }
    };

    /** Whether this source answers at all: a configured node, or the published data. */
    boolean configured();

    /** Whether app-chain nodes ({@code --node}) answer through this source, as discovery reports them. */
    default boolean nodesConfigured() {
        return configured();
    }

    /** Whether the published data ({@code --published}) answers through this source. */
    default boolean published() {
        return false;
    }

    /**
     * A node's proof envelope of {@code key} at {@code height}, exactly as its chain-scoped
     * {@code chains/{chainId}/state/proof} answers (a node hosting several chains serves no unscoped route).
     */
    Optional<JsonNode> proof(long height, byte[] key);

    /**
     * The payload of the ledger's app query {@code path} of the configured chain (its component's scoped path on a
     * composite chain, ADR-066 D8); empty when no node answers.
     */
    Optional<byte[]> query(String path, byte[] params);

    /** A GET of the asset-payments plugin route {@code path} of the configured chain; empty when no node answers. */
    Optional<JsonNode> plugin(String path);

    /**
     * {@code primary} first, then {@code fallback}: each read asks the primary (published data) and, when it has no
     * answer or refuses, the fallback (the configured nodes). With no fallback, the primary's refusal is the answer,
     * so its plain reason reaches the user.
     */
    static Nodes firstOf(Nodes primary, Nodes fallback) {
        return new Nodes() {
            @Override
            public boolean configured() {
                return primary.configured() || fallback.configured();
            }

            @Override
            public boolean nodesConfigured() {
                return primary.nodesConfigured() || fallback.nodesConfigured();
            }

            @Override
            public boolean published() {
                return primary.published() || fallback.published();
            }

            @Override
            public Optional<JsonNode> proof(long height, byte[] key) {
                return ask(() -> primary.proof(height, key), () -> fallback.proof(height, key));
            }

            @Override
            public Optional<byte[]> query(String path, byte[] params) {
                return ask(() -> primary.query(path, params), () -> fallback.query(path, params));
            }

            @Override
            public Optional<JsonNode> plugin(String path) {
                return ask(() -> primary.plugin(path), () -> fallback.plugin(path));
            }

            private <T> Optional<T> ask(java.util.function.Supplier<Optional<T>> first,
                                        java.util.function.Supplier<Optional<T>> second) {
                try {
                    Optional<T> answer = first.get();
                    if (answer.isPresent() || !fallback.configured()) return answer;
                } catch (org.yanoproject.x.assets.cardano.support.settlement.UserExits.Refused refused) {
                    if (!fallback.configured()) throw refused;
                }
                return second.get();
            }
        };
    }

    /** {@link Nodes} over HTTP. */
    final class Http implements Nodes {
        private static final Logger LOG = LoggerFactory.getLogger(Http.class);
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final int MAX_BODY_CHARS = 4 * 1024 * 1024;
        private final List<String> bases;
        private final String chainId;
        private final ProofKeyLayout layout;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        public Http(List<String> bases, String chainId) {
            this(bases, chainId, ProofKeyLayout.standalone());
        }

        /** Nodes of a chain whose ledger is laid out as {@code layout}: its queries are the component's scoped paths. */
        public Http(List<String> bases, String chainId, ProofKeyLayout layout) {
            this.bases = bases.stream().map(base -> base.endsWith("/") ? base : base + "/").toList();
            this.chainId = chainId;
            this.layout = Objects.requireNonNull(layout, "layout");
        }

        @Override
        public boolean configured() {
            return !bases.isEmpty();
        }

        @Override
        public Optional<JsonNode> proof(long height, byte[] key) {
            for (String base : bases) {
                Optional<JsonNode> answer = get(URI.create(base + "chains/" + chainId + "/state/proof/"
                        + Codec.hex(key) + "?height=" + height));
                if (answer.isPresent()) return answer;
            }
            return Optional.empty();
        }

        @Override
        public Optional<byte[]> query(String path, byte[] params) {
            ObjectNode body = JSON.createObjectNode();
            body.put("paramsHex", Codec.hex(params));
            for (String base : bases) {
                try {
                    HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "chains/"
                                    + chainId + "/query/" + layout.queryPath(path))).timeout(Duration.ofSeconds(20))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200 || response.body().length() > MAX_BODY_CHARS) continue;
                    JsonNode node = JSON.readTree(response.body());
                    for (String field : List.of("payloadHex", "resultHex", "valueHex")) {
                        if (node.has(field)) return Optional.of(Codec.HEX.parseHex(node.get(field).asText()));
                    }
                } catch (Exception unavailable) {
                    LOG.debug("node {} did not answer query {}: {}", base, path, unavailable.toString());
                }
            }
            return Optional.empty();
        }

        @Override
        public Optional<JsonNode> plugin(String path) {
            for (String base : bases) {
                String plugin = base.replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/"
                        + chainId + "/payments/");
                if (plugin.equals(base)) continue;
                Optional<JsonNode> answer = get(URI.create(plugin + path));
                if (answer.isPresent()) return answer;
            }
            return Optional.empty();
        }

        private Optional<JsonNode> get(URI uri) {
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200 || response.body().length() > MAX_BODY_CHARS) return Optional.empty();
                return Optional.of(JSON.readTree(response.body()));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception unavailable) {
                LOG.debug("node read {} failed: {}", uri, unavailable.toString());
                return Optional.empty();
            }
        }
    }
}
