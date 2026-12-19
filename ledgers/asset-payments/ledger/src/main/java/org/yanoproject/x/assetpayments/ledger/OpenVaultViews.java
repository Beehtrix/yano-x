package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * ADR-065 D13: read-only open-vault views behind the payments domain API. Each answers from one root-fixed committed
 * snapshot, so a response never mixes heights, and reports the ledger's own codes for what would happen now:
 *
 * <pre>
 * asset-payments/open-vault-state  h''                       -> [gate / h'', exit_mode / h'',
 *                                                                [* [lane_id, floor / h'', [* gate_code]]],
 *                                                                lanes / h'']
 * asset-payments/deposit-actions   [deposit_id, signer / h''] -> [deposit_id, record / h'', claim_code / "",
 *                                                                release_code / ""]
 * asset-payments/held-actions      account_id(28)            -> [held / h'', [* deposit_actions]]
 * asset-payments/credit-probe      [vault_id, beneficiary, amount, lovelace] -> [* code]
 * </pre>
 *
 * <p>The codes mirror {@code AssetPaymentsStateMachine} exactly: {@code claimDeposit}'s order (NOT_HELD,
 * NOT_BENEFICIARY, LANE_NOT_LISTED, DEPOSITS_PAUSED, the D6 credit gate, the deposit credit checks), {@code
 * releaseDeposit}'s (NOT_RELEASABLE, NOT_OPEN_VAULT, NOT_BENEFICIARY), EXIT_MODE first once the freeze is recorded,
 * and {@code refuseCredit}'s UNKNOWN_BENEFICIARY and BALANCE_OVERFLOW. One code is not a receipt reason:
 * ACCOUNT_NOT_REGISTERED, when the signing account has no record, so the ledger's admission would not authorize the
 * owner's intent at all (an UNKNOWN_BENEFICIARY deposit is released after its owner registers).
 *
 * <p>The state machine is consensus code and is not changed here. {@code OpenVaultViewsAgreementTest} predicts every
 * claim and release receipt code with these views and checks the real ledger writes the same receipt, checks the
 * credit probe against admission, and guards that the codes the ledger's source can emit equal the codes these views
 * can emit, so the two cannot drift silently. Nothing here writes state or affects consensus.
 */
final class OpenVaultViews {
    /**
     * {@code h'' -> [gate / h'', exit_mode / h'', [* [lane_id, floor / h'', [* gate_code]]], lanes / h'']}: the stored
     * {@code ap/open-vault-gate}, {@code ap/exit-mode} and {@code ap/lanes} values (empty when absent) and, per listed
     * lane in listing order, its stored {@code ap/lane-floor/} value and its unmet D6 gates, all from one snapshot.
     * Four elements; read only by the payments domain API (introduced with it, ADR-065 OV4).
     */
    static final String OPEN_VAULT_STATE = "asset-payments/open-vault-state";
    static final String DEPOSIT_ACTIONS = "asset-payments/deposit-actions";
    static final String HELD_ACTIONS = "asset-payments/held-actions";
    static final String CREDIT_PROBE = "asset-payments/credit-probe";
    static final int MAX_BYTES = PaymentsViewQueries.Info.MAX_INFO_BYTES;
    /** The signing account has no record, so admission would refuse the owner's intent (not a receipt reason). */
    static final String ACCOUNT_NOT_REGISTERED = "ACCOUNT_NOT_REGISTERED";

    private final AssetPaymentsSettings settings;
    private final Set<Hash32> dedicated = new HashSet<>();
    private final DepositAdmission records;

    OpenVaultViews(AssetPaymentsSettings settings) {
        this.settings = settings;
        settings.vaults().forEach(vault -> dedicated.add(vault.vaultId()));
        this.records = new DepositAdmission(AssetPaymentsContract.PREFIX, settings.depositObserverId(),
                ignored -> Optional.empty());
    }

