package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.formats.Names;
import org.yanoproject.x.devtools.AppChainSealResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code new}: the coordinator's wizard; writes {@code <app>.draft.yaml} with a fresh invite code. */
final class NewCommand {
    static final String USAGE = "yano.sh appchain new [<app>] [--from <template.yaml>]"
            + " [--network devnet|devkit|preview|preprod|mainnet]"
            + " [--operators alice,bob,carol] [--chain <id>=<recipe>|<id>=bindings:<file>]..."
            + " [--answer <chain>.<name>=<value>]... [--setting <chain>.<key>=<value>]... [--without <chain>]..."
            + " [--topics <chain>=members|anyone|registrars:<a>+<b>]..."
            + " [--gateway <chain>.vaults=<asset>:<ticker>:<decimals>[,...]] [--gateway <chain>.<field>=<value>]..."
            + " [--threshold majority|two-thirds|all|<n>]"
            + " [--membership governed|static] [--sequencing fixed|rotating] [--output <dir>]"
            + " [--force] [--yes]";
    private static final String COMPOSITE = "declarative-composite";

    private final Terminal terminal;
    private final Distribution distribution;

    NewCommand(Terminal terminal, Distribution distribution) {
        this.terminal = terminal;
        this.distribution = distribution;
    }

    int run(String[] arguments) throws IOException {
        Args args = new Args(arguments, Set.of("from", "network", "operators", "chain", "answer", "setting", "without",
                "topics", "gateway", "threshold", "membership", "sequencing", "output"),
                Set.of("force", "yes"));
        args.maxPositionals(1, USAGE);
        Path output = args.path("output", Path.of("."));
        Path templateFile = args.value("from") == null ? null : Path.of(args.value("from"));
        Draft.Template template = templateFile == null ? null : Draft.template(NodeDir.read(templateFile));
        String name = Names.name(args.positional(0) != null ? args.positional(0)
                : terminal.ask("Application name", "my-app", "<app>"), "Application name");
        // Refuse before anything is written, so a repeated command cannot overwrite copied bindings files.
        Path file = output.resolve(name + ".draft.yaml");
        if (Files.exists(file) && !args.flag("force")) {
            throw CliException.failure(file + " already exists; edit it, or pass --force to start over "
                    + "(a new invite code makes existing member cards invalid)");
        }
        String network = args.value("network") != null ? Names.network(args.value("network"))
                : template != null && template.network() != null ? template.network()
                : terminal.choose("Which Cardano network does this application use?", Names.NETWORKS,
                List.of("local test network, created by the lead's node (good for trying things)",
                        "Yaci DevKit running on this machine (a gateway's test network)", "public test network", "public test network", "Cardano mainnet"),
                "devnet", "--network");
        String operatorList = args.value("operators") != null ? args.value("operators")
                : terminal.ask("Who runs a node? Operator names, comma-separated, you first (e.g. alice,bob,carol)",
                null, "--operators");
        List<String> operators = Arrays.stream(operatorList.split(",")).map(String::strip)
                .filter(value -> !value.isEmpty()).toList();

        String membership = args.value("membership", template == null || template.membership() == null
                ? "governed" : template.membership());
        List<Draft.Chain> chains = new ArrayList<>();
        Map<String, String> recipes = AppChainSealResolver.recipes();
        if (template != null) {
            for (Draft.Chain chain : template.chains()) {
                if (!args.values("without").contains(chain.id())) chains.add(fromTemplate(chain, templateFile, output));
            }
        }
        for (String without : args.values("without")) {
            if (template == null || template.chains().stream().noneMatch(chain -> chain.id().equals(without))) {
                throw CliException.usage("--without " + without + ": the template has no such chain");
            }
        }
        if (!args.values("chain").isEmpty()) {
            for (String spec : args.values("chain")) chains.add(chainFromFlag(spec, output));
        } else if (template == null) {
            do {
                Draft.Chain chain = askChain(chains.isEmpty() ? name : null, recipes, output);
                if ("governed".equals(membership) && args.values("topics").isEmpty()) {
                    chain = chain.withTopics(askTopics(chain.id(), operators));
                }
                chains.add(chain);
            } while (terminal.confirm("Add another chain to this application?", false));
        }

        chains = withSettings(withAnswers(chains, args.values("answer")), args.values("setting"));
        chains = withTopics(chains, args.values("topics"));
        chains = withGateway(chains, args.values("gateway"));

        String threshold = args.value("threshold", template == null || template.threshold() == null
                ? "majority" : template.threshold());
        String sequencing = args.value("sequencing", template == null || template.sequencing() == null
                ? "fixed" : template.sequencing());
        Draft draft = new Draft(name, Names.newInvite(), network, operators, threshold, membership, sequencing,
                chains);
        NodeDir.write(file, draft.toYaml());

        int signatures = Draft.thresholdFor(draft.threshold(), operators.size());
        terminal.ok("Wrote " + file);
        terminal.say("  invite code " + draft.invite() + "   operators " + String.join(", ", operators)
                + "   lead " + draft.lead());
        terminal.say("  " + operators.size() + " operators, " + signatures + " signatures per block. While a chain"
                + " grows by one member it briefly needs one more signature.");
        terminal.say("  The lead's key cannot be replaced later: " + draft.lead()
                + " should back up their node directory.");
        terminal.next("send " + file.getFileName() + " to every operator (you too); each runs",
                "  yano.sh appchain request " + file.getFileName(),
                "and sends back <name>.member. Put the cards next to the draft, then run",
                "  yano.sh appchain seal " + file.getFileName());
        return 0;
    }

