package org.yanoproject.x.client;

import org.yanoproject.x.stdlib.contracts.BalancesContract;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class StdlibAppChainClientTest {
    private static final String MESSAGE_ID = "ab".repeat(32);
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void typedFacadeSubmitsCanonicalStockContractBytes() throws Exception {
        AtomicReference<String> request = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/v1/app-chain/chains/c1/messages", exchange -> {
            request.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            respond(exchange, 202, """
                    {"messageId":"%s","chainId":"c1","topic":"%s"}
                    """.formatted(MESSAGE_ID, BalancesContract.DEFAULT_TOPIC));
        });
        server.start();
        AppChainClient raw = AppChainClient.builder(
                        "http://localhost:" + server.getAddress().getPort() + "/api/v1")
                .chainId("c1").build();

        AppChainClient.SubmitResult result =
                new StdlibAppChainClient(raw).transfer("acct-2", BigInteger.TEN);

        var body = json.readTree(request.get());
        assertThat(body.path("topic").asText()).isEqualTo(BalancesContract.DEFAULT_TOPIC);
        assertThat(BalancesContract.decodeCommand(
                Hex.decode(body.path("bodyHex").asText())).amount()).isEqualTo(BigInteger.TEN);
        assertThat(result.messageId()).isEqualTo(MESSAGE_ID);
    }

    @Test
    void authenticatedMapFacadeUsesFrozenCommandAndRootBoundQueryDtos() throws Exception {
        AtomicReference<String> submitRequest = new AtomicReference<>();
        AtomicReference<String> queryRequest = new AtomicReference<>();
        byte[] root = Hex.decode("44".repeat(32));
        byte[] key = "sku-1".getBytes(StandardCharsets.US_ASCII);
        AuthenticatedMapContract.Entry entry = AuthenticatedMapContract.Entry.active(
                1, Hex.decode("11".repeat(32)),
                "value".getBytes(StandardCharsets.US_ASCII), 3, 3);
        byte[] payload = AuthenticatedMapContract.encodePointResult(
                new AuthenticatedMapContract.PointResult(
                        3, root, "products", key,
                        AuthenticatedMapContract.PRESENCE_ACTIVE, entry));

        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/v1/app-chain/chains/c1/messages", exchange -> {
            submitRequest.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            respond(exchange, 202, """
                    {"messageId":"%s","chainId":"c1","topic":"%s"}
                    """.formatted(MESSAGE_ID, AuthenticatedMapContract.DEFAULT_TOPIC));
        });
        server.createContext(
                "/api/v1/app-chain/chains/c1/query/authenticated-map/entry-v1",
                exchange -> {
                    queryRequest.set(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8));
                    respond(exchange, 200, """
                            {"chainId":"c1","stateMachineId":"authenticated-map",
                             "committedHeight":3,"stateRoot":"%s","payloadHex":"%s"}
                            """.formatted(Hex.encode(root), Hex.encode(payload)));
                });
        server.start();
        StdlibAppChainClient client = new StdlibAppChainClient(AppChainClient.builder(
                        "http://localhost:" + server.getAddress().getPort() + "/api/v1")
                .chainId("c1").build());

        client.authenticatedMapMutate(AuthenticatedMapContract.Mutation.put(
                "products", key, "value".getBytes(StandardCharsets.US_ASCII)));
        AuthenticatedMapContract.PointResult result =
                client.authenticatedMapEntry("products", key);

        var submitted = json.readTree(submitRequest.get());
        AuthenticatedMapContract.Command decodedCommand =
                AuthenticatedMapContract.decodeCommand(
                        Hex.decode(submitted.path("bodyHex").asText()));
        assertThat(submitted.path("topic").asText())
                .isEqualTo(AuthenticatedMapContract.DEFAULT_TOPIC);
        assertThat(decodedCommand.mutations()).hasSize(1);
        assertThat(result.entry().value()).isEqualTo("value".getBytes(StandardCharsets.US_ASCII));

        var queried = json.readTree(queryRequest.get());
        AuthenticatedMapContract.PointQuery decodedQuery =
                AuthenticatedMapContract.decodePointQuery(
                        Hex.decode(queried.path("paramsHex").asText()));
        assertThat(decodedQuery.collectionId()).isEqualTo("products");
        assertThat(decodedQuery.applicationKey()).isEqualTo(key);
    }

    @Test
    void authenticatedMapPreflightFailureNeverReachesHttpSubmission() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/v1/app-chain/chains/c1/messages", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 500, "{}");
        });
        server.start();
        StdlibAppChainClient client = new StdlibAppChainClient(AppChainClient.builder(
                        "http://localhost:" + server.getAddress().getPort() + "/api/v1")
                .chainId("c1").build());
        AuthenticatedMapContract.Genesis genesis = new AuthenticatedMapContract.Genesis(
                "c1", AuthenticatedMapContract.PROFILE_MPF_BLAKE2B256_V1,
                new byte[32], new byte[32], new byte[32], new byte[32],
                16, 1024,
                List.of(new AuthenticatedMapContract.CollectionDescriptor(
                        "records", AuthenticatedMapContract.AUTH_OPEN, false,
                        1, 1)),
                List.of());
        AuthenticatedMapPreflight preflight = AuthenticatedMapPreflight.fromGenesis(genesis);

        assertThatThrownBy(() -> client.authenticatedMapMutate(
                AuthenticatedMapContract.Mutation.put(
                        "records", new byte[]{1}, new byte[]{1, 2}), preflight))
                .isInstanceOf(AuthenticatedMapPreflight.PreflightException.class);
        assertThat(requests).hasValue(0);
    }

    @Test
    void authenticatedMapDirectConsumptionIsAnOutcomeProvedUnderItsRoot() throws Exception {
        byte[] digest = Hex.decode("24".repeat(32));
        byte[] otherDigest = Hex.decode("26".repeat(32));
        byte[] payload = new AuthenticatedMapAuthorizationContract.DirectConsumptionV1(
                "actor-b", Hex.decode("21".repeat(32)), Hex.decode("22".repeat(32)), 3,
                Hex.decode("23".repeat(32)), List.of(0), "issuer-write", 1, 1,
                "operator-b", 1, "issuer", "actor-b-v1",
                digest, Hex.decode("25".repeat(32))).encode();
        var record = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1(3, 0,
                AuthenticatedMapContract.STATE_MACHINE_ID,
                AuthenticatedMapContract.directConsumptionOutcomeKey(digest), payload);
        byte[] entryKey = org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .blockKey(3);
        byte[] entry = new org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .BlockRecord(new byte[32], 0, org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys
                .outcomesRoot(List.of(record.hash())), 1, 1_000, new byte[32]).canonicalBytes();
        var tree = new com.bloxbean.cardano.vds.jmt.JellyfishMerkleTree(
                new com.bloxbean.cardano.vds.jmt.store.InMemoryJmtStore(),
                com.bloxbean.cardano.vds.jmt.JmtProfile.classicBlake2b256V1());
        byte[] root = tree.put(3, java.util.Map.of(entryKey, entry)).rootHash();
        String body = """
                {"version":1,"chainId":"c1","source":"authenticated-map","height":3,"ordinal":0,
                 "recordCborHex":"%s","count":1,"merklePath":[],"blockEntryCborHex":"%s","stateHeight":3,
                 "stateRootHex":"%s","stateProofWireHex":"%s","stateCommitmentProfile":"%s"}
                """.formatted(Hex.encode(record.encode()), Hex.encode(entry), Hex.encode(root),
                Hex.encode(tree.getProofWire(entryKey, 3).orElseThrow()), ProofVerifier.JMT_BLAKE2B256_V1);
        String prefix = "/api/v1/app-chain/chains/c1/outcomes/authenticated-map/";
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(prefix, exchange -> {
            String key = exchange.getRequestURI().getPath().substring(prefix.length()).replace("/proof", "");
            // The node answers every lookup with the same record: only the matching key may verify.
            if (key.equals(Hex.encode(AuthenticatedMapContract.directConsumptionOutcomeKey(digest)))
                    || key.equals(Hex.encode(AuthenticatedMapContract.directConsumptionOutcomeKey(otherDigest)))) {
                respond(exchange, 200, body);
            } else {
                respond(exchange, 404, "{\"code\":\"NOT_INDEXED\"}");
            }
        });
        server.start();
        StdlibAppChainClient client = new StdlibAppChainClient(AppChainClient.builder(
                        "http://localhost:" + server.getAddress().getPort() + "/api/v1")
                .chainId("c1").build());

        var consumption = client.authenticatedMapDirectConsumption(digest).orElseThrow();
        assertThat(consumption.value().actorId()).isEqualTo("actor-b");
        assertThat(consumption.proof().stateRoot()).isEqualTo(root);
        assertThatThrownBy(() -> client.authenticatedMapDirectConsumption(otherDigest))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Outcome proof check failed");
        assertThat(client.authenticatedMapDirectConsumption(Hex.decode("27".repeat(32)))).isEmpty();
    }

    /**
     * A record proved under the requested key must also name the requested statement digest and be applied at the
     * record's height; the served chain and an explicit root height must be the ones asked for.
     */
    @Test
    void authenticatedMapOutcomeMustBindTheRequestedIdHeightChainAndRoot() throws Exception {
        byte[] digest = Hex.decode("24".repeat(32));
        byte[] otherNamed = Hex.decode("28".repeat(32));
        byte[] otherHeight = Hex.decode("29".repeat(32));
        java.util.Map<String, String> bodies = new java.util.HashMap<>();
        bodies.put(Hex.encode(AuthenticatedMapContract.directConsumptionOutcomeKey(digest)),
                consumptionOutcomeBody("c1", digest, digest, 3));
        // The body names another statement than the key it is proved under.
        bodies.put(Hex.encode(AuthenticatedMapContract.directConsumptionOutcomeKey(otherNamed)),
                consumptionOutcomeBody("c1", otherNamed, digest, 3));
        // The body says it was applied at another height than its record.
        bodies.put(Hex.encode(AuthenticatedMapContract.directConsumptionOutcomeKey(otherHeight)),
                consumptionOutcomeBody("c1", otherHeight, otherHeight, 4));
        String prefix = "/api/v1/app-chain/chains/c1/outcomes/authenticated-map/";
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(prefix, exchange -> {
            String key = exchange.getRequestURI().getPath().substring(prefix.length()).replace("/proof", "");
            String body = bodies.get(key);
            if (body != null) respond(exchange, 200, body);
            else respond(exchange, 404, "{\"code\":\"NOT_INDEXED\"}");
        });
        server.start();
        String base = "http://localhost:" + server.getAddress().getPort() + "/api/v1";
        StdlibAppChainClient client = new StdlibAppChainClient(AppChainClient.builder(base).chainId("c1").build());

        assertThat(client.authenticatedMapDirectConsumption(digest)).isPresent();
        assertThatThrownBy(() -> client.authenticatedMapDirectConsumption(otherNamed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match the requested id or its height");
        assertThatThrownBy(() -> client.authenticatedMapDirectConsumption(otherHeight))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match the requested id or its height");

        byte[] key = AuthenticatedMapContract.directConsumptionOutcomeKey(digest);
        AppChainClient raw = AppChainClient.builder(base).chainId("c1").build();
        assertThat(raw.outcomeProof(AuthenticatedMapContract.STATE_MACHINE_ID, key, 3L)).isPresent();
        assertThatThrownBy(() -> raw.outcomeProof(AuthenticatedMapContract.STATE_MACHINE_ID, key, 5L))
                .isInstanceOf(AppChainClient.AppChainClientException.class)
                .hasMessageContaining("another root height");
        bodies.put(Hex.encode(key), consumptionOutcomeBody("c2", digest, digest, 3));
        assertThatThrownBy(() -> raw.outcomeProof(AuthenticatedMapContract.STATE_MACHINE_ID, key, null))
                .isInstanceOf(AppChainClient.AppChainClientException.class)
                .hasMessageContaining("another chain");
    }

    /** A served direct-consumption outcome proof: record under {@code lookupDigest}, body naming {@code named}. */
    private static String consumptionOutcomeBody(String chainId, byte[] lookupDigest, byte[] named,
                                                 long appliedHeight) {
        byte[] payload = new AuthenticatedMapAuthorizationContract.DirectConsumptionV1(
                "actor-b", Hex.decode("21".repeat(32)), Hex.decode("22".repeat(32)), appliedHeight,
                Hex.decode("23".repeat(32)), List.of(0), "issuer-write", 1, 1,
                "operator-b", 1, "issuer", "actor-b-v1",
                named, Hex.decode("25".repeat(32))).encode();
        var record = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1(3, 0,
                AuthenticatedMapContract.STATE_MACHINE_ID,
                AuthenticatedMapContract.directConsumptionOutcomeKey(lookupDigest), payload);
        byte[] entryKey = org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .blockKey(3);
        byte[] entry = new org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex
                .BlockRecord(new byte[32], 0, org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys
                .outcomesRoot(List.of(record.hash())), 1, 1_000, new byte[32]).canonicalBytes();
        var tree = new com.bloxbean.cardano.vds.jmt.JellyfishMerkleTree(
                new com.bloxbean.cardano.vds.jmt.store.InMemoryJmtStore(),
                com.bloxbean.cardano.vds.jmt.JmtProfile.classicBlake2b256V1());
        byte[] root = tree.put(3, java.util.Map.of(entryKey, entry)).rootHash();
        return """
                {"version":1,"chainId":"%s","source":"authenticated-map","height":3,"ordinal":0,
                 "recordCborHex":"%s","count":1,"merklePath":[],"blockEntryCborHex":"%s","stateHeight":3,
                 "stateRootHex":"%s","stateProofWireHex":"%s","stateCommitmentProfile":"%s"}
                """.formatted(chainId, Hex.encode(record.encode()), Hex.encode(entry), Hex.encode(root),
                Hex.encode(tree.getProofWire(entryKey, 3).orElseThrow()), ProofVerifier.JMT_BLAKE2B256_V1);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
