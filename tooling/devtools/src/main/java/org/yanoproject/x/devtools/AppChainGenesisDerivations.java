package org.yanoproject.x.devtools;

import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.genesis.EffectiveStateIdentity;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivation;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationInput;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationProvider;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivations;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.config.AppChainConfigParser;
import org.yanoproject.x.framework.config.AppChainEffectsConfig;
import org.yanoproject.x.framework.config.AppChainPropertyRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * Seal's and join's side of the plugin genesis derivations (ADR-072 D1, D3, D4). The code here is generic: it reaches
 * every derivation through the distribution's plugin catalog ({@code genesis-derivation} contributions) and knows
 * nothing about what a plan derives.
 */
public final class AppChainGenesisDerivations {
    /** The setting that turns on authenticated snapshots, whose identity profile depends on the constructed machine. */
    static final String SNAPSHOTS_ENABLED = "capabilities.authenticated-snapshots.enabled";

    private AppChainGenesisDerivations() {
    }

    /**
     * The L1 network magic of a public network a plan may be sealed on; empty for the lead-produced devnet and for
     * DevKit, whose magic its operators read from DevKit's genesis (ADR-072 D7).
     */
    public static OptionalLong networkMagic(String network) {
        return switch (network == null ? "" : network) {
            case "mainnet" -> OptionalLong.of(764_824_073L);
            case "preprod" -> OptionalLong.of(1L);
            case "preview" -> OptionalLong.of(2L);
            default -> OptionalLong.empty();
        };
    }

    /** Whether a chain's settings, keys relative to the chain prefix, carry a plan under a plan namespace. */
    public static boolean planned(Map<String, String> settings) {
        return GenesisDerivations.hasPlan(settings);
    }

    /**
     * The draft keys in the derived namespaces of every derivation that reads state machine {@code machine} (one of
     * its namespaces lies under {@code machines.<machine>.}), sorted: on a chain without a plan, none may be set.
     */
    static List<String> unplannedDerivedKeys(String machine, List<String> draftKeys, PluginProviderRegistry registry) {
        String machinePrefix = "machines." + machine + ".";
        List<GenesisDerivationProvider> reading = providers(registry).stream()
                .filter(provider -> provider.derivedNamespaces().stream().anyMatch(n -> n.startsWith(machinePrefix)))
                .toList();
        if (reading.isEmpty()) return List.of();
        return GenesisDerivations.derivedKeys(GenesisDerivations.namespaces(reading), toMap(draftKeys));
    }

