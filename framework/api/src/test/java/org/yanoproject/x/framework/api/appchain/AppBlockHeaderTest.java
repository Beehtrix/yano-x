package org.yanoproject.x.framework.api.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppBlockHeaderTest {
    @Test void completeHeaderReproducesFullBlockAndCommitDigestsAcrossViews() {
        for (int view = 0; view < 10; view++) {
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "header-é", 7, filled(1), view,
                    filled(2), 42, filled(3), 1234, filled(4), filled(5), List.of(), filled(6),
                    view == 0 ? new byte[0] : new byte[]{1, 2, (byte) view}, FinalityCert.empty());
            AppBlockHeader header = AppBlockHeader.from(block);
            assertThat(header.blockHash()).isEqualTo(AppBlockCodec.blockHash(block));
            assertThat(header.valueHash()).isEqualTo(AppBlockCodec.valueHash(block));
            assertThat(header.commitDigest(view)).isEqualTo(ConsensusDigests.commit(block, view));
            assertThat(header.commitDigest(view)).isEqualTo(ConsensusDigests.certifiedCommit(block));
            assertThat(header.commitDigest(view)).isNotEqualTo(header.blockHash());
            assertThat(header.commitDigest(view)).isNotEqualTo(ConsensusDigests.prepare(block, view));
            assertThat(header.commitDigest(view + 1)).isEqualTo(ConsensusDigests.commit(block, view + 1))
                    .isEqualTo(ConsensusDigests.certifiedCommit(block.withCert(
                            FinalityCert.of(view, view + 1, List.of()))))
                    .isNotEqualTo(header.commitDigest(view));
            int headerView = view;
            if (view > 0) {
                assertThatThrownBy(() -> header.commitDigest(headerView - 1))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            header.stateRoot()[0] = 99;
            header.justificationDigest()[0] = 99;
            assertThat(header.blockHash()).isEqualTo(AppBlockCodec.blockHash(block));
        }
    }

    @Test void rejectsIncompleteOrMalformedCurrentHeaders() {
        assertThatThrownBy(() -> new AppBlockHeader(AppBlock.BLOCK_VERSION, "chain", 1,
                new byte[0], 0, filled(1), 0, new byte[0], 0, filled(2), filled(3), filled(4), filled(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AppBlockHeader(1, "chain", 1,
                filled(0), 0, filled(1), 0, new byte[0], 0, filled(2), filled(3), filled(4), filled(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
