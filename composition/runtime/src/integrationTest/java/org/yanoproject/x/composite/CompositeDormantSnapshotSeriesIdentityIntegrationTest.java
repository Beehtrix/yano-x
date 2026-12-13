package org.yanoproject.x.composite;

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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityIds;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorDraftV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotEntry;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.cardano.AppChainSubsystem;
import org.yanoproject.x.testkit.AppChainTestProfiles;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

/**
 * A rolling upgrade may install a future composite profile before it is activated. When that dormant
 * profile adds a component declaring a new authenticated snapshot series, the default {@code series=all}
 * selection must still resolve against the genesis profile only, so the state-commitment identity does
 * not depend on which bundles a node happens to have installed.
 */
@Timeout(180)
class CompositeDormantSnapshotSeriesIdentityIntegrationTest {
    private static final Logger log = LoggerFactory.getLogger(
            CompositeDormantSnapshotSeriesIdentityIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN = "dormant-snapshot-series";
    private static final byte[] KEY_A = seed(71);
    private static final byte[] KEY_B = seed(72);
    private static final ComponentDescriptor RECORDS = descriptor("records", "records.v1");
    private static final ComponentDescriptor AUDIT = descriptor("audit", "audit.v1");
    private static final CompositeProfile GENESIS = CompositeProfile.of(
            "records", "1", List.of(RECORDS));
    private static final CompositeProfile DORMANT = CompositeProfile.of(
            "records-audited", "2", List.of(RECORDS, AUDIT));
    private static final Map<String, String> SETTINGS = Map.of(
            "effects.enabled", "true",
            "effects.max-per-block", "4",
            "effects.result-window-blocks", "3",
            "membership.mode", "governed",
            "machines.composite.profile-mode", "governed",
            "machines.composite.profile-governance.min-activation-lag", "2",
            "machines.composite.profile-governance.proposal-ttl-blocks", "40",
            "machines.composite.profile-governance.max-epochs", "10",
            "capabilities.authenticated-snapshots.enabled", "true");

    @TempDir
    java.nio.file.Path tempDir;

    private final Map<String, AppChainSubsystem> nodes = new LinkedHashMap<>();
    private final Map<String, NodeServer> servers = new LinkedHashMap<>();

    @AfterEach
    void tearDown() {
        assertAll(Stream.concat(
                new ArrayList<>(nodes.values()).stream().<Executable>map(node -> node::close),
                new ArrayList<>(servers.values()).stream().<Executable>map(server -> server::shutdown)));
    }

    @Test
    void installingTheDormantEntryAcrossARestartKeepsTheRetainedIdentity() throws Exception {
        String pubA = pubHex(KEY_A);
        List<Integer> ports = List.of(freePort());
        AppChainMembershipEpoch membership = new AppChainMembershipEpoch(0, List.of(pubA), 1);

        AppChainSubsystem genesisOnly = start("a", KEY_A, Set.of(pubA), pubA, ports, 0, false, membership);
        byte[] identity = identityDigest(genesisOnly);
        assertThat(snapshotSeries(genesisOnly)).isEqualTo("records.daily");
        finalizeBusiness(genesisOnly, genesisOnly);
        long tip = genesisOnly.tipHeight();
        byte[] root = genesisOnly.stateRoot();

        stop("a");
        AppChainSubsystem upgraded = start("a", KEY_A, Set.of(pubA), pubA, ports, 0, true, membership);
        assertThat(identityDigest(upgraded)).containsExactly(identity);
        assertThat(snapshotSeries(upgraded)).isEqualTo("records.daily");
        assertThat(upgraded.tipHeight()).isGreaterThanOrEqualTo(tip);
        assertThat(upgraded.stateRoot()).containsExactly(root);
        finalizeBusiness(upgraded, upgraded);

        stop("a");
        AppChainSubsystem downgraded = start("a", KEY_A, Set.of(pubA), pubA, ports, 0, false, membership);
        assertThat(identityDigest(downgraded)).containsExactly(identity);
        finalizeBusiness(downgraded, downgraded);
    }

    @Test
    void membersWithAndWithoutTheDormantEntryShareOneIdentity() throws Exception {
        String pubA = pubHex(KEY_A);
        String pubB = pubHex(KEY_B);
        Set<String> members = Set.of(pubA, pubB);
        AppChainMembershipEpoch membership = new AppChainMembershipEpoch(0, List.of(pubA, pubB), 2);
        List<Integer> ports = List.of(freePort(), freePort());

        AppChainSubsystem withDormant = start("a", KEY_A, members, pubA, ports, 0, true, membership);
        AppChainSubsystem genesisOnly = start("b", KEY_B, members, pubA, ports, 1, false, membership);
        await("mesh", () -> connected(withDormant, 1) && connected(genesisOnly, 1));

        assertThat(identityDigest(withDormant)).containsExactly(identityDigest(genesisOnly));
        assertThat(snapshotSeries(withDormant)).isEqualTo("records.daily");
        assertThat(snapshotSeries(genesisOnly)).isEqualTo("records.daily");
        finalizeBusiness(withDormant, withDormant, genesisOnly);
        finalizeBusiness(withDormant, withDormant, genesisOnly);
    }

    private AppChainSubsystem start(String name,
                                    byte[] key,
                                    Set<String> members,
                                    String proposer,
                                    List<Integer> ports,
                                    int index,
                                    boolean withDormant,
                                    AppChainMembershipEpoch membership) throws Exception {
        List<AppChainConfig.AppPeer> peers = new ArrayList<>();
        for (int peer = 0; peer < ports.size(); peer++) {
            if (peer != index) peers.add(new AppChainConfig.AppPeer("localhost", ports.get(peer)));
        }
        Map<String, String> settings = new LinkedHashMap<>(SETTINGS);
        // Node-local and excluded from the committed snapshot identity.
        settings.put("capabilities.authenticated-snapshots.archive-directory",
                tempDir.resolve("archive-" + name).toString());
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(key))
                .stateCommitmentIdentity(StateCommitmentIdentity.explicit(
                        StateCommitmentProfiles.MPF, new byte[32]))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(proposer)
                .threshold(membership.threshold())
                .blockIntervalMs(250)
                .stateMachineId("dormant-snapshot")
                .pluginSettings(settings)
                .build();
        AppChainSubsystem subsystem = new AppChainSubsystem(config, MAGIC, null,
                machine(withDormant, membership), tempDir.resolve("ledger-" + name).toString(), null, log);
        nodes.put(name, subsystem);

        NodeServer server = new NodeServer(ports.get(index),
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new MinimalChainState(), null, null, subsystem.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "dormant-snapshot-server-" + name);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(700);
        subsystem.start();
        return subsystem;
    }

