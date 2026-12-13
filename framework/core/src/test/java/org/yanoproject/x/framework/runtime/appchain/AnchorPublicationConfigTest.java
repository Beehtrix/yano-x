package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 addition 12: node publication settings, with refusals that name the exact setting. */
class AnchorPublicationConfigTest {

    @Test
    void parsesStoresAndDefaults() {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("anchor.publication.enabled", "true");
        settings.put("anchor.publication.stores", "a, b");
        settings.put("state-publication-stores.file.targets.a.directory", "/tmp/a");
        settings.put("state-publication-stores.s3.targets.b.bucket", "x");
        settings.put("state-publication-stores.s3.targets.b.independent", "true");
        settings.put("state.proof-pruning.l1-stable-anchor-floor", "true");
        AnchorPublicationSettings parsed = AnchorPublicationConfig.from(config(settings), 1, true);
        assertThat(parsed.enabled()).isTrue();
        assertThat(parsed.coSigning()).isTrue();
        assertThat(parsed.anchoring()).isFalse();
        assertThat(parsed.minRetrievable()).isEqualTo(2);
        assertThat(parsed.mirror()).isTrue();
        assertThat(parsed.publishTimeoutMs()).isEqualTo(600_000);
        assertThat(parsed.stores()).containsExactly(
                new AnchorPublicationSettings.Store("a", "file", "file/a", false),
                new AnchorPublicationSettings.Store("b", "s3", "s3/b", true));
        assertThat(parsed.anyIndependent()).isTrue();
        assertThat(parsed.anchorFloor()).isTrue();
        assertThat(parsed.proofPruning()).isFalse();
        assertThat(parsed.l1NetworkMagic()).hasValue(1);
        assertThat(AnchorPublicationConfig.from(config(settings), 1, false).coSigning())
                .as("co-signing is the subsystem's wiring decision, not a setting").isFalse();
    }

    @Test
    void refusalsNameTheSettingToChange() {
        assertThatThrownBy(() -> AnchorPublicationConfig.from(config(Map.of(
                "anchor.publication.stores", "a",
                "state-publication-stores.file.targets.a.independent", "true")), 0, false))
                .hasMessageContaining("yano.app-chain.state-publication-stores.file.targets.a.independent=false");
        assertThatThrownBy(() -> AnchorPublicationConfig.from(config(Map.of(
                "anchor.publication.stores", "missing")), 0, false))
                .hasMessageContaining("yano.app-chain.anchor.publication.stores");
        assertThatThrownBy(() -> AnchorPublicationConfig.from(config(Map.of(
                "anchor.publication.min-retrievable", "0")), 0, false))
                .hasMessageContaining("yano.app-chain.anchor.publication.min-retrievable");
        assertThatThrownBy(() -> AnchorPublicationConfig.from(config(Map.of(
                "anchor.publication.enabled", "yes")), 0, false))
                .hasMessageContaining("yano.app-chain.anchor.publication.enabled");
    }

    private static AppChainConfig config(Map<String, String> settings) {
        String member = "11".repeat(32);
        return AppChainConfig.builder("publication-config").signingKeyHex("22".repeat(32))
                .memberKeysHex(Set.of(member)).proposerKeyHex(member).pluginSettings(settings).build();
    }
}
