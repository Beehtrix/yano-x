package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-059 addition 12: {@code coSigning} is the same decision that wires the script-anchor co-sign verifier, every
 * member with L1 access, not a guess from settings.
 */
class AnchorPublicationCoSigningTest {
    @TempDir
    Path tempDir;

    private AppChainSubsystem node;

    @AfterEach
    void close() {
        if (node != null) {
            node.close();
        }
    }

    @Test
    void coSigningFollowsTheVerifierWiring() {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 41);
        String member = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(key));
        AppChainConfig config = AppChainConfig.builder("co-sign-chain")
                .signingKeyHex(HexUtil.encodeHexString(key)).memberKeysHex(Set.of(member)).proposerKeyHex(member)
                .threshold(1).stateMachineId(TestKvStateMachineProvider.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF).build();
        AppStateMachineContext[] context = new AppStateMachineContext[1];
        AppStateMachineProvider capturing = new TestKvStateMachineProvider() {
            @Override
            public AppStateMachine create(AppStateMachineContext supplied) {
                context[0] = supplied;
                return super.create(supplied);
            }
        };
        PluginProviderRegistry registry = new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> type, String selector) {
                return type == AppStateMachineProvider.class && TestKvStateMachineProvider.ID.equals(selector)
                        ? Optional.of(type.cast(capturing)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> type) {
                return List.of(TestKvStateMachineProvider.ID);
            }
        };
        node = new AppChainSubsystem(config, 42, null, null, tempDir.resolve("ledger").toString(), null, registry,
                LoggerFactory.getLogger(AnchorPublicationCoSigningTest.class));
        assertThat(node.scriptCoSigning()).isFalse();
        assertThat(context[0].anchorPublication().orElseThrow().coSigning()).isFalse();
        node.wireL1(tx -> "tx", () -> null);
        assertThat(node.scriptCoSigning()).isTrue();
        assertThat(context[0].anchorPublication().orElseThrow().coSigning()).isTrue();
    }
}
