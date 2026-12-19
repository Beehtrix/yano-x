package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The inbox's exit-mode rule off chain (carrier-token provenance): the thread is exactly one token of the thread
 * policy, at the enterprise script address whose hash is that token's name.
 */
class ForcedRequestsThreadTest {
    private static final byte[] POLICY = PayoutWorld.filled(28, 0x72);
    private static final byte[] THREAD = PayoutWorld.filled(28, 0x73);

    private static ResolvedOutput output(byte[] address, AssetId... tokens) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        for (AssetId token : tokens) assets.put(token, BigInteger.ONE);
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.of(PayoutWorld.filled(32, 0x64)), 0), address,
                BigInteger.valueOf(2_000_000), assets, Optional.empty(), Optional.empty());
    }

    @Test
    void theThreadIsOneTokenAtTheScriptItsNameNames() {
        byte[] threadAddress = PayoutWorld.cat(new byte[] {0x70}, THREAD);
        assertThat(ForcedRequests.isThread(output(threadAddress, AssetId.of(POLICY, THREAD)), POLICY)).isTrue();
        // Two tokens of the thread policy.
        assertThat(ForcedRequests.isThread(output(threadAddress, AssetId.of(POLICY, THREAD),
                AssetId.of(POLICY, PayoutWorld.filled(28, 0x7f))), POLICY)).isFalse();
        // The wrong name, or the empty name, at the thread address.
        assertThat(ForcedRequests.isThread(output(threadAddress, AssetId.of(POLICY, PayoutWorld.filled(28, 0x5a))),
                POLICY)).isFalse();
        assertThat(ForcedRequests.isThread(output(threadAddress, AssetId.of(POLICY, new byte[0])), POLICY))
                .isFalse();
        // The right name at a key address, or at the script with a stake part.
        assertThat(ForcedRequests.isThread(output(PayoutWorld.cat(new byte[] {0x60}, THREAD),
                AssetId.of(POLICY, THREAD)), POLICY)).isFalse();
        assertThat(ForcedRequests.isThread(output(PayoutWorld.cat(new byte[] {0x10}, THREAD,
                PayoutWorld.filled(28, 0x99)), AssetId.of(POLICY, THREAD)), POLICY)).isFalse();
        // No token of the policy.
        assertThat(ForcedRequests.isThread(output(threadAddress), POLICY)).isFalse();
    }
}
