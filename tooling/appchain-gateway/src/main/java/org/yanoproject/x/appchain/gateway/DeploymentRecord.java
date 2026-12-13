package org.yanoproject.x.appchain.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The public deploy record {@code <app>.<chain>.gateway.json} (ADR-072 D5 step 8): the seed transaction, the anchor
 * bootstrap, every deploy step's transaction and the reference-script outpoints. It holds no secret; operators pass
 * it to {@code gateway verify}.
 */
public record DeploymentRecord(String application, String chain, String network, String seedTx,
                               Optional<String> anchorBootstrap, Map<String, String> transactions,
                               Map<String, String> references) {
    public static final String FORMAT = "yano-x-gateway-deployment/v1";
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public DeploymentRecord {
        transactions = Map.copyOf(transactions);
        references = Map.copyOf(references);
    }

    public String toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("format", FORMAT);
        root.put("application", application);
        root.put("chain", chain);
        root.put("network", network);
        root.put("seedTx", seedTx);
        anchorBootstrap.ifPresent(hash -> root.put("anchorBootstrap", hash));
        root.set("transactions", JSON.valueToTree(new TreeMap<>(transactions)));
        root.set("referenceScripts", JSON.valueToTree(new TreeMap<>(references)));
        try {
            return JSON.writeValueAsString(root) + "\n";
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static DeploymentRecord parse(String json) {
        try {
            JsonNode root = JSON.readTree(json);
            if (!FORMAT.equals(root.path("format").asText())) {
                throw new IllegalArgumentException("not a gateway deploy record (" + FORMAT + ")");
            }
            Map<String, String> transactions = new TreeMap<>();
            root.path("transactions").fields().forEachRemaining(e -> transactions.put(e.getKey(), e.getValue().asText()));
            Map<String, String> references = new TreeMap<>();
            root.path("referenceScripts").fields().forEachRemaining(e -> references.put(e.getKey(),
                    e.getValue().asText()));
            String anchor = root.path("anchorBootstrap").asText("");
            return new DeploymentRecord(text(root, "application"), text(root, "chain"), text(root, "network"),
                    text(root, "seedTx"), anchor.isEmpty() ? Optional.empty() : Optional.of(anchor), transactions,
                    references);
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("the deploy record is not JSON: " + unreadable.getMessage());
        }
    }

    private static String text(JsonNode root, String field) {
        String value = root.path(field).asText("");
        if (value.isEmpty()) throw new IllegalArgumentException("the deploy record has no " + field);
        return value;
    }
}
