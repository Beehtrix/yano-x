package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.commitBlock;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.metaPutBytes;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;

/**
 * The startup tip check (ADR-068 D6) verifies the tip header's consensus context against the context of
 * its height, then the certificate at its certifying view against the membership of that height, and
 * rejects the whole certificate on any invalid, duplicate or non-member signature.
 *
 * <p>The tip is real: a 2-of-3 group (A, B, C), with A and B running, finalizes it. A's store is then
 * rotated to A alone from tip + 1, as a membership rotation persists it.
 */
@Timeout(120)
class AppChainTipCertificateViewTest {
    private static final Logger log = LoggerFactory.getLogger(AppChainTipCertificateViewTest.class);
    private static final String CHAIN_ID = "tip-cert-view";
    private static final long MAGIC = 42;
    private static final byte[] KEY_A = seed(161);
    private static final byte[] KEY_B = seed(162);
    private static final byte[] KEY_C = seed(163);
    private static final byte[] OUTSIDER = seed(164);
    private static final String MEMBER_A = publicKey(KEY_A);
    private static final Set<String> MEMBERS = Set.of(MEMBER_A, publicKey(KEY_B), publicKey(KEY_C));
    private static final String REFUSED = "invalid, duplicate or non-member signature";

    @TempDir
    static Path clusterDir;
    @TempDir
    Path tempDir;

    private static Path finalizedStoreA;
    private static long tip;
    private static StateCommitmentIdentity identity;

    private Path base;

    @BeforeAll
    static void finalizeTipOnATwoOfThreeGroup() throws Exception {
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        Path baseA = clusterDir.resolve("a");
        Path baseB = clusterDir.resolve("b");
        List<NodeServer> servers = new ArrayList<>();
        AppChainSubsystem nodeA = subsystem(KEY_A, List.of(peer(portB), peer(portC)), baseA);
        AppChainSubsystem nodeB = subsystem(KEY_B, List.of(peer(portA), peer(portC)), baseB);
        try {
            servers.add(serve(nodeA, portA));
            servers.add(serve(nodeB, portB));
            nodeA.start();
            nodeB.start();
            nodeA.submit("t", "two-of-three".getBytes(StandardCharsets.UTF_8));
            awaitTrue("tip finalized by A and B", () -> nodeA.tipHeight() >= 1 && nodeB.tipHeight() >= 1);
            tip = nodeA.tipHeight();
            identity = nodeA.stateCommitmentIdentity().orElseThrow();
        } finally {
            nodeA.close();
            nodeB.close();
            for (NodeServer server : servers) {
                try {
                    server.shutdown();
                } catch (Exception ignored) {
                }
            }
        }
        finalizedStoreA = baseA;
    }

    /** A fresh copy of A's store, rotated to A alone (threshold 1) from tip + 1. */
    @BeforeEach
    void copyAndRotate() throws IOException {
        base = tempDir.resolve("a");
        copyDir(finalizedStoreA, base);
        writeEpochs("0|2|" + String.join(",", MEMBERS) + ";" + (tip + 1) + "|1|" + MEMBER_A);
    }

