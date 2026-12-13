package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.gateway.Journal;
import org.yanoproject.x.appchain.gateway.Wallets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code gateway prepare} against a fake Blockfrost-compatible L1: the seeds of every prepared chain stay out of the
 * deployer's balance (I74), a recorded seed transaction is reused only when it is this plan's, a seed transaction
 * already on L1 pays nothing and asks nothing, and mainnet needs the typed network name whatever {@code --yes} says
 * (I76).
 */
class GatewayCommandTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEPLOYER_SEED = "31".repeat(32);
    private static final String ANCHOR_SEED = "32".repeat(32);

    @TempDir
    Path temporary;

    private HttpServer server;
    private final FakeL1 l1 = new FakeL1();
    private CeremonyFixture fixture;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath().substring("/api/v1/".length());
            String query = exchange.getRequestURI().getQuery();
            String body = l1.answer(path, query == null ? "" : query);
            byte[] bytes = (body == null ? "{\"status_code\":404,\"error\":\"Not Found\"}" : body)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        fixture = new CeremonyFixture(temporary);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void mainnetNeedsTheTypedNetworkNameEvenWithYes() throws IOException {
        Path draft = draft("paydemo", "mainnet");
        l1.magic = 764824073L;
        var result = fixture.run(prepare(draft, "--yes", "--timeout", "1"));
        assertThat(result.exit()).isNotZero();
        assertThat(result.err()).contains("Not confirmed; nothing was paid");
        assertThat(l1.submitted).isEmpty();
    }

    @Test
    void thePinnedAnchorBootstrapOnMainnetNeedsTheTypedNetworkName() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        Terminal unattended = new Terminal(null, new java.io.PrintStream(out, true, StandardCharsets.UTF_8), false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AnchorCommand.confirmBootstrap(unattended, "mainnet"))
                .isInstanceOf(CliException.class).hasMessageContaining("Not confirmed; nothing was paid");
        AnchorCommand.confirmBootstrap(unattended, "preview");
        Terminal typed = new Terminal(new java.io.BufferedReader(new java.io.StringReader("mainnet\n")),
                new java.io.PrintStream(out, true, StandardCharsets.UTF_8), true);
        AnchorCommand.confirmBootstrap(typed, "mainnet");
    }

    @Test
    void theSeedsOfEveryPreparedChainStayOutOfTheDeployersBalance() throws IOException {
        Path draft = draft("paydemo", "preview");
        l1.magic = 2;
        String deployer = wallets("preview").get("deployer");
        // Two other prepared chains on this node, each with its seed outputs 1..2 at the deployer wallet.
        prepared("first", "pay", "e1".repeat(32), 3);
        prepared("second", "ledger", "e2".repeat(32), 3);
        for (String seedTx : List.of("e1".repeat(32), "e2".repeat(32))) {
            for (int i = 1; i <= 2; i++) l1.utxo(deployer, seedTx, i, 10_000_000_000L);
        }
        l1.utxo(deployer, "e3".repeat(32), 0, 1_000_000L);
        var result = fixture.run(prepare(draft, "--yes", "--timeout", "1"));
        assertThat(result.exit()).isNotZero();
        assertThat(result.err()).as(result.out()).contains("holds 1.0 ADA");
    }

    @Test
    void aRecordedSeedTransactionIsReusedOnlyWhenItIsThisPlans() throws IOException {
        Path draft = draft("paydemo", "preview");
        l1.magic = 2;
        Map<String, String> wallets = wallets("preview");
        String seedTx = "a7".repeat(32);
        Journal.open(fixture.node("alice").resolve("gateway/paydemo/pay.prepare.json")).field("seedTx", seedTx);
        Journal.open(fixture.node("alice").resolve("gateway/paydemo/pay.prepare.json")).field("seedOutputs", "3");
        // Output 0 pays the deployer, not the anchor wallet: another plan's seed transaction.
        l1.transaction(seedTx, 10, List.of(wallets.get("deployer"), wallets.get("deployer"), wallets.get("deployer")),
                List.of(10_000_000L, 10_000_000L, 45_000_000L));
        var result = fixture.run(prepare(draft, "--yes"));
        assertThat(result.exit()).isNotZero();
        assertThat(result.err()).contains("does not fit this plan").contains("output 0");

        // A record for another seed output count is refused before L1 is read for it.
        Journal.open(fixture.node("alice").resolve("gateway/paydemo/pay.prepare.json")).field("seedOutputs", "4");
        assertThat(fixture.run(prepare(draft, "--yes")).err()).contains("holds a seed transaction for 4 seed outputs");
    }

    @Test
    void aSeedTransactionOnL1FromTheDraftIsDoneWithoutPayingOrAsking() throws IOException {
        // The prepare record is lost; the draft still names the seed transaction, which is on L1 and is this plan's.
        Path draft = draft("paydemo", "mainnet");
        l1.magic = 764824073L;
        Map<String, String> wallets = wallets("mainnet");
        String seedTx = "a8".repeat(32);
        Draft parsed = Draft.parse(Files.readString(draft));
        Draft.Chain chain = parsed.chains().getFirst();
        ObjectNode plan = ((ObjectNode) chain.gateway().deepCopy()).put("seed-tx", seedTx);
        Files.writeString(draft, new Draft(parsed.name(), parsed.invite(), parsed.network(), parsed.operators(),
                parsed.threshold(), parsed.membership(), parsed.sequencing(), List.of(chain.withGateway(plan)))
                .toYaml());
        l1.transaction(seedTx, 10, List.of(wallets.get("anchor"), wallets.get("deployer"), wallets.get("deployer")),
                List.of(10_000_000L, 10_000_000L, 45_000_000L));
        var result = fixture.run(prepare(draft));
        assertThat(result.exit()).as(result.err() + result.out()).isZero();
        assertThat(result.out()).doesNotContain("Type mainnet").contains("Seed transaction " + seedTx + " is stable");
        Journal record = Journal.open(fixture.node("alice").resolve("gateway/paydemo/pay.prepare.json"));
        assertThat(record.field("seedTx")).hasValue(seedTx);
        assertThat(record.field("seedOutputs")).hasValue("3");
        assertThat(l1.submitted).isEmpty();
    }

    @Test
    void anL1OnAnotherNetworkIsRefusedBeforeAnythingIsRead() throws IOException {
        Path draft = draft("paydemo", "preview");
        l1.magic = 42;
        var result = fixture.run(prepare(draft, "--yes", "--timeout", "1"));
        assertThat(result.exit()).isNotZero();
        assertThat(result.err()).contains("serves network magic 42").contains("preview (magic 2)")
                .contains("http://127.0.0.1:" + server.getAddress().getPort())
                .doesNotContain("/api/v1");
    }

    @Test
    void theL1AdapterTellsAppliedFromPhaseTwoFailedAndFindsTheSpendOfASeedInTheAddressHistory() {
        // Codex 13: Blockfrost reports valid_contract false and Yaci Store invalid true for a failed-script
        // transaction; Codex 6/10: the spend of a seed is found through the holding address's history, past one page.
        var adapter = new org.yanoproject.x.appchain.gateway.BlockfrostL1("http://127.0.0.1:"
                + server.getAddress().getPort() + "/api/v1/");
        String applied = "a1".repeat(32);
        String failedBlockfrost = "a2".repeat(32);
        String failedStore = "a3".repeat(32);
        for (String hash : List.of(applied, failedBlockfrost, failedStore)) {
            l1.transaction(hash, 10, List.of("addr_out", "addr_in"), List.of(2_000_000L, 1_000_000L));
        }
        l1.transactions.get(failedBlockfrost).put("valid_contract", false);
        l1.transactions.get(failedStore).put("invalid", true);
        assertThat(adapter.transaction(applied).orElseThrow().valid()).isTrue();
        assertThat(adapter.transaction(failedBlockfrost).orElseThrow().valid()).isFalse();
        assertThat(adapter.transaction(failedStore).orElseThrow().valid()).isFalse();
        assertThat(adapter.transaction("a4".repeat(32))).isEmpty();

        List<String> hashes = new ArrayList<>();
        for (int i = 0; i < 150; i++) hashes.add(String.format("%064x", i + 1));
        hashes.set(120, applied);
        hashes.set(110, failedStore);
        l1.history.put("addr_in", hashes);
        assertThat(adapter.history("addr_in")).hasSize(150).containsSubsequence(failedStore, applied);
        assertThat(adapter.history("addr_unknown")).isEmpty();
        // The failed-script transaction lists the seed among its inputs too; only the applied one spent it.
        assertThat(adapter.spender("f0".repeat(32) + "#0", "addr_in")).get()
                .extracting(org.yanoproject.x.appchain.gateway.GatewayL1.Transaction::hash).isEqualTo(applied);

        // Codex 8: a history longer than the adapter reads is refused, never cut short (recovery then falls back).
        List<String> long_ = new ArrayList<>();
        for (int i = 0; i < 10_001; i++) long_.add(String.format("%064x", i + 1));
        l1.history.put("addr_busy", long_);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.history("addr_busy"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("longer than 10000 transactions");
    }

    @Test
    void anchorWaitsOnAnUndecidedForcedInboxScanAndStopsAtAnUnrecordedRequest() throws IOException {
        // ADR-072 T9: the node's bootstrap endpoint refuses while its fresh scan is undecided (the CLI waits and asks
        // again) and refuses for good on an unrecorded request (the CLI stops at once, whatever the deadline).
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> mode = new java.util.concurrent.atomic.AtomicReference<>(
                "undecided-once");
        HttpServer node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/chain/admin/anchor/bootstrap", exchange -> {
            int call = calls.incrementAndGet();
            boolean orphan = "orphan".equals(mode.get());
            boolean refuse = orphan || call == 1;
            String body = !refuse ? "{\"txHash\":\"" + "ab".repeat(32) + "\"}"
                    : "{\"error\":\"Script-anchor bootstrap refused (reason=" + (orphan
                    ? "forced-inbox-orphan): forced inbox holds 1 request(s) the ledger never recorded\"}"
                    : "forced-inbox-undecided) [retryable]: the anchor bootstrap waits\"}");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(refuse ? 409 : 202, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        node.start();
        try {
            NodeClient client = new NodeClient("http://127.0.0.1:" + node.getAddress().getPort(), null);
            long far = System.currentTimeMillis() + 600_000;
            assertThat(AnchorCommand.bootstrapResult(client, "/chain", far,
                    AnchorCommand.confirmBootstrap(new Terminal(null, System.out, false), "devkit")).path("txHash").asText())
                    .isEqualTo("ab".repeat(32));
            assertThat(calls).hasValue(2);
            mode.set("orphan");
            calls.set(0);
            long started = System.currentTimeMillis();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> AnchorCommand.bootstrapResult(client, "/chain",
                    far, AnchorCommand.confirmBootstrap(new Terminal(null, System.out, false), "devkit")))
                    .hasMessageContaining("reason=forced-inbox-orphan");
            assertThat(calls).hasValue(1);
            assertThat(System.currentTimeMillis() - started).isLessThan(5_000);
        } finally {
            node.stop(0);
        }
    }

    // ------------------------------------------------------------------ fixture

    private Path draft(String app, String network) throws IOException {
        fixture.ok("new", app, "--network", network, "--operators", "alice", "--chain", "pay=custom-plugin",
                "--answer", "pay.stateMachine=asset-payments", "--gateway", "pay.vaults=lovelace:ADA:6", "--yes",
                "--output", fixture.coordinator.toString());
        fixture.card(fixture.draft(app), "alice", 0);
        return fixture.draft(app);
    }

    /** Writes this node's wallet keys (never printed) and returns their addresses. */
    private Map<String, String> wallets(String network) {
        NodeDir node = new NodeDir(fixture.node("alice"));
        NodeDir.writeSecret(node.path("secrets", GatewayCommand.DEPLOYER_KEY), DEPLOYER_SEED + "\n");
        NodeDir.writeSecret(node.path("secrets", GatewayCommand.ANCHOR_KEY), ANCHOR_SEED + "\n");
        long magic = "mainnet".equals(network) ? 764824073L : 2L;
        var net = Wallets.network("mainnet".equals(network) ? 1 : 0, magic);
        return Map.of("deployer", Wallets.wallet(DEPLOYER_SEED, net).address(),
                "anchor", Wallets.wallet(ANCHOR_SEED, net).address());
    }

    private void prepared(String app, String chain, String seedTx, int seedOutputs) {
        Journal record = Journal.open(fixture.node("alice").resolve("gateway/" + app + "/" + chain + ".prepare.json"));
        record.field("seedTx", seedTx);
        record.field("seedOutputs", Integer.toString(seedOutputs));
    }

    private String[] prepare(Path draft, String... extra) {
        List<String> arguments = new ArrayList<>(List.of("gateway", "prepare", draft.toString(), "--node-dir",
                fixture.node("alice").toString(), "--l1", "http://127.0.0.1:" + server.getAddress().getPort()
                        + "/api/v1/"));
        arguments.addAll(List.of(extra));
        return arguments.toArray(String[]::new);
    }

    /** The reads gateway prepare makes, as a Blockfrost-compatible API answers them. */
    private static final class FakeL1 {
        long magic;
        final Map<String, ArrayNode> utxos = new ConcurrentHashMap<>();
        final Map<String, ObjectNode> transactions = new ConcurrentHashMap<>();
        final Map<String, ObjectNode> transactionUtxos = new ConcurrentHashMap<>();
        final List<String> submitted = new ArrayList<>();
        final Map<String, List<String>> history = new ConcurrentHashMap<>();

        void utxo(String address, String txHash, int index, long lovelace) {
            ObjectNode utxo = JSON.createObjectNode().put("address", address).put("tx_hash", txHash)
                    .put("output_index", index);
            utxo.putArray("amount").addObject().put("unit", "lovelace").put("quantity", Long.toString(lovelace));
            utxos.computeIfAbsent(address, any -> JSON.createArrayNode()).add(utxo);
        }

        void transaction(String hash, long height, List<String> addresses, List<Long> lovelace) {
            transactions.put(hash, JSON.createObjectNode().put("hash", hash).put("block", "b0".repeat(32))
                    .put("block_height", height).put("slot", height * 20));
            ObjectNode body = JSON.createObjectNode().put("hash", hash);
            body.putArray("inputs").addObject().put("tx_hash", "f0".repeat(32)).put("output_index", 0)
                    .put("address", addresses.get(1));
            ArrayNode outputs = body.putArray("outputs");
            for (int i = 0; i < addresses.size(); i++) {
                ObjectNode output = outputs.addObject().put("address", addresses.get(i)).put("output_index", i);
                output.putArray("amount").addObject().put("unit", "lovelace")
                        .put("quantity", Long.toString(lovelace.get(i)));
            }
            transactionUtxos.put(hash, body);
        }

        String answer(String path, String query) {
            if (path.equals("genesis")) return JSON.createObjectNode().put("network_magic", magic).toString();
            if (path.equals("blocks/latest")) {
                return JSON.createObjectNode().put("height", 1000).put("slot", 20_000).put("hash", "b1".repeat(32))
                        .toString();
            }
            if (path.startsWith("tx/submit")) {
                submitted.add(path);
                return null;
            }
            if (path.startsWith("txs/")) {
                String[] parts = path.split("/");
                if (parts.length == 2) return transactions.containsKey(parts[1]) ? transactions.get(parts[1])
                        .toString() : null;
                if (parts.length == 3 && "utxos".equals(parts[2])) return transactionUtxos.containsKey(parts[1])
                        ? transactionUtxos.get(parts[1]).toString() : null;
                return null;
            }
            if (path.startsWith("addresses/") && path.endsWith("/transactions")) {
                String address = path.substring("addresses/".length(), path.length() - "/transactions".length());
                if (!history.containsKey(address)) return null;
                int page = Integer.parseInt(query.replaceAll(".*page=(\\d+).*", "$1"));
                int count = Integer.parseInt(query.replaceAll(".*count=(\\d+).*", "$1"));
                List<String> all = history.get(address);
                ArrayNode rows = JSON.createArrayNode();
                for (int i = (page - 1) * count; i < Math.min(all.size(), page * count); i++) {
                    rows.addObject().put("tx_hash", all.get(i)).put("block_height", i);
                }
                return rows.toString();
            }
            if (path.startsWith("addresses/") && path.endsWith("/utxos")) {
                String address = path.substring("addresses/".length(), path.length() - "/utxos".length());
                boolean first = !query.contains("page=") || query.contains("page=1&") || query.endsWith("page=1");
                return first && utxos.containsKey(address) ? utxos.get(address).toString() : "[]";
            }
            return null;
        }
    }
}
