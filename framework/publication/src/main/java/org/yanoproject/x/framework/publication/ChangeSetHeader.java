package org.yanoproject.x.framework.publication;

import java.util.Arrays;
import java.util.Objects;

/**
 * The header of a {@code state-change-set-v1}: the entries that differ between the root of the anchor an advance
 * spends ({@code baseRoot}) and the advance's own root ({@code stateRoot}). The bootstrap's zero root stands for the
 * empty trie, so the first advance's change set is the whole (redacted) state. Change sets chain by root: each
 * names its base, and the next names this root as its base.
 *
 * @param identity   the chain identity, equal to the anchor datum's
 * @param baseRoot   the root the change set applies to
 * @param stateRoot  the root it produces
 * @param disclosure the disclosure rules the entries follow
 * @param entryCount how many entries follow
 */
public record ChangeSetHeader(PublicationIdentity identity, byte[] baseRoot, byte[] stateRoot,
                              DisclosureRules disclosure, long entryCount) {

    public ChangeSetHeader {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(disclosure, "disclosure");
        if (baseRoot == null || baseRoot.length != 32 || stateRoot == null || stateRoot.length != 32) {
            throw new IllegalArgumentException("roots must be 32 bytes");
        }
        if (entryCount < 0) {
            throw new IllegalArgumentException("entry count must not be negative");
        }
        baseRoot = baseRoot.clone();
        stateRoot = stateRoot.clone();
    }

    @Override public byte[] baseRoot() { return baseRoot.clone(); }
    @Override public byte[] stateRoot() { return stateRoot.clone(); }

    @Override
    public boolean equals(Object other) {
        return other instanceof ChangeSetHeader that && identity.equals(that.identity)
                && Arrays.equals(baseRoot, that.baseRoot) && Arrays.equals(stateRoot, that.stateRoot)
                && disclosure.equals(that.disclosure) && entryCount == that.entryCount;
    }

    @Override
    public int hashCode() {
        return Objects.hash(identity, Arrays.hashCode(baseRoot), Arrays.hashCode(stateRoot), disclosure,
                entryCount);
    }
}
