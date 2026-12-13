package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 D5 and T7 at ingress: {@code expiresAt = 0} is refused on non-durable topics, from peers and from this
 * node's own producers, and a block-bound envelope that expires before the committed tip's time is refused at
 * submission, where E1 would refuse it in every later block.
 */
@Timeout(60)
class EnvelopeExpiryIngressTest {
    private static final String CHAIN = "envelope-expiry-ingress";
    private static final byte[] SEED = filled(77);

    @TempDir
    Path directory;

    private AppLedgerRuntime subsystem;
    private final java.util.List<AppLedgerRuntime> opened = new java.util.ArrayList<>();

    @AfterEach
    void close() {
        if (subsystem != null && !opened.contains(subsystem)) {
            subsystem.close();
        }
        opened.forEach(AppLedgerRuntime::close);
    }

    @Test
    void ingressRefusesZeroExpiryAndEnvelopesExpiredAtTheTip() throws Exception {
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(SEED));
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(SEED))
                .memberKeysHex(Set.of(signer.publicKeyHex()))
                .proposerKeyHex(signer.publicKeyHex())
                .threshold(1)
                .blockIntervalMs(200)
                .pluginSettings(Map.of("consensus.operating-profile", "standalone-v1"))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        subsystem = new AppLedgerRuntime(config, 42, null, null, directory.resolve("ledger").toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));

        long now = System.currentTimeMillis() / 1_000;
        assertThat(subsystem.verifyEnvelope(message(signer, "payload", 0, 1)).isAccepted()).isFalse();
        assertThat(subsystem.verifyEnvelope(message(signer, "~governance/member", 0, 2)).isAccepted()).isFalse();
        assertThat(subsystem.verifyEnvelope(message(signer, ConsensusCodec.TOPIC_PREPARE, 0, 3)).isAccepted())
                .isFalse();
        assertThat(subsystem.verifyEnvelope(message(signer, "payload", now + 600, 4)).isAccepted()).isTrue();

        subsystem.start();
        AppMessage first = message(signer, "payload", now + 600, 5);
        subsystem.onInboundMessages(java.util.List.of(first));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (subsystem.messageHeight(first.getMessageId()).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(subsystem.messageHeight(first.getMessageId())).isPresent();
        long tip = EnvelopeExpiry.blockSeconds(subsystem.ledger.tipTimestamp());

        assertThat(subsystem.verifyEnvelope(message(signer, "payload", tip - 1, 6)).isAccepted()).isFalse();
        assertThat(subsystem.verifyEnvelope(message(signer, "payload", tip, 7)).isAccepted()).isTrue();
        // Diffusion-only traffic never reaches a block: only its zero expiry is refused.
        assertThat(subsystem.verifyEnvelope(message(signer, ConsensusCodec.TOPIC_PREPARE, tip - 1, 8))
                .isAccepted()).isTrue();
    }

    /**
     * Every TTL this node stamps is capped at max-ttl-seconds less the forward skew in whole seconds (configuration
     * keeps at least 1 s), so a peer or a block up to that skew behind this node's clock still admits the envelope.
     */
    @Test
    void localStampingLeavesTheForwardSkewAsHeadroom() {
        assertThat(runtime("cap-default", AppChainConfig.DEFAULT_MAX_TTL_SECONDS).localTtlCapSeconds())
                .isEqualTo(3_595);
        assertThat(runtime("cap-ten", 10).localTtlCapSeconds()).isEqualTo(5);
        assertThat(runtime("cap-six", 6).localTtlCapSeconds()).isEqualTo(1);
    }

    /**
     * A local submission that would expire before the committed tip's time is refused before it is pooled,
     * acknowledged or given a seq: E1 refuses it in every later block.
     */
    @Test
    void localSubmissionThatExpiresBeforeTheTipIsRefused() throws Exception {
        subsystem = runtime("local-tip", AppChainConfig.DEFAULT_MAX_TTL_SECONDS);
        subsystem.start();
        // A block 1,000 s ahead of this node's clock, carrying a message stamped on that clock too (as a peer whose
        // clock leads would produce them).
        java.util.function.LongSupplier ahead = () -> System.currentTimeMillis() + 1_000_000;
        subsystem.engine.setWallClock(ahead);
        subsystem.setStampingClockForTesting(ahead);
        String carried = subsystem.submit("payload", new byte[] {1});
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (subsystem.messageHeight(HexUtil.decodeHexString(carried)).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(subsystem.messageHeight(HexUtil.decodeHexString(carried))).isPresent();
        assertThat(EnvelopeExpiry.blockSeconds(subsystem.ledger.tipTimestamp()))
                .isGreaterThan(System.currentTimeMillis() / 1_000 + 600);

        // Back on this node's own clock, a 600 s TTL ends before the tip's time.
        subsystem.setStampingClockForTesting(null);
        int pooled = subsystem.poolForTesting().size();
        assertThatThrownBy(() -> subsystem.submit("payload", new byte[] {2}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("expire before the chain tip's time");
        assertThat(subsystem.poolForTesting().size()).isEqualTo(pooled);
    }

    /** The shared ingress compares expiresAt - now with max-ttl-seconds, so a very large bound cannot overflow. */
    @Test
    void sharedIngressNeverOverflowsTheTtlBound() throws Exception {
        subsystem = runtime("ingress-overflow", Long.MAX_VALUE);
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(SEED));
        long now = System.currentTimeMillis() / 1_000;
        try (AppLedgerManager manager = new AppLedgerManager(java.util.List.of(subsystem),
                LoggerFactory.getLogger(getClass()))) {
            java.lang.reflect.Method verify = AppLedgerManager.class.getDeclaredMethod("verifyByChain",
                    AppMessage.class);
            verify.setAccessible(true);
            var result = (com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgValidator.Result) verify.invoke(
                    manager, message(signer, "payload", now + 600, 1));
            assertThat(String.valueOf(result.getReason())).doesNotContain("too far in the future");
        }
    }

    private AppLedgerRuntime runtime(String name, long maxTtlSeconds) {
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(SEED));
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(SEED))
                .memberKeysHex(Set.of(signer.publicKeyHex()))
                .proposerKeyHex(signer.publicKeyHex())
                .threshold(1)
                .blockIntervalMs(200)
                .maxTtlSeconds(maxTtlSeconds)
                .pluginSettings(Map.of("consensus.operating-profile", "standalone-v1"))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 42, null, null,
                directory.resolve(name).toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        opened.add(runtime);
        return runtime;
    }

    @Test
    void ownProducersNeverEmitZeroExpiryOnNonDurableTopics() {
        assertThatThrownBy(() -> AppLedgerRuntime.requireExpiry("payload", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expiresAt 0");
        assertThatThrownBy(() -> AppLedgerRuntime.requireExpiry("~fx/result", 0))
                .isInstanceOf(IllegalArgumentException.class);
        AppLedgerRuntime.requireExpiry("payload", 1);
        AppLedgerRuntime.requireExpiry(ObservationTopics.TICK, 0);
        AppLedgerRuntime.requireExpiry("~l1/tx", 0);
    }

    private static AppMessage message(AppMessageSigner signer, String topic, long expiresAt, long sequence) {
        byte[] body = {1, 2, 3};
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, signer.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(signer.publicKey()).senderSeq(sequence).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(signer.sign(signedBody))
                .build();
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
