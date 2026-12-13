package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SweepPaidV1;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A shard's paid-id set rebuilt from L1 alone (ADR-059 D8g §7 "shard witnesses"): the shard thread is followed from
 * the live shard output back through every spend to its bootstrap, the ids each spend inserted are read from that
 * transaction (the shard redeemer, or the vault continuation that the scripts require to list the same ids), and the
 * set is replayed forward. Every step must reproduce the root in that step's shard datum, and the bootstrap must be the
 * empty root, so the result equals the live shard root by construction: a history that leaves anything out, adds an id
 * or reorders the thread is refused, whatever source served it. No operator API is needed, and it covers every insert,
 * including the escape nullifiers of {@code BalanceExit}, which no claim record shows.
 */
public final class ShardHistory {
    /** The default bound on how many shard spends one rebuild follows. */
    public static final int DEFAULT_MAX_STEPS = 100_000;

    private ShardHistory() {
    }

    /**
     * How one shard thread output came to be, as its creating transaction shows it.
     *
     * @param previous the shard thread output that transaction spent, resolved, or empty for the bootstrap mint
     * @param inserted the ids it inserted, in order (empty for the bootstrap)
     */
    public record Creation(Optional<ResolvedOutput> previous, List<Hash32> inserted) {
        public Creation {
            Objects.requireNonNull(previous, "previous");
            inserted = List.copyOf(inserted);
        }
    }

    /** A read of L1 history: any Cardano chain indexer, the user's own node, or a test double. */
    @FunctionalInterface
    public interface L1 {
        /** The creation of {@code shardOutput}, or empty when this source cannot show it. */
        Optional<Creation> creation(ResolvedOutput shardOutput);
    }

    /**
     * A shard set verified earlier: the ids of shard thread output {@code outpoint}. A rebuild that meets this output
     * on its way back replays only from there, once the ids fold to that output's datum root; otherwise it is
     * ignored, so a stale or wrong checkpoint only costs the full walk.
     */
    public record Checkpoint(ResolvedOutput.Outpoint outpoint, Set<Hash32> ids) {
        public Checkpoint {
            Objects.requireNonNull(outpoint, "outpoint");
            ids = Set.copyOf(ids);
        }
    }

    /** {@link #rebuild(int, byte[], byte[], ResolvedOutput, L1, int, Optional)} from the bootstrap. */
    public static ShardMirror rebuild(int shard, byte[] shardPolicyId, byte[] shardAddress, ResolvedOutput live,
                                      L1 l1, int maxSteps) {
        return rebuild(shard, shardPolicyId, shardAddress, live, l1, maxSteps, Optional.empty());
    }

    /**
     * The paid-id set of shard {@code shard} whose thread output is now {@code live}, rebuilt from {@code l1}, or a
     * refusal naming the first step that does not fold.
     *
     * @param shardPolicyId the shard thread policy; each output of the thread carries its token named by the index
     * @param shardAddress  the shard script address every output of the thread sits at
     * @param maxSteps      the most spends this rebuild follows back
     * @param from          a set verified earlier; the walk stops at its output when its ids fold to that root
     */
    public static ShardMirror rebuild(int shard, byte[] shardPolicyId, byte[] shardAddress, ResolvedOutput live,
                                      L1 l1, int maxSteps, Optional<Checkpoint> from) {
        AssetId token = AssetId.of(shardPolicyId, new byte[] {(byte) shard});
        Deque<ResolvedOutput> outputs = new ArrayDeque<>();
        Deque<List<Hash32>> inserts = new ArrayDeque<>();
        ResolvedOutput current = live;
        ShardMirror base = null;
        while (true) {
            byte[] currentRoot = root(current, shard, token, shardAddress);
            if (from.isPresent() && current.outpoint().equals(from.get().outpoint())) {
                base = verified(shard, from.get(), currentRoot);
                if (base != null) break;
            }
            ResolvedOutput at = current;
            Creation creation;
            try {
                creation = l1.creation(at).orElse(null);
            } catch (RuntimeException unavailable) {
                creation = null;
            }
            if (creation == null) {
                throw new UserExits.Refused("the L1 history of shard " + shard + " is not available at " + at.outpoint()
                        + ": this source cannot show the transaction that created it");
            }
            outputs.push(at);
            inserts.push(creation.inserted());
            if (creation.previous().isEmpty()) break;
            // Every output pushed so far was made by a spend; the bootstrap is not one.
            if (outputs.size() > maxSteps) {
                throw new UserExits.Refused("shard " + shard + "'s L1 history is longer than " + maxSteps + " spends");
            }
            current = creation.previous().get();
        }
        // Replay from the checkpoint, or from the bootstrap (the empty root), then each spend's ids to that spend's
        // datum root.
        ShardMirror mirror = base != null ? base : new ShardMirror(shard);
        if (base == null) {
            ResolvedOutput bootstrap = outputs.pop();
            if (!inserts.pop().isEmpty() || !Arrays.equals(root(bootstrap, shard, token, shardAddress),
                    mirror.root())) {
                throw new UserExits.Refused("the L1 history of shard " + shard + " does not start at an empty"
                        + " bootstrap (" + bootstrap.outpoint() + ")");
            }
        }
        while (!outputs.isEmpty()) {
            ResolvedOutput step = outputs.pop();
            List<Hash32> ids = inserts.pop();
            try {
                if (ids.isEmpty()) throw new IllegalArgumentException("a shard spend inserts at least one id");
                ids.forEach(mirror::insert);
            } catch (IllegalArgumentException invalid) {
                throw new UserExits.Refused("the L1 history of shard " + shard + " is inconsistent at "
                        + step.outpoint() + ": " + invalid.getMessage());
            }
            if (!Arrays.equals(mirror.root(), root(step, shard, token, shardAddress))) {
                throw new UserExits.Refused("the L1 history of shard " + shard + " does not fold to the shard root at "
                        + step.outpoint() + ": the ids read for that spend are not the ones it inserted");
            }
        }
        return mirror;
    }

