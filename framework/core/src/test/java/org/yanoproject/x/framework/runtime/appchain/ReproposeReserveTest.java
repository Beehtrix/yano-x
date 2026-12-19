package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.MembershipChangeRejectedException;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 D11 and T10: the NewView reserve {@code R(n)}, the re-proposal codec and bound, and the reserve floor at
 * chain creation and on admin membership changes.
 */
class ReproposeReserveTest {
    private static final String CHAIN = "reserve-chain";

    @TempDir
    Path directory;

    /** T10. For every membership size up to 32 the largest canonical NewView fits {@code R(n)}. */
    @Test
    void largestNewViewFitsTheNormativeReserveForEveryMembershipSize() {
        assertThat(AppChainEngine.newViewReserve(32)).isEqualTo(296_512L);
        for (int members = 1; members <= AppChainConfig.MAX_MEMBERS; members++) {
            List<CertifiedConsensusCodec.SignedTimeout> timeouts = new ArrayList<>();
            for (int index = 0; index < members; index++) {
                CertifiedConsensusCodec.Timeout timeout = new CertifiedConsensusCodec.Timeout(Long.MAX_VALUE,
                        Long.MAX_VALUE, filled(1, 32), filled(2, CertifiedConsensusCodec.MAX_QC_BYTES),
                        filled(3, CertifiedConsensusCodec.MAX_QC_BYTES), filled(4, 64));
                assertThat(CertifiedConsensusCodec.encodeTimeout(timeout).length)
                        .isLessThanOrEqualTo(CertifiedConsensusCodec.MAX_TIMEOUT_BYTES);
                timeouts.add(new CertifiedConsensusCodec.SignedTimeout(key(index), timeout));
            }
            byte[] newView = CertifiedConsensusCodec.encodeNewView(new CertifiedConsensusCodec.NewViewCertificate(
                    Long.MAX_VALUE, Long.MAX_VALUE, filled(1, 32), timeouts));
            assertThat((long) newView.length).as("n = %d", members)
                    .isLessThanOrEqualTo(AppChainEngine.newViewReserve(members));
        }
    }

