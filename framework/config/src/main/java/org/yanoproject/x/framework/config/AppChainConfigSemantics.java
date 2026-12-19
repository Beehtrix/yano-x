package org.yanoproject.x.framework.config;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Startup-safe framework rules shared by the runtime and resolved-mode tooling. */
public final class AppChainConfigSemantics {
    private static final String PROPOSER_MAX_MESSAGES = "block.proposer-max-messages";

    private AppChainConfigSemantics() {
    }

    /** Validate the side-effect-free subset of runtime startup and return normalized members. */
    public static Set<String> validate(AppChainConfig config) {
        if (config.signingKeyHex() == null || config.signingKeyHex().isBlank()) {
            throw new IllegalArgumentException("app-chain signing key is required");
        }
        validateSigningKeySpec(config.signingKeyHex());
        Set<String> members = normalizeMemberKeys(config.memberKeysHex());
        if (config.threshold() < 1 || config.threshold() > members.size()) {
            throw new IllegalArgumentException("Finality threshold " + config.threshold()
                    + " must be in [1, " + members.size() + "]");
        }
        String proposer = config.proposerKeyHex().toLowerCase(Locale.ROOT);
        if (!proposer.isEmpty() && !members.contains(proposer)) {
            throw new IllegalArgumentException(
                    "Configured proposer " + safePublicIdentity(proposer)
                            + " is not in the member list");
        }
        validateFixedProposer(config, members);
        if (config.anchor() != null && config.anchor().enabled()
                && config.anchor().signingKeyHex().isBlank()) {
            throw new IllegalArgumentException(
                    "anchor.signing-key is required when anchoring is enabled");
        }
        validateProposerMaxMessages(config);
        return members;
    }

    /**
     * ADR-073 D9: the fixed mode's proposer F is committed in the consensus profile, so it must be a member's key,
     * whether it comes from the configured proposer or from {@code sequencer.proposer}.
     */
    private static void validateFixedProposer(AppChainConfig config, Set<String> members) {
        if (!AppChainConsensusProfile.FIXED_SEQUENCER_MODE.equals(config.sequencerModeId())) {
            return;
        }
        String fixed = config.fixedProposerKeyHex();
        if (fixed.isEmpty()) {
            throw new IllegalArgumentException("the fixed sequencer mode needs sequencer.proposer, a member's key");
        }
        if (!members.contains(fixed)) {
            throw new IllegalArgumentException(
                    "Fixed proposer " + safePublicIdentity(fixed) + " is not in the member list");
        }
    }

    /** {@code block.proposer-max-messages}, when set: a whole number in 1..{@code block.max-messages}. */
    private static void validateProposerMaxMessages(AppChainConfig config) {
        String configured = config.pluginSettings().get(PROPOSER_MAX_MESSAGES);
        if (configured == null || configured.isBlank()) {
            return;
        }
        long value;
        try {
            value = Long.parseLong(configured.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException(PROPOSER_MAX_MESSAGES + " must be a whole number: " + configured);
        }
        if (value < 1 || value > config.maxBlockMessages()) {
            throw new IllegalArgumentException(PROPOSER_MAX_MESSAGES + " must be 1.." + config.maxBlockMessages()
                    + " (block.max-messages): " + configured);
        }
    }

    public static Set<String> normalizeMemberKeys(Set<String> keys) {
        Set<String> normalized = new LinkedHashSet<>();
        if (keys != null) {
            for (String key : keys) {
                String candidate = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
                if (!candidate.matches("[0-9a-f]{64}")) {
                    throw new IllegalArgumentException(
                            "App-chain member key must be a 32-byte hex Ed25519 public key: "
                                    + safePublicIdentity(candidate));
                }
                normalized.add(candidate);
            }
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("App-chain member list must not be empty");
        }
        return Set.copyOf(normalized);
    }

    private static void validateSigningKeySpec(String value) {
        String spec = value.trim();
        int colon = spec.indexOf(':');
        if (colon >= 0) {
            // The selected SignerProviderFactory owns reference syntax.
            return;
        }
        if (!spec.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException(
                    "App-chain signing key must be a 32-byte Ed25519 seed or scheme:reference");
        }
    }

    private static String safePublicIdentity(String value) {
        StringBuilder safe = new StringBuilder();
        value.codePoints().limit(96).forEach(codePoint -> safe.appendCodePoint(
                Character.isISOControl(codePoint) ? '?' : codePoint));
        if (value.codePointCount(0, value.length()) > 96) {
            safe.append("...");
        }
        return safe.isEmpty() ? "<empty>" : safe.toString();
    }
}
