#!/usr/bin/env python3
"""ADR-072 M4a: each rule of the payments client's and exit app's use of the ceremony's outputs, and of the seal of a
payments chain without a plan, must be caught by a test when it is removed.

Rules: seal refuses a hand-entered key in a derived namespace on a chain with no plan, for every derivation that reads
the chain's (trimmed) state machine (A1, M4 item); the payments client reads the node's manifest digest only when it is
a digest, links a hosted exit app (never the documentation link) with it as manifestPin without changing where a
relative link points, lists a vault that is not ready yet and reads no address for it when saving proofs, and says
why a gateway vault takes no deposit from this node (D6, D8, I73); the exit app reads a link's ?manifestPin=, keeps it
when the rest of the link is dropped, compares it with the node's document (the served manifest without the builder's
telemetry and derived fields), refuses a builder serving a different manifest than the link expects, reads the
deployment and offers vaults from that document alone under a link pin, and never lets a link pin enable ?builder=
(D8).

Not here: the manifest digest equal to the exit app's pin is a shared vector (gateway-manifest-pin-v1.json), checked
by GatewayManifestTest and the web app's deployment test; ExitManifestV1's canonical form is covered by M3b's
mutations. A seal whose distribution has no readable plugins checks nothing: no derivation exists to name the derived
namespaces, and the planned path refuses that case on its own.

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED. A selection starting with
"vitest:<dir>" runs that web app's vitest on the named files instead of Gradle; a failed test there is reported with
the runner's failing-test marker, and any other failure (a type or load error) stays a RUNNER-ERROR. Run from the
repository root, after npm ci in both web apps:

    python3 -I qa/adr072/m4a-client-mutations.py -PyanoVersion=... [other Gradle flags] > m4a-client-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m4a-client-mutations.log.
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
CLIENT = "examples/payments-client/"
GATEWAY_TS = CLIENT + "src/lib/gateway.ts"
CONTROLS = CLIENT + "src/components/Controls.tsx"
DEPOSIT = CLIENT + "src/components/flows/DepositFlow.tsx"
EXIT = "examples/exit-app/web/"
EXIT_CONFIG = EXIT + "src/lib/config.ts"
EXIT_APP = EXIT + "src/App.tsx"
EXIT_DEPLOYMENT = EXIT + "src/lib/deployment.ts"
LEDGER = CLIENT + "src/components/Ledger.tsx"
PROOFSAVE = CLIENT + "src/lib/proofsave.ts"

SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
CLIENT_LIB = "vitest:" + CLIENT + " src/lib/gateway.test.ts"
CLIENT_UI = "vitest:" + CLIENT + " src/components/Controls.test.tsx src/components/flows/DepositFlow.test.tsx"
EXIT_CONFIG_TEST = "vitest:" + EXIT + " src/lib/config.test.ts"
EXIT_APP_TEST = "vitest:" + EXIT + " src/App.test.tsx"
EXIT_DEPLOYMENT_TEST = "vitest:" + EXIT + " src/lib/deployment.test.ts"
PROOFSAVE_TEST = "vitest:" + CLIENT + " src/lib/proofsave.scenario.test.ts"

MUTATIONS = [
    ("A1", "seal takes hand-entered gateway values on a chain without a plan", RESOLVER,
     "        if (!authored.isEmpty()) {\n            throw new IllegalArgumentException(\"chain \" + chainId + \": \" + String.join(\", \", authored)\n                    + (authored.size() == 1 ? \" is\" : \" are\") + \" derived from a gateway plan",
     "        if (false) {\n            throw new IllegalArgumentException(\"chain \" + chainId + \": \" + String.join(\", \", authored)\n                    + (authored.size() == 1 ? \" is\" : \" are\") + \" derived from a gateway plan",
     SEAL_IT),
    ("A1", "a padded state-machine answer skips the check", RESOLVER,
     "AppChainGenesisDerivations.unplannedDerivedKeys(machine.trim(), draftKeys,",
     "AppChainGenesisDerivations.unplannedDerivedKeys(machine, draftKeys,",
     SEAL_IT),
    ("A1", "no derivation is taken to read the chain's state machine", DERIVATIONS,
     ".filter(provider -> provider.derivedNamespaces().stream().anyMatch(n -> n.startsWith(machinePrefix)))",
     ".filter(provider -> false)",
     SEAL_IT),
    ("D8", "a malformed manifest digest is read as one", GATEWAY_TS,
     "return digest && DIGEST.test(digest) ? digest : null;",
     "return digest ? digest : null;",
     CLIENT_LIB),
    ("D8", "the exit link carries no manifestPin", GATEWAY_TS,
     "  params.set('manifestPin', digest);\n",
     "",
     CLIENT_LIB),
    ("D8", "a pinned relative exit link resolves against another base", GATEWAY_TS,
     "  return `${path}?${params.toString()}${hash}`;",
     "  return new URL(`${path}?${params.toString()}${hash}`, 'http://x.invalid').pathname"
     " + `?${params.toString()}${hash}`;",
     CLIENT_LIB),
    ("D8", "the documentation link is pinned and called an exit app", GATEWAY_TS,
     "  return !!exitAppUrl && exitAppUrl !== EXIT_APP_DOCS_URL;",
     "  return !!exitAppUrl;",
     CLIENT_LIB),
    ("I73", "a ready vault this node does not offer gets no reason", GATEWAY_TS,
     "  if (gateway && !gateway.depositsOffered) {",
     "  if (false) {",
     CLIENT_LIB),
    ("D6", "a vault that is not ready crashes the registry", LEDGER,
     "{vault.proof\n                    ? <ProofCheck",
     "{true\n                    ? <ProofCheck",
     CLIENT_UI),
    ("D6", "proof saving reads the address of a vault that is not ready", PROOFSAVE,
     "info.vaults.filter((v) => v.kind !== 'LANE' && !!v.address)",
     "info.vaults.filter((v) => v.kind !== 'LANE')",
     PROOFSAVE_TEST),
    ("D8", "the escape note's exit link is not pinned", CONTROLS,
     "exitAppHref(config.exitAppUrl, manifestDigest(info?.gateway))",
     "config.exitAppUrl",
     CLIENT_UI),
    ("D8", "the deposit sheet's exit link is not pinned", DEPOSIT,
     "<a href={exitAppHref(config.exitAppUrl, digest)}",
     "<a href={config.exitAppUrl}",
     CLIENT_UI),
    ("I73", "the deposit sheet shows the status text instead of this node's reason", DEPOSIT,
     "{vault && !vault.depositsEnabled && (unavailable",
     "{vault && !vault.depositsEnabled && (false",
     CLIENT_UI),
    ("D8", "a link's manifestPin is not read", EXIT_CONFIG,
     "  return value ? value.toLowerCase() : null;",
     "  return value ? null : null;",
     EXIT_CONFIG_TEST),
    ("D8", "a dropped link loses its pin", EXIT_CONFIG,
     "    return { ...resolveConfig(file, '', null), linkPin: linkPinOf(location.search) };",
     "    return { ...resolveConfig(file, '', null) };",
     EXIT_CONFIG_TEST),
    ("D8", "a link pin enables ?builder=", EXIT_CONFIG,
     "  if (fromUrl && manifestPin) {",
     "  if (fromUrl && (manifestPin || linkPinOf(search))) {",
     EXIT_CONFIG_TEST),
    ("D8", "a builder serving another manifest than the link expects is accepted", EXIT_APP,
     "  const linkPinMismatch = !!config.linkPin && !!documentDigest && documentDigest !== config.linkPin;",
     "  const linkPinMismatch = false && !!config.linkPin && !!documentDigest && documentDigest !== config.linkPin;",
     EXIT_APP_TEST),
    ("D8", "the link pin is compared with the whole served manifest", EXIT_APP,
     "  const documentDigest = useMemo(() => (manifest.data ? documentPin(manifest.data) : null), [manifest.data]);",
     "  const documentDigest = useMemo(() => (manifest.data ? manifestPin(manifest.data) : null), [manifest.data]);",
     EXIT_APP_TEST),
    ("D8", "with a link pin, the deployment is read from the builder's fields too", EXIT_DEPLOYMENT,
     "  const manifest = documentOnly ? documentView(served) : pinnedView(served);",
     "  const manifest = pinnedView(served);",
     EXIT_DEPLOYMENT_TEST),
    ("D8", "the node's document keeps a builder-derived field", EXIT_DEPLOYMENT,
     "export const BUILDER_DERIVED_FIELDS = ['trustLabel', 'allowLists', 'programmableLogicBaseScriptHash', 'vaults'];",
     "export const BUILDER_DERIVED_FIELDS = ['trustLabel', 'programmableLogicBaseScriptHash', 'vaults'];",
     EXIT_DEPLOYMENT_TEST),
    ("D8", "under a link pin, the vault picker offers a vault the document does not name", EXIT_DEPLOYMENT,
     "    return typeof id === 'string' && named.has(id.toLowerCase());",
     "    return typeof id === 'string';",
     EXIT_DEPLOYMENT_TEST),
    ("D8", "a link-pin refusal still offers the deployment", EXIT_APP,
     "  const refused = pinMismatch || linkPinMismatch;",
     "  const refused = pinMismatch;",
     EXIT_APP_TEST),
]

if __name__ == "__main__":
    mutation_runner.run(MUTATIONS)
