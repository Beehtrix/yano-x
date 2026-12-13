package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 addition 14: store targets are created through the catalog's {@code state-publication-store} kind. */
class PublicationStoresTest {
    private static final Logger LOG = LoggerFactory.getLogger(PublicationStoresTest.class);
    private static final AnchorPublicationSettings SETTINGS = new AnchorPublicationSettings(true, false, true, 2,
            List.of(new AnchorPublicationSettings.Store("a", "file", "file/a", false),
                    new AnchorPublicationSettings.Store("k", "ipfs", "ipfs/k", true)),
            true, 600_000, 600_000, false, false, OptionalLong.empty());

    @Test
    void eachTargetGetsOnlyItsOwnFieldsFromTheCatalogSelectedType() {
        List<StoreTarget> created = new ArrayList<>();
        StatePublicationStoreFactory file = factory("file", created);
        StatePublicationStoreFactory ipfs = factory("ipfs", created);
        try (PublicationStores stores = PublicationStores.open("c", SETTINGS, Map.of(
                "state-publication-stores.file.targets.a.directory", "/tmp/a",
                "state-publication-stores.ipfs.targets.k.api-url", "http://127.0.0.1:5001",
                "state-publication-stores.ipfs.targets.other.api-url", "x"), registry(file, ipfs), LOG)) {
            assertThat(stores.targets()).hasSize(2);
        }
        assertThat(created).extracting(StoreTarget::alias).containsExactly("a", "k");
        assertThat(created.get(0).settings()).containsOnlyKeys("directory");
        assertThat(created.get(1).settings()).containsOnlyKeys("api-url");
        assertThat(created.get(1).independent()).isTrue();
        assertThat(created.get(1).toString()).doesNotContain("127.0.0.1");
    }

    @Test
    void aMissingStoreTypeRefusesStartupWithTheSettingToChange() {
        assertThatThrownBy(() -> PublicationStores.open("c", SETTINGS, Map.of(), registry(factory("file",
                new ArrayList<>())), LOG))
                .hasMessageContaining("no state-publication-store plugin of type 'ipfs'")
                .hasMessageContaining("yano.app-chain.anchor.publication.stores");
    }

    /** P4-8: a target without a read endpoint is named at startup, with the setting to add. */
    @Test
    void aTargetWithoutAReadEndpointIsNamedAtStartup() {
        Logger log = Mockito.mock(Logger.class);
        StatePublicationStoreFactory writeOnly = new StatePublicationStoreFactory() {
            @Override
            public String type() {
                return "file";
            }

            @Override
            public StatePublicationStore create(StoreTarget target) {
                StatePublicationStore inner = PublicationTestStores.store(new PublicationTestStores.Backing(false),
                        true);
                return new StatePublicationStore() {
                    @Override public boolean canWrite() { return true; }
                    @Override public boolean canRead() { return false; }
                    @Override public PutResult put(String key, Path file, byte[] hash, long size,
                                                   byte[] cid) throws IOException {
                        return inner.put(key, file, hash, size, cid);
                    }
                    @Override public Optional<InputStream> open(String key, Optional<byte[]> cid,
                                                                       long maxBytes) {
                        return Optional.empty();
                    }
                    @Override public void close() { }
                };
            }
        };
        try (PublicationStores ignored = PublicationStores.open("c", SETTINGS, Map.of(), registry(writeOnly,
                factory("ipfs", new ArrayList<>())), log)) {
            assertThat(Mockito.mockingDetails(log).getInvocations()).anySatisfy(invocation -> {
                assertThat(invocation.getMethod().getName()).isEqualTo("warn");
                assertThat(Arrays.deepToString(invocation.getArguments()))
                        .contains("has no read endpoint")
                        .contains("yano.app-chain.state-publication-stores.file.targets.a.read-base-url");
            });
        }
    }

    private static StatePublicationStoreFactory factory(String type, List<StoreTarget> created) {
        return new StatePublicationStoreFactory() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public StatePublicationStore create(StoreTarget target) {
                created.add(target);
                return PublicationTestStores.store(new PublicationTestStores.Backing(false), true);
            }
        };
    }

    private static PluginProviderRegistry registry(StatePublicationStoreFactory... factories) {
        return new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                for (StatePublicationStoreFactory factory : factories) {
                    if (type == StatePublicationStoreFactory.class && factory.type().equals(selector)) {
                        return Optional.of(type.cast(factory));
                    }
                }
                return Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                return List.of();
            }
        };
    }
}
