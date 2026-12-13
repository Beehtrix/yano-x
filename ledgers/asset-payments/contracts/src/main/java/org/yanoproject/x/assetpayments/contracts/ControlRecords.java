package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ADR-066 state records of the asset controls (D3-D6): the issuer command receipt, the freeze and pause flags, the
 * members' account hold and the forced-transfer record, and the refusal codes the controls add. Each is one array
 * in the strict contract subset with a leading version, decoded only from its exact canonical bytes.
 */
public final class ControlRecords {
    private ControlRecords() {
    }

    // ------------------------------------------------------------------ refusal codes (ADR-066 §7)

    public static final String ACCOUNT_FROZEN = "ACCOUNT_FROZEN";
    public static final String RECIPIENT_FROZEN = "RECIPIENT_FROZEN";
    public static final String ACCOUNT_HELD = "ACCOUNT_HELD";
    public static final String RECIPIENT_HELD = "RECIPIENT_HELD";
    public static final String ISSUER_POWER_ABSENT = "ISSUER_POWER_ABSENT";
    public static final String ASSET_PAUSED_BY_ISSUER = "ASSET_PAUSED_BY_ISSUER";
    public static final String KYC_REQUIRED = "KYC_REQUIRED";
    public static final String RECIPIENT_KYC_REQUIRED = "RECIPIENT_KYC_REQUIRED";
    public static final String THRESHOLD_TOO_LOW = "THRESHOLD_TOO_LOW";
    public static final String NO_ESCAPE_HATCH = "NO_ESCAPE_HATCH";
    /** The codes ADR-066 adds to intent receipts, issuer receipts and governance decisions. */
    public static final Set<String> REFUSALS = Set.of(ACCOUNT_FROZEN, RECIPIENT_FROZEN, ACCOUNT_HELD, RECIPIENT_HELD,
            ISSUER_POWER_ABSENT, ASSET_PAUSED_BY_ISSUER, KYC_REQUIRED, RECIPIENT_KYC_REQUIRED, THRESHOLD_TOO_LOW,
            NO_ESCAPE_HATCH);

