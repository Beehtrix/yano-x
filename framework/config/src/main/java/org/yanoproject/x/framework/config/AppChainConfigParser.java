package org.yanoproject.x.framework.config;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.topics.TopicChainSettings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Side-effect-free parser used by both the runtime and offline tooling.
 * Input keys are relative to {@code yano.app-chain.}; for example
 * {@code chain-id} and {@code effects.enabled}.
 */
public final class AppChainConfigParser {
    private static final List<String> FRAMEWORK_SUFFIXES = List.of(
            "chain-id", "signing-key", "members", "peers",
            "max-message-bytes", "max-ttl-seconds", "default-ttl-seconds",
            "sequencer.proposer", "threshold", "block.interval-ms",
            "block.max-messages", "block.max-bytes", "state-machine",
            "anchor.enabled", "anchor.signing-key", "anchor.every-blocks",
            "anchor.max-interval-minutes", "anchor.metadata-label",
            "anchor.validity-slots", "anchor.fallback-fee-lovelace",
            "anchor.mode", "anchor.script.validator", "anchor.script.thread-policy",
            "l1.stability-depth", "l1.epoch-stability-depth", "webhooks",
            "retention.keep-blocks", "pool.max-messages",
            "message.enforce-sender-seq", "pool.local-submit-limit-percent",
            "message.resequence.max-attempts", "message.resequence.max-per-commit",
            "block.propose-on-commit", "block.min-interval-ms", "block.proposer-max-messages",
            "block.compact.gossip-wait-percent");

    /** Node-local framework keys the runtime reads from its forwarded settings (ADR 008.1.1 I1.2b). */
    private static final Set<String> FORWARDED_FRAMEWORK_SUFFIXES = Set.of(
            "pool.local-submit-limit-percent", "message.resequence.max-attempts",
            "message.resequence.max-per-commit", "block.propose-on-commit", "block.min-interval-ms",
            "block.proposer-max-messages", "block.compact.gossip-wait-percent");

    /**
     * Chain-wide script-anchor profile (ADR-059 framework additions 3 and 5): read by every
     * member, including followers without {@code anchor.enabled}.
     */
    public static final String ANCHOR_PROFILE_PREFIX = "anchor-profile.";
    public static final Set<String> ANCHOR_PROFILE_KEYS = Set.of(
            "anchor-profile.version",
            "anchor-profile.max-window-ms",
            "anchor-profile.slot-zero",
            "anchor-profile.slot-zero-time-ms",
            "anchor-profile.slot-length-ms",
            "anchor-profile.pinned.thread-policy-id",
            "anchor-profile.pinned.thread-asset-name",
            "anchor-profile.pinned.script-hash",
            "anchor-profile.pinned.genesis-id",
            "anchor-profile.pinned.application-id",
            "anchor-profile.pinned.commitment-profile",
            "anchor-profile.pinned.format-fingerprint");

    /**
     * This node's state publication for the chain's anchor (ADR-059 framework addition 12): node configuration,
     * never consensus.
     */
    public static final String ANCHOR_PUBLICATION_PREFIX = "anchor.publication.";
    public static final Set<String> ANCHOR_PUBLICATION_KEYS = Set.of(
            "anchor.publication.enabled",
            "anchor.publication.stores",
            "anchor.publication.min-retrievable",
            "anchor.publication.mirror",
            "anchor.publication.publish-timeout-ms",
            "anchor.publication.verify-timeout-ms");
    /** Store targets, {@code state-publication-stores.<type>.targets.<alias>.<field>}: an open plugin namespace. */
    public static final String STATE_PUBLICATION_STORES_PREFIX = "state-publication-stores.";

    private static final List<String> DYNAMIC_PREFIXES = List.of(
            "sinks.", "zk.", "machines.", "gateway.", "state.", "sequencer.", "membership.",
            "observation.", "observations.", "consensus.", "observers.", "transport.", "effects.", "capabilities.",
            "block-time.", "storage.", ANCHOR_PROFILE_PREFIX, TopicChainSettings.PREFIX, ANCHOR_PUBLICATION_PREFIX,
            STATE_PUBLICATION_STORES_PREFIX);

