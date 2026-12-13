package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotCanonicalCodec;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorDraftV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotEntry;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotSourceBoundary;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The startup tip check runs before the engine is built. Engine construction can change a ledger: it
 * reconciles an interrupted snapshot restore (RESTORING to ARCHIVED_ONLY, deleting the partly restored
 * nodes) and raises the timeout high-water mark. A ledger whose tip certificate is refused must be left
 * exactly as it was.
 */
class TipCertificateRefusalTest {
    private static final String CHAIN_ID = "tip-refusal";
    private static final String MACHINE_ID = "tip-refusal-snapshots";
    private static final String SNAPSHOT_TOPIC = "snapshot";
    private static final long MAGIC = 424242;
    private static final byte[] SEED = filled(91);
    private static final byte[] MEMBER_KEY = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);
    private static final String MEMBER = HexFormat.of().formatHex(MEMBER_KEY);
    private static final byte[] ACCOUNT = "account/alice".getBytes(StandardCharsets.UTF_8);
    private static final AuthenticatedSnapshotSeriesDescriptorV1 SERIES =
            new AuthenticatedSnapshotSeriesDescriptorV1("daily", "balances-v1",
                    AuthenticatedSnapshotSeriesDescriptorV1.Trigger.APPLICATION_MESSAGE,
                    StateCommitmentProfiles.MPF.id(), StateCommitmentProfiles.MPF.formatFingerprint(),
                    StateCommitmentProfiles.MPF.proofEncodingId(),
                    AuthenticatedSnapshotSeriesDescriptorV1.VerificationTarget.OFF_CHAIN,
                    AuthenticatedSnapshotSeriesDescriptorV1.Visibility.PUBLIC,
                    "blake2b256", "balances-source-v1", 10, 4096, 256, 8192, 100,
                    AuthenticatedSnapshotSeriesDescriptorV1.RecoveryCoverage.DATASET);

    @TempDir
    Path directory;

    @Test
    void refusedTipLeavesAnInterruptedRestoreAndTheTimeoutRecordsUntouched() throws Exception {
        Path ledgerBase = directory.resolve("ledger");
        AppChainConfig config = config(ledgerBase);
        String storePath = ledgerBase.resolve(CHAIN_ID).toString();

        // A real finalized tip whose block seals snapshot 0 of series "daily".
        StateCommitmentIdentity identity;
        long tip;
        AppLedgerRuntime first = runtime(config, ledgerBase);
        try {
            first.start();
            first.submit(SNAPSHOT_TOPIC, "seal".getBytes(StandardCharsets.UTF_8));
            long deadline = System.currentTimeMillis() + 20_000;
            while (first.tipHeight() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            tip = first.tipHeight();
            assertThat(tip).isPositive();
            identity = first.stateCommitmentIdentity().orElseThrow();
        } finally {
            first.close();
        }

        byte[] prefix;
        String timeoutKey = "consensus_timeout_" + (tip + 1) + "_5_" + MEMBER;
        String highWaterKey = "consensus_timeout_" + (tip + 1) + "_high_" + MEMBER;
        try (AppLedgerStore ledger = new AppLedgerStore(storePath, LoggerFactory.getLogger(getClass()), identity)) {
            AuthenticatedSnapshotRuntime snapshots = AuthenticatedSnapshotRuntime.create(ledger, identity,
                    AuthenticatedSnapshotSettings.from(config), List.of(SERIES), List.of(source()), false,
                    CHAIN_ID).orElseThrow();
            SnapshotDescriptorV1 descriptor = SnapshotCanonicalCodec.decodeDescriptor(ledger.stateBackend()
                    .get(tip, AuthenticatedSnapshotRuntime.descriptorKey("daily", 0)).orElseThrow());
            prefix = snapshots.stateProof(descriptor, ACCOUNT).orElseThrow().snapshot().identity().genesisId();
            List<AppLedgerStore.SnapshotNodeRecord> nodes = nodes(ledger, prefix);
            assertThat(nodes).isNotEmpty();
            snapshots.archive(descriptor, null);
            snapshots.evict(descriptor);
            // An interrupted restore: RESTORING, with one node imported.
            ledger.beginSnapshotRestore(prefix);
            ledger.importSnapshotNodeBatch(prefix, nodes.subList(0, 1));
            // A timeout toward view 5 at the open height, written before the high-water mark existed.
            ledger.metaPutBytes(timeoutKey, new byte[]{1});
            // Corrupt the tip certificate: the member's signature no longer verifies.
            AppBlock block = ledger.block(tip).orElseThrow();
            AppBlock corrupt = block.withCert(new FinalityCert(FinalityCert.SCHEME_ED25519,
                    List.of(new FinalityCert.Signature(MEMBER_KEY, new byte[64]))));
            try (WriteBatch batch = new WriteBatch()) {
                ledger.commitBlock(corrupt, AppBlockCodec.blockHash(corrupt), block.stateRoot(), batch);
            }
        }
        Snapshot before = snapshot(storePath, identity, prefix, timeoutKey, highWaterKey);
        assertThat(before.lifecycle()).isEqualTo("RESTORING");
        assertThat(before.nodes()).hasSize(1);
        assertThat(before.timeout()).isNotNull();
        assertThat(before.highWater()).isNull();

        AppLedgerRuntime refused = runtime(config, ledgerBase);
        try {
            assertThatThrownBy(refused::start)
                    .hasStackTraceContaining("invalid, duplicate or non-member signature")
                    .hasStackTraceContaining("corrupt or tampered ledger");
        } finally {
            refused.close();
        }

        Snapshot after = snapshot(storePath, identity, prefix, timeoutKey, highWaterKey);
        assertThat(after.lifecycle()).isEqualTo(before.lifecycle());
        assertThat(after.nodes()).hasSameSizeAs(before.nodes());
        for (int index = 0; index < before.nodes().size(); index++) {
            assertThat(after.nodes().get(index).key()).isEqualTo(before.nodes().get(index).key());
            assertThat(after.nodes().get(index).value()).isEqualTo(before.nodes().get(index).value());
        }
        assertThat(after.timeout()).isEqualTo(before.timeout());
        assertThat(after.highWater()).isNull();
    }

    private record Snapshot(String lifecycle, List<AppLedgerStore.SnapshotNodeRecord> nodes,
                            byte[] timeout, byte[] highWater) {
    }

    private Snapshot snapshot(String storePath, StateCommitmentIdentity identity, byte[] prefix,
                              String timeoutKey, String highWaterKey) {
        try (AppLedgerStore ledger = new AppLedgerStore(storePath, LoggerFactory.getLogger(getClass()), identity)) {
            byte[] lifecycle = ledger.snapshotLifecycle(prefix);
            return new Snapshot(lifecycle == null ? null : new String(lifecycle, StandardCharsets.US_ASCII),
                    nodes(ledger, prefix), ledger.metaBytes(timeoutKey), ledger.metaBytes(highWaterKey));
        }
    }

    private static List<AppLedgerStore.SnapshotNodeRecord> nodes(AppLedgerStore ledger, byte[] prefix) {
        List<AppLedgerStore.SnapshotNodeRecord> nodes = new ArrayList<>();
        ledger.forEachSnapshotNode(prefix, Long.MAX_VALUE, Long.MAX_VALUE,
                (key, value) -> nodes.add(new AppLedgerStore.SnapshotNodeRecord(key, value)));
        return nodes;
    }

    private AppLedgerRuntime runtime(AppChainConfig config, Path ledgerBase) {
        return new AppLedgerRuntime(config, MAGIC, null, new SnapshotMachine(), ledgerBase.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private static AppChainConfig config(Path ledgerBase) {
        return AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId(MACHINE_ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(ledgerBase.toString())
                .pluginSettings(Map.of(
                        AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id(),
                        AuthenticatedSnapshotSettings.ENABLED, "true",
                        AuthenticatedSnapshotSettings.SERIES, "daily",
                        AuthenticatedSnapshotSettings.ARCHIVE_DIRECTORY,
                        ledgerBase.resolveSibling("archives").toString()))
                .build();
    }

    private static AuthenticatedSnapshotSourceCommitmentV1 source() {
        return new AuthenticatedSnapshotSourceCommitmentV1() {
            @Override public String seriesId() { return SERIES.seriesId(); }
            @Override public String algorithm() { return SERIES.sourceCommitmentAlgorithm(); }
            @Override public String wireVersion() { return SERIES.sourceCommitmentWireVersion(); }
            @Override public byte[] initial(SnapshotDescriptorDraftV1 draft) { return draft.sourceDatasetRoot(); }
            @Override public byte[] append(byte[] accumulator, long chunkIndex, List<SnapshotEntry> entries) {
                return accumulator.clone();
            }
            @Override public byte[] finish(byte[] accumulator, long chunks, long entries) {
                return accumulator.clone();
            }
        };
    }

    /** Seals snapshot 0 of series "daily" in the block carrying a message on {@link #SNAPSHOT_TOPIC}. */
    private static final class SnapshotMachine implements AppStateMachine {
        @Override public String id() { return MACHINE_ID; }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            boolean seal = context.block().messages().stream()
                    .anyMatch(message -> SNAPSHOT_TOPIC.equals(message.getTopic()));
            if (!seal) return;
            var handle = writer.capabilities().snapshotSeries("daily").orElseThrow();
            long height = context.block().height();
            var token = handle.begin(0, "daily-0", new SnapshotSourceBoundary.AppHeight(height),
                    height - 1, 0, height, filled(4), 1, 1);
            handle.appendChunk(token, 0, List.of(new SnapshotEntry(ACCOUNT, "100".getBytes(StandardCharsets.UTF_8))));
            handle.seal(token);
        }

        @Override public List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
            return List.of(SERIES);
        }

        @Override public List<AuthenticatedSnapshotSourceCommitmentV1> authenticatedSnapshotSourceCommitments() {
            return List.of(source());
        }
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
