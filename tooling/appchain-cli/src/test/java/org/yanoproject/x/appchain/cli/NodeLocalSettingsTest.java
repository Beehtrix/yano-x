package org.yanoproject.x.appchain.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.devtools.AppChainSealResolver;
import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.formats.SealedApp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A draft's chain settings go where the configuration reference puts them: consensus settings are sealed, a chain's
 * node-local settings become every node's starting values outside the genesis, and node-wide settings and secrets
 * are refused.
 */
class NodeLocalSettingsTest {
    private static final List<String> OPERATORS = List.of("alice", "bob", "carol");

    @TempDir
    Path temporary;

    @Test
    void nodeLocalSettingsAreNotSealedAndLeaveTheGenesisAlone() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "devnet", OPERATORS, "orders=audit-log");
        Path draft = fixture.draft("supply");
        Draft base = Draft.parse(Files.readString(draft));
        Files.writeString(draft, withSettings(base, Map.of("block.interval-ms", "3000")).toYaml());
        fixture.ok("seal", draft.toString());
        String plainGenesis = fixture.sealed("supply").genesis().chain("orders").genesisId();

        Files.writeString(draft, withSettings(base,
                Map.of("block.interval-ms", "3000", "pool.max-messages", "20000")).toYaml());
        fixture.ok("seal", draft.toString(), "--force");
        SealedApp.ChainGenesis chain = fixture.sealed("supply").genesis().chain("orders");
        assertThat(chain.settings()).containsEntry("block.interval-ms", "3000").doesNotContainKey("pool.max-messages");
        assertThat(chain.nodeSettings()).containsEntry("pool.max-messages", "20000");
        assertThat(chain.genesisId()).as("a node-local setting is not in the genesis").isEqualTo(plainGenesis);

        fixture.ok(fixture.join("supply", "bob"));
        Path bob = fixture.node("bob");
        assertThat(Files.readString(bob.resolve("config/node.yaml")))
                .contains("pool:\n          max-messages: \"20000\"");
        assertThat(Files.readString(bob.resolve("config/consensus.yaml"))).doesNotContain("pool:", "20000");
        // The operator may change it on their own node: start's check finds no sealed value under it.
        Files.writeString(bob.resolve("config/local.yaml"), Files.readString(bob.resolve("config/local.yaml"))
                + "yano:\n  app-chain:\n    chains:\n      - pool:\n          max-messages: 50000\n");
        NodeConfig.requireLocalLeavesConsensusAlone(new NodeDir(bob));
    }

    @Test
    void effectExecutorTuningIsNodeLocal() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "devnet", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of("effects.enabled", "true",
                "effects.executor.enabled", "true", "effects.executor.tick-ms", "500")).toYaml());
        fixture.ok("seal", fixture.draft("supply").toString());
        SealedApp.ChainGenesis chain = fixture.sealed("supply").genesis().chain("orders");
        assertThat(chain.settings()).containsEntry("effects.enabled", "true")
                .doesNotContainKeys("effects.executor.enabled", "effects.executor.tick-ms");
        assertThat(chain.nodeSettings()).containsEntry("effects.executor.enabled", "true")
                .containsEntry("effects.executor.tick-ms", "500");
        fixture.ok(fixture.join("supply", "bob"));
        assertThat(Files.readString(fixture.node("bob").resolve("config/node.yaml")))
                .contains("executor:\n            enabled: \"true\"\n            tick-ms: \"500\"");
        assertThat(Files.readString(fixture.node("bob").resolve("config/consensus.yaml"))).doesNotContain("executor");
    }

    @Test
    void nodeWideSettingsAndSecretsAreRefusedInADraft() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "devnet", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));

        Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of("storage.path", "/data")).toYaml());
        var nodeWide = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(nodeWide.exit()).isEqualTo(CliException.FAILURE);
        assertThat(nodeWide.err()).contains("storage.path belongs to the whole node, not one chain",
                "yano.app-chain.storage.path in their node's config/local.yaml");

        // A whole-node setting is refused whatever its scope; network-magic is shared by the cluster.
        Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of("network-magic", "42")).toYaml());
        var magic = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(magic.exit()).isEqualTo(CliException.FAILURE);
        assertThat(magic.err()).contains("network-magic belongs to the whole node, not one chain");

        for (String connector : List.of("webhooks", "sinks.kafka.bootstrap-servers",
                "effects.executors.webhook.url")) {
            Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of(connector, "x")).toYaml());
            var refused = fixture.run("seal", fixture.draft("supply").toString());
            assertThat(refused.exit()).as(connector).isEqualTo(CliException.FAILURE);
            assertThat(refused.err()).as(connector).contains(connector + " configures one operator's connector",
                    "each operator sets it in config/local.yaml");
        }

        Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of("anchor.signing-key", "00")).toYaml());
        var secret = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(secret.exit()).isEqualTo(CliException.FAILURE);
        assertThat(secret.err()).contains("anchor.signing-key is a secret");
        assertThat(fixture.sealedFile("supply")).doesNotExist();
    }

    @Test
    void unknownAndRemovedSettingsAreRefusedInADraft() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "devnet", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        // Settings that no longer exist, and a typo of a node-local one: no node would read them.
        for (String removed : List.of("machines.finalized-block-message-root.enabled",
                "machines.asset-payments.receipts.retention", "machines.finalized-message-index.enabled",
                "block.speculation", "block.proposal-format", "pool.max-mesages")) {
            Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of(removed, "x")).toYaml());
            var refused = fixture.run("seal", fixture.draft("supply").toString());
            assertThat(refused.exit()).as(removed).isEqualTo(CliException.FAILURE);
            assertThat(refused.err()).as(removed).contains("setting " + removed + " is not a setting of this "
                    + "distribution");
        }
        assertThat(fixture.run("seal", fixture.draft("supply").toString()).err())
                .contains("did you mean pool.max-messages?");
        // A padded key is not the key a node reads, even though the reference lookup trims it.
        assertThat(AppChainSealResolver.settingPlace("block.interval-ms "))
                .isEqualTo(AppChainSealResolver.SettingPlace.UNKNOWN);
        assertThat(AppChainSealResolver.settingPlace("block.interval-ms"))
                .isEqualTo(AppChainSealResolver.SettingPlace.CONSENSUS);
        assertThat(fixture.sealedFile("supply")).doesNotExist();
        // An extension namespace stays open: a state machine's own settings are sealed.
        Files.writeString(fixture.draft("supply"), withSettings(draft, Map.of("machines.audit.note", "x")).toYaml());
        fixture.ok("seal", fixture.draft("supply").toString());
    }

    @Test
    void theOperatorsOwnFileExplainsWhereTuningGoes() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "devnet", OPERATORS, "orders=audit-log");
        fixture.ok("seal", fixture.draft("supply").toString());
        fixture.ok(fixture.join("supply", "bob"));
        Path local = fixture.node("bob").resolve("config/local.yaml");
        assertThat(Files.readString(local)).contains("marks node-local", "apps/chain-indexes.json",
                "#       - pool:\n#           max-messages: 20000");
        // Only comments: the file sets nothing until the operator writes something.
        assertThat(Files.readAllLines(local)).allMatch(line -> line.isBlank() || line.startsWith("#"));
    }

    private static Draft withSettings(Draft draft, Map<String, String> settings) {
        Draft.Chain chain = draft.chains().getFirst();
        return new Draft(draft.name(), draft.invite(), draft.network(), draft.operators(), draft.threshold(),
                draft.membership(), draft.sequencing(), List.of(new Draft.Chain(chain.id(), chain.recipe(),
                chain.capabilities(), chain.answers(), chain.bindings(), chain.composite(), chain.authenticatedMap(),
                chain.anchor(), settings)));
    }
}
