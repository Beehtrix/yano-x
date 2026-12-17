package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The object stores the state history archive is uploaded to (ADR-076 D7): the targets {@code storage.history.stores}
 * names, created through the {@code state-publication-store} contribution kind as the publication stores are, with the
 * same {@code state-publication-stores.<type>.targets.<alias>.*} settings. Only stores that can list their objects and
 * read them back with their own credentials are accepted ({@code s3} with credentials, {@code file} with a directory);
 * any other is refused at start with the setting to change. Objects live under {@code v1/<namespace>/history/}, the
 * namespace of the chain's publication identity.
 */
final class StateHistoryStores implements AutoCloseable {
    /** One target and its store. */
    record Target(String alias, String type, StatePublicationStore store) {
        Target {
            Objects.requireNonNull(alias, "alias");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(store, "store");
        }
    }

    private static final String FILE = "file";

    private final List<Target> targets;
    private final String namespaceHex;

    StateHistoryStores(List<Target> targets, String namespaceHex) {
        this.targets = List.copyOf(targets);
        this.namespaceHex = Objects.requireNonNull(namespaceHex, "namespaceHex");
    }

    List<Target> targets() {
        return targets;
    }

    /** The key prefix of this chain's archive in every store: {@code v1/<namespace>/history/}. */
    String keyPrefix() {
        return keyPrefix(namespaceHex);
    }

    String namespaceHex() {
        return namespaceHex;
    }

    static String keyPrefix(String namespaceHex) {
        return "v1/" + namespaceHex + "/history/";
    }

    /**
     * Creates every target {@code upload.stores()} names, refusing a type that is not installed, an invalid target,
     * and a store that cannot list and read back.
     *
     * @param pluginSettings the chain's settings, where {@code state-publication-stores.<type>.targets.<alias>.*} live
     */
    static StateHistoryStores open(String chainId, StateHistorySettings.Upload upload,
                                   Map<String, String> pluginSettings, PluginProviderRegistry registry,
                                   String namespaceHex, Path archiveDirectory) {
        Objects.requireNonNull(registry, "registry");
        String list = AnchorPublicationSettings.property(StateHistorySettings.STORES);
        List<Target> created = new ArrayList<>();
        try {
            for (String alias : upload.stores()) {
                AnchorPublicationSettings.Store config = AnchorPublicationConfig.store(pluginSettings, alias,
                        StateHistorySettings.STORES);
                if (FILE.equals(config.type())) {
                    refuseOverlap(chainId, alias, fields(pluginSettings, config).get("directory"),
                            archiveDirectory);
                }
                StatePublicationStoreFactory factory = registry.find(StatePublicationStoreFactory.class,
                                config.type())
                        .orElseThrow(() -> new IllegalArgumentException("App-chain '" + chainId + "': no "
                                + "state-publication-store plugin of type '" + config.type() + "' is installed for "
                                + AnchorPublicationSettings.storeProperty(config, "*") + " (available: "
                                + registry.names(StatePublicationStoreFactory.class) + "); install its bundle, or "
                                + "remove '" + alias + "' from " + list));
                StatePublicationStore store = factory.create(new StoreTarget(chainId, config.type(), alias,
                        config.targetId(), config.independent(), fields(pluginSettings, config)));
                created.add(new Target(alias, config.type(), store));
                if (!store.canList()) {
                    throw new IllegalArgumentException("App-chain '" + chainId + "': " + list + " names store '"
                            + alias + "' of type " + config.type() + ", which cannot list its objects and read them "
                            + "back with its own credentials, as the state history archive needs to verify uploads "
                            + "and read history from the store: remove '" + alias + "' from " + list + ", or name "
                            + "an s3 target with endpoint, bucket, access-key-file and secret-key-file, or a file "
                            + "target with a directory");
                }
            }
            return new StateHistoryStores(created, namespaceHex);
        } catch (RuntimeException failure) {
            created.forEach(target -> closeQuietly(target.store()));
            throw failure;
        }
    }

    /**
     * A file store inside the archive directory, or holding it, would count the archive's own files as their backup
     * (and deleting one would delete both): refused, comparing real paths.
     */
    private static void refuseOverlap(String chainId, String alias, String directory, Path archiveDirectory) {
        if (directory == null || directory.isBlank() || archiveDirectory == null) {
            return;
        }
        Path store = real(Path.of(directory.trim()));
        Path archive = real(archiveDirectory);
        if (store.startsWith(archive) || archive.startsWith(store)) {
            throw new IllegalArgumentException("App-chain '" + chainId + "': "
                    + AnchorPublicationSettings.property(AnchorPublicationSettings.STORE_TARGETS + FILE + ".targets."
                    + alias + ".directory") + " (" + store + ") and "
                    + AnchorPublicationSettings.property(StateHistorySettings.DIR) + " (" + archive + ") overlap; a "
                    + "history store must be a directory outside the archive, and the archive outside it");
        }
    }

    /** The real path of {@code path}: its nearest existing ancestor resolved, the rest appended. */
    static Path real(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
        } catch (IOException unreadable) {
            return absolute;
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
            // A store that fails to close holds nothing the archive relies on.
        }
    }
}
