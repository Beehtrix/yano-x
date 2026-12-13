package org.yanoproject.x.composite.contracts;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-066 D8: directly owned topics per component and the afterEventsPerBlock limit, amended in place. */
class BindingOwnedTopicsContractTest {
    @Test
    void ownedTopicsAndTheAfterEventLimitRoundTrip() {
        var document = payments(List.of("asset-payments.issuer", "asset-payments.kyc", "~governance/asset-payments",
                "~l1/deposits"), BindingIrV1.Limits.DEFAULT.withAfterEventsPerBlock(7));
        var decoded = BindingIrV1.decode(document.encode());
        assertThat(decoded).isEqualTo(document);
        assertThat(decoded.components().getFirst().ownedTopics()).containsExactly("asset-payments.issuer",
                "asset-payments.kyc", "~governance/asset-payments", "~l1/deposits");
        assertThat(decoded.limits().afterEventsPerBlock()).isEqualTo(7);
        assertThat(BindingIrV1.Limits.DEFAULT.afterEventsPerBlock()).isEqualTo(32);
    }

    @Test
    void ownedTopicsAreValidatedLikeProgrammaticRoutes() {
        for (String invalid : List.of("~l1/", "~l1/Deposits", "~other/x", "~governance/", "has space", "",
                "x".repeat(129))) {
            assertThatThrownBy(() -> payments(List.of(invalid), BindingIrV1.Limits.DEFAULT)).as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> payments(List.of("b", "a"), BindingIrV1.Limits.DEFAULT))
                .hasMessageContaining("sorted and unique");
        assertThatThrownBy(() -> payments(List.of("a", "a"), BindingIrV1.Limits.DEFAULT))
                .hasMessageContaining("sorted and unique");
        List<String> many = new ArrayList<>();
        for (int index = 0; index < 65; index++) many.add(String.format("t%03d", index));
        assertThatThrownBy(() -> payments(many, BindingIrV1.Limits.DEFAULT)).hasMessageContaining("owned topics");
    }

    @Test
    void ownedTopicsAreDisjointFromEveryRouteOfTheDocument() {
        assertThatThrownBy(() -> payments(List.of("payments.command.v1"), BindingIrV1.Limits.DEFAULT))
                .hasMessageContaining("duplicate binding id or route");
        assertThatThrownBy(() -> new BindingIrV1(List.of(
                component("payments", "payments.command.v1", List.of("~l1/deposits")),
                component("registry", "registry.command.v1", List.of("~l1/deposits"))), List.of(),
                BindingIrV1.Limits.DEFAULT)).hasMessageContaining("duplicate binding id or route");
    }

    @Test
    void theAfterEventLimitIsBounded() {
        assertThatThrownBy(() -> BindingIrV1.Limits.DEFAULT.withAfterEventsPerBlock(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BindingIrV1.Limits.DEFAULT.withAfterEventsPerBlock(4097))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(BindingIrV1.Limits.DEFAULT.withAfterEventsPerBlock(4096).afterEventsPerBlock()).isEqualTo(4096);
    }

    @Test
    void bytesWrittenBeforeAdr066FailDecodeExplicitly() {
        var document = payments(List.of("~l1/deposits"), BindingIrV1.Limits.DEFAULT);
        List<Object> root = new ArrayList<>((List<?>) BindingCbor.decode(document.encode(), 65536));
        List<Object> component = new ArrayList<>((List<?>) ((List<?>) root.get(4)).getFirst());
        component.remove(7);
        List<Object> withoutTopics = new ArrayList<>(root);
        withoutTopics.set(4, List.of(component));
        assertThatThrownBy(() -> BindingIrV1.decode(BindingCbor.encode(withoutTopics)))
                .hasMessageContaining("binding IR predates ADR-066: component");
        // A pre-ADR-066 component with payload schemas has eight fields, the eighth a map.
        List<Object> withSchemas = new ArrayList<>(component);
        withSchemas.add(Map.of("ab".repeat(32), new byte[]{1}));
        List<Object> schemaRoot = new ArrayList<>(root);
        schemaRoot.set(4, List.of(withSchemas));
        assertThatThrownBy(() -> BindingIrV1.decode(BindingCbor.encode(schemaRoot)))
                .hasMessageContaining("binding IR predates ADR-066: component");
        List<Object> limits = new ArrayList<>((List<?>) root.get(7));
        limits.removeLast();
        List<Object> thirteen = new ArrayList<>(root);
        thirteen.set(7, limits);
        assertThatThrownBy(() -> BindingIrV1.decode(BindingCbor.encode(thirteen)))
                .hasMessageContaining("binding IR predates ADR-066: binding limits");
        // The published ADR-031.4 forward vector (thirteen limits, seven-field components) no longer decodes.
        String preAdr066 = HexFormat.of().formatHex(BindingCbor.encode(List.of(1L, BindingIrV1.FUNCTIONS,
                BindingExpressionV1.DIALECT, 1L, List.of(List.of("source", "test", "source.v1", Map.of(), 0L, 1L,
                        List.of())), List.of(), List.of(), List.of(8L, 32L, 4096L, 4096L, 2L, 8L, 4096L, 128L, 16L,
                        4096L, 262144L, 4194304L, 4L))));
        assertThatThrownBy(() -> BindingIrV1.decode(HexFormat.of().parseHex(preAdr066)))
                .hasMessageContaining("predates ADR-066");
    }

    private static BindingIrV1 payments(List<String> owned, BindingIrV1.Limits limits) {
        return new BindingIrV1(List.of(component("payments", "payments.command.v1", owned)), List.of(), limits, 1);
    }

    private static BindingIrV1.Component component(String id, String ingress, List<String> owned) {
        return new BindingIrV1.Component(id, "asset-payments", ingress, Map.of(), 1, 1, List.of(), Map.of(), owned);
    }
}
