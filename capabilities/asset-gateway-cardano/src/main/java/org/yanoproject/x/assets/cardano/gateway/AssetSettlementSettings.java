package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.Address;
import org.yanoproject.x.assets.cardano.support.VaultAddresses;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedVaultScripts;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.EscapeHatchScripts;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.EscapeHatchParameters;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.bounded;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.hex;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.optional;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.required;

/**
 * The node-local settings of the {@code asset-settlement} executor (ADR-059 D9), read from
 * {@code effects.executors.asset-settlement.*}. They are not consensus settings: they say how this node builds,
 * co-signs and submits. The vault and anchor pins must equal the scripts' parameters, or the built transactions fail
 * on L1 and the members' body checks refuse them.
 *
 * <pre>
 * domain.*, shard-backend, vaults.N.{asset, script-hash, address, shard-policy-id, shard-script-hash, shard-address,
 *                                   shard-seed}
 *                                   as for asset-vault-payout-v1 (one executor serves every vault, D8h §7); the
 *                                   shard-backend must be the payout observer's
 * vaults.N.script-ref               txhash#index of the output carrying the vault reference script
 * vaults.N.shard-script-ref         txhash#index of the output carrying the shard reference script
 *                                   (ADR-072 D5: node-local and optional; they exist only after gateway deploy, and
 *                                   gateway verify or gateway role writes them. Every vault has both or none; without
 *                                   them the node co-signs, reconciles and guards the forced inbox, and the owner and
 *                                   an exit relayer, which build with them, refuse to start)
 * anchor.*                          as for asset-anchor-v1 (the pinned anchor identity, D8b)
 * exit-mode.policy-id, exit-mode.script-hash
 * continuation-floor                the vault profile's continuationFloor (lovelace)
 * max-settle-batch (16), max-exit-batch (8), max-pause-ms (604800000, within [72 h, 30 d], the scripts' bounds)
 * component-id                      ADR-066 D8: the chain's asset-payments component id when the ledger runs as a
 *                                   component of a composite chain, absent when it is the chain's state machine; the
 *                                   scripts' key prefixes and the ledger's query paths follow from it
 *                                   ({@link ProofKeyLayout}), and it must be the genesis' machines.asset-payments.
 *                                   component-id
 * owner (false)                     exactly one node per chain builds and submits (single-owner pinning)
 * round-timeout-ms (30000)          the fail-closed co-sign round timeout
 * slot.zero-time-ms, slot.zero-slot, slot.length-ms    the L1 slot clock: the owner's validity intervals, and every
 *                                   member's bound on the intervals it signs (D8h §1 step 0); every member's clock
 *                                   must be within about 5 minutes of the owner's, or it refuses honest bodies
 *                                   (reported as an l1-tip-bound refusal)
 * fee-wallet.key-file               owner only: a file holding the 32-byte Ed25519 seed (hex) of the fee wallet
 * validity-window-slots (600)       owner and relayer: the validity window of every Settle, Accept and relayed Exit,
 *                                   at most 10 minutes of slots; a pending transaction holds its inputs until the
 *                                   node's applied L1 tip is past its TTL
 * pending-ttl-file                  owner and relayer, optional: the base path of a node-local file (put it under the
 *                                   node's data directory), suffixed .<chain id>.<fee wallet key hash, 4 bytes hex>,
 *                                   holding the latest TTL slot this chain and wallet submitted; a restart builds
 *                                   nothing until the L1 view is past it. Without a valid file a restart waits the
 *                                   longest permitted window (10 minutes) plus 2 minutes, and until the applied tip is
 *                                   past its start slot plus 10 minutes
 * max-vault-inputs (8)              owner and relayer: vault inputs per Settle or relayed Exit
 * max-supplement-per-payout (0)     owner only: the most lovelace the fee wallet adds to one payout's min-UTxO (D11);
 *                                   a claim needing more is left out of the co-signed batch and stays RESERVED for
 *                                   Exit, where the relayer or the user supplements it
 * stability-window-ms (600000)      owner and relayer: an upper bound on the time from an L1 inclusion to its
 *                                   committed observation (the chain's l1.stability-depth in L1 time, plus finality):
 *                                   a Settle's payout observation, and a deposit's credit
 * inclusion-timeout-ms (900000)     owner only: how long a submitted Settle may take to be confirmed by the payout
 *                                   observer; must exceed stability-window-ms
 * accept.interval-ms (60000)        owner and relayer: how often the owner batches CREDITED-but-unaccepted deposits
 *                                   into an Accept (D8f), and a relaying non-owner into a proved Accept; 0 disables
 *                                   it
 * accept.max-batch (16), accept.max-proved-batch (12)   deposits per co-signed and per proved Accept, at most the
 *                                   builder's caps
 * accept.relayer-delay-ms           a relaying non-owner only: it proves an Accept only of deposits that could have
 *   (3 x accept.interval-ms)        been credited at least this long ago (L1 output time plus stability-window-ms),
 *                                   so it does not race a healthy owner
 * exit-relayer.enabled (false)      relay EXIT_ELIGIBLE claims as proof Exits (D9), permissionless; the owner relays
 *                                   with its own fee wallet and assembly, any other node with its own wallet
 * exit-relayer.interval-ms (60000)  how often the relayer looks for eligible claims
 * exit-relayer.fee-wallet.key-file  a relaying non-owner only: the 32-byte Ed25519 seed (hex) of its fee wallet
 * reconciliation.interval-ms        every node: how often it reconciles each vault's L1 custody with the committed
 *   (300000)                        liabilities (D15), read-only; 0 disables it; at least 1000 otherwise
 * reconciliation.report-file        optional: a node-local file (put it under the node's data directory) that each
 *                                   pass replaces with the full report as JSON
 * reconciliation.max-address-outputs the per-address safety cap of a pass's pinned L1 read: an address holding more
 *   (100000)                         outputs is UNAVAILABLE rather than holding L1 apply longer (ADR-065 Q48); the
 *                                    host listing's own bound (100000 in Yano 0.1.0-pre20) applies too
 * forced-inbox.policy-id            ADR-059 D8g: the ForcedInboxValidator hash; with it the node derives the inbox
 *                                   and the exit-mode thread validator at startup and refuses to start unless they are
 *                                   this pin and exit-mode.script-hash (required on a chain with a forced inbox)
 * heartbeat-timeout-ms, forced-deadline-ms (259200000 each),
 * max-mint-window-ms (600000)       the thread's and the inbox's other parameters, as the scripts take them
 * </pre>
 *
 * <p><b>The open vault (ADR-065).</b> One executor scope serves every lane of the genesis open vault (D12); its lanes
 * are read from the committed registry, never from settings:
 * <pre>
 * open-vault.script-hash, open-vault.address, open-vault.shard-policy, open-vault.shard-address,
 * open-vault.shard-seed, open-vault.backend
 *                                   as for the payout observer (the genesis pins)
 * open-vault.exit-delegate-hash     56 hex: the exit delegate e (D14) the open vault takes as its last parameter
 * open-vault.continuation-floor     the genesis open-vault.continuation-floor, the open vault's continuationFloor
 * open-vault.script-ref, open-vault.shard-script-ref, open-vault.exit-delegate-script-ref
 *                                   txhash#index of the outputs carrying the three reference scripts (all or none,
 *                                   as the dedicated vaults' references)
 * </pre>
 * At startup the selected backend's {@code e} and open vault for these parameters must equal the pins and each be
 * below the 15,500-byte size guard (C3); otherwise startup fails.
 *
 * <p><b>CIP-113 vaults (ADR-061).</b> A vault with {@code vaults.N.custody = cip113} also takes, beside the payout
 * observer's {@code cip113.plb-hash}, {@code cip113.exit-delegate-hash} and {@code programmable-backend}:
 * <pre>
 * vaults.N.cip113.params-policy          56 hex: the deployment's params policy
 * vaults.N.cip113.registry-node-policy   56 hex: the deployment's registry node policy
 * vaults.N.cip113.max-inline-datum-bytes the deployment's bound (1024)
 * vaults.N.cip113.params-address         bech32: where the live protocol-params UTxO sits
 * vaults.N.cip113.registry-address       bech32: where the registry nodes sit
 * vaults.N.cip113.reference-scripts      comma-separated txhash#index of the reference scripts a vault transaction
 *                                        runs besides h and the shard (PLB, the dispatcher, the transfer delegate,
 *                                        the hook)
 * vaults.N.cip113.substandard            the asset's substandard, whose adapter builds the hook redeemer
 *                                        ({@code yano-x-test} in this release)
 * </pre>
 * At startup the selected backend's {@code h} and {@code e} for the vault's parameters (the domain, the asset, the
 * anchor, the shard policy, the exit-mode thread, the key prefixes, the profile and the deployment) must equal the
 * pinned {@code script-hash} and {@code cip113.exit-delegate-hash} ({@code ProgrammableBackend.requireDerived}), and
 * {@code max-settle-batch} and {@code max-exit-batch} must fit the continuation's id cap (D4, V16: 29 at 1,024 bytes),
 * or startup fails.
 */
