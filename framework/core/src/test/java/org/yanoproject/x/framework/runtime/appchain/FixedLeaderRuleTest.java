package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-073 T1: the fixed-mode leader rule, against a table written out by hand from D1–D4 (never computed with the
 * rule). Members are sorted {@code [a, b, c, d]} and {@code F = b}, so F is not the first member and a fallback to
 * {@code M[0]} differs from a fallback to F. {@code K = 1024}, the protocol constant. Every row also checks that views
 * {@code 0 .. n-1} are a permutation of the members (I3) and that views wrap at {@code n}.
 *
 * <p>Each of these wrong rules fails at least one row: no hand-back; F at every view of a hand-back height; views
 * {@code >= 1} at a hand-back height walking from F; the r1 form (F twice in {@code n + 1} views); hand-back on
 * {@code (h - 1) mod K}; fallback to {@code M[0]} instead of F. The wrong rules that need inputs this pure rule does
 * not take (s from the finality certificate's view, s as an index across a membership change) are killed by the
 * cluster tests T3, T7 and T9; see {@code qa/adr073/}.</p>
 */
class FixedLeaderRuleTest {

    private static final long K = FixedLeaderRule.HAND_BACK_INTERVAL;
    private static final List<String> FOUR = List.of("a", "b", "c", "d");
    private static final String F = "b";

    @Test
    void theHandBackIntervalIsTheProtocolConstant() {
        assertThat(K).isEqualTo(1024);
    }

    /** I10: height 1 has no parent, so s = F, and the order is the classic fixed rule from F (I4). */
    @Test
    void heightOneStartsAtTheFixedProposer() {
        row(FOUR, null, 1, "b", "c", "d", "a");
    }

    /** I4: a parent proposed by F gives today's rule, M[(idx(F) + v) mod n]. */
    @Test
    void aHealthyFixedProposerKeepsTodaysRule() {
        row(FOUR, "b", 5, "b", "c", "d", "a");
        row(FOUR, "b", 1023, "b", "c", "d", "a");
    }

    /** D1, I6: a backup that proposed the parent leads view 0; F is not the view-0 leader off the lattice. */
    @Test
    void aBackupThatProposedTheParentLeadsTheNextHeight() {
        row(FOUR, "d", 5, "d", "a", "b", "c");
        assertThat(leader(FOUR, "d", 5, 0)).isEqualTo("d");
        assertThat(leader(FOUR, "d", 5, 1)).isEqualTo("a");
        assertThat(leader(FOUR, "d", 5, 3)).isEqualTo("c"); // n - 1
        assertThat(leader(FOUR, "d", 5, 4)).isEqualTo("d"); // n
        assertThat(leader(FOUR, "d", 5, 8)).isEqualTo("d"); // 2n
        row(FOUR, "c", 6, "c", "d", "a", "b");
    }

    /**
     * D2, D3, I5: at a hand-back height with s != F, F leads view 0, s view 1, and views 2 and later follow s round the
     * ring without F.
     */
    @Test
    void aHandBackHeightPutsTheFixedProposerFirstAndTheStickyLeaderSecond() {
        row(FOUR, "d", K, "b", "d", "a", "c");
        assertThat(leader(FOUR, "d", K, 0)).isEqualTo("b");
        assertThat(leader(FOUR, "d", K, 1)).isEqualTo("d");
        assertThat(leader(FOUR, "d", K, 2)).isEqualTo("a");
        assertThat(leader(FOUR, "d", K, 3)).isEqualTo("c"); // n - 1
        assertThat(leader(FOUR, "d", K, 4)).isEqualTo("b"); // n
        row(FOUR, "a", K, "b", "a", "c", "d");
        row(FOUR, "c", 3 * K, "b", "c", "d", "a");
    }

    /** D3: a hand-back height with s = F changes nothing. */
    @Test
    void aHandBackHeightWithTheFixedProposerStickyChangesNothing() {
        row(FOUR, "b", K, "b", "c", "d", "a");
    }

    /** D3: the lattice is h mod K == 0, nothing either side of it. */
    @Test
    void handBackBoundaries() {
        row(FOUR, "d", K - 1, "d", "a", "b", "c");
        row(FOUR, "d", K, "b", "d", "a", "c");
        row(FOUR, "d", K + 1, "d", "a", "b", "c");
        row(FOUR, "d", 2 * K - 1, "d", "a", "b", "c");
        row(FOUR, "d", 2 * K, "b", "d", "a", "c");
        row(FOUR, "d", 2 * K + 1, "d", "a", "b", "c");
        assertThat(FixedLeaderRule.handBack(K, K)).isTrue();
        assertThat(FixedLeaderRule.handBack(K + 1, K)).isFalse();
        assertThat(FixedLeaderRule.nextHandBackHeight(1, K)).isEqualTo(K);
        assertThat(FixedLeaderRule.nextHandBackHeight(K, K)).isEqualTo(K);
        assertThat(FixedLeaderRule.nextHandBackHeight(K + 1, K)).isEqualTo(2 * K);
    }

    /** D4, I10: a parent proposer that is no longer a member gives s = F (not M[0]). */
    @Test
    void aParentProposerThatLeftFallsBackToTheFixedProposer() {
        row(FOUR, "e", 7, "b", "c", "d", "a");
        row(List.of("a", "b", "d"), "c", 7, "b", "d", "a");
        row(List.of("a", "b", "d"), "c", K, "b", "d", "a");
    }

    /** D4: s is a key, so an add that shifts every index after it keeps the same member as s. */
    @Test
    void anAddThatShiftsIndicesKeepsTheStickyMember() {
        List<String> five = List.of("a", "aa", "b", "c", "d");
        row(five, "c", 7, "c", "d", "a", "aa", "b");
        row(five, "aa", 8, "aa", "b", "c", "d", "a");
        row(five, "c", K, "b", "c", "d", "a", "aa");
    }

    @Test
    void oneMember() {
        List<String> one = List.of("b");
        row(one, null, 1, "b");
        row(one, "b", K, "b");
        assertThat(leader(one, "b", 9, 7)).isEqualTo("b");
    }

    @Test
    void twoMembers() {
        List<String> two = List.of("a", "b");
        row(two, null, 1, "b", "a");
        row(two, "a", 3, "a", "b");
        row(two, "a", K, "b", "a");
        row(two, "a", K + 1, "a", "b");
        assertThat(leader(two, "a", 3, 5)).isEqualTo("b");
    }

    @Test
    void aFixedProposerOutsideTheMembersIsRefused() {
        assertThatThrownBy(() -> FixedLeaderRule.leader(List.of("a", "c"), F, null, 1, 0, K))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theStickyLeaderIsTheParentsProposerWhileItIsAMember() {
        assertThat(FixedLeaderRule.stickyLeader(FOUR, F, null)).isEqualTo("b");
        assertThat(FixedLeaderRule.stickyLeader(FOUR, F, "d")).isEqualTo("d");
        assertThat(FixedLeaderRule.stickyLeader(FOUR, F, "e")).isEqualTo("b");
    }

    /**
     * The expected order {@code P(h)}, written by hand: views {@code 0 .. n-1} name exactly these members in this
     * order, every member once, and view {@code n + v} names the same member as view {@code v}.
     */
    private static void row(List<String> members, String parent, long height, String... expected) {
        assertThat(expected).as("a full order").hasSize(members.size());
        assertThat(new HashSet<>(List.of(expected))).as("I3: a permutation of M(h)")
                .isEqualTo(new HashSet<>(members));
        for (int view = 0; view < members.size(); view++) {
            assertThat(leader(members, parent, height, view))
                    .as("leader(h=%d, v=%d) with parent %s over %s", height, view, parent, members)
                    .isEqualTo(expected[view]);
            assertThat(leader(members, parent, height, view + members.size()))
                    .as("leader(h=%d, v=%d)", height, view + members.size()).isEqualTo(expected[view]);
        }
        assertThat(FixedLeaderRule.order(members, F, parent, height, K)).containsExactly(expected);
    }

    private static String leader(List<String> members, String parent, long height, long view) {
        return FixedLeaderRule.leader(members, F, parent, height, view, K);
    }
}
