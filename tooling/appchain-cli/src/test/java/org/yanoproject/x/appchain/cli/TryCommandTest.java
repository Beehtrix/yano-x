package org.yanoproject.x.appchain.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code try} takes the same chains as {@code new}; a chain it cannot create leaves no rehearsal behind. */
class TryCommandTest {
    @TempDir
    Path temporary;

    @Test
    void aChainTryCannotCreateLeavesNoRehearsal() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        Path rehearsal = temporary.resolve("rehearsal");

        var unknown = fixture.run("try", "--chain", "orders=no-such-recipe", "--dir", rehearsal.toString());
        assertThat(unknown.exit()).isEqualTo(CliException.FAILURE);
        assertThat(unknown.err()).contains("Unknown recipe 'no-such-recipe'", "audit-log");
        assertThat(rehearsal).doesNotExist();

        var unanswered = fixture.run("try", "--chain", "ledger=eutxo-ledger", "--dir", rehearsal.toString());
        assertThat(unanswered.exit()).isEqualTo(CliException.FAILURE);
        assertThat(unanswered.err()).contains("--answer ledger.");
        assertThat(rehearsal).doesNotExist();
    }

    @Test
    void newNamesTheRecipesForAnUnknownOneAndSendsCompositionToBindings() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        var unknown = fixture.run("new", "app", "--network", "devnet", "--operators", "alice", "--chain",
                "orders=nope", "--output", fixture.coordinator.toString(), "--yes");
        assertThat(unknown.exit()).isEqualTo(CliException.USAGE);
        assertThat(unknown.err()).contains("Unknown recipe 'nope'", "owned-registry")
                .doesNotContain("declarative-composite");

        var composite = fixture.run("new", "app", "--network", "devnet", "--operators", "alice", "--chain",
                "flow=declarative-composite", "--output", fixture.coordinator.toString(), "--yes");
        assertThat(composite.err()).contains("--chain flow=bindings:<file>");
        assertThat(Files.exists(fixture.coordinator.resolve("app.draft.yaml"))).isFalse();
    }

    @Test
    void finalMessageWaitsForEveryOperatorToStoreTheBlock() throws Exception {
        HttpServer bob = viewServer("bob", new AtomicBoolean(false));
        HttpServer alice = viewServer("alice", new AtomicBoolean(true));
        HttpServer carol = viewServer("carol", new AtomicBoolean(false));
        try {
            Path rehearsal = temporary.resolve("rehearsal");
            saveNode(rehearsal.resolve("bob").resolve("yano-node"), bob.getAddress().getPort());
            saveNode(rehearsal.resolve("alice").resolve("yano-node"), alice.getAddress().getPort());
            saveNode(rehearsal.resolve("carol").resolve("yano-node"), carol.getAddress().getPort());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Terminal terminal = new Terminal(null, new PrintStream(output, true, StandardCharsets.UTF_8), false, false);
            TryCommand command = new TryCommand(terminal, System.err);
            Method finalizeMessage = TryCommand.class.getDeclaredMethod("finalizeMessage", Path.class, String.class);
            finalizeMessage.setAccessible(true);
            finalizeMessage.invoke(command, rehearsal, "orders");
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("is final at height 1 on every node");
        } finally {
            bob.stop(0);
            alice.stop(0);
            carol.stop(0);
        }
    }

    private static void saveNode(Path node, int port) {
        new NodeDir(node).saveIdentity(new NodeDir.Identity("operator", "public-key", "", "", 0, port));
    }

    private static HttpServer viewServer(String operator, AtomicBoolean firstBlockMiss) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String body = "{}";
            if (path.endsWith("/messages") && exchange.getRequestMethod().equals("POST")) {
                body = "{\"messageId\":\"msg-1234567890abcdef\"}";
            } else if (path.contains("/messages/")) {
                body = "{\"height\":1}";
            } else if (path.endsWith("/blocks/1")) {
                if (operator.equals("alice") && firstBlockMiss.compareAndSet(true, false)) {
                    status = 404;
                } else {
                    body = "{\"height\":1,\"stateRoot\":\"1d13dac70369bb0910a13fb33e5fd4a0b7486d3c9c805846aceea099330f15ed\"}";
                }
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }
}
