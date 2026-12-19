package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Scratch-backed stores for a rebuild from published data at production size (Codex E22): the pre-hashed trie's
 * nodes and the disclosed key/value index live in files under a scratch directory, one file per entry, sharded by the
 * first byte of its hash, so a rebuild's memory does not grow with the state. Fixtures keep the in-memory forms.
 */
final class DiskStores {
    private DiskStores() {
    }

    /** {@code dir/<2 hex>/<62 hex>}: a content-addressed file per entry. */
    private static Path file(Path dir, byte[] hash) {
        String hex = Codec.hex(hash);
        return dir.resolve(hex.substring(0, 2)).resolve(hex.substring(2));
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException absent) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(file.getFileName() + ".part");
            Files.write(partial, bytes);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Removes a store's directory. */
    static void remove(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // scratch
        }
    }

    /** MPF nodes by hash, in files. */
    static final class Nodes implements NodeStore {
        private final Path dir;

        Nodes(Path dir) {
            this.dir = dir;
        }

        @Override
        public byte[] get(byte[] hash) {
            return read(file(dir, hash));
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            write(file(dir, hash), nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            DiskStores.delete(file(dir, hash));
        }
    }

    /**
     * The disclosed entries by path, in files ({@code u32 key length ‖ key ‖ value}); looked up by original key through
     * its path ({@code blake2b-256(key)}), never by scanning.
     */
    static final class Disclosed implements PublishedState.Lookup {
        private final Path dir;

        Disclosed(Path dir) {
            this.dir = dir;
        }

        @Override
        public void put(byte[] path, byte[] key, byte[] value) {
            write(file(dir, path), ByteBuffer.allocate(4 + key.length + value.length).putInt(key.length).put(key)
                    .put(value).array());
        }

        @Override
        public void remove(byte[] path) {
            DiskStores.delete(file(dir, path));
        }

        @Override
        public void clear() {
            DiskStores.remove(dir);
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            byte[] bytes = read(file(dir, Blake2bUtil.blake2bHash256(key)));
            if (bytes == null || bytes.length < 4) return Optional.empty();
            int length = ByteBuffer.wrap(bytes).getInt();
            if (length < 0 || 4 + length > bytes.length
                    || !Arrays.equals(bytes, 4, 4 + length, key, 0, key.length)) {
                return Optional.empty();
            }
            return Optional.of(Arrays.copyOfRange(bytes, 4 + length, bytes.length));
        }
    }
}
