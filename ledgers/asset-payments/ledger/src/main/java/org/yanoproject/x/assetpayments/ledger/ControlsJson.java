package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * ADR-066 D9: the JSON forms of the asset controls the payments domain API serves (controls, authorities, issuer
 * actions) and parses (an issuer action to encode), and the refusal codes in plain words for the payments client.
 */
final class ControlsJson {
    private static final HexFormat HEX = HexFormat.of();

    /** The refusal codes a client shows, ADR-066's and the existing ones its controls sit next to. */
    static final Map<String, String> REFUSALS = refusals();

    private ControlsJson() {
    }

    private static Map<String, String> refusals() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put(ControlRecords.ACCOUNT_FROZEN, "The asset's issuer has frozen this account for this asset: it cannot"
                + " send or withdraw it. Ledger controls never block deposits, forced withdrawals or exits; the"
                + " asset's own L1 rules and the vault's status still apply.");
        out.put(ControlRecords.RECIPIENT_FROZEN, "The asset's issuer has frozen the recipient's account for this asset:"
                + " it cannot receive it.");
        out.put(ControlRecords.ACCOUNT_HELD, "The ledger's members have put this account on hold: it cannot send or"
                + " withdraw any asset. Ledger controls never block deposits, forced withdrawals or exits; the"
                + " asset's own L1 rules and the vault's status still apply.");
        out.put(ControlRecords.RECIPIENT_HELD, "The ledger's members have put the recipient's account on hold: it"
                + " cannot receive any asset.");
        out.put(ControlRecords.ASSET_PAUSED_BY_ISSUER, "The asset's issuer has paused its transfers and withdrawals in"
                + " the ledger. Deposits, forced withdrawals and exits are unaffected.");
        out.put(ControlRecords.ISSUER_POWER_ABSENT, "The asset does not give its issuer this power, or the ledger's"
                + " members have removed it.");
        out.put(ControlRecords.THRESHOLD_TOO_LOW, "With forced transfers enabled, the issuer admin and every forced"
                + " transfer authority need at least two signatures.");
        out.put(ControlRecords.NO_ESCAPE_HATCH, "This ledger has no forced-withdrawal escape hatch, so an account"
                + " cannot be put on hold.");
        out.put(ControlRecords.KYC_REQUIRED, "The asset requires the sender to hold a valid KYC attestation.");
        out.put(ControlRecords.RECIPIENT_KYC_REQUIRED, "The asset requires the recipient to hold a valid KYC"
                + " attestation.");
        out.put("TRANSFERS_PAUSED", "The ledger's members have paused transfers of this asset.");
        out.put("ASSET_HELD", "The ledger's members hold this asset after an issuer event: its transfers and"
                + " withdrawals are paused.");
        out.put("EXIT_MODE", "The ledger is in exit mode: balances leave only through proof exits.");
        out.put("BELOW_MINIMUM", "The amount is below the smallest payout this ledger pays.");
        out.put("BALANCE_OVERFLOW", "The recipient's balance would exceed the largest amount the ledger can hold.");
        out.put("INSUFFICIENT_BALANCE", "The account's available balance is too small.");
        out.put("NOT_FROZEN", "The account is not frozen for this asset.");
        out.put("NOT_PAUSED", "The asset is not paused by its issuer.");
        out.put("SELF_TRANSFER", "A forced transfer names the same account as source and destination.");
        out.put("UNKNOWN_ACCOUNT", "The account is not registered in this ledger.");
        out.put("UNKNOWN_RECIPIENT", "The destination account is not registered in this ledger.");
        out.put("BAD_AMOUNT", "The amount must be positive.");
        out.put("NO_CONTROLS", "This asset declares no issuer controls.");
        out.put("NO_CHANGE", "The command would change nothing: the powers named are already cleared.");
        out.put("ALREADY_HELD", "The account is already on hold.");
        out.put("NOT_HELD", "The account is not on hold.");
        // ADR-066 D6a: why a KYC attestation is not stored (the ledger writes nothing for it).
        // H8: codes that intents, issuer commands and KYC attestations share are worded for every producer.
        out.put("MALFORMED", "The message does not decode as the kind its topic names.");
        out.put("UNAUTHENTICATED", "A signature does not verify over the signed body, or is not by the key the"
                + " message names.");
        out.put("WRONG_DOMAIN", "The message names another ledger domain.");
        out.put("WRONG_NETWORK", "A signer signed from an address on another Cardano network.");
        out.put("UNKNOWN_VERIFIER", "No asset's KYC policy has ever listed this verifier.");
        out.put("STALE_SEQ", "The pair already holds an attestation or revocation with this seq or a greater one.");
        out.put("UNTRUSTED_VERIFIER", "No asset trusts this verifier now, so it may only update an account it"
                + " already attested.");
        out.put("OUT_OF_RANGE", "A number such as a seq, a time or a deadline is above 2^63-1, which the ledger"
                + " cannot store.");
        return java.util.Collections.unmodifiableMap(out);
    }

    static Map<String, Object> authority(AssetControlsV1.Authority authority) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("threshold", authority.threshold());
        view.put("keys", authority.keys().stream().map(HEX::formatHex).toList());
        view.put("mOfN", authority.threshold() + "-of-" + authority.keys().size());
        return view;
    }

    static List<String> powers(int powers) {
        List<String> names = new ArrayList<>();
        if ((powers & AssetControlsV1.FREEZE) != 0) names.add("FREEZE");
        if ((powers & AssetControlsV1.FORCED_TRANSFER) != 0) names.add("FORCED_TRANSFER");
        if ((powers & AssetControlsV1.PAUSE) != 0) names.add("PAUSE");
        if ((powers & AssetControlsV1.KYC) != 0) names.add("KYC");
        return names;
    }

    /** The current controls: the admin and each role's M-of-N (a role without a holder is the admin's). */
    static Map<String, Object> controls(AssetControlsV1 controls) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("powers", powers(controls.powers()));
        view.put("admin", authority(controls.admin()));
        Map<String, Object> roles = new LinkedHashMap<>();
        for (AssetControlsV1.Role role : AssetControlsV1.Role.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("enabled", controls.has(role.power()));
            entry.put("holder", controls.roles().get(role).map(ControlsJson::authority).orElse(null));
            entry.put("heldByAdmin", controls.roles().get(role).isEmpty());
            roles.put(roleName(role), entry);
        }
        view.put("roles", roles);
        view.put("kycPolicy", controls.kyc().map(policy -> {
            Map<String, Object> kyc = new LinkedHashMap<>();
            kyc.put("requireSender", policy.requireSender());
            kyc.put("requireReceiver", policy.requireReceiver());
            kyc.put("verifiers", policy.verifiers().stream().map(HEX::formatHex).toList());
            return kyc;
        }).orElse(null));
        view.put("trustLabels", PaymentsRecords.TrustLabel.controls(controls.powers()).stream().map(Enum::name)
                .toList());
        return view;
    }

    static String roleName(AssetControlsV1.Role role) {
        return switch (role) {
            case FREEZER -> "freezer";
            case FORCED_TRANSFER -> "forcedTransfer";
            case PAUSER -> "pauser";
            case KYC_MANAGER -> "kycManager";
        };
    }

    static Map<String, Object> action(IssuerCommandV1.Action action) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", action.name());
        switch (action) {
            case IssuerCommandV1.FreezeAccount freeze -> {
                view.put("account", HEX.formatHex(freeze.account()));
                view.put("reasonHash", freeze.reasonHash().hex());
            }
            case IssuerCommandV1.UnfreezeAccount unfreeze -> view.put("account", HEX.formatHex(unfreeze.account()));
            case IssuerCommandV1.ForcedTransfer transfer -> {
                view.put("from", HEX.formatHex(transfer.from()));
                view.put("to", HEX.formatHex(transfer.to()));
                view.put("amount", transfer.amount().toString());
                view.put("reasonHash", transfer.reasonHash().hex());
            }
            case IssuerCommandV1.RotateAdmin rotate -> view.put("newAdmin", authority(rotate.newAdmin()));
            case IssuerCommandV1.SetRole set -> {
                view.put("role", set.role().name());
                view.put("holder", set.holder().map(ControlsJson::authority).orElse(null));
            }
            case IssuerCommandV1.PauseTransfers pause -> {
                view.put("paused", pause.paused());
                view.put("reasonHash", pause.reasonHash().hex());
            }
            case IssuerCommandV1.SetKycPolicy kyc -> view.put("verifiers", kyc.policy().verifiers().stream()
                    .map(HEX::formatHex).toList());
        }
        return view;
    }

    /**
     * Parses {@code {"type": ..., fields}}: {@code FREEZE_ACCOUNT {account, reasonHash}},
     * {@code UNFREEZE_ACCOUNT {account}}, {@code FORCED_TRANSFER {from, to, amount, reasonHash}},
     * {@code ROTATE_ADMIN {newAdmin}}, {@code SET_ROLE {role, holder | null}}, {@code PAUSE_TRANSFERS {paused,
     * reasonHash}} and {@code SET_KYC_POLICY {policy: {requireSender, requireReceiver, verifiers}}}; an authority is
     * {@code {threshold, keys: [hex]}}.
     */
    static IssuerCommandV1.Action parseAction(JsonNode node) {
        String type = PaymentsIntentJson.text(node, "type");
        return switch (type) {
            case "FREEZE_ACCOUNT" -> new IssuerCommandV1.FreezeAccount(PaymentsIntentJson.hex(node, "account", 28),
                    hash(node, "reasonHash"));
            case "UNFREEZE_ACCOUNT" -> new IssuerCommandV1.UnfreezeAccount(PaymentsIntentJson.hex(node, "account", 28));
            case "FORCED_TRANSFER" -> new IssuerCommandV1.ForcedTransfer(PaymentsIntentJson.hex(node, "from", 28),
                    PaymentsIntentJson.hex(node, "to", 28), PaymentsIntentJson.amount(node, "amount"),
                    hash(node, "reasonHash"));
            case "ROTATE_ADMIN" -> new IssuerCommandV1.RotateAdmin(parseAuthority(node.path("newAdmin")));
            case "SET_ROLE" -> new IssuerCommandV1.SetRole(role(PaymentsIntentJson.text(node, "role")),
                    node.path("holder").isNull() || node.path("holder").isMissingNode() ? Optional.empty()
                            : Optional.of(parseAuthority(node.path("holder"))));
            case "PAUSE_TRANSFERS" -> new IssuerCommandV1.PauseTransfers(bool(node, "paused"),
                    hash(node, "reasonHash"));
            case "SET_KYC_POLICY" -> {
                JsonNode policy = node.path("policy");
                List<byte[]> verifiers = new ArrayList<>();
                for (JsonNode key : PaymentsIntentJson.array(policy, "verifiers")) {
                    verifiers.add(PaymentsIntentJson.parseHex(key.asText(), 28));
                }
                yield new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(bool(policy, "requireSender"),
                        bool(policy, "requireReceiver"), verifiers));
            }
            default -> throw new IllegalArgumentException("type is FREEZE_ACCOUNT, UNFREEZE_ACCOUNT, FORCED_TRANSFER,"
                    + " ROTATE_ADMIN, SET_ROLE, PAUSE_TRANSFERS or SET_KYC_POLICY");
        };
    }

    static AssetControlsV1.Authority parseAuthority(JsonNode node) {
        if (!node.isObject()) throw new IllegalArgumentException("an authority is {threshold, keys}");
        List<byte[]> keys = new ArrayList<>();
        for (JsonNode key : PaymentsIntentJson.array(node, "keys")) keys.add(PaymentsIntentJson.parseHex(key.asText(),
                28));
        // H1: a whole number in 1..keys, never a fraction read down (1.9 is not 1).
        java.math.BigInteger threshold = unsignedInteger(node, "threshold");
        if (threshold.signum() == 0 || threshold.compareTo(java.math.BigInteger.valueOf(keys.size())) > 0) {
            throw new IllegalArgumentException("threshold must be 1.." + keys.size() + ", the number of keys");
        }
        return new AssetControlsV1.Authority(threshold.intValueExact(), keys);
    }

    /**
     * A strict unsigned integer: a JSON integer or a decimal string without sign, fraction or exponent. Its range
     * is the caller's to check.
     */
    static java.math.BigInteger unsignedInteger(JsonNode node, String field) {
        JsonNode value = node.path(field);
        String digits = value.isIntegralNumber() ? value.bigIntegerValue().toString()
                : value.isTextual() ? value.asText() : "";
        if (!digits.matches("0|[1-9][0-9]*") || digits.length() > 4_096) {
            throw new IllegalArgumentException(field + " must be a non-negative integer, as a JSON integer or a"
                    + " decimal string");
        }
        return new java.math.BigInteger(digits);
    }

    private static AssetControlsV1.Role role(String name) {
        try {
            return AssetControlsV1.Role.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("role is FREEZER, FORCED_TRANSFER, PAUSER or KYC_MANAGER");
        }
    }

    private static boolean bool(JsonNode node, String field) {
        if (!node.path(field).isBoolean()) throw new IllegalArgumentException(field + " must be true or false");
        return node.path(field).asBoolean();
    }

    private static Hash32 hash(JsonNode node, String field) {
        return Hash32.of(PaymentsIntentJson.hex(node, field, 32));
    }
}
