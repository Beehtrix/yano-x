package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The two interchangeable backends of the ADR-065 open vault (D15): the exit delegate {@code e} and the open vault
 * script, julc ({@code OpenVaultExitDelegate}, {@code OpenVaultValidator}) or Aiken ({@code open_vault_exit.ak},
 * {@code open_vault.ak}, the default: its applied script is the smaller one, {@code BUDGETS.md}). Both take the same
 * parameters in the same order and enforce the same rules; they differ only in their bytes, so the backend determines
 * {@code e}, the open vault hash and its enterprise address. The genesis setting {@code open-vault.backend} selects
 * both.
 *
 * <p>{@link #derive} applies the committed templates (the on-chain module's shipped envelopes, copied into this
 * library at build time) in the D1/D14 order: {@code e} first, from the open vault's parameters, then the open vault,
 * which also takes {@code e}'s hash as its last parameter. A node whose pinned hashes are not these fails startup
 * ({@link #requireDerived}). No script hash is hard-coded anywhere: every hash is derived from the envelopes.
 */
public enum OpenVaultBackend {
    JULC("julc", "OpenVaultExitDelegate.plutus.json", "OpenVaultValidator.plutus.json"),
    AIKEN("aiken", "OpenVaultExitDelegateAiken.plutus.json", "OpenVaultValidatorAiken.plutus.json");

    /** The backend when {@code open-vault.backend} is not set (D15: the smaller applied script). */
    public static final OpenVaultBackend DEFAULT = AIKEN;

    /**
     * The applied-script size guard of the gateway's custody scripts ({@code GatewayBudgetTest}, ADR-065 D14): a
     * selected backend whose applied open vault or exit delegate reaches it is refused at startup.
     */
    public static final int SIZE_GUARD_BYTES = 15_500;

    static final String TEMPLATE_DIRECTORY = "META-INF/yano/asset-gateway/open-vault-templates/";
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

    private final String id;
    private final String delegateResource;
    private final String vaultResource;
    private volatile byte[] delegateTemplate;
    private volatile byte[] vaultTemplate;

    OpenVaultBackend(String id, String delegateResource, String vaultResource) {
        this.id = id;
        this.delegateResource = TEMPLATE_DIRECTORY + delegateResource;
        this.vaultResource = TEMPLATE_DIRECTORY + vaultResource;
    }

    /** The setting value: {@code aiken} or {@code julc}. */
    public String id() {
        return id;
    }

    /** Parses an {@code open-vault.backend} value (case-sensitive, trimmed); blank or absent is the default. */
    public static OpenVaultBackend parse(String value) {
        if (value == null || value.isBlank()) return DEFAULT;
        String trimmed = value.trim();
        for (OpenVaultBackend backend : values()) {
            if (backend.id.equals(trimmed)) return backend;
        }
        throw new IllegalArgumentException("open-vault.backend must be aiken or julc, not '" + trimmed + "'");
    }

    /**
     * The open vault's parameters (D3): {@code AssetVaultValidator}'s without the asset policy, asset name and vault
     * ordinal, in that validator's order. The lane ordinal 1 is a constant of the scripts.
     */
    public record Parameters(Hash32 domainId, int addressNetworkId, VaultPins.Anchor anchor, byte[] shardPolicyId,
                             byte[] exitModePolicyId, byte[] exitModeScriptHash, byte[] claimKeyPrefix,
                             byte[] depositKeyPrefix, byte[] exitKeyPrefix, byte[] domainStatusKey,
                             int maxSettleBatch, int maxExitBatch, BigInteger continuationFloor,
                             long exitDelayFloorMs, long exitDelayCeilingMs, long maxPauseMs) {
        /** The longest byte parameter: one Plutus Data byte-string chunk in the applied scripts' encoding. */
        public static final int MAX_PARAMETER_BYTES = 64;

        public Parameters {
            Objects.requireNonNull(domainId, "domain id");
            Objects.requireNonNull(anchor, "anchor");
            Objects.requireNonNull(continuationFloor, "continuation floor");
            if (addressNetworkId < 0 || addressNetworkId > 15) throw new IllegalArgumentException("network id");
            for (byte[] value : new byte[][] {anchor.threadAssetName(), anchor.genesisId(), anchor.applicationId(),
                    anchor.commitmentProfile(), anchor.formatFingerprint(), shardPolicyId, exitModePolicyId,
                    exitModeScriptHash, claimKeyPrefix, depositKeyPrefix, exitKeyPrefix, domainStatusKey}) {
                if (value == null || value.length > MAX_PARAMETER_BYTES) {
                    throw new IllegalArgumentException("an open-vault byte parameter is at most " + MAX_PARAMETER_BYTES
                            + " bytes");
                }
            }
            if (shardPolicyId.length != 28 || exitModePolicyId.length != 28 || exitModeScriptHash.length != 28) {
                throw new IllegalArgumentException("policy ids and script hashes are 28 bytes");
            }
            if (maxSettleBatch < 1 || maxExitBatch < 1 || continuationFloor.signum() <= 0 || exitDelayFloorMs < 0
                    || exitDelayCeilingMs < exitDelayFloorMs || maxPauseMs < 0) {
                throw new IllegalArgumentException("open-vault profile values are out of range");
            }
            shardPolicyId = shardPolicyId.clone();
            exitModePolicyId = exitModePolicyId.clone();
            exitModeScriptHash = exitModeScriptHash.clone();
            claimKeyPrefix = claimKeyPrefix.clone();
            depositKeyPrefix = depositKeyPrefix.clone();
            exitKeyPrefix = exitKeyPrefix.clone();
            domainStatusKey = domainStatusKey.clone();
        }

        @Override
        public byte[] shardPolicyId() {
            return shardPolicyId.clone();
        }

        @Override
        public byte[] exitModePolicyId() {
            return exitModePolicyId.clone();
        }

        @Override
        public byte[] exitModeScriptHash() {
            return exitModeScriptHash.clone();
        }

        @Override
        public byte[] claimKeyPrefix() {
            return claimKeyPrefix.clone();
        }

        @Override
        public byte[] depositKeyPrefix() {
            return depositKeyPrefix.clone();
        }

        @Override
        public byte[] exitKeyPrefix() {
            return exitKeyPrefix.clone();
        }

        @Override
        public byte[] domainStatusKey() {
            return domainStatusKey.clone();
        }

        /** {@code OpenVaultId} of this domain (D2). */
        public Hash32 openVaultId() {
            return GatewayIds.openVaultId(domainId);
        }

        /** The Data CBOR of each parameter of {@code e} (and the open vault before {@code e}'s hash), in order. */
        byte[][] data() {
            return new byte[][] {
                    b(domainId.bytes()), i(addressNetworkId), b(anchor.threadPolicyId()), b(anchor.threadAssetName()),
                    b(anchor.scriptHash()), b(anchor.genesisId()), b(anchor.applicationId()),
                    b(anchor.commitmentProfile()), b(anchor.formatFingerprint()), b(shardPolicyId),
                    b(exitModePolicyId), b(exitModeScriptHash), b(claimKeyPrefix), b(depositKeyPrefix),
                    b(exitKeyPrefix), b(domainStatusKey), i(maxSettleBatch), i(maxExitBatch),
                    i(continuationFloor.longValueExact()), i(exitDelayFloorMs), i(exitDelayCeilingMs), i(maxPauseMs)};
        }

        private static byte[] b(byte[] value) {
            return FlatTemplates.cborBytes(value);
        }

        private static byte[] i(long value) {
            if (value < 0) throw new IllegalArgumentException("open-vault parameters are non-negative");
            if (value < 24) return new byte[] {(byte) value};
            if (value < 256) return new byte[] {0x18, (byte) value};
            if (value < 65_536) return new byte[] {0x19, (byte) (value >> 8), (byte) value};
            if (value < 4_294_967_296L) {
                return new byte[] {0x1a, (byte) (value >> 24), (byte) (value >> 16), (byte) (value >> 8), (byte) value};
            }
            byte[] out = new byte[9];
            out[0] = 0x1b;
            for (int k = 0; k < 8; k++) out[8 - k] = (byte) (value >>> (8 * k));
            return out;
        }
    }

    /** The derived scripts: {@code e} and the open vault (parameterized flat programs and hashes) and its address. */
    public record Scripts(OpenVaultBackend backend, byte[] exitDelegateFlat, byte[] exitDelegateHash,
                          byte[] vaultFlat, byte[] vaultHash, byte[] vaultAddress) {
        public Scripts {
            Objects.requireNonNull(backend, "backend");
            exitDelegateFlat = exitDelegateFlat.clone();
            exitDelegateHash = exitDelegateHash.clone();
            vaultFlat = vaultFlat.clone();
            vaultHash = vaultHash.clone();
            vaultAddress = vaultAddress.clone();
        }

        @Override
        public byte[] exitDelegateFlat() {
            return exitDelegateFlat.clone();
        }

        @Override
        public byte[] exitDelegateHash() {
            return exitDelegateHash.clone();
        }

        @Override
        public byte[] vaultFlat() {
            return vaultFlat.clone();
        }

        @Override
        public byte[] vaultHash() {
            return vaultHash.clone();
        }

        @Override
        public byte[] vaultAddress() {
            return vaultAddress.clone();
        }

        /** The open vault as the ledger stores it (the CBOR byte string of its flat program), hex. */
        public String vaultCborHex() {
            return HexFormat.of().formatHex(FlatTemplates.cborBytes(vaultFlat));
        }

        /** {@code e} as the ledger stores it, hex. */
        public String exitDelegateCborHex() {
            return HexFormat.of().formatHex(FlatTemplates.cborBytes(exitDelegateFlat));
        }
    }

    /** {@code e}, then the open vault with {@code e}'s hash, then its enterprise address (D1 derivation order). */
    public Scripts derive(Parameters parameters) {
        byte[][] params = parameters.data();
        byte[] delegate = FlatTemplates.applyData(template(true), params);
        byte[] delegateHash = ShardBackend.scriptHash(delegate);
        byte[][] vaultParams = Arrays.copyOf(params, params.length + 1);
        vaultParams[params.length] = FlatTemplates.cborBytes(delegateHash);
        byte[] vault = FlatTemplates.applyData(template(false), vaultParams);
        byte[] vaultHash = ShardBackend.scriptHash(vault);
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | parameters.addressNetworkId());
        System.arraycopy(vaultHash, 0, address, 1, 28);
        return new Scripts(this, delegate, delegateHash, vault, vaultHash, address);
    }

    /**
     * Startup (ADR-065 D6, D15): fails unless {@code pinnedVaultHash} is this backend's open vault for
     * {@code parameters} (its {@code continuationFloor} included) and, when given, {@code pinnedExitDelegateHash} is its
     * {@code e}.
     */
    public Scripts requireDerived(Parameters parameters, byte[] pinnedVaultHash, byte[] pinnedExitDelegateHash) {
        Scripts scripts = derive(parameters);
        requireWithinGuard(scripts);
        if (!Arrays.equals(scripts.vaultHash(), pinnedVaultHash)) {
            throw new IllegalArgumentException("open-vault.script-hash is not the " + id + " open vault of these"
                    + " parameters (expected " + HexFormat.of().formatHex(scripts.vaultHash()) + ")");
        }
        if (pinnedExitDelegateHash != null && !Arrays.equals(scripts.exitDelegateHash(), pinnedExitDelegateHash)) {
            throw new IllegalArgumentException("open-vault.exit-delegate-hash is not the " + id + " exit delegate of"
                    + " these parameters (expected " + HexFormat.of().formatHex(scripts.exitDelegateHash()) + ")");
        }
        return scripts;
    }

    /**
     * Fails when the applied open vault or exit delegate of this deployment's parameters is not below
     * {@link #SIZE_GUARD_BYTES}: such a script leaves no room in a transaction for its batches (D14).
     */
    public static void requireWithinGuard(Scripts scripts) {
        int vault = scripts.vaultFlat().length;
        int delegate = scripts.exitDelegateFlat().length;
        if (vault >= SIZE_GUARD_BYTES || delegate >= SIZE_GUARD_BYTES) {
            throw new IllegalArgumentException("the " + scripts.backend().id() + " open vault applied to this"
                    + " deployment's parameters is " + vault + " bytes (exit delegate " + delegate + "), not below the "
                    + SIZE_GUARD_BYTES + "-byte guard; select open-vault.backend = aiken, the smaller backend (D15)");
        }
    }

    private byte[] template(boolean delegate) {
        if (delegate) {
            byte[] loaded = delegateTemplate;
            if (loaded == null) delegateTemplate = loaded = load(delegateResource);
            return loaded;
        }
        byte[] loaded = vaultTemplate;
        if (loaded == null) vaultTemplate = loaded = load(vaultResource);
        return loaded;
    }

    private static byte[] load(String resource) {
        try (InputStream in = OpenVaultBackend.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("open-vault template missing from the classpath: " + resource);
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return ShardBackend.unwrapBytes(ShardBackend.unwrapBytes(HexFormat.of().parseHex(matcher.group(1))));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }
}
