package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndexedStateMachine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FinalizedBlockMessageRootKernelTest {

    @Test
    void frameworkWritesTheReservedBlockRecordAfterTheApplication(@TempDir Path directory) {
        try (AppLedgerStore ledger = ledger(directory)) {
            MpfTrie trie = new MpfTrie(ledger.mpfNodeStore());
            var config = FinalizedBlockMessageRootIndex.Config.primary(true, 10);
            kernel().apply(indexed(config, (context, writer) -> writer.put(new byte[] {1}, new byte[] {2})),
                    AppBlockExecutionContext.fromValidatedBlock(block()), writer(trie), ledger.fxReader());

            byte[] key = FinalizedBlockMessageRootIndex.blockKey(1);
            assertThat(new String(key, 0, key.length - Long.BYTES, StandardCharsets.US_ASCII))
                    .isEqualTo("~yano/finalized-block-messages/v1/block/");
            assertThat(FinalizedBlockMessageRootIndex.decode(trie.get(key)).height()).isEqualTo(1);
            assertThat(trie.get(FinalizedBlockMessageRootIndex.configKey())).isEqualTo(config.canonicalBytes());
            assertThat(trie.get(new byte[] {1})).isEqualTo(new byte[] {2});
        }
    }

    @Test
    void applicationWritesUnderTheBlockRecordPrefixAreRefused(@TempDir Path directory) {
        var config = FinalizedBlockMessageRootIndex.Config.primary(true, 10);
        List<byte[]> keys = List.of(FinalizedBlockMessageRootIndex.blockKey(2),
                FinalizedBlockMessageRootIndex.configKey());
        for (int index = 0; index < keys.size(); index++) {
            byte[] key = keys.get(index);
            try (AppLedgerStore ledger = ledger(directory.resolve("case-" + index))) {
                MpfTrie trie = new MpfTrie(ledger.mpfNodeStore());
                assertThatThrownBy(() -> kernel().apply(
                        indexed(config, (context, writer) -> writer.put(key, new byte[] {1})),
                        AppBlockExecutionContext.fromValidatedBlock(block()), writer(trie), ledger.fxReader()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("reserved '~yano/' prefix");
            }
        }
    }

    private static FxKernel kernel() {
        AppChainConfig config = AppChainConfig.builder("block-root-test")
                .signingKeyHex("22".repeat(32))
                .memberKeysHex(Set.of("11".repeat(32)))
                .proposerKeyHex("11".repeat(32))
                .maxBlockMessages(100)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        EffectsSettings settings = EffectsSettings.from(config);
        return new FxKernel(settings, new ConsensusProfileGuard(settings.consensusProfile(config)));
    }

    private static AppStateMachine indexed(FinalizedBlockMessageRootIndex.Config config,
                                           BiConsumer<AppBlockExecutionContext, AppStateWriter> body) {
        return new FinalizedBlockMessageRootIndexedStateMachine(new AppStateMachine() {
            @Override public String id() { return "application"; }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter effects) {
                body.accept(context, writer);
            }
        }, config);
    }

    private static AppStateWriter writer(MpfTrie trie) {
        return new AppStateWriter() {
            @Override public void put(byte[] key, byte[] value) { trie.put(key, value); }
            @Override public void delete(byte[] key) { trie.delete(key); }
            @Override public Optional<byte[]> get(byte[] key) { return Optional.ofNullable(trie.get(key)); }
            @Override public byte[] stateRoot() { return trie.getRootHash(); }
        };
    }

    private static AppLedgerStore ledger(Path directory) {
        return new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger(FinalizedBlockMessageRootKernelTest.class));
    }

    private static AppBlock block() {
        return new AppBlock(AppBlock.BLOCK_VERSION, "block-root-test", 1,
                AppBlock.GENESIS_PREV_HASH, 0, new byte[0], 1,
                AppBlockCodec.messagesRoot(List.of()), new byte[32], List.of(),
                new byte[32], FinalityCert.empty());
    }
}
