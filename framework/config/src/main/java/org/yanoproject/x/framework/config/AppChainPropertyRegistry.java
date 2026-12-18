package org.yanoproject.x.framework.config;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.effects.FxKeys;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.topics.TopicChainSettings;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Release-pinned registry assembled from framework and component metadata.
 *
 * <p>The framework registry is always available. First-party components and custom plugin
 * descriptors can extend it without changing CLI code.</p>
 */
public final class AppChainPropertyRegistry {
    public static final String APP_CHAIN_PREFIX = "yano.app-chain.";
    public static final String OWNER_CORE = "yano-core/appchain";

    private static final Pattern PROFILE_PREFIX = Pattern.compile("^%[^.]+\\.");
    private static final Pattern INDEXED_PATH = Pattern.compile(
            "^yano\\.app-chain\\.chains\\[(\\d+)]\\.(.+)$");

    private static final List<AppChainPropertyDefinition> FRAMEWORK_DEFINITIONS =
            frameworkDefinitions();
    private static final List<DynamicNamespaceDefinition> FRAMEWORK_DYNAMIC_NAMESPACES = List.of(
            dynamic("capabilities.", "extension/capabilities",
                    "Cross-cutting capability configuration"),
            dynamic("sinks.", "extension/sinks", "External finalized-data sinks"),
            dynamic("zk.", "extension/zk", "Zero-knowledge circuits and verification"),
            dynamic("machines.", "extension/state-machines", "State-machine configuration"),
            dynamic("gateway.", "extension/genesis-derivations",
                    "A genesis-derivation plan, such as the asset gateway's deployment plan (ADR-072 D2)"),
            dynamicFull("state.", OWNER_CORE,
                    "Consensus-bound authenticated-state generation identity"),
            dynamic("sequencer.", "extension/sequencer", "Sequencer strategies"),
            dynamic("membership.", "extension/membership", "Membership strategies"),
            dynamic("observation.", OWNER_CORE, "L1 observation consensus identity"),
            dynamic("observations.", OWNER_CORE, "Certified generic observations"),
            dynamic("consensus.", OWNER_CORE, "Consensus fault bounds and view changes"),
            dynamicFull("block-time.", OWNER_CORE, "Certified block-time bounds (consensus profile)"),
            dynamicFull("topics.", OWNER_CORE, "Topic registry genesis seed (ADR app-layer/039)"),
            dynamicFull("storage.", OWNER_CORE, "This node's storage tier: node-local, never consensus (ADR-071 D9)"),
            dynamicFull(AppChainConfigParser.ANCHOR_PROFILE_PREFIX, OWNER_CORE,
                    "Chain-wide script-anchor profile: v2 and pinned identity (ADR-059)"),
            dynamicFull(AppChainConfigParser.ANCHOR_PUBLICATION_PREFIX, OWNER_CORE,
                    "This node's state publication for the anchor: node-local, never consensus (ADR-059)"),
            dynamic(AppChainConfigParser.STATE_PUBLICATION_STORES_PREFIX, "extension/state-publication-stores",
                    "State-publication store targets (ADR-059)"),
            dynamic("observers.", "extension/observers", "L1/external observers"),
            dynamic("transport.", "yano-core/transport", "App-message transport"),
            dynamicFull("effects.result.", "yano-core/effects",
                    "Runtime-owned effect result admission"),
            dynamic("effects.", "extension/effects", "Deterministic effect runtime"));

    private static final AppChainMetadataSource FRAMEWORK_SOURCE = new AppChainMetadataSource(
            OWNER_CORE, FRAMEWORK_DEFINITIONS, FRAMEWORK_DYNAMIC_NAMESPACES);
    private static final AppChainPropertyRegistry FRAMEWORK =
            new AppChainPropertyRegistry(List.of(FRAMEWORK_SOURCE));

    private final List<AppChainMetadataSource> sources;
    private final List<AppChainPropertyDefinition> definitions;
    private final Map<String, AppChainPropertyDefinition> byKey;
    private final List<DynamicNamespaceDefinition> dynamicNamespaces;

