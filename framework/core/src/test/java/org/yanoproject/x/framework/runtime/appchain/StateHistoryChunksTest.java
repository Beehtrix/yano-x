package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR-076 D4, T3: the archive codec {@code cbor-zstd-v1}. Chunk boundaries (empty, at the bound, a record larger than
 * the bound), record round trips, canonical and deterministic bytes, the identity check of a damaged frame, and frames
 * any ZSTD decoder reads.
 */
class StateHistoryChunksTest {
    @TempDir
    Path directory;

    /** D4: a chunk closes before a record that would pass the bound; a record at or above the bound is its own chunk. */
    @Test
    void chunksCloseAtTheBoundAndALargeRecordIsAChunkOfItsOwn() throws Exception {
        int[] sizes = {40, 60, 1, 100, 250, 10};
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(directory, "changes", 100);
        List<byte[]> written = new ArrayList<>();
        Random random = new Random(3);
        for (int index = 0; index < sizes.length; index++) {
            byte[] record = new byte[sizes[index]];
            random.nextBytes(record);
            written.add(record);
            writer.appendRecord(record, record.length, index + 1);
        }

        List<StateHistoryChunks.Chunk> chunks = writer.finish();

        // 40 + 60 is exactly the bound; 1 would pass it; 100 and 250 are at or above it; 10 is what is left.
        assertThat(chunks).extracting(StateHistoryChunks.Chunk::name)
                .containsExactly("changes-0.zst", "changes-1.zst", "changes-2.zst", "changes-3.zst", "changes-4.zst");
        assertThat(chunks).extracting(StateHistoryChunks.Chunk::rawBytes).containsExactly(100L, 1L, 100L, 250L, 10L);
        assertThat(chunks).extracting(StateHistoryChunks.Chunk::records).containsExactly(2L, 1L, 1L, 1L, 1L);
        assertThat(chunks).extracting(StateHistoryChunks.Chunk::firstHeight).containsExactly(1L, 3L, 4L, 5L, 6L);
        assertThat(chunks).extracting(StateHistoryChunks.Chunk::lastHeight).containsExactly(2L, 3L, 4L, 5L, 6L);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (StateHistoryChunks.Chunk chunk : chunks) {
            assertThat(Files.size(directory.resolve(chunk.name()))).isEqualTo(chunk.bytes());
            all.write(read(chunk));
        }
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (byte[] record : written) {
            expected.write(record);
        }
        assertThat(all.toByteArray()).isEqualTo(expected.toByteArray());
        StateHistoryChunks.checkWritten(directory, chunks);
    }

    /** D4: a stream with no record is one empty chunk, which decodes to no record. */
    @Test
    void noRecordIsOneEmptyChunk() throws Exception {
        List<StateHistoryChunks.Chunk> chunks = new StateHistoryChunks.Writer(directory, "part").finish();

        assertThat(chunks).hasSize(1);
        StateHistoryChunks.Chunk chunk = chunks.getFirst();
        assertThat(chunk.name()).isEqualTo("part-0.zst");
        assertThat(chunk.records()).isZero();
        assertThat(chunk.rawBytes()).isZero();
        assertThat(read(chunk)).isEmpty();
        assertThat(new StateHistoryChunks.Records(read(chunk)).hasNext()).isFalse();
    }

