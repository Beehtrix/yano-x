package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.api.plugin.spi.PluginCallbackScope;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.host.AppLedgerKindBindings;
import org.yanoproject.x.publication.file.FilePublicationStoreFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 D7 on a packaged node: a history store comes from a plugin through the host's
 * {@code state-publication-store} facade, which must forward {@code canList}, {@code list} and {@code get} inside
 * the plugin's callback scope. A file target opens (it lists, so it is not refused), takes an upload and passes the
 * read-back.
 */
@Timeout(120)
class StateHistoryStoreFacadeTest {
    private static final String NAMESPACE = "ef".repeat(32);

    @TempDir
    Path directory;

    @Test
    void aFileStoreThroughThePluginFacadeOpensAndTakesUploads() throws Exception {
        StateHistorySettings settings = StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900)
                .withUpload(new StateHistorySettings.Upload(List.of("disk"),
                        StateHistorySettings.LocalRetention.ALL, 0));
        Scope scope = new Scope();
        StatePublicationStoreFactory facade = new AppLedgerKindBindings.PublicationStore()
                .facade(new FilePublicationStoreFactory(), scope);
        PluginProviderRegistry registry = new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                return type == StatePublicationStoreFactory.class && "file".equals(selector)
                        ? Optional.of(type.cast(facade)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                return List.of("file");
            }
        };
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("ledger"), settings);
        try {
            chain.commitPayments(12, 2, new Random(1));
            chain.sealer().runOnce();
            chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get, () -> Long.MAX_VALUE,
                    StateHistoryFolder.Faults.NONE);
            Path bucket = directory.resolve("bucket");
            StateHistoryStores stores = StateHistoryStores.open("state-history", settings.upload(),
                    Map.of("state-publication-stores.file.targets.disk.directory", bucket.toString()), registry,
                    NAMESPACE, settings.directory(chain.ledgerPath.toString()));
            assertThat(stores.targets()).singleElement()
                    .satisfies(target -> assertThat(target.store().canList()).isTrue());
            StateHistoryUploader uploader = chain.store.stateHistoryUploader(settings, "state-history", stores,
                    chain.clock::get, StateHistoryUploader.Faults.NONE);
            int before = scope.calls.get();
            uploader.runOnce();

            Map<String, Object> status = new LinkedHashMap<>();
            status.put("state", "OK");
            uploader.addStatus(status);
            assertThat(status).containsEntry("state", "OK").containsEntry("uploads", 2L)
                    .containsEntry("uploadBacklogObjects", 0L);
            try (Stream<Path> uploaded = Files.walk(bucket.resolve("v1/" + NAMESPACE + "/history/segments"))) {
                assertThat(uploaded.filter(path -> path.getFileName().toString().equals("manifest.json")))
                        .hasSize(2);
            }
            // The listing, the puts and the read-backs all went through the plugin's callback scope.
            assertThat(scope.calls.get() - before).isGreaterThanOrEqualTo(1 + 2 * 2 * 2);
        } finally {
            chain.close();
        }
    }

    /** A callback scope that counts its calls. */
    private static final class Scope implements PluginCallbackScope {
        final AtomicInteger calls = new AtomicInteger();

        @Override public String bundleId() { return "org.yanoproject.x.publication.file"; }
        @Override public String selector() { return "file"; }
        @Override public ClassLoader loader() { return Scope.class.getClassLoader(); }

        @Override
        public <T, X extends Throwable> T call(Callback<T, X> callback) throws X {
            calls.incrementAndGet();
            return callback.get();
        }

        @Override
        public <X extends Throwable> void run(Action<X> action) throws X {
            call(() -> {
                action.run();
                return null;
            });
        }

        @Override public <X extends Throwable> void runCleanup(Action<X> action) throws X { run(action); }
        @Override public <T> T activation(String action, Supplier<T> supplier) { return supplier.get(); }
        @Override public <T> T product(T product, UnaryOperator<T> wrap) { return wrap.apply(product); }
        @Override public <T> List<T> products(List<T> products, UnaryOperator<T> wrap) {
            return products.stream().map(wrap).toList();
        }
    }
}