    /**
     * D3: {@code ap/issuer-receipt/<VaultId><CommandId>}, {@code [1, vault_id, command_id, action, reason_hash / h'',
     * outcome, reason, height]}, written once for every authenticated, unused issuer command, applied or refused.
     * {@code action} is the {@link IssuerCommandV1.Action#code()}; {@code reason_hash} is the signed reason of an
     * action that carries one (freeze, forced transfer, pause and resume), so the audit trail keeps it after the flag
     * it set is removed; {@code outcome} is {@link PaymentsRecords.Outcome}'s ordinal.
     */
    public record IssuerReceiptV1(Hash32 vaultId, Hash32 commandId, int action, Optional<Hash32> reasonHash,
                                  PaymentsRecords.Outcome outcome, String reason, long height) {
        public IssuerReceiptV1 {
            Objects.requireNonNull(vaultId, "vault id");
            Objects.requireNonNull(commandId, "command id");
            Objects.requireNonNull(reasonHash, "reason hash");
            Objects.requireNonNull(outcome, "outcome");
            if (action < 0 || action > 6 || reason == null || reason.length() > 64 || height < 0
                    || (outcome == PaymentsRecords.Outcome.ACCEPTED) != reason.isEmpty()) {
                throw new IllegalArgumentException("invalid issuer receipt");
            }
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(AssetCbor.bstr(commandId.bytes()));
            array.add(AssetCbor.uint(action));
            array.add(AssetCbor.bstr(reasonHash.map(Hash32::bytes).orElse(new byte[0])));
            array.add(AssetCbor.uint(outcome.ordinal()));
            array.add(new UnicodeString(reason));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static IssuerReceiptV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 8).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("issuer receipt version");
            long action = AssetCbor.uintLong(items.get(3));
            byte[] reasonHash = AssetCbor.bytes(items.get(4), 0, 32);
            long outcome = AssetCbor.uintLong(items.get(5));
            if (action > 6 || outcome > 1 || (reasonHash.length != 0 && reasonHash.length != 32)) {
                throw AssetCbor.malformed("issuer receipt action, reason hash or outcome");
            }
            try {
                return new IssuerReceiptV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                        Hash32.of(AssetCbor.bytes(items.get(2), 32, 32)), (int) action,
                        reasonHash.length == 0 ? Optional.empty() : Optional.of(Hash32.of(reasonHash)),
                        PaymentsRecords.Outcome.values()[(int) outcome], AssetCbor.text(items.get(6), 64),
                        AssetCbor.uintLong(items.get(7)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }
    }

    /**
     * D4, D5a: {@code ap/frozen/<VaultId>/<AccountId>} and {@code ap/issuer-pause/<VaultId>}, {@code [1, reason_hash,
     * command_id, height]}: the issuer command that set the flag and its reason. Present while the flag is set; a
     * flag is effective only while its power bit is set (D2).
     */
    public record IssuerFlagV1(Hash32 reasonHash, Hash32 commandId, long height) {
        public IssuerFlagV1 {
            Objects.requireNonNull(reasonHash, "reason hash");
            Objects.requireNonNull(commandId, "command id");
            if (height < 0) throw new IllegalArgumentException("height");
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(reasonHash.bytes()));
            array.add(AssetCbor.bstr(commandId.bytes()));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static IssuerFlagV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 4).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("issuer flag version");
            return new IssuerFlagV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                    Hash32.of(AssetCbor.bytes(items.get(2), 32, 32)), AssetCbor.uintLong(items.get(3)));
        }
    }

    /**
     * D6: {@code ap/account-hold/<AccountId>}, {@code [1, reason_hash, decision_sequence, height]}: the governance
     * decision that put the account on hold ({@code ap/gov-history/<decision_sequence>}). Present while held.
     */
    public record AccountHoldV1(Hash32 reasonHash, long decisionSequence, long height) {
        public AccountHoldV1 {
            Objects.requireNonNull(reasonHash, "reason hash");
            if (decisionSequence < 0 || height < 0) throw new IllegalArgumentException("account hold");
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(reasonHash.bytes()));
            array.add(AssetCbor.uint(decisionSequence));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static AccountHoldV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 4).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("account hold version");
            return new AccountHoldV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                    AssetCbor.uintLong(items.get(2)), AssetCbor.uintLong(items.get(3)));
        }
    }

    /**
     * D5: {@code ap/forced-transfer/<u64 sequence>}, {@code [1, vault_id, command_id, from(28), to(28), amount,
     * reason_hash, height]}: one applied forced transfer, in a dense sequence from 0 ({@code ap/forced-transfer-seq}),
     * so the account views and the explorer can page them. Write-once and kept.
     */
    public record ForcedTransferRecordV1(Hash32 vaultId, Hash32 commandId, byte[] from, byte[] to, BigInteger amount,
                                         Hash32 reasonHash, long height) {
        public ForcedTransferRecordV1 {
            Objects.requireNonNull(vaultId, "vault id");
            Objects.requireNonNull(commandId, "command id");
            Objects.requireNonNull(reasonHash, "reason hash");
            from = AssetPaymentsContract.requireAccount(from).clone();
            to = AssetPaymentsContract.requireAccount(to).clone();
            Quantities.requireU64(amount, "amount");
            if (amount.signum() <= 0 || height < 0) throw new IllegalArgumentException("forced transfer record");
        }

        @Override public byte[] from() { return from.clone(); }
        @Override public byte[] to() { return to.clone(); }

        /** Whether {@code account} is the source or the destination. */
        public boolean involves(byte[] account) {
            return Arrays.equals(from, account) || Arrays.equals(to, account);
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(AssetCbor.bstr(commandId.bytes()));
            array.add(AssetCbor.bstr(from));
            array.add(AssetCbor.bstr(to));
            array.add(AssetCbor.uint(amount));
            array.add(AssetCbor.bstr(reasonHash.bytes()));
            array.add(AssetCbor.uint(height));
            return AssetCbor.encode(array);
        }

        public static ForcedTransferRecordV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 8).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("forced transfer version");
            try {
                return new ForcedTransferRecordV1(Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                        Hash32.of(AssetCbor.bytes(items.get(2), 32, 32)), AssetCbor.bytes(items.get(3), 28, 28),
                        AssetCbor.bytes(items.get(4), 28, 28), AssetCbor.uint(items.get(5), Quantities.MAX_U64),
                        Hash32.of(AssetCbor.bytes(items.get(6), 32, 32)), AssetCbor.uintLong(items.get(7)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ForcedTransferRecordV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }
    }

    /** A pruning-queue entry of an issuer command's single-use marker: {@code [vault_id, command_id, not_after_ms]}. */
    public record QueuedCommand(Hash32 vaultId, Hash32 commandId, long notAfterMs) {
        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(AssetCbor.bstr(commandId.bytes()));
            array.add(AssetCbor.uint(notAfterMs));
            return AssetCbor.encode(array);
        }

        public static QueuedCommand decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 3).getDataItems();
            return new QueuedCommand(Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                    Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)), AssetCbor.uintLong(items.get(2)));
        }
    }
}