record AssetSettlementSettings(AssetVaultShardSettings vaults, List<VaultPins> pins, Map<Hash32, ScriptRefs> scriptRefs,
                               boolean owner, Duration roundTimeout, Optional<byte[]> feeWalletSeed,
                               SlotClock slots, long validityWindowSlots, int maxVaultInputs,
                               Duration inclusionTimeout, BigInteger maxSupplementPerPayout,
                               Duration stabilityWindow, Tasks tasks, Optional<Path> pendingTtlFile,
                               Optional<OpenVault> openVault, ProofKeyLayout layout) {
    /**
     * ADR-065: the open vault this executor serves (one scope for every lane, D12): its pins, from which every lane's
     * are derived at runtime from the committed registry, and its reference scripts.
     */
    record OpenVault(OpenVaultPins pins, Optional<OpenRefs> refs) {
    }

    /** The reference-script outputs of the open vault: the vault, its shard and its exit delegate {@code e}. */
    record OpenRefs(ResolvedOutput.Outpoint vault, ResolvedOutput.Outpoint shard, ResolvedOutput.Outpoint delegate) {
        ScriptRefs payout() {
            return new ScriptRefs(vault, shard);
        }
    }

    /** The open-vault keys of {@code effects.executors.asset-settlement} (ADR-065). */
    static final Set<String> OPEN_VAULT_KEYS = Set.of("script-hash", "address", "shard-policy", "shard-address",
            "shard-seed", "backend", "exit-delegate-hash", "continuation-floor", "script-ref", "shard-script-ref",
            "exit-delegate-script-ref");

    /**
     * The validity window bound of every node that builds (the owner and a relayer): the members accept a TTL up to 10
     * minutes plus clock skew past their tip, and holds and the startup grace last one window.
     */
    static final long MAX_VALIDITY_WINDOW_MS = 600_000;

    private static final Set<String> VAULT_EXTRAS = Set.of("script-ref", "shard-script-ref", "cip113.params-policy",
            "cip113.registry-node-policy", "cip113.max-inline-datum-bytes", "cip113.params-address",
            "cip113.registry-address", "cip113.reference-scripts", "cip113.substandard");
    /** The custody scripts' exit delay bounds (ADR-059 D8e), fixed parameters of a CIP-113 vault's h and e. */
    static final long EXIT_DELAY_FLOOR_MS = 6L * 3_600_000;
    static final long EXIT_DELAY_CEILING_MS = 30L * 24 * 3_600_000;
    /** The vault scripts' bounds on their {@code maxPauseMs} parameter (V3): [72 h, 30 d]. */
    static final long MIN_MAX_PAUSE_MS = 72L * 3_600_000;
    static final long MAX_MAX_PAUSE_MS = 30L * 24 * 3_600_000;

    /**
     * The periodic tasks: the owner's {@code Accept} batching (D8f) and the permissionless exit relayer (D9).
     *
     * @param acceptIntervalMs  the {@code Accept} pace, 0 when disabled (the owner, or a relaying non-owner's proved
     *                          {@code Accept})
     * @param relayerSeed       a relaying non-owner's own fee-wallet seed; the owner relays with its fee wallet
     * @param relayerAcceptDelayMs how old a deposit's L1 output must be before a relaying non-owner proves it
     * @param reconciliationIntervalMs the reconciliation pace (D15), 0 when disabled
     * @param reconciliationReport     where each reconciliation pass writes its JSON report, if anywhere
     */
    record Tasks(long acceptIntervalMs, int acceptBatch, int acceptProvedBatch, boolean exitRelayer,
                 long exitRelayIntervalMs, Optional<byte[]> relayerSeed, long relayerAcceptDelayMs,
                 long reconciliationIntervalMs, Optional<Path> reconciliationReport,
                 long reconciliationMaxAddressOutputs) {
    }

    /** The reference-script outputs of one vault. */
    record ScriptRefs(ResolvedOutput.Outpoint vault, ResolvedOutput.Outpoint shard) {
    }

    /** The L1 slot clock: wall-clock time to slot, for validity intervals. */
    record SlotClock(long zeroTimeMs, long zeroSlot, long slotLengthMs) {
        long slotAt(long timeMs) {
            return zeroSlot + Math.max(0, timeMs - zeroTimeMs) / slotLengthMs;
        }

        long timeOf(long slot) {
            return zeroTimeMs + (slot - zeroSlot) * slotLengthMs;
        }
    }

    /** The forced-inbox keys (ADR-059 D8g): with {@code forced-inbox.policy-id}, the escape hatch is derived. */
    static final String FORCED_INBOX = "forced-inbox.policy-id";

    /**
     * ADR-059 D8g (FW1): with {@code forced-inbox.policy-id} the node derives the forced inbox and the exit-mode thread
     * validator from the domain, the pinned anchor, the exit-mode policy, {@code heartbeat-timeout-ms},
     * {@code forced-deadline-ms}, {@code max-pause-ms}, the layout's forced key prefix and status key (ADR-066 D8)
     * and {@code max-mint-window-ms} (600000), and refuses to start unless they are the
     * pinned inbox policy and {@code exit-mode.script-hash}: the timeouts and the key prefix the ledger validates are
     * then the ones the scripts enforce. A chain with a forced inbox requires these keys on every node that settles
     * (the payments ledger checks they equal its genesis values).
     */
    private static void requireEscapeHatch(Map<String, String> config, Hash32 domainId, VaultPins.Anchor anchor,
                                           byte[] exitPolicy, byte[] exitHash, long maxPause, ProofKeyLayout layout) {
        String inbox = config.get(FORCED_INBOX);
        if (inbox == null || inbox.isBlank()) {
            for (String key : List.of("heartbeat-timeout-ms", "forced-deadline-ms", "max-mint-window-ms")) {
                if (config.containsKey(key)) throw new IllegalArgumentException(key + " needs " + FORCED_INBOX);
            }
            return;
        }
        String fallback = String.valueOf(EscapeHatchParameters.DEFAULT_TIMEOUT_MS);
        EscapeHatchScripts.Parameters parameters = new EscapeHatchScripts.Parameters(domainId, anchor, exitPolicy,
                hex(inbox.trim(), 28, FORCED_INBOX),
                bounded(optional(config, "heartbeat-timeout-ms", fallback), 0, Long.MAX_VALUE / 4,
                        "heartbeat-timeout-ms"),
                bounded(optional(config, "forced-deadline-ms", fallback), 0, Long.MAX_VALUE / 4, "forced-deadline-ms"),
                maxPause, layout.forcedKeyPrefix(), layout.domainStatusKey(), bounded(optional(config, "max-mint-window-ms", "600000"), 1, 86_400_000L,
                "max-mint-window-ms"));
        EscapeHatchScripts.requireDerived(parameters, exitHash);
    }

    static AssetSettlementSettings parse(Map<String, String> config) {
        Map<String, String> shardSettings = new LinkedHashMap<>();
        Map<String, String> anchorSettings = new LinkedHashMap<>();
        Map<Integer, Map<String, String>> extras = new LinkedHashMap<>();
        Map<String, String> openSettings = new LinkedHashMap<>();
        config.forEach((key, value) -> {
            if (key.startsWith("open-vault.")) {
                openSettings.put(key.substring("open-vault.".length()), value);
            } else if (key.startsWith("domain.") || key.equals(AssetVaultShardSettings.SHARD_BACKEND)
                    || key.equals(AssetVaultShardSettings.PROGRAMMABLE_BACKEND)) {
                shardSettings.put(key, value);
            } else if (key.startsWith("anchor.")) {
                anchorSettings.put(key, value);
            } else if (key.startsWith("vaults.")) {
                String rest = key.substring("vaults.".length());
                int dot = rest.indexOf('.');
                if (dot > 0 && VAULT_EXTRAS.contains(rest.substring(dot + 1))) {
                    extras.computeIfAbsent(Integer.parseInt(rest.substring(0, dot)), ignored -> new LinkedHashMap<>())
                            .put(rest.substring(dot + 1), value);
                } else {
                    shardSettings.put(key, value);
                }
            }
        });
        AssetVaultShardSettings vaults = AssetVaultShardSettings.parse(shardSettings);
        AssetAnchorSettings anchor = AssetAnchorSettings.parse(anchorSettings);
        byte[] exitPolicy = hex(required(config, "exit-mode.policy-id"), 28, "exit-mode.policy-id");
        byte[] exitHash = hex(required(config, "exit-mode.script-hash"), 28, "exit-mode.script-hash");
        BigInteger floor = BigInteger.valueOf(bounded(required(config, "continuation-floor"), 1, 1_000_000_000_000L,
                "continuation-floor"));
        int maxSettle = (int) bounded(optional(config, "max-settle-batch", "16"), 1, 64, "max-settle-batch");
        int maxExit = (int) bounded(optional(config, "max-exit-batch", "8"), 1, 64, "max-exit-batch");
        // The vault scripts accept a status proof only while maxPauseMs is within [72 h, 30 d] (and their exit delay
        // bounds within [6 h, 30 d]): a parameter outside disables the NORMAL permissionless Exit, so refuse it here.
        long maxPause = bounded(optional(config, "max-pause-ms", "604800000"), MIN_MAX_PAUSE_MS, MAX_MAX_PAUSE_MS,
                "max-pause-ms");
        ProofKeyLayout layout = layout(config);
        byte[] claimPrefix = layout.claimKeyPrefix();
        byte[] depositPrefix = layout.depositKeyPrefix();
        byte[] statusKey = layout.domainStatusKey();
        byte[] exitPrefix = layout.exitKeyPrefix();
        VaultPins.Anchor pinnedAnchor = pinnedAnchor(anchor);
        requireEscapeHatch(config, vaults.domain().domainId(), pinnedAnchor, exitPolicy, exitHash, maxPause, layout);
        List<VaultPins> pins = new ArrayList<>();
        Map<Hash32, ScriptRefs> refs = new LinkedHashMap<>();
        int network = vaults.domain().addressNetworkId();
        for (AssetVaultShardSettings.Vault vault : vaults.vaults()) {
            Map<String, String> extra = extras.getOrDefault(vault.index(), Map.of());
            String prefix = "vaults." + vault.index() + ".";
            Optional<VaultPins.Programmable> programmable = Optional.empty();
            if (vault.programmable()) {
                ProgrammableVaultTxAssembler.Deployment deployment = new ProgrammableVaultTxAssembler.Deployment(
                        vault.plbHash().orElseThrow(), hex(required(extra, "cip113.params-policy"), 28,
                        prefix + "cip113.params-policy"), hex(required(extra, "cip113.registry-node-policy"), 28,
                        prefix + "cip113.registry-node-policy"), network,
                        (int) bounded(optional(extra, "cip113.max-inline-datum-bytes", "1024"), 40, 65_536,
                                prefix + "cip113.max-inline-datum-bytes"));
                ProgrammableBackend.Parameters parameters = new ProgrammableBackend.Parameters(
                        vaults.domain().domainId(), vault.asset(), 0, network, pinnedAnchor, vault.shardPolicyId(),
                        exitPolicy, exitHash, claimPrefix, depositPrefix, exitPrefix, statusKey, maxSettle, maxExit,
                        floor, EXIT_DELAY_FLOOR_MS, EXIT_DELAY_CEILING_MS, maxPause, deployment.plbHash(),
                        deployment.maxInlineDatumBytes());
                // D3: the selected backend's h and e for these parameters must be the pinned ones.
                try {
                    vaults.programmableBackend().requireDerived(parameters, vault.scriptHash(),
                            vault.exitDelegateHash().orElseThrow());
                } catch (IllegalArgumentException mismatch) {
                    throw new IllegalArgumentException(prefix + mismatch.getMessage()
                            + " (check programmable-backend and the vault's parameters)", mismatch);
                }
                // D4, V16: every continuation the profile's batches create fits the id cap.
                if (maxSettle > parameters.maxContinuationIds() || maxExit > parameters.maxContinuationIds()) {
                    throw new IllegalArgumentException(prefix + "max-settle-batch and max-exit-batch must be at most "
                            + parameters.maxContinuationIds() + ", the continuation id cap of a CIP-113 vault (D4)");
                }
                List<ResolvedOutput.Outpoint> scripts = new ArrayList<>();
                for (String ref : required(extra, "cip113.reference-scripts").split(",")) {
                    if (!ref.isBlank()) scripts.add(outpoint(ref.trim(), prefix + "cip113.reference-scripts"));
                }
                programmable = Optional.of(new VaultPins.Programmable(deployment,
                        vault.exitDelegateHash().orElseThrow(), vaults.programmableBackend(),
                        new Address(required(extra, "cip113.params-address")).getBytes(),
                        new Address(required(extra, "cip113.registry-address")).getBytes(), scripts,
                        required(extra, "cip113.substandard")));
            } else {
                for (String key : extra.keySet()) {
                    if (key.startsWith("cip113.")) {
                        throw new IllegalArgumentException(prefix + key + " needs " + prefix + "custody = cip113");
                    }
                }
                // ADR-066 D8 (Codex N3): the pinned dedicated vault must be the one its parameters and this key layout
                // derive, as the exit app checks; a composite's vault has its own script hash.
                try {
                    DedicatedVaultScripts.requireDerived(new DedicatedVaultScripts.Parameters(
                            vaults.domain().domainId(), vault.asset(), network, pinnedAnchor, vault.shardPolicyId(),
                            exitPolicy, exitHash, claimPrefix, depositPrefix, exitPrefix, statusKey, maxSettle, maxExit,
                            floor, EXIT_DELAY_FLOOR_MS, EXIT_DELAY_CEILING_MS, maxPause), vault.scriptHash());
                } catch (IllegalArgumentException mismatch) {
                    throw new IllegalArgumentException(prefix + mismatch.getMessage()
                            + " (check component-id and the vault's parameters)", mismatch);
                }
            }
            pins.add(new VaultPins(vault.vaultId(), vault.asset(), network, vault.scriptHash(),
                    L1Tx.addressBytes(vault.address()), vault.shardPolicyId(), vault.shardScriptHash(),
                    new Address(vault.shardAddress()).getBytes(), vault.shardSeed(), pinnedAnchor, exitPolicy,
                    exitHash, claimPrefix,
                    depositPrefix, statusKey, floor, maxSettle, maxExit, maxPause, vaults.shardBackend(),
                    programmable));
            if (extra.containsKey("script-ref") || extra.containsKey("shard-script-ref")) {
                if (!extra.containsKey("script-ref") || !extra.containsKey("shard-script-ref")) {
                    throw new IllegalArgumentException(prefix + (extra.containsKey("script-ref") ? "shard-script-ref"
                            : "script-ref") + " is required with " + prefix + (extra.containsKey("script-ref")
                            ? "script-ref" : "shard-script-ref"));
                }
                refs.put(vault.vaultId(), new ScriptRefs(outpoint(extra.get("script-ref"), prefix + "script-ref"),
                        outpoint(extra.get("shard-script-ref"), prefix + "shard-script-ref")));
            }
        }
        for (Integer index : extras.keySet()) {
            if (index < 0 || index >= vaults.vaults().size()) throw new IllegalArgumentException("vaults." + index);
        }
        boolean owner = Boolean.parseBoolean(optional(config, "owner", "false"));
        Optional<byte[]> seed = owner ? Optional.of(readSeed(required(config, "fee-wallet.key-file")))
                : Optional.empty();
        // Every member bounds the validity interval it signs by its own L1 time, so every node needs the clock.
        SlotClock slots = new SlotClock(
                bounded(required(config, "slot.zero-time-ms"), 0, Long.MAX_VALUE / 4, "slot.zero-time-ms"),
                bounded(required(config, "slot.zero-slot"), 0, Long.MAX_VALUE / 4, "slot.zero-slot"),
                bounded(required(config, "slot.length-ms"), 1, 3_600_000, "slot.length-ms"));
        long window = bounded(optional(config, "validity-window-slots", "600"), 10, 86_400, "validity-window-slots");
        boolean relayer = Boolean.parseBoolean(optional(config, "exit-relayer.enabled", "false"));
        // Only the owner and a relayer build: the owner's window must fit what members sign, and every builder's
        // holds last one window, so a pending transaction holds its inputs briefly.
        if ((owner || relayer) && window * slots.slotLengthMs() > MAX_VALIDITY_WINDOW_MS) {
            throw new IllegalArgumentException("validity-window-slots spans more than " + MAX_VALIDITY_WINDOW_MS
                    + " ms, past what members sign");
        }
        Duration inclusion = Duration.ofMillis(bounded(optional(config, "inclusion-timeout-ms", "900000"), 1_000,
                86_400_000L, "inclusion-timeout-ms"));
        Duration stability = Duration.ofMillis(bounded(optional(config, "stability-window-ms", "600000"), 0,
                86_400_000L, "stability-window-ms"));
        if (inclusion.compareTo(stability) <= 0) {
            // A Settle is confirmed only by its committed payout observation, which comes a stability depth after
            // inclusion; a shorter timeout would re-batch claims a stable payout already paid.
            throw new IllegalArgumentException("inclusion-timeout-ms must exceed stability-window-ms");
        }
        Optional<String> relayerKey = Optional.ofNullable(config.get("exit-relayer.fee-wallet.key-file"))
                .filter(value -> !value.isBlank());
        if (owner && relayerKey.isPresent()) {
            throw new IllegalArgumentException("the owner relays with fee-wallet.key-file; remove"
                    + " exit-relayer.fee-wallet.key-file");
        }
        Optional<byte[]> relayerSeed = !owner && relayer
                ? Optional.of(readSeed(relayerKey.orElseThrow(() -> new IllegalArgumentException(
                "a relaying non-owner needs exit-relayer.fee-wallet.key-file"))))
                : Optional.empty();
        long acceptInterval = owner || relayer
                ? bounded(optional(config, "accept.interval-ms", "60000"), 0, 86_400_000L, "accept.interval-ms") : 0;
        Tasks tasks = new Tasks(acceptInterval,
                (int) bounded(optional(config, "accept.max-batch", "16"), 1, AcceptTxBuilder.MAX_COSIGNED,
                        "accept.max-batch"),
                (int) bounded(optional(config, "accept.max-proved-batch", "12"), 1, AcceptTxBuilder.MAX_PROVED,
                        "accept.max-proved-batch"),
                relayer,
                bounded(optional(config, "exit-relayer.interval-ms", "60000"), 1_000, 86_400_000L,
                        "exit-relayer.interval-ms"),
                relayerSeed,
                bounded(optional(config, "accept.relayer-delay-ms", Long.toString(3 * acceptInterval)), 0,
                        7 * 86_400_000L, "accept.relayer-delay-ms"),
                reconciliationInterval(config),
                Optional.ofNullable(config.get("reconciliation.report-file")).map(String::trim)
                        .filter(value -> !value.isEmpty()).map(Path::of),
                bounded(optional(config, "reconciliation.max-address-outputs",
                        Long.toString(NodeL1View.DEFAULT_MAX_ADDRESS_OUTPUTS)), 1, 100_000_000L,
                        "reconciliation.max-address-outputs"));
        Optional<Path> ttlFile = Optional.ofNullable(config.get("pending-ttl-file")).map(String::trim)
                .filter(value -> !value.isEmpty()).map(Path::of);
        Optional<OpenVault> open = openVault(openSettings, vaults, pinnedAnchor, exitPolicy, exitHash, claimPrefix,
                depositPrefix, exitPrefix, statusKey, maxSettle, maxExit, maxPause, pins);
        // ADR-072 D5: the reference-script outpoints are node-local and come after deploy, all of them or none.
        int referencedVaults = refs.size() + (open.isPresent() && open.get().refs().isPresent() ? 1 : 0);
        int allVaults = vaults.vaults().size() + (open.isPresent() ? 1 : 0);
        if (referencedVaults != 0 && referencedVaults != allVaults) {
            throw new IllegalArgumentException("set the reference-script outpoints of every vault or of none"
                    + " (gateway verify and gateway role write them all)");
        }
        boolean referenced = referencedVaults == allVaults;
        if ((owner || relayer) && !referenced) {
            throw new IllegalArgumentException("the owner and an exit relayer build with the vaults' reference"
                    + " scripts: run gateway verify, which writes their outpoints, before taking the role");
        }
        return new AssetSettlementSettings(vaults, pins, refs, owner,
                Duration.ofMillis(bounded(optional(config, "round-timeout-ms", "30000"), 100, 600_000,
                        "round-timeout-ms")), seed, slots, window,
                (int) bounded(optional(config, "max-vault-inputs", "8"), 1, 32, "max-vault-inputs"),
                inclusion,
                BigInteger.valueOf(bounded(optional(config, "max-supplement-per-payout", "0"), 0, 100_000_000L,
                        "max-supplement-per-payout")),
                stability, tasks, ttlFile, open, layout);
    }

    /**
     * The settings that named the key prefixes one by one before ADR-066 D8 derived them from the component id, in the
     * order claim, deposit, exit, forced, status.
     */
    static final List<String> REMOVED_PREFIX_KEYS = List.of("claim-key-prefix", "deposit-key-prefix",
            "exit-key-prefix", "forced-key-prefix", "domain-status-key");

    /**
     * ADR-066 D8 item 3: the scripts' key prefixes and the ledger's query paths, standalone without
     * {@code component-id}, the component's with it. A prefix is never configured on its own: it could only disagree
     * with the ledger and the scripts.
     */
    static ProofKeyLayout layout(Map<String, String> config) {
        String component = config.get("component-id");
        ProofKeyLayout layout;
        if (component == null) {
            layout = ProofKeyLayout.standalone();
        } else {
            try {
                layout = ProofKeyLayout.composite(component.trim());
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("component-id: " + invalid.getMessage(), invalid);
            }
        }
        // Codex N17: an explicit legacy prefix that names exactly the derived bytes (as text or as hex) is accepted;
        // only a value that disagrees with the ledger and the scripts is refused.
        List<byte[]> derived = List.of(layout.claimKeyPrefix(), layout.depositKeyPrefix(), layout.exitKeyPrefix(),
                layout.forcedKeyPrefix(), layout.domainStatusKey());
        for (int index = 0; index < REMOVED_PREFIX_KEYS.size(); index++) {
            String key = REMOVED_PREFIX_KEYS.get(index);
            String value = config.get(key);
            if (value == null) continue;
            byte[] expected = derived.get(index);
            String trimmed = value.trim();
            boolean same = trimmed.equals(new String(expected, StandardCharsets.ISO_8859_1))
                    && Arrays.equals(trimmed.getBytes(StandardCharsets.ISO_8859_1), expected)
                    || trimmed.equalsIgnoreCase(HexFormat.of().formatHex(expected));
            if (!same) {
                throw new IllegalArgumentException(key + " differs from the key layout's derived value: the key"
                        + " prefixes follow from component-id (ADR-066 D8)");
            }
        }
        return layout;
    }

    /**
     * ADR-065 C3 (node startup): the open vault's pins, checked against the scripts. The selected backend's exit
     * delegate and open vault for the open vault's parameters (the domain, the pinned anchor, its shard policy, the
     * exit-mode thread, the key prefixes, the batch caps, {@code open-vault.continuation-floor} and the exit-delay
     * bounds) must be the pinned {@code open-vault.exit-delegate-hash} and {@code open-vault.script-hash}, each applied
     * script below the size guard, the address the script's enterprise address and the shard address the
     * {@code shard-backend}'s shard of it; otherwise startup fails.
     */
    private static Optional<OpenVault> openVault(Map<String, String> settings, AssetVaultShardSettings vaults,
                                                 VaultPins.Anchor anchor, byte[] exitPolicy, byte[] exitHash,
                                                 byte[] claimPrefix, byte[] depositPrefix, byte[] exitPrefix,
                                                 byte[] statusKey, int maxSettle, int maxExit, long maxPause,
                                                 List<VaultPins> dedicated) {
        if (settings.isEmpty()) return Optional.empty();
        for (String key : settings.keySet()) {
            if (!OPEN_VAULT_KEYS.contains(key)) throw new IllegalArgumentException("unknown setting open-vault." + key);
        }
        String o = "open-vault.";
        int network = vaults.domain().addressNetworkId();
        byte[] scriptHash = hex(requiredOpen(settings, "script-hash"), 28, o + "script-hash");
        byte[] delegateHash = hex(requiredOpen(settings, "exit-delegate-hash"), 28, o + "exit-delegate-hash");
        byte[] shardPolicy = hex(requiredOpen(settings, "shard-policy"), 28, o + "shard-policy");
        OpenVaultBackend backend = OpenVaultBackend.parse(settings.get("backend"));
        BigInteger floor = BigInteger.valueOf(bounded(requiredOpen(settings, "continuation-floor"), 1,
                1_000_000_000_000L, o + "continuation-floor"));
        OpenVaultBackend.Parameters parameters = new OpenVaultBackend.Parameters(vaults.domain().domainId(), network,
                anchor, shardPolicy, exitPolicy, exitHash, claimPrefix, depositPrefix, exitPrefix, statusKey,
                maxSettle, maxExit, floor, EXIT_DELAY_FLOOR_MS, EXIT_DELAY_CEILING_MS, maxPause);
        OpenVaultBackend.Scripts scripts;
        try {
            scripts = backend.requireDerived(parameters, scriptHash, delegateHash);
        } catch (IllegalArgumentException mismatch) {
            throw new IllegalArgumentException(mismatch.getMessage() + " (check open-vault.backend,"
                    + " open-vault.continuation-floor and the vault profile settings)", mismatch);
        }
        String address = VaultAddresses.requireEnterpriseScript(requiredOpen(settings, "address"), scriptHash, network);
        byte[] shardHash = shardPolicy; // the shard script is its own thread policy (carrier-token provenance)
        String shardAddress = VaultAddresses.requireEnterpriseScript(requiredOpen(settings, "shard-address"), shardHash,
                network);
        for (VaultPins pins : dedicated) {
            if (Arrays.equals(pins.vaultScriptHash(), scriptHash) || Arrays.equals(pins.shardPolicyId(), shardPolicy)) {
                throw new IllegalArgumentException("the open vault has its own script and shard policy (ADR-065 D1)");
            }
        }
        OpenVaultPins pins = new OpenVaultPins(new VaultPins.Open(vaults.domain().domainId(),
                scripts.exitDelegateHash(), backend), network, scriptHash, new Address(address).getBytes(),
                shardPolicy, shardHash, new Address(shardAddress).getBytes(),
                ShardBackend.parseSeed(requiredOpen(settings, "shard-seed"), o + "shard-seed"), anchor, exitPolicy,
                exitHash, claimPrefix, depositPrefix, exitPrefix, statusKey, floor, maxSettle, maxExit, maxPause,
                vaults.shardBackend());
        boolean referenced = settings.containsKey("script-ref") || settings.containsKey("shard-script-ref")
                || settings.containsKey("exit-delegate-script-ref");
        Optional<OpenRefs> refs = !referenced ? Optional.empty() : Optional.of(new OpenRefs(
                outpoint(requiredOpen(settings, "script-ref"), o + "script-ref"),
                outpoint(requiredOpen(settings, "shard-script-ref"), o + "shard-script-ref"),
                outpoint(requiredOpen(settings, "exit-delegate-script-ref"), o + "exit-delegate-script-ref")));
        return Optional.of(new OpenVault(pins, refs));
    }

    /** An {@code open-vault.*} setting, named in full when it is missing or blank (O12). */
    private static String requiredOpen(Map<String, String> settings, String key) {
        String value = settings.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("open-vault." + key + " is required");
        return value.trim();
    }

    /** The reference scripts of a vault: a dedicated vault's own, or the open vault's for any of its lanes. */
    ScriptRefs scriptRefs(VaultPins pins) {
        if (pins.openVault()) return openVault.orElseThrow().refs().orElseThrow().payout();
        return scriptRefs.get(pins.vaultId());
    }

    /** The pinned anchor identity of the vault scripts' parameters (D8b), from {@code anchor.*}. */
    static VaultPins.Anchor pinnedAnchor(AssetAnchorSettings anchor) {
        return new VaultPins.Anchor(anchor.threadPolicyId(), anchor.threadAssetName(), anchor.scriptHash(),
                anchor.genesisId(), anchor.applicationId().getBytes(StandardCharsets.UTF_8),
                anchor.commitmentProfile().getBytes(StandardCharsets.US_ASCII), anchor.formatFingerprint());
    }

    private static long reconciliationInterval(Map<String, String> config) {
        long interval = bounded(optional(config, "reconciliation.interval-ms", "300000"), 0, 86_400_000L,
                "reconciliation.interval-ms");
        if (interval > 0 && interval < 1_000) {
            throw new IllegalArgumentException("reconciliation.interval-ms is 0 (off) or at least 1000");
        }
        return interval;
    }

    Optional<VaultPins> vault(Hash32 vaultId) {
        return pins.stream().filter(pin -> pin.vaultId().equals(vaultId)).findFirst();
    }

    private static ResolvedOutput.Outpoint outpoint(String value, String field) {
        int hash = value.indexOf('#');
        if (hash != 64) throw new IllegalArgumentException(field + " must be <tx hash>#<index>");
        return new ResolvedOutput.Outpoint(Hash32.of(hex(value.substring(0, hash), 32, field)),
                (int) bounded(value.substring(hash + 1), 0, 65_535, field));
    }

    private static byte[] readSeed(String file) {
        try {
            String text = Files.readString(Path.of(file), StandardCharsets.US_ASCII).trim();
            return HexFormat.of().parseHex(text.length() == 64 ? text : "");
        } catch (Exception unreadable) {
            // The seed is a secret: never echo its content or parse error.
            throw new IllegalArgumentException("fee-wallet.key-file must hold a 32-byte hex Ed25519 seed");
        }
    }
}
