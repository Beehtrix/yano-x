package org.yanoproject.x.framework.api.appchain.publication;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One configured publication store target: {@code yano.app-chain.state-publication-stores.<type>.targets.<alias>.*}.
 *
 * @param chainId     the chain the target serves
 * @param type        the store type
 * @param alias       the alias {@code anchor.publication.stores} names
 * @param targetId    the identity distinct stores are counted by
 * @param independent the operator declares the store run independently of the members
 * @param settings    the target's own fields, relative to its prefix (such as {@code directory} or
 *                    {@code read-base-url}); may hold credentials, so never log or echo it
 */
public record StoreTarget(String chainId, String type, String alias, String targetId, boolean independent,
                          Map<String, String> settings) {

    public StoreTarget {
        Objects.requireNonNull(chainId, "chainId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(targetId, "targetId");
        settings = Map.copyOf(Objects.requireNonNull(settings, "settings"));
    }

    /** The full property name of one of this target's fields, for messages. */
    public String property(String field) {
        return AnchorPublicationSettings.property(AnchorPublicationSettings.STORE_TARGETS + type + ".targets."
                + alias + "." + field);
    }

    /** A field's trimmed value, empty when absent or blank. */
    public Optional<String> setting(String field) {
        String value = settings.get(field);
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value.trim());
    }

    /** A required field's trimmed value. */
    public String require(String field) {
        return setting(field).orElseThrow(() -> new IllegalArgumentException(property(field) + " is required"));
    }

    @Override
    public String toString() {
        // Never print the settings: they may hold credentials.
        return "StoreTarget[" + type + "/" + alias + ", targetId=" + targetId + ", independent=" + independent + "]";
    }
}
