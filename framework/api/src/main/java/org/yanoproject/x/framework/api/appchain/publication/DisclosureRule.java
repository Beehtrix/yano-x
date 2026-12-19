package org.yanoproject.x.framework.api.appchain.publication;

import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One disclosure rule of published state (ADR-059 D8g §7, §7 framework addition 13): an entry whose key matches a
 * rule is published in full, {@code [0, key, value]}; every other entry is redacted to {@code [1, path, valueHash]}.
 * A state machine names its rules through
 * {@link AppStateMachine#publicStatePrefixes()}; they are fixed by code and
 * genesis.
 *
 * <p>Every rule starts with a {@code kind}. Version 1 defines one kind, {@link #KIND_PREFIX}: the entry's key, in
 * the namespace of {@code component} (or the chain's own keyspace when {@code component} is {@code null}), starts
 * with {@code localPrefix}. A reader refuses a kind it does not know, so a new kind arrives only with the code that
 * evaluates it. The canonical encoding and order of rules live in {@code framework/publication}.</p>
 *
 * @param kind        the rule kind; v1 knows only {@link #KIND_PREFIX}
 * @param component   the composite component whose keys the rule matches, or {@code null} for the chain's own keys
 * @param localPrefix the key prefix, 1..{@value #MAX_LOCAL_PREFIX_BYTES} bytes
 */
public record DisclosureRule(int kind, String component, byte[] localPrefix) {

    /** The prefix rule, {@code [0, component / null, local-prefix]}. */
    public static final int KIND_PREFIX = 0;

    /** Largest prefix, in bytes. */
    public static final int MAX_LOCAL_PREFIX_BYTES = 64;

    private static final Pattern COMPONENT_ID = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    public DisclosureRule {
        if (kind != KIND_PREFIX) {
            throw new IllegalArgumentException("unknown disclosure rule kind " + kind);
        }
        if (component != null && !COMPONENT_ID.matcher(component).matches()) {
            throw new IllegalArgumentException("disclosure rule component must match [a-z][a-z0-9-]{0,62}");
        }
        Objects.requireNonNull(localPrefix, "localPrefix");
        if (localPrefix.length < 1 || localPrefix.length > MAX_LOCAL_PREFIX_BYTES) {
            throw new IllegalArgumentException("disclosure prefix must be 1.." + MAX_LOCAL_PREFIX_BYTES + " bytes");
        }
        localPrefix = localPrefix.clone();
    }

    /** A prefix rule over the chain's own keys (or, inside a composite, the component's own keys). */
    public static DisclosureRule prefix(byte[] localPrefix) {
        return new DisclosureRule(KIND_PREFIX, null, localPrefix);
    }

    /** A prefix rule over UTF-8 key text, such as {@code "ap/claim/"}. */
    public static DisclosureRule prefix(String localPrefix) {
        return prefix(Objects.requireNonNull(localPrefix, "localPrefix").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The same rule scoped to a composite component. A composite names each component's rules with its id; a rule
     * that already names a component cannot be scoped again.
     */
    public DisclosureRule inComponent(String componentId) {
        if (component != null) {
            throw new IllegalArgumentException("disclosure rule already names component " + component);
        }
        return new DisclosureRule(kind, Objects.requireNonNull(componentId, "componentId"), localPrefix);
    }

    @Override
    public byte[] localPrefix() {
        return localPrefix.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DisclosureRule that && kind == that.kind
                && Objects.equals(component, that.component) && Arrays.equals(localPrefix, that.localPrefix);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, component, Arrays.hashCode(localPrefix));
    }

    @Override
    public String toString() {
        return "DisclosureRule[kind=" + kind + ", component=" + component
                + ", localPrefix=" + HexFormat.of().formatHex(localPrefix) + "]";
    }
}
