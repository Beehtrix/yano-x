package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The node cache alone, over an in-memory store: each safety rule, the byte bound and concurrent use. */
class MpfNodeCacheTest {

    @Test
    void answersOnlyTheExactKeyItCached() {
        CountingStore durable = new CountingStore();
        byte[] key = hash(1);
        byte[] neighbour = key.clone();
        neighbour[31] ^= 1; // same hash code prefix bytes, one bit apart
        durable.put(key, branch(1));
        durable.put(neighbour, branch(2));
        MpfNodeCache cache = new MpfNodeCache(durable, 1 << 20);

        assertThat(cache.get(key)).isEqualTo(branch(1));
        assertThat(cache.get(neighbour)).isEqualTo(branch(2));
        assertThat(cache.get(key)).isEqualTo(branch(1));
        assertThat(cache.get(hash(2))).isNull();
        assertThat(durable.reads.get()).as("only the two misses and the absent key reach the store").isEqualTo(3);
    }

    @Test
    void neverCachesAnAbsence() {
        CountingStore durable = new CountingStore();
        MpfNodeCache cache = new MpfNodeCache(durable, 1 << 20);
        byte[] key = hash(3);

        assertThat(cache.get(key)).isNull();
        durable.put(key, branch(3));

        assertThat(cache.get(key)).isEqualTo(branch(3));
    }

    @Test
    void noCallerCanChangeACachedNode() {
        CountingStore durable = new CountingStore();
        byte[] key = hash(4);
        durable.put(key, branch(4));
        MpfNodeCache cache = new MpfNodeCache(durable, 1 << 20);

        cache.get(key)[0] = 'X'; // the miss's own result
        cache.get(key)[0] = 'Y'; // a hit's result
        byte[] committed = branch(5);
        byte[] other = hash(5);
        cache.admitCommitted(other, committed);
        committed[0] = 'Z';

        assertThat(cache.get(key)).isEqualTo(branch(4));
        assertThat(cache.get(other)).isEqualTo(branch(5));
    }

    @Test
    void aFillThatRacedAClearIsDropped() {
        AtomicReference<MpfNodeCache> holder = new AtomicReference<>();
        byte[] key = hash(6);
        NodeStore clearingStore = new NodeStore() {
            @Override public byte[] get(byte[] hash) {
                holder.get().clear(); // a prune finishes while this read is in flight
                return branch(6);
            }
            @Override public void put(byte[] hash, byte[] nodeBytes) { }
            @Override public void delete(byte[] hash) { }
        };
        MpfNodeCache cache = new MpfNodeCache(clearingStore, 1 << 20);
        holder.set(cache);

        assertThat(cache.get(key)).isEqualTo(branch(6));
        assertThat(cache.contains(key)).isFalse();
        assertThat(cache.stats().admitted()).isZero();
    }

    /** A prune drops exactly the nodes it deleted: the rest stay cached, the byte count follows, eviction works. */
    @Test
    void invalidateDropsOnlyTheGivenKeys() {
        CountingStore durable = new CountingStore();
        long bound = 64L * 4 * (MpfNodeCache.ENTRY_OVERHEAD_BYTES + 32 + 600);
        MpfNodeCache cache = new MpfNodeCache(durable, bound);
        for (int seed = 0; seed < 100; seed++) {
            cache.admitCommitted(hash(seed), branch(seed));
        }
        long entries = cache.stats().entries();
        long bytes = cache.stats().bytes();
        List<Integer> cached = new ArrayList<>();
        for (int seed = 0; seed < 100; seed++) {
            if (cache.contains(hash(seed))) cached.add(seed);
        }
        int gone = cached.getFirst();
        int kept = cached.getLast();

        cache.invalidate(hash(gone));
        cache.invalidate(hash(5_000)); // never cached: nothing changes

        assertThat(cache.contains(hash(gone))).isFalse();
        assertThat(cache.contains(hash(kept))).isTrue();
        assertThat(cache.stats().entries()).isEqualTo(entries - 1);
        assertThat(cache.stats().bytes()).isEqualTo(bytes - (32 + branch(gone).length
                + MpfNodeCache.ENTRY_OVERHEAD_BYTES));
        assertThat(cache.stats().clears()).isZero();
        assertThat(cache.get(hash(gone))).as("the store no longer holds it").isNull();

        // Invalidate every cached key, then refill past the bound: the clock skips or compacts the dropped slots.
        cached.forEach(seed -> cache.invalidate(hash(seed)));
        assertThat(cache.stats().entries()).isZero();
        assertThat(cache.stats().bytes()).isZero();
        for (int seed = 100; seed < 400; seed++) {
            cache.admitCommitted(hash(seed), branch(seed));
        }
        assertThat(cache.stats().bytes()).isPositive().isLessThanOrEqualTo(bound);
        assertThat(cache.stats().evictions()).isPositive();
    }

