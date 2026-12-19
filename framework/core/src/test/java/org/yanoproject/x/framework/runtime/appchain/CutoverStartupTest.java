package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-068 D7 first start on a real runtime and store: the marker, its binding, the floor and the pruning hold. */
@Timeout(120)
class CutoverStartupTest {
    private static final String CHAIN_ID = "cutover-start";
    private static final long MAGIC = 424243;
    private static final byte[] SEED = filled(91);
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));

    @TempDir
    Path directory;
    private org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity identity;

    /** A store this build creates gets the genesis marker first, and restarts on it. */
    @Test
    void newStoreGetsTheGenesisMarkerAndRestarts() throws Exception {
        Path base = directory.resolve("ledger");
        runToHeight(config(base, 0), base, 1);

        CutoverMarker marker = CutoverMarker.read(base.resolve(CHAIN_ID));
        assertThat(marker.origin).isEqualTo(CutoverMarker.ORIGIN_GENESIS);
        assertThat(marker.targetHeight).isZero();
        assertThat(CutoverMarker.pathFor(base.resolve(CHAIN_ID))).isEqualTo(base.resolve(CHAIN_ID + ".cutover.json"));
        runToHeight(config(base, 0), base, 2);
    }

    /** T6(c). An existing store with no marker beside it is refused, and left exactly as it was. */
    @Test
    void existingStoreWithoutAMarkerIsRefusedAndLeftUntouched() throws Exception {
        Path base = directory.resolve("ledger");
        runToHeight(config(base, 0), base, 1);
        Files.delete(CutoverMarker.pathFor(base.resolve(CHAIN_ID)));
        Map<String, String> before = files(base.resolve(CHAIN_ID));

        AppLedgerRuntime refused = runtime(config(base, 0), base);
        try {
            assertThatThrownBy(refused::start).hasStackTraceContaining("has no cutover marker beside it")
                    .hasStackTraceContaining("appchain cutover report");
        } finally {
            refused.close();
        }
        assertThat(files(base.resolve(CHAIN_ID))).isEqualTo(before);
        assertThat(CutoverMarker.read(base.resolve(CHAIN_ID))).isNull();
    }

    /** A marker written for another member, or for other sizes, is refused. */
    @Test
    void markerOfAnotherMemberOrOtherSizesIsRefused() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 1);
        Path store = base.resolve(CHAIN_ID);
        byte[] tipHash = tipHash(store);

        cutoverMarker(config, "ab".repeat(32), tip, tipHash, -1, BuildIdentity.current()).write(store);
        assertStartRefused(config, base, "it was written for member " + "ab".repeat(32));

        new CutoverMarker(CHAIN_ID, CutoverMarker.ORIGIN_CUTOVER, MEMBER, tip, tipHash, 0, new byte[0], 0, -1,
                Set.of(MEMBER), 1, config.blockMaxBytes() + 1, config.maxMessageBytes(), BuildIdentity.current(), "")
                .write(store);
        assertStartRefused(config, base, "the cutover checked block.max-bytes=" + (config.blockMaxBytes() + 1));
    }

    /** T6(d). Until the tip passes the target, the build must be the one the cutover planned with. */
    @Test
    void anotherBuildIsRefusedUntilTheTipPassesTheTarget() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 2);
        Path store = base.resolve(CHAIN_ID);
        BuildIdentity planned = new BuildIdentity("0.1.0-planned", "cd".repeat(32));

        cutoverMarker(config, MEMBER, tip, tipHash(store), -1, planned).write(store);
        assertStartRefused(config, base, "is not the build the cutover was planned with");

        // A store whose tip is past the target finished its cutover; a later build starts it.
        byte[] earlierHash = blockHash(store, tip - 1);
        cutoverMarker(config, MEMBER, tip - 1, earlierHash, -1, planned).write(store);
        runToHeight(config, base, tip + 1);
    }

    /**
     * A checkpoint that no node has opened has no RocksDB LOCK file. The tool reads it as it is and creates nothing in
     * it: a restored snapshot's manifest hashes every file in its directory.
     */
    @Test
    void reportReadsACheckpointWithoutChangingIt() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 2);
        Path snapshot = directory.resolve("snapshot");
        AppLedgerRuntime donor = runtime(config, base);
        try {
            donor.start();
            donor.snapshot(snapshot.toString());
        } finally {
            donor.close();
        }
        assertThat(Files.exists(snapshot.resolve("LOCK"))).as("a checkpoint has no LOCK file").isFalse();
        Map<String, String> before = files(snapshot);

        assertThat(AppChainCutover.report(snapshot, CHAIN_ID, MEMBER, BuildIdentity.current())
                .path("tipHeight").asLong()).isGreaterThanOrEqualTo(tip);

        assertThat(files(snapshot)).isEqualTo(before);
    }

    /**
     * §14.3 onboarding from a cut-over donor: copy its snapshot, write the new store's marker from the donor's with
     * {@code adopt}, start. The snapshot's manifest still verifies and the node binds to it.
     */
    @Test
    void adoptFromACutoverDonorOntoACopiedCheckpointThenTheNodeStarts() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 2);
        Path store = base.resolve(CHAIN_ID);
        // The donor was cut over at its tip (a cutover marker, not a genesis one).
        CutoverMarker donorMarker = cutoverMarker(config, MEMBER, tip, tipHash(store), -1, BuildIdentity.current());
        donorMarker.write(store);
        Path snapshot = directory.resolve("snapshot");
        AppLedgerRuntime donor = runtime(config, base);
        try {
            donor.start();
            donor.snapshot(snapshot.toString());
        } finally {
            donor.close();
        }
        Path restoredBase = directory.resolve("restored");
        Path restored = restoredBase.resolve(CHAIN_ID);
        copyTree(snapshot, restored);

        CutoverMarker joined = AppChainCutover.adopt(restored, donorMarker, MEMBER);

        assertThat(joined.origin).isEqualTo(CutoverMarker.ORIGIN_JOIN);
        assertThat(Files.exists(restored.resolve("LOCK"))).as("adopt creates nothing in the store").isFalse();
        AppLedgerRuntime node = runtime(config(restoredBase, 0), restoredBase);
        try {
            node.start();
            assertThat(Files.exists(restored.resolve(SnapshotManifest.VERIFIED_MARKER)))
                    .as("the snapshot manifest verified").isTrue();
            assertThat(node.tipHeight()).isEqualTo(tip);
        } finally {
            node.close();
        }
    }

    /**
     * A restart above the target does not re-check the membership after it: a store whose history at {@code T + 1}
     * differs from what its marker recorded still votes once past {@code T}.
     */
    @Test
    void restartAboveTheTargetOpensTheGateWhateverTheMembershipAtTPlusOne() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 3);
        Path store = base.resolve(CHAIN_ID);
        String other = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(filled(5)));
        new CutoverMarker(CHAIN_ID, CutoverMarker.ORIGIN_CUTOVER, MEMBER, 1, blockHash(store, 1), 0, new byte[0], 0,
                -1, Set.of(MEMBER, other), 2, config.blockMaxBytes(), config.maxMessageBytes(),
                BuildIdentity.current(), "").write(store);

        assertThat(runToHeight(config, base, tip + 1)).isGreaterThan(tip);
    }

    private static void copyTree(Path source, Path target) throws Exception {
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

    /**
     * The member-key binding lapses past the target: after the documented key rotation (user guide §14.2) the node
     * starts with its new key on a store cut over for the old one. The old key stays the chain's fixed proposer
     * (ADR-073 D9), so the rotated key joins it as a second member; the node starts and waits for a quorum.
     */
    @Test
    void keyRotationAfterTheTargetStarts() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 2);
        Path store = base.resolve(CHAIN_ID);
        cutoverMarker(config, MEMBER, tip - 1, blockHash(store, tip - 1), -1, BuildIdentity.current()).write(store);
        byte[] rotatedSeed = filled(77);
        String rotated = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(rotatedSeed));
        try (AppLedgerStore ledger = new AppLedgerStore(store.toString(), LoggerFactory.getLogger(getClass()),
                identity)) {
            ledger.metaPutString("member_epochs", "0|1|" + MEMBER + ";" + (tip + 1) + "|2|" + MEMBER + ","
                    + rotated);
        }
        AppChainConfig rotatedConfig = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexFormat.of().formatHex(rotatedSeed))
                .memberKeysHex(Set.of(MEMBER, rotated))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId("cutover-start")
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();

        AppLedgerRuntime rotatedNode = runtime(rotatedConfig, base);
        try {
            rotatedNode.start();
            assertThat(rotatedNode.tipHeight()).isEqualTo(tip);
        } finally {
            rotatedNode.close();
        }

        // At the target itself the marker still names the member it was written for.
        cutoverMarker(config, MEMBER, tip, blockHash(store, tip), -1, BuildIdentity.current()).write(store);
        assertStartRefused(rotatedConfig, base, "it was written for member " + MEMBER);
    }

    /** A direct admin membership change waits until one block past the target (ADR-068 D7). */
    @Test
    void adminMembershipChangeAtTheTargetIsRefusedUntilOneBlockPast() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 1);
        Path store = base.resolve(CHAIN_ID);
        cutoverMarker(config, MEMBER, tip, tipHash(store), -1, BuildIdentity.current()).write(store);

        AppLedgerRuntime runtime = runtime(config, base);
        try {
            runtime.start();
            assertThatThrownBy(runtime::resetMembers)
                    .isInstanceOfSatisfying(org.yanoproject.x.framework.api.appchain.MembershipChangeRejectedException
                            .class, rejected -> assertThat(rejected.code()).isEqualTo(
                            org.yanoproject.x.framework.api.appchain.MembershipChangeRejectedException
                                    .CUTOVER_TARGET_NOT_PASSED))
                    .hasMessageContaining("finalize one block past the cutover target first");
            runtime.submit("orders", "past".getBytes(StandardCharsets.UTF_8));
            long deadline = System.currentTimeMillis() + 10_000;
            while (runtime.tipHeight() <= tip && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertThat(runtime.tipHeight()).isGreaterThan(tip);
            runtime.resetMembers();
        } finally {
            runtime.close();
        }
    }

    /**
     * An existing chain whose membership after the tip breaks the D11 floor (here an admin epoch the old build
     * applied without the check) is refused at start with the floor error, instead of trimming its pool away.
     */
    @Test
    void existingChainBelowTheFloorIsRefusedAtStart() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 200_000);
        long tip = runToHeight(config, base, 1);
        assertThat(AppChainEngine.reserveFloorViolation(config, 1)).isNull();
        assertThat(AppChainEngine.reserveFloorViolation(config, 20)).isNotNull();
        List<String> twenty = new ArrayList<>(List.of(MEMBER));
        for (int fill = 1; fill < 20; fill++) {
            twenty.add(HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(filled(fill))));
        }
        try (AppLedgerStore ledger = new AppLedgerStore(base.resolve(CHAIN_ID).toString(),
                LoggerFactory.getLogger(getClass()), identity)) {
            ledger.metaPutString("member_epochs", "0|1|" + MEMBER + ";" + (tip + 1) + "|11|"
                    + String.join(",", twenty));
        }

        assertStartRefused(config, base, "REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET");
    }

    /**
     * T6(f) pruning hold. While the marker holds pruning at the lowest laggard tip, a forced prune leaves every body
     * above it; once the operator releases the hold, the next prune takes them.
     */
    @Test
    void bodyPruningIsHeldAtTheLaggardTipUntilReleased() throws Exception {
        Path base = directory.resolve("ledger");
        AppChainConfig config = config(base, 0);
        long tip = runToHeight(config, base, 4);
        Path store = base.resolve(CHAIN_ID);
        cutoverMarker(config, MEMBER, tip, tipHash(store), 1, BuildIdentity.current()).write(store);

        AppLedgerRuntime runtime = runtime(config, base);
        try {
            runtime.start();
            assertThat(runtime.pruneBodiesBelowForTesting(tip)).as("only the laggard's own heights").isEqualTo(1);
            assertThat(runtime.pruneBodiesBelowForTesting(tip)).isZero();

            AppChainCutover.releasePruningHold(store);
            assertThat(CutoverMarker.read(store).pruningHeld()).isFalse();
            assertThat(runtime.pruneBodiesBelowForTesting(tip)).as("released: every body up to the horizon")
                    .isEqualTo(Math.toIntExact(tip - 1));
        } finally {
            runtime.close();
        }
    }

    // ------------------------------------------------------------------

    private CutoverMarker cutoverMarker(AppChainConfig config, String member, long target, byte[] targetHash,
                                        long pruningFloor, BuildIdentity build) {
        return new CutoverMarker(CHAIN_ID, CutoverMarker.ORIGIN_CUTOVER, member, target, targetHash, 0, new byte[0],
                0, pruningFloor, Set.of(MEMBER), 1, config.blockMaxBytes(), config.maxMessageBytes(), build, "");
    }

    private void assertStartRefused(AppChainConfig config, Path base, String reason) {
        AppLedgerRuntime refused = runtime(config, base);
        try {
            assertThatThrownBy(refused::start).hasStackTraceContaining(reason);
        } finally {
            refused.close();
        }
    }

    /** Start, submit until the tip reaches {@code height}, stop; returns the tip. */
    private long runToHeight(AppChainConfig config, Path base, long height) throws Exception {
        AppLedgerRuntime runtime = runtime(config, base);
        try {
            runtime.start();
            long deadline = System.currentTimeMillis() + 30_000;
            int sent = 0;
            while (runtime.tipHeight() < height && System.currentTimeMillis() < deadline) {
                runtime.submit("orders", ("m" + sent++).getBytes(StandardCharsets.UTF_8));
                long next = runtime.tipHeight() + 1;
                long wait = System.currentTimeMillis() + 5_000;
                while (runtime.tipHeight() < next && System.currentTimeMillis() < wait) {
                    Thread.sleep(25);
                }
            }
            assertThat(runtime.tipHeight()).isGreaterThanOrEqualTo(height);
            identity = runtime.stateCommitmentIdentity().orElseThrow();
            return runtime.tipHeight();
        } finally {
            runtime.close();
        }
    }

    private byte[] tipHash(Path store) {
        try (AppChainCutover.StoreReader reader = new AppChainCutover.StoreReader(store)) {
            return reader.tipHash();
        }
    }

    private byte[] blockHash(Path store, long height) {
        try (AppChainCutover.StoreReader reader = new AppChainCutover.StoreReader(store)) {
            return AppBlockCodec.blockHash(AppBlockCodec.deserialize(reader.blockBytes(height)));
        }
    }

    private static Map<String, String> files(Path dir) throws Exception {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                files.put(dir.relativize(file).toString(), HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return files;
    }

    private AppLedgerRuntime runtime(AppChainConfig config, Path base) {
        return new AppLedgerRuntime(config, MAGIC, null, new Machine(), base.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private static AppChainConfig config(Path base, long blockMaxBytes) {
        AppChainConfig.Builder builder = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId("cutover-start")
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()));
        if (blockMaxBytes > 0) {
            builder.blockMaxBytes(blockMaxBytes).maxMessageBytes(8_192);
        }
        return builder.build();
    }

    private static byte[] filled(int fill) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static final class Machine implements AppStateMachine {
        @Override
        public String id() {
            return "cutover-start";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            context.messages().forEach(message -> writer.put(message.getMessageId(), message.getBody()));
        }
    }
}
