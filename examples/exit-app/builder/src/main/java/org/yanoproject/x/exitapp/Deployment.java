package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Cip113Wiring;
import org.yanoproject.x.assets.contracts.Cip113WiringClaimV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static org.yanoproject.x.exitapp.Codec.bech32;
import static org.yanoproject.x.exitapp.Codec.hash28;
import static org.yanoproject.x.exitapp.Codec.hash32;
import static org.yanoproject.x.exitapp.Codec.hex;

/**
 * The typed, checked form of an {@link ExitManifest}: the pins every support-module builder takes, built from the
 * manifest alone. {@link #of} checks every field (types, lengths, addresses against their script hashes and the
 * network, ids against the formulas they derive from, shard scripts against their templates) and reports every
 * problem at once; {@link ManifestDerivations} adds the checks that apply the vault and escape-hatch templates.
 */
public final class Deployment {
    /** The kinds of custody an exit can leave. */
    public enum VaultKind { DEDICATED, OPEN_LANE, CIP113 }

    /** One vault (or open-vault lane) an exit targets. */
    public record Target(VaultKind kind, int index, AssetId asset, VaultPins pins) {
        public Hash32 vaultId() {
            return pins.vaultId();
        }
    }

    public record Dedicated(int index, VaultPins pins, ResolvedOutput.Outpoint vaultRef,
                            ResolvedOutput.Outpoint shardRef) {
    }

    public record Open(OpenVaultPins pins, ResolvedOutput.Outpoint vaultRef, ResolvedOutput.Outpoint shardRef,
                       ResolvedOutput.Outpoint delegateRef, Map<Hash32, AssetId> lanes) {
    }

    /** @param delegateRef the exit delegate {@code e}'s reference script, if the manifest pins one */
    public record Cip113(int index, VaultPins pins, ResolvedOutput.Outpoint vaultRef,
                         ResolvedOutput.Outpoint shardRef, Optional<ResolvedOutput.Outpoint> delegateRef,
                         List<ResolvedOutput.Outpoint> deploymentRefs,
                         List<Cip113Wiring.ApprovedTuple> tuples, List<byte[]> hooks) {
    }

    /** The applied exit-mode and inbox validators a user transaction carries when no reference script is pinned. */
    public record EscapeScripts(Optional<PlutusV3Script> exitMode, Optional<PlutusV3Script> inbox) {
        public static final EscapeScripts NONE = new EscapeScripts(Optional.empty(), Optional.empty());
    }

    private final ExitManifest manifest;
    private final int networkId;
    private final Hash32 domainId;
    private final VaultPins.Anchor anchor;
    private final byte[] anchorAddress;
    private final EnterExitMode.Pins exitPins;
    private final ForcedRequests.Pins forcedPins;
    private final byte[] claimPrefix;
    private final byte[] depositPrefix;
    private final byte[] exitPrefix;
    private final byte[] statusKey;
    private final ProofKeyLayout layout;
    private final List<Dedicated> dedicated;
    private final Optional<Open> open;
    private final List<Cip113> cip113;
    private final Optional<ResolvedOutput.Outpoint> exitModeRef;
    private final Optional<ResolvedOutput.Outpoint> inboxRef;
    private final EscapeScripts scripts;
    private final DataAvailabilityMode dataAvailability;
    private final List<String> dataAvailabilityNotices;
    private final long checkpointIntervalBlocks;

