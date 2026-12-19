package org.yanoproject.x.framework.rest;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateIntegrityReport;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AppChainProofResourceTest {

    @Test
    void statusUsesAnExplicitNativeSafeCapabilityManifestView() {
        AppCapabilityManifest manifest = AppCapabilityManifest.builder("demo", "1.0.0")
                .crossCutting(new AppCapabilityManifest.CrossCutting(
                        "capability", "1", true, "config", Map.of("mode", "test"),
                        AppCapabilityManifest.Origin.RUNTIME_CONFIGURED))
                .build();
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "status" -> Map.of("capabilityManifest", manifest);
                    case "stateCommitmentIdentity" -> Optional.empty();
                    case "toString" -> "manifest-status-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });

        Map<?, ?> status = (Map<?, ?>) new AppChainResource.ChainScopedResource(gateway)
                .status().getEntity();
        Object manifestView = status.get("capabilityManifest");
        assertFalse(manifestView instanceof AppCapabilityManifest);
        Map<?, ?> manifestMap = (Map<?, ?>) manifestView;
        assertEquals("demo", manifestMap.get("applicationId"));
        assertEquals("capability", ((Map<?, ?>) ((List<?>) manifestMap.get("crossCutting"))
                .getFirst()).get("capabilityId"));
    }

    @Test
    void statusCommitmentViewKeepsTheMpfNodeCacheCountersAndProofPruningStatus() {
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, filled(0x22, 32));
        byte[] root = filled(0x41, 32);
        Map<String, Object> nodeCache = Map.of("enabled", true, "maxBytes", 268_435_456L,
                "bytes", 4_096L, "entries", 12L, "hits", 90L, "misses", 10L, "hitRate", 0.9d,
                "evictions", 3L, "admitted", 15L, "clears", 0L);
        Map<String, Object> proofPruning = Map.of("enabled", true, "degraded", false,
                "deferred", "IllegalStateException: the anchor confirmation journal is unreadable");
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "status" -> Map.of("stateCommitment",
                            Map.of("profile", "mpf-blake2b256-v1", "mpfNodeCache", nodeCache,
                                    "proofPruning", proofPruning));
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "tipHeight" -> 7L;
                    case "stateRoot" -> root;
                    case "oldestProvableHeight" -> 3L;
                    case "toString" -> "node-cache-status-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });

        Map<?, ?> status = (Map<?, ?>) new AppChainResource.ChainScopedResource(gateway)
                .status().getEntity();
        Map<?, ?> commitment = (Map<?, ?>) status.get("stateCommitment");
        assertEquals("mpf-blake2b256-v1", commitment.get("profile"));
        assertEquals(7L, commitment.get("version"));
        assertEquals(HexUtil.encodeHexString(root), commitment.get("stateRoot"));
        assertEquals(3L, commitment.get("oldestProvableHeight"));
        assertEquals(HexUtil.encodeHexString(identity.digest()), commitment.get("generationId"));
        assertEquals(nodeCache, commitment.get("mpfNodeCache"));
        assertEquals(proofPruning, commitment.get("proofPruning"));
    }

    @Test
    void profileTaggedProofBindsCommitmentBlockCertificateAndOperationsViews() {
        byte[] root = filled(0x41, 32);
        byte[] key = new byte[]{0x0a};
        byte[] value = new byte[]{0x0b};
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, filled(0x22, 32));
        StateSnapshot snapshot = new StateSnapshot(identity, 4, root);
        StateProof stateProof = new StateProof(snapshot, key, value,
                StateProof.Presence.PRESENT,
                identity.profile().proofEncodingId(), new byte[]{(byte) 0x80});
        FinalityCert certificate = new FinalityCert(FinalityCert.SCHEME_ED25519,
                List.of(new FinalityCert.Signature(new byte[32], new byte[64])));
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "chain-a", 4,
                filled(0x10, 32), 0, new byte[0], 1234,
                new byte[32], root, List.of(), new byte[32], certificate);
        StateProofEnvelope envelope = new StateProofEnvelope(
                StateProofEnvelope.PROOF_SCHEMA_VERSION, "chain-a",
                AppBlockCodec.blockHash(block), stateProof, certificate);
        StateIntegrityReport integrity = new StateIntegrityReport(
                identity, 4, root, true, "head agrees");
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "chainId" -> "chain-a";
                    case "tipHeight" -> 4L;
                    case "stateRoot" -> root;
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "stateProofEnvelope", "stateProofEnvelopeAtHeight" -> Optional.of(envelope);
                    case "block" -> Optional.of(block);
                    case "messageHeight" -> Optional.empty();
                    case "oldestProvableHeight" -> 2L;
                    case "stateIntegrity" -> Optional.of(integrity);
                    case "toString" -> "profile-proof-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });
        AppChainResource.ChainScopedResource resource =
                new AppChainResource.ChainScopedResource(gateway);

        Response response = resource.stateProof("0a", "4");
        assertEquals(200, response.getStatus());
        Map<?, ?> proof = (Map<?, ?>) response.getEntity();
        assertEquals("mpf-blake2b256-v1", proof.get("profile"));
        assertEquals("mpf", proof.get("backend"));
        assertEquals(4L, proof.get("version"));
        assertEquals("PRESENT", proof.get("presence"));
        assertEquals("22".repeat(32), proof.get("genesisId"));
        assertEquals(2L, proof.get("oldestProvableHeight"));
        assertEquals(4L, ((Map<?, ?>) proof.get("block")).get("height"));
        Map<?, ?> header = (Map<?, ?>) proof.get("block");
        assertEquals(block.view(), header.get("view"));
        assertEquals(HexUtil.encodeHexString(block.consensusContextDigest()), header.get("consensusContextDigest"));
        assertEquals(HexUtil.encodeHexString(block.proposer()), header.get("proposer"));
        assertEquals(64, ((String) header.get("justificationDigest")).length());
        assertEquals(1, ((List<?>) ((Map<?, ?>) proof.get("finalityCertificate"))
                .get("signatures")).size());

        Map<?, ?> entry = (Map<?, ?>) resource.stateEntry("0a", "4").getEntity();
        assertFalse(entry.containsKey("proofWireHex"));
        assertEquals("PRESENT", entry.get("presence"));
        Map<?, ?> identityView = (Map<?, ?>) resource.stateIdentity().getEntity();
        assertEquals("mpf-blake2b256-v1", identityView.get("profile"));
        assertEquals(4L, identityView.get("version"));
        assertEquals(2L, ((Map<?, ?>) resource.oldestProvableHeight().getEntity())
                .get("oldestProvableHeight"));
        assertEquals(true, ((Map<?, ?>) resource.stateIntegrity().getEntity()).get("valid"));

        WebApplicationException invalidHeight = assertThrows(WebApplicationException.class,
                () -> resource.stateProof("0a", "not-a-height"));
        assertEquals(400, invalidHeight.getResponse().getStatus());
    }

    @Test
    void certificateViewIsShownOnlyForACertificateOfALaterView() {
        // ADR-068 D8: scheme-0 JSON is unchanged; scheme 1 adds "view"; block JSON adds "certifiedView".
        for (long certifyingView : List.of(2L, 5L)) {
            byte[] root = filled(0x41, 32);
            StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                    StateCommitmentProfiles.MPF, filled(0x22, 32));
            StateProof stateProof = new StateProof(new StateSnapshot(identity, 4, root), new byte[]{0x0a},
                    new byte[]{0x0b}, StateProof.Presence.PRESENT, identity.profile().proofEncodingId(),
                    new byte[]{(byte) 0x80});
            FinalityCert certificate = FinalityCert.of(2, certifyingView,
                    List.of(new FinalityCert.Signature(new byte[32], new byte[64])));
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "chain-a", 4, filled(0x33, 32), 2,
                    filled(0x10, 32), 0, new byte[0], 1234, new byte[32], root, List.of(), filled(0x44, 32),
                    new byte[]{1}, certificate);
            StateProofEnvelope envelope = new StateProofEnvelope(StateProofEnvelope.PROOF_SCHEMA_VERSION,
                    "chain-a", AppBlockCodec.blockHash(block), stateProof, certificate);
            AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                    AppChainGateway.class.getClassLoader(), new Class<?>[]{AppChainGateway.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "chainId" -> "chain-a";
                        case "tipHeight" -> 4L;
                        case "stateRoot" -> root;
                        case "stateCommitmentIdentity" -> Optional.of(identity);
                        case "stateProofEnvelope", "stateProofEnvelopeAtHeight" -> Optional.of(envelope);
                        case "block" -> Optional.of(block);
                        case "messageHeight" -> Optional.empty();
                        case "oldestProvableHeight" -> 2L;
                        case "toString" -> "certified-view-gateway";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == arguments[0];
                        default -> defaultValue(method.getReturnType());
                    });
            var resource = new AppChainResource.ChainScopedResource(gateway);

            Map<?, ?> proof = (Map<?, ?>) resource.stateProof("0a", "4").getEntity();
            Map<?, ?> certificateView = (Map<?, ?>) proof.get("finalityCertificate");
            Map<?, ?> header = (Map<?, ?>) proof.get("block");
            assertEquals(2L, header.get("view"));
            assertEquals(HexUtil.encodeHexString(filled(0x44, 32)), header.get("proposer"));
            if (certifyingView == 2L) {
                assertEquals(List.of("scheme", "signatures"), List.copyOf(certificateView.keySet()));
                assertEquals(0, certificateView.get("scheme"));
            } else {
                assertEquals(List.of("scheme", "view", "signatures"), List.copyOf(certificateView.keySet()));
                assertEquals(1, certificateView.get("scheme"));
                assertEquals(certifyingView, certificateView.get("view"));
            }
            Map<?, ?> blockView = (Map<?, ?>) resource.block(4).getEntity();
            assertEquals(certifyingView, blockView.get("certifiedView"));
            assertEquals(HexUtil.encodeHexString(filled(0x44, 32)), blockView.get("proposer"));
        }
    }

    @Test
    void snapshotResponseUsesCapturedBlockRootEvenWhenLiveTipHasAdvanced() {
        byte[] capturedRoot = filled(0x61, 32);
        byte[] newerRoot = filled(0x62, 32);
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.CLASSIC_JMT, filled(0x20, 32));
        AppBlock captured = new AppBlock(AppBlock.BLOCK_VERSION, "chain-a", 4,
                new byte[32], 0, new byte[0], 1234, new byte[32], capturedRoot,
                List.of(), new byte[32], FinalityCert.empty());
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "chainId" -> "chain-a";
                    case "snapshot" -> 4L;
                    case "block" -> Optional.of(captured);
                    case "stateRoot" -> newerRoot;
                    case "stateCommitmentIdentity" -> Optional.of(identity);
                    case "oldestProvableHeight" -> 2L;
                    case "toString" -> "snapshot-proof-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });
        AppChainResource.ChainScopedResource resource =
                new AppChainResource.ChainScopedResource(gateway);

        Response response = resource.snapshot(
                new AppChainResource.ChainScopedResource.SnapshotRequest("/snapshot-4"));

        assertEquals(200, response.getStatus());
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertEquals("61".repeat(32), body.get("stateRoot"));
        assertEquals("61".repeat(32),
                ((Map<?, ?>) body.get("stateCommitment")).get("stateRoot"));
    }

    @Test
    void proofVerificationPostIsAuthorizedAsReadOnly() throws NoSuchMethodException {
        AppChainAccess unscopedAccess = AppChainResource.class
                .getMethod("verifyProof",
                        AppChainResource.ChainScopedResource.ProofVerificationRequest.class)
                .getAnnotation(AppChainAccess.class);
        AppChainAccess scopedAccess = AppChainResource.ChainScopedResource.class
                .getMethod("verifyProof",
                        AppChainResource.ChainScopedResource.ProofVerificationRequest.class)
                .getAnnotation(AppChainAccess.class);

        assertEquals(AppChainAccess.Level.READ, unscopedAccess.value());
        assertEquals(AppChainAccess.Level.READ, scopedAccess.value());
        assertEquals(AppChainAccess.Level.PRIVILEGED, AppChainResource.class
                .getMethod("stateIntegrity")
                .getAnnotation(AppChainAccess.class).value());
        assertEquals(AppChainAccess.Level.PRIVILEGED,
                AppChainResource.ChainScopedResource.class
                        .getMethod("stateIntegrity")
                        .getAnnotation(AppChainAccess.class).value());
    }

    @Test
    void verifiesBoundedInclusionAndRejectsMalformedRequests() {
        MapNodeStore store = new MapNodeStore();
        MpfTrie trie = new MpfTrie(store);
        byte[] key = "order-1".getBytes(StandardCharsets.UTF_8);
        byte[] value = "approved".getBytes(StandardCharsets.UTF_8);
        trie.put(key, value);
        byte[] root = trie.getRootHash();
        byte[] wire = trie.getProofWire(key).orElseThrow();
        AppChainResource.ChainScopedResource resource =
                new AppChainResource.ChainScopedResource(
                        gateway());

        Response valid = resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "inclusion", StateCommitmentProfiles.MPF.id(), "PRESENT",
                        HexUtil.encodeHexString(root),
                        HexUtil.encodeHexString(key), HexUtil.encodeHexString(value),
                        HexUtil.encodeHexString(wire)));
        assertEquals(200, valid.getStatus());
        assertEquals(true, ((Map<?, ?>) valid.getEntity()).get("valid"));

        Response wrongRoot = resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "inclusion", StateCommitmentProfiles.MPF.id(), "PRESENT",
                        "00".repeat(32), HexUtil.encodeHexString(key),
                        HexUtil.encodeHexString(value), HexUtil.encodeHexString(wire)));
        assertEquals(200, wrongRoot.getStatus());
        assertEquals(false, ((Map<?, ?>) wrongRoot.getEntity()).get("valid"));

        assertEquals(400, resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "unknown", StateCommitmentProfiles.MPF.id(), "PRESENT",
                        "00".repeat(32), "00", null, "00")).getStatus());
        assertEquals(400, resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "exclusion", null, "ABSENT",
                        "00".repeat(32), "00", null, "00")).getStatus());
        assertEquals(400, resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "exclusion", StateCommitmentProfiles.MPF.id(), null,
                        "00".repeat(32), "00", null, "00")).getStatus());
        assertEquals(413, resource.verifyProof(
                new AppChainResource.ChainScopedResource.ProofVerificationRequest(
                        "exclusion", StateCommitmentProfiles.MPF.id(), "ABSENT",
                        "00".repeat(32), "00", null,
                        "00".repeat(1024 * 1024 + 1))).getStatus());
    }

    @Test
    void latestAnchorCommitmentPreservesRootProvenance() {
        AppAnchorCommitment commitment = new AppAnchorCommitment(
                "chain-a", "metadata", 12, filled(0xaa, 32), filled(0xbb, 32),
                "cc".repeat(32), 1234);
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "latestAnchorCommitment" -> Optional.of(commitment);
                    case "toString" -> "anchor-proof-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });
        AppChainResource.ChainScopedResource resource =
                new AppChainResource.ChainScopedResource(gateway);

        Response response = resource.latestAnchorCommitment();

        assertEquals(200, response.getStatus());
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertEquals(12L, body.get("anchoredHeight"));
        assertEquals("aa".repeat(32), body.get("stateRoot"));
        assertEquals("L1-confirmed by this node", body.get("provenance"));
    }

    /** ADR-076 D8: one retained anchor by its exact height, for {@code appchain history prove --anchor}. */
    @Test
    void anAnchorIsReadByItsHeight() {
        AppAnchorCommitment commitment = new AppAnchorCommitment(
                "chain-a", "script", 9, filled(0xaa, 32), filled(0xbb, 32), "cc".repeat(32), 77);
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "anchorCommitment" -> (long) arguments[0] == 9 ? Optional.of(commitment) : Optional.empty();
                    case "latestAnchorCommitment" -> Optional.empty();
                    case "toString" -> "anchor-height-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });
        AppChainResource.ChainScopedResource resource = new AppChainResource.ChainScopedResource(gateway);

        Response found = resource.anchorCommitment("9");
        assertEquals(200, found.getStatus());
        Map<?, ?> body = (Map<?, ?>) found.getEntity();
        assertEquals(9L, body.get("anchoredHeight"));
        assertEquals("aa".repeat(32), body.get("stateRoot"));
        assertEquals("cc".repeat(32), body.get("transactionHash"));
        assertEquals("L1-confirmed by this node", body.get("provenance"));

        Response missing = resource.anchorCommitment("8");
        assertEquals(404, missing.getStatus());
        assertEquals("CONFIRMED_ANCHOR_UNAVAILABLE", ((Map<?, ?>) missing.getEntity()).get("code"));
        assertEquals(400, resource.anchorCommitment("0").getStatus());
        assertEquals(400, resource.anchorCommitment("x").getStatus());
        // Without a height: the newest, as before.
        assertEquals(404, resource.anchorCommitment(null).getStatus());
    }

    private static AppChainGateway gateway() {
        return (AppChainGateway) Proxy.newProxyInstance(
                AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "chainId" -> "chain-a";
                    case "latestAnchorCommitment" -> Optional.empty();
                    case "toString" -> "proof-resource-test-gateway";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == long.class) {
            return 0L;
        }
        return 0;
    }

    private static byte[] filled(int value, int size) {
        byte[] bytes = new byte[size];
        java.util.Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> values = new HashMap<>();

        @Override
        public byte[] get(byte[] hash) {
            return values.get(HexUtil.encodeHexString(hash));
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            values.put(HexUtil.encodeHexString(hash), nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            values.remove(HexUtil.encodeHexString(hash));
        }
    }
}
