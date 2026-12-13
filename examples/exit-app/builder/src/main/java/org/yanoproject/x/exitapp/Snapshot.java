package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * A saved proof snapshot in the {@code gw frozen-snapshot} format (ADR-059 D8g §7): {@code version}, {@code mode}
 * ({@code EXIT} or {@code ANCHORED}), {@code height}, {@code stateRoot}, {@code proofs} (a node's proof envelopes by
 * key hex), {@code claims} (claim id to its lane unit or {@code vault:<index>}) and {@code requests} (forced request id
 * to {@code RECORDED} or {@code ABSENT}). It is parsed as the QA tool's {@code snapshotSource()} reads it, with every
 * field checked for shape. Nothing in it is trusted: each proof is checked against the root it is used under (the
 * frozen root on L1, or the live anchor's), so a wrong snapshot only produces a refusal.
 */
public record Snapshot(long height, byte[] stateRoot, String mode, Map<String, JsonNode> proofs,
                       Map<String, String> claims, Map<String, String> requests) {
    /** The most entries a snapshot may hold (its size is bounded by the request limit as well). */
    public static final int MAX_PROOFS = 100_000;

    public Snapshot {
        stateRoot = stateRoot.clone();
        proofs = Collections.unmodifiableMap(new TreeMap<>(proofs));
        claims = Collections.unmodifiableMap(new TreeMap<>(claims));
        requests = Collections.unmodifiableMap(new TreeMap<>(requests));
    }

    @Override
    public byte[] stateRoot() {
        return stateRoot.clone();
    }

    /** True when this snapshot was taken at {@code (height, root)}. */
    public boolean at(long atHeight, byte[] root) {
        return height == atHeight && Arrays.equals(stateRoot, root);
    }

    /** Parses and checks a snapshot, or throws {@link IllegalArgumentException} naming what is wrong. */
    public static Snapshot parse(JsonNode file) {
        if (file == null || !file.isObject()) throw new IllegalArgumentException("the snapshot is not a JSON object");
        if (file.path("version").asInt() != 1 || !file.path("version").isInt()) {
            throw new IllegalArgumentException("not a frozen-snapshot file (version 1)");
        }
        String mode = file.path("mode").asText("");
        if (!mode.equals("EXIT") && !mode.equals("ANCHORED")) {
            throw new IllegalArgumentException("the snapshot's mode is EXIT or ANCHORED");
        }
        if (!file.path("height").canConvertToLong() || file.path("height").asLong() <= 0) {
            throw new IllegalArgumentException("the snapshot's height is a positive integer");
        }
        byte[] root = Codec.hex(file.path("stateRoot").asText(null), 32, 32, "the snapshot's stateRoot");
        JsonNode proofs = file.path("proofs");
        if (!proofs.isObject() || proofs.size() > MAX_PROOFS) {
            throw new IllegalArgumentException("the snapshot's proofs are an object of at most " + MAX_PROOFS
                    + " entries");
        }
        Map<String, JsonNode> byKey = new TreeMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = proofs.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            Codec.hex(entry.getKey(), 1, 1024, "a snapshot proof key");
            JsonNode envelope = entry.getValue();
            if (!envelope.isObject() || !entry.getKey().equals(envelope.path("key").asText())) {
                throw new IllegalArgumentException("the snapshot proof under " + entry.getKey()
                        + " is not an envelope of that key");
            }
            String presence = envelope.path("presence").asText();
            if (!presence.equals("PRESENT") && !presence.equals("ABSENT")) {
                throw new IllegalArgumentException("the snapshot proof of " + entry.getKey() + " is neither PRESENT"
                        + " nor ABSENT");
            }
            byKey.put(entry.getKey(), envelope);
        }
        Map<String, String> claims = new TreeMap<>();
        JsonNode claimNode = file.path("claims");
        if (!claimNode.isMissingNode() && !claimNode.isObject()) {
            throw new IllegalArgumentException("the snapshot's claims are an object");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = claimNode.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            Codec.hex(entry.getKey(), 32, 32, "a snapshot claim id");
            String unit = entry.getValue().asText("");
            if (!unit.matches("vault:[0-9]{1,4}")) Codec.unit(unit, "the lane unit of claim " + entry.getKey());
            claims.put(entry.getKey(), unit);
        }
        Map<String, String> requests = new TreeMap<>();
        JsonNode requestNode = file.path("requests");
        if (!requestNode.isMissingNode() && !requestNode.isObject()) {
            throw new IllegalArgumentException("the snapshot's requests are an object");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = requestNode.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            Codec.hex(entry.getKey(), 32, 32, "a snapshot request id");
            requests.put(entry.getKey(), entry.getValue().asText(""));
        }
        return new Snapshot(file.path("height").asLong(), root, mode, byKey, claims, requests);
    }
}