    Optional<byte[]> query(String path, byte[] request, AssetAccounts.Store state) {
        return switch (path) {
            case OPEN_VAULT_STATE -> Optional.of(openVaultState(state).encode());
            case DEPOSIT_ACTIONS -> {
                List<DataItem> items = AssetCbor.decodeArray(request, 2).getDataItems();
                byte[] signer = AssetCbor.bytes(items.get(1), 0, 28);
                if (signer.length != 0 && signer.length != 28) throw new IllegalArgumentException("signer");
                yield Optional.of(AssetCbor.encode(actions(state, Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                        signer.length == 0 ? Optional.empty() : Optional.of(signer)).item()));
            }
            case HELD_ACTIONS -> Optional.of(held(state, account(request)).encode());
            case CREDIT_PROBE -> {
                List<DataItem> items = AssetCbor.decodeArray(request, 4).getDataItems();
                yield Optional.of(encodeCodes(probe(state, Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                        AssetCbor.bytes(items.get(1), 28, 28), AssetCbor.uint(items.get(2), Quantities.MAX_U64),
                        AssetCbor.uint(items.get(3), Quantities.MAX_U64))));
            }
            default -> Optional.empty();
        };
    }

    // ------------------------------------------------------------------ views

    private OpenVaultState openVaultState(AssetAccounts.Store state) {
        List<LaneState> lanes = new ArrayList<>();
        for (Hash32 laneId : lanes(state)) {
            Optional<RegistryEntryV1> lane = lane(state, laneId);
            lanes.add(new LaneState(laneId, state.get(AssetPaymentsContract.laneFloorKey(laneId)),
                    lane.map(entry -> laneBlockers(state, entry)).orElse(List.of("LANE_NOT_LISTED"))));
        }
        return new OpenVaultState(state.get(AssetPaymentsContract.openVaultGateKey()),
                state.get(AssetPaymentsContract.exitModeKey()), lanes,
                settings.openVault().isEmpty() ? Optional.empty() : state.get(AssetPaymentsContract.lanesKey()));
    }

    private DepositActions actions(AssetAccounts.Store state, Hash32 depositId, Optional<byte[]> signer) {
        // Admission authorizes an owner intent only for a registered account: nothing executes before that.
        if (signer.isPresent() && state.get(AssetPaymentsContract.accountKey(signer.get())).isEmpty()) {
            return new DepositActions(depositId, state.get(records.recordKey(depositId)), ACCOUNT_NOT_REGISTERED,
                    ACCOUNT_NOT_REGISTERED);
        }
        Optional<byte[]> bytes = state.get(records.recordKey(depositId));
        if (bytes.isEmpty()) {
            String none = frozen(state) ? "EXIT_MODE" : "UNKNOWN_DEPOSIT";
            return new DepositActions(depositId, Optional.empty(), none, none);
        }
        DepositRecordV1 record = DepositRecordV1.decode(bytes.get());
        byte[] who = signer.orElse(record.beneficiary());
        if (who.length == 28 && state.get(AssetPaymentsContract.accountKey(who)).isEmpty()) {
            return new DepositActions(depositId, bytes, ACCOUNT_NOT_REGISTERED, ACCOUNT_NOT_REGISTERED);
        }
        String claim = frozen(state) ? "EXIT_MODE" : claimRefusal(state, record, who);
        String release = frozen(state) ? "EXIT_MODE" : releaseRefusal(record, who);
        return new DepositActions(depositId, bytes, claim == null ? "" : claim, release == null ? "" : release);
    }

    private HeldActions held(AssetAccounts.Store state, byte[] accountId) {
        Optional<byte[]> held = state.get(AssetPaymentsContract.heldKey(accountId));
        List<DepositActions> entries = new ArrayList<>();
        for (PaymentsRecords.HeldEntry entry : held.map(PaymentsRecords::decodeHeld).orElse(List.of())) {
            entries.add(actions(state, entry.depositId(), Optional.of(accountId)));
        }
        return new HeldActions(held, entries);
    }

