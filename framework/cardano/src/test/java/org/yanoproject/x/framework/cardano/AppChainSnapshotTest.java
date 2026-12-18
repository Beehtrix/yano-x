package org.yanoproject.x.framework.cardano;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.effectRuntimeOwner;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.injectAfterSnapshotCheckpoint;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.ledgerStateIdentity;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.signer;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.verifySnapshotPostOpen;
import org.yanoproject.x.framework.cardano.AppChainSubsystem;
import org.yanoproject.x.framework.runtime.appchain.AnchorConfirmations;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;


import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-006 E5.3: an atomic ledger snapshot restores full state on a fresh node
 * with no replay — same tip, same state root, same proofs — and the integrity
 * check accepts it.
 */
@Timeout(60)
class AppChainSnapshotTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainSnapshotTest.class);
    private static final byte[] KEY_A = seed(150);
    private static final byte[] KEY_B = seed(151);
    private static final byte[] KEY_C = seed(153);
    private static final byte[] KEY_D = seed(154);

    @TempDir
    Path tempDir;

    private AppChainSubsystem source;

    @AfterEach
    void tearDown() {
        if (source != null) source.close();
    }

    @Test
    void effectRuntimeOwnerFingerprint_isBoundedCanonicalAndUnambiguous() {
        String longIdentity = "x".repeat(512);
        String first = effectRuntimeOwner(
                longIdentity, Set.of("cardano.payment", "webhook"));
        String reordered = effectRuntimeOwner(
                longIdentity, new java.util.LinkedHashSet<>(List.of("webhook", "cardano.payment")));

        assertThat(first).isEqualTo(reordered).hasSize(68);
        assertThat(effectRuntimeOwner("a:types=b", Set.of("c")))
                .isNotEqualTo(effectRuntimeOwner("a", Set.of("b:types=c")));
    }

    @Test
    void snapshotRestore_reproducesStateWithoutReplay() throws Exception {
        String pubA = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A));
        AppChainConfig config = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(Set.of(pubA))
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        source = new AppChainSubsystem(config, 42, null, null,
                tempDir.resolve("source").toString(), null, log);
        source.start();

        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            ids.add(source.submit("t", ("m-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        awaitTrue("all finalized", () -> ids.stream()
                .allMatch(id -> source.messageHeight(HexUtil.decodeHexString(id)).isPresent()));
        long sourceTip = source.tipHeight();
        byte[] sourceRoot = source.stateRoot();

        // Snapshot the ledger to a fresh directory
        Path snapshotDir = tempDir.resolve("snapshot");
        long snapHeight = source.snapshot(snapshotDir.toString());
        assertThat(snapHeight).isEqualTo(sourceTip);
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                java.nio.file.Files.readAllBytes(snapshotDir.resolve(
                        "snapshot-manifest.json")));
        assertThat(manifest.path("version").asInt()).isEqualTo(2);
        assertThat(manifest.path("stateCommitmentProfile").asText())
                .isEqualTo(StateCommitmentProfiles.MPF_BLAKE2B256_V1);
        assertThat(manifest.has("legacyStateCommitment")).isFalse();
        // The signed column-family list is the checkpoint's own, not a fixed list
        List<String> columnFamilies = new ArrayList<>();
        manifest.path("columnFamilies").forEach(name -> columnFamilies.add(name.asText()));
        assertThat(columnFamilies).contains("default", "app_blocks", "app_meta", "mpf_nodes")
                .hasSizeGreaterThan(13)
                .doesNotHaveDuplicates();
        StateCommitmentIdentity wrongIdentity = StateCommitmentIdentity.explicit(
                StateCommitmentProfiles.MPF, seed(99));
        assertThatThrownBy(() -> verifySnapshotPostOpen(
                manifest,
                sourceTip,
                AppBlockCodec.blockHash(source.block(sourceTip).orElseThrow()),
                "snap-chain",
                sourceRoot,
                null,
                null,
                wrongIdentity))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("state commitment identity");

        // Open a fresh subsystem whose ledger is the restored snapshot.
        // Subsystem appends "/<chainId>" to the base path, so place the snapshot
        // where that resolves to it.
        Path restoreBase = tempDir.resolve("restore");
        java.nio.file.Files.createDirectories(restoreBase);
        restore(snapshotDir, restoreBase.resolve("snap-chain"));

        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        restored.start();
        try {
            // Full state present with NO replay: same tip, same root
            assertThat(restored.tipHeight()).isEqualTo(sourceTip);
            assertThat(restored.stateRoot()).isEqualTo(sourceRoot);

            // Every message is present and provable on the restored node
            for (String id : ids) {
                assertThat(restored.messageHeight(HexUtil.decodeHexString(id))).isPresent();
                assertThat(restored.stateProof(HexUtil.decodeHexString(id))).isPresent();
            }
            // Blocks are byte-identical
            assertThat(restored.block(sourceTip).orElseThrow().stateRoot())
                    .isEqualTo(source.block(sourceTip).orElseThrow().stateRoot());

            // Manifest was verified pre-open and marked (008.1 I1.7)
            assertThat(restoreBase.resolve("snap-chain").resolve(".manifest-verified-v2"))
                    .exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void snapshotManifest_describesCheckpointEvenWhenBlockCommitsDuringSnapshot() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        long checkpointTip = source.tipHeight();
        byte[] checkpointRoot = source.stateRoot();
        byte[] checkpointBlockHash = AppBlockCodec.blockHash(source.block(checkpointTip).orElseThrow());

        // Commit one more block after the checkpoint is taken and before the
        // manifest is built — the race a snapshot on an advancing member hits.
        List<String> lateIds = new ArrayList<>();
        injectAfterSnapshotCheckpoint(source, () -> {
            String id = source.submit("t", "late".getBytes(StandardCharsets.UTF_8));
            lateIds.add(id);
            try {
                awaitTrue("late block committed", () -> source.tipHeight() > checkpointTip);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        Path snapshotDir = tempDir.resolve("snapshot-race");
        long snapHeight;
        try {
            snapHeight = source.snapshot(snapshotDir.toString());
        } finally {
            injectAfterSnapshotCheckpoint(source, null);
        }
        assertThat(lateIds).hasSize(1);
        assertThat(source.tipHeight()).isGreaterThan(checkpointTip);

        // The manifest attests the checkpoint's tip, not the advanced live tip
        assertThat(snapHeight).isEqualTo(checkpointTip);
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                Files.readAllBytes(snapshotDir.resolve("snapshot-manifest.json")));
        assertThat(manifest.path("height").asLong()).isEqualTo(checkpointTip);
        assertThat(manifest.path("blockHash").asText())
                .isEqualTo(HexUtil.encodeHexString(checkpointBlockHash));
        assertThat(manifest.path("stateRoot").asText())
                .isEqualTo(HexUtil.encodeHexString(checkpointRoot));
        // Reading the checkpoint back left no RocksDB info log in it
        try (var files = Files.list(snapshotDir)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .noneMatch(name -> name.startsWith("LOG"));
        }

        // The restore binds: pre-open signature/hashes and post-open tip check pass
        Path restoreBase = tempDir.resolve("restore-race");
        Files.createDirectories(restoreBase);
        copyStore(snapshotDir, restoreBase.resolve("snap-chain"));
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        restored.start();
        try {
            assertThat(restored.tipHeight()).isEqualTo(checkpointTip);
            assertThat(restored.stateRoot()).isEqualTo(checkpointRoot);
            assertThat(restored.messageHeight(HexUtil.decodeHexString(lateIds.getFirst()))).isEmpty();
            assertThat(restoreBase.resolve("snap-chain").resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void snapshotRestore_onDifferentExecutor_resetsAndQuarantinesRuntime() throws Exception {
        String pubA = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A));
        Set<String> members = Set.of(pubA);
        Map<String, String> effectSettings = Map.of(
                "effects.enabled", "true",
                "effects.executor.enabled", "true",
                "effects.external.enabled", "true");

        AppChainConfig sourceConfig = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(members)
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(200)
                .pluginSettings(effectSettings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        source = new AppChainSubsystem(sourceConfig, 42, null, snapshotEffectEmitter(),
                tempDir.resolve("source-fx").toString(), null, log);
        source.start();
        String messageId = source.submit("t", "execute-me".getBytes(StandardCharsets.UTF_8));
        byte[] messageIdBytes = HexUtil.decodeHexString(messageId);
        awaitTrue("effect finalized", () -> source.messageHeight(messageIdBytes).isPresent());
        long effectHeight = source.messageHeight(messageIdBytes).orElseThrow();
        assertThat(source.effect(effectHeight, 0)).isPresent();
        awaitTrue("effect intaken", () -> source.effectRuntimeStatus(effectHeight, 0).isPresent());
        assertThat(source.claimEffects("worker-a", Set.of(), 1, 60)).hasSize(1);
        assertThat(source.effectRuntimeStatus(effectHeight, 0).orElseThrow().get("status"))
                .isEqualTo("EXTERNAL");

        long sourceTip = source.tipHeight();
        byte[] sourceRoot = source.stateRoot();
        Path snapshotDir = tempDir.resolve("snapshot-fx");
        source.snapshot(snapshotDir.toString());

        Path restoreBase = tempDir.resolve("restore-fx");
        java.nio.file.Files.createDirectories(restoreBase);
        restore(snapshotDir, restoreBase.resolve("snap-chain"), "source-fx");

        AppChainConfig targetConfig = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(members)
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(200)
                .pluginSettings(effectSettings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem restored = new AppChainSubsystem(targetConfig, 42, null,
                snapshotEffectEmitter(), restoreBase.toString(), null, log);
        restored.start();
        try {
            assertThat(restored.tipHeight()).isEqualTo(sourceTip);
            assertThat(restored.stateRoot()).isEqualTo(sourceRoot);
            assertThat(restored.effect(effectHeight, 0)).isPresent();
            assertThat(restored.effectRuntimeStatus(effectHeight, 0).orElseThrow().get("status"))
                    .isEqualTo("QUARANTINED");
            assertThat(restored.claimEffects("worker-b", Set.of(), 1, 60)).isEmpty();

            assertThat(restored.requeueEffect(effectHeight, 0)).isTrue();
            assertThat(restored.claimEffects("worker-b", Set.of(), 1, 60)).hasSize(1);
        } finally {
            restored.close();
        }
    }

    @Test
    void restart_onSameExecutorPreservesReadyResult() throws Exception {
        String pubA = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A));
        Set<String> members = Set.of(pubA);
        Map<String, String> effectSettings = Map.of(
                "effects.enabled", "true",
                "effects.executor.enabled", "true",
                "effects.external.enabled", "true");
        Path ledgerBase = tempDir.resolve("rotation-fx");

        AppChainConfig beforeRotation = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(members)
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(200)
                .pluginSettings(effectSettings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        source = new AppChainSubsystem(beforeRotation, 42, null,
                snapshotEffectEmitter(ResultPolicy.CHAIN), ledgerBase.toString(), null, log);
        source.start();
        String messageId = source.submit("t", "pay-me".getBytes(StandardCharsets.UTF_8));
        byte[] messageIdBytes = HexUtil.decodeHexString(messageId);
        awaitTrue("effect finalized", () -> source.messageHeight(messageIdBytes).isPresent());
        long effectHeight = source.messageHeight(messageIdBytes).orElseThrow();
        awaitTrue("effect intaken", () -> source.effectRuntimeStatus(effectHeight, 0).isPresent());
        assertThat(source.claimEffects("worker-a", Set.of(), 1, 60)).hasSize(1);
        assertThat(source.reportEffect("worker-a", effectHeight, 0, true,
                "tx-rotation".getBytes(StandardCharsets.UTF_8), null)).isTrue();
        assertThat(source.effectRuntimeStatus(effectHeight, 0).orElseThrow().get("status"))
                .isEqualTo("DONE");
        long tipBeforeRotation = source.tipHeight();
        byte[] rootBeforeRotation = source.stateRoot();
        source.close();
        source = null;

        AppChainConfig afterRotation = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(members)
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(200)
                .pluginSettings(effectSettings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem rotated = new AppChainSubsystem(afterRotation, 42, null,
                snapshotEffectEmitter(ResultPolicy.CHAIN), ledgerBase.toString(), null, log);
        rotated.start();
        try {
            assertThat(rotated.tipHeight()).isEqualTo(tipBeforeRotation);
            assertThat(rotated.stateRoot()).isEqualTo(rootBeforeRotation);
            assertThat(rotated.effectRuntimeStatus(effectHeight, 0).orElseThrow().get("status"))
                    .isEqualTo("DONE");
            assertThat(rotated.effectStats().get("resultBacklog")).isEqualTo(1L);
            assertThat(ledgerBase.resolve("snap-chain.effect-executor-id")).exists();
        } finally {
            rotated.close();
        }
    }

    @Test
    void tamperedSnapshot_refusesToStart() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-t");
        source.snapshot(snapshotDir.toString());

        Path restoreBase = tempDir.resolve("restore-t");
        java.nio.file.Files.createDirectories(restoreBase);
        Path ledgerDir = restoreBase.resolve("snap-chain");
        restore(snapshotDir, ledgerDir);

        // Flip one byte in a non-empty snapshot data file covered by the manifest.
        // RocksDB checkpoints may contain zero-byte files, and Files.walk() does
        // not guarantee an order across filesystems.
        Path victim;
        try (var files = java.nio.file.Files.walk(ledgerDir)) {
            victim = files
                    .filter(java.nio.file.Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("snapshot-manifest"))
                    .filter(AppChainSnapshotTest::isNonEmptyFile)
                    .findFirst().orElseThrow();
        }
        byte[] bytes = java.nio.file.Files.readAllBytes(victim);
        bytes[bytes.length / 2] ^= 0x01;
        java.nio.file.Files.write(victim, bytes);

        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        org.assertj.core.api.Assertions.assertThatThrownBy(restored::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("do not match the manifest");
    }

    @Test
    void manifestSignedByNonMember_refusesToStart() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-n");
        source.snapshot(snapshotDir.toString());

        Path restoreBase = tempDir.resolve("restore-n");
        java.nio.file.Files.createDirectories(restoreBase);
        Path ledgerDir = restoreBase.resolve("snap-chain");
        restore(snapshotDir, ledgerDir);

        // Re-sign the manifest with a key that is NOT in the member set
        byte[] rogueSeed = seed(152);
        AppMessageSigner rogue = signer(HexUtil.encodeHexString(rogueSeed));
        byte[] manifestBytes = java.nio.file.Files.readAllBytes(
                ledgerDir.resolve("snapshot-manifest.json"));
        String rogueManifest = new String(manifestBytes, StandardCharsets.UTF_8)
                .replaceAll("\"signerKey\" : \"[0-9a-f]+\"",
                        "\"signerKey\" : \"" + rogue.publicKeyHex() + "\"");
        byte[] rogueBytes = rogueManifest.getBytes(StandardCharsets.UTF_8);
        java.nio.file.Files.write(ledgerDir.resolve("snapshot-manifest.json"), rogueBytes);
        java.nio.file.Files.writeString(ledgerDir.resolve("snapshot-manifest.sig"),
                HexUtil.encodeHexString(rogue.sign(rogueBytes)));

        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        org.assertj.core.api.Assertions.assertThatThrownBy(restored::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a trusted member key");
    }

    @Test
    void mismatchedSnapshot_isRefusedOnEveryStartAndNeverMarked() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-h");
        long height = source.snapshot(snapshotDir.toString());
        Path restoreBase = tempDir.resolve("restore-h");
        Path ledgerDir = restoreBase.resolve("snap-chain");
        copyStore(snapshotDir, ledgerDir);
        resignManifest(ledgerDir, manifest -> manifest.put("height", height + 1));

        assertRestoreRefused(config, restoreBase, "manifest height");
        assertThat(ledgerDir.resolve(".manifest-verified-v2")).doesNotExist();
        // A second start must not skip verification
        assertRestoreRefused(config, restoreBase, null);
        assertThat(ledgerDir.resolve(".manifest-verified-v2")).doesNotExist();
    }

    @Test
    void snapshotOfAnotherChain_refusesToStart() throws Exception {
        startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-c");
        source.snapshot(snapshotDir.toString());
        AppChainConfig otherChain = sourceConfig("other-chain");

        // Signed chain id differs from the configured chain
        Path restoreBase = tempDir.resolve("restore-c");
        copyStore(snapshotDir, restoreBase.resolve("other-chain"));
        assertRestoreRefused(otherChain, restoreBase, "chain id");

        // Manifest re-signed for the configured chain: the stored tip block still names chain A
        Path resignedBase = tempDir.resolve("restore-c2");
        Path resignedDir = resignedBase.resolve("other-chain");
        copyStore(snapshotDir, resignedDir);
        resignManifest(resignedDir, manifest -> manifest.put("chainId", "other-chain"));
        assertRestoreRefused(otherChain, resignedBase, "tip block chain id");
        assertThat(resignedDir.resolve(".manifest-verified-v2")).doesNotExist();
    }

    @Test
    void anchorMismatch_refusesToStart() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-a");
        source.snapshot(snapshotDir.toString());
        Path restoreBase = tempDir.resolve("restore-a");
        Path ledgerDir = restoreBase.resolve("snap-chain");
        copyStore(snapshotDir, ledgerDir);
        resignManifest(ledgerDir, manifest -> {
            manifest.put("lastAnchorTx", "ab".repeat(32));
            manifest.put("lastAnchorToHeight", 1L);
        });

        assertRestoreRefused(config, restoreBase, "last anchor");
        assertThat(ledgerDir.resolve(".manifest-verified-v2")).doesNotExist();
    }

    /**
     * The manifest names the newest anchor confirmation still on L1's canonical chain: with the newest anchor rolled
     * back on L1 (reconciled without its L1 block hash, while {@code anchor_last_*} still names it) it names the
     * canonical one, and a restore binds to it.
     */
    @Test
    void snapshotManifest_namesTheNewestCanonicalAnchor() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        long first = source.tipHeight();
        String id = source.submit("t", "more".getBytes(StandardCharsets.UTF_8));
        awaitTrue("second block", () -> source.messageHeight(HexUtil.decodeHexString(id))
                .map(height -> height > first).orElse(false));
        long second = source.messageHeight(HexUtil.decodeHexString(id)).orElseThrow();
        AppLedgerStore ledger = ledgerOf(source);
        ledger.metaPutAll(Map.of("anchor_last_height", second), Map.of(
                "anchor_last_tx", "bb".repeat(32).getBytes(StandardCharsets.UTF_8),
                AnchorConfirmations.META_KEY, AnchorConfirmations.encode(List.of(
                        new AnchorConfirmations.Confirmation(1, first, "aa".repeat(32), 100,
                                AppBlockCodec.blockHash(source.block(first).orElseThrow()), new byte[32]),
                        new AnchorConfirmations.Confirmation(first + 1, second, "bb".repeat(32), 200,
                                AppBlockCodec.blockHash(source.block(second).orElseThrow()), null)))));

        Path snapshotDir = tempDir.resolve("snapshot-canonical");
        source.snapshot(snapshotDir.toString());
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                Files.readAllBytes(snapshotDir.resolve("snapshot-manifest.json")));
        assertThat(manifest.path("lastAnchorTx").asText()).isEqualTo("aa".repeat(32));
        assertThat(manifest.path("lastAnchorToHeight").asLong()).isEqualTo(first);

        Path restoreBase = tempDir.resolve("restore-canonical");
        restore(snapshotDir, restoreBase.resolve("snap-chain"));
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        try {
            restored.start();
            assertThat(restoreBase.resolve("snap-chain").resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    private static AppLedgerStore ledgerOf(AppChainSubsystem subsystem) throws ReflectiveOperationException {
        java.lang.reflect.Field field = org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime.class
                .getDeclaredField("ledger");
        field.setAccessible(true);
        return (AppLedgerStore) field.get(subsystem);
    }

    @Test
    void emptyLedgerSnapshot_bindsMembership() throws Exception {
        AppChainConfig config = sourceConfig("snap-chain");
        source = new AppChainSubsystem(config, 42, null, null,
                tempDir.resolve("source").toString(), null, log);
        source.start();
        Path snapshotDir = tempDir.resolve("snapshot-0");
        assertThat(source.snapshot(snapshotDir.toString())).isZero();

        // Membership mismatch at height 0 is refused
        Path tamperedBase = tempDir.resolve("restore-0-tampered");
        Path tamperedDir = tamperedBase.resolve("snap-chain");
        copyStore(snapshotDir, tamperedDir);
        resignManifest(tamperedDir, manifest -> manifest.put("memberEpochsHash", "00".repeat(32)));
        assertRestoreRefused(config, tamperedBase, "membership epochs");
        assertThat(tamperedDir.resolve(".manifest-verified-v2")).doesNotExist();

        // A non-empty tip block hash or state root at height 0 is refused
        Path hashBase = tempDir.resolve("restore-0-hash");
        copyStore(snapshotDir, hashBase.resolve("snap-chain"));
        resignManifest(hashBase.resolve("snap-chain"), manifest -> manifest.put("blockHash", "11".repeat(32)));
        assertRestoreRefused(config, hashBase, "tip block hash");
        Path rootBase = tempDir.resolve("restore-0-root");
        copyStore(snapshotDir, rootBase.resolve("snap-chain"));
        resignManifest(rootBase.resolve("snap-chain"), manifest -> manifest.put("stateRoot", "22".repeat(32)));
        assertRestoreRefused(config, rootBase, "state root");

        // The untouched empty snapshot restores and is marked
        Path restoreBase = tempDir.resolve("restore-0");
        copyStore(snapshotDir, restoreBase.resolve("snap-chain"));
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        restored.start();
        try {
            assertThat(restored.tipHeight()).isZero();
            assertThat(restoreBase.resolve("snap-chain").resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void legacyMarker_withTipBelowManifest_isRefused() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-m");
        long height = source.snapshot(snapshotDir.toString());
        Path restoreBase = tempDir.resolve("restore-m");
        Path ledgerDir = restoreBase.resolve("snap-chain");
        copyStore(snapshotDir, ledgerDir);
        resignManifest(ledgerDir, manifest -> manifest.put("height", height + 1));
        // Older builds wrote this name before binding, so a refused restore can carry it
        Files.writeString(ledgerDir.resolve(".manifest-verified"), "verified 0");

        assertRestoreRefused(config, restoreBase, "below manifest height");
        assertThat(ledgerDir.resolve(".manifest-verified-v2")).doesNotExist();
    }

    @Test
    void legacyMarker_withTipAdvancedPastManifest_isAcceptedAndMarked() throws Exception {
        // A node an earlier build restored at height N, which has committed since
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-adv");
        long snapshotHeight = source.snapshot(snapshotDir.toString());
        String id = source.submit("t", "after-restore".getBytes(StandardCharsets.UTF_8));
        awaitTrue("advanced", () -> source.messageHeight(HexUtil.decodeHexString(id)).isPresent());
        long advancedTip = source.tipHeight();
        byte[] advancedRoot = source.stateRoot();
        assertThat(advancedTip).isGreaterThan(snapshotHeight);
        source.close();
        source = null;

        Path restoreBase = tempDir.resolve("restore-adv");
        Path ledgerDir = restoreBase.resolve("snap-chain");
        copyStore(tempDir.resolve("source").resolve("snap-chain"), ledgerDir);
        Files.copy(snapshotDir.resolve("snapshot-manifest.json"), ledgerDir.resolve("snapshot-manifest.json"));
        Files.copy(snapshotDir.resolve("snapshot-manifest.sig"), ledgerDir.resolve("snapshot-manifest.sig"));
        Files.writeString(ledgerDir.resolve(".manifest-verified"), "verified 0");

        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        restored.start();
        try {
            assertThat(restored.tipHeight()).isEqualTo(advancedTip);
            assertThat(restored.stateRoot()).isEqualTo(advancedRoot);
            assertThat(ledgerDir.resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void legacyMarker_withTipAtManifestHeight_isBoundInFull() throws Exception {
        AppChainConfig config = startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-eq");
        source.snapshot(snapshotDir.toString());

        // Bad binding at the snapshot height is refused
        Path badBase = tempDir.resolve("restore-eq-bad");
        Path badDir = badBase.resolve("snap-chain");
        copyStore(snapshotDir, badDir);
        resignManifest(badDir, manifest -> manifest.put("stateRoot", "22".repeat(32)));
        Files.writeString(badDir.resolve(".manifest-verified"), "verified 0");
        assertRestoreRefused(config, badBase, "state root");
        assertThat(badDir.resolve(".manifest-verified-v2")).doesNotExist();

        // A stray old marker beside a fresh, unopened snapshot takes the same path:
        // file hashes skipped, full binding at the snapshot height, then marked
        Path freshBase = tempDir.resolve("restore-eq-fresh");
        Path freshDir = freshBase.resolve("snap-chain");
        copyStore(snapshotDir, freshDir);
        Files.writeString(freshDir.resolve(".manifest-verified"), "verified 0");
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                freshBase.toString(), null, log);
        restored.start();
        try {
            assertThat(restored.tipHeight()).isEqualTo(source.tipHeight());
            assertThat(freshDir.resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void refusedRestore_doesNotChangeTheSignersARetryTrusts() throws Exception {
        // A snapshot whose ledger stores a membership without the configured key A
        String pubC = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_C));
        String pubD = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_D));
        AppChainConfig foreignConfig = AppChainConfig.builder("snap-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_C))
                .memberKeysHex(Set.of(pubC))
                .proposerKeyHex(pubC)
                .threshold(1)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppChainSubsystem foreign = new AppChainSubsystem(foreignConfig, 42, null, null,
                tempDir.resolve("source-foreign").toString(), null, log);
        Path foreignSnapshot = tempDir.resolve("snapshot-foreign");
        long foreignHeight;
        foreign.start();
        try {
            String id = foreign.submit("t", "foreign".getBytes(StandardCharsets.UTF_8));
            awaitTrue("foreign finalized", () -> foreign.messageHeight(HexUtil.decodeHexString(id)).isPresent());
            foreign.addMember(pubD, 2);
            foreignHeight = foreign.snapshot(foreignSnapshot.toString());
        } finally {
            foreign.close();
        }

        // The valid snapshot, signed by the configured member A
        AppChainConfig config = startSourceAndFinalize();
        Path validSnapshot = tempDir.resolve("snapshot-valid");
        source.snapshot(validSnapshot.toString());
        long validHeight = source.tipHeight();
        byte[] validRoot = source.stateRoot();

        // First restore on runtime R: signed by A, so it opens, loads {C, D}, then fails binding
        Path restoreBase = tempDir.resolve("restore-retry");
        Path ledgerDir = restoreBase.resolve("snap-chain");
        copyStore(foreignSnapshot, ledgerDir);
        resignManifest(ledgerDir, manifest -> manifest.put("height", foreignHeight + 1));
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        try {
            assertThatThrownBy(restored::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("manifest height");

            // Retry on the same runtime with the valid snapshot: still trusts the configured signer A
            deleteDir(ledgerDir);
            copyStore(validSnapshot, ledgerDir);
            restored.start();
            assertThat(restored.tipHeight()).isEqualTo(validHeight);
            assertThat(restored.stateRoot()).isEqualTo(validRoot);
            assertThat(ledgerDir.resolve(".manifest-verified-v2")).exists();
        } finally {
            restored.close();
        }
    }

    @Test
    void manifestHeights_mustBeExactLongs() throws Exception {
        startSourceAndFinalize();
        Path snapshotDir = tempDir.resolve("snapshot-n64");
        long height = source.snapshot(snapshotDir.toString());
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                Files.readAllBytes(snapshotDir.resolve("snapshot-manifest.json")));
        byte[] blockHash = AppBlockCodec.blockHash(source.block(height).orElseThrow());
        byte[] root = HexUtil.decodeHexString(manifest.path("stateRoot").asText());
        java.math.BigInteger wrap = java.math.BigInteger.ONE.shiftLeft(64);
        StateCommitmentIdentity identity = ledgerStateIdentity(source);
        String anchorTx = "ab".repeat(32);
        byte[] journal = AnchorConfirmations.encode(List.of(
                new AnchorConfirmations.Confirmation(1, 1, anchorTx, 100, new byte[32], new byte[32])));

        // Baseline: the manifest as written binds
        verifySnapshotPostOpen(manifest, height, blockHash, "snap-chain", root, null, null,
                identity);

        // A height that narrows to the tip only after wrapping is refused
        var wrappedHeight = manifest.deepCopy().put("height", wrap.add(java.math.BigInteger.valueOf(height)));
        assertThatThrownBy(() -> verifySnapshotPostOpen(wrappedHeight, height, blockHash, "snap-chain",
                root, null, null, identity))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'height'");
        var textHeight = manifest.deepCopy().put("height", Long.toString(height));
        assertThatThrownBy(() -> verifySnapshotPostOpen(textHeight, height, blockHash, "snap-chain",
                root, null, null, identity))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'height'");

        // Same for the anchor height
        var anchored = manifest.deepCopy().put("lastAnchorTx", anchorTx).put("lastAnchorToHeight", 1L);
        verifySnapshotPostOpen(anchored, height, blockHash, "snap-chain", root, null, journal,
                identity);
        var wrappedAnchor = anchored.deepCopy().put("lastAnchorToHeight", wrap.add(java.math.BigInteger.ONE));
        assertThatThrownBy(() -> verifySnapshotPostOpen(wrappedAnchor, height, blockHash, "snap-chain",
                root, null, journal, identity))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'lastAnchorToHeight'");
    }

    private void assertRestoreRefused(AppChainConfig config, Path restoreBase, String message) {
        AppChainSubsystem restored = new AppChainSubsystem(config, 42, null, null,
                restoreBase.toString(), null, log);
        try {
            var refusal = assertThatThrownBy(restored::start).isInstanceOf(IllegalStateException.class);
            if (message != null) {
                refusal.hasMessageContaining(message);
            }
        } finally {
            restored.close();
        }
    }

    /** Edit the manifest and re-sign it with a member key, as a member could. */
    private static void resignManifest(Path ledgerDir,
                                       java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode> edit)
            throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                Files.readAllBytes(ledgerDir.resolve("snapshot-manifest.json")));
        AppMessageSigner memberA = signer(HexUtil.encodeHexString(KEY_A));
        manifest.put("signerKey", memberA.publicKeyHex());
        edit.accept(manifest);
        byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
        Files.write(ledgerDir.resolve("snapshot-manifest.json"), bytes);
        Files.writeString(ledgerDir.resolve("snapshot-manifest.sig"),
                HexUtil.encodeHexString(memberA.sign(bytes)));
    }

    private static AppChainConfig sourceConfig(String chainId) {
        String pubA = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A));
        return AppChainConfig.builder(chainId)
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(Set.of(pubA))
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
    }

    private AppChainConfig startSourceAndFinalize() throws Exception {
        AppChainConfig config = sourceConfig("snap-chain");
        source = new AppChainSubsystem(config, 42, null, null,
                tempDir.resolve("source").toString(), null, log);
        source.start();
        String id = source.submit("t", "data".getBytes(StandardCharsets.UTF_8));
        awaitTrue("finalized", () -> source.messageHeight(HexUtil.decodeHexString(id)).isPresent());
        return config;
    }

    /**
     * Restore as an operator does (user guide §14.3): copy the snapshot into the store path, then write the store's
     * cutover marker from the donor's (ADR-068 D7).
     */
    private void restore(Path snapshotDir, Path ledgerDir) throws Exception {
        restore(snapshotDir, ledgerDir, "source");
    }

    private void restore(Path snapshotDir, Path ledgerDir, String donorBase) throws Exception {
        copyDir(snapshotDir, ledgerDir);
        java.io.StringWriter err = new java.io.StringWriter();
        int code = org.yanoproject.x.framework.runtime.appchain.AppChainCutover.run(new String[]{"adopt",
                "--store", ledgerDir.toString(), "--from-marker",
                tempDir.resolve(donorBase).resolve("snap-chain.cutover.json").toString(),
                "--member", HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_A))},
                new java.io.PrintWriter(new java.io.StringWriter()), new java.io.PrintWriter(err));
        assertThat(code).as(err.toString()).isZero();
    }

    /**
     * A restore of a store created on this release: copy it, and the donor's genesis cutover marker (which names
     * only the chain) beside it, as {@code appchain cutover adopt} writes it from a genesis donor.
     */
    private static void copyStore(Path src, Path ledgerDir) throws Exception {
        copyDir(src, ledgerDir);
        String chainId = ledgerDir.getFileName().toString();
        Files.writeString(ledgerDir.resolveSibling(chainId + ".cutover.json"),
                "{\"format\":\"yano-x.app-chain.cutover-marker\",\"version\":1,\"chainId\":\"" + chainId
                        + "\",\"origin\":\"genesis\",\"member\":\"\",\"targetHeight\":0,\"targetHash\":\"\","
                        + "\"legacyHeight\":0,\"legacyBlockHash\":\"\",\"legacyReproposeMaxBytes\":0,"
                        + "\"pruningFloor\":-1,\"membersAfterTarget\":[],\"thresholdAfterTarget\":0,"
                        + "\"blockMaxBytes\":0,\"maxMessageBytes\":0,\"build\":null,\"planDigest\":\"\"}");
    }

    private static void copyDir(Path src, Path dest) throws Exception {
        try (var paths = Files.walk(src)) {
            paths.forEach(path -> {
                try {
                    Path target = dest.resolve(src.relativize(path));
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(path, target);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static void deleteDir(Path dir) throws Exception {
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static boolean isNonEmptyFile(Path path) {
        try {
            return java.nio.file.Files.size(path) > 0;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static AppStateMachine snapshotEffectEmitter() {
        return snapshotEffectEmitter(ResultPolicy.NONE);
    }

    private static AppStateMachine snapshotEffectEmitter(ResultPolicy resultPolicy) {
        return new AppStateMachine() {
            @Override public String id() { return "snapshot-effect-emitter"; }
            @Override
            public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            AppBlock block = context.block();
                block.messages().stream()
                        .filter(message -> !message.getTopic().startsWith("~"))
                        .forEach(message -> effects.emit(EffectIntent
                                .of("snapshot.effect", message.getBody())
                                .scope("snapshot/" + message.getMessageIdHex())
                                .result(resultPolicy)
                                .sourceMessageId(message.getMessageId())
                                .build()));
            }
        };
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }
}
