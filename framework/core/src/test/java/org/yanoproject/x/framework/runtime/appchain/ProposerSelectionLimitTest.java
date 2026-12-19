package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Run-7 diagnosis: {@code block.proposer-max-messages} caps what a proposer selects for one block (unset: no cap);
 * {@code block.max-messages} stays the validity bound, and the setting is refused above it.
 */
@Timeout(120)
class ProposerSelectionLimitTest {
    private static final String CHAIN = "selection-limit";

    @TempDir
    Path directory;

    @Test
    void aPoolOfFiveThousandGivesABlockOfAtMostTwoThousandWhenCapped() throws Exception {
        AppMessageSigner self = new AppMessageSigner(HexUtil.encodeHexString(seed(7)));
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .pluginSettings(Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "2000"))
                .signingKeyHex(HexUtil.encodeHexString(seed(7)))
                .memberKeysHex(Set.of(self.publicKeyHex()))
                .proposerKeyHex(self.publicKeyHex())
                .threshold(1)
                .maxBlockMessages(5_000)
                .poolMaxMessages(6_000)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        assertThat(config.maxBlockMessages()).isEqualTo(5_000);
        AppMsgPool pool = new AppMsgPool(6_000);
        for (int i = 1; i <= 5_000; i++) {
            assertThat(pool.add(signed(self, "orders", ("m" + i).getBytes(StandardCharsets.UTF_8), i)))
                    .isEqualTo(AppMsgPool.AddResult.ADDED);
        }
        List<AppBlock> proposals = new CopyOnWriteArrayList<>();
        AtomicLong sequence = new AtomicLong(1_000_000);
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(), mock(Logger.class))) {
            AppChainEngine engine = new AppChainEngine(config, ledger, pool, new Machine(), self,
                    new MemberGroup(Set.of(self.publicKeyHex()), 1), new FixedMode(), 10_000,
                    config.maxBlockMessages(), config.blockMaxBytes(), (topic, body) -> {
                        if (ConsensusCodec.TOPIC_PROPOSE.equals(topic)) {
                            proposals.add(AppBlockCodec.deserializeCanonical(body, config.blockMaxBytes()));
                        }
                        return signed(self, topic, body, sequence.incrementAndGet());
                    }, mock(Logger.class));
            engine.forceFullFallbackForTesting(true); // the proposals are decoded as full blocks
            try {
                assertThat(engine.proposerMaxMessages()).isEqualTo(2_000);
                engine.proposeTick();
                long deadline = System.currentTimeMillis() + 30_000;
                while (proposals.isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertThat(proposals).isNotEmpty();
                assertThat(proposals.getFirst().messages()).as("the proposer selects at most 2,000")
                        .hasSize(2_000);
            } finally {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * Run-7 diagnosis: an engine task over one second is logged at WARN with its type, height and view, and counted
     * in the status (yano_appchain_engine_slow_tasks_total). Here the proposer's block execution takes 1.2 s.
     */
    @Test
    void aSlowEngineTaskIsLoggedWithItsTypeAndCounted() throws Exception {
        AppMessageSigner self = new AppMessageSigner(HexUtil.encodeHexString(seed(8)));
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(8)))
                .memberKeysHex(Set.of(self.publicKeyHex()))
                .proposerKeyHex(self.publicKeyHex())
                .threshold(1)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppMsgPool pool = new AppMsgPool(100);
        pool.add(signed(self, "orders", "slow".getBytes(StandardCharsets.UTF_8), 1));
        Logger log = mock(Logger.class);
        AtomicLong sequence = new AtomicLong(1_000_000);
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("slow").toString(), mock(Logger.class))) {
            AppChainEngine engine = new AppChainEngine(config, ledger, pool, new SleepingMachine(1_200), self,
                    new MemberGroup(Set.of(self.publicKeyHex()), 1), new FixedMode(), 10_000,
                    config.maxBlockMessages(), config.blockMaxBytes(),
                    (topic, body) -> signed(self, topic, body, sequence.incrementAndGet()), log);
            try {
                engine.proposeTick();
                long deadline = System.currentTimeMillis() + 30_000;
                while (engine.slowTasks() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertThat(engine.slowTasks()).isPositive();
                assertThat((Long) engine.sequencerStatus().get("slowestTaskMs")).isGreaterThanOrEqualTo(1_000L);
                assertThat(org.mockito.Mockito.mockingDetails(log).getInvocations()).anySatisfy(call -> {
                    assertThat(call.getMethod().getName()).isEqualTo("warn");
                    assertThat(String.valueOf(call.getArguments()[0])).contains("slow engine task");
                    assertThat(Arrays.deepToString(call.getArguments())).contains("propose-tick");
                });
            } finally {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void theSettingIsRefusedAboveBlockMaxMessages() {
        assertThat(AppChainEngine.proposerMaxMessages(Map.of(), 5_000)).as("unset: no node-local cap")
                .isEqualTo(5_000);
        assertThat(AppChainEngine.proposerMaxMessages(Map.of(), 1_500)).isEqualTo(1_500);
        assertThat(AppChainEngine.proposerMaxMessages(
                Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "5000"), 5_000)).isEqualTo(5_000);
        assertThat(AppChainEngine.proposerMaxMessages(
                Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "1"), 5_000)).isEqualTo(1);
        assertThatThrownBy(() -> AppChainEngine.proposerMaxMessages(
                Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "5001"), 5_000))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1..5000 (block.max-messages)");
        assertThatThrownBy(() -> AppChainEngine.proposerMaxMessages(
                Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "0"), 5_000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppChainEngine.proposerMaxMessages(
                Map.of(AppChainEngine.PROPOSER_MAX_MESSAGES_SETTING, "many"), 5_000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(sender.publicKey())
                .senderSeq(sequence)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(sender.sign(signedBody))
                .build();
    }

    private static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private record SleepingMachine(long sleepMs) implements AppStateMachine {
        @Override
        public String id() {
            return "selection-limit";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Machine() implements AppStateMachine {
        @Override
        public String id() {
            return "selection-limit";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    private static final class FixedMode implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return false;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
