package org.yanoproject.x.exitapp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;

import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.TOKEN;

/** The web UI served next to the API from one origin: its files, its headers, and nothing outside its root. */
class WebUiTest {
    static final String ROOT = "exit-web-test/";
    final HttpClient http = HttpClient.newHttpClient();
    ApiServer server;
    String base;

    ApiServer serving(Optional<Path> config) {
        ExitAppFixtures.Dedicated world = new ExitAppFixtures.Dedicated(TOKEN);
        world.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(world),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(world));
        return new ApiServer(planner, new TestChain.FakeNodes(world), "test", 2,
                Optional.of(new WebUi(WebUiTest.class.getClassLoader(), ROOT, config)));
    }

    @BeforeEach
    void start() throws Exception {
        server = serving(Optional.empty());
        base = "http://127.0.0.1:" + server.start("127.0.0.1", 0);
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theIndexPageAndItsAssetsAreServedWithTheirTypesAndCaching() throws Exception {
        HttpResponse<String> index = get("/");
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.body()).contains("<title>exit</title>");
        assertThat(index.headers().firstValue("Content-Type")).contains("text/html; charset=utf-8");
        assertThat(index.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(index.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(index.headers().firstValue("Content-Security-Policy")).contains("frame-ancestors 'none'");
        assertThat(index.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(index.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();

        HttpResponse<String> script = get("/assets/app-1a2b.js");
        assertThat(script.statusCode()).isEqualTo(200);
        assertThat(script.headers().firstValue("Content-Type")).contains("text/javascript; charset=utf-8");
        assertThat(script.headers().firstValue("Cache-Control")).contains("public, max-age=31536000, immutable");

        assertThat(get("/exit-app.json").body()).contains("\"builderUrl\": \"\"");
    }

    @Test
    void theApiIsUnchangedBesideTheUi() throws Exception {
        HttpResponse<String> manifest = get("/api/manifest");
        assertThat(manifest.statusCode()).isEqualTo(200);
        assertThat(manifest.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(manifest.headers().firstValue("Access-Control-Allow-Origin")).contains("*");
        assertThat(get("/api/nothing").statusCode()).isEqualTo(404);
        assertThat(get("/api").statusCode()).isEqualTo(404);
    }

    @Test
    void nothingOutsideTheRootNorAnUnknownTypeIsServed() throws Exception {
        for (String path : List.of("/missing.html", "/assets", "/assets/", "/WebUiTest.class",
                "/org/yanoproject/x/exitapp/WebUi.class", "/.hidden.js", "/assets/.x.js")) {
            assertThat(get(path).statusCode()).as(path).isEqualTo(404);
        }
        // A raw request line keeps the dot segments the HTTP client would normalise away; the UI refuses them.
        for (String path : List.of("/../exit-web-test/index.html", "/assets/../index.html", "/%2e%2e/index.html")) {
            assertThat(raw(path)).as(path).startsWith("HTTP/1.1 404");
        }
        // Since JDK 25.0.5 the JDK server itself refuses this request target with 400; before, the UI answered 404.
        assertThat(raw("//index.html")).matches("(?s)HTTP/1\\.1 40[04] .*");
        assertThat(http.send(HttpRequest.newBuilder(URI.create(base + "/")).POST(HttpRequest.BodyPublishers
                .noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(405);
    }

    @Test
    void aHostersConfigReplacesTheBundledOne(@TempDir Path dir) throws Exception {
        Path config = Files.writeString(dir.resolve("exit-app.json"), "{\"builderUrl\": \"\", \"manifestPin\": \""
                + "ab".repeat(32) + "\"}");
        server.stop();
        server = serving(Optional.of(config));
        base = "http://127.0.0.1:" + server.start("127.0.0.1", 0);
        assertThat(get("/exit-app.json").body()).contains("\"manifestPin\"");
        assertThat(get("/").statusCode()).isEqualTo(200);
    }

    @Test
    void withoutAUiOnlyTheApiAnswers() throws Exception {
        server.stop();
        ExitAppFixtures.Dedicated world = new ExitAppFixtures.Dedicated(TOKEN);
        world.anchor(List.of(), 1_001);
        server = new ApiServer(TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(world),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(world)), new TestChain.FakeNodes(world), "test", 2);
        base = "http://127.0.0.1:" + server.start("127.0.0.1", 0);
        HttpResponse<String> root = get("/");
        assertThat(root.statusCode()).isEqualTo(404);
        assertThat(root.body()).contains("NOT_FOUND");
    }

    private String raw(String path) throws Exception {
        URI uri = URI.create(base);
        try (Socket socket = new Socket(uri.getHost(), uri.getPort())) {
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
