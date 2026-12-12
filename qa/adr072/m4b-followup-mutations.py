#!/usr/bin/env python3
"""ADR-072 M4b: each rule of the M4a review follow-ups must be caught by a test when it is removed.

Rules: a balance exit's recipient follows the pinned manifest's CIP-113 list (D8); settlement transactions on DevKit
keep the sealed horizon bound within the executor's limits, and public networks keep the default (D5); a fee wallet
gateway role creates starts with a pending-TTL file at slot 0, and a supplied key, or a chain with an earlier wallet's
record, gets none (D5); under a link pin, the exit app keeps a builder vault entry only when the node's document names
it, with the kind of the document list that names it (D8); seal says in one line when no derivation could be loaded to
check a chain for hand-entered gateway values (I67); node start of a chain joined from a sealed file refuses keys,
consensus or node-local, in the derived namespaces of a derivation that reads the chain's state machine, when the
chain has no plan, and checks nothing on a planned chain, for another machine, or for a key left at its framework
default (seal fills anchor-profile.version in on every Cardano chain) (I67).

Expected survivor: removing the start command's call to the check. No appchain-cli test runs with real plugin
bundles; the built ZIP's smoke run seals a chain without plugins and checks that start refuses it
(m4b-zip-smoke.log).

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED. A selection starting with
"vitest:<dir>" runs that web app's vitest on the named files. Run from the repository root, after npm ci in the exit
app's web directory:

    python3 -I qa/adr072/m4b-followup-mutations.py -PyanoVersion=... [other Gradle flags] > m4b-followup-mutations.log
"""
import pathlib
import re
import subprocess
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "adr071"))
import mutation_runner  # noqa: E402

_gradle = mutation_runner._gradle
VITEST_FAILED = re.compile(r"Tests\s+\d+ failed")


def _select(tests, flags):
    if not tests.startswith("vitest:"):
        return _gradle(tests, flags)
    directory, *files = tests[len("vitest:"):].split()
    run = subprocess.run(["node", "node_modules/vitest/vitest.mjs", "run", *files], cwd=directory,
                         capture_output=True, text=True)
    output = run.stdout + run.stderr
    if run.returncode != 0 and VITEST_FAILED.search(output):
        output += "\nThere were failing tests\n"
    return run.returncode, output


mutation_runner._gradle = _select

DEVTOOLS = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/"
RESOLVER = DEVTOOLS + "AppChainProjectResolver.java"
DERIVATIONS = DEVTOOLS + "AppChainGenesisDerivations.java"
START = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/StartCommand.java"
SEAL = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/SealCommand.java"
SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
SEAL_TEST = ":tooling:appchain-cli:test --tests *SealCommandTest"
START_TEST = ":tooling:appchain-cli:test"
EXIT_WEB = "examples/exit-app/web/"
EXIT_DEPLOYMENT = EXIT_WEB + "src/lib/deployment.ts"
EXIT_DEPLOYMENT_TEST = "vitest:" + EXIT_WEB + " src/lib/deployment.test.ts"

GATEWAY_NODE = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/GatewayNode.java"
DEVKIT_TEST = ":tooling:appchain-cli:test --tests *DevKitTest"
ROLE_TEST = ":tooling:appchain-cli:test --tests *GatewayRoleTest"
FLOW = EXIT_WEB + "src/lib/flow.ts"
EXIT_FLOW_TEST = "vitest:" + EXIT_WEB + " src/lib/flow.test.ts"

