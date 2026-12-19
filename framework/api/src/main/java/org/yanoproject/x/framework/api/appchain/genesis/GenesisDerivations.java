package org.yanoproject.x.framework.api.appchain.genesis;

import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The generic rules of a {@link GenesisDerivationProvider}'s namespaces (ADR-072 D4, I67, I68), shared by seal, join
 * and node start so that each compares the same way.
 */
public final class GenesisDerivations {
    /**
     * The plan namespaces the framework's configuration reference declares (ADR-072 D2). A key under one of them that no
     * registered provider reads is refused, so a plan is never sealed or started without its derivation.
     */
    public static final List<String> PLAN_NAMESPACES = List.of("gateway.");

    private GenesisDerivations() {
    }

    /** The chain's state machine id, as the sealed settings name it. */
    public static final String STATE_MACHINE = "state-machine";
    /**
     * A running chain's settings as a derivation reads them: its forwarded plugin settings and the state machine id,
     * which the sealed settings carry and the forwarded map leaves out. Seal and join give a derivation this same
     * shape, so a derivation reads the same inputs everywhere.
     */
    public static Map<String, String> chainSettings(Map<String, String> pluginSettings, String stateMachineId) {
        Map<String, String> settings = new TreeMap<>(pluginSettings);
        if (stateMachineId != null) settings.put(STATE_MACHINE, stateMachineId);
        return settings;
    }

    /** Refuses settings under a {@linkplain #PLAN_NAMESPACES plan namespace} that none of {@code providers} reads. */
    public static void requireClaimed(List<GenesisDerivationProvider> providers, String chainId,
                                      Map<String, String> settings) {
        for (String namespace : PLAN_NAMESPACES) {
            boolean present = settings.keySet().stream().anyMatch(key -> key.startsWith(namespace));
            if (present && providers.stream().noneMatch(provider -> namespace.equals(provider.planNamespace()))) {
                throw new IllegalArgumentException("chain " + chainId + ": its settings carry a " + namespace
                        + " plan, but no plugin of this distribution provides its genesis derivation");
            }
        }
    }

    /** Whether {@code settings} carry anything under a {@linkplain #PLAN_NAMESPACES plan namespace}. */
    public static boolean hasPlan(Map<String, String> settings) {
        return settings.keySet().stream().anyMatch(key -> PLAN_NAMESPACES.stream().anyMatch(key::startsWith));
    }

    /** Whether {@code key} lies in one of {@code namespaces}. */
    public static boolean derived(List<String> namespaces, String key) {
        for (String namespace : namespaces) {
            if (namespace.endsWith(".") ? key.startsWith(namespace) : key.equals(namespace)) return true;
        }
        return false;
    }

    /** Whether {@code settings} carry a plan for {@code provider}. */
    public static boolean planned(GenesisDerivationProvider provider, Map<String, String> settings) {
        String namespace = provider.planNamespace();
        return settings.keySet().stream().anyMatch(key -> key.startsWith(namespace));
    }

    /** The keys of {@code settings} in a derived namespace, sorted. */
    public static List<String> derivedKeys(List<String> namespaces, Map<String, String> settings) {
        return settings.keySet().stream().filter(key -> derived(namespaces, key)).sorted().toList();
    }

