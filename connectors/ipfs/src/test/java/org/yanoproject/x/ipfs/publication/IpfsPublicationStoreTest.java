package org.yanoproject.x.ipfs.publication;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import org.yanoproject.x.framework.publication.UnixFsCid;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 design A.3: the {@code ipfs} publication store against a fake Kubo. */
class IpfsPublicationStoreTest {
    private static final String KEY = "v1/" + "ab".repeat(32) + "/cs/" + "00".repeat(32) + "-" + "11".repeat(32)
            + ".ysnap";

    @TempDir
    Path dir;

    @Test
    void addUsesTheFixedFlagsPinsAndReportsKubosCid() throws Exception {
        byte[] bytes = "change set bytes".getBytes(StandardCharsets.UTF_8);
        String inHouse = UnixFsCid.toText(UnixFsCid.of(bytes));
        List<String> calls = new CopyOnWriteArrayList<>();
        HttpServer kubo = server(calls, inHouse, bytes);
        try (StatePublicationStore store = store(kubo)) {
            Path file = dir.resolve("cs");
            Files.write(file, bytes);
            StatePublicationStore.PutResult result = store.put(KEY, file, new byte[32], bytes.length,
                    UnixFsCid.of(bytes));
            assertThat(result.reportedCid()).contains(inHouse);
            assertThat(calls).anyMatch(call -> call.startsWith("POST /api/v0/add?cid-version=1&raw-leaves=true"
                    + "&chunker=size-1048576&hash=sha2-256&pin=true"));
            assertThat(calls).anyMatch(call -> call.contains("multipart") && call.contains("change set bytes"));
            assertThat(calls).contains("POST /api/v0/pin/add?recursive=true&arg=" + inHouse);

            try (InputStream in = store.open(KEY, Optional.of(UnixFsCid.of(bytes)), 100).orElseThrow()) {
                assertThat(in.readAllBytes()).isEqualTo(bytes);
            }
            assertThat(store.open(KEY, Optional.empty(), 100)).isEmpty();
            assertThat(store.pin(UnixFsCid.of(bytes))).contains(inHouse);
        } finally {
            kubo.stop(0);
        }
    }

    @Test
    void theCidTextMatchesTheLibrary() {
        for (int size : new int[] {0, 1, 1024 * 1024 + 1}) {
            byte[] cid = UnixFsCid.of(new byte[size]);
            assertThat(IpfsPublicationStore.text(cid)).isEqualTo(UnixFsCid.toText(cid));
        }
    }

    @Test
    void settingsAreRefusedWithTheExactPropertyName() {
        IpfsPublicationStoreFactory factory = new IpfsPublicationStoreFactory();
        assertThat(factory.type()).isEqualTo("ipfs");
        assertThatThrownBy(() -> factory.create(new StoreTarget("c", "ipfs", "k", "ipfs/k", false, Map.of())))
                .hasMessageContaining("yano.app-chain.state-publication-stores.ipfs.targets.k.api-url");
        assertThatThrownBy(() -> factory.create(new StoreTarget("c", "ipfs", "k", "ipfs/k", false,
                Map.of("api-url", "http://kubo.example.com:5001"))))
                .hasMessageContaining("allow-insecure-http=true");
    }

    /** G10: a bearer token is never sent over plain HTTP, loopback and allow-insecure-http included. */
    @Test
    void aBearerTokenRequiresHttps() throws Exception {
        Path token = dir.resolve("token");
        Files.writeString(token, "secret-token-value");
        IpfsPublicationStoreFactory factory = new IpfsPublicationStoreFactory();
        for (String api : List.of("http://127.0.0.1:5001", "http://kubo.example.com:5001")) {
            assertThatThrownBy(() -> factory.create(new StoreTarget("c", "ipfs", "k", "ipfs/k", false, Map.of(
                    "api-url", api, "bearer-token-file", token.toString(), "allow-insecure-http", "true"))))
                    .hasMessageContaining("api-url must use https").hasMessageNotContaining("secret-token-value");
        }
        factory.create(new StoreTarget("c", "ipfs", "k", "ipfs/k", false, Map.of("api-url",
                "https://kubo.example.com", "bearer-token-file", token.toString()))).close();
    }

    private StatePublicationStore store(HttpServer kubo) {
        String origin = "http://127.0.0.1:" + kubo.getAddress().getPort();
        return new IpfsPublicationStoreFactory().create(new StoreTarget("c", "ipfs", "k", "ipfs/k", false,
                Map.of("api-url", origin, "gateway-url", origin)));
    }

    private static HttpServer server(List<String> calls, String cid, byte[] bytes) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String type = String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type"));
                calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                        + (type.startsWith("multipart") ? " multipart " + body : ""));
                String path = exchange.getRequestURI().getPath();
                byte[] answer;
                if (path.equals("/api/v0/add")) {
                    answer = ("{\"Name\":\"object\",\"Hash\":\"" + cid + "\",\"Size\":\"16\"}\n")
                            .getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/api/v0/pin/add")) {
                    answer = ("{\"Pins\":[\"" + cid + "\"]}").getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/ipfs/" + cid)) {
                    answer = bytes;
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
            }
        });
        server.start();
        return server;
    }
}
