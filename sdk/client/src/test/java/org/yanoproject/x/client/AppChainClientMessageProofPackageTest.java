package org.yanoproject.x.client;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 D4: {@link AppChainClient#messageProofPackage} composes a message's proof from the node's compact path and
 * the proof of its block's entry (a real MPF proof here), and {@link MessageProofVerifier} decides. A node without the
 * message answers empty; a node whose entry commits another messages root is not accepted.
 */
@Timeout(30)
class AppChainClientMessageProofPackageTest {
    private static final byte[] MESSAGE = filled(0x11);
    private static final byte[] GENESIS = filled(0x11);
    private static final long BLOCK = 7;
    private static final long TIP = 42;

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void aFinalizedMessageVerifiesAgainstTheTrustedRootAndAnUnknownOneIsEmpty() throws Exception {
        Node node = new Node(MESSAGE);
        start(node);
        AppChainClient client = AppChainClient.builder(baseUrl()).chainId("c1").build();

        var proofPackage = client.messageProofPackage(MESSAGE).orElseThrow();
        var accepted = MessageProofVerifier.verify(proofPackage, trust(node.root));
        assertThat(accepted.accepted()).isTrue();
        assertThat(accepted.messageRootStateBound()).isTrue();
        assertThat(MessageProofVerifier.verify(proofPackage, trust(filled(0x99))).accepted()).isFalse();

        assertThat(client.messageProofPackage(filled(0x12))).isEmpty();
    }

    @Test
    void anEntryForAnotherMessagesRootIsNotAccepted() throws Exception {
        Node node = new Node(filled(0x13)); // the entry commits a block holding another message
        start(node);
        AppChainClient client = AppChainClient.builder(baseUrl()).chainId("c1").build();
        var result = MessageProofVerifier.verify(client.messageProofPackage(MESSAGE).orElseThrow(), trust(node.root));
        assertThat(result.messageIncluded()).isTrue();
        assertThat(result.messageRootStateBound()).isFalse();
        assertThat(result.accepted()).isFalse();
    }

    private static MessageProofVerifier.TrustContext trust(byte[] root) {
        return new MessageProofVerifier.TrustContext("c1",
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, GENESIS), TIP, root, null,
                ProofLabVocabulary.TrustLevel.CALLER_PINNED_ROOT, null);
    }

    /** A node whose block {@link #BLOCK} holds {@link #MESSAGE}, and whose entry commits {@code entryMessagesRoot}. */
    static final class Node {
        final byte[] root;
        final String inclusion;
        final String entryProof;
        final byte[] entryKey = FinalizedBlockMessageRootIndex.blockKey(BLOCK);

        Node(byte[] entryMessagesRoot) {
            byte[] entry = new FinalizedBlockMessageRootIndex.BlockRecord(entryMessagesRoot, 1, new byte[32], 0,
                    1_000L, filled(0x44)).canonicalBytes();
            MpfTrie trie = new MpfTrie(new MapNodeStore());
            trie.put(entryKey, entry);
            trie.put("filler".getBytes(StandardCharsets.UTF_8), new byte[] {1});
            root = trie.getRootHash();
            inclusion = """
                    {"schemaVersion":1,"treeId":"binary-merkle-blake2b256-v1","chainId":"c1","blockHeight":%d,
                     "blockHash":"%s","messagesRoot":"%s","messageId":"%s","messageIndex":0,"leafCount":1,
                     "siblings":[]}""".formatted(BLOCK, "22".repeat(32), Hex.encode(MESSAGE), Hex.encode(MESSAGE));
            entryProof = envelope(Hex.encode(entryKey), Hex.encode(root),
                    Hex.encode(trie.getProofWire(entryKey).orElseThrow()), Hex.encode(entry));
        }
    }

    static String envelope(String key, String root, String wire, String value) {
        ProofVerifier.ProfileMetadata profile = ProofVerifier.profileMetadata(
                ProofVerifier.MPF_BLAKE2B256_V1).orElseThrow();
        String blockHash = "22".repeat(32);
        return """
                {"key":"%s","chainId":"c1","stateRoot":"%s","proofWireHex":"%s",
                 "valueHex":"%s","finalizedAtHeight":%d,"committedHeight":%d,"proofSchemaVersion":1,"schemaVersion":1,
                 "profile":"%s","backend":"%s","commitmentFormatId":"%s",
                 "formatFingerprint":"%s","genesisId":"%s",
                 "proofEncodingId":"%s","nativeVersioning":%s,"physicalDelete":%s,
                 "version":%d,"oldestProvableHeight":2,"presence":"PRESENT","blockHash":"%s",
                 "block":{"version":3,"height":%d,"prevHash":"%s","l1Slot":0,
                   "l1BlockHash":"","timestamp":1,"messagesRoot":"%s",
                   "stateRoot":"%s","blockHash":"%s","view":0,
                   "consensusContextDigest":"%s","proposer":"%s","justificationDigest":"%s"},
                 "finalityCertificate":{"scheme":0,"signatures":[
                   {"signer":"%s","signature":"%s"}]}}
                """.formatted(key, root, wire, value, BLOCK, TIP, profile.id(), profile.backend(),
                profile.commitmentFormatId(), profile.formatFingerprintHex(), Hex.encode(GENESIS),
                profile.proofEncodingId(), profile.nativeVersioning(), profile.physicalDelete(), TIP, blockHash,
                TIP, "00".repeat(32), "33".repeat(32), root, blockHash,
                "66".repeat(32), "77".repeat(32), "88".repeat(32), "44".repeat(32), "55".repeat(64));
    }

    private void start(Node node) throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/v1/app-chain/chains/c1", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/messages/" + Hex.encode(MESSAGE) + "/proof")) {
                respond(exchange, 200, node.inclusion);
            } else if (path.endsWith("/state/proof/" + Hex.encode(node.entryKey))) {
                respond(exchange, 200, node.entryProof);
            } else {
                respond(exchange, 404, "{\"error\":\"not found\"}");
            }
        });
        server.start();
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/api/v1";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] hash) { return nodes.get(Hex.encode(hash)); }

        @Override public void put(byte[] hash, byte[] bytes) { nodes.put(Hex.encode(hash), bytes); }

        @Override public void delete(byte[] hash) { nodes.remove(Hex.encode(hash)); }
    }
}
