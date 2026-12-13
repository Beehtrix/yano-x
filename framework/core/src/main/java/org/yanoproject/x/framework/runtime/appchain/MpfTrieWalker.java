package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.core.nibbles.Nibbles;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/**
 * Reads the committed MPF node graph directly, to enumerate a root's entries and to diff two roots (ADR-059 §7
 * framework addition 14). It decodes the three node shapes the trie persists by commitment hash: a branch (17 byte
 * strings: 16 child commitments, then the unused branch value), a leaf {@code [hp, value, key]} and an extension
 * {@code [hp, child]}. A test pins the walk against the trie's own enumeration.
 *
 * <p>The diff descends both tries together, one nibble at a time, and skips every subtree whose node and position
 * are identical on both sides, so its cost is about the number of changes times the depth. Entries come out in
 * ascending path order. The walker takes no lock: nodes are immutable by hash, and an export lease keeps the roots
 * it reads from being pruned.</p>
 */
final class MpfTrieWalker {
    private static final byte[] EMPTY_ROOT = new byte[32];

    /** One entry of a trie: its 32-byte path, its key (null in a keyless leaf) and its value. */
    record Entry(byte[] path, byte[] key, byte[] value) {
    }

    /** One difference between two tries at a path; {@code before} or {@code after} is null for an insert or delete. */
    record Change(byte[] path, Entry before, Entry after) {
    }

    private final NodeStore store;

    MpfTrieWalker(NodeStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /** Every entry under {@code root}, in ascending path order. The zero root is the empty trie. */
    void entries(byte[] root, Consumer<Entry> action) {
        if (isEmpty(root)) {
            return;
        }
        collect(new Ref(root, 0), new int[0], action);
    }

    /** Every path whose value differs between {@code base} and {@code target}, in ascending path order. */
    void diff(byte[] base, byte[] target, Consumer<Change> action) {
        Ref left = isEmpty(base) ? null : new Ref(base, 0);
        Ref right = isEmpty(target) ? null : new Ref(target, 0);
        diff(left, right, new int[0], action);
    }

    private void diff(Ref left, Ref right, int[] prefix, Consumer<Change> action) {
        if (left == null && right == null || left != null && left.sameAs(right)) {
            return;
        }
        if (left == null) {
            collect(right, prefix, entry -> action.accept(new Change(entry.path, null, entry)));
            return;
        }
        if (right == null) {
            collect(left, prefix, entry -> action.accept(new Change(entry.path, entry, null)));
            return;
        }
        Node leftNode = load(left.hash);
        Node rightNode = load(right.hash);
        if (leftNode.leaf()) {
            Entry single = entry(concat(prefix, tail(leftNode, left)), leftNode);
            mergeOne(single, true, right, prefix, action);
            return;
        }
        if (rightNode.leaf()) {
            Entry single = entry(concat(prefix, tail(rightNode, right)), rightNode);
            mergeOne(single, false, left, prefix, action);
            return;
        }
        for (int nibble = 0; nibble < 16; nibble++) {
            Ref leftChild = child(left, leftNode, nibble);
            Ref rightChild = child(right, rightNode, nibble);
            if (leftChild != null || rightChild != null) {
                diff(leftChild, rightChild, append(prefix, nibble), action);
            }
        }
    }

    /**
     * Diffs one leaf against a subtree by streaming the subtree in path order with the single entry as an ordered
     * cursor of one, so no side is ever held in memory.
     */
    private void mergeOne(Entry single, boolean singleIsBefore, Ref subtree, int[] prefix,
                          Consumer<Change> action) {
        boolean[] pending = {true};
        collect(subtree, prefix, entry -> {
            if (pending[0]) {
                int order = Arrays.compareUnsigned(single.path, entry.path);
                if (order < 0) {
                    action.accept(oneSided(single, singleIsBefore));
                    pending[0] = false;
                } else if (order == 0) {
                    pending[0] = false;
                    if (!Arrays.equals(single.value, entry.value)) {
                        action.accept(singleIsBefore ? new Change(entry.path, single, entry)
                                : new Change(entry.path, entry, single));
                    }
                    return;
                }
            }
            action.accept(oneSided(entry, !singleIsBefore));
        });
        if (pending[0]) {
            action.accept(oneSided(single, singleIsBefore));
        }
    }

    private static Change oneSided(Entry entry, boolean before) {
        return before ? new Change(entry.path, entry, null) : new Change(entry.path, null, entry);
    }

    private static int[] tail(Node leaf, Ref ref) {
        return Arrays.copyOfRange(leaf.hp, ref.offset, leaf.hp.length);
    }

    private void collect(Ref ref, int[] prefix, Consumer<Entry> action) {
        Node node = load(ref.hash);
        if (node.leaf()) {
            int[] full = concat(prefix, Arrays.copyOfRange(node.hp, ref.offset, node.hp.length));
            action.accept(entry(full, node));
            return;
        }
        for (int nibble = 0; nibble < 16; nibble++) {
            Ref child = child(ref, node, nibble);
            if (child != null) {
                collect(child, append(prefix, nibble), action);
            }
        }
    }

    /** The child of a branch-like position at {@code nibble}, or null. */
    private Ref child(Ref ref, Node node, int nibble) {
        if (node.extension()) {
            if (ref.offset >= node.hp.length) {
                throw new IllegalStateException("MPF extension position past its path");
            }
            if (node.hp[ref.offset] != nibble) {
                return null;
            }
            return normalize(new Ref(ref.hash, ref.offset + 1), node);
        }
        if (ref.offset != 0) {
            throw new IllegalStateException("MPF branch reached at a non-zero offset");
        }
        byte[] childHash = node.children[nibble];
        return childHash == null ? null : new Ref(childHash, 0);
    }

    /** An extension position at its path's end is its child node. */
    private static Ref normalize(Ref ref, Node node) {
        if (node.extension() && ref.offset == node.hp.length) {
            return new Ref(node.child, 0);
        }
        return ref;
    }

    private Node load(byte[] hash) {
        // ADR-059 addition 14: an export is cooperatively cancellable, so shutdown never closes the store under it.
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("state export cancelled");
        }
        byte[] bytes = store.get(hash);
        if (bytes == null) {
            throw new IllegalStateException("MPF node missing from the store; its root was pruned");
        }
        return Node.decode(bytes);
    }

