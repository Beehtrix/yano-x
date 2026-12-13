package org.yanoproject.x.exitapp;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.publication.DisclosureRules;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ADR-059 D8g §7 (r28): the disclosure rules of published {@code asset-payments} state, standalone and for a
 * composite's payments component, evaluated by the exporter's own matcher ({@link DisclosureRules}). Exit paths read
 * only keys these rules disclose in full; a redacted entry is published as its path and value hash only.
 */
final class Disclosure {
    /** The composite component ids the tests' worlds use; their rules are scoped to each. */
    static final List<String> COMPONENTS = List.of("payments");

    static final DisclosureRules RULES = rules();

    private Disclosure() {
    }

    private static DisclosureRules rules() {
        List<DisclosureRule> rules = new ArrayList<>();
        for (String prefix : AssetPaymentsContract.PUBLIC_STATE_PREFIXES) {
            DisclosureRule local = DisclosureRule.prefix(prefix);
            rules.add(local);
            for (String component : COMPONENTS) rules.add(local.inComponent(component));
        }
        return DisclosureRules.of(rules);
    }

    /** Fails when {@code key} is redacted in published data. */
    static void requireDisclosed(byte[] key) {
        if (!RULES.discloses(key)) {
            throw new AssertionError("an exit path read a key that published data redacts: "
                    + new String(key, StandardCharsets.ISO_8859_1) + " (" + Codec.hex(key) + ")");
        }
    }
}
