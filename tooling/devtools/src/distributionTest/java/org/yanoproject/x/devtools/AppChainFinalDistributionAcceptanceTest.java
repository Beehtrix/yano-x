package org.yanoproject.x.devtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.composite.CompositeProfile;
import org.yanoproject.x.composite.CompositeProfileCodec;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;
import org.yanoproject.x.dpp.profile.DppGenesis;
import org.yanoproject.x.feed.profile.FeedGenesis;
import org.yanoproject.x.framework.config.AppChainPropertyRegistry;
import org.yanoproject.x.stdlib.contracts.ApprovalsContract;
import org.yanoproject.x.stdlib.contracts.BalancesContract;
import org.yanoproject.x.stdlib.contracts.DocTrailContract;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/** Black-box matrix gate that executes the CLI from the final Yano release archive. */
class AppChainFinalDistributionAcceptanceTest {
    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_ARCHIVE_ENTRIES = 50_000;
    private static final String[] MEMBER_KEYS = {
            "8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c",
            "8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394",
            "ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1"
    };

    @TempDir
    Path temporary;

    @Test
    void finalZipBindingsCompileValidateAndDryRunWithoutTestRuntimeDependencies() throws Exception {
        Path release = extractRelease(Path.of(System.getProperty("yano.test.final-yano-dist-zip")),
                temporary.resolve("binding-release"));
        Path launcher = release.resolve("yano.sh");
        assertThat(release.resolve("tools/yano-appchain/bin/yano-appchain").toFile().setExecutable(true)).isTrue();
        // Use the shipped manual itself as fixture input so its copy/paste examples are also exercised.
        String manual = Files.readString(release.resolve("docs/appchain/DECLARATIVE_BINDINGS_CLI.md"));
        Path document = temporary.resolve("bindings.yaml");
        Path context = temporary.resolve("context.json");
        Path fixture = temporary.resolve("fixture.json");
        Files.writeString(document, fencedBlock(manual, "yaml", 0));
        Files.writeString(context, fencedBlock(manual, "json", 0));
        Files.writeString(fixture, fencedBlock(manual, "json", 1));
        List<String> common = List.of(document.toString(), "--plugins-directory", release.resolve("plugins").toString(),
                "--context", context.toString());
        ObjectMapper json = new ObjectMapper();
        JsonNode rehearsal = null;
        for (String command : List.of("compile", "validate", "dry-run")) {
            List<String> args = new ArrayList<>(List.of("appchain", "bindings", command));
            args.addAll(common);
            if (command.equals("dry-run")) args.addAll(List.of("--fixture", fixture.toString()));
            Result result = run(launcher, args);
            assertThat(result.exit()).as("%s stdout=%s stderr=%s", command, result.output(), result.error()).isZero();
            if (command.equals("compile")) assertThat(result.output().strip()).matches("[0-9a-f]+");
            else if (command.equals("validate")) {
                assertThat(new ObjectMapper().readTree(result.output()).path("valid").booleanValue()).isTrue();
            } else {
                rehearsal = json.readTree(result.output());
                Files.writeString(temporary.resolve("full-rehearsal.json"), result.output());
                String receipt = rehearsal.path("receipts")
                        .get(0).path("receiptHex").textValue();
                var decoded = org.yanoproject.x.composite.contracts.BindingReceiptV1.decode(
                        java.util.HexFormat.of().parseHex(receipt));
                assertThat(decoded.accepted()).isTrue();
                assertThat(decoded.steps()).hasSize(2);
            }
        }
        assertThat(rehearsal).isNotNull();
        Map<String, String> postState = new LinkedHashMap<>();
        for (JsonNode entry : rehearsal.path("postState")) {
            assertThat(postState.put(entry.path("keyHex").textValue(), entry.path("valueHex").textValue())).isNull();
        }
        String sourceId = rehearsal.path("receipts").get(0).path("messageIdHex").textValue();
        // ADR-071 D2: the receipt is an outcome record, not state; outcome-route names its outcome lookup.
        JsonNode discovered = json.readTree(successfulBindings(launcher, List.of("outcome-route", sourceId)).output());
        assertThat(discovered.path("outcomeSource").textValue()).isEqualTo("composite.event-bindings");
        assertThat(discovered.path("lookupKeyHex").textValue()).isEqualTo(sourceId);
        assertThat(discovered.path("outcomeProofPath").textValue())
                .isEqualTo("app-chain/outcomes/composite.event-bindings/" + sourceId + "/proof");
        assertThat(postState).doesNotContainValue(rehearsal.path("receipts").get(0).path("receiptHex").textValue());

        // The public marker coordinate identifies the exact authoritative profile leaf; no guessed CBOR offsets
        // or scanning for values that happen to look like profiles is involved.
        String canonical = postState.get(HexFormat.of().formatHex(CompositeCommitmentV1.profileMarkerKey()));
        assertThat(canonical).isNotBlank();
        CompositeProfile expected = CompositeProfileCodec.decode(HexFormat.of().parseHex(canonical));
        Path profiles = temporary.resolve("retained-profiles.json");
        json.writeValue(profiles.toFile(), List.of(canonical));
        List<String> preflight = List.of("profile-check", "--profiles", profiles.toString(), "--context",
                context.toString(), "--plugins-directory", release.resolve("plugins").toString());
        JsonNode reproduced = json.readTree(successfulBindings(launcher, preflight).output());
        assertThat(reproduced.path("reproducesProfiles").booleanValue()).isTrue();
        assertThat(reproduced.at("/profiles/0/expectedDigest").textValue())
                .isEqualTo(HexFormat.of().formatHex(expected.digest()));
        var incompatible = new CompositeProfile(2, expected.profileId(), "1.0.0", expected.components(),
                expected.workflows(), expected.queryAliases(), expected.aggregateQueryLimits(), expected.bindingIr());
        json.writeValue(profiles.toFile(), List.of(HexFormat.of().formatHex(incompatible.canonicalBytes())));
        var mismatchArgs = new ArrayList<>(List.of("appchain", "bindings"));
        mismatchArgs.addAll(preflight);
        Result mismatch = run(launcher, mismatchArgs);
        assertThat(mismatch.exit()).as(mismatch.error()).isEqualTo(AppChainDevtoolsCli.EXIT_INVALID_CONFIG);
        JsonNode rejected = json.readTree(mismatch.output());
        assertThat(rejected.path("reproducesProfiles").booleanValue()).isFalse();
        assertThat(rejected.at("/profiles/0/expectedDigest").textValue())
                .isEqualTo(HexFormat.of().formatHex(incompatible.digest()));

        var compactArgs = new ArrayList<>(List.of("dry-run"));
        compactArgs.addAll(common);
        compactArgs.addAll(List.of("--fixture", fixture.toString(), "--continuation-only"));
        Result compact = successfulBindings(launcher, compactArgs);
        JsonNode continuation = json.readTree(compact.output());
        assertThat(continuation.has("receipts")).isFalse();
        assertThat(continuation.path("postState")).isEqualTo(rehearsal.path("postState"));
        Path prior = temporary.resolve("continuation.json");
        Files.writeString(prior, compact.output());
        ObjectNode next = (ObjectNode) json.readTree(fixture.toFile());
        next.put("height", next.path("height").longValue() + 1);
        next.put("timestamp", next.path("timestamp").longValue() + 1);
        // A message id finalizes once (ADR-071 D5): the continued block carries a fresh message. Dry-run refuses
        // a repeated id only within one fixture; it does not compare ids across continued fixtures.
        String freshId = "5a".repeat(32);
        assertThat(next.path("messages")).hasSize(1);
        ((ObjectNode) next.path("messages").get(0)).put("messageIdHex", freshId);
        json.writeValue(fixture.toFile(), next);
        var continuedArgs = new ArrayList<>(List.of("dry-run"));
        continuedArgs.addAll(common);
        continuedArgs.addAll(List.of("--fixture", fixture.toString(), "--prior-result", prior.toString()));
        JsonNode continued = json.readTree(successfulBindings(launcher, continuedArgs).output());
        assertThat(continued.path("receipts")).hasSize(1);
        assertThat(continued.at("/receipts/0/messageIdHex").textValue()).isEqualTo(freshId);
        var continuedReceipt = org.yanoproject.x.composite.contracts.BindingReceiptV1.decode(
                HexFormat.of().parseHex(continued.at("/receipts/0/receiptHex").textValue()));
        assertThat(continuedReceipt.accepted()).isTrue();
        assertThat(continuedReceipt.height()).isEqualTo(next.path("height").longValue());
        assertThat(continued.path("postState").isEmpty()).isFalse();
        assertThat(continued.path("assurance").textValue()).contains("not authenticated", "no post-state root");

        // Governed DPP and feed recipes from the test fixtures; validation runs with the packaged launcher
        // classpath, so the released catalog must accept real governed schemas and policies.
        for (String recipe : List.of("dpp", "feed")) {
            String chain = "packaged-customer-" + recipe;
            var descriptor = recipe.equals("dpp") ? DppGenesis.demo(chain) : FeedGenesis.demo(chain);
            var generated = BindingRecipe.generate(recipe, new BindingRecipe.Descriptor(1, chain,
                    descriptor.organizations(), descriptor.actors(), descriptor.authority(), List.of(), List.of()),
                    List.of(MEMBER_KEYS), 2);
            assertThat(generated.context().chainId()).isEqualTo(chain);
            Path recipeDocument = temporary.resolve(recipe + "-bindings.yaml");
            Path recipeContext = temporary.resolve(recipe + "-context.json");
            json.writeValue(recipeDocument.toFile(), generated.document());
            json.writeValue(recipeContext.toFile(), generated.context());
            JsonNode valid = json.readTree(successfulBindings(launcher, List.of("validate", recipeDocument.toString(),
                    "--context", recipeContext.toString(), "--plugins-directory",
                    release.resolve("plugins").toString()))
                    .output());
            assertThat(valid.path("valid").booleanValue()).isTrue();
        }
    }

