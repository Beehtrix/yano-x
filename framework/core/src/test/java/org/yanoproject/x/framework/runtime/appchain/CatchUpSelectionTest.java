package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The catch-up tick's peer selection: the next peer after a request that did not move the tip (C4). */
class CatchUpSelectionTest {

    @Test
    void aRequestThatDidNotMoveTheTipMovesTheNextRequestToTheNextPeer() {
        Link first = new Link("first");
        Link second = new Link("second");
        AppLedgerRuntime.CatchUpSelection selection = new AppLedgerRuntime.CatchUpSelection();

        assertThat(selection.request(List.of(first, second), 5, "chain")).isSameAs(first);
        selection.replied(selection.inFlight("first"));
        assertThat(selection.request(List.of(first, second), 5, "chain")).as("the tip did not move")
                .isSameAs(second);

        assertThat(first.requests).containsExactly(6L);
        assertThat(second.requests).containsExactly(6L);
    }

    @Test
    void aRequestThatMovedTheTipStaysOnTheSamePeer() {
        Link first = new Link("first");
        Link second = new Link("second");
        AppLedgerRuntime.CatchUpSelection selection = new AppLedgerRuntime.CatchUpSelection();

        assertThat(selection.request(List.of(first, second), 5, "chain")).isSameAs(first);
        selection.replied(selection.inFlight("first"));
        assertThat(selection.request(List.of(first, second), 9, "chain")).as("the tip moved").isSameAs(first);

        assertThat(first.requests).containsExactly(6L, 10L);
        assertThat(second.requests).isEmpty();
    }

    /** One request in flight: the next waits for its reply, or for the reply wait to pass without one. */
    @Test
    void anUnansweredRequestHoldsTheNextOneUntilTheReplyWaitPasses() {
        Link first = new Link("first");
        long[] now = {1_000};
        AppLedgerRuntime.CatchUpSelection selection = new AppLedgerRuntime.CatchUpSelection(() -> now[0]);

        assertThat(selection.request(List.of(first), 5, "chain")).isSameAs(first);
        now[0] += AppLedgerRuntime.CatchUpSelection.REPLY_WAIT_MS - 1;
        assertThat(selection.request(List.of(first), 5, "chain")).as("still in flight").isNull();
        now[0] += 1;
        assertThat(selection.request(List.of(first), 5, "chain")).as("no reply in time").isSameAs(first);
        selection.replied(selection.inFlight("first"));
        assertThat(selection.request(List.of(first), 55, "chain")).as("answered").isSameAs(first);

        assertThat(first.requests).containsExactly(6L, 6L, 56L);
    }

    /**
     * A reply that came in time but whose batch was applied after the reply wait passed clears only its own request:
     * a newer request sent meanwhile stays in flight, so no overlapping range is asked for.
     */
    @Test
    void aSlowlyAppliedReplyDoesNotClearANewerRequest() {
        Link first = new Link("first");
        long[] now = {1_000};
        AppLedgerRuntime.CatchUpSelection selection = new AppLedgerRuntime.CatchUpSelection(() -> now[0]);

        assertThat(selection.request(List.of(first), 5, "chain")).isSameAs(first);
        long answered = selection.inFlight("first"); // the reply arrives; its batch is being applied
        now[0] += AppLedgerRuntime.CatchUpSelection.REPLY_WAIT_MS;
        assertThat(selection.request(List.of(first), 5, "chain")).as("the reply wait passed").isSameAs(first);
        long newer = selection.inFlight("first");
        selection.replied(answered); // the slow apply completes
        assertThat(selection.inFlight("first")).as("the newer request is still in flight").isEqualTo(newer);
        assertThat(selection.request(List.of(first), 55, "chain")).as("held by the newer request").isNull();
        selection.replied(newer);
        assertThat(selection.inFlight("first")).isEqualTo(-1);
        assertThat(selection.request(List.of(first), 55, "chain")).as("answered").isSameAs(first);

        assertThat(first.requests).containsExactly(6L, 6L, 56L);
    }

    /**
     * A late reply from the peer of a request that timed out does not clear the newer request to another peer: it
     * answers no request in flight, so the newer one keeps holding the next request back.
     */
    @Test
    void aLateReplyFromThePreviousPeerDoesNotClearTheNewRequest() {
        Link first = new Link("first");
        Link second = new Link("second");
        long[] now = {1_000};
        AppLedgerRuntime.CatchUpSelection selection = new AppLedgerRuntime.CatchUpSelection(() -> now[0]);

        assertThat(selection.request(List.of(first, second), 5, "chain")).isSameAs(first);
        now[0] += AppLedgerRuntime.CatchUpSelection.REPLY_WAIT_MS;
        assertThat(selection.request(List.of(first, second), 5, "chain")).as("first timed out").isSameAs(second);
        long late = selection.inFlight("first"); // first's reply arrives late
        assertThat(late).isEqualTo(-1);
        selection.replied(late);
        assertThat(selection.request(List.of(first, second), 5, "chain")).as("second still in flight").isNull();
        selection.replied(selection.inFlight("second"));
        assertThat(selection.request(List.of(first, second), 5, "chain")).as("second answered").isNotNull();

        assertThat(first.requests).hasSize(2);
        assertThat(second.requests).containsExactly(6L);
    }

    /** A connected link that accepts every request and records its first height. */
    private static final class Link implements AppPeerLink {
        private final String id;
        private final List<Long> requests = new ArrayList<>();

        Link(String id) {
            this.id = id;
        }

        @Override public String peerId() { return id; }
        @Override public boolean isConnected() { return true; }
        @Override public void enqueue(AppMessage message) { }
        @Override public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
            requests.add(fromHeight);
            return true;
        }
        @Override public void ensureConnectedAsync() { }
        @Override public void keepAliveTick() { }
        @Override public void shutdown() { }
        @Override public String transport() { return "test"; }
    }
}