    /**
     * D2, D4: write records (deletes, an empty record, and one above the 16 MiB bound) and block rows round trip; the
     * digest read back is D2's digest of the entries, and the record above the bound is a chunk of its own.
     */
    @Test
    void writeRecordsAndBlockRowsRoundTrip() throws Exception {
        Random random = new Random(76);
        List<List<StateChangeRecordCodec.Entry>> records = new ArrayList<>();
        records.add(entries(random, 20));
        records.add(List.of());
        List<StateChangeRecordCodec.Entry> large = new ArrayList<>(entries(random, 3));
        byte[] lastKey = new byte[41]; // above every random key, which has at most 40 bytes
        Arrays.fill(lastKey, (byte) 0xff);
        large.add(new StateChangeRecordCodec.Entry(lastKey, new byte[StateHistoryChunks.CHUNK_MAX_BYTES + 1]));
        records.add(large);
        records.add(entries(random, 5));
        StateHistoryChunks.Writer changes = new StateHistoryChunks.Writer(directory, StateHistorySegment.CHANGES);
        StateHistoryChunks.Writer blocks = new StateHistoryChunks.Writer(directory, StateHistorySegment.BLOCKS);
        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(1024);
        List<StateHistoryChunks.BlockRow> rows = new ArrayList<>();
        for (int index = 0; index < records.size(); index++) {
            long height = index + 1;
            byte[] digest = StateHistoryChunks.encodeWriteRecord(height, records.get(index), encoded);
            assertThat(digest).isEqualTo(StateChangeRecordCodec.digest(records.get(index)));
            changes.appendRecord(encoded.array(), encoded.length(), height);
            StateHistoryChunks.BlockRow row = new StateHistoryChunks.BlockRow(height, bytes(random, 32), 1_000 + height,
                    bytes(random, 32), height == 1 ? null : bytes(random, 32), records.get(index).size(), digest);
            rows.add(row);
            StateHistoryChunks.encodeBlockRow(row, encoded);
            blocks.appendRecord(encoded.array(), encoded.length(), height);
        }

        List<StateHistoryChunks.Chunk> changeChunks = changes.finish();
        List<StateHistoryChunks.Chunk> blockChunks = blocks.finish();

        assertThat(changeChunks).extracting(StateHistoryChunks.Chunk::firstHeight).containsExactly(1L, 3L, 4L);
        assertThat(changeChunks).extracting(StateHistoryChunks.Chunk::lastHeight).containsExactly(2L, 3L, 4L);
        List<StateHistoryChunks.WriteRecord> read = new ArrayList<>();
        for (StateHistoryChunks.Chunk chunk : changeChunks) {
            StateHistoryChunks.Records reader = new StateHistoryChunks.Records(read(chunk));
            while (reader.hasNext()) {
                read.add(reader.nextWriteRecord(Long.MAX_VALUE));
            }
        }
        assertThat(read).hasSameSizeAs(records);
        for (int index = 0; index < records.size(); index++) {
            assertThat(read.get(index).height()).isEqualTo(index + 1);
            assertSameEntries(read.get(index).entries(), records.get(index));
            assertThat(read.get(index).digest()).isEqualTo(StateChangeRecordCodec.digest(records.get(index)));
            assertThat(read.get(index).captureBytes()).isEqualTo(captureBytes(records.get(index)));
        }
        assertThat(blockChunks).hasSize(1);
        StateHistoryChunks.Records reader = new StateHistoryChunks.Records(read(blockChunks.getFirst()));
        for (StateHistoryChunks.BlockRow row : rows) {
            StateHistoryChunks.BlockRow back = reader.nextBlockRow();
            assertThat(back.height()).isEqualTo(row.height());
            assertThat(back.blockHash()).isEqualTo(row.blockHash());
            assertThat(back.timestamp()).isEqualTo(row.timestamp());
            assertThat(back.stateRoot()).isEqualTo(row.stateRoot());
            assertThat(back.prevStateRoot()).isEqualTo(row.prevStateRoot());
            assertThat(back.rows()).isEqualTo(row.rows());
            assertThat(back.digest()).isEqualTo(row.digest());
        }
        assertThat(reader.hasNext()).isFalse();
    }

