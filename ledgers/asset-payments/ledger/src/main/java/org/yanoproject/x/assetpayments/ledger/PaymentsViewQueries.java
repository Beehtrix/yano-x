package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AccountRecordV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.walletauth.SessionGrantV1;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Read-only committed views behind the payments domain API (#109 §7, ADR-059 D9/D14). Every path reads one
 * root-fixed committed snapshot and writes nothing, so it cannot affect consensus; the domain API renders the
 * result as JSON together with the exact state keys a client fetches proofs for.
 *
 * <pre>
 * asset-payments/info       h''                       -> [domain_record, max_intent_ttl_ms, deposit_observer_id,
 *                                                           payout_observer_id / "", min_ada_payout,
 *                                                           payout_lovelace_cap, [* registry_entry],
 *                                                           domain_status / h'', datum_max_bytes,
 *                                                           datum_max_depth, min_queued_vault_lovelace,
 *                                                           ? open_vault]
 * open_vault = [open_vault_id, script_hash, address, max_lanes, continuation_floor, [* genesis_lane_id], backend]
 *              (ADR-065 D13; present only with an open vault, so a dedicated-only INFO payload is unchanged)
 * asset-payments/account    account_id(28)            -> [account_record / h'', [* [vault_id, exit_leaf / h'']],
 *                                                           [* [grant, [* [vault_id, used_u64]]]]]
 * asset-payments/intent-used intent_id(32)            -> [window_marker / h'']   (ADR-071 D6: the replay window's
 *                                                           marker, [not_after_ms], until the sweep removes it)
 * asset-payments/data-availability h''               -> [mode, label, checkpoint_interval_blocks]
 *                                                           (ADR-059 D8g §9: genesis-derived only, so every member
 *                                                           answers alike; node-local notices are the domain API's)
 * asset-payments/intent-claim intent_id(32)           -> [claim_id / h'']   (accepted withdrawals only)
 * asset-payments/claim      claim_id(32)              -> [claim_leaf / h'', claim_status / h'', in_open_batch]
 * asset-payments/claims-of  [account_id, before, limit] -> [[* [sequence, claim_leaf, claim_status, in_open_batch]],
 *                                                           next_before, scanned]
 * </pre>
 *
 * <p>ADR-065 D6: {@code info} and {@code account} list the dedicated vaults and then the listed lanes of the open
 * vault ({@code ap/lanes}), so a view holds at most {@link #MAX_VIEW_VAULTS} entries.
 *
 * <p>{@code claims-of} finds an account's withdrawal claims by recomputing each claim's {@code ClaimId} from its
 * leaf, the account and its dense sequence (the leaf names no account). It scans newest first from {@code before}
 * (exclusive; 0 means from the newest claim), at most {@link #MAX_CLAIM_SCAN} claims per call; {@code next_before}
 * is 0 when the scan reached the first claim. {@code in_open_batch} is 1 while the claim is part of a settlement
 * batch effect whose result has not been recorded yet (operational telemetry, not a consensus status), judged from
 * the last {@link #MAX_BATCH_SCAN} batch sequences.
 */
final class PaymentsViewQueries {
    static final String INFO = "asset-payments/info";
    static final String ACCOUNT = "asset-payments/account";
    /**
     * ADR-071 D6: the intent's replay-window marker ({@code rw/intents/m/<IntentId>}), present while the window
     * refuses the intent as a replay; once the sweep removes it, the intent's own expiry refuses it. Receipts are
     * outcome records, which the domain API reads through the node's outcome index, never from state.
     */
    static final String INTENT_USED = "asset-payments/intent-used";
    /** ADR-059 D8g §9, D18 (r28): the trust label's data-availability field and the genesis settings behind it. */
    static final String DATA_AVAILABILITY = "asset-payments/data-availability";
    static final String CLAIM = "asset-payments/claim";
    static final String CLAIMS_OF = "asset-payments/claims-of";
    static final String INTENT_CLAIM = "asset-payments/intent-claim";
    /** ADR-059 D8g R3: the {@code forced/<requestId>} record of a forced-withdrawal request, or empty. */
    static final String FORCED = "asset-payments/forced";
    /**
     * ADR-072 D6: each dedicated vault's unmet readiness gates ({@code NOT_BOOTSTRAPPED}, {@code NOT_ANCHORED},
     * {@code THREAD_NOT_PLACED}), from the facts the ledger committed; an empty list is a ready vault.
     */
    static final String READINESS = "asset-payments/readiness";
    static final int MAX_CLAIM_SCAN = 2_048;
    static final int MAX_CLAIMS_PER_PAGE = 64;
    static final int MAX_BATCH_SCAN = 64;
    /** ADR-065 D13: the dedicated vaults' bound plus the lanes' cap. */
    static final int MAX_VIEW_VAULTS = AssetPaymentsContract.MAX_VAULTS + AssetPaymentsContract.MAX_LANES;

    private final AssetPaymentsSettings settings;

    private final OpenVaultViews openVault;
    /** ADR-066 D9: the asset-control views. */
    private final ControlViews controls;

    PaymentsViewQueries(AssetPaymentsSettings settings) {
        this.settings = settings;
        this.openVault = new OpenVaultViews(settings);
        this.controls = new ControlViews(settings);
    }

    /** The view for {@code path}, or empty when the path is not one of these views. */
    Optional<byte[]> query(String path, byte[] request, AssetAccounts.Store state) {
        return switch (path) {
            case INFO -> Optional.of(info(state));
            case ACCOUNT -> Optional.of(account(state, account(request)));
            case INTENT_USED -> Optional.of(single(state.get(AssetPaymentsContract.intentMarkerKey(
                    Hash32.of(request)))));
            case DATA_AVAILABILITY -> Optional.of(dataAvailability());
            case CLAIM -> Optional.of(claim(state, Hash32.of(request)));
            case CLAIMS_OF -> Optional.of(claimsOf(state, request));
            case INTENT_CLAIM ->
                    Optional.of(single(state.get(AssetPaymentsContract.intentClaimKey(Hash32.of(request)))));
            case FORCED -> Optional.of(single(state.get(AssetPaymentsContract.forcedKey(Hash32.of(request)))));
            case READINESS -> Optional.of(readiness(state));
            // ADR-065 D13 and ADR-066 D9: the open-vault and asset-control views, each from this one snapshot.
            default -> controls.query(path, request, state).or(() -> openVault.query(path, request, state));
        };
    }

    // ------------------------------------------------------------------ views

    private byte[] info(AssetAccounts.Store state) {
        // The genesis record is written by the first block; before it, the settings are what genesis will write.
        byte[] domain = state.get(AssetPaymentsContract.domainKey()).orElseGet(() -> settings.domainRecord().encode());
        List<RegistryEntryV1> vaults = new ArrayList<>();
        for (RegistryEntryV1 vault : settings.vaults()) {
            vaults.add(state.get(AssetPaymentsContract.registryKey(vault.vaultId())).map(RegistryEntryV1::decode)
                    .orElse(vault));
        }
        for (Hash32 laneId : lanes(state)) {
            state.get(AssetPaymentsContract.registryKey(laneId)).map(RegistryEntryV1::decode).ifPresent(vaults::add);
        }
        return new Info(domain, settings.maxIntentTtlMs(), settings.depositObserverId(),
                settings.payoutObserverId().orElse(""), BigInteger.valueOf(settings.minAdaPayout()),
                BigInteger.valueOf(settings.payoutLovelaceCap()), vaults,
                state.get(AssetPaymentsContract.domainStatusKey()), settings.depositDatumBounds(),
                BigInteger.valueOf(settings.settlement().minQueuedVaultLovelace()),
                settings.openVault().map(OpenVaultView::of)).encode();
    }

    private byte[] dataAvailability() {
        DataAvailability da = settings.dataAvailability();
        return new DataAvailabilityView(da.mode().wire(), da.mode().label(), da.checkpointIntervalBlocks()).encode();
    }

    private byte[] account(AssetAccounts.Store state, byte[] accountId) {
        Optional<byte[]> record = state.get(AssetPaymentsContract.accountKey(accountId));
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        List<Hash32> vaultIds = new ArrayList<>();
        settings.vaults().forEach(vault -> vaultIds.add(vault.vaultId()));
        vaultIds.addAll(lanes(state));
        List<Leaf> leaves = new ArrayList<>();
        for (Hash32 vaultId : vaultIds) {
            leaves.add(new Leaf(vaultId, state.get(accounts.exitLeafKey(vaultId, accountId))));
        }
        List<Grant> grants = new ArrayList<>();
        if (record.isPresent()) {
            for (Hash32 grantId : AccountRecordV1.decode(record.get()).grants()) {
                Optional<byte[]> grant = state.get(AssetPaymentsContract.grantKey(grantId));
                if (grant.isEmpty()) continue;
                SessionGrantV1 decoded = SessionGrantV1.decode(grant.get());
                List<Usage> usage = new ArrayList<>();
                for (SessionGrantV1.Limit limit : decoded.limits()) {
                    usage.add(new Usage(limit.vaultId(), state.get(AssetPaymentsContract.usageKey(grantId,
                            limit.vaultId())).map(PaymentsRecords::decodeAmount).orElse(BigInteger.ZERO)));
                }
                grants.add(new Grant(decoded, grant.get(), usage));
            }
        }
        return new Account(record, leaves, grants).encode();
    }

    private byte[] claim(AssetAccounts.Store state, Hash32 claimId) {
        PayoutConfirmation layout = layout();
        Array out = new Array();
        out.add(AssetCbor.bstr(state.get(layout.claimLeafKey(claimId)).orElse(new byte[0])));
        out.add(AssetCbor.bstr(state.get(layout.claimStatusKey(claimId)).orElse(new byte[0])));
        out.add(AssetCbor.uint(openBatchClaims(state).contains(claimId) ? 1 : 0));
        return AssetCbor.encode(out);
    }

    private byte[] claimsOf(AssetAccounts.Store state, byte[] request) {
        List<DataItem> items = AssetCbor.decodeArray(request, 3).getDataItems();
        byte[] accountId = account(AssetCbor.bytes(items.get(0), 28, 28));
        long before = AssetCbor.uintLong(items.get(1));
        long limit = AssetCbor.uintLong(items.get(2));
        if (limit < 1 || limit > MAX_CLAIMS_PER_PAGE) throw new IllegalArgumentException("limit is 1..64");
        long count = state.get(AssetPaymentsContract.claimSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long start = before == 0 ? count : Math.min(before, count);
        PayoutConfirmation layout = layout();
        Set<Hash32> open = openBatchClaims(state);
        Array matches = new Array();
        long sequence = start;
        int scanned = 0;
        while (sequence > 0 && scanned < MAX_CLAIM_SCAN && matches.getDataItems().size() < limit) {
            sequence--;
            scanned++;
            Optional<byte[]> id = state.get(AssetPaymentsContract.claimIndexKey(sequence));
            if (id.isEmpty()) continue;
            Hash32 claimId = Hash32.of(id.get());
            Optional<byte[]> leafBytes = state.get(layout.claimLeafKey(claimId));
            Optional<byte[]> status = state.get(layout.claimStatusKey(claimId));
            if (leafBytes.isEmpty() || status.isEmpty()) continue;
            ClaimLeafV1 leaf = ClaimLeafV1.decode(leafBytes.get());
            if (leaf.kind() != ClaimKind.USER_WITHDRAWAL || !claimedBy(leaf, accountId, sequence)) continue;
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(leafBytes.get()));
            entry.add(AssetCbor.bstr(status.get()));
            entry.add(AssetCbor.uint(open.contains(claimId) ? 1 : 0));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        out.add(AssetCbor.uint(scanned));
        return AssetCbor.encode(out);
    }

    // ------------------------------------------------------------------ helpers

    /** ADR-065: the listed lanes, in listing order; none without an open vault. */
    private List<Hash32> lanes(AssetAccounts.Store state) {
        if (settings.openVault().isEmpty()) return List.of();
        return state.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes).orElse(List.of());
    }

    /** Whether {@code accountId} reserved this claim: its id binds the withdrawal key and the sequence (D7). */
    private boolean claimedBy(ClaimLeafV1 leaf, byte[] accountId, long sequence) {
        try {
            return GatewayIds.claimId(settings.domainId(), leaf.vaultId(), leaf.kind(), accountId, leaf.recipient(),
                    leaf.value(), leaf.vaultLovelace(), sequence).equals(leaf.claimId());
        } catch (IllegalArgumentException mismatch) {
            return false;
        }
    }

    /** The claims of the settlement batches whose result is still open, from the newest batch sequences. */
    private static Set<Hash32> openBatchClaims(AssetAccounts.Store state) {
        long next = state.get(AssetPaymentsContract.settleBatchSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        Set<Hash32> claims = new HashSet<>();
        for (long sequence = next - 1; sequence >= 0 && sequence >= next - MAX_BATCH_SCAN; sequence--) {
            state.get(AssetPaymentsContract.settleBatchKey(sequence))
                    .map(SettlementBatchV1::decode)
                    .ifPresent(batch -> claims.addAll(batch.claimIds()));
        }
        return claims;
    }

    /** The claim records' key layout, exactly as the ledger writes them. */
    private PayoutConfirmation layout() {
        return new PayoutConfirmation(AssetPaymentsContract.PREFIX, settings.payoutObserverId().orElse("payouts"),
                settings.domainId(), settings.exitDelayMs(), vaultId -> Optional.empty());
    }

    /** ADR-072 D6: [[[vaultId, [unmet gate, ...]], ...]] for every dedicated vault, in the settings' order. */
    private byte[] readiness(AssetAccounts.Store state) {
        PaymentsRecords.OpenVaultGateV1 gate = state.get(AssetPaymentsContract.openVaultGateKey())
                .map(PaymentsRecords.OpenVaultGateV1::decode).orElse(PaymentsRecords.OpenVaultGateV1.NONE);
        boolean threadPlaced = state.get(AssetPaymentsContract.readyThreadKey()).isPresent();
        Array entries = new Array();
        for (RegistryEntryV1 vault : settings.vaults()) {
            Array unmet = new Array();
            if (state.get(AssetPaymentsContract.readyShardsKey(vault.vaultId())).isEmpty()) {
                unmet.add(new UnicodeString("NOT_BOOTSTRAPPED"));
            }
            if (!gate.anchored()) unmet.add(new UnicodeString("NOT_ANCHORED"));
            if (!threadPlaced) unmet.add(new UnicodeString("THREAD_NOT_PLACED"));
            Array entry = new Array();
            entry.add(AssetCbor.bstr(vault.vaultId().bytes()));
            entry.add(unmet);
            entries.add(entry);
        }
        Array out = new Array();
        out.add(entries);
        return AssetCbor.encode(out);
    }

    /** The {@link #READINESS} view: each dedicated vault's unmet gates, empty when it is ready. */
    static java.util.Map<Hash32, List<String>> decodeReadiness(byte[] payload) {
        java.util.Map<Hash32, List<String>> out = new java.util.LinkedHashMap<>();
        DataItem entries = AssetCbor.decodeArray(payload, 1).getDataItems().getFirst();
        for (DataItem item : AssetCbor.array(entries, 0, AssetPaymentsContract.MAX_VAULTS).getDataItems()) {
            List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
            List<String> unmet = new ArrayList<>();
            for (DataItem code : AssetCbor.array(entry.get(1), 0, 3).getDataItems()) {
                unmet.add(AssetCbor.text(code, 32));
            }
            out.put(Hash32.of(AssetCbor.bytes(entry.get(0), 32, 32)), List.copyOf(unmet));
        }
        return out;
    }

    private static byte[] single(Optional<byte[]> value) {
        Array out = new Array();
        out.add(AssetCbor.bstr(value.orElse(new byte[0])));
        return AssetCbor.encode(out);
    }

    private static byte[] account(byte[] request) {
        if (request == null || request.length != 28) throw new IllegalArgumentException("account id is 28 bytes");
        return request.clone();
    }

    // ------------------------------------------------------------------ request and response codecs

    static byte[] claimsOfRequest(byte[] accountId, long before, int limit) {
        Array array = new Array();
        array.add(AssetCbor.bstr(accountId));
        array.add(AssetCbor.uint(before));
        array.add(AssetCbor.uint(limit));
        return AssetCbor.encode(array);
    }

    /**
     * ADR-065 D13: the genesis open-vault settings the domain API shows next to the committed lanes: its id, script
     * hash and address, {@code max-lanes}, {@code continuation-floor} (the D6 funded gate), the genesis lanes' ids (any
     * other lane was listed by {@code ASSET_REGISTER}) and the backend. Read-only display data; the ledger reads the
     * same settings itself.
     */
    record OpenVaultView(Hash32 openVaultId, byte[] scriptHash, String address, int maxLanes,
                         BigInteger continuationFloor, List<Hash32> genesisLanes, String backend) {
        OpenVaultView {
            scriptHash = scriptHash.clone();
            genesisLanes = List.copyOf(genesisLanes);
        }

        @Override
        public byte[] scriptHash() {
            return scriptHash.clone();
        }

        static OpenVaultView of(AssetPaymentsSettings.OpenVault open) {
            return new OpenVaultView(open.openVaultId(), open.scriptHash(), open.address(), open.maxLanes(),
                    BigInteger.valueOf(open.continuationFloor()),
                    open.lanes().stream().map(RegistryEntryV1::vaultId).toList(), open.backend());
        }

        Array encode() {
            Array out = new Array();
            out.add(AssetCbor.bstr(openVaultId.bytes()));
            out.add(AssetCbor.bstr(scriptHash));
            out.add(new UnicodeString(address));
            out.add(AssetCbor.uint(maxLanes));
            out.add(AssetCbor.uint(continuationFloor));
            Array lanes = new Array();
            genesisLanes.forEach(lane -> lanes.add(AssetCbor.bstr(lane.bytes())));
            out.add(lanes);
            out.add(new UnicodeString(backend));
            return out;
        }

        static OpenVaultView decode(DataItem item) {
            List<DataItem> items = AssetCbor.array(item, 7, 7).getDataItems();
            List<Hash32> lanes = new ArrayList<>();
            for (DataItem lane : AssetCbor.array(items.get(5), 0, AssetPaymentsContract.MAX_LANES).getDataItems()) {
                lanes.add(Hash32.of(AssetCbor.bytes(lane, 32, 32)));
            }
            long maxLanes = AssetCbor.uintLong(items.get(3));
            if (maxLanes < 1 || maxLanes > AssetPaymentsContract.MAX_LANES) throw AssetCbor.malformed("max lanes");
            return new OpenVaultView(Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                    AssetCbor.bytes(items.get(1), 28, 28), AssetCbor.text(items.get(2), 128), (int) maxLanes,
                    AssetCbor.uint(items.get(4), Quantities.MAX_U64), lanes, AssetCbor.text(items.get(6), 16));
        }
    }

    record Info(byte[] domainRecord, long maxIntentTtlMs, String depositObserverId, String payoutObserverId,
                BigInteger minAdaPayout, BigInteger payoutLovelaceCap, List<RegistryEntryV1> vaults,
                Optional<byte[]> domainStatus, AssetPaymentsSettings.DatumBounds depositDatumBounds,
                BigInteger minQueuedVaultLovelace, Optional<OpenVaultView> openVault) {
        /**
         * ADR-065: the INFO payload is a read-only aggregate, not a consensus record, so it has its own bound: 16
         * dedicated vaults with CIP-113 pins and 256 lanes with 32-byte names and 16-character tickers fit with room,
         * and so does the open-vault element with 256 genesis lane ids.
         * Every registry entry inside it is still a consensus record of at most 65,536 bytes.
         */
        static final int MAX_INFO_BYTES = 262_144;

        /** A chain without an open vault: exactly the 11-element payload it always was. */
        Info(byte[] domainRecord, long maxIntentTtlMs, String depositObserverId, String payoutObserverId,
             BigInteger minAdaPayout, BigInteger payoutLovelaceCap, List<RegistryEntryV1> vaults,
             Optional<byte[]> domainStatus, AssetPaymentsSettings.DatumBounds depositDatumBounds,
             BigInteger minQueuedVaultLovelace) {
            this(domainRecord, maxIntentTtlMs, depositObserverId, payoutObserverId, minAdaPayout, payoutLovelaceCap,
                    vaults, domainStatus, depositDatumBounds, minQueuedVaultLovelace, Optional.empty());
        }

        byte[] encode() {
            Array out = new Array();
            out.add(AssetCbor.bstr(domainRecord));
            out.add(AssetCbor.uint(maxIntentTtlMs));
            out.add(new UnicodeString(depositObserverId));
            out.add(new UnicodeString(payoutObserverId));
            out.add(AssetCbor.uint(minAdaPayout));
            out.add(AssetCbor.uint(payoutLovelaceCap));
            Array entries = new Array();
            vaults.forEach(vault -> entries.add(AssetCbor.bstr(vault.encode())));
            out.add(entries);
            out.add(AssetCbor.bstr(domainStatus.orElse(new byte[0])));
            out.add(AssetCbor.uint(depositDatumBounds.maxBytes()));
            out.add(AssetCbor.uint(depositDatumBounds.maxDepth()));
            out.add(AssetCbor.uint(minQueuedVaultLovelace));
            openVault.ifPresent(open -> out.add(open.encode()));
            return AssetCbor.encodeBounded(out, MAX_INFO_BYTES);
        }

        static Info decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArrayBounded(payload, MAX_INFO_BYTES, 11, 12).getDataItems();
            List<RegistryEntryV1> vaults = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(6), 0, MAX_VIEW_VAULTS).getDataItems()) {
                vaults.add(RegistryEntryV1.decode(AssetCbor.bytes(item, 1, AssetCbor.MAX_WIRE_BYTES)));
            }
            byte[] status = AssetCbor.bytes(items.get(7), 0, AssetCbor.MAX_WIRE_BYTES);
            return new Info(AssetCbor.bytes(items.get(0), 1, AssetCbor.MAX_WIRE_BYTES),
                    AssetCbor.uintLong(items.get(1)), AssetCbor.text(items.get(2), 160),
                    AssetCbor.text(items.get(3), 160), AssetCbor.uint(items.get(4), Quantities.MAX_U64),
                    AssetCbor.uint(items.get(5), Quantities.MAX_U64), vaults,
                    status.length == 0 ? Optional.empty() : Optional.of(status),
                    new AssetPaymentsSettings.DatumBounds((int) AssetCbor.uintLong(items.get(8)),
                            (int) AssetCbor.uintLong(items.get(9))),
                    AssetCbor.uint(items.get(10), Quantities.MAX_U64),
                    items.size() == 12 ? Optional.of(OpenVaultView.decode(items.get(11))) : Optional.empty());
        }
    }

    /**
     * ADR-059 D8g §9, D18 (r28): the data-availability field of the trust label, from genesis settings only, so the
     * committed query is deterministic. The notices about this node's own stores are added by the domain API.
     */
    record DataAvailabilityView(String mode, String label, long checkpointIntervalBlocks) {
        byte[] encode() {
            Array out = new Array();
            out.add(new UnicodeString(mode));
            out.add(new UnicodeString(label));
            out.add(AssetCbor.uint(checkpointIntervalBlocks));
            return AssetCbor.encode(out);
        }

        static DataAvailabilityView decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            return new DataAvailabilityView(AssetCbor.text(items.get(0), 32), AssetCbor.text(items.get(1), 32),
                    AssetCbor.uintLong(items.get(2)));
        }
    }

    record Leaf(Hash32 vaultId, Optional<byte[]> exitLeaf) { }

    record Grant(SessionGrantV1 grant, byte[] encoded, List<Usage> usage) { }

    record Usage(Hash32 vaultId, BigInteger used) { }

    record Account(Optional<byte[]> record, List<Leaf> leaves, List<Grant> grants) {
        /**
         * ADR-065: like INFO, the account view is a read-only aggregate with its own bound: 16 dedicated vaults and 256
         * lanes of balances and 16 grants of 16 vault limits and 16 permitted accounts fit with room.
         */
        static final int MAX_ACCOUNT_BYTES = Info.MAX_INFO_BYTES;

        byte[] encode() {
            Array out = new Array();
            out.add(AssetCbor.bstr(record.orElse(new byte[0])));
            Array leafList = new Array();
            for (Leaf leaf : leaves) {
                Array entry = new Array();
                entry.add(AssetCbor.bstr(leaf.vaultId().bytes()));
                entry.add(AssetCbor.bstr(leaf.exitLeaf().orElse(new byte[0])));
                leafList.add(entry);
            }
            out.add(leafList);
            Array grantList = new Array();
            for (Grant grant : grants) {
                Array entry = new Array();
                entry.add(AssetCbor.bstr(grant.encoded()));
                Array usage = new Array();
                for (Usage used : grant.usage()) {
                    Array item = new Array();
                    item.add(AssetCbor.bstr(used.vaultId().bytes()));
                    item.add(AssetCbor.uint(used.used()));
                    usage.add(item);
                }
                entry.add(usage);
                grantList.add(entry);
            }
            out.add(grantList);
            return AssetCbor.encodeBounded(out, MAX_ACCOUNT_BYTES);
        }

        static Account decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArrayBounded(payload, MAX_ACCOUNT_BYTES, 3).getDataItems();
            byte[] record = AssetCbor.bytes(items.get(0), 0, AssetCbor.MAX_WIRE_BYTES);
            List<Leaf> leaves = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, MAX_VIEW_VAULTS).getDataItems()) {
                List<DataItem> pair = AssetCbor.array(item, 2, 2).getDataItems();
                byte[] leaf = AssetCbor.bytes(pair.get(1), 0, AssetCbor.MAX_WIRE_BYTES);
                leaves.add(new Leaf(Hash32.of(AssetCbor.bytes(pair.get(0), 32, 32)),
                        leaf.length == 0 ? Optional.empty() : Optional.of(leaf)));
            }
            List<Grant> grants = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(2), 0, AssetPaymentsContract.MAX_GRANTS_PER_ACCOUNT)
                    .getDataItems()) {
                List<DataItem> pair = AssetCbor.array(item, 2, 2).getDataItems();
                byte[] encoded = AssetCbor.bytes(pair.get(0), 1, AssetCbor.MAX_WIRE_BYTES);
                List<Usage> usage = new ArrayList<>();
                for (DataItem used : AssetCbor.array(pair.get(1), 0, 16).getDataItems()) {
                    List<DataItem> entry = AssetCbor.array(used, 2, 2).getDataItems();
                    usage.add(new Usage(Hash32.of(AssetCbor.bytes(entry.get(0), 32, 32)),
                            AssetCbor.uint(entry.get(1), Quantities.MAX_U64)));
                }
                grants.add(new Grant(SessionGrantV1.decode(encoded), encoded, usage));
            }
            return new Account(record.length == 0 ? Optional.empty() : Optional.of(record), leaves, grants);
        }
    }

    /** One claim: its immutable leaf and status records, exactly as stored, and the open-batch flag. */
    record Claim(long sequence, byte[] leaf, byte[] status, boolean inOpenBatch) {
        static Optional<Claim> decodeSingle(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            byte[] leaf = AssetCbor.bytes(items.get(0), 0, AssetCbor.MAX_WIRE_BYTES);
            byte[] status = AssetCbor.bytes(items.get(1), 0, AssetCbor.MAX_WIRE_BYTES);
            if (leaf.length == 0 || status.length == 0) return Optional.empty();
            return Optional.of(new Claim(-1, leaf, status, AssetCbor.uintLong(items.get(2)) == 1));
        }
    }

    record ClaimsPage(List<Claim> claims, long nextBefore, long scanned) {
        static ClaimsPage decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            List<Claim> claims = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_CLAIMS_PER_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 4, 4).getDataItems();
                claims.add(new Claim(AssetCbor.uintLong(entry.get(0)),
                        AssetCbor.bytes(entry.get(1), 1, AssetCbor.MAX_WIRE_BYTES),
                        AssetCbor.bytes(entry.get(2), 1, AssetCbor.MAX_WIRE_BYTES),
                        AssetCbor.uintLong(entry.get(3)) == 1));
            }
            return new ClaimsPage(claims, AssetCbor.uintLong(items.get(1)), AssetCbor.uintLong(items.get(2)));
        }
    }

    static Optional<byte[]> decodeSingle(byte[] payload) {
        byte[] value = AssetCbor.bytes(AssetCbor.decodeArray(payload, 1).getDataItems().getFirst(), 0,
                AssetCbor.MAX_WIRE_BYTES);
        return value.length == 0 ? Optional.empty() : Optional.of(value);
    }
}
