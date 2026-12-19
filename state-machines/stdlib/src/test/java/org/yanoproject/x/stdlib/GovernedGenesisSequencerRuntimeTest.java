package org.yanoproject.x.stdlib;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.cardano.AppChainSubsystem;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;
import org.yanoproject.x.trust.profile.TrustRegistryGenesis;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-073 D9 at the runtime: a governed authenticated-map genesis built for the chain's sequencer mode and fixed
 * proposer starts through {@link AppChainSubsystem}: provider init (the genesis commits the consensus profile
 * digest), the tip-0 check of retained height-1 records and the governed membership, which reads F from the
 * profile. A genesis built for another proposer is refused at provider init.
 */
@Timeout(120)
class GovernedGenesisSequencerRuntimeTest {
    private static final HexFormat HEX = HexFormat.of();

    @TempDir
    Path directory;

    private final List<AppChainSubsystem> nodes = new ArrayList<>();

    @AfterEach
    void tearDown() {
        nodes.forEach(AppChainSubsystem::close);
    }

    @Test
    void aFixedGenesisWithTheSecondValidatorAsProposerStarts() {
        String second = members().get(1);
        assertThat(second).isNotEqualTo(members().getFirst());
        AppChainSubsystem node = start("governed-fixed", "fixed", second);
        assertThat(sequencer(node)).containsEntry("mode", "fixed").containsEntry("configuredProposer", second)
                .containsEntry("leader", second);
        assertThat(profile(node)).containsEntry("sequencerMode", "fixed").containsEntry("fixedProposer", second);
        assertThat(node.status().get("membershipMode")).isEqualTo("governed");
    }

    @Test
    void aRotatingGenesisStarts() {
        AppChainSubsystem node = start("governed-rotating", "rotating", "");
        assertThat(sequencer(node)).containsEntry("mode", "rotating");
        assertThat(members()).contains((String) sequencer(node).get("leader"));
        assertThat(profile(node)).containsEntry("sequencerMode", "rotating").doesNotContainKey("fixedProposer");
        assertThat(node.status().get("membershipMode")).isEqualTo("governed");
    }

    @Test
    void aGenesisBuiltForAnotherProposerIsRefusedAtProviderInit() {
        String chain = "governed-other-proposer";
        AuthenticatedMapContract.Genesis firstMember = TrustRegistryGenesis.genesis(
                TrustRegistryGenesis.demo(chain), members(), 2, "fixed", members().getFirst());
        AppChainConfig secondMember = config(chain, "fixed", members().get(1), firstMember);
        assertThatThrownBy(() -> nodes.add(new AppChainSubsystem(secondMember, 42, null, null,
                directory.resolve("refused").toString(), null, StdlibTestPluginProviders.registry(),
                LoggerFactory.getLogger(GovernedGenesisSequencerRuntimeTest.class))))
                .hasStackTraceContaining("consensus profile digest is incompatible");
    }

    private AppChainSubsystem start(String chain, String mode, String proposer) {
        AuthenticatedMapContract.Genesis genesis = TrustRegistryGenesis.genesis(
                TrustRegistryGenesis.demo(chain), members(), 2, mode, proposer);
        AppChainSubsystem node = new AppChainSubsystem(config(chain, mode, proposer, genesis), 42, null, null,
                directory.resolve(chain).toString(), null, StdlibTestPluginProviders.registry(),
                LoggerFactory.getLogger(GovernedGenesisSequencerRuntimeTest.class));
        nodes.add(node);
        node.start();
        assertThat(node.tipHeight()).isZero();
        return node;
    }

    private static AppChainConfig config(String chain, String mode, String proposer,
                                         AuthenticatedMapContract.Genesis genesis) {
        Map<String, String> settings = new LinkedHashMap<>(TrustRegistryGenesis.settings(genesis));
        settings.put("membership.mode", "governed");
        settings.put("sequencer.mode", mode);
        return AppChainConfig.builder(chain)
                .signingKeyHex(HEX.formatHex(BindingProductFixtures.memberSeeds().getFirst()))
                .memberKeysHex(new LinkedHashSet<>(members()))
                .proposerKeyHex(proposer)
                .threshold(2)
                .blockIntervalMs(TrustRegistryGenesis.BLOCK_INTERVAL_MS)
                .stateMachineId(AuthenticatedMapStateMachine.ID)
                .pluginSettings(settings)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sequencer(AppChainSubsystem node) {
        return (Map<String, Object>) node.status().get("sequencer");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> profile(AppChainSubsystem node) {
        return (Map<String, Object>) node.status().get("consensusProfile");
    }

    private static List<String> members() {
        return BindingProductFixtures.members();
    }
}
