package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer;
import org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The permissionless exit relayer of ADR-059 D9, run on a timer by any node that enables it: it pays reserved claims by
 * proof {@code Exit} with no custody key. Its power is liveness only: the scripts check every claim field against the
 * proved leaf (V1-V3), so it cannot pay a wrong amount, a wrong recipient, or twice; it never signs as a member (the
 * transaction names no required signer, and only its fee wallet witnesses it).
 *
 * <p>One pass, under its {@link OwnerAssembly} lock (the owner's own, on the owner), per vault, by the exit-mode
 * thread's mode:
 * <ul>
 *   <li><b>{@code NORMAL}</b>: reference the live anchor, whose height lies within the node's proof floor (D8b: the
 *       floor keeps every height from the L1-stable anchor's on); every proof is the node's own at exactly that
 *       height, under that anchor's root; read the anchored domain status from its proof and relay the claims that
 *       are {@code EXIT_ELIGIBLE} (D7).</li>
 *   <li><b>{@code EXIT}</b> (M4a, D8g §4): reference no anchor; prove each claim and the status leaf at exactly the
 *       thread's frozen height and root, which the node retains once the ledger has recorded exit mode (D8g §7,
 *       framework addition 10); relay every user withdrawal {@code RESERVED} at or below the frozen height, with no
 *       exit delay and no status check (I30). The validity window starts at the node's applied L1 tip and ends one
 *       window past the later of the wall clock and that tip.</li>
 * </ul>
 * Then, in both: the vault's {@code RESERVED} claims come from committed state; they are planned by shard, dropping any
 * whose nullifier the shard mirror (confirmed payouts plus this node's pending ones) already holds, and stopping a
 * shard whose mirror does not match its live root; for each shard whose live shard input no pending submission
 * spends, one {@code Exit} is built from vault custody and fee-wallet outputs no pending submission spends (halving on
 * a per-transaction limit), submitted, and its inputs held until the node's L1 view shows it landed or past its TTL
 * slot, and its inserts until committed state accounts for them or it can never land.
 *
 * <p><b>Bounded and idempotent.</b> A pass submits at most one {@code Exit} per shard per vault, of at most
 * {@code maxExitBatch} claims. Nothing it relays depends on node-local memory for safety: after a restart, committed
 * claim status and the shard's live root decide what is still payable. A claim whose {@code Exit} landed but is not
 * yet confirmed in committed state is in the live root and not in the confirmed mirror, so the mirror misses the root
 * and the shard waits for the payout observer rather than paying it again (the script would refuse anyway, I6).
 *
 * <p><b>Known limit in {@code EXIT}.</b> A {@code BalanceExit} inserts an escape id that no claim record lists; the
 * ledger records it by its id only, so committed state cannot enumerate it (D8h §6: such an insert is recovered only by
 * the L1-only shard rebuild of D8g §7, which needs transaction bodies the node's UTxO view does not serve). Once a
 * holder's balance exit lands on a shard, this relayer stops that shard and says so; the claims left on it are paid by
 * their holders' own {@code exit-claim} or a third-party relayer with L1 history ({@code ShardHistory}).
 *
 * <p>Polling for inclusion is the payout observer's: a relayed claim leaves the relayer's view once it is {@code PAID}
 * in committed state, and its pending insert keeps it out of later passes until then. A CIP-113 vault's {@code Exit}
 * is not relayed by this node in either mode; its holders use {@code ProgrammableUserExits}.
 */
final class ExitRelayTask {
    private final NodeServices node;
    private final OwnerAssembly assembly;
    private final FeeWallet wallet;
    private volatile String lastOutcome = "idle";
    /** The status and metrics of this task (D15a). */
    private final TaskProduct product = new TaskProduct(TaskProduct.EXIT_RELAY);

    ExitRelayTask(NodeServices node, OwnerAssembly assembly, FeeWallet wallet) {
        this.node = Objects.requireNonNull(node, "node");
        this.assembly = Objects.requireNonNull(assembly, "assembly");
        this.wallet = Objects.requireNonNull(wallet, "wallet");
    }

    String lastOutcome() {
        return lastOutcome;
    }

    TaskProduct product() {
        return product;
    }

    /** Whether one vault's outcome relayed an {@code Exit}, or found nothing to relay. */
    static boolean acted(String outcome) {
        return outcome.startsWith("relayed ") || outcome.contains(", relayed ");
    }

    static boolean idle(String outcome) {
        return outcome.equals("no reserved claims") || outcome.equals("no claim is EXIT_ELIGIBLE")
                || outcome.startsWith("nothing to relay");
    }

    /**
     * One pass over every vault; returns what happened, per vault. One vault's failure is reported and does not stop
     * the others (Fable P3-2); the committed claim index is walked at most once per pass, for every vault (P3-4).
     */
    String runOnce() throws Exception {
        return assembly.serialized(() -> {
            if (assembly.warmingUp(node.clock().getAsLong(), node.l1())) {
                product.record(TaskProduct.Pass.WAITING);
                return lastOutcome = OwnerAssembly.WARMING_UP;
            }
            List<String> outcomes = new ArrayList<>();
            AtomicReference<Optional<CommittedClaims.Index>> index = new AtomicReference<>();
            Supplier<Optional<CommittedClaims.Index>> claims = () -> {
                if (index.get() == null) index.set(node.committed().index());
                return index.get();
            };
            // ADR-065 D12: the dedicated vaults, then each listed lane of the open vault.
            for (VaultPins pins : OpenVaultLanes.all(node.settings(), node.committed())) {
                try {
                    outcomes.add(relay(pins, claims));
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception failure) {
                    outcomes.add("vault " + pins.vaultId() + " failed: " + failure);
                }
            }
            product.record(TaskProduct.worst(outcomes, ExitRelayTask::acted, ExitRelayTask::idle));
            lastOutcome = String.join("; ", outcomes);
            return lastOutcome;
        });
    }

    private String relay(VaultPins pins, Supplier<Optional<CommittedClaims.Index>> claims) throws Exception {
        // ADR-061: a CIP-113 vault's proof Exit is assembled by the SDK and third-party builders; this release's
        // relayer does not build it, in either mode.
        if (pins.cip113()) return "nothing to relay: a CIP-113 proof Exit is not relayed by this release";
        Optional<ResolvedOutput> exitMode = node.l1().exitMode(pins);
        if (exitMode.isEmpty()) return "no exit-mode thread";
        UserExits.Mode mode;
        try {
            mode = UserExits.mode(exitMode.get());
        } catch (UserExits.Refused unreadable) {
            return "the exit-mode thread's datum is neither NORMAL nor a well-formed EXIT";
        }
        return mode.exit() ? relayFrozen(pins, claims, exitMode.get(), mode) : relayAnchored(pins, claims,
                exitMode.get());
    }

    /** {@code NORMAL}: {@code EXIT_ELIGIBLE} claims under the referenced live anchor. */
    private String relayAnchored(VaultPins pins, Supplier<Optional<CommittedClaims.Index>> claims,
                                 ResolvedOutput exitMode) throws Exception {
        Optional<NodeL1View.Anchored> anchor = node.l1().anchor(pins);
        if (anchor.isEmpty()) return "no live anchor";
        Optional<StateProof.Source> proofs = node.anchoredProofs(anchor.get());
        if (proofs.isEmpty()) return "the live anchor has no anchored height";
        Optional<DomainStatusV1> anchoredStatus = proofs.get().inclusion(pins.domainStatusKey())
                .flatMap(proof -> decodeStatus(proof.value()));
        if (anchoredStatus.isEmpty()) return "no status proof at the anchored height";
        Optional<CommittedClaims.Index> index = claims.get();
        if (index.isEmpty()) return "committed claims unavailable";
        List<ExitRelayer.Candidate> reserved = index.get().reserved(pins.vaultId());
        if (reserved.isEmpty()) return "no reserved claims";
        Shards shards = shards(pins, reserved, index.get());
        long slot = NodeL1View.buildSlot(node.settings().slots(), node.clock().getAsLong(), node.l1());
        long validFrom = Math.max(0, slot - 60);
        List<ExitRelayer.Batch> batches = ExitRelayer.plan(shards.relayable(), pins, exitMode,
                anchor.get().datum().height(), anchoredStatus.get(), node.timeOf(validFrom), shards.mirrors()::get);
        if (batches.isEmpty()) return "no claim is EXIT_ELIGIBLE";
        StateProof.Source source = proofs.get();
        return submit(pins, batches, shards, anchor.get().output(), exitMode, validFrom, slot,
                (context, batch, mirror) -> ExitRelayer.build(context, batch, source, mirror, node.evaluator()), "");
    }

    /**
     * {@code EXIT} (D8g §4, M4a): the user withdrawals {@code RESERVED} in the frozen root, proved at exactly the
     * frozen height and root, with no delay, no status check and no live anchor: the exit-mode thread is the reference.
     */
    private String relayFrozen(VaultPins pins, Supplier<Optional<CommittedClaims.Index>> claims,
                               ResolvedOutput exitMode, UserExits.Mode mode) throws Exception {
        // No exit-mode rule reads the clock. The window starts at the applied L1 tip, which the next block's slot is
        // past (the wall clock usually runs ahead of the last block, and a later lower bound would not be valid yet),
        // and ends one window past the later of the wall clock and the tip. Assembly waits while the tip cannot be
        // read (Codex R3: a slot-0 window would expire at once, and its TTL could overwrite a persisted one).
        OptionalLong tip = node.l1().appliedTipSlot();
        if (tip.isEmpty()) return "waiting: the applied L1 tip cannot be read, so no exit-mode window can be chosen";
        StateProof.Source frozen = NodeStateProofs.at(mode.frozenHeight(), mode.frozenRoot(), node.proofs());
        if (frozen.inclusion(pins.domainStatusKey()).isEmpty()) {
            // The node keeps every proof from the frozen height on once the ledger records exit mode (D8g §7); proofs
            // pruned before that are gone, and the holders take theirs from another node or a saved snapshot.
            return "no proof at the frozen height " + mode.frozenHeight() + ": this node does not serve the frozen"
                    + " root (pruned before exit mode was recorded, or not yet applied)";
        }
        Optional<CommittedClaims.Index> index = claims.get();
        if (index.isEmpty()) return "committed claims unavailable";
        List<ExitRelayer.Candidate> reserved = index.get().reserved(pins.vaultId());
        if (reserved.isEmpty()) return "no reserved claims";
        Shards shards = shards(pins, reserved, index.get());
        List<ExitRelayer.Batch> batches = ExitRelayer.planFrozen(shards.relayable(), pins, exitMode,
                shards.mirrors()::get);
        if (batches.isEmpty()) {
            if (!shards.stopped().isEmpty()) {
                return "nothing relayable in exit mode: shards " + shards.stopped() + " stopped, their mirrors miss"
                        + " the live root (a balance exit's escape id, or a payout not yet confirmed); their holders"
                        + " exit-claim with the L1-only shard rebuild";
            }
            return shards.waiting().isEmpty() ? "nothing to relay from the frozen root"
                    : "nothing to relay from the frozen root now: shards " + shards.waiting() + " wait for a pending"
                    + " payout";
        }
        long slot = Math.max(node.settings().slots().slotAt(node.clock().getAsLong()), tip.getAsLong());
        long validFrom = tip.getAsLong();
        return submit(pins, batches, shards, exitMode, exitMode, validFrom, slot,
                (context, batch, mirror) -> ExitRelayer.buildFrozen(context, batch, frozen, mirror, node.evaluator()),
                " (exit mode, frozen height " + mode.frozenHeight() + ")");
    }

    /** The shards a pass may use: each claim's live shard input and mirror, and the shards it must leave alone. */
    private record Shards(List<ExitRelayer.Candidate> relayable, Map<Integer, ResolvedOutput> inputs,
                          Map<Integer, ShardMirror> mirrors, Set<Integer> stopped, Set<Integer> waiting) {
    }

    private Shards shards(VaultPins pins, List<ExitRelayer.Candidate> reserved, CommittedClaims.Index index) {
        Set<ResolvedOutput.Outpoint> held = new HashSet<>(assembly.held(node.l1()));
        Map<Integer, ResolvedOutput> shardInputs = new HashMap<>();
        Map<Integer, ShardMirror> mirrors = new HashMap<>();
        Set<Integer> stopped = new TreeSet<>();
        Set<Integer> waiting = new TreeSet<>();
        List<ExitRelayer.Candidate> relayable = new ArrayList<>();
        for (ExitRelayer.Candidate candidate : reserved) {
            int shard = SettlementBatchV1.shardOf(candidate.leaf().claimId());
            if (stopped.contains(shard) || waiting.contains(shard)) continue;
            if (!mirrors.containsKey(shard)) {
                Optional<ResolvedOutput> input = node.l1().shard(pins, shard);
                if (input.isPresent() && held.contains(input.get().outpoint())) {
                    // A pending payout's shard input waits for its inclusion.
                    waiting.add(shard);
                    continue;
                }
                Optional<ShardMirror> mirror = input.flatMap(in -> mirror(pins, shard, in, index));
                if (mirror.isEmpty()) {
                    // A mirror that misses the live root stops this shard (D9 step 2).
                    stopped.add(shard);
                    continue;
                }
                shardInputs.put(shard, input.get());
                mirrors.put(shard, mirror.get());
            }
            relayable.add(candidate);
        }
        return new Shards(relayable, shardInputs, mirrors, stopped, waiting);
    }

    /** Builds one batch's {@code Exit} on its shard's context and mirror. */
    @FunctionalInterface
    private interface ExitBuilder {
        PayoutTxBuilder.Built build(PayoutTxBuilder.Context context, ExitRelayer.Batch batch, ShardMirror mirror);
    }

    /**
     * Builds and submits one {@code Exit} per shard of {@code batches} ({@code anchor} is the referenced anchor, or the
     * exit-mode thread itself in exit mode), holding what each submission spends.
     */
    private String submit(VaultPins pins, List<ExitRelayer.Batch> batches, Shards shards, ResolvedOutput anchor,
                          ResolvedOutput exitMode, long validFrom, long slot, ExitBuilder builder, String note)
            throws Exception {
        ProtocolParams pp = node.protocolParams().get();
        if (pp == null) return "no protocol parameters";
        AssetSettlementSettings.ScriptRefs refs = node.settings().scriptRefs(pins);
        Optional<ResolvedOutput> vaultRef = node.l1().resolve(refs.vault());
        Optional<ResolvedOutput> shardRef = node.l1().resolve(refs.shard());
        if (vaultRef.isEmpty() || shardRef.isEmpty()) return "no reference scripts";

        Set<ResolvedOutput.Outpoint> held = new HashSet<>(assembly.held(node.l1()));
        List<String> relayed = new ArrayList<>();
        Set<Integer> used = new HashSet<>();
        for (ExitRelayer.Batch batch : batches) {
            // One Exit per shard per pass, the next chains on its output; a batch that fails leaves the shard to the
            // shard's next batch.
            if (used.contains(batch.shardIndex())) continue;
            List<ResolvedOutput> funding = wallet.funding(node.l1().at(wallet.address()), held);
            if (funding.isEmpty()) {
                relayed.add("no fee wallet funds");
                break;
            }
            // Custody from every page of the vault address (Codex P1, r22).
            List<ResolvedOutput> custody = node.l1().custody(pins, held);
            PayoutTxBuilder.Context context = new PayoutTxBuilder.Context(pins, custody,
                    shards.inputs().get(batch.shardIndex()), anchor, exitMode,
                    List.of(vaultRef.get(), shardRef.get()), new PayoutTxBuilder.Funding(funding, wallet.address()),
                    validFrom, slot + node.settings().validityWindowSlots(), pp, node.settings().maxVaultInputs());
            Optional<PayoutTxBuilder.Built> built;
            try {
                built = build(context, batch, shards.mirrors().get(batch.shardIndex()), builder);
            } catch (PayoutTxBuilder.BuildException unbuildable) {
                // Nothing built: a plain failure, or no claim of the batch fits one Exit.
                relayed.add("shard " + batch.shardIndex() + ": " + unbuildable.getMessage());
                continue;
            }
            byte[] signed = wallet.witness(built.get().cbor(), built.get().txId(), Map.of());
            assembly.beforeSubmit(built.get().transaction().getBody().getTtl());
            String txHash = node.submit().apply(signed);
            if (txHash == null || !txHash.equalsIgnoreCase(built.get().txId().hex())) {
                relayed.add("submission returned another transaction id");
                continue;
            }
            // Held until the L1 view shows it landed or past its TTL; its inserts until committed state has them.
            OwnerAssembly.Pending hold = OwnerAssembly.Pending.payout(built.get().transaction(), built.get().txId(),
                    pins.shardSetId(), batch.shardIndex(), built.get().claimIds());
            assembly.hold("exit:" + built.get().txId().hex(), hold);
            held.addAll(hold.spends());
            used.add(batch.shardIndex());
            relayed.add("relayed " + built.get().claimIds().size() + " on shard " + batch.shardIndex() + " in "
                    + built.get().txId() + note);
        }
        // Codex R5: a stopped shard is reported whatever else the pass did.
        if (!shards.stopped().isEmpty()) {
            relayed.add("shards " + shards.stopped() + " stopped: their mirrors miss the live root");
        }
        return String.join(", ", relayed);
    }

    /**
     * The {@code Exit} of the batch's first claims that fit: halved on a per-transaction limit, on custody that does
     * not cover the batch (Codex P1-2: free custody after holds may pay a smaller one), or on fee funding or collateral
     * that does not cover it (a smaller batch needs less fee and supplement); a single claim that alone
     * does not fit is skipped (its user can self-relay with a larger supplement, or it waits for custody) and the next
     * ones are tried. Any other build failure is thrown to the caller, which reports it.
     */
    private Optional<PayoutTxBuilder.Built> build(PayoutTxBuilder.Context context, ExitRelayer.Batch batch,
                                                  ShardMirror mirror, ExitBuilder builder) {
        List<ClaimLeafV1> claims = new ArrayList<>(batch.claims());
        int size = claims.size();
        PayoutTxBuilder.BuildException last = null;
        while (!claims.isEmpty()) {
            try {
                return Optional.of(builder.build(context, new ExitRelayer.Batch(batch.shardIndex(),
                        claims.subList(0, size)), mirror));
            } catch (PayoutTxBuilder.LimitExceeded | PayoutTxBuilder.CustodyShort | PayoutTxBuilder.FundingShort
                     doesNotFit) {
                last = doesNotFit;
                if (size == 1) {
                    claims.removeFirst();
                    size = claims.size();
                } else {
                    size = size / 2;
                }
            }
        }
        if (last != null) throw last;
        return Optional.empty();
    }

    /**
     * The shard mirror (D8h §6): confirmed inserts plus this node's pending ones on the shard, falling back to
     * confirmed only; empty when neither matches the live shard root.
     */
    private Optional<ShardMirror> mirror(VaultPins pins, int shard, ResolvedOutput shardInput,
                                         CommittedClaims.Index index) {
        Optional<Hash32> liveRoot = shardInput.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .filter(datum -> datum.shardIndex() == shard).map(GatewayDatums.ShardDatum::nullifierRoot);
        if (liveRoot.isEmpty()) return Optional.empty();
        // ADR-065 D12: an open-vault shard's mirror is the union of every lane's paid ids.
        Optional<Set<Hash32>> set = OpenVaultLanes.shardSet(pins, node.committed());
        if (set.isEmpty()) return Optional.empty();
        List<Hash32> paid = index.paid(set.get(), shard);
        LinkedHashSet<Hash32> withOwn = new LinkedHashSet<>(paid);
        withOwn.addAll(assembly.inserts(pins.shardSetId(), shard, paid, node.l1()));
        ShardMirror optimistic = ShardMirror.of(shard, withOwn);
        if (optimistic.matches(liveRoot.get())) return Optional.of(optimistic);
        ShardMirror confirmed = ShardMirror.of(shard, paid);
        return confirmed.matches(liveRoot.get()) ? Optional.of(confirmed) : Optional.empty();
    }

    private static Optional<DomainStatusV1> decodeStatus(byte[] value) {
        try {
            return Optional.of(DomainStatusV1.decode(value));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }
}
