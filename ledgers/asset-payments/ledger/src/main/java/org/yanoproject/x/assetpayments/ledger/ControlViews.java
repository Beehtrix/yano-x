package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ADR-066 D9: the read-only committed views of the asset controls behind the payments domain API. Each reads one
 * root-fixed snapshot and returns the stored records exactly, so a client can verify each against its state key.
 *
 * <pre>
 * asset-payments/controls          vault_id(32)              -> [controls / h'', issuer_pause / h'']
 * asset-payments/account-controls  account_id(28)            -> [hold / h'', [* [vault_id, frozen / h'']]]
 *                                                                (one entry per genesis vault that declares controls)
 * asset-payments/issuer-receipt    [vault_id, command_id]    -> [receipt / h'']
 * asset-payments/forced-transfers  [account_id / h'', vault_id / h'', before, limit]
 *                                                             -> [[* [sequence, record]], next_before, scanned]
 * asset-payments/frozen-of         [vault_id, before, limit] -> [[* [sequence, account, flag]], next_before, scanned]
 *                                                                (the accounts frozen now, by the vault's index)
 * asset-payments/issuer-receipts-of [vault_id, before, limit]
 *                                                             -> [[* [sequence, receipt]], next_before]
 * asset-payments/controls-settings h''                       -> [issuer_max_ttl_ms]
 * asset-payments/kyc-status        account_id(28)            -> [* [vault_id, controls / h'',
 *                                                                   [* [verifier, entry / h'']]]]
 *                                                                (each controlled genesis vault, its current policy's
 *                                                                verifiers; ADR-066 D6a)
 * asset-payments/kyc-entry         [account_id, verifier]    -> [entry / h'']
 * asset-payments/kyc-verifier      verifier(28)              -> [known / h'']
 * asset-payments/kyc-verifiers     [before, limit]           -> [[* [sequence, verifier, known]], next_before]
 * </pre>
 *
 * <p>{@code forced-transfers} scans the dense {@code ap/forced-transfer/} sequence newest first from {@code before}
 * (exclusive; 0 means from the newest), at most {@link #MAX_SCAN} records per call, keeping those that involve the
 * account (or all, for an empty account); {@code next_before} is 0 once the scan reached the first record.
 */
final class ControlViews {
    static final String CONTROLS = "asset-payments/controls";
    static final String ACCOUNT_CONTROLS = "asset-payments/account-controls";
    static final String ISSUER_RECEIPT = "asset-payments/issuer-receipt";
    static final String FORCED_TRANSFERS = "asset-payments/forced-transfers";
    static final String FROZEN_OF = "asset-payments/frozen-of";
    static final String ISSUER_RECEIPTS_OF = "asset-payments/issuer-receipts-of";
    static final String CONTROLS_SETTINGS = "asset-payments/controls-settings";
    static final String KYC_STATUS = "asset-payments/kyc-status";
    /** {@code h''} -> {@code [block_time_ms] / []}: the committed block's timestamp, when the host knows it. */
    static final String BLOCK_TIME = "asset-payments/block-time";
    static final String KYC_ENTRY = "asset-payments/kyc-entry";
    static final String KYC_VERIFIER = "asset-payments/kyc-verifier";
    static final String KYC_VERIFIERS = "asset-payments/kyc-verifiers";
    static final int MAX_SCAN = 2_048;
    static final int MAX_PAGE = 64;

    private final AssetPaymentsSettings settings;

    ControlViews(AssetPaymentsSettings settings) {
        this.settings = settings;
    }

    Optional<byte[]> query(String path, byte[] request, AssetAccounts.Store state) {
        return switch (path) {
            case CONTROLS -> {
                Hash32 vaultId = Hash32.of(request);
                yield Optional.of(pair(state.get(AssetPaymentsContract.controlsKey(vaultId)),
                        state.get(AssetPaymentsContract.issuerPauseKey(vaultId))));
            }
            case ACCOUNT_CONTROLS -> Optional.of(accountControls(state, account(request)));
            case ISSUER_RECEIPT -> {
                List<DataItem> items = AssetCbor.decodeArray(request, 2).getDataItems();
                Array out = new Array();
                out.add(AssetCbor.bstr(state.get(AssetPaymentsContract.issuerReceiptKey(
                        Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                        Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)))).orElse(new byte[0])));
                yield Optional.of(AssetCbor.encode(out));
            }
            case FORCED_TRANSFERS -> Optional.of(forcedTransfers(state, request));
            case FROZEN_OF -> Optional.of(frozenOf(state, request));
            case ISSUER_RECEIPTS_OF -> Optional.of(issuerReceiptsOf(state, request));
            case CONTROLS_SETTINGS -> {
                Array out = new Array();
                out.add(AssetCbor.uint(settings.issuerMaxTtlMs()));
                yield Optional.of(AssetCbor.encode(out));
            }
            case KYC_STATUS -> Optional.of(kycStatus(state, account(request)));
            case KYC_ENTRY -> {
                List<DataItem> items = AssetCbor.decodeArray(request, 2).getDataItems();
                yield Optional.of(single(state.get(AssetPaymentsContract.kycKey(AssetCbor.bytes(items.get(0), 28, 28),
                        AssetCbor.bytes(items.get(1), 28, 28)))));
            }
            case KYC_VERIFIER -> Optional.of(single(state.get(AssetPaymentsContract.kycVerifierKey(key(request)))));
            case KYC_VERIFIERS -> Optional.of(kycVerifiers(state, request));
            default -> Optional.empty();
        };
    }

    /** The genesis vaults that declare controls, in registry order. */
    List<Hash32> controlledVaults() {
        return settings.vaults().stream().filter(vault -> vault.controls().isPresent())
                .map(PaymentsRecords.RegistryEntryV1::vaultId).toList();
    }

    private byte[] accountControls(AssetAccounts.Store state, byte[] accountId) {
        Array out = new Array();
        out.add(AssetCbor.bstr(state.get(AssetPaymentsContract.accountHoldKey(accountId)).orElse(new byte[0])));
        Array vaults = new Array();
        for (Hash32 vaultId : controlledVaults()) {
            Array entry = new Array();
            entry.add(AssetCbor.bstr(vaultId.bytes()));
            entry.add(AssetCbor.bstr(state.get(AssetPaymentsContract.frozenKey(vaultId, accountId))
                    .orElse(new byte[0])));
            vaults.add(entry);
        }
        out.add(vaults);
        return AssetCbor.encode(out);
    }

    private byte[] forcedTransfers(AssetAccounts.Store state, byte[] request) {
        List<DataItem> items = AssetCbor.decodeArray(request, 4).getDataItems();
        byte[] accountId = AssetCbor.bytes(items.get(0), 0, 28);
        if (accountId.length != 0 && accountId.length != 28) throw new IllegalArgumentException("account id");
        byte[] vaultId = AssetCbor.bytes(items.get(1), 0, 32);
        if (vaultId.length != 0 && vaultId.length != 32) throw new IllegalArgumentException("vault id");
        long before = AssetCbor.uintLong(items.get(2));
        long limit = AssetCbor.uintLong(items.get(3));
        if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit is 1..64");
        long count = state.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long sequence = before == 0 ? count : Math.min(before, count);
        int scanned = 0;
        Array matches = new Array();
        while (sequence > 0 && scanned < MAX_SCAN && matches.getDataItems().size() < limit) {
            sequence--;
            scanned++;
            Optional<byte[]> bytes = state.get(AssetPaymentsContract.forcedTransferKey(sequence));
            if (bytes.isEmpty()) continue;
            ControlRecords.ForcedTransferRecordV1 record = ControlRecords.ForcedTransferRecordV1.decode(bytes.get());
            if (accountId.length != 0 && !record.involves(accountId)) continue;
            if (vaultId.length != 0 && !java.util.Arrays.equals(record.vaultId().bytes(), vaultId)) continue;
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(bytes.get()));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        out.add(AssetCbor.uint(scanned));
        return AssetCbor.encode(out);
    }

    private byte[] kycStatus(AssetAccounts.Store state, byte[] accountId) {
        Array out = new Array();
        for (Hash32 vaultId : controlledVaults()) {
            Optional<byte[]> stored = state.get(AssetPaymentsContract.controlsKey(vaultId));
            Array entry = new Array();
            entry.add(AssetCbor.bstr(vaultId.bytes()));
            entry.add(AssetCbor.bstr(stored.orElse(new byte[0])));
            Array entries = new Array();
            stored.map(org.yanoproject.x.assetpayments.contracts.AssetControlsV1::decode)
                    .flatMap(org.yanoproject.x.assetpayments.contracts.AssetControlsV1::kyc)
                    .ifPresent(policy -> policy.verifiers().forEach(verifier -> {
                        Array pair = new Array();
                        pair.add(AssetCbor.bstr(verifier));
                        pair.add(AssetCbor.bstr(state.get(AssetPaymentsContract.kycKey(accountId, verifier))
                                .orElse(new byte[0])));
                        entries.add(pair);
                    }));
            entry.add(entries);
            out.add(entry);
        }
        return AssetCbor.encode(out);
    }

    private static byte[] kycVerifiers(AssetAccounts.Store state, byte[] request) {
        List<DataItem> items = AssetCbor.decodeArray(request, 2).getDataItems();
        long before = AssetCbor.uintLong(items.get(0));
        long limit = AssetCbor.uintLong(items.get(1));
        if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit is 1..64");
        long count = state.get(AssetPaymentsContract.kycVerifierSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long sequence = before == 0 ? count : Math.min(before, count);
        Array matches = new Array();
        while (sequence > 0 && matches.getDataItems().size() < limit) {
            sequence--;
            Optional<byte[]> verifier = state.get(AssetPaymentsContract.kycVerifierIndexKey(sequence));
            if (verifier.isEmpty()) continue;
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(verifier.get()));
            entry.add(AssetCbor.bstr(state.get(AssetPaymentsContract.kycVerifierKey(verifier.get()))
                    .orElse(new byte[0])));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        return AssetCbor.encode(out);
    }

    static byte[] blockTime(java.util.OptionalLong time) {
        Array out = new Array();
        time.ifPresent(value -> out.add(AssetCbor.uint(value)));
        return AssetCbor.encode(out);
    }

    static java.util.OptionalLong decodeBlockTime(byte[] payload) {
        List<DataItem> items = AssetCbor.decodeArray(payload, 0, 1).getDataItems();
        return items.isEmpty() ? java.util.OptionalLong.empty()
                : java.util.OptionalLong.of(AssetCbor.uintLong(items.getFirst()));
    }

    static byte[] kycEntryRequest(byte[] accountId, byte[] verifier) {
        Array array = new Array();
        array.add(AssetCbor.bstr(accountId));
        array.add(AssetCbor.bstr(verifier));
        return AssetCbor.encode(array);
    }

    static byte[] kycVerifiersRequest(long before, int limit) {
        Array array = new Array();
        array.add(AssetCbor.uint(before));
        array.add(AssetCbor.uint(limit));
        return AssetCbor.encode(array);
    }

    record KycPair(byte[] verifier, Optional<byte[]> entry) { }

    record KycVault(Hash32 vaultId, Optional<byte[]> controls, List<KycPair> entries) { }

    static List<KycVault> decodeKycStatus(byte[] payload) {
        List<KycVault> out = new ArrayList<>();
        for (DataItem item : AssetCbor.decodeArray(payload).getDataItems()) {
            List<DataItem> fields = AssetCbor.array(item, 3, 3).getDataItems();
            List<KycPair> pairs = new ArrayList<>();
            for (DataItem pair : AssetCbor.array(fields.get(2), 0, 8).getDataItems()) {
                List<DataItem> two = AssetCbor.array(pair, 2, 2).getDataItems();
                pairs.add(new KycPair(AssetCbor.bytes(two.get(0), 28, 28), optional(two.get(1))));
            }
            out.add(new KycVault(Hash32.of(AssetCbor.bytes(fields.get(0), 32, 32)), optional(fields.get(1)), pairs));
        }
        return out;
    }

    record KnownVerifier(long sequence, byte[] verifier, Optional<byte[]> known) { }

    record KnownVerifiers(List<KnownVerifier> verifiers, long nextBefore) {
        static KnownVerifiers decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            List<KnownVerifier> verifiers = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 3, 3).getDataItems();
                verifiers.add(new KnownVerifier(AssetCbor.uintLong(entry.get(0)), AssetCbor.bytes(entry.get(1), 28, 28),
                        optional(entry.get(2))));
            }
            return new KnownVerifiers(verifiers, AssetCbor.uintLong(items.get(1)));
        }
    }

    private static byte[] single(Optional<byte[]> value) {
        Array out = new Array();
        out.add(AssetCbor.bstr(value.orElse(new byte[0])));
        return AssetCbor.encode(out);
    }

    private static byte[] key(byte[] request) {
        if (request == null || request.length != 28) throw new IllegalArgumentException("a key hash is 28 bytes");
        return request.clone();
    }

    /** The vault's frozen accounts now, newest index first; an unfrozen account's index entry is skipped. */
    private static byte[] frozenOf(AssetAccounts.Store state, byte[] request) {
        Page page = Page.of(request);
        long count = state.get(AssetPaymentsContract.frozenSequenceKey(page.vaultId()))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long sequence = page.before() == 0 ? count : Math.min(page.before(), count);
        int scanned = 0;
        Array matches = new Array();
        while (sequence > 0 && scanned < MAX_SCAN && matches.getDataItems().size() < page.limit()) {
            sequence--;
            scanned++;
            Optional<byte[]> account = state.get(AssetPaymentsContract.frozenIndexKey(page.vaultId(), sequence));
            if (account.isEmpty()) continue;
            Optional<byte[]> flag = state.get(AssetPaymentsContract.frozenKey(page.vaultId(), account.get()));
            if (flag.isEmpty()) continue;
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(account.get()));
            entry.add(AssetCbor.bstr(flag.get()));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        out.add(AssetCbor.uint(scanned));
        return AssetCbor.encode(out);
    }

    /** The vault's issuer receipts, newest first. */
    private static byte[] issuerReceiptsOf(AssetAccounts.Store state, byte[] request) {
        Page page = Page.of(request);
        long count = state.get(AssetPaymentsContract.issuerReceiptSequenceKey(page.vaultId()))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long sequence = page.before() == 0 ? count : Math.min(page.before(), count);
        Array matches = new Array();
        while (sequence > 0 && matches.getDataItems().size() < page.limit()) {
            sequence--;
            Optional<byte[]> commandId = state.get(AssetPaymentsContract.issuerReceiptIndexKey(page.vaultId(),
                    sequence));
            if (commandId.isEmpty()) continue;
            Optional<byte[]> receipt = state.get(AssetPaymentsContract.issuerReceiptKey(page.vaultId(),
                    Hash32.of(commandId.get())));
            if (receipt.isEmpty()) continue;
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(receipt.get()));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        return AssetCbor.encode(out);
    }

    /** A per-vault page request, {@code [vault_id, before, limit]}. */
    record Page(Hash32 vaultId, long before, long limit) {
        static Page of(byte[] request) {
            List<DataItem> items = AssetCbor.decodeArray(request, 3).getDataItems();
            long limit = AssetCbor.uintLong(items.get(2));
            if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit is 1..64");
            return new Page(Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)), AssetCbor.uintLong(items.get(1)),
                    limit);
        }

        byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.bstr(vaultId.bytes()));
            array.add(AssetCbor.uint(before));
            array.add(AssetCbor.uint(limit));
            return AssetCbor.encode(array);
        }
    }

    record FrozenAccount(long sequence, byte[] account, byte[] flag) { }

    record FrozenPage(List<FrozenAccount> accounts, long nextBefore, long scanned) {
        static FrozenPage decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            List<FrozenAccount> accounts = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 3, 3).getDataItems();
                accounts.add(new FrozenAccount(AssetCbor.uintLong(entry.get(0)), AssetCbor.bytes(entry.get(1), 28, 28),
                        AssetCbor.bytes(entry.get(2), 1, AssetCbor.MAX_WIRE_BYTES)));
            }
            return new FrozenPage(accounts, AssetCbor.uintLong(items.get(1)), AssetCbor.uintLong(items.get(2)));
        }
    }

    record ReceiptPage(List<ForcedTransfer> receipts, long nextBefore) {
        static ReceiptPage decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            List<ForcedTransfer> receipts = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
                receipts.add(new ForcedTransfer(AssetCbor.uintLong(entry.get(0)),
                        AssetCbor.bytes(entry.get(1), 1, AssetCbor.MAX_WIRE_BYTES)));
            }
            return new ReceiptPage(receipts, AssetCbor.uintLong(items.get(1)));
        }
    }

    static long decodeIssuerMaxTtl(byte[] payload) {
        return AssetCbor.uintLong(AssetCbor.decodeArray(payload, 1).getDataItems().getFirst());
    }

    // ------------------------------------------------------------------ request and response codecs

    static byte[] receiptRequest(Hash32 vaultId, Hash32 commandId) {
        Array array = new Array();
        array.add(AssetCbor.bstr(vaultId.bytes()));
        array.add(AssetCbor.bstr(commandId.bytes()));
        return AssetCbor.encode(array);
    }

    static byte[] forcedTransfersRequest(Optional<byte[]> accountId, Optional<Hash32> vaultId, long before,
                                         int limit) {
        Array array = new Array();
        array.add(AssetCbor.bstr(accountId.orElse(new byte[0])));
        array.add(AssetCbor.bstr(vaultId.map(Hash32::bytes).orElse(new byte[0])));
        array.add(AssetCbor.uint(before));
        array.add(AssetCbor.uint(limit));
        return AssetCbor.encode(array);
    }

    /** {@code [a / h'', b / h'']}. */
    record Pair(Optional<byte[]> first, Optional<byte[]> second) {
        static Pair decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            return new Pair(optional(items.get(0)), optional(items.get(1)));
        }
    }

    record VaultFlag(Hash32 vaultId, Optional<byte[]> frozen) { }

    record AccountControls(Optional<byte[]> hold, List<VaultFlag> vaults) {
        static AccountControls decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            List<VaultFlag> vaults = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, AssetPaymentsContract.MAX_VAULTS).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
                vaults.add(new VaultFlag(Hash32.of(AssetCbor.bytes(entry.get(0), 32, 32)), optional(entry.get(1))));
            }
            return new AccountControls(optional(items.get(0)), vaults);
        }
    }

    record ForcedTransfer(long sequence, byte[] record) { }

    record ForcedTransfers(List<ForcedTransfer> records, long nextBefore, long scanned) {
        static ForcedTransfers decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            List<ForcedTransfer> records = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
                records.add(new ForcedTransfer(AssetCbor.uintLong(entry.get(0)),
                        AssetCbor.bytes(entry.get(1), 1, AssetCbor.MAX_WIRE_BYTES)));
            }
            return new ForcedTransfers(records, AssetCbor.uintLong(items.get(1)), AssetCbor.uintLong(items.get(2)));
        }
    }

    private static byte[] pair(Optional<byte[]> first, Optional<byte[]> second) {
        Array out = new Array();
        out.add(AssetCbor.bstr(first.orElse(new byte[0])));
        out.add(AssetCbor.bstr(second.orElse(new byte[0])));
        return AssetCbor.encode(out);
    }

    private static Optional<byte[]> optional(DataItem item) {
        byte[] value = AssetCbor.bytes(item, 0, AssetCbor.MAX_WIRE_BYTES);
        return value.length == 0 ? Optional.empty() : Optional.of(value);
    }

    private static byte[] account(byte[] request) {
        if (request == null || request.length != 28) throw new IllegalArgumentException("account id is 28 bytes");
        return request.clone();
    }
}
