package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * State records of the {@code asset-payments} ledger (ADR-059 D14). Every record is one array in
 * the strict contract subset with a leading version, decoded only from its exact canonical bytes.
 */
public final class PaymentsRecords {
    private PaymentsRecords() {
    }

    /**
     * Registry status (D14). Genesis sets it; only a governed {@code ASSET_STATUS} command ({@link PaymentsGovernanceV1})
     * changes it. {@code WIND_DOWN} allows withdrawals and settlement only; {@code RETIRED} is terminal.
     */
    public enum AssetStatus {
        ACTIVE(0), DEPOSITS_PAUSED(1), TRANSFERS_PAUSED(2), WIND_DOWN(3), RETIRED(4),
        /**
         * ADR-061 D14: a governed {@code ASSET_HOLD} after an attributed issuer event on a CIP-113 asset. Deposits are
         * recorded {@code UNCREDITED(ASSET_HELD)}; transfers and voluntary withdrawals of the asset are refused, and
         * members refuse co-signed {@code Settle}. {@code Accept}, forced withdrawals and proof {@code Exit} continue.
         */
        ISSUER_HOLD(5);

        private final int code;

        AssetStatus(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        public boolean depositsEnabled() {
            return this == ACTIVE || this == TRANSFERS_PAUSED;
        }

        /** ADR-061 D14: the asset is held after an issuer event. */
        public boolean held() {
            return this == ISSUER_HOLD;
        }

        public boolean transfersEnabled() {
            return this == ACTIVE || this == DEPOSITS_PAUSED;
        }

        public static AssetStatus fromCode(long code) {
            for (AssetStatus status : values()) if (status.code == code) return status;
            throw AssetCbor.malformed("unknown asset status");
        }
    }

