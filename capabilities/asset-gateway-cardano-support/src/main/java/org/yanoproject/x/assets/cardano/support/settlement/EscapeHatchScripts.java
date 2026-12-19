package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.EscapeHatchParameters;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Derives the escape hatch's two scripts (ADR-059 D4 step 3) from their configured parameters, without a UPLC
 * toolchain, so a node checks at startup that the timeouts, the key prefixes and the pins it was given are the ones
 * the pinned scripts enforce:
 * <ul>
 *   <li>{@code ForcedInboxValidator(domain, anchor identity, exitModeThreadPolicyId, forcedKeyPrefix,
 *       maxMintWindowMs)}, whose hash is the inbox policy id;</li>
 *   <li>{@code ExitModeThreadValidator(exitModeThreadPolicyId, anchor identity, forcedInboxPolicyId,
 *       heartbeatTimeoutMs, forcedDeadlineMs, maxPauseMs, forcedKeyPrefix, domainStatusKey)}.</li>
 * </ul>
 * The templates are the on-chain module's committed envelopes; no hash is hard-coded.
 */
public final class EscapeHatchScripts {
    static final String TEMPLATE_DIRECTORY = "META-INF/yano/asset-gateway/escape-hatch-templates/";
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");
    private static volatile byte[] inboxTemplate;
    private static volatile byte[] exitModeTemplate;

    private EscapeHatchScripts() {
    }

    /** The parameters of both scripts. */
    public record Parameters(Hash32 domainId, VaultPins.Anchor anchor, byte[] exitPolicyId, byte[] inboxPolicyId,
                             long heartbeatTimeoutMs, long forcedDeadlineMs, long maxPauseMs, byte[] forcedKeyPrefix,
                             byte[] domainStatusKey, long maxMintWindowMs) {
        public Parameters {
            Objects.requireNonNull(domainId, "domain id");
            Objects.requireNonNull(anchor, "anchor");
            exitPolicyId = Objects.requireNonNull(exitPolicyId, "exit-mode policy id").clone();
            inboxPolicyId = Objects.requireNonNull(inboxPolicyId, "inbox policy id").clone();
            forcedKeyPrefix = Objects.requireNonNull(forcedKeyPrefix, "forced key prefix").clone();
            domainStatusKey = Objects.requireNonNull(domainStatusKey, "domain status key").clone();
            if (heartbeatTimeoutMs < 0 || forcedDeadlineMs < 0 || maxPauseMs < 0 || maxMintWindowMs < 0) {
                throw new IllegalArgumentException("escape-hatch timings are non-negative");
            }
        }
    }

    /** The hash of {@code ForcedInboxValidator} for these parameters: the inbox policy id it would have. */
    public static byte[] inboxHash(Parameters p) {
        VaultPins.Anchor a = p.anchor();
        return ShardBackend.scriptHash(FlatTemplates.applyData(inbox(), b(p.domainId().bytes()),
                b(a.threadPolicyId()), b(a.threadAssetName()), b(a.scriptHash()), b(a.genesisId()),
                b(a.applicationId()), b(a.commitmentProfile()), b(a.formatFingerprint()), b(p.exitPolicyId()),
                b(p.forcedKeyPrefix()), i(p.maxMintWindowMs())));
    }

    /** The hash of {@code ExitModeThreadValidator} for these parameters. */
    public static byte[] exitModeHash(Parameters p) {
        return ShardBackend.scriptHash(exitModeFlat(p));
    }

    /** The applied {@code ExitModeThreadValidator} program for these parameters (flat). */
    public static byte[] exitModeFlat(Parameters p) {
        VaultPins.Anchor a = p.anchor();
        return FlatTemplates.applyData(exitMode(), b(p.exitPolicyId()),
                b(a.threadPolicyId()), b(a.threadAssetName()), b(a.scriptHash()), b(a.genesisId()),
                b(a.applicationId()), b(a.commitmentProfile()), b(a.formatFingerprint()), b(p.inboxPolicyId()),
                i(p.heartbeatTimeoutMs()), i(p.forcedDeadlineMs()), i(p.maxPauseMs()), b(p.forcedKeyPrefix()),
                b(p.domainStatusKey()));
    }

    /**
     * Refuses (with the reason) unless the timeouts are within D8g §8 and the derived inbox and thread validator are
     * the pinned {@code inboxPolicyId} and {@code pinnedExitScriptHash}.
     */
    public static void requireDerived(Parameters p, byte[] pinnedExitScriptHash) {
        String bounds = EscapeHatchParameters.refusal(p.forcedDeadlineMs(), p.heartbeatTimeoutMs(), 0, 0);
        if (bounds != null) throw new IllegalArgumentException(bounds);
        byte[] inbox = inboxHash(p);
        if (!Arrays.equals(inbox, p.inboxPolicyId())) {
            throw new IllegalArgumentException("the forced inbox derived from the domain, the anchor, the exit-mode"
                    + " policy, the forced key prefix and the mint window is " + HexFormat.of().formatHex(inbox)
                    + ", not the pinned inbox policy " + HexFormat.of().formatHex(p.inboxPolicyId()));
        }
        byte[] exit = exitModeHash(p);
        if (!Arrays.equals(exit, pinnedExitScriptHash)) {
            throw new IllegalArgumentException("the exit-mode thread validator derived from the anchor, the inbox, the"
                    + " heartbeat timeout, the forced deadline, the max pause, the forced key prefix and the status"
                    + " key is " + HexFormat.of().formatHex(exit) + ", not the pinned exit-mode script hash "
                    + HexFormat.of().formatHex(pinnedExitScriptHash));
        }
    }

    private static byte[] inbox() {
        byte[] loaded = inboxTemplate;
        if (loaded == null) inboxTemplate = loaded = load("ForcedInboxValidator.plutus.json");
        return loaded;
    }

    private static byte[] exitMode() {
        byte[] loaded = exitModeTemplate;
        if (loaded == null) exitModeTemplate = loaded = load("ExitModeThreadValidator.plutus.json");
        return loaded;
    }

    private static byte[] load(String name) {
        String resource = TEMPLATE_DIRECTORY + name;
        try (InputStream in = EscapeHatchScripts.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("escape-hatch template missing: " + resource);
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return ShardBackend.unwrapBytes(ShardBackend.unwrapBytes(HexFormat.of().parseHex(matcher.group(1))));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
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
