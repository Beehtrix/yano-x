package org.yanoproject.x.devtools;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.genesis.EffectiveStateIdentity;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationProvider;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivations;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.config.AppChainConfigParser;
import org.yanoproject.x.framework.config.AppChainEffectsConfig;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerRuntime;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 T2-T4 over the published bundles (the payments ledger and the gateway's genesis derivation): seal derives the
 * gateway from the plan and the effective genesis id (T2, I66, I67, I77); join's re-derivation and the node-start check
 * refuse any change, addition or removal in a derived namespace (T3, I68); and on a constructed chain the domain's
 * genesis id, the pinned anchor's, the vault scripts' and the runtime's state identity agree (T4, I69).
 */
class GatewayPlanSealIT {
    static final byte[] NODE_SEED = filled(0x44);
    static final List<String> MEMBERS = List.of(HexFormat.of().formatHex(
            com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(NODE_SEED)),
            "22".repeat(32), "33".repeat(32));
    static final String CHAIN = "pay";
    static final String TOKEN = "f0ff48bbb7bbe9d59a40f1ce90e9e9d0ff5002ec48f232b49ca0fb9a.5553444d";
    static final HexFormat HEX = HexFormat.of();

    @TempDir
    static Path temporary;
    static Path plugins;

    @BeforeAll
    static void bundles() throws Exception {
        plugins = Files.createDirectories(temporary.resolve("plugins"));
        for (String bundle : System.getProperty("yano.test.gateway-bundles").split(File.pathSeparator)) {
            Path source = Path.of(bundle);
            Files.copy(source, plugins.resolve(source.getFileName()));
        }
    }

    /** A draft's chain settings: the plan and the settings seal adds on a public network. */
    static Map<String, String> draft(String seed) {
        Map<String, String> draft = new TreeMap<>();
        draft.put("l1.stability-depth", "36");
        draft.put("anchor.mode", "script");
        draft.put("effects.enabled", "true");
        draft.put("gateway.seed-tx", seed.repeat(32));
        draft.put("gateway.shard-backend", "julc");
        draft.put("gateway.vaults.0.asset", "lovelace");
        draft.put("gateway.vaults.0.ticker", "ADA");
        draft.put("gateway.vaults.0.decimals", "6");
        draft.put("gateway.vaults.1.asset", TOKEN);
        draft.put("gateway.vaults.1.ticker", "USDM");
        draft.put("gateway.vaults.1.decimals", "6");
        draft.put("gateway.open-vault.backend", "aiken");
        draft.put("gateway.exit-delay-ms", "86400000");
        return draft;
    }

    record Sealed(Map<String, String> settings, Map<String, String> genesisInput, List<String> summary, Map<String, String> nodeSettings) {
    }

    static Sealed seal(Map<String, String> draft) throws Exception {
        return seal(draft, "asset-payments");
    }

    static Sealed seal(Map<String, String> draft, String stateMachine) throws Exception {
        AtomicReference<Map<String, String>> input = new AtomicReference<>();
        List<String> summary = new ArrayList<>();
        var chain = new AppChainSealResolver.ChainRequest(CHAIN, "custom-plugin", List.of(),
                Map.of("stateMachine", stateMachine), null, null);
        AppChainSealResolver.SealHooks hooks = new AppChainSealResolver.SealHooks() {
            @Override
            public Map<String, String> overrides(String chainId) {
                return draft;
            }

            @Override
            public String genesisId(String chainId, Map<String, String> settings, JsonNode composite) {
                input.set(new TreeMap<>(settings));
                return configuredGenesis(settings);
            }

            @Override
            public void derived(String chainId, String derivation, List<String> lines) {
                summary.addAll(lines);
            }
        };
        var resolved = AppChainSealResolver.resolve(new AppChainSealResolver.Request("app", "preview", "0.1.0-test",
                "majority", "static", "fixed", MEMBERS, List.of(chain), plugins, plugins.getParent(), hooks));
        return new Sealed(resolved.getFirst().settings(), input.get(), summary, resolved.getFirst().nodeSettings());
    }

    /** The test's stand-in for {@code SealedApp.genesisId}: a digest of exactly the settings seal hands it. */
    static String configuredGenesis(Map<String, String> settings) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(new TreeMap<>(settings).toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static StateCommitmentIdentity effective(Map<String, String> settings) {
        Map<String, String> parsed = new TreeMap<>(settings);
        parsed.put("signing-key", "00".repeat(32));
        parsed.put("peers", "");
        AppChainConfig config = AppChainConfigParser.parse(parsed);
        int max = AppChainEffectsConfig.fromSettings(config.pluginSettings()).consensusProfile(config)
                .maxBlockMessages();
        return EffectiveStateIdentity.of(config.pluginSettings(), config.stateMachineId(), max);
    }

    // ------------------------------------------------------------------ T2

    @Test
    void sealDerivesTheGatewayFromThePlanAndTheEffectiveGenesisId() throws Exception {
        Sealed sealed = seal(draft("a1"));
        Map<String, String> s = sealed.settings();
        List<String> namespaces = GatewayDerivation.DERIVED_NAMESPACES;
        // I66: the genesis-id input holds the plan, with its derivation digest, and no derived key.
        assertThat(GenesisDerivations.derivedKeys(namespaces, sealed.genesisInput())).isEmpty();
        assertThat(sealed.genesisInput()).containsEntry("gateway.seed-tx", "a1".repeat(32))
                .containsEntry("gateway.derivation-digest", HEX.formatHex(GatewayDerivation.derivationDigest()));
        StateCommitmentIdentity effective = effective(s);
        String gEff = HEX.formatHex(effective.genesisId());
        assertThat(s.get("state.genesis-id")).isEqualTo(configuredGenesis(sealed.genesisInput())).isNotEqualTo(gEff);
        assertThat(s).containsEntry("machines.asset-payments.domain.genesis-id", gEff)
                .containsEntry("anchor-profile.pinned.genesis-id", gEff)
                .containsEntry("observers.anchor.anchor.genesis-id", gEff)
                .containsEntry("observers.forced.domain.genesis-id", gEff)
                .containsEntry("anchor.mode", "script")
                .containsEntry("anchor-profile.pinned.thread-asset-name", HEX.formatHex(CHAIN.getBytes()))
                .containsEntry("anchor-profile.version", "2")
                .containsEntry("machines.asset-payments.vaults.1.asset", TOKEN)
                .containsKey("machines.asset-payments.open-vault.script-hash")
                .containsKey("observers.shardboot.open-vault.shard-seed");
        assertThat(sealed.summary()).anySatisfy(line -> assertThat(line).startsWith("derivation digest "));
        // Changing a derived key changes neither G_cfg nor G_eff.
        Map<String, String> tampered = new TreeMap<>(s);
        tampered.put("machines.asset-payments.vaults.0.address", "addr_test1other");
        tampered.put("anchor-profile.pinned.script-hash", "00".repeat(28));
        assertThat(configuredGenesis(genesisInput(tampered))).isEqualTo(s.get("state.genesis-id"));
        assertThat(effective(tampered)).isEqualTo(effective);
    }

    @Test
    void aNewSeedTransactionOrPlanFieldGivesANewGenesisId() throws Exception {
        Sealed first = seal(draft("a1"));
        Sealed reseeded = seal(draft("b2"));
        Map<String, String> otherDelay = draft("a1");
        otherDelay.put("gateway.exit-delay-ms", "172800000");
        Sealed delayed = seal(otherDelay);
        // I77: a new seed set gives a new configured genesis id, and so a new domain.
        assertThat(reseeded.settings().get("state.genesis-id")).isNotEqualTo(first.settings().get("state.genesis-id"));
        assertThat(delayed.settings().get("state.genesis-id")).isNotEqualTo(first.settings().get("state.genesis-id"));
        assertThat(reseeded.settings().get("machines.asset-payments.domain.genesis-id"))
                .isNotEqualTo(first.settings().get("machines.asset-payments.domain.genesis-id"));
        // I70: sealing the same draft again derives the same bytes.
        assertThat(seal(draft("a1")).settings()).isEqualTo(first.settings());
    }

    @Test
    void aDraftSettingADerivedKeyOrAnUnknownPlanFieldIsRefused() {
        for (String key : List.of("machines.asset-payments.vaults.0.address", "observers.deposits.type",
                "anchor-profile.pinned.genesis-id", "machines.asset-payments.exit-delay-ms",
                "anchor-profile.version")) {
            Map<String, String> draft = draft("a1");
            draft.put(key, "x");
            assertThatThrownBy(() -> seal(draft)).as(key).hasMessageContaining(key)
                    .hasMessageContaining("I67");
        }
        Map<String, String> digest = draft("a1");
        digest.put("gateway.derivation-digest", "00".repeat(32));
        assertThatThrownBy(() -> seal(digest)).hasMessageContaining("gateway.derivation-digest is written by seal");
        Map<String, String> unknown = draft("a1");
        unknown.put("gateway.vaults.0.script-hash", "00");
        assertThatThrownBy(() -> seal(unknown)).hasMessageContaining("gateway.vaults.0.script-hash is not a field");
        Map<String, String> metadata = draft("a1");
        metadata.put("anchor.mode", "metadata");
        assertThatThrownBy(() -> seal(metadata)).hasMessageContaining("anchors with anchor.mode script");
        Map<String, String> noEffects = draft("a1");
        noEffects.remove("effects.enabled");
        assertThatThrownBy(() -> seal(noEffects)).hasMessageContaining("needs effects.enabled true");
        Map<String, String> snapshots = draft("a1");
        snapshots.put("capabilities.authenticated-snapshots.enabled", "true");
        assertThatThrownBy(() -> seal(snapshots)).hasMessageContaining("authenticated snapshots");
    }

    // ------------------------------------------------------------------ T3

    @Test
    void aPaymentsChainWithoutAPlanTakesNoHandEnteredGatewayValues() {
        // ADR-072 A1, M4 item: the derived namespaces come only from a sealed plan.
        for (String key : List.of("machines.asset-payments.vaults.0.script-hash",
                "machines.asset-payments.domain.genesis-id", "observers.deposits.type",
                "anchor-profile.pinned.genesis-id")) {
            Map<String, String> draft = new TreeMap<>();
            draft.put("l1.stability-depth", "36");
            draft.put(key, "00".repeat(32));
            assertThatThrownBy(() -> seal(draft)).as(key).hasMessageContaining(key)
                    .hasMessageContaining("derived from a gateway plan").hasMessageContaining("I67");
        }
        // The answer is read as the runtime reads it, trimmed.
        Map<String, String> padded = new TreeMap<>(Map.of("machines.asset-payments.domain.genesis-id", "00".repeat(32)));
        assertThatThrownBy(() -> seal(padded, "asset-payments ")).hasMessageContaining("derived from a gateway plan");
    }

    @Test
    void nodeStartFindsGatewayValuesOnASealedChainWithoutAPlan() throws Exception {
        // ADR-072 I67 at start: a file sealed where no derivation could be loaded still carries no gateway values.
        Map<String, String> sealed = new TreeMap<>(Map.of("state-machine", "asset-payments",
                "machines.asset-payments.vaults.0.script-hash", "00".repeat(28), "l1.stability-depth", "36"));
        Map<String, String> nodeLocal = Map.of("anchor-profile.pinned.genesis-id", "00".repeat(32));
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins, sealed, nodeLocal))
                .containsExactly("anchor-profile.pinned.genesis-id", "machines.asset-payments.vaults.0.script-hash");
        // Seal fills anchor-profile.version in at its default on every Cardano chain: not a hand-entered value; the
        // gateway's version is.
        sealed.put("anchor-profile.version", "1");
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins, sealed, nodeLocal))
                .doesNotContain("anchor-profile.version");
        sealed.put("anchor-profile.version", "2");
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins, sealed, nodeLocal))
                .contains("anchor-profile.version");
        // The node's effective machine: a node-local state machine wins over the consensus one.
        Map<String, String> otherMachine = new HashMap<>(sealed);
        otherMachine.put("state-machine", "audit-log");
        Map<String, String> nodeMachine = new HashMap<>(nodeLocal);
        nodeMachine.put("state-machine", "asset-payments");
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins, otherMachine, nodeMachine))
                .contains("machines.asset-payments.vaults.0.script-hash");
        // A chain another machine runs, a chain without a state machine, and a planned chain are not this check's.
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins,
                Map.of("state-machine", "audit-log", "observers.deposits.type", "address-deposit"), Map.of())).isEmpty();
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins,
                Map.of("observers.deposits.type", "address-deposit"), Map.of())).isEmpty();
        assertThat(AppChainGenesisDerivations.unplannedDerivedKeys(plugins, seal(draft("a1")).settings(), Map.of()))
                .isEmpty();
    }

    @Test
    void joinRefusesAnyChangeAdditionOrRemovalInADerivedNamespace() throws Exception {
        Map<String, String> sealed = seal(draft("a1")).settings();
        assertThat(AppChainGenesisDerivations.requireSealed(plugins, CHAIN, "preview", OptionalLong.of(2), sealed).summaries())
                .containsKey("asset-gateway");
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins)) {
            sweep(AppChainGenesisDerivations.providers(environment.providers()), sealed);
        }
    }

    private static void sweep(List<GenesisDerivationProvider> providers, Map<String, String> sealed) {
        List<String> derived = GenesisDerivations.derivedKeys(GatewayDerivation.DERIVED_NAMESPACES, sealed);
        assertThat(derived).hasSizeGreaterThan(100);
        for (String key : derived) {
            Map<String, String> changed = new TreeMap<>(sealed);
            changed.put(key, sealed.get(key) + "0");
            assertThatThrownBy(() -> AppChainGenesisDerivations.compare(providers, CHAIN, "preview", OptionalLong.of(2), changed))
                    .as(key).hasMessageContaining(key).hasMessageContaining("I68");
            Map<String, String> removed = new TreeMap<>(sealed);
            removed.remove(key);
            assertThatThrownBy(() -> AppChainGenesisDerivations.compare(providers, CHAIN, "preview", OptionalLong.of(2), removed))
                    .as(key).hasMessageContaining(key + " is missing");
        }
        for (String extra : List.of("observers.deposits.vaults.2.asset", "machines.asset-payments.forced.extra",
                "anchor-profile.pinned.extra")) {
            Map<String, String> added = new TreeMap<>(sealed);
            added.put(extra, "1");
            assertThatThrownBy(() -> AppChainGenesisDerivations.compare(providers, CHAIN, "preview", OptionalLong.of(2), added))
                    .as(extra).hasMessageContaining(extra + " is set but is not derived");
        }
        // Another plan (here, its seed transaction) with the old derived values is refused too.
        Map<String, String> reseeded = new TreeMap<>(sealed);
        reseeded.put("gateway.seed-tx", "c3".repeat(32));
        assertThatThrownBy(() -> AppChainGenesisDerivations.compare(providers, CHAIN, "preview", OptionalLong.of(2), reseeded))
                .hasMessageContaining("I68");
    }

    @Test
    void nodeStartRefusesAnOverriddenDerivedKeyAndANonEffectiveIdentity() throws Exception {
        Sealed seal = seal(draft("a1"));
        // A1 (r5): seal writes the executor's non-secret pins as node settings; a node runs both.
        assertThat(seal.nodeSettings()).containsKey("effects.executors.asset-settlement.vaults.0.script-hash")
                .doesNotContainKey("effects.executors.asset-settlement.owner");
        Map<String, String> sealed = new TreeMap<>(seal.settings());
        sealed.putAll(seal.nodeSettings());
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins)) {
            List<GenesisDerivationProvider> providers = AppChainGenesisDerivations.providers(environment.providers());
            StateCommitmentIdentity effective = effective(sealed);
            AppChainConfig config = config(sealed);
            int max = AppChainEffectsConfig.fromSettings(config.pluginSettings()).consensusProfile(config)
                    .maxBlockMessages();
            Map<String, String> running = GenesisDerivations.chainSettings(config.pluginSettings(),
                    config.stateMachineId());
            GenesisDerivations.requireDerived(providers, CHAIN, 2, effective, running, "asset-payments", max);
            // A config/local.yaml layer that overrides a derived key reaches the runtime as its merged settings.
            Map<String, String> local = new TreeMap<>(running);
            local.put("observers.payouts.min-stability-depth", "40");
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 2, effective, local,
                    "asset-payments", max)).hasMessageContaining("observers.payouts.min-stability-depth is 40");
            Map<String, String> version = new TreeMap<>(running);
            version.put("anchor-profile.version", "1");
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 2, effective, version,
                    "asset-payments", max)).hasMessageContaining("anchor-profile.version is 1, derived 2");
            // A1 (r5): a node whose executor pins differ from the derivation, or lack one, does not start.
            Map<String, String> pinned = new TreeMap<>(running);
            pinned.put("effects.executors.asset-settlement.vaults.0.shard-seed", "00".repeat(32) + "#9");
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 2, effective, pinned,
                    "asset-payments", max)).hasMessageContaining("vaults.0.shard-seed is " + "00".repeat(32) + "#9");
            Map<String, String> unpinned = new TreeMap<>(running);
            unpinned.remove("effects.executors.asset-settlement.exit-mode.script-hash");
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 2, effective, unpinned,
                    "asset-payments", max)).hasMessageContaining("exit-mode.script-hash is missing");
            // A runtime whose identity is not the effective identity of the non-derived settings.
            StateCommitmentIdentity configured = StateCommitmentIdentity.fromSettings(config.pluginSettings());
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 2, configured, running,
                    "asset-payments", max)).hasMessageContaining("I66");
            // Another network magic derives another domain.
            assertThatThrownBy(() -> GenesisDerivations.requireDerived(providers, CHAIN, 1, effective, running,
                    "asset-payments", max)).hasMessageContaining("domain.network-magic");
        }
    }

    // ------------------------------------------------------------------ T4

    @Test
    void onAConstructedChainEveryGenesisIdIsTheRuntimesEffectiveId() throws Exception {
        Sealed seal = seal(draft("a1"));
        Map<String, String> sealed = new TreeMap<>(seal.settings());
        sealed.putAll(seal.nodeSettings());
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins);
             Node node = new Node(config(sealed), temporary.resolve("node"), environment.providers())) {
            String runtime = HEX.formatHex(node.stateCommitmentIdentity().orElseThrow().genesisId());
            assertThat(runtime).isEqualTo(sealed.get("machines.asset-payments.domain.genesis-id"))
                    .isEqualTo(sealed.get("anchor-profile.pinned.genesis-id"))
                    .isEqualTo(sealed.get("observers.anchor.anchor.genesis-id"));
            // Every vault script pins the chain genesis id: re-deriving with the runtime's id gives the sealed hashes.
            GatewayDerivation.Derived derived = GatewayDerivation.derive(new GatewayDerivation.Chain(CHAIN, 2,
                    HEX.parseHex(runtime), "asset-payments", sealed.get("state.commitment-profile"),
                    HEX.parseHex(sealed.get("state.format-fingerprint")), 600_000,
                    org.yanoproject.x.assets.contracts.ProofKeyLayout.standalone()),
                    GatewayDerivation.Plan.parse(plan(sealed)));
            assertThat(HEX.formatHex(derived.anchor().genesisId())).isEqualTo(runtime);
            for (int v = 0; v < derived.vaults().size(); v++) {
                assertThat(HEX.formatHex(derived.vaults().get(v).scriptHash()))
                        .isEqualTo(sealed.get("machines.asset-payments.vaults." + v + ".script-hash"));
            }
            assertThat(HEX.formatHex(derived.openVault().orElseThrow().scriptHash()))
                    .isEqualTo(sealed.get("machines.asset-payments.open-vault.script-hash"));
        }
        // The node does not start on settings a layer changed.
        Map<String, String> tampered = new TreeMap<>(sealed);
        tampered.put("machines.asset-payments.vaults.0.ticker", "XADA");
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins)) {
            assertThatThrownBy(() -> new Node(config(tampered), temporary.resolve("tampered"),
                    environment.providers()).close())
                    .hasStackTraceContaining("machines.asset-payments.vaults.0.ticker is XADA, derived ADA");
        }
    }

    static byte[] filled(int value) {
        byte[] seed = new byte[32];
        java.util.Arrays.fill(seed, (byte) value);
        return seed;
    }

    static Map<String, String> genesisInput(Map<String, String> sealed) {
        Map<String, String> input = GenesisDerivations.withoutDerived(GatewayDerivation.DERIVED_NAMESPACES, sealed);
        input.remove("state.genesis-id");
        return input;
    }

    static Map<String, String> plan(Map<String, String> sealed) {
        Map<String, String> plan = new TreeMap<>();
        sealed.forEach((key, value) -> {
            if (key.startsWith("gateway.")) plan.put(key.substring("gateway.".length()), value);
        });
        return plan;
    }

    static AppChainConfig config(Map<String, String> sealed) {
        Map<String, String> parsed = new TreeMap<>(sealed);
        parsed.put("signing-key", HEX.formatHex(NODE_SEED));
        parsed.put("peers", "");
        return AppChainConfigParser.parse(parsed);
    }

    /** A node's runtime for the chain, constructed as at start (the Cardano profile, so not the public constructor). */
    static final class Node extends AppLedgerRuntime {
        Node(AppChainConfig config, Path directory, PluginProviderRegistry providers) {
            super(config, 2, null, null, directory.toString(), null, providers, false, id -> null,
                    LoggerFactory.getLogger(Node.class));
        }
    }
}
