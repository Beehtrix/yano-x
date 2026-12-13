package org.yanoproject.x.appchain.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * ADR-072 D9: one entry per step with its current signed transaction, persisted before the transaction is broadcast.
 * A retry rebroadcasts the same bytes; an expired transaction's replacement is recorded with the hashes it replaced.
 * The prepare record ({@code <chain>.prepare.json}, field {@code seedTx}) and the deploy journal
 * ({@code <chain>.journal.json}) are journals. They hold signed transactions, never keys.
 */
public final class Journal {
    public static final String FORMAT = "yano-x-gateway-journal/v1";
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final HexFormat HEX = HexFormat.of();

    /** A step's current transaction: {@code state} is persisted, broadcast or confirmed. */
    public record Entry(String step, String txHash, byte[] cbor, long ttl, List<String> inputs, String state,
                        List<String> replaced) {
        public Entry {
            cbor = cbor == null ? null : cbor.clone();
            inputs = List.copyOf(inputs);
            replaced = List.copyOf(replaced);
        }

        Entry withState(String next) {
            return new Entry(step, txHash, cbor, ttl, inputs, next, replaced);
        }
    }

    private final Path file;
    private final ObjectNode root;

    private Journal(Path file, ObjectNode root) {
        this.file = file;
        this.root = root;
    }

    /** The journal at {@code file}, empty when it does not exist yet. */
    public static Journal open(Path file) {
        if (!Files.isRegularFile(file)) {
            ObjectNode root = JSON.createObjectNode();
            root.put("format", FORMAT);
            root.putObject("steps");
            return new Journal(file, root);
        }
        try {
            JsonNode read = JSON.readTree(file.toFile());
            if (!(read instanceof ObjectNode object) || !FORMAT.equals(read.path("format").asText())
                    || !read.path("steps").isObject()) {
                throw new IllegalStateException(file + " is not a gateway journal (" + FORMAT + ")");
            }
            return new Journal(file, object);
        } catch (IOException unreadable) {
            throw new IllegalStateException(file + " cannot be read: " + unreadable.getMessage(), unreadable);
        }
    }

    public Path file() {
        return file;
    }

    public Optional<Entry> get(String step) {
        JsonNode node = root.path("steps").get(step);
        if (node == null || node.isNull()) return Optional.empty();
        List<String> inputs = new ArrayList<>();
        node.path("inputs").forEach(input -> inputs.add(input.asText()));
        List<String> replaced = new ArrayList<>();
        node.path("replaced").forEach(hash -> replaced.add(hash.asText()));
        String cbor = node.path("cbor").asText("");
        return Optional.of(new Entry(step, node.path("tx").asText(), cbor.isEmpty() ? null : HEX.parseHex(cbor),
                node.path("ttl").asLong(-1), inputs, node.path("state").asText(), replaced));
    }

    /** The steps in the order they were first recorded. */
    public List<String> steps() {
        List<String> steps = new ArrayList<>();
        root.path("steps").fieldNames().forEachRemaining(steps::add);
        return steps;
    }

    /** Records {@code entry} durably (write, flush, atomic rename) before returning. */
    public void put(Entry entry) {
        ObjectNode node = ((ObjectNode) root.get("steps")).putObject(entry.step());
        node.put("tx", entry.txHash());
        if (entry.cbor() != null) node.put("cbor", HEX.formatHex(entry.cbor()));
        node.put("ttl", entry.ttl());
        ArrayNode inputs = node.putArray("inputs");
        entry.inputs().forEach(inputs::add);
        node.put("state", entry.state());
        ArrayNode replaced = node.putArray("replaced");
        entry.replaced().forEach(replaced::add);
        save();
    }

    /** A top-level text field (the prepare record's {@code seedTx}). */
    public Optional<String> field(String name) {
        JsonNode value = root.get(name);
        return value == null || value.isNull() ? Optional.empty() : Optional.of(value.asText());
    }

    public void field(String name, String value) {
        root.put(name, value);
        save();
    }

    private void save() {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            try (var channel = java.nio.channels.FileChannel.open(temporary,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(JSON.writeValueAsBytes(root)));
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            throw new UncheckedIOException("cannot write " + file, error);
        }
    }
}
