package org.yanoproject.x.walletauth.internal;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * A bounded, node-local memory of the verdicts {@link WalletEd25519}'s pinned rule returned, so that a signature the
 * node already verified (at submission, in the proposer's admission, ahead of a block's ordered rules) is not verified
 * again. A verdict is a pure function of the three byte strings, so answering from here never changes an outcome.
 *
 * <p>Only a {@code true} or {@code false} the verifier returned is kept; an exception is no verdict, propagates, and
 * leaves nothing behind. Each verdict is kept under a SHA-256 digest of the signature, message and public key, each
 * length-prefixed, after a random salt drawn once per instance: a caller cannot choose bytes whose digest matches
 * another check's. The memory is least-recently-used per shard, at most {@code capacity} verdicts in all. It is not
 * consensus state: what it holds, and its salt, differ between nodes and restarts, and change only how often the rule
 * is computed. A failure of the memory itself (computing a key, a lookup) is never a verdict either: the check is then
 * computed by the verifier, as without the memory.</p>
 */
final class SignatureVerdicts {
    private static final int MAX_SHARDS = 16;
    private static final int SALT_BYTES = 32;

    private final Shard[] shards;
    private final byte[] salt = new byte[SALT_BYTES];
    /** A fresh SHA-256 digest for each key; a seam for tests that make it fail. */
    private final Supplier<MessageDigest> digests;
    private final LongAdder computed = new LongAdder();

    /** At most {@code capacity} verdicts, in up to 16 shards of equal size. */
    SignatureVerdicts(int capacity) {
        this(capacity, Math.min(MAX_SHARDS, Integer.highestOneBit(Math.max(1, capacity))));
    }

    /** At most {@code capacity} verdicts in {@code shards} shards (a power of two) of equal size. */
    SignatureVerdicts(int capacity, int shards) {
        this(capacity, shards, SignatureVerdicts::sha256);
    }

    /** With {@code digests} in place of the JDK's SHA-256, for tests that make key construction fail. */
    SignatureVerdicts(int capacity, int shards, Supplier<MessageDigest> digests) {
        if (shards < 1 || Integer.bitCount(shards) != 1 || capacity < shards) {
            throw new IllegalArgumentException("invalid verdict memory bounds: capacity " + capacity + ", shards "
                    + shards);
        }
        this.shards = new Shard[shards];
        for (int i = 0; i < shards; i++) this.shards[i] = new Shard(capacity / shards);
        this.digests = digests;
        drawSalt(salt);
    }

    /**
     * The salt only spreads keys; correctness rests on the digest binding all three byte strings. So a random source
     * that fails must not stop the class from loading (every check would then fail): the salt falls back to the clock.
     */
    private static void drawSalt(byte[] salt) {
        try {
            new SecureRandom().nextBytes(salt);
        } catch (RuntimeException | LinkageError unavailable) {
            ByteBuffer.wrap(salt).putLong(System.nanoTime()).putLong(System.currentTimeMillis())
                    .putInt(System.identityHashCode(salt));
        }
    }

    /**
     * The verdict on these exact bytes: the one kept, or else {@code verifier}'s, which is then kept. What
     * {@code verifier} throws propagates and nothing is kept. When the memory itself fails, {@code verifier} decides
     * the check alone. The caller must not change the arrays during the call.
     */
    boolean verify(byte[] signature, byte[] message, byte[] publicKey, WalletEd25519.Verifier verifier) {
        Key key;
        Shard shard;
        Boolean known;
        try {
            key = key(signature, message, publicKey);
            shard = shards[key.shard(shards.length)];
            known = shard.get(key);
        } catch (RuntimeException | LinkageError memoryFailure) {
            return verifier.verify(signature, message, publicKey); // never a verdict of the memory's own
        }
        if (known != null) return known;
        boolean verdict = verifier.verify(signature, message, publicKey);
        computed.increment();
        try {
            shard.put(key, verdict);
        } catch (RuntimeException | LinkageError memoryFailure) {
            // Not kept: a later check computes it again.
        }
        return verdict;
    }

    /** How many verdicts the verifier has computed for this memory (each one kept, until forgotten). */
    long computed() {
        return computed.sum();
    }

    /** The verdicts kept now, over all shards. */
    int size() {
        int size = 0;
        for (Shard shard : shards) size += shard.size();
        return size;
    }

    /** The most verdicts kept at once. */
    int capacity() {
        return shards.length * shards[0].capacity;
    }

    private Key key(byte[] signature, byte[] message, byte[] publicKey) {
        MessageDigest digest = digests.get();
        digest.update(salt);
        ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
        for (byte[] part : new byte[][] {signature, message, publicKey}) {
            digest.update(length.putInt(0, part.length).array());
            digest.update(part);
        }
        return new Key(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is unavailable", missing);
        }
    }

    /**
     * A 32-byte salted digest. Its four leading bytes are its hash in a shard's map, and its last byte picks the shard;
     * the two are independent, and both uniformly distributed.
     */
    private record Key(byte[] digest) {
        int shard(int shards) {
            return (digest[digest.length - 1] & 0xFF) & (shards - 1);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Arrays.equals(digest, key.digest);
        }

        @Override
        public int hashCode() {
            return ByteBuffer.wrap(digest).getInt();
        }
    }

    /** One shard: a least-recently-used map under its own lock. */
    private static final class Shard {
        final int capacity;
        private final LinkedHashMap<Key, Boolean> verdicts;

        Shard(int capacity) {
            this.capacity = capacity;
            this.verdicts = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Key, Boolean> eldest) {
                    return size() > Shard.this.capacity;
                }
            };
        }

        synchronized Boolean get(Key key) {
            return verdicts.get(key);
        }

        synchronized void put(Key key, boolean verdict) {
            verdicts.put(key, verdict);
        }

        synchronized int size() {
            return verdicts.size();
        }
    }
}
