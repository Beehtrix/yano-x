package org.yanoproject.x.assets.cardano.gateway;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.enterprise;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.filled;

/**
 * ADR-065 in the settlement runtime: the open-vault executor settings and their startup checks (C3, the size guard),
 * the committed reads of the payments ledger's open-vault state (cross-checked against the ledger's own codecs), and
 * the lanes derived from the committed registry (D12).
 */
class OpenVaultRuntimeTest {
    static final String CHAIN = "payments-1";
    static final String GENESIS = "6c".repeat(32);
    static final Hash32 DOMAIN = GatewayIds.domainId(0, 42, CHAIN, Hash32.ofHex(GENESIS), "asset-payments",
            "anchored-claim-vault-v1", 1);
    static final String ANCHOR_POLICY = "c1".repeat(28);
    static final byte[] ANCHOR_HASH = filled(28, 0x21);
    static final String EXIT_POLICY = "d1".repeat(28);
    static final byte[] EXIT_HASH = filled(28, 0x31);
    static final String FINGERPRINT = "fa".repeat(32);
    // ADR-066 D8 (Codex N3): the dedicated vault its pins derive, which a settling node checks at startup.
    static final byte[] VAULT_HASH = DedicatedVaults.standalone();
    static final String SHARD_POLICY = AssetSettlementTasksTest.SHARD_POLICY;
    static final String OPEN_SHARD_POLICY = SettlementFixtures.shardPolicy(0xa9);
    static final long OPEN_FLOOR = 3_000_000;
    static final AssetId LANE = AssetId.ofHex("7a".repeat(28), "55534454");

    static OpenVaultBackend.Parameters parameters(OpenVaultBackend backend, long floor) {
        return new OpenVaultBackend.Parameters(DOMAIN, 0, new VaultPins.Anchor(HexFormat.of().parseHex(ANCHOR_POLICY),
                new byte[0], ANCHOR_HASH, HexFormat.of().parseHex(GENESIS),
                "asset-payments".getBytes(StandardCharsets.UTF_8), "mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII),
                HexFormat.of().parseHex(FINGERPRINT)), HexFormat.of().parseHex(OPEN_SHARD_POLICY),
                HexFormat.of().parseHex(EXIT_POLICY), EXIT_HASH, "ap/claim/".getBytes(StandardCharsets.US_ASCII),
                "ap/deposit/".getBytes(StandardCharsets.US_ASCII), "ap/x/".getBytes(StandardCharsets.US_ASCII),
                "ap/domain-status".getBytes(StandardCharsets.US_ASCII), 16, 8, BigInteger.valueOf(floor),
                AssetSettlementSettings.EXIT_DELAY_FLOOR_MS, AssetSettlementSettings.EXIT_DELAY_CEILING_MS,
                604_800_000L);
    }

