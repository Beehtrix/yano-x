package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.AssetId;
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
 * Derives a dedicated vault's {@code AssetVaultValidator} from its parameters, without a UPLC toolchain, so a settling
 * node checks at startup that the pinned vault script is the one its key layout and pins give (ADR-066 D8, Codex N3),
 * as the exit app's manifest derivation does. The parameters are, in order: the domain, the asset's policy and name,
 * the ordinal 0, the address network, the anchor identity (seven fields), the shard policy, the exit-mode thread's
 * policy and script hash, the claim and deposit key prefixes, the exit key prefix, the status key, the batch caps,
 * the continuation floor, the exit-delay bounds and the maximum pause. The template is the on-chain module's
 * committed envelope; no hash is hard-coded.
 */
public final class DedicatedVaultScripts {
    static final String TEMPLATE = "META-INF/yano/asset-gateway/dedicated-vault-templates/"
            + "AssetVaultValidator.plutus.json";
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");
    private static volatile byte[] template;

    private DedicatedVaultScripts() {
    }

    /** A dedicated vault's script parameters. */
    public record Parameters(Hash32 domainId, AssetId asset, int networkId, VaultPins.Anchor anchor,
                             byte[] shardPolicyId, byte[] exitPolicyId, byte[] exitScriptHash, byte[] claimKeyPrefix,
                             byte[] depositKeyPrefix, byte[] exitKeyPrefix, byte[] domainStatusKey, int maxSettleBatch,
                             int maxExitBatch, BigInteger continuationFloor, long exitDelayFloorMs,
                             long exitDelayCeilingMs, long maxPauseMs) {
        public Parameters {
            Objects.requireNonNull(domainId, "domain id");
            Objects.requireNonNull(asset, "asset");
            Objects.requireNonNull(anchor, "anchor");
            shardPolicyId = shardPolicyId.clone();
            exitPolicyId = exitPolicyId.clone();
            exitScriptHash = exitScriptHash.clone();
            claimKeyPrefix = claimKeyPrefix.clone();
            depositKeyPrefix = depositKeyPrefix.clone();
            exitKeyPrefix = exitKeyPrefix.clone();
            domainStatusKey = domainStatusKey.clone();
            Objects.requireNonNull(continuationFloor, "continuation floor");
        }
    }

    /** The hash of {@code AssetVaultValidator} for these parameters. */
    public static byte[] scriptHash(Parameters p) {
        return ShardBackend.scriptHash(flat(p));
    }

    /** The applied {@code AssetVaultValidator} program for these parameters (flat), as a reference script holds it. */
    public static byte[] flat(Parameters p) {
        VaultPins.Anchor a = p.anchor();
        return FlatTemplates.applyData(template(), b(p.domainId().bytes()),
                b(p.asset().policyId()), b(p.asset().assetName()), i(0), i(p.networkId()), b(a.threadPolicyId()),
                b(a.threadAssetName()), b(a.scriptHash()), b(a.genesisId()), b(a.applicationId()),
                b(a.commitmentProfile()), b(a.formatFingerprint()), b(p.shardPolicyId()), b(p.exitPolicyId()),
                b(p.exitScriptHash()), b(p.claimKeyPrefix()), b(p.depositKeyPrefix()), b(p.exitKeyPrefix()),
                b(p.domainStatusKey()), i(p.maxSettleBatch()), i(p.maxExitBatch()),
                i(p.continuationFloor().longValueExact()), i(p.exitDelayFloorMs()), i(p.exitDelayCeilingMs()),
                i(p.maxPauseMs()));
    }

    /** Refuses (with the derived hash) unless the vault derived from {@code p} is {@code pinnedScriptHash}. */
    public static void requireDerived(Parameters p, byte[] pinnedScriptHash) {
        byte[] derived = scriptHash(p);
        if (!Arrays.equals(derived, pinnedScriptHash)) {
            throw new IllegalArgumentException("the dedicated vault derived from its parameters and key layout is "
                    + HexFormat.of().formatHex(derived) + ", not the pinned script hash "
                    + HexFormat.of().formatHex(pinnedScriptHash));
        }
    }

    private static byte[] template() {
        byte[] loaded = template;
        if (loaded == null) {
            try (InputStream in = DedicatedVaultScripts.class.getClassLoader().getResourceAsStream(TEMPLATE)) {
                if (in == null) throw new IllegalStateException("dedicated vault template missing: " + TEMPLATE);
                Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                if (!matcher.find()) throw new IllegalStateException("no cborHex in " + TEMPLATE);
                template = loaded = ShardBackend.unwrapBytes(ShardBackend.unwrapBytes(
                        HexFormat.of().parseHex(matcher.group(1))));
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }
        return loaded;
    }

    private static byte[] b(byte[] value) {
        return FlatTemplates.cborBytes(value);
    }

    /** The Plutus Data CBOR of a non-negative integer, shortest form. */
    private static byte[] i(long value) {
        if (value < 24) return new byte[] {(byte) value};
        int size = value < 0x100 ? 1 : value < 0x10000 ? 2 : value < 0x1_0000_0000L ? 4 : 8;
        byte[] out = new byte[1 + size];
        out[0] = (byte) (switch (size) {
            case 1 -> 0x18;
            case 2 -> 0x19;
            case 4 -> 0x1a;
            default -> 0x1b;
        });
        for (int k = 0; k < size; k++) out[1 + k] = (byte) (value >>> (8 * (size - 1 - k)));
        return out;
    }
}
