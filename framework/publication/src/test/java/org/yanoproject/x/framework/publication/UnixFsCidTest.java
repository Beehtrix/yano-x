package org.yanoproject.x.framework.publication;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Golden vectors from Kubo 0.9.1 at the boundaries of the balanced layout: empty, one byte, one chunk, one chunk
 * plus a byte, a full 174-link node, one more byte (a second level), 1 GiB + 1 (the part cut) and 4 GiB (the format
 * limit). Set {@code -Dyano.publication.cid.large=false} to skip the two largest locally.
 */
class UnixFsCidTest {

    @Test
    void matchesKuboGoldenVectors() throws IOException {
        boolean large = !"false".equals(System.getProperty("yano.publication.cid.large"));
        for (long[] row : vectors()) {
            long size = row[0];
            if (!large && size > 200L * 1024 * 1024) {
                continue;
            }
            UnixFsCid cid = new UnixFsCid();
            byte[] block = pattern();
            long written = 0;
            while (written < size) {
                int length = (int) Math.min(block.length, size - written);
                cid.write(block, 0, length);
                written += length;
            }
            assertThat(UnixFsCid.toText(cid.cid())).as("size " + size).isEqualTo(texts.get((int) row[1]));
        }
    }

    @Test
    void writesInAnySplitGiveTheSameCid() {
        byte[] data = new byte[3 * UnixFsCid.CHUNK_BYTES + 17];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 251);
        }
        byte[] whole = UnixFsCid.of(data);
        UnixFsCid split = new UnixFsCid();
        int offset = 0;
        int step = 1;
        while (offset < data.length) {
            int length = Math.min(step, data.length - offset);
            split.write(data, offset, length);
            offset += length;
            step = step * 3 + 1;
        }
        assertThat(split.cid()).isEqualTo(whole);
        assertThat(whole).hasSize(36);
        assertThat(whole[1]).isEqualTo((byte) 0x70);
    }

    private final List<String> texts = new ArrayList<>();

    private List<long[]> vectors() throws IOException {
        List<long[]> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                getClass().getResourceAsStream("/unixfs-cid-vectors.txt")), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.trim().split("\\s+");
                rows.add(new long[]{Long.parseLong(fields[0]), texts.size()});
                texts.add(fields[1]);
            }
        }
        assertThat(rows).hasSize(8);
        return rows;
    }

    /** 251 × 4096 bytes of the pattern i mod 251, so consecutive blocks continue the global pattern. */
    private static byte[] pattern() {
        byte[] block = new byte[251 * 4096];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (i % 251);
        }
        return block;
    }
}
