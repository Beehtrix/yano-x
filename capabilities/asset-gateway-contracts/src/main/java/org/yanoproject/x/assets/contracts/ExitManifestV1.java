package org.yanoproject.x.assets.contracts;

import com.bloxbean.cardano.client.crypto.Bech32;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The deployment manifest {@code yano-x-exit-manifest/v1} (ADR-072 D8), the document the exit app's builder reads, built
 * from the settlement executor's settings: its derived pins, the L1 slot clock and the node-local reference-script
 * outpoints {@code gateway verify} checked. {@code gateway manifest}, {@code status} and the node's
 * {@code payments/deployment} route build it with this one function, so their digests agree.
 *
 * <p>The document is canonical JSON: every object's keys sorted, no whitespace. Its digest is the SHA-256 of those
 * UTF-8 bytes, which is the exit app's {@code manifestPin} of the same manifest (the pin leaves out only fields this
 * manifest never has). It holds no seed, key or credential. The data-availability field carries the chain's genesis
 * mode and checkpoint interval only: a node's store notices differ between nodes, so they stay out of the document
 * every operator compares.
 */
public final class ExitManifestV1 {
    public static final String FORMAT = "yano-x-exit-manifest/v1";
    /** The domain route that serves it, under the chain's payments API. */
    public static final String PATH = "payments/deployment";
    /** The name under which a node's settlement executor publishes {@link #inputs} to the chain's domain routes. */
    public static final String INPUTS_DOCUMENT = "asset-gateway/manifest-inputs";
    /** The name under which it publishes this node's settlement roles ({@link #roles}). */
    public static final String ROLES_DOCUMENT = "asset-gateway/roles";
    /** The settings the manifest reads: every key under these prefixes, and the exact keys below. None is secret. */
    static final List<String> INPUT_PREFIXES = List.of("domain.", "slot.", "anchor.", "exit-mode.", "forced-inbox.",
            "vaults.", "open-vault.");
    static final List<String> INPUT_KEYS = List.of("heartbeat-timeout-ms", "forced-deadline-ms", "max-pause-ms",
            "max-mint-window-ms", "component-id", "shard-backend", "continuation-floor");
    static final String APPLICATION_ID = "asset-payments";
    static final String PROFILE_ID = "anchored-claim-vault-v1";
    static final long PROFILE_VERSION = 1;
    static final int MAX_SETTLE_BATCH = 16;
    static final int MAX_EXIT_BATCH = 8;
    static final long EXIT_DELAY_FLOOR_MS = 6 * 3_600_000L;
    static final long EXIT_DELAY_CEILING_MS = 30 * 24 * 3_600_000L;
    private static final HexFormat HEX = HexFormat.of();

    private ExitManifestV1() {
    }

    /** The chain's genesis data-availability settings the manifest carries. */
    public record DataAvailability(String mode, long checkpointIntervalBlocks) {
    }