    /** Executes only the extracted packaged launcher and retains complete failures for dependency diagnostics. */
    private Result successfulBindings(Path launcher, List<String> arguments) throws Exception {
        var command = new ArrayList<>(List.of("appchain", "bindings"));
        command.addAll(arguments);
        Result result = run(launcher, command);
        assertThat(result.exit()).as("%s stdout=%s stderr=%s", arguments.getFirst(), result.output(), result.error())
                .isZero();
        return result;
    }

    /**
     * ADR-031.2 C1 and M3: the reference authoring catalog shipped in the archive's Studio is exactly what the
     * archive's own launcher exports for the tutorial context over the three first-party composable bundles,
     * identity included, so reports from that tool and those bundles match it. The documented {@code catalog} and
     * {@code --report} paths are exercised through {@code yano.sh}.
     */
    @Test
    void shippedStudioCatalogIsWhatTheArchiveLauncherExports() throws Exception {
        Path release = extractRelease(Path.of(System.getProperty("yano.test.final-yano-dist-zip")),
                temporary.resolve("studio-catalog-release"));
        Path launcher = release.resolve("yano.sh");
        assertThat(release.resolve("tools/yano-appchain/bin/yano-appchain").toFile().setExecutable(true)).isTrue();
        Path plugins = bindingPlugins(release, "studio-catalog-plugins");
        Path context = release.resolve("studio/binding-authoring-context.json");
        Result catalog = run(launcher, List.of("appchain", "bindings", "catalog", "--plugins-directory",
                plugins.toString(), "--context", context.toString(), "--all"));
        assertThat(catalog.exit()).as(catalog.error()).isZero();
        ObjectMapper json = new ObjectMapper();
        JsonNode exported = json.readTree(catalog.output());
        JsonNode shipped = json.readTree(release.resolve("studio/binding-authoring-catalog.json").toFile());
        assertThat(exported).as("regenerate with ./gradlew :tooling:devtools:regenerateStudioFixtures")
                .isEqualTo(shipped);

        Path report = temporary.resolve("studio-validate-report.json");
        Result validate = run(launcher, List.of("appchain", "bindings", "validate",
                release.resolve("studio/assets/bindings/registry-to-audit.yaml").toString(), "--plugins-directory",
                plugins.toString(), "--context", context.toString(), "--report", report.toString()));
        assertThat(validate.exit()).as(validate.error()).isZero();
        JsonNode written = json.readTree(report.toFile());
        assertThat(written.path("schema").textValue()).isEqualTo("yano-x-binding-report-v1");
        assertThat(written.path("operationOutcome").textValue()).isEqualTo("completed");
        assertThat(written.path("catalog")).isEqualTo(shipped.path("catalog"));
        assertThat(written.path("producer")).isEqualTo(shipped.path("producer"));
    }

