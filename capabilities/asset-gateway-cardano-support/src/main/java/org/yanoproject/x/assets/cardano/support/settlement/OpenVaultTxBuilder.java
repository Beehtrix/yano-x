package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.Withdrawal;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.VaultOutputShape;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Builds the ADR-065 open vault's own transactions besides {@code Settle}, {@code Exit} ({@link PayoutTxBuilder}) and
 * {@code Accept} ({@link AcceptTxBuilder}), as pure functions of resolved L1 outputs, committed proofs and protocol
 * parameters:
 * <ul>
 *   <li>{@link #refundReleased} ({@code NORMAL}, V22): a released deposit back to its refund address, proved
 *       {@code UNCREDITED(RELEASED)} under the referenced anchor's root;</li>
 *   <li>{@link #refundUncredited} and {@link #refundAbsent} ({@code EXIT}): a deposit proved {@code UNCREDITED}, or
 *       absent, under the frozen root;</li>
 *   <li>{@link #consolidate} ({@code EXIT}): accepted custody of one lane merged into one continuation;</li>
 *   <li>{@link #balanceExit} ({@code EXIT}, D16): one holder's exit leaf of one lane, with its escape nullifier.</li>
 * </ul>
 *
 * <p>Every refund and sweep takes its id from the spent value, {@code laneOf(value)}, never from a request (V20). The
 * {@code EXIT}-only actions are delegated (D14): the lead open-vault input carries the action, every other one
 * {@code Follow}, and the transaction's one withdrawal is the exit delegate {@code e}'s, of its whole live reward
 * balance (the caller's {@code delegateRewardBalance}), with the reward redeemer
 * {@code DelegatedActionV1(openVaultScriptHash, action)}. Merges and refunds keep the native assets exactly and add
 * lovelace from the funding inputs when today's min-UTxO needs more than the vault inputs hold, never taking any (V25).
 * Fees, collateral and supplements come from the caller's key-locked funding inputs. The returned transaction is
 * unsigned: a refund needs the deposit's {@code refundKeyHash}, a {@code BalanceExit} the holder's key.
 */
public final class OpenVaultTxBuilder {
    private OpenVaultTxBuilder() {
    }

    /**
     * The L1 context of one open-vault transaction.
     *
     * @param exitMode              the exit-mode thread UTxO (reference input; V11)
     * @param anchor                the live, pinned anchor UTxO, which {@code RefundReleased} proves under
     * @param scriptRefs            the outputs carrying the open vault's, {@code e}'s and the shard's reference scripts
     * @param delegateRewardBalance {@code e}'s live reward balance, withdrawn whole by a delegated action (D14)
     */
    public record Context(OpenVaultPins pins, ResolvedOutput exitMode, Optional<ResolvedOutput> anchor,
                          List<ResolvedOutput> scriptRefs, PayoutTxBuilder.Funding funding, long validFromSlot,
                          long ttlSlot, ProtocolParams protocolParams, BigInteger delegateRewardBalance) {
        public Context {
            Objects.requireNonNull(pins, "pins");
            Objects.requireNonNull(exitMode, "exit mode");
            Objects.requireNonNull(anchor, "anchor");
            scriptRefs = List.copyOf(scriptRefs);
            Objects.requireNonNull(funding, "funding");
            Objects.requireNonNull(protocolParams, "protocol params");
            if (delegateRewardBalance == null || delegateRewardBalance.signum() < 0) {
                throw new IllegalArgumentException("a reward balance is never negative");
            }
            if (validFromSlot < 0 || ttlSlot <= validFromSlot) throw new IllegalArgumentException("validity");
        }
    }

    /** A built, unsigned open-vault transaction. */
    public record Built(Transaction transaction, byte[] cbor, Hash32 txId, List<ResolvedOutput> resolvedInputs,
                       BigInteger fee, List<byte[]> requiredSigners, Optional<Hash32> inserted, int shardIndex,
                       Optional<ShardMirror.Plan> shardPlan) {
        public Built {
            cbor = cbor.clone();
            resolvedInputs = List.copyOf(resolvedInputs);
            requiredSigners = List.copyOf(requiredSigners);
        }

        @Override
        public byte[] cbor() {
            return cbor.clone();
        }

        Built withPlan(ShardMirror.Plan plan) {
            return new Built(transaction, cbor, txId, resolvedInputs, fee, requiredSigners, inserted, shardIndex,
                    Optional.of(plan));
        }
    }

    // ------------------------------------------------------------------ refunds (V20, V22, V25)

    /** {@code RefundReleased} (NORMAL, V22): {@code proofs} serves the record under the referenced anchor's root. */
    public static Built refundReleased(Context context, ResolvedOutput deposit, StateProof.Source proofs,
                                       TransactionEvaluator evaluator) {
        requireMode(context.exitMode(), false);
        ResolvedOutput anchor = context.anchor().orElseThrow(() ->
                new PayoutTxBuilder.BuildException("RefundReleased proves under the referenced anchor"));
        StateProof proof = recordProof(context.pins(), deposit, proofs, true);
        return refund(context, deposit, OpenVaultPlutus.refundReleased(proof), false, List.of(anchor), evaluator);
    }

    /** {@code RefundUncredited} (EXIT): the record is {@code UNCREDITED} under the frozen root. */
    public static Built refundUncredited(Context context, ResolvedOutput deposit, StateProof.Source frozenProofs,
                                         TransactionEvaluator evaluator) {
        requireMode(context.exitMode(), true);
        StateProof proof = recordProof(context.pins(), deposit, frozenProofs, false);
        return refund(context, deposit, OpenVaultPlutus.refundUncredited(proof), true, List.of(), evaluator);
    }

    /** {@code RefundAbsent} (EXIT): the deposit's record is absent under the frozen root ({@code absenceProof}). */
    public static Built refundAbsent(Context context, ResolvedOutput deposit, PlutusData absenceProof,
                                     TransactionEvaluator evaluator) {
        requireMode(context.exitMode(), true);
        return refund(context, deposit, OpenVaultPlutus.refundAbsent(absenceProof), true, List.of(), evaluator);
    }

    /** V20: the deposit's id from its value, {@code DepositId(laneOf(value), outpoint)}. */
    public static Hash32 depositId(OpenVaultPins pins, ResolvedOutput deposit) {
        return GatewayIds.depositId(pins.laneOf(deposit.assets()), deposit.outpoint().txId(),
                deposit.outpoint().index());
    }

    /** {@code depositKeyPrefix ‖ DepositId} of {@code deposit}. */
    public static byte[] depositKey(OpenVaultPins pins, ResolvedOutput deposit) {
        return concat(pins.depositKeyPrefix(), depositId(pins, deposit).bytes());
    }

    private static StateProof recordProof(OpenVaultPins pins, ResolvedOutput deposit, StateProof.Source proofs,
                                          boolean released) {
        Hash32 depositId = depositId(pins, deposit);
        byte[] key = depositKey(pins, deposit);
        StateProof proof = proofs.inclusion(key).orElseThrow(() ->
                new PayoutTxBuilder.BuildException("no proof for deposit " + depositId));
        DepositRecordV1 record;
        try {
            record = DepositRecordV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new PayoutTxBuilder.BuildException("the proof of deposit " + depositId + " is not a record");
        }
        boolean matches = Arrays.equals(proof.key(), key) && record.depositId().equals(depositId)
                && record.txId().equals(deposit.outpoint().txId())
                && record.outputIndex() == deposit.outpoint().index()
                && record.status() == DepositRecordV1.Status.UNCREDITED
                && (!released || record.reason() == DepositAdmission.Reason.RELEASED);
        if (!matches) {
            throw new PayoutTxBuilder.BuildException("the proof of deposit " + depositId + " is not of its "
                    + (released ? "UNCREDITED(RELEASED)" : "UNCREDITED") + " record");
        }
        return proof;
    }

    private static Built refund(Context context, ResolvedOutput deposit, PlutusData action, boolean delegated,
                                List<ResolvedOutput> references, TransactionEvaluator evaluator) {
        OpenVaultPins pins = context.pins();
        if (!deposit.sameAddress(pins.address()) || deposit.inlineDatum().isEmpty()
                || VaultOutputShape.classifyOpen(deposit.inlineDatum().get()) != VaultOutputShape.DEPOSIT) {
            throw new PayoutTxBuilder.BuildException("a refund spends one deposit-shaped open-vault output");
        }
        RefundPins datum = refundPins(deposit.inlineDatum().get());
        TransactionOutput refund = PayoutTxBuilder.output(datum.refundAddress(), deposit.lovelace(),
                deposit.assets(), null);
        // V25: exactly the input's native assets and at least its lovelace; the shortfall comes from the funding.
        BigInteger supplement = PayoutTxBuilder.coveredMinAda(refund, context.protocolParams())
                .subtract(deposit.lovelace());
        List<TransactionOutput> outputs = new ArrayList<>();
        outputs.add(refund);
        return assemble(context, List.of(deposit), action, delegated, null, null, outputs, supplement,
                List.of(datum.refundKeyHash()), references, Optional.empty(), -1, evaluator);
    }

    /** The refund pins of a deposit datum: where a refund pays and whose key signs it. */
    public record RefundPins(byte[] refundAddress, byte[] refundKeyHash) {
        public RefundPins {
            refundAddress = refundAddress.clone();
            refundKeyHash = refundKeyHash.clone();
        }

        @Override
        public byte[] refundAddress() {
            return refundAddress.clone();
        }

        @Override
        public byte[] refundKeyHash() {
            return refundKeyHash.clone();
        }
    }

    /**
     * The refund address and refund key of a deposit datum, read positionally as the scripts read them:
     * {@code Constr 0} of exactly three fields, the second the refund address and the third a 28-byte key hash. The
     * beneficiary (the first field) is not required to be well formed (ADR-065 r8 D7: a deposit recorded
     * {@code DATUM_MALFORMED} only for its beneficiary is refundable in {@code EXIT} to its own refund address).
     */
    public static RefundPins refundPins(byte[] datum) {
        try {
            List<PlutusData> fields = GatewayPlutus.constr(PlutusData.deserialize(datum), 0, 3).getData()
                    .getPlutusDataList();
            byte[] address = GatewayPlutus.bytes(fields.get(1));
            byte[] key = GatewayPlutus.bytes(fields.get(2));
            if (address.length == 0 || key.length != 28) throw new IllegalArgumentException("refund pins");
            return new RefundPins(address, key);
        } catch (Exception malformed) {
            throw new PayoutTxBuilder.BuildException("the deposit's datum names no refund address and key");
        }
    }

    // ------------------------------------------------------------------ Consolidate (EXIT)

    /** {@code Consolidate(lane)}: two or more accepted custody outputs of one lane merge into one continuation. */
    public static Built consolidate(Context context, AssetId lane, List<ResolvedOutput> custody,
                                    TransactionEvaluator evaluator) {
        requireMode(context.exitMode(), true);
        VaultPins pins = context.pins().lane(lane);
        if (custody.size() < 2) throw new PayoutTxBuilder.BuildException("Consolidate merges two or more outputs");
        Set<ResolvedOutput.Outpoint> seen = new HashSet<>();
        BigInteger lovelace = BigInteger.ZERO;
        BigInteger quantity = BigInteger.ZERO;
        for (ResolvedOutput out : custody) {
            if (!PayoutTxBuilder.accepted(out, pins) || !seen.add(out.outpoint())) {
                throw new PayoutTxBuilder.BuildException("input " + out.outpoint() + " is not accepted custody of"
                        + " this lane");
            }
            lovelace = lovelace.add(out.lovelace());
            quantity = quantity.add(out.quantityOf(lane));
        }
        TransactionOutput continuation = PayoutTxBuilder.output(pins.vaultAddress(), lovelace,
                quantity.signum() == 0 ? Map.of() : Map.of(lane, quantity),
                OpenVaultPlutus.laneContinuation(pins.vaultId(), List.of()));
        BigInteger supplement = PayoutTxBuilder.coveredMinAda(continuation, context.protocolParams())
                .subtract(lovelace);
        List<ResolvedOutput> ordered = new ArrayList<>(custody);
        ordered.sort((a, b) -> a.outpoint().compareTo(b.outpoint()));
        return assemble(context, ordered, OpenVaultPlutus.consolidate(lane), true, null, null, List.of(continuation),
                supplement, List.of(), List.of(), Optional.empty(), -1, evaluator);
    }

    // ------------------------------------------------------------------ BalanceExit (EXIT, D16)

    /** One holder's exit leaf of one lane, as committed at the frozen root. */
    public record ExitLeaf(byte[] holderId, ExitLeafV1 leaf, byte[] recipient) {
        public ExitLeaf {
            holderId = holderId.clone();
            Objects.requireNonNull(leaf, "leaf");
            recipient = recipient.clone();
        }

        @Override
        public byte[] holderId() {
            return holderId.clone();
        }

        @Override
        public byte[] recipient() {
            return recipient.clone();
        }
    }

    /**
     * {@code BalanceExit} of {@code exit}'s leaf in {@code lane}: output 0 pays the recipient the lane amount and at
     * least the leaf's lovelace (topped up to today's min-UTxO from the funding), output 1 is the exact continuation
     * {@code LaneContinuationV1(laneId, [escapeNullifier])} at or above the floor (V23), and the shard inserts the
     * escape nullifier {@code blake2b-256("escape\0" ‖ laneId ‖ holderId)}.
     */
    public static Built balanceExit(Context context, AssetId lane, ExitLeaf exit, List<ResolvedOutput> custody,
                                    ResolvedOutput shardInput, ShardMirror mirror, StateProof.Source frozenProofs,
                                    int maxVaultInputs, TransactionEvaluator evaluator) {
        requireMode(context.exitMode(), true);
        OpenVaultPins open = context.pins();
        VaultPins pins = open.lane(lane);
        ExitLeafV1 leaf = exit.leaf();
        if (!leaf.vaultId().equals(pins.vaultId())) throw new PayoutTxBuilder.BuildException("exit leaf of another lane");
        if (leaf.amount().signum() == 0 && leaf.vaultLovelace().signum() == 0) {
            throw new PayoutTxBuilder.BuildException("an empty exit leaf pays nothing");
        }
        byte[] key = concat(concat(open.exitKeyPrefix(), pins.vaultId().bytes()), exit.holderId());
        StateProof proof = frozenProofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)
                && Arrays.equals(p.value(), leaf.encode())).orElseThrow(() ->
                new PayoutTxBuilder.BuildException("no proof of the holder's exit leaf"));
        Hash32 escape = GatewayIds.escapeNullifier(pins.vaultId(), exit.holderId());
        int shard = SettlementBatchV1.shardOf(escape);
        if (mirror.shardIndex() != shard || !PayoutTxBuilder.shardOnly(shardInput, pins, shard)
                || !shardInput.sameAddress(pins.shardAddress())) {
            throw new PayoutTxBuilder.BuildException("the shard input is not shard " + shard + " of the open vault");
        }
        GatewayDatums.ShardDatum shardDatum = shardInput.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .filter(datum -> datum.shardIndex() == shard)
                .orElseThrow(() -> new PayoutTxBuilder.BuildException("the shard input has no shard datum"));
        if (!mirror.matches(shardDatum.nullifierRoot())) {
            throw new PayoutTxBuilder.BuildException("the shard mirror does not match the live shard root");
        }
        if (mirror.contains(escape)) throw new PayoutTxBuilder.BuildException("this balance has already exited");
        ShardMirror.Plan plan = mirror.plan(List.of(escape));
        PayoutTxBuilder.Context selection = new PayoutTxBuilder.Context(pins, custody, shardInput, context.exitMode(),
                context.exitMode(), List.of(), context.funding(), context.validFromSlot(), context.ttlSlot(),
                context.protocolParams(), maxVaultInputs);
        List<ResolvedOutput> vaultInputs = PayoutTxBuilder.selectVaultInputs(selection, leaf.amount(),
                leaf.vaultLovelace(), List.of(escape));
        BigInteger inLovelace = vaultInputs.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO,
                BigInteger::add);
        BigInteger inAsset = vaultInputs.stream().map(in -> in.quantityOf(lane)).reduce(BigInteger.ZERO,
                BigInteger::add);
        TransactionOutput payout = PayoutTxBuilder.output(exit.recipient(), leaf.vaultLovelace(),
                leaf.amount().signum() == 0 ? Map.of() : Map.of(lane, leaf.amount()), null);
        BigInteger supplement = PayoutTxBuilder.coveredMinAda(payout, context.protocolParams())
                .subtract(leaf.vaultLovelace());
        BigInteger left = inAsset.subtract(leaf.amount());
        TransactionOutput continuation = PayoutTxBuilder.output(pins.vaultAddress(),
                inLovelace.subtract(leaf.vaultLovelace()), left.signum() == 0 ? Map.of() : Map.of(lane, left),
                OpenVaultPlutus.laneContinuation(pins.vaultId(), List.of(escape)));
        List<TransactionOutput> outputs = new ArrayList<>();
        outputs.add(payout);
        outputs.add(continuation);
        TransactionOutput shardOut = PayoutTxBuilder.shardOutput(pins, shardInput, shard, plan.after(),
                context.protocolParams());
        supplement = supplement.add(shardOut.getValue().getCoin().subtract(shardInput.lovelace()));
        outputs.add(shardOut);
        PlutusData action = OpenVaultPlutus.balanceExit(exit.holderId(), leaf.holderKeyHash(), leaf.amount(),
                leaf.vaultLovelace(), exit.recipient(), proof, shard, lane);
        return assemble(context, vaultInputs, action, true, shardInput, GatewayPlutus.shardRedeemer(plan.inserts()),
                outputs, supplement, List.of(leaf.holderKeyHash()), List.of(), Optional.of(escape), shard, evaluator)
                .withPlan(plan);
    }

    // ------------------------------------------------------------------ assembly

    private static Built assemble(Context context, List<ResolvedOutput> vaultInputs, PlutusData action,
                                  boolean delegated, ResolvedOutput shardInput, PlutusData shardRedeemer,
                                  List<TransactionOutput> layout, BigInteger supplements, List<byte[]> requiredSigners,
                                  List<ResolvedOutput> extraReferences, Optional<Hash32> inserted, int shardIndex,
                                  TransactionEvaluator evaluator) {
        OpenVaultPins pins = context.pins();
        ProtocolParams pp = context.protocolParams();
        List<TransactionOutput> outputs = new ArrayList<>(layout);
        int changeIndex = outputs.size();
        outputs.add(PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO, Map.of(), null));

        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        for (ResolvedOutput input : vaultInputs) {
            if (!input.sameAddress(pins.address())) throw new PayoutTxBuilder.BuildException("off the open address");
            spent.put(input.outpoint(), input);
        }
        if (shardInput != null) spent.put(shardInput.outpoint(), shardInput);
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
        Set<ResolvedOutput.Outpoint> vaultSet = new HashSet<>();
        vaultInputs.forEach(input -> vaultSet.add(input.outpoint()));
        ResolvedOutput.Outpoint lead = order.stream().filter(vaultSet::contains).findFirst().orElseThrow();
        ExUnits placeholder = ExUnits.builder().mem(new BigInteger(pp.getMaxTxExMem()))
                .steps(new BigInteger(pp.getMaxTxExSteps())).build();
        List<Redeemer> redeemers = new ArrayList<>();
        for (int index = 0; index < order.size(); index++) {
            ResolvedOutput.Outpoint outpoint = order.get(index);
            PlutusData data = outpoint.equals(lead) ? action : vaultSet.contains(outpoint) ? OpenVaultPlutus.follow()
                    : shardInput != null && outpoint.equals(shardInput.outpoint()) ? shardRedeemer : null;
            if (data == null) continue;
            redeemers.add(Redeemer.builder().tag(RedeemerTag.Spend).index(BigInteger.valueOf(index)).data(data)
                    .exUnits(placeholder).build());
        }
        List<Withdrawal> withdrawals = new ArrayList<>();
        BigInteger withdrawn = BigInteger.ZERO;
        if (delegated) {
            // D14: the one withdrawal is e's, of its whole live reward balance, with DelegatedActionV1.
            byte[] delegate = pins.open().exitDelegateHash();
            withdrawn = context.delegateRewardBalance();
            withdrawals.add(new Withdrawal(AddressProvider.getRewardAddress(Credential.fromScript(delegate),
                    new Network(pins.addressNetworkId(), 0)).toBech32(), withdrawn));
            redeemers.add(Redeemer.builder().tag(RedeemerTag.Reward).index(BigInteger.ZERO)
                    .data(OpenVaultPlutus.delegatedAction(pins.scriptHash(), action)).exUnits(placeholder).build());
        }

        ResolvedOutput collateral = context.funding().inputs().stream()
                .max((a, b) -> a.lovelace().compareTo(b.lovelace())).orElseThrow();
        TreeSet<ResolvedOutput.Outpoint> referenced = new TreeSet<>();
        Map<ResolvedOutput.Outpoint, ResolvedOutput> resolved = new LinkedHashMap<>(spent);
        List<ResolvedOutput> references = new ArrayList<>();
        references.add(context.exitMode());
        references.addAll(extraReferences);
        references.addAll(context.scriptRefs());
        for (ResolvedOutput ref : references) {
            referenced.add(ref.outpoint());
            resolved.put(ref.outpoint(), ref);
        }
        TransactionBody body = TransactionBody.builder()
                .inputs(order.stream().map(PayoutTxBuilder::input).toList())
                .outputs(outputs)
                .fee(BigInteger.ZERO)
                .ttl(context.ttlSlot())
                .validityStartInterval(context.validFromSlot())
                .collateral(List.of(PayoutTxBuilder.input(collateral.outpoint())))
                .referenceInputs(new ArrayList<>(referenced.stream().map(PayoutTxBuilder::input).toList()))
                .requiredSigners(requiredSigners.stream().map(byte[]::clone).toList())
                .build();
        if (!withdrawals.isEmpty()) body.setWithdrawals(withdrawals);
        TransactionWitnessSet witnesses = new TransactionWitnessSet();
        witnesses.setRedeemers(redeemers);
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        // A withdrawn reward balance joins the change; supplements leave the funding for the outputs (V25).
        BigInteger fee = PayoutTxBuilder.balance(tx, changeIndex, context.funding(),
                supplements.max(BigInteger.ZERO).subtract(withdrawn), collateral, resolved.values(), pp, evaluator,
                requiredSigners.size());
        byte[] cbor = PayoutTxBuilder.serialize(tx);
        return new Built(tx, cbor, Hash32.ofHex(TransactionUtil.getTxHash(tx)), List.copyOf(resolved.values()), fee,
                requiredSigners, inserted, shardIndex, Optional.empty());
    }

    /** Refuses unless the exit-mode thread is {@code EXIT} ({@code exit}) or {@code NORMAL} (otherwise). */
    static void requireMode(ResolvedOutput exitMode, boolean exit) {
        boolean normal = exitMode.inlineDatum().map(datum -> {
            try {
                return GatewayPlutus.isNormalMode(PlutusData.deserialize(datum));
            } catch (Exception malformed) {
                return false;
            }
        }).orElse(false);
        boolean exitDatum = exitMode.inlineDatum().map(OpenVaultTxBuilder::isExitMode).orElse(false);
        if (exit ? !exitDatum : !normal) {
            throw new PayoutTxBuilder.BuildException(exit ? "this action runs in exit mode only"
                    : "this action runs in NORMAL mode only");
        }
    }

    /** {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)}: constructor 1 with three fields. */
    public static boolean isExitMode(byte[] datum) {
        try {
            PlutusData data = PlutusData.deserialize(datum);
            GatewayPlutus.constr(data, 1, 3);
            return true;
        } catch (Exception malformed) {
            return false;
        }
    }

    static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
