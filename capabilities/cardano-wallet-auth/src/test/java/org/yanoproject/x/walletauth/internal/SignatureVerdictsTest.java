package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link SignatureVerdicts}: the node's bounded memory of the pinned rule's verdicts. */
class SignatureVerdictsTest {
    static final byte[] SEED = seed(7);
    static final byte[] KEY = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);

    static byte[] seed(int first) {
        byte[] seed = new byte[32];
        seed[0] = (byte) first;
        return seed;
    }

    static byte[] message(int i) {
        return ("intent " + i).getBytes(StandardCharsets.US_ASCII);
    }

    /** The pinned rule, counting each computation. */
    static WalletEd25519.Verifier counting(AtomicInteger calls) {
        return (signature, message, key) -> {
            calls.incrementAndGet();
            return WalletEd25519.verifyUncached(signature, message, key);
        };
    }

    @Test
    void aKeptVerdictAnswersTheSameBytesWithoutComputingAgain() {
        SignatureVerdicts verdicts = new SignatureVerdicts(64);
        AtomicInteger calls = new AtomicInteger();
        byte[] signature = WalletEd25519.sign(message(1), SEED);
        byte[] forged = signature.clone();
        forged[5] ^= 1;
        for (int round = 0; round < 3; round++) {
            assertThat(verdicts.verify(signature.clone(), message(1), KEY.clone(), counting(calls))).isTrue();
            assertThat(verdicts.verify(forged.clone(), message(1), KEY.clone(), counting(calls))).isFalse();
        }
        assertThat(calls.get()).isEqualTo(2);
        assertThat(verdicts.size()).isEqualTo(2);
    }

    @Test
    void differentBytesNeverReadAnotherChecksVerdict() {
        SignatureVerdicts verdicts = new SignatureVerdicts(64);
        AtomicInteger calls = new AtomicInteger();
        byte[] signature = WalletEd25519.sign(message(1), SEED);
        byte[] otherKey = KeyGenUtil.getPublicKeyFromPrivateKey(seed(8));
        assertThat(verdicts.verify(signature, message(1), KEY, counting(calls))).isTrue();
        // Each differs from the kept check in one of the three byte strings only: each is computed, and refused.
        byte[] otherSignature = signature.clone();
        otherSignature[63] ^= 1;
        assertThat(verdicts.verify(otherSignature, message(1), KEY, counting(calls))).isFalse();
        assertThat(verdicts.verify(signature, message(2), KEY, counting(calls))).isFalse();
        assertThat(verdicts.verify(signature, message(1), otherKey, counting(calls))).isFalse();
        // The same bytes split differently between message and key are not the same check either.
        byte[] longer = (new String(message(1), StandardCharsets.US_ASCII) + "x").getBytes(StandardCharsets.US_ASCII);
        assertThat(verdicts.verify(signature, longer, KEY, counting(calls))).isFalse();
        assertThat(calls.get()).isEqualTo(5);
        // A verifier that answers otherwise is never asked about the kept bytes again: the kept verdict stands.
        assertThat(verdicts.verify(signature, message(1), KEY, (s, m, k) -> false)).isTrue();
    }

    @Test
    void anExceptionIsNoVerdictAndIsNeverKept() {
        SignatureVerdicts verdicts = new SignatureVerdicts(64);
        byte[] signature = WalletEd25519.sign(message(1), SEED);
        RuntimeException unavailable = new IllegalStateException("verifier unavailable");
        assertThatThrownBy(() -> verdicts.verify(signature, message(1), KEY, (s, m, k) -> {
            throw unavailable;
        })).isSameAs(unavailable);
        assertThatThrownBy(() -> verdicts.verify(signature, message(1), KEY, (s, m, k) -> {
            throw new LinkageError("verifier unavailable");
        })).isInstanceOf(LinkageError.class);
        assertThat(verdicts.size()).isZero();
        AtomicInteger calls = new AtomicInteger();
        assertThat(verdicts.verify(signature, message(1), KEY, counting(calls))).isTrue();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void aFailingKeyIsNoVerdictAndThePinnedVerifierDecides() {
        AtomicInteger digests = new AtomicInteger();
        SignatureVerdicts failing = new SignatureVerdicts(64, 16, () -> {
            digests.incrementAndGet();
            throw new IllegalStateException("no SHA-256");
        });
        byte[] signature = WalletEd25519.sign(message(1), SEED);
        byte[] forged = signature.clone();
        forged[9] ^= 1;
        AtomicInteger calls = new AtomicInteger();
        for (int round = 0; round < 2; round++) {
            assertThat(failing.verify(signature, message(1), KEY, counting(calls)))
                    .isEqualTo(WalletEd25519.verifyUncached(signature, message(1), KEY)).isTrue();
            assertThat(failing.verify(forged, message(1), KEY, counting(calls)))
                    .isEqualTo(WalletEd25519.verifyUncached(forged, message(1), KEY)).isFalse();
        }
        assertThat(digests.get()).isEqualTo(4);
        assertThat(calls.get()).isEqualTo(4); // computed every time: nothing could be kept
        assertThat(failing.size()).isZero();
        // The verifier's own exception still propagates.
        RuntimeException unavailable = new IllegalStateException("verifier unavailable");
        assertThatThrownBy(() -> failing.verify(signature, message(1), KEY, (s, m, k) -> {
            throw unavailable;
        })).isSameAs(unavailable);

        // A digest that fails part-way (after the salt) is no verdict either.
        SignatureVerdicts partWay = new SignatureVerdicts(64, 16, () -> new java.security.MessageDigest("broken") {
            int updates;

            @Override
            protected void engineUpdate(byte input) {
            }

            @Override
            protected void engineUpdate(byte[] input, int offset, int length) {
                if (++updates > 1) throw new IllegalStateException("digest failed");
            }

            @Override
            protected byte[] engineDigest() {
                return new byte[32];
            }

            @Override
            protected void engineReset() {
            }
        });
        assertThat(partWay.verify(forged, message(1), KEY, counting(calls))).isFalse();
        assertThat(partWay.verify(signature, message(1), KEY, counting(calls))).isTrue();
        assertThat(partWay.size()).isZero();
    }

    @Test
    void theMemoryStaysWithinItsBoundAndForgetsTheLeastRecentlyUsed() {
        SignatureVerdicts verdicts = new SignatureVerdicts(4); // four shards of one
        assertThat(verdicts.capacity()).isEqualTo(4);
        SignatureVerdicts single = new SignatureVerdicts(1);
        AtomicInteger calls = new AtomicInteger();
        byte[] first = WalletEd25519.sign(message(1), SEED);
        byte[] second = WalletEd25519.sign(message(2), SEED);
        single.verify(first, message(1), KEY, counting(calls));
        single.verify(second, message(2), KEY, counting(calls));
        assertThat(single.size()).isEqualTo(1);
        single.verify(second, message(2), KEY, counting(calls)); // kept
        assertThat(calls.get()).isEqualTo(2);
        single.verify(first, message(1), KEY, counting(calls)); // forgotten: computed again, same verdict
        assertThat(calls.get()).isEqualTo(3);

        SignatureVerdicts bounded = new SignatureVerdicts(256);
        for (int i = 0; i < 2_000; i++) {
            byte[] signature = new byte[64];
            signature[0] = (byte) i;
            signature[1] = (byte) (i >> 8);
            bounded.verify(signature, message(i), KEY, (s, m, k) -> false);
            assertThat(bounded.size()).isLessThanOrEqualTo(bounded.capacity());
        }
        assertThat(bounded.capacity()).isEqualTo(256);
        assertThat(bounded.size()).isGreaterThan(200); // every shard full, give or take the hash spread

        SignatureVerdicts lru = new SignatureVerdicts(3, 1);
        AtomicInteger lruCalls = new AtomicInteger();
        List<byte[]> signatures = new ArrayList<>();
        for (int i = 0; i < 4; i++) signatures.add(WalletEd25519.sign(message(i), SEED));
        for (int i = 0; i < 3; i++) lru.verify(signatures.get(i), message(i), KEY, counting(lruCalls));
        lru.verify(signatures.get(0), message(0), KEY, counting(lruCalls)); // the oldest, used again
        lru.verify(signatures.get(3), message(3), KEY, counting(lruCalls)); // full: forgets the least recently used
        assertThat(lruCalls.get()).isEqualTo(4);
        lru.verify(signatures.get(0), message(0), KEY, counting(lruCalls));
        assertThat(lruCalls.get()).isEqualTo(4);
        assertThat(lru.verify(signatures.get(1), message(1), KEY, counting(lruCalls))).isTrue(); // forgotten
        assertThat(lruCalls.get()).isEqualTo(5);
        assertThat(lru.size()).isEqualTo(3);
        assertThatThrownBy(() -> new SignatureVerdicts(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SignatureVerdicts(8, 3)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concurrentChecksAgreeWithTheRuleAndComputeEachAtMostOncePerRace() throws Exception {
        SignatureVerdicts verdicts = new SignatureVerdicts(1 << 12);
        int distinct = 200;
        List<byte[]> signatures = new ArrayList<>();
        List<Boolean> expected = new ArrayList<>();
        for (int i = 0; i < distinct; i++) {
            byte[] signature = WalletEd25519.sign(message(i), SEED);
            if (i % 3 == 0) signature[i % 64] ^= 1;
            signatures.add(signature);
            expected.add(WalletEd25519.verifyUncached(signature, message(i), KEY));
        }
        ConcurrentHashMap<Integer, AtomicInteger> computed = new ConcurrentHashMap<>();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<List<Boolean>>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    start.await();
                    List<Boolean> seen = new ArrayList<>();
                    for (int round = 0; round < 3; round++) {
                        for (int i = 0; i < distinct; i++) {
                            int index = i;
                            seen.add(verdicts.verify(signatures.get(i).clone(), message(i), KEY.clone(), (s, m, k) -> {
                                computed.computeIfAbsent(index, x -> new AtomicInteger()).incrementAndGet();
                                return WalletEd25519.verifyUncached(s, m, k);
                            }));
                        }
                    }
                    return seen;
                }));
            }
            start.countDown();
            for (Future<List<Boolean>> result : results) {
                List<Boolean> seen = result.get();
                for (int i = 0; i < seen.size(); i++) {
                    assertThat(seen.get(i)).isEqualTo(expected.get(i % distinct));
                }
            }
        } finally {
            pool.shutdownNow();
        }
        // Two threads may race to compute one check (each gets the rule's verdict), at most once per thread.
        assertThat(computed).hasSize(distinct);
        computed.values().forEach(count -> assertThat(count.get()).isBetween(1, threads));
        assertThat(verdicts.size()).isEqualTo(distinct);
    }
}