    /** {@code settings} without its derived namespaces. */
    public static Map<String, String> withoutDerived(List<String> namespaces, Map<String, String> settings) {
        Map<String, String> kept = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (!derived(namespaces, key)) kept.put(key, value);
        });
        return kept;
    }

    /**
     * Every difference between the derived namespaces of {@code settings} and {@code expected}, compared as sets of
     * keys and values: a missing key, an extra key and a different value each give one line. Empty when they are equal.
     */
    public static List<String> differences(List<String> namespaces, Map<String, String> settings,
                                           Map<String, String> expected) {
        Objects.requireNonNull(expected, "expected");
        TreeSet<String> keys = new TreeSet<>(derivedKeys(namespaces, settings));
        keys.addAll(expected.keySet());
        List<String> differences = new ArrayList<>();
        for (String key : keys) {
            String actual = derived(namespaces, key) ? settings.get(key) : null;
            String wanted = expected.get(key);
            if (wanted == null) {
                differences.add(key + " is set but is not derived");
            } else if (actual == null) {
                differences.add(key + " is missing (derived: " + wanted + ")");
            } else if (!actual.equals(wanted)) {
                differences.add(key + " is " + actual + ", derived " + wanted);
            }
        }
        return differences;
    }

    /**
     * ADR-072 A1 (r5): how a node's settings differ from a derivation's node-local values (the values seal writes into
     * every node's configuration, such as an executor's non-secret pins): each must be present with the derived value.
     */
    public static List<String> nodeLocalDifferences(Map<String, String> settings, Map<String, String> expected) {
        List<String> differences = new ArrayList<>();
        for (Map.Entry<String, String> entry : new java.util.TreeMap<>(expected).entrySet()) {
            String actual = settings.get(entry.getKey());
            if (actual == null) {
                differences.add(entry.getKey() + " is missing (derived: " + entry.getValue() + ")");
            } else if (!actual.equals(entry.getValue())) {
                differences.add(entry.getKey() + " is " + actual + ", derived " + entry.getValue());
            }
        }
        return differences;
    }

    /** The providers that {@code settings} carry a plan for. */
    public static List<GenesisDerivationProvider> plannedProviders(List<GenesisDerivationProvider> providers,
                                                                   Map<String, String> settings) {
        return providers.stream().filter(provider -> planned(provider, settings)).toList();
    }

    /** The union of the derived namespaces of {@code providers}. */
    public static List<String> namespaces(List<GenesisDerivationProvider> providers) {
        List<String> namespaces = new ArrayList<>();
        for (GenesisDerivationProvider provider : providers) {
            for (String namespace : provider.derivedNamespaces()) {
                if (!namespaces.contains(namespace)) namespaces.add(namespace);
            }
        }
        return List.copyOf(namespaces);
    }

    /**
     * Node start (ADR-072 D4, I66, I68, I69): for every provider {@code settings} carry a plan for, the effective genesis
     * id computed over the settings without the derived namespaces ({@link EffectiveStateIdentity}) must be the
     * runtime's identity, and the derived namespaces must equal the provider's derivation from it exactly. Settings
     * here are the node's merged configuration, so a configuration layer that overrides, adds or removes a derived
     * key is refused. Returns normally for a chain without a plan.
     *
     * @throws IllegalArgumentException naming the first difference
     */
    public static void requireDerived(List<GenesisDerivationProvider> providers, String chainId, long networkMagic,
                                      StateCommitmentIdentity runtimeIdentity, Map<String, String> settings) {
        requireClaimed(providers, chainId, settings);
        List<GenesisDerivationProvider> planned = plannedProviders(providers, settings);
        if (planned.isEmpty()) return;
        List<String> namespaces = namespaces(planned);
        Map<String, String> inputs = withoutDerived(namespaces, settings);
        StateCommitmentIdentity effective = EffectiveStateIdentity.of(inputs);
        if (!Arrays.equals(effective.genesisId(), runtimeIdentity.genesisId())) {
            throw new IllegalArgumentException("chain " + chainId + ": its state identity's genesis id "
                    + HexFormat.of().formatHex(runtimeIdentity.genesisId()) + " is not the effective genesis id "
                    + HexFormat.of().formatHex(effective.genesisId()) + " of its settings without the derived "
                    + "namespaces, which the sealed derivation used (ADR-072 I66)");
        }
        for (GenesisDerivationProvider provider : planned) {
            GenesisDerivation derivation = provider.derive(new GenesisDerivationInput(chainId, networkMagic,
                    effective.genesisId(), inputs));
            requireInside(provider, derivation);
            List<String> differences = differences(provider.derivedNamespaces(), settings, derivation.consensus());
            if (!differences.isEmpty()) {
                throw new IllegalArgumentException("chain " + chainId + ": the settings derived by "
                        + provider.id() + " differ from its derivation (ADR-072 I68): "
                        + String.join("; ", differences));
            }
            List<String> local = nodeLocalDifferences(settings, derivation.nodeLocal());
            if (!local.isEmpty()) {
                throw new IllegalArgumentException("chain " + chainId + ": this node's settings differ from the"
                        + " node-local values " + provider.id() + " derives (ADR-072 A1): " + String.join("; ", local));
            }
        }
    }

    /** Refuses a derivation whose consensus settings leave the provider's derived namespaces. */
    public static void requireInside(GenesisDerivationProvider provider, GenesisDerivation derivation) {
        List<String> namespaces = provider.derivedNamespaces();
        for (String key : derivation.consensus().keySet()) {
            if (!derived(namespaces, key)) {
                throw new IllegalStateException("genesis derivation " + provider.id() + " derived " + key
                        + ", which is outside its derived namespaces");
            }
        }
    }
}