    /*
     * Narrow ownership domains whose complete key set is parsed and parity-tested by Yano.
     * Open plugin namespaces deliberately stay out of this list.
     */
    private static final Map<String, Set<String>> STRICT_OWNERSHIP_DOMAINS = Map.of(
            "effects.result.", Set.of("effects.result.signers"),
            "block-time.", Set.of(AppChainConsensusProfile.BLOCK_MAX_FORWARD_SKEW_SETTING,
                    AppChainConsensusProfile.BLOCK_MAX_BACKWARD_SKEW_SETTING),
            TopicChainSettings.PREFIX, TopicChainSettings.KEYS,
            ANCHOR_PROFILE_PREFIX, ANCHOR_PROFILE_KEYS,
            ANCHOR_PUBLICATION_PREFIX, ANCHOR_PUBLICATION_KEYS,
            "state.", Set.of(
                    StateCommitmentIdentity.PROFILE_SETTING,
                    StateCommitmentIdentity.FINGERPRINT_SETTING,
                    StateCommitmentIdentity.GENESIS_ID_SETTING,
                    StateCommitmentIdentity.L1_PROOF_REQUIRED_SETTING,
                    "state.proof-pruning.retain-heights",
                    "state.proof-pruning.interval-seconds",
                    "state.proof-pruning.mark-threads",
                    "state.mpf-node-cache.max-bytes"),
            "storage.", Set.of("storage.path", "storage.tier", "storage.archive-peers",
                    "storage.history.queue-max-mb", "storage.history.min-free-mb", "storage.history.max-record-mb",
                    "storage.history.dir", "storage.history.segment-heights", "storage.history.segment-max-mb",
                    "storage.history.segment-max-seconds", "storage.history.memory-limit-mb",
                    "storage.history.snapshot-every-heights", "storage.history.snapshot-keep",
                    "storage.history.public-url", "storage.history.stores", "storage.history.local-retention",
                    "storage.history.upload-max-mbps"));

    /*
     * Runtime-owned exact keys inside OPEN namespaces. The namespace stays open for plugin
     * strategies, but a key sharing one of these stems must be the exact runtime key, so a
     * typo of a consensus-committed switch fails startup instead of silently reading as off.
     */
    private static final Set<String> HANDOFF_KEYS = Set.of(
            AppChainConsensusProfile.MEMBERSHIP_ANCHOR_HANDOFF_SETTING,
            AppChainConsensusProfile.MEMBERSHIP_HANDOFF_GATE_SETTING);
    private static final Map<String, Set<String>> GUARDED_KEY_STEMS = Map.of(
            "membership.anchor", HANDOFF_KEYS,
            "membership.handoff", HANDOFF_KEYS);

    private AppChainConfigParser() {
    }

    /** Exact framework suffixes read by the runtime adapter. */
    public static List<String> frameworkSuffixes() {
        return FRAMEWORK_SUFFIXES;
    }

    /** Extension namespaces forwarded to app-chain providers. */
    public static List<String> dynamicPrefixes() {
        return DYNAMIC_PREFIXES;
    }

    /** Prefixes where strict unknown-key rejection is safe for this runtime release. */
    public static Set<String> strictOwnershipDomains() {
        return STRICT_OWNERSHIP_DOMAINS.keySet();
    }

