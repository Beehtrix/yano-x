package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.genesis.EffectiveStateIdentity;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivation;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationInput;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationProvider;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 D4 (node start): a chain whose settings carry a plan starts only when every derived setting equals the
 * registered derivation's result from the runtime's effective genesis id, as a set; a plan no contribution reads is
 * refused; a chain without a plan is not touched.
 */
class GenesisDerivationStartupTest {
    private static final byte[] SEED = filled(73);
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));

    @TempDir
    Path directory;

    /** Derives {@code machines.toy.genesis} (the effective genesis id) and {@code machines.toy.plan} from the plan. */
    static final class Toy implements GenesisDerivationProvider {
        @Override public String id() { return "toy"; }
        @Override public String planNamespace() { return "gateway."; }
        @Override public List<String> derivedNamespaces() { return List.of("machines.toy."); }
        @Override public Map<String, String> sealPlan(String chainId, long magic, Map<String, String> settings) {
            return Map.of();
        }
        @Override public GenesisDerivation derive(GenesisDerivationInput input) {
            return new GenesisDerivation(Map.of("machines.toy.genesis",
                    HexFormat.of().formatHex(input.effectiveGenesisId()), "machines.toy.plan",
                    input.settings().get("gateway.value") + "@" + input.networkMagic()), Map.of(), List.of());
        }
    }

    @Test
    void aChainWithoutAPlanIsNotTouched() {
        runtime(Map.of("machines.toy.genesis", "anything"), PluginProviderRegistry.empty()).close();
    }

    @Test
    void aPlanNoContributionReadsIsRefused() {
        assertThatThrownBy(() -> runtime(Map.of("gateway.value", "1"), PluginProviderRegistry.empty()))
                .hasStackTraceContaining("no plugin of this distribution provides its genesis derivation");
    }

    @Test
    void theDerivedSettingsMustEqualTheDerivationFromTheEffectiveIdentity() {
        Map<String, String> settings = new HashMap<>(Map.of("gateway.value", "1", "machines.toy.plan", "1@42"));
        settings.put("machines.toy.genesis", HexFormat.of().formatHex(effective()));
        AppLedgerRuntime runtime = runtime(settings, registry(new Toy()));
        try {
            assertThat(runtime.stateCommitmentIdentity().orElseThrow().genesisId()).isEqualTo(effective());
        } finally {
            runtime.close();
        }

        Map<String, String> configured = new HashMap<>(settings);
        configured.put("machines.toy.genesis", HexFormat.of().formatHex(TestStateCommitments.MPF.genesisId()));
        assertThatThrownBy(() -> runtime(configured, registry(new Toy())))
                .hasStackTraceContaining("machines.toy.genesis is ");
        Map<String, String> extra = new HashMap<>(settings);
        extra.put("machines.toy.other", "1");
        assertThatThrownBy(() -> runtime(extra, registry(new Toy())))
                .hasStackTraceContaining("machines.toy.other is set but is not derived");
        Map<String, String> missing = new HashMap<>(settings);
        missing.remove("machines.toy.plan");
        assertThatThrownBy(() -> runtime(missing, registry(new Toy())))
                .hasStackTraceContaining("machines.toy.plan is missing (derived: 1@42)");
    }

    private static byte[] effective() {
        Map<String, String> settings = new HashMap<>(TestStateCommitments.MPF.settings());
        byte[] genesis = EffectiveStateIdentity.of(settings).genesisId();
        assertThat(Arrays.equals(genesis, TestStateCommitments.MPF.genesisId())).isFalse();
        return genesis;
    }

    private AppLedgerRuntime runtime(Map<String, String> extra, PluginProviderRegistry registry) {
        Map<String, String> settings = new HashMap<>(extra);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        AppChainConfig config = AppChainConfig.builder("toy-chain")
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(50)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(directory.toString())
                .pluginSettings(settings)
                .build();
        return new AppLedgerRuntime(config, 42, null, null, directory.toString(), registry,
                LoggerFactory.getLogger(GenesisDerivationStartupTest.class));
    }

    private static PluginProviderRegistry registry(GenesisDerivationProvider provider) {
        return new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> providerType, String selector) {
                return providerType == GenesisDerivationProvider.class && provider.id().equals(selector)
                        ? Optional.of(providerType.cast(provider)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> providerType) {
                return providerType == GenesisDerivationProvider.class ? List.of(provider.id()) : List.of();
            }
        };
    }

    private static byte[] filled(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }
}