MUTATIONS = [
    ("D8", "under a link pin, a vault keeps the builder entry's kind", EXIT_DEPLOYMENT,
     "    return kind ? [{ ...record(entry), kind }] : [];",
     "    return kind ? [{ kind, ...record(entry) }] : [];",
     EXIT_DEPLOYMENT_TEST),
    ("D8", "a CIP-113 vault is read as dedicated under a link pin", EXIT_DEPLOYMENT,
     "[served.cip113Vaults, 'CIP113']",
     "[served.cip113Vaults, 'DEDICATED']",
     EXIT_DEPLOYMENT_TEST),
    ("D8", "a balance exit's recipient follows the builder card's kind alone", FLOW,
     "  if (exit.vault?.kind === 'CIP113' || deployment.plbByVault.has(vaultId)) {",
     "  if (exit.vault?.kind === 'CIP113') {",
     EXIT_FLOW_TEST),
    ("D5", "settlement windows on DevKit keep the 600-slot default", GATEWAY_NODE,
     '        if (DevKit.is(network) && horizonBound != null) {',
     "        if (false) {",
     DEVKIT_TEST),
    ("D5", "a public network's sealed anchor validity becomes the settlement window", GATEWAY_NODE,
     '        if (DevKit.is(network) && horizonBound != null) {',
     '        if (horizonBound != null) {',
     DEVKIT_TEST),
    ("D5", "the settlement window drops below the executor's 10-slot minimum", GATEWAY_NODE,
     "        return Math.max(10, Math.min(horizonSlots, 600_000 / slotLengthMs));",
     "        return Math.min(horizonSlots, 600_000 / slotLengthMs);",
     DEVKIT_TEST),
    ("D5", "a fee wallet gateway role creates gets no pending-TTL file", GATEWAY_NODE,
     '            Files.writeString(file, "0\\n", StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW,',
     '            if (false) Files.writeString(file, "0\\n", StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW,',
     ROLE_TEST),
    ("D5", "a fee wallet created again on a chain with an earlier record gets a pending-TTL file", GATEWAY_NODE,
     "                if (siblings.anyMatch(other -> other.getFileName().toString().startsWith(prefix))) return wallet;",
     "                siblings.count();",
     ROLE_TEST),
    ("D5", "a supplied fee wallet key gets a pending-TTL file too", GATEWAY_NODE,
     "        if (Files.isRegularFile(key)) return Wallets.wallet(NodeDir.read(key).strip(), network);\n"
     "        String seed = Ed25519.newSeed();\n",
     "        String seed = Files.isRegularFile(key) ? NodeDir.read(key).strip() : Ed25519.newSeed();\n",
     ROLE_TEST),
    ("I67", "seal says nothing when no plugin could be read", SEAL,
     '                terminal.warn("chain " + chainId + ": " + message);',
     "",
     SEAL_TEST),
    ("I67", "start ignores a sealed node-local key in a derived namespace", DERIVATIONS,
     "        sealed.putAll(nodeSettings);",
     "",
     SEAL_IT),
    ("I67", "start checks a planned chain as if it had no plan", DERIVATIONS,
     "        if (planned(sealed) || machine == null",
     "        if (machine == null",
     SEAL_IT),
    ("I67", "start reads every derivation, whatever the chain's machine", DERIVATIONS,
     ".filter(provider -> provider.derivedNamespaces().stream().anyMatch(n -> n.startsWith(machinePrefix)))",
     ".filter(provider -> true)",
     SEAL_IT),
    ("I67", "start reads the machine from the consensus settings alone", DERIVATIONS,
     "        String machine = sealed.get(GenesisDerivations.STATE_MACHINE);",
     "        String machine = settings.get(GenesisDerivations.STATE_MACHINE);",
     SEAL_IT),
    ("I67", "start reads a key left at its framework default as hand-entered", DERIVATIONS,
     "                .map(match -> entry.getValue().equals(match.definition().defaultValue())).orElse(false))",
     "                .map(match -> false).orElse(false))",
     SEAL_IT),
    ("I67", "the start command does not call the check", START,
     "        requireNoUnplannedGatewayValues(joined);\n",
     "",
     START_TEST),
]

if __name__ == "__main__":
    mutation_runner.run(MUTATIONS, expected_survivors=("the start command does not call the check",))
