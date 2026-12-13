package org.yanoproject.x.framework.cardano;

import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.signer;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.runtime.appchain.AppChainCutover;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-068 T6(e) over the network: two members stop with an old-build prepared value of exactly {@code P} bytes at
 * {@code T + 1} (the old fresh limit), whose commit votes both name it. After report, plan and mark, the new build
 * re-proposes it in an envelope above {@code P + 64} through the N2N transport and the inbound validator, both
 * finalize the exact bytes, and the chain goes on after a restart.
 */
@Timeout(240)
class AppChainCutoverIngressTest {
    private static final Logger log = LoggerFactory.getLogger(AppChainCutoverIngressTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "cutover-ingress";
    private static final byte[] KEY_A = seed(51);
    private static final byte[] KEY_B = seed(52);
    private static final long BLOCK_MAX_BYTES = 660_000L + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;

    @TempDir
    Path tempDir;

    private final List<NodeServer> servers = new ArrayList<>();
    private final List<AppChainSubsystem> subsystems = new ArrayList<>();

    @AfterEach
    void tearDown() {
        subsystems.forEach(subsystem -> {
            try {
                subsystem.close();
            } catch (Exception ignored) {
            }
        });
        servers.forEach(server -> {
            try {
                server.shutdown();
            } catch (Exception ignored) {
            }
        });
    }

    @Test
    void legacyValueOfTheOldBlockLimitCrossesTheNetworkAndFinalizes() throws Exception {
        String pubA = pubHex(KEY_A);
        String pubB = pubHex(KEY_B);
        int portA = freePort();
        int portB = freePort();
        AppChainSubsystem a = startNode("a", KEY_A, pubA, pubB, portA, portB);
        AppChainSubsystem b = startNode("b", KEY_B, pubA, pubB, portB, portA);
        awaitTrue("connected", () -> connected(a) && connected(b));
        a.submit("t", "one".getBytes(StandardCharsets.UTF_8));
        awaitTrue("height 1 on both", () -> a.tipHeight() >= 1 && b.tipHeight() >= 1);
        long target = a.tipHeight();
        awaitTrue("same tip", () -> b.tipHeight() == target);

        // The old build's value at T + 1: exactly P bytes (above this build's fresh limit P - R(2)).
        AppBlock legacy = maximalValueAt(a, target + 1);
        long proposalBytes = BLOCK_MAX_BYTES - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        assertThat((long) AppBlockCodec.serialize(legacy).length).isEqualTo(proposalBytes);
        closeAll();
        writeOldBuildRecords("a", legacy);
        writeOldBuildRecords("b", legacy);

        // The offline cutover, as operators run it.
        Path plan = tempDir.resolve("plan.json");
        cli("report", "--store", store("a"), "--chain", CHAIN_ID, "--member", pubA, "--out",
                tempDir.resolve("a.json").toString());
        cli("report", "--store", store("b"), "--chain", CHAIN_ID, "--member", pubB, "--out",
                tempDir.resolve("b.json").toString());
        String planned = cli("plan", "--chain", CHAIN_ID, "--members", pubA + "," + pubB, "--threshold", "2",
                "--block-max-bytes", Long.toString(BLOCK_MAX_BYTES), "--max-message-bytes",
                Integer.toString(AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES), "--reports",
                tempDir.resolve("a.json") + "," + tempDir.resolve("b.json"), "--out", plan.toString());
        assertThat(planned).contains("Cutover READY: target height " + target + ", legacy height " + (target + 1));
        cli("mark", "--store", store("a"), "--plan", plan.toString(), "--member", pubA);
        cli("mark", "--store", store("b"), "--plan", plan.toString(), "--member", pubB);

        AppChainSubsystem a2 = startNode("a", KEY_A, pubA, pubB, portA, portB);
        AppChainSubsystem b2 = startNode("b", KEY_B, pubA, pubB, portB, portA);
        awaitTrue("the legacy value finalizes on both over the network",
                () -> a2.tipHeight() > target && b2.tipHeight() > target);
        for (AppChainSubsystem node : List.of(a2, b2)) {
            AppBlock finalized = ledger(node).block(target + 1).orElseThrow();
            assertThat(AppBlockCodec.blockHash(finalized)).isEqualTo(AppBlockCodec.blockHash(legacy));
            assertThat(finalized.cert().scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
            assertThat(finalized.cert().view()).isGreaterThan(0);
        }

        // Restart both; the chain goes on past the legacy height with the usual bounds.
        closeAll();
        AppChainSubsystem a3 = startNode("a", KEY_A, pubA, pubB, portA, portB);
        AppChainSubsystem b3 = startNode("b", KEY_B, pubA, pubB, portB, portA);
        awaitTrue("connected again", () -> connected(a3) && connected(b3));
        a3.submit("t", "after".getBytes(StandardCharsets.UTF_8));
        awaitTrue("a block after the legacy height", () -> a3.tipHeight() > target + 1
                && b3.tipHeight() == a3.tipHeight());
        long tip = a3.tipHeight();
        assertThat(AppBlockCodec.blockHash(ledger(a3).block(tip).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(ledger(b3).block(tip).orElseThrow()));
    }

    // ------------------------------------------------------------------

    /** A valid block from A at {@code height} of exactly P bytes, with its executed state root. */
    private AppBlock maximalValueAt(AppChainSubsystem node, long height) throws Exception {
        Object engine = engine(node);
        Field contextField = engine.getClass().getDeclaredField("consensusContextProvider");
        contextField.setAccessible(true);
        @SuppressWarnings("unchecked")
        byte[] context = ((LongFunction<byte[]>) contextField.get(engine)).apply(height);
        Object store = ledger(node);
        AppBlock parent = ledger(node).block(height - 1).orElseThrow();
        byte[] prevHash = AppBlockCodec.blockHash(parent);
        long proposalBytes = BLOCK_MAX_BYTES - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        long timestamp = Math.max(System.currentTimeMillis(), parent.timestamp());
        List<AppMessage> messages = new ArrayList<>();
        // Every message stays within max-message-bytes (64 KiB).
        for (int index = 0; index < 10; index++) {
            messages.add(signed(KEY_A, "t", 1_000 + index, new byte[60_000]));
        }
        int padding = 50_000;
        for (int attempt = 0; attempt < 8; attempt++) {
            List<AppMessage> all = new ArrayList<>(messages);
            all.add(signed(KEY_A, "t", 1_010, new byte[padding]));
            AppBlock probe = block(height, context, prevHash, parent, timestamp, all, new byte[32]);
            long size = AppBlockCodec.serialize(probe).length;
            if (size == proposalBytes) {
                assertThat(padding).isLessThanOrEqualTo(AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES);
                Method apply = engine.getClass().getDeclaredMethod("applyBlock", AppBlock.class);
                apply.setAccessible(true);
                Object applied = apply.invoke(engine, probe);
                try {
                    Field result = applied.getClass().getDeclaredField("block");
                    result.setAccessible(true);
                    byte[] root = ((AppBlock) result.get(applied)).stateRoot();
                    return block(height, context, prevHash, parent, timestamp, all, root);
                } finally {
                    ((AutoCloseable) applied).close();
                }
            }
            padding += Math.toIntExact(proposalBytes - size);
        }
        throw new AssertionError("could not size the legacy block " + store);
    }

    private static AppBlock block(long height, byte[] context, byte[] prevHash, AppBlock parent, long timestamp,
                                  List<AppMessage> messages, byte[] root) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN_ID, height, context, 0, prevHash, parent.l1Slot(),
                parent.l1BlockHash(), timestamp, AppBlockCodec.messagesRoot(messages), root, messages,
                KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A), new byte[0], FinalityCert.empty());
    }

