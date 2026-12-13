package org.yanoproject.x.framework.runtime.appchain;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code fixed} sequencer mode's leader rule, the sticky view of ADR-073 (D1–D4). It is a pure function of the
 * fixed proposer {@code F} (from the committed consensus profile, D9), the sorted member list {@code M(h)} in effect at
 * the height, the proposer recorded in the parent block's header, the height, the view and the hand-back interval
 * {@code K}. It reads no certificate, clock, L1 view, node configuration or local state (I1).
 *
 * <pre>
 *   s(h)         = proposer(block(h - 1)) if it is in M(h), else F; F at h = 1                  (D1, D4)
 *   R(h)         = M(h) rotated to start at s                                                   (D2)
 *   P(h)         = [F] ++ (R(h) without F)   if h mod K == 0 and s != F                          (D2, D3)
 *                  R(h)                      otherwise
 *   leader(h, v) = P(h)[v mod n]
 * </pre>
 *
 * <p>Views {@code 0 .. n-1} name every member exactly once (I3). With {@code s = F} the rule is the classic fixed
 * rule {@code M[(idx(F) + v) mod n]} (I4). At every hand-back height {@code F} leads view 0 (I5), and at every other
 * height with {@code s != F} it does not (I6).</p>
 */
final class FixedLeaderRule {

    /** ADR-073 D3 and Q1: {@code K}, the hand-back interval, a protocol constant. */
    static final long HAND_BACK_INTERVAL = 1024;

    private FixedLeaderRule() {
    }

    /**
     * D1 and D4: the sticky leader {@code s(h)}. {@code parentProposer} is the proposer recorded in the header of the
     * block at {@code h - 1} (lowercase hex), or null at height 1.
     */
    static String stickyLeader(List<String> sortedMembers, String fixedProposer, String parentProposer) {
        if (!sortedMembers.contains(fixedProposer)) {
            throw new IllegalStateException("Fixed proposer is not a member");
        }
        return parentProposer != null && sortedMembers.contains(parentProposer) ? parentProposer : fixedProposer;
    }

    /** D3: {@code F} has a scheduled view-0 hand-back opportunity at {@code height}. */
    static boolean handBack(long height, long interval) {
        return height % interval == 0;
    }

    /** The first hand-back height at or above {@code height}. */
    static long nextHandBackHeight(long height, long interval) {
        return Math.ceilDiv(height, interval) * interval;
    }

    /** D2: the leader order {@code P(h)}, a permutation of {@code sortedMembers}. */
    static List<String> order(List<String> sortedMembers, String fixedProposer, String parentProposer, long height,
                              long interval) {
        String sticky = stickyLeader(sortedMembers, fixedProposer, parentProposer);
        int size = sortedMembers.size();
        int start = sortedMembers.indexOf(sticky);
        List<String> order = new ArrayList<>(size);
        for (int offset = 0; offset < size; offset++) {
            order.add(sortedMembers.get((start + offset) % size));
        }
        if (handBack(height, interval) && !sticky.equals(fixedProposer)) {
            order.remove(fixedProposer);
            order.addFirst(fixedProposer);
        }
        return order;
    }

    /** D2: {@code leader(h, v) = P(h)[v mod n]}. */
    static String leader(List<String> sortedMembers, String fixedProposer, String parentProposer, long height,
                         long view, long interval) {
        List<String> order = order(sortedMembers, fixedProposer, parentProposer, height, interval);
        return order.get((int) Math.floorMod(view, (long) order.size()));
    }
}