    /**
     * ADR-031.3: the shipped admission-rule starters run through the final archive's launcher and bundles. Validation
     * lists each component's rules in evaluation order, a block-time refusal is a receipt that names its rule, and a
     * static rule refuses an over-limit transfer before it reaches a block, as a node's ingress does.
     */
    @Test
    void packagedAdmissionRecipesListTheirRulesAndRefuseThroughTheArchiveLauncher() throws Exception {
        Path release = extractRelease(Path.of(System.getProperty("yano.test.final-yano-dist-zip")),
                temporary.resolve("admission-release"));
        Path launcher = release.resolve("yano.sh");
        assertThat(release.resolve("tools/yano-appchain/bin/yano-appchain").toFile().setExecutable(true)).isTrue();
        Path plugins = bindingPlugins(release, "admission-plugins");
        Path context = release.resolve("studio/binding-authoring-context.json");
        Path bindings = release.resolve("studio/assets/bindings");
        Path procurement = bindings.resolve("procurement-admission.yaml");
        ObjectMapper json = new ObjectMapper();
        Result validate = run(launcher, List.of("appchain", "bindings", "validate", procurement.toString(),
                "--plugins-directory", plugins.toString(), "--context", context.toString()));
        assertThat(validate.exit()).as(validate.error()).isZero();
        JsonNode admission = json.readTree(validate.output()).path("admission");
        assertThat(admission.findValuesAsText("component")).containsExactly("orders", "approvals", "audit");
        assertThat(admission.findValuesAsText("rule"))
                .containsExactly("registered-supplier", "minimum-quorum", "only-via-binding");

        Result refused = run(launcher, List.of("appchain", "bindings", "dry-run", procurement.toString(),
                "--plugins-directory", plugins.toString(), "--context", context.toString(), "--fixture",
                bindings.resolve("fixtures/procurement-admission/fixture-1.json").toString()));
        assertThat(refused.exit()).as(refused.error()).isZero();
        JsonNode receipt = json.readTree(refused.output()).path("receipts").get(0);
        assertThat(receipt.at("/refusal/rule").textValue()).isEqualTo("registered-supplier");
        assertThat(receipt.at("/refusal/denyCode").textValue()).isEqualTo("NOT_A_REGISTERED_SUPPLIER");

        // A standalone height-1 fixture: the shipped fixture-3.json continues the recipe's first two blocks.
        Path overLimit = temporary.resolve("over-limit.json");
        json.writeValue(overLimit.toFile(), new BindingDryRun.Fixture(1, 1_000, "00".repeat(32), 0, List.of(),
                List.of(new BindingDryRun.Message("73".repeat(32), "22".repeat(32), 1, Long.MAX_VALUE,
                        "points.command.v1", HexFormat.of().formatHex(BalancesContract.transfer("33".repeat(32),
                        BigInteger.valueOf(20_000))), "00"))));
        Result limited = run(launcher, List.of("appchain", "bindings", "dry-run",
                bindings.resolve("balances-transfer-limit.yaml").toString(), "--plugins-directory",
                plugins.toString(), "--context", context.toString(), "--fixture", overLimit.toString()));
        assertThat(limited.exit()).isEqualTo(2);
        assertThat(limited.error()).contains("ADMISSION_RULE_DENIED/transfer-limit/TRANSFER_LIMIT_EXCEEDED");

        // §6.3 with its shipped governed context: a proposal, an allowed approval, then an approval from an
        // organization the rule does not allow, which the verified-fact rule refuses.
        Path examples = release.resolve("examples/bindings");
        Path roleGated = examples.resolve("dpp-role-gated.yaml");
        Path roleContext = examples.resolve("fixtures/dpp-role-gated/context.json");
        Path prior = null;
        JsonNode last = null;
        for (int block = 1; block <= 3; block++) {
            List<String> args = new ArrayList<>(List.of("appchain", "bindings", "dry-run", roleGated.toString(),
                    "--plugins-directory", plugins.toString(), "--context", roleContext.toString(), "--fixture",
                    examples.resolve("fixtures/dpp-role-gated/fixture-" + block + ".json").toString()));
            if (prior != null) args.addAll(List.of("--prior-result", prior.toString()));
            Result step = run(launcher, args);
            assertThat(step.exit()).as(step.error()).isZero();
            prior = temporary.resolve("role-gated-" + block + ".json");
            Files.writeString(prior, step.output());
            last = json.readTree(step.output());
        }
        assertThat(last.at("/receipts/0/refusal/rule").textValue()).isEqualTo("allowed-organization");
        assertThat(last.at("/receipts/0/refusal/denyCode").textValue()).isEqualTo("ORGANIZATION_NOT_ALLOWED");
    }

