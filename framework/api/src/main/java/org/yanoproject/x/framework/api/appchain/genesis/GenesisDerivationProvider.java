package org.yanoproject.x.framework.api.appchain.genesis;

import java.util.List;
import java.util.Map;

/**
 * Plugin contribution of a genesis derivation (contribution kind {@code genesis-derivation}, ADR-072 D1, D3). A chain
 * whose sealed settings carry a plan under {@link #planNamespace()} gets every setting of the
 * {@linkplain #derivedNamespaces() derived namespaces} from {@link #derive}, a pure function of the chain's effective
 * genesis id, the plan and the chain's other settings. Nobody authors a derived value:
 * <ul>
 *   <li>{@code seal} refuses a draft that sets a derived key, computes the configured genesis id over the settings
 *       without the derived namespaces, the effective genesis id from it, and writes {@link #derive}'s consensus
 *       settings into the sealed file;</li>
 *   <li>{@code join} and every node start recompute {@link #derive} and refuse unless the derived namespaces equal its
 *       result exactly, as sets of keys and values ({@link GenesisDerivations#differences}).</li>
 * </ul>
 * A provider must be deterministic and offline: it reads no clock, network, file or environment, and the same inputs
 * give the same settings on every machine.
 */
public interface GenesisDerivationProvider {

    /** The contribution name. */
    String id();

    /**
     * The settings namespace of this derivation's plan, relative to the chain prefix and ending with {@code .}, such as
     * {@code gateway.}. A chain with any key under it is planned; a chain without one is not touched.
     */
    String planNamespace();

    /**
     * The derived namespaces, relative to the chain prefix: an entry ending with {@code .} covers every key under it,
     * any other entry exactly one key.
     */
    List<String> derivedNamespaces();

    /**
     * Seal: checks the draft's plan (its fields and their bounds) against the chain's other settings and returns the
     * plan's entries as they are sealed, keys relative to the chain prefix and all under {@link #planNamespace()},
     * including the fields that seal adds, such as the derivation digest of this distribution. Refuses with an
     * {@link IllegalArgumentException} naming the field.
     *
     * @param settings the chain's settings without the derived namespaces
     */
    Map<String, String> sealPlan(String chainId, long networkMagic, Map<String, String> settings);

    /**
     * The derived settings of a planned chain. Refuses with an {@link IllegalArgumentException} when the plan is
     * invalid or was sealed for other templates (its derivation digest is not this distribution's).
     */
    GenesisDerivation derive(GenesisDerivationInput input);
}
