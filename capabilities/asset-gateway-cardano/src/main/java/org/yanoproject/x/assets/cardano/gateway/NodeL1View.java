package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import org.yanoproject.api.rollback.RollbackCapableStore;
import org.yanoproject.api.utxo.UtxoReadView;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * This node's own L1 UTxO view in the settlement core's protocol-neutral form (ADR-059 D8h §1: every input is resolved
 * against the member's own view). Reads are bounded pages; an unavailable view resolves nothing, so the body check
 * refuses and the builder retries.
 */
final class NodeL1View {
    static final int PAGE = 100;
    static final int MAX_PAGES = 50;

    private final Supplier<UtxoState> view;

    NodeL1View(Supplier<UtxoState> view) {
        this.view = view;
    }

    Optional<ResolvedOutput> resolve(ResolvedOutput.Outpoint outpoint) {
        UtxoState state = view.get();
        if (state == null) return Optional.empty();
        try {
            return state.getUtxo(outpoint.txIdHex(), outpoint.index()).map(NodeL1View::convert);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** What a point read of the view established. */
    enum Read {
        PRESENT,
        ABSENT,
        /** The read failed, or the view could not show that an empty answer is a real absence. */
        UNKNOWN
    }

    /**
     * The slot of the last L1 block applied to this node's UTxO view; empty when the view cannot tell (no view, a
     * disabled store, no applied point yet, which the store reports as a negative slot, or a failed read). It moves
     * only as blocks are applied, so a stale view reports a stale tip.
     */
    OptionalLong appliedTipSlot() {
        UtxoState state = view.get();
        if (!(state instanceof RollbackCapableStore store)) return OptionalLong.empty();
        try {
            if (!state.isEnabled()) return OptionalLong.empty();
            long slot = store.getLatestAppliedSlot();
            return slot < 0 ? OptionalLong.empty() : OptionalLong.of(slot);
        } catch (RuntimeException unavailable) {
            return OptionalLong.empty();
        }
    }

    /**
     * The slot a transaction built now starts from: the later of the wall clock's slot and the applied L1 tip, so an
     * L1 whose slot time runs ahead of the wall clock (a devnet time advance) still includes it; the wall clock alone
     * while the tip cannot be read.
     */
    static long buildSlot(AssetSettlementSettings.SlotClock slots, long nowMs, NodeL1View l1) {
        return Math.max(slots.slotAt(nowMs), l1.appliedTipSlot().orElse(0));
    }

    /**
     * Whether the view has ever held {@code outpoint}, spent or unspent: the output of a transaction it applied. The
     * host's point reads answer empty on a failure too, so an empty answer is {@link Read#ABSENT} only while the
     * applied tip can be read, and {@link Read#UNKNOWN} otherwise.
     */
    Read known(ResolvedOutput.Outpoint outpoint) {
        UtxoState state = view.get();
        if (state == null) return Read.UNKNOWN;
        try {
            if (state.getUtxoSpentOrUnspent(new Outpoint(outpoint.txIdHex(), outpoint.index())).isPresent()) {
                return Read.PRESENT;
            }
        } catch (RuntimeException unavailable) {
            return Read.UNKNOWN;
        }
        return appliedTipSlot().isPresent() ? Read.ABSENT : Read.UNKNOWN;
    }

    /** The most outputs at a vault address that one payout's custody scan reads. */
    static final int MAX_CUSTODY_SCAN = 100_000;

    /**
     * The accepted custody (V10) at the vault address that no pending submission spends, across every page of the
     * address up to {@link #MAX_CUSTODY_SCAN} outputs. The builder's usefulness selection then chooses within
     * {@code max-vault-inputs}: stopping at a prefix whose sum covers a batch could miss the one output that pays it in
     * few inputs (Codex #1).
     */
    List<ResolvedOutput> custody(VaultPins pins, Set<ResolvedOutput.Outpoint> held) {
        List<ResolvedOutput> custody = new ArrayList<>();
        for (int firstPage = 1; firstPage <= MAX_CUSTODY_SCAN / PAGE; firstPage += MAX_PAGES) {
            Window window = window(pins.vaultAddress(), firstPage);
            for (ResolvedOutput out : window.outputs()) {
                if (!held.contains(out.outpoint()) && PayoutTxBuilder.accepted(out, pins)) custody.add(out);
            }
            if (!window.more()) break;
        }
        return custody;
    }

    /**
     * Every L1 read of one reconciliation pass, taken at one named point (ADR-065 Q25, Q32, Q40-Q42, O16): each
     * requested address read whole, by hex of its raw bytes, or, when it could not be, the reason (Q48, Q50).
     */
    record L1Snapshot(VaultReconciliation.L1Point point, Map<String, List<ResolvedOutput>> byAddress,
                      Map<String, String> failures) {
        L1Snapshot {
            Map<String, List<ResolvedOutput>> copy = new LinkedHashMap<>();
            byAddress.forEach((address, outputs) -> copy.put(address, List.copyOf(outputs)));
            byAddress = Collections.unmodifiableMap(copy);
            failures = Map.copyOf(failures);
        }

        /** The outputs read at {@code rawAddress}, or empty when the address was not read whole. */
        Optional<List<ResolvedOutput>> at(byte[] rawAddress) {
            return Optional.ofNullable(byAddress.get(HexFormat.of().formatHex(rawAddress)));
        }

        /** Why {@code rawAddress} was not read whole. */
        String failure(byte[] rawAddress) {
            return failures.getOrDefault(HexFormat.of().formatHex(rawAddress), "the address was not part of the read");
        }
    }

    /** How many times one snapshot is taken again when an output post-dates its named point (Q42). */
    static final int SNAPSHOT_ATTEMPTS = 3;

    /**
     * The default per-address safety cap of a snapshot (Q48, O20, O21): more outputs make the address unreadable. It
     * is the host listing's own bound; a higher configured cap still meets that bound, so the lower of the two applies.
     */
    static final long DEFAULT_MAX_ADDRESS_OUTPUTS = UtxoReadView.MAX_SCANNED_OUTPUTS;

    /** The outcome of one pinned read. */
    private sealed interface Pinned permits Taken, Moved, Failed {
    }

    private record Taken(L1Snapshot snapshot) implements Pinned {
    }

    private record Moved() implements Pinned {
    }

    private record Failed() implements Pinned {
    }

    /** {@link #snapshot(Collection, long)} with the default per-address cap. */
    Optional<L1Snapshot> snapshot(Collection<byte[]> addresses) {
        return snapshot(addresses, DEFAULT_MAX_ADDRESS_OUTPUTS);
    }

    /**
     * Every address of {@code addresses} read whole inside ONE call of the store's point-pinned read
     * ({@code readAtLatestAppliedPoint}), so all of them share one named L1 point by construction. Each address is
     * read through the store's consistent listing ({@code openUtxoReadView}), which reports a failure instead of
     * ending early (Q48): an address is read whole only when its listing reached its end without an error. A store
     * without that listing, a listing error, the host's own listing bounds, or more than {@code maxOutputs} outputs
     * make that address unreadable (left out of the snapshot with the reason: its reports are UNAVAILABLE), never a
     * silent truncation. An output created after the named slot means an apply (or an apply and a rollback)
     * intervened, and so does a listing that is no longer current when the store confirms its applied point changed
     * (Q54; otherwise only that address is unreadable): the whole read is taken again, at most
     * {@link #SNAPSHOT_ATTEMPTS} times (Q42). Empty when the store cannot name its point or the attempts run out.
     * While the callback runs, the host holds L1 apply (O17), so a pass's reads are bounded by the outputs at those
     * addresses and by {@code maxOutputs} per address.
     */
    Optional<L1Snapshot> snapshot(Collection<byte[]> addresses, long maxOutputs) {
        UtxoState state;
        try {
            state = view.get(); // Q58: a view that cannot be acquired is a failed snapshot, never a failed pass
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        if (!(state instanceof RollbackCapableStore store)) return Optional.empty();
        for (int attempt = 0; attempt < SNAPSHOT_ATTEMPTS; attempt++) {
            Pinned pinned;
            try {
                if (!state.isEnabled()) return Optional.empty();
                pinned = store.readAtLatestAppliedPoint(applied -> read(state, store, applied, addresses,
                        maxOutputs));
            } catch (RuntimeException unavailable) {
                return Optional.empty();
            }
            switch (pinned) {
                case Taken taken -> {
                    return Optional.of(taken.snapshot());
                }
                case Failed failed -> {
                    return Optional.empty();
                }
                case Moved moved -> {
                    // an apply intervened: take the whole snapshot again
                }
            }
        }
        return Optional.empty();
    }

    /** An address whose listing ended in an error or a bound, with the reason. */
    private static final class Unreadable extends RuntimeException {
        Unreadable(String reason) {
            super(reason, null, false, false);
        }
    }

    /**
     * Whether the store now names a known point other than {@code applied} (Q56, Q61): a different slot, or the same
     * slot with two valid (32-byte hex) and different block hashes. A missing, empty or malformed hash, or an
     * unreadable point, is inconclusive (false).
     */
    private static boolean pointMoved(RollbackCapableStore store, RollbackCapableStore.AppliedPoint applied) {
        try {
            RollbackCapableStore.AppliedPoint now = store.getLatestAppliedPoint();
            if (now == null || now.slot() < 0) return false;
            if (now.slot() != applied.slot()) return true;
            return validHash(now.blockHash()) && validHash(applied.blockHash())
                    && !now.blockHash().equalsIgnoreCase(applied.blockHash());
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    private static boolean validHash(String hash) {
        return hash != null && hash.matches("[0-9a-fA-F]{64}");
    }

    private static Pinned read(UtxoState state, RollbackCapableStore store, RollbackCapableStore.AppliedPoint applied,
                               Collection<byte[]> addresses, long maxOutputs) {
        if (applied == null || applied.slot() < 0 || applied.blockHash() == null) return new Failed();
        Map<String, List<ResolvedOutput>> byAddress = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        for (byte[] raw : addresses) {
            String key = HexFormat.of().formatHex(raw);
            if (byAddress.containsKey(key) || failures.containsKey(key)) continue;
            List<ResolvedOutput> out = new ArrayList<>();
            try (UtxoReadView listing = state.openUtxoReadView(new Address(raw).toBech32(), false, false)) {
                for (Optional<Utxo> next = listing.next(); next.isPresent(); next = listing.next()) {
                    Utxo utxo = next.get();
                    if (utxo.slot() > applied.slot()) return new Moved();
                    if (out.size() >= maxOutputs) {
                        throw new Unreadable("more than " + maxOutputs + " outputs (reconciliation"
                                + ".max-address-outputs)");
                    }
                    out.add(convert(utxo));
                }
                try {
                    listing.checkCurrent();
                } catch (RuntimeException stale) {
                    // Q54: only a confirmed change of the applied point retakes the snapshot; any other failure of
                    // the final check (this address's listing deadline or bound) makes this address alone unreadable.
                    if (pointMoved(store, applied)) return new Moved();
                    throw new Unreadable("the address listing could not be confirmed current: " + stale.getMessage());
                }
            } catch (Unreadable bounded) {
                failures.put(key, bounded.getMessage());
                continue;
            } catch (UnsupportedOperationException unsupported) {
                failures.put(key, "the L1 view offers no consistent address listing");
                continue;
            } catch (RuntimeException failed) {
                failures.put(key, "the address listing failed: " + failed.getMessage());
                continue;
            }
            byAddress.put(key, out);
        }
        return new Taken(new L1Snapshot(new VaultReconciliation.L1Point(applied.slot(), applied.blockHash()),
                byAddress, failures));
    }

    /** The exit-mode thread as one complete read establishes it (ADR-065 Q30). */
    enum ThreadMode { NORMAL, EXIT, UNKNOWN }

    /**
     * The pinned exit-mode thread: its validator's enterprise address and its token (policy, named with the
     * validator's hash).
     */
    record ThreadPins(byte[] address, AssetId token) {
        static ThreadPins of(int addressNetworkId, byte[] scriptHash, byte[] policyId) {
            byte[] address = new byte[29];
            address[0] = (byte) (0x70 | addressNetworkId);
            System.arraycopy(scriptHash, 0, address, 1, 28);
            return new ThreadPins(address, AssetId.of(policyId, scriptHash));
        }

        static ThreadPins of(VaultPins pins) {
            return of(pins.addressNetworkId(), pins.exitModeScriptHash(), pins.exitModePolicyId());
        }
    }

    /**
     * The pinned exit-mode thread in {@code snapshot} (Q30, Q39): exactly one output holding the thread token, whose
     * datum is {@code NORMAL}, or {@code EXIT} by the observer's own strict decoder
     * ({@link AssetExitModeObserver#decodeExit}); {@link ThreadMode#UNKNOWN} otherwise, a malformed datum included.
     */
    static ThreadMode threadMode(L1Snapshot snapshot, ThreadPins thread) {
        Optional<List<ResolvedOutput>> outputs = snapshot.at(thread.address());
        if (outputs.isEmpty()) return ThreadMode.UNKNOWN;
        List<ResolvedOutput> threads = outputs.get().stream()
                .filter(out -> out.quantityOf(thread.token()).equals(BigInteger.ONE)).toList();
        if (threads.size() != 1 || threads.getFirst().inlineDatum().isEmpty()) return ThreadMode.UNKNOWN;
        byte[] datum = threads.getFirst().inlineDatum().get();
        if (AssetExitModeObserver.decodeExit(datum).isPresent()) return ThreadMode.EXIT;
        try {
            if (GatewayPlutus.isNormalMode(PlutusData.deserialize(datum))) {
                return ThreadMode.NORMAL;
            }
        } catch (Exception malformed) {
            return ThreadMode.UNKNOWN;
        }
        return ThreadMode.UNKNOWN;
    }

    /** The first {@link #MAX_PAGES} pages of outputs at the address. */
    List<ResolvedOutput> at(byte[] rawAddress) {
        return window(rawAddress, 1).outputs();
    }

    /**
     * One window of outputs at the address: up to {@link #MAX_PAGES} pages from {@code firstPage}; {@code more} when
     * the window ended on a full page, so later pages may hold more.
     */
    record Window(List<ResolvedOutput> outputs, boolean more) {
    }

    Window window(byte[] rawAddress, int firstPage) {
        UtxoState state = view.get();
        List<ResolvedOutput> out = new ArrayList<>();
        if (state == null) return new Window(out, false);
        String bech32 = new Address(rawAddress).toBech32();
        for (int page = firstPage; page < firstPage + MAX_PAGES; page++) {
            List<Utxo> utxos = state.getUtxosByAddress(bech32, page, PAGE);
            for (Utxo utxo : utxos) {
                try {
                    out.add(convert(utxo));
                } catch (RuntimeException unreadable) {
                    // An output this node cannot represent is never selected.
                }
            }
            if (utxos.size() < PAGE) return new Window(out, false);
        }
        return new Window(out, true);
    }

    /** The live anchor: the one output at the pinned anchor script carrying the thread token with an accepted datum. */
    Optional<Anchored> anchor(VaultPins pins) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | pins.addressNetworkId());
        System.arraycopy(pins.anchor().scriptHash(), 0, address, 1, 28);
        VaultPins.Anchor pinned = pins.anchor();
        for (ResolvedOutput out : at(address)) {
            if (!out.quantityOf(pins.anchorToken()).equals(BigInteger.ONE)) continue;
            Optional<AnchorObservationV1.Anchored> datum = out.inlineDatum().flatMap(bytes ->
                    GatewayDatums.acceptedAnchorV2(bytes, pinned.genesisId(), pinned.applicationId(),
                            pinned.commitmentProfile(), pinned.formatFingerprint()));
            if (datum.isPresent()) return Optional.of(new Anchored(out, datum.get()));
        }
        return Optional.empty();
    }

    record Anchored(ResolvedOutput output, AnchorObservationV1.Anchored datum) {
    }

    Optional<ResolvedOutput> exitMode(VaultPins pins) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | pins.addressNetworkId());
        System.arraycopy(pins.exitModeScriptHash(), 0, address, 1, 28);
        return at(address).stream().filter(out -> out.quantityOf(pins.exitModeToken()).equals(BigInteger.ONE))
                .findFirst();
    }

    Optional<ResolvedOutput> shard(VaultPins pins, int shard) {
        return at(pins.shardAddress()).stream()
                .filter(out -> out.quantityOf(pins.shardToken(shard)).equals(BigInteger.ONE)).findFirst();
    }

    static ResolvedOutput convert(Utxo utxo) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        if (utxo.assets() != null) {
            for (AssetAmount asset : utxo.assets()) {
                if (asset.quantity().signum() <= 0) continue;
                assets.merge(AssetId.of(HexFormat.of().parseHex(asset.policyId()),
                        HexFormat.of().parseHex(asset.assetName() == null ? "" : asset.assetName())),
                        asset.quantity(), BigInteger::add);
            }
        }
        Optional<ResolvedOutput.ReferenceScript> script = Optional.empty();
        if (utxo.referenceScriptHash() != null && !utxo.referenceScriptHash().isBlank()) {
            int size = utxo.scriptRef() == null ? 0 : utxo.scriptRef().length() / 2;
            script = Optional.of(new ResolvedOutput.ReferenceScript(
                    HexFormat.of().parseHex(utxo.referenceScriptHash()), size, Optional.empty()));
        }
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex(utxo.outpoint().txHash()),
                utxo.outpoint().index()), new Address(utxo.address()).getBytes(), utxo.lovelace(), assets,
                Optional.ofNullable(utxo.inlineDatum()), script);
    }
}
