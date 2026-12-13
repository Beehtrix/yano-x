#!/usr/bin/env python3
"""ADR-072 M3a: each rule of the gateway ceremony's L1 steps must be caught by a test when it is removed.

Rules: a step persists its signed transaction before broadcasting it, and a retry broadcasts the persisted bytes
instead of building again (D9, I75); a step waits for the stability depth; a transaction is expired only when the
block at the stability depth below the tip has a slot at or past its TTL and the transaction is not in the chain up to
that block, so sparse blocks do not shorten it (D9, T7); coin selection never sees a reserved seed (I74); gateway verify
names a self-consistent shard mint for another vault, a thread for another validator and a seed spent by another
transaction (T6, T8); the reference-script outpoints are optional, all or none, and the owner and an exit relayer refuse
to start without them (D5); seal writes the executor's non-secret pins as node settings, and join and node start compare
them (A1); new writes the gateway plan from --gateway and leaves seed-tx to gateway prepare (D5 step 1); anchor takes
a pinned identity's thread as existing only once a member anchored (D5 step 7); a seed spent by another transaction
refuses the step with the new-ceremony remedy, and a transaction that cannot be built is refused before anything is
persisted (D9, T8); DevKit's slot clock follows its Shelley genesis (D7); payments/info offers no address, script
hash or registry proof of an unready dedicated vault and deposits/build refuses it, and verify waits for the ledger's
readiness at the derived addresses (D6, D8).

Review round 1: prepare and deploy keep every prepared chain's seed outputs out of the deployer's balance and coin
selection (A1, I74); a recorded or drafted seed transaction is reused only when its outputs are this plan's, and one
already on L1 pays and asks nothing (A2); deploy pays only for the steps not done yet (A3) and refuses to pay for a
gateway whose anchor seed is gone (A4); mainnet needs the typed network name in fund and in the pinned anchor bootstrap,
whatever --yes says (A5, I76); a confirmed journal entry on L1 wins over a later holder of the outputs (A6); one floor
output check serves deploy and verify (A7); verify refuses an open-vault plan and hands the node only the outpoints it
checked (A8); verify compares the anchor bootstrap datum with the sealed chain, members and threshold (A9); the L1 API
must serve the application's network (#4).

The recorded log (M3a tree, 4b6acd133) has one expected survivor: "anchor skips the pinned bootstrap's mainnet
confirmation (call site)". The pinned bootstrap runs only after anchor has restarted the node into its anchoring role,
so no in-process test reaches that call; the confirmation itself is covered by "the pinned anchor bootstrap pays on
mainnet unconfirmed". M3b closed it by construction: the bootstrap request takes the confirmation's result
(AnchorCommand.BootstrapConfirmed) as an argument, so a removed call no longer compiles, and the mutation is gone from
this list. The recorded log predates M3b.

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every
mutation is killed. Run from the repository root:

    python3 -I qa/adr072/m3a-ceremony-mutations.py -PyanoVersion=... [other Gradle flags] > m3a-ceremony-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m3a-ceremony-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "adr071"))
from mutation_runner import run  # noqa: E402

GATEWAY = "tooling/appchain-gateway/src/main/java/org/yanoproject/x/appchain/gateway/"
RUNNER = GATEWAY + "StepRunner.java"
TXB = GATEWAY + "TxBuilder.java"
VERIFY = GATEWAY + "Verification.java"
SETTINGS = ("capabilities/asset-gateway-cardano/src/main/java/org/yanoproject/x/assets/cardano/gateway/"
            "AssetSettlementSettings.java")
GENERIC = ("framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/genesis/"
           "GenesisDerivations.java")
RESOLVER = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/AppChainProjectResolver.java"
JOIN = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/JoinCommand.java"
NEW = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/NewCommand.java"
ANCHOR = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/AnchorCommand.java"
DEVKIT = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/DevKit.java"
DEPLOYMENT = GATEWAY + "Deployment.java"
GATEWAY_COMMAND = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/GatewayCommand.java"
DOMAIN_API = ("ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/"
              "AssetPaymentsDomainApi.java")

STEPS = ":tooling:appchain-gateway:test --tests *StepRunnerTest"
VERIFY_TEST = ":tooling:appchain-gateway:test --tests *VerificationTest"
EXECUTOR = ":capabilities:asset-gateway-cardano:test --tests *AssetSettlementExecutorTest"
SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
CLI = ":tooling:appchain-cli:test --tests *GatewayPlanCeremonyTest"
DEVKIT_TEST = ":tooling:appchain-cli:test --tests *DevKitTest"
DOMAIN_TEST = ":ledgers:asset-payments:ledger:test --tests *AssetPaymentsDomainApiTest"
GATEWAY_CLI = ":tooling:appchain-cli:test --tests *GatewayCommandTest"

MUTATIONS = [
    # D9, I75: signed bytes before broadcast, and the same bytes on a retry.
    ("D9", "a step broadcasts before persisting its signed transaction", RUNNER,
     "                        PERSISTED, replaced);\n                journal.put(entry);\n",
     "                        PERSISTED, replaced);\n", STEPS),
    ("I75", "a retry builds a new transaction instead of rebroadcasting the persisted one", RUNNER,
     "        Journal.Entry entry = recorded.filter(e -> e.cbor() != null).orElse(null);",
     "        Journal.Entry entry = null;", STEPS),
    ("D9", "a step returns before the stability depth", RUNNER,
     "            if (tx.isPresent() && l1.tip().height() - tx.get().blockHeight() >= depth) {",
     "            if (tx.isPresent()) {", STEPS),
    # D9, T7: expiry counts blocks and compares slots.
    ("D9", "expiry compares the tip's slot with the TTL (sparse blocks shorten it)", RUNNER,
     "        if (l1.blockSlot(height) < entry.ttl()) return false;",
     "        if (tip.slot() < entry.ttl()) return false;", STEPS),
    ("D9", "a transaction in the chain up to the block at depth counts as expired", RUNNER,
     "        return tx.isEmpty() || tx.get().blockHeight() > height;", "        return true;", STEPS),
    # I74: seeds are reserved.
    ("I74", "coin selection sees the reserved seeds", TXB,
     "                    .filter(utxo -> !reserved.contains(utxo.getTxHash() + \"#\" + utxo.getOutputIndex())).toList();",
     "                    .toList();", VERIFY_TEST),
    # T6, T8: verify names what does not match the sealed deployment.
    ("T6", "verify does not name a shard mint for another vault", VERIFY,
     "        if (!foreign.isEmpty()) {", "        if (false) {", VERIFY_TEST),
    ("T6", "verify accepts a thread token named for another validator", VERIFY,
     "                if (!token.equals(unit)) {", "                if (false) {", VERIFY_TEST),
    ("T8", "verify accepts a thread mint that does not spend its seed", VERIFY,
     "        check(tx.get().inputs().contains(d.exitSeed()), ", "        check(true, ", VERIFY_TEST),
    ("T8", "deploy does not name the new ceremony for a seed spent by another transaction", DEPLOYMENT,
     "        if (present) return Optional.empty();", "        if (true) return Optional.empty();", VERIFY_TEST),
    ("D9", "a transaction that cannot be built escapes the step's refusal", RUNNER,
     "                    throw new StepRefused(step.name() + \": the transaction could not be built: \"",
     "                    throw new IllegalStateException(step.name() + \": the transaction could not be built: \"",
     STEPS),
    # D6, D8: an unready vault is not offered, and verify waits for the ledger's readiness.
    ("D6", "info offers an unready vault's address", DOMAIN_API,
     "            if (ready) {\n                view.put(\"address\", vault.vaultAddress());",
     "            if (true) {\n                view.put(\"address\", vault.vaultAddress());", DOMAIN_TEST),
    ("D6", "deposits/build accepts a deposit to an unready vault", DOMAIN_API,
     "        if (!unmet.isEmpty()) {\n            return error(409, \"VAULT_NOT_READY\"",
     "        if (false) {\n            return error(409, \"VAULT_NOT_READY\"", DOMAIN_TEST),
    ("D5", "verify takes a listed vault as ready without the ledger's readiness", GATEWAY_COMMAND,
     "        if (!info.path(\"gateway\").path(\"ready\").asBoolean(false)) return false;", "", DEVKIT_TEST),
    ("D5", "verify takes a vault listed at another address as ready", GATEWAY_COMMAND,
     "                        && vault.getValue().equals(entry.path(\"address\").asText())) {",
     "                        ) {", DEVKIT_TEST),
    # D5 step 7: anchor with the pinned identity.
    ("D5", "anchor takes a pinned identity's thread policy as an existing thread", ANCHOR,
     "        return anchor.path(\"observedAnchorCount\").asLong(0) > 0", "        return true || anchor.path("
     "\"observedAnchorCount\").asLong(0) > 0", DEVKIT_TEST),
    # D7: DevKit's slot clock, sealed for the anchor profile and used by the node's executor.
    ("D7", "DevKit's slot clock ignores the genesis slot length", DEVKIT,
     "            long length = Math.round(genesis.path(\"slotLength\").asDouble(1.0) * 1000);",
     "            long length = 1000;", DEVKIT_TEST),
    # D5: optional reference outpoints, all or none, needed by the builders.
    ("D5", "the owner starts without the reference-script outpoints", SETTINGS,
     "        if ((owner || relayer) && !referenced) {", "        if (false) {", EXECUTOR),
    ("D5", "a node accepts the reference outpoints of some vaults only", SETTINGS,
     "        if (referencedVaults != 0 && referencedVaults != allVaults) {", "        if (false) {", EXECUTOR),
    # A1 (r5): executor pins.
    ("A1", "seal does not write the executor pins", RESOLVER,
     "            expansion.nodeLocal().forEach((key, value) -> nodeTemplate.put(prefix + key, value));\n", "",
     SEAL_IT),
    ("A1", "node start does not compare the executor pins", GENERIC,
     "            if (!local.isEmpty()) {", "            if (false) {", SEAL_IT),
    ("A1", "join does not compare the sealed executor pins", JOIN,
     "        List<String> differences = expansion.nodeLocalDifferences(chain.nodeSettings());",
     "        List<String> differences = List.of();", CLI),
    # D5 step 1.
    ("D5", "new accepts a hand-written seed-tx", NEW,
     "            if (\"seed-tx\".equals(field)) {", "            if (false) {", CLI),
    # Review round 1.
    ("A1", "prepare counts other prepared chains' seeds in the deployer's balance", GATEWAY_COMMAND,
     "                for (int i = 1; i < Integer.parseInt(outputs); i++) reserved.add(seedTx + \"#\" + i);", "",
     GATEWAY_CLI),
    ("A1", "fund's balance does not filter the reserved seeds", GATEWAY_COMMAND,
     "        BigInteger have = l1.unspent(deployer.address()).stream().filter(output -> !seeds.contains("
     "output.outpoint()))", "        BigInteger have = l1.unspent(deployer.address()).stream()", GATEWAY_CLI),
    ("A2", "prepare reuses a seed transaction whose outputs are another plan's", GATEWAY_COMMAND,
     "            if (mismatch.isPresent()) {\n                throw CliException.failure(\"The recorded seed",
     "            if (false) {\n                throw CliException.failure(\"The recorded seed", GATEWAY_CLI),
    ("A2", "prepare pays again for a drafted seed transaction already on L1", GATEWAY_COMMAND,
     "        String candidate = record.field(\"seedTx\").orElse(plan.path(\"seed-tx\").asText(null));",
     "        String candidate = record.field(\"seedTx\").orElse(null);", GATEWAY_CLI),
    ("A3", "a done step is still paid for", DEPLOYMENT,
     "            if (!runner.finished(step)) total = total.add(stepCost(step.name(), d));",
     "            total = total.add(stepCost(step.name(), d));", VERIFY_TEST),
    ("A4", "deploy pays for a gateway whose anchor seed is gone", DEPLOYMENT,
     "        if (l1.unspent(address).stream().anyMatch(output -> output.amounts().containsKey(unit))) {",
     "        if (true) {", VERIFY_TEST),
    ("A5", "fund takes --yes as the mainnet confirmation", GATEWAY_COMMAND,
     "        if (\"mainnet\".equals(network)) {\n            requireTypedMainnet(",
     "        if (\"mainnet\".equals(network) && !args.flag(\"yes\")) {\n            requireTypedMainnet(",
     GATEWAY_CLI),
    ("A5", "the mainnet confirmation accepts any answer", GATEWAY_COMMAND,
     "        if (!\"mainnet\".equals(typed == null ? \"\" : typed.strip())) {", "        if (false) {",
     GATEWAY_CLI),
    ("A5", "the pinned anchor bootstrap pays on mainnet unconfirmed", ANCHOR,
     "        GatewayCommand.requireTypedMainnet(terminal, network,",
     "        if (false) GatewayCommand.requireTypedMainnet(terminal, network,", GATEWAY_CLI),
    ("A6", "a later holder of the outputs replaces the confirmed journal entry", RUNNER,
     "        if (recorded.isPresent() && CONFIRMED.equals(recorded.get().state())\n"
     "                && l1.transaction(recorded.get().txHash()).isPresent()) {\n"
     "            listener.on(step.name(), \"done\", recorded.get().txHash());",
     "        if (false) {\n            listener.on(step.name(), \"done\", recorded.get().txHash());", STEPS),
    ("A7", "a floor output below the continuation floor counts as the top-up", DEPLOYMENT,
     "                && output.amounts().keySet().equals(Set.of(\"lovelace\")) && output.lovelace().compareTo(floor) "
     ">= 0;", "                && output.amounts().keySet().equals(Set.of(\"lovelace\"));", VERIFY_TEST),
    ("A7", "verify reports a floor transaction without a floor output as ok", VERIFY,
     "        findings.add(made ? new Finding(true,", "        findings.add(true ? new Finding(true,", VERIFY_TEST),
    ("A8", "verify checks an open-vault plan as dedicated vaults", VERIFY,
     "        if (d.openVault().isPresent()) {\n            throw new IllegalArgumentException(\"gateway verify",
     "        if (false) {\n            throw new IllegalArgumentException(\"gateway verify", VERIFY_TEST),
    ("A8", "the node receives record keys verify did not check", VERIFY,
     "        if (ok) checkedReferences.put(key, outpoint);", "        checkedReferences.put(key, outpoint);",
     VERIFY_TEST),
    ("A9", "verify ignores the anchor datum's threshold", VERIFY,
     "        if (threshold != sealed.threshold()) return", "        if (false) return", VERIFY_TEST),
    ("A9", "verify ignores the anchor datum's members", VERIFY,
     "        if (!sortedMembers.equals(sealed.memberKeysHex())) {", "        if (false) {", VERIFY_TEST),
    ("#4", "an L1 API on another network is used", GATEWAY_COMMAND,
     "        if (reported != expected) {", "        if (false) {", GATEWAY_CLI),
]

run(MUTATIONS)
