package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * ADR-059 r28 (D8g §7 and §9, D14, D18): a chain's data-availability mode and receipt retention, pinned in genesis,
 * and the node startup checks and trust-label field that follow from them.
 *
 * <pre>
 * machines.asset-payments.data-availability.mode (member-retention)       published, member-retention or none
 * machines.asset-payments.data-availability.checkpoint-interval-blocks    K, at least 1,000 (86,400); used in
 *                                                                          published only
 * machines.asset-payments.receipts.retention (forever)                     forever, or whole days, at least 365
 * </pre>
 *
 * <p>All three always enter the settings digest, their defaults included, so two chains that differ only here never
 * share a digest, and a default can never change underneath a running chain. This departs on purpose from the "only
 * when present" convention of {@code forced.*}: these settings define the trust label and the state layout.
 *
 * <p>The scripts, exit mode and every exit path are the same in all modes; only where exit proofs come from differs:
 * <ul>
 *   <li>{@code published}: change sets and checkpoints on independent stores; exits work with every operator gone;</li>
 *   <li>{@code member-retention}: each member keeps proofs from the latest L1-stable anchor on; exits work while one
 *       member organization survives, or with the user's saved proofs;</li>
 *   <li>{@code none}: exits need an operator's proofs or the user's own saved proofs.</li>
 * </ul>
 *
 * @param mode                     the data-availability mode
 * @param checkpointIntervalBlocks {@code K}: checkpoints fall at roots where {@code floor(n / K) > floor(s / K)}
 * @param receiptRetentionMs       {@link OutcomeKeys#FOREVER}, or the receipts' retention in milliseconds
 */
record DataAvailability(Mode mode, long checkpointIntervalBlocks, long receiptRetentionMs) {
    static final String MODE = "data-availability.mode";
    static final String CHECKPOINT_INTERVAL = "data-availability.checkpoint-interval-blocks";
    static final String RECEIPTS_RETENTION = "receipts.retention";
    static final String FOREVER = "forever";
    static final long DEFAULT_CHECKPOINT_INTERVAL_BLOCKS = 86_400;
    static final long MIN_CHECKPOINT_INTERVAL_BLOCKS = 1_000;
    static final long MIN_RETENTION_DAYS = 365;
    /** The most days whose milliseconds a {@code long} holds; only this representation bound applies. */
    static final long MAX_RETENTION_DAYS = Long.MAX_VALUE / 86_400_000L;
    static final long DAY_MS = 86_400_000L;
    /** The Cardano mainnet address network id; a domain pinned to it is a mainnet domain (D8g §7). */
    static final int MAINNET_NETWORK_ID = 1;

    /** The defaults: {@code member-retention}, a checkpoint interval of 86,400 blocks, and receipts kept forever. */
    static final DataAvailability DEFAULTS = new DataAvailability(Mode.MEMBER_RETENTION,
            DEFAULT_CHECKPOINT_INTERVAL_BLOCKS, OutcomeKeys.FOREVER);

    /** Every setting key this record reads, relative to {@code machines.asset-payments.}. */
    static final List<String> KEYS = List.of(MODE, CHECKPOINT_INTERVAL, RECEIPTS_RETENTION);

    /** The modes, each with its wire name, its trust-label value and its one sentence of meaning (D18). */
    enum Mode {
        PUBLISHED("published", "PUBLISHED", "Exits work with every operator gone: anyone rebuilds the state at the"
                + " frozen root from L1 and the data published to independent stores."),
        MEMBER_RETENTION("member-retention", "MEMBER_RETENTION", "Exits work while one member organization survives"
                + " and serves proofs, or with the user's own saved proofs for the frozen root."),
        NONE("none", "OPERATORS_ONLY", "Exits need an operator's proofs, or the user's own saved proofs for the"
                + " frozen root.");

        private final String wire;
        private final String label;
        private final String meaning;

        Mode(String wire, String label, String meaning) {
            this.wire = wire;
            this.label = label;
            this.meaning = meaning;
        }

        /** The setting's value, such as {@code member-retention}. */
        String wire() {
            return wire;
        }

        /** The trust label's data-availability field, such as {@code MEMBER_RETENTION}. */
        String label() {
            return label;
        }

        /** What the mode guarantees without operators, in one sentence. */
        String meaning() {
            return meaning;
        }

        static Mode of(String wire) {
            for (Mode mode : values()) {
                if (mode.wire.equals(wire)) return mode;
            }
            throw new IllegalArgumentException(AssetPaymentsSettings.PREFIX + MODE + " must be published,"
                    + " member-retention or none, got '" + wire + "'");
        }
    }

    /** The trust-label text when no store of this node is declared {@code independent=true} (D8g §7, D18). */
    static final String NO_INDEPENDENT_STORE = "no independent store declared";
    /** The trust-label text when every store of this node is a local {@code file} store (demo only). */
    static final String FILE_ONLY = "local files only (demo)";
    /**
     * The reduced-guarantee text: an independent store lacks a change set since the latest attested checkpoint (for
     * example after the override), so the guarantee is reduced until backfill completes. The publication worker
     * (framework addition 14) reports that state through the domain query service; this ledger only names the
     * text.
     */
    static final String REDUCED = "reduced guarantee: an independent store lacks recent change sets until backfill"
            + " completes";

    DataAvailability {
        if (mode == null) throw new IllegalArgumentException("data-availability mode");
        if (checkpointIntervalBlocks < MIN_CHECKPOINT_INTERVAL_BLOCKS) {
            throw new IllegalArgumentException(AssetPaymentsSettings.PREFIX + CHECKPOINT_INTERVAL
                    + " must be at least " + MIN_CHECKPOINT_INTERVAL_BLOCKS + " blocks");
        }
        if (receiptRetentionMs != OutcomeKeys.FOREVER && (receiptRetentionMs % DAY_MS != 0
                || receiptRetentionMs / DAY_MS < MIN_RETENTION_DAYS
                || receiptRetentionMs / DAY_MS > MAX_RETENTION_DAYS)) {
            throw new IllegalArgumentException(AssetPaymentsSettings.PREFIX + RECEIPTS_RETENTION
                    + " must be forever or whole days, at least " + MIN_RETENTION_DAYS);
        }
    }

    /** Reads the three settings from the ledger's own {@code machines.asset-payments.*} suffixes. */
    static DataAvailability parse(Map<String, String> settings) {
        for (String key : settings.keySet()) {
            // A misspelt key would otherwise silently leave the default in force.
            if ((key.startsWith("data-availability.") || key.startsWith("receipts.")) && !KEYS.contains(key)) {
                throw new IllegalArgumentException("unknown setting " + AssetPaymentsSettings.PREFIX + key
                        + "; the data-availability settings are " + KEYS);
            }
        }
        Mode mode = Mode.of(text(settings, MODE, Mode.MEMBER_RETENTION.wire()));
        String interval = text(settings, CHECKPOINT_INTERVAL, String.valueOf(DEFAULT_CHECKPOINT_INTERVAL_BLOCKS));
        long blocks;
        try {
            blocks = Long.parseLong(interval);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(AssetPaymentsSettings.PREFIX + CHECKPOINT_INTERVAL
                    + " must be a whole number of blocks, at least " + MIN_CHECKPOINT_INTERVAL_BLOCKS, invalid);
        }
        return new DataAvailability(mode, blocks, retention(text(settings, RECEIPTS_RETENTION, FOREVER)));
    }

    private static long retention(String value) {
        if (FOREVER.equals(value)) return OutcomeKeys.FOREVER;
        String refusal = AssetPaymentsSettings.PREFIX + RECEIPTS_RETENTION + " must be forever, or a whole number of"
                + " days of at least " + MIN_RETENTION_DAYS + " (such as 365), got '" + value + "'";
        if (!value.matches("[0-9]+")) throw new IllegalArgumentException(refusal);
        long days;
        try {
            days = Long.parseLong(value);
        } catch (NumberFormatException beyondLong) {
            throw new IllegalArgumentException(refusal + ": too large", beyondLong);
        }
        if (days < MIN_RETENTION_DAYS) throw new IllegalArgumentException(refusal);
        if (days > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException(refusal + ": more days than milliseconds can count; use forever");
        }
        return days * DAY_MS;
    }

    private static String text(Map<String, String> settings, String key, String fallback) {
        String value = settings.get(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /** The settings-digest fields, always present, defaults included. */
    List<String> digestFields() {
        return List.of(MODE + "=" + mode.wire(), CHECKPOINT_INTERVAL + "=" + checkpointIntervalBlocks,
                RECEIPTS_RETENTION + "=" + retentionText());
    }

    /** {@code forever}, or the retention in whole days. */
    String retentionText() {
        return receiptRetentionMs == OutcomeKeys.FOREVER ? FOREVER : String.valueOf(receiptRetentionMs / DAY_MS);
    }

    // ------------------------------------------------------------------ node startup (framework addition 12)

    /** What the node startup check found besides refusals: the warnings to log (node-local, never consensus). */
    record Startup(List<String> warnings) {
        Startup {
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * ADR-059 D8g §7 (r28) startup checks, per mode, against this node's publication and proof-pruning settings.
     * A refusal is an {@link IllegalArgumentException} that names the exact setting to change; every other finding is
     * a warning. Run from the machine's {@code init}: whether the node co-signs is known only from then on (every
     * member whose script-anchor co-sign verifier is wired co-signs, whatever its follower settings). Without the
     * runtime's settings (a context built outside it), pruning is read from the chain's settings and the node counts
     * as neither co-signing nor anchoring, so only warnings result.
     *
     * @param settings            the parsed genesis settings
     * @param publication         this node's publication settings, when the runtime supplies them
     * @param chainSettings       the chain's settings, for the fallback
     * @param anchorMaxIntervalMs this node's anchoring cadence, empty when it does not anchor
     */
    static Startup check(AssetPaymentsSettings settings, Optional<AnchorPublicationSettings> publication,
                         Map<String, String> chainSettings, OptionalLong anchorMaxIntervalMs) {
        AnchorPublicationSettings node = publication.orElseGet(() -> fallback(chainSettings, anchorMaxIntervalMs));
        DataAvailability da = settings.dataAvailability();
        String modeSetting = AnchorPublicationSettings.property(chainKey(MODE));
        List<String> warnings = new ArrayList<>();
        boolean member = node.coSigning() || node.anchoring();
        boolean floorMissing = node.proofPruning() && !node.anchorFloor();
        String floor = AnchorPublicationSettings.property(AnchorPublicationSettings.ANCHOR_FLOOR);
        String pruning = AnchorPublicationSettings.property(AnchorPublicationSettings.PROOF_PRUNING);
        switch (da.mode()) {
            case PUBLISHED -> {
                boolean mainnet = settings.addressNetworkId() == MAINNET_NETWORK_ID;
                if (node.coSigning()) {
                    checkNetwork(node, mainnet, modeSetting);
                    checkPublishedCoSigner(node, mainnet, modeSetting);
                    if (floorMissing) {
                        throw new IllegalArgumentException("asset-payments (" + modeSetting + "=published): this"
                                + " co-signing node prunes proofs, but its change-set check needs the trie at the"
                                + " spent anchor's root: set " + floor + "=true, or " + pruning + "=false");
                    }
                    if (node.anchoring()) checkTiming(settings, node, anchorMaxIntervalMs, modeSetting);
                } else if (floorMissing && settings.exitModeTopic().isPresent()) {
                    warnings.add(pruningWarning(floor, pruning));
                }
                if (node.anchoring() && !node.coSigning()) {
                    checkTiming(settings, node, anchorMaxIntervalMs, modeSetting);
                }
                // The store texts are about this node's own targets: a node without any (a follower) adds none.
                if (!node.coSigning() && node.stores().isEmpty()) break;
                long distinct = node.stores().stream()
                        .filter(store -> !mainnet || !AnchorPublicationSettings.Store.FILE.equals(store.type()))
                        .map(AnchorPublicationSettings.Store::targetId).distinct().count();
                if (distinct == node.minRetrievable()) {
                    // Counted as reads count: distinct target ids (and no file target on a mainnet domain).
                    warnings.add("asset-payments: " + AnchorPublicationSettings.property(
                            AnchorPublicationSettings.STORES) + " names exactly "
                            + AnchorPublicationSettings.property(AnchorPublicationSettings.MIN_RETRIEVABLE) + " ("
                            + node.minRetrievable() + ") stores, so one store outage halts new withdrawals; add a"
                            + " store");
                }
                if (node.fileOnly()) {
                    warnings.add("asset-payments: every publication store of this node is a local file store,"
                            + " which is for demos only (" + FILE_ONLY + ")");
                }
                if (!node.anyIndependent()) {
                    warnings.add("asset-payments: no publication store of this node is declared independent of"
                            + " the members (" + NO_INDEPENDENT_STORE + "); production needs one: set "
                            + AnchorPublicationSettings.property(AnchorPublicationSettings.STORE_TARGETS
                            + "<type>.targets.<alias>.independent") + "=true on a store an auditor or regulator"
                            + " runs");
                }
            }
            case MEMBER_RETENTION -> {
                refusePublicationOutsidePublished(node, da.mode(), modeSetting);
                if (floorMissing && member) {
                    throw new IllegalArgumentException("asset-payments (" + modeSetting + "=member-retention):"
                            + " this member prunes proofs without the L1-stable anchor floor, so it could stop"
                            + " serving the proofs exits need while it is the last member organization: set "
                            + floor + "=true, or " + pruning + "=false");
                }
                if (floorMissing && settings.exitModeTopic().isPresent()) {
                    warnings.add(pruningWarning(floor, pruning));
                }
                if (!node.stores().isEmpty()) {
                    warnings.add("asset-payments (" + modeSetting + "=member-retention): this node configures"
                            + " publication stores, which this chain does not use; they are ignored");
                }
            }
            case NONE -> {
                refusePublicationOutsidePublished(node, da.mode(), modeSetting);
                // r25: only a warning remains in this mode.
                if (floorMissing && settings.exitModeTopic().isPresent()) {
                    warnings.add(pruningWarning(floor, pruning));
                }
            }
        }
        return new Startup(warnings);
    }

    /**
     * Outside {@code published}, a co-signing node with publication enabled would require a pointer and a published
     * change set no other member produces (sign request v2): it refuses to start rather than never sign.
     */
    private static void refusePublicationOutsidePublished(AnchorPublicationSettings node, Mode mode,
                                                          String modeSetting) {
        if (node.coSigning() && node.enabled()) {
            throw new IllegalArgumentException("asset-payments (" + modeSetting + "=" + mode.wire() + "): this"
                    + " chain publishes no state, so a co-signing node must not check publication: set "
                    + AnchorPublicationSettings.property(AnchorPublicationSettings.ENABLED) + "=false");
        }
    }

    /** The protocol magic of Cardano mainnet. */
    static final long MAINNET_PROTOCOL_MAGIC = 764_824_073L;

    /**
     * G12: one mainnet policy. The node's signing and backfill read mainnet from the L1 it follows; the domain pins its
     * network id. A co-signer where the two disagree refuses to start, so startup, signing and backfill agree.
     */
    private static void checkNetwork(AnchorPublicationSettings node, boolean mainnetDomain, String modeSetting) {
        if (node.l1NetworkMagic().isEmpty()) return;
        boolean mainnetL1 = node.l1NetworkMagic().getAsLong() == MAINNET_PROTOCOL_MAGIC;
        if (mainnetL1 != mainnetDomain) {
            throw new IllegalArgumentException("asset-payments (" + modeSetting + "=published): the domain's network"
                    + " (" + AssetPaymentsSettings.PREFIX + "domain.address-network-id=" + (mainnetDomain ? 1 : 0)
                    + ") and the L1 this node follows (protocol magic " + node.l1NetworkMagic().getAsLong()
                    + ") disagree on mainnet: fix " + AssetPaymentsSettings.PREFIX + "domain.address-network-id, or"
                    + " run this node on the domain's network");
        }
    }

    private static void checkPublishedCoSigner(AnchorPublicationSettings node, boolean mainnet, String modeSetting) {
        String enabled = AnchorPublicationSettings.property(AnchorPublicationSettings.ENABLED);
        String minRetrievable = AnchorPublicationSettings.property(AnchorPublicationSettings.MIN_RETRIEVABLE);
        String stores = AnchorPublicationSettings.property(AnchorPublicationSettings.STORES);
        String prefix = "asset-payments (" + modeSetting + "=published): ";
        if (!node.enabled()) {
            throw new IllegalArgumentException(prefix + "a co-signing node must check that every advance's data is"
                    + " published before it signs: set " + enabled + "=true and name its stores in " + stores);
        }
        if (node.minRetrievable() < AnchorPublicationSettings.DEFAULT_MIN_RETRIEVABLE) {
            throw new IllegalArgumentException(prefix + minRetrievable + " is " + node.minRetrievable()
                    + ": set it to at least " + AnchorPublicationSettings.DEFAULT_MIN_RETRIEVABLE + "; to ride out a"
                    + " store outage, use the time-boxed publication override of the leader handover runbook");
        }
        long counted = node.stores().stream()
                .filter(store -> !mainnet || !AnchorPublicationSettings.Store.FILE.equals(store.type()))
                .map(AnchorPublicationSettings.Store::targetId).distinct().count();
        if (counted < node.minRetrievable()) {
            throw new IllegalArgumentException(prefix + stores + " names " + counted + " distinct"
                    + (mainnet ? " non-file" : "") + " store targets, fewer than " + minRetrievable + " ("
                    + node.minRetrievable() + "): add stores to " + stores
                    + (mainnet ? " (local file stores never count on a mainnet domain)" : ""));
        }
        if (mainnet && !node.anyIndependent()) {
            throw new IllegalArgumentException(prefix + "on a mainnet domain a co-signing node needs at least one"
                    + " store operated independently of the members: set " + AnchorPublicationSettings.property(
                    AnchorPublicationSettings.STORE_TARGETS + "<type>.targets.<alias>.independent")
                    + "=true on such a store, and list it in " + stores);
        }
    }

    /**
     * D8g §7 stall safety, on the anchoring node: {@code max-interval + publish-timeout + verify-timeout} must be at
     * most a tenth of the smaller exit-mode timeout, so publication can never be what fires trigger (a) or (b).
     */
    private static void checkTiming(AssetPaymentsSettings settings, AnchorPublicationSettings node,
                                    OptionalLong anchorMaxIntervalMs, String modeSetting) {
        if (settings.forced().isEmpty() || anchorMaxIntervalMs.isEmpty()) return;
        AssetPaymentsSettings.Forced forced = settings.forced().get();
        long bound = Math.min(forced.heartbeatTimeoutMs(), forced.deadlineMs()) / 10;
        long total = saturatingAdd(saturatingAdd(anchorMaxIntervalMs.getAsLong(), node.publishTimeoutMs()),
                node.verifyTimeoutMs());
        if (total > bound) {
            throw new IllegalArgumentException("asset-payments (" + modeSetting + "=published): on the anchoring"
                    + " node, anchor.max-interval-minutes + "
                    + AnchorPublicationSettings.property(AnchorPublicationSettings.PUBLISH_TIMEOUT_MS) + " + "
                    + AnchorPublicationSettings.property(AnchorPublicationSettings.VERIFY_TIMEOUT_MS) + " is "
                    + total + " ms, more than a tenth of min(forced.heartbeat-timeout-ms, forced.deadline-ms) ("
                    + bound + " ms): lower them, or raise " + AssetPaymentsSettings.PREFIX + "forced.*");
        }
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    private static String pruningWarning(String floor, String pruning) {
        return "asset-payments: " + pruning + "=true without " + floor + "=true: this node can prune the proofs under"
                + " the live anchor's root that Exit relaying and user exits need; set the floor (ADR-059 D8b), or"
                + " leave proof pruning off. Once exit mode is recorded, the frozen height is kept either way"
                + " (D8g §7).";
    }

    /** A machine setting's key relative to {@code yano.app-chain.}. */
    static String chainKey(String key) {
        return AssetPaymentsSettings.PREFIX + key;
    }

    private static AnchorPublicationSettings fallback(Map<String, String> chainSettings,
                                                      OptionalLong anchorMaxIntervalMs) {
        return new AnchorPublicationSettings(false, false, flag(chainSettings, AnchorPublicationSettings.ENABLED),
                AnchorPublicationSettings.DEFAULT_MIN_RETRIEVABLE, List.of(), true,
                AnchorPublicationSettings.DEFAULT_TIMEOUT_MS,
                AnchorPublicationSettings.DEFAULT_TIMEOUT_MS,
                flag(chainSettings, AnchorPublicationSettings.PROOF_PRUNING),
                flag(chainSettings, AnchorPublicationSettings.ANCHOR_FLOOR), OptionalLong.empty());
    }

    private static boolean flag(Map<String, String> settings, String key) {
        return "true".equalsIgnoreCase(settings.getOrDefault(key, "false").trim());
    }

    // ------------------------------------------------------------------ the trust label's field (D8g §9, D18)

    /**
     * The notices this node's own publication targets add to the trust label's data-availability field (D8g §7,
     * D18): node-local, so the domain API adds them to the genesis-derived field, never a committed query. Only in
     * {@code published}, and only for a node with its own targets (a co-signer, or any node that names stores).
     *
     * @param backfillPending an independent store lacks a change set since the latest attested checkpoint (from the
     *                        publication worker): the guarantee is reduced until backfill completes
     */
    static List<String> notices(Mode mode, Optional<AnchorPublicationSettings> publication, boolean backfillPending) {
        if (mode != Mode.PUBLISHED || publication.isEmpty()) return List.of();
        AnchorPublicationSettings node = publication.get();
        if (!node.coSigning() && node.stores().isEmpty()) return List.of();
        List<String> notices = new ArrayList<>();
        if (node.fileOnly()) notices.add(FILE_ONLY);
        if (!node.anyIndependent()) notices.add(NO_INDEPENDENT_STORE);
        if (backfillPending) notices.add(REDUCED);
        return List.copyOf(notices);
    }
}