    /** The composite, role-workflow and stdlib bundles of an extracted release, in their own directory. */
    private Path bindingPlugins(Path release, String name) throws IOException {
        Path plugins = Files.createDirectory(temporary.resolve(name));
        for (String bundle : List.of("yano-x-composite-bundle-", "yano-x-role-workflow-bundle-",
                "yano-x-stdlib-bundle-")) {
            try (var files = Files.list(release.resolve("plugins"))) {
                Path jar = files.filter(file -> file.getFileName().toString().startsWith(bundle)).findFirst()
                        .orElseThrow(() -> new AssertionError("missing packaged bundle " + bundle));
                Files.copy(jar, plugins.resolve(jar.getFileName()));
            }
        }
        return plugins;
    }

    /** Rehearses the shipped worked example with fresh commands and processes an explicit idle block. */
    @Test
    void packagedProposalAndTwoVotesCarryStateAndRejectSkippedEmptyHeights() throws Exception {
        Path release = extractRelease(Path.of(System.getProperty("yano.test.final-yano-dist-zip")),
                temporary.resolve("continuation-release"));
        Path launcher = release.resolve("yano.sh");
        assertThat(release.resolve("tools/yano-appchain/bin/yano-appchain").toFile().setExecutable(true)).isTrue();
        String manual = Files.readString(release.resolve("docs/appchain/DECLARATIVE_BINDINGS_CLI.md"));
        var json = new ObjectMapper();
        Path document = temporary.resolve("approval.yml");
        Files.writeString(document, fencedBlock(manual, "yaml", 1));
        Path context = temporary.resolve("approval-context.json");
        ObjectNode input = (ObjectNode) json.readTree(fencedBlock(manual, "json", 0));
        ((ObjectNode) input.path("membership")).put("threshold", 2)
                .putArray("members").add("22".repeat(32)).add("33".repeat(32));
        json.writeValue(context.toFile(), input);
        ObjectNode fixture = (ObjectNode) json.readTree(fencedBlock(manual, "json", 2));
        assertThat(fixture.at("/messages/0/bodyHex").textValue())
                .isEqualTo(HexFormat.of().formatHex(ApprovalsContract.propose("a", new byte[]{1}, 2, 0)));
        Path fixturePath = temporary.resolve("block.json");
        Path prior = temporary.resolve("prior.json");
        String itemKey = HexFormat.of().formatHex(CompositeCommitmentV1.componentKey(
                "reviews", ApprovalsContract.itemKey("a")));
        String auditKey = HexFormat.of().formatHex(CompositeCommitmentV1.componentKey(
                "audit", DocTrailContract.entityKey("a")));
        var retainedReceipts = new ArrayList<String>();
        Map<String, String> finalState = null;
        for (int height = 1; height <= 4; height++) {
            fixture.put("height", height).put("timestamp", height * 100);
            if (height == 4) fixture.putArray("messages");
            else if (height > 1) {
                ((ObjectNode) fixture.path("messages").get(0))
                        .put("messageIdHex", (height == 2 ? "44" : "55").repeat(32))
                        .put("senderHex", (height == 2 ? "22" : "33").repeat(32))
                        .put("senderSeq", height == 2 ? 2 : 1)
                        .put("bodyHex", HexFormat.of().formatHex(ApprovalsContract.approve("a")));
            }
            json.writeValue(fixturePath.toFile(), fixture);
            var arguments = new ArrayList<>(List.of("dry-run", document.toString(), "--context", context.toString(),
                    "--plugins-directory", release.resolve("plugins").toString(), "--fixture", fixturePath.toString()));
            if (height > 1) arguments.addAll(List.of("--prior-result", prior.toString()));
            if (height == 4) {
                fixture.put("height", 5);
                json.writeValue(fixturePath.toFile(), fixture);
                var skipped = new ArrayList<>(List.of("appchain", "bindings"));
                skipped.addAll(arguments);
                Result rejection = run(launcher, skipped);
                assertThat(rejection.exit()).isEqualTo(AppChainDevtoolsCli.EXIT_INVALID_CONFIG);
                assertThat(rejection.error()).contains("consecutive");
                fixture.put("height", 4);
                json.writeValue(fixturePath.toFile(), fixture);
            }
            Result execution = successfulBindings(launcher, arguments);
            JsonNode result = json.readTree(execution.output());
            Map<String, String> state = new LinkedHashMap<>();
            result.path("postState").forEach(entry -> state.put(entry.path("keyHex").textValue(),
                    entry.path("valueHex").textValue()));
            var item = ApprovalsContract.decodeItem(HexFormat.of().parseHex(state.get(itemKey)));
            assertThat(item.status()).isEqualTo(height < 3 ? 0 : 1);
            assertThat(item.approvers()).hasSize(Math.min(height - 1, 2));
            if (height < 3) assertThat(state).doesNotContainKey(auditKey);
            else assertThat(DocTrailContract.decodeHead(HexFormat.of().parseHex(state.get(auditKey))).count())
                    .isEqualTo(1);
            if (height == 4) {
                assertThat(result.path("receipts").size()).isZero();
                assertThat(result.path("effects").size()).isZero();
                assertThat(state).containsAllEntriesOf(finalState);
            } else {
                JsonNode receipt = result.path("receipts").get(0);
                var decoded = BindingReceiptV1.decode(HexFormat.of().parseHex(receipt.path("receiptHex").textValue()));
                assertThat(decoded.accepted()).isTrue();
                assertThat(decoded.steps()).hasSize(height == 3 ? 2 : 1);
                retainedReceipts.add(receipt.path("receiptHex").textValue());
            }
            // Receipts are outcome records of their own block, never carried in the post-state (ADR-071 D2).
            assertThat(state.values()).doesNotContainAnyElementsOf(retainedReceipts);
            finalState = state;
            Files.writeString(prior, execution.output());
        }
    }

