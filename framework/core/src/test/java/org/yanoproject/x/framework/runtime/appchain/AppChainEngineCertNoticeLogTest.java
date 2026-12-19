package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A member that is behind receives a live certificate notice for every height the group finalizes. Those notices are
 * expected while it catches up, so they log at debug; only a notice for its next height logs at info.
 */
@Timeout(30)
class AppChainEngineCertNoticeLogTest {
    private static final String CHAIN = "cert-notice-chain";

    @Test
    void noticesAheadOfTheNextHeightLogAtDebugAndNeverWarn(@TempDir Path directory) throws Exception {
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(filled(31)));
        AppMessageSigner other = new AppMessageSigner(HexUtil.encodeHexString(filled(32)));
        Set<String> members = Set.of(signer.publicKeyHex(), other.publicKeyHex());
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(filled(31)))
                .memberKeysHex(members).proposerKeyHex(signer.publicKeyHex()).threshold(1)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of("sequencer.mode", "cert-notice-test")).build();
        Logger logger = mock(Logger.class);
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(), logger)) {
            AppChainEngine engine = new AppChainEngine(config, ledger, new AppMsgPool(10),
                    new NoOpMachine(), signer, new MemberGroup(members, 1), new IdleSequencer(),
                    60_000, 10, config.blockMaxBytes(), (topic, body) -> null, logger);
            try {
                engine.onConsensusMessage(certNotice(other, 5, 1));
                verify(logger, timeout(5_000)).debug(
                        "Cert notice for height {} ahead of local tip {}; certified catch-up applies it", 5L, 0L);

                engine.onConsensusMessage(certNotice(other, 1, 2));
                verify(logger, timeout(5_000)).info(
                        "Cert notice for next height {} does not match this member's pending round; "
                                + "certified catch-up applies it", 1L);

                verify(logger, never()).warn(startsWith("Cert notice"), any(Object.class));
                verify(logger, never()).warn(startsWith("Cert notice"), any(Object.class), any(Object.class));
            } finally {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static AppMessage certNotice(AppMessageSigner sender, long height, long sequence) {
        byte[] body = ConsensusCodec.encodeCertNotice(height, filled(7), new byte[]{1});
        String topic = ConsensusCodec.TOPIC_CERT;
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

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class NoOpMachine implements AppStateMachine {
        @Override
        public String id() {
            return "cert-notice-test";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    /** Never proposes, so the local tip stays at 0 and no pending round opens. */
    private static final class IdleSequencer implements SequencerMode {
        @Override
        public String id() {
            return "cert-notice-test";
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