    private AppChainPropertyRegistry(List<AppChainMetadataSource> sources) {
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("at least one metadata source is required");
        }
        var sourceIds = new java.util.HashSet<String>();
        for (AppChainMetadataSource source : sources) {
            if (!sourceIds.add(source.id())) {
                throw new IllegalStateException("Duplicate metadata source id: " + source.id());
            }
        }
        this.sources = List.copyOf(sources);
        List<AppChainPropertyDefinition> properties = sources.stream()
                .flatMap(source -> source.properties().stream())
                .sorted(Comparator.comparing(AppChainPropertyDefinition::key))
                .toList();
        this.byKey = byKey(properties);
        this.definitions = List.copyOf(properties);
        List<DynamicNamespaceDefinition> namespaces = validateNamespaces(sources);
        validateFullOwnership(properties, namespaces);
        this.dynamicNamespaces = namespaces;
    }

    /** Framework metadata shipped with this Yano release. */
    public static AppChainPropertyRegistry framework() {
        return FRAMEWORK;
    }

    /**
     * Extend the framework registry with selected declarative component/plugin metadata.
     * Duplicate property keys or namespace claims are rejected.
     */
    public static AppChainPropertyRegistry withSources(
            List<AppChainMetadataSource> additionalSources) {
        List<AppChainMetadataSource> combined = new ArrayList<>();
        combined.add(FRAMEWORK_SOURCE);
        if (additionalSources != null) {
            combined.addAll(additionalSources);
        }
        return new AppChainPropertyRegistry(combined);
    }

    /** Metadata sources in deterministic registration order. */
    public List<AppChainMetadataSource> sources() {
        return sources;
    }

    /** Immutable definitions sorted by canonical key. */
    public List<AppChainPropertyDefinition> definitions() {
        return definitions;
    }

    /** Open extension namespaces; M0a deliberately reports partial coverage. */
    public List<DynamicNamespaceDefinition> dynamicNamespaces() {
        return dynamicNamespaces;
    }

    /** Find an exact flat or {@code chains[i]} property definition. */
    public Optional<PropertyMatch> find(String requestedKey) {
        String normalized = normalizeKey(requestedKey);
        Matcher indexed = INDEXED_PATH.matcher(normalized);
        if (indexed.matches()) {
            String canonical = APP_CHAIN_PREFIX + indexed.group(2);
            AppChainPropertyDefinition definition = byKey.get(canonical);
            if (definition == null) {
                return Optional.empty();
            }
            Integer chainIndex = parseChainIndex(indexed.group(1));
            if (chainIndex == null) {
                return Optional.empty();
            }
            return Optional.of(new PropertyMatch(
                    requestedKey, normalized, canonical, chainIndex,
                    definition));
        }
        AppChainPropertyDefinition definition = byKey.get(normalized);
        if (definition == null) {
            return Optional.empty();
        }
        return Optional.of(new PropertyMatch(requestedKey, normalized, normalized, null, definition));
    }

    /** Return the partial extension namespace owning an otherwise non-exact key. */
    public Optional<DynamicNamespaceDefinition> dynamicNamespace(String requestedKey) {
        String normalized = normalizeKey(requestedKey);
        Matcher indexed = INDEXED_PATH.matcher(normalized);
        String suffix;
        if (indexed.matches()) {
            suffix = indexed.group(2);
        } else if (normalized.startsWith(APP_CHAIN_PREFIX)) {
            suffix = normalized.substring(APP_CHAIN_PREFIX.length());
        } else {
            return Optional.empty();
        }
        return dynamicNamespaces.stream()
                .filter(namespace -> suffix.startsWith(namespace.prefix()))
                .max(Comparator.comparingInt(namespace -> namespace.prefix().length()));
    }

    /** Normalize a suffix, profile-qualified key, or canonical key. */
    public static String normalizeKey(String requestedKey) {
        Objects.requireNonNull(requestedKey, "requestedKey");
        String normalized = requestedKey.trim();
        normalized = PROFILE_PREFIX.matcher(normalized).replaceFirst("");
        if (!normalized.startsWith(APP_CHAIN_PREFIX)) {
            normalized = APP_CHAIN_PREFIX + normalized;
        }
        return normalized;
    }

    /** Closest canonical property for a typo diagnostic. */
    public Optional<String> nearestKey(String requestedKey) {
        String normalized = normalizeKey(requestedKey);
        Matcher indexed = INDEXED_PATH.matcher(normalized);
        String canonical = indexed.matches() ? APP_CHAIN_PREFIX + indexed.group(2) : normalized;
        return definitions.stream()
                .map(AppChainPropertyDefinition::key)
                .min(Comparator.comparingInt(candidate -> editDistance(canonical, candidate)))
                .filter(candidate -> editDistance(canonical, candidate) <= 4);
    }

    /** Canonical key constants currently exposed by {@link AppChainPropertyKeys}. */
    public static Set<String> runtimeKeyConstants() {
        var keys = new java.util.TreeSet<String>();
        for (Field field : AppChainPropertyKeys.class.getDeclaredFields()) {
            if (Modifier.isPublic(field.getModifiers())
                    && Modifier.isStatic(field.getModifiers())
                    && field.getType() == String.class) {
                try {
                    keys.add((String) field.get(null));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("Cannot read public app-chain key " + field, e);
                }
            }
        }
        return Set.copyOf(keys);
    }

    private static List<AppChainPropertyDefinition> frameworkDefinitions() {
        List<AppChainPropertyDefinition> definitions = new ArrayList<>();
        definitions.add(plain(AppChainPropertyKeys.ENABLED, PropertyType.BOOLEAN, "false",
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, false,
                "Enable app-chain participation on this node"));
        definitions.add(runtimeDefined(AppChainPropertyKeys.STORAGE_PATH,
                PropertyType.STRING, AppChainStoragePaths.DEFAULT_STORAGE_PATH,
                PropertyScope.NODE_LOCAL,
                "Node-local root directory containing hosted app-chain ledgers"));
        definitions.add(definition(AppChainPropertyKeys.NETWORK_MAGIC, PropertyType.LONG, null,
                1L, 0xffff_ffffL, null, null, null, Set.of(), PropertyScope.CLUSTER_SHARED,
                ChangePolicy.RESTART_REQUIRED, false, false, ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION,
                "App-only network magic required by yano.mode=app-ledger"));
        definitions.add(plain(AppChainPropertyKeys.CHAINS, PropertyType.OBJECT, null,
                PropertyScope.CLUSTER_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, false,
                "Container for indexed multi-chain configuration"));
        definitions.add(boundedText(AppChainPropertyKeys.CHAIN_ID, null,
                1, AppChainConfig.MAX_CHAIN_ID_BYTES,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Stable app-chain identity"));
        definitions.add(secret(AppChainPropertyKeys.SIGNING_KEY,
                "Member Ed25519 signing-key seed or secret reference", true));
        definitions.add(boundedList(AppChainPropertyKeys.MEMBERS,
                AppChainConfig.MAX_MEMBERS, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.GOVERNED_ACTIVATION, true, "App-chain member public keys"));
        definitions.add(plain(AppChainPropertyKeys.PEERS, PropertyType.STRING_LIST, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "App-group peer endpoints"));
        definitions.add(bounded(AppChainPropertyKeys.MAX_MESSAGE_BYTES,
                PropertyType.INTEGER, Integer.toString(AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES),
                null, (long) AppChainConfig.MAX_MESSAGE_BYTES,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED,
                "Maximum opaque application-message body size"));
        definitions.add(bounded(AppChainPropertyKeys.MAX_TTL_SECONDS, PropertyType.LONG,
                Long.toString(AppChainConfig.DEFAULT_MAX_TTL_SECONDS), 1L, null,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED,
                "Maximum message time-to-live in seconds; a block may carry an envelope only if it expires no "
                        + "earlier than the block's time and at most this long after it (consensus profile)"));
        definitions.add(plain(AppChainPropertyKeys.DEFAULT_TTL_SECONDS, PropertyType.LONG,
                Long.toString(AppChainConfig.DEFAULT_DEFAULT_TTL_SECONDS),
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Default locally submitted message time-to-live in seconds; at most max-ttl-seconds (unset: "
                        + "600, capped at max-ttl-seconds)"));
        definitions.add(plain(AppChainPropertyKeys.SEQUENCER_PROPOSER, PropertyType.STRING,
                null, PropertyScope.CONSENSUS_SHARED, ChangePolicy.GOVERNED_ACTIVATION, true,
                "Fixed sequencer member public key"));
        definitions.add(plain(AppChainPropertyKeys.THRESHOLD, PropertyType.INTEGER, "1",
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.GOVERNED_ACTIVATION, true,
                "Finality certificate signature threshold"));
        definitions.add(plain(AppChainPropertyKeys.TRANSPORT_MODE, PropertyType.STRING,
                "shared", PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Shared or dedicated app-message transport selection"));
        definitions.add(plain(AppChainPropertyKeys.BLOCK_INTERVAL_MS, PropertyType.LONG,
                Long.toString(AppChainConfig.DEFAULT_BLOCK_INTERVAL_MS),
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Sequencer proposal interval in milliseconds"));
        definitions.add(plain(AppChainPropertyKeys.BLOCK_PROPOSE_ON_COMMIT, PropertyType.BOOLEAN,
                "true", PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Propose the next block as soon as one commits while messages wait"));
        definitions.add(bounded(AppChainPropertyKeys.BLOCK_MIN_INTERVAL_MS, PropertyType.LONG,
                null, 0L, 600_000L, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Earliest a block proposed on commit follows its parent's timestamp (unset: block.interval-ms; "
                        + "0: at once); the fixed tick ignores it"));
        definitions.add(bounded(AppChainPropertyKeys.BLOCK_PROPOSER_MAX_MESSAGES, PropertyType.INTEGER,
                null, 1L, (long) AppChainConfig.MAX_BLOCK_MESSAGES, PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Messages this node selects as proposer for one block (unset: block.max-messages, no cap); "
                        + "refused above block.max-messages, which stays the validity bound"));
        definitions.add(bounded(AppChainPropertyKeys.BLOCK_COMPACT_GOSSIP_WAIT_PERCENT, PropertyType.INTEGER,
                "25", 0L, 100L, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "How long a member rebuilding a compact proposal waits for gossip before it asks the proposer for "
                        + "the full proposal, in percent of the round timeout (ADR-070 D8)"));
        definitions.add(bounded(AppChainPropertyKeys.BLOCK_MAX_MESSAGES,
                PropertyType.INTEGER, Integer.toString(AppChainConfig.DEFAULT_MAX_BLOCK_MESSAGES),
                null, (long) AppChainConfig.MAX_BLOCK_MESSAGES,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED,
                "Maximum messages verified in one app block"));
        definitions.add(bounded(AppChainPropertyKeys.BLOCK_MAX_BYTES,
                PropertyType.LONG, Long.toString(AppChainConfig.DEFAULT_BLOCK_MAX_BYTES),
                null, AppChainConfig.MAX_BLOCK_BYTES,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED,
                "Maximum serialized app-block size"));
        definitions.add(plain(AppChainPropertyKeys.STATE_MACHINE, PropertyType.STRING,
                AppChainConfig.DEFAULT_STATE_MACHINE,
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "State-machine or committed composite-profile identifier"));
        definitions.add(plain(APP_CHAIN_PREFIX + StateCommitmentIdentity.PROFILE_SETTING,
                PropertyType.STRING, null, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Genesis-selected authenticated-state commitment profile"));
        definitions.add(boundedText(
                APP_CHAIN_PREFIX + StateCommitmentIdentity.FINGERPRINT_SETTING,
                null, 64, 64, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Canonical commitment-format fingerprint"));
        definitions.add(boundedText(
                APP_CHAIN_PREFIX + StateCommitmentIdentity.GENESIS_ID_SETTING,
                null, 64, 64, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Canonical authenticated-map chain-generation identity"));
        definitions.add(plain(AppChainPropertyKeys.STATE_L1_PROOF_CONSUMPTION_REQUIRED,
                PropertyType.BOOLEAN, "false", PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Require an MPF commitment profile consumable by L1 validators"));
        definitions.add(enumerated(AppChainPropertyKeys.STORAGE_TIER, "archive",
                Set.of("archive", "prune-proofs", "prune-history"), PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Storage tier: what this node keeps of trie versions, block bodies, message ids and outcome records"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_ARCHIVE_PEERS, PropertyType.STRING_LIST, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Archive nodes holding this chain's full history"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_QUEUE_MAX_MB, PropertyType.LONG, "16384", 1L, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Bound in MiB of the state history archive's queued write records (archive tier, MPF); past it new "
                        + "heights are not captured"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_MIN_FREE_MB, PropertyType.LONG, "4096", 0L, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Free space in MiB the ledger volume keeps besides an admitted state history write record"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_MAX_RECORD_MB, PropertyType.LONG, "64", 1L, 1024L,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Largest state history write record in MiB that is captured; a larger one is not"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_HISTORY_DIR, PropertyType.STRING, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Directory of the sealed state history archive; unset, <ledger path>-history"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_SEGMENT_HEIGHTS, PropertyType.LONG, "10000", 1L,
                100_000L, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Heights after which the oldest queued state history range is sealed into a segment"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_SEGMENT_MAX_MB, PropertyType.LONG, "512", 1L,
                null, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "MiB of queued write records after which the oldest range is sealed; a segment holds at most this "
                        + "much"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_SEGMENT_MAX_SECONDS, PropertyType.LONG, "900",
                1L, null, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Seconds a queued state history range waits before it is sealed"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_SNAPSHOT_EVERY_HEIGHTS, PropertyType.LONG,
                "100000", 1L, null, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Heights between two snapshots folded from the state history archive's segments"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_SNAPSHOT_KEEP, PropertyType.LONG, "2", 1L, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Newest state history snapshots kept locally; older folded snapshots are deleted"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_HISTORY_PUBLIC_URL, PropertyType.STRING, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "URL of an appchain history serve for this chain, advertised with STATE_PRUNED"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_HISTORY_STORES, PropertyType.STRING_LIST, null,
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Aliases of state-publication-stores targets the state history archive is uploaded to (s3 with "
                        + "credentials or file); unset, none"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_HISTORY_LOCAL_RETENTION, PropertyType.STRING, "all",
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "When a local segment may be deleted once every history store holds it: all (never), a height "
                        + "count, or a duration such as 30d"));
        definitions.add(bounded(AppChainPropertyKeys.STORAGE_HISTORY_UPLOAD_MAX_MBPS, PropertyType.LONG, null, 1L,
                null, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Average upload rate of the state history archive in megabits per second; unset, no limit"));
        definitions.add(plain(AppChainPropertyKeys.STORAGE_HISTORY_ARCHIVE_BODIES, PropertyType.BOOLEAN, "false",
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Archive old message bodies in the state history archive and strip them from the ledger once every "
                        + "history store holds a checked copy (archive tier only; cannot be turned off after a strip)"));
        definitions.add(bounded(AppChainPropertyKeys.STATE_PROOF_PRUNING_RETAIN_HEIGHTS,
                PropertyType.LONG, null, 1L, null, PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Contiguous finalized-height horizon retained for proof generation; unset, 2000 in the archive tier "
                        + "and 10000 in the prune tiers"));
        definitions.add(bounded(AppChainPropertyKeys.STATE_PROOF_PRUNING_INTERVAL_SECONDS,
                PropertyType.LONG, "3600", 1L, null, PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Interval between MPF trie-version pruning passes"));
        definitions.add(bounded(AppChainPropertyKeys.STATE_PROOF_PRUNING_MARK_THREADS,
                PropertyType.INTEGER, "2", 1L, 16L, PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Workers that mark retained trie nodes in a pruning pass; more workers mark faster and raise "
                        + "random-read IOPS"));
        definitions.add(bounded(AppChainPropertyKeys.STATE_MPF_NODE_CACHE_MAX_BYTES,
                PropertyType.LONG, "268435456", 0L, null, PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED,
                "Bytes of committed MPF trie nodes kept in memory across blocks, per chain; unset, the default or "
                        + "an eighth of the JVM heap if that is less; 0 disables the cache"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_ENABLED, PropertyType.BOOLEAN,
                "false", PropertyScope.CONSENSUS_SHARED, ChangePolicy.GOVERNED_ACTIVATION, true,
                "Enable Cardano L1 anchoring"));
        definitions.add(secret(AppChainPropertyKeys.ANCHOR_SIGNING_KEY,
                "Anchor wallet signing-key seed or secret reference", true));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_EVERY_BLOCKS, PropertyType.LONG,
                "10", PropertyScope.CONSENSUS_SHARED, ChangePolicy.GOVERNED_ACTIVATION, true,
                "Anchor after this many finalized app blocks"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_MAX_INTERVAL_MINUTES,
                PropertyType.LONG, "60", PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.GOVERNED_ACTIVATION, true,
                "Maximum pending-anchor interval"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_METADATA_LABEL, PropertyType.LONG,
                "7014", PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Cardano metadata label for metadata anchors"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_VALIDITY_SLOTS, PropertyType.LONG,
                Long.toString(AppChainConfig.AnchorConfig.DEFAULT_VALIDITY_SLOTS),
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.GOVERNED_ACTIVATION, true,
                "Anchor transaction validity window"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_FALLBACK_FEE_LOVELACE,
                PropertyType.LONG,
                Long.toString(AppChainConfig.AnchorConfig.DEFAULT_FALLBACK_FEE_LOVELACE),
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Fallback anchor transaction fee"));
        definitions.add(enumerated(AppChainPropertyKeys.ANCHOR_MODE,
                AppChainConfig.AnchorConfig.MODE_METADATA,
                Set.of(AppChainConfig.AnchorConfig.MODE_METADATA,
                        AppChainConfig.AnchorConfig.MODE_SCRIPT),
                PropertyScope.CONSENSUS_SHARED, ChangePolicy.NEW_CHAIN_REQUIRED,
                "Metadata or script anchor mode"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_SCRIPT_VALIDATOR,
                PropertyType.STRING, null, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Script-anchor validator artifact reference"));
        definitions.add(plain(AppChainPropertyKeys.ANCHOR_SCRIPT_THREAD_POLICY,
                PropertyType.STRING, null, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Script-anchor thread-policy artifact reference"));
        definitions.add(plain(AppChainPropertyKeys.L1_STABILITY_DEPTH,
                PropertyType.INTEGER, "0", PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Minimum stable L1 depth referenced by app blocks"));
        definitions.add(plain(AppChainPropertyKeys.L1_EPOCH_STABILITY_DEPTH,
                PropertyType.INTEGER, null, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Stable L1 depth for epoch observations (unset: l1.stability-depth)"));
        definitions.add(plain(AppChainPropertyKeys.WEBHOOKS, PropertyType.STRING_LIST, null,
                PropertyScope.INFRASTRUCTURE, ChangePolicy.RESTART_REQUIRED, true,
                "Finalized-block webhook sink URLs"));
        definitions.add(plain(AppChainPropertyKeys.RETENTION_KEEP_BLOCKS,
                PropertyType.INTEGER, "10000", PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED, true,
                "Block bodies a pruning storage tier keeps below the last anchored height"));
        definitions.add(plain(AppChainPropertyKeys.POOL_MAX_MESSAGES, PropertyType.INTEGER,
                Integer.toString(AppChainConfig.DEFAULT_POOL_MAX_MESSAGES),
                PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, true,
                "Pending-message pool capacity"));
        definitions.add(plain(AppChainPropertyKeys.MESSAGE_ENFORCE_SENDER_SEQ,
                PropertyType.BOOLEAN, "false", PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, true,
                "Consensus-visible per-sender sequence enforcement"));
        definitions.add(bounded(AppChainPropertyKeys.POOL_LOCAL_SUBMIT_LIMIT_PERCENT, PropertyType.INTEGER,
                "75", 1L, 100L, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Share of the pending pool at which local submissions get 429"));
        definitions.add(bounded(AppChainPropertyKeys.MESSAGE_RESEQUENCE_MAX_ATTEMPTS, PropertyType.INTEGER,
                "3", 0L, 16L, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Times one accepted message is sequenced again before it is dropped as stale; 0 disables"));
        definitions.add(bounded(AppChainPropertyKeys.MESSAGE_RESEQUENCE_MAX_PER_COMMIT, PropertyType.INTEGER,
                "256", 1L, null, PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                "Own orphans sequenced again per finalized block at most"));
        definitions.add(definition(AppChainPropertyKeys.EXECUTION_PARALLEL_THREADS, PropertyType.INTEGER, "0",
                0L, 256L, null, null, null, Set.of(), PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                false, false, ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION,
                "Threads per parallel block-execution step on this node, the caller included; 0 is serial"));
        definitions.add(definition(AppChainPropertyKeys.EXECUTION_PARALLEL_MODE, PropertyType.STRING, "off",
                null, null, null, null, null, Set.of("off", "shadow", "on"), PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED, false, false, ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION,
                "Parallel block executor for state machines that opt in: off, shadow (vote serial, count "
                        + "mismatches) or on"));
        definitions.add(definition(AppChainPropertyKeys.EXECUTION_PARALLEL_MIN_RUN, PropertyType.INTEGER, "64",
                1L, 1_000_000L, null, null, null, Set.of(), PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED,
                false, false, ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION,
                "Shortest run of eligible messages the parallel executor speculates; shorter runs execute in order. "
                        + "Each run copies the block's pending writes, so a very low value with many short runs "
                        + "costs near-quadratic time in the block's writes"));
        definitions.add(plain(AppChainPropertyKeys.API_AUTH_ENABLED, PropertyType.BOOLEAN,
                "false", PropertyScope.NODE_LOCAL, ChangePolicy.RESTART_REQUIRED, false,
                "Enable broad READ/SUBMIT API-key authentication"));
        definitions.add(secret(AppChainPropertyKeys.API_KEYS,
                "API keys and optional topic scopes", false));
        definitions.add(secret(AppChainPropertyKeys.SNAPSHOT_ADMIN_API_KEYS,
                "Dedicated authenticated-snapshot lifecycle administration keys", false));
        definitions.add(runtimeDefined(AppChainPropertyKeys.VALIDATION_STRICT,
                PropertyType.BOOLEAN, "false", PropertyScope.NODE_LOCAL,
                "Reject unknown keys only in FULL runtime-owned namespaces"));
        definitions.add(runtimeDefined(AppChainPropertyKeys.DX_RESOLVED_CONFIG_DIGEST,
                PropertyType.STRING, null, PropertyScope.NODE_LOCAL,
                "Generated project resolved-configuration identity"));
        definitions.add(runtimeDefined(AppChainPropertyKeys.DX_RELEASE_CATALOG_DIGEST,
                PropertyType.STRING, null, PropertyScope.NODE_LOCAL,
                "Generated project release-catalog identity"));
        definitions.add(runtimeParsed("effects.enabled", PropertyType.BOOLEAN, "false",
                null, null, Set.of(), PropertyScope.CONSENSUS_SHARED,
                "Enable deterministic effect intents and results"));
        definitions.add(runtimeParsed("effects.max-per-block", PropertyType.INTEGER,
                Integer.toString(AppChainEffectsConfig.DEFAULT_MAX_PER_BLOCK), 1L,
                (long) FxKeys.MAX_EFFECTS_PER_BLOCK,
                Set.of(), PropertyScope.CONSENSUS_SHARED,
                "Maximum effect intents emitted in one app block"));
        definitions.add(runtimeParsed("effects.max-payload-bytes", PropertyType.INTEGER,
                Integer.toString(AppChainEffectsConfig.DEFAULT_MAX_PAYLOAD_BYTES), 1L,
                (long) AppChainEffectsConfig.MAX_PAYLOAD_BYTES, Set.of(),
                PropertyScope.CONSENSUS_SHARED, "Maximum inline effect payload size"));
        definitions.add(runtimeParsed("effects.max-expiry-blocks", PropertyType.LONG,
                Long.toString(AppChainEffectsConfig.DEFAULT_MAX_EXPIRY_BLOCKS), 1L, null,
                Set.of(), PropertyScope.CONSENSUS_SHARED,
                "Maximum requested effect expiry horizon"));
        definitions.add(runtimeParsed("effects.result-window-blocks", PropertyType.LONG,
                Long.toString(AppChainEffectsConfig.DEFAULT_RESULT_WINDOW_BLOCKS), 1L, null,
                Set.of(), PropertyScope.CONSENSUS_SHARED,
                "Deterministic result incorporation window"));
        definitions.add(runtimeParsed("effects.default-gate", PropertyType.STRING,
                "app-final", null, null,
                Set.of("app-final", "l1-anchored", "zk-settled"),
                PropertyScope.CONSENSUS_SHARED, "Default finality gate for effects"));
        definitions.add(runtimeParsed("effects.outcome-commitment", PropertyType.STRING,
                "per-effect", null, null, Set.of("per-effect", "per-block"),
                PropertyScope.CONSENSUS_SHARED, "Effect outcome commitment strategy"));
        definitions.add(runtimeParsed("effects.strict-reserved-prefix", PropertyType.BOOLEAN,
                "true", null, null, Set.of(), PropertyScope.CONSENSUS_SHARED,
                "Reserve the internal effect state prefix even when effects are disabled"));
        // The execution plane (docs section 17.3): what this node runs, not what the chain decides.
        definitions.add(executorLocal("effects.executor.enabled", PropertyType.BOOLEAN, "false",
                "Run effects on this node (the execution plane)"));
        definitions.add(executorLocal("effects.executor.types", PropertyType.STRING, null,
                "Effect types this node's executor runs, comma-separated; unset runs every registered type"));
        definitions.add(executorLocal("effects.executor.tick-ms", PropertyType.LONG, "2000",
                "Interval between this node's executor passes"));
        definitions.add(executorLocal("effects.executor.max-parallel", PropertyType.INTEGER, "4",
                "Effects this node executes at once"));
        definitions.add(executorLocal("effects.executor.max-attempts", PropertyType.INTEGER, "8",
                "Attempts per effect on this node before it gives up"));
        definitions.add(executorLocal("effects.executor.backoff-initial-ms", PropertyType.LONG, "2000",
                "First retry delay of a failed effect on this node"));
        definitions.add(executorLocal("effects.executor.backoff-max-ms", PropertyType.LONG, "300000",
                "Longest retry delay of a failed effect on this node"));
        definitions.add(executorLocal("effects.executor.max-batch", PropertyType.INTEGER, "256",
                "Effects this node's executor dispatches per pass at most"));
        definitions.add(executorLocal("effects.executor.identity", PropertyType.STRING, null,
                "Stable identity of this node's execution progress; unset, a generated node-local sidecar"));
        definitions.add(executorLocal("effects.external.enabled", PropertyType.BOOLEAN, "false",
                "Expose the external-executor claim and report routes on this node"));
        definitions.add(executorLocal("effects.retention.keep-blocks", PropertyType.LONG, "100000",
                "Blocks behind the tip this node keeps resolved effect records (never inside the result window)"));
        definitions.add(new AppChainPropertyDefinition(
                APP_CHAIN_PREFIX + "effects.result.signers", "yano-core/effects",
                PropertyType.STRING_LIST, null, null, null, null, null,
                AppChainConfig.MAX_MEMBERS, Set.of(), PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, false, true,
                ConstraintProvenance.RUNTIME_PARSER_TEST, ValidationCoverage.FULL,
                "Optional member keys allowed to attest effect results"));
        definitions.add(coreParsed(AppChainConsensusProfile.BLOCK_MAX_FORWARD_SKEW_SETTING,
                PropertyType.LONG, "5000", 1L,
                AppChainConsensusProfile.MAX_BLOCK_MAX_FORWARD_SKEW_MS, Set.of(),
                "Maximum ms a fresh proposal's timestamp may lead the voter's clock (ADR app-layer/039 D12)"));
        definitions.add(coreParsed(AppChainConsensusProfile.BLOCK_MAX_BACKWARD_SKEW_SETTING,
                PropertyType.LONG, "0", 0L,
                AppChainConsensusProfile.MAX_BLOCK_MAX_BACKWARD_SKEW_MS, Set.of(),
                "Opt-in: maximum ms a fresh proposal's timestamp may trail the voter's clock; 0 disables, "
                        + "otherwise at least 1000 (ADR-059 framework addition 8)"));
        definitions.add(coreParsed(AppChainConsensusProfile.MEMBERSHIP_ANCHOR_HANDOFF_SETTING,
                PropertyType.BOOLEAN, "false", null, null, Set.of(),
                "Opt-in: governed membership changes activate only after an L1-stable script anchor "
                        + "carries the new set; consensus-committed (ADR-059 D8b)"));
        definitions.add(coreParsed(AppChainConsensusProfile.MEMBERSHIP_HANDOFF_GATE_SETTING,
                PropertyType.STRING, null, null, null, Set.of(),
                "Id of the registered membership-handoff-gate contribution; required with "
                        + "membership.anchor-handoff=true; consensus-committed (ADR-059 D8b)"));
        definitions.add(coreParsed("anchor-profile.version", PropertyType.INTEGER, "1", 1L, 2L,
                Set.of(), "Script-anchor ABI: 1, or 2 for heartbeats and a bounded updatedAtMs (ADR-059)"));
        definitions.add(coreParsed("anchor-profile.max-window-ms", PropertyType.LONG, "600000", 1L,
                null, Set.of(), "Anchor v2 validator parameter: maximum validity window in ms"));
        definitions.add(coreParsed("anchor-profile.slot-zero", PropertyType.LONG, null, 0L, null,
                Set.of(), "Anchor v2 slot-to-time origin slot (required off mainnet/preprod/preview)"));
        definitions.add(coreParsed("anchor-profile.slot-zero-time-ms", PropertyType.LONG, null, 0L,
                null, Set.of(), "Anchor v2 POSIX ms of the origin slot"));
        definitions.add(coreParsed("anchor-profile.slot-length-ms", PropertyType.LONG, null, 1L,
                60_000L, Set.of(), "Anchor v2 slot length in ms"));
        definitions.add(coreParsed("anchor-profile.pinned.thread-policy-id", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned anchor thread policy id (hex, 28 bytes)"));
        definitions.add(coreParsed("anchor-profile.pinned.thread-asset-name", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned anchor thread asset name (hex, 0..32 bytes)"));
        definitions.add(coreParsed("anchor-profile.pinned.script-hash", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned anchor validator script hash (hex, 28 bytes)"));
        definitions.add(coreParsed("anchor-profile.pinned.genesis-id", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned chain genesis id (hex, 32 bytes)"));
        definitions.add(coreParsed("anchor-profile.pinned.application-id", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned application (state-machine) id"));
        definitions.add(coreParsed("anchor-profile.pinned.commitment-profile", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned commitment profile, e.g. mpf-blake2b256-v1"));
        definitions.add(coreParsed("anchor-profile.pinned.format-fingerprint", PropertyType.STRING,
                null, null, null, Set.of(), "Pinned commitment format fingerprint (hex, 32 bytes)"));
        definitions.add(coreParsed(TopicChainSettings.MODE, PropertyType.STRING, "disabled", null, null,
                Set.of("disabled", "enabled"),
                "Enable the topic registry at genesis; requires membership.mode=governed (ADR app-layer/039 D1)"));
        definitions.add(coreParsed(TopicChainSettings.GOVERNANCE, PropertyType.BOOLEAN, "true", null, null,
                Set.of(), "Members may create top-level topic namespaces by governance vote"));
        definitions.add(coreParsed(TopicChainSettings.REGISTRAR_THRESHOLD, PropertyType.INTEGER, "1", 1L,
                16L, Set.of(), "Registrar signatures required for a top-level creation"));
        definitions.add(coreParsed(TopicChainSettings.REGISTRAR_KEYS, PropertyType.STRING_LIST, null, null,
                null, Set.of(), "Registrar keys (comma-separated 32-byte hex); empty or 'none' disables registrars"));
        definitions.add(coreParsed(TopicChainSettings.OPEN_CLAIMS, PropertyType.BOOLEAN, "false", null,
                null, Set.of(), "Anyone may claim a single-segment top-level namespace"));
        definitions.add(coreParsed(TopicChainSettings.UNREGISTERED_TOPICS, PropertyType.STRING, "reject",
                null, null, Set.of("reject", "open"), "Treatment of topics no registry entry covers"));
        definitions.add(coreParsed(TopicChainSettings.MAX_DELEGATION_MS, PropertyType.LONG, "3600000", 1L,
                TopicWire.Settings.MAX_RETENTION_MS, Set.of(),
                "Maximum delegation lifetime and write-proof horizon in ms"));
        definitions.add(coreParsed(TopicChainSettings.MAX_COMMAND_MS, PropertyType.LONG, "604800000", 1L,
                TopicWire.Settings.MAX_RETENTION_MS, Set.of(), "Maximum registry-command inclusion window in ms"));
        definitions.add(coreParsed(TopicChainSettings.MAX_PENDING_PER_ENTRY, PropertyType.LONG, "4", 1L,
                null, Set.of(), "Pending revisions allowed per registry entry"));
        definitions.add(coreParsed(TopicChainSettings.MAX_ENTRIES, PropertyType.LONG, "100000", 1L, null,
                Set.of(), "Registry entries allowed on the chain, pending creations included"));
        definitions.add(coreParsed(TopicChainSettings.MAX_ENTRIES_PER_NAMESPACE, PropertyType.LONG, "1000",
                1L, null, Set.of(), "Registry entries allowed in one top-level subtree"));
        definitions.add(coreParsed(TopicChainSettings.ACTIVATION_LAG, PropertyType.LONG, "10", 1L,
                TopicWire.Settings.MAX_ACTIVATION_LAG, Set.of(),
                "Blocks between a registry change's finalization and its activation"));
        definitions.add(coreParsed(TopicChainSettings.GOVERNANCE_WINDOW_BLOCKS, PropertyType.LONG, "600", 1L,
                null, Set.of(), "Blocks within which members' identical topic-governance commands are counted"));
        definitions.add(nodePublication("anchor.publication.enabled", PropertyType.BOOLEAN, "false", null, null,
                "State publication: the publish check on a co-signing member, publication on the leader (ADR-059)"));
        definitions.add(nodePublication("anchor.publication.stores", PropertyType.STRING_LIST, null, null, null,
                "Aliases of the state-publication-stores targets this node reads and writes"));
        definitions.add(nodePublication("anchor.publication.min-retrievable", PropertyType.INTEGER, "2", 1L,
                null, "Distinct store targets a change set must be read back from before co-signing"));
        definitions.add(nodePublication("anchor.publication.mirror", PropertyType.BOOLEAN, "true", null, null,
                "Upload and pin this node's own exports"));
        definitions.add(nodePublication("anchor.publication.publish-timeout-ms", PropertyType.LONG, "600000", 1L,
                null, "One publication attempt on the leader, in ms"));
        definitions.add(nodePublication("anchor.publication.verify-timeout-ms", PropertyType.LONG, "600000", 1L,
                null, "One member verification attempt, in ms"));
        definitions.sort(Comparator.comparing(AppChainPropertyDefinition::key));
        return List.copyOf(definitions);
    }

    /** A consensus-shared, runtime-parsed setting fixed for a chain generation. */
    private static AppChainPropertyDefinition coreParsed(
            String suffix,
            PropertyType type,
            String defaultValue,
            Long minimum,
            Long maximum,
            Set<String> allowedValues,
            String description) {
        return new AppChainPropertyDefinition(
                APP_CHAIN_PREFIX + suffix, OWNER_CORE, type, defaultValue,
                minimum, maximum, null, null, null, allowedValues, PropertyScope.CONSENSUS_SHARED,
                ChangePolicy.NEW_CHAIN_REQUIRED, false, true,
                ConstraintProvenance.RUNTIME_PARSER_TEST, ValidationCoverage.FULL, description);
    }

    /** A node-local state-publication setting (ADR-059 addition 12): never consensus, restart to change. */
    private static AppChainPropertyDefinition nodePublication(
            String suffix,
            PropertyType type,
            String defaultValue,
            Long minimum,
            Long maximum,
            String description) {
        return new AppChainPropertyDefinition(
                APP_CHAIN_PREFIX + suffix, OWNER_CORE, type, defaultValue,
                minimum, maximum, null, null, null, Set.of(), PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED, false, true,
                ConstraintProvenance.RUNTIME_PARSER_TEST, ValidationCoverage.FULL, description);
    }

    /** A node-local effect execution setting of one chain: not in the genesis id, members may differ, read at start. */
    private static AppChainPropertyDefinition executorLocal(
            String suffix, PropertyType type, String defaultValue, String description) {
        return new AppChainPropertyDefinition(
                APP_CHAIN_PREFIX + suffix, "yano-core/effects", type, defaultValue,
                null, null, null, null, null, Set.of(), PropertyScope.NODE_LOCAL,
                ChangePolicy.RESTART_REQUIRED, false, true,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION, ValidationCoverage.PARTIAL, description);
    }

    private static AppChainPropertyDefinition runtimeParsed(
            String suffix,
            PropertyType type,
            String defaultValue,
            Long minimum,
            Long maximum,
            Set<String> allowedValues,
            PropertyScope scope,
            String description) {
        return new AppChainPropertyDefinition(
                APP_CHAIN_PREFIX + suffix, "yano-core/effects", type, defaultValue,
                minimum, maximum, null, null, null, allowedValues, scope,
                ChangePolicy.NEW_CHAIN_REQUIRED, false, true,
                ConstraintProvenance.RUNTIME_PARSER_TEST, ValidationCoverage.FULL, description);
    }

    private static AppChainPropertyDefinition runtimeDefined(
            String key,
            PropertyType type,
            String defaultValue,
            PropertyScope scope,
            String description) {
        return new AppChainPropertyDefinition(
                key, OWNER_CORE, type, defaultValue, null, null, null, null, null,
                Set.of(), scope, ChangePolicy.RESTART_REQUIRED, false, false,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION,
                ValidationCoverage.FULL, description);
    }

    private static AppChainPropertyDefinition plain(
            String key, PropertyType type, String defaultValue, PropertyScope scope,
            ChangePolicy changePolicy, boolean indexed, String description) {
        return definition(key, type, defaultValue, null, null,
                null, null, null, Set.of(), scope,
                changePolicy, false, indexed, ConstraintProvenance.NOT_APPLICABLE, description);
    }

    private static AppChainPropertyDefinition secret(
            String key, String description, boolean indexed) {
        return definition(key, PropertyType.STRING, null, null, null,
                null, null, null, Set.of(),
                PropertyScope.SECRET, ChangePolicy.SECRET_ROTATION, true, indexed,
                ConstraintProvenance.NOT_APPLICABLE, description);
    }

    private static AppChainPropertyDefinition bounded(
            String key, PropertyType type, String defaultValue, Long minimum, Long maximum,
            PropertyScope scope, ChangePolicy changePolicy, String description) {
        return definition(key, type, defaultValue, minimum, maximum,
                null, null, null, Set.of(), scope,
                changePolicy, false, true,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION, description);
    }

    private static AppChainPropertyDefinition enumerated(
            String key, String defaultValue, Set<String> allowedValues, PropertyScope scope,
            ChangePolicy changePolicy, String description) {
        return definition(key, PropertyType.STRING, defaultValue, null, null,
                null, null, null, allowedValues,
                scope, changePolicy, false, true,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION, description);
    }

    private static AppChainPropertyDefinition boundedText(
            String key, String defaultValue, Integer minimumUtf8Bytes,
            Integer maximumUtf8Bytes, PropertyScope scope, ChangePolicy changePolicy,
            boolean indexed, String description) {
        return definition(key, PropertyType.STRING, defaultValue, null, null,
                minimumUtf8Bytes, maximumUtf8Bytes, null, Set.of(), scope,
                changePolicy, false, indexed,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION, description);
    }

    private static AppChainPropertyDefinition boundedList(
            String key, Integer maximumItems, PropertyScope scope, ChangePolicy changePolicy,
            boolean indexed, String description) {
        return definition(key, PropertyType.STRING_LIST, null, null, null,
                null, null, maximumItems, Set.of(), scope, changePolicy, false, indexed,
                ConstraintProvenance.PUBLIC_RUNTIME_DEFINITION, description);
    }

    private static AppChainPropertyDefinition definition(
            String key, PropertyType type, String defaultValue, Long minimum, Long maximum,
            Integer minimumUtf8Bytes, Integer maximumUtf8Bytes, Integer maximumItems,
            Set<String> allowedValues, PropertyScope scope, ChangePolicy changePolicy,
            boolean secret, boolean indexed, ConstraintProvenance provenance,
            String description) {
        return new AppChainPropertyDefinition(key, OWNER_CORE, type, defaultValue,
                minimum, maximum, minimumUtf8Bytes, maximumUtf8Bytes, maximumItems,
                allowedValues, scope, changePolicy, secret, indexed,
                provenance, ValidationCoverage.PARTIAL, description);
    }

    private static DynamicNamespaceDefinition dynamic(
            String prefix, String owner, String description) {
        return new DynamicNamespaceDefinition(
                prefix, owner, ValidationCoverage.PARTIAL, description);
    }

    private static DynamicNamespaceDefinition dynamicFull(
            String prefix, String owner, String description) {
        return new DynamicNamespaceDefinition(
                prefix, owner, ValidationCoverage.FULL, description);
    }

    private static Map<String, AppChainPropertyDefinition> byKey(
            List<AppChainPropertyDefinition> definitions) {
        Map<String, AppChainPropertyDefinition> result = new LinkedHashMap<>();
        for (AppChainPropertyDefinition definition : definitions) {
            if (result.put(definition.key(), definition) != null) {
                throw new IllegalStateException("Duplicate property definition: " + definition.key());
            }
        }
        return Map.copyOf(result);
    }

    private static List<DynamicNamespaceDefinition> validateNamespaces(
            List<AppChainMetadataSource> sources) {
        Map<String, DynamicNamespaceDefinition> result = new LinkedHashMap<>();
        for (AppChainMetadataSource source : sources) {
            for (DynamicNamespaceDefinition namespace : source.dynamicNamespaces()) {
                DynamicNamespaceDefinition previous = result.putIfAbsent(
                        namespace.prefix(), namespace);
                if (previous != null) {
                    throw new IllegalStateException("Dynamic namespace '" + namespace.prefix()
                            + "' is claimed by both " + previous.owner() + " and "
                            + namespace.owner());
                }
            }
        }
        return result.values().stream()
                .sorted(Comparator.comparing(DynamicNamespaceDefinition::prefix))
                .toList();
    }

    private static void validateFullOwnership(
            List<AppChainPropertyDefinition> properties,
            List<DynamicNamespaceDefinition> namespaces) {
        for (DynamicNamespaceDefinition full : namespaces) {
            if (full.coverage() != ValidationCoverage.FULL) continue;
            for (DynamicNamespaceDefinition candidate : namespaces) {
                if (candidate != full && candidate.prefix().startsWith(full.prefix())
                        && !candidate.owner().equals(full.owner())) {
                    throw new IllegalStateException("FULL namespace '" + full.prefix()
                            + "' owned by " + full.owner() + " cannot be extended by "
                            + candidate.owner());
                }
            }
            String canonicalPrefix = APP_CHAIN_PREFIX + full.prefix();
            for (AppChainPropertyDefinition property : properties) {
                if (property.key().startsWith(canonicalPrefix)
                        && !property.owner().equals(full.owner())) {
                    throw new IllegalStateException("FULL namespace '" + full.prefix()
                            + "' owned by " + full.owner() + " cannot contain property from "
                            + property.owner());
                }
            }
        }
    }

    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        for (int j = 0; j <= right.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            int[] current = new int[right.length() + 1];
            current[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int replacement = previous[j - 1]
                        + (left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), replacement);
            }
            previous = current;
        }
        return previous[right.length()];
    }

    private static Integer parseChainIndex(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException failure) {
            return null;
        }
    }

    /** Match result retaining the concrete indexed path supplied by the user. */
    public record PropertyMatch(
            String requestedKey,
            String normalizedKey,
            String canonicalKey,
            Integer chainIndex,
            AppChainPropertyDefinition definition) {

        public boolean indexed() {
            return chainIndex != null;
        }
    }
}
