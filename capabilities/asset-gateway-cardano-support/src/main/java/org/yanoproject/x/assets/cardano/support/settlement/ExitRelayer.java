package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import org.yanoproject.x.assets.contracts.ClaimEligibility;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * The permissionless exit relayer of ADR-059 D9: it pays reserved claims by proof {@code Exit}. It needs no custody key
 * and has liveness power only: the script checks every claim field against the proved leaf (V1-V3), so a relayer
 * cannot pay the wrong amount, the wrong recipient, or twice (I5-I7).
 *
 * <p>Two modes, as the exit-mode thread says:
 * <ul>
 *   <li><b>{@code NORMAL}</b> ({@link #plan}, {@link #build}): claims that are {@code EXIT_ELIGIBLE} (D7): anchored,
 *       past {@code exitDelayMs} in L1 time since their reservation, and either the anchored domain status is
 *       {@code ACTIVE} or the user claim is past its maximum age; proved, with the status leaf, under the referenced
 *       live anchor's root.</li>
 *   <li><b>{@code EXIT}</b> ({@link #planFrozen}, {@link #buildFrozen}, M4a): the user withdrawals {@code RESERVED} in
 *       the frozen root, proved against {@code ExitModeV1.frozenRoot} with no exit delay, no status check and no live
 *       anchor (D8g §4, I30). Governed claims are never paid in exit mode (I22).</li>
 * </ul>
 * In both, a claim whose nullifier the shard mirror already holds is dropped (paid by someone else, who can win that
 * race), and the claims are grouped by shard, at most {@code maxExitBatch} per transaction, oldest reservation first.
 * Submission and polling belong to the caller. Nothing here changes a claim's status (I12).
 */
public final class ExitRelayer {
    private ExitRelayer() {
    }

    /** A committed claim the relayer may consider. */
    public record Candidate(ClaimLeafV1 leaf, ClaimStatus status) {
        public Candidate {
            Objects.requireNonNull(leaf, "leaf");
            Objects.requireNonNull(status, "status");
        }
    }

    /** One Exit to build: claims of one shard, in payment order. */
    public record Batch(int shardIndex, List<ClaimLeafV1> claims) {
        public Batch {
            claims = List.copyOf(claims);
        }
    }

    /** The refusal of the normal-mode planner and builder once the exit-mode thread has left {@code NORMAL}. */
    public static final String EXIT_MODE_REFUSAL = "the exit-mode thread is not NORMAL: relay from the frozen root";

    /**
     * The eligible claims of this vault, grouped by shard and capped at {@code maxExitBatch}.
     *
     * @param exitMode       the exit-mode thread UTxO; a thread that is not {@code NORMAL} is refused (see
     *                       {@link #planFrozen})
     * @param anchorHeight   the referenced anchor's height
     * @param anchoredStatus the domain status leaf under that anchor's root (the one the Exit proves)
     * @param l1TimeMs       the L1 time of the transaction's validity lower bound
     * @param mirrors        the shard mirrors, by shard index
     */
    public static List<Batch> plan(List<Candidate> candidates, VaultPins pins, ResolvedOutput exitMode,
                                   long anchorHeight, DomainStatusV1 anchoredStatus, long l1TimeMs,
                                   IntFunction<ShardMirror> mirrors) {
        requireNormalMode(exitMode);
        Map<Integer, List<ClaimLeafV1>> byShard = new TreeMap<>();
        for (Candidate candidate : candidates) {
            ClaimLeafV1 leaf = candidate.leaf();
            if (!leaf.vaultId().equals(pins.vaultId())) continue;
            if (ClaimEligibility.view(leaf, candidate.status(), anchorHeight, anchoredStatus, l1TimeMs,
                    pins.maxPauseMs()) != ClaimEligibility.View.EXIT_ELIGIBLE) {
                continue;
            }
            int shard = SettlementBatchV1.shardOf(leaf.claimId());
            if (mirrors.apply(shard).contains(leaf.claimId())) continue; // its nullifier is on L1 already
            byShard.computeIfAbsent(shard, ignored -> new ArrayList<>()).add(leaf);
        }
        return batches(byShard, pins);
    }

    /**
     * EXIT mode (D8g §4, M4a): this vault's user withdrawals that the frozen root holds as {@code RESERVED}, grouped by
     * shard and capped at {@code maxExitBatch}. A claim qualifies when its committed status is still
     * {@code RESERVED}, it was reserved at or below the frozen height (so the frozen root holds its leaf; a claim
     * reserved after the last anchor is not in it, and its value is in the holder's exit leaf instead), it is a user
     * withdrawal (I22), and its nullifier is not in the shard mirror. No delay and no status apply (I30).
     *
     * @param exitMode the exit-mode thread UTxO; a thread that is not {@code EXIT} is refused
     * @param mirrors  the shard mirrors, by shard index
     */
    public static List<Batch> planFrozen(List<Candidate> candidates, VaultPins pins, ResolvedOutput exitMode,
                                         IntFunction<ShardMirror> mirrors) {
        UserExits.Mode mode = UserExits.requireExit(exitMode, "relaying from the frozen root");
        Map<Integer, List<ClaimLeafV1>> byShard = new TreeMap<>();
        for (Candidate candidate : candidates) {
            ClaimLeafV1 leaf = candidate.leaf();
            if (!leaf.vaultId().equals(pins.vaultId()) || candidate.status() != ClaimStatus.RESERVED
                    || leaf.kind() != ClaimKind.USER_WITHDRAWAL || leaf.reservedHeight() > mode.frozenHeight()) {
                continue;
            }
            int shard = SettlementBatchV1.shardOf(leaf.claimId());
            if (mirrors.apply(shard).contains(leaf.claimId())) continue; // its nullifier is on L1 already
            byShard.computeIfAbsent(shard, ignored -> new ArrayList<>()).add(leaf);
        }
        return batches(byShard, pins);
    }

    private static List<Batch> batches(Map<Integer, List<ClaimLeafV1>> byShard, VaultPins pins) {
        List<Batch> batches = new ArrayList<>();
        byShard.forEach((shard, leaves) -> {
            leaves.sort(Comparator.comparingLong(ClaimLeafV1::reservedAtMs).thenComparing(ClaimLeafV1::claimId));
            for (int from = 0; from < leaves.size(); from += pins.maxExitBatch()) {
                batches.add(new Batch(shard, leaves.subList(from, Math.min(leaves.size(), from + pins.maxExitBatch()))));
            }
        });
        return batches;
    }

    /**
     * Builds one {@code Exit} under the referenced live anchor ({@code NORMAL}). Every proof must be of the
     * script-computed key and carry the exact leaf bytes, or the batch is refused here rather than failing on chain.
     */
    public static PayoutTxBuilder.Built build(PayoutTxBuilder.Context context, Batch batch, StateProof.Source proofs,
                                              ShardMirror mirror, TransactionEvaluator evaluator) {
        requireNormalMode(context.exitMode());
        return exit(context, batch, proofs, mirror, evaluator);
    }

    /**
     * Builds one {@code Exit} in EXIT mode (D8g §4): each claim and the domain status leaf are proved under the frozen
     * root ({@code frozenProofs}, at exactly the frozen height and root), and no live anchor is referenced:
     * {@code context.anchor()} must be the exit-mode thread itself, which the payout references anyway. The status
     * leaf is carried because the redeemer layout is shared; the script ignores its status in exit mode (I30). Only the
     * fee payer signs: the transaction names no required signer.
     */
    public static PayoutTxBuilder.Built buildFrozen(PayoutTxBuilder.Context context, Batch batch,
                                                    StateProof.Source frozenProofs, ShardMirror mirror,
                                                    TransactionEvaluator evaluator) {
        UserExits.requireExit(context.exitMode(), "relaying from the frozen root");
        if (!context.anchor().outpoint().equals(context.exitMode().outpoint())) {
            throw new PayoutTxBuilder.BuildException("an exit-mode Exit references no live anchor: pass the exit-mode"
                    + " thread as the context's anchor");
        }
        for (ClaimLeafV1 leaf : batch.claims()) {
            if (leaf.kind() != ClaimKind.USER_WITHDRAWAL) {
                throw new PayoutTxBuilder.BuildException("claim " + leaf.claimId() + " is a " + leaf.kind()
                        + " claim: governed claims are never paid in exit mode (I22)");
            }
        }
        return exit(context, batch, frozenProofs, mirror, evaluator);
    }

    private static PayoutTxBuilder.Built exit(PayoutTxBuilder.Context context, Batch batch, StateProof.Source proofs,
                                              ShardMirror mirror, TransactionEvaluator evaluator) {
        VaultPins pins = context.pins();
        List<StateProof> claimProofs = new ArrayList<>();
        for (ClaimLeafV1 leaf : batch.claims()) {
            byte[] key = concat(pins.claimKeyPrefix(), leaf.claimId().bytes());
            StateProof proof = proofs.inclusion(key)
                    .orElseThrow(() -> new PayoutTxBuilder.BuildException("no proof for claim " + leaf.claimId()));
            if (!Arrays.equals(proof.key(), key) || !Arrays.equals(proof.value(), leaf.encode())) {
                throw new PayoutTxBuilder.BuildException("the proof of claim " + leaf.claimId()
                        + " is not of its committed leaf");
            }
            claimProofs.add(proof);
        }
        StateProof status = proofs.inclusion(pins.domainStatusKey())
                .filter(proof -> Arrays.equals(proof.key(), pins.domainStatusKey()))
                .orElseThrow(() -> new PayoutTxBuilder.BuildException("no proof of the domain status leaf"));
        return PayoutTxBuilder.exit(context, batch.claims(), claimProofs, status, mirror, evaluator);
    }

    /** Refuses unless the exit-mode thread's datum is {@code NORMAL}. */
    static void requireNormalMode(ResolvedOutput exitMode) {
        boolean normal = exitMode != null && exitMode.inlineDatum().map(datum -> {
            try {
                return GatewayPlutus.isNormalMode(PlutusData.deserialize(datum));
            } catch (Exception malformed) {
                return false;
            }
        }).orElse(false);
        if (!normal) throw new PayoutTxBuilder.BuildException(EXIT_MODE_REFUSAL);
    }

    /** The ids of a batch, for journaling. */
    public static List<Hash32> ids(Batch batch) {
        return batch.claims().stream().map(ClaimLeafV1::claimId).toList();
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
