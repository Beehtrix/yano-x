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
import org.yanoproject.x.client.MessageProofVerifier;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.proof.AppChainProofVerifier;
import org.yanoproject.x.framework.proof.OutcomeProofVerifier;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 T11 (proofs) on a real three-node cluster (N2N transport, fixed proposer {@code a}, threshold 2, MPF): every
 * node holds the same height, block bytes, state root, consensus profile, state commitment and capability manifest,
 * and every block carries a certificate of at least the threshold. Every node serves, for every finalized message,
 * a message-proof package that {@link MessageProofVerifier} accepts on the authenticated block entry, and an outcome
 * proof that {@link OutcomeProofVerifier} accepts, both under a root the caller takes from another node; the entry of
 * every block matches its header and its parent's root (I2, I3) on every node, including a member that caught up.
 */
@Timeout(240)
class BlockEntryProofClusterIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(BlockEntryProofClusterIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "entry-cluster";
    private static final byte[] KEY_A = seed(71);
    private static final byte[] KEY_B = seed(72);
    private static final byte[] KEY_C = seed(73);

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
    void everyNodeServesMessageAndOutcomeProofsOverTheBlockEntries() throws Exception {
        for (String name : List.of("a", "b", "c")) {
            ports.put(name, freePort());
        }
        startNode("a");
        startNode("b");
        awaitTrue("a and b connected", () -> connected(nodes.get("a")) && connected(nodes.get("b")));
        List<String> first = submit("first", 30);
        awaitTrue("the first messages finalize on a and b", () -> finalized(first, List.of("a", "b")));

        // A late member catches up the entries it never executed live.
        startNode("c");
        List<String> second = submit("second", 30);
        List<String> all = new ArrayList<>(first);
        all.addAll(second);
        awaitTrue("every message finalizes everywhere", () -> finalized(all, List.of("a", "b", "c")));
        awaitTrue("tips agree", this::tipsAgree);

        assertSameChainAndIdentity();
        assertEntries();
        assertProofs(all);
    }

    /** I2, I3 on every node: each entry equals its header, its parent's root and its outcome count. */
    private void assertEntries() {
        for (AppChainSubsystem node : nodes.values()) {
            long tip = node.tipHeight();
            for (long height = 1; height <= tip; height++) {
                AppBlock block = node.block(height).orElseThrow();
                // Entries are never changed: the tip holds each one as block H wrote it.
                var entry = FinalizedBlockMessageRootIndex.decode(node.stateValue(
                        FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow());
                assertThat(entry.messagesRoot()).isEqualTo(block.messagesRoot());
                assertThat(entry.messageCount()).isEqualTo(block.messages().size());
                assertThat(entry.timestampMs()).isEqualTo(block.timestamp());
                assertThat(entry.parentStateRoot()).isEqualTo(height == 1 ? new byte[32]
                        : node.block(height - 1).orElseThrow().stateRoot());
                long emitters = block.messages().stream()
                        .filter(message -> Emitter.TOPIC.equals(message.getTopic())).count();
                assertThat(entry.outcomeCount()).as("height %d", height).isEqualTo((int) emitters);
            }
        }
    }

    /**
     * Each message's package from every node, verified against the tip root and identity the caller reads from a
     * different node; each outcome likewise.
     */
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
                byte[] messageId = HexUtil.decodeHexString(id);
                var proofPackage = serving.messageProofPackage(messageId).orElseThrow();
                var result = MessageProofVerifier.verify(proofPackage, trust);
                assertThat(result.accepted()).as("message %s from a node, trusting another", id).isTrue();
                assertThat(result.messageRootStateBound()).isTrue();
                assertThat(result.finalityEvidence()).isIn(
                        ProofLabVocabulary.FinalityEvidence.AUTHENTICATED_BLOCK_RECORD,
                        ProofLabVocabulary.FinalityEvidence.BOTH);

                OutcomeProofLookup lookup = serving.outcomeProof(Emitter.ID, messageId, OptionalLong.empty(),
                        OptionalInt.empty(), tip);
                assertThat(lookup.status()).as("outcome of %s", id).isEqualTo(OutcomeProofLookup.Status.AVAILABLE);
                var verified = OutcomeProofVerifier.verifyFor(lookup.proof(),
                        OutcomeProofVerifier.Expected.of(Emitter.ID, messageId), root,
                        AppChainProofVerifier.MPF_BLAKE2B256_V1);
                assertThat(verified.valid()).as(verified.reason()).isTrue();
                assertThat(new String(verified.record().orElseThrow().body(), StandardCharsets.UTF_8))
                        .startsWith("done ");
            }
        }
    }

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

    /** Writes one key per message and emits one outcome per message, keyed by the message id. */
    static final class Emitter implements AppStateMachine {
        static final String ID = "entry-emitter";
        static final String TOPIC = "orders";

        @Override public String id() { return ID; }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                if (!TOPIC.equals(message.getTopic())) continue;
                writer.put(("order/" + HexUtil.encodeHexString(message.getMessageId()))
                        .getBytes(StandardCharsets.UTF_8), message.getBody());
                context.outcomes().emit(message.getMessageId(),
                        ("done " + new String(message.getBody(), StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private List<String> submit(String prefix, int count) {
        List<String> ids = new ArrayList<>();
        List<AppChainSubsystem> submitters = new ArrayList<>(nodes.values());
        for (int index = 0; index < count; index++) {
            AppChainSubsystem node = submitters.get(index % submitters.size());
            ids.add(node.submit(Emitter.TOPIC, (prefix + "-" + index).getBytes(StandardCharsets.UTF_8)));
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
        AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, new Emitter(),
                tempDir.resolve("ledger-" + name).toString(), log);
        nodes.put(name, node);
        NodeServer server = new NodeServer(ports.get(name),
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new InMemoryChainState(), null, null, node.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "entry-cluster-" + name);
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
