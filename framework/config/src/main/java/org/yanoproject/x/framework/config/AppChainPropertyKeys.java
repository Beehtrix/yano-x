package org.yanoproject.x.framework.config;

/**
 * App-chain (parallel application ledger over the appmsg protocol) settings.
 * See adr/app-layer/005-yano-app-chain-framework.md.
 */
public final class AppChainPropertyKeys {
    public static final String ENABLED = "yano.app-chain.enabled";
    /** Node-local root directory containing one RocksDB ledger per hosted app chain. */
    public static final String STORAGE_PATH = "yano.app-chain.storage.path";
    /** App-only network magic (unsigned 32-bit) of a standalone {@code yano.mode=app-ledger} node. */
    public static final String NETWORK_MAGIC = "yano.app-chain.network-magic";
    /**
     * Multi-chain config (ADR 006 E5.2): runtime-globals key holding a
     * List of Maps of suffix-keyed chain settings, populated by adapters
     * from indexed properties yano.app-chain.chains[i].&lt;suffix&gt;.
     * When absent, the flat yano.app-chain.* keys define a single chain.
     */
    public static final String CHAINS = "yano.app-chain.chains";
    public static final String CHAIN_ID = "yano.app-chain.chain-id";
    /** This member's Ed25519 private key (hex, 32-byte seed). Required when enabled. */
    public static final String SIGNING_KEY = "yano.app-chain.signing-key";
    /** Comma-separated hex Ed25519 public keys of group members. */
    public static final String MEMBERS = "yano.app-chain.members";
    /** Comma-separated app-group peers as host:port. */
    public static final String PEERS = "yano.app-chain.peers";
    public static final String MAX_MESSAGE_BYTES = "yano.app-chain.max-message-bytes";
    public static final String MAX_TTL_SECONDS = "yano.app-chain.max-ttl-seconds";
    public static final String DEFAULT_TTL_SECONDS = "yano.app-chain.default-ttl-seconds";
    /** Fixed sequencer's Ed25519 public key (hex). Empty = diffusion-only (no ledger). */
    public static final String SEQUENCER_PROPOSER = "yano.app-chain.sequencer.proposer";
    /** Finality certificate signature threshold (n of members). */
    public static final String THRESHOLD = "yano.app-chain.threshold";
    /**
     * Outbound app transport: {@code shared} (default — ride the L1 peer
     * session to a peer that is also the configured upstream; one TCP
     * connection per peer pair, dedicated fallback on outage) or
     * {@code dedicated} (always dial a separate app connection, e.g. for
     * bandwidth isolation from L1 sync).
     */
    public static final String TRANSPORT_MODE = "yano.app-chain.transport.mode";
    public static final String BLOCK_INTERVAL_MS = "yano.app-chain.block.interval-ms";
    public static final String BLOCK_MAX_MESSAGES = "yano.app-chain.block.max-messages";
    /** Start the next block as soon as one commits while messages wait; node-local, default true. */
    public static final String BLOCK_PROPOSE_ON_COMMIT = "yano.app-chain.block.propose-on-commit";
    /** Earliest a block proposed on commit follows its parent's timestamp; node-local, unset = block.interval-ms. */
    public static final String BLOCK_MIN_INTERVAL_MS = "yano.app-chain.block.min-interval-ms";
    /** Node-local cap on the messages this node selects as proposer for one block; at most block.max-messages. */
    public static final String BLOCK_PROPOSER_MAX_MESSAGES = "yano.app-chain.block.proposer-max-messages";
    /** ADR-070 D8: how long a member waits for gossip before it asks for a full proposal, in % of the round timeout. */
    public static final String BLOCK_COMPACT_GOSSIP_WAIT_PERCENT = "yano.app-chain.block.compact.gossip-wait-percent";
    /** Primary block-size cap in bytes (serialized block/proposal). */
    public static final String BLOCK_MAX_BYTES = "yano.app-chain.block.max-bytes";
    /** Built-in state machine id; default "ordered-log". */
    public static final String STATE_MACHINE = "yano.app-chain.state-machine";
    /** Require an MPF profile whose state proofs can be consumed by L1 validators. */
    public static final String STATE_L1_PROOF_CONSUMPTION_REQUIRED =
            "yano.app-chain.state.l1-proof-consumption-required";
    /** Number of contiguous finalized app heights kept available for new proofs. */
    public static final String STATE_PROOF_PRUNING_RETAIN_HEIGHTS =
            "yano.app-chain.state.proof-pruning.retain-heights";
    /** Delay between background proof-pruning passes. */
    public static final String STATE_PROOF_PRUNING_INTERVAL_SECONDS =
            "yano.app-chain.state.proof-pruning.interval-seconds";
    /** Workers that mark retained trie nodes in a proof-pruning pass; more workers raise random-read IOPS. */
    public static final String STATE_PROOF_PRUNING_MARK_THREADS =
            "yano.app-chain.state.proof-pruning.mark-threads";
    /**
     * The node's storage tier (ADR-071 D9): {@code archive} (default), {@code prune-proofs} or
     * {@code prune-history}. Node-local; never in consensus identity.
     */
    public static final String STORAGE_TIER = "yano.app-chain.storage.tier";
    /** Comma-separated archive nodes for this chain; without one a pruning tier reports a status warning. */
    public static final String STORAGE_ARCHIVE_PEERS = "yano.app-chain.storage.archive-peers";
    /**
     * ADR-076 D3: bound, in MiB, of the queued write records of the state history archive ({@code archive} tier, MPF);
     * past it new heights are not captured. Node-local.
     */
    public static final String STORAGE_HISTORY_QUEUE_MAX_MB = "yano.app-chain.storage.history.queue-max-mb";
    /** ADR-076 D3: free space, in MiB, the ledger volume keeps besides an admitted write record. Node-local. */
    public static final String STORAGE_HISTORY_MIN_FREE_MB = "yano.app-chain.storage.history.min-free-mb";
    /** ADR-076 D3: largest write record, in MiB, that is captured; a larger one is not. Node-local. */
    public static final String STORAGE_HISTORY_MAX_RECORD_MB = "yano.app-chain.storage.history.max-record-mb";
    /** ADR-076 D4: directory of the sealed state history archive; unset, {@code <ledger path>-history}. Node-local. */
    public static final String STORAGE_HISTORY_DIR = "yano.app-chain.storage.history.dir";
    /** ADR-076 D4: a queued range is sealed once it holds this many heights. Node-local. */
    public static final String STORAGE_HISTORY_SEGMENT_HEIGHTS = "yano.app-chain.storage.history.segment-heights";
    /** ADR-076 D4: the oldest queued range is also sealed at this many MiB of write records. Node-local. */
    public static final String STORAGE_HISTORY_SEGMENT_MAX_MB = "yano.app-chain.storage.history.segment-max-mb";
    /** ADR-076 D4: the oldest queued range is also sealed once queued this many seconds. Node-local. */
    public static final String STORAGE_HISTORY_SEGMENT_MAX_SECONDS =
            "yano.app-chain.storage.history.segment-max-seconds";
    /** ADR-076 D5: a snapshot of the archived state is folded at every multiple of this many heights. Node-local. */
    public static final String STORAGE_HISTORY_SNAPSHOT_EVERY_HEIGHTS =
            "yano.app-chain.storage.history.snapshot-every-heights";
    /** ADR-076 D5, D7: the newest folded snapshots kept locally. Node-local. */
    public static final String STORAGE_HISTORY_SNAPSHOT_KEEP = "yano.app-chain.storage.history.snapshot-keep";
    /**
     * ADR-076 D8, Q8: where an {@code appchain history serve} for this chain answers; the history routes add it to
     * {@code STATE_PRUNED}. Node-local.
     */
    public static final String STORAGE_HISTORY_PUBLIC_URL = "yano.app-chain.storage.history.public-url";
    /**
     * ADR-076 D7: aliases of {@code state-publication-stores.<type>.targets.<alias>} targets the state history archive
     * is uploaded to; only stores that list and read back ({@code s3} with credentials, {@code file}). Node-local.
     */
    public static final String STORAGE_HISTORY_STORES = "yano.app-chain.storage.history.stores";
    /**
     * ADR-076 D7: when a local sole copy (segment, snapshot not folded here) may be deleted once every store holds it:
     * {@code all} (never, the default), a height count, or a duration such as {@code 30d}. Node-local.
     */
    public static final String STORAGE_HISTORY_LOCAL_RETENTION = "yano.app-chain.storage.history.local-retention";
    /** ADR-076 D7: the uploader's average rate in megabits per second; unset, no limit. Node-local. */
    public static final String STORAGE_HISTORY_UPLOAD_MAX_MBPS = "yano.app-chain.storage.history.upload-max-mbps";
    /**
     * ADR-076 D11: the optional body archive. Each segment also holds its heights' messages, and old message bodies
     * leave RocksDB once every configured store holds a checked copy. Archive tier on MPF only; cannot be turned off
     * after a strip. Node-local.
     */
    public static final String STORAGE_HISTORY_ARCHIVE_BODIES = "yano.app-chain.storage.history.archive-bodies";
    /**
     * Bytes of committed MPF trie nodes this node keeps in memory across blocks (node-local, in no digest); {@code 0}
     * disables the cache. It changes only speed, never a root, a proof or a read.
     */
    public static final String STATE_MPF_NODE_CACHE_MAX_BYTES =
            "yano.app-chain.state.mpf-node-cache.max-bytes";
    public static final String ANCHOR_ENABLED = "yano.app-chain.anchor.enabled";
    /** Anchor wallet Ed25519 payment key (hex, 32-byte seed). */
    public static final String ANCHOR_SIGNING_KEY = "yano.app-chain.anchor.signing-key";
    public static final String ANCHOR_EVERY_BLOCKS = "yano.app-chain.anchor.every-blocks";
    public static final String ANCHOR_MAX_INTERVAL_MINUTES = "yano.app-chain.anchor.max-interval-minutes";
    public static final String ANCHOR_METADATA_LABEL = "yano.app-chain.anchor.metadata-label";
    /** Anchor tx TTL: current L1 slot + this many slots (008.1 I1.5). */
    public static final String ANCHOR_VALIDITY_SLOTS = "yano.app-chain.anchor.validity-slots";
    /** Anchor tx fee when protocol parameters are unavailable. */
    public static final String ANCHOR_FALLBACK_FEE_LOVELACE = "yano.app-chain.anchor.fallback-fee-lovelace";
    /** Anchor mode: metadata (default, A1) or script (A2, ADR 008.4). */
    public static final String ANCHOR_MODE = "yano.app-chain.anchor.mode";
    /** Script-anchor validator artifact ref: builtin:aiken | file:/path | hex:... */
    public static final String ANCHOR_SCRIPT_VALIDATOR = "yano.app-chain.anchor.script.validator";
    /** Script-anchor thread-policy artifact ref (same forms as the validator). */
    public static final String ANCHOR_SCRIPT_THREAD_POLICY = "yano.app-chain.anchor.script.thread-policy";
    /** Depth (L1 blocks) of the stable L1 reference in app blocks; 0 = disabled. */
    public static final String L1_STABILITY_DEPTH = "yano.app-chain.l1.stability-depth";
    public static final String L1_EPOCH_STABILITY_DEPTH = "yano.app-chain.l1.epoch-stability-depth";
    /** Comma-separated webhook URLs receiving finalized blocks (at-least-once, cursored). */
    public static final String WEBHOOKS = "yano.app-chain.webhooks";
    /**
     * Blocks below the last anchored height whose bodies, message ids and outcome records the {@code prune-history}
     * storage tier keeps.
     */
    public static final String RETENTION_KEEP_BLOCKS = "yano.app-chain.retention.keep-blocks";
    /** Pending-pool capacity; full pool = 429 on submit, counted drops inbound. */
    public static final String POOL_MAX_MESSAGES = "yano.app-chain.pool.max-messages";
    /** Consensus-visible sender-seq enforcement (008.1 I1.2); default false. */
    public static final String MESSAGE_ENFORCE_SENDER_SEQ = "yano.app-chain.message.enforce-sender-seq";
    /** Share of the pool at which local submissions get 429 (ADR 008.1.1 I1.2b); node-local, default 75. */
    public static final String POOL_LOCAL_SUBMIT_LIMIT_PERCENT = "yano.app-chain.pool.local-submit-limit-percent";
    /** Re-sequencings of one accepted message before it is dropped as stale (I1.2b); node-local, 0..16. */
    public static final String MESSAGE_RESEQUENCE_MAX_ATTEMPTS = "yano.app-chain.message.resequence.max-attempts";
    /** Own orphans re-sequenced per finalized block at most (I1.2b); node-local. */
    public static final String MESSAGE_RESEQUENCE_MAX_PER_COMMIT =
            "yano.app-chain.message.resequence.max-per-commit";
    /**
     * Threads per parallel block-execution step, the calling thread included (ADR-067 D11); node-wide, node-local.
     * {@code 0} (default) runs today's serial code; above that, at most the available processors.
     */
    public static final String EXECUTION_PARALLEL_THREADS = "yano.app-chain.execution.parallel.threads";
    /**
     * The parallel block executor (ADR-067 D11): {@code off} (default), {@code shadow} or {@code on}; node-wide,
     * node-local, in no digest. Only state machines that opt in are affected.
     */
    public static final String EXECUTION_PARALLEL_MODE = "yano.app-chain.execution.parallel.mode";
    /**
     * Shortest run of eligible messages the executor speculates (ADR-067 D11); shorter runs execute in order. Each run
     * copies the block's pending writes when it freezes, so a very low value with many short runs (runs split by
     * barriers) costs near-quadratic time in the block's writes.
     */
    public static final String EXECUTION_PARALLEL_MIN_RUN = "yano.app-chain.execution.parallel.min-run";
    /** Opt-in API-key authentication for READ/SUBMIT; PRIVILEGED always requires a full key. */
    public static final String API_AUTH_ENABLED = "yano.app-chain.api.auth.enabled";
    /**
     * Comma-separated API keys. An unscoped {@code key} enables privileged
     * operations; {@code key=topicA|topicB} is submission-topic scoped when
     * broad API authentication is enabled.
     */
    public static final String API_KEYS = "yano.app-chain.api.keys";
    /** Comma-separated keys authorized only for authenticated-snapshot lifecycle administration. */
    public static final String SNAPSHOT_ADMIN_API_KEYS =
            "yano.app-chain.api.snapshot-admin-keys";
    /** Reject unknown keys only inside runtime-owned namespaces with FULL metadata coverage. */
    public static final String VALIDATION_STRICT = "yano.app-chain.validation.strict";
    /** Project lock identity exposed only through the privileged diagnostics endpoint. */
    public static final String DX_RESOLVED_CONFIG_DIGEST =
            "yano.app-chain.dx.resolved-config-digest";
    /** Release catalog identity exposed only through the privileged diagnostics endpoint. */
    public static final String DX_RELEASE_CATALOG_DIGEST =
            "yano.app-chain.dx.release-catalog-digest";
    private AppChainPropertyKeys() {
    }
}