    /** Applies {@code --topics chain=members|anyone|registrars:alice+bob}. */
    private static List<Draft.Chain> withTopics(List<Draft.Chain> chains, List<String> flags) {
        Map<String, Draft.Topics> topics = new HashMap<>();
        for (String flag : flags) {
            int equals = flag.indexOf('=');
            if (equals <= 0) {
                throw CliException.usage("--topics must look like games=members or games=registrars:alice");
            }
            String id = flag.substring(0, equals);
            if (topics.containsKey(id)) throw CliException.usage("--topics names chain '" + id + "' twice");
            String value = flag.substring(equals + 1);
            if (chains.stream().noneMatch(chain -> chain.id().equals(id))) {
                throw CliException.usage("--topics names chain '" + id + "', which the application does not have");
            }
            List<String> registrars = value.startsWith("registrars:")
                    ? Arrays.stream(value.substring("registrars:".length()).split("\\+")).map(String::strip)
                    .filter(item -> !item.isEmpty()).toList() : List.of();
            String create = value.startsWith("registrars:") ? "registrars" : value;
            topics.put(id, new Draft.Topics(create, registrars, registrars.isEmpty() ? 0 : 1, "open", Map.of()));
        }
        return chains.stream().map(chain -> topics.containsKey(chain.id()) ? chain.withTopics(topics.get(chain.id()))
                : chain).toList();
    }

    /** The wizard's one topics question; most chains answer no. */
    private Draft.Topics askTopics(String id, List<String> operators) {
        if (!terminal.confirm("Protect topics on '" + id + "' with namespaces, so each topic has owners and a "
                + "writer policy?", false)) {
            return null;
        }
        String create = terminal.choose("Who may create a top-level namespace on '" + id + "'?",
                Draft.Topics.CREATE, List.of("the members, by a vote that reaches the block threshold",
                        "named operators sign it alone (members can still vote)",
                        "anyone, first come (members can still recover a namespace)"),
                "members", "--topics " + id + "=<who>");
        List<String> registrars = List.of();
        if ("registrars".equals(create)) {
            registrars = Arrays.stream(terminal.ask("Registrars (operator names, comma-separated)",
                    operators.getFirst(), "--topics " + id + "=registrars:<a>+<b>").split(","))
                    .map(String::strip).filter(item -> !item.isEmpty()).toList();
        }
        String unregistered = terminal.choose("Messages on topics that no namespace covers:",
                Draft.Topics.UNREGISTERED,
                List.of("accept them as today; protect only what you register",
                        "refuse them; the chain then makes blocks only from registered topics"), "open",
                "unregistered: in the draft");
        return new Draft.Topics(create, registrars, registrars.isEmpty() ? 0 : 1, unregistered, Map.of());
    }

