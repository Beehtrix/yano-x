package org.yanoproject.x.assets.cardano.gateway;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.bounded;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.hex;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.optional;
import static org.yanoproject.x.assets.cardano.gateway.SettingsValues.required;

/**
 * The consensus settings of one {@code asset-forced-withdrawal-v1} observer (ADR-059 D8g R1, R4), read from
 * {@code yano.app-chain.observers.<id>.*}: the domain and its pinned forced-withdrawal inbox. The inbox is one
 * multi-purpose script whose policy id is its script hash, so the policy pins the inbox address too (the enterprise
 * address of that hash on the domain network).
 *
 * <pre>
 * domain.*                 the GatewayDomain, as for every gateway observer
 * forced-inbox.policy-id   56 lowercase hex: the ForcedInboxValidator's hash (its policy id and inbox credential)
 * min-stability-depth      1..100000, default 1
 * </pre>
 */
record AssetForcedWithdrawalSettings(DomainSettings domain, byte[] policyId, int minStabilityDepth) {
    static final String POLICY = "forced-inbox.policy-id";

    AssetForcedWithdrawalSettings {
        policyId = policyId.clone();
    }

    @Override
    public byte[] policyId() {
        return policyId.clone();
    }

    String policyHex() {
        return HexFormat.of().formatHex(policyId);
    }

    /** The inbox's exact enterprise script address: header {@code 0x70 | network}, then the policy hash. */
    byte[] inboxAddress() {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | domain.addressNetworkId());
        System.arraycopy(policyId, 0, address, 1, 28);
        return address;
    }

    static AssetForcedWithdrawalSettings parse(Map<String, String> settings) {
        for (String key : settings.keySet()) {
            if (!key.equals("type") && !key.equals(POLICY) && !key.equals("min-stability-depth")
                    && !key.startsWith("domain.")) {
                throw new IllegalArgumentException("unknown forced-withdrawal observer setting " + key);
            }
        }
        return new AssetForcedWithdrawalSettings(DomainSettings.parse(settings),
                hex(required(settings, POLICY), 28, POLICY),
                (int) bounded(optional(settings, "min-stability-depth", "1"), 1, 100_000, "min-stability-depth"));
    }

    List<String> identityFields() {
        Map<String, String> fields = new LinkedHashMap<>();
        domain.identityFields(fields);
        fields.put(POLICY, policyHex());
        fields.put("min-stability-depth", String.valueOf(minStabilityDepth));
        List<String> out = new ArrayList<>();
        fields.forEach((key, value) -> out.add(key + "=" + value));
        return out;
    }
}
