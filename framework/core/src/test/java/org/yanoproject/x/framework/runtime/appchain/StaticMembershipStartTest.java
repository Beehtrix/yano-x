package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A static store that already holds an epoch which cannot certify blocks (one an earlier build could persist, such
 * as 1-of-2) does not start: startup builds the consensus context of the next height from it. The guide's upgrade
 * note tells operators to correct such an epoch on the running node before stopping it.
 */
@Timeout(120)
class StaticMembershipStartTest {
    private static final String CHAIN = "static-start";
    private static final byte[] SEED_A = seed(91);
    private static final String PUB_A = pub(SEED_A);
    private static final String PUB_B = pub(seed(92));

    @TempDir
    Path directory;

    @Test
    void aStoredUncertifiableEpochRefusesTheStart() throws Exception {
        AppLedgerRuntime first = runtime();
        StateCommitmentIdentity identity;
        long tip;
        try {
            identity = first.ledger.stateCommitmentIdentity();
            byte[] id = HexFormat.of().parseHex(first.submit("t", "1".getBytes(StandardCharsets.UTF_8)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (first.messageHeight(id).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            tip = first.tipHeight();
            assertThat(tip).isPositive();
        } finally {
            first.close();
        }

        MemberGroup group = new MemberGroup(Set.of(PUB_A), 1);
        group.appendEpoch(tip + 1, Set.of(PUB_A, PUB_B), 1);
        try (AppLedgerStore store = new AppLedgerStore(directory.resolve(CHAIN).toString(),
                LoggerFactory.getLogger(getClass()), identity)) {
            store.metaPutString("member_epochs", group.encode());
        }

        AppLedgerRuntime second = new AppLedgerRuntime(config(), 424242, null, new StateHistoryRuntimeTest.Writes(),
                directory.toString(), PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
        try {
            assertThatThrownBy(second::start)
                    .hasStackTraceContaining("consensus quorums do not intersect in an honest member");
        } finally {
            second.close();
        }
    }

    private AppLedgerRuntime runtime() {
        AppLedgerRuntime runtime = new AppLedgerRuntime(config(), 424242, null, new StateHistoryRuntimeTest.Writes(),
                directory.toString(), PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
        runtime.start();
        return runtime;
    }

    private AppChainConfig config() {
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(SEED_A))
                .memberKeysHex(Set.of(PUB_A))
                .proposerKeyHex(PUB_A)
                .threshold(1)
                .blockIntervalMs(20)
                .stateMachineId(StateHistoryRuntimeTest.Writes.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(directory.toString())
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
    }

    private static String pub(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }
}
