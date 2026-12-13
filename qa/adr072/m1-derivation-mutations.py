#!/usr/bin/env python3
"""ADR-072 M1: each rule of the gateway's genesis derivation must be caught by a test when it is removed.

Rules: the derivation follows D3's order and parameters (seed outputs 0 and 1 for the anchor and exit-mode threads,
shards from output 2, the open vault's shard after the dedicated vaults', the domain over the effective genesis id, the
address network id from the magic, the anchor thread named by the chain id, the exit-mode thread token named by the
exit-mode validator hash) and refuses a plan sealed with another derivation digest, which covers every template (T1);
seal refuses a draft that sets a derived key (I67), a plan no contribution reads, and a plan with authenticated
snapshots, and seals the plan in canonical form with its digest, refusing an empty value in the plan (D2); join
re-derives every planned chain, refuses a plan or a derived key in the node-local settings and recomputes the
configured genesis id over the settings without the derived namespaces (D4, I66); join's re-derivation and node start
compare the derived namespaces as a set, so a changed, added or missing key is refused (I68, T3); node start holds the
runtime's identity to the effective identity of the non-derived settings (I66); the ledger holds the domain's genesis
id to the context's effective genesis id (I69, T4); and the lead's join holds the sealed seed transaction to its
prepare record.

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every
mutation is killed. Run from the repository root:

    python3 -I qa/adr072/m1-derivation-mutations.py -PyanoVersion=... [other Gradle flags] > m1-derivation-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m1-derivation-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "adr071"))
from mutation_runner import run  # noqa: E402

DERIVATION = ("capabilities/asset-gateway-cardano-support/src/main/java/org/yanoproject/x/assets/cardano/support/"
              "settlement/GatewayDerivation.java")
PROVIDER = ("capabilities/asset-gateway-cardano/src/main/java/org/yanoproject/x/assets/cardano/gateway/"
            "AssetGatewayGenesisDerivationProvider.java")
GENERIC = ("framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/genesis/"
           "GenesisDerivations.java")
RUNTIME = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppLedgerRuntime.java"
SEAL = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/AppChainGenesisDerivations.java"
JOIN = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/JoinCommand.java"
SEAL_COMMAND = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/SealCommand.java"
LEDGER = ("ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/"
          "AssetPaymentsStateMachineProvider.java")

VECTORS = ":capabilities:asset-gateway-cardano-support:test --tests *GatewayDerivationVectorsTest"
SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
GENERIC_TEST = ":framework:api:test --tests *GenesisDerivationsTest"
STARTUP = ":framework:core:test --tests *GenesisDerivationStartupTest"
LEDGER_TEST = ":ledgers:asset-payments:ledger:test --tests *GatewayGenesisCheckTest"
CLI = ":tooling:appchain-cli:test --tests *GatewayPlanCeremonyTest"
FORMATS = ":tooling:appchain-formats:test --tests *FormatsTest"
DRAFT = "tooling/appchain-formats/src/main/java/org/yanoproject/x/appchain/formats/Draft.java"

MUTATIONS = [
    # T1, D3: the derivation's order and parameters.
    ("D3", "the anchor thread policy takes seed output 1 instead of 0", DERIVATION,
     '"AnchorThreadPolicy.plutus.json"), b(seed), i(0)));',
     '"AnchorThreadPolicy.plutus.json"), b(seed), i(1)));', VECTORS),
    ("D3", "the exit-mode thread policy takes seed output 2 instead of 1", DERIVATION,
     '"ExitModeThreadPolicy.plutus.json"), b(seed), i(1));',
     '"ExitModeThreadPolicy.plutus.json"), b(seed), i(2));', VECTORS),
    ("D3", "the dedicated vaults' shards start at seed output 3", DERIVATION,
     "public static final int FIRST_SHARD_SEED = 2;", "public static final int FIRST_SHARD_SEED = 3;", VECTORS),
    ("D3", "the open vault's shard takes the first dedicated vault's seed output", DERIVATION,
     "            int seedIndex = FIRST_SHARD_SEED + plan.vaults().size();",
     "            int seedIndex = FIRST_SHARD_SEED;", VECTORS),
    ("D3", "the domain is derived over a zero genesis id, not the effective one", DERIVATION,
     "Hash32.of(chain.effectiveGenesisId()), APPLICATION_ID", "Hash32.of(new byte[32]), APPLICATION_ID", VECTORS),
    ("D3", "the address network id is 0 on mainnet", DERIVATION,
     "return networkMagic == MAINNET_MAGIC ? 1 : 0;", "return 0;", VECTORS),
    ("D3", "the anchor thread is not named by the chain id", DERIVATION,
     "new VaultPins.Anchor(anchorPolicy, chain.chainId().getBytes(StandardCharsets.UTF_8),",
     "new VaultPins.Anchor(anchorPolicy, \"anchor\".getBytes(StandardCharsets.UTF_8),", VECTORS),
    ("D3", "the exit-mode thread token is not named by the exit-mode validator hash", DERIVATION,
     "byte[] exitThreadName = exitScript.clone();", "byte[] exitThreadName = exitPolicy.clone();", VECTORS),
    ("D3", "a plan sealed with another derivation digest is derived", DERIVATION,
     "            if (!Arrays.equals(sealed, derivationDigest())) {", "            if (false) {", VECTORS),
    ("D3", "the derivation digest does not cover the template programs", DERIVATION,
     "                sha.update(sha256().digest(program(template)));", "", VECTORS),
    ("D3", "the anchor validator is not parameterized by the chain's anchor-profile.max-window-ms", PROVIDER,
     "HexFormat.of().parseHex(fingerprint.trim()), window,", "HexFormat.of().parseHex(fingerprint.trim()), window / 2,",
     SEAL_IT),
    # D1, D2, I67: seal.
    ("I67", "a draft may set a derived key", SEAL,
     "        if (!authored.isEmpty()) {", "        if (false) {", SEAL_IT),
    ("D2", "a draft may set gateway.derivation-digest", PROVIDER,
     '        if (fields.containsKey("derivation-digest")) {', "        if (false) {", SEAL_IT),
    ("D2", "a gateway chain may anchor in metadata mode", PROVIDER,
     '        if (!"script".equals(settings.get("anchor.mode"))) {', "        if (false) {", SEAL_IT),
    ("D2", "the sealed plan has no derivation digest", PROVIDER,
     "                .withDerivationDigest(GatewayDerivation.derivationDigest());", ";", SEAL_IT),
    ("D1", "a planned chain may enable authenticated snapshots", SEAL,
     '        if ("true".equals(consensus.get(SNAPSHOTS_ENABLED))) {', "        if (false) {", SEAL_IT),
    ("D2", "a plan no contribution reads is accepted", GENERIC,
     "            if (present && providers.stream().noneMatch(provider -> namespace.equals(provider.planNamespace())))"
     " {", "            if (false) {", GENERIC_TEST),
    ("D2", "an empty mapping or list in the plan is dropped, not refused", DRAFT,
     "            if (node.isNull() || node.isContainerNode() && node.isEmpty()) {", "            if (node.isNull()) {",
     FORMATS),
    ("D2", "a plan may be written under settings:", SEAL_COMMAND,
     '            if (key.startsWith("gateway.")) {', "            if (false) {", CLI),
    ("D2", "a derivation may write outside its derived namespaces", GENERIC,
     "            if (!derived(namespaces, key)) {\n                throw new IllegalStateException(",
     "            if (false) {\n                throw new IllegalStateException(", GENERIC_TEST),
    # I68, T3: the set comparison at join and node start.
    ("I68", "a key set in a derived namespace but not derived is accepted", GENERIC,
     '                differences.add(key + " is set but is not derived");', "                continue;", SEAL_IT),
    ("I68", "a missing derived key is accepted", GENERIC,
     "            } else if (actual == null) {\n", "            } else if (actual == null && false) {\n",
     GENERIC_TEST),
    ("I68", "a changed derived value is accepted", GENERIC,
     "            } else if (!actual.equals(wanted)) {", "            } else if (false) {", SEAL_IT),
    ("I68", "join accepts sealed settings its derivation does not produce", SEAL,
     "        if (!differences.isEmpty()) {\n            throw new IllegalArgumentException(\"chain \" + chainId + \":"
     " the sealed derived settings", "        if (false) {\n            throw new IllegalArgumentException(\"chain \""
     " + chainId + \": the sealed derived settings", SEAL_IT),
    ("I68", "node start skips the derivation check", RUNTIME,
     "        if (!GenesisDerivations.hasPlan(config.pluginSettings())) return;", "        if (true) return;",
     STARTUP),
    # I66, I69, T4: one genesis id.
    ("I66", "node start accepts a runtime identity that is not the effective one", GENERIC,
     "        if (!Arrays.equals(effective.genesisId(), runtimeIdentity.genesisId())) {", "        if (false) {",
     SEAL_IT),
    ("I69", "the ledger accepts a domain genesis id that is not the context's", LEDGER,
     "        if (!java.util.Arrays.equals(settings.genesisId().bytes(), effective)) {", "        if (false) {",
     LEDGER_TEST),
    # D4: join (review round 1).
    ("D4", "join does not re-derive the planned chains", JOIN,
     "        requireDerived(node, genesis, identity.name().equals(genesis.lead()));\n", "", CLI),
    ("I66", "join does not recompute a planned chain's configured genesis id", JOIN,
     "        if (!recomputed.equals(chain.genesisId())) {", "        if (false) {", CLI),
    ("D4", "join accepts a plan in the node-local settings", JOIN,
     "        if (org.yanoproject.x.devtools.AppChainGenesisDerivations.planned(chain.nodeSettings())) {",
     "        if (false) {", CLI),
    ("I68", "join accepts a derived key in the node-local settings", JOIN,
     "        if (!nodeLocal.isEmpty()) {", "        if (false) {", CLI),
    # D2: the lead's seed transaction.
    ("D2", "the lead's join accepts a seed transaction it did not prepare", JOIN,
     "        if (!prepared.equals(sealedSeed)) {", "        if (false) {", CLI),
]

run(MUTATIONS)