    /**
     * What the old build leaves: both prepared the value in view 0 (each holds its prepare lock), hold its prepared
     * certificate and bytes, and signed a view-0 commit for it. The
     * old build writes no cutover marker, so the genesis marker this build wrote is removed.
     */
    private void writeOldBuildRecords(String name, AppBlock legacy) throws Exception {
        java.nio.file.Files.delete(Path.of(store(name) + ".cutover.json"));
        Class<?> qcClass = Class.forName(
                "org.yanoproject.x.framework.runtime.appchain.CertifiedConsensusCodec$QuorumCertificate");
        Class<?> phaseClass = Class.forName(
                "org.yanoproject.x.framework.runtime.appchain.CertifiedConsensusCodec$Phase");
        Class<?> codec = Class.forName("org.yanoproject.x.framework.runtime.appchain.CertifiedConsensusCodec");
        Object prepare = Enum.valueOf(phaseClass.asSubclass(Enum.class), "PREPARE");
        byte[] hash = AppBlockCodec.blockHash(legacy);
        byte[] valueHash = AppBlockCodec.valueHash(legacy);
        Method signingDigest = codec.getDeclaredMethod("signingDigest", phaseClass, long.class, long.class,
                byte[].class, byte[].class, byte[].class);
        signingDigest.setAccessible(true);
        byte[] digest = (byte[]) signingDigest.invoke(null, prepare, legacy.height(), 0L,
                legacy.consensusContextDigest(), hash, valueHash);
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (byte[] key : List.of(KEY_A, KEY_B)) {
            AppMessageSigner signer = signer(HexUtil.encodeHexString(key));
            signatures.add(new FinalityCert.Signature(signer.publicKey(), signer.sign(digest)));
        }
        var constructor = qcClass.getDeclaredConstructor(phaseClass, long.class, long.class, byte[].class,
                byte[].class, byte[].class, List.class);
        constructor.setAccessible(true);
        Object qc = constructor.newInstance(prepare, legacy.height(), 0L, legacy.consensusContextDigest(), hash,
                valueHash, signatures);
        Method encodeQc = codec.getDeclaredMethod("encodeQc", qcClass);
        encodeQc.setAccessible(true);
        byte[] encodedQc = (byte[]) encodeQc.invoke(null, qc);
        // Raw meta writes, as the old build's synchronous puts left them.
        RocksDB.loadLibrary();
        try (var options = new org.rocksdb.DBOptions();
             var columnOptions = new org.rocksdb.ColumnFamilyOptions()) {
            List<org.rocksdb.ColumnFamilyDescriptor> descriptors = new ArrayList<>();
            for (byte[] family : RocksDB.listColumnFamilies(new org.rocksdb.Options(), store(name))) {
                descriptors.add(new org.rocksdb.ColumnFamilyDescriptor(family, columnOptions));
            }
            List<org.rocksdb.ColumnFamilyHandle> handles = new ArrayList<>();
            try (RocksDB db = RocksDB.open(options, store(name), descriptors, handles)) {
                org.rocksdb.ColumnFamilyHandle meta = null;
                for (int index = 0; index < descriptors.size(); index++) {
                    if ("app_meta".equals(new String(descriptors.get(index).getName(), StandardCharsets.UTF_8))) {
                        meta = handles.get(index);
                    }
                }
                long height = legacy.height();
                db.put(meta, key("consensus_highest_prepared_" + height), encodedQc);
                db.put(meta, key("consensus_prepared_value_" + height), AppBlockCodec.serialize(legacy));
                db.put(meta, key("consensus_commit_vote_" + height + "_0"), hash);
                // Each member's prepare lock for the value in view 0 (vote_lock_<h>, vote_lock_view_<h>).
                db.put(meta, key("vote_lock_" + height), hash);
                db.put(meta, key("vote_lock_view_" + height), java.nio.ByteBuffer.allocate(8).putLong(0).array());
                handles.forEach(org.rocksdb.ColumnFamilyHandle::close);
            }
        }
    }

