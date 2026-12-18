package org.yanoproject.x.framework.cardano;
import org.yanoproject.x.framework.cardano.AppChainSubsystem;


import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.MembershipChangeRejectedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-006 E4.5: staged member-key rotation — add, re-threshold, retire — with
 * guard rails, and the rotated state persisting across a restart (override
 * wins over the static config).
 */
@Timeout(60)
class AppChainKeyRotationTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainKeyRotationTest.class);
    private static final byte[] KEY_A = seed(211);
    private static final byte[] KEY_B = seed(212);
    private static final byte[] KEY_C = seed(213);

    @TempDir
    Path tempDir;

    private AppChainSubsystem node;

    @AfterEach
    void tearDown() {
        if (node != null) node.close();
    }

    @Test
    void stagedRotation_guards_andPersistsAcrossRestart() throws Exception {
        String pubA = pub(KEY_A);
        String pubB = pub(KEY_B);
        String pubC = pub(KEY_C);

        AppChainConfig config = AppChainConfig.builder("rotate-chain")
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(Set.of(pubA))
                .proposerKeyHex(pubA)
                .threshold(1)
                .blockIntervalMs(300)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        node = new AppChainSubsystem(config, 42, null, null,
                tempDir.resolve("ledger").toString(), null, log);
        node.start();

        // Chain still works before/after rotation
        String id1 = node.submit("t", "before".getBytes(StandardCharsets.UTF_8));
        awaitTrue("pre-rotation finalized",
                () -> node.messageHeight(HexUtil.decodeHexString(id1)).isPresent());

        assertThat(node.members()).containsExactly(pubA);
        assertThat(node.effectiveThreshold()).isEqualTo(1);

        // Every epoch must certify blocks (2t - n > f, t <= n - f; f = 0): 1-of-1 cannot take B at threshold 1,
        // and the refused change leaves the membership as it was.
        assertThatThrownBy(() -> node.addMember(pubB, 0))
                .isInstanceOfSatisfying(MembershipChangeRejectedException.class, refused ->
                        assertThat(refused.code()).isEqualTo(MembershipChangeRejectedException.QUORUM_INVALID));
        assertThat(node.members()).containsExactly(pubA);

        // Stage 1: add B with its threshold in the same epoch (2-of-2), then C (2-of-3; C is idempotent)
        node.addMember(pubB, 2);
        node.addMember(pubC, 0);
        node.addMember(pubC, 0);
        node.addMember(pubC, 2);
        assertThat(node.members()).containsExactlyInAnyOrder(pubA, pubB, pubC);
        assertThat(node.effectiveThreshold()).isEqualTo(2);
        // An existing member with a different threshold is refused; the threshold has its own call.
        assertThatThrownBy(() -> node.addMember(pubC, 3))
                .isInstanceOfSatisfying(MembershipChangeRejectedException.class, refused ->
                        assertThat(refused.code()).isEqualTo(MembershipChangeRejectedException.ALREADY_MEMBER));
        // The threshold is bounded by the member count after the add: 5-of-4 is refused.
        assertThatThrownBy(() -> node.addMember(pub(seed(215)), 5))
                .isInstanceOfSatisfying(MembershipChangeRejectedException.class, refused ->
                        assertThat(refused.code()).isEqualTo(MembershipChangeRejectedException.QUORUM_INVALID));
        assertThat(node.members()).hasSize(3);

        // Stage 2: re-threshold within the valid range only
        node.setThreshold(3);
        assertThat(node.effectiveThreshold()).isEqualTo(3);
        node.setThreshold(2);
        assertThatThrownBy(() -> node.setThreshold(1))
                .isInstanceOf(MembershipChangeRejectedException.class);
        assertThatThrownBy(() -> node.setThreshold(4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> node.setThreshold(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> node.addMember(pub(seed(214)), 0))
                .isInstanceOf(MembershipChangeRejectedException.class)
                .hasMessageContaining("2-of-4");
        assertThat(node.effectiveThreshold()).isEqualTo(2);

        // Guard: can't remove the proposer
        assertThatThrownBy(() -> node.removeMember(pubA, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("proposer");
        // Guard: can't drop below threshold (3 members, threshold 2 → removing ok;
        // then removing another would leave a 2-of-1, refused by the quorum rule).
        // Whitespace/case variants normalize like addMember (ADR 008.1 I1.4).
        node.removeMember("  " + pubB.toUpperCase(java.util.Locale.ROOT) + "  ", 0);
        assertThat(node.members()).containsExactlyInAnyOrder(pubA, pubC);
        assertThatThrownBy(() -> node.removeMember(pubC, 0))
                .isInstanceOfSatisfying(MembershipChangeRejectedException.class, refused ->
                        assertThat(refused.code()).isEqualTo(MembershipChangeRejectedException.QUORUM_INVALID));
        // Guard: unknown member
        assertThatThrownBy(() -> node.removeMember(pubB, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Not a member");
        // Guard: malformed key rejected with the same validation as addMember
        assertThatThrownBy(() -> node.removeMember("zz11", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32-byte hex");

        // Back to a one-member setup in one call (2-of-2 → 1-of-1) and prove the chain still runs.
        node.removeMember(pubC, 1);
        assertThat(node.members()).containsExactly(pubA);
        String id2 = node.submit("t", "after".getBytes(StandardCharsets.UTF_8));
        awaitTrue("post-rotation finalized",
                () -> node.messageHeight(HexUtil.decodeHexString(id2)).isPresent());

        // status reflects the rotated group
        assertThat(node.status().get("members")).isEqualTo(1);
        assertThat(node.status().get("threshold")).isEqualTo(1);

        // Restart: the rotated override (A @ threshold 1) wins over the
        // last multi-member epoch.
        // close(), not stop(): stop() hands the ledger close to the deferred
        // shutdown stage, and its restart guard only fences the *same*
        // instance. A replacement subsystem on the same path would otherwise
        // race the still-pending RocksDB close and fail on the LOCK file.
        node.close();
        node = new AppChainSubsystem(config, 42, null, null,
                tempDir.resolve("ledger").toString(), null, log);
        node.start();
        assertThat(node.members()).containsExactly(pubA);
        assertThat(node.effectiveThreshold()).isEqualTo(1);

        // And it still finalizes after the restart
        String id3 = node.submit("t", "post-restart".getBytes(StandardCharsets.UTF_8));
        awaitTrue("post-restart finalized",
                () -> node.messageHeight(HexUtil.decodeHexString(id3)).isPresent());
    }

    private static String pub(byte[] key) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(key));
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }
}
