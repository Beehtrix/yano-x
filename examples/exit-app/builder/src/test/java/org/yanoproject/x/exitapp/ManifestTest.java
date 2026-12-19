package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;

import java.io.InputStream;
import java.math.BigInteger;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The manifest: the devnet example (written by {@code gw exit-manifest} from a live deployment) parses, every field
 * checks out and every pinned script re-derives from its parameters; each broken field is refused with its path.
 */
class ManifestTest {
    static ObjectNode example() throws Exception {
        try (InputStream in = ManifestTest.class.getResourceAsStream("/devnet-exit-manifest.json")) {
            return (ObjectNode) TestChain.JSON.readTree(in);
        }
    }

    static ObjectNode obj(com.fasterxml.jackson.databind.JsonNode node, String name) {
        return (ObjectNode) node.get(name);
    }

    static com.fasterxml.jackson.databind.node.ArrayNode arr(com.fasterxml.jackson.databind.JsonNode node,
                                                             String name) {
        return (com.fasterxml.jackson.databind.node.ArrayNode) node.get(name);
    }

    static ExitManifest parse(ObjectNode node) throws Exception {
        return ExitManifest.parse(TestChain.JSON.writeValueAsBytes(node));
    }

    static void refused(Consumer<ObjectNode> edit, String path, String rule) throws Exception {
        ObjectNode node = example();
        edit.accept(node);
        assertThatThrownBy(() -> Deployment.of(parse(node), Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining(path)
                .hasMessageContaining(rule);
    }

    /** A shard pin is the profile backend's shard of its seed: another backend or another seed is refused. */
    @Test
    void aShardPinOfAnotherBackendOrSeedIsRefused() throws Exception {
        refused(node -> ((ObjectNode) node.get("profile")).put("shardBackend", "aiken"), "dedicatedVaults[0]",
                "aiken native shard");
        refused(node -> ((ObjectNode) node.withArray("dedicatedVaults").get(0).get("shard")).put("seed",
                "11".repeat(32) + "#0"), "dedicatedVaults[0]", "shard of its seed");
        refused(node -> ((ObjectNode) node.get("openVault").get("shard")).put("seed", "11".repeat(32) + "#0"),
                "openVault", "shard of its seed");
        refused(node -> ((ObjectNode) node.withArray("dedicatedVaults").get(0).get("shard")).remove("seed"),
                "dedicatedVaults[0]", "shard seed");
    }

    @Test
    void theDevnetManifestIsValidAndEveryPinnedScriptDerivesFromItsParameters() throws Exception {
        ExitManifest manifest = parse(example());
        Deployment deployment = Deployment.of(manifest, ManifestDerivations.escapeScripts(manifest));

        assertThat(ManifestDerivations.problems(deployment)).isEmpty();
        assertThat(deployment.scripts().exitMode()).isPresent();
        assertThat(deployment.scripts().inbox()).isPresent();
        assertThat(deployment.dedicated()).hasSize(2);
        assertThat(deployment.open()).isPresent();
        assertThat(deployment.targets()).hasSize(4);
        assertThat(deployment.scriptOutputAddresses()).hasSize(8)
                .anySatisfy(address -> assertThat(address).isEqualTo(deployment.exitPins().inboxAddress()))
                .anySatisfy(address -> assertThat(address).isEqualTo(deployment.exitPins().threadAddress()));
        assertThat(deployment.withdrawalScriptCredentials()).singleElement()
                .isEqualTo(deployment.open().get().pins().open().exitDelegateHash());
        assertThat(parse((ObjectNode) TestChain.JSON.readTree(manifest.toJson()))).isEqualTo(manifest);
    }

    @Test
    void aDerivationThatDisagreesIsReported() throws Exception {
        ObjectNode node = example();
        obj(node, "openVault").put("continuationFloor", "3000000");
        arr(node, "dedicatedVaults").forEach(v -> ((ObjectNode) v).put("continuationFloor", "2000001"));
        ExitManifest manifest = parse(node);
        Deployment deployment = Deployment.of(manifest, Deployment.EscapeScripts.NONE);
        assertThat(ManifestDerivations.problems(deployment)).hasSize(3)
                .anyMatch(problem -> problem.startsWith("openVault:"))
                .anyMatch(problem -> problem.startsWith("dedicatedVaults[index 0]"));

        ObjectNode timing = example();
        obj(timing, "exitMode").put("heartbeatTimeoutMs", 2 * 86_400_000L);
        Deployment wrongTiming = Deployment.of(parse(timing), Deployment.EscapeScripts.NONE);
        assertThat(ManifestDerivations.problems(wrongTiming)).anyMatch(p -> p.startsWith("exitMode/forcedInbox"));
        assertThat(ManifestDerivations.escapeScripts(parse(timing)).exitMode()).isEmpty();
    }

    @Test
    void everyBrokenFieldIsRefusedWithItsPath() throws Exception {
        refused(m -> m.put("format", "yano-x-exit-manifest/v2"), "format", "must be");
        refused(m -> m.put("networkId", 16), "networkId", "0 to 15");
        refused(m -> m.remove("slotConfig"), "slotConfig", "required");
        refused(m -> m.put("chainId", "another-chain"), "chain.domainId", "derived from");
        refused(m -> obj(m, "chain").put("genesisId", "abcd"), "chain.genesisId", "32");
        refused(m -> obj(m, "anchor").put("scriptHash", "AB".repeat(28)), "anchor", "lowercase hex");
        refused(m -> obj(m, "exitMode").put("address", obj(m, "forcedInbox").get("address").asText()),
                "exitMode.address", "is not");
        refused(m -> ((ObjectNode) arr(m, "dedicatedVaults").get(0)).put("vaultId", "00".repeat(32)),
                "dedicatedVaults[0].vaultId", "(domain, unit, 0)");
        refused(m -> ((ObjectNode) arr(m, "dedicatedVaults").get(1)).put("address",
                arr(m, "dedicatedVaults").get(0).get("address").asText()), "dedicatedVaults[1]", "address");
        refused(m -> obj(arr(m, "dedicatedVaults").get(0), "shard").put("scriptHash",
                "11".repeat(28)), "dedicatedVaults[0]", "shard");
        refused(m -> obj(arr(m, "dedicatedVaults").get(0), "referenceScripts").put("vault",
                "nothex#0"), "dedicatedVaults[0].referenceScripts.vault", "outpoint");
        refused(m -> ((ObjectNode) arr(m, "dedicatedVaults").get(1)).put("index", 0), "dedicatedVaults[1].index",
                "unique");
        refused(m -> ((ObjectNode) arr(obj(m, "openVault"), "lanes").get(0)).put("laneId", "00".repeat(32)),
                "openVault.lanes[0].laneId", "is ");
        refused(m -> obj(m, "openVault").put("backend", "plutarch"), "openVault.backend", "aiken or julc");
        refused(m -> obj(m, "openVault").put("vaultId", "00".repeat(32)), "openVault.vaultId", "OpenVaultId");
        refused(m -> obj(m, "keys").put("exitPrefix", ""), "keys.exitPrefix", "bytes");
        refused(m -> m.putObject("dataAvailability").put("mode", "full"), "dataAvailability.mode",
                "published, member-retention or none");
        refused(m -> m.putObject("dataAvailability").put("mode", "published").put("checkpointIntervalBlocks", 999),
                "dataAvailability.checkpointIntervalBlocks", "at least 1000");
        refused(m -> m.putObject("dataAvailability").put("mode", "published").putArray("notices").add(""),
                "dataAvailability.notices", "at most 8 non-empty texts");
    }

    /** ADR-059 D8g §7 (r28): the optional data-availability mode and the checkpoint interval of published data. */
    @Test
    void theDataAvailabilityModeIsOptionalAndDefaultsTheCheckpointInterval() throws Exception {
        assertThat(Deployment.of(parse(example()), Deployment.EscapeScripts.NONE).dataAvailability())
                .isEqualTo(DataAvailabilityMode.UNSTATED);
        ObjectNode stated = example();
        stated.putObject("dataAvailability").put("mode", "member-retention");
        Deployment deployment = Deployment.of(parse(stated), Deployment.EscapeScripts.NONE);
        assertThat(deployment.dataAvailability().label()).isEqualTo("MEMBER_RETENTION");
        assertThat(deployment.checkpointIntervalBlocks()).isEqualTo(86_400);
        stated.putObject("dataAvailability").put("mode", "none").put("checkpointIntervalBlocks", 5_000);
        Deployment none = Deployment.of(parse(stated), Deployment.EscapeScripts.NONE);
        assertThat(none.dataAvailability().label()).isEqualTo("OPERATORS_ONLY");
        assertThat(none.checkpointIntervalBlocks()).isEqualTo(5_000);
        assertThat(none.dataAvailabilityNotices()).isEmpty();
        stated.putObject("dataAvailability").put("mode", "published").putArray("notices")
                .add("local files only (demo)").add("no independent store declared");
        assertThat(Deployment.of(parse(stated), Deployment.EscapeScripts.NONE).dataAvailabilityNotices())
                .containsExactly("local files only (demo)", "no independent store declared");
    }

    @Test
    void anUnknownFieldIsNotSilentlyIgnored() throws Exception {
        ObjectNode node = example();
        node.put("sneaky", true);
        assertThatThrownBy(() -> parse(node)).isInstanceOf(UnrecognizedPropertyException.class);
    }

    @Test
    void aCip113VaultChecksItsSmartWalletAndShardAndExposesItsAllowLists() throws Exception {
        ObjectNode node = example();
        ExitManifest base = parse(node);
        Deployment deployment = Deployment.of(base, Deployment.EscapeScripts.NONE);
        byte[] plb = TestChain.ascii("plb-script-hash-of-28-bytes!");
        AssetId asset = AssetId.of(TestChain.ascii("policy-of-the-cip113-token!!"), TestChain.ascii("USDX"));
        var shard = ShardBackend.JULC.deriveProgrammable(new byte[32], 0, 0);
        byte[] shardPolicy = shard.scriptHash();
        ProgrammableBackend.Parameters parameters = new ProgrammableBackend.Parameters(deployment.domainId(), asset, 0,
                0, deployment.anchor(), shardPolicy, deployment.exitPins().exitPolicyId(),
                deployment.exitPins().exitScriptHash(), deployment.claimPrefix(), deployment.depositPrefix(),
                deployment.exitPrefix(), deployment.statusKey(), 16, 8, BigInteger.valueOf(2_000_000),
                base.profile().exitDelayFloorMs(), base.profile().exitDelayCeilingMs(), base.exitMode().maxPauseMs(),
                plb, 1024);
        ProgrammableBackend.Custody custody = ProgrammableBackend.JULC.derive(parameters);
        byte[] dispatcher = TestChain.ascii("dispatcher-script-hash-28-by");
        byte[] transfer = TestChain.ascii("transfer-script-hash-28-byte");
        ObjectNode vault = arr(node, "cip113Vaults").addObject();
        vault.put("index", 7);
        vault.put("unit", Codec.unit(asset));
        vault.put("vaultId", GatewayIds.vaultId(deployment.domainId(), asset, 0).hex());
        vault.put("ordinal", 0);
        vault.put("backend", "julc");
        vault.put("scriptHash", Codec.hex(custody.custodyHash()));
        vault.put("exitDelegateHash", Codec.hex(custody.exitDelegateHash()));
        vault.put("address", Codec.bech32(custody.smartWallet()));
        vault.put("continuationFloor", "2000000");
        vault.put("maxInlineDatumBytes", 1024);
        ObjectNode shardNode = vault.putObject("shard").put("policyId", Codec.hex(shardPolicy)).put("scriptHash",
                Codec.hex(shard.scriptHash())).put("address", Codec.bech32(shard.address()))
                .put("seed", "00".repeat(32) + "#0");
        String ref = "ab".repeat(32) + "#0";
        vault.putObject("referenceScripts").put("vault", ref).put("shard", ref);
        ObjectNode d = vault.putObject("deployment");
        d.put("plbHash", Codec.hex(plb));
        d.put("paramsPolicy", "21".repeat(28));
        d.put("registryNodePolicy", "22".repeat(28));
        d.put("paramsUtxoAt", Codec.bech32(Codec.enterpriseScript(TestChain.ascii("params-policy-script-28bytes"),
                0)));
        d.put("registryUtxosAt", Codec.bech32(Codec.enterpriseScript(TestChain.ascii("registry-policy-script-28-b!"),
                0)));
        d.put("substandard", "yano-x-test");
        d.putArray("referenceScripts").add(ref);
        d.putArray("hookScriptHashes").add("33".repeat(28));
        vault.putArray("approvedTuples").addObject().put("dispatcher", Codec.hex(dispatcher))
                .put("issuanceLogic", "44".repeat(28)).put("transfer", Codec.hex(transfer))
                .put("thirdParty", "55".repeat(28)).put("keys", 0).put("transferDelegate", Codec.hex(transfer))
                .put("thirdPartyDelegate", "55".repeat(28)).put("unfrackingDelegate", "00".repeat(28));

        // The custody type drives the shard derivation: the native shard of the same seed is refused.
        var nativeShard = ShardBackend.JULC.derive(new byte[32], 0, 0);
        shardNode.put("policyId", Codec.hex(nativeShard.scriptHash())).put("scriptHash",
                Codec.hex(nativeShard.scriptHash())).put("address", Codec.bech32(nativeShard.address()));
        assertThatThrownBy(() -> Deployment.of(parse(node), Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining("CIP-113 shard");
        shardNode.put("policyId", Codec.hex(shardPolicy)).put("scriptHash", Codec.hex(shard.scriptHash()))
                .put("address", Codec.bech32(shard.address()));

        Deployment withCip113 = Deployment.of(parse(node), Deployment.EscapeScripts.NONE);
        assertThat(ManifestDerivations.problems(withCip113)).noneMatch(p -> p.startsWith("cip113Vaults"));
        assertThat(withCip113.cip113()).singleElement().satisfies(c -> assertThat(c.pins().cip113()).isTrue());
        assertThat(withCip113.smartWalletPaymentScriptHashes()).singleElement().isEqualTo(plb);
        List<byte[]> withdrawals = withCip113.withdrawalScriptCredentials();
        assertThat(withdrawals).hasSize(6).anySatisfy(h -> assertThat(h).isEqualTo(dispatcher))
                .anySatisfy(h -> assertThat(h).isEqualTo(custody.exitDelegateHash()));
        assertThat(withCip113.targets()).anySatisfy(t -> assertThat(t.kind()).isEqualTo(Deployment.VaultKind.CIP113));

        // The smart wallet must be base(Script(PLB), Script(h)).
        vault.put("address", Codec.bech32(Codec.enterpriseScript(custody.custodyHash(), 0)));
        assertThatThrownBy(() -> Deployment.of(parse(node), Deployment.EscapeScripts.NONE))
                .isInstanceOf(Deployment.ManifestException.class).hasMessageContaining("smart wallet");
        // A pinned h that is not this backend's custody script of these parameters is a derivation problem.
        vault.put("address", Codec.bech32(custody.smartWallet()));
        vault.put("maxInlineDatumBytes", 2048);
        assertThat(ManifestDerivations.problems(Deployment.of(parse(node), Deployment.EscapeScripts.NONE)))
                .anyMatch(p -> p.startsWith("cip113Vaults[index 7]"));
    }

    @Test
    void theStartupTimeCheckRefusesAWrongSlotConversion() throws Exception {
        Deployment deployment = Deployment.of(parse(example()), Deployment.EscapeScripts.NONE);
        ExitManifest.TimeConfig time = deployment.time();
        long slot = 1_000_000;
        ExitApp.checkTime(deployment, new L1.Tip(slot, time.slotToMs(slot) + 2_000, "h"));
        assertThatThrownBy(() -> ExitApp.checkTime(deployment, new L1.Tip(slot, time.slotToMs(slot) + 60_000, "h")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("slotConfig");
    }

    @Test
    void theCommandLineTakesFlagsOverTheEnvironmentAndNeverPrintsTheProjectId() {
        ExitApp.Config config = ExitApp.parse(new String[] {"--manifest", "m.json", "--node",
                "http://a/api/v1/app-chain/",
                "--node", "http://b/api/v1/app-chain/", "--port", "9000"}, java.util.Map.of("EXIT_APP_L1",
                "http://l1/api/v1/", "EXIT_APP_L1_PROJECT_ID", "secret-project", "EXIT_APP_NODES", "http://c/"));
        assertThat(config.nodes()).containsExactly("http://a/api/v1/app-chain/", "http://b/api/v1/app-chain/");
        assertThat(config.port()).isEqualTo(9000);
        assertThat(config.projectId()).contains("secret-project");
        assertThat(config.toString()).doesNotContain("secret-project");
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--l1", "x"}, java.util.Map.of()))
                .hasMessageContaining("--manifest");
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--node", "file:/etc"},
                java.util.Map.of())).hasMessageContaining("http(s)");
    }

    @Test
    void theWebUiIsOnByDefaultAndCanBeTurnedOffOrGivenAConfig() {
        String[] base = {"--manifest", "m.json", "--l1", "http://l1/api/v1/"};
        ExitApp.Config standard = ExitApp.parse(base, java.util.Map.of());
        assertThat(standard.ui()).isTrue();
        assertThat(standard.uiConfig()).isEmpty();

        ExitApp.Config off = ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--ui", "false",
                "--ui-config", "site.json"}, java.util.Map.of("EXIT_APP_UI", "true"));
        assertThat(off.ui()).isFalse();
        assertThat(off.uiConfig()).contains(java.nio.file.Path.of("site.json"));
        assertThat(ExitApp.parse(base, java.util.Map.of("EXIT_APP_UI", "false")).ui()).isFalse();
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--ui", "no"},
                java.util.Map.of())).hasMessageContaining("--ui");
    }
}
