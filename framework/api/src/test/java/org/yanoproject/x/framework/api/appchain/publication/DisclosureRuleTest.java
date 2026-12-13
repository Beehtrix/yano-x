package org.yanoproject.x.framework.api.appchain.publication;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DisclosureRuleTest {

    @Test
    void scopesToAComponentOnce() {
        DisclosureRule rule = DisclosureRule.prefix("ap/claim/");
        DisclosureRule scoped = rule.inComponent("payments");
        assertThat(scoped.component()).isEqualTo("payments");
        assertThat(scoped.localPrefix()).isEqualTo(rule.localPrefix());
        assertThatThrownBy(() -> scoped.inComponent("other")).isInstanceOf(IllegalArgumentException.class);
        assertThat(scoped).isEqualTo(DisclosureRule.prefix("ap/claim/").inComponent("payments"));
    }

    @Test
    void refusesUnknownKindsAndBadPrefixes() {
        assertThatThrownBy(() -> new DisclosureRule(1, null, new byte[]{1}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DisclosureRule.prefix(new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DisclosureRule.prefix(new byte[65])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DisclosureRule.prefix("x").inComponent("Bad"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void publicationSettingsSummarizeTargets() {
        var settings = new AnchorPublicationSettings(true, false, true, 2, List.of(
                new AnchorPublicationSettings.Store("a", "file", "file/a", false),
                new AnchorPublicationSettings.Store("b", "file", "file/b", false)), true, 1, 1, true, true,
                OptionalLong.empty());
        assertThat(settings.fileOnly()).isTrue();
        assertThat(settings.anyIndependent()).isFalse();
        assertThat(settings.distinctTargets()).isEqualTo(2);
        assertThat(AnchorPublicationSettings.property(AnchorPublicationSettings.MIN_RETRIEVABLE))
                .isEqualTo("yano.app-chain.anchor.publication.min-retrievable");
        assertThat(AnchorPublicationSettings.storeProperty(settings.stores().getFirst(), "independent"))
                .isEqualTo("yano.app-chain.state-publication-stores.file.targets.a.independent");
    }
}
