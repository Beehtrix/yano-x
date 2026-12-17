package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** The newest canonical confirmation rule of the anchor confirmation journal. */
class AnchorConfirmationsTest {

    /** A script-anchor heartbeat re-anchors a height in a new transaction: the latest canonical entry wins. */
    @Test
    void theLatestCanonicalEntryAtAHeightWins() {
        byte[] journal = AnchorConfirmations.encode(List.of(
                entry(3, "a1", 100, true),
                entry(5, "b1", 200, true),
                entry(5, "b2", 300, true)));

        assertThat(tx(AnchorConfirmations.newestConfirmed(journal))).isEqualTo(hex("b2"));
        assertThat(tx(AnchorConfirmations.confirmedAt(journal, 5))).isEqualTo(hex("b2"));
        assertThat(tx(AnchorConfirmations.confirmedAt(journal, 3))).isEqualTo(hex("a1"));
        assertThat(AnchorConfirmations.newestConfirmedHeight(journal)).isEqualTo(5);
    }

    /** With the newest heartbeat orphaned, the earlier canonical entry at that height is the newest. */
    @Test
    void anOrphanedHeartbeatFallsBackToTheEarlierCanonicalEntry() {
        byte[] journal = AnchorConfirmations.encode(List.of(
                entry(3, "a1", 100, true),
                entry(5, "b1", 200, true),
                entry(5, "b2", 300, false)));

        assertThat(tx(AnchorConfirmations.newestConfirmed(journal))).isEqualTo(hex("b1"));
        assertThat(tx(AnchorConfirmations.confirmedAt(journal, 5))).isEqualTo(hex("b1"));

        byte[] allOrphanedAtFive = AnchorConfirmations.encode(List.of(
                entry(3, "a1", 100, true),
                entry(5, "b1", 200, false),
                entry(5, "b2", 300, false)));
        assertThat(tx(AnchorConfirmations.newestConfirmed(allOrphanedAtFive))).isEqualTo(hex("a1"));
        assertThat(AnchorConfirmations.confirmedAt(allOrphanedAtFive, 5)).isEmpty();
    }

    @Test
    void aMissingOrUnreadableJournalConfirmsNothing() {
        assertThat(AnchorConfirmations.newestConfirmed(null)).isEmpty();
        assertThat(AnchorConfirmations.newestConfirmed(new byte[0])).isEmpty();
        assertThat(AnchorConfirmations.newestConfirmed(new byte[]{1, 2, 3})).isEmpty();
        assertThat(AnchorConfirmations.confirmedAt(new byte[]{1, 2, 3}, 1)).isEmpty();
        assertThat(AnchorConfirmations.newestConfirmedHeight(null)).isZero();
    }

    private static AnchorConfirmations.Confirmation entry(long height, String tx, long slot, boolean canonical) {
        byte[] l1BlockHash = null;
        if (canonical) {
            l1BlockHash = new byte[32];
            Arrays.fill(l1BlockHash, (byte) slot);
        }
        return new AnchorConfirmations.Confirmation(height, height, hex(tx), slot, new byte[32], l1BlockHash);
    }

    private static String hex(String prefix) {
        return prefix.repeat(32);
    }

    private static String tx(Optional<AnchorConfirmations.Confirmation> confirmation) {
        return confirmation.orElseThrow().txHash();
    }
}
