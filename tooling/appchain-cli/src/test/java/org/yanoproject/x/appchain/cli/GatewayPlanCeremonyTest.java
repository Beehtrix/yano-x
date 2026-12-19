package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.formats.SealedApp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 D2/D4 at the CLI: the plan is written in the chain's gateway block only, a gateway needs a public network
 * and a distribution that derives it, and the lead's join holds the sealed seed transaction to its prepare record.
 * Sealing and joining a planned chain with the published bundles is GatewayPlanSealIT in devtools.
 */
class GatewayPlanCeremonyTest {
    private static final List<String> OPERATORS = List.of("alice", "bob");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path temporary;

    @Test
    void thePlanIsWrittenInTheGatewayBlockNotUnderSettings() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "preview", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        Files.writeString(fixture.draft("supply"), with(draft, Map.of("gateway.seed-tx", "a1".repeat(32)), null)
                .toYaml());
        var refused = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err()).contains("write the gateway plan in the chain's gateway: block");
    }

    @Test
    void aPlannedChainNeedsADistributionThatDerivesItsGateway() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "preview", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        Files.writeString(fixture.draft("supply"), with(draft, Map.of(), JSON.readTree(
                "{\"seed-tx\":\"" + "a1".repeat(32) + "\",\"vaults\":[{\"asset\":\"lovelace\",\"ticker\":\"ADA\","
                        + "\"decimals\":6}]}")).toYaml());
        var refused = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err()).contains("a plan is derived by the distribution's plugins");
    }

    @Test
    void theLeadsJoinHoldsTheSealedSeedTransactionToItsPrepareRecord() throws Exception {
        NodeDir node = new NodeDir(Files.createDirectories(temporary.resolve("alice")));
        String sealed = "a1".repeat(32);
        assertThatThrownBy(() -> JoinCommand.requirePrepared(node, "supply", "pay", sealed))
                .hasMessageContaining("has no prepare record");
        Path record = JoinCommand.prepareRecord(node, "supply", "pay");
        Files.createDirectories(record.getParent());
        Files.writeString(record, "{\"seedTx\":\"" + "b2".repeat(32) + "\"}");
        assertThatThrownBy(() -> JoinCommand.requirePrepared(node, "supply", "pay", sealed))
                .hasMessageContaining("was sealed with seed transaction " + sealed)
                .hasMessageContaining("this lead prepared " + "b2".repeat(32));
        Files.writeString(record, "{\"seedTx\":\"" + sealed + "\"}");
        JoinCommand.requirePrepared(node, "supply", "pay", sealed);
        assertThat(record).isEqualTo(temporary.resolve("alice/gateway/supply/pay.prepare.json"));
    }

    /** Adds {@code extra} to the sealed file's first chain's settings or node settings, as tampering would. */
    private static void tamper(CeremonyFixture fixture, String field, Map<String, String> extra) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode file = (com.fasterxml.jackson.databind.node.ObjectNode)
                JSON.readTree(Files.readString(fixture.sealedFile("supply")));
        com.fasterxml.jackson.databind.node.ObjectNode chain = (com.fasterxml.jackson.databind.node.ObjectNode)
                file.path("genesis").path("chains").get(0);
        com.fasterxml.jackson.databind.node.ObjectNode settings = chain.has(field)
                ? (com.fasterxml.jackson.databind.node.ObjectNode) chain.get(field) : chain.putObject(field);
        extra.forEach(settings::put);
        Files.writeString(fixture.sealedFile("supply"), JSON.writeValueAsString(file));
    }

    private static CeremonyFixture sealed(Path temporary) throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "preview", OPERATORS, "orders=audit-log");
        fixture.ok("seal", fixture.draft("supply").toString());
        return fixture;
    }

    @Test
    void joinRefusesAPlannedChainThisDistributionCannotDerive() throws Exception {
        CeremonyFixture fixture = sealed(temporary);
        tamper(fixture, "settings", Map.of("gateway.seed-tx", "a1".repeat(32)));
        var refused = fixture.run(fixture.join("supply", "bob"));
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err())
                .contains("Not joined", "no plugin of this distribution provides its genesis derivation");
    }

    @Test
    void joinRefusesAPlanInTheNodeLocalSettings() throws Exception {
        CeremonyFixture fixture = sealed(temporary);
        tamper(fixture, "nodeSettings", Map.of("gateway.seed-tx", "a1".repeat(32)));
        var refused = fixture.run(fixture.join("supply", "bob"));
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err()).contains("carries a gateway plan in its node-local settings");
    }

    @Test
    void aPlannedChainSetsNoDerivedKeyNodeLocallyAndKeepsItsConfiguredGenesisId() throws Exception {
        CeremonyFixture fixture = sealed(temporary);
        SealedApp.Genesis genesis = fixture.sealed("supply").genesis();
        SealedApp.ChainGenesis orders = genesis.chain("orders");
        var expansion = new org.yanoproject.x.devtools.AppChainGenesisDerivations.Expansion(
                List.of("machines.asset-payments.vaults.", "observers.deposits."), null, Map.of(), Map.of(), Map.of());

        // Derived keys sit outside the configured genesis id; the rest of the settings is covered by it.
        Map<String, String> derived = new java.util.TreeMap<>(orders.settings());
        derived.put("machines.asset-payments.vaults.0.script-hash", "00".repeat(28));
        derived.put("observers.deposits.type", "asset-vault-deposit-v1");
        JoinCommand.requireConfiguredGenesis(genesis, chain(orders, derived, Map.of()), expansion);
        Map<String, String> replanned = new java.util.TreeMap<>(derived);
        replanned.put("gateway.seed-tx", "b2".repeat(32));
        assertThatThrownBy(() -> JoinCommand.requireConfiguredGenesis(genesis, chain(orders, replanned, Map.of()),
                expansion)).hasMessageContaining("its settings without the derived namespaces give");

        JoinCommand.requireNoNodeLocalDerived(chain(orders, derived, Map.of("pool.max-messages", "10")), expansion);
        assertThatThrownBy(() -> JoinCommand.requireNoNodeLocalDerived(chain(orders, derived,
                Map.of("observers.deposits.min-stability-depth", "40")), expansion))
                .hasMessageContaining("sets observers.deposits.min-stability-depth in its node-local settings");
    }

    @Test
    void joinRefusesSealedExecutorPinsItsDerivationDoesNotGive() throws Exception {
        // A1 (r5): seal writes the executor's non-secret pins as node settings; join compares them.
        CeremonyFixture fixture = sealed(temporary);
        SealedApp.ChainGenesis orders = fixture.sealed("supply").genesis().chain("orders");
        String pin = "effects.executors.asset-settlement.vaults.0.shard-seed";
        var expansion = new org.yanoproject.x.devtools.AppChainGenesisDerivations.Expansion(List.of(), null,
                Map.of(), Map.of(pin, "a1".repeat(32) + "#2"), Map.of());
        JoinCommand.requireSealedPins(chain(orders, orders.settings(), Map.of(pin, "a1".repeat(32) + "#2")),
                expansion);
        assertThatThrownBy(() -> JoinCommand.requireSealedPins(chain(orders, orders.settings(),
                Map.of(pin, "a1".repeat(32) + "#3")), expansion)).hasMessageContaining(pin + " is ");
        assertThatThrownBy(() -> JoinCommand.requireSealedPins(chain(orders, orders.settings(), Map.of()),
                expansion)).hasMessageContaining(pin + " is missing");
    }

    @Test
    void newWritesTheGatewayPlanFromTheGatewayFlag() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        var created = fixture.run("new", "paydemo", "--network", "devkit", "--operators", "alice,bob,carol",
                "--chain", "pay=custom-plugin", "--answer", "pay.stateMachine=asset-payments", "--gateway",
                "pay.vaults=lovelace:ADA:6," + "f0".repeat(28) + ".544f4b:TOK:0", "--gateway", "pay.exit-delay-ms=21600000",
                "--yes", "--output", temporary.toString());
        assertThat(created.exit()).as(created.err()).isZero();
        Draft draft = Draft.parse(Files.readString(temporary.resolve("paydemo.draft.yaml")));
        assertThat(draft.network()).isEqualTo("devkit");
        assertThat(draft.chains().getFirst().gatewaySettings()).containsEntry("gateway.vaults.0.asset", "lovelace")
                .containsEntry("gateway.vaults.1.ticker", "TOK").containsEntry("gateway.vaults.1.decimals", "0")
                .containsEntry("gateway.exit-delay-ms", "21600000").doesNotContainKey("gateway.seed-tx");
        var seeded = fixture.run("new", "other", "--network", "devkit", "--operators", "alice", "--chain",
                "pay=custom-plugin", "--answer", "pay.stateMachine=asset-payments", "--gateway",
                "pay.seed-tx=" + "a1".repeat(32), "--yes", "--output", temporary.toString());
        assertThat(seeded.err()).contains("seed-tx is written by");
    }

    private static SealedApp.ChainGenesis chain(SealedApp.ChainGenesis chain, Map<String, String> settings,
                                                Map<String, String> nodeSettings) {
        return new SealedApp.ChainGenesis(chain.id(), chain.recipe(), settings, nodeSettings, chain.bundles());
    }

    private static Draft with(Draft draft, Map<String, String> settings, com.fasterxml.jackson.databind.JsonNode plan) {
        Draft.Chain chain = draft.chains().getFirst();
        Draft.Chain planned = new Draft.Chain(chain.id(), chain.recipe(), chain.capabilities(), chain.answers(),
                chain.bindings(), chain.composite(), chain.authenticatedMap(), chain.anchor(), settings)
                .withGateway(plan);
        return new Draft(draft.name(), draft.invite(), draft.network(), draft.operators(), draft.threshold(),
                draft.membership(), draft.sequencing(), List.of(planned));
    }
}
