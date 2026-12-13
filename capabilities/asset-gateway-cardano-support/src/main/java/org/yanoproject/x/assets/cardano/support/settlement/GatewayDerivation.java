package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.address.Address;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.EscapeHatchParameters;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The asset gateway's one derivation (ADR-072 D3): every policy id, script hash, address, token name and pinned value of
 * a deployment, a pure function of the chain's effective genesis id, the deployment's {@link Plan} and the chain's other
 * settings, over the committed template envelopes this library carries. Seal, join, every node start, the exit app and
 * QA call it, so they derive the same bytes. It reads no clock, network or environment (I70).
 *
 * <p>Order (059-D4, the carrier-token provenance order):
 * <ol>
 *   <li>the domain, from the effective genesis id;</li>
 *   <li>the anchor identity: {@code AnchorThreadPolicy(seed 0)}, {@code AnchorValidatorV2(policy, max window)}, the
 *       thread name (the chain id's UTF-8 bytes), the effective genesis id, the application id, the commitment profile
 *       and the format fingerprint;</li>
 *   <li>the escape hatch: {@code ExitModeThreadPolicy(seed 1)}, {@code ForcedInboxValidator}, then
 *       {@code ExitModeThreadValidator};</li>
 *   <li>per dedicated vault, its shard script from seed output {@code 2 + i};</li>
 *   <li>per dedicated vault, the vault script from that shard hash, its vault id and enterprise address;</li>
 *   <li>per dedicated vault, the shard token names {@code [i] ‖ vaultScriptHash};</li>
 *   <li>the exit-mode thread token, named with the exit-mode validator's hash;</li>
 *   <li>the open vault (its shard from the seed output after the dedicated vaults', its exit delegate and the vault).</li>
 * </ol>
 */
public final class GatewayDerivation {
    /** The derivation's version; part of the derivation digest. */
    public static final String VERSION = "yano-x-gateway-derivation-v1";
    public static final String APPLICATION_ID = "asset-payments";
    public static final String PROFILE_ID = "anchored-claim-vault-v1";
    public static final long PROFILE_VERSION = 1;
    public static final long MAINNET_MAGIC = 764_824_073L;
    public static final long HOUR_MS = 3_600_000L;
    public static final long DAY_MS = 24 * HOUR_MS;
    /** The profile's script parameters a plan does not choose (ADR-072 D2: they default to the profile's values). */
    public static final int MAX_SETTLE_BATCH = 16;
    public static final int MAX_EXIT_BATCH = 8;
    public static final long EXIT_DELAY_FLOOR_MS = 6 * HOUR_MS;
    public static final long EXIT_DELAY_CEILING_MS = 30 * DAY_MS;
    public static final long MAX_MINT_WINDOW_MS = 600_000L;
    public static final int SHARDS = 16;
    /** The defaults of the fields a plan may leave out. */
    public static final BigInteger DEFAULT_CONTINUATION_FLOOR = BigInteger.valueOf(2_000_000L);
    public static final BigInteger DEFAULT_OPEN_CONTINUATION_FLOOR = BigInteger.valueOf(2_500_000L);
    public static final long DEFAULT_EXIT_DELAY_MS = 24 * HOUR_MS;
    public static final long DEFAULT_MAX_PAUSE_MS = 7 * DAY_MS;
    public static final long MIN_MAX_PAUSE_MS = 72 * HOUR_MS;
    public static final long MAX_MAX_PAUSE_MS = 30 * DAY_MS;
    /** The first seed output of the dedicated vaults' shards: outputs 0 and 1 seed the anchor and exit-mode threads. */
    public static final int FIRST_SHARD_SEED = 2;
    public static final int MAX_VAULTS = 16;
    public static final int MAX_LANES = 64;

    static final String DERIVATION_DIRECTORY = "META-INF/yano/asset-gateway/derivation-templates/";
    /** Every template envelope the derivation applies, in the derivation digest's order; a fixed set. */
    static final List<String> TEMPLATES = List.of(
            DERIVATION_DIRECTORY + "AnchorThreadPolicy.plutus.json",
            DERIVATION_DIRECTORY + "AnchorValidatorV2.plutus.json",
            DERIVATION_DIRECTORY + "ExitModeThreadPolicy.plutus.json",
            EscapeHatchScripts.TEMPLATE_DIRECTORY + "ForcedInboxValidator.plutus.json",
            EscapeHatchScripts.TEMPLATE_DIRECTORY + "ExitModeThreadValidator.plutus.json",
            ShardBackend.TEMPLATE_DIRECTORY + "AssetShardValidator.plutus.json",
            ShardBackend.TEMPLATE_DIRECTORY + "AssetShardValidatorAiken.plutus.json",
            DedicatedVaultScripts.TEMPLATE,
            OpenVaultBackend.TEMPLATE_DIRECTORY + "OpenVaultExitDelegate.plutus.json",
            OpenVaultBackend.TEMPLATE_DIRECTORY + "OpenVaultValidator.plutus.json",
            OpenVaultBackend.TEMPLATE_DIRECTORY + "OpenVaultExitDelegateAiken.plutus.json",
            OpenVaultBackend.TEMPLATE_DIRECTORY + "OpenVaultValidatorAiken.plutus.json");
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");
    private static final HexFormat HEX = HexFormat.of();
    private static volatile byte[] digest;

    private GatewayDerivation() {
    }

    // ------------------------------------------------------------------ inputs

    /**
     * The chain inputs of the derivation, besides the plan.
     *
     * @param chainId             the chain id; its UTF-8 bytes (at most 32) are the anchor thread's name
     * @param networkMagic        the L1 network magic
     * @param effectiveGenesisId  the chain's effective genesis id ({@code G_eff})
     * @param anchorApplicationId the application id the anchor datum carries: the chain's state machine id
     * @param commitmentProfile   the chain's commitment profile id
     * @param formatFingerprint   the chain's 32-byte format fingerprint
     * @param anchorMaxWindowMs   {@code anchor-profile.max-window-ms}, the anchor validator v2's parameter
     * @param layout              the ledger's key layout: standalone, or a composite component's
     */
    public record Chain(String chainId, long networkMagic, byte[] effectiveGenesisId, String anchorApplicationId,
                        String commitmentProfile, byte[] formatFingerprint, long anchorMaxWindowMs,
                        ProofKeyLayout layout) {
        public Chain {
            Objects.requireNonNull(chainId, "chain id");
            if (chainId.isEmpty() || chainId.getBytes(StandardCharsets.UTF_8).length > 32) {
                throw new IllegalArgumentException("a gateway chain's id is 1 to 32 bytes: its UTF-8 bytes name the"
                        + " anchor thread token");
            }
            if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) throw new IllegalArgumentException("network magic");
            effectiveGenesisId = Objects.requireNonNull(effectiveGenesisId, "effective genesis id").clone();
            if (effectiveGenesisId.length != 32) throw new IllegalArgumentException("effective genesis id is 32 bytes");
            Objects.requireNonNull(anchorApplicationId, "anchor application id");
            Objects.requireNonNull(commitmentProfile, "commitment profile");
            formatFingerprint = Objects.requireNonNull(formatFingerprint, "format fingerprint").clone();
            if (formatFingerprint.length != 32) throw new IllegalArgumentException("format fingerprint is 32 bytes");
            if (anchorMaxWindowMs < 1) throw new IllegalArgumentException("anchor max window");
            Objects.requireNonNull(layout, "key layout");
        }

        @Override
        public byte[] effectiveGenesisId() {
            return effectiveGenesisId.clone();
        }

        @Override
        public byte[] formatFingerprint() {
            return formatFingerprint.clone();
        }

        /** The Cardano address network id: 1 on mainnet, 0 on every test network. */
        public int addressNetworkId() {
            return networkMagic == MAINNET_MAGIC ? 1 : 0;
        }
    }

    /** One dedicated vault of a plan. */
    public record VaultPlan(AssetId asset, String ticker, int decimals) {
        public VaultPlan {
            Objects.requireNonNull(asset, "asset");
            Objects.requireNonNull(ticker, "ticker");
        }
    }

    /** One genesis lane of the open vault. */
    public record Lane(AssetId asset, String ticker, int decimals) {
        public Lane {
            Objects.requireNonNull(asset, "asset");
            Objects.requireNonNull(ticker, "ticker");
        }
    }

    /** The open vault of a plan (ADR-065). */
    public record OpenVaultPlan(OpenVaultBackend backend, BigInteger continuationFloor, List<Lane> lanes) {
        public OpenVaultPlan {
            Objects.requireNonNull(backend, "open-vault backend");
            Objects.requireNonNull(continuationFloor, "open-vault continuation floor");
            lanes = List.copyOf(lanes);
        }
    }

    /**
     * A gateway plan (ADR-072 D2): every input the deployment chooses. Its sealed form is the chain's {@code gateway.}
     * settings ({@link #parse}, {@link #toSettings}).
     */
    public record Plan(byte[] seedTxId, ShardBackend shardBackend, List<VaultPlan> vaults,
                       Optional<OpenVaultPlan> openVault, long heartbeatTimeoutMs, long forcedDeadlineMs,
                       long maxPauseMs, long exitDelayMs, BigInteger continuationFloor,
                       Optional<byte[]> derivationDigest) {
        public static final List<String> FIELDS = List.of("seed-tx", "shard-backend", "vaults", "open-vault",
                "escape-hatch", "exit-delay-ms", "continuation-floor", "derivation-digest");

        public Plan {
            seedTxId = Objects.requireNonNull(seedTxId, "seed-tx").clone();
            if (seedTxId.length != 32) throw new IllegalArgumentException("gateway.seed-tx is a 32-byte transaction id");
            Objects.requireNonNull(shardBackend, "shard backend");
            vaults = List.copyOf(vaults);
            Objects.requireNonNull(openVault, "open vault");
            Objects.requireNonNull(continuationFloor, "continuation floor");
            derivationDigest = derivationDigest.map(byte[]::clone);
            if (vaults.isEmpty()) throw new IllegalArgumentException("gateway.vaults needs at least one vault");
            if (vaults.size() > MAX_VAULTS) {
                throw new IllegalArgumentException("gateway.vaults has at most " + MAX_VAULTS + " vaults");
            }
            String bounds = EscapeHatchParameters.refusal(forcedDeadlineMs, heartbeatTimeoutMs, 0, 0);
            if (bounds != null) throw new IllegalArgumentException("gateway.escape-hatch: " + bounds);
            if (maxPauseMs < MIN_MAX_PAUSE_MS || maxPauseMs > MAX_MAX_PAUSE_MS) {
                throw new IllegalArgumentException("gateway.escape-hatch.max-pause-ms is within [" + MIN_MAX_PAUSE_MS
                        + ", " + MAX_MAX_PAUSE_MS + "]");
            }
            if (exitDelayMs < EXIT_DELAY_FLOOR_MS || exitDelayMs > EXIT_DELAY_CEILING_MS) {
                throw new IllegalArgumentException("gateway.exit-delay-ms is within [" + EXIT_DELAY_FLOOR_MS + ", "
                        + EXIT_DELAY_CEILING_MS + "], the vault scripts' exit-delay bounds");
            }
            if (continuationFloor.signum() <= 0 || continuationFloor.bitLength() > 62) {
                throw new IllegalArgumentException("gateway.continuation-floor is a positive lovelace amount");
            }
            List<AssetId> assets = new ArrayList<>();
            for (VaultPlan vault : vaults) {
                if (assets.contains(vault.asset())) {
                    throw new IllegalArgumentException("gateway.vaults: one vault per asset (" + vault.asset() + ")");
                }
                assets.add(vault.asset());
            }
            openVault.ifPresent(open -> {
                if (open.lanes().size() > MAX_LANES) {
                    throw new IllegalArgumentException("gateway.open-vault.lanes has at most " + MAX_LANES + " lanes");
                }
                if (open.continuationFloor().signum() <= 0 || open.continuationFloor().bitLength() > 62) {
                    throw new IllegalArgumentException("gateway.open-vault.continuation-floor is a positive lovelace"
                            + " amount");
                }
            });
        }

        @Override
        public byte[] seedTxId() {
            return seedTxId.clone();
        }

        /** The number of seed outputs the seed transaction must have: anchor, exit-mode, one per shard. */
        public int seedOutputs() {
            return FIRST_SHARD_SEED + vaults.size() + (openVault.isPresent() ? 1 : 0);
        }

        /** This plan with {@code digest} as its derivation digest. */
        public Plan withDerivationDigest(byte[] digest) {
            return new Plan(seedTxId, shardBackend, vaults, openVault, heartbeatTimeoutMs, forcedDeadlineMs,
                    maxPauseMs, exitDelayMs, continuationFloor, Optional.of(digest));
        }

        /**
         * Reads a plan from its settings, keys relative to {@code gateway.}. Every field the plan leaves out takes its
         * default; an unknown field, a gap in an indexed list or a malformed value is refused, naming the field.
         */
        public static Plan parse(Map<String, String> settings) {
            Map<String, String> fields = new TreeMap<>(settings);
            for (String key : fields.keySet()) {
                if (!known(key)) {
                    throw new IllegalArgumentException("gateway." + key + " is not a field of the gateway plan; its"
                            + " fields are " + FIELDS);
                }
            }
            byte[] seed = hex(required(fields, "seed-tx"), 32, "seed-tx");
            ShardBackend backend = ShardBackend.parse(fields.getOrDefault("shard-backend", ShardBackend.DEFAULT.id()));
            List<VaultPlan> vaults = new ArrayList<>();
            for (int i = 0; fields.containsKey("vaults." + i + ".asset"); i++) {
                String v = "vaults." + i + ".";
                vaults.add(new VaultPlan(asset(fields.get(v + "asset"), v + "asset"), required(fields, v + "ticker"),
                        (int) number(fields.getOrDefault(v + "decimals", "0"), 0, 19, v + "decimals")));
            }
            requireContiguous(fields, "vaults.", vaults.size());
            Optional<OpenVaultPlan> open = Optional.empty();
            if (fields.keySet().stream().anyMatch(key -> key.startsWith("open-vault."))) {
                List<Lane> lanes = new ArrayList<>();
                for (int i = 0; fields.containsKey("open-vault.lanes." + i + ".asset"); i++) {
                    String l = "open-vault.lanes." + i + ".";
                    lanes.add(new Lane(asset(fields.get(l + "asset"), l + "asset"), required(fields, l + "ticker"),
                            (int) number(fields.getOrDefault(l + "decimals", "0"), 0, 19, l + "decimals")));
                }
                requireContiguous(fields, "open-vault.lanes.", lanes.size());
                open = Optional.of(new OpenVaultPlan(
                        OpenVaultBackend.parse(fields.getOrDefault("open-vault.backend",
                                OpenVaultBackend.DEFAULT.id())),
                        BigInteger.valueOf(number(fields.getOrDefault("open-vault.continuation-floor",
                                DEFAULT_OPEN_CONTINUATION_FLOOR.toString()), 1, Long.MAX_VALUE / 4,
                                "open-vault.continuation-floor")), lanes));
            }
            String digestHex = fields.get("derivation-digest");
            return new Plan(seed, backend, vaults, open,
                    number(fields.getOrDefault("escape-hatch.heartbeat-timeout-ms",
                            Long.toString(EscapeHatchParameters.DEFAULT_TIMEOUT_MS)), 0, Long.MAX_VALUE / 4,
                            "escape-hatch.heartbeat-timeout-ms"),
                    number(fields.getOrDefault("escape-hatch.forced-deadline-ms",
                            Long.toString(EscapeHatchParameters.DEFAULT_TIMEOUT_MS)), 0, Long.MAX_VALUE / 4,
                            "escape-hatch.forced-deadline-ms"),
                    number(fields.getOrDefault("escape-hatch.max-pause-ms", Long.toString(DEFAULT_MAX_PAUSE_MS)), 0,
                            Long.MAX_VALUE / 4, "escape-hatch.max-pause-ms"),
                    number(fields.getOrDefault("exit-delay-ms", Long.toString(DEFAULT_EXIT_DELAY_MS)), 0,
                            Long.MAX_VALUE / 4, "exit-delay-ms"),
                    BigInteger.valueOf(number(fields.getOrDefault("continuation-floor",
                            DEFAULT_CONTINUATION_FLOOR.toString()), 1, Long.MAX_VALUE / 4, "continuation-floor")),
                    digestHex == null ? Optional.empty() : Optional.of(hex(digestHex, 32, "derivation-digest")));
        }

        /** The plan's canonical settings, keys relative to {@code gateway.}: every field explicit. */
        public Map<String, String> toSettings() {
            Map<String, String> out = new TreeMap<>();
            out.put("seed-tx", HEX.formatHex(seedTxId));
            out.put("shard-backend", shardBackend.id());
            for (int i = 0; i < vaults.size(); i++) {
                VaultPlan vault = vaults.get(i);
                out.put("vaults." + i + ".asset", vault.asset().toString());
                out.put("vaults." + i + ".ticker", vault.ticker());
                out.put("vaults." + i + ".decimals", Integer.toString(vault.decimals()));
            }
            openVault.ifPresent(open -> {
                out.put("open-vault.backend", open.backend().id());
                out.put("open-vault.continuation-floor", open.continuationFloor().toString());
                for (int i = 0; i < open.lanes().size(); i++) {
                    Lane lane = open.lanes().get(i);
                    out.put("open-vault.lanes." + i + ".asset", lane.asset().toString());
                    out.put("open-vault.lanes." + i + ".ticker", lane.ticker());
                    out.put("open-vault.lanes." + i + ".decimals", Integer.toString(lane.decimals()));
                }
            });
            out.put("escape-hatch.heartbeat-timeout-ms", Long.toString(heartbeatTimeoutMs));
            out.put("escape-hatch.forced-deadline-ms", Long.toString(forcedDeadlineMs));
            out.put("escape-hatch.max-pause-ms", Long.toString(maxPauseMs));
            out.put("exit-delay-ms", Long.toString(exitDelayMs));
            out.put("continuation-floor", continuationFloor.toString());
            derivationDigest.ifPresent(value -> out.put("derivation-digest", HEX.formatHex(value)));
            return out;
        }

        private static boolean known(String key) {
            return switch (key) {
                case "seed-tx", "shard-backend", "exit-delay-ms", "continuation-floor", "derivation-digest",
                     "escape-hatch.heartbeat-timeout-ms", "escape-hatch.forced-deadline-ms",
                     "escape-hatch.max-pause-ms", "open-vault.backend", "open-vault.continuation-floor" -> true;
                default -> indexed(key, "vaults.") || indexed(key, "open-vault.lanes.");
            };
        }

        private static boolean indexed(String key, String prefix) {
            if (!key.startsWith(prefix)) return false;
            String rest = key.substring(prefix.length());
            int dot = rest.indexOf('.');
            return dot > 0 && rest.substring(0, dot).chars().allMatch(Character::isDigit)
                    && List.of("asset", "ticker", "decimals").contains(rest.substring(dot + 1));
        }

        private static void requireContiguous(Map<String, String> fields, String prefix, int count) {
            long declared = fields.keySet().stream().filter(key -> key.startsWith(prefix))
                    .map(key -> key.substring(prefix.length(), key.indexOf('.', prefix.length()))).distinct().count();
            if (declared != count) {
                throw new IllegalArgumentException("gateway." + prefix + "N must be contiguous from 0 and each name"
                        + " an asset");
            }
        }
    }

    // ------------------------------------------------------------------ outputs

    /** A derived dedicated vault. */
    public record Vault(VaultPlan plan, Hash32 vaultId, byte[] scriptHash, String address, String shardSeed,
                        byte[] shardScriptHash, String shardAddress, List<byte[]> shardTokenNames) {
    }

    /** The derived open vault. */
    public record OpenVault(OpenVaultPlan plan, Hash32 openVaultId, byte[] scriptHash, String address,
                            byte[] exitDelegateHash, String shardSeed, byte[] shardScriptHash, String shardAddress) {
    }

    /** A dedicated vault's applied programs (flat): its validator and its shard script (policy and address). */
    public record VaultPrograms(byte[] vault, byte[] shard) {
    }

    /** The open vault's applied programs (flat). */
    public record OpenPrograms(byte[] vault, byte[] shard, byte[] exitDelegate) {
    }

    /**
     * The applied programs (flat) the deployment mints with and publishes as reference scripts: the exit-mode thread
     * policy and validator, and each vault's validator and shard script. Their hashes are the derived values.
     */
    public record Programs(byte[] exitPolicy, byte[] exitValidator, List<VaultPrograms> vaults,
                           Optional<OpenPrograms> openVault) {
    }

    /** Every derived value of a deployment, in derivation order, and the programs behind them. */
    public record Derived(Chain chain, Plan plan, Hash32 domainId, VaultPins.Anchor anchor, byte[] exitPolicyId,
                          byte[] inboxPolicyId, byte[] exitScriptHash, String exitAddress, byte[] exitThreadTokenName,
                          List<Vault> vaults, Optional<OpenVault> openVault, Programs programs) {
        /** The anchor thread's seed outpoint (seed output 0). */
        public String anchorSeed() {
            return HEX.formatHex(plan.seedTxId()) + "#0";
        }

        /** The exit-mode thread's seed outpoint (seed output 1). */
        public String exitSeed() {
            return HEX.formatHex(plan.seedTxId()) + "#1";
        }
    }

    /** SHA-256 of the derivation's version and of every template envelope it applies (ADR-072 D1). */
    public static byte[] derivationDigest() {
        byte[] cached = digest;
        if (cached == null) {
            MessageDigest sha = sha256();
            sha.update((VERSION + "\0").getBytes(StandardCharsets.US_ASCII));
            for (String template : TEMPLATES) {
                String name = template.substring(template.lastIndexOf('/') + 1);
                sha.update((name + "\0").getBytes(StandardCharsets.US_ASCII));
                sha.update(sha256().digest(program(template)));
            }
            digest = cached = sha.digest();
        }
        return cached.clone();
    }

    /**
     * Derives the deployment. Refuses with an {@link IllegalArgumentException} when the plan carries a derivation
     * digest that is not this library's (it was sealed for other templates).
     */
    public static Derived derive(Chain chain, Plan plan) {
        Objects.requireNonNull(chain, "chain");
        Objects.requireNonNull(plan, "plan");
        plan.derivationDigest().ifPresent(sealed -> {
            if (!Arrays.equals(sealed, derivationDigest())) {
                throw new IllegalArgumentException("gateway.derivation-digest " + HEX.formatHex(sealed) + " is not this"
                        + " distribution's derivation digest " + HEX.formatHex(derivationDigest()) + ": the plan was"
                        + " sealed for other gateway templates");
            }
        });
        int network = chain.addressNetworkId();
        byte[] seed = plan.seedTxId();
        ProofKeyLayout layout = chain.layout();
        // 1. the domain
        Hash32 domain = GatewayIds.domainId(network, chain.networkMagic(), chain.chainId(),
                Hash32.of(chain.effectiveGenesisId()), APPLICATION_ID, PROFILE_ID, PROFILE_VERSION);
        // 2. the anchor identity
        byte[] anchorPolicy = ShardBackend.scriptHash(FlatTemplates.applyData(
                program(DERIVATION_DIRECTORY + "AnchorThreadPolicy.plutus.json"), b(seed), i(0)));
        byte[] anchorScript = ShardBackend.scriptHash(FlatTemplates.applyData(
                program(DERIVATION_DIRECTORY + "AnchorValidatorV2.plutus.json"), b(anchorPolicy),
                i(chain.anchorMaxWindowMs())));
        VaultPins.Anchor anchor = new VaultPins.Anchor(anchorPolicy, chain.chainId().getBytes(StandardCharsets.UTF_8),
                anchorScript, chain.effectiveGenesisId(), ascii(chain.anchorApplicationId()),
                ascii(chain.commitmentProfile()), chain.formatFingerprint());
        // 3. the escape hatch
        byte[] exitPolicyFlat = FlatTemplates.applyData(
                program(DERIVATION_DIRECTORY + "ExitModeThreadPolicy.plutus.json"), b(seed), i(1));
        byte[] exitPolicy = ShardBackend.scriptHash(exitPolicyFlat);
        EscapeHatchScripts.Parameters inboxOnly = new EscapeHatchScripts.Parameters(domain, anchor, exitPolicy,
                new byte[28], plan.heartbeatTimeoutMs(), plan.forcedDeadlineMs(), plan.maxPauseMs(),
                layout.forcedKeyPrefix(), layout.domainStatusKey(), MAX_MINT_WINDOW_MS);
        byte[] inbox = EscapeHatchScripts.inboxHash(inboxOnly);
        EscapeHatchScripts.Parameters hatch = new EscapeHatchScripts.Parameters(domain, anchor, exitPolicy, inbox,
                plan.heartbeatTimeoutMs(), plan.forcedDeadlineMs(), plan.maxPauseMs(), layout.forcedKeyPrefix(),
                layout.domainStatusKey(), MAX_MINT_WINDOW_MS);
        byte[] exitScript = EscapeHatchScripts.exitModeHash(hatch);
        // 4-6. per dedicated vault: shard, vault, shard token names
        List<Vault> vaults = new ArrayList<>();
        List<VaultPrograms> vaultPrograms = new ArrayList<>();
        for (int v = 0; v < plan.vaults().size(); v++) {
            VaultPlan vaultPlan = plan.vaults().get(v);
            int seedIndex = FIRST_SHARD_SEED + v;
            ShardBackend.ShardScript shard = plan.shardBackend().derive(seed, seedIndex, network);
            DedicatedVaultScripts.Parameters vaultParameters = new DedicatedVaultScripts.Parameters(domain,
                    vaultPlan.asset(), network, anchor, shard.scriptHash(), exitPolicy, exitScript,
                    layout.claimKeyPrefix(), layout.depositKeyPrefix(), layout.exitKeyPrefix(),
                    layout.domainStatusKey(), MAX_SETTLE_BATCH, MAX_EXIT_BATCH, plan.continuationFloor(),
                    EXIT_DELAY_FLOOR_MS, EXIT_DELAY_CEILING_MS, plan.maxPauseMs());
            byte[] vaultHash = DedicatedVaultScripts.scriptHash(vaultParameters);
            vaultPrograms.add(new VaultPrograms(DedicatedVaultScripts.flat(vaultParameters), shard.flat()));
            List<byte[]> names = new ArrayList<>();
            for (int s = 0; s < SHARDS; s++) names.add(ShardBackend.shardTokenName(s, vaultHash));
            vaults.add(new Vault(vaultPlan, GatewayIds.vaultId(domain, vaultPlan.asset(), 0), vaultHash,
                    enterprise(vaultHash, network), HEX.formatHex(seed) + "#" + seedIndex, shard.scriptHash(),
                    enterprise(shard.scriptHash(), network), List.copyOf(names)));
        }
        // 7. the exit-mode thread token
        byte[] exitThreadName = exitScript.clone();
        // 8. the open vault
        List<OpenPrograms> openPrograms = new ArrayList<>();
        Optional<OpenVault> open = plan.openVault().map(openPlan -> {
            int seedIndex = FIRST_SHARD_SEED + plan.vaults().size();
            ShardBackend.ShardScript shard = plan.shardBackend().derive(seed, seedIndex, network);
            OpenVaultBackend.Scripts scripts = openPlan.backend().derive(new OpenVaultBackend.Parameters(domain,
                    network, anchor, shard.scriptHash(), exitPolicy, exitScript, layout.claimKeyPrefix(),
                    layout.depositKeyPrefix(), layout.exitKeyPrefix(), layout.domainStatusKey(), MAX_SETTLE_BATCH,
                    MAX_EXIT_BATCH, openPlan.continuationFloor(), EXIT_DELAY_FLOOR_MS, EXIT_DELAY_CEILING_MS,
                    plan.maxPauseMs()));
            OpenVaultBackend.requireWithinGuard(scripts);
            openPrograms.add(new OpenPrograms(scripts.vaultFlat(), shard.flat(), scripts.exitDelegateFlat()));
            return new OpenVault(openPlan, GatewayIds.openVaultId(domain), scripts.vaultHash(),
                    enterprise(scripts.vaultHash(), network), scripts.exitDelegateHash(),
                    HEX.formatHex(seed) + "#" + seedIndex, shard.scriptHash(),
                    enterprise(shard.scriptHash(), network));
        });
        Programs programs = new Programs(exitPolicyFlat, EscapeHatchScripts.exitModeFlat(hatch),
                List.copyOf(vaultPrograms), openPrograms.stream().findFirst());
        return new Derived(chain, plan, domain, anchor, exitPolicy, inbox, exitScript,
                enterprise(exitScript, network), exitThreadName, List.copyOf(vaults), open, programs);
    }

    // ------------------------------------------------------------------ the expansion

    /** The observer ids the expansion configures. */
    public static final String DEPOSITS = "deposits";
    public static final String PAYOUTS = "payouts";
    public static final String SHARD_BOOTSTRAP = "shardboot";
    public static final String ANCHOR = "anchor";
    public static final String EXIT_MODE = "exitmode";
    public static final String FORCED = "forced";
    public static final String LEDGER = "machines.asset-payments.";

    /**
     * The derived namespaces (ADR-072 D3), relative to the chain prefix: an entry ending with {@code .} covers every key
     * under it, any other entry exactly one key.
     */
    public static final List<String> DERIVED_NAMESPACES = List.of(
            LEDGER + "domain.", LEDGER + "vaults.", LEDGER + "open-vault.", LEDGER + "forced.",
            LEDGER + "deposit-observer-id", LEDGER + "payout-observer-id", LEDGER + "shard-bootstrap-observer-id",
            LEDGER + "anchor-observer-id", LEDGER + "exit-mode-observer-id", LEDGER + "exit-delay-ms",
            "observers." + DEPOSITS + ".", "observers." + PAYOUTS + ".", "observers." + SHARD_BOOTSTRAP + ".",
            "observers." + ANCHOR + ".", "observers." + EXIT_MODE + ".", "observers." + FORCED + ".",
            "anchor-profile.version", "anchor-profile.pinned.");

    /**
     * The derived consensus settings, keys relative to the chain prefix: the ledger's gateway blocks, the six observers,
     * the anchor ABI version and the pinned anchor identity. The anchor mode ({@code script}) is a sealed input that the
     * plan requires, not a derived key: a node that does not anchor has no view of it to compare.
     *
     * @param minStabilityDepth the ledger's {@code min-stability-depth}, which every observer it reads must share
     */
    public static Map<String, String> consensusSettings(Derived d, int minStabilityDepth) {
        Map<String, String> out = new TreeMap<>();
        Chain chain = d.chain();
        Plan plan = d.plan();
        String depth = Integer.toString(minStabilityDepth);
        Map<String, String> domain = new LinkedHashMap<>();
        domain.put("domain.address-network-id", Integer.toString(chain.addressNetworkId()));
        domain.put("domain.network-magic", Long.toString(chain.networkMagic()));
        domain.put("domain.genesis-id", HEX.formatHex(chain.effectiveGenesisId()));
        // the ledger
        out.put(LEDGER + "domain.address-network-id", domain.get("domain.address-network-id"));
        out.put(LEDGER + "domain.network-magic", domain.get("domain.network-magic"));
        out.put(LEDGER + "domain.genesis-id", domain.get("domain.genesis-id"));
        out.put(LEDGER + "deposit-observer-id", DEPOSITS);
        out.put(LEDGER + "payout-observer-id", PAYOUTS);
        out.put(LEDGER + "shard-bootstrap-observer-id", SHARD_BOOTSTRAP);
        out.put(LEDGER + "anchor-observer-id", ANCHOR);
        out.put(LEDGER + "exit-mode-observer-id", EXIT_MODE);
        out.put(LEDGER + "exit-delay-ms", Long.toString(plan.exitDelayMs()));
        out.put(LEDGER + "forced.observer-id", FORCED);
        out.put(LEDGER + "forced.deadline-ms", Long.toString(plan.forcedDeadlineMs()));
        out.put(LEDGER + "forced.heartbeat-timeout-ms", Long.toString(plan.heartbeatTimeoutMs()));
        for (int v = 0; v < d.vaults().size(); v++) {
            Vault vault = d.vaults().get(v);
            String k = LEDGER + "vaults." + v + ".";
            out.put(k + "asset", vault.plan().asset().toString());
            out.put(k + "script-hash", HEX.formatHex(vault.scriptHash()));
            out.put(k + "address", vault.address());
            out.put(k + "ticker", vault.plan().ticker());
            out.put(k + "decimals", Integer.toString(vault.plan().decimals()));
        }
        d.openVault().ifPresent(open -> {
            String k = LEDGER + "open-vault.";
            openPins(open).forEach((key, value) -> out.put(k + key, value));
            out.put(k + "continuation-floor", open.plan().continuationFloor().toString());
            for (int i = 0; i < open.plan().lanes().size(); i++) {
                Lane lane = open.plan().lanes().get(i);
                out.put(k + "lanes." + i + ".asset", lane.asset().toString());
                out.put(k + "lanes." + i + ".ticker", lane.ticker());
                out.put(k + "lanes." + i + ".decimals", Integer.toString(lane.decimals()));
            }
        });
        // the deposit, payout and shard-bootstrap observers
        Map<String, String> types = Map.of(DEPOSITS, "asset-vault-deposit-v1", PAYOUTS, "asset-vault-payout-v1",
                SHARD_BOOTSTRAP, "asset-shard-bootstrap-v1");
        for (String observer : List.of(DEPOSITS, PAYOUTS, SHARD_BOOTSTRAP)) {
            String o = "observers." + observer + ".";
            out.put(o + "type", types.get(observer));
            domain.forEach((key, value) -> out.put(o + key, value));
            out.put(o + "domain.chain-id", chain.chainId());
            out.put(o + "min-stability-depth", depth);
            if (!observer.equals(DEPOSITS)) out.put(o + "shard-backend", plan.shardBackend().id());
            for (int v = 0; v < d.vaults().size(); v++) {
                Vault vault = d.vaults().get(v);
                String k = o + "vaults." + v + ".";
                out.put(k + "asset", vault.plan().asset().toString());
                out.put(k + "script-hash", HEX.formatHex(vault.scriptHash()));
                out.put(k + "address", vault.address());
                if (!observer.equals(DEPOSITS)) {
                    out.put(k + "shard-policy-id", HEX.formatHex(vault.shardScriptHash()));
                    out.put(k + "shard-script-hash", HEX.formatHex(vault.shardScriptHash()));
                    out.put(k + "shard-address", vault.shardAddress());
                    out.put(k + "shard-seed", vault.shardSeed());
                }
            }
            d.openVault().ifPresent(open -> {
                openPins(open).forEach((key, value) -> out.put(o + "open-vault." + key, value));
                out.put(o + "open-vault.shard-seed", open.shardSeed());
            });
        }
        // the anchor observer and the pinned anchor
        Map<String, String> anchor = anchorPins(d);
        out.put("observers." + ANCHOR + ".type", "asset-anchor-v1");
        anchor.forEach((key, value) -> out.put("observers." + ANCHOR + ".anchor." + key, value));
        out.put("observers." + ANCHOR + ".min-stability-depth", depth);
        anchor.forEach((key, value) -> out.put("anchor-profile.pinned." + key, value));
        out.put("anchor-profile.version", "2");
        // the exit-mode observer
        String e = "observers." + EXIT_MODE + ".";
        out.put(e + "type", "asset-exit-mode-v1");
        out.put(e + "exit-mode.policy-id", HEX.formatHex(d.exitPolicyId()));
        out.put(e + "exit-mode.script-hash", HEX.formatHex(d.exitScriptHash()));
        out.put(e + "min-stability-depth", depth);
        // the forced-withdrawal observer
        String f = "observers." + FORCED + ".";
        out.put(f + "type", "asset-forced-withdrawal-v1");
        domain.forEach((key, value) -> out.put(f + key, value));
        out.put(f + "domain.chain-id", chain.chainId());
        out.put(f + "forced-inbox.policy-id", HEX.formatHex(d.inboxPolicyId()));
        out.put(f + "min-stability-depth", depth);
        return out;
    }

    /**
     * The executor's non-secret pins, keys relative to the chain prefix ({@code effects.executors.asset-settlement.*}):
     * node-local, without {@code owner}, fee wallets, reference-script outpoints or the slot settings, which later steps
     * set (ADR-072 D5).
     */
    public static Map<String, String> executorPins(Derived d) {
        Map<String, String> out = new TreeMap<>();
        String x = "effects.executors.asset-settlement.";
        Chain chain = d.chain();
        out.put(x + "domain.address-network-id", Integer.toString(chain.addressNetworkId()));
        out.put(x + "domain.network-magic", Long.toString(chain.networkMagic()));
        out.put(x + "domain.chain-id", chain.chainId());
        out.put(x + "domain.genesis-id", HEX.formatHex(chain.effectiveGenesisId()));
        out.put(x + "shard-backend", d.plan().shardBackend().id());
        for (int v = 0; v < d.vaults().size(); v++) {
            Vault vault = d.vaults().get(v);
            String k = x + "vaults." + v + ".";
            out.put(k + "asset", vault.plan().asset().toString());
            out.put(k + "script-hash", HEX.formatHex(vault.scriptHash()));
            out.put(k + "address", vault.address());
            out.put(k + "shard-policy-id", HEX.formatHex(vault.shardScriptHash()));
            out.put(k + "shard-script-hash", HEX.formatHex(vault.shardScriptHash()));
            out.put(k + "shard-address", vault.shardAddress());
            out.put(k + "shard-seed", vault.shardSeed());
        }
        anchorPins(d).forEach((key, value) -> out.put(x + "anchor." + key, value));
        out.put(x + "exit-mode.policy-id", HEX.formatHex(d.exitPolicyId()));
        out.put(x + "exit-mode.script-hash", HEX.formatHex(d.exitScriptHash()));
        out.put(x + "continuation-floor", d.plan().continuationFloor().toString());
        out.put(x + "forced-inbox.policy-id", HEX.formatHex(d.inboxPolicyId()));
        out.put(x + "heartbeat-timeout-ms", Long.toString(d.plan().heartbeatTimeoutMs()));
        out.put(x + "forced-deadline-ms", Long.toString(d.plan().forcedDeadlineMs()));
        out.put(x + "max-mint-window-ms", Long.toString(MAX_MINT_WINDOW_MS));
        out.put(x + "max-pause-ms", Long.toString(d.plan().maxPauseMs()));
        d.openVault().ifPresent(open -> {
            openPins(open).forEach((key, value) -> out.put(x + "open-vault." + key, value));
            out.put(x + "open-vault.shard-seed", open.shardSeed());
            out.put(x + "open-vault.exit-delegate-hash", HEX.formatHex(open.exitDelegateHash()));
            out.put(x + "open-vault.continuation-floor", open.plan().continuationFloor().toString());
        });
        return out;
    }

    /** The lines an operator reads out and compares (ADR-072 D5): assets, addresses, seeds, timeouts, digest. */
    public static List<String> summary(Derived d) {
        List<String> lines = new ArrayList<>();
        lines.add("gateway domain " + d.domainId().hex() + " on network magic " + d.chain().networkMagic()
                + ", genesis " + HEX.formatHex(d.chain().effectiveGenesisId()));
        lines.add("seed transaction " + HEX.formatHex(d.plan().seedTxId()) + " with " + d.plan().seedOutputs()
                + " seed outputs (0 anchor, 1 exit-mode thread, then the shards)");
        lines.add("anchor thread policy " + HEX.formatHex(d.anchor().threadPolicyId()) + ", validator "
                + HEX.formatHex(d.anchor().scriptHash()));
        lines.add("exit-mode thread policy " + HEX.formatHex(d.exitPolicyId()) + ", validator "
                + HEX.formatHex(d.exitScriptHash()) + ", forced inbox " + HEX.formatHex(d.inboxPolicyId()));
        for (Vault vault : d.vaults()) {
            lines.add("vault " + vault.plan().ticker() + " (" + vault.plan().asset() + ") " + vault.address()
                    + ", shard " + HEX.formatHex(vault.shardScriptHash()) + " from " + vault.shardSeed());
        }
        d.openVault().ifPresent(open -> lines.add("open vault (" + open.plan().backend().id() + ") " + open.address()
                + ", shard " + HEX.formatHex(open.shardScriptHash()) + " from " + open.shardSeed()));
        lines.add("timeouts: heartbeat " + d.plan().heartbeatTimeoutMs() + " ms, forced deadline "
                + d.plan().forcedDeadlineMs() + " ms, max pause " + d.plan().maxPauseMs() + " ms, exit delay "
                + d.plan().exitDelayMs() + " ms");
        lines.add("derivation digest " + HEX.formatHex(derivationDigest()));
        return List.copyOf(lines);
    }

    private static Map<String, String> anchorPins(Derived d) {
        Map<String, String> anchor = new LinkedHashMap<>();
        VaultPins.Anchor a = d.anchor();
        anchor.put("thread-policy-id", HEX.formatHex(a.threadPolicyId()));
        anchor.put("thread-asset-name", HEX.formatHex(a.threadAssetName()));
        anchor.put("script-hash", HEX.formatHex(a.scriptHash()));
        anchor.put("genesis-id", HEX.formatHex(a.genesisId()));
        anchor.put("application-id", d.chain().anchorApplicationId());
        anchor.put("commitment-profile", d.chain().commitmentProfile());
        anchor.put("format-fingerprint", HEX.formatHex(a.formatFingerprint()));
        return anchor;
    }

    private static Map<String, String> openPins(OpenVault open) {
        Map<String, String> pins = new LinkedHashMap<>();
        pins.put("script-hash", HEX.formatHex(open.scriptHash()));
        pins.put("address", open.address());
        pins.put("shard-policy", HEX.formatHex(open.shardScriptHash()));
        pins.put("shard-address", open.shardAddress());
        pins.put("backend", open.plan().backend().id());
        return pins;
    }

    // ------------------------------------------------------------------ helpers

    /** The canonical bech32 enterprise address of a script hash on {@code addressNetworkId}. */
    static String enterprise(byte[] scriptHash, int addressNetworkId) {
        byte[] bytes = new byte[29];
        bytes[0] = (byte) (0x70 | addressNetworkId);
        System.arraycopy(scriptHash, 0, bytes, 1, 28);
        return new Address(addressNetworkId == 1 ? "addr" : "addr_test", bytes).toBech32();
    }

    /** The unwrapped flat program of a template envelope. */
    static byte[] program(String resource) {
        try (InputStream in = GatewayDerivation.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("gateway template missing: " + resource);
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return ShardBackend.unwrapBytes(ShardBackend.unwrapBytes(HEX.parseHex(matcher.group(1))));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    private static byte[] b(byte[] value) {
        return FlatTemplates.cborBytes(value);
    }

    private static byte[] i(long value) {
        return FlatTemplates.cborUnsigned(value);
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }

    private static String required(Map<String, String> fields, String key) {
        String value = fields.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("gateway." + key + " is required");
        return value.trim();
    }

    private static long number(String value, long min, long max, String field) {
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("gateway." + field + " must be a whole number", invalid);
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("gateway." + field + " must be within [" + min + ", " + max + "]");
        }
        return parsed;
    }

    private static byte[] hex(String value, int length, String field) {
        String trimmed = value == null ? "" : value.trim();
        if (!trimmed.matches("[0-9a-f]{" + (2 * length) + "}")) {
            throw new IllegalArgumentException("gateway." + field + " must be " + length + " bytes of lowercase hex");
        }
        return HEX.parseHex(trimmed);
    }

    private static AssetId asset(String value, String field) {
        String trimmed = value == null ? "" : value.trim();
        if ("lovelace".equals(trimmed)) return AssetId.ADA;
        int dot = trimmed.indexOf('.');
        if (dot != 56 || !trimmed.equals(trimmed.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("gateway." + field + " must be lovelace or <policy id hex>.<asset name"
                    + " hex>");
        }
        try {
            return AssetId.of(HEX.parseHex(trimmed.substring(0, dot)), HEX.parseHex(trimmed.substring(dot + 1)));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("gateway." + field + ": " + invalid.getMessage(), invalid);
        }
    }
}