    /** D3: a record whose size as capture counts it is above the reader's limit is refused, naming the limit. */
    @Test
    void aRecordAboveTheCaptureLimitIsRefused() {
        List<StateChangeRecordCodec.Entry> entries = entries(new Random(4), 10);
        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(64);
        StateHistoryChunks.encodeWriteRecord(7, entries, encoded);
        long capture = captureBytes(entries);

        assertThat(new StateHistoryChunks.Records(encoded.toByteArray()).nextWriteRecord(capture).captureBytes())
                .isEqualTo(capture);
        assertThatThrownBy(() -> new StateHistoryChunks.Records(encoded.toByteArray()).nextWriteRecord(capture - 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than " + (capture - 1));
    }

    /**
     * D2, D4, T3: the same writes give the same bytes whatever their input order, raw and compressed; keys out of
     * order are refused on writing and on reading, and a non-canonical encoding is refused on reading.
     */
    @Test
    void theSameInputGivesTheSameBytes() throws Exception {
        List<StateChangeRecordCodec.Entry> entries = entries(new Random(9), 200);
        List<StateChangeRecordCodec.Entry> shuffled = new ArrayList<>(entries);
        java.util.Collections.shuffle(shuffled, new Random(10));
        List<byte[]> files = new ArrayList<>();
        List<StateHistoryChunks.Chunk> first = null;
        for (List<StateChangeRecordCodec.Entry> input : List.of(entries, shuffled)) {
            Path out = Files.createDirectory(directory.resolve("run-" + files.size()));
            StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(out, "changes");
            StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(64);
            for (long height = 1; height <= 50; height++) {
                StateHistoryChunks.encodeWriteRecord(height, StateHistoryTestChain.sorted(input), encoded);
                writer.appendRecord(encoded.array(), encoded.length(), height);
            }
            List<StateHistoryChunks.Chunk> chunks = writer.finish();
            files.add(Files.readAllBytes(out.resolve(chunks.getFirst().name())));
            if (first == null) {
                first = chunks;
            } else {
                assertThat(chunks).extracting(StateHistoryChunks.Chunk::rawSha256)
                        .isEqualTo(first.stream().map(StateHistoryChunks.Chunk::rawSha256).toList());
                assertThat(chunks).extracting(StateHistoryChunks.Chunk::sha256)
                        .isEqualTo(first.stream().map(StateHistoryChunks.Chunk::sha256).toList());
            }
        }
        assertThat(files.get(1)).isEqualTo(files.get(0));

        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(64);
        assertThatThrownBy(() -> StateHistoryChunks.encodeWriteRecord(1, shuffled, encoded))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ascending");
        // [1, [[b"b", null], [b"a", null]]]: keys out of order.
        byte[] outOfOrder = {(byte) 0x82, 0x01, (byte) 0x82, (byte) 0x82, 0x41, 'b', (byte) 0xf6, (byte) 0x82, 0x41,
                'a', (byte) 0xf6};
        assertThatThrownBy(() -> new StateHistoryChunks.Records(outOfOrder).nextWriteRecord(Long.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("out of order");
        // [5, []] with 5 in a one-byte argument: not the shortest form.
        byte[] notShortest = {(byte) 0x82, 0x18, 0x05, (byte) 0x80};
        assertThatThrownBy(() -> new StateHistoryChunks.Records(notShortest).nextWriteRecord(Long.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** D4: a damaged frame, a wrong identity or a listed size other than the frame's is refused, naming the chunk. */
    @Test
    void aDamagedFrameIsRefusedByItsIdentity() throws Exception {
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(directory, "blocks");
        byte[] record = new byte[100_000];
        new Random(5).nextBytes(record);
        writer.appendRecord(record, record.length, 1);
        StateHistoryChunks.Chunk chunk = writer.finish().getFirst();
        Path file = directory.resolve(chunk.name());
        byte[] good = Files.readAllBytes(file);
        assertThat(StateHistoryChunks.decode(good, "s/blocks-0.zst", chunk.rawBytes(), chunk.rawSha256()))
                .isEqualTo(record);

        byte[] flipped = good.clone();
        flipped[flipped.length / 2] ^= 0x10;
        assertThatThrownBy(() -> StateHistoryChunks.decode(flipped, "s/blocks-0.zst", chunk.rawBytes(),
                chunk.rawSha256())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("s/blocks-0.zst");
        byte[] truncated = Arrays.copyOf(good, good.length - 1);
        assertThatThrownBy(() -> StateHistoryChunks.decode(truncated, "s/blocks-0.zst", chunk.rawBytes(),
                chunk.rawSha256())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("s/blocks-0.zst");
        assertThatThrownBy(() -> StateHistoryChunks.decode(good, "c", chunk.rawBytes(), "00".repeat(32)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
        assertThatThrownBy(() -> StateHistoryChunks.decode(good, "c", chunk.rawBytes() - 1, chunk.rawSha256()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("chunk c");
        assertThatThrownBy(() -> StateHistoryChunks.decode(good, "c", chunk.rawBytes() + 1, chunk.rawSha256()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("chunk c");
        assertThatThrownBy(() -> StateHistoryChunks.read(file, "c", chunk.rawBytes(), chunk.rawSha256(),
                chunk.rawBytes() - 1)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("above");

        // The decode check before a rename sees a file changed after it was written.
        Files.write(file, flipped);
        assertThatThrownBy(() -> StateHistoryChunks.checkWritten(directory, List.of(chunk)))
                .isInstanceOf(IOException.class).hasMessageContaining("blocks-0.zst");
    }

    /**
     * T3, both directions, when libzstd's {@code zstd} is installed (skipped otherwise): {@code zstd -d} decodes each
     * of our chunks to its identity, and frames {@code zstd -3} and {@code zstd -9} write from a 16 MiB chunk decode
     * with our reader to the same identity.
     */
    @Test
    void libzstdAndThisCodecReadEachOthersFrames() throws Exception {
        assumeTrue(zstdAvailable(), "zstd is not installed");
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(directory, "part", 64 * 1024);
        StateHistoryChunks.RecordBuffer encoded = new StateHistoryChunks.RecordBuffer(64);
        Random random = new Random(11);
        for (int index = 0; index < 2_000; index++) {
            StateHistoryChunks.encodeEntry(String.format("account/%06d", index).getBytes(StandardCharsets.UTF_8),
                    bytes(random, 40), encoded);
            writer.appendEntry(encoded.array(), encoded.length());
        }
        List<StateHistoryChunks.Chunk> chunks = writer.finish();
        assertThat(chunks).hasSizeGreaterThan(1);
        for (StateHistoryChunks.Chunk chunk : chunks) {
            Path decoded = directory.resolve(chunk.name() + ".raw");
            Process process = new ProcessBuilder("zstd", "-q", "-d", "-f", "-o", decoded.toString(),
                    directory.resolve(chunk.name()).toString()).redirectErrorStream(true).start();
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes())).isZero();
            byte[] raw = Files.readAllBytes(decoded);
            assertThat(raw).hasSize((int) chunk.rawBytes());
            assertThat(StateHistoryChunks.sha256Hex(raw, 0, raw.length)).isEqualTo(chunk.rawSha256());
        }

        // A full 16 MiB chunk of snapshot entries, compressed by libzstd at levels 3 and 9.
        Path big = Files.createDirectory(directory.resolve("big"));
        StateHistoryChunks.Writer full = new StateHistoryChunks.Writer(big, "part");
        for (int index = 0; index < 400_000; index++) {
            byte[] value = new byte[48];
            ByteBuffer.wrap(value).putLong(index * 7L).putLong(random.nextInt(1_000));
            StateHistoryChunks.encodeEntry(String.format("bal:%010d", index).getBytes(StandardCharsets.UTF_8), value,
                    encoded);
            full.appendEntry(encoded.array(), encoded.length());
        }
        StateHistoryChunks.Chunk first = full.finish().getFirst();
        assertThat(first.rawBytes()).isGreaterThan(StateHistoryChunks.CHUNK_MAX_BYTES - 100);
        byte[] raw = StateHistoryChunks.read(big.resolve(first.name()), first.name(), first.rawBytes(),
                first.rawSha256(), Long.MAX_VALUE);
        Path input = Files.write(big.resolve("chunk.raw"), raw);
        for (String level : List.of("-3", "-9")) {
            Path frame = big.resolve("libzstd" + level + ".zst");
            Process process = new ProcessBuilder("zstd", "-q", level, "-f", "-o", frame.toString(), input.toString())
                    .redirectErrorStream(true).start();
            assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes())).isZero();
            byte[] back = StateHistoryChunks.read(frame, frame.getFileName().toString(), first.rawBytes(),
                    first.rawSha256(), Long.MAX_VALUE);
            assertThat(back).as(level).isEqualTo(raw);
            StateHistoryChunks.Records records = new StateHistoryChunks.Records(back);
            long count = 0;
            while (records.hasNext()) {
                records.nextEntry();
                count++;
            }
            assertThat(count).as(level).isEqualTo(first.records());
        }
    }

    /** D4: a file larger than any frame of its listed size can be is refused before it is read. */
    @Test
    void aFileLargerThanItsFrameBoundIsRefusedBeforeItIsRead() throws Exception {
        StateHistoryChunks.Writer writer = new StateHistoryChunks.Writer(directory, "changes");
        byte[] record = new byte[1_000];
        new Random(12).nextBytes(record);
        writer.appendRecord(record, record.length, 1);
        StateHistoryChunks.Chunk chunk = writer.finish().getFirst();
        Path file = directory.resolve(chunk.name());
        int bound = new io.airlift.compress.v3.zstd.ZstdJavaCompressor().maxCompressedLength((int) chunk.rawBytes());
        Files.write(file, new byte[bound - (int) chunk.bytes()], java.nio.file.StandardOpenOption.APPEND);
        assertThat(Files.size(file)).isEqualTo(bound);
        // At the bound the file is read (and refused as a frame); one byte more is refused by its size.
        assertThatThrownBy(() -> read(chunk)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("more than a frame");
        Files.write(file, new byte[1], java.nio.file.StandardOpenOption.APPEND);

        assertThatThrownBy(() -> read(chunk)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunk " + chunk.name() + " holds " + (bound + 1) + " bytes, more than a frame");
    }

    /**
     * D4: a byte-string length head claiming more than the chunk holds is refused before anything is allocated for
     * it (a claim of 2 GiB here).
     */
    @Test
    void aByteStringLongerThanTheChunkIsRefused() {
        // [1, [[h'<2^31 - 1 bytes>' ...: a write record whose first key claims 2,147,483,647 bytes.
        byte[] record = {(byte) 0x82, 0x01, (byte) 0x81, (byte) 0x82, 0x5a, 0x7f, (byte) 0xff, (byte) 0xff,
                (byte) 0xff, 0x00};
        assertThatThrownBy(() -> new StateHistoryChunks.Records(record).nextWriteRecord(Long.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("2147483647");
        // [h'<2^31 - 1 bytes>' ...: a snapshot entry whose key claims as much.
        byte[] entry = {(byte) 0x82, 0x5a, 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x00};
        assertThatThrownBy(() -> new StateHistoryChunks.Records(entry).nextEntry())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("2147483647");
    }

    private byte[] read(StateHistoryChunks.Chunk chunk) throws IOException {
        return StateHistoryChunks.read(directory.resolve(chunk.name()), chunk.name(), chunk.rawBytes(),
                chunk.rawSha256(), Long.MAX_VALUE);
    }

    private static boolean zstdAvailable() {
        try {
            Process process = new ProcessBuilder("zstd", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException unavailable) {
            return false;
        }
    }

    /** Sorted entries with distinct keys, about a fifth of them deletes. */
    private static List<StateChangeRecordCodec.Entry> entries(Random random, int count) {
        java.util.TreeMap<byte[], byte[]> map = new java.util.TreeMap<>(Arrays::compareUnsigned);
        while (map.size() < count) {
            map.put(bytes(random, 1 + random.nextInt(40)), random.nextInt(5) == 0 ? null : bytes(random,
                    random.nextInt(100)));
        }
        List<StateChangeRecordCodec.Entry> entries = new ArrayList<>();
        map.forEach((key, value) -> entries.add(new StateChangeRecordCodec.Entry(key, value)));
        return entries;
    }

    private static long captureBytes(List<StateChangeRecordCodec.Entry> entries) {
        long bytes = StateChangeRecordCodec.headerBytes();
        for (StateChangeRecordCodec.Entry entry : entries) {
            bytes += StateChangeRecordCodec.entryBytes(entry.key(), entry.value());
        }
        return bytes;
    }

    private static void assertSameEntries(List<StateChangeRecordCodec.Entry> actual,
                                          List<StateChangeRecordCodec.Entry> expected) {
        assertThat(actual).hasSameSizeAs(expected);
        for (int index = 0; index < actual.size(); index++) {
            assertThat(actual.get(index).key()).isEqualTo(expected.get(index).key());
            assertThat(actual.get(index).value()).isEqualTo(expected.get(index).value());
        }
    }

    private static byte[] bytes(Random random, int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }
}
