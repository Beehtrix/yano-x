package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 T1: for a fixed set of plans (ADA only; ADA and a token; with the open vault; julc and Aiken shards; mainnet;
 * a composite component id), every policy id, script hash, address and token name {@link GatewayDerivation} computes
 * by flat-template application equals julc's {@code applyParams} over the committed templates (the
 * {@code GatewayDevnet derive} path). The values are committed in {@code gateway-derivation-vectors.properties}, whose
 * ids {@code verify-asset-gateway-vectors.py --derivation} recomputes independently.
 */
class GatewayDerivationVectorsTest {
    static final HexFormat HEX = HexFormat.of();
    static final String VECTORS = "/asset-gateway/gateway-derivation-vectors.properties";
    static final String COMMITMENT_PROFILE = "mpf-blake2b256-v1";
    static final byte[] FINGERPRINT = HEX.parseHex("91ee14091200f1e24659112d640e877e9177779dcc81dd06117f013e9190082b");
    static final AssetId TOKEN = AssetId.of(HEX.parseHex("f0ff48bbb7bbe9d59a40f1ce90e9e9d0ff5002ec48f232b49ca0fb9a"),
            "USDM".getBytes(StandardCharsets.US_ASCII));
    static final AssetId TOKEN_32 = AssetId.of(HEX.parseHex("0b5c7d2e1f3a4b6c8d9e0f1a2b3c4d5e6f708192a3b4c5d6e7f80910"),
            "M4-DRILL-TOKEN-USDM-32-BYTE-NAME".getBytes(StandardCharsets.US_ASCII));

    record Vector(String name, GatewayDerivation.Chain chain, GatewayDerivation.Plan plan) {
    }

    static List<Vector> vectors() {
        List<Vector> out = new ArrayList<>();
        out.add(new Vector("ada-only", chain("pay", 2, "11", ProofKeyLayout.standalone(), "asset-payments"),
                plan("a1", ShardBackend.JULC, List.of(ada()), Optional.empty())));
        out.add(new Vector("ada-and-token", chain("payments-1", 1, "22", ProofKeyLayout.standalone(), "asset-payments"),
                plan("b2", ShardBackend.AIKEN, List.of(ada(), token(TOKEN)), Optional.empty())));
        out.add(new Vector("open-vault", chain("pay-open", 2, "33", ProofKeyLayout.standalone(), "asset-payments"),
                plan("c3", ShardBackend.JULC, List.of(ada(), token(TOKEN_32)), Optional.of(
                        new GatewayDerivation.OpenVaultPlan(OpenVaultBackend.AIKEN, BigInteger.valueOf(2_500_000),
                                List.of(new GatewayDerivation.Lane(TOKEN, "LANE", 2)))))));
        out.add(new Vector("mainnet-aiken", chain("pay-main", GatewayDerivation.MAINNET_MAGIC, "44",
                ProofKeyLayout.standalone(), "asset-payments"),
                plan("d4", ShardBackend.AIKEN, List.of(ada(), token(TOKEN)), Optional.of(
                        new GatewayDerivation.OpenVaultPlan(OpenVaultBackend.JULC, BigInteger.valueOf(3_000_000),
                                List.of())))));
        out.add(new Vector("composite", chain("pay-composite", 2, "55", ProofKeyLayout.composite("payments"),
                "declarative-composite"), plan("e5", ShardBackend.JULC, List.of(ada()), Optional.empty())));
        return out;
    }

    static GatewayDerivation.Chain chain(String id, long magic, String genesisByte, ProofKeyLayout layout,
                                         String application) {
        return new GatewayDerivation.Chain(id, magic, HEX.parseHex(genesisByte.repeat(32)), application,
                COMMITMENT_PROFILE, FINGERPRINT, 600_000, layout);
    }