    private static Entry entry(int[] nibbles, Node leaf) {
        if (nibbles.length != 64) {
            throw new IllegalStateException("MPF leaf path is " + nibbles.length + " nibbles, expected 64");
        }
        byte[] path = Nibbles.fromNibbles(nibbles);
        if (leaf.key != null && !Arrays.equals(Blake2bUtil.blake2bHash256(leaf.key), path)) {
            throw new IllegalStateException("MPF leaf key does not hash to its path");
        }
        return new Entry(path, leaf.key, leaf.value);
    }

    private static int[] append(int[] prefix, int nibble) {
        int[] next = Arrays.copyOf(prefix, prefix.length + 1);
        next[prefix.length] = nibble;
        return next;
    }

    private static int[] concat(int[] left, int[] right) {
        int[] all = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, all, left.length, right.length);
        return all;
    }

    private static boolean isEmpty(byte[] root) {
        return root == null || Arrays.equals(root, EMPTY_ROOT);
    }

    /** A position: a node, and how many nibbles of an extension's path are already consumed. */
    private record Ref(byte[] hash, int offset) {
        boolean sameAs(Ref other) {
            return other != null && offset == other.offset && Arrays.equals(hash, other.hash);
        }
    }

    /** A decoded node. */
    private record Node(byte[][] children, int[] hp, byte[] value, byte[] key, byte[] child) {
        boolean leaf() {
            return children == null && child == null;
        }

        boolean extension() {
            return child != null;
        }

        static Node decode(byte[] bytes) {
            CanonicalCborReader reader = CanonicalCborReader.of(bytes);
            long items = reader.readArrayHeader();
            if (items == 17) {
                byte[][] children = new byte[16][];
                for (int i = 0; i < 16; i++) {
                    byte[] ref = reader.readBytes(0, 64);
                    children[i] = ref.length == 0 ? null : ref;
                }
                if (reader.readBytes(0, Integer.MAX_VALUE).length != 0) {
                    throw new IllegalStateException("MPF branch carries a value; every path is 32 bytes");
                }
                reader.requireEnd();
                return new Node(children, null, null, null, null);
            }
            if (items != 2 && items != 3) {
                throw new IllegalStateException("unknown MPF node shape of " + items + " items");
            }
            Nibbles.HP hp = Nibbles.unpackHP(reader.readBytes(1, 64));
            if (hp.isLeaf) {
                byte[] value = reader.readBytes(0, Integer.MAX_VALUE);
                byte[] key = items == 3 ? reader.readBytes(0, Integer.MAX_VALUE) : null;
                reader.requireEnd();
                return new Node(null, hp.nibbles, value, key, null);
            }
            if (items != 2) {
                throw new IllegalStateException("MPF extension with a key");
            }
            byte[] child = reader.readBytes(1, 64);
            reader.requireEnd();
            return new Node(null, hp.nibbles, null, null, child);
        }
    }
}
