package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings.property;

/**
 * Parses this node's state-publication settings for one chain (ADR-059 §7 framework addition 12). Node-local, never
 * consensus. Every refusal names the exact property to change.
 */
final class AnchorPublicationConfig {
    private AnchorPublicationConfig() {
    }

    /**
     * @param coSigning whether this node runs the script-anchor co-sign verifier, as the subsystem that wires it
     *                  decides
     */
    static AnchorPublicationSettings from(AppChainConfig config, long protocolMagic, boolean coSigning) {
        Map<String, String> settings = config.pluginSettings();
        boolean enabled = bool(settings, AnchorPublicationSettings.ENABLED, false);
        int minRetrievable = (int) positive(settings, AnchorPublicationSettings.MIN_RETRIEVABLE,
                AnchorPublicationSettings.DEFAULT_MIN_RETRIEVABLE, Integer.MAX_VALUE);
        boolean mirror = bool(settings, AnchorPublicationSettings.MIRROR, true);
        long publishTimeout = positive(settings, AnchorPublicationSettings.PUBLISH_TIMEOUT_MS,
                AnchorPublicationSettings.DEFAULT_TIMEOUT_MS, Long.MAX_VALUE);
        long verifyTimeout = positive(settings, AnchorPublicationSettings.VERIFY_TIMEOUT_MS,
                AnchorPublicationSettings.DEFAULT_TIMEOUT_MS, Long.MAX_VALUE);
        List<AnchorPublicationSettings.Store> stores = new ArrayList<>();
        Set<String> aliases = new LinkedHashSet<>();
        for (String alias : settings.getOrDefault(AnchorPublicationSettings.STORES, "").split(",")) {
            if (!alias.isBlank() && !aliases.add(alias.trim())) {
                throw new IllegalArgumentException(property(AnchorPublicationSettings.STORES)
                        + " names store '" + alias.trim() + "' twice");
            }
        }
        for (String alias : aliases) {
            stores.add(store(settings, alias, AnchorPublicationSettings.STORES));
        }
        return new AnchorPublicationSettings(coSigning, config.anchoringEnabled(), enabled, minRetrievable, stores,
                mirror, publishTimeout, verifyTimeout,
                protocolMagic > 0 ? OptionalLong.of(protocolMagic) : OptionalLong.empty());
    }

    /**
     * The target {@code alias} names: its type is the one under which {@code state-publication-stores.<type>.targets.
     * <alias>.*} settings exist.
     *
     * @param listProperty the setting that names the alias, for messages
     */
    static AnchorPublicationSettings.Store store(Map<String, String> settings, String alias, String listProperty) {
        String type = null;
        String marker = ".targets." + alias + ".";
        for (String key : settings.keySet()) {
            if (!key.startsWith(AnchorPublicationSettings.STORE_TARGETS)) {
                continue;
            }
            String rest = key.substring(AnchorPublicationSettings.STORE_TARGETS.length());
            int at = rest.indexOf(marker);
            if (at > 0) {
                String candidate = rest.substring(0, at);
                if (type != null && !type.equals(candidate)) {
                    throw new IllegalArgumentException("store alias '" + alias + "' is configured under two types, "
                            + property(AnchorPublicationSettings.STORE_TARGETS + type + marker) + "* and "
                            + property(AnchorPublicationSettings.STORE_TARGETS + candidate + marker) + "*");
                }
                type = candidate;
            }
        }
        if (type == null) {
            throw new IllegalArgumentException(property(listProperty) + " names store '" + alias
                    + "', but no " + property(AnchorPublicationSettings.STORE_TARGETS + "<type>.targets." + alias
                    + ".*") + " settings exist");
        }
        String prefix = AnchorPublicationSettings.STORE_TARGETS + type + marker;
        String targetId = settings.getOrDefault(prefix + "target-id", type + "/" + alias).trim();
        boolean independent = bool(settings, prefix + "independent", false);
        AnchorPublicationSettings.Store store = new AnchorPublicationSettings.Store(alias, type, targetId,
                independent);
        if (independent && AnchorPublicationSettings.Store.FILE.equals(type)) {
            throw new IllegalArgumentException("a local file store can never be independent of the members: set "
                    + AnchorPublicationSettings.storeProperty(store, "independent") + "=false");
        }
        return store;
    }

    private static boolean bool(Map<String, String> settings, String key, boolean fallback) {
        String value = settings.get(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String trimmed = value.trim();
        if (!"true".equalsIgnoreCase(trimmed) && !"false".equalsIgnoreCase(trimmed)) {
            throw new IllegalArgumentException(property(key) + " must be true or false, got '" + value + "'");
        }
        return Boolean.parseBoolean(trimmed);
    }

    private static long positive(Map<String, String> settings, String key, long fallback, long max) {
        String value = settings.get(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 1 || parsed > max) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(property(key) + " must be a positive integer, got '" + value + "'");
        }
    }
}
