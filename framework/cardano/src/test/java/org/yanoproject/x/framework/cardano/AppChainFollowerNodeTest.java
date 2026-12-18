package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A node whose key is in no member epoch of a chain with static membership (a replay archive node, ADR-076 D9)
 * starts, follows the members by certified catch-up to the same state root, and takes no part in consensus.
 */
@Timeout(120)
class AppChainFollowerNodeTest {
    private static final Logger LOG = LoggerFactory.getLogger(AppChainFollowerNodeTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "follower-chain";
    private static final byte[] KEY_A = repeated(0x51, 32);
    private static final byte[] KEY_B = repeated(0x52, 32);
    private static final byte[] KEY_F = repeated(0x5f, 32); // not a member

    @TempDir
    Path directory;

    private final List<AppChainSubsystem> nodes = new ArrayList<>();
    private final List<NodeServer> servers = new ArrayList<>();

    @AfterEach
    void closeCluster() {
        for (AppChainSubsystem node : nodes) {
            try {
                node.close();
            } catch (Exception ignored) {
                // Preserve the primary test failure.
            }
        }
        for (NodeServer server : servers) {
            try {
                server.shutdown();
            } catch (Exception ignored) {
                // Preserve the primary test failure.
            }
        }
    }

    @Test
    void nonMemberNode_followsByCatchUp_andNeverVotes() throws Exception {
        String proposer = publicKey(KEY_A);
        Set<String> members = Set.of(proposer, publicKey(KEY_B));
        int portA = freePort();
        int portB = freePort();
        int portF = freePort();

        // The members list the follower as a peer, so their consensus traffic reaches it.
        AppChainSubsystem nodeA = start("a", KEY_A, members, proposer, portA, List.of(peer(portB), peer(portF)));
        AppChainSubsystem nodeB = start("b", KEY_B, members, proposer, portB, List.of(peer(portA), peer(portF)));
        await("members connected", () -> connected(nodeA) && connected(nodeB));
        for (int height = 1; height <= 3; height++) {
            nodeA.submit("ordered", ("entry-" + height).getBytes(StandardCharsets.UTF_8));
            int expected = height;
            await("finality at height " + expected,
                    () -> nodeA.tipHeight() >= expected && nodeB.tipHeight() >= expected);
        }

        AppChainSubsystem follower = start("f", KEY_F, members, proposer, portF, List.of(peer(portA), peer(portB)));
        await("follower caught up", () -> follower.tipHeight() >= 3);
        assertThat(follower.block(3).orElseThrow().stateRoot())
                .isEqualTo(nodeA.block(3).orElseThrow().stateRoot());

        // Live blocks after the follower joined: it keeps following while the members finalize without it.
        for (int height = 4; height <= 6; height++) {
            nodeA.submit("ordered", ("entry-" + height).getBytes(StandardCharsets.UTF_8));
            int expected = height;
            await("finality at height " + expected,
                    () -> nodeA.tipHeight() >= expected && nodeB.tipHeight() >= expected);
        }
        await("follower reached the members' tip", () -> follower.tipHeight() >= 6);
        for (long height = 1; height <= 6; height++) {
            AppBlock expected = nodeA.block(height).orElseThrow();
            AppBlock actual = follower.block(height).orElseThrow();
            assertThat(actual.stateRoot()).isEqualTo(expected.stateRoot());
            assertThat(actual.cert().signatures())
                    .extracting(signature -> HexUtil.encodeHexString(signature.signer()))
                    .doesNotContain(publicKey(KEY_F));
        }
        assertThat(follower.stateRoot()).isEqualTo(nodeA.stateRoot());

        Map<String, Object> status = follower.status();
        assertThat(status).containsEntry("role", "follower").containsEntry("memberActiveForNextBlock", false);
        // Nothing that signs as a member: submissions, governance, effect cancellation, snapshots.
        assertThatThrownBy(() -> follower.submit("ordered", "from follower".getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("it follows the chain");
        assertThatThrownBy(() -> AppLedgerTestFixtures.submitGovernance(follower, "~governance/membership",
                new byte[]{1})).hasMessageContaining("it follows the chain");
        assertThatThrownBy(() -> follower.cancelEffect(1, 0, "operator")).hasMessageContaining("it follows the chain");
        assertThatThrownBy(() -> follower.snapshot(directory.resolve("follower-snapshot").toString()))
                .hasMessageContaining("it follows the chain");
        // The members never saw an envelope signed by the follower: it proposed, voted and timed out nothing. The
        // pause lets any envelope it did send reach the members' validators first.
        Thread.sleep(3000);
        for (AppChainSubsystem member : List.of(nodeA, nodeB)) {
            assertThat(drops(member)).doesNotContainKey("not_member");
        }
    }

    /**
     * Catch-up is pipelined: once a batch moves the tip and the peer is still ahead, the next range is asked for at
     * once. Before, one batch of 50 heights came per 5 s tick (about 10 heights/s), so the 200 heights after the first
     * batch took about 20 s; now they take the transfer and verification time (3.5 to 9.7 s measured, bound 15 s).
     */
    @Test
    void catchUpAsksForTheNextRangeOnceABatchIsApplied() throws Exception {
        String proposer = publicKey(KEY_A);
        Set<String> members = Set.of(proposer, publicKey(KEY_B));
        int portA = freePort();
        int portB = freePort();
        int portF = freePort();
        AppChainSubsystem nodeA = start("a", KEY_A, members, proposer, portA, List.of(peer(portB)), 20);
        AppChainSubsystem nodeB = start("b", KEY_B, members, proposer, portB, List.of(peer(portA)), 20);
        await("members connected", () -> connected(nodeA) && connected(nodeB));
        int heights = 250;
        for (int height = 1; height <= heights; height++) {
            nodeA.submit("ordered", ("entry-" + height).getBytes(StandardCharsets.UTF_8));
        }
        await("members finalized " + heights + " heights",
                () -> nodeA.tipHeight() >= heights && nodeB.tipHeight() >= heights);

        AppChainSubsystem follower = start("f", KEY_F, members, proposer, portF, List.of(peer(portA)), 20);
        // Timed from the first batch applied, so the node's start and its first tick do not count.
        await("follower applied its first batch", () -> follower.tipHeight() > 0);
        long started = System.nanoTime();
        long first = follower.tipHeight();
        await("follower caught up", () -> follower.tipHeight() >= heights);
        double seconds = (System.nanoTime() - started) / 1e9;
        LOG.info("Catch-up of heights {}..{} took {} s ({} heights/s)", first + 1, heights,
                String.format("%.1f", seconds), String.format("%.0f", (heights - first) / seconds));

        assertThat(follower.stateRoot()).isEqualTo(nodeA.stateRoot());
        // Unpipelined, the remaining 200 heights need four more 5 s ticks (20 s).
        assertThat(seconds).as("pipelined batches, not one per tick").isLessThan(15.0);
    }

    private AppChainSubsystem start(String name, byte[] signingKey, Set<String> members, String proposer, int port,
                                    List<AppChainConfig.AppPeer> peers) throws Exception {
        return start(name, signingKey, members, proposer, port, peers, 300);
    }

    private AppChainSubsystem start(String name, byte[] signingKey, Set<String> members, String proposer, int port,
                                    List<AppChainConfig.AppPeer> peers, long blockIntervalMs) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(proposer)
                .threshold(2)
                .blockIntervalMs(blockIntervalMs)
                .maxBlockMessages(1)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(
                config, MAGIC, null, null, directory.resolve(name).toString(), null, LOG);
        nodes.add(node);
        NodeServer server = new NodeServer(port,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new EmptyChainState(), null, null, node.serverAgentFactories());
        servers.add(server);
        Thread serverThread = new Thread(server::start, "follower-test-server-" + name);
        serverThread.setDaemon(true);
        serverThread.start();
        Thread.sleep(500);
        node.start();
        return node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> drops(AppChainSubsystem node) {
        Object drops = node.status().get("drops");
        return drops instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static boolean connected(AppChainSubsystem node) {
        Object peers = node.status().get("peers");
        return peers instanceof Map<?, ?> peerMap && peerMap.values().stream().anyMatch(Boolean.TRUE::equals);
    }

    private static void await(String outcome, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for " + outcome);
    }

    private static AppChainConfig.AppPeer peer(int port) {
        return new AppChainConfig.AppPeer("localhost", port);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String publicKey(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }

    private static byte[] repeated(int value, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class EmptyChainState implements ChainState {
        @Override public void storeBlock(byte[] hash, Long number, Long slot, byte[] block) { }
        @Override public byte[] getBlock(byte[] hash) { return null; }
        @Override public boolean hasBlock(byte[] hash) { return false; }
        @Override public void storeBlockHeader(byte[] hash, Long number, Long slot, byte[] block) { }
        @Override public byte[] getBlockHeader(byte[] hash) { return null; }
        @Override public byte[] getBlockByNumber(Long number) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long number) { return null; }
        @Override public Point findNextBlock(Point point) { return null; }
        @Override public Point findNextBlockHeader(Point point) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) {
            return Collections.emptyList();
        }
        @Override public Point findLastPointAfterNBlocks(Point from, long batchSize) { return null; }
        @Override public boolean hasPoint(Point point) { return false; }
        @Override public Point getFirstBlock() { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long number) { return null; }
        @Override public void rollbackTo(Long slot) { }
        @Override public ChainTip getTip() { return null; }
        @Override public ChainTip getHeaderTip() { return null; }
    }
}
