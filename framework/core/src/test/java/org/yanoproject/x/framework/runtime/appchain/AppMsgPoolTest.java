package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AppMsgPoolTest {

    /** A message the proposer cannot include yet stays pooled and does not crowd out later ones. */
    @Test
    void unselectableMessagesStayPooledWithoutBlockingTheQueue() {
        AppMsgPool pool = new AppMsgPool(16);
        List<AppMessage> waiting = List.of(message(1, "joiner-1"), message(2, "joiner-2"));
        AppMessage ready = message(3, "member");
        waiting.forEach(pool::add);
        pool.add(ready);

        List<AppMessage> drained = pool.drainCandidates(2, Long.MAX_VALUE,
                candidate -> !waiting.contains(candidate));

        assertThat(drained).containsExactly(ready);
        assertThat(pool.size()).isEqualTo(3);
    }

    /** ADR 008.1.1 I1.2b: a local submission stops at its soft limit; a relayed copy may fill the pool. */
    @Test
    void softLimitRefusesBelowCapacityWhileTheDefaultLimitFillsThePool() {
        AppMsgPool pool = new AppMsgPool(4);
        for (int seq = 1; seq <= 3; seq++) {
            assertThat(pool.add(message(seq, "local-" + seq), 3)).isEqualTo(AppMsgPool.AddResult.ADDED);
        }
        assertThat(pool.add(message(4, "local-4"), 3)).isEqualTo(AppMsgPool.AddResult.FULL);
        assertThat(pool.add(message(5, "relayed"))).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.add(message(6, "relayed-2"))).isEqualTo(AppMsgPool.AddResult.FULL);
        assertThat(pool.add(message(7, "over-capacity"), 100)).as("a limit never exceeds the capacity")
                .isEqualTo(AppMsgPool.AddResult.FULL);
    }

    /** ADR 008.1.1 I1.2b: at commit, entries at or below the block's highest seq leave the pool; others stay. */
    @Test
    void commitFloorsDropsOnlyStaleSeqsOfTheBlockSenders() {
        AppMsgPool pool = new AppMsgPool(16);
        byte[] other = new byte[32];
        other[0] = 7;
        AppMessage stale = message(5, "stale");
        AppMessage atFloor = message(6, "at-floor");
        AppMessage live = message(7, "live");
        AppMessage otherSender = message(other, 3, "other");
        List.of(stale, atFloor, live, otherSender).forEach(pool::add);

        List<AppMessage> removed = pool.commitFloors(Map.of(ByteBuffer.wrap(new byte[32]), 6L));

        assertThat(removed).containsExactly(stale, atFloor);
        assertThat(pool.contains(live.getMessageIdHex())).isTrue();
        assertThat(pool.contains(otherSender.getMessageIdHex())).as("its floor did not move").isTrue();
        assertThat(pool.commitFloors(Map.of())).isEmpty();
    }

    /**
     * F2: the floor check and the insert are one step, against the higher of the floor read before and the cached
     * floor a commit raised meanwhile, so a stale copy cannot be pooled just after the purge.
     */
    @Test
    void addAboveFloorRefusesSeqsAtOrBelowTheKnownOrCachedFloor() {
        AppMsgPool pool = new AppMsgPool(16);
        byte[] sender = new byte[32];
        assertThat(pool.cachedFloor(sender)).isEmpty();
        pool.rememberFloor(sender, 4);
        pool.rememberFloor(sender, 2);
        assertThat(pool.cachedFloor(sender)).hasValue(4);
        assertThat(pool.addAboveFloor(message(4, "at-cached"), 0)).isEqualTo(AppMsgPool.AddResult.STALE);
        assertThat(pool.addAboveFloor(message(5, "at-known"), 5)).isEqualTo(AppMsgPool.AddResult.STALE);

        // A commit raises the floor after the reader saw 4: the insert still sees the raised floor.
        pool.commitFloors(Map.of(ByteBuffer.wrap(new byte[32]), 9L));
        assertThat(pool.addAboveFloor(message(8, "below-raised"), 4)).isEqualTo(AppMsgPool.AddResult.STALE);
        assertThat(pool.addAboveFloor(message(10, "live"), 4)).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.size()).isEqualTo(1);
    }

    /** Codex 3: a commit raises only cached floors; on a miss the durable floor is read later, never undercut. */
    @Test
    void commitFloorsRaisesOnlyCachedFloors() {
        AppMsgPool pool = new AppMsgPool(16);
        byte[] cachedSender = new byte[32];
        byte[] uncachedSender = new byte[32];
        uncachedSender[0] = 9;
        pool.rememberFloor(cachedSender, 100);
        AppMessage stale = message(uncachedSender, 3, "stale");
        pool.add(stale);

        List<AppMessage> removed = pool.commitFloors(Map.of(ByteBuffer.wrap(cachedSender.clone()), 50L,
                ByteBuffer.wrap(uncachedSender.clone()), 5L));

        assertThat(pool.cachedFloor(cachedSender)).as("a lower block never lowers it").hasValue(100);
        assertThat(pool.cachedFloor(uncachedSender)).as("a miss stays a miss").isEmpty();
        assertThat(removed).as("the block's own seq still purges").containsExactly(stale);
        pool.clearFloors();
        assertThat(pool.cachedFloor(cachedSender)).isEmpty();
    }

    private static AppMessage message(long seq, String body) {
        return message(new byte[32], seq, body);
    }

    private static AppMessage message(byte[] sender, long seq, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId("pool-chain", "t", sender, seq, expiresAt, bytes))
                .chainId("pool-chain").topic("t").sender(sender).senderSeq(seq)
                .expiresAt(expiresAt).body(bytes).authScheme(0).authProof(new byte[64]).build();
    }
}
