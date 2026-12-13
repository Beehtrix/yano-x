package org.yanoproject.x.framework.publication;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.publication.internal.CompositeKeyLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The canonical disclosure array of a published-state header, and rule evaluation (ADR-059 D8g §7, R5).
 *
 * <p>A rule is encoded as {@code [kind: uint, component: tstr / null, local-prefix: bstr]}. The array is sorted
 * ascending by the bytewise lexicographic order of each rule's full canonical encoding; two equal encodings are a
 * duplicate, and duplicates are refused. A reader refuses a rule kind it does not know.</p>
 *
 * <p>An entry is published in full if and only if its key matches a rule. A rule without a component matches the
 * chain's own (physical) key; a rule with a component matches a composite component key of that component whose
 * local key starts with the prefix.</p>
 */
public final class DisclosureRules {
    private final List<DisclosureRule> rules;

    private DisclosureRules(List<DisclosureRule> sorted) {
        this.rules = List.copyOf(sorted);
    }

    /** No rules: every entry is redacted. */
    public static DisclosureRules none() {
        return new DisclosureRules(List.of());
    }

    /** The canonical (sorted) form of {@code rules}; refuses duplicates. */
    public static DisclosureRules of(Collection<DisclosureRule> rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.size() > PublicationFormat.MAX_DISCLOSURE_RULES) {
            throw new IllegalArgumentException("more than " + PublicationFormat.MAX_DISCLOSURE_RULES
                    + " disclosure rules");
        }
        List<DisclosureRule> sorted = new ArrayList<>(rules);
        sorted.forEach(rule -> Objects.requireNonNull(rule, "rule"));
        sorted.sort((left, right) -> Arrays.compareUnsigned(encode(left), encode(right)));
        for (int i = 1; i < sorted.size(); i++) {
            if (Arrays.equals(encode(sorted.get(i - 1)), encode(sorted.get(i)))) {
                throw new IllegalArgumentException("duplicate disclosure rule " + sorted.get(i));
            }
        }
        return new DisclosureRules(sorted);
    }

    /** The rules, in canonical order. */
    public List<DisclosureRule> rules() {
        return rules;
    }

    /** True when an entry with this physical key is published in full. */
    public boolean discloses(byte[] key) {
        Objects.requireNonNull(key, "key");
        if (rules.isEmpty()) {
            return false;
        }
        Optional<CompositeKeyLayout.ComponentKey> component = CompositeKeyLayout.split(key);
        for (DisclosureRule rule : rules) {
            if (rule.component() == null) {
                if (startsWith(key, rule.localPrefix())) {
                    return true;
                }
            } else if (component.isPresent() && component.get().componentId().equals(rule.component())
                    && startsWith(component.get().localKey(), rule.localPrefix())) {
                return true;
            }
        }
        return false;
    }

    /** The canonical encoding of one rule. */
    public static byte[] encode(DisclosureRule rule) {
        return CanonicalCborWriter.encode(writer -> write(writer, rule));
    }

    void write(CanonicalCborWriter writer) {
        writer.writeArrayHeader(rules.size());
        rules.forEach(rule -> write(writer, rule));
    }

    private static void write(CanonicalCborWriter writer, DisclosureRule rule) {
        writer.writeArrayHeader(3).writeUint(rule.kind());
        if (rule.component() == null) {
            writer.writeNull();
        } else {
            writer.writeText(rule.component());
        }
        writer.writeBytes(rule.localPrefix());
    }

    /** Strict read: refuses unknown kinds, a non-canonical order and duplicates. */
    static DisclosureRules read(CanonicalCborReader reader) {
        long count = reader.readArrayHeader();
        if (count > PublicationFormat.MAX_DISCLOSURE_RULES) {
            throw new IllegalArgumentException("disclosure array exceeds our decode bounds");
        }
        List<DisclosureRule> rules = new ArrayList<>();
        byte[] previous = null;
        for (long i = 0; i < count; i++) {
            reader.expectArray(3);
            long kind = reader.readUint();
            if (kind != DisclosureRule.KIND_PREFIX) {
                throw new IllegalArgumentException("unknown disclosure rule kind " + kind);
            }
            String component = null;
            if (reader.peekNull()) {
                reader.readNull();
            } else {
                component = reader.readText(1, 63);
            }
            byte[] prefix = reader.readBytes(1, DisclosureRule.MAX_LOCAL_PREFIX_BYTES);
            DisclosureRule rule = new DisclosureRule((int) kind, component, prefix);
            byte[] encoded = encode(rule);
            if (previous != null && Arrays.compareUnsigned(previous, encoded) >= 0) {
                throw new IllegalArgumentException("disclosure rules are unsorted or duplicated");
            }
            previous = encoded;
            rules.add(rule);
        }
        return new DisclosureRules(rules);
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        return value.length >= prefix.length && Arrays.equals(value, 0, prefix.length, prefix, 0, prefix.length);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DisclosureRules that && rules.equals(that.rules);
    }

    @Override
    public int hashCode() {
        return rules.hashCode();
    }

    @Override
    public String toString() {
        return "DisclosureRules" + rules;
    }
}
