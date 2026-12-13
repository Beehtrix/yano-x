package org.yanoproject.x.assets.cardano.gateway;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.bounded;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.hex;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.optional;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.required;

/**
 * The consensus settings of one {@code asset-exit-mode-v1} observer (ADR-059 D8g §3, ADR-065 D5, D16): the domain's
 * pinned exit-mode thread, read from {@code yano.app-chain.observers.<id>.*}. They are the
 * {@code effects.executors.asset-settlement.exit-mode.*} pins and the vault scripts' parameters.
 *
 * <pre>
 * exit-mode.policy-id      56 lowercase hex: the one-shot thread policy (token name empty)
 * exit-mode.script-hash    56 lowercase hex: the ExitModeV1 thread validator
 * min-stability-depth      1..100000, default 1
 * </pre>
 */
record AssetExitModeSettings(byte[] policyId, byte[] scriptHash, int minStabilityDepth) {
    static final Set<String> KEYS = Set.of("type", "exit-mode.policy-id", "exit-mode.script-hash",
            "min-stability-depth");

    AssetExitModeSettings {
        policyId = policyId.clone();
        scriptHash = scriptHash.clone();
    }

    @Override
    public byte[] policyId() {
        return policyId.clone();
    }

    @Override
    public byte[] scriptHash() {
        return scriptHash.clone();
    }

    String policyHex() {
        return HexFormat.of().formatHex(policyId);
    }

    static AssetExitModeSettings parse(Map<String, String> settings) {
        for (String key : settings.keySet()) {
            if (!KEYS.contains(key)) throw new IllegalArgumentException("unknown exit-mode observer setting " + key);
        }
        return new AssetExitModeSettings(
                hex(required(settings, "exit-mode.policy-id"), 28, "exit-mode.policy-id"),
                hex(required(settings, "exit-mode.script-hash"), 28, "exit-mode.script-hash"),
                (int) bounded(optional(settings, "min-stability-depth", "1"), 1, 100_000, "min-stability-depth"));
    }

    List<String> identityFields() {
        List<String> out = new ArrayList<>();
        out.add("exit-mode.policy-id=" + policyHex());
        out.add("exit-mode.script-hash=" + HexFormat.of().formatHex(scriptHash));
        out.add("min-stability-depth=" + minStabilityDepth);
        return out;
    }
}