    /** Extract a documented fenced example without depending on any production runtime fixture helpers. */
    private static String fencedBlock(String markdown, String language, int index) {
        var blocks = Pattern.compile("```" + language + "\\R(.*?)\\R```",
                Pattern.DOTALL).matcher(markdown);
        for (int found = 0; blocks.find(); found++) if (found == index) return blocks.group(1);
        throw new AssertionError("missing documented " + language + " fixture " + index);
    }

    /**
     * ADR-056: every selectable recipe goes through the setup ceremony with the archive's own launcher: a draft,
     * three member cards from three node directories, a seal, and a founding join that writes node configuration.
     */
    @Test
    void finalDistributionSealsAndJoinsEverySelectableRecipe() throws Exception {
        Path archive = Path.of(System.getProperty("yano.test.final-yano-dist-zip"))
                .toAbsolutePath().normalize();
        Path release = extractRelease(archive, temporary.resolve("release"));
        Path launcher = release.resolve("yano.sh");
        assertThat(launcher.toFile().setExecutable(true)).isTrue();
        assertThat(release.resolve("tools/yano-appchain/bin/yano-appchain")
                .toFile().setExecutable(true)).isTrue();
        assertThat(release.resolve("studio/index.html")).isRegularFile();
        assertThat(release.resolve("studio/bindings.html")).isRegularFile();
        assertThat(release.resolve("skills/configure-yano-appchain/SKILL.md")).isRegularFile();
        assertThat(release.resolve("config/schema/appchain-metadata-trust.schema.json")).isRegularFile();
        assertThat(release.resolve("config/schema/appchain-component-catalog.schema.json")).isRegularFile();
        assertThat(release.resolve("config/schema/appchain-release-acceptance-index.json")).isRegularFile();

        AppChainProjectCatalog catalog = new AppChainProjectCatalog(AppChainPropertyRegistry.framework());
        Path bindings = temporary.resolve("acceptance-bindings.yaml");
        Files.writeString(bindings, fencedBlock(Files.readString(
                release.resolve("docs/appchain/DECLARATIVE_BINDINGS_CLI.md")), "yaml", 0));
        Map<String, List<String>> answers = Map.of(
                "custom-plugin", List.of("stateMachine=com.example.acceptance"),
                "eutxo-ledger", List.of("eutxoGenesisAddress=addr_test1vr8nlm7example",
                        "eutxoGenesisLovelace=100000000"),
                "eutxo-cardano-bridge", List.of("bridgeVaultAddress=addr_test1wzvault",
                        "bridgeVaultScriptHash=" + "1".repeat(56), "bridgeMaxDepositLovelace=100000000",
                        "bridgeWithdrawalAddress=addr_test1vwithdrawals", "bridgeEpoch=1",
                        "bridgeMaxWithdrawalLovelace=50000000", "bridgeMaxPendingWithdrawals=100"));
        int sealed = 0;
        for (AppChainProjectModel.Recipe recipe : catalog.recipes()) {
            if (!recipe.effectiveSelectable() || !recipe.runtimeTypes().contains("jvm")) continue;
            // Like an operator, install the reviewed custom bundle only for the chain that runs it.
            boolean custom = "custom-plugin".equals(recipe.id());
            Path customBundle = release.resolve("plugins/com.example.acceptance.jar");
            if (custom) {
                PluginBundleFixture.write(release.resolve("plugins"), "com.example.acceptance",
                        null, "app-state-machine", "com.example.acceptance");
            }
            String app = "accept-" + recipe.id();
            Path coordinator = Files.createDirectories(temporary.resolve("ceremony").resolve(recipe.id()));
            List<String> create = new ArrayList<>(List.of("appchain", "new", app, "--network", "preprod",
                    "--operators", "alice,bob,carol", "--output", coordinator.toString(), "--yes", "--chain",
                    "declarative-composite".equals(recipe.id()) ? "main=bindings:" + bindings : "main=" + recipe.id()));
            for (String answer : answers.getOrDefault(recipe.id(), List.of())) {
                create.addAll(List.of("--answer", "main." + answer));
            }
            Result created = run(launcher, create);
            assertThat(created.exit()).as("%s: %s", recipe.id(), created.error()).isZero();
            Path draft = coordinator.resolve(app + ".draft.yaml");
            int port = 0;
            for (String operator : List.of("alice", "bob", "carol")) {
                Result requested = run(launcher, List.of("appchain", "request", draft.toString(), "--name", operator,
                        "--host", operator + ".example", "--node-port", Integer.toString(13337 + port),
                        "--http-port", Integer.toString(8080 + port++), "--output", coordinator.toString(),
                        "--node-dir", coordinator.resolve(operator).toString(), "--yes"));
                assertThat(requested.exit()).as("%s: %s", recipe.id(), requested.error()).isZero();
            }
            Result sealedResult = run(launcher, List.of("appchain", "seal", draft.toString()));
            assertThat(sealedResult.exit()).as("%s: %s", recipe.id(), sealedResult.error()).isZero();
            assertThat(sealedResult.output()).contains("chain fingerprint", "alice", "bob", "carol");
            Result inspected = run(launcher, List.of("appchain", "inspect",
                    coordinator.resolve(app + ".chain").toString(), "--json"));
            assertThat(inspected.exit()).as(inspected.error()).isZero();
            String fingerprint = new ObjectMapper().readTree(inspected.output()).path("displayFingerprint").asText();
            Result joined = run(launcher, List.of("appchain", "join", coordinator.resolve(app + ".chain").toString(),
                    "--expect-fingerprint", fingerprint, "--node-dir", coordinator.resolve("bob").toString()));
            assertThat(joined.exit()).as("%s: %s", recipe.id(), joined.error()).isZero();
            String consensus = Files.readString(coordinator.resolve("bob/config/consensus.yaml"));
            assertThat(consensus).contains("chain-id: \"main\"", "genesis-id:");
            assertThat(Files.readString(coordinator.resolve("bob/config/node.yaml")))
                    .contains("alice.example:13337", "carol.example:13339")
                    .doesNotContain(Files.readString(coordinator.resolve("bob/secrets/member.key")).strip());
            if (custom) Files.deleteIfExists(customBundle);
            sealed++;
        }
        assertThat(sealed).isEqualTo(catalog.recipes().stream()
                .filter(recipe -> recipe.effectiveSelectable() && recipe.runtimeTypes().contains("jvm")).count());
        assertThat(catalog.releaseAcceptanceIndex().recipes()).hasSameSizeAs(catalog.recipes());
    }