    /**
     * The settlement executor's settings the manifest reads, as canonical JSON: its derived pins, the slot clock and
     * the reference-script outpoints, without owner flags, wallet key files or any other local setting.
     */
    public static String inputs(Map<String, String> settings) {
        Map<String, Object> inputs = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (value != null && (INPUT_KEYS.contains(key) || INPUT_PREFIXES.stream().anyMatch(key::startsWith))) {
                inputs.put(key, value);
            }
        });
        return canonicalJson(inputs);
    }

    /**
     * This node's settlement roles from its executor settings, as canonical JSON: {@code owner} (it builds and
     * submits {@code Settle} and {@code Accept}) and {@code exitRelayer} (it relays eligible exits). Every member
     * co-signs, so co-signing is not listed.
     */
    public static String roles(Map<String, String> settings) {
        Map<String, Object> roles = new TreeMap<>();
        roles.put("owner", "true".equals(settings.get("owner")));
        roles.put("exitRelayer", "true".equals(settings.get("exit-relayer.enabled")));
        return canonicalJson(roles);
    }

    /** The public documents a settlement executor with these settings serves, by name. */
    public static Map<String, String> documents(Map<String, String> settings) {
        return Map.of(INPUTS_DOCUMENT, inputs(settings), ROLES_DOCUMENT, roles(settings));
    }

    /**
     * What is missing for this node to have a manifest: the reference-script outpoints of each dedicated vault, which
     * {@code gateway verify} writes once it has checked them. Empty when the settings are complete.
     */
    public static List<String> missing(Map<String, String> settings) {
        List<String> missing = new ArrayList<>();
        for (int v : vaultIndexes(settings)) {
            for (String key : List.of("script-ref", "shard-script-ref")) {
                String field = "vaults." + v + "." + key;
                if (blank(settings.get(field))) missing.add(field);
            }
        }
        return missing;
    }

    /**
     * The manifest, as canonical JSON, from the settlement executor's settings ({@code settings} keys are relative to
     * {@code effects.executors.asset-settlement.}).
     *
     * @throws IllegalArgumentException when a reference-script outpoint ({@link #missing}) or another field is
     *                                  absent, or for an open vault, which this tooling does not deploy
     */
    public static String json(Map<String, String> settings, DataAvailability dataAvailability) {
        return canonicalJson(build(settings, dataAvailability));
    }

    /** The SHA-256, hex, of a canonical JSON document's UTF-8 bytes. */
    public static String digest(String canonicalJson) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJson.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static Map<String, Object> build(Map<String, String> s, DataAvailability dataAvailability) {
        List<String> missing = missing(s);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("the reference-script outpoints are not verified on this node ("
                    + String.join(", ", missing) + "); gateway verify writes them");
        }
        if (s.keySet().stream().anyMatch(key -> key.startsWith("open-vault."))) {
            throw new IllegalArgumentException("an open vault's deployment manifest is not built by this tooling");
        }
        int network = Integer.parseInt(need(s, "domain.address-network-id"));
        long magic = Long.parseLong(need(s, "domain.network-magic"));
        String chainId = need(s, "domain.chain-id");
        String genesis = need(s, "domain.genesis-id");
        Hash32 domain = GatewayIds.domainId(network, magic, chainId, Hash32.ofHex(genesis), APPLICATION_ID, PROFILE_ID,
                PROFILE_VERSION);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", FORMAT);
        m.put("networkId", (long) network);
        m.put("networkMagic", magic);
        m.put("chainId", chainId);
        m.put("slotConfig", object("zeroTimeMs", number(s, "slot.zero-time-ms"), "zeroSlot",
                number(s, "slot.zero-slot"), "slotLengthMs", number(s, "slot.length-ms")));
        m.put("chain", object("genesisId", genesis, "applicationId", APPLICATION_ID, "domainProfile", PROFILE_ID,
                "domainVersion", PROFILE_VERSION, "commitmentProfile", need(s, "anchor.commitment-profile"),
                "formatFingerprint", need(s, "anchor.format-fingerprint"), "domainId", domain.hex()));
        Map<String, Object> anchor = object("policyId", need(s, "anchor.thread-policy-id"), "assetName",
                s.getOrDefault("anchor.thread-asset-name", ""), "scriptHash", need(s, "anchor.script-hash"));
        String anchorApplication = s.getOrDefault("anchor.application-id", APPLICATION_ID);
        if (!APPLICATION_ID.equals(anchorApplication)) anchor.put("applicationId", anchorApplication);
        m.put("anchor", anchor);
        String exitHash = need(s, "exit-mode.script-hash");
        m.put("exitMode", object("policyId", need(s, "exit-mode.policy-id"), "scriptHash", exitHash, "address",
                enterprise(exitHash, network), "heartbeatTimeoutMs", number(s, "heartbeat-timeout-ms"),
                "forcedDeadlineMs", number(s, "forced-deadline-ms"), "maxPauseMs", number(s, "max-pause-ms")));
        String inbox = need(s, "forced-inbox.policy-id");
        m.put("forcedInbox", object("policyId", inbox, "address", enterprise(inbox, network), "maxMintWindowMs",
                number(s, "max-mint-window-ms")));
        ProofKeyLayout layout = ProofKeyLayout.of(Optional.ofNullable(s.get("component-id")).filter(id -> !id.isBlank()));
        Map<String, Object> keys = object("claimPrefix", HEX.formatHex(layout.claimKeyPrefix()), "depositPrefix",
                HEX.formatHex(layout.depositKeyPrefix()), "exitPrefix", HEX.formatHex(layout.exitKeyPrefix()),
                "domainStatusKey", HEX.formatHex(layout.domainStatusKey()), "forcedPrefix",
                HEX.formatHex(layout.forcedKeyPrefix()));
        layout.componentId().ifPresent(id -> keys.put("componentId", id));
        m.put("keys", keys);
        m.put("profile", object("maxSettleBatch", (long) MAX_SETTLE_BATCH, "maxExitBatch", (long) MAX_EXIT_BATCH,
                "exitDelayFloorMs", EXIT_DELAY_FLOOR_MS, "exitDelayCeilingMs", EXIT_DELAY_CEILING_MS, "shardBackend",
                need(s, "shard-backend")));
        List<Object> vaults = new ArrayList<>();
        for (int v : vaultIndexes(s)) {
            String p = "vaults." + v + ".";
            AssetId asset = asset(need(s, p + "asset"));
            vaults.add(object("index", (long) v, "unit", asset.isAda() ? "lovelace"
                    : HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName()), "vaultId",
                    GatewayIds.vaultId(domain, asset, 0).hex(), "scriptHash", need(s, p + "script-hash"), "address",
                    need(s, p + "address"), "continuationFloor", need(s, "continuation-floor"), "shard",
                    object("policyId", need(s, p + "shard-policy-id"), "scriptHash", need(s, p + "shard-script-hash"),
                            "address", need(s, p + "shard-address"), "seed", need(s, p + "shard-seed")),
                    "referenceScripts", object("vault", need(s, p + "script-ref"), "shard",
                            need(s, p + "shard-script-ref"))));
        }
        m.put("dedicatedVaults", vaults);
        m.put("cip113Vaults", List.of());
        m.put("dataAvailability", object("mode", dataAvailability.mode(), "checkpointIntervalBlocks",
                dataAvailability.checkpointIntervalBlocks()));
        return m;
    }

    /** JSON with every object's keys sorted and no whitespace, as the exit app's {@code canonicalJson} writes it. */
    public static String canonicalJson(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : new TreeMap<>((Map<String, Object>) map).entrySet()) {
                if (entry.getValue() == null) continue;
                if (!first) out.append(',');
                first = false;
                string(out, entry.getKey());
                out.append(':');
                write(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) out.append(',');
                write(out, list.get(i));
            }
            out.append(']');
        } else if (value instanceof Long || value instanceof Integer) {
            out.append(value);
        } else if (value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof String text) {
            string(out, text);
        } else {
            throw new IllegalArgumentException("not a JSON value: " + value.getClass().getName());
        }
    }

    /** A JSON string as JavaScript's {@code JSON.stringify} writes it. */
    private static void string(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static TreeSet<Integer> vaultIndexes(Map<String, String> settings) {
        TreeSet<Integer> indexes = new TreeSet<>();
        for (String key : settings.keySet()) {
            if (!key.startsWith("vaults.")) continue;
            int dot = key.indexOf('.', "vaults.".length());
            if (dot < 0) continue;
            try {
                indexes.add(Integer.parseInt(key.substring("vaults.".length(), dot)));
            } catch (NumberFormatException notAnIndex) {
                // not a vault index
            }
        }
        return indexes;
    }

    private static Map<String, Object> object(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        return out;
    }

    private static long number(Map<String, String> s, String key) {
        try {
            return Long.parseLong(need(s, key));
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(key + " is not a number");
        }
    }

    private static String need(Map<String, String> s, String key) {
        String value = s.get(key);
        if (blank(value)) throw new IllegalArgumentException("the manifest needs " + key);
        return value.trim();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static AssetId asset(String value) {
        if ("lovelace".equals(value)) return AssetId.ADA;
        int dot = value.indexOf('.');
        if (dot < 0) throw new IllegalArgumentException("asset " + value + " is not lovelace or <policy>.<name>");
        return AssetId.ofHex(value.substring(0, dot), value.substring(dot + 1));
    }

    /** The bech32 enterprise address of a script hash on {@code network}. */
    static String enterprise(String scriptHashHex, int network) {
        byte[] hash = HEX.parseHex(scriptHashHex);
        byte[] bytes = new byte[1 + hash.length];
        bytes[0] = (byte) (0x70 | network);
        System.arraycopy(hash, 0, bytes, 1, hash.length);
        return Bech32.encode(bytes, network == 1 ? "addr" : "addr_test");
    }
}