    /**
     * {@code [1, domain_id, address_network_id, network_magic, chain_id, genesis_id, application_id,
     * profile_id, profile_version, settings_digest]}. The settings digest binds the whole genesis
     * configuration, so a restart with different settings fails instead of diverging.
     */
    public record DomainRecordV1(Hash32 domainId, int addressNetworkId, long networkMagic, String chainId,
                                 Hash32 genesisId, String applicationId, String profileId, long profileVersion,
                                 Hash32 settingsDigest) {
        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(domainId.bytes()));
            array.add(AssetCbor.uint(addressNetworkId));
            array.add(AssetCbor.uint(networkMagic));
            array.add(new UnicodeString(chainId));
            array.add(AssetCbor.bstr(genesisId.bytes()));
            array.add(new UnicodeString(applicationId));
            array.add(new UnicodeString(profileId));
            array.add(AssetCbor.uint(profileVersion));
            array.add(AssetCbor.bstr(settingsDigest.bytes()));
            return AssetCbor.encode(array);
        }
    }

    /** ADR-061 D14: the trust labels an asset carries, next to the domain's. */
    public enum TrustLabel {
        FEDERATED_COSIGNED_WITH_ESCAPE_HATCH,
        /**
         * The issuer (and its admin set) can freeze the vault, seize or burn its tokens, and change the token's
         * transfer, third-party and unfracking logic for tokens already deposited; the deployment's CIP-113 upgrade
         * authority can re-point the dispatcher and delegates; a token can never be de-registered; payouts go only
         * to smart wallets and the issuer may refuse a recipient, which cannot be re-targeted; the escape hatch does
         * not override the issuer; after a seizure only the co-signed path pauses, so the loss falls on the last to
         * exit; every asset under one policy shares one freeze.
         */
        ISSUER_CONTROLLED,
        /** ADR-066 D9: the issuer can freeze accounts for this asset in the ledger ({@code FREEZE}). */
        ISSUER_CAN_FREEZE_ACCOUNTS,
        /** ADR-066 D9: the issuer can force transfers of this asset in the ledger ({@code FORCED_TRANSFER}). */
        ISSUER_CAN_FORCE_TRANSFERS,
        /** ADR-066 D9: the issuer can pause transfers of this asset in the ledger ({@code PAUSE}). */
        ISSUER_CAN_PAUSE_TRANSFERS,
        /** ADR-066 D9: the asset may require KYC to send or to receive ({@code KYC}). */
        KYC_POLICY;

        /** ADR-066 D9: the labels of the issuer powers set in {@code powers}, in bit order. */
        public static List<TrustLabel> controls(int powers) {
            List<TrustLabel> labels = new ArrayList<>();
            if ((powers & AssetControlsV1.FREEZE) != 0) labels.add(ISSUER_CAN_FREEZE_ACCOUNTS);
            if ((powers & AssetControlsV1.FORCED_TRANSFER) != 0) labels.add(ISSUER_CAN_FORCE_TRANSFERS);
            if ((powers & AssetControlsV1.PAUSE) != 0) labels.add(ISSUER_CAN_PAUSE_TRANSFERS);
            if ((powers & AssetControlsV1.KYC) != 0) labels.add(KYC_POLICY);
            return List.copyOf(labels);
        }
    }

    /**
     * ADR-061 D12: the genesis-fixed pins of a CIP-113 vault's custody, {@code [deployment, token, custody,
     * substandard, wiring0, baseline]}:
     * <ul>
     *   <li>the deployment identity: bootstrap transaction hash, params policy, PLB hash, registry node policy and
     *       {@code maxInlineDatumBytes};</li>
     *   <li>the custody backend ({@code julc} or {@code aiken}) and the exit delegate's hash ({@code e}; the
     *       registry entry's {@code script_hash} is {@code h} and its address the smart wallet);</li>
     *   <li>the substandard's id and version;</li>
     *   <li>wiring version 0: the params outpoint live at registration, its fields (dispatcher, issuance logic,
     *       transfer and third-party credentials) and that dispatcher's delegate hashes (transfer, third party,
     *       unfracking);</li>
     *   <li>the registry-node baseline (the transfer logic and {@code global_state_cs} at registration), for the
     *       drift flag only;</li>
     *   <li>{@code wiringKeys}: the bitmap of the wiring-0 fields that are verification-key credentials (bit 1 for a
     *       key issuance logic, which the pinned params validator accepts), encoded as a 21st element only when it is
     *       not zero.</li>
     * </ul>
     */
    public record Cip113Custody(byte[] bootstrapTxHash, byte[] paramsPolicy, byte[] plbHash, byte[] registryNodePolicy,
                                int maxInlineDatumBytes, String backend, byte[] exitDelegateHash, String substandard,
                                int substandardVersion, Hash32 params0TxId, int params0Index, byte[] dispatcher,
                                byte[] issuanceLogic, byte[] transferCredential, byte[] thirdPartyCredential,
                                byte[] transferDelegate, byte[] thirdPartyDelegate, byte[] unfrackingDelegate,
                                byte[] baselineTransferLogic, byte[] baselineGlobalStateCs, int wiringKeys) {
        /** Wiring-0 fields that are all script credentials. */
        public Cip113Custody(byte[] bootstrapTxHash, byte[] paramsPolicy, byte[] plbHash, byte[] registryNodePolicy,
                             int maxInlineDatumBytes, String backend, byte[] exitDelegateHash, String substandard,
                             int substandardVersion, Hash32 params0TxId, int params0Index, byte[] dispatcher,
                             byte[] issuanceLogic, byte[] transferCredential, byte[] thirdPartyCredential,
                             byte[] transferDelegate, byte[] thirdPartyDelegate, byte[] unfrackingDelegate,
                             byte[] baselineTransferLogic, byte[] baselineGlobalStateCs) {
            this(bootstrapTxHash, paramsPolicy, plbHash, registryNodePolicy, maxInlineDatumBytes, backend,
                    exitDelegateHash, substandard, substandardVersion, params0TxId, params0Index, dispatcher,
                    issuanceLogic, transferCredential, thirdPartyCredential, transferDelegate, thirdPartyDelegate,
                    unfrackingDelegate, baselineTransferLogic, baselineGlobalStateCs, 0);
        }

        /** Wiring version 0's fields, credential kinds included. */
        public org.yanoproject.x.assets.contracts.Cip113WiringClaimV1.Fields wiring0() {
            return new org.yanoproject.x.assets.contracts.Cip113WiringClaimV1.Fields(dispatcher, issuanceLogic,
                    transferCredential, thirdPartyCredential, wiringKeys);
        }

        public Cip113Custody {
            bootstrapTxHash = fixed(bootstrapTxHash, 32, "bootstrap tx hash");
            paramsPolicy = fixed(paramsPolicy, 28, "params policy");
            plbHash = fixed(plbHash, 28, "PLB hash");
            registryNodePolicy = fixed(registryNodePolicy, 28, "registry node policy");
            exitDelegateHash = fixed(exitDelegateHash, 28, "exit delegate hash");
            dispatcher = fixed(dispatcher, 28, "dispatcher");
            issuanceLogic = fixed(issuanceLogic, 28, "issuance logic");
            transferCredential = fixed(transferCredential, 28, "transfer credential");
            thirdPartyCredential = fixed(thirdPartyCredential, 28, "third-party credential");
            transferDelegate = fixed(transferDelegate, 28, "transfer delegate");
            thirdPartyDelegate = fixed(thirdPartyDelegate, 28, "third-party delegate");
            unfrackingDelegate = fixed(unfrackingDelegate, 28, "unfracking delegate");
            baselineTransferLogic = fixed(baselineTransferLogic, 28, "baseline transfer logic");
            baselineGlobalStateCs = Objects.requireNonNull(baselineGlobalStateCs, "baseline global state").clone();
            Objects.requireNonNull(params0TxId, "params outpoint");
            if (maxInlineDatumBytes < 40 || maxInlineDatumBytes > 65_536 || params0Index < 0
                    || !("julc".equals(backend) || "aiken".equals(backend))
                    || substandard == null || substandard.isEmpty() || substandard.length() > 32
                    || substandardVersion < 0 || baselineGlobalStateCs.length > 28
                    // The dispatcher is a withdrawal script, so it is never a key credential.
                    || wiringKeys < 0 || wiringKeys > 0b1110) {
                throw new IllegalArgumentException("invalid CIP-113 custody pins");
            }
        }

        private static byte[] fixed(byte[] value, int length, String name) {
            if (value == null || value.length != length) throw new IllegalArgumentException(name + " size");
            return value.clone();
        }

        Array encode() {
            Array array = new Array();
            for (byte[] value : List.of(bootstrapTxHash, paramsPolicy, plbHash, registryNodePolicy)) {
                array.add(AssetCbor.bstr(value));
            }
            array.add(AssetCbor.uint(maxInlineDatumBytes));
            array.add(new UnicodeString(backend));
            array.add(AssetCbor.bstr(exitDelegateHash));
            array.add(new UnicodeString(substandard));
            array.add(AssetCbor.uint(substandardVersion));
            array.add(AssetCbor.bstr(params0TxId.bytes()));
            array.add(AssetCbor.uint(params0Index));
            for (byte[] value : List.of(dispatcher, issuanceLogic, transferCredential, thirdPartyCredential,
                    transferDelegate, thirdPartyDelegate, unfrackingDelegate, baselineTransferLogic,
                    baselineGlobalStateCs)) {
                array.add(AssetCbor.bstr(value));
            }
            if (wiringKeys != 0) array.add(AssetCbor.uint(wiringKeys));
            return array;
        }

        static Cip113Custody decode(DataItem item) {
            List<DataItem> f = AssetCbor.array(item, 20, 21).getDataItems();
            long keys = f.size() == 21 ? AssetCbor.uintLong(f.get(20)) : 0;
            if (f.size() == 21 && (keys == 0 || keys > 0b1110)) throw AssetCbor.malformed("CIP-113 wiring kinds");
            return new Cip113Custody(AssetCbor.bytes(f.get(0), 32, 32), AssetCbor.bytes(f.get(1), 28, 28),
                    AssetCbor.bytes(f.get(2), 28, 28), AssetCbor.bytes(f.get(3), 28, 28),
                    (int) AssetCbor.uintLong(f.get(4)), AssetCbor.text(f.get(5), 8), AssetCbor.bytes(f.get(6), 28, 28),
                    AssetCbor.text(f.get(7), 32), (int) AssetCbor.uintLong(f.get(8)),
                    Hash32.of(AssetCbor.bytes(f.get(9), 32, 32)), (int) AssetCbor.uintLong(f.get(10)),
                    AssetCbor.bytes(f.get(11), 28, 28), AssetCbor.bytes(f.get(12), 28, 28),
                    AssetCbor.bytes(f.get(13), 28, 28), AssetCbor.bytes(f.get(14), 28, 28),
                    AssetCbor.bytes(f.get(15), 28, 28), AssetCbor.bytes(f.get(16), 28, 28),
                    AssetCbor.bytes(f.get(17), 28, 28), AssetCbor.bytes(f.get(18), 28, 28),
                    AssetCbor.bytes(f.get(19), 0, 28), (int) keys);
        }
    }

    /**
     * {@code [1, vault_id, asset, script_hash(28), vault_address: tstr, status, active_from_slot,
     * added_at_height, ticker: tstr, decimals]}, and for a CIP-113 vault (ADR-061 D1) an eleventh element, its
     * {@link Cip113Custody} pins, and for a CIP-113 vault with issuer controls (ADR-066 D2) a twelfth, its genesis
     * {@link AssetControlsV1}. A native vault's entry is byte for byte the ten-element form, and a CIP-113 vault
     * without controls the eleven-element form. Ticker and decimals are display data only.
     */
    public record RegistryEntryV1(Hash32 vaultId, AssetId asset, byte[] scriptHash, String vaultAddress,
                                  AssetStatus status, long activeFromSlot, long addedAtHeight, String ticker,
                                  int decimals, Optional<Cip113Custody> custody, Optional<AssetControlsV1> controls) {
        /** An entry without issuer controls. */
        public RegistryEntryV1(Hash32 vaultId, AssetId asset, byte[] scriptHash, String vaultAddress,
                               AssetStatus status, long activeFromSlot, long addedAtHeight, String ticker,
                               int decimals, Optional<Cip113Custody> custody) {
            this(vaultId, asset, scriptHash, vaultAddress, status, activeFromSlot, addedAtHeight, ticker, decimals,
                    custody, Optional.empty());
        }

        /** A native vault's entry. */
        public RegistryEntryV1(Hash32 vaultId, AssetId asset, byte[] scriptHash, String vaultAddress,
                               AssetStatus status, long activeFromSlot, long addedAtHeight, String ticker,
                               int decimals) {
            this(vaultId, asset, scriptHash, vaultAddress, status, activeFromSlot, addedAtHeight, ticker, decimals,
                    Optional.empty());
        }

        /** The asset's trust labels: the domain's, and {@code ISSUER_CONTROLLED} for a CIP-113 asset (D14). */
        public List<TrustLabel> trustLabels() {
            return custody.isPresent()
                    ? List.of(TrustLabel.FEDERATED_COSIGNED_WITH_ESCAPE_HATCH, TrustLabel.ISSUER_CONTROLLED)
                    : List.of(TrustLabel.FEDERATED_COSIGNED_WITH_ESCAPE_HATCH);
        }

        /** The same entry with {@code next} as its status ({@code ASSET_HOLD}, {@code ASSET_RESUME}). */
        public RegistryEntryV1 withStatus(AssetStatus next) {
            return new RegistryEntryV1(vaultId, asset, scriptHash, vaultAddress, next, activeFromSlot, addedAtHeight,
                    ticker, decimals, custody, controls);
        }

        public RegistryEntryV1 {
            Objects.requireNonNull(custody, "custody");
            Objects.requireNonNull(controls, "controls");
            if (controls.isPresent() && custody.isEmpty()) {
                throw new IllegalArgumentException("issuer controls apply to CIP-113 vaults only (ADR-066 D1)");
            }
            if (status == AssetStatus.ISSUER_HOLD && custody.isEmpty()) {
                throw new IllegalArgumentException("ISSUER_HOLD applies to CIP-113 assets only");
            }
            Objects.requireNonNull(vaultId, "vault id");
            Objects.requireNonNull(asset, "asset");
            Objects.requireNonNull(status, "status");
            if (scriptHash == null || scriptHash.length != 28) throw new IllegalArgumentException("script hash is 28 bytes");
            if (vaultAddress == null || vaultAddress.isEmpty() || vaultAddress.length() > 128
                    || ticker == null || ticker.length() > 16 || decimals < 0 || decimals > 19
                    || activeFromSlot < 0 || addedAtHeight < 0) {
                throw new IllegalArgumentException("invalid registry entry");
            }
            scriptHash = scriptHash.clone();
        }

        @Override
        public byte[] scriptHash() {
            return scriptHash.clone();
        }

        /** Equal exactly when the canonical encodings are equal. */
        @Override
        public boolean equals(Object other) {
            return other instanceof RegistryEntryV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(PaymentsBodies.assetItem(asset));
            array.add(AssetCbor.bstr(scriptHash));
            array.add(new UnicodeString(vaultAddress));
            array.add(AssetCbor.uint(status.code()));
            array.add(AssetCbor.uint(activeFromSlot));
            array.add(AssetCbor.uint(addedAtHeight));
            array.add(new UnicodeString(ticker));
            array.add(AssetCbor.uint(decimals));
            custody.ifPresent(pins -> array.add(pins.encode()));
            controls.ifPresent(declared -> array.add(declared.item()));
            return AssetCbor.encode(array);
        }

        public static RegistryEntryV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 10, 11, 12).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("registry entry version");
            try {
                return new RegistryEntryV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                        PaymentsBodies.asset(items.get(2)), AssetCbor.bytes(items.get(3), 28, 28),
                        AssetCbor.text(items.get(4), 128), AssetStatus.fromCode(AssetCbor.uintLong(items.get(5))),
                        AssetCbor.uintLong(items.get(6)), AssetCbor.uintLong(items.get(7)),
                        AssetCbor.text(items.get(8), 64), (int) Math.min(AssetCbor.uintLong(items.get(9)), 64),
                        items.size() >= 11 ? Optional.of(Cip113Custody.decode(items.get(10))) : Optional.empty(),
                        items.size() == 12 ? Optional.of(AssetControlsV1.of(items.get(11))) : Optional.empty());
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /**
     * {@code [1, credential_kind, key_hash(28), created_height, rotations, [* grant_id]]}. The
     * {@code AccountId} (the key) never changes; the owner credential does on rotation (D14a).
     */
    public record AccountRecordV1(int credentialKind, byte[] keyHash, long createdHeight, long rotations,
                                  List<Hash32> grants) {
        public AccountRecordV1 {
            if (credentialKind < 0 || credentialKind > 1 || keyHash == null || keyHash.length != 28
                    || createdHeight < 0 || rotations < 0) {
                throw new IllegalArgumentException("invalid account record");
            }
            grants = List.copyOf(grants);
            if (grants.size() > AssetPaymentsContract.MAX_GRANTS_PER_ACCOUNT) {
                throw new IllegalArgumentException("too many grants");
            }
            keyHash = keyHash.clone();
        }

        @Override
        public byte[] keyHash() {
            return keyHash.clone();
        }

        /** Equal exactly when the canonical encodings are equal. */
        @Override
        public boolean equals(Object other) {
            return other instanceof AccountRecordV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }

        public AccountRecordV1 withGrants(List<Hash32> newGrants) {
            return new AccountRecordV1(credentialKind, keyHash, createdHeight, rotations, newGrants);
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.uint(credentialKind));
            array.add(AssetCbor.bstr(keyHash));
            array.add(AssetCbor.uint(createdHeight));
            array.add(AssetCbor.uint(rotations));
            Array list = new Array();
            grants.forEach(grant -> list.add(AssetCbor.bstr(grant.bytes())));
            array.add(list);
            return AssetCbor.encode(array);
        }

        public static AccountRecordV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 6).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("account version");
            List<Hash32> grants = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(5), 0, AssetPaymentsContract.MAX_GRANTS_PER_ACCOUNT)
                    .getDataItems()) {
                grants.add(Hash32.of(AssetCbor.bytes(item, 32, 32)));
            }
            return new AccountRecordV1((int) AssetCbor.uintLong(items.get(1)), AssetCbor.bytes(items.get(2), 28, 28),
                    AssetCbor.uintLong(items.get(3)), AssetCbor.uintLong(items.get(4)), grants);
        }
    }

    public enum Outcome { ACCEPTED, REJECTED }

    /**
     * {@code ReceiptV1(IntentId, AccountId, action, AssetId, amount, outcome, height)} (D14), plus the
     * rejection code: {@code [1, intent_id, account_id, action, asset / [], amount, outcome, reason,
     * height]}. Emitted once per authenticated, not-yet-used intent, whether accepted or rejected (in a composite, only
     * for an accepted one).
     *
     * <p>ADR-059 D14 (r28): the receipt is an outcome record, not state. Its body is these bytes; the record's source
     * is {@code asset-payments} (or the composite component's id) and its lookup key the 32-byte intent id. A receipt
     * is proved by the record, its Merkle path to the outcome root of its block's entry (ADR-071 D2) and a state
     * proof of that entry under a chosen root, normally the latest L1-anchored one; a verifier checks the
     * expected source and intent id against the record and shows the outcome from this decoded body, after checking
     * that its {@code intentId} is the one requested. The codec stays v1, amended in place.
     */
    public record ReceiptV1(Hash32 intentId, byte[] accountId, String action, Optional<AssetId> asset,
                            BigInteger amount, Outcome outcome, String reason, long height) {
        public ReceiptV1 {
            Objects.requireNonNull(intentId, "intent id");
            AssetPaymentsContract.requireAccount(accountId);
            Objects.requireNonNull(asset, "asset");
            Quantities.requireU64(amount, "amount");
            Objects.requireNonNull(outcome, "outcome");
            if (action == null || action.isEmpty() || action.length() > 64 || reason == null || reason.length() > 64
                    || height < 0 || (outcome == Outcome.ACCEPTED) != reason.isEmpty()) {
                throw new IllegalArgumentException("invalid receipt");
            }
            accountId = accountId.clone();
        }

        @Override
        public byte[] accountId() {
            return accountId.clone();
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(intentId.bytes()));
            array.add(AssetCbor.bstr(accountId));
            array.add(new UnicodeString(action));
            array.add(asset.map(PaymentsBodies::assetItem).orElseGet(Array::new));
            array.add(AssetCbor.uint(amount));
            array.add(AssetCbor.uint(outcome.ordinal()));
            array.add(new UnicodeString(reason));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static ReceiptV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 9).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("receipt version");
            Array assetItem = AssetCbor.array(items.get(4), 0, 2);
            Optional<AssetId> asset = assetItem.getDataItems().isEmpty()
                    ? Optional.empty() : Optional.of(PaymentsBodies.asset(assetItem));
            long outcome = AssetCbor.uintLong(items.get(6));
            if (outcome > 1) throw AssetCbor.malformed("receipt outcome");
            try {
                return new ReceiptV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                        AssetCbor.bytes(items.get(2), 28, 28), AssetCbor.text(items.get(3), 64), asset,
                        AssetCbor.uint(items.get(5), Quantities.MAX_U64), Outcome.values()[(int) outcome],
                        AssetCbor.text(items.get(7), 64), AssetCbor.uintLong(items.get(8)));
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ReceiptV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }
    }

    // ------------------------------------------------------------------ ADR-065 open vault

    /** ADR-065 D6: {@code ap/lanes}, the listed lane ids in listing order: {@code [* lane_id]}. */
    public static byte[] encodeLanes(List<Hash32> lanes) {
        if (lanes.size() > AssetPaymentsContract.MAX_LANES) throw new IllegalArgumentException("too many lanes");
        Array array = new Array();
        lanes.forEach(lane -> array.add(AssetCbor.bstr(lane.bytes())));
        return AssetCbor.encode(array);
    }

    public static List<Hash32> decodeLanes(byte[] bytes) {
        List<Hash32> out = new ArrayList<>();
        for (DataItem item : AssetCbor.array(AssetCbor.decodeArray(bytes, arities(AssetPaymentsContract.MAX_LANES)),
                0, AssetPaymentsContract.MAX_LANES).getDataItems()) {
            out.add(Hash32.of(AssetCbor.bytes(item, 32, 32)));
        }
        return List.copyOf(out);
    }

    /** One held deposit of an account: its id, its lane and the asset the record does not name (ADR-065 D7). */
    public record HeldEntry(Hash32 depositId, Hash32 laneId, AssetId asset) {
        public HeldEntry {
            Objects.requireNonNull(depositId, "deposit id");
            Objects.requireNonNull(laneId, "lane id");
            Objects.requireNonNull(asset, "asset");
        }
    }

    /** ADR-065 D7: {@code ap/held/<AccountId>}, {@code [* [deposit_id, lane_id, asset]]}, at most 32 entries. */
    public static byte[] encodeHeld(List<HeldEntry> held) {
        if (held.size() > AssetPaymentsContract.MAX_HELD) throw new IllegalArgumentException("held index is full");
        Array array = new Array();
        for (HeldEntry entry : held) {
            Array item = new Array();
            item.add(AssetCbor.bstr(entry.depositId().bytes()));
            item.add(AssetCbor.bstr(entry.laneId().bytes()));
            item.add(PaymentsBodies.assetItem(entry.asset()));
            array.add(item);
        }
        return AssetCbor.encode(array);
    }

    public static List<HeldEntry> decodeHeld(byte[] bytes) {
        List<HeldEntry> out = new ArrayList<>();
        for (DataItem item : AssetCbor.array(AssetCbor.decodeArray(bytes, arities(AssetPaymentsContract.MAX_HELD)),
                0, AssetPaymentsContract.MAX_HELD).getDataItems()) {
            List<DataItem> fields = AssetCbor.array(item, 3, 3).getDataItems();
            out.add(new HeldEntry(Hash32.of(AssetCbor.bytes(fields.get(0), 32, 32)),
                    Hash32.of(AssetCbor.bytes(fields.get(1), 32, 32)), PaymentsBodies.asset(fields.get(2))));
        }
        return List.copyOf(out);
    }

    /** One vault or lane with work: the bitmap of its 16 shard queues that are not empty (bit {@code i} is shard i). */
    public record ActiveQueue(Hash32 id, int shards) {
        public ActiveQueue {
            Objects.requireNonNull(id, "id");
            if (shards <= 0 || shards > 0xFFFF) throw new IllegalArgumentException("an active entry has a queue");
        }
    }

    /**
     * ADR-065 D6: {@code ap/active-queues}, {@code [[cursor_id / h'', cursor_shard], [* [id, shard_bitmap]]]}, written
     * only on a chain with an open vault. It lists the dedicated vaults and lanes whose settlement queues hold work,
     * strictly ascending by id bytes, and the {@code (id, shard)} key the next flush starts from (empty: the first
     * pair). The flush visits the non-empty {@code (id, shard)} pairs in that stable key order, round-robin from the
     * cursor, so a queue that empties and refills keeps its place and can never overtake a waiting pair; its reads
     * scale with the queues that hold work, never with the lane count; and it stops at the first effect-limit
     * refusal, which the next block resumes at.
     */
    public record ActiveQueuesV1(Optional<Hash32> cursorId, int cursorShard, List<ActiveQueue> entries) {
        /** Every dedicated vault and every lane can be active at once. */
        public static final int MAX_ENTRIES = AssetPaymentsContract.MAX_VAULTS + AssetPaymentsContract.MAX_LANES;
        public static final ActiveQueuesV1 EMPTY = new ActiveQueuesV1(Optional.empty(), 0, List.of());

        public ActiveQueuesV1 {
            Objects.requireNonNull(cursorId, "cursor id");
            entries = List.copyOf(entries);
            if (cursorShard < 0 || cursorShard > 15 || entries.size() > MAX_ENTRIES
                    || (cursorId.isEmpty() && cursorShard != 0)) {
                throw new IllegalArgumentException("invalid active queues");
            }
            for (int i = 1; i < entries.size(); i++) {
                if (entries.get(i - 1).id().compareTo(entries.get(i).id()) >= 0) {
                    throw new IllegalArgumentException("active queues are strictly ascending by id");
                }
            }
        }

        /** This set with {@code shard} of {@code id} marked non-empty, in its key position; the cursor is kept. */
        public ActiveQueuesV1 with(Hash32 id, int shard) {
            List<ActiveQueue> next = new ArrayList<>(entries);
            int position = 0;
            while (position < next.size() && next.get(position).id().compareTo(id) < 0) position++;
            if (position < next.size() && next.get(position).id().equals(id)) {
                next.set(position, new ActiveQueue(id, next.get(position).shards() | (1 << shard)));
            } else {
                next.add(position, new ActiveQueue(id, 1 << shard));
            }
            return new ActiveQueuesV1(cursorId, cursorShard, next);
        }

        public byte[] encode() {
            Array array = new Array();
            Array cursor = new Array();
            cursor.add(AssetCbor.bstr(cursorId.map(Hash32::bytes).orElse(new byte[0])));
            cursor.add(AssetCbor.uint(cursorShard));
            array.add(cursor);
            Array list = new Array();
            for (ActiveQueue entry : entries) {
                Array item = new Array();
                item.add(AssetCbor.bstr(entry.id().bytes()));
                item.add(AssetCbor.uint(entry.shards()));
                list.add(item);
            }
            array.add(list);
            return AssetCbor.encode(array);
        }

        public static ActiveQueuesV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 2).getDataItems();
            List<DataItem> cursor = AssetCbor.array(items.get(0), 2, 2).getDataItems();
            List<ActiveQueue> entries = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, MAX_ENTRIES).getDataItems()) {
                List<DataItem> fields = AssetCbor.array(item, 2, 2).getDataItems();
                long shards = AssetCbor.uintLong(fields.get(1));
                if (shards > 0xFFFF) throw AssetCbor.malformed("shard bitmap");
                entries.add(new ActiveQueue(Hash32.of(AssetCbor.bytes(fields.get(0), 32, 32)), (int) shards));
            }
            long shard = AssetCbor.uintLong(cursor.get(1));
            if (shard > 15) throw AssetCbor.malformed("active queue cursor");
            try {
                return new ActiveQueuesV1(optionalHash(cursor.get(0)), (int) shard, entries);
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /**
     * ADR-065 D6 gates 2 and 3: {@code ap/open-vault-gate}, {@code [1, shard_bootstrap_tx, anchor_bootstrap_tx,
     * anchor_bootstrap_height, anchor_advance_tx]}: the verified bootstrap of the open vault's 16 shards, the stable
     * {@code asset-anchor-v1} bootstrap and the anchored app height it carries, and the first verified advance carrying
     * the approved members at a strictly greater anchored height (059-D8b). Each transaction is empty until recorded;
     * the height is 0 until the anchor bootstrap is.
     */
    public record OpenVaultGateV1(Optional<Hash32> shardBootstrapTx, Optional<Hash32> anchorBootstrapTx,
                                  long anchorBootstrapHeight, Optional<Hash32> anchorAdvanceTx) {
        public static final OpenVaultGateV1 NONE = new OpenVaultGateV1(Optional.empty(), Optional.empty(), 0,
                Optional.empty());

        public OpenVaultGateV1 {
            Objects.requireNonNull(shardBootstrapTx, "shard bootstrap");
            Objects.requireNonNull(anchorBootstrapTx, "anchor bootstrap");
            Objects.requireNonNull(anchorAdvanceTx, "anchor advance");
            if (anchorAdvanceTx.isPresent() && anchorBootstrapTx.isEmpty()) {
                throw new IllegalArgumentException("an anchor advance follows the anchor bootstrap");
            }
            if (anchorBootstrapHeight < 0 || (anchorBootstrapTx.isEmpty() && anchorBootstrapHeight != 0)) {
                throw new IllegalArgumentException("the bootstrap height is recorded with the bootstrap");
            }
        }

        public boolean bootstrapped() {
            return shardBootstrapTx.isPresent();
        }

        public boolean anchored() {
            return anchorAdvanceTx.isPresent();
        }

        public OpenVaultGateV1 withShardBootstrap(Hash32 tx) {
            return new OpenVaultGateV1(Optional.of(tx), anchorBootstrapTx, anchorBootstrapHeight, anchorAdvanceTx);
        }

        public OpenVaultGateV1 withAnchorBootstrap(Hash32 tx, long height) {
            return new OpenVaultGateV1(shardBootstrapTx, Optional.of(tx), height, Optional.empty());
        }

        public OpenVaultGateV1 withAnchorAdvance(Hash32 tx) {
            return new OpenVaultGateV1(shardBootstrapTx, anchorBootstrapTx, anchorBootstrapHeight, Optional.of(tx));
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(shardBootstrapTx.map(Hash32::bytes).orElse(new byte[0])));
            array.add(AssetCbor.bstr(anchorBootstrapTx.map(Hash32::bytes).orElse(new byte[0])));
            array.add(AssetCbor.uint(anchorBootstrapHeight));
            array.add(AssetCbor.bstr(anchorAdvanceTx.map(Hash32::bytes).orElse(new byte[0])));
            return AssetCbor.encode(array);
        }

        public static OpenVaultGateV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 5).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("open vault gate version");
            try {
                return new OpenVaultGateV1(optionalHash(items.get(1)), optionalHash(items.get(2)),
                        AssetCbor.uintLong(items.get(3)), optionalHash(items.get(4)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /**
     * Gateway readiness gates: {@code ap/ready/thread} and {@code ap/ready/shards/<VaultId>}, {@code [1, tx_id]}: the
     * L1 transaction of the finalized, verified fact (the exit-mode thread's placement, or a dedicated vault's shard
     * bootstrap). Written once.
     */
    public record ReadyFactV1(Hash32 txId) {
        public ReadyFactV1 {
            Objects.requireNonNull(txId, "tx id");
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(txId.bytes()));
            return AssetCbor.encode(array);
        }

        public static ReadyFactV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 2).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("ready fact version");
            return new ReadyFactV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)));
        }
    }

    /**
     * ADR-065 D16, 059-D8g §3: {@code ap/exit-mode}, {@code [1, tx_id, frozen_root, frozen_height, frozen_at_ms,
     * height]}: the finalized {@code asset-exit-mode-v1} observation and the app height that recorded it. Written once;
     * from then on the ledger refuses every intent, reservation and credit.
     */
    public record ExitModeV1(Hash32 txId, Hash32 frozenRoot, long frozenHeight, long frozenAtMs, long height) {
        public ExitModeV1 {
            Objects.requireNonNull(txId, "tx id");
            Objects.requireNonNull(frozenRoot, "frozen root");
            if (frozenHeight < 0 || frozenAtMs < 0 || height < 0) throw new IllegalArgumentException("exit mode");
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(txId.bytes()));
            array.add(AssetCbor.bstr(frozenRoot.bytes()));
            array.add(AssetCbor.uint(frozenHeight));
            array.add(AssetCbor.uint(frozenAtMs));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static ExitModeV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 6).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("exit mode version");
            return new ExitModeV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                    Hash32.of(AssetCbor.bytes(items.get(2), 32, 32)), AssetCbor.uintLong(items.get(3)),
                    AssetCbor.uintLong(items.get(4)), AssetCbor.uintLong(items.get(5)));
        }
    }

    /**
     * ADR-059 D8g R3, ADR-065 D18: {@code ap/forced/<requestId>}, the one record of a finalized forced-withdrawal
     * request, {@code [1, outcome, id, reason, height]}:
     * <ul>
     *   <li>{@code RESERVED}: {@code id} is the user withdrawal claim reserved for it, {@code reason}
     *       {@code NONE};</li>
     *   <li>{@code REJECTED}: {@code id} is empty and {@code reason} says why;</li>
     *   <li>{@code RELEASED}: {@code id} is the held deposit released for it (D18), {@code reason} {@code NONE}.</li>
     * </ul>
     * {@code height} is the app height that recorded it. Written once and deleted only when the request token's burn
     * is observed (R4). Its inclusion proof lets the requester burn the token (R2); its exclusion proof past the
     * deadline lets anyone enter exit mode (trigger (b)).
     */
    public record ForcedRecordV1(ForcedOutcome outcome, Optional<Hash32> id, ForcedReason reason, long height) {
        public ForcedRecordV1 {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(reason, "reason");
            if (height < 0) throw new IllegalArgumentException("forced record height");
            if ((outcome == ForcedOutcome.REJECTED) != id.isEmpty()
                    || (outcome == ForcedOutcome.REJECTED) == (reason == ForcedReason.NONE)) {
                throw new IllegalArgumentException("a rejection carries a reason and no id; any other outcome an id");
            }
        }

        public static ForcedRecordV1 reserved(Hash32 claimId, long height) {
            return new ForcedRecordV1(ForcedOutcome.RESERVED, Optional.of(claimId), ForcedReason.NONE, height);
        }

        public static ForcedRecordV1 released(Hash32 depositId, long height) {
            return new ForcedRecordV1(ForcedOutcome.RELEASED, Optional.of(depositId), ForcedReason.NONE, height);
        }

        public static ForcedRecordV1 rejected(ForcedReason reason, long height) {
            return new ForcedRecordV1(ForcedOutcome.REJECTED, Optional.empty(), reason, height);
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.uint(outcome.code()));
            array.add(AssetCbor.bstr(id.map(Hash32::bytes).orElse(new byte[0])));
            array.add(AssetCbor.uint(reason.code()));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static ForcedRecordV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 5).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("forced record version");
            try {
                return new ForcedRecordV1(ForcedOutcome.of(AssetCbor.uintLong(items.get(1))),
                        optionalHash(items.get(2)), ForcedReason.of(AssetCbor.uintLong(items.get(3))),
                        AssetCbor.uintLong(items.get(4)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /** The outcome of a forced-withdrawal request (ADR-059 D8g R3, ADR-065 D18). */
    public enum ForcedOutcome {
        RESERVED(0), REJECTED(1), RELEASED(2);

        private final int code;

        ForcedOutcome(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        static ForcedOutcome of(long code) {
            for (ForcedOutcome outcome : values()) {
                if (outcome.code == code) return outcome;
            }
            throw AssetCbor.malformed("forced outcome");
        }
    }

    /**
     * Why a forced-withdrawal request was rejected: the exhaustive list of ADR-059 D8g R3, plus ADR-065 D18's
     * {@code NOT_RELEASABLE}. {@code NONE} is the reason of every other outcome.
     */
    public enum ForcedReason {
        NONE(0), MALFORMED(1), WRONG_DOMAIN(2), UNKNOWN_ACCOUNT(3), NOT_OWNER(4), UNKNOWN_VAULT(5),
        INFEASIBLE_RECIPIENT(6), BELOW_MINIMUM(7), INSUFFICIENT_BALANCE(8), DOMAIN_FROZEN(9), NOT_RELEASABLE(10);

        private final int code;

        ForcedReason(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        static ForcedReason of(long code) {
            for (ForcedReason reason : values()) {
                if (reason.code == code) return reason;
            }
            throw AssetCbor.malformed("forced reason");
        }
    }

    private static Optional<Hash32> optionalHash(DataItem item) {
        byte[] bytes = AssetCbor.bytes(item, 0, 32);
        if (bytes.length != 0 && bytes.length != 32) throw AssetCbor.malformed("a hash or nothing");
        return bytes.length == 0 ? Optional.empty() : Optional.of(Hash32.of(bytes));
    }

    private static int[] arities(int max) {
        int[] out = new int[max + 1];
        for (int i = 0; i <= max; i++) out[i] = i;
        return out;
    }

    /** Small fixed-shape values: a u64, and arrays of u64s / an id plus a u64. */
    public static byte[] encodeU64s(long... values) {
        Array array = new Array();
        for (long value : values) array.add(AssetCbor.uint(value));
        return AssetCbor.encode(array);
    }

    public static long[] decodeU64s(byte[] bytes, int count) {
        List<DataItem> items = AssetCbor.decodeArray(bytes, count).getDataItems();
        long[] out = new long[count];
        for (int i = 0; i < count; i++) out[i] = AssetCbor.uintLong(items.get(i));
        return out;
    }

    public static byte[] encodeAmount(BigInteger amount) {
        Array array = new Array();
        array.add(AssetCbor.uint(Quantities.requireU64(amount, "amount")));
        return AssetCbor.encode(array);
    }

    public static BigInteger decodeAmount(byte[] bytes) {
        return AssetCbor.uint(AssetCbor.decodeArray(bytes, 1).getDataItems().getFirst(), Quantities.MAX_U64);
    }
}
