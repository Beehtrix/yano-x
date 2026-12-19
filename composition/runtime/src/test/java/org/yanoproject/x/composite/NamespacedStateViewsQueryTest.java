package org.yanoproject.x.composite;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;

import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A component's scoped query context passes the chain's committed height and committed block time through
 * unchanged, so a component judges a time-bound fact at the same block time as a standalone machine would.
 */
class NamespacedStateViewsQueryTest {
    static AppQueryContext chain(long height, OptionalLong time) {
        return new AppQueryContext() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public long committedHeight() { return height; }
            @Override public OptionalLong committedBlockTimestampMs() { return time; }
        };
    }

    @Test
    void theScopedQueryDelegatesTheCommittedHeightAndBlockTime() {
        AppQueryContext scoped = NamespacedStateViews.query("payments",
                chain(42, OptionalLong.of(1_764_000_000_000L)));
        assertThat(scoped.committedHeight()).isEqualTo(42);
        assertThat(scoped.committedBlockTimestampMs()).hasValue(1_764_000_000_000L);
        assertThat(NamespacedStateViews.query("payments", chain(0, OptionalLong.empty())).committedBlockTimestampMs())
                .isEmpty();
    }
}