    /**
     * Node start of a chain joined from a sealed file (ADR-072 I67): the sealed keys, consensus and node-local, in the
     * derived namespaces of a derivation that reads the chain's state machine, when the chain has no plan. A key at its
     * framework default (seal fills {@code anchor-profile.version: 1} in on every Cardano chain) was not entered by
     * hand. Empty for a planned chain, a chain with no state machine, or a distribution without bundles.
     */
    public static List<String> unplannedDerivedKeys(Path plugins, Map<String, String> settings,
                                                    Map<String, String> nodeSettings) throws IOException {
        Map<String, String> sealed = new TreeMap<>(settings); // the node's effective settings: node-local ones win
        sealed.putAll(nodeSettings);
        String machine = sealed.get(GenesisDerivations.STATE_MACHINE);
        if (planned(sealed) || machine == null || machine.isBlank() || !hasBundles(plugins)) return List.of();
        AppChainPropertyRegistry reference = AppChainPropertyRegistry.framework();
        List<String> entered = sealed.entrySet().stream().filter(entry -> !reference
                        .find(AppChainPropertyRegistry.APP_CHAIN_PREFIX + entry.getKey())
                        .map(match -> entry.getValue().equals(match.definition().defaultValue())).orElse(false))
                .map(Map.Entry::getKey).toList();
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins)) {
            return unplannedDerivedKeys(machine.trim(), entered, environment.providers());
        }
    }

    /** The {@code genesis-derivation} contributions of a plugin catalog. */
    static List<GenesisDerivationProvider> providers(PluginProviderRegistry registry) {
        List<GenesisDerivationProvider> providers = new ArrayList<>();
        for (String name : registry.names(GenesisDerivationProvider.class)) {
            providers.add(registry.require(GenesisDerivationProvider.class, name));
        }
        return List.copyOf(providers);
    }

    /**
     * Seal, before the genesis id (D1, I67): refuses a draft key in a derived namespace, a plan no contribution reads,
     * a plan on a network without a fixed magic, and a plan with authenticated snapshots; then removes the derived
     * namespaces (defaults included) from {@code consensus} and replaces each plan by its sealed form.
     *
     * @param consensus  the chain's settings so far, keys relative to the chain prefix; changed in place
     * @param draftKeys  the keys the draft sets
     * @return the planned providers, empty for a chain without a plan
     */
    static List<GenesisDerivationProvider> prepare(String chainId, String network, OptionalLong networkMagic,
                                                   Map<String, String> consensus, List<String> draftKeys,
                                                   PluginProviderRegistry registry) {
        if (!planned(consensus)) return List.of();
        List<GenesisDerivationProvider> all = providers(registry);
        GenesisDerivations.requireClaimed(all, chainId, consensus);
        List<GenesisDerivationProvider> planned = GenesisDerivations.plannedProviders(all, consensus);
        List<String> namespaces = GenesisDerivations.namespaces(planned);
        List<String> authored = GenesisDerivations.derivedKeys(namespaces, toMap(draftKeys));
        if (!authored.isEmpty()) {
            throw new IllegalArgumentException("chain " + chainId + ": " + String.join(", ", authored)
                    + (authored.size() == 1 ? " is" : " are") + " derived from the chain's plan at seal and cannot be"
                    + " set in the draft (ADR-072 I67)");
        }
        long magic = networkMagic.orElseThrow(() -> new IllegalArgumentException("chain " + chainId
                + ": a gateway plan is sealed on devkit, preview, preprod or mainnet, whose network magic is known;"
                + " network " + network + " has none"));
        if ("true".equals(consensus.get(SNAPSHOTS_ENABLED))) {
            throw new IllegalArgumentException("chain " + chainId + ": a planned chain cannot enable authenticated"
                    + " snapshots, whose identity profile depends on the constructed machine");
        }
        consensus.keySet().removeIf(key -> GenesisDerivations.derived(namespaces, key));
        for (GenesisDerivationProvider provider : planned) {
            Map<String, String> sealed = provider.sealPlan(chainId, magic, Map.copyOf(consensus));
            for (String key : sealed.keySet()) {
                if (!key.startsWith(provider.planNamespace())) {
                    throw new IllegalStateException("genesis derivation " + provider.id() + " sealed " + key
                            + " outside its plan namespace");
                }
            }
            consensus.keySet().removeIf(key -> key.startsWith(provider.planNamespace()));
            consensus.putAll(sealed);
        }
        return planned;
    }

    /** What {@link #expand} derived, and the derived namespaces it covers. */
    public record Expansion(List<String> namespaces, StateCommitmentIdentity effectiveIdentity,
                            Map<String, String> consensus, Map<String, String> nodeLocal,
                            Map<String, List<String>> summaries) {
        /** The effective genesis id (G_eff) the derivation used. */
        public byte[] effectiveGenesisId() {
            return effectiveIdentity.genesisId();
        }

        /** How a node's settings differ from the derived node-local values (A1: present, with the derived value). */
        public List<String> nodeLocalDifferences(Map<String, String> settings) {
            return GenesisDerivations.nodeLocalDifferences(settings, nodeLocal);
        }

        /** The keys of {@code settings} in one of the derived namespaces, sorted. */
        public List<String> derivedKeys(Map<String, String> settings) {
            return GenesisDerivations.derivedKeys(namespaces, settings);
        }

        /** {@code settings} without the derived namespaces. */
        public Map<String, String> withoutDerived(Map<String, String> settings) {
            return GenesisDerivations.withoutDerived(namespaces, settings);
        }
    }

    /**
     * The effective identity of a chain's settings and the derivations of its planned providers (D3). The settings,
     * keys relative to the chain prefix, must not hold a derived key; the effective identity is computed over them.
     */
    public static Expansion expand(List<GenesisDerivationProvider> planned, String chainId, long networkMagic,
                                   Map<String, String> settings) {
        List<String> namespaces = GenesisDerivations.namespaces(planned);
        List<String> derived = GenesisDerivations.derivedKeys(namespaces, settings);
        if (!derived.isEmpty()) throw new IllegalStateException("derived keys before the derivation: " + derived);
        Runtime runtime = runtime(settings);
        StateCommitmentIdentity effective = EffectiveStateIdentity.of(runtime.inputs(), runtime.stateMachineId(),
                runtime.maxBlockMessages());
        Map<String, String> consensus = new TreeMap<>();
        Map<String, String> nodeLocal = new TreeMap<>();
        Map<String, List<String>> summaries = new TreeMap<>();
        for (GenesisDerivationProvider provider : planned) {
            GenesisDerivation derivation = provider.derive(new GenesisDerivationInput(chainId, networkMagic,
                    effective.genesisId(), runtime.inputs()));
            GenesisDerivations.requireInside(provider, derivation);
            consensus.putAll(derivation.consensus());
            nodeLocal.putAll(derivation.nodeLocal());
            summaries.put(provider.id(), derivation.summary());
        }
        Map<String, String> expanded = new TreeMap<>(settings);
        expanded.putAll(consensus);
        Runtime after = runtime(expanded);
        StateCommitmentIdentity check = EffectiveStateIdentity.of(after.inputs(), after.stateMachineId(),
                after.maxBlockMessages());
        if (!Arrays.equals(check.genesisId(), effective.genesisId())) {
            throw new IllegalStateException("chain " + chainId + ": the derived settings change the effective genesis"
                    + " id (ADR-072 I66)");
        }
        return new Expansion(namespaces, effective, consensus, nodeLocal, summaries);
    }

    /**
     * Join (D4): re-derives a sealed chain's derived namespaces from its plan with this distribution's bundles and
     * refuses unless they equal the sealed ones exactly, as sets of keys and values. Returns the expansion, or
     * {@code null} for a chain without a plan.
     *
     * @param sealed the chain's sealed consensus settings, keys relative to the chain prefix
     */
    public static Expansion requireSealed(Path plugins, String chainId, String network, OptionalLong networkMagic,
                                          Map<String, String> sealed) throws IOException {
        if (!planned(sealed)) return null;
        // A distribution without bundles provides no derivation, so the plan is refused as unread.
        if (!hasBundles(plugins)) return compare(List.of(), chainId, network, networkMagic, sealed);
        try (BindingPluginEnvironment environment = BindingPluginEnvironment.open(plugins)) {
            return compare(providers(environment.providers()), chainId, network, networkMagic, sealed);
        }
    }

    private static boolean hasBundles(Path plugins) throws IOException {
        if (plugins == null || !java.nio.file.Files.isDirectory(plugins)) return false;
        try (var entries = java.nio.file.Files.list(plugins)) {
            return entries.anyMatch(entry -> entry.getFileName().toString().endsWith(".jar"));
        }
    }

    static Expansion compare(List<GenesisDerivationProvider> all, String chainId, String network,
                             OptionalLong networkMagic, Map<String, String> sealed) {
        long magic = networkMagic.orElseThrow(() -> new IllegalArgumentException("chain " + chainId
                + " carries a gateway plan on network " + network + ", which has no fixed network magic"));
        GenesisDerivations.requireClaimed(all, chainId, sealed);
        List<GenesisDerivationProvider> planned = GenesisDerivations.plannedProviders(all, sealed);
        List<String> namespaces = GenesisDerivations.namespaces(planned);
        Expansion expansion = expand(planned, chainId, magic, GenesisDerivations.withoutDerived(namespaces, sealed));
        List<String> differences = GenesisDerivations.differences(namespaces, sealed, expansion.consensus());
        if (!differences.isEmpty()) {
            throw new IllegalArgumentException("chain " + chainId + ": the sealed derived settings differ from this"
                    + " distribution's derivation (ADR-072 I68): " + String.join("; ", differences));
        }
        return expansion;
    }

    /** The derivation's view of a chain's settings, as the runtime forwards them (D3: one shape everywhere). */
    record Runtime(Map<String, String> inputs, String stateMachineId, int maxBlockMessages) {
    }

    static Runtime runtime(Map<String, String> settings) {
        Map<String, String> parsed = new TreeMap<>(settings);
        // The parser requires these, but no signer or peer is used.
        parsed.putIfAbsent("signing-key", "00".repeat(32));
        parsed.putIfAbsent("peers", "");
        var config = AppChainConfigParser.parse(parsed);
        int maxMessages = AppChainEffectsConfig.fromSettings(config.pluginSettings()).consensusProfile(config)
                .maxBlockMessages();
        // The same shape the runtime gives a derivation at node start.
        Map<String, String> inputs = GenesisDerivations.chainSettings(config.pluginSettings(), config.stateMachineId());
        return new Runtime(inputs, config.stateMachineId(), maxMessages);
    }

    private static Map<String, String> toMap(List<String> keys) {
        Map<String, String> map = new TreeMap<>();
        keys.forEach(key -> map.put(key, ""));
        return map;
    }
}
