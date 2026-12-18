package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A lookup by message id reads one message from the stored block (message status, inclusion proof), and answers what
 * the block holds: the full message, the stub a body prune leaves, nothing once a history prune dropped the block's
 * messages.
 */
class AppLedgerStoreMessageLookupTest {
    private static final String CHAIN = "lookup-store";

    @TempDir
    Path dir;

    @Test
    void aLookupReadsWhatTheStoredBlockHoldsThroughBothPrunes() {
        try (AppLedgerStore store = new AppLedgerStore(dir.resolve("ledger").toString(),
                LoggerFactory.getLogger(getClass()))) {
            List<List<AppMessage>> blocks = new ArrayList<>();
            byte[] prev = AppBlock.GENESIS_PREV_HASH;
            for (int height = 1; height <= 3; height++) {
                List<AppMessage> messages = messages(height, height == 2 ? 300 : 5);
                blocks.add(messages);
                AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prev, 0, new byte[0],
                        1_000L * height, AppBlockCodec.messagesRoot(messages), new byte[32], messages, new byte[32],
                        FinalityCert.empty());
                prev = AppBlockCodec.blockHash(block);
                try (WriteBatch batch = new WriteBatch()) {
                    AppLedgerTestFixtures.commitBlock(store, block, prev, new byte[32], batch);
                }
            }
            assertLookupsMatchTheBlocks(store);

            assertThat(store.blockMessage(9, blocks.get(0).get(0).getMessageId())).as("no block there").isEmpty();

            // A body prune (and the ADR-076 body archive) leaves stubs: the lookup reads the stub.
            assertThat(store.pruneBodiesBelow(2)).isEqualTo(2);
            assertLookupsMatchTheBlocks(store);
            AppMessage stub = store.blockMessage(2, blocks.get(1).get(7).getMessageId()).orElseThrow().message();
            assertThat(stub.getBody()).isEmpty();
            assertThat(stub.getAuthProof()).isEmpty();

            // A history prune drops the block's messages and the id index rows.
            assertThat(store.pruneHistoryBelow(1)).isEqualTo(1);
            byte[] dropped = blocks.get(0).get(0).getMessageId();
            assertThat(store.messageHeight(dropped)).isEmpty();
            assertThat(store.messageInclusionProof(dropped)).isEmpty();
            var lookup = store.blockMessage(1, dropped).orElseThrow();
            assertThat(lookup.held()).isFalse();
            assertThat(lookup.messageIds()).isEmpty();
            assertLookupsMatchTheBlocks(store);
        }
    }

    /** For every message the id index still places: the lookup equals a full decode and scan of its block. */
    private static void assertLookupsMatchTheBlocks(AppLedgerStore store) {
        for (long height = 1; height <= store.tipHeight(); height++) {
            AppBlock block = store.block(height).orElseThrow();
            for (int index = 0; index < block.messages().size(); index++) {
                AppMessage expected = block.messages().get(index);
                byte[] id = expected.getMessageId();
                assertThat(store.messageHeight(id)).contains(height);
                var lookup = store.blockMessage(height, id).orElseThrow();
                assertThat(lookup.index()).isEqualTo(index);
                assertThat(lookup.chainId()).isEqualTo(block.chainId());
                assertThat(AppBlockCodec.serialize(withMessage(block, lookup.message())))
                        .isEqualTo(AppBlockCodec.serialize(withMessage(block, expected)));
                MessageInclusionProof proof = store.messageInclusionProof(id).orElseThrow();
                MessageInclusionProof fromBlock = MessageInclusionProof.fromBlock(block, id).orElseThrow();
                assertThat(proof.blockHash()).isEqualTo(fromBlock.blockHash());
                assertThat(proof.messageIndex()).isEqualTo(fromBlock.messageIndex());
                assertThat(proof.leafCount()).isEqualTo(fromBlock.leafCount());
                assertThat(proof.siblings()).hasSameSizeAs(fromBlock.siblings());
                for (int i = 0; i < proof.siblings().size(); i++) {
                    assertThat(proof.siblings().get(i)).isEqualTo(fromBlock.siblings().get(i));
                }
            }
        }
    }

    /** The block with just {@code message}: compares a message by its canonical encoding. */
    private static AppBlock withMessage(AppBlock block, AppMessage message) {
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(),
                block.view(), block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                block.messagesRoot(), block.stateRoot(), List.of(message), block.proposer(), block.justification(),
                block.cert());
    }

    private static List<AppMessage> messages(int height, int count) {
        List<AppMessage> messages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] sender = new byte[32];
            sender[0] = (byte) height;
            sender[1] = (byte) i;
            byte[] body = ("transfer " + height + "/" + i).getBytes(StandardCharsets.UTF_8);
            long seq = i + 1;
            long expiresAt = 4_000_000_000L;
            byte[] signature = new byte[64];
            Arrays.fill(signature, (byte) i);
            messages.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(CHAIN, "payments", sender, seq, expiresAt, body))
                    .chainId(CHAIN).topic("payments").sender(sender).senderSeq(seq).expiresAt(expiresAt).body(body)
                    .authScheme(1).authProof(signature).build());
        }
        return messages;
    }
}