    private static CompositeStateMachine machine(boolean withDormant, AppChainMembershipEpoch membership) {
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(SETTINGS);
        SnapshotComponent records = new SnapshotComponent("daily");
        List<CompositeProfileCatalog.Entry> entries = new ArrayList<>();
        entries.add(new CompositeProfileCatalog.Entry(GENESIS, List.of(records), List.of()));
        if (withDormant) {
            entries.add(new CompositeProfileCatalog.Entry(DORMANT,
                    List.of(records, new SnapshotComponent("weekly")), List.of()));
        }
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(entries,
                limits.effectsMaxPerBlock(), (int) limits.effectsResultWindowBlocks());
        AppStateMachineContext context = new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return SETTINGS; }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                return Optional.of(limits);
            }
            @Override public Optional<AppChainMembershipView> membershipView() {
                return Optional.of(ignored -> membership);
            }
        };
        return CompositeStateMachine.create("dormant-snapshot", context, catalog, GENESIS.digest());
    }

    private void stop(String name) throws InterruptedException {
        AppChainSubsystem node = nodes.remove(name);
        if (node != null) node.close();
        NodeServer server = servers.remove(name);
        if (server != null) server.shutdown();
        Thread.sleep(700);
    }

    private static byte[] identityDigest(AppChainSubsystem node) {
        return node.stateCommitmentIdentity().orElseThrow().digest();
    }

    private static String snapshotSeries(AppChainSubsystem node) {
        AppCapabilityManifest manifest = (AppCapabilityManifest) node.status().get("capabilityManifest");
        return manifest.crossCutting().stream()
                .filter(value -> AppCapabilityIds.AUTHENTICATED_SNAPSHOTS.equals(value.capabilityId()))
                .findFirst().orElseThrow().attributes().get("series");
    }

    private static void finalizeBusiness(AppChainSubsystem submitter, AppChainSubsystem... expected)
            throws InterruptedException {
        byte[] messageId = HexUtil.decodeHexString(submitter.submit("records.v1", new byte[]{1}));
        await("business block", () -> Arrays.stream(expected).allMatch(node ->
                node.messageHeight(messageId).isPresent()));
        byte[] root = expected[0].stateRoot();
        for (AppChainSubsystem node : expected) {
            assertThat(node.stateRoot()).containsExactly(root);
        }
    }

    private static boolean connected(AppChainSubsystem node, int expected) {
        Object value = node.status().get("peers");
        return value instanceof Map<?, ?> peers && peers.size() == expected
                && peers.values().stream().allMatch(Boolean.TRUE::equals);
    }

    private static void await(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 45_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    private static ComponentDescriptor descriptor(String id, String topic) {
        return new ComponentDescriptor(id, "1.0.0", "config", id + "-state-v1",
                1, 0, List.of(topic), List.of("get"), 1);
    }

    private static byte[] seed(int value) {
        byte[] result = new byte[32];
        Arrays.fill(result, (byte) value);
        return result;
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A component declaring one off-chain snapshot series with its matching source verifier. */
    private static final class SnapshotComponent implements AppStateMachine {
        private final String seriesId;

        private SnapshotComponent(String seriesId) {
            this.seriesId = seriesId;
        }

        @Override public String id() { return "snapshot-" + seriesId; }

        @Override
        public List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
            return List.of(new AuthenticatedSnapshotSeriesDescriptorV1(seriesId, seriesId + "-v1",
                    AuthenticatedSnapshotSeriesDescriptorV1.Trigger.APPLICATION_MESSAGE,
                    StateCommitmentProfiles.MPF.id(), StateCommitmentProfiles.MPF.formatFingerprint(),
                    StateCommitmentProfiles.MPF.proofEncodingId(),
                    AuthenticatedSnapshotSeriesDescriptorV1.VerificationTarget.OFF_CHAIN,
                    AuthenticatedSnapshotSeriesDescriptorV1.Visibility.PUBLIC,
                    "blake2b256", seriesId + "-source-v1", 10, 4096, 256, 8192, 100,
                    AuthenticatedSnapshotSeriesDescriptorV1.RecoveryCoverage.DATASET));
        }

        @Override
        public List<AuthenticatedSnapshotSourceCommitmentV1> authenticatedSnapshotSourceCommitments() {
            return List.of(new AuthenticatedSnapshotSourceCommitmentV1() {
                @Override public String seriesId() { return seriesId; }
                @Override public String algorithm() { return "blake2b256"; }
                @Override public String wireVersion() { return seriesId + "-source-v1"; }
                @Override public byte[] initial(SnapshotDescriptorDraftV1 draft) { return new byte[32]; }
                @Override public byte[] append(byte[] accumulator, long chunkIndex,
                                               List<SnapshotEntry> entries) {
                    return accumulator;
                }
                @Override public byte[] finish(byte[] accumulator, long chunks, long entries) {
                    return accumulator;
                }
            });
        }

        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state, AppEffectEmitter effects) {
            execution.messages().forEach(message -> state.put(new byte[]{1}, message.getBody()));
        }
    }

    private static final class MinimalChainState implements ChainState {
        @Override public void storeBlock(byte[] hash, Long number, Long slot, byte[] block) { }
        @Override public byte[] getBlock(byte[] hash) { return null; }
        @Override public boolean hasBlock(byte[] hash) { return false; }
        @Override public void storeBlockHeader(byte[] hash, Long number, Long slot, byte[] header) { }
        @Override public byte[] getBlockHeader(byte[] hash) { return null; }
        @Override public byte[] getBlockByNumber(Long number) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long number) { return null; }
        @Override public Point findNextBlock(Point current) { return null; }
        @Override public Point findNextBlockHeader(Point current) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) {
            return Collections.emptyList();
        }
        @Override public Point findLastPointAfterNBlocks(Point from, long size) { return null; }
        @Override public boolean hasPoint(Point point) { return false; }
        @Override public Point getFirstBlock() { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long number) { return null; }
        @Override public void rollbackTo(Long slot) { }
        @Override public ChainTip getTip() { return null; }
        @Override public ChainTip getHeaderTip() { return null; }
    }
}
