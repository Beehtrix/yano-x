package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsensusProfileGuardTest {

    @Test
    void initializesAtHeightOneAndRejectsRetainedProfileDrift(@TempDir Path directory) {
        AppChainConfig config = config();
        AppChainConsensusProfile profile = EffectsSettings.from(config).consensusProfile(config);
        ConsensusProfileGuard guard = new ConsensusProfileGuard(profile);

        try (AppLedgerStore ledger = ledger(directory)) {
            MpfTrie trie = new MpfTrie(ledger.mpfNodeStore());
            guard.apply(1, TestStateCommitments.writer(trie));
            byte[] root = trie.getRootHash();
            AppBlock block = block(root);
            try (WriteBatch batch = new WriteBatch()) {
                AppLedgerTestFixtures.commitBlock(ledger, block, AppBlockCodec.blockHash(block), root, batch);
            }

            assertThatCode(() -> guard.verifyRetained(ledger, config.chainId()))
                    .doesNotThrowAnyException();
            assertThat(ledger.stateGet(AppChainConsensusProfileCommitment.markerKey()))
                    .hasValueSatisfying(actual -> assertThat(actual)
                            .isEqualTo(AppChainConsensusProfileCommitment.encode(profile)));

            AppChainConsensusProfile drifted = new AppChainConsensusProfile(
                    profile.schemaVersion(), profile.maxMessageBytes(),
                    profile.maxBlockMessages() + 1, profile.maxBlockBytes(),
                    profile.l1StabilityDepth(), profile.epochStabilityDepth(),
                    profile.blockMaxForwardSkewMs(), profile.enforceSenderSeq(),
                    profile.effectsEnabled(), profile.effectsMaxPerBlock(),
                    profile.effectsMaxPayloadBytes(), profile.effectsMaxExpiryBlocks(),
                    profile.effectsResultWindowBlocks(), profile.effectsDefaultGate(),
                    profile.effectsOutcomeCommitment(), profile.effectsStrictReservedPrefix(),
                    profile.effectResultSigners());
            assertThatThrownBy(() -> new ConsensusProfileGuard(drifted)
                    .verifyRetained(ledger, config.chainId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("retained consensus profile is incompatible");
        }
    }

    /**
     * ADR-073 T11, D9: a store written by the build before the sequencer binding holds the marker of the profile
     * without it (these bytes without the sequencer tail), which no longer decodes and no longer matches.
     */
    @Test
    void rejectsAMarkerWrittenBeforeTheSequencerBinding(@TempDir Path directory) {
        AppChainConfig config = config();
        AppChainConsensusProfile profile = EffectsSettings.from(config).consensusProfile(config);
        assertThat(profile.sequencerMode()).isEqualTo("fixed");
        assertThat(profile.fixedProposer()).isEqualTo("11".repeat(32));
        byte[] unbound = AppChainConsensusProfileCommitment.encode(profile.withSequencer("", ""));
        byte[] base = java.util.Arrays.copyOf(unbound, unbound.length - 2); // no mode length, no proposer length
        assertThatThrownBy(() -> AppChainConsensusProfileCommitment.decode(base))
                .isInstanceOf(IllegalArgumentException.class);
        try (AppLedgerStore ledger = ledger(directory)) {
            MpfTrie trie = new MpfTrie(ledger.mpfNodeStore());
            TestStateCommitments.writer(trie).put(AppChainConsensusProfileCommitment.markerKey(), base);
            byte[] root = trie.getRootHash();
            AppBlock block = block(root);
            try (WriteBatch batch = new WriteBatch()) {
                AppLedgerTestFixtures.commitBlock(ledger, block, AppBlockCodec.blockHash(block), root, batch);
            }
            assertThatThrownBy(() -> new ConsensusProfileGuard(profile).verifyRetained(ledger, config.chainId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("marker does not match effective local profile");
        }
    }

    @Test
    void rejectsLegacyRetainedStateWithoutMarker(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory)) {
            AppBlock block = block(new byte[32]);
            try (WriteBatch batch = new WriteBatch()) {
                AppLedgerTestFixtures.commitBlock(ledger, block, AppBlockCodec.blockHash(block), block.stateRoot(), batch);
            }

            AppChainConfig config = config();
            ConsensusProfileGuard guard = new ConsensusProfileGuard(
                    EffectsSettings.from(config).consensusProfile(config));
            assertThatThrownBy(() -> guard.verifyRetained(ledger, config.chainId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("marker is absent");
        }
    }

    @Test
    void applicationCannotWriteFrameworkProfileNamespace(@TempDir Path directory) {
        AppChainConfig config = config();
        EffectsSettings settings = EffectsSettings.from(config);
        ConsensusProfileGuard guard = new ConsensusProfileGuard(
                settings.consensusProfile(config));

        try (AppLedgerStore ledger = ledger(directory)) {
            MpfTrie trie = new MpfTrie(ledger.mpfNodeStore());
            AppStateMachine hostile = new AppStateMachine() {
                @Override
                public String id() {
                    return "hostile";
                }

                @Override
                public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                  AppEffectEmitter effects) {
                    writer.put("~yano/overwrite".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                            new byte[]{1});
                }
            };
            AppStateWriter writer = new AppStateWriter() {
                @Override public void put(byte[] key, byte[] value) { trie.put(key, value); }
                @Override public void delete(byte[] key) { trie.delete(key); }
                @Override public java.util.Optional<byte[]> get(byte[] key) {
                    return java.util.Optional.ofNullable(trie.get(key));
                }
                @Override public byte[] stateRoot() { return trie.getRootHash(); }
            };

            assertThatThrownBy(() -> new FxKernel(settings, guard)
                    .apply(hostile,
                            AppBlockExecutionContext.fromValidatedBlock(block(new byte[32])),
                            writer, ledger.fxReader()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reserved '~yano/' prefix");
        }
    }

    private static AppChainConfig config() {
        String member = "11".repeat(32);
        return AppChainConfig.builder("profile-test")
                .signingKeyHex("22".repeat(32))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .maxBlockMessages(100)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
    }

    private static AppLedgerStore ledger(Path directory) {
        return new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger(ConsensusProfileGuardTest.class));
    }

    private static AppBlock block(byte[] stateRoot) {
        return new AppBlock(AppBlock.BLOCK_VERSION, "profile-test", 1,
                AppBlock.GENESIS_PREV_HASH, 0, new byte[0], 1,
                AppBlockCodec.messagesRoot(List.of()), stateRoot, List.of(),
                new byte[32], FinalityCert.empty());
    }
}
