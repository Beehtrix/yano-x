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
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.runtime.appchain.AppChainCutover;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A static-membership chain whose membership was changed through the admin API (user guide §14.2 static runbook)
 * keeps that membership history only in each member's ledger. A node that starts from an empty store cannot replay
 * the chain from genesis: the configured list is its only epoch, and each block's consensus context names the
 * membership in effect at its height. The added member joins from a member's snapshot instead (§14.3), which carries
 * the membership history, and then catches up and follows the chain.
 */
@Timeout(180)
class StaticMembershipJoinTest {
    private static final Logger LOG = LoggerFactory.getLogger(StaticMembershipJoinTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "static-join";
    private static final byte[] KEY_A = repeated(0x51);
    private static final byte[] KEY_B = repeated(0x52);
    private static final byte[] KEY_C = repeated(0x53);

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
    void addedMemberJoinsFromASnapshotNotFromGenesis() throws Exception {
        String pubA = publicKey(KEY_A);
        String pubB = publicKey(KEY_B);
        String pubC = publicKey(KEY_C);
        Set<String> genesis = Set.of(pubA, pubB);
        Set<String> current = Set.of(pubA, pubB, pubC);
        int portA = freePort();
        int portB = freePort();
        List<AppChainConfig.AppPeer> donors = List.of(peer(portA), peer(portB));

        AppChainSubsystem nodeA = start("a", KEY_A, genesis, portA, List.of(peer(portB)));
        AppChainSubsystem nodeB = start("b", KEY_B, genesis, portB, List.of(peer(portA)));
        await("initial members connected", () -> connected(nodeA) && connected(nodeB));
        finalizeEntries(nodeA, nodeB, 1, 3);

        // Static runbook step 1 on every member at the same tip: {A, B} @ 2 becomes {A, B, C} @ 2.
        long changedFrom = nodeA.tipHeight() + 1;
        assertThat(nodeB.tipHeight()).isEqualTo(changedFrom - 1);
        nodeA.addMember(pubC);
        nodeB.addMember(pubC);
        finalizeEntries(nodeA, nodeB, 4, 6);
        long tip = nodeA.tipHeight();
        assertThat(tip).isGreaterThanOrEqualTo(changedFrom + 2);

        // From an empty store: a static member must be in its configured list, so C names the current one and
        // takes it as its only epoch. The blocks before the change name {A, B}, so catch-up refuses height 1.
        AppChainSubsystem fromGenesis = start("c-genesis", KEY_C, current, 0, donors);
        await("joiner offered the certified blocks", () -> catchUpBlocksReceived(fromGenesis) > 0);
        Thread.sleep(2_000);
        assertThat(fromGenesis.tipHeight()).isZero();
        fromGenesis.close();
        nodes.remove(fromGenesis);

        // From A's snapshot, restored as §14.3 describes: the store carries the membership history.
        Path snapshot = directory.resolve("snapshot");
        assertThat(nodeA.snapshot(snapshot.toString())).isEqualTo(tip);
        finalizeEntries(nodeA, nodeB, 7, 8);
        Path joinerBase = directory.resolve("c");
        copyDir(snapshot, joinerBase.resolve(CHAIN_ID));
        StringWriter err = new StringWriter();
        int code = AppChainCutover.run(new String[]{"adopt",
                        "--store", joinerBase.resolve(CHAIN_ID).toString(),
                        "--from-marker", directory.resolve("a").resolve(CHAIN_ID + ".cutover.json").toString(),
                        "--member", pubC},
                new PrintWriter(new StringWriter()), new PrintWriter(err));
        assertThat(code).as(err.toString()).isZero();

        AppChainSubsystem joiner = start("c", KEY_C, current, 0, donors);
        assertThat(joiner.members()).containsExactlyInAnyOrderElementsOf(current);
        long caughtUp = nodeA.tipHeight();
        await("joiner caught up to " + caughtUp, () -> joiner.tipHeight() >= caughtUp);
        assertThat(joiner.stateRoot()).isEqualTo(nodeA.stateRoot());

        // And it follows the chain afterwards.
        finalizeEntries(nodeA, nodeB, 9, 9);
        long next = nodeA.tipHeight();
        await("joiner follows to " + next, () -> joiner.tipHeight() >= next);
        assertThat(joiner.stateRoot()).isEqualTo(nodeA.stateRoot());
    }

    private static void finalizeEntries(AppChainSubsystem nodeA, AppChainSubsystem nodeB, int from, int to)
            throws Exception {
        for (int entry = from; entry <= to; entry++) {
            byte[] id = HexUtil.decodeHexString(
                    nodeA.submit("ordered", ("entry-" + entry).getBytes(StandardCharsets.UTF_8)));
            await("entry " + entry + " finalized on both members",
                    () -> nodeA.messageHeight(id).isPresent() && nodeB.messageHeight(id).isPresent());
        }
        assertThat(nodeB.stateRoot()).isEqualTo(nodeA.stateRoot());
    }

    /** Starts a node whose proposer is A; with {@code port} 0 it only connects out. */
    private AppChainSubsystem start(String name, byte[] signingKey, Set<String> members, int port,
                                    List<AppChainConfig.AppPeer> peers) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(publicKey(KEY_A))
                .threshold(2)
                .blockIntervalMs(300)
                .maxBlockMessages(1)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(
                config, MAGIC, null, null, directory.resolve(name).toString(), null, LOG);
        nodes.add(node);
        if (port == 0) {
            node.start();
            return node;
        }
        NodeServer server = new NodeServer(port,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new EmptyChainState(), null, null, node.serverAgentFactories());
        servers.add(server);
        Thread serverThread = new Thread(server::start, "static-join-server-" + name);
        serverThread.setDaemon(true);
        serverThread.start();
        Thread.sleep(500);
        node.start();
        return node;
    }

    private static void copyDir(Path source, Path target) throws Exception {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }

    private static int catchUpBlocksReceived(AppChainSubsystem node) {
        return node.status().get("catchUp") instanceof java.util.Map<?, ?> catchUp
                && catchUp.get("lastReplyBlocks") instanceof Integer blocks ? blocks : 0;
    }

    private static boolean connected(AppChainSubsystem node) {
        Object peers = node.status().get("peers");
        return peers instanceof java.util.Map<?, ?> peerMap
                && peerMap.values().stream().anyMatch(Boolean.TRUE::equals);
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

    private static byte[] repeated(int value) {
        byte[] bytes = new byte[32];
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