    /**
     * ADR-072 D2, D5 step 1: {@code --gateway chain.vaults=lovelace:ADA:6,<policy>.<name>:TOK:0} writes the chain's
     * {@code gateway:} plan; {@code --gateway chain.<field>=<value>} sets another plan field. {@code seed-tx} is left
     * to {@code gateway prepare}; the gateway's derivation checks the fields at seal.
     */
    static List<Draft.Chain> withGateway(List<Draft.Chain> chains, List<String> flags) {
        List<Draft.Chain> result = new ArrayList<>(chains);
        for (String flag : flags) {
            int dot = flag.indexOf('.');
            int equals = flag.indexOf('=');
            if (dot <= 0 || equals < dot + 2) {
                throw CliException.usage("--gateway must look like pay.vaults=lovelace:ADA:6");
            }
            String chainId = flag.substring(0, dot);
            String field = flag.substring(dot + 1, equals);
            String value = flag.substring(equals + 1);
            int index = -1;
            for (int i = 0; i < result.size(); i++) if (result.get(i).id().equals(chainId)) index = i;
            if (index < 0) throw CliException.usage("--gateway " + flag + ": the draft has no chain " + chainId);
            if ("seed-tx".equals(field)) {
                throw CliException.usage("--gateway: seed-tx is written by  yano.sh appchain gateway prepare");
            }
            Draft.Chain chain = result.get(index);
            com.fasterxml.jackson.databind.node.ObjectNode plan = chain.gateway() == null
                    ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    : (com.fasterxml.jackson.databind.node.ObjectNode) chain.gateway().deepCopy();
            if ("vaults".equals(field)) {
                com.fasterxml.jackson.databind.node.ArrayNode vaults = plan.putArray("vaults");
                for (String vault : value.split(",")) {
                    String[] parts = vault.strip().split(":");
                    if (parts.length != 3) {
                        throw CliException.usage("--gateway " + chainId + ".vaults: each vault is"
                                + " <asset>:<ticker>:<decimals>, e.g. lovelace:ADA:6");
                    }
                    com.fasterxml.jackson.databind.node.ObjectNode entry = vaults.addObject();
                    entry.put("asset", parts[0]);
                    entry.put("ticker", parts[1]);
                    entry.put("decimals", Integer.parseInt(parts[2]));
                }
            } else {
                plan.put(field, value);
            }
            result.set(index, chain.withGateway(plan));
        }
        return result;
    }

    /** Adds {@code --setting chain.key=value} values to the chains' settings; seal checks them like any other. */
    private static List<Draft.Chain> withSettings(List<Draft.Chain> chains, List<String> flags) {
        List<Draft.Chain> result = new ArrayList<>(chains);
        for (String flag : flags) {
            int dot = flag.indexOf('.');
            int equals = flag.indexOf('=');
            if (dot <= 0 || equals < dot + 2) {
                throw CliException.usage("--setting must look like orders.block.interval-ms=2000");
            }
            String chainId = flag.substring(0, dot);
            int index = -1;
            for (int i = 0; i < result.size(); i++) if (result.get(i).id().equals(chainId)) index = i;
            if (index < 0) throw CliException.usage("--setting " + flag + ": the draft has no chain " + chainId);
            Draft.Chain chain = result.get(index);
            Map<String, String> settings = new java.util.LinkedHashMap<>(chain.settings());
            settings.put(flag.substring(dot + 1, equals), flag.substring(equals + 1));
            result.set(index, new Draft.Chain(chain.id(), chain.recipe(), chain.capabilities(), chain.answers(),
                    chain.bindings(), chain.composite(), chain.authenticatedMap(), chain.anchor(), settings,
                    chain.topics()));
        }
        return result;
    }

    /** Adds {@code --answer chain.name=value} values, then asks for any answer a recipe still needs. */
    private List<Draft.Chain> withAnswers(List<Draft.Chain> chains, List<String> flags) throws IOException {
        List<Draft.Chain> result = new ArrayList<>();
        for (Draft.Chain chain : chains) {
            Map<String, String> answers = new java.util.LinkedHashMap<>(chain.answers());
            for (String flag : flags) {
                int dot = flag.indexOf('.');
                int equals = flag.indexOf('=');
                if (dot <= 0 || equals < dot) {
                    throw CliException.usage("--answer must look like orders.eutxoGenesisLovelace=100000000");
                }
                if (flag.substring(0, dot).equals(chain.id())) {
                    answers.put(flag.substring(dot + 1, equals), flag.substring(equals + 1));
                }
            }
            for (String needed : AppChainSealResolver.recipeAnswers(chain.recipe())) {
                if (!answers.containsKey(needed)) {
                    answers.put(needed, terminal.ask("Chain '" + chain.id() + "' (" + chain.recipe() + ") needs "
                            + needed, null, "--answer " + chain.id() + "." + needed + "=<value>"));
                }
            }
            result.add(new Draft.Chain(chain.id(), chain.recipe(), chain.capabilities(), answers, chain.bindings(),
                    chain.composite(), chain.authenticatedMap(), chain.anchor(), chain.settings(), chain.topics()));
        }
        return result;
    }