    static GatewayDerivation.Plan plan(String seedByte, ShardBackend backend, List<GatewayDerivation.VaultPlan> vaults,
                                       Optional<GatewayDerivation.OpenVaultPlan> open) {
        return new GatewayDerivation.Plan(HEX.parseHex(seedByte.repeat(32)), backend, vaults, open,
                72 * GatewayDerivation.HOUR_MS, 72 * GatewayDerivation.HOUR_MS, 7 * GatewayDerivation.DAY_MS,
                GatewayDerivation.DEFAULT_EXIT_DELAY_MS, GatewayDerivation.DEFAULT_CONTINUATION_FLOOR,
                Optional.of(GatewayDerivation.derivationDigest()));
    }

    static GatewayDerivation.VaultPlan ada() {
        return new GatewayDerivation.VaultPlan(AssetId.ADA, "ADA", 6);
    }

    static GatewayDerivation.VaultPlan token(AssetId asset) {
        return new GatewayDerivation.VaultPlan(asset, "USDM", 6);
    }

    /** The committed vector form: the inputs the Python verifier reads and every derived value. */
    static Map<String, String> flatten(Vector vector, GatewayDerivation.Derived d) {
        Map<String, String> out = new LinkedHashMap<>();
        String p = vector.name() + ".";
        out.put(p + "network-id", Integer.toString(vector.chain().addressNetworkId()));
        out.put(p + "network-magic", Long.toString(vector.chain().networkMagic()));
        out.put(p + "chain-id", vector.chain().chainId());
        out.put(p + "genesis-id", HEX.formatHex(vector.chain().effectiveGenesisId()));
        out.put(p + "seed-tx", HEX.formatHex(vector.plan().seedTxId()));
        out.put(p + "shard-backend", vector.plan().shardBackend().id());
        out.put(p + "component-id", vector.chain().layout().componentId().orElse(""));
        out.put(p + "derivation-digest", HEX.formatHex(GatewayDerivation.derivationDigest()));
        out.put(p + "domain-id", d.domainId().hex());
        out.put(p + "anchor.thread-policy-id", HEX.formatHex(d.anchor().threadPolicyId()));
        out.put(p + "anchor.thread-asset-name", HEX.formatHex(d.anchor().threadAssetName()));
        out.put(p + "anchor.script-hash", HEX.formatHex(d.anchor().scriptHash()));
        out.put(p + "exit.policy-id", HEX.formatHex(d.exitPolicyId()));
        out.put(p + "exit.inbox-policy-id", HEX.formatHex(d.inboxPolicyId()));
        out.put(p + "exit.script-hash", HEX.formatHex(d.exitScriptHash()));
        out.put(p + "exit.address", d.exitAddress());
        out.put(p + "exit.thread-token-name", HEX.formatHex(d.exitThreadTokenName()));
        for (int v = 0; v < d.vaults().size(); v++) {
            GatewayDerivation.Vault vault = d.vaults().get(v);
            String k = p + "vault." + v + ".";
            out.put(k + "asset", vault.plan().asset().toString());
            out.put(k + "vault-id", vault.vaultId().hex());
            out.put(k + "script-hash", HEX.formatHex(vault.scriptHash()));
            out.put(k + "address", vault.address());
            out.put(k + "shard-seed", vault.shardSeed());
            out.put(k + "shard-script-hash", HEX.formatHex(vault.shardScriptHash()));
            out.put(k + "shard-address", vault.shardAddress());
            out.put(k + "shard-token-name.0", HEX.formatHex(vault.shardTokenNames().getFirst()));
            out.put(k + "shard-token-name.15", HEX.formatHex(vault.shardTokenNames().getLast()));
        }
        d.openVault().ifPresent(open -> {
            String k = p + "open-vault.";
            out.put(k + "vault-id", open.openVaultId().hex());
            out.put(k + "backend", open.plan().backend().id());
            out.put(k + "script-hash", HEX.formatHex(open.scriptHash()));
            out.put(k + "address", open.address());
            out.put(k + "exit-delegate-hash", HEX.formatHex(open.exitDelegateHash()));
            out.put(k + "shard-seed", open.shardSeed());
            out.put(k + "shard-script-hash", HEX.formatHex(open.shardScriptHash()));
            out.put(k + "shard-address", open.shardAddress());
        });
        return out;
    }

