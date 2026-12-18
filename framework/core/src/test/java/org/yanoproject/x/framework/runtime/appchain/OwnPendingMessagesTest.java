package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 008.1.1 I1.2b: own accepted messages, their orphans, aliases and tombstones. */
class OwnPendingMessagesTest {
    private static final long NOW = 1_000_000;

    @Test
    void orphansAreTheTrackedMessagesAtOrBelowTheFloorLowestFirst() {
        OwnPendingMessages pending = new OwnPendingMessages(16, 3);
        AppMessage first = message(10, "a", NOW + 60);
        AppMessage second = message(11, "b", NOW + 60);
        AppMessage third = message(12, "c", NOW + 60);
        List.of(third, first, second).forEach(message -> pending.track(message, null));

        assertThat(pending.atOrBelow(11, 10)).extracting(OwnPendingMessages.Pending::message)
                .containsExactly(first, second);
        assertThat(pending.atOrBelow(11, 1)).extracting(OwnPendingMessages.Pending::message)
                .as("bounded per call").containsExactly(first);

        pending.finalized(List.of(first));
        assertThat(pending.atOrBelow(12, 10)).extracting(OwnPendingMessages.Pending::message)
                .containsExactly(second, third);
    }

    @Test
    void resequencingReplacesTheEntryAndAliasesTheOldIdPastExpiry() {
        OwnPendingMessages pending = new OwnPendingMessages(16, 3);
        AppMessage orphan = message(10, "a", NOW + 60);
        AppMessage again = message(20, "a", NOW + 60);
        AppMessage thirdTime = message(30, "a", NOW + 60);
        pending.track(orphan, null);

        pending.track(again, orphan);
        assertThat(pending.isPending(orphan.getMessageIdHex())).as("never both copies").isFalse();
        assertThat(pending.isPending(again.getMessageIdHex())).isTrue();
        assertThat(pending.currentId(orphan.getMessageIdHex())).isEqualTo(again.getMessageIdHex());
        assertThat(pending.atOrBelow(20, 10)).singleElement()
                .satisfies(entry -> assertThat(entry.resequenced()).isEqualTo(1));

        pending.track(thirdTime, again);
        assertThat(pending.currentId(orphan.getMessageIdHex())).as("alias chain followed")
                .isEqualTo(thirdTime.getMessageIdHex());
        assertThat(pending.atOrBelow(30, 10)).singleElement()
                .satisfies(entry -> assertThat(entry.resequenced()).isEqualTo(2));
        assertThat(pending.pendingCount()).isEqualTo(1);

        assertThat(pending.sweepExpired(NOW + 61)).isEqualTo(1);
        assertThat(pending.pendingCount()).isZero();
        assertThat(pending.aliasCount()).as("the copy may have been finalized: its old ids keep resolving")
                .isEqualTo(2);
        assertThat(pending.lookup(orphan.getMessageIdHex())).isEqualTo(new OwnPendingMessages.Lookup(
                OwnPendingMessages.State.RESEQUENCED, thirdTime.getMessageIdHex()));
    }

    @Test
    void droppedStaleIsRememberedPastExpiryAndDrainForgetsPendingOnly() {
        OwnPendingMessages pending = new OwnPendingMessages(16, 3);
        AppMessage stale = message(10, "a", NOW + 30);
        AppMessage live = message(11, "b", NOW + 30);
        AppMessage replaced = message(12, "c", NOW + 30);
        pending.track(stale, null);
        pending.track(live, null);
        pending.track(message(13, "c", NOW + 30), null);
        pending.track(replaced, null);

        pending.dropStale(stale);
        assertThat(pending.isPending(stale.getMessageIdHex())).isFalse();
        assertThat(pending.isDroppedStale(stale.getMessageIdHex())).isTrue();

        assertThat(pending.clearPending()).isEqualTo(3);
        assertThat(pending.isPending(live.getMessageIdHex())).isFalse();
        assertThat(pending.isDroppedStale(stale.getMessageIdHex())).isTrue();

        assertThat(pending.sweepExpired(NOW + 31)).isZero();
        assertThat(pending.isDroppedStale(stale.getMessageIdHex())).as("kept until the bound evicts it").isTrue();
    }

    /** Codex 1: a full tracker never evicts; a replacement reuses its predecessor's slot. */
    @Test
    void fullTrackerNeverEvictsAndAReplacementReusesItsSlot() {
        OwnPendingMessages pending = new OwnPendingMessages(2, 3);
        AppMessage oldest = message(1, "a", NOW + 60);
        pending.track(oldest, null);
        pending.track(message(2, "b", NOW + 60), null);
        assertThat(pending.hasRoom()).isFalse();
        assertThat(pending.isPending(oldest.getMessageIdHex())).isTrue();
        pending.track(message(3, "a", NOW + 60), oldest);
        assertThat(pending.pendingCount()).isEqualTo(2);
    }

    /** Codex 9: alias, tombstone and pending state come from one lookup. */
    @Test
    void lookupReportsPendingResequencedAndDroppedStaleInOneStep() {
        OwnPendingMessages pending = new OwnPendingMessages(16, 3);
        AppMessage first = message(1, "a", NOW + 60);
        AppMessage again = message(2, "a", NOW + 60);
        pending.track(first, null);
        assertThat(pending.lookup(first.getMessageIdHex()))
                .isEqualTo(new OwnPendingMessages.Lookup(OwnPendingMessages.State.PENDING, first.getMessageIdHex()));
        pending.track(again, first);
        assertThat(pending.lookup(first.getMessageIdHex())).isEqualTo(new OwnPendingMessages.Lookup(
                OwnPendingMessages.State.RESEQUENCED, again.getMessageIdHex()));
        pending.dropStale(again);
        assertThat(pending.lookup(first.getMessageIdHex())).isEqualTo(new OwnPendingMessages.Lookup(
                OwnPendingMessages.State.DROPPED_STALE, again.getMessageIdHex()));
        assertThat(pending.lookup("00".repeat(32))).isNull();
    }

