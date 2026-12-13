package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-066 D2: the issuer controls a CIP-113 vault declares at genesis, as the optional trailing element of its
 * {@link PaymentsRecords.RegistryEntryV1}, and the current controls the ledger keeps at {@code ap/controls/<VaultId>}.
 *
 * <pre>
 * AssetControlsV1 = [admin : Authority, powers : uint, roles : Roles, kyc : KycPolicyV1 / []]
 * Roles           = [freezer, forcedTransfer, pauser, kycManager]     ; each Authority / [] (only the admin)
 * Authority       = [threshold : uint, [+ key_hash(28)]]     ; M-of-N, 1 &lt;= M &lt;= N &lt;= 8, keys ascending
 * KycPolicyV1     = [requireSender : 0 / 1, requireReceiver : 0 / 1, [* verifier(28)]]   ; 0..8, ascending
 * </pre>
 *
 * <p>The strict contract CBOR subset has no {@code null} and no booleans, so an absent value is the empty array
 * {@code []} (as the receipt's absent asset is) and a flag is the integer 0 or 1.
 *
 * <p>Powers: bit 0 {@link #FREEZE}, bit 1 {@link #FORCED_TRANSFER}, bit 2 {@link #PAUSE}, bit 3 {@link #KYC}.
 * {@code FORCED_TRANSFER} requires {@code FREEZE}; the KYC policy is present exactly when {@code KYC} is set; and with
 * {@code FORCED_TRANSFER} the admin and the {@code forcedTransfer} holder each need a threshold of at least 2 (F25).
 * Every value of this type satisfies these rules, so stored controls always do.
 */
public record AssetControlsV1(Authority admin, int powers, Roles roles, Optional<KycPolicyV1> kyc) {
    public static final int FREEZE = 1;
    public static final int FORCED_TRANSFER = 1 << 1;
    public static final int PAUSE = 1 << 2;
    public static final int KYC = 1 << 3;
    public static final int ALL_POWERS = FREEZE | FORCED_TRANSFER | PAUSE | KYC;
    /** The most keys of one authority. */
    public static final int MAX_KEYS = 8;
    /** The least threshold of the admin and of a {@code forcedTransfer} holder while {@code FORCED_TRANSFER} is set. */
    public static final int MIN_FORCED_TRANSFER_THRESHOLD = 2;

    /** A role of D2, its wire code and the power bit it needs. */
    public enum Role {
        FREEZER(0, FREEZE), FORCED_TRANSFER(1, AssetControlsV1.FORCED_TRANSFER), PAUSER(2, PAUSE),
        KYC_MANAGER(3, KYC);

        private final int code;
        private final int power;

        Role(int code, int power) {
            this.code = code;
            this.power = power;
        }

        public int code() {
            return code;
        }

        public int power() {
            return power;
        }

        public static Role fromCode(long code) {
            for (Role role : values()) if (role.code == code) return role;
            throw AssetCbor.malformed("unknown role");
        }
    }

    public AssetControlsV1 {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(roles, "roles");
        Objects.requireNonNull(kyc, "kyc");
        if (powers < 0 || powers > ALL_POWERS) throw new IllegalArgumentException("powers are bits 0-3");
        if ((powers & FORCED_TRANSFER) != 0 && (powers & FREEZE) == 0) {
            throw new IllegalArgumentException("FORCED_TRANSFER requires FREEZE");
        }
        if (kyc.isPresent() != ((powers & KYC) != 0)) {
            throw new IllegalArgumentException("the KYC policy is present exactly when KYC is set");
        }
        if (thresholdTooLow(powers, admin, roles.get(Role.FORCED_TRANSFER))) {
            throw new IllegalArgumentException("with FORCED_TRANSFER the admin and every forcedTransfer holder need a"
                    + " threshold of at least " + MIN_FORCED_TRANSFER_THRESHOLD);
        }
    }

    /** F25: whether {@code admin} or {@code forcedTransfer} falls below the threshold {@code powers} require. */
    public static boolean thresholdTooLow(int powers, Authority admin, Optional<Authority> forcedTransfer) {
        if ((powers & FORCED_TRANSFER) == 0) return false;
        return admin.threshold() < MIN_FORCED_TRANSFER_THRESHOLD
                || forcedTransfer.filter(holder -> holder.threshold() < MIN_FORCED_TRANSFER_THRESHOLD).isPresent();
    }

    public boolean has(int power) {
        return (powers & power) == power;
    }

    /** The holder of {@code role}: its assigned authority, or the admin when none is assigned. */
    public Authority holder(Role role) {
        return roles.get(role).orElse(admin);
    }

    public AssetControlsV1 withAdmin(Authority next) {
        return new AssetControlsV1(next, powers, roles, kyc);
    }

    public AssetControlsV1 withRole(Role role, Optional<Authority> holder) {
        return new AssetControlsV1(admin, powers, roles.with(role, holder), kyc);
    }

    public AssetControlsV1 withKyc(KycPolicyV1 policy) {
        return new AssetControlsV1(admin, powers, roles, Optional.of(policy));
    }

    /**
     * D6 {@code ASSET_CONTROLS_RELAX}: these controls with the {@code cleared} bits cleared, never one set. Clearing
     * {@code FREEZE} clears {@code FORCED_TRANSFER} too, and clearing {@code KYC} drops the policy.
     */
    public AssetControlsV1 relaxed(int cleared) {
        int next = powers & ~cleared;
        if ((next & FREEZE) == 0) next &= ~FORCED_TRANSFER;
        return new AssetControlsV1(admin, next, roles, (next & KYC) == 0 ? Optional.empty() : kyc);
    }

    public byte[] encode() {
        return AssetCbor.encode(item());
    }

    public static AssetControlsV1 decode(byte[] bytes) {
        return of(AssetCbor.decodeArray(bytes, 4));
    }

    Array item() {
        Array array = new Array();
        array.add(admin.item());
        array.add(AssetCbor.uint(powers));
        array.add(roles.item());
        array.add(kyc.map(KycPolicyV1::item).orElseGet(Array::new));
        return array;
    }

    static AssetControlsV1 of(DataItem item) {
        List<DataItem> fields = AssetCbor.array(item, 4, 4).getDataItems();
        long powers = AssetCbor.uintLong(fields.get(1));
        if (powers > ALL_POWERS) throw AssetCbor.malformed("powers");
        Array kyc = AssetCbor.array(fields.get(3), 0, 3);
        try {
            return new AssetControlsV1(Authority.of(fields.get(0)), (int) powers, Roles.of(fields.get(2)),
                    kyc.getDataItems().isEmpty() ? Optional.empty() : Optional.of(KycPolicyV1.of(kyc)));
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    @Override
    public String toString() {
        return "AssetControlsV1[admin=" + admin + ", powers=" + powers + ", roles=" + roles + ", kyc=" + kyc + "]";
    }

    /**
     * An M-of-N set of key hashes (D2). Keys are kept in ascending byte order, the canonical form; a key appears once.
     */
    public record Authority(int threshold, List<byte[]> keys) {
        public Authority {
            Objects.requireNonNull(keys, "keys");
            if (keys.isEmpty() || keys.size() > MAX_KEYS || threshold < 1 || threshold > keys.size()) {
                throw new IllegalArgumentException("an authority is M-of-N with 1 <= M <= N <= " + MAX_KEYS);
            }
            keys = sortedKeys(keys, "authority");
        }

        public static Authority of(int threshold, byte[]... keys) {
            return new Authority(threshold, List.of(keys));
        }

        @Override
        public List<byte[]> keys() {
            return keys.stream().map(byte[]::clone).toList();
        }

        public boolean contains(byte[] keyHash) {
            return keys.stream().anyMatch(key -> Arrays.equals(key, keyHash));
        }

        /** Whether at least {@code threshold} of this authority's keys are among {@code signers}. */
        public boolean satisfiedBy(List<byte[]> signers) {
            long count = keys.stream().filter(key -> signers.stream().anyMatch(s -> Arrays.equals(s, key))).count();
            return count >= threshold;
        }

        Array item() {
            Array array = new Array();
            array.add(AssetCbor.uint(threshold));
            Array list = new Array();
            keys.forEach(key -> list.add(AssetCbor.bstr(key)));
            array.add(list);
            return array;
        }

        static Authority of(DataItem item) {
            List<DataItem> fields = AssetCbor.array(item, 2, 2).getDataItems();
            List<byte[]> keys = keyList(fields.get(1), 1);
            long threshold = AssetCbor.uintLong(fields.get(0));
            if (threshold > MAX_KEYS) throw AssetCbor.malformed("authority threshold");
            return new Authority((int) threshold, keys);
        }

        /** An optional authority: {@code []} is none. */
        static Optional<Authority> optional(DataItem item) {
            Array array = AssetCbor.array(item, 0, 2);
            return array.getDataItems().isEmpty() ? Optional.empty() : Optional.of(of(array));
        }

        static Array optionalItem(Optional<Authority> authority) {
            return authority.map(Authority::item).orElseGet(Array::new);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Authority that && threshold == that.threshold && keys.size() == that.keys.size()
                    && java.util.stream.IntStream.range(0, keys.size())
                    .allMatch(i -> Arrays.equals(keys.get(i), that.keys.get(i)));
        }

        @Override
        public int hashCode() {
            int hash = threshold;
            for (byte[] key : keys) hash = 31 * hash + Arrays.hashCode(key);
            return hash;
        }

        @Override
        public String toString() {
            return threshold + "-of-" + keys.stream().map(HexFormat.of()::formatHex).toList();
        }
    }

    /** The four role holders of D2; an empty one means only the admin holds the role. */
    public record Roles(Optional<Authority> freezer, Optional<Authority> forcedTransfer, Optional<Authority> pauser,
                        Optional<Authority> kycManager) {
        public static final Roles NONE = new Roles(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty());

        public Roles {
            Objects.requireNonNull(freezer, "freezer");
            Objects.requireNonNull(forcedTransfer, "forcedTransfer");
            Objects.requireNonNull(pauser, "pauser");
            Objects.requireNonNull(kycManager, "kycManager");
        }

        public Optional<Authority> get(Role role) {
            return switch (role) {
                case FREEZER -> freezer;
                case FORCED_TRANSFER -> forcedTransfer;
                case PAUSER -> pauser;
                case KYC_MANAGER -> kycManager;
            };
        }

        public Roles with(Role role, Optional<Authority> holder) {
            return new Roles(role == Role.FREEZER ? holder : freezer,
                    role == Role.FORCED_TRANSFER ? holder : forcedTransfer, role == Role.PAUSER ? holder : pauser,
                    role == Role.KYC_MANAGER ? holder : kycManager);
        }

        Array item() {
            Array array = new Array();
            for (Role role : Role.values()) array.add(Authority.optionalItem(get(role)));
            return array;
        }

        static Roles of(DataItem item) {
            List<DataItem> fields = AssetCbor.array(item, 4, 4).getDataItems();
            return new Roles(Authority.optional(fields.get(0)), Authority.optional(fields.get(1)),
                    Authority.optional(fields.get(2)), Authority.optional(fields.get(3)));
        }
    }

    /**
     * D6a {@code KycPolicyV1}: the two flags and the trusted verifier keys (0..8, ascending). Carried and validated in
     * M1 so the format is final; the ledger applies it from M1b.
     */
    public record KycPolicyV1(boolean requireSender, boolean requireReceiver, List<byte[]> verifiers) {
        public static final int MAX_VERIFIERS = 8;

        public KycPolicyV1 {
            Objects.requireNonNull(verifiers, "verifiers");
            if (verifiers.size() > MAX_VERIFIERS) throw new IllegalArgumentException("at most 8 verifiers");
            verifiers = sortedKeys(verifiers, "verifier");
        }

        @Override
        public List<byte[]> verifiers() {
            return verifiers.stream().map(byte[]::clone).toList();
        }

        public byte[] encode() {
            return AssetCbor.encode(item());
        }

        Array item() {
            Array array = new Array();
            array.add(AssetCbor.uint(requireSender ? 1 : 0));
            array.add(AssetCbor.uint(requireReceiver ? 1 : 0));
            Array list = new Array();
            verifiers.forEach(key -> list.add(AssetCbor.bstr(key)));
            array.add(list);
            return array;
        }

        static KycPolicyV1 of(DataItem item) {
            List<DataItem> fields = AssetCbor.array(item, 3, 3).getDataItems();
            return new KycPolicyV1(flag(fields.get(0)), flag(fields.get(1)), keyList(fields.get(2), 0));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof KycPolicyV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof AssetControlsV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }

    static boolean flag(DataItem item) {
        long value = AssetCbor.uintLong(item);
        if (value > 1) throw AssetCbor.malformed("a flag is 0 or 1");
        return value == 1;
    }

    /** Decodes a key list that must already be strictly ascending (the canonical form). */
    private static List<byte[]> keyList(DataItem item, int min) {
        List<byte[]> keys = new ArrayList<>();
        for (DataItem key : AssetCbor.array(item, min, MAX_KEYS).getDataItems()) keys.add(AssetCbor.bytes(key, 28, 28));
        for (int i = 1; i < keys.size(); i++) {
            if (Arrays.compareUnsigned(keys.get(i - 1), keys.get(i)) >= 0) {
                throw AssetCbor.malformed("keys are strictly ascending");
            }
        }
        return keys;
    }

    private static List<byte[]> sortedKeys(List<byte[]> keys, String name) {
        List<byte[]> copy = new ArrayList<>();
        for (byte[] key : keys) {
            if (key == null || key.length != 28) throw new IllegalArgumentException(name + " keys are 28 bytes");
            copy.add(key.clone());
        }
        copy.sort(Arrays::compareUnsigned);
        for (int i = 1; i < copy.size(); i++) {
            if (Arrays.equals(copy.get(i - 1), copy.get(i))) throw new IllegalArgumentException("duplicate " + name);
        }
        return List.copyOf(copy);
    }
}