    /**
     * What a deposit of {@code amount} with {@code lovelace} to {@code vaultId} for {@code beneficiary} would meet
     * now: EXIT_MODE, a lane's D6 gates (or LANE_NOT_LISTED for an id that is no registry entry), a paused status, a
     * dedicated vault's readiness gates (which admission records as DEPOSITS_PAUSED), and the deposit credit checks.
     * Empty: credited at admission.
     */
    private List<String> probe(AssetAccounts.Store state, Hash32 vaultId, byte[] beneficiary, BigInteger amount,
                               BigInteger lovelace) {
        List<String> codes = new ArrayList<>();
        Optional<RegistryEntryV1> entry = registry(state, vaultId);
        if (entry.isEmpty()) {
            if (frozen(state)) codes.add("EXIT_MODE");
            codes.add("LANE_NOT_LISTED");
        } else if (settings.isLane(entry.get()) && !dedicated.contains(vaultId)) {
            codes.addAll(laneBlockers(state, entry.get()));
        } else {
            if (frozen(state)) codes.add("EXIT_MODE");
            if (!entry.get().status().depositsEnabled()) codes.add("DEPOSITS_PAUSED");
            codes.addAll(readinessGates(state, vaultId));
        }
        creditRefusal(state, vaultId, beneficiary, amount, lovelace).ifPresent(codes::add);
        return codes;
    }

    // ------------------------------------------------------------------ the ledger's checks, mirrored

    /** {@code AssetPaymentsStateMachine.claimDeposit} after the record is found (EXIT_MODE is checked first). */
    private String claimRefusal(AssetAccounts.Store state, DepositRecordV1 record, byte[] accountId) {
        if (record.status() != DepositRecordV1.Status.UNCREDITED
                || record.reason() != DepositAdmission.Reason.PENDING_LISTING) {
            return "NOT_HELD";
        }
        if (!Arrays.equals(record.beneficiary(), accountId)) return "NOT_BENEFICIARY";
        Optional<RegistryEntryV1> lane = lane(state, record.vaultId());
        if (lane.isEmpty()) return "LANE_NOT_LISTED";
        if (!lane.get().status().depositsEnabled()) return "DEPOSITS_PAUSED";
        List<String> gates = creditGates(state, lane.get().vaultId());
        if (!gates.isEmpty()) return gates.getFirst();
        return creditRefusal(state, lane.get().vaultId(), accountId, record.registeredQuantity(), record.lovelace())
                .orElse(null);
    }

    /** {@code AssetPaymentsStateMachine.releaseDeposit} after the record is found. */
    private String releaseRefusal(DepositRecordV1 record, byte[] accountId) {
        if (record.status() != DepositRecordV1.Status.UNCREDITED
                || !DepositRecordV1.RELEASABLE.contains(record.reason())) {
            return "NOT_RELEASABLE";
        }
        if (record.shape() != VaultOutputShape.DEPOSIT || dedicated.contains(record.vaultId())) return "NOT_OPEN_VAULT";
        if (!Arrays.equals(record.beneficiary(), accountId)) return "NOT_BENEFICIARY";
        return null;
    }

    /** The lane's whole D6 credit state: the freeze, its status, then {@code creditGate}'s gates in order. */
    private List<String> laneBlockers(AssetAccounts.Store state, RegistryEntryV1 lane) {
        List<String> blockers = new ArrayList<>();
        if (frozen(state)) blockers.add("EXIT_MODE");
        if (!lane.status().depositsEnabled()) blockers.add("DEPOSITS_PAUSED");
        blockers.addAll(creditGates(state, lane.vaultId()));
        return blockers;
    }

    /** {@code AssetPaymentsStateMachine.creditGate}, every unmet gate rather than the first. */
    private List<String> creditGates(AssetAccounts.Store state, Hash32 laneId) {
        List<String> unmet = new ArrayList<>();
        if (floor(state, laneId).compareTo(BigInteger.valueOf(settings.openVault().orElseThrow()
                .continuationFloor())) < 0) {
            unmet.add("LANE_NOT_FUNDED");
        }
        unmet.addAll(readinessGates(state, laneId));
        return unmet;
    }

    /** {@code AssetPaymentsStateMachine.readiness}, every unmet gate rather than the first. */
    private List<String> readinessGates(AssetAccounts.Store state, Hash32 vaultId) {
        List<String> unmet = new ArrayList<>();
        PaymentsRecords.OpenVaultGateV1 gate = state.get(AssetPaymentsContract.openVaultGateKey())
                .map(PaymentsRecords.OpenVaultGateV1::decode).orElse(PaymentsRecords.OpenVaultGateV1.NONE);
        boolean shards = dedicated.contains(vaultId)
                ? state.get(AssetPaymentsContract.readyShardsKey(vaultId)).isPresent() : gate.bootstrapped();
        if (!shards) unmet.add("NOT_BOOTSTRAPPED");
        if (!gate.anchored()) unmet.add("NOT_ANCHORED");
        if (state.get(AssetPaymentsContract.readyThreadKey()).isEmpty()) unmet.add("THREAD_NOT_PLACED");
        return unmet;
    }