    private Draft.Chain chainFromFlag(String spec, Path output) throws IOException {
        int equals = spec.indexOf('=');
        if (equals <= 0) throw CliException.usage("--chain must look like orders=audit-log or flow=bindings:flow.yaml");
        String id = Names.chainId(spec.substring(0, equals));
        String value = spec.substring(equals + 1);
        if (value.startsWith("bindings:")) {
            return composite(id, Path.of(value.substring("bindings:".length())), output);
        }
        if (COMPOSITE.equals(value)) {
            throw CliException.usage("Chain '" + id + "' composes state machines; pass --chain " + id
                    + "=bindings:<file>");
        }
        requireRecipe(id, value);
        return new Draft.Chain(id, value, List.of(), Map.of(), null, null, null, null, Map.of());
    }

    private static void requireRecipe(String chainId, String recipe) throws IOException {
        Map<String, String> recipes = AppChainSealResolver.recipes();
        if (!recipes.containsKey(recipe)) {
            throw CliException.usage("Unknown recipe '" + recipe + "' for chain '" + chainId + "'. Recipes: "
                    + String.join(", ", recipes.keySet().stream().filter(id -> !COMPOSITE.equals(id)).toList()));
        }
    }

    /** A template chain; its bindings file is copied beside the new draft like a --chain one. */
    private Draft.Chain fromTemplate(Draft.Chain chain, Path templateFile, Path output) throws IOException {
        requireRecipe(chain.id(), chain.recipe());
        if (chain.bindings() == null) return chain;
        Path source = templateFile.toAbsolutePath().normalize().getParent().resolve(chain.bindings()).normalize();
        Draft.Chain copied = composite(chain.id(), source, output);
        return new Draft.Chain(chain.id(), chain.recipe(), chain.capabilities(), chain.answers(), copied.bindings(),
                chain.composite(), chain.authenticatedMap(), chain.anchor(), chain.settings(), chain.topics());
    }

    private Draft.Chain askChain(String suggested, Map<String, String> recipes, Path output) throws IOException {
        String id = Names.chainId(terminal.ask("Chain id", suggested == null ? null : suggested, "--chain"));
        String kind = terminal.choose("Does chain '" + id + "' run one state machine, or several working together?",
                List.of("one", "several"),
                List.of("pick a ready-made recipe", "compose state machines with bindings (a starter is copied)"),
                "one", "--chain");
        if ("one".equals(kind)) {
            List<String> ids = recipes.keySet().stream().filter(recipe -> !COMPOSITE.equals(recipe)).toList();
            String recipe = terminal.choose("Recipe for '" + id + "'", ids,
                    ids.stream().map(recipes::get).toList(), "audit-log", "--chain");
            return new Draft.Chain(id, recipe, List.of(), Map.of(), null, null, null, null, Map.of());
        }
        List<Path> starters = starters();
        if (starters.isEmpty()) {
            throw CliException.failure("No binding starters in " + distribution.bindingStarters()
                    + "; pass --chain " + id + "=bindings:<file>");
        }
        String starter = terminal.choose("Starter bindings for '" + id + "'",
                starters.stream().map(path -> path.getFileName().toString()).toList(), null,
                starters.getFirst().getFileName().toString(), "--chain");
        return composite(id, distribution.bindingStarters().resolve(starter), output);
    }

    /** Copies the bindings next to the draft so the coordinator can edit them before seal. */
    private Draft.Chain composite(String id, Path source, Path output) throws IOException {
        if (!Files.isRegularFile(source)) throw CliException.failure("No bindings file " + source);
        Path copy = output.resolve(id + ".bindings.yaml");
        if (!copy.toAbsolutePath().normalize().equals(source.toAbsolutePath().normalize())) {
            Files.createDirectories(output);
            Files.copy(source, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return new Draft.Chain(id, COMPOSITE, List.of(), Map.of(), "./" + copy.getFileName(), null, null, null,
                Map.of());
    }

    private List<Path> starters() throws IOException {
        Path directory = distribution.bindingStarters();
        if (!Files.isDirectory(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.toString().endsWith(".yaml")).sorted().toList();
        }
    }

}