    private static byte[] key(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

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
        subsystems.forEach(AppLedgerRuntime::close);
        subsystems.clear();
        servers.forEach(NodeServer::shutdown);
        servers.clear();
    }

    private static Object engine(AppChainSubsystem node) throws Exception {
        Field field = AppLedgerRuntime.class.getDeclaredField("engine");
        field.setAccessible(true);
        return field.get(node);
    }

    private static org.yanoproject.x.framework.runtime.appchain.AppLedgerStore ledger(AppChainSubsystem node)
            throws Exception {
        Field field = AppLedgerRuntime.class.getDeclaredField("ledger");
        field.setAccessible(true);
        return (org.yanoproject.x.framework.runtime.appchain.AppLedgerStore) field.get(node);
    }

    private AppChainSubsystem startNode(String name, byte[] signingKey, String pubA, String pubB, int serverPort,
                                        int peerPort) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(Set.of(pubA, pubB))
                .peers(List.of(new AppChainConfig.AppPeer("localhost", peerPort)))
                .proposerKeyHex(pubA)
                .threshold(2)
                .blockIntervalMs(300)
                .maxBlockMessages(100)
                .blockMaxBytes(BLOCK_MAX_BYTES)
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

    private static AppMessage signed(byte[] seedKey, String topic, long seq, byte[] payload) {
        AppMessageSigner signer = signer(HexUtil.encodeHexString(seedKey));
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN_ID, topic, signer.publicKey(), seq, expiresAt, payload);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN_ID, topic, signer.publicKey(), seq, expiresAt, payload))
                .chainId(CHAIN_ID)
                .topic(topic)
                .sender(signer.publicKey())
                .senderSeq(seq)
                .expiresAt(expiresAt)
                .body(payload)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(signer.sign(signedBody))
                .build();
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
