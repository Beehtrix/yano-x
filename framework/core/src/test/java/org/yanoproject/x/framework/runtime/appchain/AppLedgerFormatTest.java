package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 §7: stores written before the ADR-071 formats are refused at open. A new store is stamped with the ledger
 * format id when it is created; a store whose id is missing or different is refused with a message that says to wipe
 * it; a stamped store reopens, with blocks or without, and its checkpoint (the snapshot a restore installs) carries
 * the id. The offline cutover tools refuse such a source store the same way.
 */
class AppLedgerFormatTest {
    static final StateCommitmentIdentity IDENTITY =
            StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(3, 32));

    @Test
    void aNewStoreIsStampedAndReopensBeforeAndAfterItsFirstBlock(@TempDir Path directory) {
        String path = directory.resolve("ledger").toString();
        try (AppLedgerStore store = open(path)) {
            assertThat(store.tipHeight()).isZero();
        }
        assertThat(meta(path, AppLedgerStore.KEY_LEDGER_FORMAT)).isEqualTo(AppLedgerStore.LEDGER_FORMAT);
        try (AppLedgerStore store = open(path)) {
            commitOneBlock(store);
        }
        try (AppLedgerStore reopened = open(path)) {
            assertThat(reopened.tipHeight()).isEqualTo(1);
        }
        assertThat(meta(path, AppLedgerStore.KEY_LEDGER_FORMAT)).isEqualTo(AppLedgerStore.LEDGER_FORMAT);
    }

    @Test
    void aStoreWithBlocksAndNoFormatIdIsRefused(@TempDir Path directory) {
        String path = directory.resolve("ledger").toString();
        try (AppLedgerStore store = open(path)) {
            commitOneBlock(store);
        }
        rawMeta(path, (db, meta) -> delete(db, meta, AppLedgerStore.KEY_LEDGER_FORMAT));
        assertThatThrownBy(() -> open(path)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("an unmarked format")
                .hasMessageContaining("stores written before the ADR-071 formats are refused at open")
                .hasMessageContaining("Wipe the store");
        // Refused, not repaired: the store is left as it was.
        assertThat(meta(path, AppLedgerStore.KEY_LEDGER_FORMAT)).isNull();
    }

    @Test
    void aStoreWithAnotherFormatIdIsRefusedWithOrWithoutBlocks(@TempDir Path directory) {
        for (boolean withBlock : new boolean[] {false, true}) {
            String path = directory.resolve("ledger-" + withBlock).toString();
            try (AppLedgerStore store = open(path)) {
                if (withBlock) commitOneBlock(store);
            }
            byte[] other = "yano-x-app-ledger/before-adr-071".getBytes(StandardCharsets.US_ASCII);
            rawMeta(path, (db, meta) -> put(db, meta, AppLedgerStore.KEY_LEDGER_FORMAT, other));
            assertThatThrownBy(() -> open(path)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("format 'yano-x-app-ledger/before-adr-071'")
                    .hasMessageContaining("stores written before the ADR-071 formats are refused at open");
            assertThat(meta(path, AppLedgerStore.KEY_LEDGER_FORMAT)).isEqualTo(other);
        }
    }

    @Test
    void aCheckpointCarriesTheFormatIdAndOpensAsAStore(@TempDir Path directory) {
        String path = directory.resolve("ledger").toString();
        String snapshot = directory.resolve("snapshot").toString();
        try (AppLedgerStore store = open(path)) {
            commitOneBlock(store);
            store.createSnapshot(snapshot);
        }
        assertThat(meta(snapshot, AppLedgerStore.KEY_LEDGER_FORMAT)).isEqualTo(AppLedgerStore.LEDGER_FORMAT);
        try (AppLedgerStore restored = open(snapshot)) {
            assertThat(restored.tipHeight()).isEqualTo(1);
        }
    }

    /**
     * The offline cutover tools read a stopped store directly: a source store with blocks and no format id is refused
     * before a snapshot copies anything, and the reader releases the store; a stamped store reads.
     */
    @Test
    void theCutoverToolsRefuseASourceStoreWithoutTheFormatId(@TempDir Path directory) {
        Path store = directory.resolve("ledger");
        Path out = directory.resolve("snapshot");
        try (AppLedgerStore ledger = open(store.toString())) {
            commitOneBlock(ledger);
        }
        try (AppChainCutover.StoreReader reader = new AppChainCutover.StoreReader(store)) {
            assertThat(reader.tipHeight()).isEqualTo(1);
        }
        rawMeta(store.toString(), (db, meta) -> delete(db, meta, AppLedgerStore.KEY_LEDGER_FORMAT));
        assertThatThrownBy(() -> new AppChainCutover.StoreReader(store)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stores written before the ADR-071 formats are refused at open")
                .hasMessageContaining("Wipe the store");
        AppMessageSigner signer = new AppMessageSigner("11".repeat(32));
        assertThatThrownBy(() -> AppChainCutover.snapshot(store, out, "format-chain", signer))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("an unmarked format");
        assertThat(out).doesNotExist();
        assertThat(directory.resolve("snapshot.partial")).doesNotExist();
        // Released: the store opens again (here directly, to read the unchanged meta).
        assertThat(meta(store.toString(), AppLedgerStore.KEY_LEDGER_FORMAT)).isNull();
    }

    /**
     * The archive replay reads a stopped source store directly: a source with blocks and no format id is refused
     * before any block is read, and the reader releases the store; a stamped source reads.
     */
    @Test
    void theArchiveReplayRefusesASourceStoreWithoutTheFormatId(@TempDir Path directory) {
        String store = directory.resolve("ledger").toString();
        try (AppLedgerStore ledger = open(store)) {
            commitOneBlock(ledger);
        }
        try (AppLedgerStore.ArchiveBlocks archive = AppLedgerStore.ArchiveBlocks.open(store)) {
            assertThat(archive.tipHeight()).isEqualTo(1);
            assertThat(archive.blockBytesRange(1, 1)).hasSize(1);
        }
        rawMeta(store, (db, meta) -> delete(db, meta, AppLedgerStore.KEY_LEDGER_FORMAT));
        assertThatThrownBy(() -> AppLedgerStore.ArchiveBlocks.open(store)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("an unmarked format")
                .hasMessageContaining("stores written before the ADR-071 formats are refused at open");
        // Released: the store opens again (here directly, to read the unchanged meta).
        assertThat(meta(store, AppLedgerStore.KEY_LEDGER_FORMAT)).isNull();
    }

    private static AppLedgerStore open(String path) {
        return new AppLedgerStore(path, LoggerFactory.getLogger(AppLedgerFormatTest.class), IDENTITY);
    }

    private static void commitOneBlock(AppLedgerStore store) {
        CandidateState candidate = store.stateBackend().beginCandidate(0, new byte[32], 1);
        new StateCommitmentGuard(IDENTITY).apply(1, candidate);
        candidate.put(bytes("key"), bytes("value"));
        StagedStateCommit prepared = (StagedStateCommit) candidate.prepare();
        List<AppMessage> messages = List.of(AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION).messageId(repeated(7, 32)).chainId("format-chain")
                .topic("topic").sender(repeated(8, 32)).senderSeq(1).expiresAt(0).body(bytes("body"))
                .authScheme(1).authProof(repeated(9, 64)).build());
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "format-chain", 1, AppBlock.GENESIS_PREV_HASH, 0,
                new byte[0], 1_700_000_000_001L, AppBlockCodec.messagesRoot(messages), prepared.stateRoot(),
                messages, new byte[32], FinalityCert.empty());
        try (prepared; WriteBatch batch = new WriteBatch()) {
            store.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        }
    }

    /** One meta value, read with the store closed. */
    private static byte[] meta(String path, byte[] key) {
        byte[][] out = new byte[1][];
        rawMeta(path, (db, meta) -> {
            try {
                out[0] = db.get(meta, key);
            } catch (RocksDBException failure) {
                throw new IllegalStateException(failure);
            }
        });
        return out[0];
    }

    /** Opens the closed store's RocksDB directly, every column family, and hands over the meta family. */
    private static void rawMeta(String path, BiConsumer<RocksDB, ColumnFamilyHandle> action) {
        RocksDB.loadLibrary();
        try (DBOptions options = new DBOptions(); ColumnFamilyOptions columnOptions = new ColumnFamilyOptions();
             Options listing = new Options()) {
            List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
            for (byte[] family : RocksDB.listColumnFamilies(listing, path)) {
                descriptors.add(new ColumnFamilyDescriptor(family, columnOptions));
            }
            List<ColumnFamilyHandle> handles = new ArrayList<>();
            try (RocksDB db = RocksDB.open(options, path, descriptors, handles)) {
                try {
                    for (int index = 0; index < descriptors.size(); index++) {
                        if (Arrays.equals(descriptors.get(index).getName(), bytes("app_meta"))) {
                            action.accept(db, handles.get(index));
                        }
                    }
                } finally {
                    handles.forEach(ColumnFamilyHandle::close);
                }
            }
        } catch (RocksDBException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void put(RocksDB db, ColumnFamilyHandle meta, byte[] key, byte[] value) {
        try {
            db.put(meta, key, value);
        } catch (RocksDBException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void delete(RocksDB db, ColumnFamilyHandle meta, byte[] key) {
        try {
            db.delete(meta, key);
        } catch (RocksDBException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] repeated(int value, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
