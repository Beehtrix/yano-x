package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.yanoproject.x.framework.runtime.appchain.PublishedStateChain;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-071 I14: the targets a member co-signs are kept across a restart, and only stored versions are signed. */
class CosignedTargetRetentionTest {
    @TempDir
    Path directory;

    @Test
    void coSignedTargetsAreKeptAcrossARestart() {
        try (PublishedStateChain chain = chain("restart")) {
            ScriptAnchorService service = service(chain.store());
            assertThat(service.holdCosignedTarget(5)).isTrue();
            assertThat(service.holdCosignedTarget(6)).isTrue();

            ScriptAnchorService restarted = service(chain.store());
            assertThat(restarted.inFlightTargetHeights(0)).containsExactly(5, 6);
        }
    }

    @Test
    void aTargetTheStableAnchorPassedLeavesTheRecordWithTheNextOne() {
        try (PublishedStateChain chain = chain("superseded")) {
            ScriptAnchorService service = service(chain.store());
            assertThat(service.holdCosignedTarget(4)).isTrue();
            assertThat(service.inFlightTargetHeights(5)).isEmpty();
            assertThat(service.holdCosignedTarget(6)).isTrue();

            assertThat(service(chain.store()).inFlightTargetHeights(0)).containsExactly(6);
        }
    }

    @Test
    void anAdvanceWhoseVersionIsNoLongerStoredIsNotSigned() {
        try (PublishedStateChain chain = chain("pruned")) {
            chain.pruneBefore(5);
            ScriptAnchorService service = service(chain.store());

            assertThat(service.holdTargetForSigning(3, false)).isFalse();
            assertThat(service.holdTargetForSigning(5, false)).isTrue();
            assertThat(service.holdTargetForSigning(6, false)).isTrue();
        }
    }

    /** A heartbeat anchors no new height: it is signed without its version, and its target is still registered. */
    @Test
    void aHeartbeatIsSignedWhenItsVersionIsNotStored() {
        try (PublishedStateChain chain = chain("heartbeat")) {
            chain.pruneBefore(5);
            ScriptAnchorService service = service(chain.store());

            assertThat(service.holdTargetForSigning(3, true)).isTrue();
            assertThat(service.inFlightTargetHeights(0)).containsExactly(3);
        }
    }

    private PublishedStateChain chain(String name) {
        PublishedStateChain chain = new PublishedStateChain("cosign-chain", directory.resolve(name), new byte[32]);
        for (int height = 1; height <= 6; height++) {
            chain.block(List.of("p:k" + height + "=" + height));
        }
        return chain;
    }

    private static ScriptAnchorService service(AppLedgerStore ledger) {
        return new ScriptAnchorService("cosign-chain", "writer", new AppChainConfig.AnchorConfig(false, "", 0, 0, 0),
                ledger, null, () -> null, height -> ledger.block(height).orElse(null), ledger::tipHeight, null, null,
                Set::of, () -> 1, (topic, body) -> { }, false, 42,
                LoggerFactory.getLogger(CosignedTargetRetentionTest.class));
    }
}