    @Test
    void theCommittedVectorsAreWhatTheDerivationProduces() throws IOException {
        StringBuilder file = new StringBuilder("# ADR-072 T1 gateway derivation vectors: GatewayDerivationVectorsTest"
                + " writes build/gateway-derivation-vectors.properties;\n# verify-asset-gateway-vectors.py --derivation"
                + " recomputes the ids, julc's applyParams the scripts.\n");
        for (Vector vector : vectors()) {
            GatewayDerivation.Derived d = GatewayDerivation.derive(vector.chain(), vector.plan());
            flatten(vector, d).forEach((key, value) -> file.append(key).append('=').append(value).append('\n'));
        }
        Path build = Path.of("build", "gateway-derivation-vectors.properties");
        Files.createDirectories(build.getParent());
        Files.writeString(build, file.toString());
        String committed;
        try (InputStream in = Objects.requireNonNull(getClass().getResourceAsStream(VECTORS), VECTORS)) {
            committed = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(committed).isEqualTo(file.toString());
    }

    @Test
    void everyScriptEqualsJulcsApplyParamsOverTheCommittedTemplates() throws IOException {
        for (Vector vector : vectors()) {
            GatewayDerivation.Derived d = GatewayDerivation.derive(vector.chain(), vector.plan());
            Map<String, String> julc = julc(vector);
            Map<String, String> derived = new TreeMap<>(flatten(vector, d));
            derived.keySet().retainAll(julc.keySet());
            assertThat(derived).as(vector.name()).isEqualTo(new TreeMap<>(julc));
            assertThat(julc).as(vector.name()).hasSizeGreaterThan(10);
        }
    }

    @Test
    void theDerivationIsDeterministicAndRefusesAnotherDerivationDigest() {
        Vector vector = vectors().get(2);
        GatewayDerivation.Derived first = GatewayDerivation.derive(vector.chain(), vector.plan());
        GatewayDerivation.Derived second = GatewayDerivation.derive(vector.chain(), vector.plan());
        assertThat(GatewayDerivation.consensusSettings(first, 2)).isEqualTo(GatewayDerivation.consensusSettings(second,
                2));
        byte[] other = GatewayDerivation.derivationDigest();
        other[0] ^= 1;
        assertThatThrownBy(() -> GatewayDerivation.derive(vector.chain(), vector.plan().withDerivationDigest(other)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("derivation digest");
    }

    @Test
    void theDigestCoversEveryTemplateTheDerivationApplies() {
        assertThat(GatewayDerivation.TEMPLATES).hasSize(12).doesNotHaveDuplicates();
        for (String template : GatewayDerivation.TEMPLATES) {
            assertThat(GatewayDerivation.program(template)).as(template).isNotEmpty();
        }
        assertThat(GatewayDerivation.derivationDigest()).hasSize(32);
    }

    @Test
    void thePlanRoundTripsThroughItsSettingsAndRefusesUnknownFields() {
        GatewayDerivation.Plan plan = vectors().get(2).plan();
        Map<String, String> settings = plan.toSettings();
        assertThat(GatewayDerivation.Plan.parse(settings).toSettings()).isEqualTo(settings);
        Map<String, String> unknown = new TreeMap<>(settings);
        unknown.put("vaults.0.script-hash", "00");
        assertThatThrownBy(() -> GatewayDerivation.Plan.parse(unknown))
                .hasMessageContaining("gateway.vaults.0.script-hash is not a field");
        Map<String, String> gap = new TreeMap<>(settings);
        gap.put("vaults.3.asset", "lovelace");
        assertThatThrownBy(() -> GatewayDerivation.Plan.parse(gap)).hasMessageContaining("contiguous");
        Map<String, String> shortPause = new TreeMap<>(settings);
        shortPause.put("escape-hatch.max-pause-ms", Long.toString(GatewayDerivation.HOUR_MS));
        assertThatThrownBy(() -> GatewayDerivation.Plan.parse(shortPause)).hasMessageContaining("max-pause-ms");
    }

    // ------------------------------------------------------------------ the julc path (GatewayDevnet derive)

    static Map<String, String> julc(Vector vector) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        String p = vector.name() + ".";
        GatewayDerivation.Chain chain = vector.chain();
        GatewayDerivation.Plan plan = vector.plan();
        ProofKeyLayout layout = chain.layout();
        int network = chain.addressNetworkId();
        String seed = HEX.formatHex(plan.seedTxId());
        Program anchorPolicy = template("AnchorThreadPolicy").applyParams(PlutusData.bytes(plan.seedTxId()),
                PlutusData.integer(0));
        String anchorPolicyId = JulcScriptAdapter.scriptHash(anchorPolicy);
        Program anchorValidator = template("AnchorValidatorV2").applyParams(
                PlutusData.bytes(HEX.parseHex(anchorPolicyId)), PlutusData.integer(chain.anchorMaxWindowMs()));
        String anchorHash = JulcScriptAdapter.scriptHash(anchorValidator);
        out.put(p + "anchor.thread-policy-id", anchorPolicyId);
        out.put(p + "anchor.script-hash", anchorHash);
        PlutusData[] anchor = {PlutusData.bytes(HEX.parseHex(anchorPolicyId)),
                PlutusData.bytes(chain.chainId().getBytes(StandardCharsets.UTF_8)),
                PlutusData.bytes(HEX.parseHex(anchorHash)), PlutusData.bytes(chain.effectiveGenesisId()),
                PlutusData.bytes(chain.anchorApplicationId().getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(chain.commitmentProfile().getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(chain.formatFingerprint())};
        Hash32 domain = GatewayIds.domainId(network, chain.networkMagic(), chain.chainId(),
                Hash32.of(chain.effectiveGenesisId()), "asset-payments", "anchored-claim-vault-v1", 1);
        Program exitPolicy = template("ExitModeThreadPolicy").applyParams(PlutusData.bytes(plan.seedTxId()),
                PlutusData.integer(1));
        String exitPolicyId = JulcScriptAdapter.scriptHash(exitPolicy);
        List<PlutusData> inboxParams = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes())));
        inboxParams.addAll(List.of(anchor));
        inboxParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId)),
                PlutusData.bytes(layout.forcedKeyPrefix()), PlutusData.integer(600_000)));
        String inbox = JulcScriptAdapter.scriptHash(template("ForcedInboxValidator")
                .applyParams(inboxParams.toArray(PlutusData[]::new)));
        List<PlutusData> exitParams = new ArrayList<>(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId))));
        exitParams.addAll(List.of(anchor));
        exitParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(inbox)), PlutusData.integer(plan.heartbeatTimeoutMs()),
                PlutusData.integer(plan.forcedDeadlineMs()), PlutusData.integer(plan.maxPauseMs()),
                PlutusData.bytes(layout.forcedKeyPrefix()), PlutusData.bytes(layout.domainStatusKey())));
        String exitHash = JulcScriptAdapter.scriptHash(template("ExitModeThreadValidator")
                .applyParams(exitParams.toArray(PlutusData[]::new)));
        out.put(p + "exit.policy-id", exitPolicyId);
        out.put(p + "exit.inbox-policy-id", inbox);
        out.put(p + "exit.script-hash", exitHash);
        out.put(p + "exit.address", address(exitHash, network));
        out.put(p + "exit.thread-token-name", exitHash);
        String shardTemplate = plan.shardBackend() == ShardBackend.AIKEN ? "AssetShardValidatorAiken"
                : "AssetShardValidator";
        for (int v = 0; v < plan.vaults().size(); v++) {
            int index = GatewayDerivation.FIRST_SHARD_SEED + v;
            String shardHash = JulcScriptAdapter.scriptHash(template(shardTemplate).applyParams(
                    PlutusData.bytes(plan.seedTxId()), PlutusData.integer(index)));
            AssetId asset = plan.vaults().get(v).asset();
            List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes()),
                    PlutusData.bytes(asset.policyId()), PlutusData.bytes(asset.assetName()), PlutusData.integer(0),
                    PlutusData.integer(network)));
            params.addAll(List.of(anchor));
            params.addAll(List.of(PlutusData.bytes(HEX.parseHex(shardHash)), PlutusData.bytes(HEX.parseHex(exitPolicyId)),
                    PlutusData.bytes(HEX.parseHex(exitHash)), PlutusData.bytes(layout.claimKeyPrefix()),
                    PlutusData.bytes(layout.depositKeyPrefix()), PlutusData.bytes(layout.exitKeyPrefix()),
                    PlutusData.bytes(layout.domainStatusKey()), PlutusData.integer(16), PlutusData.integer(8),
                    PlutusData.integer(plan.continuationFloor()), PlutusData.integer(6 * GatewayDerivation.HOUR_MS),
                    PlutusData.integer(30 * GatewayDerivation.DAY_MS), PlutusData.integer(plan.maxPauseMs())));
            String vaultHash = JulcScriptAdapter.scriptHash(template("AssetVaultValidator")
                    .applyParams(params.toArray(PlutusData[]::new)));
            String k = p + "vault." + v + ".";
            out.put(k + "script-hash", vaultHash);
            out.put(k + "address", address(vaultHash, network));
            out.put(k + "shard-seed", seed + "#" + index);
            out.put(k + "shard-script-hash", shardHash);
            out.put(k + "shard-address", address(shardHash, network));
            out.put(k + "shard-token-name.0", "00" + vaultHash);
            out.put(k + "shard-token-name.15", "0f" + vaultHash);
        }
        if (plan.openVault().isPresent()) {
            GatewayDerivation.OpenVaultPlan open = plan.openVault().get();
            int index = GatewayDerivation.FIRST_SHARD_SEED + plan.vaults().size();
            String shardHash = JulcScriptAdapter.scriptHash(template(shardTemplate).applyParams(
                    PlutusData.bytes(plan.seedTxId()), PlutusData.integer(index)));
            String suffix = open.backend() == OpenVaultBackend.AIKEN ? "Aiken" : "";
            List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes()),
                    PlutusData.integer(network)));
            params.addAll(List.of(anchor));
            params.addAll(List.of(PlutusData.bytes(HEX.parseHex(shardHash)), PlutusData.bytes(HEX.parseHex(exitPolicyId)),
                    PlutusData.bytes(HEX.parseHex(exitHash)), PlutusData.bytes(layout.claimKeyPrefix()),
                    PlutusData.bytes(layout.depositKeyPrefix()), PlutusData.bytes(layout.exitKeyPrefix()),
                    PlutusData.bytes(layout.domainStatusKey()), PlutusData.integer(16), PlutusData.integer(8),
                    PlutusData.integer(open.continuationFloor()), PlutusData.integer(6 * GatewayDerivation.HOUR_MS),
                    PlutusData.integer(30 * GatewayDerivation.DAY_MS), PlutusData.integer(plan.maxPauseMs())));
            String delegate = JulcScriptAdapter.scriptHash(template("OpenVaultExitDelegate" + suffix)
                    .applyParams(params.toArray(PlutusData[]::new)));
            params.add(PlutusData.bytes(HEX.parseHex(delegate)));
            String vaultHash = JulcScriptAdapter.scriptHash(template("OpenVaultValidator" + suffix)
                    .applyParams(params.toArray(PlutusData[]::new)));
            String k = p + "open-vault.";
            out.put(k + "script-hash", vaultHash);
            out.put(k + "address", address(vaultHash, network));
            out.put(k + "exit-delegate-hash", delegate);
            out.put(k + "shard-seed", seed + "#" + index);
            out.put(k + "shard-script-hash", shardHash);
            out.put(k + "shard-address", address(shardHash, network));
        }
        return out;
    }

    static String address(String scriptHash, int network) {
        return AddressProvider.getEntAddress(Credential.fromScript(HEX.parseHex(scriptHash)),
                network == 1 ? Networks.mainnet() : Networks.testnet()).getAddress();
    }

    static Program template(String name) throws IOException {
        String resource = "/META-INF/plutus/" + name + ".plutus.json";
        try (InputStream in = Objects.requireNonNull(GatewayDerivationVectorsTest.class.getResourceAsStream(resource),
                resource)) {
            Matcher matcher = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"")
                    .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        }
    }
}
