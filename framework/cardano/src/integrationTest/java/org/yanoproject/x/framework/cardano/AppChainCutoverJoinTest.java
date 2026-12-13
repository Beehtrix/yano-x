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
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.runtime.appchain.AppChainCutover;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-068 D7/D11 join over the runtime. A, B and C (with G, a member that never had a store, threshold 3) are cut
 * over at {@code T = 2}; then C loses its store and joins again from an empty store with a marker adopted from A's.
 * C's first peer is G, which has no peers of its own and so stays at tip 0, connected, answering every catch-up
 * request with nothing. C reaches {@code T} only because its catch-up moves on to the next peer when the tip does
 * not advance (C4). C then votes the chain past {@code T}.
 */
@Timeout(240)
class AppChainCutoverJoinTest {
    private static final Logger log = LoggerFactory.getLogger(AppChainCutoverJoinTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "cutover-join";
    private static final byte[] KEY_A = seed(61);
    private static final byte[] KEY_B = seed(62);
    private static final byte[] KEY_C = seed(63);
    private static final byte[] KEY_G = seed(64);

    @TempDir
    Path tempDir;

    private final List<NodeServer> servers = new ArrayList<>();
    private final List<AppChainSubsystem> subsystems = new ArrayList<>();

    @AfterEach
    void tearDown() {
        closeAll();
    }

    @Test
    void emptyStoreJoinsPastTheTargetThroughTheRuntimesPeerSelection() throws Exception {
        String pubA = pubHex(KEY_A);
        String pubB = pubHex(KEY_B);
        String pubC = pubHex(KEY_C);
        String pubG = pubHex(KEY_G);
        members = Set.of(pubA, pubB, pubC, pubG);
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        int portG = freePort();
        AppChainSubsystem a = startNode("a", KEY_A, pubA, portA, List.of(portB, portC));
        AppChainSubsystem b = startNode("b", KEY_B, pubA, portB, List.of(portA, portC));
        AppChainSubsystem c = startNode("c", KEY_C, pubA, portC, List.of(portA, portB));
        awaitTrue("connected", () -> connected(a) && connected(b) && connected(c));
        for (int index = 1; index <= 2; index++) {
            long next = index;
            a.submit("t", ("m" + index).getBytes(StandardCharsets.UTF_8));
            awaitTrue("height " + index, () -> a.tipHeight() >= next && b.tipHeight() >= next
                    && c.tipHeight() >= next);
        }
        long target = a.tipHeight();
        awaitTrue("same tip", () -> b.tipHeight() == target && c.tipHeight() == target);
        closeAll();

        // The cutover (these stores stand in for the previous release's: no marker yet). G, which holds no
        // ledger, reports a missing store: tip 0.
        for (String name : List.of("a", "b", "c")) {
            Files.delete(Path.of(store(name) + ".cutover.json"));
        }
        List<String> reports = new ArrayList<>();
        for (String name : List.of("a", "b", "c", "g")) {
            String key = switch (name) {
                case "a" -> pubA;
                case "b" -> pubB;
                case "c" -> pubC;
                default -> pubG;
            };
            cli("report", "--store", store(name), "--chain", CHAIN_ID, "--member", key, "--out",
                    tempDir.resolve(name + ".json").toString());
            reports.add(tempDir.resolve(name + ".json").toString());
        }
        Path plan = tempDir.resolve("plan.json");
        assertThat(cli("plan", "--chain", CHAIN_ID, "--members", String.join(",", members), "--threshold", "3",
                "--block-max-bytes", Long.toString(AppChainConfig.DEFAULT_BLOCK_MAX_BYTES), "--max-message-bytes",
                Integer.toString(AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES), "--reports", String.join(",", reports),
                "--out", plan.toString())).contains("Cutover READY: target height " + target);
        cli("mark", "--store", store("a"), "--plan", plan.toString(), "--member", pubA);
        cli("mark", "--store", store("b"), "--plan", plan.toString(), "--member", pubB);
        cli("mark", "--store", store("c"), "--plan", plan.toString(), "--member", pubC);
        // G never had a store: a (b) member at tip 0, marked like the others.
        cli("mark", "--store", store("g"), "--plan", plan.toString(), "--member", pubG);

        // C loses its store after the cutover; the operator writes its marker from A's onto an empty store.
        deleteTree(Path.of(store("c")));
        Files.delete(Path.of(store("c") + ".cutover.json"));
        cli("adopt", "--store", store("c"), "--from-marker", store("a") + ".cutover.json", "--member", pubC);

        // G has no peers: it stays at tip 0 with voting off, connected but with nothing to serve. C's first peer is
        // G; A and B are not up yet, so G is the only peer C can reach, and C sees G answer with nothing.
        startNode("g", KEY_G, pubA, portG, List.of());
        AppChainSubsystem c2 = startNode("c", KEY_C, pubA, portC, List.of(portG, portA, portB));
        awaitTrue("C connected to G", () -> peerConnected(c2, portG));
        awaitTrue("C saw an empty catch-up reply from G", () -> catchUp(c2).get("emptyReplies") instanceof Number n
                && n.longValue() >= 1 && String.valueOf(catchUp(c2).get("lastReplyPeer")).contains(":" + portG));
        assertThat(c2.tipHeight()).isZero();

        // Now A is reachable: C's catch-up moves on from G, and A serves the blocks. (The peer selection itself is
        // pinned by CatchUpSelectionTest; replies arrive asynchronously, so the last replying peer is not asserted.)
        AppChainSubsystem a2 = startNode("a", KEY_A, pubA, portA, List.of(portB, portC));
        awaitTrue("C catches up to the target", () -> c2.tipHeight() >= target);
        assertThat(AppBlockCodec.blockHash(ledger(c2).block(target).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(ledger(a2).block(target).orElseThrow()));
        AppChainSubsystem b2 = startNode("b", KEY_B, pubA, portB, List.of(portA, portC));

        // Threshold 3 of A, B and C: the chain goes past the target only with C's votes.
        a2.submit("t", "past the target".getBytes(StandardCharsets.UTF_8));
        awaitTrue("all three finalize past the target", () -> a2.tipHeight() > target
                && b2.tipHeight() == a2.tipHeight() && c2.tipHeight() == a2.tipHeight());
        long tip = a2.tipHeight();
        assertThat(AppBlockCodec.blockHash(ledger(c2).block(tip).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(ledger(a2).block(tip).orElseThrow()));
    }

    private static void deleteTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    // ------------------------------------------------------------------

    private String cli(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int code = AppChainCutover.run(args, new PrintWriter(out, true), new PrintWriter(err, true));
        assertThat(code).as("cutover %s: %s", args[0], err).isZero();
        return out.toString();
    }

    private String store(String name) {
        return tempDir.resolve("ledger-" + name).resolve(CHAIN_ID).toString();
    }

    private void closeAll() {
        subsystems.forEach(subsystem -> {
            try {
                subsystem.close();
            } catch (Exception ignored) {
            }
        });
        subsystems.clear();
        servers.forEach(server -> {
            try {
                server.shutdown();
            } catch (Exception ignored) {
            }
        });
        servers.clear();
    }

    private static org.yanoproject.x.framework.runtime.appchain.AppLedgerStore ledger(AppChainSubsystem node)
            throws Exception {
        Field field = AppLedgerRuntime.class.getDeclaredField("ledger");
        field.setAccessible(true);
        return (org.yanoproject.x.framework.runtime.appchain.AppLedgerStore) field.get(node);
    }

    private Set<String> members;

    /** A member that sequences, or with an empty {@code proposer} a gossip-only node that holds no ledger. */
    private AppChainSubsystem startNode(String name, byte[] signingKey, String proposer, int serverPort,
                                        List<Integer> peerPorts) throws Exception {
        List<AppChainConfig.AppPeer> peers = new ArrayList<>();
        peerPorts.forEach(port -> peers.add(new AppChainConfig.AppPeer("localhost", port)));
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(proposer)
                .threshold(3)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem subsystem = new AppChainSubsystem(config, MAGIC, null, null,
                tempDir.resolve("ledger-" + name).toString(), null, log);
        subsystems.add(subsystem);
        NodeServer server = new NodeServer(serverPort,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false), new MinimalChainState(),
                null, null, subsystem.serverAgentFactories());
        servers.add(server);
        Thread thread = new Thread(server::start);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        subsystem.start();
        return subsystem;
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> catchUp(AppChainSubsystem node) {
        Object value = node.status().get("catchUp");
        return value instanceof java.util.Map<?, ?> map ? (java.util.Map<String, Object>) map : java.util.Map.of();
    }

    private static boolean peerConnected(AppChainSubsystem node, int port) {
        return node.status().get("peers") instanceof java.util.Map<?, ?> peers && peers.entrySet().stream()
                .anyMatch(entry -> String.valueOf(entry.getKey()).contains(":" + port)
                        && Boolean.TRUE.equals(entry.getValue()));
    }

    private static boolean connected(AppChainSubsystem subsystem) {
        Object peers = subsystem.status().get("peers");
        return peers instanceof java.util.Map<?, ?> peerMap && !peerMap.isEmpty()
                && peerMap.values().stream().allMatch(Boolean.TRUE::equals);
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static final class MinimalChainState implements ChainState {
        @Override public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) { }
        @Override public byte[] getBlock(byte[] blockHash) { return null; }
        @Override public boolean hasBlock(byte[] blockHash) { return false; }
        @Override public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) { }
        @Override public byte[] getBlockHeader(byte[] blockHash) { return null; }
        @Override public byte[] getBlockByNumber(Long blockNumber) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long blockNumber) { return null; }
        @Override public Point findNextBlock(Point currentPoint) { return null; }
        @Override public Point findNextBlockHeader(Point currentPoint) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) { return Collections.emptyList(); }
        @Override public Point findLastPointAfterNBlocks(Point from, long batchSize) { return null; }
        @Override public boolean hasPoint(Point point) { return false; }
        @Override public Point getFirstBlock() { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long blockNumber) { return null; }
        @Override public void rollbackTo(Long slot) { }
        @Override public ChainTip getTip() { return null; }
        @Override public ChainTip getHeaderTip() { return null; }
    }
}