    private Deployment(ExitManifest manifest, Checks checks, EscapeScripts scripts) {
        this.manifest = manifest;
        this.scripts = scripts;
        checks.require(ExitManifest.FORMAT.equals(manifest.format()), "format", "must be " + ExitManifest.FORMAT);
        Integer network = checks.present(manifest.networkId(), "networkId");
        Long magic = checks.present(manifest.networkMagic(), "networkMagic");
        networkId = network == null ? -1 : network;
        checks.require(network == null || (networkId >= 0 && networkId <= 15), "networkId", "is 0 to 15");
        checks.require(magic == null || magic > 0, "networkMagic", "is positive");
        ExitManifest.TimeConfig time = checks.present(manifest.slotConfig(), "slotConfig");
        checks.require(time == null || (time.slotLengthMs() > 0 && time.zeroSlot() >= 0 && time.zeroTimeMs() >= 0),
                "slotConfig", "slotLengthMs is positive, zeroSlot and zeroTimeMs are non-negative");
        ExitManifest.Chain chain = checks.present(manifest.chain(), "chain");
        ExitManifest.Keys keys = checks.present(manifest.keys(), "keys");
        ExitManifest.Profile profile = checks.present(manifest.profile(), "profile");
        ExitManifest.Anchor a = checks.present(manifest.anchor(), "anchor");
        ExitManifest.ExitMode e = checks.present(manifest.exitMode(), "exitMode");
        ExitManifest.ForcedInbox f = checks.present(manifest.forcedInbox(), "forcedInbox");
        checks.end();

        String chainId = manifest.chainId();
        checks.require(chainId != null && !chainId.isEmpty() && chainId.getBytes(StandardCharsets.UTF_8).length <= 32,
                "chainId", "is 1 to 32 bytes");
        Hash32 genesis = checks.get("chain.genesisId", () -> hash32(chain.genesisId(), "genesis id"));
        byte[] fingerprint = checks.get("chain.formatFingerprint", () -> hex(chain.formatFingerprint(), 32, 32,
                "format fingerprint"));
        byte[] application = ascii(checks, "chain.applicationId", chain.applicationId());
        byte[] commitment = ascii(checks, "chain.commitmentProfile", chain.commitmentProfile());
        ascii(checks, "chain.domainProfile", chain.domainProfile());
        Hash32 pinnedDomain = checks.get("chain.domainId", () -> hash32(chain.domainId(), "domain id"));
        DataAvailabilityMode da = checks.get("dataAvailability.mode",
                () -> DataAvailabilityMode.of(manifest.dataAvailability()));
        dataAvailability = da == null ? DataAvailabilityMode.UNSTATED : da;
        Long interval = manifest.dataAvailability() == null ? null
                : manifest.dataAvailability().checkpointIntervalBlocks();
        checks.require(interval == null || interval >= DataAvailabilityMode.MIN_CHECKPOINT_INTERVAL_BLOCKS,
                "dataAvailability.checkpointIntervalBlocks", "is at least "
                        + DataAvailabilityMode.MIN_CHECKPOINT_INTERVAL_BLOCKS);
        checkpointIntervalBlocks = interval == null ? DataAvailabilityMode.DEFAULT_CHECKPOINT_INTERVAL_BLOCKS
                : interval;
        List<String> notices = manifest.dataAvailability() == null ? null : manifest.dataAvailability().notices();
        checks.require(notices == null || (notices.size() <= 8 && notices.stream().allMatch(notice -> notice != null
                && !notice.isBlank() && notice.length() <= 200)), "dataAvailability.notices",
                "is at most 8 non-empty texts of at most 200 characters");
        dataAvailabilityNotices = notices == null ? List.of() : List.copyOf(notices);
        checks.end();
        domainId = GatewayIds.domainId(networkId, magic, chainId, genesis,
                chain.applicationId(), chain.domainProfile(), chain.domainVersion());
        checks.require(domainId.equals(pinnedDomain), "chain.domainId", "is " + domainId.hex()
                + " derived from the network, chain id, genesis id, application and domain profile");

        // The anchor datum carries the chain's state machine id, which is the payments application id only on a
        // standalone chain (a composite chain's is declarative-composite).
        byte[] anchorApplication = a.applicationId() == null ? application
                : ascii(checks, "anchor.applicationId", a.applicationId());
        anchor = checks.get("anchor", () -> new VaultPins.Anchor(hash28(a.policyId(), "policy id"),
                hex(a.assetName(), 0, 32, "asset name"), hash28(a.scriptHash(), "script hash"), genesis.bytes(),
                anchorApplication, commitment, fingerprint));
        anchorAddress = anchor == null ? null : Codec.enterpriseScript(anchor.scriptHash(), networkId);
        claimPrefix = checks.get("keys.claimPrefix", () -> hex(keys.claimPrefix(), 1, 64, "claim prefix"));
        depositPrefix = checks.get("keys.depositPrefix", () -> hex(keys.depositPrefix(), 1, 64, "deposit prefix"));
        exitPrefix = checks.get("keys.exitPrefix", () -> hex(keys.exitPrefix(), 1, 64, "exit prefix"));
        statusKey = checks.get("keys.domainStatusKey", () -> hex(keys.domainStatusKey(), 1, 64, "status key"));
        byte[] forcedPrefix = checks.get("keys.forcedPrefix", () -> hex(keys.forcedPrefix(), 1, 64,
                "forced prefix"));
        // ADR-066 D8: every prefix is the one the ledger's layout derives, standalone or for the named component.
        layout = checks.get("keys.componentId", () -> ProofKeyLayout.of(Optional.ofNullable(keys.componentId())));
        if (layout != null) {
            String from = layout.componentId().map(id -> "component " + id).orElse("a standalone ledger");
            checks.require(claimPrefix == null || Arrays.equals(claimPrefix, layout.claimKeyPrefix()),
                    "keys.claimPrefix", "is " + Codec.hex(layout.claimKeyPrefix()) + " for " + from);
            checks.require(depositPrefix == null || Arrays.equals(depositPrefix, layout.depositKeyPrefix()),
                    "keys.depositPrefix", "is " + Codec.hex(layout.depositKeyPrefix()) + " for " + from);
            checks.require(exitPrefix == null || Arrays.equals(exitPrefix, layout.exitKeyPrefix()),
                    "keys.exitPrefix", "is " + Codec.hex(layout.exitKeyPrefix()) + " for " + from);
            checks.require(statusKey == null || Arrays.equals(statusKey, layout.domainStatusKey()),
                    "keys.domainStatusKey", "is " + Codec.hex(layout.domainStatusKey()) + " for " + from);
            checks.require(forcedPrefix == null || Arrays.equals(forcedPrefix, layout.forcedKeyPrefix()),
                    "keys.forcedPrefix", "is " + Codec.hex(layout.forcedKeyPrefix()) + " for " + from);
        }
        ShardBackend shardBackend = checks.get("profile.shardBackend", () -> ShardBackend.parse(
                profile.shardBackend()));
        checks.require(profile.maxSettleBatch() >= 1 && profile.maxSettleBatch() <= VaultPins.ON_CHAIN_MAX_BATCH
                && profile.maxExitBatch() >= 1 && profile.maxExitBatch() <= VaultPins.ON_CHAIN_MAX_BATCH,
                "profile", "batch caps are 1 to 64");
        checks.require(profile.exitDelayFloorMs() >= 0 && profile.exitDelayCeilingMs() >= profile.exitDelayFloorMs(),
                "profile", "the exit delay floor is at most the ceiling");
        checks.end();

        exitPins = checks.get("exitMode", () -> new EnterExitMode.Pins(hash28(e.policyId(), "policy id"),
                hash28(e.scriptHash(), "script hash"), anchor, hash28(f.policyId(), "forced inbox policy id"),
                e.heartbeatTimeoutMs(), e.forcedDeadlineMs(), e.maxPauseMs(), forcedPrefix, statusKey, networkId));
        if (exitPins != null) {
            checks.address("exitMode.address", e.address(), exitPins.threadAddress());
            checks.address("forcedInbox.address", f.address(), exitPins.inboxAddress());
        }
        forcedPins = checks.get("forcedInbox", () -> new ForcedRequests.Pins(hash28(f.policyId(), "policy id"),
                networkId, f.maxMintWindowMs(), forcedPrefix, anchor, hash28(e.policyId(), "exit policy id")));
        exitModeRef = checks.optionalOutpoint("exitMode.referenceScript", e.referenceScript());
        inboxRef = checks.optionalOutpoint("forcedInbox.referenceScript", f.referenceScript());
        checks.end();

        Set<Hash32> vaultIds = new HashSet<>();
        dedicated = new ArrayList<>();
        Set<Integer> indexes = new HashSet<>();
        for (int i = 0; i < manifest.dedicatedVaults().size(); i++) {
            ExitManifest.DedicatedVault v = manifest.dedicatedVaults().get(i);
            String at = "dedicatedVaults[" + i + "]";
            checks.require(indexes.add(v.index()), at + ".index", "is unique");
            AssetId asset = checks.get(at + ".unit", () -> Codec.unit(v.unit(), "unit"));
            Hash32 vaultId = checks.get(at + ".vaultId", () -> hash32(v.vaultId(), "vault id"));
            if (asset != null && vaultId != null) {
                Hash32 derived = GatewayIds.vaultId(domainId, asset, 0);
                checks.require(derived.equals(vaultId), at + ".vaultId", "is " + derived.hex() + " (domain, unit, 0)");
            }
            VaultPins pins = checks.get(at, () -> new VaultPins(vaultId, asset, networkId,
                    hash28(v.scriptHash(), "script hash"), bech32(v.address(), "address"),
                    hash28(v.shard().policyId(), "shard policy id"), hash28(v.shard().scriptHash(),
                    "shard script hash"), bech32(v.shard().address(), "shard address"), anchor,
                    exitPins.exitPolicyId(), exitPins.exitScriptHash(), claimPrefix, depositPrefix, statusKey,
                    floor(v.continuationFloor()), profile.maxSettleBatch(), profile.maxExitBatch(), e.maxPauseMs(),
                    shardBackend));
            var vaultRef = checks.outpoint(at + ".referenceScripts.vault", v.referenceScripts() == null ? null
                    : v.referenceScripts().vault());
            var shardRef = checks.outpoint(at + ".referenceScripts.shard", v.referenceScripts() == null ? null
                    : v.referenceScripts().shard());
            if (pins != null) {
                checks.require(vaultIds.add(pins.vaultId()), at + ".vaultId", "is unique");
                dedicated.add(new Dedicated(v.index(), pins, vaultRef, shardRef));
            }
        }

        ExitManifest.OpenVault o = manifest.openVault();
        if (o == null) {
            open = Optional.empty();
        } else {
            OpenVaultBackend backend = checks.get("openVault.backend", () -> OpenVaultBackend.parse(o.backend()));
            OpenVaultPins pins = checks.get("openVault", () -> new OpenVaultPins(new VaultPins.Open(domainId,
                    hash28(o.exitDelegateHash(), "exit delegate hash"), backend), networkId,
                    hash28(o.scriptHash(), "script hash"), bech32(o.address(), "address"),
                    hash28(o.shard().policyId(), "shard policy id"), hash28(o.shard().scriptHash(),
                    "shard script hash"), bech32(o.shard().address(), "shard address"), anchor,
                    exitPins.exitPolicyId(), exitPins.exitScriptHash(), claimPrefix, depositPrefix, exitPrefix,
                    statusKey, floor(o.continuationFloor()), profile.maxSettleBatch(), profile.maxExitBatch(),
                    e.maxPauseMs(), shardBackend));
            if (pins != null) {
                checks.require(Arrays.equals(pins.shardAddress(), Codec.enterpriseScript(pins.shardScriptHash(),
                        networkId)), "openVault.shard.address", "is the enterprise address of the shard script hash");
                checks.require(Arrays.equals(shardBackend.derive(pins.shardPolicyId(), pins.scriptHash(), networkId)
                        .scriptHash(), pins.shardScriptHash()), "openVault.shard.scriptHash", "is the "
                        + shardBackend.id() + " shard of the open vault's shard policy and script hash");
                checks.require(pins.openVaultId().hex().equals(o.vaultId()), "openVault.vaultId", "is "
                        + pins.openVaultId().hex() + " (OpenVaultId of the domain)");
                checks.require(vaultIds.add(pins.openVaultId()), "openVault.vaultId", "is unique");
            }
            Map<Hash32, AssetId> lanes = new LinkedHashMap<>();
            for (int i = 0; i < o.lanes().size(); i++) {
                ExitManifest.Lane lane = o.lanes().get(i);
                String at = "openVault.lanes[" + i + "]";
                AssetId asset = checks.get(at + ".unit", () -> Codec.unit(lane.unit(), "unit"));
                if (asset == null) continue;
                checks.require(!asset.isAda(), at + ".unit", "there is no ADA lane");
                Hash32 id = GatewayIds.laneId(domainId, asset);
                checks.require(id.hex().equals(lane.laneId()), at + ".laneId", "is " + id.hex());
                checks.require(vaultIds.add(id), at + ".laneId", "is unique");
                lanes.put(id, asset);
            }
            Refs refs = new Refs(checks, "openVault.referenceScripts", o.referenceScripts());
            open = pins == null ? Optional.empty() : Optional.of(new Open(pins, refs.vault, refs.shard,
                    checks.outpoint("openVault.referenceScripts.delegate", o.referenceScripts() == null ? null
                            : o.referenceScripts().delegate()), Map.copyOf(lanes)));
        }

        cip113 = new ArrayList<>();
        for (int i = 0; i < manifest.cip113Vaults().size(); i++) {
            ExitManifest.Cip113Vault v = manifest.cip113Vaults().get(i);
            String at = "cip113Vaults[" + i + "]";
            checks.require(indexes.add(v.index()), at + ".index", "is unique among the dedicated and CIP-113 vaults");
            AssetId asset = checks.get(at + ".unit", () -> Codec.unit(v.unit(), "unit"));
            Hash32 vaultId = checks.get(at + ".vaultId", () -> hash32(v.vaultId(), "vault id"));
            if (asset != null && vaultId != null) {
                Hash32 derived = GatewayIds.vaultId(domainId, asset, v.ordinal());
                checks.require(derived.equals(vaultId), at + ".vaultId", "is " + derived.hex()
                        + " (domain, unit, ordinal)");
            }
            ExitManifest.Cip113Deployment d = checks.present(v.deployment(), at + ".deployment");
            if (d == null) continue;
            ProgrammableBackend backend = checks.get(at + ".backend", () -> ProgrammableBackend.parse(v.backend()));
            List<ResolvedOutput.Outpoint> deploymentRefs = new ArrayList<>();
            for (int r = 0; r < d.referenceScripts().size(); r++) {
                var ref = checks.outpoint(at + ".deployment.referenceScripts[" + r + "]",
                        d.referenceScripts().get(r));
                if (ref != null) deploymentRefs.add(ref);
            }
            List<byte[]> hooks = new ArrayList<>();
            for (int h = 0; h < d.hookScriptHashes().size(); h++) {
                int k = h;
                byte[] hook = checks.get(at + ".deployment.hookScriptHashes[" + h + "]", () -> hash28(
                        d.hookScriptHashes().get(k), "hook"));
                if (hook != null) hooks.add(hook);
            }
            checks.require(d.substandard() != null && !d.substandard().isBlank(), at + ".deployment.substandard",
                    "is required");
            VaultPins pins = checks.get(at, () -> new VaultPins(vaultId, asset, networkId,
                    hash28(v.scriptHash(), "script hash"), bech32(v.address(), "address"),
                    hash28(v.shard().policyId(), "shard policy id"), hash28(v.shard().scriptHash(),
                    "shard script hash"), bech32(v.shard().address(), "shard address"), anchor,
                    exitPins.exitPolicyId(), exitPins.exitScriptHash(), claimPrefix, depositPrefix, statusKey,
                    floor(v.continuationFloor()), profile.maxSettleBatch(), profile.maxExitBatch(), e.maxPauseMs(),
                    shardBackend, Optional.of(new VaultPins.Programmable(new ProgrammableVaultTxAssembler.Deployment(
                    hash28(d.plbHash(), "PLB hash"), hash28(d.paramsPolicy(), "params policy"),
                    hash28(d.registryNodePolicy(), "registry node policy"), networkId, v.maxInlineDatumBytes()),
                    hash28(v.exitDelegateHash(), "exit delegate hash"), backend, bech32(d.paramsUtxoAt(),
                    "paramsUtxoAt"), bech32(d.registryUtxosAt(), "registryUtxosAt"), deploymentRefs,
                    d.substandard()))));
            List<Cip113Wiring.ApprovedTuple> tuples = new ArrayList<>();
            for (int t = 0; t < v.approvedTuples().size(); t++) {
                ExitManifest.ApprovedTuple tuple = v.approvedTuples().get(t);
                Cip113Wiring.ApprovedTuple parsed = checks.get(at + ".approvedTuples[" + t + "]", () ->
                        new Cip113Wiring.ApprovedTuple(new Cip113WiringClaimV1.Fields(hash28(tuple.dispatcher(),
                                "dispatcher"), hash28(tuple.issuanceLogic(), "issuance logic"),
                                hash28(tuple.transfer(), "transfer"), hash28(tuple.thirdParty(), "third party"),
                                tuple.keys()), hash28(tuple.transferDelegate(), "transfer delegate"),
                                hash28(tuple.thirdPartyDelegate(), "third-party delegate"),
                                hash28(tuple.unfrackingDelegate(), "unfracking delegate")));
                if (parsed != null) tuples.add(parsed);
            }
            checks.require(!v.approvedTuples().isEmpty(), at + ".approvedTuples", "names at least one approved"
                    + " wiring tuple");
            Refs refs = new Refs(checks, at + ".referenceScripts", v.referenceScripts());
            if (pins != null) {
                checks.require(vaultIds.add(pins.vaultId()), at + ".vaultId", "is unique");
                cip113.add(new Cip113(v.index(), pins, refs.vault, refs.shard, checks.optionalOutpoint(
                        at + ".referenceScripts.delegate", v.referenceScripts() == null ? null
                                : v.referenceScripts().delegate()), deploymentRefs, tuples, hooks));
            }
        }
        checks.end();
    }

