package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Authority;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.KycPolicyV1;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Role;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.walletauth.CoseSign1Verifier;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-066 D3: an issuer command, the body of a message on {@link #TOPIC}.
 *
 * <pre>
 * IssuerCommandV1 = [body : IssuerBodyV1, [+ [key_hash(28), cose_sign1 : bytes, cose_key : bytes]]]
 * IssuerBodyV1    = [domain_id(32), vault_id(32), action, command_id(32), not_after_ms]
 * action = [0, account(28), reason_hash(32)]                 FreezeAccount    (freezer)
 *        / [1, account(28)]                                  UnfreezeAccount  (freezer)
 *        / [2, from(28), to(28), amount, reason_hash(32)]    ForcedTransfer   (forcedTransfer)
 *        / [3, new_admin : Authority]                        RotateAdmin      (current admin and new_admin)
 *        / [4, role : 0..3, holder : Authority / []]         SetRole          (admin)
 *        / [5, paused : 0 / 1, reason_hash(32)]              PauseTransfers   (pauser)
 *        / [6, policy : KycPolicyV1]                         SetKycPolicy     (kycManager; applied from M1b)
 * </pre>
 *
 * <p>{@code domain_id} is the chain's {@code GatewayDomain} id (059-D4), which binds the network, the chain, its
 * genesis and the application. Each signature is a CIP-8 {@code COSE_Sign1} (CIP-30 {@code signData}) whose payload
 * is the exact canonical {@link Body#encode() body bytes}; {@code key_hash} names the signing key, which the
 * {@code COSE_Key} and the signed address credential must both match. A key signs at most once per command.
 *
 * <p>Client use: build a {@link Body}, have each signer sign {@link Body#encode()}, wrap each result with
 * {@link #signature(byte[], byte[])}, and submit {@link #assemble(Body, List)}'s {@link #encode() bytes} on
 * {@link #TOPIC}.
 */
public record IssuerCommandV1(Body body, List<Signature> signatures) {
    public static final String TOPIC = "asset-payments.issuer";
    /** The admin's and the new admin's keys sign a {@code RotateAdmin}: 2 x 8. */
    public static final int MAX_SIGNATURES = 2 * AssetControlsV1.MAX_KEYS;
    /** Each COSE part, as in {@link PaymentsMessageV1#MAX_PART_BYTES}. */
    public static final int MAX_PART_BYTES = 4_096;

    public IssuerCommandV1 {
        Objects.requireNonNull(body, "body");
        signatures = List.copyOf(signatures);
        if (signatures.isEmpty() || signatures.size() > MAX_SIGNATURES) {
            throw new IllegalArgumentException("an issuer command carries 1-" + MAX_SIGNATURES + " signatures");
        }
        for (int i = 0; i < signatures.size(); i++) {
            for (int j = i + 1; j < signatures.size(); j++) {
                if (Arrays.equals(signatures.get(i).keyHash(), signatures.get(j).keyHash())) {
                    throw new IllegalArgumentException("a key signs an issuer command at most once");
                }
            }
        }
    }

    /** An assembled command. */
    public static IssuerCommandV1 assemble(Body body, List<Signature> signatures) {
        return new IssuerCommandV1(body, signatures);
    }

    /**
     * One signer's entry from its CIP-30 {@code signData} result: the key hash is taken from the verified
     * {@code COSE_Key}, so a client need not compute it. It verifies the signature but not what it signed.
     */
    public static Signature signature(byte[] coseSign1, byte[] coseKey) {
        CoseSign1Verifier.Verified verified = CoseSign1Verifier.verify(coseSign1, coseKey);
        return new Signature(verified.credential().keyHash(), coseSign1, coseKey);
    }

    public byte[] encode() {
        Array array = new Array();
        array.add(body.item());
        Array list = new Array();
        for (Signature signature : signatures) {
            Array entry = new Array();
            entry.add(AssetCbor.bstr(signature.keyHash()));
            entry.add(AssetCbor.bstr(signature.coseSign1()));
            entry.add(AssetCbor.bstr(signature.coseKey()));
            list.add(entry);
        }
        array.add(list);
        return AssetCbor.encode(array);
    }

    public static IssuerCommandV1 decode(byte[] bytes) {
        List<DataItem> items = AssetCbor.decodeArray(bytes, 2).getDataItems();
        Body body = Body.of(items.get(0));
        List<Signature> signatures = new ArrayList<>();
        for (DataItem item : AssetCbor.array(items.get(1), 1, MAX_SIGNATURES).getDataItems()) {
            List<DataItem> fields = AssetCbor.array(item, 3, 3).getDataItems();
            signatures.add(new Signature(AssetCbor.bytes(fields.get(0), 28, 28),
                    AssetCbor.bytes(fields.get(1), 1, MAX_PART_BYTES),
                    AssetCbor.bytes(fields.get(2), 1, MAX_PART_BYTES)));
        }
        try {
            return new IssuerCommandV1(body, signatures);
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    /** One signer's CIP-8 signature over the body bytes. */
    public record Signature(byte[] keyHash, byte[] coseSign1, byte[] coseKey) {
        public Signature {
            if (keyHash == null || keyHash.length != 28) throw new IllegalArgumentException("key hash is 28 bytes");
            if (coseSign1 == null || coseSign1.length == 0 || coseSign1.length > MAX_PART_BYTES
                    || coseKey == null || coseKey.length == 0 || coseKey.length > MAX_PART_BYTES) {
                throw new IllegalArgumentException("COSE parts are 1-" + MAX_PART_BYTES + " bytes");
            }
            keyHash = keyHash.clone();
            coseSign1 = coseSign1.clone();
            coseKey = coseKey.clone();
        }

        @Override public byte[] keyHash() { return keyHash.clone(); }
        @Override public byte[] coseSign1() { return coseSign1.clone(); }
        @Override public byte[] coseKey() { return coseKey.clone(); }
    }

    /** {@code IssuerBodyV1}: the bytes every signer signs. */
    public record Body(Hash32 domainId, Hash32 vaultId, Action action, Hash32 commandId, long notAfterMs) {
        public Body {
            Objects.requireNonNull(domainId, "domain id");
            Objects.requireNonNull(vaultId, "vault id");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(commandId, "command id");
            if (notAfterMs < 0) throw new IllegalArgumentException("notAfterMs must be non-negative");
        }

        /** The canonical body bytes each signer signs. */
        public byte[] encode() {
            return AssetCbor.encode(item());
        }

        public static Body decode(byte[] bytes) {
            return of(AssetCbor.decodeArray(bytes, 5));
        }

        Array item() {
            Array array = new Array();
            array.add(AssetCbor.bstr(domainId.bytes()));
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(actionItem(action));
            array.add(AssetCbor.bstr(commandId.bytes()));
            array.add(AssetCbor.uint(notAfterMs));
            return array;
        }

        static Body of(DataItem item) {
            List<DataItem> fields = AssetCbor.array(item, 5, 5).getDataItems();
            try {
                return new Body(Hash32.of(AssetCbor.bytes(fields.get(0), 32, 32)),
                        Hash32.of(AssetCbor.bytes(fields.get(1), 32, 32)), IssuerCommandV1.action(fields.get(2)),
                        Hash32.of(AssetCbor.bytes(fields.get(3), 32, 32)), AssetCbor.uintLong(fields.get(4)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /** One issuer action. Its {@link #code()} is the wire code and the receipt's action. */
    public sealed interface Action permits FreezeAccount, UnfreezeAccount, ForcedTransfer, RotateAdmin, SetRole,
            PauseTransfers, SetKycPolicy {
        int code();

        /** The role whose holder (or the admin) authorizes it; empty for {@code RotateAdmin} and {@code SetRole}. */
        Optional<Role> authorizingRole();

        /** The power bit the action needs, or 0 for one that needs any power ({@code RotateAdmin}). */
        int power();

        /** The receipt's action name. */
        String name();

        /** The signed reason of an action that carries one; the receipt keeps it (D3). */
        default Optional<Hash32> reason() {
            return Optional.empty();
        }
    }

    public record FreezeAccount(byte[] account, Hash32 reasonHash) implements Action {
        public FreezeAccount {
            account = account28(account);
            Objects.requireNonNull(reasonHash, "reason hash");
        }

        @Override public byte[] account() { return account.clone(); }
        @Override public int code() { return 0; }
        @Override public Optional<Role> authorizingRole() { return Optional.of(Role.FREEZER); }
        @Override public int power() { return AssetControlsV1.FREEZE; }
        @Override public String name() { return "FREEZE_ACCOUNT"; }
        @Override public Optional<Hash32> reason() { return Optional.of(reasonHash); }
    }

    public record UnfreezeAccount(byte[] account) implements Action {
        public UnfreezeAccount {
            account = account28(account);
        }

        @Override public byte[] account() { return account.clone(); }
        @Override public int code() { return 1; }
        @Override public Optional<Role> authorizingRole() { return Optional.of(Role.FREEZER); }
        @Override public int power() { return AssetControlsV1.FREEZE; }
        @Override public String name() { return "UNFREEZE_ACCOUNT"; }
    }

    public record ForcedTransfer(byte[] from, byte[] to, BigInteger amount, Hash32 reasonHash) implements Action {
        public ForcedTransfer {
            from = account28(from);
            to = account28(to);
            Quantities.requireU64(amount, "amount");
            Objects.requireNonNull(reasonHash, "reason hash");
        }

        @Override public byte[] from() { return from.clone(); }
        @Override public byte[] to() { return to.clone(); }
        @Override public int code() { return 2; }
        @Override public Optional<Role> authorizingRole() { return Optional.of(Role.FORCED_TRANSFER); }
        @Override public int power() { return AssetControlsV1.FORCED_TRANSFER; }
        @Override public String name() { return "FORCED_TRANSFER"; }
        @Override public Optional<Hash32> reason() { return Optional.of(reasonHash); }
    }

    public record RotateAdmin(Authority newAdmin) implements Action {
        public RotateAdmin {
            Objects.requireNonNull(newAdmin, "new admin");
        }

        @Override public int code() { return 3; }
        @Override public Optional<Role> authorizingRole() { return Optional.empty(); }
        @Override public int power() { return 0; }
        @Override public String name() { return "ROTATE_ADMIN"; }
    }

    public record SetRole(Role role, Optional<Authority> holder) implements Action {
        public SetRole {
            Objects.requireNonNull(role, "role");
            Objects.requireNonNull(holder, "holder");
        }

        /** The admin alone assigns a role. */
        @Override public Optional<Role> authorizingRole() { return Optional.empty(); }
        @Override public int code() { return 4; }
        @Override public int power() { return role.power(); }
        @Override public String name() { return "SET_ROLE"; }
    }

    public record PauseTransfers(boolean paused, Hash32 reasonHash) implements Action {
        public PauseTransfers {
            Objects.requireNonNull(reasonHash, "reason hash");
        }

        @Override public int code() { return 5; }
        @Override public Optional<Role> authorizingRole() { return Optional.of(Role.PAUSER); }
        @Override public int power() { return AssetControlsV1.PAUSE; }
        @Override public String name() { return "PAUSE_TRANSFERS"; }
        @Override public Optional<Hash32> reason() { return Optional.of(reasonHash); }
    }

    /** D6a; decoded in M1 so the wire format is final, executed from M1b. */
    public record SetKycPolicy(KycPolicyV1 policy) implements Action {
        public SetKycPolicy {
            Objects.requireNonNull(policy, "policy");
        }

        @Override public int code() { return 6; }
        @Override public Optional<Role> authorizingRole() { return Optional.of(Role.KYC_MANAGER); }
        @Override public int power() { return AssetControlsV1.KYC; }
        @Override public String name() { return "SET_KYC_POLICY"; }
    }

    /** The canonical bytes of one action, as they appear inside the body (test vectors, client checks). */
    public static byte[] actionItemBytes(Action action) {
        return AssetCbor.encode(actionItem(action));
    }

    static Array actionItem(Action action) {
        Array array = new Array();
        array.add(AssetCbor.uint(action.code()));
        switch (action) {
            case FreezeAccount freeze -> {
                array.add(AssetCbor.bstr(freeze.account()));
                array.add(AssetCbor.bstr(freeze.reasonHash().bytes()));
            }
            case UnfreezeAccount unfreeze -> array.add(AssetCbor.bstr(unfreeze.account()));
            case ForcedTransfer transfer -> {
                array.add(AssetCbor.bstr(transfer.from()));
                array.add(AssetCbor.bstr(transfer.to()));
                array.add(AssetCbor.uint(transfer.amount()));
                array.add(AssetCbor.bstr(transfer.reasonHash().bytes()));
            }
            case RotateAdmin rotate -> array.add(rotate.newAdmin().item());
            case SetRole set -> {
                array.add(AssetCbor.uint(set.role().code()));
                array.add(Authority.optionalItem(set.holder()));
            }
            case PauseTransfers pause -> {
                array.add(AssetCbor.uint(pause.paused() ? 1 : 0));
                array.add(AssetCbor.bstr(pause.reasonHash().bytes()));
            }
            case SetKycPolicy kyc -> array.add(kyc.policy().item());
        }
        return array;
    }

    static Action action(DataItem item) {
        List<DataItem> fields = AssetCbor.array(item, 2, 5).getDataItems();
        long code = AssetCbor.uintLong(fields.getFirst());
        int size = fields.size();
        return switch ((int) Math.min(code, Integer.MAX_VALUE)) {
            case 0 -> {
                arity(size, 3, "FreezeAccount");
                yield new FreezeAccount(AssetCbor.bytes(fields.get(1), 28, 28), hash(fields.get(2)));
            }
            case 1 -> {
                arity(size, 2, "UnfreezeAccount");
                yield new UnfreezeAccount(AssetCbor.bytes(fields.get(1), 28, 28));
            }
            case 2 -> {
                arity(size, 5, "ForcedTransfer");
                yield new ForcedTransfer(AssetCbor.bytes(fields.get(1), 28, 28), AssetCbor.bytes(fields.get(2), 28, 28),
                        AssetCbor.uint(fields.get(3), Quantities.MAX_U64), hash(fields.get(4)));
            }
            case 3 -> {
                arity(size, 2, "RotateAdmin");
                yield new RotateAdmin(Authority.of(fields.get(1)));
            }
            case 4 -> {
                arity(size, 3, "SetRole");
                yield new SetRole(Role.fromCode(AssetCbor.uintLong(fields.get(1))), Authority.optional(fields.get(2)));
            }
            case 5 -> {
                arity(size, 3, "PauseTransfers");
                yield new PauseTransfers(AssetControlsV1.flag(fields.get(1)), hash(fields.get(2)));
            }
            case 6 -> {
                arity(size, 2, "SetKycPolicy");
                yield new SetKycPolicy(KycPolicyV1.of(fields.get(1)));
            }
            default -> throw AssetCbor.malformed("unknown issuer action");
        };
    }

    private static void arity(int size, int expected, String name) {
        if (size != expected) throw AssetCbor.malformed(name + " takes " + (expected - 1) + " fields");
    }

    private static Hash32 hash(DataItem item) {
        return Hash32.of(AssetCbor.bytes(item, 32, 32));
    }

    private static byte[] account28(byte[] account) {
        if (account == null || account.length != 28) throw new IllegalArgumentException("account id is 28 bytes");
        return account.clone();
    }
}
