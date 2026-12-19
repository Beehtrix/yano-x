package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sender-seq selection: a message deferred only by a floor raised earlier in
 * the same candidate block must stay pooled, because the message that raised
 * the floor can still be refused by machine admission.
 */
@Timeout(30)
class AppChainEngineSenderFloorTest {
    private static final String CHAIN = "sender-floor-chain";
    private static final String SEED = "33".repeat(32);

    @Test
    void inBlockFloorDefersButDoesNotPruneALowerSeqWhoseRaiserIsRefused(@TempDir Path dir)
            throws Exception {
        AppMessageSigner signer = new AppMessageSigner(SEED);
        AppChainConfig config = config(signer);
        Logger logger = LoggerFactory.getLogger(getClass());
        AppMessage seq2 = signedMessage(signer, "refused", 2);
        AppMessage seq1 = signedMessage(signer, "valid", 1);
        AppMsgPool pool = new AppMsgPool(16);
        // Arrival order is the pool's drain order: seq 2 first, then seq 1.
        assertThat(pool.add(seq2)).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.add(seq1)).isEqualTo(AppMsgPool.AddResult.ADDED);

        AppLedgerStore ledger = new AppLedgerStore(dir.toString(), logger, TestStateCommitments.MPF);
        AppChainEngine engine = engine(config, ledger, pool, new SeqTwoMachine(false), signer, logger);
        try {
            assertThat(ledger.senderSeq(seq1)).isZero();

            engine.proposeTick();
            // seq 2 is pruned by machine admission, which runs after the
            // sender-floor pass, so seq 1's fate is settled once seq 2 is gone.
            awaitCondition(() -> !pool.contains(seq2.getMessageIdHex()));
            assertThat(pool.contains(seq1.getMessageIdHex()))
                    .as("seq 1 is only deferred by seq 2's in-block floor, never pruned")
                    .isTrue();
            assertThat(ledger.tipHeight()).isZero();

            engine.proposeTick();
            awaitCondition(() -> ledger.messageHeight(seq1.getMessageId()).isPresent());
            assertThat(ledger.messageHeight(seq1.getMessageId())).contains(1L);
            assertThat(ledger.messageHeight(seq2.getMessageId())).isEmpty();
            assertThat(ledger.senderSeq(seq1)).isEqualTo(1);
        } finally {
            // Quiesce the engine loop before closing the native ledger store.
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            ledger.close();
        }
    }

    @Test
    void lowerSeqDeferredBehindAKeptRaiserIsPrunedAsStaleOnceTheRaiserCommits(@TempDir Path dir)
            throws Exception {
        AppMessageSigner signer = new AppMessageSigner(SEED);
        AppChainConfig config = config(signer);
        Logger logger = LoggerFactory.getLogger(getClass());
        AppMessage seq2 = signedMessage(signer, "kept", 2);
        AppMessage seq1 = signedMessage(signer, "late", 1);
        AppMsgPool pool = new AppMsgPool(16);
        assertThat(pool.add(seq2)).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.add(seq1)).isEqualTo(AppMsgPool.AddResult.ADDED);

        AppLedgerStore ledger = new AppLedgerStore(dir.toString(), logger, TestStateCommitments.MPF);
        AppChainEngine engine = engine(config, ledger, pool, new SeqTwoMachine(true), signer, logger);
        try {
            engine.proposeTick();
            awaitCondition(() -> ledger.messageHeight(seq2.getMessageId()).isPresent());
            assertThat(ledger.messageHeight(seq2.getMessageId())).contains(1L);
            assertThat(ledger.senderSeq(seq2)).isEqualTo(2);
            assertThat(pool.contains(seq1.getMessageIdHex()))
                    .as("seq 1 was only deferred behind seq 2 in block 1")
                    .isTrue();

            engine.proposeTick();
            // Now at or below the committed floor of 2: stale, so pruned and never proposed.
            awaitCondition(() -> !pool.contains(seq1.getMessageIdHex()));
            assertThat(ledger.tipHeight()).isEqualTo(1);
            assertThat(ledger.messageHeight(seq1.getMessageId())).isEmpty();
        } finally {
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            ledger.close();
        }
    }

    private static AppChainConfig config(AppMessageSigner signer) {
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(SEED)
                .memberKeysHex(Set.of(signer.publicKeyHex()))
                .proposerKeyHex(signer.publicKeyHex())
                .threshold(1)
                .enforceSenderSeq(true)
                .pluginSettings(Map.of("consensus.operating-profile", "standalone-v1",
                        "block.propose-on-commit", "false"))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
    }

    private static AppChainEngine engine(AppChainConfig config, AppLedgerStore ledger, AppMsgPool pool,
                                         AppStateMachine machine, AppMessageSigner signer, Logger logger) {
        return new AppChainEngine(config, ledger, pool, machine, signer,
                new MemberGroup(Set.of(signer.publicKeyHex()), 1), new FixedSequencerMode(),
                60_000, 16, config.blockMaxBytes(), (topic, body) -> null, logger);
    }

    private static AppMessage signedMessage(AppMessageSigner signer, String payload, long senderSeq) {
        String topic = "test";
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(
                CHAIN, topic, signer.publicKey(), senderSeq, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(
                        CHAIN, topic, signer.publicKey(), senderSeq, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(signer.publicKey())
                .senderSeq(senderSeq)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(signer.sign(signedBody))
                .build();
    }

    private static void awaitCondition(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    /** Accepts everything except, when {@code admitSeqTwo} is false, sender-seq 2. */
    private record SeqTwoMachine(boolean admitSeqTwo) implements AppStateMachine {
        @Override
        public String id() {
            return "seq-two-machine";
        }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, long candidateHeight,
                                                AppStateReader committedState) {
            return message.getSenderSeq() == 2 && !admitSeqTwo
                    ? AdmissionResult.reject("refused") : AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }
}