    /** Complete exact property set accepted inside strict ownership domains. */
    public static Set<String> strictProperties() {
        return STRICT_OWNERSHIP_DOMAINS.values().stream()
                .flatMap(Set::stream)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Reject unknown keys only in FULL, runtime-owned domains. */
    public static void validateStrict(Map<String, ?> settings) {
        if (settings == null) {
            throw new IllegalArgumentException("settings must not be null");
        }
        for (String key : settings.keySet()) {
            for (Map.Entry<String, Set<String>> domain : STRICT_OWNERSHIP_DOMAINS.entrySet()) {
                if (key.startsWith(domain.getKey()) && !domain.getValue().contains(key)) {
                    throw new IllegalArgumentException("Unknown app-chain property in strict "
                            + "runtime-owned domain: " + key);
                }
            }
            for (Map.Entry<String, Set<String>> guarded : GUARDED_KEY_STEMS.entrySet()) {
                if (key.startsWith(guarded.getKey()) && !guarded.getValue().contains(key)) {
                    throw new IllegalArgumentException("Unknown app-chain property " + key
                            + " (did you mean one of " + new java.util.TreeSet<>(guarded.getValue()) + "?)");
                }
            }
        }
    }

    /** Shared flat/indexed configuration projection for both runtime compositions. */
    public static List<AppChainConfig> parseChains(Map<String, Object> globals, boolean standalone) {
        List<Map<String, Object>> chains = new ArrayList<>();
        Object indexed = globals.get("yano.app-chain.chains");
        if (indexed instanceof List<?> entries && !entries.isEmpty()) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> values) {
                    Map<String, Object> chain = new LinkedHashMap<>();
                    values.forEach((key, value) -> chain.put(String.valueOf(key), value));
                    chains.add(chain);
                }
            }
        } else {
            Map<String, Object> chain = new LinkedHashMap<>();
            globals.forEach((key, value) -> {
                if (key.startsWith("yano.app-chain.")) chain.put(key.substring(15), value);
            });
            chains.add(chain);
        }
        List<AppChainConfig> result = new ArrayList<>();
        for (Map<String, Object> values : chains) {
            Map<String, Object> selected = new LinkedHashMap<>();
            values.forEach((key, value) -> {
                if (FRAMEWORK_SUFFIXES.contains(key)
                        || DYNAMIC_PREFIXES.stream().anyMatch(key::startsWith)) {
                    selected.put(key, value);
                }
            });
            String profileKey = "consensus.operating-profile";
            if (standalone) {
                Object configured = selected.putIfAbsent(profileKey, "standalone-v1");
                if (configured != null && !"standalone-v1".equals(String.valueOf(configured))) {
                    throw new IllegalArgumentException("yano.mode=app-ledger requires consensus.operating-profile=standalone-v1");
                }
            } else if (selected.containsKey(profileKey) && !"cardano".equals(selected.get(profileKey))) {
                throw new IllegalArgumentException("Standalone consensus.operating-profile requires yano.mode=app-ledger");
            }
            result.add(parse(selected));
        }
        return List.copyOf(result);
    }

    /** Parse one flat or indexed chain after its canonical prefix has been removed. */
    public static AppChainConfig parse(Map<String, ?> settings) {
        if (settings == null) {
            throw new IllegalArgumentException("settings must not be null");
        }
        validateStrict(settings);
        Set<String> memberKeys = commaSeparatedSet(settings.get("members"));
        List<AppChainConfig.AppPeer> peers = new ArrayList<>();
        for (String peer : commaSeparatedList(settings.get("peers"))) {
            peers.add(AppChainConfig.AppPeer.parse(peer));
        }
        List<String> webhookUrls = commaSeparatedList(settings.get("webhooks"));
        boolean anchorEnabled = booleanOf(settings.get("anchor.enabled"), false);

        return new AppChainConfig(
                stringOf(settings.get("chain-id"), ""),
                stringOf(settings.get("signing-key"), ""),
                memberKeys,
                peers,
                (int) parseLong(settings.get("max-message-bytes"),
                        AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES),
                parseLong(settings.get("max-ttl-seconds"),
                        AppChainConfig.DEFAULT_MAX_TTL_SECONDS),
                // Unset: the default, capped at max-ttl-seconds (AppChainConfig).
                parseLong(settings.get("default-ttl-seconds"), 0),
                stringOf(settings.get("sequencer.proposer"), ""),
                (int) parseLong(settings.get("threshold"), 1),
                parseLong(settings.get("block.interval-ms"),
                        AppChainConfig.DEFAULT_BLOCK_INTERVAL_MS),
                (int) parseLong(settings.get("block.max-messages"),
                        AppChainConfig.DEFAULT_MAX_BLOCK_MESSAGES),
                parseLong(settings.get("block.max-bytes"),
                        AppChainConfig.DEFAULT_BLOCK_MAX_BYTES),
                stringOf(settings.get("state-machine"), AppChainConfig.DEFAULT_STATE_MACHINE),
                null,
                anchorEnabled
                        ? new AppChainConfig.AnchorConfig(
                                true,
                                stringOf(settings.get("anchor.signing-key"), ""),
                                parseLong(settings.get("anchor.every-blocks"), 10),
                                parseLong(settings.get("anchor.max-interval-minutes"), 60),
                                parseLong(settings.get("anchor.metadata-label"), 7014),
                                parseLong(settings.get("anchor.validity-slots"),
                                        AppChainConfig.AnchorConfig.DEFAULT_VALIDITY_SLOTS),
                                parseLong(settings.get("anchor.fallback-fee-lovelace"),
                                        AppChainConfig.AnchorConfig.DEFAULT_FALLBACK_FEE_LOVELACE),
                                stringOf(settings.get("anchor.mode"),
                                        AppChainConfig.AnchorConfig.MODE_METADATA),
                                new AppChainConfig.AnchorScriptConfig(
                                        stringOf(settings.get("anchor.script.validator"), ""),
                                        stringOf(settings.get("anchor.script.thread-policy"), "")))
                        : null,
                (int) parseLong(settings.get("l1.stability-depth"), 0),
                (int) parseLong(settings.get("l1.epoch-stability-depth"),
                        parseLong(settings.get("l1.stability-depth"), 0)),
                webhookUrls,
                (int) parseLong(settings.get("retention.keep-blocks"),
                        AppChainConfig.DEFAULT_RETENTION_KEEP_BLOCKS),
                (int) parseLong(settings.get("pool.max-messages"),
                        AppChainConfig.DEFAULT_POOL_MAX_MESSAGES),
                booleanOf(settings.get("message.enforce-sender-seq"), false),
                pluginSettings(settings));
    }

    /** Return only the runtime-forwarded extension settings. */
    public static Map<String, String> pluginSettings(Map<String, ?> settings) {
        Map<String, String> result = new LinkedHashMap<>();
        settings.forEach((key, value) -> {
            if (value != null && (DYNAMIC_PREFIXES.stream().anyMatch(key::startsWith)
                    || FORWARDED_FRAMEWORK_SUFFIXES.contains(key))) {
                result.put(key, String.valueOf(value));
            }
        });
        return Map.copyOf(result);
    }

    private static Set<String> commaSeparatedSet(Object value) {
        return Set.copyOf(new LinkedHashSet<>(commaSeparatedList(value)));
    }

    private static List<String> commaSeparatedList(Object value) {
        List<String> result = new ArrayList<>();
        for (String item : stringOf(value, "").split(",")) {
            if (!item.isBlank()) {
                result.add(item.trim());
            }
        }
        return List.copyOf(result);
    }

    private static String stringOf(Object value, String defaultValue) {
        return value != null && !String.valueOf(value).isBlank()
                ? String.valueOf(value).trim() : defaultValue;
    }

    private static boolean booleanOf(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static long parseLong(Object value, long defaultValue) {
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value).trim());
    }
}
