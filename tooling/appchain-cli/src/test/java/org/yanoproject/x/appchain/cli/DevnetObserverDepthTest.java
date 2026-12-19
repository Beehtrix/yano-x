package org.yanoproject.x.appchain.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.Draft;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A devnet chain with L1 observers gets a small non-zero stability depth unless its draft chooses one. */
class DevnetObserverDepthTest {
    private static final Map<String, String> OBSERVER = Map.of("observers.deposits.type", "address-deposit",
            "observers.deposits.address", "addr_test1wpatx42c2gahc93cgfx08z8w382z4uen4cqsyvc2r8w89pc4pth4d");

    @TempDir
    Path temporary;

    @Test
    void anObserverChainOnADevnetGetsADepthItsDraftMayChange() throws Exception {
        assertThat(sealedDepth("devnet", Map.of())).as("no observer").isEqualTo("0");
        assertThat(sealedDepth("devnet", OBSERVER)).isEqualTo(
                Integer.toString(SealCommand.DEVNET_OBSERVER_STABILITY_DEPTH));
        Map<String, String> chosen = new LinkedHashMap<>(OBSERVER);
        chosen.put("l1.stability-depth", "5");
        assertThat(sealedDepth("devnet", chosen)).isEqualTo("5");
        assertThat(sealedDepth("preprod", OBSERVER)).as("a public network keeps its own").isEqualTo("36");
    }

    private String sealedDepth(String network, Map<String, String> settings) throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(Files.createTempDirectory(temporary, network));
        fixture.draftAndCards("supply", network, List.of("alice", "bob"), "orders=audit-log");
        Path draft = fixture.draft("supply");
        Draft parsed = Draft.parse(Files.readString(draft));
        Draft.Chain chain = parsed.chains().getFirst();
        Files.writeString(draft, new Draft(parsed.name(), parsed.invite(), parsed.network(), parsed.operators(),
                parsed.threshold(), parsed.membership(), parsed.sequencing(), List.of(new Draft.Chain(chain.id(),
                chain.recipe(), chain.capabilities(), chain.answers(), chain.bindings(), chain.composite(),
                chain.authenticatedMap(), chain.anchor(), settings))).toYaml());
        fixture.ok("seal", draft.toString());
        return fixture.sealed("supply").genesis().chain("orders").settings().get("l1.stability-depth");
    }
}