    /** {@code AssetPaymentsStateMachine.refuseCredit}. */
    private Optional<String> creditRefusal(AssetAccounts.Store state, Hash32 vaultId, byte[] beneficiary,
                                           BigInteger amount, BigInteger lovelace) {
        if (state.get(AssetPaymentsContract.accountKey(beneficiary)).isEmpty()) {
            return Optional.of(DepositAdmission.Reason.UNKNOWN_BENEFICIARY.name());
        }
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        Optional<ExitLeafV1> leaf = accounts.balance(vaultId, beneficiary);
        BigInteger total = leaf.map(ExitLeafV1::amount).orElse(BigInteger.ZERO).add(amount);
        BigInteger totalLovelace = leaf.map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO).add(lovelace);
        AssetAccounts.VaultCounters counters = accounts.counters(vaultId);
        if (total.compareTo(Quantities.MAX_U64) > 0 || totalLovelace.compareTo(Quantities.MAX_U64) > 0
                || counters.credited().add(amount).compareTo(Quantities.MAX_U128) > 0
                || counters.lovelaceCredited().add(lovelace).compareTo(Quantities.MAX_U128) > 0) {
            return Optional.of(DepositAdmission.Reason.BALANCE_OVERFLOW.name());
        }
        return Optional.empty();
    }

    /** {@code AssetPaymentsStateMachine.lane}: a registry entry that is a lane, never a dedicated vault. */
    private Optional<RegistryEntryV1> lane(AssetAccounts.Store state, Hash32 laneId) {
        if (settings.openVault().isEmpty() || dedicated.contains(laneId)) return Optional.empty();
        return registry(state, laneId).filter(settings::isLane);
    }

    private static Optional<RegistryEntryV1> registry(AssetAccounts.Store state, Hash32 vaultId) {
        return state.get(AssetPaymentsContract.registryKey(vaultId)).map(RegistryEntryV1::decode);
    }

    private List<Hash32> lanes(AssetAccounts.Store state) {
        if (settings.openVault().isEmpty()) return List.of();
        return state.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes).orElse(List.of());
    }

    private static BigInteger floor(AssetAccounts.Store state, Hash32 laneId) {
        return state.get(AssetPaymentsContract.laneFloorKey(laneId)).map(PaymentsRecords::decodeAmount)
                .orElse(BigInteger.ZERO);
    }

    private static boolean frozen(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.exitModeKey()).isPresent();
    }

    private static byte[] account(byte[] request) {
        if (request == null || request.length != 28) throw new IllegalArgumentException("account id is 28 bytes");
        return request.clone();
    }

    // ------------------------------------------------------------------ codecs

    static byte[] depositActionsRequest(Hash32 depositId, Optional<byte[]> signer) {
        Array array = new Array();
        array.add(AssetCbor.bstr(depositId.bytes()));
        array.add(AssetCbor.bstr(signer.orElse(new byte[0])));
        return AssetCbor.encode(array);
    }

    static byte[] probeRequest(Hash32 vaultId, byte[] beneficiary, BigInteger amount, BigInteger lovelace) {
        Array array = new Array();
        array.add(AssetCbor.bstr(vaultId.bytes()));
        array.add(AssetCbor.bstr(beneficiary));
        array.add(AssetCbor.uint(amount));
        array.add(AssetCbor.uint(lovelace));
        return AssetCbor.encode(array);
    }

    static byte[] encodeCodes(List<String> codes) {
        Array array = new Array();
        codes.forEach(code -> array.add(new UnicodeString(code)));
        return AssetCbor.encode(array);
    }

    static List<String> decodeCodes(byte[] payload) {
        return codes(AssetCbor.decodeArrayBounded(payload, MAX_BYTES, arities(16)));
    }

    private static List<String> codes(DataItem item) {
        List<String> out = new ArrayList<>();
        for (DataItem code : AssetCbor.array(item, 0, 16).getDataItems()) out.add(AssetCbor.text(code, 64));
        return List.copyOf(out);
    }

    private static Array codesItem(List<String> codes) {
        Array array = new Array();
        codes.forEach(code -> array.add(new UnicodeString(code)));
        return array;
    }

    private static int[] arities(int max) {
        int[] out = new int[max + 1];
        for (int i = 0; i <= max; i++) out[i] = i;
        return out;
    }

    private static Optional<byte[]> optional(DataItem item) {
        byte[] bytes = AssetCbor.bytes(item, 0, AssetCbor.MAX_WIRE_BYTES);
        return bytes.length == 0 ? Optional.empty() : Optional.of(bytes);
    }

    /** One lane's recorded floor (the stored {@code ap/lane-floor/} value, if any) and unmet D6 gates. */
    record LaneState(Hash32 laneId, Optional<byte[]> floorBytes, List<String> blockers) {
        BigInteger floor() {
            return floorBytes.map(PaymentsRecords::decodeAmount).orElse(BigInteger.ZERO);
        }
    }

    record OpenVaultState(Optional<byte[]> gate, Optional<byte[]> exitMode, List<LaneState> lanes,
                          Optional<byte[]> lanesBytes) {
        byte[] encode() {
            Array out = new Array();
            out.add(AssetCbor.bstr(gate.orElse(new byte[0])));
            out.add(AssetCbor.bstr(exitMode.orElse(new byte[0])));
            Array list = new Array();
            for (LaneState lane : lanes) {
                Array entry = new Array();
                entry.add(AssetCbor.bstr(lane.laneId().bytes()));
                entry.add(AssetCbor.bstr(lane.floorBytes().orElse(new byte[0])));
                entry.add(codesItem(lane.blockers()));
                list.add(entry);
            }
            out.add(list);
            out.add(AssetCbor.bstr(lanesBytes.orElse(new byte[0])));
            return AssetCbor.encodeBounded(out, MAX_BYTES);
        }

        static OpenVaultState decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArrayBounded(payload, MAX_BYTES, 4).getDataItems();
            List<LaneState> lanes = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(2), 0, AssetPaymentsContract.MAX_LANES).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 3, 3).getDataItems();
                lanes.add(new LaneState(Hash32.of(AssetCbor.bytes(entry.get(0), 32, 32)), optional(entry.get(1)),
                        codes(entry.get(2))));
            }
            return new OpenVaultState(optional(items.get(0)), optional(items.get(1)), lanes, optional(items.get(3)));
        }

        Optional<LaneState> lane(Hash32 laneId) {
            return lanes.stream().filter(lane -> lane.laneId().equals(laneId)).findFirst();
        }
    }

    /** A record and the ledger's verdict on the owner's claim and release of it; "" when it would apply. */
    record DepositActions(Hash32 depositId, Optional<byte[]> record, String claim, String release) {
        Array item() {
            Array out = new Array();
            out.add(AssetCbor.bstr(depositId.bytes()));
            out.add(AssetCbor.bstr(record.orElse(new byte[0])));
            out.add(new UnicodeString(claim));
            out.add(new UnicodeString(release));
            return out;
        }

        static DepositActions decode(DataItem item) {
            List<DataItem> items = AssetCbor.array(item, 4, 4).getDataItems();
            return new DepositActions(Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)), optional(items.get(1)),
                    AssetCbor.text(items.get(2), 64), AssetCbor.text(items.get(3), 64));
        }

        static DepositActions decode(byte[] payload) {
            return decode(AssetCbor.decodeArrayBounded(payload, MAX_BYTES, 4));
        }
    }

    record HeldActions(Optional<byte[]> held, List<DepositActions> entries) {
        byte[] encode() {
            Array out = new Array();
            out.add(AssetCbor.bstr(held.orElse(new byte[0])));
            Array list = new Array();
            entries.forEach(entry -> list.add(entry.item()));
            out.add(list);
            return AssetCbor.encodeBounded(out, MAX_BYTES);
        }

        static HeldActions decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArrayBounded(payload, MAX_BYTES, 2).getDataItems();
            List<DepositActions> entries = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, AssetPaymentsContract.MAX_HELD).getDataItems()) {
                entries.add(DepositActions.decode(item));
            }
            return new HeldActions(optional(items.get(0)), entries);
        }
    }
}
