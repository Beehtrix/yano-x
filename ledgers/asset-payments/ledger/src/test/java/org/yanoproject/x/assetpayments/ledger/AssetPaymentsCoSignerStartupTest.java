package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.l1view.L1ObserverProvider;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.cardano.AppChainSubsystem;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-059 D8g §7 (r28), Fable F-1 and Codex D2: the data-availability refusals run from the machine's {@code init},
 * inside a real {@link AppChainSubsystem}. Whether a node co-signs is decided by the subsystem's L1 wiring (every
 * member with L1 access runs the co-sign verifier), known only after construction, so a member with default follower
 * settings is classified as co-signing and refused when it would break the mode's guarantee.
 */
class AssetPaymentsCoSignerStartupTest {
    @TempDir
    Path tempDir;

    private AppChainSubsystem node;

    @AfterEach
    void close() {
        if (node != null) node.close();
    }

    private AppChainSubsystem member(Map<String, String> settings) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 51);
        byte[] leader = new byte[32];
        Arrays.fill(leader, (byte) 52);
        String self = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(key));
        String proposer = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(leader));
        // A non-leading member with the default follower configuration: no anchor or publication settings. A node
        // with L1 observers must name its L1 network: the startup tip check computes the observer profile digest
        // from it before the engine (and the ledger's own startup checks) is built.
        settings = new LinkedHashMap<>(settings);
        settings.putIfAbsent("observation.l1-network-genesis-id", "ab".repeat(32));
        AppChainConfig config = AppChainConfig.builder(PaymentsHarness.CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(key)).memberKeysHex(Set.of(self, proposer))
                .proposerKeyHex(proposer).threshold(1).l1StabilityDepth(1)
                .stateMachineId(AssetPaymentsContract.STATE_MACHINE_ID).pluginSettings(settings)
                .stateCommitmentIdentity(StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, new byte[32]))
                .build();
        AppStateMachineProvider payments = new AssetPaymentsStateMachineProvider();
        // The deposit observer the settings configure, as the installed gateway bundle provides it.
        L1ObserverProvider deposits = new AssetVaultDepositObserverProvider();
        // The readiness observers every chain configures stand in as observers that report nothing: this test is
        // about the startup checks, and their real settings need the deployment's script pins.
        List<String> others = List.of("asset-vault-payout-v1", "asset-exit-mode-v1", "asset-forced-withdrawal-v1",
                "asset-shard-bootstrap-v1", "asset-anchor-v1");
        PluginProviderRegistry registry = new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                if (type == AppStateMachineProvider.class && AssetPaymentsContract.STATE_MACHINE_ID.equals(selector)) {
                    return Optional.of(type.cast(payments));
                }
                if (type == L1ObserverProvider.class && AssetVaultDepositObserverProvider.TYPE.equals(selector)) {
                    return Optional.of(type.cast(deposits));
                }
                if (type == L1ObserverProvider.class && others.contains(selector)) {
                    return Optional.of(type.cast(silent(selector)));
                }
                return Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                if (type != L1ObserverProvider.class) return List.of(AssetPaymentsContract.STATE_MACHINE_ID);
                List<String> names = new java.util.ArrayList<>(List.of(AssetVaultDepositObserverProvider.TYPE));
                names.addAll(others);
                return names;
            }
        };
        node = new AppChainSubsystem(config, 42, null, null, tempDir.resolve("ledger").toString(), null, registry,
                LoggerFactory.getLogger(AssetPaymentsCoSignerStartupTest.class));
        return node;
    }

    /** An observer provider of {@code type} whose observers report nothing. */
    static L1ObserverProvider silent(String type) {
        return new L1ObserverProvider() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public org.yanoproject.x.framework.api.appchain.l1view.L1ObserverConsensusIdentity consensusIdentity(
                    String observerId, Map<String, String> settings) {
                return new org.yanoproject.x.framework.api.appchain.l1view.L1ObserverConsensusIdentity(1,
                        type + "-claim", 1, type.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            @Override
            public org.yanoproject.x.framework.api.appchain.l1view.L1Observer create(String observerId,
                                                                                    Map<String, String> settings) {
                return new org.yanoproject.x.framework.api.appchain.l1view.L1Observer() {
                    @Override
                    public String observerId() {
                        return observerId;
                    }

                    @Override
                    public List<org.yanoproject.x.framework.api.appchain.l1view.L1Observation> observe(long slot,
                            byte[] blockHash, com.bloxbean.cardano.yaci.core.model.Block block) {
                        return List.of();
                    }
                };
            }
        };
    }

    static Throwable root(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root;
    }

    @Test
    void aCoSignerOfAPublishedChainWithoutThePublicationCheckIsRefused() {
        Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
        settings.put("machines.asset-payments.data-availability.mode", "published");
        AppChainSubsystem member = member(settings);
        member.wireL1(tx -> "tx", () -> null);
        assertThatThrownBy(member::start).satisfies(failure -> assertThat(root(failure))
                .hasMessageContaining("yano.app-chain.anchor.publication.enabled=true"));
    }

    @Test
    void theSameNodeWithoutL1AccessIsNoCoSignerAndStartsWithoutWarnings() {
        Map<String, String> pruned = new LinkedHashMap<>(PaymentsHarness.settings());
        pruned.put("storage.tier", "prune-history");
        AppChainSubsystem follower = member(pruned);
        var publication = follower.anchorPublication().orElseThrow();
        assertThat(publication.coSigning()).isFalse();
        assertThat(DataAvailability.check(AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, pruned),
                Optional.of(publication), pruned, java.util.OptionalLong.empty()).warnings()).isEmpty();
        follower.wireL1(tx -> "tx", () -> null);
        assertThat(follower.anchorPublication().orElseThrow().coSigning()).isTrue();
    }
}
