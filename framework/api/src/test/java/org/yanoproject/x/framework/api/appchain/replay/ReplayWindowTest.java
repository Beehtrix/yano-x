package org.yanoproject.x.framework.api.appchain.replay;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Admission;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.ExpiryDomain;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Meta;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.SweepReport;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-071 D6: the replay-window library helper (T9) and its replay-safety invariant (I5). */
class ReplayWindowTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] NS = ascii("ns/");
    private static final long SPAN = 10_000;

    private final ReplayWindow window = ReplayWindow.of(NS, "intents", ExpiryDomain.TIME_MS, SPAN);

    @Test
    void keysAndValuesHaveTheirFixedLayout() {
        byte[] id = id(7);
        assertThat(window.markerKey(id)).isEqualTo(concat(ascii("ns/rw/intents/m/"), id));
        assertThat(window.bucketKey(258)).isEqualTo(concat(ascii("ns/rw/intents/b/"),
                new byte[] {0, 0, 0, 0, 0, 0, 1, 2}));
        assertThat(window.metaKey()).isEqualTo(ascii("ns/rw/intents/meta"));

        MemoryStore state = new MemoryStore();
        ReplayWindow.BlockWork block = window.open(state, 1_000);
        assertThat(block.insert(id, 5_000)).isEqualTo(Admission.ADMITTED);
        block.close();
        assertThat(state.snapshot()).containsExactly(
                Map.entry(HEX.formatHex(window.bucketKey(0)), "82191388815820" + HEX.formatHex(id)),
                Map.entry(HEX.formatHex(window.markerKey(id)), "81191388"),
                Map.entry(HEX.formatHex(window.metaKey()), "83000001"));
        assertThat(window.expiryOf(state, id)).contains(5_000L);
    }

    @Test
    void windowsUnderOtherNamespacesOrIdsShareNoKey() {
        ReplayWindow other = ReplayWindow.of(ascii("nt/"), "intents", ExpiryDomain.TIME_MS, SPAN);
        ReplayWindow sibling = ReplayWindow.of(NS, "intents2", ExpiryDomain.TIME_MS, SPAN);
        MemoryStore state = new MemoryStore();
        insertBlock(window, state, 1_000, List.of(id(1)), 5_000);
        assertThat(other.check(state, id(1), 5_000, 1_000)).isEqualTo(Admission.ADMITTED);
        assertThat(sibling.check(state, id(1), 5_000, 1_000)).isEqualTo(Admission.ADMITTED);
        assertThat(sibling.meta(state)).isEqualTo(new Meta(0, 0, 0));
    }

    /** T9: a replay inside the window is refused, in the same block and in every later block. */
    @Test
    void aReplayInsideTheWindowIsRefused() {
        MemoryStore state = new MemoryStore();
        ReplayWindow.BlockWork first = window.open(state, 1_000);
        assertThat(first.insert(id(1), 5_000)).isEqualTo(Admission.ADMITTED);
        assertThat(first.insert(id(1), 5_000)).isEqualTo(Admission.REPLAYED);
        assertThat(first.insert(id(2), 2_000)).isEqualTo(Admission.ADMITTED);
        assertThat(first.inserted()).isEqualTo(2);
        first.close();

        for (long now = 2_000; now <= 5_000; now += 1_000) {
            ReplayWindow.BlockWork later = window.open(state, now);
            assertThat(later.insert(id(1), 5_000)).isEqualTo(Admission.REPLAYED);
            assertThat(window.check(state, id(1), 5_000, now)).isEqualTo(Admission.REPLAYED);
            later.close();
        }
        assertThat(window.check(state, id(3), 5_000, 5_000)).isEqualTo(Admission.ADMITTED);
    }

    /** T9: an expired statement is refused and leaves no marker; expiring exactly now is still admitted. */
    @Test
    void anExpiredStatementIsRefusedAtTheCaller() {
        MemoryStore state = new MemoryStore();
        ReplayWindow.BlockWork block = window.open(state, 1_000);
        assertThat(block.insert(id(1), 999)).isEqualTo(Admission.EXPIRED);
        assertThat(block.insert(id(2), -1)).isEqualTo(Admission.EXPIRED);
        assertThat(block.insert(id(3), 1_000)).isEqualTo(Admission.ADMITTED);
        SweepReport report = block.close();
        assertThat(report.inserted()).isEqualTo(1);
        assertThat(state.contains(window.markerKey(id(1)))).isFalse();
        assertThat(window.check(state, id(1), 999, 1_000)).isEqualTo(Admission.EXPIRED);
        assertThat(window.check(state, id(3), 1_000, 1_000)).isEqualTo(Admission.REPLAYED);
    }

    /**
     * The window's span cap: an expiry up to {@code maxSpan} after now is admitted, one unit more is TOO_FAR and leaves
     * no marker, in insert and in the read-only check. {@code Long.MAX_VALUE}, which would otherwise keep its bucket
     * from ever being swept, is refused; the comparison never overflows, even with the largest span.
     */
    @Test
    void anExpiryBeyondTheSpanIsRefused() {
        MemoryStore state = new MemoryStore();
        ReplayWindow.BlockWork block = window.open(state, 1_000);
        assertThat(window.maxSpan()).isEqualTo(SPAN);
        assertThat(block.insert(id(1), 1_000 + SPAN + 1)).isEqualTo(Admission.TOO_FAR);
        assertThat(block.insert(id(2), Long.MAX_VALUE)).isEqualTo(Admission.TOO_FAR);
        assertThat(block.insert(id(3), 1_000 + SPAN)).isEqualTo(Admission.ADMITTED);
        assertThat(block.close().inserted()).isEqualTo(1);
        assertThat(state.contains(window.markerKey(id(1)))).isFalse();
        assertThat(state.contains(window.markerKey(id(2)))).isFalse();
        assertThat(window.check(state, id(1), 1_000 + SPAN + 1, 1_000)).isEqualTo(Admission.TOO_FAR);
        assertThat(window.check(state, id(2), Long.MAX_VALUE, 1_000)).isEqualTo(Admission.TOO_FAR);
        assertThat(window.check(state, id(4), 1_000 + SPAN, 1_000)).isEqualTo(Admission.ADMITTED);

        ReplayWindow widest = ReplayWindow.of(NS, "widest", ExpiryDomain.TIME_MS, Long.MAX_VALUE);
        assertThat(widest.check(state, id(5), Long.MAX_VALUE, 1_000)).isEqualTo(Admission.ADMITTED);
        assertThat(widest.open(state, 1_000).insert(id(5), Long.MAX_VALUE)).isEqualTo(Admission.ADMITTED);
    }

    /** The bucket lists a block's ids sorted by their unsigned bytes, whatever order they were inserted in. */
    @Test
    void bucketBytesDoNotDependOnInsertionOrder() {
        byte[] low = id(1);
        byte[] high = id(2);
        high[0] = (byte) 0xff;
        byte[] middle = id(3);
        middle[0] = 0x7f;
        List<byte[]> forward = List.of(low, middle, high);
        List<byte[]> reversed = List.of(high, middle, low);
        MemoryStore first = new MemoryStore();
        MemoryStore second = new MemoryStore();
        insertBlock(window, first, 1_000, forward, 5_000);
        insertBlock(window, second, 1_000, reversed, 5_000);
        assertThat(second.snapshot()).isEqualTo(first.snapshot());
        assertThat(first.snapshot().get(HEX.formatHex(window.bucketKey(0))))
                .isEqualTo("82191388835820" + HEX.formatHex(low) + "5820" + HEX.formatHex(middle)
                        + "5820" + HEX.formatHex(high));
    }

    /**
     * T9: a bucket is swept only when its {@code maxExpiry < now}, strictly, and then the statement's own expiry
     * refuses every replay. An id with an earlier expiry waits for its bucket's latest.
     */
    @Test
    void markersAreDeletedOnlyWhenTheBucketsMaxExpiryIsBeforeNow() {
        MemoryStore state = new MemoryStore();
        ReplayWindow.BlockWork block = window.open(state, 1_000);
        block.insert(id(1), 3_000);
        block.insert(id(2), 5_000);
        block.close();

        SweepReport atMaxExpiry = window.open(state, 5_000).close();
        assertThat(atMaxExpiry.markersDeleted()).isZero();
        assertThat(state.contains(window.markerKey(id(1)))).isTrue();
        assertThat(window.check(state, id(1), 3_000, 5_000)).isEqualTo(Admission.EXPIRED);
        assertThat(window.check(state, id(2), 5_000, 5_000)).isEqualTo(Admission.REPLAYED);

        SweepReport after = window.open(state, 5_001).close();
        assertThat(after.markersDeleted()).isEqualTo(2);
        assertThat(after.bucketsDeleted()).isEqualTo(1);
        assertThat(after.meta()).isEqualTo(new Meta(1, 0, 1));
        assertThat(state.countWithPrefix(ascii("ns/rw/intents/m/"))).isZero();
        assertThat(state.contains(window.bucketKey(0))).isFalse();
        ReplayWindow.BlockWork replay = window.open(state, 5_001);
        assertThat(replay.insert(id(2), 5_000)).isEqualTo(Admission.EXPIRED);
        assertThat(replay.insert(id(1), 3_000)).isEqualTo(Admission.EXPIRED);
    }

    /** T9: the budget is {@code max(64, 2 × ids inserted in this block)}, and a partial sweep resumes at its offset. */
    @Test
    void theSweepKeepsToItsBudgetAndResumesInsideABucket() {
        MemoryStore state = new MemoryStore();
        List<byte[]> ids = ids(0, 200);
        SweepReport burst = insertBlock(window, state, 1_000, ids, 2_000);
        assertThat(burst.budget()).isEqualTo(400);

        SweepReport first = window.open(state, 3_000).close();
        assertThat(first.budget()).isEqualTo(ReplayWindow.MIN_SWEEP_BUDGET);
        assertThat(first.markersDeleted()).isEqualTo(64);
        assertThat(first.meta()).isEqualTo(new Meta(0, 64, 1));
        assertThat(state.contains(window.markerKey(ids.get(63)))).isFalse();
        assertThat(state.contains(window.markerKey(ids.get(64)))).isTrue();

        ReplayWindow.BlockWork withInserts = window.open(state, 4_000);
        for (byte[] id : ids(1_000, 40)) {
            assertThat(withInserts.insert(id, 9_000)).isEqualTo(Admission.ADMITTED);
        }
        SweepReport second = withInserts.close();
        assertThat(second.budget()).isEqualTo(80);
        assertThat(second.markersDeleted()).isEqualTo(80);
        assertThat(second.meta()).isEqualTo(new Meta(0, 144, 2));

        SweepReport third = window.open(state, 5_000).close();
        assertThat(third.markersDeleted()).isEqualTo(56);
        assertThat(third.bucketsDeleted()).isEqualTo(1);
        assertThat(third.meta()).isEqualTo(new Meta(1, 0, 2));
        for (byte[] id : ids) {
            assertThat(state.contains(window.markerKey(id))).isFalse();
        }
        assertThat(state.countWithPrefix(ascii("ns/rw/intents/m/"))).isEqualTo(40);
    }

    /** T9 (r3): buckets are numbered densely; blocks that insert nothing write no bucket and the sweep never reads them. */
    @Test
    void bucketsAreDenseAndTheSweepReadsNoEmptyBlock() {
        MemoryStore state = new MemoryStore();
        insertBlock(window, state, 1_000, List.of(id(1)), 2_000);
        for (long now = 1_100; now < 1_900; now += 100) {
            state.clearLog();
            SweepReport idle = window.open(state, now).close();
            assertThat(idle.meta()).isEqualTo(new Meta(0, 0, 1));
            assertThat(state.writes).isEmpty();
        }
        insertBlock(window, state, 1_900, List.of(id(2)), 2_500);
        assertThat(window.meta(state)).isEqualTo(new Meta(0, 0, 2));
        assertThat(state.countWithPrefix(ascii("ns/rw/intents/b/"))).isEqualTo(2);

        state.clearLog();
        SweepReport sweep = window.open(state, 3_000).close();
        assertThat(sweep.bucketsDeleted()).isEqualTo(2);
        assertThat(state.readsWithPrefix(ascii("ns/rw/intents/b/"))).isEqualTo(2);
        assertThat(state.reads).containsOnly(HEX.formatHex(window.bucketKey(0)),
                HEX.formatHex(window.bucketKey(1)), HEX.formatHex(window.metaKey()));
    }

    /** T9: in the HEIGHT domain the deadline height itself still admits, and the next height refuses. */
    @Test
    void theHeightDomainAdmitsAtTheDeadlineAndRefusesAfterIt() {
        ReplayWindow heights = ReplayWindow.of(NS, "direct", ExpiryDomain.HEIGHT, 100);
        assertThat(ExpiryDomain.HEIGHT.now(123_456, 12)).isEqualTo(12);
        assertThat(ExpiryDomain.TIME_MS.now(123_456, 12)).isEqualTo(123_456);
        MemoryStore state = new MemoryStore();
        insertBlock(heights, state, 10, List.of(id(1)), 12);

        ReplayWindow.BlockWork atDeadline = heights.open(state, 12);
        assertThat(atDeadline.insert(id(1), 12)).isEqualTo(Admission.REPLAYED);
        assertThat(atDeadline.insert(id(2), 12)).isEqualTo(Admission.ADMITTED);
        assertThat(atDeadline.close().markersDeleted()).isZero();

        ReplayWindow.BlockWork pastDeadline = heights.open(state, 13);
        assertThat(pastDeadline.insert(id(3), 12)).isEqualTo(Admission.EXPIRED);
        SweepReport sweep = pastDeadline.close();
        assertThat(sweep.markersDeleted()).isEqualTo(2);
        assertThat(sweep.bucketsDeleted()).isEqualTo(2);
        assertThat(heights.check(state, id(1), 12, 13)).isEqualTo(Admission.EXPIRED);
        assertThat(heights.check(state, id(2), 12, 13)).isEqualTo(Admission.EXPIRED);
    }

    @Test
    void misuseIsRefused() {
        assertThatThrownBy(() -> ReplayWindow.of(NS, "Intents", ExpiryDomain.TIME_MS, SPAN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReplayWindow.of(NS, "a/b", ExpiryDomain.TIME_MS, SPAN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReplayWindow.of(NS, "", ExpiryDomain.TIME_MS, SPAN))
                .isInstanceOf(IllegalArgumentException.class);
        for (long span : new long[] {0, -1}) {
            assertThatThrownBy(() -> ReplayWindow.of(NS, "intents", ExpiryDomain.TIME_MS, span))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxSpan must be positive");
        }
        assertThatThrownBy(() -> window.markerKey(new byte[31])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> window.open(new MemoryStore(), -1)).isInstanceOf(IllegalArgumentException.class);

        ReplayWindow.BlockWork block = window.open(new MemoryStore(), 1);
        block.close();
        assertThatThrownBy(block::close).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> block.insert(id(1), 2)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void inconsistentWindowStateIsAnError() {
        MemoryStore state = new MemoryStore();
        insertBlock(window, state, 1_000, List.of(id(1)), 2_000);
        state.delete(window.bucketKey(0));
        assertThatThrownBy(() -> window.open(state, 3_000).close())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bucket is missing");

        MemoryStore offsetPastBucket = new MemoryStore();
        insertBlock(window, offsetPastBucket, 1_000, List.of(id(1)), 2_000);
        offsetPastBucket.put(window.metaKey(), HEX.parseHex("83000101"));
        assertThatThrownBy(() -> window.open(offsetPastBucket, 3_000).close())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("offset is past its bucket");
    }

    /**
     * I5: an id admitted at block H is refused in every later block, by its marker while the marker exists and by
     * its own expiry after the sweep deletes it; the sweep deletes a marker only when {@code maxExpiry < now}. Many
     * seeded runs with replays, early and late expiries, idle blocks and bursts larger than one block's budget.
     */
    @Test
    void anAdmittedIdIsRefusedInEveryLaterBlock() {
        for (int seed = 1; seed <= 40; seed++) {
            Random random = new Random(seed);
            MemoryStore state = new MemoryStore();
            Map<String, Long> admitted = new HashMap<>();
            List<byte[]> seen = new ArrayList<>();
            long now = 0;
            int next = 0;
            for (int height = 1; height <= 400; height++) {
                now += random.nextInt(4) * 250L;
                ReplayWindow.BlockWork block = window.open(state, now);
                int messages = random.nextInt(10) == 0 ? 150 : random.nextInt(6);
                Map<String, Long> thisBlock = new HashMap<>();
                for (int m = 0; m < messages; m++) {
                    boolean replay = !seen.isEmpty() && random.nextInt(3) == 0;
                    byte[] id = replay ? seen.get(random.nextInt(seen.size())) : id(next++);
                    String hex = HEX.formatHex(id);
                    Long prior = admitted.containsKey(hex) ? admitted.get(hex) : thisBlock.get(hex);
                    long expiry = prior != null ? prior : now - 500 + random.nextInt(6_000);
                    Admission answer = block.insert(id, expiry);
                    if (prior != null) {
                        assertThat(answer).as("seed %d height %d", seed, height).isNotEqualTo(Admission.ADMITTED);
                        assertThat(answer).isEqualTo(expiry < now ? Admission.EXPIRED : Admission.REPLAYED);
                    } else if (expiry < now) {
                        assertThat(answer).isEqualTo(Admission.EXPIRED);
                    } else {
                        assertThat(answer).isEqualTo(Admission.ADMITTED);
                        thisBlock.put(hex, expiry);
                        seen.add(id);
                    }
                }
                Map<String, String> before = state.snapshot();
                block.close();
                for (Map.Entry<String, Long> marker : admitted.entrySet()) {
                    String key = HEX.formatHex(window.markerKey(HEX.parseHex(marker.getKey())));
                    if (before.containsKey(key) && !state.entries.containsKey(key)) {
                        assertThat(marker.getValue()).as("deleted marker expiry").isLessThan(now);
                    }
                }
                admitted.putAll(thisBlock);
                assertWindowIsConsistent(state, admitted, now);
            }
        }
    }

    /** The live markers are exactly the ids in the live buckets past the head offset. */
    private void assertWindowIsConsistent(MemoryStore state, Map<String, Long> admitted, long now) {
        Meta meta = window.meta(state);
        long live = state.countWithPrefix(ascii("ns/rw/intents/m/"));
        long buckets = state.countWithPrefix(ascii("ns/rw/intents/b/"));
        assertThat(buckets).isEqualTo(meta.tailSeq() - meta.headSeq());
        long unexpired = admitted.values().stream().filter(expiry -> expiry >= now).count();
        assertThat(live).isGreaterThanOrEqualTo(unexpired);
        admitted.forEach((hex, expiry) -> {
            if (expiry >= now) {
                assertThat(state.contains(window.markerKey(HEX.parseHex(hex)))).isTrue();
            }
        });
    }

    static SweepReport insertBlock(ReplayWindow window, MemoryStore state, long now, List<byte[]> ids, long expiry) {
        ReplayWindow.BlockWork block = window.open(state, now);
        for (byte[] id : ids) {
            assertThat(block.insert(id, expiry)).isEqualTo(Admission.ADMITTED);
        }
        return block.close();
    }

    static List<byte[]> ids(int from, int count) {
        List<byte[]> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(id(from + i));
        }
        return ids;
    }

    static byte[] id(int n) {
        return ByteBuffer.allocate(ReplayWindow.ID_BYTES).putInt(0, 0x5eed).putInt(28, n).array();
    }

    static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = new byte[left.length + right.length];
        System.arraycopy(left, 0, out, 0, left.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
