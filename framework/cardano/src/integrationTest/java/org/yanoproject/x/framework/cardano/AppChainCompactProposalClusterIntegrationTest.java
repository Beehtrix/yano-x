package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-070 on a real three-node cluster (N2N transport, protocol 100 diffusion, protocol 103 catch-up, the ordered
 * log, fixed proposer {@code a}, threshold 2), every leader sending compact proposals (the only format):
 *
 * <ul>
 *   <li>a backlog finalizes from compact proposals the members rebuilt from their pools; every node holds the same
 *       height, block bytes, state root, consensus profile, state commitment and capability manifest, every block
 *       carries a certificate of at least the threshold, and finalized messages have inclusion proofs everywhere;</li>
 *   <li>a forced need-full: {@code c} never receives some bodies and {@code b} never sees compact proposals, so the
 *       block finalizes only once {@code a} answers {@code c}'s need-full with the full proposal;</li>
 *   <li>a member restart under load, and its catch-up.</li>
 * </ul>
 */
@Timeout(240)
class AppChainCompactProposalClusterIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainCompactProposalClusterIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "compact-cluster";
    private static final long ROUND_TIMEOUT_MS = 1_500;
    private static final byte[] KEY_A = seed(91);
    private static final byte[] KEY_B = seed(92);
    private static final byte[] KEY_C = seed(93);

    @TempDir
    Path tempDir;

    private final Map<String, AppChainSubsystem> nodes = new LinkedHashMap<>();
    private final Map<String, NodeServer> servers = new LinkedHashMap<>();
    private final Map<String, Integer> ports = new LinkedHashMap<>();

    @AfterEach
    void tearDown() {
        nodes.values().forEach(node -> {
            try {
                node.close();
            } catch (Exception ignored) {
            }
        });
        servers.values().forEach(server -> {
            try {
                server.shutdown();
            } catch (Exception ignored) {
            }
        });
    }

    @Test
    void compactClusterAgreesAnswersNeedFullAndSurvivesARestart() throws Exception {
        for (String name : List.of("a", "b", "c")) {
            ports.put(name, freePort());
        }
        for (String name : List.of("a", "b", "c")) {
            startNode(name);
        }
        awaitTrue("full mesh", () -> nodes.values().stream().allMatch(this::fullyConnected));

        // 1. Load: members rebuild from their pools.
        List<String> first = submitBacklog("first", 150);
        awaitTrue("the backlog finalizes everywhere", () -> allFinalized(first));
        awaitTrue("tips agree", this::tipsAgree);
        log.info("compact after the first backlog: a {}; b {}; c {}", compact(nodes.get("a")),
                compact(nodes.get("b")), compact(nodes.get("c")));
        assertThat(counter(nodes.get("a"), "sent")).as("a sent compact proposals").isPositive();
        assertThat(counter(nodes.get("b"), "rebuilt") + counter(nodes.get("c"), "rebuilt"))
                .as("members rebuilt blocks from their pools").isPositive();
        assertSameChainAndIdentity();
        assertProofs(first);

        // 2. A forced need-full: c misses the bodies, b never sees the compact proposal; only a's answer to c's
        //    need-full lets the block finalize.
        long answeredBefore = counter(nodes.get("a"), "needFullAnswered");
        nodes.get("c").dropInboundMessagesForTesting(message -> message.getBody() != null
                && new String(message.getBody(), StandardCharsets.UTF_8).startsWith("missing-"));
        nodes.get("b").withholdInboundConsensusForTesting(Set.of("~consensus/propose-compact"));
        List<String> missing = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            missing.add(nodes.get("b").submit("orders", ("missing-" + index).getBytes(StandardCharsets.UTF_8)));
        }
        awaitTrue("the blocks with c's missing bodies finalize everywhere", () -> allFinalized(missing));
        log.info("compact after the forced need-full: a {}; b {}; c {}", compact(nodes.get("a")),
                compact(nodes.get("b")), compact(nodes.get("c")));
        assertThat(counter(nodes.get("c"), "needFullSent")).as("c asked for the full proposal").isPositive();
        assertThat(counter(nodes.get("c"), "completedByFull")).as("the full answer completed c's rebuild")
                .isPositive();
        assertThat(counter(nodes.get("a"), "needFullAnswered")).as("a answered").isGreaterThan(answeredBefore);
        nodes.get("b").withholdInboundConsensusForTesting(Set.of());
        nodes.get("c").dropInboundMessagesForTesting(message -> false);
        awaitTrue("tips agree after the need-full", this::tipsAgree);
        assertSameChainAndIdentity();

        // 3. A member restart under load, and its catch-up.
        List<String> second = submitBacklog("second", 120);
        awaitTrue("some of the second backlog finalizes", () -> second.stream().limit(10).allMatch(id ->
                nodes.get("a").messageHeight(HexUtil.decodeHexString(id)).isPresent()));
        nodes.remove("b").close();
        servers.remove("b").shutdown();
        List<String> whileDown = new ArrayList<>();
        for (int index = 0; index < 40; index++) {
            whileDown.add(nodes.get("c").submit("orders", ("down-" + index).getBytes(StandardCharsets.UTF_8)));
        }
        AppChainSubsystem a = nodes.get("a");
        AppChainSubsystem c = nodes.get("c");
        awaitTrue("a and c finalize without b", () -> whileDown.stream().allMatch(id ->
                a.messageHeight(HexUtil.decodeHexString(id)).isPresent()
                        && c.messageHeight(HexUtil.decodeHexString(id)).isPresent()));
        long tipWithoutB = a.tipHeight();
        startNode("b");
        AppChainSubsystem b = nodes.get("b");
        awaitTrue("b catches up", () -> b.tipHeight() >= tipWithoutB);
        awaitTrue("full mesh again", () -> nodes.values().stream().allMatch(this::fullyConnected));
        List<String> third = submitBacklog("third", 120);
        List<String> all = new ArrayList<>(second);
        all.addAll(whileDown);
        all.addAll(third);
        awaitTrue("every backlog finalizes everywhere", () -> allFinalized(all));
        awaitTrue("tips agree after the restart", this::tipsAgree);
        log.info("compact after the restart: a {}; b {}; c {}", compact(a), compact(b), compact(c));
        assertThat(counter(b, "rebuilt")).as("the restarted member rebuilds compact proposals again").isPositive();
        assertSameChainAndIdentity();
        assertProofs(third);
    }

    private void assertProofs(List<String> ids) {
        for (String id : ids.subList(ids.size() - 5, ids.size())) {
            for (AppChainSubsystem node : nodes.values()) {
                assertThat(node.stateProof(HexUtil.decodeHexString(id))).as("inclusion proof of %s", id).isPresent();
            }
        }
    }

    /**
     * Height, block bytes (certificates aside), certificates of at least the threshold, state root, consensus
     * profile, state commitment and capability manifest.
     */
    private void assertSameChainAndIdentity() {
        AppChainSubsystem reference = nodes.get("a");
        long tip = reference.tipHeight();
        Map<String, Object> referenceStatus = reference.status();
        for (AppChainSubsystem node : nodes.values()) {
            assertThat(node.tipHeight()).isEqualTo(tip);
            assertThat(node.stateRoot()).isEqualTo(reference.stateRoot());
            Map<String, Object> status = node.status();
            for (String key : List.of("consensusProfile", "stateCommitment", "capabilityManifest")) {
                assertThat(String.valueOf(chainIdentity(status.get(key)))).as("%s on every node", key)
                        .isEqualTo(String.valueOf(chainIdentity(referenceStatus.get(key))));
            }
            for (long height = 1; height <= tip; height++) {
                AppBlock block = node.block(height).orElseThrow();
                assertThat(AppBlockCodec.serialize(block.withCert(FinalityCert.empty())))
                        .as("block %d", height)
                        .isEqualTo(AppBlockCodec.serialize(reference.block(height).orElseThrow()
                                .withCert(FinalityCert.empty())));
                assertThat(block.cert().signatures().size()).as("certificate at %d", height)
                        .isGreaterThanOrEqualTo(2);
            }
        }
    }

    /**
     * A status section without its node-local entries: the MPF node cache's bound and counters (#172) and the MPF
     * cost counters (ADR-071 M0).
     */
    private static Object chainIdentity(Object section) {
        if (section instanceof Map<?, ?> map && (map.containsKey("mpfNodeCache") || map.containsKey("mpfCost"))) {
            Map<Object, Object> copy = new LinkedHashMap<>(map);
            copy.remove("mpfNodeCache");
            copy.remove("mpfCost");
            return copy;
        }
        return section;
    }

    private List<String> submitBacklog(String prefix, int count) {
        List<String> ids = new ArrayList<>();
        List<AppChainSubsystem> submitters = List.of(nodes.get("b"), nodes.get("c"));
        for (int index = 0; index < count; index++) {
            AppChainSubsystem node = submitters.get(index % submitters.size());
            ids.add(node.submit("orders", (prefix + "-" + index).getBytes(StandardCharsets.UTF_8)));
        }
        return ids;
    }

    private boolean allFinalized(List<String> ids) {
        return ids.stream().allMatch(id -> nodes.values().stream()
                .allMatch(node -> node.messageHeight(HexUtil.decodeHexString(id)).isPresent()));
    }

    private boolean tipsAgree() {
        long tip = nodes.get("b").tipHeight();
        return nodes.values().stream().allMatch(node -> node.tipHeight() == tip);
    }

    private void startNode(String name) throws Exception {
        byte[] key = switch (name) {
            case "a" -> KEY_A;
            case "b" -> KEY_B;
            default -> KEY_C;
        };
        Set<String> members = Set.of(pubHex(KEY_A), pubHex(KEY_B), pubHex(KEY_C));
        List<AppChainConfig.AppPeer> peers = new ArrayList<>();
        ports.forEach((other, port) -> {
            if (!other.equals(name)) {
                peers.add(new AppChainConfig.AppPeer("localhost", port));
            }
        });
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(key))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(pubHex(KEY_A))
                .threshold(2)
                .blockIntervalMs(300)
                .maxBlockMessages(20)
                .pluginSettings(Map.of(
                        "consensus.round-timeout-ms", Long.toString(ROUND_TIMEOUT_MS),
                        "block.min-interval-ms", "0"))
                .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, null,
                tempDir.resolve("ledger-" + name).toString(), log);
        nodes.put(name, node);
        NodeServer server = new NodeServer(ports.get(name),
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new InMemoryChainState(), null, null, node.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "compact-cluster-" + name);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        node.start();
    }

    private boolean fullyConnected(AppChainSubsystem node) {
        return node.status().get("peers") instanceof Map<?, ?> peers && peers.size() == 2
                && peers.values().stream().allMatch(Boolean.TRUE::equals);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> compact(AppChainSubsystem node) {
        Object sequencer = node.status().get("sequencer");
        return sequencer instanceof Map<?, ?> status && status.get("compactProposals") instanceof Map<?, ?> compact
                ? (Map<String, Object>) compact : Map.of();
    }

    private static long counter(AppChainSubsystem node, String key) {
        return compact(node).get(key) instanceof Number number ? number.longValue() : 0L;
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }
}