    /** The checkpoint's set when it folds to {@code root}, else null. */
    private static ShardMirror verified(int shard, Checkpoint checkpoint, byte[] root) {
        try {
            ShardMirror mirror = ShardMirror.of(shard, checkpoint.ids());
            return Arrays.equals(mirror.root(), root) ? mirror : null;
        } catch (IllegalArgumentException wrongShard) {
            return null;
        }
    }

    /** The nullifier root of a shard thread output, or a refusal when it is not one. */
    private static byte[] root(ResolvedOutput out, int shard, AssetId token, byte[] shardAddress) {
        if (!out.sameAddress(shardAddress) || !out.quantityOf(token).equals(BigInteger.ONE)) {
            throw new UserExits.Refused("output " + out.outpoint() + " is not shard " + shard + "'s thread output");
        }
        GatewayDatums.ShardDatum datum = out.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .filter(d -> d.shardIndex() == shard).orElseThrow(() -> new UserExits.Refused("output "
                        + out.outpoint() + " has no shard " + shard + " datum"));
        return datum.nullifierRoot().bytes();
    }

    // ------------------------------------------------------------------ reading the inserted ids

    /**
     * The ids a transaction inserted into the shard input {@code shardInput}, read from its shard redeemer: the Spend
     * redeemer at that input's index in the ledger's input order. Empty when {@code txCbor} does not decode or has no
     * such redeemer.
     */
    public static Optional<List<Hash32>> fromRedeemer(byte[] txCbor, ResolvedOutput.Outpoint shardInput) {
        try {
            Transaction tx = Transaction.deserialize(txCbor);
            List<TransactionInput> inputs = new ArrayList<>(tx.getBody().getInputs());
            inputs.sort(Comparator.comparing((TransactionInput in) -> in.getTransactionId().toLowerCase(Locale.ROOT))
                    .thenComparingInt(TransactionInput::getIndex));
            int index = -1;
            for (int i = 0; i < inputs.size(); i++) {
                if (inputs.get(i).getTransactionId().equalsIgnoreCase(shardInput.txIdHex())
                        && inputs.get(i).getIndex() == shardInput.index()) {
                    index = i;
                }
            }
            if (index < 0 || tx.getWitnessSet().getRedeemers() == null) return Optional.empty();
            for (Redeemer redeemer : tx.getWitnessSet().getRedeemers()) {
                if (redeemer.getTag() == RedeemerTag.Spend && redeemer.getIndex().intValue() == index) {
                    return Optional.of(GatewayPlutus.decodeShardInserts(redeemer.getData()));
                }
            }
            return Optional.empty();
        } catch (Exception undecodable) {
            return Optional.empty();
        }
    }

    /**
     * The ids a transaction inserted into shard {@code shard}, read from its vault continuations at
     * {@code vaultAddress}: every payout and {@code BalanceExit} continuation lists exactly the ids its shard spend
     * inserts ({@code LaneContinuationV1} of an open-vault lane, or {@code VaultContinuationV1} of a dedicated vault).
     * A {@code SweepExit} leaves no output at the vault address; its one id is output 0's {@code SweepPaidV1}, which
     * the script binds to the id it inserts (ADR-059 D10). Use it where the indexer serves outputs but not redeemers;
     * {@link #rebuild} checks the result either way.
     */
    public static List<Hash32> fromContinuations(List<ResolvedOutput> outputs, byte[] vaultAddress, int shard) {
        if (outputs.stream().noneMatch(out -> out.sameAddress(vaultAddress))) {
            return outputs.stream().filter(out -> out.outpoint().index() == 0).findFirst()
                    .flatMap(ResolvedOutput::inlineDatum).flatMap(SweepPaidV1::decode).map(SweepPaidV1::claimId)
                    .filter(id -> SettlementBatchV1.shardOf(id) == shard).map(List::of).orElse(List.of());
        }
        Set<Hash32> ids = new LinkedHashSet<>();
        for (ResolvedOutput out : outputs) {
            if (!out.sameAddress(vaultAddress) || out.inlineDatum().isEmpty()) continue;
            byte[] datum = out.inlineDatum().get();
            List<Hash32> listed = LaneContinuationV1.decode(datum).map(LaneContinuationV1::claimIds)
                    .orElseGet(() -> dedicated(datum));
            for (Hash32 id : listed) if (SettlementBatchV1.shardOf(id) == shard) ids.add(id);
        }
        return List.copyOf(ids);
    }

    private static List<Hash32> dedicated(byte[] datum) {
        try {
            return GatewayPlutus.decodeContinuation(PlutusData.deserialize(datum));
        } catch (Exception notAContinuation) {
            return List.of();
        }
    }
}
