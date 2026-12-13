package org.yanoproject.x.composite;

import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/**
 * The genesis-pinned outcome retention and disclosure set of a composite (ADR-059 additions 13 and 15). Both are
 * computed over one profile's components only: the composite uses the genesis-selected profile, and governance
 * refuses an activation whose target profile would declare different values. Dormant catalog entries never
 * contribute.
 */
final class CompositeOutcomePins {

    private CompositeOutcomePins() {
    }

    /** The largest retention the profile's components declare, each read in its own namespace; empty for none. */
    static OptionalLong retention(List<ComponentDescriptor> components,
                                  Function<ComponentDescriptor, AppStateMachine> products,
                                  AppStateReader committed) {
        OptionalLong largest = OptionalLong.empty();
        for (ComponentDescriptor descriptor : components) {
            OptionalLong declared = Objects.requireNonNull(products.apply(descriptor).outcomeRetentionMs(
                    NamespacedStateViews.reader(descriptor.componentId(), committed)), "component outcomeRetentionMs");
            if (declared.isPresent() && (largest.isEmpty() || declared.getAsLong() > largest.getAsLong())) {
                largest = declared;
            }
        }
        return largest;
    }

    /** Every component's disclosure rules, scoped to its id; a component may name only its own keys. */
    static Set<DisclosureRule> disclosure(List<ComponentDescriptor> components,
                                          Function<ComponentDescriptor, AppStateMachine> products) {
        Set<DisclosureRule> rules = new LinkedHashSet<>();
        for (ComponentDescriptor descriptor : components) {
            for (DisclosureRule rule : Objects.requireNonNull(products.apply(descriptor).publicStatePrefixes(),
                    "component publicStatePrefixes")) {
                if (rule.component() != null) {
                    throw new IllegalStateException("component " + descriptor.componentId()
                            + " names a disclosure rule for component " + rule.component());
                }
                rules.add(rule.inComponent(descriptor.componentId()));
            }
        }
        return rules;
    }
}
