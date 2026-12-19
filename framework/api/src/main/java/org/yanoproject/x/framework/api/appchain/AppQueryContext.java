package org.yanoproject.x.framework.api.appchain;

/**
 * Root-fixed committed-state view supplied for one state-machine query.
 *
 * <p>The context is valid only while the query callback is executing. A
 * runtime rejects every read after the callback returns, including reads from
 * plugin-created threads that retained the instance. Query implementations
 * must not start child work that outlives the callback.</p>
 */
public interface AppQueryContext extends AppStateReader {

    /** Finalized app-chain height whose post-state is exposed by this context. */
    long committedHeight();

    /**
     * The timestamp of the committed block at {@link #committedHeight()}, the block time a transition at that height
     * judged against; empty before the first block or when this context cannot tell. A query that judges a time-bound
     * fact "now" uses it instead of the node's clock, so every member answers alike for one height.
     */
    default java.util.OptionalLong committedBlockTimestampMs() {
        return java.util.OptionalLong.empty();
    }

    /** True only while the selected logical snapshot is locally proof-serving. */
    default boolean authenticatedSnapshotOnline(String seriesId, long sequence) {
        return false;
    }

    /**
     * Read one value from a locally online authenticated snapshot. Absence is
     * a proven logical absence only when {@link #authenticatedSnapshotOnline}
     * returned true for the same series and sequence.
     */
    default java.util.Optional<byte[]> authenticatedSnapshotValue(
            String seriesId, long sequence, byte[] canonicalKey) {
        return java.util.Optional.empty();
    }
}
