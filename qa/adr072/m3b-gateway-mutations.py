#!/usr/bin/env python3
"""ADR-072 M3b: each rule of the gateway's role, manifest and launch steps must be caught by a test when it is removed.

Rules: coin selection and the anchor's usable wallet outputs never include the pinned seed, and a wallet holding only
the seed is asked for funds (I74); the anchor bootstrap runs the registered check just before it builds, the forced-inbox
guard registers it, a stale L1 view or an unknown scan waits and an unrecorded request refuses for good (T9); a
transaction included with failed scripts is not applied, and its step is built again (phase 2); a lost journal recovers
the transaction that spent each role's seed, with its inputs from L1, and deploy recognizes the anchor bootstrap only as
the spend of seed output 0 (lost-journal recovery, --anchor-bootstrap); verify names a phase-2 failure; a gateway chain
seals effects.enabled and every member enables its executor (D5); the executor publishes its manifest inputs (no
owner flag or key file) and roles, the effect runtime serves the first product's document and skips a failing one, a
domain route reads a bounded document (D8); payments offers deposits into a gateway vault only once this node's
reference outpoints are verified, and info names the manifest digest (I73, D8); the manifest is canonical, so its
digest is the exit app's pin (D8); gateway role keeps the owner on its own fee wallet, the manifest reads the stored
reference outpoints and the sealed data-availability mode, and status flags different manifests and a second owner
(D5 steps 10-12).

Not here: the CLI's immediate stop at an unrecorded request (AnchorCommand) is covered by GatewayCommandTest with a
600 s deadline, so its mutation would run for ten minutes; the subsystem's registration line and SealCommand's
effects.enabled are framework and ceremony wiring, covered by the DevKit run.

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every
mutation is killed. Run from the repository root:

    python3 -I qa/adr072/m3b-gateway-mutations.py -PyanoVersion=... [other Gradle flags] > m3b-gateway-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m3b-gateway-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "adr071"))
from mutation_runner import run  # noqa: E402

CARDANO = "framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/"
ANCHOR_SERVICE = CARDANO + "ScriptAnchorService.java"
SUPPLIER = CARDANO + "NodeUtxoSupplier.java"
ASSET = "capabilities/asset-gateway-cardano/src/main/java/org/yanoproject/x/assets/cardano/gateway/"
GUARD = ASSET + "ForcedInboxGuard.java"
FACTORY = ASSET + "AssetSettlementExecutorFactory.java"
PROVIDER = ASSET + "AssetGatewayGenesisDerivationProvider.java"
MANIFEST = "capabilities/asset-gateway-contracts/src/main/java/org/yanoproject/x/assets/contracts/ExitManifestV1.java"
GATEWAY = "tooling/appchain-gateway/src/main/java/org/yanoproject/x/appchain/gateway/"
L1 = GATEWAY + "BlockfrostL1.java"
GATEWAY_L1 = GATEWAY + "GatewayL1.java"
RUNNER = GATEWAY + "StepRunner.java"
DEPLOYMENT = GATEWAY + "Deployment.java"
VERIFY = GATEWAY + "Verification.java"
CLI = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/"
GATEWAY_NODE = CLI + "GatewayNode.java"
STATUS = CLI + "StatusCommand.java"
SEAL = CLI + "SealCommand.java"
FACADE = CARDANO + "EffectExecutorKindBinding.java"
EFFECTS = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/EffectRuntime.java"
CONTEXT = "framework/api/src/main/java/org/yanoproject/x/framework/api/plugin/domain/DomainApiContext.java"
DOMAIN_API = ("ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/"
              "AssetPaymentsDomainApi.java")

ANCHOR_IT = ":framework:cardano:integrationTest --tests *ScriptAnchorProfileTest"
TASKS = ":capabilities:asset-gateway-cardano:test --tests *AssetSettlementTasksTest"
STEPS = ":tooling:appchain-gateway:test --tests *StepRunnerTest"
VERIFY_TEST = ":tooling:appchain-gateway:test --tests *VerificationTest"
GATEWAY_CLI = ":tooling:appchain-cli:test --tests *GatewayCommandTest"
SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
DEVKIT_TEST = ":tooling:appchain-cli:test --tests *DevKitTest"
ROLE_TEST = ":tooling:appchain-cli:test --tests *GatewayRoleTest"
SEAL_TEST = ":tooling:appchain-cli:test --tests *SealCommandTest"
FX = ":framework:core:test --tests *FxEffectsM2Test"
FACADE_TEST = ":framework:cardano:test --tests *EffectExecutorKindBindingTest"
MODEL = ":framework:api:test --tests *DomainApiModelTest"
DOMAIN_TEST = ":ledgers:asset-payments:ledger:test --tests *AssetPaymentsDomainApiTest"
EXIT_APP = ":examples:exit-app-builder:test --tests *GatewayManifestTest"

MUTATIONS = [
    # I74: the pinned seed is the bootstrap's identity input only.
    ("I74", "the anchor's usable wallet outputs include the pinned seed", ANCHOR_SERVICE,
     "                .filter(this::notPinnedSeed)\n", "", ANCHOR_IT),
    ("I74", "the anchor's coin selection pages through the pinned seed", ANCHOR_SERVICE,
     "new NodeUtxoSupplier(utxoStateSupplier, this::notPinnedSeed)",
     "new NodeUtxoSupplier(utxoStateSupplier, utxo -> true)", ANCHOR_IT),
    ("I74", "the node UTxO supplier ignores its selectable predicate", SUPPLIER,
     "                .filter(selectable)\n", "", ANCHOR_IT),
    ("I74", "a wallet holding only the pinned seed is not asked for funds", ANCHOR_SERVICE,
     "        if (seed != null && usableWalletUtxos().isEmpty()) {",
     "        if (false && seed != null && usableWalletUtxos().isEmpty()) {", ANCHOR_IT),

    # T9: a fresh forced-inbox scan inside the bootstrap.
    ("T9", "the bootstrap skips the registered check", ANCHOR_SERVICE,
     "                runBootstrapCheck();\n", "", ANCHOR_IT),
    ("T9", "the forced-inbox guard does not register the bootstrap check", FACTORY,
     "        context.registerAnchorBootstrapCheck(() -> guard.bootstrapCheck(clock.getAsLong(),\n"
     "                settings.stabilityWindow().toMillis()));\n", "", TASKS),
    ("T9", "the bootstrap check scans a stale L1 view", GUARD,
     "        if (tip.isPresent() && nowMs - slots.timeOf(tip.getAsLong()) > maxLagMs) {",
     "        if (false) {", TASKS),
    ("T9", "an undecided scan lets the bootstrap through", GUARD,
     "        if (scan.unknown().isPresent()) {\n            return Optional.of(new AnchorBootstrapCheck.Refusal(",
     "        if (false) {\n            return Optional.of(new AnchorBootstrapCheck.Refusal(", TASKS),
    ("T9", "an unrecorded request lets the bootstrap through", GUARD,
     "        if (!scan.orphans().isEmpty()) {\n            return Optional.of(new AnchorBootstrapCheck.Refusal(",
     "        if (false) {\n            return Optional.of(new AnchorBootstrapCheck.Refusal(", TASKS),

    # Phase 2: an included transaction whose scripts failed is not applied.
    ("T9", "a pinned anchor with no registered check bootstraps", ANCHOR_SERVICE,
     "        if (check == null && profile.pinned() != null) {", "        if (false) {", ANCHOR_IT),
    ("P2", "the L1 adapter ignores valid_contract", L1,
     "content.path(\"valid_contract\").asBoolean(true) && ", "", GATEWAY_CLI),
    ("P2", "a step takes a failed-script transaction as applied", RUNNER,
     "        return l1.transaction(hash).map(GatewayL1.Transaction::valid).orElse(false);",
     "        return l1.transaction(hash).isPresent();", STEPS),
    ("P2", "a failed-script transaction is not built again", RUNNER,
     "            if (onChain.isPresent() && !onChain.get().valid()) {",
     "            if (false) {", STEPS),
    ("P2", "a phase-2 failure is rebuilt in the same run", RUNNER,
     "                throw new StepRefused(phaseTwo(step.name(), entry.txHash()));\n",
     "                entry = null;\n                continue;\n", STEPS),
    ("P2", "verify accepts a mint whose scripts failed", VERIFY,
     "        if (!tx.get().valid()) {\n            findings.add(new Finding(false, what + \" failed its scripts",
     "        if (false) {\n            findings.add(new Finding(false, what + \" failed its scripts", VERIFY_TEST),

    # Lost-journal recovery and --anchor-bootstrap.
    ("P2", "verify accepts a reference output of a transaction whose scripts failed", VERIFY,
     "applied(what + \" \" + outpoint, parts[0]).flatMap(", "l1.transaction(parts[0]).flatMap(", VERIFY_TEST),
    ("R", "a seed's spender is any transaction in the history", GATEWAY_L1,
     "            if (tx.isPresent() && tx.get().valid() && tx.get().inputs().contains(outpoint)) return tx;",
     "            if (tx.isPresent() && tx.get().inputs().contains(outpoint)) return tx;", VERIFY_TEST),
    ("R", "recovery takes the current holder instead of the seed's spender", DEPLOYMENT,
     "            spend = l1.spender(seed, wallet);", "            spend = Optional.empty();", VERIFY_TEST),
    ("R", "a recovered entry keeps no inputs", RUNNER,
     "        List<String> inputs = l1.transaction(hash).map(GatewayL1.Transaction::inputs).orElse(List.of());",
     "        List<String> inputs = List.of();", STEPS),
    ("R", "--anchor-bootstrap accepts a transaction that does not spend seed output 0", DEPLOYMENT,
     "        if (!tx.get().inputs().contains(d.anchorSeed())) {", "        if (false) {", VERIFY_TEST),

    # D5: every member runs the settlement executor.
    ("R", "deploy ignores the bootstrap the anchor command recorded", DEPLOYMENT,
     "        if (recorded.isPresent() && notAnchorBootstrap(l1, recorded.get(), network, d).isEmpty()) return recorded;\n",
     "", VERIFY_TEST),
    ("R", "a history longer than the adapter reads is cut short", L1,
     "            if (page > HISTORY_PAGES) {", "            if (page > HISTORY_PAGES) break;\n            if (false) {",
     GATEWAY_CLI),
    ("D5", "a gateway chain seals without effects.enabled", PROVIDER,
     "        if (!\"true\".equals(settings.get(\"effects.enabled\"))) {", "        if (false) {", SEAL_IT),
    ("D5", "a planned chain's member does not enable its executor", GATEWAY_NODE,
     "        settings.put(EXECUTOR_ENABLED, \"true\");\n", "", DEVKIT_TEST),

    # D8: the executor's documents, served to domain routes.
    ("D8", "the manifest inputs carry every executor setting, key files included", MANIFEST,
     "            if (value != null && (INPUT_KEYS.contains(key) || INPUT_PREFIXES.stream().anyMatch(key::startsWith))) {",
     "            if (value != null) {", TASKS),
    ("D8", "a co-signing member publishes no documents", FACTORY,
     "            CosignOnly product = new CosignOnly(cosign, relayer, acceptor, reconciliation);\n"
     "            product.publishDocuments(ExitManifestV1.documents(config));\n",
     "            CosignOnly product = new CosignOnly(cosign, relayer, acceptor, reconciliation);\n", TASKS),
    ("D8", "the roles document reads the relayer from the owner flag", MANIFEST,
     "        roles.put(\"exitRelayer\", \"true\".equals(settings.get(\"exit-relayer.enabled\")));",
     "        roles.put(\"exitRelayer\", \"true\".equals(settings.get(\"owner\")));", TASKS),
    ("D8", "the plugin facade does not forward a product's document", FACADE,
     "        @Override\n        public java.util.Optional<String> publicDocument(String name) {\n"
     "            return scope.call(() -> delegate.publicDocument(name));\n        }\n\n", "", FACADE_TEST),
    ("D8", "a failing product's document fails the lookup", EFFECTS,
     "                } catch (RuntimeException failure) {\n                    reportFailure(\"publicDocument\", failure);",
     "                } catch (Error failure) {\n                    reportFailure(\"publicDocument\", failure);", FX),
    ("D8", "a closed runtime still serves documents", EFFECTS,
     "        if (!beginApiOperation()) return Optional.empty();\n        try {\n"
     "            for (ExecutorBinding binding : executorBindings) {",
     "        beginApiOperation();\n        try {\n            for (ExecutorBinding binding : executorBindings) {",
     FX),
    ("D8", "a domain route reads an unbounded document", CONTEXT,
     "                if (document.isPresent() && document.get().length() > MAX_EFFECT_DOCUMENT_CHARS) {",
     "                if (false) {", MODEL),

    # I73, D8: the node-local deposit rule and the manifest in info.
    ("I73", "deposits/build builds without verified reference outpoints", DOMAIN_API,
     "            if (unverified.isPresent()) {\n                return error(409, \"REFERENCE_SCRIPTS_NOT_VERIFIED\"",
     "            if (false) {\n                return error(409, \"REFERENCE_SCRIPTS_NOT_VERIFIED\"", DOMAIN_TEST),
    ("I73", "info enables deposits without verified reference outpoints", DOMAIN_API,
     "            boolean offered = !readiness.containsKey(vault.vaultId()) || deployment.unverified().isEmpty();",
     "            boolean offered = true;", DOMAIN_TEST),
    ("I73", "a node missing a shard reference outpoint offers deposits", MANIFEST,
     "            for (String key : List.of(\"script-ref\", \"shard-script-ref\")) {",
     "            for (String key : List.of(\"script-ref\")) {", DOMAIN_TEST),
    ("D8", "info names a digest of something other than the served manifest", DOMAIN_API,
     "            manifest.put(\"digest\", ExitManifestV1.digest(deployment.manifest().get()));",
     "            manifest.put(\"digest\", ExitManifestV1.digest(deployment.manifest().get() + \" \"));", DOMAIN_TEST),
    ("D8", "the manifest's keys are not sorted", MANIFEST,
     "            for (Map.Entry<String, Object> entry : new TreeMap<>((Map<String, Object>) map).entrySet()) {",
     "            for (Map.Entry<String, Object> entry : ((Map<String, Object>) map).entrySet()) {", EXIT_APP),

    # D5 steps 10-12: role, manifest inputs, status.
    ("D7", "a devkit seal keeps the public-network anchor validity", SEAL,
     "        if (DevKit.is(network)) {", "        if (false) {", SEAL_TEST),
    ("D5", "the owner keeps a relayer fee wallet", GATEWAY_NODE,
     "            settings.remove(\"exit-relayer.fee-wallet.key-file\");\n", "", ROLE_TEST),
    ("D5", "a relaying owner gets a second fee wallet", GATEWAY_NODE,
     "            if (!\"true\".equals(settings.get(\"owner\"))) settings.put(\"exit-relayer.fee-wallet.key-file\", feeKeyFile);",
     "            settings.put(\"exit-relayer.fee-wallet.key-file\", feeKeyFile);", ROLE_TEST),
    ("D5", "the CLI manifest ignores what verify stored", GATEWAY_NODE,
     "        chainSettings(node, network, app, chain).forEach((key, value) -> {", "        Map.<String, String>of().forEach((key, value) -> {",
     ROLE_TEST),
    ("D5", "the CLI manifest ignores the sealed data-availability mode", GATEWAY_NODE,
     "chain.settings().getOrDefault(prefix + \"mode\", \"member-retention\")", "\"member-retention\"", ROLE_TEST),
    ("D5", "status accepts members serving different manifests", STATUS,
     "        if (digests.size() > 1) {", "        if (false) {", ROLE_TEST),
    ("D5", "status accepts two owners", STATUS,
     "        if (owners.size() > 1) {", "        if (false) {", ROLE_TEST),
]

if __name__ == "__main__":
    run(MUTATIONS)
