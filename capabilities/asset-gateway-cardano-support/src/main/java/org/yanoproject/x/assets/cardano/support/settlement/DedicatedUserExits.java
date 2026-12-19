package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The user's trustless way out of a dedicated native vault (ADR-059 D8f, D8g, D9): the per-asset
 * {@code AssetVaultValidator} vaults (an ADA vault, a token vault) and their nullifier shards. Each transaction is
 * built from L1 outputs and state proofs any node (or a saved snapshot) serves, and is signed only by a fee payer and,
 * where the script requires it, the user's own key; never by an operator or a member.
 *
 * <ul>
 *   <li>{@link #exitClaim} ({@code NORMAL}, {@code EXIT}): {@code Exit} of one reserved claim, as
 *       {@link UserExits#exitClaim}.</li>
 *   <li>{@link #acceptProved} ({@code NORMAL}, {@code EXIT}): the proved {@code Accept} of credited deposits, as
 *       {@link UserExits#acceptProved}.</li>
 *   <li>{@link #balanceExit}, {@link #consolidate}, {@link #refundUncredited} and {@link #refundAbsent}
 *       ({@code EXIT}).</li>
 * </ul>
 *
 * The dedicated vault is a spend validator: every action is the lead vault input's spend redeemer (the other vault
 * inputs carry {@code Follow}), and it forbids withdrawals and certificates, so no reward account is involved.
 */
public final class DedicatedUserExits {
    static final int REFUND_ABSENT = 5;
    static final int REFUND_UNCREDITED = 6;
    static final int BALANCE_EXIT = 7;
    static final int CONSOLIDATE = 8;

    private DedicatedUserExits() {
    }

    // ------------------------------------------------------------------ exit-claim and accept-proved (both modes)

    /** {@code Exit} of one reserved claim, with the context, proofs and refusals of {@link UserExits#exitClaim}. */
    public static PayoutTxBuilder.Built exitClaim(PayoutTxBuilder.Context context, ClaimLeafV1 leaf,
                                                  ClaimStatus status, long anchorHeight, StateProof.Source proofs,
                                                  ShardMirror mirror, long l1TimeMs, TransactionEvaluator evaluator) {
        requireDedicated(context.pins());
        return UserExits.exitClaim(context, leaf, status, anchorHeight, proofs, mirror, l1TimeMs, evaluator);
    }

    /**
     * The proved {@code Accept} of unaccepted {@code CREDITED} deposits, keyed by their outpoints' {@code DepositId}:
     * under the referenced live anchor in {@code NORMAL}, under the frozen root with no anchor in {@code EXIT}
     * ({@link UserExits#acceptProved}).
     */
    public static AcceptTxBuilder.Built acceptProved(AcceptTxBuilder.Context context, List<ResolvedOutput> deposits,
                                                     StateProof.Source proofs, TransactionEvaluator evaluator) {
        requireDedicated(context.pins());
        return UserExits.acceptProved(context, deposits, proofs, evaluator);
    }

    // ------------------------------------------------------------------ balance-exit (EXIT, D8g §4)

    /**
     * {@code BalanceExit} (EXIT) of the holder's exit leaf in this vault ({@code exitKeyPrefix ‖ vaultId ‖ holderId}
     * under the frozen root), paying {@code recipient}: output 0 pays the leaf (for the ADA vault its amount in
     * lovelace), output 1 is the continuation {@code VaultContinuationV1([escapeId])} at or above the floor, and the
     * shard inserts the escape id. Signed by the leaf's holder key, {@code signerKeyHash}. {@code context.shardInput()}
     * is the shard of the escape id ({@link #balanceExitShard}). The shared payout layout always adds
     * {@code context.anchor()} as a reference input and requires it, so pass the exit-mode thread there, as for an
     * {@code EXIT}-mode {@code exitClaim}; no live anchor is referenced.
     */
    public static PayoutTxBuilder.Built balanceExit(PayoutTxBuilder.Context context, byte[] exitKeyPrefix,
                                                    byte[] holderId, byte[] signerKeyHash, byte[] recipient,
                                                    ShardMirror mirror, StateProof.Source frozenProofs,
                                                    TransactionEvaluator evaluator) {
        VaultPins pins = requireDedicated(context.pins());
        UserExits.Mode mode = UserExits.requireExit(context.exitMode(), "balance-exit");
        byte[] key = UserExits.concat(UserExits.concat(exitKeyPrefix, pins.vaultId().bytes()), holderId);
        StateProof proof = frozenProofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)).orElseThrow(() ->
                new UserExits.Refused("no proof of the account's exit leaf in vault " + pins.vaultId().hex()
                        + " at the frozen root (height " + mode.frozenHeight() + "): the account held nothing in this"
                        + " vault at the freeze, or this node cannot prove it; ask another node"));
        ExitLeafV1 leaf;
        try {
            leaf = ExitLeafV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the proved exit leaf does not decode");
        }
        if (!leaf.vaultId().equals(pins.vaultId())) {
            throw new UserExits.Refused("the proved exit leaf is of vault " + leaf.vaultId().hex());
        }
        if (!Arrays.equals(leaf.holderKeyHash(), signerKeyHash)) {
            throw new UserExits.Refused("the exit leaf's holder key is " + HexFormat.of().formatHex(
                    leaf.holderKeyHash()) + ", not the signing key " + HexFormat.of().formatHex(signerKeyHash));
        }
        if (leaf.amount().signum() == 0 && leaf.vaultLovelace().signum() == 0) {
            throw new UserExits.Refused("the exit leaf is empty: nothing to exit");
        }
        Hash32 escape = GatewayIds.escapeNullifier(pins.vaultId(), holderId);
        if (mirror.contains(escape)) {
            throw new UserExits.Refused("this balance has already exited: its escape id is on L1");
        }
        // The payout is laid out as a claim of the leaf: same recipient check (V5), continuation (V6, V7) and insert.
        ClaimLeafV1 payout = new ClaimLeafV1(escape, pins.vaultId(), ClaimKind.USER_WITHDRAWAL,
                leaf.amount().signum() == 0 ? AssetValue.EMPTY : AssetValue.single(pins.asset(), leaf.amount()),
                leaf.vaultLovelace(), recipient, 0, 0);
        int shard = PayoutTxBuilder.requireShard(List.of(payout), pins, context.shardInput());
        PlutusData action = ConstrPlutusData.of(BALANCE_EXIT, BytesPlutusData.of(holderId),
                BytesPlutusData.of(leaf.holderKeyHash()), BigIntPlutusData.of(leaf.amount()),
                BigIntPlutusData.of(leaf.vaultLovelace()), BytesPlutusData.of(recipient), proof.toPlutusData(),
                BigIntPlutusData.of(shard));
        try {
            return PayoutTxBuilder.payout(context, List.of(payout), mirror, action, List.of(leaf.holderKeyHash()),
                    evaluator);
        } catch (PayoutTxBuilder.LimitExceeded fragmented) {
            throw new UserExits.Refused("the vault's accepted custody is too fragmented for one balance exit ("
                    + fragmented.getMessage() + "): merge it first with consolidate, then retry");
        } catch (PayoutTxBuilder.CustodyShort uncovered) {
            throw new UserExits.Refused("the vault's accepted custody does not cover this balance: accept its"
                    + " CREDITED deposits first with accept-proved, then retry");
        }
    }

    /** The shard a {@code BalanceExit} of {@code holderId} inserts its escape id into. */
    public static int balanceExitShard(VaultPins pins, byte[] holderId) {
        return SettlementBatchV1.shardOf(GatewayIds.escapeNullifier(pins.vaultId(), holderId));
    }

    // ------------------------------------------------------------------ consolidate (EXIT)

    /**
     * {@code Consolidate} (EXIT): merges up to {@code maxInputs} of the vault's smallest accepted custody outputs (V10)
     * into one exact {@code VaultContinuationV1([])}, so fragmented custody can back a balance or claim exit within its
     * vault-input bound. Only the fee payer signs, and the merged value stays in the vault.
     */
    public static AcceptTxBuilder.Built consolidate(AcceptTxBuilder.Context context, List<ResolvedOutput> custody,
                                                    int maxInputs, TransactionEvaluator evaluator) {
        VaultPins pins = requireDedicated(context.pins());
        UserExits.requireExit(context.exitMode(), "consolidate");
        if (maxInputs < 2) throw new UserExits.Refused("consolidate merges at least two outputs: maxInputs >= 2");
        List<ResolvedOutput> fragments = custody.stream().filter(out -> PayoutTxBuilder.accepted(out, pins))
                .distinct().sorted(Comparator.comparing((ResolvedOutput out) -> pins.adaVault() ? BigInteger.ZERO
                        : out.quantityOf(pins.asset())).thenComparing(ResolvedOutput::lovelace)
                        .thenComparing(ResolvedOutput::outpoint)).limit(maxInputs).toList();
        if (fragments.size() < 2) {
            throw new UserExits.Refused("vault " + pins.vaultId().hex() + " has fewer than two accepted custody"
                    + " outputs: nothing to consolidate");
        }
        List<ResolvedOutput> ordered = new ArrayList<>(fragments);
        ordered.sort(Comparator.comparing(ResolvedOutput::outpoint));
        AcceptTxBuilder.Built built;
        try {
            built = AcceptTxBuilder.build(context, ordered, ConstrPlutusData.of(CONSOLIDATE), List.of(), false,
                    evaluator);
        } catch (PayoutTxBuilder.LimitExceeded tooMany) {
            throw new UserExits.Refused("merging " + ordered.size() + " outputs exceeds a transaction limit ("
                    + tooMany.getMessage() + "): pass a smaller maxInputs");
        }
        return new AcceptTxBuilder.Built(built.transaction(), built.cbor(), built.txId(), built.deposits(), List.of(),
                built.resolvedInputs(), built.fee(), List.of());
    }

    // ------------------------------------------------------------------ refunds (EXIT, D8f)

    /**
     * {@code RefundUncredited} (EXIT): the deposit's record ({@code DepositId} of its outpoint) is {@code UNCREDITED}
     * at the frozen root. Output 0 pays the deposit's exact value, foreign tokens included, to its datum's refund
     * address, signed by its refund key. {@code context.anchor()} is not referenced.
     */
    public static AcceptTxBuilder.Built refundUncredited(AcceptTxBuilder.Context context, ResolvedOutput deposit,
                                                         StateProof.Source frozenProofs,
                                                         TransactionEvaluator evaluator) {
        VaultPins pins = requireDedicated(context.pins());
        UserExits.Mode mode = UserExits.requireExit(context.exitMode(), "refund-uncredited");
        OpenVaultTxBuilder.RefundPins refund = refundPins(pins, deposit);
        Hash32 id = AcceptTxBuilder.depositId(pins, deposit.outpoint());
        byte[] key = AcceptTxBuilder.depositKey(pins, id);
        StateProof proof = frozenProofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)).orElseThrow(() ->
                new UserExits.Refused("no proof of deposit " + id.hex() + "'s record at the frozen root (height "
                        + mode.frozenHeight() + "): if the deposit was never recorded use refund-absent; otherwise"
                        + " ask another node"));
        DepositRecordV1 record;
        try {
            record = DepositRecordV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the proof of deposit " + id.hex() + " is not a deposit record");
        }
        if (!record.depositId().equals(id) || !record.vaultId().equals(pins.vaultId())) {
            throw new UserExits.Refused("the proved record is not deposit " + id.hex() + "'s");
        }
        if (record.status() != DepositRecordV1.Status.UNCREDITED) {
            throw new UserExits.Refused("deposit " + id.hex() + " is " + record.status() + " at the frozen root: it"
                    + " is custody, which leaves by accept-proved and balance-exit, not by a refund");
        }
        return refund(context, deposit, refund, id, ConstrPlutusData.of(REFUND_UNCREDITED, proof.toPlutusData()),
                evaluator);
    }

    /**
     * {@code RefundAbsent} (EXIT): {@code absence} is a node's non-membership proof of the deposit's record key at the
     * frozen root (a deposit never recorded, e.g. made after the freeze). Pays as {@link #refundUncredited}.
     */
    public static AcceptTxBuilder.Built refundAbsent(AcceptTxBuilder.Context context, ResolvedOutput deposit,
                                                     Optional<MpfNormalizedNonMembershipProof> absence,
                                                     TransactionEvaluator evaluator) {
        VaultPins pins = requireDedicated(context.pins());
        UserExits.Mode mode = UserExits.requireExit(context.exitMode(), "refund-absent");
        OpenVaultTxBuilder.RefundPins refund = refundPins(pins, deposit);
        byte[] key = depositKey(pins, deposit);
        MpfNormalizedNonMembershipProof proof = absence.orElseThrow(() -> new UserExits.Refused("no absence proof of"
                + " the deposit's record at the frozen root (height " + mode.frozenHeight() + "): the record exists"
                + " (use refund-uncredited) or this node cannot prove it"));
        if (!UserExits.provesAbsent(proof, key, mode.frozenRoot())) {
            throw new UserExits.Refused("the absence proof is not of this deposit's record key at the frozen root");
        }
        return refund(context, deposit, refund, AcceptTxBuilder.depositId(pins, deposit.outpoint()),
                ConstrPlutusData.of(REFUND_ABSENT, UserExits.absenceData(proof)), evaluator);
    }

    /** The record key {@code depositKeyPrefix ‖ DepositId(vaultId, outpoint)} of a deposit of this vault. */
    public static byte[] depositKey(VaultPins pins, ResolvedOutput deposit) {
        return AcceptTxBuilder.depositKey(pins, AcceptTxBuilder.depositId(pins, deposit.outpoint()));
    }

    /**
     * The refund pins of a deposit of this vault as the script reads them: at the exact vault address, an inline
     * {@code Constr 0} datum of exactly three fields with a 28-byte refund key, whatever the beneficiary and the value
     * hold (an uncredited mixed or malformed-beneficiary deposit goes back whole).
     */
    private static OpenVaultTxBuilder.RefundPins refundPins(VaultPins pins, ResolvedOutput deposit) {
        if (!deposit.sameAddress(pins.vaultAddress()) || deposit.inlineDatum().isEmpty()) {
            throw new UserExits.Refused("output " + deposit.outpoint() + " is not at vault " + pins.vaultId().hex()
                    + " with an inline datum: there is nothing of this vault to refund");
        }
        try {
            return OpenVaultTxBuilder.refundPins(deposit.inlineDatum().get());
        } catch (PayoutTxBuilder.BuildException malformed) {
            throw new UserExits.Refused("the deposit's datum names no refund address and key: it is not refundable");
        }
    }

    /** One deposit spent with {@code action}; output 0 its exact value at the refund address; the refund key signs. */
    private static AcceptTxBuilder.Built refund(AcceptTxBuilder.Context context, ResolvedOutput deposit,
                                                OpenVaultTxBuilder.RefundPins refund, Hash32 id, PlutusData action,
                                                TransactionEvaluator evaluator) {
        ProtocolParams pp = context.protocolParams();
        List<TransactionOutput> outputs = new ArrayList<>();
        outputs.add(PayoutTxBuilder.output(refund.refundAddress(), deposit.lovelace(), deposit.assets(), null));
        int changeIndex = outputs.size();
        outputs.add(PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO, Map.of(), null));

        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        spent.put(deposit.outpoint(), deposit);
        for (ResolvedOutput input : context.funding().inputs()) {
            if (!input.assets().isEmpty() || input.paymentCredential().map(ResolvedOutput.PaymentCredential::script)
                    .orElse(true)) {
                throw new PayoutTxBuilder.BuildException("funding inputs are key-locked and hold lovelace only");
            }
            if (spent.put(input.outpoint(), input) != null) {
                throw new PayoutTxBuilder.BuildException("funding input is also spent");
            }
        }
        List<ResolvedOutput.Outpoint> order = new ArrayList<>(spent.keySet());
        Redeemer redeemer = Redeemer.builder().tag(RedeemerTag.Spend)
                .index(BigInteger.valueOf(order.indexOf(deposit.outpoint()))).data(action)
                .exUnits(ExUnits.builder().mem(new BigInteger(pp.getMaxTxExMem()))
                        .steps(new BigInteger(pp.getMaxTxExSteps())).build()).build();
        Map<ResolvedOutput.Outpoint, ResolvedOutput> references = new TreeMap<>();
        references.put(context.exitMode().outpoint(), context.exitMode());
        context.scriptRefs().forEach(ref -> references.put(ref.outpoint(), ref));
        ResolvedOutput collateral = context.funding().inputs().stream()
                .max(Comparator.comparing(ResolvedOutput::lovelace)).orElseThrow();
        List<byte[]> signers = List.of(refund.refundKeyHash());
        TransactionBody body = TransactionBody.builder()
                .inputs(order.stream().map(PayoutTxBuilder::input).toList())
                .outputs(outputs)
                .fee(BigInteger.ZERO)
                .ttl(context.ttlSlot())
                .validityStartInterval(context.validFromSlot())
                .collateral(List.of(PayoutTxBuilder.input(collateral.outpoint())))
                .referenceInputs(new ArrayList<>(references.keySet().stream().map(PayoutTxBuilder::input).toList()))
                .requiredSigners(signers.stream().map(byte[]::clone).toList())
                .build();
        TransactionWitnessSet witnesses = new TransactionWitnessSet();
        witnesses.setRedeemers(new ArrayList<>(List.of(redeemer)));
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        Map<ResolvedOutput.Outpoint, ResolvedOutput> resolved = new LinkedHashMap<>(spent);
        resolved.putAll(references);
        // The exact value of the input (V5 of a refund), so nothing is topped up or withheld.
        BigInteger fee = PayoutTxBuilder.balance(tx, changeIndex, context.funding(), BigInteger.ZERO, collateral,
                resolved.values(), pp, evaluator, signers.size());
        byte[] cbor = PayoutTxBuilder.serialize(tx);
        return new AcceptTxBuilder.Built(tx, cbor, Hash32.ofHex(TransactionUtil.getTxHash(tx)), List.of(deposit),
                List.of(id), List.copyOf(resolved.values()), fee, signers);
    }

    private static VaultPins requireDedicated(VaultPins pins) {
        if (pins.openVault() || pins.programmable().isPresent()) {
            throw new IllegalArgumentException("not a dedicated native vault: an open-vault lane exits through"
                    + " UserExits, a CIP-113 vault through ProgrammableUserExits");
        }
        return pins;
    }
}