    /**
     * T10. A QC-less timeout fits 192 bytes, and at the floor a fresh view &gt; 0 block with one maximal message and
     * its QC-less NewView fits the fresh-value limit, for every membership size.
     */
    @Test
    void freshLaterViewBlockWithAMaximalMessageFitsAtTheFloor() {
        CertifiedConsensusCodec.Timeout empty = new CertifiedConsensusCodec.Timeout(Long.MAX_VALUE, Long.MAX_VALUE,
                filled(1, 32), new byte[0], new byte[0], filled(4, 64));
        assertThat(CertifiedConsensusCodec.encodeTimeout(empty).length).isLessThanOrEqualTo(192);
        int maxMessage = 2_048;
        for (int members = 1; members <= AppChainConfig.MAX_MEMBERS; members++) {
            long proposal = AppChainEngine.newViewReserve(members) + maxMessage
                    + AppChainConfig.BLOCK_ENVELOPE_HEADROOM_BYTES + AppChainEngine.qcLessNewViewBound(members);
            AppChainConfig config = config(proposal + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES, maxMessage,
                    members);
            assertThat(AppChainEngine.reserveFloorViolation(config, members)).as("n = %d at the floor", members)
                    .isNull();
            assertThat(AppChainEngine.reserveFloorViolation(config(proposal - 1
                    + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES, maxMessage, members), members))
                    .as("n = %d one byte below the floor", members)
                    .startsWith("REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET");

            List<CertifiedConsensusCodec.SignedTimeout> timeouts = new ArrayList<>();
            for (int index = 0; index < members; index++) {
                timeouts.add(new CertifiedConsensusCodec.SignedTimeout(key(index), empty));
            }
            byte[] newView = CertifiedConsensusCodec.encodeNewView(new CertifiedConsensusCodec.NewViewCertificate(
                    Long.MAX_VALUE, Long.MAX_VALUE, filled(1, 32), timeouts));
            AppMessage message = maximalMessage(maxMessage);
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, Long.MAX_VALUE, filled(1, 32),
                    Long.MAX_VALUE, filled(2, 32), Long.MAX_VALUE, filled(3, 32), Long.MAX_VALUE, filled(4, 32),
                    filled(5, 32), List.of(message), filled(6, 32), newView, FinalityCert.empty());
            assertThat((long) AppBlockCodec.serialize(block).length).as("n = %d", members)
                    .isLessThanOrEqualTo(AppChainEngine.freshProposalMaxBytes(config.proposalMaxBytes(), members));
        }
    }

    /** The re-proposal is canonical, embeds the origin block item and keeps it byte-identical. */
    @Test
    void reproposalIsCanonicalAndBounded() {
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 7, filled(1, 32), 0, filled(2, 32), 0,
                new byte[0], 1_000, AppBlockCodec.messagesRoot(List.of()), filled(3, 32), List.of(), filled(4, 32),
                new byte[0], FinalityCert.empty());
        byte[] blockBytes = AppBlockCodec.serialize(block);
        byte[] encoded = CertifiedConsensusCodec.encodeRepropose(3, new byte[]{1, 2}, blockBytes);
        assertThat(HexFormat.of().formatHex(encoded)).startsWith("8303420102" + HexFormat.of().formatHex(blockBytes)
                .substring(0, 4));
        CertifiedConsensusCodec.Repropose decoded = CertifiedConsensusCodec.decodeRepropose(encoded, encoded.length,
                blockBytes.length);
        assertThat(decoded.targetView()).isEqualTo(3);
        assertThat(decoded.justification()).containsExactly(1, 2);
        assertThat(decoded.blockBytes()).isEqualTo(blockBytes);
        assertThat(AppBlockCodec.blockHash(decoded.block())).isEqualTo(AppBlockCodec.blockHash(block));

        assertThatThrownBy(() -> CertifiedConsensusCodec.decodeRepropose(encoded, encoded.length - 1,
                blockBytes.length)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CertifiedConsensusCodec.decodeRepropose(encoded, encoded.length,
                blockBytes.length - 1)).isInstanceOf(IllegalArgumentException.class);
        byte[] viewZero = encoded.clone();
        viewZero[1] = 0x00;
        assertThatThrownBy(() -> CertifiedConsensusCodec.decodeRepropose(viewZero, encoded.length, blockBytes.length))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] fourItems = encoded.clone();
        fourItems[0] = (byte) 0x84;
        assertThatThrownBy(() -> CertifiedConsensusCodec.decodeRepropose(fourItems, encoded.length,
                blockBytes.length)).isInstanceOf(IllegalArgumentException.class);
        byte[] nonShortest = new byte[encoded.length + 1];
        nonShortest[0] = (byte) 0x83;
        nonShortest[1] = 0x18;
        nonShortest[2] = 0x03;
        System.arraycopy(encoded, 2, nonShortest, 3, encoded.length - 2);
        assertThatThrownBy(() -> CertifiedConsensusCodec.decodeRepropose(nonShortest, nonShortest.length,
                blockBytes.length)).isInstanceOf(IllegalArgumentException.class);
        AppBlock certified = block.withCert(FinalityCert.of(0, 0,
                List.of(new FinalityCert.Signature(filled(5, 32), filled(6, 64)))));
        byte[] withCert = CertifiedConsensusCodec.encodeRepropose(3, new byte[]{1, 2},
                AppBlockCodec.serialize(certified));
        assertThat(CertifiedConsensusCodec.decodeRepropose(withCert, withCert.length, withCert.length)
                .block().cert().signatures()).as("the engine refuses a certificate in a proposal profile").hasSize(1);
    }

    /** T10. Creating a chain whose fresh proposals cannot hold one maximal message refuses to start. */
    @Test
    void creatingAChainThatBreaksTheFloorRefusesToStart() {
        AppChainConfig config = config(30_000, 16_384, 1);
        assertThat(AppChainEngine.reserveFloorViolation(config, 1)).isNotNull();
        AppLedgerRuntime runtime = runtime(config, "broken");
        try {
            assertThatThrownBy(runtime::start).hasStackTraceContaining("REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET");
        } finally {
            runtime.close();
        }
    }

    /** T10. A direct admin membership change that would break the floor is refused before it persists. */
    @Test
    void adminMemberAddThatWouldBreakTheFloorIsRefused() {
        AppChainConfig probe = config(30_000, 1_024, 1);
        long blockBytes = 20_000;
        while (AppChainEngine.reserveFloorViolation(probe, 1) != null
                || AppChainEngine.reserveFloorViolation(probe, 2) == null) {
            blockBytes += 128;
            probe = config(blockBytes, 1_024, 1);
        }
        AppLedgerRuntime runtime = runtime(probe, "admin");
        try {
            runtime.start();
            String newcomer = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(filled(42, 32)));
            assertThatThrownBy(() -> runtime.addMember(newcomer, 2))
                    .isInstanceOfSatisfying(MembershipChangeRejectedException.class, refused ->
                            assertThat(refused.code()).isEqualTo(
                                    MembershipChangeRejectedException.REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET));
            assertThat(runtime.members()).hasSize(1);
        } finally {
            runtime.close();
        }
    }

    private AppLedgerRuntime runtime(AppChainConfig config, String name) {
        return new AppLedgerRuntime(config, 424242, null, null, directory.resolve(name).toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    /** A one-member standalone chain; {@code members} only sizes nothing here but documents the probe. */
    private static AppChainConfig config(long blockBytes, int maxMessageBytes, int members) {
        byte[] seed = filled(73, 32);
        String member = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .threshold(1)
                .maxMessageBytes(maxMessageBytes)
                .blockMaxBytes(blockBytes)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
    }

    private static AppMessage maximalMessage(int bodyBytes) {
        byte[] body = new byte[bodyBytes];
        byte[] sender = filled(7, 32);
        return AppMessage.builder().version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, "t".repeat(AppChainConfig.MAX_TOPIC_BYTES), sender,
                        Long.MAX_VALUE, Long.MAX_VALUE, body))
                .chainId(CHAIN).topic("t".repeat(AppChainConfig.MAX_TOPIC_BYTES)).sender(sender)
                .senderSeq(Long.MAX_VALUE).expiresAt(Long.MAX_VALUE).body(body)
                .authScheme(AuthScheme.ED25519.getValue()).authProof(filled(8, 64)).build();
    }

    private static byte[] key(int index) {
        byte[] key = new byte[32];
        key[0] = (byte) index;
        key[31] = 1;
        return key;
    }

    private static byte[] filled(int value, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
