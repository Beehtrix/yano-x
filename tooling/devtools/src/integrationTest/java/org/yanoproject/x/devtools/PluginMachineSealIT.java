package org.yanoproject.x.devtools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Seal constructs a custom-plugin chain's state machine from the distribution's real bundles, so a setting the
 * machine refuses fails at seal instead of at every member's start.
 */
class PluginMachineSealIT {
    private static final List<String> MEMBERS = List.of("11".repeat(32), "22".repeat(32), "33".repeat(32));

    @TempDir
    Path temporary;

    @Test
    void aSettingTheMachineRefusesFailsAtSeal() throws Exception {
        Path plugins = plugins();
        var accepted = resolve(plugins, "kv-registry", Map.of("machines.kv-registry.value-format", "cbor"));
        assertThat(accepted.getFirst().settings()).containsEntry("state-machine", "kv-registry")
                .containsEntry("machines.kv-registry.value-format", "cbor");

        assertThatThrownBy(() -> resolve(plugins, "kv-registry",
                Map.of("machines.kv-registry.value-format", "yaml")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chain registry: state machine kv-registry refuses its settings: "
                        + "machines.kv-registry.value-format must be raw, cbor or utf8: yaml");
    }

    @Test
    void aMachineNoBundleProvidesFailsAtSeal() throws Exception {
        assertThatThrownBy(() -> resolve(plugins(), "no-such-machine", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provides state machine no-such-machine");
    }

    private Path plugins() throws Exception {
        Path plugins = Files.createDirectories(temporary.resolve("plugins"));
        for (String bundle : System.getProperty("yano.test.binding-bundles").split(File.pathSeparator)) {
            Path source = Path.of(bundle);
            Files.copy(source, plugins.resolve(source.getFileName()));
        }
        return plugins;
    }

    private static List<AppChainSealResolver.ResolvedChain> resolve(Path plugins, String machine,
                                                                     Map<String, String> settings) throws Exception {
        var chain = new AppChainSealResolver.ChainRequest("registry", "custom-plugin", List.of(),
                Map.of("stateMachine", machine), null, null);
        AppChainSealResolver.SealHooks hooks = new AppChainSealResolver.SealHooks() {
            @Override
            public Map<String, String> overrides(String chainId) {
                return settings;
            }

            @Override
            public String genesisId(String chainId, Map<String, String> sealed, com.fasterxml.jackson.databind
                    .JsonNode composite) {
                return "ab".repeat(32);
            }
        };
        return AppChainSealResolver.resolve(new AppChainSealResolver.Request("app", "devnet", "0.1.0-test",
                "majority", "static", "fixed", MEMBERS, List.of(chain), plugins, plugins.getParent(), hooks));
    }
}