    @Test
    void startsOnATipCertifiedInALaterViewByMembersRotatedOutAfterIt() {
        AppBlock stored = rewriteTip(1, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed)), 1);
        AppChainSubsystem restarted = subsystem(KEY_A, List.of(), base);
        try {
            restarted.start();
            assertThat(restarted.tipHeight()).isEqualTo(tip);
            // Under today's membership (A alone, threshold 1) B would be a non-member.
            assertThat(restarted.members()).containsExactly(MEMBER_A);
            FinalityCert cert = restarted.block(tip).orElseThrow().cert();
            assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
            assertThat(cert.view()).isEqualTo(stored.view() + 1);
            assertThat(cert.signatures()).hasSize(2);
        } finally {
            restarted.close();
        }
    }

    @Test
    void refusesATipWhoseHeaderContextIsNotTheContextOfItsHeight() throws IOException {
        // History now says the tip's height was certified by A, B and C at threshold 3: the header,
        // produced under threshold 2, does not carry that context, though three valid members sign.
        writeEpochs("0|3|" + String.join(",", MEMBERS) + ";" + (tip + 1) + "|1|" + MEMBER_A);
        rewriteTip(0, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed), sign(KEY_C, signed)), 0);
        assertRefused("consensus context differs");
    }

    @Test
    void refusesATipWhoseHeightHasNoValidQuorumInTheRetainedHistory() throws IOException {
        // Three members at threshold 1: two quorums need not intersect, so no context exists there.
        writeEpochs("0|1|" + String.join(",", MEMBERS) + ";" + (tip + 1) + "|1|" + MEMBER_A);
        assertRefused("consensus context at the tip height cannot be computed");
        assertRefused("corrupt or tampered ledger");
    }

    @Test
    void refusesSignaturesOfAnotherViewThanTheCertificateClaims() {
        rewriteTip(1, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed)), 0);
        assertRefused(REFUSED);
    }

    @Test
    void refusesANonMemberSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed), sign(OUTSIDER, signed)), 0);
        assertRefused(REFUSED);
    }

    @Test
    void refusesADuplicateSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed), sign(KEY_A, signed)), 0);
        assertRefused(REFUSED);
    }

    @Test
    void refusesAnInvalidSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> {
            List<FinalityCert.Signature> signatures = new ArrayList<>(List.of(sign(KEY_A, signed),
                    sign(KEY_B, signed)));
            byte[] forged = sign(KEY_C, signed).signature();
            forged[0] ^= 1;
            signatures.add(new FinalityCert.Signature(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_C), forged));
            return signatures;
        }, 0);
        assertRefused(REFUSED);
    }

    private void assertRefused(String reason) {
        AppChainSubsystem refused = subsystem(KEY_A, List.of(), base);
        try {
            assertThatThrownBy(refused::start).hasStackTraceContaining(reason);
        } finally {
            refused.close();
        }
    }

    private void writeEpochs(String encoded) {
        AppLedgerStore store = openStore(base.resolve(CHAIN_ID).toString(), log, identity);
        try {
            metaPutBytes(store, "member_epochs", encoded.getBytes(StandardCharsets.UTF_8));
        } finally {
            store.close();
        }
    }

    /**
     * Re-certifies the stored tip at {@code header view + certifyingViewOffset} with the given signatures,
     * signed over the commit digest of {@code header view + signedViewOffset}. The header is unchanged.
     */
    private AppBlock rewriteTip(long certifyingViewOffset, Function<byte[], List<FinalityCert.Signature>> signatures,
                                long signedViewOffset) {
        AppLedgerStore store = openStore(base.resolve(CHAIN_ID).toString(), log, identity);
        try {
            AppBlock block = store.block(tip).orElseThrow();
            byte[] digest = ConsensusDigests.commit(block, block.view() + signedViewOffset);
            AppBlock recertified = block.withCert(FinalityCert.of(block.view(), block.view() + certifyingViewOffset,
                    signatures.apply(digest)));
            byte[] hash = AppBlockCodec.blockHash(recertified);
            assertThat(hash).isEqualTo(AppBlockCodec.blockHash(block));
            try (WriteBatch batch = new WriteBatch()) {
                commitBlock(store, recertified, hash, block.stateRoot(), batch);
            }
            return recertified;
        } finally {
            store.close();
        }
    }

    private static FinalityCert.Signature sign(byte[] key, byte[] digest) {
        return new FinalityCert.Signature(KeyGenUtil.getPublicKeyFromPrivateKey(key),
                CryptoConfiguration.INSTANCE.getSigningProvider().sign(digest, key));
    }

    private static AppChainSubsystem subsystem(byte[] key, List<AppChainConfig.AppPeer> peers, Path ledgerBase) {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(key))
                .memberKeysHex(MEMBERS)
                .peers(peers)
                .proposerKeyHex(MEMBER_A)
                .threshold(2)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        return new AppChainSubsystem(config, MAGIC, null, null, ledgerBase.toString(), null, log);
    }

    private static NodeServer serve(AppChainSubsystem subsystem, int port) throws InterruptedException {
        NodeServer server = new NodeServer(port,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new MinimalChainState(), null, null, subsystem.serverAgentFactories());
        Thread thread = new Thread(server::start);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        return server;
    }

    private static void copyDir(Path source, Path target) throws IOException {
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

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static AppChainConfig.AppPeer peer(int port) {
        return new AppChainConfig.AppPeer("localhost", port);
    }

    private static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String publicKey(byte[] seed) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static final class MinimalChainState implements ChainState {
        @Override public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) { }
        @Override public byte[] getBlock(byte[] blockHash) { return null; }
        @Override public boolean hasBlock(byte[] blockHash) { return false; }
        @Override public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] header) { }
        @Override public byte[] getBlockHeader(byte[] blockHash) { return null; }
        @Override public byte[] getBlockByNumber(Long blockNumber) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long blockNumber) { return null; }
        @Override public Point findNextBlock(Point currentPoint) { return null; }
        @Override public Point findNextBlockHeader(Point currentPoint) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) { return List.of(); }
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
