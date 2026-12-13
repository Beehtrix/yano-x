package org.yanoproject.x.appchain.formats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The coordinator's editable definition ({@code <app>.draft.yaml}). Member cards sign its invite code,
 * not its content, so it can change until seal.
 */
public record Draft(
        String name,
        String invite,
        String network,
        List<String> operators,
        String threshold,
        String membership,
        String sequencing,
        List<Chain> chains) {

    public static final List<String> THRESHOLDS = List.of("majority", "two-thirds", "all");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Set<String> FIELDS = Set.of(
            "name", "invite", "network", "operators", "threshold", "membership", "sequencing", "chains");
    private static final Set<String> CHAIN_FIELDS = Set.of(
            "id", "recipe", "capabilities", "answers", "bindings", "composite", "authenticatedMap",
            "anchor", "topics", "settings", "gateway");
    private static final Set<String> TOPIC_FIELDS = Set.of("create", "registrars", "registrar-threshold",
            "unregistered", "limits");

    /** One chain: one state machine by recipe, or a composite of several joined by bindings. */
    public record Chain(
            String id,
            String recipe,
            List<String> capabilities,
            Map<String, String> answers,
            String bindings,
            JsonNode composite,
            JsonNode authenticatedMap,
            Anchor anchor,
            Map<String, String> settings,
            Topics topics,
            JsonNode gateway) {

        public Chain {
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
            answers = answers == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(answers));
            settings = settings == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(settings));
            if (recipe == null || recipe.isBlank()) throw new FormatException("Chain '" + id + "' needs a recipe");
        }

        /** A chain without topic policies. */
        public Chain(String id, String recipe, List<String> capabilities, Map<String, String> answers, String bindings,
                     JsonNode composite, JsonNode authenticatedMap, Anchor anchor, Map<String, String> settings) {
            this(id, recipe, capabilities, answers, bindings, composite, authenticatedMap, anchor, settings, null);
        }

        /** A chain without a gateway plan. */
        public Chain(String id, String recipe, List<String> capabilities, Map<String, String> answers, String bindings,
                     JsonNode composite, JsonNode authenticatedMap, Anchor anchor, Map<String, String> settings,
                     Topics topics) {
            this(id, recipe, capabilities, answers, bindings, composite, authenticatedMap, anchor, settings, topics,
                    null);
        }

        public Chain withTopics(Topics value) {
            return new Chain(id, recipe, capabilities, answers, bindings, composite, authenticatedMap, anchor, settings,
                    value, gateway);
        }

        /** This chain with the gateway plan {@code value} (ADR-072 D2), or none for {@code null}. */
        public Chain withGateway(JsonNode value) {
            return new Chain(id, recipe, capabilities, answers, bindings, composite, authenticatedMap, anchor, settings,
                    topics, value);
        }

        /**
         * The gateway plan as chain settings (ADR-072 D2): every scalar of the {@code gateway:} block under
         * {@code gateway.}, a mapping's keys joined with {@code .} and a list's items numbered from 0. Empty without a
         * plan. The plan's fields and values are checked by the gateway's genesis derivation at seal.
         */
        public Map<String, String> gatewaySettings() {
            Map<String, String> values = new java.util.TreeMap<>();
            if (gateway != null) flatten("gateway", gateway, values);
            return values;
        }

        private static void flatten(String key, JsonNode node, Map<String, String> out) {
            // An empty mapping or list would leave no key behind, so the plan would read as if it were absent.
            if (node.isNull() || node.isContainerNode() && node.isEmpty()) {
                throw new FormatException("'" + key + "' has no value");
            }
            if (node.isObject()) {
                node.properties().forEach(entry -> flatten(key + "." + entry.getKey(), entry.getValue(), out));
            } else if (node.isArray()) {
                for (int i = 0; i < node.size(); i++) flatten(key + "." + i, node.get(i), out);
            } else {
                out.put(key, node.asText());
            }
        }
    }

    /**
     * Topic policies (namespaces, writer policies, session keys), fixed at genesis. {@code create} says who may
     * create a top-level namespace: {@code members} by a governance vote, {@code registrars} by the named
     * operators' (or keys') signatures, or {@code anyone} by a first-come claim. Members can always create and
     * recover namespaces by vote. {@code unregistered} says what happens to messages no namespace covers.
     */
    public record Topics(String create, List<String> registrars, int registrarThreshold, String unregistered,
                         Map<String, Long> limits) {
        public static final List<String> CREATE = List.of("members", "registrars", "anyone");
        public static final List<String> UNREGISTERED = List.of("open", "reject");
        /** Optional limits, by their core setting names under {@code topics.}. */
        public static final Set<String> LIMITS = Set.of("max-delegation-ms", "max-command-ms",
                "max-pending-per-entry", "max-entries", "max-entries-per-namespace", "activation-lag",
                "governance-window-blocks");

        public Topics {
            create = create == null ? "members" : create;
            if (!CREATE.contains(create)) {
                throw new FormatException("topics create must be members, registrars or anyone");
            }
            registrars = registrars == null ? List.of() : List.copyOf(registrars);
            if ("registrars".equals(create) == registrars.isEmpty()) {
                throw new FormatException("registrars: " + ("registrars".equals(create)
                        ? "name the operators (or 64-hex public keys) who may create namespaces"
                        : "only applies with create: registrars"));
            }
            if (registrars.size() > 16 || new HashSet<>(registrars).size() != registrars.size()) {
                throw new FormatException("registrars must list at most 16 distinct operators or keys");
            }
            if (registrarThreshold < (registrars.isEmpty() ? 0 : 1) || registrarThreshold > registrars.size()) {
                throw new FormatException("registrar-threshold must be between 1 and the number of registrars");
            }
            // Open keeps topics nobody registered working as before, heartbeats included; reject is deny-by-default.
            unregistered = unregistered == null ? "open" : unregistered;
            if (!UNREGISTERED.contains(unregistered)) {
                throw new FormatException("topics unregistered must be 'reject' or 'open'");
            }
            limits = limits == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(limits));
            limits.forEach((name, value) -> {
                if (!LIMITS.contains(name)) {
                    throw new FormatException("Unknown topics limit '" + name + "'; allowed: "
                            + String.join(", ", LIMITS.stream().sorted().toList()));
                }
                if (value == null || value < 1) throw new FormatException("topics limit " + name + " must be positive");
            });
        }

        /** Members-only creation with the core defaults. */
        public static Topics members() {
            return new Topics("members", List.of(), 0, "open", Map.of());
        }

        public String summary() {
            String who = switch (create) {
                case "members" -> "namespaces created by member vote";
                case "registrars" -> "namespaces created by " + (registrarThreshold > 1
                        ? registrarThreshold + " of " : "") + String.join(", ", registrars) + " or by member vote";
                default -> "namespaces claimed first-come by anyone";
            };
            return who + "; unregistered topics " + ("reject".equals(unregistered) ? "refused" : "open");
        }
    }

    /** Anchor policy only; who leads is a local role and is never sealed. */
    public record Anchor(String mode, int everyBlocks) {
    }

    /**
     * The reusable part of a draft for {@code new --from}: its chains, plus optional defaults. A template has
     * no invite or operators of its own; any draft can also serve as one.
     */
    public record Template(String network, String threshold, String membership, String sequencing,
                           List<Chain> chains) {
        public Template {
            if (network != null) Names.network(network);
            if (chains == null || chains.isEmpty()) throw new FormatException("The template defines no chains");
            chains = List.copyOf(chains);
        }
    }

    public Draft {
        Names.name(name, "Application name");
        Names.invite(invite);
        Names.network(network);
        if (operators == null || operators.isEmpty()) {
            throw new FormatException("The draft lists no operators; add them under 'operators:'");
        }
        if (operators.size() > Names.MAX_MEMBERS) {
            throw new FormatException("At most " + Names.MAX_MEMBERS + " operators are supported");
        }
        Set<String> seen = new HashSet<>();
        for (String operator : operators) {
            if (!seen.add(Names.name(operator, "Operator name"))) {
                throw new FormatException("Operator '" + operator + "' is listed twice");
            }
        }
        operators = List.copyOf(operators);
        threshold = threshold == null ? "majority" : threshold;
        thresholdFor(threshold, operators.size());
        membership = membership == null ? "governed" : membership;
        if (!List.of("governed", "static").contains(membership)) {
            throw new FormatException("membership must be 'governed' or 'static'");
        }
        sequencing = sequencing == null ? "fixed" : sequencing;
        if (!List.of("fixed", "rotating").contains(sequencing)) {
            throw new FormatException("sequencing must be 'fixed' (the lead proposes) or 'rotating'");
        }
        if (chains == null || chains.isEmpty()) throw new FormatException("The draft defines no chains");
        if (chains.size() > Names.MAX_CHAINS) {
            throw new FormatException("At most " + Names.MAX_CHAINS + " chains are supported");
        }
        Set<String> ids = new HashSet<>();
        for (Chain chain : chains) {
            if (!ids.add(Names.chainId(chain.id()))) {
                throw new FormatException("Chain '" + chain.id() + "' is defined twice");
            }
            if (chain.topics() == null) continue;
            if (!"governed".equals(membership)) {
                throw new FormatException("Chain '" + chain.id() + "' protects topics, which needs membership: "
                        + "governed (members vote on namespaces and recovery)");
            }
            for (String registrar : chain.topics().registrars()) {
                if (!registrar.matches("[0-9a-f]{64}") && !operators.contains(registrar)) {
                    throw new FormatException("Chain '" + chain.id() + "' registrar '" + registrar
                            + "' is neither an operator (" + String.join(", ", operators)
                            + ") nor a 64-hex public key");
                }
            }
        }
        chains = List.copyOf(chains);
    }

    public String lead() {
        return operators.getFirst();
    }

    /** Signatures needed per block for {@code members} members. */
    public static int thresholdFor(String policy, int members) {
        return switch (policy) {
            case "majority" -> members / 2 + 1;
            case "two-thirds" -> (2 * members + 2) / 3;
            case "all" -> members;
            default -> {
                int value;
                try {
                    value = Integer.parseInt(policy);
                } catch (NumberFormatException invalid) {
                    throw new FormatException("threshold must be majority, two-thirds, all, or a number");
                }
                if (value <= members / 2 || value > members) {
                    throw new FormatException("threshold " + value + " is not safe for " + members
                            + " members; it must be more than half and at most all of them");
                }
                yield value;
            }
        };
    }

    public static Draft parse(String yaml) {
        ObjectNode object = root(yaml, "draft");
        return new Draft(
                text(object, "name"),
                text(object, "invite"),
                text(object, "network"),
                strings(object.path("operators")),
                optional(object, "threshold"),
                optional(object, "membership"),
                optional(object, "sequencing"),
                chains(object));
    }

    /** Reads a template; the name, invite and operators of a full draft are ignored. */
    public static Template template(String yaml) {
        ObjectNode object = root(yaml, "template");
        return new Template(optional(object, "network"), optional(object, "threshold"),
                optional(object, "membership"), optional(object, "sequencing"), chains(object));
    }

    private static ObjectNode root(String yaml, String what) {
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (IOException error) {
            throw new FormatException("The " + what + " is not valid YAML: "
                    + error.getMessage().lines().findFirst().orElse(""), error);
        }
        if (!(root instanceof ObjectNode object)) throw new FormatException("The " + what + " must be a YAML mapping");
        unknown(object, FIELDS, what);
        return object;
    }

    private static String optional(ObjectNode object, String field) {
        return object.hasNonNull(field) ? object.get(field).asText() : null;
    }

    private static List<Chain> chains(ObjectNode object) {
        List<Chain> chains = new ArrayList<>();
        JsonNode chainNodes = object.path("chains");
        if (!chainNodes.isArray()) throw new FormatException("'chains' must be a list");
        for (JsonNode node : chainNodes) {
            if (!(node instanceof ObjectNode chain)) throw new FormatException("Each chain must be a mapping");
            unknown(chain, CHAIN_FIELDS, "chain");
            Anchor anchor = null;
            if (chain.hasNonNull("anchor")) {
                JsonNode policy = chain.get("anchor");
                String mode = policy.path("mode").asText("script");
                if (!List.of("script", "metadata").contains(mode)) {
                    throw new FormatException("anchor mode must be 'script' or 'metadata'");
                }
                int every = policy.path("every-blocks").asInt(10);
                if (every < 1) throw new FormatException("anchor every-blocks must be at least 1");
                anchor = new Anchor(mode, every);
            }
            if (chain.has("topics") && chain.get("topics").isNull()) {
                throw new FormatException("Chain '" + chain.path("id").asText() + "' has an empty topics: block; "
                        + "write {create: members} or remove it");
            }
            Topics topics = chain.hasNonNull("topics") ? topics(chain.get("topics")) : null;
            chains.add(new Chain(
                    text(chain, "id"),
                    text(chain, "recipe"),
                    strings(chain.path("capabilities")),
                    map(chain.path("answers")),
                    chain.hasNonNull("bindings") ? chain.get("bindings").asText() : null,
                    chain.hasNonNull("composite") ? chain.get("composite") : null,
                    chain.hasNonNull("authenticatedMap") ? chain.get("authenticatedMap") : null,
                    anchor,
                    map(chain.path("settings")),
                    topics,
                    gateway(chain)));
        }
        return chains;
    }

    private static JsonNode gateway(ObjectNode chain) {
        if (!chain.has("gateway")) return null;
        JsonNode gateway = chain.get("gateway");
        if (!gateway.isObject() || gateway.isEmpty()) {
            throw new FormatException("Chain '" + chain.path("id").asText() + "' has a gateway: block that is not a"
                    + " mapping of the plan's fields; see the gateway deployment guide");
        }
        return gateway;
    }

    private static Topics topics(JsonNode node) {
        if (!(node instanceof ObjectNode object)) {
            throw new FormatException("'topics' must be a mapping, for example {create: members}");
        }
        unknown(object, TOPIC_FIELDS, "topics");
        Map<String, Long> limits = new LinkedHashMap<>();
        JsonNode limitNodes = object.path("limits");
        if (!limitNodes.isMissingNode() && !limitNodes.isNull()) {
            if (!limitNodes.isObject()) throw new FormatException("topics limits must be a mapping");
            limitNodes.properties().forEach(entry -> {
                if (!entry.getValue().canConvertToLong() || !entry.getValue().isIntegralNumber()) {
                    throw new FormatException("topics limit " + entry.getKey() + " must be a whole number");
                }
                limits.put(entry.getKey(), entry.getValue().asLong());
            });
        }
        List<String> registrars = strings(object.path("registrars"));
        JsonNode threshold = object.path("registrar-threshold");
        if (!threshold.isMissingNode() && (!threshold.isIntegralNumber() || !threshold.canConvertToInt())) {
            throw new FormatException("registrar-threshold must be a whole number between 1 and 16");
        }
        return new Topics(object.hasNonNull("create") ? object.get("create").asText() : null, registrars,
                threshold.isMissingNode() ? (registrars.isEmpty() ? 0 : 1) : threshold.asInt(),
                object.hasNonNull("unregistered") ? object.get("unregistered").asText() : null, limits);
    }

    /** A commented YAML file for people; {@link #parse} reads it back to an equal draft. */
    public String toYaml() {
        StringBuilder out = new StringBuilder();
        out.append("# App-chain draft. Edit freely until `yano.sh appchain seal`.\n");
        out.append("# Operators send member cards made with: yano.sh appchain request ")
                .append(name).append(".draft.yaml\n");
        out.append("name: ").append(name).append('\n');
        out.append("invite: ").append(quote(invite)).append("          # written by `new`; do not edit\n");
        out.append("network: ").append(network).append("                # devnet | preview | preprod | mainnet\n");
        out.append("operators: [").append(String.join(", ", operators)).append("]    # the first is the lead\n");
        out.append("threshold: ").append(threshold)
                .append("            # signatures per block: majority | two-thirds | all | a number\n");
        out.append("membership: ").append(membership).append('\n');
        out.append("sequencing: ").append(sequencing)
                .append("              # fixed: the lead proposes every block | rotating: members take turns\n");
        out.append("chains:\n");
        for (Chain chain : chains) {
            out.append("  - id: ").append(Character.isLetter(chain.id().charAt(0)) ? chain.id() : quote(chain.id()))
                    .append('\n');
            out.append("    recipe: ").append(chain.recipe()).append('\n');
            if (!chain.capabilities().isEmpty()) {
                out.append("    capabilities: [").append(String.join(", ", chain.capabilities())).append("]\n");
            }
            if (!chain.answers().isEmpty()) {
                out.append("    answers:\n");
                chain.answers().forEach((key, value) -> out.append("      ").append(key).append(": ")
                        .append(quote(value)).append('\n'));
            }
            if (chain.bindings() != null) out.append("    bindings: ").append(quote(chain.bindings())).append('\n');
            if (chain.composite() != null || chain.authenticatedMap() != null) {
                ObjectNode extra = YAML.createObjectNode();
                if (chain.composite() != null) extra.set("composite", chain.composite());
                if (chain.authenticatedMap() != null) extra.set("authenticatedMap", chain.authenticatedMap());
                out.append(indent(yaml(extra), "    "));
            }
            if (chain.anchor() != null) {
                out.append("    anchor: {mode: ").append(chain.anchor().mode()).append(", every-blocks: ")
                        .append(chain.anchor().everyBlocks()).append("}\n");
            }
            if (chain.topics() != null) {
                Topics topics = chain.topics();
                out.append("    topics:            # namespaces and writer policies (fixed at seal)\n");
                out.append("      create: ").append(topics.create())
                        .append("      # who creates namespaces: members (vote) | registrars | anyone\n");
                if (!topics.registrars().isEmpty()) {
                    out.append("      registrars: [").append(String.join(", ", topics.registrars().stream()
                            .map(Draft::plain).toList())).append("]\n");
                    if (topics.registrarThreshold() > 1) {
                        out.append("      registrar-threshold: ").append(topics.registrarThreshold()).append('\n');
                    }
                }
                out.append("      unregistered: ").append(topics.unregistered())
                        .append("  # messages on topics no namespace covers: open | reject\n");
                if (!topics.limits().isEmpty()) {
                    out.append("      limits:\n");
                    topics.limits().forEach((key, value) -> out.append("        ").append(key).append(": ")
                            .append(value).append('\n'));
                }
            }
            if (chain.gateway() != null) {
                ObjectNode extra = YAML.createObjectNode();
                extra.set("gateway", chain.gateway());
                out.append("    # The gateway plan; seed-tx is written by `gateway prepare` (ADR-072 D2)\n");
                out.append(indent(yaml(extra), "    "));
            }
            if (!chain.settings().isEmpty()) {
                out.append("    settings:\n");
                chain.settings().forEach((key, value) -> out.append("      ").append(key).append(": ")
                        .append(quote(value)).append('\n'));
            }
        }
        return out.toString();
    }

    private static String yaml(JsonNode node) {
        try {
            return YAML.writeValueAsString(node).replaceFirst("^---\\s*\\n", "");
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String indent(String text, String prefix) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) out.append(prefix).append(line).append('\n');
        return out.toString();
    }

    /** A list item: unquoted when it is a plain name or key, so the draft stays readable. */
    private static String plain(String value) {
        return value.matches("[a-z][a-z0-9-]*") ? value : quote(value); // Studio refuses a bare leading digit
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void unknown(ObjectNode node, Set<String> allowed, String what) {
        node.fieldNames().forEachRemaining(field -> {
            if (!allowed.contains(field)) {
                throw new FormatException("Unknown " + what + " field '" + field + "'; allowed: "
                        + String.join(", ", allowed.stream().sorted().toList()));
            }
        });
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isValueNode()) {
            throw new FormatException("Missing '" + field + "'");
        }
        return value.asText();
    }

    private static List<String> strings(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node.isMissingNode() || node.isNull()) return values;
        if (!node.isArray()) throw new FormatException("Expected a list, found " + node.getNodeType());
        node.forEach(item -> values.add(item.asText()));
        return values;
    }

    private static Map<String, String> map(JsonNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        if (node.isMissingNode() || node.isNull()) return values;
        if (!node.isObject()) throw new FormatException("Expected a mapping, found " + node.getNodeType());
        node.properties().forEach(entry -> values.put(entry.getKey(), entry.getValue().asText()));
        return values;
    }
}
