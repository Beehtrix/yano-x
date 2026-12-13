package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.EscapeHatchParameters;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Genesis configuration of an {@code asset-payments} chain, read from
 * {@code yano.app-chain.machines.asset-payments.*} (ADR-059 D14). It is consensus configuration:
 * every member must use identical values, and {@link #digest()} is written into state at genesis
 * so a restart with different settings fails at startup instead of diverging (I13).
 *
 * <pre>
 * domain.address-network-id, domain.network-magic, domain.genesis-id     required
 * domain.application-id (asset-payments), domain.profile-id (anchored-claim-vault-v1),
 * domain.profile-version (1)                                              GatewayDomain; chain id is the chain's
 * deposit-observer-id                                                     required; the ~l1/&lt;id&gt; topic credited
 * payout-observer-id                                                      optional; the ~l1/&lt;id&gt; payout topic (D10)
 *                                                                         that confirms claims; not the deposit one
 * exit-delay-ms (86400000)                                                the status leaf's delay, [6 h, 30 d] (D8e)
 * max-intent-ttl-ms (600000)                                              must exceed the forward clock skew
 * min-stability-depth (1, at least 1)                                    the chain's l1.stability-depth must be ≥
 * min-ada-payout (1000000)                                               D7/D11: the smallest lovelace claim (ADA vault,
 *                                                                         or a token vault's credit-only claim)
 * payout-lovelace-cap (2000000)                                          D11: the most min-ADA credit a token claim
 *                                                                         spends as its payout's vaultLovelace
 * settlement.batch-size (16, 1..16)                                      D7: the soft cap that emits a shard's batch
 *                                                                         (the profile's maxSettleBatch is 16), also
 *                                                                         bounded by effects.max-payload-bytes
 * settlement.batch-wait-ms (0)                                           D7: the age that emits a smaller batch; 0
 *                                                                         batches a claim in its reserving block, and
 *                                                                         a non-zero wait needs regular traffic
 * settlement.expiry-blocks (0 = the chain default)                       the batch effect's CHAIN expiry, within
 *                                                                         effects.max-expiry-blocks and the result
 *                                                                         window
 * settlement.min-queued-vault-lovelace (1300000)                         D11: a token claim whose vaultLovelace is
 *                                                                         below this is never batched and stays
 *                                                                         payable by Exit only; the default covers
 *                                                                         the min-UTxO of any single-asset payout
 *                                                                         (base address, 32-byte asset name, u64
 *                                                                         quantity) at 4310 lovelace per byte, the
 *                                                                         payout an executor with the default
 *                                                                         max-supplement-per-payout of 0 can pay
 * retire-after-wind-down-ms (max(1 h, depth x 60 s))                     D14: how long a vault stays in WIND_DOWN, in
 *                                                                         block time, before RETIRED is accepted; it
 *                                                                         covers the L1 stability window (depth x 3
 *                                                                         mean L1 block intervals of 20 s) and app
 *                                                                         finality, so a deposit already on L1 when
 *                                                                         the wind-down began is resolved first; at
 *                                                                         least depth x 20 s, at most 30 d
 * vaults.N.asset, vaults.N.script-hash, vaults.N.address                  the fixed vault set (I29), N = 0, 1, ...
 *                                                                         contiguous; distinct addresses, no other keys
 * vaults.N.status (ACTIVE), vaults.N.ticker (""), vaults.N.decimals (0), vaults.N.active-from-slot (0)
 * exit-mode-observer-id                                                  required: the asset-exit-mode-v1 observer
 *                                                                         whose finalized observations place the
 *                                                                         exit-mode thread (a readiness gate) and
 *                                                                         freeze the ledger (ADR-065 D16); it needs
 *                                                                         forced.* (FW2), which needs a payout observer
 * anchor-observer-id, shard-bootstrap-observer-id                        required: the asset-anchor-v1 and
 *                                                                         asset-shard-bootstrap-v1 observers whose
 *                                                                         facts open the readiness gates
 * open-vault.*                                                           ADR-065: at most one open vault (below)
 * forced.*                                                               ADR-059 D8g: the forced-withdrawal inbox
 *                                                                         (below)
 * vaults.N.controls.*                                                    ADR-066 D2: a CIP-113 vault's issuer
 *                                                                         controls (below)
 * controls.issuer-max-ttl-ms (86400000)                                  ADR-066 D3: the furthest an issuer
 *                                                                         command's notAfterMs may lie past the block
 *                                                                         time, at most 7 d; only with controls
 * component-id                                                           ADR-066 D8: absent when asset-payments is
 *                                                                         the chain's state machine; the component's
 *                                                                         id when it is a component of a composite
 *                                                                         chain, set by the composite. The scripts'
 *                                                                         key prefixes are then the component's
 *                                                                         physical ones ({@link ProofKeyLayout}), and
 *                                                                         an id that makes any longer than 64 bytes
 *                                                                         is refused
 * </pre>
 *
 * <p><b>Issuer controls</b> (ADR-066 D1, D2). Absent, the vault's registry entry keeps its bytes. Present:
 * <pre>
 * vaults.N.controls.powers                                               required; comma-separated FREEZE,
 *                                                                         FORCED_TRANSFER, PAUSE, KYC
 * vaults.N.controls.admin.threshold, vaults.N.controls.admin.keys         required; M-of-N, keys comma-separated
 *                                                                         28-byte lowercase hex, M &lt;= N &lt;= 8
 * vaults.N.controls.roles.&lt;role&gt;.threshold, .keys                         optional initial holders of freezer,
 *                                                                         forced-transfer, pauser, kyc-manager;
 *                                                                         absent means only the admin
 * vaults.N.controls.kyc.require-sender, .require-receiver (false)        with KYC: the initial policy's flags
 * vaults.N.controls.kyc.verifiers ("")                                   with KYC: up to 8 trusted verifier keys,
 *                                                                         comma-separated 28-byte lowercase hex
 * </pre>
 * Genesis refuses controls on a native vault, on a CIP-113 substandard without a working Yano X adapter
 * ({@link AssetPaymentsContract#CONTROLLABLE_SUBSTANDARDS}), on a chain without the escape hatch ({@code forced.*}
 * and the exit-mode observer, ADR-059 D8g), {@code FORCED_TRANSFER} without {@code FREEZE}, a role holder for a power
 * that is not declared, {@code kyc.*} without {@code KYC}, and, with {@code FORCED_TRANSFER}, an admin or
 * {@code forced-transfer} holder whose threshold
 * is below 2 ({@code THRESHOLD_TOO_LOW}, F25).
 *
 * <p><b>The forced-withdrawal inbox</b> (ADR-059 D8g R1-R5). Absent, nothing below exists and the settings digest is
 * unchanged (I55). Present:
 * <pre>
 * forced.observer-id                                                     required; the asset-forced-withdrawal-v1
 *                                                                         observer whose finalized requests the ledger
 *                                                                         records in ap/forced/ (R3) and whose burns
 *                                                                         prune them (R4); same domain and depth
 * forced.deadline-ms (259200000)                                         the exit-mode thread's forcedDeadlineMs
 * forced.heartbeat-timeout-ms (259200000)                                the exit-mode thread's heartbeatTimeoutMs
 * </pre>
 * Both are within [24 h, 30 d] (D8g §8), and {@code forced.deadline-ms} is at least 10 x (stability-depth time +
 * anchor interval) (R5): the depth is the larger of {@code min-stability-depth} and the chain's
 * {@code l1.stability-depth} (from the consensus profile), at 20 s per L1 block, checked on every node; the anchor
 * interval term, this node's {@code anchor.max-interval-minutes}, is checked only on a node that anchors. A forced
 * inbox needs {@code payout-observer-id} (a reserved forced claim is confirmed like any claim) and
 * {@code exit-mode-observer-id} (the freeze decides {@code DOMAIN_FROZEN}), both observers defined.
 *
 * <p><b>The open vault</b> (ADR-065 D1, D6, D15). Absent, nothing below exists and the settings digest is unchanged
 * (I55). Present:
 * <pre>
 * open-vault.script-hash, open-vault.address                             required; the address is the script's
 *                                                                         enterprise address on the domain network
 * open-vault.shard-policy, open-vault.shard-address                      required; its own shard set (D1)
 * open-vault.backend (aiken)                                             aiken or julc (D15)
 * open-vault.max-lanes (64, 1..256)                                      D6 bound of ap/lanes
 * open-vault.continuation-floor                                          required; the D6 funded gate, at least the
 *                                                                         min-UTxO of a last-holder continuation at
 *                                                                         the byte-cost bound
 * open-vault.coins-per-utxo-byte-bound (6465)                            1.5 x today's 4310 lovelace per byte
 * open-vault.lanes.N.asset, .ticker, .decimals (0), .status (ACTIVE)     genesis lanes, N = 0, 1, ... contiguous
 * </pre>
 * A genesis with an open vault requires configured {@code asset-vault-deposit-v1} and {@code asset-vault-payout-v1}
 * observers (D5), beside the anchor, shard-bootstrap and exit-mode observers every chain configures.
 *
 * <p><b>Gateway readiness gates.</b> The ledger credits a deposit, to a dedicated vault or a lane, and a claim of a
 * held deposit, only once the gateway's L1 setup is verified by finalized observations: the anchor bootstrap carrying
 * the genesis membership and threshold, then a first advance under it (059-D8b); the shards of the deposit's vault
 * (the open vault's for a lane); and the exit-mode thread placed with {@code NORMAL} at its validator.
 *
 * When the chain also configures {@code observers.<deposit-observer-id>.*}, its type must be
 * {@code asset-vault-deposit-v1} and its domain, vault and {@code min-stability-depth} settings must
 * equal these, so the observer and the ledger can never disagree about the domain, the vault set or
 * the stability depth they assume. {@code observers.<payout-observer-id>.*}, when configured, must be
 * {@code asset-vault-payout-v1} with the same domain, vaults and depth.
 */
record AssetPaymentsSettings(String chainId, int addressNetworkId, long networkMagic, Hash32 genesisId,
                             String applicationId, String profileId, long profileVersion, Hash32 domainId,
                             String depositObserverId, Optional<String> payoutObserverId, long maxIntentTtlMs,
                             int minStabilityDepth, long exitDelayMs, List<PaymentsRecords.RegistryEntryV1> vaults,
                             long minAdaPayout, long payoutLovelaceCap, Settlement settlement,
                             long retireAfterWindDownMs, DatumBounds depositDatumBounds,
                             Optional<String> wiringObserverId, Optional<String> exitModeObserverId,
                             Optional<OpenVault> openVault, Optional<Forced> forced, long issuerMaxTtlMs,
                             Optional<String> componentId, DataAvailability dataAvailability,
                             String anchorObserverId, String shardBootstrapObserverId) {
    /** ADR-066 D3 (r14): the issuer commands' expiry window, default 24 h, at most 7 d. */
    static final long DEFAULT_ISSUER_MAX_TTL_MS = 24L * 3_600_000;
    static final long MAX_ISSUER_MAX_TTL_MS = 7L * 24 * 3_600_000;

    /** ADR-059 D8g: the forced-withdrawal inbox the ledger records requests of, and its exit-mode timings. */
    record Forced(String observerId, long deadlineMs, long heartbeatTimeoutMs) {
        String topic() {
            return "~l1/" + observerId;
        }
    }

    /**
     * ADR-065: the genesis open vault. {@code lanes} are the genesis lanes' registry entries; lanes listed later live
     * only in ledger state.
     */
    record OpenVault(Hash32 openVaultId, byte[] scriptHash, String address, byte[] shardPolicy, String shardAddress,
                     String backend, int maxLanes, long continuationFloor, long coinsPerUtxoByteBound,
                     String shardBootstrapObserverId, String anchorObserverId,
                     List<PaymentsRecords.RegistryEntryV1> lanes) {
        OpenVault {
            lanes = List.copyOf(lanes);
            scriptHash = scriptHash.clone();
            shardPolicy = shardPolicy.clone();
        }

        @Override
        public byte[] scriptHash() {
            return scriptHash.clone();
        }

        @Override
        public byte[] shardPolicy() {
            return shardPolicy.clone();
        }

        String shardBootstrapTopic() {
            return "~l1/" + shardBootstrapObserverId;
        }

        String anchorTopic() {
            return "~l1/" + anchorObserverId;
        }
    }

    /**
     * The deposit observer's inline-datum bounds ({@code observers.<deposit-observer-id>.datum.max-bytes} and
     * {@code datum.max-depth}, defaults 16384 and 16). The observer drops a deposit whose datum exceeds them, so the
     * payments API never hands out a datum outside them. Node-local: not part of the domain or settings digest.
     */
    record DatumBounds(int maxBytes, int maxDepth) {
        static final DatumBounds DEFAULTS = new DatumBounds(16_384, 16);

        DatumBounds {
            if (maxBytes < 1 || maxBytes > 65_536 || maxDepth < 1 || maxDepth > 64) {
                throw new IllegalArgumentException("datum bounds must be 1..65536 bytes and depth 1..64");
            }
        }

        boolean admits(byte[] datum, int depth) {
            return datum.length <= maxBytes && depth <= maxDepth;
        }
    }

    /** D7 step 4: how reserved claims are batched into {@code asset.settlement.batch} effects. */
    record Settlement(int batchSize, long batchWaitMs, long expiryBlocks, long minQueuedVaultLovelace) {
        Settlement {
            if (batchSize < 1 || batchSize > MAX_SETTLE_BATCH || batchWaitMs < 0 || expiryBlocks < 0
                    || minQueuedVaultLovelace < 0) {
                throw new IllegalArgumentException("settlement batching is out of range");
            }
        }
    }

    /** The profile's {@code maxSettleBatch} (BUDGETS.md): a ledger batch never exceeds what one Settle can pay. */
    static final int MAX_SETTLE_BATCH = 16;
    static final String PREFIX = "machines." + AssetPaymentsContract.STATE_MACHINE_ID + ".";
    static final String OBSERVER_TYPE = "asset-vault-deposit-v1";
    static final String PAYOUT_OBSERVER_TYPE = "asset-vault-payout-v1";
    /** D8e: the exit delay's on-chain bounds, [6 h, 30 d]; the default is 24 h. */
    static final long MIN_EXIT_DELAY_MS = 6L * 3_600_000;
    static final long MAX_EXIT_DELAY_MS = 30L * 24 * 3_600_000;
    static final long DEFAULT_EXIT_DELAY_MS = 24L * 3_600_000;
    static final String WIRING_OBSERVER_TYPE = "asset-cip113-wiring-v1";
    static final String SHARD_BOOTSTRAP_OBSERVER_TYPE = "asset-shard-bootstrap-v1";
    static final String ANCHOR_OBSERVER_TYPE = "asset-anchor-v1";
    static final String EXIT_MODE_OBSERVER_TYPE = "asset-exit-mode-v1";
    static final String FORCED_OBSERVER_TYPE = "asset-forced-withdrawal-v1";
    private static final Set<String> FORCED_SETTINGS = Set.of("observer-id", "deadline-ms", "heartbeat-timeout-ms");
    /** ADR-065 D6: the genesis byte-cost bound, 1.5 x today's 4310 lovelace per byte. */
    static final long DEFAULT_COINS_PER_UTXO_BYTE_BOUND = 6_465;
    private static final Set<String> OPEN_VAULT_SETTINGS = Set.of("script-hash", "address", "shard-policy",
            "shard-address", "backend", "max-lanes", "continuation-floor", "coins-per-utxo-byte-bound");
    private static final Set<String> LANE_SETTINGS = Set.of("asset", "ticker", "decimals", "status");
    /** The mean Cardano L1 block interval; the retirement window is measured in multiples of it per depth. */
    static final long L1_BLOCK_INTERVAL_MS = 20_000;

    /** D14: the default retirement window, three mean L1 block intervals per depth and never under an hour. */
    static long defaultRetireAfterWindDownMs(int minStabilityDepth) {
        return Math.max(3_600_000L, minStabilityDepth * 3 * L1_BLOCK_INTERVAL_MS);
    }

    private static final Set<String> VAULT_SETTINGS = Set.of("asset", "script-hash", "address", "status", "ticker",
            "decimals", "active-from-slot", "custody", "cip113.bootstrap-tx", "cip113.params-policy", "cip113.plb-hash",
            "cip113.registry-node-policy", "cip113.max-inline-datum-bytes", "cip113.backend",
            "cip113.exit-delegate-hash", "cip113.substandard", "cip113.substandard-version", "cip113.params-outpoint",
            "cip113.dispatcher", "cip113.issuance-logic", "cip113.transfer", "cip113.third-party",
            "cip113.transfer-delegate", "cip113.third-party-delegate", "cip113.unfracking-delegate",
            "cip113.baseline-transfer-logic", "cip113.baseline-global-state", "cip113.issuance-logic-kind",
            "controls.powers", "controls.admin.threshold", "controls.admin.keys", "controls.roles.freezer.threshold",
            "controls.roles.freezer.keys", "controls.roles.forced-transfer.threshold",
            "controls.roles.forced-transfer.keys", "controls.roles.pauser.threshold", "controls.roles.pauser.keys",
            "controls.roles.kyc-manager.threshold", "controls.roles.kyc-manager.keys", "controls.kyc.require-sender",
            "controls.kyc.require-receiver", "controls.kyc.verifiers");

    AssetPaymentsSettings {
        vaults = List.copyOf(vaults);
    }

    /**
     * The framework values R5 is checked on (ADR-059 D8g): the chain's {@code l1.stability-depth} (consensus) and this
     * node's anchoring cadence {@code anchor.max-interval-minutes}. Neither reaches a state machine's plugin settings,
     * so the provider passes them from the consensus profile and the context.
     *
     * <p>The depth term is consensus and is checked on every node. The cadence is the anchoring node's own setting,
     * so only a node that anchors ({@code anchorIntervalMs} present) checks it: a follower cannot know the leader's
     * cadence and must not refuse a valid chain on a guess.
     */
    record FrameworkTiming(int stabilityDepth, java.util.OptionalLong anchorIntervalMs) {
        /** For parsing outside a runtime: no depth beyond {@code min-stability-depth}, no anchoring cadence. */
        static final FrameworkTiming DEFAULTS = new FrameworkTiming(0, java.util.OptionalLong.empty());

        FrameworkTiming {
            java.util.Objects.requireNonNull(anchorIntervalMs, "anchor interval");
            if (stabilityDepth < 0 || anchorIntervalMs.orElse(0) < 0) {
                throw new IllegalArgumentException("framework timing");
            }
        }
    }

    // ------------------------------------------------------------------ component configuration (ADR-066 D8)

    /** The component-configuration keys holding one bounded canonical list each. */
    static final String VAULTS = "vaults";
    static final String LANES = "open-vault.lanes";
    private static final List<String> REQUIRED_INTEGERS = List.of("domain.address-network-id",
            "domain.network-magic");
    private static final List<String> REQUIRED_TEXT = List.of("domain.genesis-id", "deposit-observer-id");
    /** Optional settings; the empty text means "not configured", so the parser applies its own default. */
    private static final List<String> OPTIONAL_TEXT = List.of("domain.application-id", "domain.profile-id",
            "domain.profile-version", "payout-observer-id", "exit-delay-ms", "max-intent-ttl-ms",
            "min-stability-depth", "retire-after-wind-down-ms", "min-ada-payout", "payout-lovelace-cap",
            "settlement.batch-size", "settlement.batch-wait-ms", "settlement.expiry-blocks",
            "settlement.min-queued-vault-lovelace", "cip113.wiring-observer-id", "exit-mode-observer-id",
            "forced.observer-id", "forced.deadline-ms", "forced.heartbeat-timeout-ms", "controls.issuer-max-ttl-ms",
            "open-vault.script-hash", "open-vault.address", "open-vault.shard-policy", "open-vault.shard-address",
            "open-vault.backend", "open-vault.max-lanes", "open-vault.continuation-floor",
            "open-vault.coins-per-utxo-byte-bound", "shard-bootstrap-observer-id", "anchor-observer-id",
            DataAvailability.MODE, DataAvailability.CHECKPOINT_INTERVAL);

    /**
     * ADR-066 D8, framework item 2: the configuration a payments component commits in its composite profile. Every
     * {@code machines.asset-payments.*} setting is declared; the dedicated vaults ({@code vaults}) and the open
     * vault's genesis lanes ({@code open-vault.lanes}) are each one bounded canonical encoding
     * ({@link #encodeList}), because sixteen vaults with four keys each already fill the 64-entry configuration.
     */
    static org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor componentConfiguration() {
        var integer = org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.Type.INTEGER;
        var text = org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.Type.TEXT;
        var bytes = org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.Type.BYTES;
        List<org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor.Setting> settings =
                new ArrayList<>();
        REQUIRED_INTEGERS.forEach(name -> settings.add(setting(name, integer, null)));
        REQUIRED_TEXT.forEach(name -> settings.add(setting(name, text, null)));
        settings.add(setting(VAULTS, bytes, null));
        OPTIONAL_TEXT.forEach(name -> settings.add(setting(name, text, "")));
        settings.add(setting(LANES, bytes, new byte[0]));
        return new org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor(settings);
    }

    private static org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor.Setting setting(
            String name, org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.Type type,
            Object fallback) {
        return new org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor.Setting(name, type,
                fallback);
    }

    /**
     * The committed component configuration for these {@code machines.asset-payments.*} settings (prefix included):
     * every declared key, the vaults and lanes as their canonical encodings, the empty text for an absent optional.
     * Rejects a setting the component configuration does not declare.
     */
    static Map<String, Object> componentConfigurationOf(Map<String, String> standalone) {
        Map<String, String> own = new LinkedHashMap<>();
        standalone.forEach((key, value) -> {
            if (key.startsWith(PREFIX)) own.put(key.substring(PREFIX.length()), value);
        });
        Map<String, Object> configuration = new LinkedHashMap<>();
        for (String name : REQUIRED_INTEGERS) configuration.put(name, Long.parseLong(required(own, name)));
        for (String name : REQUIRED_TEXT) configuration.put(name, required(own, name));
        configuration.put(VAULTS, encodeList(indexed(own, "vaults.", VAULT_SETTINGS, AssetPaymentsContract.MAX_VAULTS),
                AssetPaymentsContract.MAX_VAULTS));
        for (String name : OPTIONAL_TEXT) configuration.put(name, own.getOrDefault(name, ""));
        configuration.put(LANES, encodeList(indexed(own, "open-vault.lanes.", LANE_SETTINGS, MAX_LANE_ENTRIES),
                MAX_LANE_ENTRIES));
        for (String key : own.keySet()) {
            boolean listed = key.startsWith("vaults.") || key.startsWith("open-vault.lanes.");
            if (!listed && !configuration.containsKey(key)) {
                throw new IllegalArgumentException("not a component setting: " + PREFIX + key);
            }
        }
        return configuration;
    }

    /** The genesis lanes one encoding holds at most: the open vault's lane bound. */
    static final int MAX_LANE_ENTRIES = AssetPaymentsContract.MAX_LANES;

    /**
     * ADR-066 D8, framework item 2: expands a composite child's committed configuration for {@link #parse}. A
     * configuration with the {@code vaults} encoding is a component's: its lists become {@code vaults.N.*} and
     * {@code open-vault.lanes.N.*}, and an empty optional is dropped. Standalone settings, which never carry the
     * encoding, are returned unchanged. Every other (forwarded chain-level) setting is kept.
     */
    static Map<String, String> expandComponentConfiguration(Map<String, String> all) {
        String encoded = all.get(PREFIX + VAULTS);
        if (encoded == null) return all;
        Map<String, String> expanded = new LinkedHashMap<>();
        all.forEach((key, value) -> {
            if (!key.startsWith(PREFIX)) {
                expanded.put(key, value);
                return;
            }
            String own = key.substring(PREFIX.length());
            if (own.startsWith("vaults.") || own.startsWith("open-vault.lanes.")) {
                throw new IllegalArgumentException(PREFIX + own + " cannot accompany the component's " + VAULTS);
            }
            if (own.equals(VAULTS) || own.equals(LANES) || value.isEmpty()) return;
            expanded.put(key, value);
        });
        expand(expanded, PREFIX + "vaults.", decodeList(hexBytes(encoded), AssetPaymentsContract.MAX_VAULTS,
                VAULT_SETTINGS));
        String lanes = all.getOrDefault(PREFIX + LANES, "");
        if (!lanes.isEmpty()) {
            expand(expanded, PREFIX + "open-vault.lanes.", decodeList(hexBytes(lanes), MAX_LANE_ENTRIES,
                    LANE_SETTINGS));
        }
        return expanded;
    }

    private static void expand(Map<String, String> target, String prefix, List<Map<String, String>> entries) {
        for (int index = 0; index < entries.size(); index++) {
            int position = index;
            entries.get(index).forEach((key, value) -> target.put(prefix + position + "." + key, value));
        }
    }

    private static byte[] hexBytes(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("a component list must be hex bytes", invalid);
        }
    }

    private static List<Map<String, String>> indexed(Map<String, String> own, String prefix, Set<String> keys,
                                                     int maximum) {
        List<Map<String, String>> entries = new ArrayList<>();
        for (int index = 0; index <= maximum; index++) {
            String entry = prefix + index + ".";
            Map<String, String> values = new java.util.TreeMap<>();
            own.forEach((key, value) -> {
                if (key.startsWith(entry)) values.put(key.substring(entry.length()), value);
            });
            if (values.isEmpty()) break;
            entries.add(values);
        }
        return entries;
    }

    /**
     * One bounded canonical list of text maps: a CBOR array of at most {@code maximum} byte strings, each the canonical
     * {@code TransitionScalars} encoding of one entry's text settings. An empty list is the empty byte string.
     */
    static byte[] encodeList(List<Map<String, String>> entries, int maximum) {
        if (entries.size() > maximum) throw new IllegalArgumentException("component list exceeds " + maximum);
        if (entries.isEmpty()) return new byte[0];
        co.nstant.in.cbor.model.Array array = new co.nstant.in.cbor.model.Array();
        for (Map<String, String> entry : entries) {
            array.add(new co.nstant.in.cbor.model.ByteString(
                    org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.encode(entry)));
        }
        return com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.serialize(array);
    }

    /** Decodes {@link #encodeList} strictly: canonical bytes, bounded, text values of declared keys only. */
    static List<Map<String, String>> decodeList(byte[] encoded, int maximum, Set<String> keys) {
        if (encoded.length == 0) return List.of();
        List<Map<String, String>> entries = new ArrayList<>();
        try {
            List<co.nstant.in.cbor.model.DataItem> items;
            try {
                items = new co.nstant.in.cbor.CborDecoder(new java.io.ByteArrayInputStream(encoded)).decode();
            } catch (co.nstant.in.cbor.CborException undecodable) {
                throw new IllegalArgumentException("component list CBOR", undecodable);
            }
            if (items.size() != 1) throw new IllegalArgumentException("component list root");
            co.nstant.in.cbor.model.DataItem item = items.getFirst();
            if (!(item instanceof co.nstant.in.cbor.model.Array array) || array.getDataItems().size() > maximum) {
                throw new IllegalArgumentException("component list shape");
            }
            for (co.nstant.in.cbor.model.DataItem element : array.getDataItems()) {
                if (!(element instanceof co.nstant.in.cbor.model.ByteString bytes)) {
                    throw new IllegalArgumentException("component list entry");
                }
                Map<String, String> entry = new java.util.TreeMap<>();
                org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.decode(bytes.getBytes())
                        .forEach((key, value) -> {
                            if (!(value instanceof String text) || !keys.contains(key)) {
                                throw new IllegalArgumentException("component list setting " + key);
                            }
                            entry.put(key, text);
                        });
                entries.add(entry);
            }
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("malformed component list: " + malformed.getMessage(), malformed);
        }
        if (!Arrays.equals(encodeList(entries, maximum), encoded)) {
            throw new IllegalArgumentException("component list is not canonical");
        }
        return entries;
    }

    static AssetPaymentsSettings parse(String chainId, Map<String, String> all) {
        return parse(chainId, all, FrameworkTiming.DEFAULTS);
    }

    static AssetPaymentsSettings parse(String chainId, Map<String, String> all, FrameworkTiming timing) {
        Map<String, String> settings = new LinkedHashMap<>();
        all.forEach((key, value) -> {
            if (key.startsWith(PREFIX)) settings.put(key.substring(PREFIX.length()), value);
        });
        int networkId = (int) bounded(required(settings, "domain.address-network-id"), 0, 15,
                "domain.address-network-id");
        long magic = bounded(required(settings, "domain.network-magic"), 0, 0xFFFF_FFFFL, "domain.network-magic");
        Hash32 genesis = Hash32.of(hex(required(settings, "domain.genesis-id"), 32, "domain.genesis-id"));
        String applicationId = optional(settings, "domain.application-id", "asset-payments");
        String profileId = optional(settings, "domain.profile-id", "anchored-claim-vault-v1");
        long profileVersion = bounded(optional(settings, "domain.profile-version", "1"), 0, Long.MAX_VALUE,
                "domain.profile-version");
        Hash32 domainId = GatewayIds.domainId(networkId, magic, chainId, genesis, applicationId, profileId,
                profileVersion);
        String observerId = required(settings, "deposit-observer-id");
        String payoutId = optional(settings, "payout-observer-id", "");
        if (payoutId.equals(observerId)) {
            throw new IllegalArgumentException(PREFIX + "payout-observer-id must differ from deposit-observer-id");
        }
        long exitDelay = bounded(optional(settings, "exit-delay-ms", String.valueOf(DEFAULT_EXIT_DELAY_MS)),
                MIN_EXIT_DELAY_MS, MAX_EXIT_DELAY_MS, "exit-delay-ms");
        long ttl = bounded(optional(settings, "max-intent-ttl-ms", "600000"), 1, 7L * 24 * 3_600_000,
                "max-intent-ttl-ms");
        // Depth 0 would credit deposits from blocks that can still roll back (ADR-059 D5).
        int minDepth = (int) bounded(optional(settings, "min-stability-depth", "1"), 1, 100_000,
                "min-stability-depth");
        long retireAfter = bounded(optional(settings, "retire-after-wind-down-ms",
                        String.valueOf(defaultRetireAfterWindDownMs(minDepth))),
                minDepth * L1_BLOCK_INTERVAL_MS, MAX_EXIT_DELAY_MS, "retire-after-wind-down-ms");
        long minAdaPayout = bounded(optional(settings, "min-ada-payout", "1000000"), 1, 1_000_000_000_000L,
                "min-ada-payout");
        long payoutLovelaceCap = bounded(optional(settings, "payout-lovelace-cap", "2000000"), 0,
                1_000_000_000_000L, "payout-lovelace-cap");
        Settlement settlement = new Settlement(
                (int) bounded(optional(settings, "settlement.batch-size", "16"), 1, MAX_SETTLE_BATCH,
                        "settlement.batch-size"),
                bounded(optional(settings, "settlement.batch-wait-ms", "0"), 0, 7L * 24 * 3_600_000,
                        "settlement.batch-wait-ms"),
                bounded(optional(settings, "settlement.expiry-blocks", "0"), 0, 1_000_000, "settlement.expiry-blocks"),
                bounded(optional(settings, "settlement.min-queued-vault-lovelace", "1300000"), 0, 1_000_000_000_000L,
                        "settlement.min-queued-vault-lovelace"));

        List<PaymentsRecords.RegistryEntryV1> vaults = new ArrayList<>();
        Set<AssetId> assets = new HashSet<>();
        Set<String> addresses = new HashSet<>();
        Set<String> scriptHashes = new HashSet<>();
        for (int index = 0; settings.containsKey("vaults." + index + ".asset"); index++) {
            if (index >= AssetPaymentsContract.MAX_VAULTS) throw new IllegalArgumentException("at most 16 vaults");
            String prefix = "vaults." + index + ".";
            AssetId asset = asset(required(settings, prefix + "asset"), prefix + "asset");
            if (!assets.add(asset)) throw new IllegalArgumentException("v1 allows one vault per asset (I29)");
            String address = required(settings, prefix + "address");
            if (address.length() > 128 || !address.startsWith("addr")) {
                throw new IllegalArgumentException(prefix + "address must be a bech32 Shelley address");
            }
            if (!addresses.add(address)) throw new IllegalArgumentException("vault addresses must be distinct");
            byte[] scriptHash = hex(required(settings, prefix + "script-hash"), 28, prefix + "script-hash");
            if (!scriptHashes.add(HexFormat.of().formatHex(scriptHash))) {
                throw new IllegalArgumentException("vault script hashes must be distinct");
            }
            PaymentsRecords.AssetStatus status;
            try {
                status = PaymentsRecords.AssetStatus.valueOf(optional(settings, prefix + "status", "ACTIVE"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(prefix + "status is not a registry status", invalid);
            }
            Optional<PaymentsRecords.Cip113Custody> custody = custody(settings, prefix, asset);
            Optional<AssetControlsV1> controls = controls(settings, prefix, custody);
            vaults.add(new PaymentsRecords.RegistryEntryV1(GatewayIds.vaultId(domainId, asset, 0), asset,
                    scriptHash, address, status,
                    bounded(optional(settings, prefix + "active-from-slot", "0"), 0, Long.MAX_VALUE,
                            prefix + "active-from-slot"),
                    0, optional(settings, prefix + "ticker", ""),
                    (int) bounded(optional(settings, prefix + "decimals", "0"), 0, 19, prefix + "decimals"),
                    custody, controls));
        }
        if (vaults.isEmpty()) throw new IllegalArgumentException(PREFIX + "vaults.0.* is required");
        // A gapped index (vaults.0, vaults.2) or a misspelt suffix would otherwise be silently ignored.
        for (String key : settings.keySet()) {
            if (!key.startsWith("vaults.")) continue;
            String rest = key.substring("vaults.".length());
            int dot = rest.indexOf('.');
            int index;
            try {
                index = dot < 0 ? -1 : Integer.parseInt(rest.substring(0, dot));
            } catch (NumberFormatException invalid) {
                index = -1;
            }
            if (index < 0 || index >= vaults.size() || !VAULT_SETTINGS.contains(rest.substring(dot + 1))) {
                throw new IllegalArgumentException("unknown vault setting " + PREFIX + key);
            }
        }
        boolean programmable = vaults.stream().anyMatch(vault -> vault.custody().isPresent());
        requireOneDeployment(vaults);
        Optional<String> wiringId = programmable
                ? Optional.of(required(settings, "cip113.wiring-observer-id")) : Optional.empty();
        // I48: every wiring observation of a block is recorded before its deposits are admitted, which the
        // canonical order of observations by observer id gives only when the wiring observer sorts first.
        if (wiringId.isPresent() && wiringId.get().compareTo(observerId) >= 0) {
            throw new IllegalArgumentException(PREFIX + "cip113.wiring-observer-id must sort before "
                    + "deposit-observer-id (ADR-061 I48)");
        }
        String exitModeId = optional(settings, "exit-mode-observer-id", "");
        // Gateway readiness gates: no vault credits a deposit before the gateway's L1 setup is verified, the anchor
        // (anchor-observer-id), each vault's shards (shard-bootstrap-observer-id) and the exit-mode thread
        // (exit-mode-observer-id), so every chain reads all three.
        String anchorId = required(settings, "anchor-observer-id");
        String bootstrapId = required(settings, "shard-bootstrap-observer-id");
        if (exitModeId.isEmpty()) {
            throw new IllegalArgumentException(PREFIX + "exit-mode-observer-id is required: deposits are credited only"
                    + " once the exit-mode thread is placed (gateway readiness gates)");
        }
        Optional<OpenVault> openVault = openVault(settings, all, networkId, domainId, vaults);
        if (openVault.isPresent() && payoutId.isEmpty()) {
            throw new IllegalArgumentException(PREFIX + "an open vault needs payout-observer-id (ADR-065 D5)");
        }
        Optional<Forced> forced = forced(settings, minDepth, timing);
        // ADR-066 D1: a refusal by a control must always be escapable, so controls need the configured escape hatch.
        if (vaults.stream().anyMatch(vault -> vault.controls().isPresent())
                && (forced.isEmpty() || exitModeId.isEmpty())) {
            throw new IllegalArgumentException(PREFIX + "issuer controls need the escape hatch: forced.* and"
                    + " exit-mode-observer-id (ADR-066 D1, ADR-059 D8g)");
        }
        // ADR-066 D8 (Fable M1): in a composite, admission rules and block limits can refuse a voluntary withdrawal,
        // so a payments component always has the escape hatch.
        if (settings.containsKey("component-id") && (forced.isEmpty() || exitModeId.isEmpty())) {
            throw new IllegalArgumentException(PREFIX + "a composite payments component needs the escape hatch:"
                    + " forced.* and exit-mode-observer-id (ADR-066 D8, ADR-059 D8g)");
        }
        // FW2: the exit-mode thread script takes an inbox policy and the forced deadline, so a chain that runs the
        // thread (an exit-mode observer, which an open vault requires) runs the inbox and records its requests too.
        if ((!exitModeId.isEmpty() || openVault.isPresent()) && forced.isEmpty()) {
            throw new IllegalArgumentException(PREFIX + "forced.* is required with an exit-mode observer or an open"
                    + " vault: the exit-mode thread enforces the forced inbox's deadline (ADR-059 D8g)");
        }
        if (forced.isPresent()) {
            if (payoutId.isEmpty()) {
                throw new IllegalArgumentException(PREFIX + "a forced inbox needs payout-observer-id (ADR-059 D8g R3)");
            }
            if (exitModeId.isEmpty()) {
                throw new IllegalArgumentException(PREFIX + "a forced inbox needs exit-mode-observer-id (ADR-059 D8g)");
            }
        }
        boolean controlled = vaults.stream().anyMatch(vault -> vault.controls().isPresent());
        if (!controlled && settings.containsKey("controls.issuer-max-ttl-ms")) {
            throw new IllegalArgumentException(PREFIX + "controls.issuer-max-ttl-ms needs a vault with issuer"
                    + " controls");
        }
        long issuerTtl = bounded(optional(settings, "controls.issuer-max-ttl-ms",
                String.valueOf(DEFAULT_ISSUER_MAX_TTL_MS)), 1, MAX_ISSUER_MAX_TTL_MS, "controls.issuer-max-ttl-ms");
        List<String> ids = new ArrayList<>(List.of(observerId));
        if (!payoutId.isEmpty()) ids.add(payoutId);
        wiringId.ifPresent(ids::add);
        if (!exitModeId.isEmpty()) ids.add(exitModeId);
        forced.ifPresent(inbox -> ids.add(inbox.observerId()));
        ids.add(bootstrapId);
        ids.add(anchorId);
        if (new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException(PREFIX + "the observer ids this ledger reads must be distinct");
        }
        Optional<String> componentId = componentId(settings);
        AssetPaymentsSettings parsed = new AssetPaymentsSettings(chainId, networkId, magic, genesis, applicationId,
                profileId, profileVersion, domainId, observerId,
                payoutId.isEmpty() ? Optional.empty() : Optional.of(payoutId), ttl, minDepth, exitDelay, vaults,
                minAdaPayout, payoutLovelaceCap, settlement, retireAfter, datumBounds(all, observerId), wiringId,
                exitModeId.isEmpty() ? Optional.empty() : Optional.of(exitModeId), openVault, forced, issuerTtl,
                componentId, DataAvailability.parse(settings), anchorId, bootstrapId);
        checkExecutorLayout(all, componentId);
        checkExecutorVaults(all, chainId, domainId, vaults);
        checkExecutorAnchorApplication(all, componentId);
        parsed.checkObserver(all, observerId, OBSERVER_TYPE);
        wiringId.ifPresent(id -> parsed.checkObserver(all, id, WIRING_OBSERVER_TYPE));
        parsed.payoutObserverId.ifPresent(id -> parsed.checkObserver(all, id, PAYOUT_OBSERVER_TYPE));
        parsed.exitModeObserverId.ifPresent(id -> checkObserverType(all, id, EXIT_MODE_OBSERVER_TYPE, false));
        forced.ifPresent(inbox -> {
            // The requests the ledger records are this domain's, at the depth it enforces.
            checkObserverType(all, inbox.observerId(), FORCED_OBSERVER_TYPE, true);
            parsed.checkObserver(all, inbox.observerId(), FORCED_OBSERVER_TYPE);
            // R7: a reserved forced claim is confirmed by the payout observer and the freeze decides DOMAIN_FROZEN, so
            // both must be defined, the exit-mode one watching the thread the vault scripts take (its pins).
            checkObserverType(all, payoutId, PAYOUT_OBSERVER_TYPE, true);
            checkObserverType(all, exitModeId, EXIT_MODE_OBSERVER_TYPE, true);
            checkExitModeObserver(all, exitModeId);
            checkForcedExecutor(all, inbox);
        });
        // Gateway readiness gates: the credit gate reads the anchor, shard-bootstrap and exit-mode observers' facts on
        // every chain, so all three are defined, the anchor one watching the chain's pinned anchor, the bootstrap one
        // this domain's vaults (ADR-065 O8) and the exit-mode one the thread the vault scripts take.
        checkObserverType(all, anchorId, ANCHOR_OBSERVER_TYPE, true);
        checkPinnedAnchor(all, anchorId);
        checkObserverType(all, bootstrapId, SHARD_BOOTSTRAP_OBSERVER_TYPE, true);
        parsed.checkObserver(all, bootstrapId, SHARD_BOOTSTRAP_OBSERVER_TYPE);
        checkShardBootstrapObserver(all, bootstrapId);
        checkObserverType(all, exitModeId, EXIT_MODE_OBSERVER_TYPE, true);
        checkExitModeObserver(all, exitModeId);
        openVault.ifPresent(open -> {
            // ADR-065 D5 (r5, F24): the credit gate and the freeze read these observers' facts, so all are required.
            checkObserverType(all, observerId, OBSERVER_TYPE, true);
            checkObserverType(all, payoutId, PAYOUT_OBSERVER_TYPE, true);
            parsed.checkExecutor(all, open);
        });
        return parsed;
    }

    /**
     * ADR-066 D8 item 3: the component id of a payments component of a composite chain, or empty standalone. Every
     * key parameter the scripts take is derived from it at genesis and must fit the scripts' 64-byte bound, so an id
     * that makes any longer is refused here.
     */
    private static Optional<String> componentId(Map<String, String> settings) {
        String id = settings.get("component-id");
        if (id == null) return Optional.empty();
        try {
            return ProofKeyLayout.composite(id).componentId();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(PREFIX + "component-id: " + invalid.getMessage(), invalid);
        }
    }

    /** ADR-066 D8 item 3: where the scripts and every reader find this ledger's proved records. */
    ProofKeyLayout layout() {
        return ProofKeyLayout.of(componentId);
    }

    /**
     * ADR-066 D8 item 3 (node startup): a node that settles derives the scripts' key prefixes and the ledger's query
     * paths from its executor's {@code component-id}, so it must be this genesis' component id (both absent on a
     * standalone chain).
     */
    private static void checkExecutorLayout(Map<String, String> all, Optional<String> componentId) {
        if (all.keySet().stream().noneMatch(key -> key.startsWith(EXECUTOR))) return; // this node does not settle
        String executor = trimmed(all.get(EXECUTOR + "component-id"));
        if (!Optional.ofNullable(executor).equals(componentId)) {
            throw new IllegalArgumentException(EXECUTOR + "component-id (" + (executor == null ? "absent" : executor)
                    + ") differs from this genesis' " + PREFIX + "component-id ("
                    + componentId.orElse("absent") + "): the executor derives the scripts' key prefixes from it"
                    + " (ADR-066 D8)");
        }
    }

    /**
     * ADR-066 D8 (Codex P1, node startup): a settling node's executor derives each dedicated vault from this
     * release's validator, its parameters and the key layout, and refuses a pin that does not match. The registry
     * this genesis installs (and the domain API advertises) must name exactly those vaults: each registry vault is
     * matched to the executor's vault of the same domain and asset, and its script hash and address must be the
     * executor's. The ledger itself carries too few of the scripts' parameters to derive them, so only a node that
     * settles checks this; an executor without vaults is refused by the executor itself.
     */
    private static void checkExecutorVaults(Map<String, String> all, String chainId, Hash32 domainId,
                                            List<PaymentsRecords.RegistryEntryV1> vaults) {
        if (!all.containsKey(EXECUTOR + "vaults.0.asset")) return; // this node does not settle
        String d = EXECUTOR + "domain.";
        Hash32 executorDomain;
        try {
            executorDomain = GatewayIds.domainId(
                    (int) bounded(trimmed(all.get(d + "address-network-id")), 0, 15, d + "address-network-id"),
                    bounded(trimmed(all.get(d + "network-magic")), 0, 0xFFFF_FFFFL, d + "network-magic"),
                    Optional.ofNullable(trimmed(all.get(d + "chain-id"))).orElse(chainId),
                    Hash32.of(hex(trimmed(all.get(d + "genesis-id")), 32, d + "genesis-id")),
                    Optional.ofNullable(trimmed(all.get(d + "application-id"))).orElse("asset-payments"),
                    Optional.ofNullable(trimmed(all.get(d + "profile-id"))).orElse("anchored-claim-vault-v1"),
                    bounded(Optional.ofNullable(trimmed(all.get(d + "profile-version"))).orElse("1"), 0,
                            Long.MAX_VALUE, d + "profile-version"));
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(d + "* does not name a domain: " + invalid.getMessage(), invalid);
        }
        if (!executorDomain.equals(domainId)) {
            throw new IllegalArgumentException(d + "* names another domain than this genesis (ADR-066 D8)");
        }
        Map<AssetId, Integer> executor = new HashMap<>();
        for (int index = 0; all.containsKey(EXECUTOR + "vaults." + index + ".asset"); index++) {
            String field = EXECUTOR + "vaults." + index + ".asset";
            String assetText = trimmed(all.get(field));
            if (assetText == null) throw new IllegalArgumentException(field + " is required");
            executor.put(asset(assetText, field), index);
        }
        for (PaymentsRecords.RegistryEntryV1 vault : vaults) {
            Integer index = executor.get(vault.asset());
            if (index == null) {
                if (vault.custody().isPresent()) continue;
                throw new IllegalArgumentException(EXECUTOR + "vaults has no vault of " + vault.asset() + ": a settling"
                        + " node derives every dedicated vault this genesis registers (ADR-066 D8)");
            }
            String e = EXECUTOR + "vaults." + index + ".";
            String hash = trimmed(all.get(e + "script-hash"));
            if (hash == null || !hash.equalsIgnoreCase(HexFormat.of().formatHex(vault.scriptHash()))
                    || !vault.vaultAddress().equals(trimmed(all.get(e + "address")))) {
                throw new IllegalArgumentException(PREFIX + "the vault of " + vault.asset() + " differs from "
                        + e + "script-hash/address, the vault this node derives from the validator and the key layout"
                        + " (ADR-066 D8)");
            }
        }
    }

    /** The state machine id of a declarative composite chain, which its anchor datum carries. */
    static final String COMPOSITE_APPLICATION_ID = "declarative-composite";

    /**
     * ADR-066 D8 (composite drill, node startup): the scripts a settling node derives pin the application id the
     * anchor datum carries, which is the chain's state machine id, not this ledger's {@code domain.application-id}.
     * With a different one, no anchor ever matches the scripts and settlement stalls on "no live anchor", so the
     * executor's {@code anchor.application-id} must be the chain's pinned anchor application
     * ({@code anchor-profile.pinned.application-id}, which the framework checks against the chain) when the chain
     * pins one, and otherwise {@value #COMPOSITE_APPLICATION_ID} for a composite component.
     */
    private static void checkExecutorAnchorApplication(Map<String, String> all, Optional<String> componentId) {
        String executor = trimmed(all.get(EXECUTOR + "anchor.application-id"));
        if (executor == null) return; // this node does not settle, or its executor refuses the missing setting
        String pinned = trimmed(all.get("anchor-profile.pinned.application-id"));
        String expected = pinned != null ? pinned : componentId.isPresent() ? COMPOSITE_APPLICATION_ID : null;
        if (expected != null && !expected.equals(executor)) {
            throw new IllegalArgumentException(EXECUTOR + "anchor.application-id (" + executor + ") must be the"
                    + " application id the chain's anchor carries (" + expected + ", the chain's state machine id):"
                    + " the scripts pin it, and with another no anchor matches them (ADR-066 D8)");
        }
    }

    /**
     * ADR-059 D8g: the {@code forced.*} block, or empty when the genesis has none. The timings must be within the
     * exit-mode thread's bounds (§8), and the deadline must leave R5's margin over the stability depth and the anchor
     * interval this chain runs with.
     */
    private static Optional<Forced> forced(Map<String, String> settings, int minDepth, FrameworkTiming timing) {
        boolean any = settings.keySet().stream().anyMatch(key -> key.startsWith("forced."));
        if (!any) return Optional.empty();
        for (String key : settings.keySet()) {
            if (key.startsWith("forced.") && !FORCED_SETTINGS.contains(key.substring("forced.".length()))) {
                throw new IllegalArgumentException("unknown forced setting " + PREFIX + key);
            }
        }
        String observerId = required(settings, "forced.observer-id");
        String fallback = String.valueOf(EscapeHatchParameters.DEFAULT_TIMEOUT_MS);
        long deadline = bounded(optional(settings, "forced.deadline-ms", fallback), 0, Long.MAX_VALUE / 4,
                "forced.deadline-ms");
        long heartbeat = bounded(optional(settings, "forced.heartbeat-timeout-ms", fallback), 0, Long.MAX_VALUE / 4,
                "forced.heartbeat-timeout-ms");
        String refusal = EscapeHatchParameters.refusal(deadline, heartbeat,
                Math.max(minDepth, timing.stabilityDepth()), timing.anchorIntervalMs().orElse(0));
        if (refusal != null) throw new IllegalArgumentException(PREFIX + "forced.*: " + refusal);
        return Optional.of(new Forced(observerId, deadline, heartbeat));
    }

    /**
     * ADR-061 D1, D12: a vault's custody, {@code native} (the default) or {@code cip113} with the genesis-fixed pins
     * of the deployment, the custody, the substandard, wiring version 0 and the registry-node baseline.
     */
    private static Optional<PaymentsRecords.Cip113Custody> custody(Map<String, String> settings, String prefix,
                                                                   AssetId asset) {
        String kind = optional(settings, prefix + "custody", "native");
        if (kind.equals("native")) {
            for (String key : settings.keySet()) {
                if (key.startsWith(prefix + "cip113.")) {
                    throw new IllegalArgumentException(PREFIX + key + " needs " + prefix + "custody = cip113");
                }
            }
            return Optional.empty();
        }
        if (!kind.equals("cip113")) throw new IllegalArgumentException(prefix + "custody must be native or cip113");
        if (asset.isAda()) throw new IllegalArgumentException(prefix + "a CIP-113 vault holds a native asset");
        String c = prefix + "cip113.";
        String outpoint = required(settings, c + "params-outpoint");
        int hash = outpoint.indexOf('#');
        if (hash != 64) throw new IllegalArgumentException(c + "params-outpoint must be <tx id hex>#<index>");
        return Optional.of(new PaymentsRecords.Cip113Custody(hex(required(settings, c + "bootstrap-tx"), 32,
                c + "bootstrap-tx"), hex(required(settings, c + "params-policy"), 28, c + "params-policy"),
                hex(required(settings, c + "plb-hash"), 28, c + "plb-hash"),
                hex(required(settings, c + "registry-node-policy"), 28, c + "registry-node-policy"),
                (int) bounded(optional(settings, c + "max-inline-datum-bytes", "1024"), 40, 65_536,
                        c + "max-inline-datum-bytes"),
                optional(settings, c + "backend", "julc"),
                hex(required(settings, c + "exit-delegate-hash"), 28, c + "exit-delegate-hash"),
                required(settings, c + "substandard"),
                (int) bounded(optional(settings, c + "substandard-version", "1"), 0, Integer.MAX_VALUE,
                        c + "substandard-version"),
                Hash32.of(hex(outpoint.substring(0, 64), 32, c + "params-outpoint")),
                (int) bounded(outpoint.substring(65), 0, 65_535, c + "params-outpoint"),
                hex(required(settings, c + "dispatcher"), 28, c + "dispatcher"),
                hex(required(settings, c + "issuance-logic"), 28, c + "issuance-logic"),
                hex(required(settings, c + "transfer"), 28, c + "transfer"),
                hex(required(settings, c + "third-party"), 28, c + "third-party"),
                hex(required(settings, c + "transfer-delegate"), 28, c + "transfer-delegate"),
                hex(required(settings, c + "third-party-delegate"), 28, c + "third-party-delegate"),
                hex(optional(settings, c + "unfracking-delegate", "00".repeat(28)), 28, c + "unfracking-delegate"),
                hex(required(settings, c + "baseline-transfer-logic"), 28, c + "baseline-transfer-logic"),
                HexFormat.of().parseHex(optional(settings, c + "baseline-global-state", "")),
                switch (optional(settings, c + "issuance-logic-kind", "script")) {
                    case "script" -> 0;
                    // The pinned params validator accepts a key credential in field 1 (ADR-061 r5).
                    case "key" -> 0b0010;
                    default -> throw new IllegalArgumentException(c + "issuance-logic-kind must be script or key");
                }));
    }

    /**
     * ADR-066 D1, D2: a vault's genesis issuer controls ({@code vaults.N.controls.*}), or empty when it declares none.
     * The escape-hatch requirement is checked by the caller, which knows the whole genesis.
     */
    private static Optional<AssetControlsV1> controls(Map<String, String> settings, String prefix,
                                                      Optional<PaymentsRecords.Cip113Custody> custody) {
        String c = prefix + "controls.";
        if (settings.keySet().stream().noneMatch(key -> key.startsWith(c))) return Optional.empty();
        if (custody.isEmpty()) {
            throw new IllegalArgumentException(PREFIX + c + "* is for CIP-113 vaults only (ADR-066 D1)");
        }
        String substandard = custody.get().substandard();
        if (!AssetPaymentsContract.CONTROLLABLE_SUBSTANDARDS.contains(substandard)) {
            throw new IllegalArgumentException(PREFIX + c + "* needs a substandard with a working Yano X adapter "
                    + AssetPaymentsContract.CONTROLLABLE_SUBSTANDARDS + "; " + substandard + " has none (ADR-066 D1)");
        }
        int powers = 0;
        for (String name : required(settings, c + "powers").split(",")) {
            powers |= switch (name.trim()) {
                case "FREEZE" -> AssetControlsV1.FREEZE;
                case "FORCED_TRANSFER" -> AssetControlsV1.FORCED_TRANSFER;
                case "PAUSE" -> AssetControlsV1.PAUSE;
                case "KYC" -> AssetControlsV1.KYC;
                default -> throw new IllegalArgumentException(PREFIX + c + "powers lists FREEZE, FORCED_TRANSFER,"
                        + " PAUSE and KYC");
            };
        }
        if ((powers & AssetControlsV1.FORCED_TRANSFER) != 0 && (powers & AssetControlsV1.FREEZE) == 0) {
            throw new IllegalArgumentException(PREFIX + c + "powers: FORCED_TRANSFER requires FREEZE (ADR-066 D2)");
        }
        AssetControlsV1.Authority admin = authority(settings, c + "admin.").orElseThrow(() ->
                new IllegalArgumentException(PREFIX + c + "admin.threshold and admin.keys are required"));
        AssetControlsV1.Roles roles = AssetControlsV1.Roles.NONE;
        for (AssetControlsV1.Role role : AssetControlsV1.Role.values()) {
            String r = c + "roles." + roleName(role) + ".";
            Optional<AssetControlsV1.Authority> holder = authority(settings, r);
            if (holder.isPresent() && (powers & role.power()) == 0) {
                throw new IllegalArgumentException(PREFIX + r + "* holds a role whose power is not declared");
            }
            roles = roles.with(role, holder);
        }
        if (AssetControlsV1.thresholdTooLow(powers, admin, roles.forcedTransfer())) {
            throw new IllegalArgumentException(PREFIX + c + "* THRESHOLD_TOO_LOW: with FORCED_TRANSFER the admin and"
                    + " the forced-transfer holder need a threshold of at least "
                    + AssetControlsV1.MIN_FORCED_TRANSFER_THRESHOLD + " (ADR-066 D2)");
        }
        return Optional.of(new AssetControlsV1(admin, powers, roles, kycPolicy(settings, c, powers)));
    }

    /** ADR-066 D6a: the genesis KYC policy, present exactly when {@code KYC} is declared. */
    private static Optional<AssetControlsV1.KycPolicyV1> kycPolicy(Map<String, String> settings, String c,
                                                                   int powers) {
        boolean any = settings.keySet().stream().anyMatch(key -> key.startsWith(c + "kyc."));
        if ((powers & AssetControlsV1.KYC) == 0) {
            if (any) throw new IllegalArgumentException(PREFIX + c + "kyc.* needs the KYC power (ADR-066 D6a)");
            return Optional.empty();
        }
        List<byte[]> verifiers = new ArrayList<>();
        String listed = optional(settings, c + "kyc.verifiers", "");
        if (!listed.isEmpty()) {
            for (String key : listed.split(",")) verifiers.add(hex(key.trim(), 28, c + "kyc.verifiers"));
        }
        try {
            return Optional.of(new AssetControlsV1.KycPolicyV1(flag(settings, c + "kyc.require-sender"),
                    flag(settings, c + "kyc.require-receiver"), verifiers));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(PREFIX + c + "kyc.*: " + invalid.getMessage(), invalid);
        }
    }

    private static boolean flag(Map<String, String> settings, String key) {
        String value = optional(settings, key, "false");
        if (!value.equals("true") && !value.equals("false")) {
            throw new IllegalArgumentException(PREFIX + key + " must be true or false");
        }
        return Boolean.parseBoolean(value);
    }

    /** ADR-066 D2: the settings name of a role. */
    static String roleName(AssetControlsV1.Role role) {
        return switch (role) {
            case FREEZER -> "freezer";
            case FORCED_TRANSFER -> "forced-transfer";
            case PAUSER -> "pauser";
            case KYC_MANAGER -> "kyc-manager";
        };
    }

    private static Optional<AssetControlsV1.Authority> authority(Map<String, String> settings, String prefix) {
        String threshold = settings.get(prefix + "threshold");
        String keys = settings.get(prefix + "keys");
        if ((threshold == null || threshold.isBlank()) && (keys == null || keys.isBlank())) return Optional.empty();
        List<byte[]> parsed = new ArrayList<>();
        for (String key : required(settings, prefix + "keys").split(",")) {
            parsed.add(hex(key.trim(), 28, prefix + "keys"));
        }
        try {
            return Optional.of(new AssetControlsV1.Authority((int) bounded(required(settings, prefix + "threshold"),
                    1, AssetControlsV1.MAX_KEYS, prefix + "threshold"), parsed));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(PREFIX + prefix + "*: " + invalid.getMessage(), invalid);
        }
    }

    /**
     * ADR-061 D6, D12 (r5): every CIP-113 vault of a domain is on one deployment, so the one wiring observer's
     * {@code params-policy} records the wiring of exactly that deployment, and the vaults agree on its wiring version
     * 0 and delegates, and on one custody backend (the observers' {@code programmable-backend}).
     */
    private static void requireOneDeployment(List<PaymentsRecords.RegistryEntryV1> vaults) {
        PaymentsRecords.Cip113Custody first = null;
        for (PaymentsRecords.RegistryEntryV1 vault : vaults) {
            if (vault.custody().isEmpty()) continue;
            PaymentsRecords.Cip113Custody custody = vault.custody().get();
            if (first == null) {
                first = custody;
                continue;
            }
            if (!Arrays.equals(first.paramsPolicy(), custody.paramsPolicy())
                    || !Arrays.equals(first.plbHash(), custody.plbHash())) {
                throw new IllegalArgumentException(PREFIX + "every CIP-113 vault of a domain is on one deployment"
                        + " (one params policy and PLB hash)");
            }
            if (!first.backend().equals(custody.backend())) {
                throw new IllegalArgumentException(PREFIX + "every CIP-113 vault of a domain has one custody backend");
            }
            boolean sameWiring0 = first.params0TxId().equals(custody.params0TxId())
                    && first.params0Index() == custody.params0Index() && first.wiring0().equals(custody.wiring0())
                    && Arrays.equals(first.transferDelegate(), custody.transferDelegate())
                    && Arrays.equals(first.thirdPartyDelegate(), custody.thirdPartyDelegate())
                    && Arrays.equals(first.unfrackingDelegate(), custody.unfrackingDelegate());
            if (!sameWiring0) {
                throw new IllegalArgumentException(PREFIX + "the CIP-113 vaults of one deployment pin different"
                        + " wiring version 0 or delegate hashes");
            }
        }
    }

    /**
     * ADR-065 D1, D6: the open-vault block, or empty when the genesis has none. It validates the pins (the address is
     * the script's enterprise address on the domain network, the hash and address belong to no dedicated vault), the
     * bounds, the continuation floor against the last-holder continuation's min-UTxO at the byte-cost bound, and the
     * genesis lanes with the {@code ASSET_REGISTER} rules.
     */
    private static Optional<OpenVault> openVault(Map<String, String> settings, Map<String, String> all, int networkId,
                                                 Hash32 domainId, List<PaymentsRecords.RegistryEntryV1> vaults) {
        boolean any = settings.keySet().stream().anyMatch(key -> key.startsWith("open-vault."));
        if (!any) return Optional.empty();
        String o = "open-vault.";
        for (String key : settings.keySet()) {
            if (!key.startsWith(o)) continue;
            String rest = key.substring(o.length());
            if (OPEN_VAULT_SETTINGS.contains(rest)) continue;
            boolean lane = false;
            if (rest.startsWith("lanes.")) {
                String tail = rest.substring("lanes.".length());
                int dot = tail.indexOf('.');
                lane = dot > 0 && tail.substring(0, dot).chars().allMatch(Character::isDigit)
                        && LANE_SETTINGS.contains(tail.substring(dot + 1));
            }
            if (!lane) throw new IllegalArgumentException("unknown open-vault setting " + PREFIX + key);
        }
        byte[] scriptHash = hex(required(settings, o + "script-hash"), 28, o + "script-hash");
        String address = required(settings, o + "address");
        byte[] addressBytes;
        try {
            addressBytes = new com.bloxbean.cardano.client.address.Address(address).getBytes();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(PREFIX + o + "address must be a bech32 Shelley address", invalid);
        }
        byte[] expected = new byte[29];
        expected[0] = (byte) (0x70 | networkId);
        System.arraycopy(scriptHash, 0, expected, 1, 28);
        if (!Arrays.equals(addressBytes, expected)) {
            throw new IllegalArgumentException(PREFIX + o + "address must be the enterprise address of "
                    + o + "script-hash on the domain network");
        }
        for (PaymentsRecords.RegistryEntryV1 vault : vaults) {
            if (Arrays.equals(vault.scriptHash(), scriptHash) || vault.vaultAddress().equals(address)) {
                throw new IllegalArgumentException(PREFIX + "the open vault's script and address are its own");
            }
        }
        byte[] shardPolicy = hex(required(settings, o + "shard-policy"), 28, o + "shard-policy");
        String shardAddress = required(settings, o + "shard-address");
        if (shardAddress.length() > 128 || !shardAddress.startsWith("addr")) {
            throw new IllegalArgumentException(PREFIX + o + "shard-address must be a bech32 Shelley address");
        }
        String backend = optional(settings, o + "backend", DEFAULT_OPEN_VAULT_BACKEND);
        if (!backend.equals("aiken") && !backend.equals("julc")) {
            throw new IllegalArgumentException(PREFIX + o + "backend must be aiken or julc");
        }
        int maxLanes = (int) bounded(optional(settings, o + "max-lanes",
                String.valueOf(AssetPaymentsContract.DEFAULT_MAX_LANES)), 1, AssetPaymentsContract.MAX_LANES,
                o + "max-lanes");
        long bound = bounded(optional(settings, o + "coins-per-utxo-byte-bound",
                String.valueOf(DEFAULT_COINS_PER_UTXO_BYTE_BOUND)), 1, 1_000_000, o + "coins-per-utxo-byte-bound");
        long floor = bounded(required(settings, o + "continuation-floor"), 1, 1_000_000_000_000L,
                o + "continuation-floor");
        long minimum = lastHolderContinuationMinUtxo(addressBytes.length, bound);
        if (floor < minimum) {
            throw new IllegalArgumentException(PREFIX + o + "continuation-floor " + floor + " is below the min-UTxO "
                    + minimum + " of a last-holder lane continuation at " + bound + " lovelace per byte (ADR-065 D6)");
        }
        // The gateway readiness gates read the chain's anchor and shard-bootstrap observers (top-level settings).
        String bootstrapId = required(settings, "shard-bootstrap-observer-id");
        String anchorId = required(settings, "anchor-observer-id");

        List<PaymentsRecords.RegistryEntryV1> lanes = new ArrayList<>();
        Set<AssetId> assets = new HashSet<>();
        Set<String> tickers = new HashSet<>();
        vaults.forEach(vault -> {
            if (!vault.ticker().isEmpty()) tickers.add(foldTicker(vault.ticker()));
        });
        for (int index = 0; settings.containsKey(o + "lanes." + index + ".asset"); index++) {
            String l = o + "lanes." + index + ".";
            AssetId asset = asset(required(settings, l + "asset"), l + "asset");
            String refusal = laneRefusal(asset, required(settings, l + "ticker"),
                    bounded(optional(settings, l + "decimals", "0"), 0, Long.MAX_VALUE, l + "decimals"),
                    vaults, assets, tickers, lanes.size(), maxLanes);
            if (refusal != null) throw new IllegalArgumentException(PREFIX + l + "* is refused: " + refusal);
            PaymentsRecords.AssetStatus status;
            try {
                status = PaymentsRecords.AssetStatus.valueOf(optional(settings, l + "status", "ACTIVE"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(PREFIX + l + "status is not a registry status", invalid);
            }
            if (status == PaymentsRecords.AssetStatus.ISSUER_HOLD) {
                throw new IllegalArgumentException(PREFIX + l + "status ISSUER_HOLD is CIP-113 only");
            }
            assets.add(asset);
            tickers.add(foldTicker(required(settings, l + "ticker")));
            lanes.add(new PaymentsRecords.RegistryEntryV1(GatewayIds.laneId(domainId, asset), asset, scriptHash,
                    address, status, 0, 0, required(settings, l + "ticker"),
                    (int) bounded(optional(settings, l + "decimals", "0"), 0, 19, l + "decimals")));
        }
        long declared = settings.keySet().stream().filter(key -> key.startsWith(o + "lanes."))
                .map(key -> key.substring((o + "lanes.").length(), key.indexOf('.', (o + "lanes.").length())))
                .distinct().count();
        if (declared != lanes.size()) {
            throw new IllegalArgumentException(PREFIX + o + "lanes.N must be contiguous from 0 and name an asset");
        }
        return Optional.of(new OpenVault(GatewayIds.openVaultId(domainId), scriptHash, address, shardPolicy,
                shardAddress, backend, maxLanes, floor, bound, bootstrapId, anchorId, lanes));
    }

    /**
     * ADR-065 D6 conditions 2-6 for listing {@code asset}: a native asset, no registry entry (dedicated or lane), room
     * under {@code max-lanes}, not a CIP-113 policy, a 1-16 character printable ticker unique ignoring ASCII case, and
     * decimals 0-19. Returns the refusal reason, or null. Shared by genesis validation and {@code ASSET_REGISTER}.
     */
    static String laneRefusal(AssetId asset, String ticker, long decimals,
                              List<PaymentsRecords.RegistryEntryV1> dedicated, Set<AssetId> lanes,
                              Set<String> lowerTickers, int laneCount, int maxLanes) {
        if (asset.isAda()) return "ADA_IS_NOT_LISTABLE";
        if (lanes.contains(asset) || dedicated.stream().anyMatch(vault -> vault.asset().equals(asset))) {
            return "ALREADY_REGISTERED";
        }
        if (laneCount >= maxLanes) return "LANES_FULL";
        if (dedicated.stream().anyMatch(vault -> vault.custody().isPresent()
                && Arrays.equals(vault.asset().policyId(), asset.policyId()))) {
            return "CIP113_POLICY";
        }
        if (!validTicker(ticker)) return "BAD_TICKER";
        if (lowerTickers.contains(foldTicker(ticker))) return "TICKER_TAKEN";
        if (decimals < 0 || decimals > 19) return "BAD_DECIMALS";
        return null;
    }

    /**
     * ADR-065 D6: the ticker key the uniqueness rule compares, ignoring ASCII case only: {@code A-Z} fold to
     * {@code a-z} and every other character is kept, with no locale or Unicode case mapping.
     */
    static String foldTicker(String ticker) {
        StringBuilder out = new StringBuilder(ticker.length());
        for (int i = 0; i < ticker.length(); i++) {
            char c = ticker.charAt(i);
            out.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
        }
        return out.toString();
    }

    /** ADR-065 D6: 1-16 printable ASCII characters (graphic, no space, so no look-alike by padding). */
    static boolean validTicker(String ticker) {
        return ticker != null && !ticker.isEmpty() && ticker.length() <= 16
                && ticker.chars().allMatch(c -> c >= 0x21 && c <= 0x7e);
    }

    /**
     * ADR-065 D6: the min-UTxO, at {@code coinsPerUtxoByte}, of the largest last-holder lane continuation: a
     * post-Alonzo output map at an address of {@code addressBytes} holding u64-max lovelace and u64-max of one asset
     * with a 32-byte name, with the inline datum {@code LaneContinuationV1(laneId, [one 32-byte id])}. The Babbage
     * rule is {@code (160 + |output|) x coinsPerUtxoByte}.
     */
    static long lastHolderContinuationMinUtxo(int addressBytes, long coinsPerUtxoByte) {
        int addressHead = addressBytes < 24 ? 1 : 2;
        // [coin, {policy(28): {name(32): qty}}] with both quantities at u64 max.
        int value = 1 + 9 + 1 + (2 + 28) + 1 + (2 + 32) + 9;
        // d87d 82 5820<lane> 81 5820<id>
        int datum = 2 + 1 + 34 + 1 + 34;
        // [1, #6.24(bytes .cbor datum)]
        int datumOption = 1 + 1 + 2 + 2 + datum;
        int output = 1 + 1 + addressHead + addressBytes + 1 + value + 1 + datumOption;
        return Math.multiplyExact(160L + output, coinsPerUtxoByte);
    }

    /**
     * ADR-065 D5: an observer the open vault requires (or, when {@code required} is false, one that is configured)
     * must have the expected type; with an open vault the deposit and payout observers must pin the same open vault.
     */
    /** The anchor identity keys of an {@code asset-anchor-v1} observer, as the chain pins them. */
    private static final List<String> ANCHOR_IDENTITY = List.of("thread-policy-id", "thread-asset-name", "script-hash",
            "genesis-id", "application-id", "commitment-profile", "format-fingerprint");

    /**
     * ADR-065 C2 (node startup): the anchor observer whose facts open the credit gate must watch exactly the chain's
     * pinned anchor identity ({@code anchor-profile.pinned.*}, which the framework enforces against the anchor itself),
     * whatever the membership-handoff configuration (O5: unconditionally). An observer whose identity
     * ({@code observers.<id>.anchor.*}) is missing or differs, or a chain that pins none, fails startup.
     */
    private static void checkPinnedAnchor(Map<String, String> all, String observerId) {
        String observer = "observers." + observerId + ".anchor.";
        for (String key : ANCHOR_IDENTITY) {
            String watched = all.get(observer + key);
            String pinned = all.get("anchor-profile.pinned." + key);
            boolean text = key.equals("application-id") || key.equals("commitment-profile");
            String w = watched == null ? (key.equals("thread-asset-name") ? "" : null) : watched.trim();
            String p = pinned == null ? null : pinned.trim();
            if (w != null && !text) w = w.toLowerCase(Locale.ROOT);
            if (p != null && !text) p = p.toLowerCase(Locale.ROOT);
            if (p == null || !p.equals(w)) {
                throw new IllegalArgumentException(observer + key + " must equal the chain's anchor-profile.pinned."
                        + key + " (ADR-065 C2: the credit gate reads the pinned anchor only)");
            }
        }
    }

    /** The settlement executor's settings, which a node that settles configures beside this genesis. */
    static final String EXECUTOR = "effects.executors.asset-settlement.";
    private static final List<String> EXIT_MODE_PINS = List.of("policy-id", "script-hash");

    /**
     * ADR-065 Q2: the {@code asset-exit-mode-v1} observer whose observation freezes the ledger must watch the exit-mode
     * thread the vault scripts take as their parameters: its {@code exit-mode.policy-id} and
     * {@code exit-mode.script-hash} are required and, when this node settles, equal the settlement executor's (which
     * derives the vault scripts from them, C3). The observer itself requires the thread at an enterprise address of
     * that script hash.
     */
    private static void checkExitModeObserver(Map<String, String> all, String observerId) {
        String observer = "observers." + observerId + ".exit-mode.";
        for (String key : EXIT_MODE_PINS) {
            String watched = trimmed(all.get(observer + key));
            if (watched == null) throw new IllegalArgumentException(observer + key + " is required (ADR-065 Q2)");
            String pinned = trimmed(all.get(EXECUTOR + "exit-mode." + key));
            if (pinned != null && !pinned.equalsIgnoreCase(watched)) {
                throw new IllegalArgumentException(observer + key + " must equal " + EXECUTOR + "exit-mode." + key
                        + ", the vault scripts' exit-mode thread (ADR-065 Q2)");
            }
        }
    }

    /** The shard pins a settling node's executor and the shard-bootstrap observer both carry for a dedicated vault. */
    private static final List<String> SHARD_PINS = List.of("shard-policy-id", "shard-seed");

    /**
     * Gateway readiness gates: when this node settles, the shard-bootstrap observer whose facts open a dedicated vault's
     * shard gate watches the shards the executor settles with: for each executor vault, the observer's vault of the
     * same asset carries the same {@code shard-policy-id} and {@code shard-seed} (hex compared case-insensitively).
     */
    private static void checkShardBootstrapObserver(Map<String, String> all, String observerId) {
        String observer = "observers." + observerId + ".vaults.";
        // Vaults are matched by asset, parsed (so hex case does not matter), not by the configured text.
        Map<AssetId, Integer> watched = new HashMap<>();
        for (int index = 0; all.containsKey(observer + index + ".asset"); index++) {
            watched.put(asset(trimmed(all.get(observer + index + ".asset")), observer + index + ".asset"), index);
        }
        for (int index = 0; all.containsKey(EXECUTOR + "vaults." + index + ".asset"); index++) {
            String e = EXECUTOR + "vaults." + index + ".";
            Integer own = watched.get(asset(trimmed(all.get(e + "asset")), e + "asset"));
            if (own == null) continue; // checkObserver binds the observer's vaults to this genesis
            for (String key : SHARD_PINS) {
                String pinned = trimmed(all.get(e + key));
                if (pinned == null) continue; // the executor refuses a vault without its shard pins
                String seen = trimmed(all.get(observer + own + "." + key));
                if (seen == null || !seen.equalsIgnoreCase(pinned)) {
                    throw new IllegalArgumentException(observer + own + "." + key + " must equal " + e + key
                            + ", the shards this node settles with (gateway readiness gates)");
                }
            }
        }
    }

    /**
     * ADR-065 Q3 (O1): when this node settles, its executor's open vault is this genesis' open vault: the same script,
     * address, shard pins and backend (an omitted backend is {@code aiken} on both sides, Q4), and the same
     * {@code continuation-floor}, the D6 gate value. The executor derives the script from its floor at startup (C3),
     * so the genesis floor is bound to the script parameter.
     */
    private void checkExecutor(Map<String, String> all, OpenVault open) {
        if (all.keySet().stream().noneMatch(key -> key.startsWith(EXECUTOR))) return; // this node does not settle
        String e = EXECUTOR + "open-vault.";
        // Q12: a node that settles an open-vault chain settles its open vault; an executor without the block would
        // build nothing for the lanes and sign nothing for them, silently.
        if (all.keySet().stream().noneMatch(key -> key.startsWith(e))) {
            throw new IllegalArgumentException(EXECUTOR + "open-vault.* is required on a chain with an open vault"
                    + " (ADR-065 Q12)");
        }
        // Q13: the executor derives the open vault from its anchor pins (C3): they must be the chain's pinned anchor.
        for (String key : ANCHOR_IDENTITY) {
            String executor = trimmed(all.get(EXECUTOR + "anchor." + key));
            String pinned = trimmed(all.get("anchor-profile.pinned." + key));
            if (key.equals("thread-asset-name")) {
                executor = executor == null ? "" : executor;
                pinned = pinned == null ? "" : pinned;
            }
            boolean text = key.equals("application-id") || key.equals("commitment-profile");
            if (executor == null || pinned == null || !(text ? executor.equals(pinned)
                    : executor.equalsIgnoreCase(pinned))) {
                throw new IllegalArgumentException(EXECUTOR + "anchor." + key + " must equal the chain's"
                        + " anchor-profile.pinned." + key + " (ADR-065 Q13: the open vault is derived from it)");
            }
        }
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("script-hash", HexFormat.of().formatHex(open.scriptHash()));
        expected.put("address", open.address());
        expected.put("shard-policy", HexFormat.of().formatHex(open.shardPolicy()));
        expected.put("shard-address", open.shardAddress());
        expected.put("backend", open.backend());
        expected.forEach((key, value) -> {
            String actual = trimmed(all.get(e + key));
            if (actual == null && key.equals("backend")) actual = DEFAULT_OPEN_VAULT_BACKEND;
            if (actual == null) throw new IllegalArgumentException(e + key + " is required (ADR-065 Q12)");
            boolean hex = key.equals("script-hash") || key.equals("shard-policy");
            if (!(hex ? value.equalsIgnoreCase(actual) : value.equals(actual))) {
                throw new IllegalArgumentException(e + key + " differs from " + PREFIX + "open-vault." + key
                        + " (ADR-065 Q3: the executor's open vault is the genesis open vault)");
            }
        });
        // Q22 (O12): numbers compare as numbers.
        String floor = trimmed(all.get(e + "continuation-floor"));
        if (floor == null) throw new IllegalArgumentException(e + "continuation-floor is required (ADR-065 Q3)");
        long parsed;
        try {
            parsed = Long.parseLong(floor);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(e + "continuation-floor must be an integer", invalid);
        }
        if (parsed != open.continuationFloor()) {
            throw new IllegalArgumentException(e + "continuation-floor differs from " + PREFIX
                    + "open-vault.continuation-floor (ADR-065 Q3: the D6 gate value is the script parameter)");
        }
    }

    /**
     * ADR-059 D8g (FW1): on a node that settles, the executor derives the inbox and the exit-mode thread validator
     * from its own escape-hatch keys and refuses to start unless they are the pinned scripts; these must be this
     * genesis' values (the inbox policy the forced observer watches, and the deadline and heartbeat timeout R5 was
     * checked on; the key prefixes follow from the component id, {@link #checkExecutorLayout}), so R5 and the key
     * prefix hold for what the scripts enforce.
     */
    private static void checkForcedExecutor(Map<String, String> all, Forced forced) {
        if (all.keySet().stream().noneMatch(key -> key.startsWith(EXECUTOR))) return; // this node does not settle
        Map<String, String> expected = new LinkedHashMap<>();
        String watched = trimmed(all.get("observers." + forced.observerId() + ".forced-inbox.policy-id"));
        expected.put("forced-inbox.policy-id", watched == null ? "" : watched.toLowerCase(Locale.ROOT));
        expected.put("forced-deadline-ms", String.valueOf(forced.deadlineMs()));
        expected.put("heartbeat-timeout-ms", String.valueOf(forced.heartbeatTimeoutMs()));
        Map<String, String> defaults = Map.of("forced-deadline-ms",
                String.valueOf(EscapeHatchParameters.DEFAULT_TIMEOUT_MS), "heartbeat-timeout-ms",
                String.valueOf(EscapeHatchParameters.DEFAULT_TIMEOUT_MS));
        expected.forEach((key, value) -> {
            String actual = trimmed(all.get(EXECUTOR + key));
            if (actual == null) actual = defaults.get(key);
            if (actual == null) throw new IllegalArgumentException(EXECUTOR + key + " is required with a forced inbox"
                    + " (ADR-059 D8g: the node derives the escape-hatch scripts from it)");
            if (!value.equals(key.endsWith("policy-id") ? actual.toLowerCase(Locale.ROOT) : actual)) {
                throw new IllegalArgumentException(EXECUTOR + key + " (" + actual + ") differs from this genesis' "
                        + value + " (ADR-059 D8g)");
            }
        });
    }

    /** ADR-065 D15: the open vault's backend when {@code open-vault.backend} is omitted, everywhere (Q4). */
    static final String DEFAULT_OPEN_VAULT_BACKEND = "aiken";

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void checkObserverType(Map<String, String> all, String observerId, String type, boolean required) {
        String key = "observers." + observerId + ".type";
        String actual = all.get(key);
        if (actual == null || actual.isBlank()) {
            if (required) throw new IllegalArgumentException(key + " is required (ADR-065 D5, ADR-059 D8g)");
            return;
        }
        if (!type.equals(actual.trim())) throw new IllegalArgumentException(key + " must be " + type);
    }

    /** ADR-061: the params policy of the domain's one CIP-113 deployment, when it has CIP-113 vaults. */
    Optional<byte[]> cip113ParamsPolicy() {
        return vaults.stream().flatMap(vault -> vault.custody().stream()).findFirst()
                .map(PaymentsRecords.Cip113Custody::paramsPolicy);
    }

    /** The CIP-113 wiring topic, when a CIP-113 vault is registered. */
    Optional<String> wiringTopic() {
        return wiringObserverId.map(id -> "~l1/" + id);
    }

    IntentEnvelopeV1.Domain intentDomain() {
        return new IntentEnvelopeV1.Domain(networkMagic, addressNetworkId, chainId, genesisId, applicationId);
    }

    String depositTopic() {
        return "~l1/" + depositObserverId;
    }

    /** Gateway readiness gates: the anchor observer's topic, whose facts open the anchor gate. */
    String anchorTopic() {
        return "~l1/" + anchorObserverId;
    }

    /** Gateway readiness gates: the shard-bootstrap observer's topic, whose facts verify each vault's shards. */
    String shardBootstrapTopic() {
        return "~l1/" + shardBootstrapObserverId;
    }

    /** ADR-065 D16: the exit-mode topic, or empty when no exit-mode observer is configured. */
    Optional<String> exitModeTopic() {
        return exitModeObserverId.map(id -> "~l1/" + id);
    }

    /** ADR-065: whether {@code vaultId} names a lane of the open vault (its id is {@code laneId(asset)}). */
    boolean isLane(PaymentsRecords.RegistryEntryV1 entry) {
        return openVault.isPresent() && !entry.asset().isAda()
                && GatewayIds.laneId(domainId, entry.asset()).equals(entry.vaultId());
    }

    /**
     * ADR-066 D8 (Codex N5): the topics a payments component's own {@code apply} handles, sorted: every configured
     * observer's {@code ~l1/<id>}, the governance topic, issuer commands and KYC attestations. Never the intent
     * topic, which enters a composite through the binding workflow.
     */
    List<String> componentOwnedTopics() {
        java.util.TreeSet<String> topics = new java.util.TreeSet<>(List.of(depositTopic(),
                org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.TOPIC,
                org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.TOPIC,
                org.yanoproject.x.assetpayments.contracts.KycAttestationV1.TOPIC));
        payoutTopic().ifPresent(topics::add);
        wiringTopic().ifPresent(topics::add);
        exitModeTopic().ifPresent(topics::add);
        forced.ifPresent(inbox -> topics.add(inbox.topic()));
        topics.add(shardBootstrapTopic());
        topics.add(anchorTopic());
        return List.copyOf(topics);
    }

    /** The payout confirmation topic, or empty when no payout observer is configured. */
    Optional<String> payoutTopic() {
        return payoutObserverId.map(id -> "~l1/" + id);
    }

    PaymentsRecords.DomainRecordV1 domainRecord() {
        return new PaymentsRecords.DomainRecordV1(domainId, addressNetworkId, networkMagic, chainId, genesisId,
                applicationId, profileId, profileVersion, digest());
    }

    /** {@code blake2b-256} of every consensus value, length-delimited, in a fixed order. */
    Hash32 digest() {
        List<String> fields = new ArrayList<>(List.of(
                "chain-id=" + chainId, "domain-id=" + domainId.hex(), "deposit-observer-id=" + depositObserverId,
                "max-intent-ttl-ms=" + maxIntentTtlMs, "min-stability-depth=" + minStabilityDepth,
                "payout-observer-id=" + payoutObserverId.orElse(""), "exit-delay-ms=" + exitDelayMs,
                "min-ada-payout=" + minAdaPayout, "payout-lovelace-cap=" + payoutLovelaceCap,
                "settlement.batch-size=" + settlement.batchSize(),
                "settlement.batch-wait-ms=" + settlement.batchWaitMs(),
                "settlement.expiry-blocks=" + settlement.expiryBlocks(),
                "settlement.min-queued-vault-lovelace=" + settlement.minQueuedVaultLovelace(),
                "retire-after-wind-down-ms=" + retireAfterWindDownMs));
        // ADR-059 r28 (D8g §7, D14): the data-availability mode, the checkpoint interval and the receipt retention
        // always join the digest, defaults included: they define the trust label and the state layout.
        fields.addAll(dataAvailability.digestFields());
        // ADR-061 (r5): the wiring observer whose observations the ledger records is part of a CIP-113 domain's
        // configuration; a native domain's digest is unchanged.
        wiringObserverId.ifPresent(id -> fields.add("cip113.wiring-observer-id=" + id));
        // ADR-065 (I55): the freeze observer and the open vault join the digest only when configured.
        exitModeObserverId.ifPresent(id -> fields.add("exit-mode-observer-id=" + id));
        // Gateway readiness gates: the observers whose facts open the credit gate.
        fields.add("anchor-observer-id=" + anchorObserverId);
        fields.add("shard-bootstrap-observer-id=" + shardBootstrapObserverId);
        // ADR-066 D8: a component's id decides its scripts' key prefixes; a standalone digest is unchanged.
        componentId.ifPresent(id -> fields.add("component-id=" + id));
        // ADR-059 D8g (I55): the forced inbox joins the digest only when configured.
        forced.ifPresent(inbox -> {
            fields.add("forced.observer-id=" + inbox.observerId());
            fields.add("forced.deadline-ms=" + inbox.deadlineMs());
            fields.add("forced.heartbeat-timeout-ms=" + inbox.heartbeatTimeoutMs());
        });
        openVault.ifPresent(open -> {
            fields.add("open-vault.script-hash=" + HexFormat.of().formatHex(open.scriptHash()));
            fields.add("open-vault.address=" + open.address());
            fields.add("open-vault.shard-policy=" + HexFormat.of().formatHex(open.shardPolicy()));
            fields.add("open-vault.shard-address=" + open.shardAddress());
            fields.add("open-vault.backend=" + open.backend());
            fields.add("open-vault.max-lanes=" + open.maxLanes());
            fields.add("open-vault.continuation-floor=" + open.continuationFloor());
            fields.add("open-vault.coins-per-utxo-byte-bound=" + open.coinsPerUtxoByteBound());
            for (PaymentsRecords.RegistryEntryV1 lane : open.lanes()) {
                fields.add("open-vault.lane=" + HexFormat.of().formatHex(lane.encode()));
            }
        });
        for (PaymentsRecords.RegistryEntryV1 vault : vaults) fields.add("vault=" + HexFormat.of().formatHex(vault.encode()));
        // ADR-066 D3 (r14): the issuer window joins the digest only on a chain with controls, so others keep theirs.
        if (vaults.stream().anyMatch(vault -> vault.controls().isPresent())) {
            fields.add("controls.issuer-max-ttl-ms=" + issuerMaxTtlMs);
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                output.writeInt(fields.size());
                for (String field : fields) {
                    byte[] encoded = field.getBytes(StandardCharsets.UTF_8);
                    output.writeInt(encoded.length);
                    output.write(encoded);
                }
            }
            return Hash32.of(Blake2bUtil.blake2bHash256(bytes.toByteArray()));
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
    }

    /** The deposit observer's datum bounds, as {@code AssetVaultDepositSettings} reads them, or the defaults. */
    static DatumBounds datumBounds(Map<String, String> all, String observerId) {
        String observer = "observers." + observerId + ".";
        String bytes = all.get(observer + "datum.max-bytes");
        String depth = all.get(observer + "datum.max-depth");
        return new DatumBounds(
                (int) bounded(bytes == null || bytes.isBlank() ? String.valueOf(DatumBounds.DEFAULTS.maxBytes())
                        : bytes.trim(), 1, 65_536, observer + "datum.max-bytes"),
                (int) bounded(depth == null || depth.isBlank() ? String.valueOf(DatumBounds.DEFAULTS.maxDepth())
                        : depth.trim(), 1, 64, observer + "datum.max-depth"));
    }

    /** An observer this ledger reads and this ledger must describe the same domain and vault set. */
    private void checkObserver(Map<String, String> all, String observerId, String type) {
        String observer = "observers." + observerId + ".";
        if (!all.containsKey(observer + "type")) return;
        if (!type.equals(all.get(observer + "type").trim())) {
            throw new IllegalArgumentException(observer + "type must be " + type);
        }
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("domain.address-network-id", String.valueOf(addressNetworkId));
        expected.put("domain.network-magic", String.valueOf(networkMagic));
        expected.put("domain.chain-id", chainId);
        expected.put("domain.genesis-id", genesisId.hex());
        expected.put("domain.application-id", applicationId);
        expected.put("domain.profile-id", profileId);
        expected.put("domain.profile-version", String.valueOf(profileVersion));
        // The observer's depth is part of its consensus identity; it must be the depth this ledger enforces.
        expected.put("min-stability-depth", String.valueOf(minStabilityDepth));
        // ADR-061 D6: the wiring observer pins only the deployment's params policy, never the vaults or the wiring.
        boolean wiring = type.equals(WIRING_OBSERVER_TYPE);
        // ADR-059 D8g: the forced-withdrawal observer pins the domain and depth, never the vaults.
        boolean vaultless = wiring || type.equals(FORCED_OBSERVER_TYPE);
        if (wiring) {
            // r5: the wiring observer reports the outputs of exactly this domain's deployment.
            cip113ParamsPolicy().ifPresent(policy -> expected.put("params-policy", HexFormat.of().formatHex(policy)));
        }
        for (int index = 0; !vaultless && index < vaults.size(); index++) {
            PaymentsRecords.RegistryEntryV1 vault = vaults.get(index);
            expected.put("vaults." + index + ".asset", vault.asset().toString());
            expected.put("vaults." + index + ".script-hash", HexFormat.of().formatHex(vault.scriptHash()));
            expected.put("vaults." + index + ".address", vault.vaultAddress());
            String v = "vaults." + index + ".";
            String c = v + "cip113.";
            vault.custody().ifPresent(custody -> {
                // ADR-061 D3: the observers pin the same custody: deployment, e and backend.
                expected.put(v + "custody", "cip113");
                expected.put(c + "plb-hash", HexFormat.of().formatHex(custody.plbHash()));
                expected.put(c + "exit-delegate-hash", HexFormat.of().formatHex(custody.exitDelegateHash()));
                if (type.equals(OBSERVER_TYPE)) {
                    expected.put(c + "params-policy", HexFormat.of().formatHex(custody.paramsPolicy()));
                }
                expected.put("programmable-backend", custody.backend());
            });
        }
        // ADR-065 D5: the deposit and payout observers pin the same open vault.
        boolean openPinned = type.equals(OBSERVER_TYPE) || type.equals(PAYOUT_OBSERVER_TYPE)
                || type.equals(SHARD_BOOTSTRAP_OBSERVER_TYPE);
        openVault.filter(open -> openPinned).ifPresent(open -> {
            expected.put("open-vault.script-hash", HexFormat.of().formatHex(open.scriptHash()));
            expected.put("open-vault.address", open.address());
            expected.put("open-vault.shard-policy", HexFormat.of().formatHex(open.shardPolicy()));
            expected.put("open-vault.shard-address", open.shardAddress());
            expected.put("open-vault.backend", open.backend());
        });
        Map<String, String> defaults = Map.of("domain.application-id", "asset-payments",
                "domain.profile-id", "anchored-claim-vault-v1", "domain.profile-version", "1",
                "min-stability-depth", "1", "programmable-backend", "julc",
                "open-vault.backend", DEFAULT_OPEN_VAULT_BACKEND);
        expected.forEach((key, value) -> {
            String actual = all.get(observer + key);
            actual = actual == null || actual.isBlank() ? defaults.get(key) : actual.trim();
            if (!value.equals(actual)) {
                throw new IllegalArgumentException(observer + key + " differs from " + PREFIX + key);
            }
        });
        if (!vaultless && all.containsKey(observer + "vaults." + vaults.size() + ".asset")) {
            throw new IllegalArgumentException(observer + "vaults lists more vaults than the ledger registry");
        }
    }

    static AssetId asset(String value, String field) {
        if ("lovelace".equals(value)) return AssetId.ADA;
        int dot = value.indexOf('.');
        if (dot != 56 || !value.equals(value.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(field + " must be lovelace or <policy hex>.<asset name hex>");
        }
        try {
            return AssetId.of(HexFormat.of().parseHex(value.substring(0, dot)),
                    HexFormat.of().parseHex(value.substring(dot + 1)));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(field + ": " + invalid.getMessage(), invalid);
        }
    }

    private static String required(Map<String, String> settings, String key) {
        String value = settings.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(PREFIX + key + " is required");
        return value.trim();
    }

    private static String optional(Map<String, String> settings, String key, String fallback) {
        String value = settings.get(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static long bounded(String value, long min, long max, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < min || parsed > max) throw new IllegalArgumentException(PREFIX + field + " is out of range");
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(PREFIX + field + " must be an integer", invalid);
        }
    }

    private static byte[] hex(String value, int bytes, String field) {
        if (value.length() != bytes * 2 || !value.equals(value.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(PREFIX + field + " must be " + bytes + "-byte lowercase hex");
        }
        try {
            return HexFormat.of().parseHex(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(PREFIX + field + " must be " + bytes + "-byte lowercase hex", invalid);
        }
    }
}
