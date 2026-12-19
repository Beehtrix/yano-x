package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimEligibility;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;
import org.yanoproject.x.proofs.MpfNormalizedProof;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The user's trustless way out of the open vault (ADR-059 D9, ADR-065 D16): the transactions a user builds and
 * submits alone, with no operator and no member signature. Each one is built from L1 outputs and from state proofs
 * that any node can serve: the scripts check every proof against the referenced anchor's root ({@code NORMAL}) or the
 * exit-mode thread's frozen root ({@code EXIT}), so the node that served them need not be trusted.
 *
 * <ul>
 *   <li>{@link #exitClaim}: the permissionless lane {@code Exit} of one reserved claim. In {@code NORMAL} the claim
 *       must be anchored, the anchored exit delay must have elapsed, and the anchored domain status must be
 *       {@code ACTIVE} (or the claim past its maximum pause). In {@code EXIT} a user claim is proved under the frozen
 *       root, with no delay.</li>
 *   <li>{@link #balanceExit} ({@code EXIT}): the holder's whole exit leaf of one lane, proved under the frozen root,
 *       signed by the leaf's holder key.</li>
 *   <li>{@link #refundUncredited} and {@link #refundAbsent} ({@code EXIT}): an open-vault deposit whose record is
 *       {@code UNCREDITED}, or absent, at the frozen root goes back to its datum's refund address, signed by its
 *       refund key.</li>
 * </ul>
 *
 * Every method checks its preconditions first and refuses with {@link Refused} and a plain reason (wrong mode, delay
 * not elapsed, proof not available, already paid). Only then does it build the transaction, and the builders
 * evaluate every script before returning, so a refusal or a failed evaluation never reaches L1.
 */
public final class UserExits {
    private UserExits() {
    }

    /** A precondition of the user's exit is not met; nothing was built. */
    public static final class Refused extends PayoutTxBuilder.BuildException {
        public Refused(String message) {
            super(message);
        }
    }

    /**
     * The domain's exit-mode thread: {@code NORMAL}, or {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)}.
     *
     * @param exit whether the thread is {@code EXIT}
     */
    public record Mode(boolean exit, byte[] frozenRoot, long frozenHeight, long frozenAtMs) {
        public Mode {
            frozenRoot = frozenRoot.clone();
        }

        @Override
        public byte[] frozenRoot() {
            return frozenRoot.clone();
        }
    }

    /**
     * Decodes the exit-mode thread's datum: {@code NORMAL}, or {@code EXIT} by the strict decoder the observer and
     * the reconciliation share ({@link ExitModeDatums#decodeExit}); refuses anything else. The caller must pass the
     * authenticated thread output: the one output at the pinned exit-mode address carrying the pinned thread token.
     * (A forged look-alike would only make the built transaction fail on chain, which checks the referenced thread.)
     */
    public static Mode mode(ResolvedOutput exitModeThread) {
        byte[] datum = exitModeThread.inlineDatum().orElseThrow(() ->
                new Refused("the exit-mode thread has no inline datum"));
        Optional<ExitModeDatums.Exit> exit = ExitModeDatums.decodeExit(datum);
        if (exit.isPresent()) {
            return new Mode(true, exit.get().frozenRoot().bytes(), exit.get().frozenHeight(), exit.get().frozenAtMs());
        }
        boolean normal;
        try {
            normal = GatewayPlutus.isNormalMode(PlutusData.deserialize(datum));
        } catch (Exception malformed) {
            normal = false;
        }
        if (!normal) throw new Refused("the exit-mode thread's datum is neither NORMAL nor a well-formed EXIT");
        return new Mode(false, new byte[0], 0, 0);
    }

    /**
     * The proofs a user exit in {@code EXIT} needs: the node's proofs at exactly the frozen height and root (any node;
     * a proof of another root is dropped here and would fail on chain anyway).
     */
    public static StateProof.Source frozenProofs(Mode mode, NodeStateProofs.AtHeight node) {
        if (!mode.exit()) throw new Refused("the domain is not in exit mode: there is no frozen root");
        return NodeStateProofs.at(mode.frozenHeight(), mode.frozenRoot(), node);
    }

    // ------------------------------------------------------------------ exit-claim

    /**
     * The permissionless {@code Exit} of one reserved lane claim, paying its recipient.
     *
     * <p>{@code NORMAL}: {@code context.anchor()} is the live pinned anchor at {@code anchorHeight} and {@code proofs}
     * serve its root; the claim must be anchored ({@code reservedHeight <= anchorHeight}), matured
     * ({@code reservedAtMs + exitDelayMs <= l1TimeMs}, the delay of the anchored status leaf) and the anchored domain
     * status {@code ACTIVE} unless the claim is past its maximum pause. {@code EXIT}: {@code proofs} serve the frozen
     * root ({@link #frozenProofs}), only a user withdrawal is payable, and no delay applies; pass the exit-mode
     * thread as {@code context.anchor()}.
     *
     * @param status   the claim's committed status as a node reports it (a {@code PAID} claim is refused)
     * @param l1TimeMs the L1 time of the transaction's validity lower bound
     */
    public static PayoutTxBuilder.Built exitClaim(PayoutTxBuilder.Context context, ClaimLeafV1 leaf,
                                                  ClaimStatus status, long anchorHeight, StateProof.Source proofs,
                                                  ShardMirror mirror, long l1TimeMs, TransactionEvaluator evaluator) {
        if (context.pins().programmable().isPresent()) {
            throw new IllegalArgumentException("a CIP-113 vault exits through ProgrammableUserExits");
        }
        ExitProofs proved = exitClaimProofs(context.pins(), mode(context.exitMode()), leaf, status, anchorHeight,
                proofs, mirror, l1TimeMs);
        // The vault inputs are the smallest set covering the claim, largest first, up to the context's bound; the
        // transaction's evaluated budget and size decide whether they fit.
        try {
            return PayoutTxBuilder.exit(context, List.of(leaf), List.of(proved.claim()), proved.status(), mirror,
                    evaluator);
        } catch (PayoutTxBuilder.LimitExceeded tooLarge) {
            throw new Refused("the claim needs more vault custody inputs than one transaction can carry ("
                    + tooLarge.getMessage() + "); in exit mode, merge the custody first with consolidate");
        } catch (PayoutTxBuilder.CustodyShort uncovered) {
            throw new Refused("the vault's accepted custody does not cover this claim: accept its CREDITED deposits"
                    + " first with accept-proved (permissionless), then retry");
        }
    }

    /** The proofs an {@code Exit} of one claim carries once every precondition passed. */
    record ExitProofs(StateProof claim, StateProof status) {
    }

    /**
     * The preconditions of the {@code Exit} of one claim, the same for every custody kind (see {@link #exitClaim}),
     * and the proofs its redeemer carries: the claim's leaf and the domain status leaf under the proved root.
     */
    static ExitProofs exitClaimProofs(VaultPins pins, Mode mode, ClaimLeafV1 leaf, ClaimStatus status,
                                      long anchorHeight, StateProof.Source proofs, ShardMirror mirror,
                                      long l1TimeMs) {
        String claim = "claim " + leaf.claimId().hex();
        if (!leaf.vaultId().equals(pins.vaultId())) {
            throw new Refused(claim + " belongs to vault " + leaf.vaultId().hex() + ", not " + pins.vaultId().hex());
        }
        if (status != ClaimStatus.RESERVED) {
            throw new Refused(claim + " is " + status + ": nothing is left to exit");
        }
        int shard = SettlementBatchV1.shardOf(leaf.claimId());
        if (mirror.shardIndex() != shard) throw new Refused(claim + " routes to shard " + shard);
        if (mirror.contains(leaf.claimId())) {
            throw new Refused(claim + " is already paid on L1: its nullifier is in shard " + shard);
        }
        byte[] key = concat(pins.claimKeyPrefix(), leaf.claimId().bytes());
        StateProof proof = proofs.inclusion(key)
                .filter(p -> Arrays.equals(p.key(), key) && Arrays.equals(p.value(), leaf.encode()))
                .orElseThrow(() -> new Refused("no proof of " + claim + "'s leaf at the "
                        + (mode.exit() ? "frozen root (height " + mode.frozenHeight() + ")" : "anchored root (height "
                        + anchorHeight + ")") + " from this node; ask another node"));
        StateProof statusProof = proofs.inclusion(pins.domainStatusKey())
                .filter(p -> Arrays.equals(p.key(), pins.domainStatusKey()))
                .orElseThrow(() -> new Refused("no proof of the domain status leaf at that root from this node"));
        if (mode.exit()) {
            if (leaf.kind() != ClaimKind.USER_WITHDRAWAL) {
                throw new Refused(claim + " is a " + leaf.kind() + " claim: in exit mode only user withdrawals exit");
            }
        } else {
            DomainStatusV1 anchored;
            try {
                anchored = DomainStatusV1.decode(statusProof.value());
            } catch (RuntimeException malformed) {
                throw new Refused("the anchored domain status leaf does not decode");
            }
            if (leaf.reservedHeight() > anchorHeight) {
                throw new Refused(claim + " is not anchored yet: reserved at height " + leaf.reservedHeight()
                        + ", the live anchor is at height " + anchorHeight + "; retry after the next anchor");
            }
            long matured = saturatedAdd(leaf.reservedAtMs(), anchored.exitDelayMs());
            if (matured > l1TimeMs) {
                throw new Refused("the exit delay of " + claim + " has not elapsed: reserved at "
                        + Instant.ofEpochMilli(leaf.reservedAtMs()) + " with an exit delay of "
                        + anchored.exitDelayMs() / 60_000 + " minutes, it can exit from "
                        + Instant.ofEpochMilli(matured));
            }
            if (ClaimEligibility.view(leaf, status, anchorHeight, anchored, l1TimeMs, pins.maxPauseMs())
                    != ClaimEligibility.View.EXIT_ELIGIBLE) {
                throw new Refused(claim + " is not exit eligible: the anchored domain status is " + anchored.status()
                        + (leaf.kind() == ClaimKind.USER_WITHDRAWAL ? "; a user claim becomes eligible anyway from "
                        + Instant.ofEpochMilli(saturatedAdd(matured, pins.maxPauseMs())) : ""));
            }
        }
        return new ExitProofs(proof, statusProof);
    }

    // ------------------------------------------------------------------ balance-exit

    /**
     * {@code BalanceExit} (EXIT) of the holder's exit leaf of {@code lane}, read from its proof under the frozen root,
     * paying {@code recipient}. The leaf's holder key must be {@code signerKeyHash}, the key that signs.
     */
    public static OpenVaultTxBuilder.Built balanceExit(OpenVaultTxBuilder.Context context, AssetId lane,
                                                       byte[] holderId, byte[] signerKeyHash, byte[] recipient,
                                                       List<ResolvedOutput> custody, ResolvedOutput shardInput,
                                                       ShardMirror mirror, StateProof.Source frozenProofs,
                                                       int maxVaultInputs, TransactionEvaluator evaluator) {
        Mode mode = requireExit(context.exitMode(), "balance-exit");
        VaultPins pins = context.pins().lane(lane);
        byte[] key = concat(concat(context.pins().exitKeyPrefix(), pins.vaultId().bytes()), holderId);
        StateProof proof = frozenProofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)).orElseThrow(() ->
                new Refused("no proof of the account's exit leaf in lane " + pins.vaultId().hex()
                        + " at the frozen root (height " + mode.frozenHeight() + "): the account held nothing in this"
                        + " lane at the freeze, or this node cannot prove it; ask another node"));
        ExitLeafV1 leaf;
        try {
            leaf = ExitLeafV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new Refused("the proved exit leaf does not decode");
        }
        if (!Arrays.equals(leaf.holderKeyHash(), signerKeyHash)) {
            throw new Refused("the exit leaf's holder key is " + HexFormat.of().formatHex(leaf.holderKeyHash())
                    + ", not the signing key " + HexFormat.of().formatHex(signerKeyHash));
        }
        if (leaf.amount().signum() == 0 && leaf.vaultLovelace().signum() == 0) {
            throw new Refused("the exit leaf is empty: nothing to exit");
        }
        if (mirror.contains(org.yanoproject.x.assets.contracts.GatewayIds.escapeNullifier(pins.vaultId(), holderId))) {
            throw new Refused("this balance has already exited: its escape nullifier is on L1");
        }
        try {
            return OpenVaultTxBuilder.balanceExit(context, lane, new OpenVaultTxBuilder.ExitLeaf(holderId, leaf,
                    recipient), custody, shardInput, mirror, frozenProofs, maxVaultInputs, evaluator);
        } catch (PayoutTxBuilder.LimitExceeded fragmented) {
            throw new Refused("the lane's accepted custody is too fragmented for one balance exit ("
                    + fragmented.getMessage() + "): merge it first with consolidate (permissionless in exit mode),"
                    + " then retry");
        } catch (PayoutTxBuilder.CustodyShort uncovered) {
            throw new Refused("the lane's accepted custody does not cover this balance: accept its CREDITED deposits"
                    + " first with accept-proved (permissionless), then retry");
        }
    }

    /**
     * {@code Consolidate} (EXIT, ADR-059 D8g §4, ADR-065 D16): merges up to {@code maxInputs} of the lane's smallest
     * accepted custody outputs into one continuation, so a balance exit or claim exit is not blocked by fragmented
     * custody. Permissionless: only the fee payer signs, and the merged value stays in the lane.
     */
    public static OpenVaultTxBuilder.Built consolidate(OpenVaultTxBuilder.Context context, AssetId lane,
                                                       List<ResolvedOutput> custody, int maxInputs,
                                                       TransactionEvaluator evaluator) {
        requireExit(context.exitMode(), "consolidate");
        if (maxInputs < 2) throw new Refused("consolidate merges at least two outputs: maxInputs must be 2 or more");
        VaultPins pins = context.pins().lane(lane);
        List<ResolvedOutput> fragments = custody.stream().filter(out -> PayoutTxBuilder.accepted(out, pins))
                .sorted(Comparator.comparing((ResolvedOutput out) -> out.quantityOf(lane))
                        .thenComparing(ResolvedOutput::lovelace).thenComparing(ResolvedOutput::outpoint))
                .limit(maxInputs).toList();
        if (fragments.size() < 2) {
            throw new Refused("lane " + pins.vaultId().hex() + " has fewer than two accepted custody outputs: nothing"
                    + " to consolidate");
        }
        try {
            return OpenVaultTxBuilder.consolidate(context, lane, fragments, evaluator);
        } catch (PayoutTxBuilder.LimitExceeded tooMany) {
            throw new Refused("merging " + fragments.size() + " outputs exceeds a transaction limit ("
                    + tooMany.getMessage() + "): pass a smaller maxInputs");
        }
    }

    /** The shard a {@code BalanceExit} of {@code holderId} in {@code lane} inserts its escape nullifier into. */
    public static int balanceExitShard(OpenVaultPins pins, AssetId lane, byte[] holderId) {
        return SettlementBatchV1.shardOf(org.yanoproject.x.assets.contracts.GatewayIds.escapeNullifier(
                pins.laneId(lane), holderId));
    }

    // ------------------------------------------------------------------ accept-proved

    /**
     * The permissionless proved {@code Accept} (ADR-059 D8f) of {@code deposits}, unaccepted deposits of the lane of
     * {@code context.pins()} whose records are {@code CREDITED}: it turns them into accepted custody, so a
     * {@code BalanceExit} or {@code Exit} of that lane is not short of custody while the operators are offline. In
     * {@code EXIT} the records are proved under the frozen root ({@link #frozenProofs}) and no anchor is referenced
     * ({@code context.anchor()} null); in {@code NORMAL} under the referenced anchor's root. It needs no signature but
     * the fee payer's and pays nobody: the deposits merge into one lane continuation.
     */
    public static AcceptTxBuilder.Built acceptProved(AcceptTxBuilder.Context context, List<ResolvedOutput> deposits,
                                                     StateProof.Source proofs, TransactionEvaluator evaluator) {
        Mode mode = mode(context.exitMode());
        VaultPins pins = context.pins();
        if (deposits.isEmpty()) throw new Refused("accept-proved needs at least one deposit");
        if (deposits.size() > AcceptTxBuilder.MAX_PROVED) {
            throw new Refused("a proved Accept merges at most " + AcceptTxBuilder.MAX_PROVED + " deposits");
        }
        if (mode.exit() == (context.anchor() != null)) {
            throw new Refused(mode.exit() ? "in exit mode a proved Accept proves under the frozen root and references"
                    + " no anchor" : "before exit mode a proved Accept proves under the referenced live anchor");
        }
        for (ResolvedOutput deposit : deposits) {
            if (!AcceptTxBuilder.depositShaped(deposit, pins)) {
                throw new Refused("output " + deposit.outpoint() + " is not an unaccepted deposit of vault "
                        + pins.vaultId().hex());
            }
            Hash32 depositId = AcceptTxBuilder.depositId(pins, deposit.outpoint());
            byte[] key = AcceptTxBuilder.depositKey(pins, depositId);
            if (proofs.inclusion(key).isEmpty()) {
                throw new Refused("no proof of deposit " + depositId.hex() + "'s record at the "
                        + (mode.exit() ? "frozen root (height " + mode.frozenHeight() + ")" : "anchored root")
                        + ": it was never credited (refund it instead), or this source cannot prove it; ask another"
                        + " node or use a snapshot");
            }
        }
        return AcceptTxBuilder.proved(context, deposits, proofs, evaluator);
    }

    // ------------------------------------------------------------------ refunds in exit mode

    /** {@code RefundUncredited} (EXIT): the deposit's record is {@code UNCREDITED} at the frozen root. */
    public static OpenVaultTxBuilder.Built refundUncredited(OpenVaultTxBuilder.Context context, ResolvedOutput deposit,
                                                            StateProof.Source frozenProofs,
                                                            TransactionEvaluator evaluator) {
        Mode mode = requireExit(context.exitMode(), "refund-uncredited");
        byte[] key = OpenVaultTxBuilder.depositKey(context.pins(), deposit);
        if (frozenProofs.inclusion(key).isEmpty()) {
            throw new Refused("no proof of the deposit's record at the frozen root (height " + mode.frozenHeight()
                    + "): if the deposit was never recorded use refund-absent; otherwise ask another node");
        }
        return OpenVaultTxBuilder.refundUncredited(context, deposit, frozenProofs, evaluator);
    }

    /**
     * {@code RefundAbsent} (EXIT): {@code absence} is the node's non-membership proof of the deposit's record key; it
     * must be of that key and of the frozen root.
     */
    public static OpenVaultTxBuilder.Built refundAbsent(OpenVaultTxBuilder.Context context, ResolvedOutput deposit,
                                                        Optional<MpfNormalizedNonMembershipProof> absence,
                                                        TransactionEvaluator evaluator) {
        Mode mode = requireExit(context.exitMode(), "refund-absent");
        byte[] key = OpenVaultTxBuilder.depositKey(context.pins(), deposit);
        MpfNormalizedNonMembershipProof proof = absence.orElseThrow(() -> new Refused("no absence proof of the"
                + " deposit's record at the frozen root (height " + mode.frozenHeight() + "): the record exists (use"
                + " refund-uncredited) or this node cannot prove it"));
        if (!provesAbsent(proof, key, mode.frozenRoot())) {
            throw new Refused("the absence proof is not of this deposit's record key at the frozen root");
        }
        return OpenVaultTxBuilder.refundAbsent(context, deposit, absenceData(proof), evaluator);
    }

    /** True when {@code proof} proves {@code key} absent under {@code root}. */
    public static boolean provesAbsent(MpfNormalizedNonMembershipProof proof, byte[] key, byte[] root) {
        try {
            return Arrays.equals(proof.key(), key) && Arrays.equals(proof.stateRoot(), root) && proof.verify();
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /**
     * True when the raw Shelley address {@code recipient} pays the key {@code keyHash} on {@code networkId}: its payment
     * credential is that key, whatever its stake part. A claim found this way is paid to its exact proved recipient.
     */
    public static boolean paysKey(byte[] recipient, byte[] keyHash, int networkId) {
        return recipient != null && recipient.length >= 29 && (recipient[0] & 0x0f) == networkId
                && ResolvedOutput.paymentCredential(recipient)
                .filter(credential -> !credential.script() && Arrays.equals(credential.hash(), keyHash)).isPresent();
    }

    /** {@code AbsenceProof} as the scripts read it: the seven-field layout of the on-chain verifier. */
    public static PlutusData absenceData(MpfNormalizedNonMembershipProof proof) {
        List<PlutusData> folds = new ArrayList<>();
        for (MpfNormalizedProof.FoldStep step : proof.folds()) {
            folds.add(new StateProof.Fold(step.cursor(), step.prefix(), step.nibble(), step.neighbors(),
                    step.branchValueHash()).toPlutusData());
        }
        return ConstrPlutusData.of(0, BytesPlutusData.of(proof.key()), BytesPlutusData.of(new byte[0]),
                BytesPlutusData.of(proof.conflictingLeafSuffix()), GatewayPlutus.list(folds),
                BigIntPlutusData.of(BigInteger.valueOf(proof.terminalCursor())),
                BytesPlutusData.of(proof.conflictingKeyHash()), BytesPlutusData.of(proof.conflictingValueHash()));
    }

    // ------------------------------------------------------------------ helpers

    static Mode requireExit(ResolvedOutput exitModeThread, String action) {
        Mode mode = mode(exitModeThread);
        if (!mode.exit()) {
            throw new Refused(action + " runs only after the domain entered exit mode, and the exit-mode thread is"
                    + " NORMAL: withdraw, exit-claim a matured claim, or refund-released a released deposit instead");
        }
        return mode;
    }

    /** The deposit id a refund would use, {@code DepositId(laneOf(value), outpoint)} (V20). */
    public static Hash32 depositId(OpenVaultPins pins, ResolvedOutput deposit) {
        return OpenVaultTxBuilder.depositId(pins, deposit);
    }

    static long saturatedAdd(long left, long right) {
        long sum = left + right;
        return ((left ^ sum) & (right ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