    @Test
    void isReadOnly() {
        MpfNodeCache cache = new MpfNodeCache(new CountingStore(), 1 << 20);
        assertThatThrownBy(() -> cache.put(hash(7), bytes("x"))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cache.delete(hash(7))).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void staysWithinItsByteBoundAndCountsEvictions() {
        CountingStore durable = new CountingStore();
        SplittableRandom random = new SplittableRandom(67);
        List<byte[]> keys = new ArrayList<>();
        for (int i = 0; i < 4_000; i++) {
            byte[] key = hash(i);
            durable.put(key, BRANCHES.get(random.nextInt(BRANCHES.size())));
            keys.add(key);
        }
        long bound = 128 * 1024;
        MpfNodeCache cache = new MpfNodeCache(durable, bound);
        for (int i = 0; i < 20_000; i++) {
            cache.get(keys.get(random.nextInt(keys.size())));
            MpfNodeCache.Stats stats = cache.stats();
            assertThat(stats.bytes()).isLessThanOrEqualTo(bound);
        }
        MpfNodeCache.Stats stats = cache.stats();
        assertThat(stats.evictions()).isPositive();
        assertThat(stats.bytes()).isEqualTo(weights(cache));
        assertThat(stats.entries()).isEqualTo(cache.entries().size());

        cache.resize(bound / 4);
        assertThat(cache.stats().bytes()).isLessThanOrEqualTo(bound / 4).isEqualTo(weights(cache));
        cache.resize(0);
        assertThat(cache.stats().entries()).isZero();
        long reads = durable.reads.get();
        cache.get(keys.getFirst());
        cache.get(keys.getFirst());
        assertThat(durable.reads.get()).as("disabled: every read goes to the store").isEqualTo(reads + 2);
    }

    @Test
    void aHotNodeSurvivesAStreamOfColdNodes() {
        CountingStore durable = new CountingStore();
        byte[] hot = hash(-1);
        durable.put(hot, branch(7));
        List<byte[]> cold = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            byte[] key = hash(i);
            durable.put(key, BRANCHES.get(i % BRANCHES.size()));
            cold.add(key);
        }
        AtomicInteger hotReads = new AtomicInteger();
        NodeStore counting = new NodeStore() {
            @Override public byte[] get(byte[] key) {
                if (java.util.Arrays.equals(key, hot)) hotReads.incrementAndGet();
                return durable.get(key);
            }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        };
        MpfNodeCache cache = new MpfNodeCache(counting, 64 * 1024); // a handful of entries per segment
        for (int i = 0; i < cold.size(); i++) {
            if (i % 4 == 0) cache.get(hot); // every lookup passes the root
            cache.get(cold.get(i));
        }
        assertThat(cache.stats().evictions()).isGreaterThan(10_000);
        assertThat(hotReads.get()).as("second chance keeps the node every lookup reads").isEqualTo(1);
        assertThat(cache.contains(hot)).isTrue();
    }

