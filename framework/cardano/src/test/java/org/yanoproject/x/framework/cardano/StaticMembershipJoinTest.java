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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A static-membership chain whose membership was changed through the admin API (user guide §14.2 static runbook)
 * keeps that membership history only in each member's ledger. A node that starts from an empty store takes its
 * configured list as its only epoch, and each block's consensus context names the membership in effect at its
 * height, so catch-up replays the blocks before the change and stops at the change. An added member joins from a
 * member's snapshot instead (§14.3), which carries the membership history, and then catches up and follows the chain.
 */
@Timeout(240)
class StaticMembershipJoinTest {
    private static final Logger LOG = LoggerFactory.getLogger(StaticMembershipJoinTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "static-join";
    private static final byte[] KEY_A = repeated(0x51);
    private static final byte[] KEY_B = repeated(0x52);
    private static final byte[] KEY_C = repeated(0x53);
    private static final byte[] KEY_D = repeated(0x54);
    private static final byte[] KEY_C2 = repeated(0x55);

    @TempDir
    Path directory;

    private final List<AppChainSubsystem> nodes = new ArrayList<>();
    private final Map<AppChainSubsystem, NodeServer> servers = new HashMap<>();

    @AfterEach
    void closeCluster() {
        for (AppChainSubsystem node : List.copyOf(nodes)) {
            stop(node);
        }
    }

    @Test
    void emptyStoreReplayStopsAtTheChangeAndASnapshotJoins() throws Exception {
        String pubA = publicKey(KEY_A);
        String pubB = publicKey(KEY_B);
        String pubC = publicKey(KEY_C);
        String pubD = publicKey(KEY_D);
        Set<String> genesis = Set.of(pubA, pubB, pubC);
        Set<String> current = Set.of(pubA, pubB, pubC, pubD);
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        int portD = freePort();

        AppChainSubsystem nodeA = start("a", KEY_A, genesis, 2, portA, peers(portB, portC, portD));
        AppChainSubsystem nodeB = start("b", KEY_B, genesis, 2, portB, peers(portA, portC, portD));
        AppChainSubsystem nodeC = start("c", KEY_C, genesis, 2, portC, peers(portA, portB, portD));
        await("members connected", () -> connected(nodeA) && connected(nodeB) && connected(nodeC));
        finalizeEntries(List.of(nodeA, nodeB, nodeC), 1, 3);

        // The static change on every member at the same tip: add D with its threshold in the same epoch, so
        // {A, B, C} 2-of-3 becomes {A, B, C, D} 3-of-4 (2-of-4 would break the quorum rule).
        long changedFrom = nodeA.tipHeight() + 1;
        for (AppChainSubsystem member : List.of(nodeA, nodeB, nodeC)) {
            assertThat(member.tipHeight()).isEqualTo(changedFrom - 1);
            member.addMember(pubD, 3);
            assertThat(member.members()).containsExactlyInAnyOrderElementsOf(current);
        }
        finalizeEntries(List.of(nodeA, nodeB, nodeC), 4, 6);
        long tip = nodeA.tipHeight();
        assertThat(tip).isGreaterThanOrEqualTo(changedFrom + 2);
        Path snapshot = directory.resolve("snapshot");
        assertThat(nodeA.snapshot(snapshot.toString())).isEqualTo(tip);

        // C's store is wiped and C restarts with the configured genesis list: catch-up replays the blocks before the
        // change and stops exactly at it.
        stop(nodeC);
        deleteTree(directory.resolve("c"));
        AppChainSubsystem wipedC = start("c", KEY_C, genesis, 2, 0, peers(portA, portB));
        await("wiped member replays to the change", () -> wipedC.tipHeight() >= changedFrom - 1);
        assertThat(wipedC.block(changedFrom - 1).orElseThrow().stateRoot())
                .isEqualTo(nodeA.block(changedFrom - 1).orElseThrow().stateRoot());

        // D from an empty store: a static member must be in its configured list, so D names the current one and
        // takes it as its only epoch; the blocks before the change name {A, B, C}, so catch-up refuses height 1.
        AppChainSubsystem emptyD = start("d-empty", KEY_D, current, 3, 0, peers(portA, portB));
        await("empty-store joiner offered the certified blocks", () -> catchUpBlocksReceived(emptyD) > 0);
        Thread.sleep(2_000);
        assertThat(emptyD.tipHeight()).isZero();
        assertThat(wipedC.tipHeight()).isEqualTo(changedFrom - 1);
        stop(emptyD);

        // D from A's snapshot, restored as §14.3 describes: the store carries the membership history.
        Path joinerBase = directory.resolve("d");
        copyDir(snapshot, joinerBase.resolve(CHAIN_ID));
        StringWriter err = new StringWriter();
        int code = AppChainCutover.run(new String[]{"adopt",
                        "--store", joinerBase.resolve(CHAIN_ID).toString(),
                        "--from-marker", directory.resolve("a").resolve(CHAIN_ID + ".cutover.json").toString(),
                        "--member", pubD},
                new PrintWriter(new StringWriter()), new PrintWriter(err));
        assertThat(code).as(err.toString()).isZero();
        AppChainSubsystem nodeD = start("d", KEY_D, current, 3, portD, peers(portA, portB));
        assertThat(nodeD.members()).containsExactlyInAnyOrderElementsOf(current);
        assertThat(nodeD.tipHeight()).isEqualTo(tip);
        assertThat(nodeD.stateRoot()).isEqualTo(nodeA.stateRoot());

        // A, B and D certify the next block (3-of-4); the wiped C stays at the change.
        finalizeEntries(List.of(nodeA, nodeB, nodeD), 7, 7);
        assertThat(nodeD.tipHeight()).isEqualTo(nodeA.tipHeight());
        assertThat(wipedC.tipHeight()).isEqualTo(changedFrom - 1);
    }

    /**
     * A static add and remove each carry their threshold, so 1-of-1 → 2-of-2 and back are single valid steps: the
     * pair certifies blocks under 2-of-2, and A finalizes alone again after B is retired.
     */
    @Test
    void addAndRemoveWithThresholdKeepFinalizing() throws Exception {
        String pubA = publicKey(KEY_A);
        String pubB = publicKey(KEY_B);
        int portA = freePort();
        int portB = freePort();
        AppChainSubsystem nodeA = start("a", KEY_A, Set.of(pubA), 1, portA, peers(portB));
        finalizeEntries(List.of(nodeA), 1, 2);

        nodeA.addMember(pubB, 2);
        assertThat(nodeA.members()).containsExactlyInAnyOrder(pubA, pubB);
        assertThat(nodeA.effectiveThreshold()).isEqualTo(2);
        Path snapshot = directory.resolve("snapshot");
        nodeA.snapshot(snapshot.toString());
        Path joinerBase = directory.resolve("b");
        copyDir(snapshot, joinerBase.resolve(CHAIN_ID));
        StringWriter err = new StringWriter();
        int code = AppChainCutover.run(new String[]{"adopt",
                        "--store", joinerBase.resolve(CHAIN_ID).toString(),
                        "--from-marker", directory.resolve("a").resolve(CHAIN_ID + ".cutover.json").toString(),
                        "--member", pubB},
                new PrintWriter(new StringWriter()), new PrintWriter(err));
        assertThat(code).as(err.toString()).isZero();
        AppChainSubsystem nodeB = start("b", KEY_B, Set.of(pubA, pubB), 2, portB, peers(portA));
        await("pair connected", () -> connected(nodeA) && connected(nodeB));
        finalizeEntries(List.of(nodeA, nodeB), 3, 4);
        long tip = nodeA.tipHeight();
        assertThat(nodeA.block(tip).orElseThrow().cert().signatures()).hasSize(2);

        // Retire B on both at the same tip, back to 1-of-1 in one call.
        assertThat(nodeB.tipHeight()).isEqualTo(tip);
        nodeA.removeMember(pubB, 1);
        nodeB.removeMember(pubB, 1);
        stop(nodeB);
        finalizeEntries(List.of(nodeA), 5, 6);
        assertThat(nodeA.members()).containsExactly(pubA);
        assertThat(nodeA.block(nodeA.tipHeight()).orElseThrow().cert().signatures()).hasSize(1);
    }

    /**
     * The §14.2 rotation runbook on a 2-of-3 chain: add C′ with threshold 3 everywhere, restart C with C′'s key and C′
     * added to its configured list, and retire C back to 2-of-3. C′ co-signs the certificates after its restart.
     */
    @Test
    void runbookRotationRestartsTheMemberWithItsNewKey() throws Exception {
        String pubA = publicKey(KEY_A);
        String pubB = publicKey(KEY_B);
        String pubC = publicKey(KEY_C);
        String pubC2 = publicKey(KEY_C2);
        Set<String> genesis = Set.of(pubA, pubB, pubC);
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        int portC2 = freePort();
        AppChainSubsystem nodeA = start("a", KEY_A, genesis, 2, portA, peers(portB, portC, portC2));
        AppChainSubsystem nodeB = start("b", KEY_B, genesis, 2, portB, peers(portA, portC, portC2));
        AppChainSubsystem nodeC = start("c", KEY_C, genesis, 2, portC, peers(portA, portB));
        await("members connected", () -> connected(nodeA) && connected(nodeB) && connected(nodeC));
        finalizeEntries(List.of(nodeA, nodeB, nodeC), 1, 2);

        // Step 1 everywhere at the same tip: 2-of-3 → 3-of-4.
        for (AppChainSubsystem member : List.of(nodeA, nodeB, nodeC)) {
            member.addMember(pubC2, 3);
        }
        finalizeEntries(List.of(nodeA, nodeB, nodeC), 3, 3);

        // Step 2 on C only: the new key, C′ added to its configured list, restart on the same store.
        stop(nodeC);
        AppChainSubsystem rotated = start("c", KEY_C2, Set.of(pubA, pubB, pubC, pubC2), 3, portC2,
                peers(portA, portB));
        assertThat(rotated.members()).containsExactlyInAnyOrder(pubA, pubB, pubC, pubC2);
        await("rotated member connected", () -> connected(rotated));
        finalizeEntries(List.of(nodeA, nodeB, rotated), 4, 4);
        assertThat(signers(nodeA.block(nodeA.tipHeight()).orElseThrow())).contains(pubC2).doesNotContain(pubC);

        // Step 3 everywhere at the same tip: retire C, back to 2-of-3.
        for (AppChainSubsystem member : List.of(nodeA, nodeB, rotated)) {
            member.removeMember(pubC, 2);
            assertThat(member.members()).containsExactlyInAnyOrder(pubA, pubB, pubC2);
        }
        finalizeEntries(List.of(nodeA, nodeB, rotated), 5, 5);
        assertThat(rotated.stateRoot()).isEqualTo(nodeA.stateRoot());
    }

    private static Set<String> signers(AppBlock block) {
        return block.cert().signatures().stream()
                .map(signature -> HexUtil.encodeHexString(signature.signer()))
                .collect(java.util.stream.Collectors.toSet());
    }

    private static void finalizeEntries(List<AppChainSubsystem> members, int from, int to) throws Exception {
        AppChainSubsystem proposer = members.get(0);
        for (int entry = from; entry <= to; entry++) {
            byte[] id = HexUtil.decodeHexString(
                    proposer.submit("ordered", ("entry-" + entry).getBytes(StandardCharsets.UTF_8)));
            await("entry " + entry + " finalized on every member",
                    () -> members.stream().allMatch(member -> member.messageHeight(id).isPresent()));
        }
        for (AppChainSubsystem member : members) {
            assertThat(member.stateRoot()).isEqualTo(proposer.stateRoot());
        }
    }

    /** Starts a node whose proposer is A; with {@code port} 0 it only connects out. */
    private AppChainSubsystem start(String name, byte[] signingKey, Set<String> members, int threshold, int port,
                                    List<AppChainConfig.AppPeer> peers) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(publicKey(KEY_A))
                .threshold(threshold)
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
        servers.put(node, server);
        Thread serverThread = new Thread(server::start, "static-join-server-" + name);
        serverThread.setDaemon(true);
        serverThread.start();
        Thread.sleep(500);
        node.start();
        return node;
    }

    private void stop(AppChainSubsystem node) {
        nodes.remove(node);
        try {
            node.close();
        } catch (Exception ignored) {
            // Preserve the primary test failure.
        }
        NodeServer server = servers.remove(node);
        if (server != null) {
            try {
                server.shutdown();
            } catch (Exception ignored) {
                // Preserve the primary test failure.
            }
        }
    }

    private static List<AppChainConfig.AppPeer> peers(int... ports) {
        return Arrays.stream(ports).mapToObj(StaticMembershipJoinTest::peer).toList();
    }

    private static void deleteTree(Path root) throws Exception {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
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
