package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * This node's publication store targets for one chain (ADR-059 §7 framework addition 14), created through the
 * {@code state-publication-store} contribution kind: the plugin catalog selects each type, never a raw service
 * lookup. A missing type or an invalid target refuses startup with the exact setting to change.
 */
final class PublicationStores implements AutoCloseable {

    /** One target with its store. */
    record Target(AnchorPublicationSettings.Store config, StatePublicationStore store) {
        String alias() {
            return config.alias();
        }

        String targetId() {
            return config.targetId();
        }

        boolean file() {
            return AnchorPublicationSettings.Store.FILE.equals(config.type());
        }

        boolean ipfs() {
            return "ipfs".equals(config.type());
        }
    }

    private final List<Target> targets;

    PublicationStores(List<Target> targets) {
        this.targets = List.copyOf(targets);
    }

    List<Target> targets() {
        return targets;
    }

    /**
     * Creates every target {@code anchor.publication.stores} names.
     *
     * @param pluginSettings the chain's settings, where {@code state-publication-stores.<type>.targets.<alias>.*} live
     */
    static PublicationStores open(String chainId, AnchorPublicationSettings settings,
                                  Map<String, String> pluginSettings, PluginProviderRegistry registry, Logger log) {
        Objects.requireNonNull(registry, "registry");
        List<Target> created = new ArrayList<>();
        try {
            for (AnchorPublicationSettings.Store store : settings.stores()) {
                StatePublicationStoreFactory factory = registry.find(StatePublicationStoreFactory.class,
                                store.type())
                        .orElseThrow(() -> new IllegalArgumentException("no state-publication-store plugin of type '"
                                + store.type() + "' is installed for "
                                + AnchorPublicationSettings.storeProperty(store, "*") + " (available: "
                                + registry.names(StatePublicationStoreFactory.class)
                                + "); install its bundle, or remove '" + store.alias() + "' from "
                                + AnchorPublicationSettings.property(AnchorPublicationSettings.STORES)));
                created.add(new Target(store, factory.create(new StoreTarget(chainId, store.type(), store.alias(),
                        store.targetId(), store.independent(), fields(pluginSettings, store)))));
            }
            for (Target target : created) {
                if (!target.store().canRead()) {
                    // A target without a read endpoint never counts toward min-retrievable.
                    log.warn("App-chain '{}': publication store '{}' has no read endpoint, so it never counts toward"
                            + " {}: set {} (for s3, the URL where the deterministic keys resolve, prefix included)",
                            chainId, target.alias(),
                            AnchorPublicationSettings.property(AnchorPublicationSettings.MIN_RETRIEVABLE),
                            AnchorPublicationSettings.storeProperty(target.config(),
                                    target.store().readEndpointSetting()));
                }
            }
            return new PublicationStores(created);
        } catch (RuntimeException failure) {
            created.forEach(target -> closeQuietly(target.store()));
            throw failure;
        }
    }

    private static Map<String, String> fields(Map<String, String> pluginSettings,
                                              AnchorPublicationSettings.Store store) {
        String prefix = AnchorPublicationSettings.STORE_TARGETS + store.type() + ".targets." + store.alias() + ".";
        Map<String, String> fields = new LinkedHashMap<>();
        pluginSettings.forEach((key, value) -> {
            if (key.startsWith(prefix) && value != null) {
                fields.put(key.substring(prefix.length()), value);
            }
        });
        return fields;
    }

    @Override
    public void close() {
        targets.forEach(target -> closeQuietly(target.store()));
    }

    private static void closeQuietly(StatePublicationStore store) {
        try {
            store.close();
        } catch (RuntimeException ignored) {
            // A store that fails to close holds nothing the node relies on.
        }
    }
}