    @Test
    void aNodeLargerThanASegmentIsServedButNotCached() {
        CountingStore durable = new CountingStore();
        byte[] key = hash(8);
        durable.put(key, branch(16)); // a full branch
        MpfNodeCache cache = new MpfNodeCache(durable, 16 * 1024); // 256 bytes per segment

        assertThat(cache.get(key)).isEqualTo(branch(16));
        assertThat(cache.contains(key)).isFalse();
        assertThat(cache.stats().bytes()).isZero();
    }

    @Test
    void concurrentReadersSeeTheStoreAndKeepTheBound() throws Exception {
        CountingStore durable = new CountingStore();
        List<byte[]> keys = new ArrayList<>();
        for (int i = 0; i < 3_000; i++) {
            byte[] key = hash(i);
            durable.put(key, BRANCHES.get(i % BRANCHES.size()));
            keys.add(key);
        }
        long bound = 256 * 1024;
        MpfNodeCache cache = new MpfNodeCache(durable, bound);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int seed = t;
                results.add(pool.submit(() -> {
                    start.await();
                    SplittableRandom random = new SplittableRandom(seed);
                    int checked = 0;
                    for (int i = 0; i < 50_000; i++) {
                        int index = random.nextInt(keys.size());
                        if (random.nextInt(500) == 0) {
                            cache.clear();
                        } else if (random.nextInt(50) == 0) {
                            cache.admitCommitted(keys.get(index), durable.get(keys.get(index)));
                        }
                        assertThat(cache.get(keys.get(index))).isEqualTo(durable.get(keys.get(index)));
                        checked++;
                    }
                    return checked;
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                assertThat(result.get(60, TimeUnit.SECONDS)).isEqualTo(50_000);
            }
        } finally {
            pool.shutdownNow();
        }
        MpfNodeCache.Stats stats = cache.stats();
        assertThat(stats.bytes()).isLessThanOrEqualTo(bound).isEqualTo(weights(cache));
        assertThat(stats.hits()).isPositive();
        cache.entries().forEach((key, value) -> assertThat(value).isEqualTo(durable.get(key)));
    }

    @Test
    void readsItsBoundFromTheNodeLocalSetting() {
        assertThat(MpfNodeCache.maxBytes(Map.of())).isEqualTo(MpfNodeCache.defaultMaxBytes());
        assertThat(MpfNodeCache.maxBytes(Map.of(MpfNodeCache.MAX_BYTES_SETTING, "1073741824")))
                .as("an explicit value stays as given").isEqualTo(1L << 30);
        assertThat(MpfNodeCache.maxBytes(Map.of(MpfNodeCache.MAX_BYTES_SETTING, "0"))).isZero();
        assertThat(MpfNodeCache.maxBytes(Map.of(MpfNodeCache.MAX_BYTES_SETTING, " 1048576 "))).isEqualTo(1 << 20);
        assertThatThrownBy(() -> MpfNodeCache.maxBytes(Map.of(MpfNodeCache.MAX_BYTES_SETTING, "-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MpfNodeCache.maxBytes(Map.of(MpfNodeCache.MAX_BYTES_SETTING, "256MB")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDefaultIsAnEighthOfTheHeapAtMost256MiB() {
        assertThat(MpfNodeCache.defaultMaxBytes(16L << 30)).isEqualTo(256L << 20);
        assertThat(MpfNodeCache.defaultMaxBytes(1L << 30)).as("a 1 GiB heap").isEqualTo(128L << 20);
        assertThat(MpfNodeCache.defaultMaxBytes(512L << 20)).isEqualTo(64L << 20);
        assertThat(MpfNodeCache.defaultMaxBytes()).isEqualTo(
                Math.min(256L << 20, Runtime.getRuntime().maxMemory() / 8));
    }

    @Test
    void statusCarriesEveryCounter() {
        MpfNodeCache cache = new MpfNodeCache(new CountingStore(), 1 << 20);
        assertThat(cache.stats().toStatus()).containsKeys("enabled", "maxBytes", "bytes", "entries", "hits",
                "misses", "hitRate", "evictions", "admitted", "clears");
    }

    private static long weights(MpfNodeCache cache) {
        return cache.entries().entrySet().stream()
                .mapToLong(entry -> entry.getKey().length + entry.getValue().length
                        + MpfNodeCache.ENTRY_OVERHEAD_BYTES)
                .sum();
    }

    @Test
    void aCompletedShrinkToZeroLeavesNothingBehind() {
        CountingStore durable = new CountingStore();
        byte[] key = hash(13);
        durable.put(key, branch(13));
        MpfNodeCache cache = new MpfNodeCache(durable, 1 << 20);
        // The resize runs between the admission's copy and its segment lock, and completes before the lock is taken.
        cache.beforeAdmitLock = () -> cache.resize(0);

        assertThat(cache.get(key)).isEqualTo(branch(13));

        assertThat(cache.contains(key)).isFalse();
        assertThat(cache.stats().entries()).isZero();
        assertThat(cache.stats().bytes()).isZero();
    }

    @Test
    void leafNodesAreNeverCached() {
        CountingStore durable = new CountingStore();
        byte[] leafKey = hash(9);
        byte[] branchKey = hash(10);
        durable.put(leafKey, leaf(9));
        durable.put(branchKey, branch(10));
        MpfNodeCache cache = new MpfNodeCache(durable, 1 << 20);

        assertThat(cache.get(leafKey)).isEqualTo(leaf(9));
        assertThat(cache.get(branchKey)).isEqualTo(branch(10));
        cache.admitCommitted(hash(11), leaf(11));
        cache.admitCommitted(hash(12), branch(12));

        assertThat(cache.contains(leafKey)).as("a leaf read from the store").isFalse();
        assertThat(cache.contains(hash(11))).as("a committed leaf").isFalse();
        assertThat(cache.contains(branchKey)).isTrue();
        assertThat(cache.contains(hash(12))).isTrue();
        assertThat(MpfNodeCache.cacheable(new byte[0])).isFalse();
        assertThat(MpfNodeCache.cacheable(bytes("not a node"))).isFalse();
        for (int seed = 0; seed < 200; seed++) {
            assertThat(MpfNodeCache.cacheable(leaf(seed))).isFalse();
            assertThat(MpfNodeCache.cacheable(branch(seed))).isTrue();
        }
    }

    /** Branch and extension nodes of varied sizes: roots of tries of 2 to 16 keys. */
    private static final List<byte[]> BRANCHES = java.util.stream.IntStream.range(0, 120)
            .mapToObj(MpfNodeCacheTest::branch).toList();

    /** The root of a trie of 2 to 16 keys: a branch, or an extension above one. */
    static byte[] branch(int seed) {
        return root(2 + Math.floorMod(seed, 15), seed);
    }

    /** The root of a trie of one key: a leaf. */
    static byte[] leaf(int seed) {
        return root(1, seed);
    }

    private static byte[] root(int keys, int seed) {
        CountingStore nodes = new CountingStore();
        com.bloxbean.cardano.vds.mpf.MpfTrie trie = new com.bloxbean.cardano.vds.mpf.MpfTrie(nodes);
        for (int i = 0; i < keys; i++) trie.put(bytes("key-" + seed + "-" + i), bytes("value-" + i));
        return nodes.get(trie.getRootHash());
    }

    static byte[] hash(int seed) {
        byte[] hash = new byte[32];
        new SplittableRandom(seed * 7919L + 13).nextBytes(hash);
        return hash;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A thread-safe map store that counts reads. */
    static final class CountingStore implements NodeStore {
        private final Map<String, byte[]> nodes = new ConcurrentHashMap<>();
        final AtomicInteger reads = new AtomicInteger();

        @Override public byte[] get(byte[] key) {
            reads.incrementAndGet();
            byte[] value = nodes.get(HexFormat.of().formatHex(key));
            return value != null ? value.clone() : null;
        }

        @Override public void put(byte[] key, byte[] value) {
            nodes.put(HexFormat.of().formatHex(key), value.clone());
        }

        @Override public void delete(byte[] key) {
            nodes.remove(HexFormat.of().formatHex(key));
        }
    }
}
