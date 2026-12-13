package org.yanoproject.x.framework.api.appchain.transition;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.FinalityCert;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AfterCommitEventsTest {
    private static final AfterCommitEvents.Subscription SUBSCRIBED =
            new AfterCommitEvents.Subscription(Set.of("deposit.recorded.v1"), 7);
    private static final AfterCommitEvents.Origin ORIGIN = new AfterCommitEvents.Origin(new byte[]{1, 2}, 5, 3);

    @Test
    void unsubscribedEventsAreNeverWritten() {
        Memory store = new Memory();
        assertThat(AfterCommitEvents.offer(store, null, "deposit.recorded.v1", payload(1), ORIGIN)).isEmpty();
        assertThat(AfterCommitEvents.offer(store, SUBSCRIBED, "payout.confirmed.v1", payload(1), ORIGIN)).isEmpty();
        assertThat(store.values).isEmpty();
    }

    @Test
    void entriesAreDenseAndCarryIdOriginAndGeneration() {
        Memory store = new Memory();
        var first = AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", payload(1), ORIGIN).orElseThrow();
        var second = AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", payload(2), ORIGIN)
                .orElseThrow();
        assertThat(first.eventId()).isZero();
        assertThat(second.eventId()).isEqualTo(1);
        assertThat(store.values).containsKeys(hex(AfterCommitEvents.headerKey()),
                hex(AfterCommitEvents.slotKey(0)), hex(AfterCommitEvents.slotKey(1)));
        var head = AfterCommitEvents.peek(store).orElseThrow();
        assertThat(head.eventId()).isZero();
        assertThat(head.workflowGeneration()).isEqualTo(7);
        assertThat(head.origin().sender()).containsExactly(1, 2);
        assertThat(head.origin().height()).isEqualTo(5);
        assertThat(head.origin().index()).isEqualTo(3);
        assertThat(TransitionScalars.decode(head.payload())).containsEntry("n", 1L);
        AfterCommitEvents.remove(store, head);
        assertThat(store.values).doesNotContainKey(hex(AfterCommitEvents.slotKey(0)));
        assertThat(AfterCommitEvents.header(store)).isEqualTo(new AfterCommitEvents.Header(1, 2, 1, 0, -1));
        assertThat(AfterCommitEvents.peek(store).orElseThrow().eventId()).isEqualTo(1);
        assertThatThrownBy(() -> AfterCommitEvents.remove(store, head)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFullQueueDropsWithoutThrowingAndRecordsTheDroppedId() {
        Memory store = new Memory();
        for (int index = 0; index < AfterCommitEvents.CAPACITY; index++) {
            assertThat(AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", payload(index), ORIGIN))
                    .isPresent();
        }
        assertThat(AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", payload(0), ORIGIN)).isEmpty();
        assertThat(AfterCommitEvents.header(store)).isEqualTo(
                new AfterCommitEvents.Header(0, 4096, 4096, 1, 4096));
        // The slot of position 4096 is slot 0 again: a dropped event never overwrote the head.
        assertThat(AfterCommitEvents.peek(store).orElseThrow().eventId()).isZero();
        AfterCommitEvents.remove(store, AfterCommitEvents.peek(store).orElseThrow());
        var next = AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", payload(9), ORIGIN)
                .orElseThrow();
        assertThat(next.eventId()).isEqualTo(4097);
        assertThat(AfterCommitEvents.slotKey(4096)).isEqualTo(AfterCommitEvents.slotKey(0));
    }

    @Test
    void anUnencodableEventIsDroppedNotThrown() {
        Memory store = new Memory();
        byte[] huge = new byte[AfterCommitEvents.MAX_EVENT_PAYLOAD_BYTES + 1];
        assertThat(AfterCommitEvents.offer(store, SUBSCRIBED, "deposit.recorded.v1", huge, ORIGIN)).isEmpty();
        assertThat(AfterCommitEvents.header(store).overflow()).isEqualTo(1);
        assertThat(AfterCommitEvents.header(store).lastDroppedId()).isZero();
    }

    @Test
    void reservedKeysAreTheQueueNamespace() {
        assertThat(AfterCommitEvents.reserved(AfterCommitEvents.headerKey())).isTrue();
        assertThat(AfterCommitEvents.reserved(AfterCommitEvents.slotKey(3))).isTrue();
        assertThat(AfterCommitEvents.reserved("~afte".getBytes(StandardCharsets.US_ASCII))).isFalse();
        assertThat(AfterCommitEvents.reserved("ap/x".getBytes(StandardCharsets.US_ASCII))).isFalse();
    }

    @Test
    void theExecutionContextCarriesSubscriptionsOnlyWhereSet() {
        AppBlock block = new AppBlock(1, "chain", 1, new byte[32], 0, new byte[0], 1, new byte[32], new byte[32],
                List.of(), new byte[32], FinalityCert.empty());
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block);
        assertThat(context.afterCommitSubscription()).isEmpty();
        AppBlockExecutionContext subscribed = context.routeToMessageIndexes(List.of())
                .withAfterCommitSubscription(SUBSCRIBED);
        assertThat(subscribed.afterCommitSubscription()).contains(SUBSCRIBED);
        assertThat(subscribed.routeToMessageIndexes(List.of()).afterCommitSubscription()).isEmpty();
        assertThatThrownBy(() -> new AfterCommitEvents.Subscription(Set.of(), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] payload(long value) {
        return TransitionScalars.encode(Map.of("n", value));
    }

    private static String hex(byte[] key) {
        return HexFormat.of().formatHex(key);
    }

    private static final class Memory implements AfterCommitEvents.Store {
        final Map<String, byte[]> values = new TreeMap<>();
        @Override public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(hex(key))).map(byte[]::clone);
        }
        @Override public void put(byte[] key, byte[] value) { values.put(hex(key), value.clone()); }
        @Override public void delete(byte[] key) { values.remove(hex(key)); }
    }
}
