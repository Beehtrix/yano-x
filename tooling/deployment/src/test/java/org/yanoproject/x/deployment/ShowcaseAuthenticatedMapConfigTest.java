package org.yanoproject.x.deployment;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-073 D9: the showcase geneses commit the deployment's sequencer mode and selected proposer. */
class ShowcaseAuthenticatedMapConfigTest {
    private static final List<String> MEMBERS = List.of(
            "8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c",
            "8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394",
            "ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1");
    private static final String GENESIS_ID = "state.genesis-id";

    @Test
    void theMpfAndJmtGenesesCommitTheSelectedSequencer() {
        for (boolean jmt : List.of(false, true)) {
            String first = genesisId(jmt, "fixed", MEMBERS.getFirst());
            String second = genesisId(jmt, "fixed", MEMBERS.get(1));
            String rotating = genesisId(jmt, "rotating", "");
            assertThat(List.of(first, second, rotating)).as("jmt=%s", jmt).doesNotHaveDuplicates();
        }
        assertThat(ShowcaseAuthenticatedMapConfig.unsignedConfig(ShowcaseAuthenticatedMapConfig.CHAIN_ID, MEMBERS, 2,
                "fixed", MEMBERS.get(1)).fixedProposerKeyHex()).isEqualTo(MEMBERS.get(1));
    }

    @Test
    void refusesASequencerTheMembersCannotRun() {
        assertThatThrownBy(() -> genesisId(false, "fixed", "0".repeat(64))).hasMessageContaining("must be a member");
        assertThatThrownBy(() -> genesisId(false, "rotating", MEMBERS.get(1))).hasMessageContaining("no proposer");
        assertThatThrownBy(() -> genesisId(true, "", "")).hasMessageContaining("fixed or rotating");
    }

    private static String genesisId(boolean jmt, String mode, String proposer) {
        Map<String, String> settings = jmt
                ? ShowcaseAuthenticatedMapConfig.jmtSettings(ShowcaseAuthenticatedMapConfig.JMT_CHAIN_ID, MEMBERS, 2,
                        mode, proposer)
                : ShowcaseAuthenticatedMapConfig.settings(ShowcaseAuthenticatedMapConfig.CHAIN_ID, MEMBERS, 2, mode,
                        proposer, new byte[32]);
        return settings.get(GENESIS_ID);
    }
}