    /**
     * The checked deployment of {@code manifest}.
     *
     * @throws ManifestException listing every problem found
     */
    public static Deployment of(ExitManifest manifest, EscapeScripts scripts) {
        return new Deployment(manifest, new Checks(), scripts);
    }

    private static BigInteger floor(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("continuation floor is a positive decimal");
        }
        return new BigInteger(value);
    }

    private static byte[] ascii(Checks checks, String path, String value) {
        return checks.get(path, () -> {
            if (value == null || value.isEmpty() || value.length() > 64 || !value.matches("[\\x21-\\x7e]+")) {
                throw new IllegalArgumentException("is 1 to 64 printable ASCII characters");
            }
            return value.getBytes(StandardCharsets.US_ASCII);
        });
    }

    // ------------------------------------------------------------------ accessors

    public ExitManifest manifest() {
        return manifest;
    }

    public int networkId() {
        return networkId;
    }

    /** The data-availability mode the manifest states (ADR-059 D8g §7); {@code UNSTATED} when it states none. */
    /** The store notices the manifest states for the data-availability field (empty when none). */
    public List<String> dataAvailabilityNotices() {
        return dataAvailabilityNotices;
    }

    public DataAvailabilityMode dataAvailability() {
        return dataAvailability;
    }

    /** {@code K}, the checkpoint interval of published data: the manifest's, else the genesis default. */
    public long checkpointIntervalBlocks() {
        return checkpointIntervalBlocks;
    }

    public ExitManifest.TimeConfig time() {
        return manifest.slotConfig();
    }

    public Hash32 domainId() {
        return domainId;
    }

    public VaultPins.Anchor anchor() {
        return anchor;
    }

    public byte[] anchorAddress() {
        return anchorAddress.clone();
    }

    public AssetId anchorToken() {
        return AssetId.of(anchor.threadPolicyId(), anchor.threadAssetName());
    }

    public EnterExitMode.Pins exitPins() {
        return exitPins;
    }

    public ForcedRequests.Pins forcedPins() {
        return forcedPins;
    }

    public AssetId exitModeToken() {
        return AssetId.of(exitPins.exitPolicyId(), new byte[0]);
    }

    /** Where the ledger's records and queries are: standalone, or the manifest's payments component (ADR-066 D8). */
    public ProofKeyLayout layout() {
        return layout;
    }

    public byte[] claimPrefix() {
        return claimPrefix.clone();
    }

    public byte[] depositPrefix() {
        return depositPrefix.clone();
    }

    public byte[] exitPrefix() {
        return exitPrefix.clone();
    }

    public byte[] statusKey() {
        return statusKey.clone();
    }

    public List<Dedicated> dedicated() {
        return List.copyOf(dedicated);
    }

    public Optional<Open> open() {
        return open;
    }

    public List<Cip113> cip113() {
        return List.copyOf(cip113);
    }

    public Optional<ResolvedOutput.Outpoint> exitModeRef() {
        return exitModeRef;
    }

    public Optional<ResolvedOutput.Outpoint> inboxRef() {
        return inboxRef;
    }

    public EscapeScripts scripts() {
        return scripts;
    }

    // ------------------------------------------------------------------ lookups

    /** Every vault and listed lane, in manifest order. */
    public List<Target> targets() {
        List<Target> out = new ArrayList<>();
        for (Dedicated d : dedicated) out.add(new Target(VaultKind.DEDICATED, d.index(), d.pins().asset(), d.pins()));
        open.ifPresent(o -> o.lanes().values().forEach(asset ->
                out.add(new Target(VaultKind.OPEN_LANE, -1, asset, o.pins().lane(asset)))));
        for (Cip113 c : cip113) out.add(new Target(VaultKind.CIP113, c.index(), c.pins().asset(), c.pins()));
        return out;
    }

    /** The dedicated or CIP-113 vault, or listed lane, whose id is {@code vaultId}. */
    public Optional<Target> target(Hash32 vaultId) {
        return targets().stream().filter(t -> t.vaultId().equals(vaultId)).findFirst();
    }

    /** The open-vault lane of {@code asset} (listed or not): its id is {@code laneId(domain, asset)}. */
    public Optional<Target> lane(AssetId asset) {
        if (asset.isAda()) return Optional.empty();
        return open.map(o -> new Target(VaultKind.OPEN_LANE, -1, asset, o.pins().lane(asset)));
    }

    public Optional<Dedicated> dedicated(int index) {
        return dedicated.stream().filter(d -> d.index() == index).findFirst();
    }

    public Optional<Cip113> cip113(int index) {
        return cip113.stream().filter(c -> c.index() == index).findFirst();
    }

    public Optional<Cip113> cip113(Hash32 vaultId) {
        return cip113.stream().filter(c -> c.pins().vaultId().equals(vaultId)).findFirst();
    }

    // ------------------------------------------------------------------ allow-lists for the browser's checks

    /** Every script address a user transaction of this deployment may pay (raw bytes). */
    public List<byte[]> scriptOutputAddresses() {
        List<byte[]> out = new ArrayList<>();
        for (Dedicated d : dedicated) {
            out.add(d.pins().vaultAddress());
            out.add(d.pins().shardAddress());
        }
        open.ifPresent(o -> {
            out.add(o.pins().address());
            out.add(o.pins().shardAddress());
        });
        for (Cip113 c : cip113) {
            out.add(c.pins().vaultAddress());
            out.add(c.pins().shardAddress());
        }
        out.add(exitPins.inboxAddress());
        out.add(exitPins.threadAddress());
        return out;
    }

    /** The CIP-113 PLB script hashes: a smart wallet's payment credential. */
    public List<byte[]> smartWalletPaymentScriptHashes() {
        List<byte[]> out = new ArrayList<>();
        for (Cip113 c : cip113) {
            byte[] plb = c.pins().programmable().orElseThrow().deployment().plbHash();
            if (out.stream().noneMatch(p -> Arrays.equals(p, plb))) out.add(plb);
        }
        return out;
    }

    /** Every script reward credential a user transaction may withdraw from. */
    public List<byte[]> withdrawalScriptCredentials() {
        List<byte[]> out = new ArrayList<>();
        open.ifPresent(o -> out.add(o.pins().open().exitDelegateHash()));
        for (Cip113 c : cip113) {
            VaultPins.Programmable p = c.pins().programmable().orElseThrow();
            add(out, c.pins().vaultScriptHash());
            add(out, p.exitDelegateHash());
            for (Cip113Wiring.ApprovedTuple tuple : c.tuples()) {
                add(out, tuple.fields().dispatcher());
                add(out, tuple.transferDelegate());
            }
            c.hooks().forEach(hook -> add(out, hook));
        }
        return out;
    }

    private static void add(List<byte[]> list, byte[] value) {
        if (list.stream().noneMatch(v -> Arrays.equals(v, value))) list.add(value);
    }

    // ------------------------------------------------------------------ checks

    private record Refs(ResolvedOutput.Outpoint vault, ResolvedOutput.Outpoint shard) {
        Refs(Checks checks, String at, ExitManifest.Refs refs) {
            this(checks.outpoint(at + ".vault", refs == null ? null : refs.vault()),
                    checks.outpoint(at + ".shard", refs == null ? null : refs.shard()));
        }
    }

    /** Collects every problem; {@link #end} throws once a section's problems make the next unreadable. */
    static final class Checks {
        final List<String> problems = new ArrayList<>();

        void require(boolean condition, String path, String rule) {
            if (!condition) problems.add(path + ": " + rule);
        }

        <T> T present(T value, String path) {
            if (value == null) problems.add(path + ": is required");
            return value;
        }

        <T> T get(String path, Supplier<T> parse) {
            try {
                return parse.get();
            } catch (RuntimeException invalid) {
                problems.add(path + ": " + invalid.getMessage());
                return null;
            }
        }

        void address(String path, String bech32, byte[] expected) {
            byte[] raw = get(path, () -> bech32(bech32, "address"));
            if (raw != null && !Arrays.equals(raw, expected)) {
                problems.add(path + ": is not " + Codec.bech32(expected));
            }
        }

        ResolvedOutput.Outpoint outpoint(String path, String value) {
            return get(path, () -> Codec.outpoint(value, "outpoint"));
        }

        Optional<ResolvedOutput.Outpoint> optionalOutpoint(String path, String value) {
            return value == null ? Optional.empty() : Optional.ofNullable(outpoint(path, value));
        }

        void end() {
            if (!problems.isEmpty()) throw new ManifestException(problems);
        }
    }

    /** The manifest is not valid; {@link #problems} names every field and rule. */
    public static final class ManifestException extends IllegalArgumentException {
        private final List<String> problems;

        ManifestException(List<String> problems) {
            super("the exit manifest is not valid:\n - " + String.join("\n - ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }
}
