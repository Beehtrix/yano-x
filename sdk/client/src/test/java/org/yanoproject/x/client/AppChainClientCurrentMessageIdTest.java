package org.yanoproject.x.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 008.1.1 I1.2b: {@code GET messages/{id}} resolves an accepted id to the id its message is carried under. */
@Timeout(30)
class AppChainClientCurrentMessageIdTest {
    private static final String ASKED = "aa".repeat(32);
    private static final String COPY = "bb".repeat(32);

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void resolvesFinalizedPendingResequencedAndUnknownIds() throws IOException {
        Map<String, Object[]> answers = Map.of(
                "11".repeat(32), new Object[] {200, "{\"messageId\":\"" + "11".repeat(32) + "\"}"},
                ASKED, new Object[] {200, "{\"messageId\":\"" + COPY + "\",\"resequencedFrom\":\"" + ASKED + "\"}"},
                "22".repeat(32), new Object[] {404, "{\"status\":\"RESEQUENCED\",\"currentMessageId\":\"" + COPY
                        + "\"}"},
                "33".repeat(32), new Object[] {404, "{\"error\":\"No finalized message\"}"},
                "55".repeat(32), new Object[] {410, "{\"status\":\"DROPPED_STALE\",\"currentMessageId\":\""
                        + "55".repeat(32) + "\"}"},
                "66".repeat(32), new Object[] {410, "{\"code\":\"PRUNED\",\"currentMessageId\":\"" + COPY
                        + "\",\"height\":3}"},
                "77".repeat(32), new Object[] {410, "{\"code\":\"PRUNED\",\"historyRetainedFrom\":9}"},
                "44".repeat(32), new Object[] {500, "{}"});
        start(answers);
        AppChainClient client = AppChainClient.builder(baseUrl()).chainId("c1").build();

        assertThat(client.currentMessageId(id("11"))).contains("11".repeat(32));
        assertThat(client.currentMessageId(id("aa"))).as("finalized under its copy").contains(COPY);
        assertThat(client.currentMessageId(id("22"))).as("re-sequenced, copy not final yet").contains(COPY);
        assertThat(client.currentMessageId(id("33"))).isEmpty();
        assertThatThrownBy(() -> client.currentMessageId(id("55")))
                .isInstanceOf(AppChainClient.AppChainClientException.class)
                .hasMessageContaining("dropped as stale; resubmit");
        assertThat(client.currentMessageId(id("66"))).as("finalized, body pruned here").contains(COPY);
        assertThat(client.currentMessageId(id("77"))).as("message ids of its range pruned").isEmpty();
        assertThatThrownBy(() -> client.currentMessageId(id("44")))
                .isInstanceOf(AppChainClient.AppChainClientException.class);
    }

    private static byte[] id(String fill) {
        return HexFormat.of().parseHex(fill.repeat(32));
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/api/v1";
    }

    private void start(Map<String, Object[]> answers) throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/v1/app-chain/chains/c1/messages/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            Object[] answer = answers.getOrDefault(path.substring(path.lastIndexOf('/') + 1),
                    new Object[] {404, "{}"});
            byte[] bytes = ((String) answer[1]).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders((Integer) answer[0], bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
