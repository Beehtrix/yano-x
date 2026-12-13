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
import org.yanoproject.x.client.MessageProofVerifier;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.runtime.appchain.OrderedLogStateMachine;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 M2, T11 for the ordered log on a real three-node cluster (N2N transport, fixed proposer {@code a},
 * threshold 2, MPF), one member catching up: every node holds the same height, block bytes, state root, consensus
 * profile, state commitment and capability manifest, which declares the per-block entry and no finalized-message
 * index; every block carries a certificate of at least the threshold. Every node serves, for every message, a
 * message-proof package that {@link MessageProofVerifier} accepts on the block entry under a root taken from another
 * node. T10 on every node: neither a record of the removed finalized-message index nor its tip is in the state;
 * and, from the MPF cost counters, no block wrote a key per message (I4).
 */
@Timeout(240)
class OrderedLogEntryClusterIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(OrderedLogEntryClusterIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "ordered-log-cluster";
    private static final String TOPIC = "orders";
    /** The removed index's namespace (ADR-071 §1.2), spelled here rather than taken from code. */
    private static final byte[] REMOVED_NAMESPACE = "~yano/finalized-message/v1/".getBytes(StandardCharsets.US_ASCII);
    /** A bound on the keys the framework writes once, at height 1, beyond the entry (the topic registry's). */
    private static final int GENESIS_KEYS = 8;
    private static final byte[] KEY_A = seed(81);
    private static final byte[] KEY_B = seed(82);
    private static final byte[] KEY_C = seed(83);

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
    void everyNodeProvesEveryMessageFromItsBlockEntryAndKeepsNoMessageRecord() throws Exception {
        for (String name : List.of("a", "b", "c")) {
            ports.put(name, freePort());
        }
        startNode("a");
        startNode("b");
        awaitTrue("a and b connected", () -> connected(nodes.get("a")) && connected(nodes.get("b")));
        List<String> first = submit("first", 30);
        awaitTrue("the first messages finalize on a and b", () -> finalized(first, List.of("a", "b")));

        startNode("c");
        List<String> second = submit("second", 30);
        List<String> all = new ArrayList<>(first);
        all.addAll(second);
        awaitTrue("every message finalizes everywhere", () -> finalized(all, List.of("a", "b", "c")));
        awaitTrue("tips agree", this::tipsAgree);

        assertSameChainAndIdentity();
        assertNoMessageRecords(all);
        assertProofs(all);
    }

    /** T10 on every node: the state holds every entry, and no record or tip of the removed index. */
    private void assertNoMessageRecords(List<String> ids) throws Exception {
        for (AppChainSubsystem node : nodes.values()) {
            for (long height = 1; height <= node.tipHeight(); height++) {
                AppBlock block = node.block(height).orElseThrow();
                var entry = FinalizedBlockMessageRootIndex.decode(node.stateValue(
                        FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow());
                assertThat(entry.messagesRoot()).isEqualTo(block.messagesRoot());
                assertThat(entry.messageCount()).isEqualTo(block.messages().size());
            }
            assertThat(node.stateValue(removedKey("tip".getBytes(StandardCharsets.US_ASCII)))).isEmpty();
            // I4 from the MPF cost counters (ADR-071 M0): each flush writes the block's entry and nothing per
            // message, so beyond one key per flush only the framework's one-time genesis keys appear. A key per
            // message would add one for each of the 60 messages.
            Map<?, ?> cost = (Map<?, ?>) ((Map<?, ?>) node.status().get("stateCommitment")).get("mpfCost");
            long updates = ((Number) cost.get("updates")).longValue();
            long flushes = ((Number) cost.get("flushes")).longValue();
            log.info("ordered-log node: tip {}, {} MPF flushes, {} keys written", node.tipHeight(), flushes, updates);
            assertThat(updates - flushes).as("MPF keys beyond one per flush").isBetween(0L, (long) GENESIS_KEYS);
            for (String id : ids) {
                assertThat(node.stateValue(removedKey(HexUtil.decodeHexString(id)))).as("record of %s", id)
                        .isEmpty();
            }
        }
    }

    /** Each message's package from every node, verified against the tip root a different node reports. */
    private void assertProofs(List<String> ids) {
        List<AppChainSubsystem> all = List.copyOf(nodes.values());
        for (int i = 0; i < all.size(); i++) {
            AppChainSubsystem serving = all.get(i);
            AppChainSubsystem trusted = all.get((i + 1) % all.size());
            long tip = trusted.tipHeight();
            byte[] root = trusted.block(tip).orElseThrow().stateRoot();
            var trust = new MessageProofVerifier.TrustContext(CHAIN_ID,
                    trusted.stateCommitmentIdentity().orElseThrow(), tip, root, null,
                    ProofLabVocabulary.TrustLevel.CALLER_PINNED_ROOT, null);
            for (String id : ids) {
                var proofPackage = serving.messageProofPackage(HexUtil.decodeHexString(id)).orElseThrow();
                assertThat(proofPackage.blockMessageRootProof()).as("entry proof of %s", id).isNotNull();
                var result = MessageProofVerifier.verify(proofPackage, trust);
                assertThat(result.accepted()).as("message %s from a node, trusting another", id).isTrue();
                assertThat(result.messageRootStateBound()).isTrue();
                assertThat(result.finalityEvidence()).isIn(
                        ProofLabVocabulary.FinalityEvidence.AUTHENTICATED_BLOCK_RECORD,
                        ProofLabVocabulary.FinalityEvidence.BOTH);
            }
        }
    }

    private void assertSameChainAndIdentity() {
        AppChainSubsystem reference = nodes.get("a");
        long tip = reference.tipHeight();
        Map<String, Object> referenceStatus = reference.status();
        String manifest = String.valueOf(referenceStatus.get("capabilityManifest"));
        assertThat(manifest).contains("state-index:finalized-block-messages-v1")
                .doesNotContain("state-index:finalized-message-v1");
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
                assertThat(AppBlockCodec.serialize(block.withCert(FinalityCert.empty()))).as("block %d", height)
                        .isEqualTo(AppBlockCodec.serialize(reference.block(height).orElseThrow()
                                .withCert(FinalityCert.empty())));
                assertThat(block.cert().signatures().size()).as("certificate at %d", height)
                        .isGreaterThanOrEqualTo(2);
            }
        }
    }

    /** A status section without its node-local entries: the MPF node cache and the MPF cost counters. */
    private static Object chainIdentity(Object section) {
        if (section instanceof Map<?, ?> map && (map.containsKey("mpfNodeCache") || map.containsKey("mpfCost"))) {
            Map<Object, Object> copy = new LinkedHashMap<>(map);
            copy.remove("mpfNodeCache");
            copy.remove("mpfCost");
            return copy;
        }
        return section;
    }

    private static byte[] removedKey(byte[] suffix) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(REMOVED_NAMESPACE);
        return digest.digest(suffix);
    }

    private List<String> submit(String prefix, int count) {
        List<String> ids = new ArrayList<>();
        List<AppChainSubsystem> submitters = new ArrayList<>(nodes.values());
        for (int index = 0; index < count; index++) {
            AppChainSubsystem node = submitters.get(index % submitters.size());
            ids.add(node.submit(TOPIC, (prefix + "-" + index).getBytes(StandardCharsets.UTF_8)));
        }
        return ids;
    }

    private boolean finalized(List<String> ids, List<String> names) {
        return ids.stream().allMatch(id -> names.stream()
                .allMatch(name -> nodes.get(name).messageHeight(HexUtil.decodeHexString(id)).isPresent()));
    }

    private boolean tipsAgree() {
        long tip = nodes.get("a").tipHeight();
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
                .maxBlockMessages(8)
                .pluginSettings(Map.of("block.min-interval-ms", "0"))
                .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, new OrderedLogStateMachine(),
                tempDir.resolve("ledger-" + name).toString(), log);
        nodes.put(name, node);
        NodeServer server = new NodeServer(ports.get(name),
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new InMemoryChainState(), null, null, node.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "ordered-log-cluster-" + name);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        node.start();
    }

    private static boolean connected(AppChainSubsystem node) {
        return node.status().get("peers") instanceof Map<?, ?> peers
                && peers.values().stream().anyMatch(Boolean.TRUE::equals);
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 120_000;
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
