package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Network;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * ADR-059 D8g R5 / I24 (M4a, E1): a forced request the ledger can never record. L1 delivery starts at a node's tip with
 * no backfill, the inbox policy follows from the domain parameters before the chain exists, and the mint references no
 * anchor. A request minted before the chain's first L1 baseline is therefore never observed: it gets no
 * {@code forced/<requestId>} record (I24 fails), and once {@code forcedDeadlineMs} has passed anyone can enter exit
 * mode by trigger (b) with it, ending a new domain. No script change can close this; the nodes refuse it instead.
 *
 * <p>An <b>orphan</b> is an output at the exact inbox address carrying a token of the inbox policy (a 32-byte name,
 * the request id) whose committed record is absent: before launch whatever its age, after launch once the output is
 * older than the stability window plus a margin (a healthy chain records every request within its stability depth).
 * The committed record is read through the ledger's scoped query, so a composite component's physical key is used
 * when {@code component-id} is set.
 *
 * <p>The settlement executor runs {@link #scan} at startup on every node that settles or anchors. Before the chain has
 * any live anchor (its launch), an orphan refuses the start: anchoring must not begin on a domain anyone can end. The
 * ceremony is redone with fresh seed outpoints, which derive a new inbox policy. After launch a refusal would stop
 * every node from processing the requests it has yet to record, so the check is a loud alert instead, at startup and in
 * every reconciliation pass. A scan that cannot read the L1 view or committed state is {@link Scan#unknown}, and
 * refuses nothing.
 */
final class ForcedInboxGuard {
    /** The margin past the stability window before an unrecorded request is an orphan. */
    static final long MARGIN_MS = 600_000L;

    /** One unrecorded request at the inbox. */
    record Orphan(String outpoint, Hash32 requestId, long slot) {
    }

    /** A scan: the orphans found, or {@code unknown} with the reason the scan could not decide. */
    record Scan(List<Orphan> orphans, Optional<String> unknown) {
        Scan {
            orphans = List.copyOf(orphans);
            Objects.requireNonNull(unknown, "unknown");
        }

        static Scan unknown(String reason) {
            return new Scan(List.of(), Optional.of(reason));
        }
    }

    private final byte[] inboxPolicy;
    private final String inboxAddress;
    private final Supplier<UtxoState> view;
    private final NodeL1View l1;
    private final CommittedClaims committed;
    private final AssetSettlementSettings.SlotClock slots;
    private final long minAgeMs;

    ForcedInboxGuard(byte[] inboxPolicy, int networkId, Supplier<UtxoState> view, NodeL1View l1,
                     CommittedClaims committed, AssetSettlementSettings.SlotClock slots, long stabilityWindowMs) {
        this.inboxPolicy = inboxPolicy.clone();
        this.inboxAddress = AddressProvider.getEntAddress(Credential.fromScript(inboxPolicy),
                new Network(networkId, 0)).getAddress();
        this.view = Objects.requireNonNull(view, "view");
        this.l1 = Objects.requireNonNull(l1, "l1");
        this.committed = Objects.requireNonNull(committed, "committed");
        this.slots = Objects.requireNonNull(slots, "slots");
        this.minAgeMs = stabilityWindowMs + MARGIN_MS;
    }

    String inboxAddress() {
        return inboxAddress;
    }

    /**
     * The orphans at the inbox now, judged against the node's applied L1 tip. Before launch ({@code anyAge}) every
     * unrecorded request is one, whatever its age: L1 delivery has no baseline yet, so even a young request is never
     * observed. After launch only a request unrecorded past the stability window plus the margin is, since a younger
     * one may still be on its way to the ledger.
     */
    Scan scan(boolean anyAge) {
        OptionalLong tip = l1.appliedTipSlot();
        if (tip.isEmpty()) return Scan.unknown("the applied L1 tip cannot be read");
        UtxoState state = view.get();
        if (state == null) return Scan.unknown("no L1 view");
        long tipMs = slots.timeOf(tip.getAsLong());
        String policy = HexFormat.of().formatHex(inboxPolicy);
        List<Orphan> orphans = new ArrayList<>();
        try {
            for (int page = 1; page <= NodeL1View.MAX_PAGES; page++) {
                List<Utxo> utxos = state.getUtxosByAddress(inboxAddress, page, NodeL1View.PAGE);
                for (Utxo utxo : utxos) {
                    if (!anyAge && slots.timeOf(utxo.slot()) + minAgeMs > tipMs) continue; // may still be recorded
                    for (AssetAmount asset : utxo.assets() == null ? List.<AssetAmount>of() : utxo.assets()) {
                        Optional<Hash32> requestId = requestId(asset, policy);
                        if (requestId.isEmpty()) continue;
                        Optional<Boolean> recorded = committed.forcedRecorded(requestId.get());
                        if (recorded.isEmpty()) return Scan.unknown("committed state cannot be read");
                        if (!recorded.get()) {
                            orphans.add(new Orphan(utxo.outpoint().txHash() + "#" + utxo.outpoint().index(),
                                    requestId.get(), utxo.slot()));
                        }
                    }
                }
                if (utxos.size() < NodeL1View.PAGE) break;
            }
        } catch (RuntimeException unavailable) {
            return Scan.unknown("the inbox address cannot be read: " + unavailable.getMessage());
        }
        return new Scan(orphans, Optional.empty());
    }

    private static Optional<Hash32> requestId(AssetAmount asset, String policy) {
        if (asset.policyId() == null || !asset.policyId().toLowerCase(Locale.ROOT).equals(policy)
                || !BigInteger.ONE.equals(asset.quantity()) || asset.assetName() == null
                || asset.assetName().length() != 64) {
            return Optional.empty();
        }
        try {
            return Optional.of(Hash32.ofHex(asset.assetName()));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /** The line an alert or a refusal logs for {@code orphans}. */
    String describe(List<Orphan> orphans) {
        return "forced inbox " + inboxAddress + " holds " + orphans.size() + " request(s) the ledger never recorded"
                + " (ADR-059 R5/I24): " + orphans.stream().map(o -> o.requestId().hex() + " at " + o.outpoint()
                + " (slot " + o.slot() + ")").toList() + ". A request minted before the chain followed L1 is never"
                + " observed, and after forced-deadline-ms anyone can enter exit mode with it (trigger b)";
    }

    /** The refusal at launch: anchoring must not start on this domain. */
    String refusal(List<Orphan> orphans) {
        return describe(orphans) + ". Refusing to start before the chain's first anchor: redo the launch ceremony"
                + " with fresh seed outpoints (a new inbox policy), and do not publish domain parameters before the"
                + " nodes follow L1";
    }
}
