package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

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
 * The certified-consensus pacemaker on a real three-node cluster (fixed proposer {@code A}, threshold 2): an idle
 * gap longer than the round timeout changes no view, a dead leader with pending work is still replaced, and a
 * message the state machine rejects at block time leaves no member voting to replace an honest leader.
 */
@Timeout(180)
class AppChainIdleViewIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainIdleViewIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "idle-view-chain";
    private static final long ROUND_TIMEOUT_MS = 2_000;
    private static final String CLAIMS = "claims";

    private static final byte[] KEY_A = seed(91);
    private static final byte[] KEY_B = seed(92);
    private static final byte[] KEY_C = seed(93);

    @TempDir
    Path tempDir;

    private final Map<String, AppChainSubsystem> nodes = new LinkedHashMap<>();
    private final Map<String, NodeServer> servers = new LinkedHashMap<>();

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
    void idleGapLongerThanTheTimeoutChangesNoViewAndTheConfiguredProposerProposesNext() throws Exception {
        startCluster(100);
        AppChainSubsystem a = nodes.get("a");
        AppChainSubsystem b = nodes.get("b");
        b.submit("orders", bytes("before the gap"));
        awaitTrue("block 1 everywhere", () -> allAtLeast(1));

        long gapEnd = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS;
        while (System.currentTimeMillis() < gapEnd) {
            assertThat(nodes.values()).allMatch(node -> currentView(node) == 0L);
            Thread.sleep(250);
        }
        assertThat(nodes.values()).allMatch(node -> node.tipHeight() == 1);

        long submitted = System.currentTimeMillis();
        b.submit("orders", bytes("after the gap"));
        awaitTrue("block 2 everywhere", () -> allAtLeast(2));
        log.info("First block after a {} ms idle gap final on all nodes {} ms after submission",
                3 * ROUND_TIMEOUT_MS, System.currentTimeMillis() - submitted);
        for (AppChainSubsystem node : nodes.values()) {
            AppBlock afterGap = node.block(2).orElseThrow();
            assertThat(afterGap.view()).isZero();
            assertThat(afterGap.justification()).isEmpty();
            assertThat(afterGap.proposer()).isEqualTo(publicKey(KEY_A));
            assertThat(node.stateRoot()).isEqualTo(a.stateRoot());
        }
    }

    /**
     * ADR-071 D5 on a short-TTL chain (max-ttl-seconds 10, forward skew 5 s): every envelope a node stamps, its
     * consensus votes and its local submissions alike, expires at most 10 - 5 seconds after its own clock, so peers
     * and blocks within the skew accept it. Consensus reaches quorum and submissions from the proposer and from a
     * member are carried, each within E1's bound at its block's time.
     */
    @Test
    void shortTtlChainReachesQuorumAndCarriesLocalSubmissions() throws Exception {
        startCluster(100, 10);
        AppChainSubsystem a = nodes.get("a");
        AppChainSubsystem b = nodes.get("b");
        List<String> submitted = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            submitted.add(b.submit("orders", bytes("member " + round)));
            submitted.add(a.submit("orders", bytes("proposer " + round)));
            long target = round + 1;
            awaitTrue("block " + target + " everywhere", () -> allAtLeast(target));
        }
        awaitTrue("every submission finalized everywhere", () -> nodes.values().stream().allMatch(node ->
                submitted.stream().allMatch(id -> node.messageHeight(HexUtil.decodeHexString(id)).isPresent())));
        for (AppChainSubsystem node : nodes.values()) {
            assertThat(node.stateRoot()).isEqualTo(a.stateRoot());
            for (long height = 1; height <= node.tipHeight(); height++) {
                AppBlock block = node.block(height).orElseThrow();
                long ts = block.timestamp() / 1_000;
                for (AppMessage message : block.messages()) {
                    assertThat(message.getExpiresAt() - ts).as("stamped within max-ttl less the skew")
                            .isBetween(0L, 10L - 5L);
                }
            }
        }
    }

    @Test
    void deadLeaderWithPendingWorkIsReplacedWithinThreeTimeouts() throws Exception {
        startCluster(100);
        AppChainSubsystem b = nodes.get("b");
        AppChainSubsystem c = nodes.get("c");
        b.submit("orders", bytes("warm-up"));
        awaitTrue("block 1 everywhere", () -> allAtLeast(1));

        nodes.remove("a").close();
        servers.remove("a").shutdown();
        Thread.sleep(3 * ROUND_TIMEOUT_MS); // idle with a dead leader: nothing to replace it for
        assertThat(currentView(b)).isZero();
        assertThat(currentView(c)).isZero();

        long submitted = System.currentTimeMillis();
        b.submit("orders", bytes("work for a dead leader"));
        awaitTrue("height 2 on the survivors", () -> b.tipHeight() >= 2 && c.tipHeight() >= 2);
        long elapsed = System.currentTimeMillis() - submitted;
        log.info("Dead leader replaced: height 2 final {} ms after submission (round timeout {} ms)",
                elapsed, ROUND_TIMEOUT_MS);
        AppBlock recovered = b.block(2).orElseThrow();
        assertThat(recovered.view()).isPositive();
        assertThat(recovered.justification()).isNotEmpty();
        assertThat(recovered.proposer()).isNotEqualTo(publicKey(KEY_A));
        assertThat(c.stateRoot()).isEqualTo(b.stateRoot());
        assertThat(elapsed).as("a vote one timeout after the work arrived, then one round")
                .isLessThan(3 * ROUND_TIMEOUT_MS);
    }

    @Test
    void messageRejectedAtBlockTimeIsPrunedFromMemberPoolsWithoutAViewChange() throws Exception {
        startCluster(1);
        AppChainSubsystem a = nodes.get("a");
        // Both claims pass admission against the empty state; one block carries one message, so the claim that
        // waits for block 2 is a duplicate there and the proposer drops it. Members still hold their copy.
        a.submit(CLAIMS, bytes("k"));
        a.submit(CLAIMS, bytes("k"));
        awaitTrue("block 1 everywhere", () -> allAtLeast(1));
        awaitTrue("the proposer dropped the duplicate", () -> poolSize(a) == 0);

        long deadline = System.currentTimeMillis() + 4 * ROUND_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            assertThat(nodes.values()).allMatch(node -> currentView(node) == 0L);
            Thread.sleep(250);
        }
        assertThat(nodes.values()).allMatch(node -> poolSize(node) == 0);
        assertThat(nodes.values()).allMatch(node -> node.tipHeight() == 1);
        assertThat(nodes.values()).allMatch(node -> currentView(node) == 0L);
    }

    @Test
    @Timeout(240)
    void twoOfTwoLeaderRestartedWithALockReachesAPeerThatJoinsAfterItsFirstTimeoutExpired() throws Exception {
        Set<String> members = Set.of(pubHex(KEY_A), pubHex(KEY_B));
        int portA = freePort();
        int portB = freePort();
        Path dirA = tempDir.resolve("pair-a");
        // A proposes alone (B down): its vote at height 1 view 0 is spent and durably locked.
        AppChainSubsystem a = startPairNode("a", KEY_A, members, portA, portB, dirA);
        a.submit("orders", bytes("locked alone"));
        Thread.sleep(2_000);
        assertThat(a.tipHeight()).isZero();
        nodes.remove("a").close();
        servers.remove("a").shutdown();
        Thread.sleep(500);

        // A restarts holding the lock and votes to leave view 0 while B is still away. Consensus envelopes
        // live 60 s at least, so wait until A's first timeout envelope expired in its replay queue.
        a = startPairNode("a", KEY_A, members, portA, portB, dirA);
        Thread.sleep(PAIR_ENVELOPE_TTL_MS + 5_000);
        assertThat(currentView(a)).isZero();

        // B has no work of its own: only A's re-sent vote can bring it into the view change.
        AppChainSubsystem b = startPairNode("b", KEY_B, members, portB, portA, tempDir.resolve("pair-b"));
        AppChainSubsystem restartedA = a;
        awaitTrue("view 1 installed on both", () -> currentView(restartedA) >= 1 && currentView(b) >= 1);
    }

    // ------------------------------------------------------------------

    private static final long PAIR_ENVELOPE_TTL_MS = 60_000;

    private AppChainSubsystem startPairNode(String name, byte[] key, Set<String> members, int port, int peerPort,
                                            Path ledger) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(key))
                .memberKeysHex(members)
                .peers(List.of(new AppChainConfig.AppPeer("localhost", peerPort)))
                .proposerKeyHex(pubHex(KEY_A))
                .threshold(2)
                .blockIntervalMs(300)
                .maxTtlSeconds(PAIR_ENVELOPE_TTL_MS / 1_000)
                .pluginSettings(Map.of("consensus.round-timeout-ms", Long.toString(ROUND_TIMEOUT_MS)))
                .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, new ClaimOnceMachine(),
                ledger.toString(), log);
        nodes.put(name, node);
        NodeServer server = new NodeServer(port,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new InMemoryChainState(), null, null, node.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "idle-view-pair-" + name);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        node.start();
        return node;
    }

    private void startCluster(int maxBlockMessages) throws Exception {
        startCluster(maxBlockMessages, AppChainConfig.DEFAULT_MAX_TTL_SECONDS);
    }

    private void startCluster(int maxBlockMessages, long maxTtlSeconds) throws Exception {
        Set<String> members = Set.of(pubHex(KEY_A), pubHex(KEY_B), pubHex(KEY_C));
        Map<String, byte[]> keys = new LinkedHashMap<>();
        keys.put("a", KEY_A);
        keys.put("b", KEY_B);
        keys.put("c", KEY_C);
        Map<String, Integer> ports = new LinkedHashMap<>();
        for (String name : keys.keySet()) {
            ports.put(name, freePort());
        }
        for (Map.Entry<String, byte[]> entry : keys.entrySet()) {
            String name = entry.getKey();
            List<AppChainConfig.AppPeer> peers = new ArrayList<>();
            ports.forEach((other, port) -> {
                if (!other.equals(name)) {
                    peers.add(new AppChainConfig.AppPeer("localhost", port));
                }
            });
            AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                    .signingKeyHex(HexUtil.encodeHexString(entry.getValue()))
                    .memberKeysHex(members)
                    .peers(peers)
                    .proposerKeyHex(pubHex(KEY_A))
                    .threshold(2)
                    .blockIntervalMs(300)
                    .maxBlockMessages(maxBlockMessages)
                    .maxTtlSeconds(maxTtlSeconds)
                    .pluginSettings(Map.of("consensus.round-timeout-ms", Long.toString(ROUND_TIMEOUT_MS)))
                    .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                    .build();
            AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, new ClaimOnceMachine(),
                    tempDir.resolve("ledger-" + name).toString(), log);
            nodes.put(name, node);
            NodeServer server = new NodeServer(ports.get(name),
                    N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                    new InMemoryChainState(), null, null, node.serverAgentFactories());
            servers.put(name, server);
            Thread thread = new Thread(server::start, "idle-view-server-" + name);
            thread.setDaemon(true);
            thread.start();
        }
        Thread.sleep(800);
        for (AppChainSubsystem node : nodes.values()) {
            node.start();
        }
        awaitTrue("full mesh", () -> nodes.values().stream().allMatch(node ->
                node.status().get("peers") instanceof Map<?, ?> peers && peers.size() == 2
                        && peers.values().stream().allMatch(Boolean.TRUE::equals)));
    }

    private boolean allAtLeast(long height) {
        return nodes.values().stream().allMatch(node -> node.tipHeight() >= height);
    }

    private static long currentView(AppChainSubsystem node) {
        Object sequencer = node.status().get("sequencer");
        return sequencer instanceof Map<?, ?> status && status.get("currentView") instanceof Number view
                ? view.longValue() : -1;
    }

    private static int poolSize(AppChainSubsystem node) {
        return node.status().get("poolSize") instanceof Number size ? size.intValue() : -1;
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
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

    private static byte[] publicKey(byte[] privateKey) {
        return KeyGenUtil.getPublicKeyFromPrivateKey(privateKey);
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(publicKey(privateKey));
    }

    /** A claim body may be claimed once: a later claim of the same body is refused against committed state. */
    private static final class ClaimOnceMachine implements AppStateMachine {
        @Override
        public String id() {
            return "claim-once";
        }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            if (CLAIMS.equals(message.getTopic())
                    && context.committedState().get(key(message.getBody())).isPresent()) {
                return AdmissionResult.reject("already claimed");
            }
            return AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.block().messages()) {
                if (CLAIMS.equals(message.getTopic())) {
                    writer.put(key(message.getBody()), new byte[]{1});
                } else if (message.getTopic() != null && !message.getTopic().startsWith("~")) {
                    writer.put(("orders:" + message.getMessageIdHex()).getBytes(StandardCharsets.UTF_8),
                            message.getBody());
                }
            }
        }

        private static byte[] key(byte[] body) {
            return ("claim:" + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        }
    }
}
