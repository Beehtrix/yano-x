package org.yanoproject.x.framework.api.appchain.state;

import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;

import java.util.Collection;
import java.util.Optional;

/** Side-effect-free candidate state with read-your-writes semantics. */
public interface CandidateState extends AppStateWriter, AutoCloseable {
    long baseHeight();

    byte[] baseRoot();

    long targetHeight();

    /**
     * Advisory (ADR-067 D6, M1): reads the values these keys have at the block's base into a block-scoped read cache,
     * in the background, so later {@link #get} calls find them. It never changes what a read returns: a key the block
     * has written or deleted is answered from the block's own writes. It need not wait for the reads, and never fails
     * the block; a backend that cannot read ahead ignores it. The keys are copied before it returns. Like
     * {@link #get}, {@link #put} and {@link #stateRoot}, it is called on the thread that applies the block.
     */
    default void prefetch(Collection<byte[]> keys) {
    }

    /**
     * ADR-067 D6 (M2): a read-only view of this candidate as it stands now, safe for concurrent {@code get} from many
     * threads and not affected by later writes to the candidate. Values are copies; {@code stateRoot()} throws. Each
     * call opens a new write layer above the view, whose keys {@link #writtenSinceFreeze} reports. The view stays
     * valid until the candidate's next root computation, prepare or discard, which retire it first. Empty when the
     * backend cannot provide one; then the parallel executor runs every task in order. Called on the thread that
     * applies the block.
     */
    default Optional<AppStateReader> concurrentReader() {
        return Optional.empty();
    }

    /**
     * ADR-067 D6 (M2): whether any path (the machine's writer or a framework kernel's captured writer) has put or
     * deleted {@code key}, compared by content, since the last {@link #concurrentReader()} call. Thread that applies
     * the block only.
     *
     * @throws UnsupportedOperationException when the backend provides no concurrent reader
     * @throws IllegalStateException when no reader was opened
     */
    default boolean writtenSinceFreeze(byte[] key) {
        throw new UnsupportedOperationException("this candidate provides no concurrent reader");
    }

    PreparedStateCommit prepare();

    void discard();

    boolean closed();

    @Override
    default long committedHeight() {
        return baseHeight();
    }

    @Override
    default void close() {
        discard();
    }
}
