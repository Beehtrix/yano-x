package org.yanoproject.x.framework.api.appchain.effects;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The count-bound binary Merkle commitment over an ordered list of 32-byte hashes, shared by the effects root
 * ({@link FxKeys}) and the outcome root ({@code OutcomeKeys}). Each user names its own domain, so the two
 * commitments can never be confused.
 *
 * <p>The tree uses blake2b-256 over the 64-byte concatenation of each pair. An odd node at the end of a level
 * passes through to the next level unchanged and is never duplicated, so lists that differ only by a repeated
 * trailing leaf produce different roots. The raw root is bound to the list length:
 * {@code blake2b-256(domain ‖ u32 count ‖ raw)}. An empty list commits to 32 zero bytes.</p>
 *
 * <p>A proof has exactly one step per tree level, including explicit {@link EffectProofSide#PASS_THROUGH} steps,
 * so its shape is fixed by the leaf index and the count.</p>
 */
public final class ListCommitment {
    private final byte[] domain;
    private final int maxLeaves;

    /**
     * @param domain    the domain separation tag bound into every root, such as {@code "yano:fx:list-root:v1"}
     * @param maxLeaves the largest list this commitment accepts
     */
    public ListCommitment(String domain, int maxLeaves) {
        Objects.requireNonNull(domain, "domain");
        if (domain.isEmpty() || maxLeaves < 1) {
            throw new IllegalArgumentException("a list commitment needs a domain and a positive leaf bound");
        }
        this.domain = domain.getBytes(StandardCharsets.UTF_8);
        this.maxLeaves = maxLeaves;
    }

    /** The bound commitment of {@code leafHashes}; 32 zero bytes for an empty list. */
    public byte[] root(List<byte[]> leafHashes) {
        if (leafHashes == null || leafHashes.isEmpty()) {
            return new byte[32];
        }
        List<byte[]> level = checkedLeaves(leafHashes);
        while (level.size() > 1) {
            level = nextLevel(level);
        }
        return bindCount(leafHashes.size(), level.getFirst());
    }

    /** The ordered Merkle path of the leaf at {@code index}. */
    public List<EffectProofStep> proof(List<byte[]> leafHashes, int index) {
        if (leafHashes == null || leafHashes.isEmpty()) {
            throw new IllegalArgumentException("leaf hashes must not be empty");
        }
        if (index < 0 || index >= leafHashes.size()) {
            throw new IllegalArgumentException("leaf index out of range");
        }
        List<byte[]> level = checkedLeaves(leafHashes);
        List<EffectProofStep> path = new ArrayList<>();
        int position = index;
        while (level.size() > 1) {
            if ((position & 1) == 1) {
                path.add(new EffectProofStep(EffectProofSide.LEFT, level.get(position - 1)));
            } else if (position + 1 < level.size()) {
                path.add(new EffectProofStep(EffectProofSide.RIGHT, level.get(position + 1)));
            } else {
                path.add(new EffectProofStep(EffectProofSide.PASS_THROUGH, new byte[0]));
            }
            level = nextLevel(level);
            position /= 2;
        }
        return List.copyOf(path);
    }

    /**
     * True when {@code leafHash} at {@code index} of a list of {@code count} leaves folds through {@code path},
     * whose shape must be exactly the one {@link #proof} produces for that index and count, to
     * {@code expectedRoot}. Never throws.
     */
    public boolean verify(byte[] leafHash, int index, int count, List<EffectProofStep> path, byte[] expectedRoot) {
        if (leafHash == null || leafHash.length != 32 || expectedRoot == null || expectedRoot.length != 32
                || count <= 0 || count > maxLeaves || index < 0 || index >= count || path == null) {
            return false;
        }
        byte[] value = leafHash;
        int position = index;
        int width = count;
        int stepIndex = 0;
        try {
            while (width > 1) {
                if (stepIndex >= path.size()) {
                    return false;
                }
                EffectProofStep step = path.get(stepIndex++);
                EffectProofSide expectedSide;
                if ((position & 1) == 1) {
                    expectedSide = EffectProofSide.LEFT;
                } else if (position + 1 < width) {
                    expectedSide = EffectProofSide.RIGHT;
                } else {
                    expectedSide = EffectProofSide.PASS_THROUGH;
                }
                if (step == null || step.side() != expectedSide) {
                    return false;
                }
                value = switch (expectedSide) {
                    case LEFT -> hashPair(step.siblingHash(), value);
                    case RIGHT -> hashPair(value, step.siblingHash());
                    case PASS_THROUGH -> value;
                };
                position /= 2;
                width = width / 2 + width % 2;
            }
            return stepIndex == path.size() && Arrays.equals(bindCount(count, value), expectedRoot);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * A streaming builder of the root and of one leaf's path, for lists too large to hold: it keeps one pending
     * node per tree level, so memory is logarithmic in {@code count}. Add exactly {@code count} leaf hashes in order.
     */
    public Streaming streaming(int count, int index) {
        return new Streaming(count, index);
    }

    /** See {@link #streaming(int, int)}. Not thread-safe. */
    public final class Streaming {
        private final int count;
        private final int index;
        private final List<byte[]> pending = new ArrayList<>();
        private final List<EffectProofStep> path = new ArrayList<>();
        private final List<Integer> widths = new ArrayList<>();
        private int added;
        private byte[] top;

        private Streaming(int count, int index) {
            if (count < 1 || count > maxLeaves || index < 0 || index >= count) {
                throw new IllegalArgumentException("invalid streaming list commitment");
            }
            this.count = count;
            this.index = index;
            for (int width = count; ; width = width / 2 + width % 2) {
                widths.add(width);
                pending.add(null);
                if (width == 1) {
                    break;
                }
            }
            path.addAll(Collections.nCopies(widths.size() - 1, null));
        }

        /** Adds the next leaf hash. */
        public void add(byte[] leafHash) {
            if (leafHash == null || leafHash.length != 32) {
                throw new IllegalArgumentException("leaf hashes must be 32 bytes");
            }
            if (added >= count) {
                throw new IllegalStateException("more leaves than the declared count");
            }
            push(0, added++, leafHash.clone());
        }

        private void push(int level, int position, byte[] node) {
            int width = widths.get(level);
            if (width == 1) {
                top = node;
                return;
            }
            int target = index >>> level;
            if (position == width - 1 && (width & 1) == 1) {
                if (position == target) {
                    path.set(level, new EffectProofStep(EffectProofSide.PASS_THROUGH, new byte[0]));
                }
                push(level + 1, position / 2, node);
                return;
            }
            if ((position & 1) == 0) {
                pending.set(level, node);
                if (position + 1 == target) {
                    path.set(level, new EffectProofStep(EffectProofSide.LEFT, node));
                }
                return;
            }
            byte[] left = pending.get(level);
            pending.set(level, null);
            if (position == target) {
                path.set(level, new EffectProofStep(EffectProofSide.LEFT, left));
            } else if (position - 1 == target) {
                path.set(level, new EffectProofStep(EffectProofSide.RIGHT, node));
            }
            push(level + 1, position / 2, hashPair(left, node));
        }

        /** The bound root, once every leaf is added. */
        public byte[] root() {
            requireComplete();
            return bindCount(count, top);
        }

        /** The path of the leaf at {@code index}, once every leaf is added. */
        public List<EffectProofStep> path() {
            requireComplete();
            return List.copyOf(path);
        }

        private void requireComplete() {
            if (added != count) {
                throw new IllegalStateException("added " + added + " of " + count + " leaves");
            }
        }
    }

    private List<byte[]> checkedLeaves(List<byte[]> leafHashes) {
        if (leafHashes.size() > maxLeaves) {
            throw new IllegalArgumentException("Too many leaf hashes: " + leafHashes.size() + " > " + maxLeaves);
        }
        for (byte[] hash : leafHashes) {
            if (hash == null || hash.length != 32) {
                throw new IllegalArgumentException("leaf hashes must be 32 bytes");
            }
        }
        return new ArrayList<>(leafHashes);
    }

    private static List<byte[]> nextLevel(List<byte[]> level) {
        List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
        for (int i = 0; i + 1 < level.size(); i += 2) {
            next.add(hashPair(level.get(i), level.get(i + 1)));
        }
        if ((level.size() & 1) == 1) {
            next.add(level.getLast()); // pass through, never duplicated
        }
        return next;
    }

    private static byte[] hashPair(byte[] left, byte[] right) {
        if (left == null || right == null || left.length != 32 || right.length != 32) {
            throw new IllegalArgumentException("Merkle nodes must be 32 bytes");
        }
        byte[] combined = new byte[64];
        System.arraycopy(left, 0, combined, 0, 32);
        System.arraycopy(right, 0, combined, 32, 32);
        return Blake2bUtil.blake2bHash256(combined);
    }

    private byte[] bindCount(int count, byte[] rawRoot) {
        ByteBuffer commitment = ByteBuffer.allocate(domain.length + Integer.BYTES + rawRoot.length);
        commitment.put(domain).putInt(count).put(rawRoot);
        return Blake2bUtil.blake2bHash256(commitment.array());
    }
}
