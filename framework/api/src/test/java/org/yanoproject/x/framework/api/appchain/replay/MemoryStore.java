package org.yanoproject.x.framework.api.appchain.replay;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/** An in-memory component state for the replay-window tests; it records every read and write. */
final class MemoryStore implements ReplayWindow.Store {
    private static final HexFormat HEX = HexFormat.of();

    final TreeMap<String, byte[]> entries = new TreeMap<>();
    final List<String> reads = new ArrayList<>();
    final List<String> writes = new ArrayList<>();

    @Override
    public Optional<byte[]> get(byte[] key) {
        String hex = HEX.formatHex(key);
        reads.add(hex);
        return Optional.ofNullable(entries.get(hex)).map(byte[]::clone);
    }

    @Override
    public void put(byte[] key, byte[] value) {
        String hex = HEX.formatHex(key);
        writes.add("put " + hex);
        entries.put(hex, value.clone());
    }

    @Override
    public void delete(byte[] key) {
        String hex = HEX.formatHex(key);
        writes.add("delete " + hex);
        entries.remove(hex);
    }

    boolean contains(byte[] key) {
        return entries.containsKey(HEX.formatHex(key));
    }

    long countWithPrefix(byte[] prefix) {
        String hex = HEX.formatHex(prefix);
        return entries.keySet().stream().filter(key -> key.startsWith(hex)).count();
    }

    long readsWithPrefix(byte[] prefix) {
        String hex = HEX.formatHex(prefix);
        return reads.stream().filter(key -> key.startsWith(hex)).count();
    }

    void clearLog() {
        reads.clear();
        writes.clear();
    }

    /** A byte-for-byte copy, for comparing two runs. */
    TreeMap<String, String> snapshot() {
        TreeMap<String, String> copy = new TreeMap<>();
        entries.forEach((key, value) -> copy.put(key, HEX.formatHex(value)));
        return copy;
    }
}