    /** Codex 6: a drained (no longer tracked) id never comes back as a tombstone. */
    @Test
    void dropStaleOfADrainedIdLeavesNoTombstone() {
        OwnPendingMessages pending = new OwnPendingMessages(4, 3);
        AppMessage drained = message(1, "a", NOW + 60);
        pending.track(drained, null);
        pending.clearPending();
        pending.dropStale(drained);
        assertThat(pending.isDroppedStale(drained.getMessageIdHex())).isFalse();
        assertThat(pending.lookup(drained.getMessageIdHex())).isNull();
    }

    /** Codex 4: aliases and tombstones are bounded at capacity x attempts; past it the oldest goes first. */
    @Test
    void aliasesAndTombstonesAreBoundedAtCapacityTimesAttempts() {
        OwnPendingMessages pending = new OwnPendingMessages(1, 2); // bound 2
        List<AppMessage> originals = new java.util.ArrayList<>();
        List<AppMessage> replacements = new java.util.ArrayList<>();
        for (int index = 0; index < 3; index++) {
            AppMessage original = message(10 + index, "m" + index, NOW + 60);
            AppMessage replacement = message(100 + index, "m" + index, NOW + 60);
            originals.add(original);
            replacements.add(replacement);
            pending.track(original, null);
            pending.track(replacement, original);
            pending.dropStale(replacement);
        }
        assertThat(pending.aliasCount()).isEqualTo(2);
        assertThat(pending.droppedStaleCount()).isEqualTo(2);
        assertThat(pending.currentId(originals.getFirst().getMessageIdHex()))
                .as("the oldest alias went first").isEqualTo(originals.getFirst().getMessageIdHex());
        assertThat(pending.isDroppedStale(replacements.getFirst().getMessageIdHex())).isFalse();
        assertThat(pending.lookup(originals.getLast().getMessageIdHex())).isEqualTo(new OwnPendingMessages.Lookup(
                OwnPendingMessages.State.DROPPED_STALE, replacements.getLast().getMessageIdHex()));
    }

    /** Codex 4: aliases are bounded at capacity x attempts, not at the pending capacity. */
    @Test
    void aliasesOutliveThePendingCapacity() {
        OwnPendingMessages pending = new OwnPendingMessages(1, 3);
        List<AppMessage> originals = new java.util.ArrayList<>();
        for (int index = 0; index < 3; index++) {
            AppMessage original = message(10 + index, "m" + index, NOW + 60);
            originals.add(original);
            pending.track(original, null);
            pending.track(message(100 + index, "m" + index, NOW + 60), original);
            pending.forget(pending.atOrBelow(Long.MAX_VALUE, 1).getFirst().message().getMessageIdHex());
        }
        assertThat(pending.aliasCount()).isEqualTo(3);
        assertThat(pending.lookup(originals.getFirst().getMessageIdHex())).isNotNull();
    }

    /**
     * Re-offer: only messages already tracked at the previous call (pending a full tick), above the floor, lowest seq
     * first and bounded; the first call only marks.
     */
    @Test
    void reofferableAreTheMessagesPendingAFullTickAboveTheFloor() {
        OwnPendingMessages pending = new OwnPendingMessages(16, 3);
        assertThat(pending.reofferable(0, 10)).as("nothing tracked: nothing, no mark").isEmpty();
        AppMessage first = message(10, "a", NOW + 60);
        AppMessage second = message(11, "b", NOW + 60);
        AppMessage third = message(12, "c", NOW + 60);
        List.of(third, first, second).forEach(message -> pending.track(message, null));

        assertThat(pending.reofferable(0, 10)).as("the first call only marks").isEmpty();
        AppMessage later = message(13, "d", NOW + 60);
        pending.track(later, null);

        assertThat(pending.reofferable(0, 10)).as("tracked before the previous call, lowest seq first")
                .containsExactly(first, second, third);
        assertThat(pending.reofferable(10, 10)).as("at or below the floor excluded; the later one now included")
                .containsExactly(second, third, later);
        assertThat(pending.reofferable(10, 2)).as("bounded per call").containsExactly(second, third);
        assertThat(pending.reofferable(13, 10)).as("all at or below the floor").isEmpty();

        pending.finalized(List.of(first, second, third, later));
        assertThat(pending.reofferable(0, 10)).as("settled: nothing").isEmpty();
        AppMessage again = message(14, "e", NOW + 60);
        pending.track(again, null);
        assertThat(pending.reofferable(0, 10)).as("tracked after the last mark: not yet").isEmpty();
        assertThat(pending.reofferable(0, 10)).containsExactly(again);
    }

    private static AppMessage message(long seq, String body, long expiresAt) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] sender = new byte[32];
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId("own-chain", "t", sender, seq, expiresAt, bytes))
                .chainId("own-chain").topic("t").sender(sender).senderSeq(seq)
                .expiresAt(expiresAt).body(bytes).authScheme(0).authProof(new byte[64]).build();
    }
}
