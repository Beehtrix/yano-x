package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import org.yanoproject.x.framework.runtime.appchain.StoreStateHistorySource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * The object store {@code appchain history} reads an archive from (ADR-076 D7, T12): a {@code state-publication-store}
 * target given on the command line with the same fields as the node's
 * {@code state-publication-stores.<type>.targets.<alias>.*} settings, read with its own credentials. The store type is
 * found on the class path: the launcher adds the {@code s3} and {@code file} store bundles of the distribution's
 * {@code plugins/} (or {@code optional-plugins/}).
 */
final class HistoryStore {
    static final long DEFAULT_CACHE_MB = 4_096;

    private HistoryStore() {
    }

    /** Whether the arguments name a store. */
    static boolean named(Args args) {
        return args.value("store") != null || args.value("store-dir") != null;
    }

    /**
     * The store the arguments name, as a source that fetches files into {@code fetchDirectory}. The namespace is
     * {@code --namespace}, else the one the trusted node reports in its status ({@code storage.history.storeNamespace}).
     */
    static StoreStateHistorySource open(Args args, String chainId, NodeClient trusted, Path fetchDirectory) {
        String type;
        Map<String, String> settings = new LinkedHashMap<>();
        if (args.value("store-dir") != null) {
            if (args.value("store") != null && !"file".equals(args.value("store"))) {
                throw CliException.usage("--store-dir names a file store; it cannot go with --store "
                        + args.value("store"));
            }
            type = "file";
            settings.put("directory", args.value("store-dir"));
        } else {
            type = args.value("store");
        }
        for (String setting : args.values("store-setting")) {
            int equals = setting.indexOf('=');
            if (equals <= 0) {
                throw CliException.usage("--store-setting takes <field>=<value>, such as bucket=archive");
            }
            settings.put(setting.substring(0, equals).trim(), setting.substring(equals + 1).trim());
        }
        StatePublicationStoreFactory factory = null;
        List<String> available = new java.util.ArrayList<>();
        for (StatePublicationStoreFactory candidate : ServiceLoader.load(StatePublicationStoreFactory.class,
                HistoryStore.class.getClassLoader())) {
            available.add(candidate.type());
            if (candidate.type().equals(type)) {
                factory = candidate;
            }
        }
        if (factory == null) {
            throw CliException.failure("No store type '" + type + "' is on the class path (available: " + available
                    + "). Run ./yano.sh appchain history from the JVM distribution, whose launcher adds the s3 and "
                    + "file store bundles from plugins/ or optional-plugins/.");
        }
        // Everything that can fail without the store is settled first, so no store client is left open.
        String namespace = args.value("namespace");
        if (namespace == null) {
            namespace = nodeNamespace(trusted, chainId);
        }
        long cacheMb = args.value("cache-mb") == null ? DEFAULT_CACHE_MB : parse(args.value("cache-mb"));
        StatePublicationStore store;
        try {
            store = factory.create(new StoreTarget(chainId, type, "history", type + "/history", false, settings));
        } catch (IllegalArgumentException invalid) {
            // The factory names its own settings with the node's property prefix; on the command line they are
            // --store-setting fields.
            throw CliException.usage("The " + type + " store is not usable: " + invalid.getMessage()
                    + " (give each field as --store-setting <field>=<value>)");
        }
        if (!store.canList()) {
            store.close();
            throw CliException.usage("The " + type + " store cannot list its objects and read them back: give it "
                    + "write credentials (s3: endpoint, bucket, access-key-file, secret-key-file) or a directory "
                    + "(file)");
        }
        try {
            return new StoreStateHistorySource(store, namespace, fetchDirectory, cacheMb * 1024 * 1024);
        } catch (IllegalArgumentException invalid) {
            store.close();
            throw CliException.usage("--namespace must be 64 lowercase hex digits");
        }
    }

    private static String nodeNamespace(NodeClient trusted, String chainId) {
        JsonNode status = trusted.require("/api/v1/app-chain/chains/" + chainId + "/status");
        String namespace = status.path("storage").path("history").path("storeNamespace").asText("");
        if (namespace.isEmpty()) {
            throw CliException.failure("The trusted node does not report storage.history.storeNamespace for "
                    + chainId + "; give --namespace <hex> (the chain's publication namespace)");
        }
        return namespace;
    }

    private static long parse(String value) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 1) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw CliException.usage("--cache-mb must be a positive number");
        }
    }
}
