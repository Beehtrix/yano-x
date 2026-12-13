package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Run-7 early echo drop at intake: an echo of a committed proposal is relayed as before but never delivered to the
 * engine (counted as proposal_echo_finalized), so the engine never validates its messages.
 */
@Timeout(60)
class ProposalEchoIntakeTest {
    private static final String CHAIN = "echo-intake";

    @TempDir
    Path directory;

    @Test
    void anEchoOfACommittedProposalIsRelayedButNotDelivered() throws Exception {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 41);
        String self = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(self)).proposerKeyHex(self).threshold(1)
                .blockIntervalMs(20)
                .peers(List.of(new AppChainConfig.AppPeer("peer", 1)))
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
        RecordingLink link = new RecordingLink();
        try (SimpleEventBus events = new SimpleEventBus()) {
            AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, events, new OrderedLogStateMachine(),
                    directory.resolve("node").toString(), PluginProviderRegistry.empty(),
                    LoggerFactory.getLogger(ProposalEchoIntakeTest.class));
            runtime.wireSharedTransport(link, Set.of("peer:1"));
            try {
                runtime.start();
                runtime.submit("orders", "one".getBytes(StandardCharsets.UTF_8));
                long deadline = System.currentTimeMillis() + 20_000;
                while (runtime.tipHeight() < 1 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10);
                }
                assertThat(runtime.tipHeight()).isGreaterThanOrEqualTo(1);
                Thread.sleep(200); // the engine publishes its snapshot after the commit task

                // A fresh envelope (re-gossip) carrying the committed height-1 block: a first sighting.
                byte[] blockBytes = AppBlockCodec.serialize(
                        runtime.block(1).orElseThrow().withCert(FinalityCert.empty()));
                AppMessage echo = signed(seed, ConsensusCodec.TOPIC_PROPOSE, blockBytes, 900_000);
                int relayedBefore = link.relayed(echo).size();
                runtime.onInboundMessages(List.of(echo));

                assertThat(link.relayed(echo).size()).as("the relay still forwards").isEqualTo(relayedBefore + 1);
                assertThat(drops(runtime)).as("not delivered: dropped as an echo of a finalized height")
                        .containsEntry("proposal_echo_finalized", 1L);
            } finally {
                runtime.close();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> drops(AppLedgerRuntime runtime) {
        return (Map<String, Long>) runtime.status().get("drops");
    }

    private static AppMessage signed(byte[] seed, String topic, byte[] body, long sequence) {
        AppMessageSigner signer = new AppMessageSigner(HexFormat.of().formatHex(seed));
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(signer.publicKey()).senderSeq(sequence).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(signer.sign(signedBody)).build();
    }

    /** A shared session that is always up and records what this node relays to the peer. */
    private static final class RecordingLink extends SharedAppTransport {
        private final List<AppMessage> enqueued = new ArrayList<>();

        RecordingLink() {
            super(AppMsgSubmissionConfig.builder().chainIds(Set.of(CHAIN)).build(), Set.of("peer:1"),
                    LoggerFactory.getLogger("recording-link"));
        }

        synchronized List<AppMessage> relayed(AppMessage message) {
            return enqueued.stream().filter(sent -> Arrays.equals(sent.getMessageId(), message.getMessageId()))
                    .toList();
        }

        @Override
        boolean isUp(String endpointKey) {
            return true;
        }

        @Override
        synchronized AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            enqueued.add(message);
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }
    }
}
