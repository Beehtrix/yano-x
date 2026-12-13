package org.yanoproject.x.framework.publication;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Where the {@link RebuildClient} keeps the disclosed entries of the state it rebuilds: the keys and values that
 * exit discovery reads (claims, deposits, accounts and so on), which the pre-hashed trie holds only as hashes. The
 * client writes only verified entries: a checkpoint's once it verifies, then each change set's puts, replacements
 * and deletes in order. On a failed rebuild it clears the store.
 */
public interface DisclosedValues {

    /** Records the disclosed entry at {@code path}, replacing any earlier value. */
    void put(byte[] path, byte[] key, byte[] value);

    /** Forgets whatever entry is recorded at {@code path}. */
    void remove(byte[] path);

    /** Forgets everything. */
    void clear();

    /** A store in memory. */
    static InMemory inMemory() {
        return new InMemory();
    }

    /** One disclosed entry. */
    record Entry(byte[] key, byte[] value) {
        public Entry {
            key = key.clone();
            value = value.clone();
        }

        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
    }

    /** A store in memory, with lookups by key and key prefix. Not thread-safe. */
    final class InMemory implements DisclosedValues {
        private final Map<ByteBuffer, Entry> byPath = new TreeMap<>(
                (left, right) -> Arrays.compareUnsigned(left.array(), right.array()));

        @Override
        public void put(byte[] path, byte[] key, byte[] value) {
            byPath.put(ByteBuffer.wrap(Objects.requireNonNull(path, "path").clone()), new Entry(key, value));
        }

        @Override
        public void remove(byte[] path) {
            byPath.remove(ByteBuffer.wrap(Objects.requireNonNull(path, "path")));
        }

        @Override
        public void clear() {
            byPath.clear();
        }

        /** The value of {@code key}, if it is disclosed and present. */
        public Optional<byte[]> get(byte[] key) {
            return byPath.values().stream().filter(entry -> Arrays.equals(entry.key, key)).findFirst()
                    .map(Entry::value);
        }

        /** Every entry whose key starts with {@code prefix}, in unsigned key order. */
        public List<Entry> withKeyPrefix(byte[] prefix) {
            List<Entry> matches = new ArrayList<>();
            for (Entry entry : byPath.values()) {
                if (entry.key.length >= prefix.length
                        && Arrays.equals(entry.key, 0, prefix.length, prefix, 0, prefix.length)) {
                    matches.add(entry);
                }
            }
            matches.sort((left, right) -> Arrays.compareUnsigned(left.key, right.key));
            return matches;
        }

        /** How many entries are recorded. */
        public int size() {
            return byPath.size();
        }
    }
}