    private Path extractRelease(Path archive, Path output) throws IOException {
        Files.createDirectories(output);
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            if (zip.size() > MAX_ARCHIVE_ENTRIES) fail("Yano distribution has too many entries");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                Path target = output.resolve(entry.getName()).normalize();
                if (!target.startsWith(output)) fail("Unsafe distribution entry");
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (var input = zip.getInputStream(entry)) {
                        Files.copy(input, target);
                    }
                }
            }
        }
        try (var children = Files.list(output)) {
            List<Path> roots = children.filter(Files::isDirectory).toList();
            assertThat(roots).hasSize(1);
            return roots.getFirst();
        }
    }

    private Result run(Path launcher, List<String> arguments) throws Exception {
        return run(launcher, arguments, Map.of());
    }

    private Result run(
            Path launcher,
            List<String> arguments,
            Map<String, String> environment) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("bash");
        command.add(launcher.toString());
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command).directory(temporary.toFile());
        builder.environment().putAll(environment);
        // Genesis recipes can exceed an OS pipe buffer; waiting before draining pipes would deadlock.
        Path stdout = Files.createTempFile(temporary, "packaged-cli-", ".out");
        Path stderr = Files.createTempFile(temporary, "packaged-cli-", ".err");
        builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        Process process = builder.start();
        if (!process.waitFor(PROCESS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            fail("final-distribution CLI exceeded " + PROCESS_TIMEOUT);
        }
        return new Result(process.exitValue(),
                Files.readString(stdout, StandardCharsets.UTF_8), Files.readString(stderr, StandardCharsets.UTF_8));
    }

    private record Result(int exit, String output, String error) {
    }
}
