package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/** The HTTP layer: routes, status codes, CORS, the body limit, and refusals carried as 4xx with the plain reason. */
class ApiServerTest {
    final HttpClient http = HttpClient.newHttpClient();
    ExitAppFixtures.Dedicated world;
    TestChain.FakeL1 l1;
    ApiServer server;
    String base;

    @BeforeEach
    void start() throws Exception {
        world = new ExitAppFixtures.Dedicated(TOKEN);
        world.anchor(List.of(), 1_001);
        l1 = new TestChain.FakeL1(world);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(world),
                Deployment.EscapeScripts.NONE), l1);
        server = new ApiServer(planner, new TestChain.FakeNodes(world), "test", 2);
        base = "http://127.0.0.1:" + server.start("127.0.0.1", 0);
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        request = body == null ? request.method(method, HttpRequest.BodyPublishers.noBody())
                : request.method(method, HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode json(HttpResponse<String> response) throws Exception {
        return TestChain.JSON.readTree(response.body());
    }

    @Test
    void theManifestRouteServesTheManifestWithTheAllowListsAndTheTip() throws Exception {
        HttpResponse<String> response = send("GET", "/api/manifest", null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains("*");
        JsonNode manifest = json(response);
        assertThat(manifest.path("format").asText()).isEqualTo(ExitManifest.FORMAT);
        assertThat(manifest.path("networkId").asInt()).isZero();
        assertThat(manifest.path("chainId").asText()).isEqualTo("payments-1");
        assertThat(manifest.path("slotConfig").path("slotLengthMs").asLong()).isEqualTo(1_000);
        assertThat(manifest.path("builderVersion").asText()).isEqualTo("test");
        assertThat(manifest.path("l1").path("tipSlot").asLong()).isEqualTo(NOW_SLOT);
        assertThat(manifest.path("vaults")).singleElement().satisfies(v ->
                assertThat(v.path("kind").asText()).isEqualTo("DEDICATED"));
        assertThat(manifest.path("allowLists").path("scriptOutputAddresses")).hasSize(4);
        assertThat(manifest.path("trustLabel").asText()).isEqualTo("FEDERATED_COSIGNED_WITH_ESCAPE_HATCH");
        // ADR-059 D8g §9 (r28): a manifest without the mode says so; the builder states its own proof sources.
        assertThat(manifest.path("dataAvailabilityLabel").path("label").asText()).isEqualTo("UNSTATED");
        assertThat(manifest.path("dataAvailabilityLabel").path("checkpointIntervalBlocks").asLong())
                .isEqualTo(86_400);
        assertThat(manifest.path("proofSources").path("snapshot").asBoolean()).isTrue();
        assertThat(manifest.path("proofSources").path("published").asBoolean()).isFalse();
    }

    @Test
    void corsPreflightIsAnsweredWithoutABody() throws Exception {
        HttpResponse<String> response = send("OPTIONS", "/api/build", null);
        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.headers().firstValue("Access-Control-Allow-Methods")).contains("GET, POST, OPTIONS");
        assertThat(response.headers().firstValue("Access-Control-Allow-Headers")).contains("Content-Type");
    }

    @Test
    void routesAndMethodsAreChecked() throws Exception {
        assertThat(send("GET", "/api/nothing", null).statusCode()).isEqualTo(404);
        HttpResponse<String> wrong = send("GET", "/api/build", null);
        assertThat(wrong.statusCode()).isEqualTo(405);
        assertThat(json(wrong).path("error").path("code").asText()).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(send("POST", "/api/discover", "[1]").statusCode()).isEqualTo(400);
        assertThat(send("POST", "/api/discover", "{").statusCode()).isEqualTo(400);
        assertThat(send("GET", "/api/tx/xyz", null).statusCode()).isEqualTo(400);
        JsonNode tx = json(send("GET", "/api/tx/" + "00".repeat(32), null));
        assertThat(tx.path("confirmed").asBoolean()).isTrue();
        assertThat(tx.path("slot").asLong()).isEqualTo(NOW_SLOT);
    }

    @Test
    void aBodyOverTheLimitIsRefusedWith413() throws Exception {
        // The server refuses on the declared length without reading the body, and the connection then closes; a
        // client still writing the refused body can see that close (reset, broken pipe) before it reads the reply.
        // So the request declares a length over the limit and sends only its headers.
        try (Socket socket = new Socket("127.0.0.1", URI.create(base).getPort())) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /api/discover HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + (ApiServer.MAX_BODY_BYTES + 10) + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            String status = line(in);
            int length = -1;
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(header.substring("content-length:".length()).trim());
                }
            }
            assertThat(status).startsWith("HTTP/1.1 413 ");
            byte[] body = new byte[length];
            in.readFully(body);
            assertThat(TestChain.JSON.readTree(body).path("error").path("code").asText()).isEqualTo("TOO_LARGE");
        }
    }

    /** One CRLF-terminated line of an HTTP response head. */
    private static String line(DataInputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        for (int b = in.read(); b != '\n'; b = in.read()) {
            if (b < 0) {
                throw new java.io.EOFException("the connection closed inside the response head");
            }
            if (b != '\r') {
                line.append((char) b);
            }
        }
        return line.toString();
    }

    @Test
    void aRefusalIs422WithTheBuildersPlainReason() throws Exception {
        String wallet = "{\"utxos\":[\"" + TestChain.cip30(world.fee()) + "\"],\"changeAddress\":\""
                + Codec.hex(FEE_ADDRESS) + "\"}";
        String body = "{\"action\":{\"kind\":\"CONSOLIDATE\",\"vault\":{\"kind\":\"DEDICATED\",\"index\":0}},"
                + "\"wallet\":" + wallet + "}";
        HttpResponse<String> response = send("POST", "/api/build", body);
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(json(response).path("error").path("code").asText()).isEqualTo("REFUSED");
        assertThat(json(response).path("error").path("message").asText()).contains("exit mode");

        HttpResponse<String> malformed = send("POST", "/api/build", "{\"action\":{\"kind\":\"NOPE\"},\"wallet\":"
                + wallet + "}");
        assertThat(malformed.statusCode()).isEqualTo(400);
        HttpResponse<String> badUtxo = send("POST", "/api/build", body.replace(TestChain.cip30(world.fee()), "00"));
        assertThat(badUtxo.statusCode()).isEqualTo(400);
        assertThat(json(badUtxo).path("error").path("message").asText()).contains("wallet.utxos");
    }

    @Test
    void aBuildReturnsTheUnsignedTransactionAndWhatTheBrowserChecks() throws Exception {
        ClaimLeafV1 leaf = world.claim(5, 1);
        world.anchor(List.of(leaf), 1_002);
        JsonNode snapshot = TestChain.snapshot(world, 1_002, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes()), STATUS_KEY), Map.of(leaf.claimId().hex(), "vault:0"));
        String body = "{\"action\":{\"kind\":\"EXIT_CLAIM\",\"claimId\":\"" + leaf.claimId().hex() + "\"},"
                + "\"wallet\":{\"utxos\":[\"" + TestChain.cip30(world.fee()) + "\"],\"changeAddress\":\""
                + Codec.hex(FEE_ADDRESS) + "\"},\"snapshot\":" + snapshot + "}";

        HttpResponse<String> response = send("POST", "/api/build", body);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode built = json(response);
        assertThat(built.path("unsignedTxCborHex").asText()).matches("[0-9a-f]+");
        assertThat(built.path("txId").asText()).hasSize(64);
        assertThat(built.path("fee").asText()).matches("[1-9][0-9]*");
        assertThat(built.path("ttlSlot").asLong()).isGreaterThan(built.path("validFromSlot").asLong());
        assertThat(built.path("requiredSigners")).isEmpty();
        assertThat(built.path("expected").path("payTo").asText()).isEqualTo(Codec.hex(leaf.recipient()));
        assertThat(built.path("expected").path("value").path("assets").get(0).path("unit").asText())
                .isEqualTo(Codec.unit(TOKEN));
        assertThat(built.path("summary").path("kind").asText()).isEqualTo("EXIT_CLAIM");
        assertThat(built.path("inputTxs").isArray()).isTrue();
        assertThat(built.path("inputTxs")).isNotEmpty().allSatisfy(source -> assertThat(source.asText())
                .matches("([0-9a-f]{2})+"));
        List<String> sources = new java.util.ArrayList<>();
        built.path("inputTxs").forEach(source -> sources.add(source.asText()));
        assertThat(sources).doesNotHaveDuplicates().isSorted()
                .doesNotContain(Codec.hex(TestChain.sourceCbor(world.fee().outpoint().txId())));

        JsonNode discovered = json(send("POST", "/api/discover", "{\"addresses\":[\""
                + Codec.hex(leaf.recipient()) + "\"],\"snapshot\":" + snapshot + "}"));
        assertThat(discovered.path("exits")).anySatisfy(exit -> {
            assertThat(exit.path("kind").asText()).isEqualTo("EXIT_CLAIM");
            assertThat(exit.path("state").asText()).isEqualTo("READY");
        });
    }

    @Test
    void aBuildGoesOutWithoutSourcesWhenTheL1ApiDoesNotServeThem() throws Exception {
        ClaimLeafV1 leaf = world.claim(5, 1);
        world.anchor(List.of(leaf), 1_002);
        JsonNode snapshot = TestChain.snapshot(world, 1_002, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes()), STATUS_KEY), Map.of(leaf.claimId().hex(), "vault:0"));
        l1.servesCbor = false;

        HttpResponse<String> response = send("POST", "/api/build", "{\"action\":{\"kind\":\"EXIT_CLAIM\","
                + "\"claimId\":\"" + leaf.claimId().hex() + "\"},\"wallet\":{\"utxos\":[\""
                + TestChain.cip30(world.fee()) + "\"],\"changeAddress\":\"" + Codec.hex(FEE_ADDRESS) + "\"},"
                + "\"snapshot\":" + snapshot + "}");

        // The page warns that it could not verify the input the wallet did not report; the user decides.
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(json(response).path("unsignedTxCborHex").asText()).isNotEmpty();
        assertThat(json(response).path("inputTxs")).isEmpty();
    }

    @Test
    void submissionGoesToL1AndAnUnreachableL1Is502() throws Exception {
        HttpResponse<String> submitted = send("POST", "/api/submit", "{\"signedTxCborHex\":\"84a0a0f5f6\"}");
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(json(submitted).path("txId").asText()).hasSize(64);
        assertThat(l1.submitted).hasSize(1);

        l1.down = true;
        HttpResponse<String> status = send("GET", "/api/status", null);
        assertThat(status.statusCode()).isEqualTo(502);
        assertThat(json(status).path("error").path("code").asText()).isEqualTo("L1_UNAVAILABLE");
        assertThat(new String(status.body().getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
                .contains("unreachable");
    }

    @Test
    void discoveryTakesUpToSixteenEnteredClaimIds() throws Exception {
        String address = Codec.hex(FEE_ADDRESS);
        HttpResponse<String> malformed = send("POST", "/api/discover", "{\"addresses\":[\"" + address
                + "\"],\"claimIds\":[\"xyz\"]}");
        assertThat(malformed.statusCode()).isEqualTo(400);
        String seventeen = String.join(",", java.util.Collections.nCopies(17, "\"" + "00".repeat(32) + "\""));
        assertThat(send("POST", "/api/discover", "{\"addresses\":[\"" + address + "\"],\"claimIds\":["
                + seventeen + "]}").statusCode()).isEqualTo(400);

        HttpResponse<String> entered = send("POST", "/api/discover", "{\"addresses\":[\"" + address
                + "\"],\"claimIds\":[\"" + "0c".repeat(32) + "\"]}");
        assertThat(entered.statusCode()).as(entered.body()).isEqualTo(200);
        assertThat(json(entered).path("exits")).anySatisfy(exit -> {
            assertThat(exit.path("id").asText()).isEqualTo("EXIT_CLAIM:" + "0c".repeat(32));
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
        });
    }

    @Test
    void statusIsComputedOnceForEveryConcurrentPollAndCachedForTenSeconds() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(NOW_MS + 30_000);
        TestChain.FakeL1 counted = new TestChain.FakeL1(world);
        ExitPlanner planner = new ExitPlanner(TestChain.deployment(TestChain.dedicatedManifest(world),
                Deployment.EscapeScripts.NONE), counted, clock::get, ExitPlanner.Settings.DEFAULT);
        ApiServer cached = new ApiServer(planner, new TestChain.FakeNodes(world), "test", 2);
        int one = counted.listings.get();
        cached.handle("GET", "/api/status", new byte[0]);
        int perStatus = counted.listings.get() - one;
        assertThat(perStatus).isPositive();

        cached.handle("GET", "/api/status", new byte[0]);
        clock.addAndGet(ApiServer.STATUS_TTL_MS - 1);
        assertThat(cached.handle("GET", "/api/status", new byte[0]).status()).isEqualTo(200);
        assertThat(counted.listings.get() - one).as("served from the cache").isEqualTo(perStatus);

        clock.addAndGet(2);
        int before = counted.listings.get();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<ApiServer.Response>> polls = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                polls.add(pool.submit(() -> cached.handle("GET", "/api/status", new byte[0])));
            }
            for (var poll : polls) assertThat(poll.get().status()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(counted.listings.get() - before).as("one computation for every concurrent poll")
                .isEqualTo(perStatus);
    }

    @Test
    void aSlowRefreshServesTheLastStatusToOtherPollsAndIsStampedWhenItCompletes() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(NOW_MS + 30_000);
        TestChain.FakeL1 slow = new TestChain.FakeL1(world);
        ExitPlanner planner = new ExitPlanner(TestChain.deployment(TestChain.dedicatedManifest(world),
                Deployment.EscapeScripts.NONE), slow, clock::get, ExitPlanner.Settings.DEFAULT);
        ApiServer cached = new ApiServer(planner, new TestChain.FakeNodes(world), "test", 2);
        ApiServer.Response first = cached.handle("GET", "/api/status", new byte[0]);
        assertThat(first.status()).isEqualTo(200);

        clock.addAndGet(ApiServer.STATUS_TTL_MS);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        slow.beforeListing = () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var refresh = pool.submit(() -> cached.handle("GET", "/api/status", new byte[0]));
            assertThat(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).as("the refresh started").isTrue();
            List<java.util.concurrent.Future<ApiServer.Response>> polls = new java.util.ArrayList<>();
            for (int i = 0; i < 3; i++) polls.add(pool.submit(() -> cached.handle("GET", "/api/status", new byte[0])));
            for (var poll : polls) {
                ApiServer.Response answer = poll.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(answer.status()).isEqualTo(200);
                assertThat(answer.body()).as("the last completed status").isSameAs(first.body());
            }
            assertThat(refresh.isDone()).as("the refresh is still running").isFalse();

            clock.addAndGet(5_000);
            release.countDown();
            assertThat(refresh.get(10, java.util.concurrent.TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            slow.beforeListing = null;
            pool.shutdownNow();
        }

        int before = slow.listings.get();
        clock.addAndGet(ApiServer.STATUS_TTL_MS - 1);
        assertThat(cached.handle("GET", "/api/status", new byte[0]).status()).isEqualTo(200);
        assertThat(slow.listings.get()).as("cached from the refresh's completion, not its start").isEqualTo(before);
    }
}
