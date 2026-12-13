package org.yanoproject.x.framework.api.appchain.genesis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-072 D4 helpers: namespaces, the plan claim and the set comparison that join and node start apply. */
class GenesisDerivationsTest {
    private static final List<String> NAMESPACES = List.of("machines.toy.", "observer-id");

    private static final GenesisDerivationProvider TOY = new GenesisDerivationProvider() {
        @Override public String id() { return "toy"; }
        @Override public String planNamespace() { return "gateway."; }
        @Override public List<String> derivedNamespaces() { return NAMESPACES; }
        @Override public Map<String, String> sealPlan(String chainId, long magic, Map<String, String> settings) {
            return Map.of();
        }
        @Override public GenesisDerivation derive(GenesisDerivationInput input) {
            return new GenesisDerivation(Map.of("other.key", "1"), Map.of(), List.of());
        }
    };

    @Test
    void aNamespaceIsAPrefixWhenItEndsInADotAndAnExactKeyOtherwise() {
        assertThat(GenesisDerivations.derived(NAMESPACES, "machines.toy.a")).isTrue();
        assertThat(GenesisDerivations.derived(NAMESPACES, "machines.toyx")).isFalse();
        assertThat(GenesisDerivations.derived(NAMESPACES, "observer-id")).isTrue();
        assertThat(GenesisDerivations.derived(NAMESPACES, "observer-id-2")).isFalse();
        assertThat(GenesisDerivations.withoutDerived(NAMESPACES, Map.of("machines.toy.a", "1", "observer-id", "2",
                "kept", "3"))).isEqualTo(Map.of("kept", "3"));
        assertThat(GenesisDerivations.hasPlan(Map.of("gateway.seed-tx", "1"))).isTrue();
        assertThat(GenesisDerivations.hasPlan(Map.of("machines.toy.a", "1"))).isFalse();
    }

    @Test
    void theComparisonReportsEveryChangedAddedAndMissingKey() {
        Map<String, String> derived = Map.of("machines.toy.a", "1", "machines.toy.b", "2", "observer-id", "x");
        assertThat(GenesisDerivations.differences(NAMESPACES, Map.of("machines.toy.a", "1", "machines.toy.b", "2",
                "observer-id", "x", "kept", "y"), derived)).isEmpty();
        assertThat(GenesisDerivations.differences(NAMESPACES, Map.of("machines.toy.a", "9", "machines.toy.c", "3",
                "observer-id", "x"), derived)).containsExactly(
                "machines.toy.a is 9, derived 1",
                "machines.toy.b is missing (derived: 2)",
                "machines.toy.c is set but is not derived");
    }

    @Test
    void anUnclaimedPlanAndADerivationOutsideItsNamespacesAreRefused() {
        assertThatThrownBy(() -> GenesisDerivations.requireClaimed(List.of(), "c", Map.of("gateway.seed-tx", "1")))
                .hasMessageContaining("no plugin of this distribution provides its genesis derivation");
        GenesisDerivations.requireClaimed(List.of(TOY), "c", Map.of("gateway.seed-tx", "1"));
        GenesisDerivations.requireClaimed(List.of(), "c", Map.of("kept", "1"));
        assertThatThrownBy(() -> GenesisDerivations.requireInside(TOY, TOY.derive(null)))
                .hasMessageContaining("derived other.key, which is outside its derived namespaces");
    }
}
