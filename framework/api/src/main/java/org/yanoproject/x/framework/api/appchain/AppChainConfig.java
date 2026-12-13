package org.yanoproject.x.framework.api.appchain;

import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration of one app chain this node participates in.
 * See adr/app-layer/005-yano-app-chain-framework.md.
 *
 * @param chainId           app-chain identity (group-scoped namespace)
 * @param signingKeyHex     this member's Ed25519 private key (hex, 32-byte seed)
 * @param memberKeysHex     Ed25519 public keys (hex) of all group members; senders
 *                          must be in this set for a message to be admitted
 * @param peers             app-group peers this node connects to for diffusion
 * @param maxMessageBytes   max opaque body size accepted/offered
 * @param maxTtlSeconds     upper bound on message time-to-live, in seconds; positive. Part of the
 *                          consensus profile: a block is invalid if it carries an envelope that
 *                          expires before the block's time or more than this after it (ADR-071 D5)
 * @param defaultTtlSeconds TTL applied to locally submitted messages; at most {@code maxTtlSeconds}, since a
 *                          message stamped further ahead than that no block can carry (ADR-071 D5). Zero or
 *                          less: {@link #DEFAULT_DEFAULT_TTL_SECONDS}, capped at {@code maxTtlSeconds}
 * @param proposerKeyHex    fixed sequencer's public key (hex); empty = sequencing
 *                          disabled (diffusion-only mode)
 * @param threshold         finality-cert signature threshold (n of members)
 * @param blockIntervalMs   proposer tick interval
 * @param maxBlockMessages  max messages per app block
 * @param stateMachineId    built-in state machine id ("ordered-log") — custom
 *                          state machines are supplied programmatically or via
 *                          plugins (AppStateMachineProvider)
 * @param ledgerPath        optional programmatic RocksDB directory for the app ledger
 * @param anchor            L1 anchoring policy; null = anchoring disabled
 * @param l1StabilityDepth  minimum depth (blocks) of the L1 reference carried in
 *                          app blocks; 0 = no L1 reference
 * @param epochStabilityDepth block depth required before epoch observations are offered
 * @param webhookUrls       webhook sinks receiving finalized blocks
 *                          (at-least-once, ordered, per-sink persisted cursor)
 * @param retentionKeepBlocks in the {@code prune-history} storage tier, block bodies, message ids and outcome
 *                          records are kept for at least this many blocks below the last anchored height; the
 *                          storage tier ({@code storage.tier}, ADR-071 D9) decides whether they are pruned at all
 * @param poolMaxMessages   capacity of the pending-message pool; a full pool
 *                          rejects local submissions (429) and drops inbound
 *                          gossip (counted) — ADR app-layer/008.1 I1.1
 * @param enforceSenderSeq  consensus-visible sender-seq enforcement (ADR
 *                          app-layer/008.1 I1.2): followers reject blocks whose
 *                          per-sender seqs are not strictly increasing above the
 *                          finalized floor. Default false this release (old
 *                          ledgers/catch-up stay compatible); admission-side
 *                          replay rejection is always on
 */
public record AppChainConfig(String chainId,
                             String signingKeyHex,
                             Set<String> memberKeysHex,
                             List<AppPeer> peers,
                             int maxMessageBytes,
                             long maxTtlSeconds,
                             long defaultTtlSeconds,
                             String proposerKeyHex,
                             int threshold,
                             long blockIntervalMs,
                             int maxBlockMessages,
                             long blockMaxBytes,
                             String stateMachineId,
                             String ledgerPath,
                             AnchorConfig anchor,
                             int l1StabilityDepth,
                             int epochStabilityDepth,
                             List<String> webhookUrls,
                             int retentionKeepBlocks,
                             int poolMaxMessages,
                             boolean enforceSenderSeq,
                             Map<String, String> pluginSettings) {

    public static final int DEFAULT_MAX_MESSAGE_BYTES = 65536;
    public static final long DEFAULT_MAX_TTL_SECONDS = 3600;
    public static final long DEFAULT_DEFAULT_TTL_SECONDS = 600;
    public static final long DEFAULT_BLOCK_INTERVAL_MS = 2000;
    /** Blocks below the last anchored height whose bodies every pruning storage tier keeps (ADR-071 D9). */
    public static final int DEFAULT_RETENTION_KEEP_BLOCKS = 10_000;

    /**
     * This node's anchoring cadence, {@code anchor.max-interval-minutes} in milliseconds, when it anchors; empty when
     * anchoring is off here. Node operations, never consensus: a state machine may validate its genesis against it.
     */
    public java.util.OptionalLong anchorMaxIntervalMs() {
        return anchor != null && anchor.enabled()
                ? java.util.OptionalLong.of(Math.multiplyExact(anchor.maxIntervalMinutes(), 60_000L))
                : java.util.OptionalLong.empty();
    }
    /**
     * Primary block-size cap: the serialized block (a proposal carries the whole
     * block over the app-message transport) must fit this. 4 MiB by default —
     * the app-message transport auto-segments larger messages, but this bounds
     * proposal size and reassembly memory (ADR app-layer/008; block-bytes fix).
     */
    public static final long DEFAULT_BLOCK_MAX_BYTES = 4L * 1024 * 1024;
    /**
     * Message-count cap: a safety backstop against verification-work floods
     * (each message costs a signature verify), NOT the primary throughput knob —
     * {@code block.max-bytes} is. Sized so bytes bind first for normal messages.
     */
    public static final int DEFAULT_MAX_BLOCK_MESSAGES = 5000;
    public static final String DEFAULT_STATE_MACHINE = "ordered-log";
    public static final int DEFAULT_POOL_MAX_MESSAGES = 10_000;
    /** Maximum UTF-8 size of a chain identity in blocks, evidence, and anchor datum v1. */
    public static final int MAX_CHAIN_ID_BYTES = 128;
    /** Maximum membership size representable by the v1 finality/evidence/anchor profile. */
    public static final int MAX_MEMBERS = 32;
    /** Maximum serialized app-block size accepted by the v2 runtime/evidence profile. */
    public static final long MAX_BLOCK_BYTES = 16L * 1024 * 1024;
    /** Conservative non-body bytes for one maximal v1 message and block header. */
    public static final int BLOCK_ENVELOPE_HEADROOM_BYTES = 1_024;
    /** Conservative encoded bytes reserved per possible finality signature. */
    public static final int CERT_SIGNATURE_HEADROOM_BYTES = 128;
    /** Certificate growth reserved for the maximal v1 membership, including governed growth. */
    public static final int MAX_FINALITY_CERT_HEADROOM_BYTES =
            CERT_SIGNATURE_HEADROOM_BYTES * MAX_MEMBERS;
    /** Worst-case headroom for a finalized block under the maximal member profile. */
    public static final int MAX_FINALIZED_BLOCK_HEADROOM_BYTES =
            BLOCK_ENVELOPE_HEADROOM_BYTES + MAX_FINALITY_CERT_HEADROOM_BYTES;
    /** Maximum opaque message body accepted by the v1 runtime/evidence profile. */
    public static final int MAX_MESSAGE_BYTES =
            (int) MAX_BLOCK_BYTES - MAX_FINALIZED_BLOCK_HEADROOM_BYTES;
    /** Maximum messages whose signatures may be verified in one v1 block. */
    public static final int MAX_BLOCK_MESSAGES = 10_000;
    /** Maximum UTF-8 topic size in a v1 app-message envelope. */
    public static final int MAX_TOPIC_BYTES = 256;
    /** Exact Ed25519 signature/proof size in the v1 message and finality profile. */
    public static final int ED25519_SIGNATURE_BYTES = 64;

    public AppChainConfig {
        Objects.requireNonNull(chainId, "chainId");
        if (chainId.isBlank() || chainId.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(chainId)
                || chainId.getBytes(StandardCharsets.UTF_8).length > MAX_CHAIN_ID_BYTES) {
            throw new IllegalArgumentException("chainId must be 1.." + MAX_CHAIN_ID_BYTES
                    + " valid UTF-8 bytes without NUL");
        }
        Objects.requireNonNull(signingKeyHex, "signingKeyHex (yano.app-chain.signing-key) is required");
        memberKeysHex = memberKeysHex != null ? Set.copyOf(memberKeysHex) : Set.of();
        if (memberKeysHex.size() > MAX_MEMBERS) {
            throw new IllegalArgumentException("members must contain at most " + MAX_MEMBERS
                    + " keys");
        }
        peers = peers != null ? List.copyOf(peers) : List.of();
        if (maxMessageBytes <= 0)
            maxMessageBytes = DEFAULT_MAX_MESSAGE_BYTES;
        if (maxMessageBytes > MAX_MESSAGE_BYTES)
            throw new IllegalArgumentException("max-message-bytes must be <= "
                    + MAX_MESSAGE_BYTES);
        if (maxTtlSeconds <= 0)
            throw new IllegalArgumentException("max-ttl-seconds must be > 0 (ADR-071 D5: it bounds every "
                    + "envelope a block may carry)");
        if (defaultTtlSeconds <= 0)
            defaultTtlSeconds = Math.min(DEFAULT_DEFAULT_TTL_SECONDS, maxTtlSeconds);
        if (defaultTtlSeconds > maxTtlSeconds)
            throw new IllegalArgumentException("default-ttl-seconds (" + defaultTtlSeconds
                    + ") must be <= max-ttl-seconds (" + maxTtlSeconds + "): no block may carry a message "
                    + "that expires more than max-ttl-seconds after it (ADR-071 D5)");
        proposerKeyHex = proposerKeyHex != null ? proposerKeyHex.trim() : "";
        if (threshold <= 0)
            threshold = 1;
        if (blockIntervalMs <= 0)
            blockIntervalMs = DEFAULT_BLOCK_INTERVAL_MS;
        if (maxBlockMessages <= 0)
            maxBlockMessages = DEFAULT_MAX_BLOCK_MESSAGES;
        if (maxBlockMessages > MAX_BLOCK_MESSAGES)
            throw new IllegalArgumentException("block.max-messages must be <= "
                    + MAX_BLOCK_MESSAGES);
        if (blockMaxBytes <= 0)
            blockMaxBytes = DEFAULT_BLOCK_MAX_BYTES;
        if (blockMaxBytes > MAX_BLOCK_BYTES)
            throw new IllegalArgumentException("block.max-bytes must be <= "
                    + MAX_BLOCK_BYTES);
        long requiredSingleMessageBytes = (long) maxMessageBytes
                + BLOCK_ENVELOPE_HEADROOM_BYTES
                + MAX_FINALITY_CERT_HEADROOM_BYTES;
        if (blockMaxBytes < requiredSingleMessageBytes)
            throw new IllegalArgumentException("block.max-bytes must reserve the v1 finalized "
                    + "envelope/certificate headroom (minimum "
                    + requiredSingleMessageBytes + " for this profile)");
        if (stateMachineId == null || stateMachineId.isBlank())
            stateMachineId = DEFAULT_STATE_MACHINE;
        if (epochStabilityDepth < 0)
            throw new IllegalArgumentException("l1.epoch-stability-depth must be nonnegative");
        webhookUrls = webhookUrls != null ? List.copyOf(webhookUrls) : List.of();
        if (retentionKeepBlocks < 0)
            retentionKeepBlocks = 0;
        if (poolMaxMessages <= 0)
            poolMaxMessages = DEFAULT_POOL_MAX_MESSAGES;
        if (poolMaxMessages < maxBlockMessages)
            throw new IllegalArgumentException("pool.max-messages (" + poolMaxMessages
                    + ") must be >= block.max-messages (" + maxBlockMessages + ")");
        pluginSettings = pluginSettings != null ? Map.copyOf(pluginSettings) : Map.of();
        long forwardSkewMs = AppChainConsensusProfile.blockMaxForwardSkewMs(pluginSettings);
        if (maxTtlSeconds <= Math.ceilDiv(forwardSkewMs, 1_000L))
            throw new IllegalArgumentException("max-ttl-seconds (" + maxTtlSeconds + ") must exceed "
                    + AppChainConsensusProfile.BLOCK_MAX_FORWARD_SKEW_SETTING + " (" + forwardSkewMs
                    + " ms) in whole seconds: a node stamps its own messages at most max-ttl-seconds less the "
                    + "forward skew ahead, so no TTL would remain (ADR-071 D5)");
    }

    public static Builder builder(String chainId) {
        return new Builder(chainId);
    }

    /** Fluent builder — preferred over the canonical constructor for source stability. */
    public static final class Builder {
        private final String chainId;
        private String signingKeyHex;
        private Set<String> memberKeysHex = Set.of();
        private List<AppPeer> peers = List.of();
        private int maxMessageBytes = DEFAULT_MAX_MESSAGE_BYTES;
        private long maxTtlSeconds = DEFAULT_MAX_TTL_SECONDS;
        /** Zero: {@link #DEFAULT_DEFAULT_TTL_SECONDS}, capped at {@code maxTtlSeconds}. */
        private long defaultTtlSeconds;
        private String proposerKeyHex = "";
        private int threshold = 1;
        private long blockIntervalMs = DEFAULT_BLOCK_INTERVAL_MS;
        private int maxBlockMessages = DEFAULT_MAX_BLOCK_MESSAGES;
        private long blockMaxBytes = DEFAULT_BLOCK_MAX_BYTES;
        private String stateMachineId = DEFAULT_STATE_MACHINE;
        private String ledgerPath;
        private AnchorConfig anchor;
        private int l1StabilityDepth;
        private int epochStabilityDepth = -1;
        private List<String> webhookUrls = List.of();
        private int retentionKeepBlocks = DEFAULT_RETENTION_KEEP_BLOCKS;
        private int poolMaxMessages = DEFAULT_POOL_MAX_MESSAGES;
        private boolean enforceSenderSeq;
        private Map<String, String> pluginSettings = Map.of();
        private StateCommitmentIdentity stateCommitmentIdentity;

        private Builder(String chainId) {
            this.chainId = chainId;
        }

        public Builder signingKeyHex(String value) { this.signingKeyHex = value; return this; }
        public Builder memberKeysHex(Set<String> value) { this.memberKeysHex = value; return this; }
        public Builder peers(List<AppPeer> value) { this.peers = value; return this; }
        public Builder maxMessageBytes(int value) { this.maxMessageBytes = value; return this; }
        public Builder maxTtlSeconds(long value) { this.maxTtlSeconds = value; return this; }
        public Builder defaultTtlSeconds(long value) { this.defaultTtlSeconds = value; return this; }
        public Builder proposerKeyHex(String value) { this.proposerKeyHex = value; return this; }
        public Builder threshold(int value) { this.threshold = value; return this; }
        public Builder blockIntervalMs(long value) { this.blockIntervalMs = value; return this; }
        public Builder maxBlockMessages(int value) { this.maxBlockMessages = value; return this; }
        public Builder blockMaxBytes(long value) { this.blockMaxBytes = value; return this; }
        public Builder stateMachineId(String value) { this.stateMachineId = value; return this; }
        public Builder ledgerPath(String value) { this.ledgerPath = value; return this; }
        public Builder anchor(AnchorConfig value) { this.anchor = value; return this; }
        public Builder l1StabilityDepth(int value) { this.l1StabilityDepth = value; return this; }
        public Builder epochStabilityDepth(int value) { this.epochStabilityDepth = value; return this; }
        public Builder webhookUrls(List<String> value) { this.webhookUrls = value; return this; }
        public Builder retentionKeepBlocks(int value) { this.retentionKeepBlocks = value; return this; }
        public Builder poolMaxMessages(int value) { this.poolMaxMessages = value; return this; }
        public Builder enforceSenderSeq(boolean value) { this.enforceSenderSeq = value; return this; }
        public Builder pluginSettings(Map<String, String> value) { this.pluginSettings = value; return this; }

        /**
         * Adds the complete authenticated-state identity without making callers
         * manually copy its three consensus-critical settings.
         */
        public Builder stateCommitmentIdentity(StateCommitmentIdentity identity) {
            Objects.requireNonNull(identity, "identity");
            if (stateCommitmentIdentity != null && !stateCommitmentIdentity.equals(identity)) {
                throw new IllegalArgumentException("conflicting state commitment identity");
            }
            this.stateCommitmentIdentity = identity;
            return this;
        }

        public AppChainConfig build() {
            return new AppChainConfig(chainId, signingKeyHex, memberKeysHex, peers,
                    maxMessageBytes, maxTtlSeconds, defaultTtlSeconds, proposerKeyHex,
                    threshold, blockIntervalMs, maxBlockMessages, blockMaxBytes, stateMachineId,
                    ledgerPath, anchor, l1StabilityDepth,
                    epochStabilityDepth >= 0 ? epochStabilityDepth : l1StabilityDepth, webhookUrls,
                    retentionKeepBlocks, poolMaxMessages, enforceSenderSeq,
                    effectivePluginSettings());
        }

        private Map<String, String> effectivePluginSettings() {
            Map<String, String> merged = new LinkedHashMap<>(
                    pluginSettings != null ? pluginSettings : Map.of());
            if (stateCommitmentIdentity != null) {
                stateCommitmentIdentity.settings().forEach((key, value) -> {
                    String existing = merged.putIfAbsent(key, value);
                    if (existing != null && !existing.equals(value)) {
                        throw new IllegalArgumentException(
                                "conflicting state commitment setting: " + key);
                    }
                });
            }
            return Map.copyOf(merged);
        }
    }

    /**
     * Sequencing enabled when a fixed proposer is configured (v1) or a
     * sequencer mode is selected (ADR 008.2 — e.g. {@code sequencer.mode:
     * rotating} needs no fixed proposer).
     */
    public boolean sequencingEnabled() {
        return !proposerKeyHex.isEmpty() || pluginSettings.containsKey("sequencer.mode");
    }

    /**
     * The sequencer mode id this configuration selects: {@code sequencer.mode}, else {@code fixed} when a fixed
     * proposer is configured, else empty (diffusion-only). Committed in the consensus profile (ADR-073 D9).
     */
    public String sequencerModeId() {
        String mode = pluginSettings.get("sequencer.mode");
        if (mode != null && !mode.isBlank()) {
            return mode.trim();
        }
        return proposerKeyHex.isEmpty() ? "" : AppChainConsensusProfile.FIXED_SEQUENCER_MODE;
    }

    /**
     * The fixed proposer F, lowercase hex, in the {@code fixed} mode ({@code sequencer.proposer}); empty in every
     * other mode. Committed in the consensus profile (ADR-073 D9).
     */
    public String fixedProposerKeyHex() {
        if (!AppChainConsensusProfile.FIXED_SEQUENCER_MODE.equals(sequencerModeId())) {
            return "";
        }
        String proposer = proposerKeyHex.isEmpty()
                ? pluginSettings.getOrDefault("sequencer.proposer", "").trim() : proposerKeyHex;
        return proposer.toLowerCase(Locale.ROOT);
    }

    public boolean anchoringEnabled() {
        return anchor != null && anchor.enabled();
    }

    /** Bytes reserved in a proposal so adding a maximal valid certificate stays within the block cap. */
    public long finalityCertHeadroomBytes() {
        return MAX_FINALITY_CERT_HEADROOM_BYTES;
    }

    /** Maximum empty-certificate proposal size for this membership profile. */
    public long proposalMaxBytes() {
        return blockMaxBytes - finalityCertHeadroomBytes();
    }

    /**
     * L1 anchoring policy (metadata mode A1, ADR app-layer/005 D4; script
     * mode A2, ADR app-layer/008.4).
     *
     * @param enabled            anchor at all
     * @param signingKeyHex      anchor wallet Ed25519 payment key (hex 32-byte seed)
     * @param everyBlocks        anchor when this many new app blocks finalized
     * @param maxIntervalMinutes anchor at least this often while blocks are pending
     * @param metadataLabel      tx metadata label (default 7014, metadata mode)
     * @param validitySlots      anchor tx TTL: current L1 slot + this (008.1 I1.5)
     * @param fallbackFeeLovelace fee used when protocol parameters are unavailable
     * @param mode               {@code metadata} (default) or {@code script} (008.4)
     * @param script             script-mode artifact refs; null unless mode=script
     */
    public record AnchorConfig(boolean enabled,
                               String signingKeyHex,
                               long everyBlocks,
                               long maxIntervalMinutes,
                               long metadataLabel,
                               long validitySlots,
                               long fallbackFeeLovelace,
                               String mode,
                               AnchorScriptConfig script) {

        public static final long DEFAULT_VALIDITY_SLOTS = 7_200;
        public static final long DEFAULT_FALLBACK_FEE_LOVELACE = 300_000;
        public static final String MODE_METADATA = "metadata";
        public static final String MODE_SCRIPT = "script";

        /** Pre-008.1 signature — kept for source compatibility. */
        public AnchorConfig(boolean enabled, String signingKeyHex, long everyBlocks,
                            long maxIntervalMinutes, long metadataLabel) {
            this(enabled, signingKeyHex, everyBlocks, maxIntervalMinutes, metadataLabel,
                    DEFAULT_VALIDITY_SLOTS, DEFAULT_FALLBACK_FEE_LOVELACE);
        }

        /** Pre-008.4 signature (metadata mode) — kept for source compatibility. */
        public AnchorConfig(boolean enabled, String signingKeyHex, long everyBlocks,
                            long maxIntervalMinutes, long metadataLabel,
                            long validitySlots, long fallbackFeeLovelace) {
            this(enabled, signingKeyHex, everyBlocks, maxIntervalMinutes, metadataLabel,
                    validitySlots, fallbackFeeLovelace, MODE_METADATA, null);
        }

        public AnchorConfig {
            if (enabled && (signingKeyHex == null || signingKeyHex.isBlank()))
                throw new IllegalArgumentException(
                        "yano.app-chain.anchor.signing-key is required when anchoring is enabled");
            if (everyBlocks <= 0)
                everyBlocks = 10;
            if (maxIntervalMinutes <= 0)
                maxIntervalMinutes = 60;
            if (metadataLabel <= 0)
                metadataLabel = 7014;
            if (validitySlots <= 0)
                validitySlots = DEFAULT_VALIDITY_SLOTS;
            if (fallbackFeeLovelace <= 0)
                fallbackFeeLovelace = DEFAULT_FALLBACK_FEE_LOVELACE;
            if (mode == null || mode.isBlank())
                mode = MODE_METADATA;
            if (!MODE_METADATA.equals(mode) && !MODE_SCRIPT.equals(mode))
                throw new IllegalArgumentException(
                        "yano.app-chain.anchor.mode must be 'metadata' or 'script', got: " + mode);
            if (MODE_SCRIPT.equals(mode) && script == null)
                script = AnchorScriptConfig.defaults();
        }

        public boolean scriptMode() {
            return MODE_SCRIPT.equals(mode);
        }
    }

    /**
     * Script-anchor (A2) artifact references (ADR app-layer/008.4 §2.4). Each
     * ref selects a compiled Plutus V3 UPLC artifact; script hash and address
     * are ALWAYS derived from the resolved artifact, never from source:
     * <ul>
     *   <li>{@code builtin:aiken} — the bundled release Aiken artifact</li>
     *   <li>{@code file:/path} — a .plutus.json blueprint or raw double-CBOR hex file</li>
     *   <li>{@code hex:...} — inline double-CBOR UPLC hex</li>
     * </ul>
     *
     * @param validatorRef    parameterized anchor spending validator artifact
     * @param threadPolicyRef parameterized one-shot thread NFT policy artifact
     */
    public record AnchorScriptConfig(String validatorRef, String threadPolicyRef) {

        public static final String BUILTIN_AIKEN = "builtin:aiken";

        public static AnchorScriptConfig defaults() {
            return new AnchorScriptConfig(BUILTIN_AIKEN, BUILTIN_AIKEN);
        }

        public AnchorScriptConfig {
            if (validatorRef == null || validatorRef.isBlank())
                validatorRef = BUILTIN_AIKEN;
            if (threadPolicyRef == null || threadPolicyRef.isBlank())
                threadPolicyRef = BUILTIN_AIKEN;
        }
    }

    /** One app-group peer endpoint. */
    public record AppPeer(String host, int port) {
        public AppPeer {
            Objects.requireNonNull(host, "host");
            if (port <= 0 || port > 65535)
                throw new IllegalArgumentException("Invalid app peer port: " + port);
        }

        /** Parse "host:port". */
        public static AppPeer parse(String value) {
            int idx = value.lastIndexOf(':');
            if (idx <= 0)
                throw new IllegalArgumentException("App peer must be host:port, got: " + value);
            return new AppPeer(value.substring(0, idx).trim(),
                    Integer.parseInt(value.substring(idx + 1).trim()));
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
