package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.core.api.HashFunction;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.commitment.MpfCommitmentScheme;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A Merkle Patricia Forestry trie loaded in pre-hashed form (ADR-059 D8g §7, design Appendix A.1): every entry is
 * inserted as {@code put(path, valueHash)}, so redacted entries load as easily as full ones.
 *
 * <p>The trie's hash function returns a 32-byte input unchanged and hashes anything else with blake2b-256.
 * {@code MpfTrie} applies that function only to the key, to leaf values and to the 64-byte pairs of its 16-way
 * Merkle steps, and commits with a separate scheme. Every path and value hash is 32 bytes, so every root and every
 * proof wire equals that of a normal trie holding the original keys and values. A test pins this.</p>
 *
 * <p>Not thread-safe.</p>
 */
public final class PrehashedTrie {
    /** blake2b-256, except that a 32-byte input is already a digest. */
    static final HashFunction PREHASHED = input -> input.length == PublicationFormat.HASH_BYTES
            ? input.clone() : Blake2bUtil.blake2bHash256(input);

    private static final byte[] EMPTY_ROOT = new byte[32];

    private final MpfTrie trie;

    /** An empty trie over {@code store}. */
    public PrehashedTrie(NodeStore store) {
        this.trie = new MpfTrie(Objects.requireNonNull(store, "store"), PREHASHED, null,
                new MpfCommitmentScheme(Blake2bUtil::blake2bHash256));
    }

    /** An empty trie in memory. */
    public static PrehashedTrie inMemory() {
        return new PrehashedTrie(new MemoryNodeStore());
    }

    /** The root, 32 zero bytes when empty. */
    public byte[] rootHash() {
        byte[] root = trie.getRootHash();
        return root != null ? root : EMPTY_ROOT.clone();
    }

    /** Loads one checkpoint entry; its path must be absent. */
    public void load(StateEntry entry) {
        if (entry instanceof StateEntry.Delete) {
            throw new IllegalArgumentException("a checkpoint holds no deletes");
        }
        byte[] path = entry.path();
        if (trie.get(path) != null) {
            throw new IllegalArgumentException("a checkpoint entry repeats a path");
        }
        trie.put(path, entry.valueHash());
    }

    /**
     * Applies one change-set entry, refusing a no-op: a put of the value hash the path already has, or a delete of
     * an absent path.
     */
    public void apply(StateEntry entry) {
        byte[] path = entry.path();
        byte[] current = trie.get(path);
        if (entry instanceof StateEntry.Delete) {
            if (current == null) {
                throw new IllegalArgumentException("a change set deletes an absent path");
            }
            trie.delete(path);
            return;
        }
        byte[] valueHash = entry.valueHash();
        if (current != null && Arrays.equals(current, valueHash)) {
            throw new IllegalArgumentException("a change set puts an unchanged value");
        }
        trie.put(path, valueHash);
    }

    /** The value hash at {@code path}, if present. */
    public Optional<byte[]> valueHash(byte[] path) {
        return Optional.ofNullable(trie.get(requirePath(path)));
    }

    /**
     * The proof wire for the entry at {@code path}: an inclusion proof when it is present, an absence proof
     * otherwise. It is byte-identical to what a node serves for the original key; verify it with the original key
     * and value against the root.
     */
    public Optional<byte[]> proofWire(byte[] path) {
        return trie.getProofWire(requirePath(path));
    }

    /** The proof wire for an original state key. */
    public Optional<byte[]> proofWireForKey(byte[] key) {
        return proofWire(Blake2bUtil.blake2bHash256(Objects.requireNonNull(key, "key")));
    }

    private static byte[] requirePath(byte[] path) {
        if (path == null || path.length != PublicationFormat.HASH_BYTES) {
            throw new IllegalArgumentException("paths are 32 bytes");
        }
        return path;
    }

    /** A plain in-memory node store. */
    public static final class MemoryNodeStore implements NodeStore {
        private final Map<ByteBuffer, byte[]> nodes = new HashMap<>();

        @Override
        public byte[] get(byte[] key) {
            byte[] value = nodes.get(ByteBuffer.wrap(key));
            return value != null ? value.clone() : null;
        }

        @Override
        public void put(byte[] key, byte[] value) {
            nodes.put(ByteBuffer.wrap(key.clone()), value.clone());
        }

        @Override
        public void delete(byte[] key) {
            nodes.remove(ByteBuffer.wrap(key));
        }
    }
}