    static Map<String, String> config(OpenVaultBackend backend) {
        byte[] shardHash = HexFormat.of().parseHex(SHARD_POLICY);
        Map<String, String> config = new LinkedHashMap<>();
        config.put("domain.address-network-id", "0");
        config.put("domain.network-magic", "42");
        config.put("domain.chain-id", CHAIN);
        config.put("domain.genesis-id", GENESIS);
        config.put("vaults.0.asset", "f0".repeat(28) + ".5553444d");
        config.put("vaults.0.script-hash", HexFormat.of().formatHex(VAULT_HASH));
        config.put("vaults.0.address", enterprise(VAULT_HASH));
        config.put("vaults.0.shard-policy-id", SHARD_POLICY);
        config.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(shardHash));
        config.put("vaults.0.shard-address", enterprise(shardHash));
        config.put("vaults.0.shard-seed", SettlementFixtures.seed(0xa2));
        config.put("vaults.0.script-ref", "65".repeat(32) + "#0");
        config.put("vaults.0.shard-script-ref", "65".repeat(32) + "#1");
        config.put("anchor.thread-policy-id", ANCHOR_POLICY);
        config.put("anchor.thread-asset-name", "");
        config.put("anchor.script-hash", HexFormat.of().formatHex(ANCHOR_HASH));
        config.put("anchor.genesis-id", GENESIS);
        config.put("anchor.application-id", "asset-payments");
        config.put("anchor.commitment-profile", "mpf-blake2b256-v1");
        config.put("anchor.format-fingerprint", FINGERPRINT);
        config.put("exit-mode.policy-id", EXIT_POLICY);
        config.put("exit-mode.script-hash", HexFormat.of().formatHex(EXIT_HASH));
        config.put("continuation-floor", "2000000");
        config.put("slot.zero-time-ms", "0");
        config.put("slot.zero-slot", "0");
        config.put("slot.length-ms", "1000");
        OpenVaultBackend.Scripts scripts = backend.derive(parameters(backend, OPEN_FLOOR));
        byte[] openShard = HexFormat.of().parseHex(OPEN_SHARD_POLICY);
        config.put("open-vault.script-hash", HexFormat.of().formatHex(scripts.vaultHash()));
        config.put("open-vault.address", enterprise(scripts.vaultHash()));
        config.put("open-vault.shard-policy", OPEN_SHARD_POLICY);
        config.put("open-vault.shard-address", enterprise(openShard));
        config.put("open-vault.shard-seed", SettlementFixtures.seed(0xa9));
        config.put("open-vault.backend", backend.id());
        config.put("open-vault.exit-delegate-hash", HexFormat.of().formatHex(scripts.exitDelegateHash()));
        config.put("open-vault.continuation-floor", Long.toString(OPEN_FLOOR));
        config.put("open-vault.script-ref", "66".repeat(32) + "#0");
        config.put("open-vault.shard-script-ref", "66".repeat(32) + "#1");
        config.put("open-vault.exit-delegate-script-ref", "66".repeat(32) + "#2");
        return config;
    }

    // ------------------------------------------------------------------ startup (C3, size guard)

    @Test
    void theOpenVaultPinsMustBeTheSelectedBackendsScriptsForTheParameters() {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            AssetSettlementSettings settings = AssetSettlementSettings.parse(config(backend));
            assertThat(settings.openVault()).isPresent();
            VaultPins lane = settings.openVault().get().pins().lane(LANE);
            assertThat(lane.vaultId()).isEqualTo(GatewayIds.laneId(DOMAIN, LANE));
            assertThat(lane.shardSetId()).isEqualTo(GatewayIds.openVaultId(DOMAIN));
            assertThat(lane.continuationFloor()).isEqualTo(BigInteger.valueOf(OPEN_FLOOR));
            assertThat(settings.scriptRefs(lane).vault().index()).isZero();
        }
        // The genesis floor is a script parameter: another floor names another script.
        Map<String, String> floor = config(OpenVaultBackend.AIKEN);
        floor.put("open-vault.continuation-floor", Long.toString(OPEN_FLOOR + 1));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(floor)).hasMessageContaining("open-vault.script-hash");
        // The other backend's script for the same parameters is refused (D15).
        Map<String, String> backend = config(OpenVaultBackend.AIKEN);
        backend.put("open-vault.backend", "julc");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(backend)).hasMessageContaining("julc open vault");
        Map<String, String> delegate = config(OpenVaultBackend.AIKEN);
        delegate.put("open-vault.exit-delegate-hash", "00".repeat(28));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(delegate))
                .hasMessageContaining("open-vault.exit-delegate-hash");
        Map<String, String> unknown = config(OpenVaultBackend.AIKEN);
        unknown.put("open-vault.max-lanes", "64");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(unknown)).hasMessageContaining("open-vault.max-lanes");
        Map<String, String> blank = config(OpenVaultBackend.AIKEN);
        blank.put("open-vault.address", "");
        assertThatThrownBy(() -> AssetSettlementSettings.parse(blank)).hasMessageContaining("open-vault.address is"
                + " required");
        Map<String, String> shard = config(OpenVaultBackend.AIKEN);
        shard.put("open-vault.shard-address", enterprise(VAULT_HASH));
        assertThatThrownBy(() -> AssetSettlementSettings.parse(shard)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMaxPauseOutsideTheScriptsBoundsIsRefusedAtStartup() {
        // The scripts accept a status proof only for maxPauseMs in [72 h, 30 d]: outside, the NORMAL permissionless
        // Exit could never be built, so the node refuses the setting rather than derive such a vault.
        for (String outside : java.util.List.of("0", Long.toString(72L * 3_600_000 - 1),
                Long.toString(30L * 24 * 3_600_000 + 1))) {
            Map<String, String> pause = config(OpenVaultBackend.AIKEN);
            pause.put("max-pause-ms", outside);
            assertThatThrownBy(() -> AssetSettlementSettings.parse(pause)).hasMessageContaining("max-pause-ms");
        }
        for (String edge : java.util.List.of(Long.toString(72L * 3_600_000), Long.toString(30L * 24 * 3_600_000))) {
            Map<String, String> pause = config(OpenVaultBackend.AIKEN);
            pause.put("max-pause-ms", edge);
            // In bounds: the bound passes, and the open vault's pins (derived at the default 7 d) then name another
            // script; the dedicated vault is re-derived for the pause, so the open vault's check is the one that fails.
            Map<String, String> rederived = DedicatedVaults.derive(pause);
            assertThatThrownBy(() -> AssetSettlementSettings.parse(rederived))
                    .hasMessageContaining("open-vault.script-hash");
        }
    }

    @Test
    void anAppliedScriptAtTheSizeGuardIsRefusedWithAPointerToAiken() {
        OpenVaultBackend.Scripts real = OpenVaultBackend.AIKEN.derive(parameters(OpenVaultBackend.AIKEN, OPEN_FLOOR));
        OpenVaultBackend.requireWithinGuard(real);
        OpenVaultBackend.Scripts big = new OpenVaultBackend.Scripts(OpenVaultBackend.JULC, real.exitDelegateFlat(),
                real.exitDelegateHash(), new byte[OpenVaultBackend.SIZE_GUARD_BYTES], real.vaultHash(),
                real.vaultAddress());
        assertThatThrownBy(() -> OpenVaultBackend.requireWithinGuard(big))
                .hasMessageContaining("open-vault.backend = aiken");
        // Both shipped backends fit the guard for a deployment's parameters.
        OpenVaultBackend.requireWithinGuard(OpenVaultBackend.JULC.derive(parameters(OpenVaultBackend.JULC,
                OPEN_FLOOR)));
    }

    // ------------------------------------------------------------------ committed reads (D12, D16)

    static CommittedClaims committed(Map<String, byte[]> answers) {
        return new CommittedClaims((path, request) -> answers.getOrDefault(path + ":"
                + HexFormat.of().formatHex(request), new byte[0]));
    }

    @Test
    void theRuntimeReadsTheLedgersOpenVaultRecordsAsTheLedgerWritesThem() {
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config(OpenVaultBackend.AIKEN));
        byte[] openHash = settings.openVault().orElseThrow().pins().scriptHash();
        Hash32 laneId = GatewayIds.laneId(DOMAIN, LANE);
        AssetId dedicatedAsset = AssetId.ofHex("f0".repeat(28), "5553444d");
        Hash32 dedicated = GatewayIds.vaultId(DOMAIN, dedicatedAsset, 0);
        Hash32 forged = GatewayIds.laneId(DOMAIN, AssetId.ofHex("7e".repeat(28), "00"));
        Map<String, byte[]> answers = new HashMap<>();
        answers.put(OpenVaultQueries.LANES + ":", PaymentsRecords.encodeLanes(List.of(laneId, forged)));
        answers.put(SettlementQueries.REGISTRY + ":" + laneId.hex(), new PaymentsRecords.RegistryEntryV1(laneId,
                LANE, openHash, "addr", PaymentsRecords.AssetStatus.ACTIVE, 0, 7, "USDT", 6).encode());
        // A lane id whose entry names another script is never a lane of this open vault.
        answers.put(SettlementQueries.REGISTRY + ":" + forged.hex(), new PaymentsRecords.RegistryEntryV1(forged,
                AssetId.ofHex("7e".repeat(28), "00"), VAULT_HASH, "addr", PaymentsRecords.AssetStatus.ACTIVE, 0, 7,
                "X", 0).encode());
        answers.put(SettlementQueries.REGISTRY + ":" + dedicated.hex(), new PaymentsRecords.RegistryEntryV1(dedicated,
                dedicatedAsset, VAULT_HASH, "addr", PaymentsRecords.AssetStatus.ACTIVE, 0, 0, "USDM", 6).encode());
        answers.put(OpenVaultQueries.OPEN_VAULT_GATE + ":", PaymentsRecords.OpenVaultGateV1.NONE
                .withShardBootstrap(Hash32.of(filled(32, 1))).encode());
        CommittedClaims committed = committed(answers);

        assertThat(CommittedClaims.LANES).isEqualTo(OpenVaultQueries.LANES);
        assertThat(CommittedClaims.EXIT_MODE).isEqualTo(OpenVaultQueries.EXIT_MODE);
        assertThat(CommittedClaims.OPEN_VAULT_GATE).isEqualTo(OpenVaultQueries.OPEN_VAULT_GATE);
        assertThat(committed.lanes()).contains(List.of(laneId, forged));
        assertThat(OpenVaultLanes.lanes(settings, committed)).extracting(VaultPins::vaultId).containsExactly(laneId);
        assertThat(OpenVaultLanes.lane(settings, committed, dedicated)).isEmpty();
        assertThat(OpenVaultLanes.listedLane(settings, committed, LANE)).isPresent();
        assertThat(OpenVaultLanes.listedLane(settings, committed, AssetId.ofHex("7f".repeat(28), "01"))).isEmpty();
        assertThat(OpenVaultLanes.all(settings, committed)).hasSize(2);
        VaultPins lane = OpenVaultLanes.lane(settings, committed, laneId).orElseThrow();
        assertThat(OpenVaultLanes.shardSet(lane, committed).orElseThrow()).contains(laneId, forged);
        assertThat(OpenVaultLanes.shardSet(settings.pins().getFirst(), committed))
                .contains(Set.of(settings.pins().getFirst().vaultId()));
        assertThat(committed.openVaultGate()).contains(new CommittedClaims.Gate(true, false));

        // The exit-mode freeze: absent until recorded, then present (D16).
        assertThat(committed.exitModeRecorded()).contains(false);
        answers.put(OpenVaultQueries.EXIT_MODE + ":", new PaymentsRecords.ExitModeV1(Hash32.of(filled(32, 2)),
                Hash32.of(filled(32, 3)), 9, 10, 11).encode());
        assertThat(committed.exitModeRecorded()).contains(true);
        // A failed read is unknown, never a freeze or a lane list.
        CommittedClaims failing = new CommittedClaims((path, request) -> {
            throw new IllegalStateException("unavailable");
        });
        assertThat(failing.exitModeRecorded()).isEmpty();
        assertThat(failing.lanes()).isEmpty();
        assertThat(OpenVaultLanes.lanes(settings, failing)).isEmpty();
    }

    /**
     * ADR-059 D8g §7: in exit mode the doctor warns when this node cannot serve the domain status leaf's proof at the
     * frozen height; before exit mode, or with the proof served, it says nothing.
     */
    @Test
    void theDoctorWarnsWhenTheFrozenHeightsStatusProofIsNotServed() {
        OpenVaultPins pins = AssetSettlementSettings.parse(config(OpenVaultBackend.AIKEN)).openVault().orElseThrow()
                .pins();
        Map<String, byte[]> answers = new HashMap<>();
        CommittedClaims committed = new CommittedClaims((path, request) -> answers.get(path));
        NodeL1View l1 = new NodeL1View(() -> null);
        Map<Long, byte[]> served = new HashMap<>();
        NodeStateProofs.AtHeight proofs = (height, key) -> Optional.ofNullable(served.get(height)).filter(value ->
                java.util.Arrays.equals(key, pins.domainStatusKey())).map(value -> new NodeStateProofs.NativeProof(
                height, new byte[32], key, value, new byte[0]));

        assertThat(OpenVaultDoctor.check(pins, l1, committed, Optional.of(proofs))).isEmpty();
        answers.put(OpenVaultQueries.EXIT_MODE, new PaymentsRecords.ExitModeV1(Hash32.of(filled(32, 2)),
                Hash32.of(filled(32, 3)), 9, 10, 11).encode());
        assertThat(OpenVaultDoctor.check(pins, l1, committed, Optional.of(proofs))).singleElement().asString()
                .contains("frozen height 9");
        served.put(9L, new byte[] {1});
        assertThat(OpenVaultDoctor.check(pins, l1, committed, Optional.of(proofs))).isEmpty();
        // Without a proof service there is nothing to tell.
        served.clear();
        assertThat(OpenVaultDoctor.check(pins, l1, committed)).isEmpty();
    }
}
