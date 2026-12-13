package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.CardanoAddresses;
import org.yanoproject.x.assets.contracts.Cip113Requirements;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The user's trustless way out of a CIP-113 vault (ADR-061 D2, D5, D11): the {@link UserExits} transactions for custody
 * at the vault smart wallet {@code (PLB, Script(h))}, built from L1 outputs and state proofs that any node (or a saved
 * snapshot) serves, signed only by the user's own key and a fee payer, never by an operator or a member.
 *
 * <ul>
 *   <li>{@link #exitClaim}: {@code h}'s {@code Exit} of one reserved claim, in either mode, with the preconditions of
 *       {@link UserExits#exitClaim}.</li>
 *   <li>{@link #acceptProved}: {@code h}'s proved {@code Accept} of credited deposits, in either mode, so a credit
 *       the operators never accepted still becomes custody that backs the exits.</li>
 *   <li>{@link #balanceExit}, {@link #consolidate}, {@link #refundUncredited} and {@link #refundAbsent}
 *       ({@code EXIT}): the actions the exit delegate {@code e} runs. {@code h}'s withdrawal carries the action and
 *       {@code e}'s carries {@code DelegatedActionV1(h, action)}.</li>
 * </ul>
 *
 * Each is a CIP-113 transfer ({@code TransferAct}), laid out by {@link ProgrammableVaultTxAssembler}: every vault
 * input is a PLB input, and the transaction carries the dispatcher's and the transfer delegate's withdrawals, one
 * registry proof per policy in the spent custody, and the transfer hook of every registered policy present. So every
 * way out runs the issuer's transfer logic: while the issuer's substandard refuses the vault (a freeze, a blacklist),
 * the assembler's evaluation fails, nothing is returned, and no holder of that asset can leave by any path. That is
 * the {@code ISSUER_CONTROLLED} label (D11, D14); the protection is against operators, never against the issuer.
 */
public final class ProgrammableUserExits {
    /** {@code RefundAbsent}, {@code RefundUncredited} and {@code BalanceExit}: constructors 5 to 7 (D5). */
    static final int REFUND_ABSENT = 5;
    static final int REFUND_UNCREDITED = 6;
    static final int BALANCE_EXIT = 7;
    static final int CONSOLIDATE = 8;

    private ProgrammableUserExits() {
    }

    // ------------------------------------------------------------------ exit-claim (h, both modes)

    /**
     * {@code Exit} of one reserved claim from CIP-113 custody, paying its recipient (a smart wallet for a token payout,
     * D7). The context, the proofs and the refusals are those of {@link UserExits#exitClaim}: {@code NORMAL} proves
     * under the live anchor ({@code context.anchor()}), {@code EXIT} under the frozen root (pass the exit-mode thread
     * as {@code context.anchor()}). {@code context.vaultUtxos()} are the outputs at the vault smart wallet and
     * {@code context.scriptRefs()} the reference scripts the transaction runs (PLB, the dispatcher, the transfer
     * delegate, the hook, {@code h} and the shard).
     */
    public static PayoutTxBuilder.Built exitClaim(PayoutTxBuilder.Context context,
                                                  ProgrammableSettlement.Cip113 cip113, ClaimLeafV1 leaf,
                                                  ClaimStatus status, long anchorHeight, StateProof.Source proofs,
                                                  ShardMirror mirror, long l1TimeMs, TransactionEvaluator evaluator) {
        requireProgrammable(context.pins());
        UserExits.ExitProofs proved = UserExits.exitClaimProofs(context.pins(), UserExits.mode(context.exitMode()),
                leaf, status, anchorHeight, proofs, mirror, l1TimeMs);
        return ProgrammableSettlement.exit(context, cip113, List.of(leaf), List.of(proved.claim()), proved.status(),
                mirror, evaluator);
    }

    // ------------------------------------------------------------------ balance-exit (e, EXIT)

    /**
     * {@code BalanceExit} (EXIT) of the holder's exit leaf in this vault, read from its proof under the frozen root
     * ({@code exitKeyPrefix ‖ vaultId ‖ holderId}), paying {@code recipient}: output 0 pays the leaf's amount of the
     * asset and at least its lovelace (topped up to the min-UTxO from the funding), output 1 is the continuation
     * {@code VaultContinuationV1([escapeId])} at or above the floor, and the shard inserts the escape id. The leaf's
     * holder key must be {@code signerKeyHash}, the key that signs. {@code context.shardInput()} is the shard of the
     * escape id ({@link #balanceExitShard}); {@code context.anchor()} is not referenced.
     *
     * @param recipient a key-owned smart wallet of the deployment when the leaf holds the asset (D7), else any
     *                  payable address
     */
    public static PayoutTxBuilder.Built balanceExit(PayoutTxBuilder.Context context,
                                                    ProgrammableSettlement.Cip113 cip113, byte[] exitKeyPrefix,
                                                    byte[] holderId, byte[] signerKeyHash, byte[] recipient,
                                                    ShardMirror mirror, StateProof.Source frozenProofs,
                                                    TransactionEvaluator evaluator) {
        VaultPins pins = requireProgrammable(context.pins());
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
        ProgrammableVaultTxAssembler.Deployment deployment = pins.programmable().orElseThrow().deployment();
        if (leaf.amount().signum() > 0
                && !CardanoAddresses.payableSmartWallet(recipient, deployment.plbHash(), deployment.networkId())) {
            throw new UserExits.Refused("a programmable token can only be paid to a key-owned smart wallet of the"
                    + " deployment (payment credential PLB " + HexFormat.of().formatHex(deployment.plbHash())
                    + ", a key stake credential)");
        }
        Hash32 escape = GatewayIds.escapeNullifier(pins.vaultId(), holderId);
        int shard = SettlementBatchV1.shardOf(escape);
        if (mirror.contains(escape)) {
            throw new UserExits.Refused("this balance has already exited: its escape id is on L1");
        }

        ResolvedOutput shardIn = context.shardInput();
        if (mirror.shardIndex() != shard || !PayoutTxBuilder.shardOnly(shardIn, pins, shard)
                || !shardIn.sameAddress(pins.shardAddress())) {
            throw new PayoutTxBuilder.BuildException("the shard input is not shard " + shard + " of this vault");
        }
        GatewayDatums.ShardDatum shardDatum = shardIn.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .filter(datum -> datum.shardIndex() == shard)
                .orElseThrow(() -> new PayoutTxBuilder.BuildException("the shard input has no shard datum"));
        if (!mirror.matches(shardDatum.nullifierRoot())) {
            throw new PayoutTxBuilder.BuildException("the shard mirror does not match the live shard root");
        }
        ShardMirror.Plan plan = mirror.plan(List.of(escape));
        List<ResolvedOutput> vaultInputs = PayoutTxBuilder.selectVaultInputs(context, leaf.amount(),
                leaf.vaultLovelace(), List.of(escape));
        BigInteger inLovelace = vaultInputs.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO,
                BigInteger::add);
        BigInteger inAsset = vaultInputs.stream().map(in -> in.quantityOf(pins.asset())).reduce(BigInteger.ZERO,
                BigInteger::add);

        List<TransactionOutput> outputs = new ArrayList<>();
        TransactionOutput payout = PayoutTxBuilder.output(recipient, leaf.vaultLovelace(), nonZero(pins, leaf.amount()),
                null);
        PayoutTxBuilder.coveredMinAda(payout, context.protocolParams());
        outputs.add(payout);
        outputs.add(PayoutTxBuilder.output(pins.vaultAddress(), inLovelace.subtract(leaf.vaultLovelace()),
                nonZero(pins, inAsset.subtract(leaf.amount())), GatewayPlutus.continuation(List.of(escape))));
        // The assembler funds whatever the outputs need beyond the spent script inputs, the shard's top-up included.
        outputs.add(PayoutTxBuilder.shardOutput(pins, shardIn, shard, plan.after(), context.protocolParams()));

        PlutusData action = ConstrPlutusData.of(BALANCE_EXIT, BytesPlutusData.of(holderId),
                BytesPlutusData.of(leaf.holderKeyHash()), BigIntPlutusData.of(leaf.amount()),
                BigIntPlutusData.of(leaf.vaultLovelace()), BytesPlutusData.of(recipient), proof.toPlutusData(),
                BigIntPlutusData.of(shard));
        List<byte[]> signers = List.of(leaf.holderKeyHash());
        ProgrammableVaultTxAssembler.Plan txPlan = new ProgrammableVaultTxAssembler.Plan(vaultInputs,
                List.of(new ProgrammableVaultTxAssembler.ScriptSpend(shardIn, GatewayPlutus.shardRedeemer(
                        plan.inserts()))), context.funding(), outputs, references(context.exitMode(),
                context.scriptRefs()), delegated(pins, action), signers, context.validFromSlot(), context.ttlSlot());
        ProgrammableVaultTxAssembler.Assembled assembled = assemble(pins, cip113, txPlan,
                context.protocolParams(), evaluator);
        return new PayoutTxBuilder.Built(assembled.transaction(), assembled.cbor(), assembled.txId(), List.of(escape),
                shard, assembled.resolved(), plan, assembled.fee(), signers);
    }

    /** The shard a {@code BalanceExit} of {@code holderId} inserts its escape id into. */
    public static int balanceExitShard(VaultPins pins, byte[] holderId) {
        return SettlementBatchV1.shardOf(GatewayIds.escapeNullifier(pins.vaultId(), holderId));
    }

    // ------------------------------------------------------------------ accept-proved (h, both modes)

    /**
     * The permissionless proved {@code Accept} (ADR-061 D5, 059-D8f) of {@code deposits}: unaccepted deposits of this
     * CIP-113 vault, each holding only the vault asset and lovelace, whose records are {@code CREDITED}. Each record is
     * keyed by the origin-keyed {@code DepositId} of its datum (D6), so a re-created output is accepted too. The
     * deposits merge into one {@code VaultContinuationV1([])}, so a {@code BalanceExit} or {@code Exit} is not short of
     * custody while the operators are away. In {@code EXIT} the records are proved under the frozen root and no anchor
     * is referenced ({@code context.anchor()} null); in {@code NORMAL} under the referenced live anchor's root. It needs
     * no signature but the fee payer's and pays nobody.
     */
    public static AcceptTxBuilder.Built acceptProved(AcceptTxBuilder.Context context,
                                                     ProgrammableSettlement.Cip113 cip113,
                                                     List<ResolvedOutput> deposits, StateProof.Source proofs,
                                                     TransactionEvaluator evaluator) {
        VaultPins pins = requireProgrammable(context.pins());
        UserExits.Mode mode = UserExits.mode(context.exitMode());
        if (deposits.isEmpty()) throw new UserExits.Refused("accept-proved needs at least one deposit");
        if (deposits.size() > AcceptTxBuilder.MAX_PROVED) {
            throw new UserExits.Refused("a proved Accept merges at most " + AcceptTxBuilder.MAX_PROVED + " deposits");
        }
        if (mode.exit() == (context.anchor() != null)) {
            throw new UserExits.Refused(mode.exit() ? "in exit mode a proved Accept proves under the frozen root and"
                    + " references no anchor" : "before exit mode a proved Accept proves under the referenced live"
                    + " anchor");
        }
        // Ledger order: the proofs follow the vault inputs as the assembler sorts them.
        List<ResolvedOutput> ordered = new ArrayList<>(deposits);
        ordered.sort(Comparator.comparing(ResolvedOutput::outpoint));
        List<Hash32> ids = new ArrayList<>();
        List<PlutusData> inclusion = new ArrayList<>();
        for (ResolvedOutput deposit : ordered) {
            Hash32 id = ProgrammableSettlement.depositId(pins, deposit).orElseThrow(() -> new UserExits.Refused(
                    "output " + deposit.outpoint() + " is not an unaccepted deposit of this vault holding only its"
                            + " asset"));
            if (ids.contains(id)) throw new UserExits.Refused("two outputs carry deposit " + id.hex());
            byte[] key = UserExits.concat(pins.depositKeyPrefix(), id.bytes());
            StateProof proof = proofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)).orElseThrow(() ->
                    new UserExits.Refused("no proof of deposit " + id.hex() + "'s record at the " + (mode.exit()
                            ? "frozen root (height " + mode.frozenHeight() + ")" : "anchored root") + ": it was never"
                            + " credited (refund it instead), or this source cannot prove it; ask another node"));
            DepositRecordV1 record = record(proof, id, pins);
            if (record.status() != DepositRecordV1.Status.CREDITED) {
                throw new UserExits.Refused("deposit " + id.hex() + " is " + record.status() + ", not CREDITED: it is"
                        + " not custody" + (mode.exit() ? "; refund-uncredited returns it" : ""));
            }
            ids.add(id);
            inclusion.add(proof.toPlutusData());
        }
        BigInteger lovelace = ordered.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
        BigInteger asset = ordered.stream().map(in -> in.quantityOf(pins.asset())).reduce(BigInteger.ZERO,
                BigInteger::add);
        List<TransactionOutput> outputs = List.of(PayoutTxBuilder.output(pins.vaultAddress(), lovelace,
                nonZero(pins, asset), GatewayPlutus.continuation(List.of())));
        List<ResolvedOutput> references = new ArrayList<>();
        if (context.anchor() != null) references.add(context.anchor());
        references.addAll(references(context.exitMode(), context.scriptRefs()));
        ProgrammableVaultTxAssembler.Plan plan = new ProgrammableVaultTxAssembler.Plan(ordered, List.of(),
                context.funding(), outputs, references, List.of(new ProgrammableVaultTxAssembler.CustodyWithdrawal(
                pins.vaultScriptHash(), ConstrPlutusData.of(GatewayPlutus.ACCEPT_PROVED, GatewayPlutus.list(
                inclusion)))), List.of(), context.validFromSlot(), context.ttlSlot());
        ProgrammableVaultTxAssembler.Assembled assembled = assemble(pins, cip113, plan, context.protocolParams(),
                evaluator);
        return new AcceptTxBuilder.Built(assembled.transaction(), assembled.cbor(), assembled.txId(), ordered, ids,
                assembled.resolved(), assembled.fee(), List.of());
    }

    // ------------------------------------------------------------------ consolidate (e, EXIT)

    /**
     * {@code Consolidate} (EXIT, D5): two or more accepted custody outputs of this vault (V10) merge into one exact
     * {@code VaultContinuationV1([])}, so fragmented custody can back a {@code BalanceExit} within its vault-input
     * bound. Merge in batches the transaction's size and units allow. It needs no signature but the fee payer's and
     * pays nobody. {@code context.anchor()} is not referenced.
     */
    public static AcceptTxBuilder.Built consolidate(AcceptTxBuilder.Context context,
                                                    ProgrammableSettlement.Cip113 cip113, List<ResolvedOutput> custody,
                                                    TransactionEvaluator evaluator) {
        VaultPins pins = requireProgrammable(context.pins());
        UserExits.requireExit(context.exitMode(), "consolidate");
        if (custody.size() < 2) throw new UserExits.Refused("Consolidate merges two or more custody outputs");
        List<ResolvedOutput> ordered = new ArrayList<>(custody);
        ordered.sort(Comparator.comparing(ResolvedOutput::outpoint));
        for (int i = 0; i < ordered.size(); i++) {
            ResolvedOutput out = ordered.get(i);
            if (!PayoutTxBuilder.accepted(out, pins) || (i > 0 && ordered.get(i - 1).outpoint()
                    .equals(out.outpoint()))) {
                throw new UserExits.Refused("output " + out.outpoint() + " is not accepted custody of this vault");
            }
        }
        BigInteger lovelace = ordered.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
        BigInteger asset = ordered.stream().map(in -> in.quantityOf(pins.asset())).reduce(BigInteger.ZERO,
                BigInteger::add);
        List<TransactionOutput> outputs = List.of(PayoutTxBuilder.output(pins.vaultAddress(), lovelace,
                nonZero(pins, asset), GatewayPlutus.continuation(List.of())));
        ProgrammableVaultTxAssembler.Plan plan = new ProgrammableVaultTxAssembler.Plan(ordered, List.of(),
                context.funding(), outputs, references(context.exitMode(), context.scriptRefs()),
                delegated(pins, ConstrPlutusData.of(CONSOLIDATE)), List.of(), context.validFromSlot(),
                context.ttlSlot());
        ProgrammableVaultTxAssembler.Assembled assembled = assemble(pins, cip113, plan, context.protocolParams(),
                evaluator);
        return new AcceptTxBuilder.Built(assembled.transaction(), assembled.cbor(), assembled.txId(), ordered,
                List.of(), assembled.resolved(), assembled.fee(), List.of());
    }

    // ------------------------------------------------------------------ refunds (e, EXIT)

    /**
     * {@code RefundUncredited} (EXIT): the deposit's record, keyed by the origin-keyed {@code DepositId} of its datum
     * (D6), is {@code UNCREDITED} at the frozen root. Output 0 pays the deposit's exact value, every token included,
     * to its datum's refund address (a key-owned smart wallet), signed by its refund key. {@code context.anchor()} is
     * not referenced; {@code context.scriptRefs()} are the PLB, dispatcher, transfer delegate, hook, {@code h} and
     * {@code e} reference scripts.
     */
    public static AcceptTxBuilder.Built refundUncredited(AcceptTxBuilder.Context context,
                                                         ProgrammableSettlement.Cip113 cip113, ResolvedOutput deposit,
                                                         StateProof.Source frozenProofs,
                                                         TransactionEvaluator evaluator) {
        VaultPins pins = requireProgrammable(context.pins());
        UserExits.Mode mode = UserExits.requireExit(context.exitMode(), "refund-uncredited");
        ProgrammableDepositDatumV1 datum = depositDatum(pins, deposit);
        Hash32 id = datum.depositId(pins.vaultId());
        byte[] key = depositKey(pins, datum);
        StateProof proof = frozenProofs.inclusion(key).filter(p -> Arrays.equals(p.key(), key)).orElseThrow(() ->
                new UserExits.Refused("no proof of deposit " + id.hex() + "'s record at the frozen root (height "
                        + mode.frozenHeight() + "): if the deposit was never recorded use refund-absent; otherwise"
                        + " ask another node"));
        DepositRecordV1 record = record(proof, id, pins);
        if (record.status() != DepositRecordV1.Status.UNCREDITED) {
            throw new UserExits.Refused("deposit " + id.hex() + " is " + record.status() + " at the frozen root: it"
                    + " is custody, which leaves by balance-exit or exit-claim, not by a refund");
        }
        return refund(context, cip113, deposit, datum, id, ConstrPlutusData.of(REFUND_UNCREDITED,
                proof.toPlutusData()), evaluator);
    }

    /**
     * {@code RefundAbsent} (EXIT): {@code absence} is a node's non-membership proof of the deposit's record key
     * ({@code depositKeyPrefix ‖ DepositId}) at the frozen root; for a deposit observed after the freeze, or a
     * re-created copy whose id was never recorded (D6). Pays as {@link #refundUncredited}.
     */
    public static AcceptTxBuilder.Built refundAbsent(AcceptTxBuilder.Context context,
                                                     ProgrammableSettlement.Cip113 cip113, ResolvedOutput deposit,
                                                     Optional<MpfNormalizedNonMembershipProof> absence,
                                                     TransactionEvaluator evaluator) {
        VaultPins pins = requireProgrammable(context.pins());
        UserExits.Mode mode = UserExits.requireExit(context.exitMode(), "refund-absent");
        ProgrammableDepositDatumV1 datum = depositDatum(pins, deposit);
        byte[] key = depositKey(pins, datum);
        MpfNormalizedNonMembershipProof proof = absence.orElseThrow(() -> new UserExits.Refused("no absence proof of"
                + " the deposit's record at the frozen root (height " + mode.frozenHeight() + "): the record exists"
                + " (use refund-uncredited) or this node cannot prove it"));
        if (!Arrays.equals(proof.key(), key) || !Arrays.equals(proof.stateRoot(), mode.frozenRoot())
                || !proof.verify()) {
            throw new UserExits.Refused("the absence proof is not of this deposit's record key at the frozen root");
        }
        return refund(context, cip113, deposit, datum, datum.depositId(pins.vaultId()),
                ConstrPlutusData.of(REFUND_ABSENT, UserExits.absenceData(proof)), evaluator);
    }

    /** The record key {@code depositKeyPrefix ‖ DepositId} of a deposit-shaped output of this CIP-113 vault. */
    public static byte[] depositKey(VaultPins pins, ResolvedOutput deposit) {
        return depositKey(requireProgrammable(pins), depositDatum(pins, deposit));
    }

    private static AcceptTxBuilder.Built refund(AcceptTxBuilder.Context context, ProgrammableSettlement.Cip113 cip113,
                                                ResolvedOutput deposit, ProgrammableDepositDatumV1 datum, Hash32 id,
                                                PlutusData action, TransactionEvaluator evaluator) {
        VaultPins pins = context.pins();
        // The exact value of the input (e: equalsData), so nothing is topped up or withheld.
        List<TransactionOutput> outputs = List.of(PayoutTxBuilder.output(datum.refundAddress(), deposit.lovelace(),
                deposit.assets(), null));
        List<byte[]> signers = List.of(datum.refundKeyHash());
        ProgrammableVaultTxAssembler.Plan plan = new ProgrammableVaultTxAssembler.Plan(List.of(deposit), List.of(),
                context.funding(), outputs, references(context.exitMode(), context.scriptRefs()),
                delegated(pins, action), signers, context.validFromSlot(), context.ttlSlot());
        ProgrammableVaultTxAssembler.Assembled assembled = assemble(pins, cip113, plan, context.protocolParams(),
                evaluator);
        return new AcceptTxBuilder.Built(assembled.transaction(), assembled.cbor(), assembled.txId(), List.of(deposit),
                List.of(id), assembled.resolved(), assembled.fee(), signers);
    }

    // ------------------------------------------------------------------ helpers

    /** {@code h} with the action, and {@code e} with {@code DelegatedActionV1(h, action)} (D2). */
    private static List<ProgrammableVaultTxAssembler.CustodyWithdrawal> delegated(VaultPins pins, PlutusData action) {
        byte[] h = pins.vaultScriptHash();
        return List.of(new ProgrammableVaultTxAssembler.CustodyWithdrawal(h, action),
                new ProgrammableVaultTxAssembler.CustodyWithdrawal(pins.programmable().orElseThrow()
                        .exitDelegateHash(), ConstrPlutusData.of(0, BytesPlutusData.of(h), action)));
    }

    private static List<ResolvedOutput> references(ResolvedOutput exitMode, List<ResolvedOutput> scriptRefs) {
        List<ResolvedOutput> references = new ArrayList<>(List.of(exitMode));
        references.addAll(scriptRefs);
        return references;
    }

    private static ProgrammableVaultTxAssembler.Assembled assemble(VaultPins pins,
                                                                   ProgrammableSettlement.Cip113 cip113,
                                                                   ProgrammableVaultTxAssembler.Plan plan,
                                                                   ProtocolParams pp,
                                                                   TransactionEvaluator evaluator) {
        try {
            return ProgrammableVaultTxAssembler.assemble(pins.programmable().orElseThrow().deployment(),
                    cip113.wiring(), plan, cip113.l1(), cip113.adapter(), cip113.balances(), pp, evaluator);
        } catch (Cip113Requirements.Unassemblable unassemblable) {
            throw new PayoutTxBuilder.BuildException(unassemblable.getMessage(), unassemblable);
        }
    }

    /** The proved record of deposit {@code id} in this vault; refused unless it decodes as exactly that. */
    private static DepositRecordV1 record(StateProof proof, Hash32 id, VaultPins pins) {
        DepositRecordV1 record;
        try {
            record = DepositRecordV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the proof of deposit " + id.hex() + " is not a deposit record");
        }
        if (!record.depositId().equals(id) || !record.vaultId().equals(pins.vaultId())) {
            throw new UserExits.Refused("the proved record is not deposit " + id.hex() + "'s");
        }
        return record;
    }

    /** The deposit-shaped datum (D6's total predicate) of an output at the vault smart wallet; refused otherwise. */
    private static ProgrammableDepositDatumV1 depositDatum(VaultPins pins, ResolvedOutput deposit) {
        ProgrammableVaultTxAssembler.Deployment deployment = pins.programmable().orElseThrow().deployment();
        if (!deposit.sameAddress(pins.vaultAddress()) || deposit.inlineDatum().isEmpty()) {
            throw new UserExits.Refused("output " + deposit.outpoint() + " is not at the vault smart wallet with an"
                    + " inline datum: there is nothing of this vault to refund");
        }
        return ProgrammableDepositDatumV1.depositShaped(deposit.inlineDatum().get(), deployment.plbHash(),
                deployment.networkId()).orElseThrow(() -> new UserExits.Refused("output " + deposit.outpoint()
                + " is not deposit-shaped (D6): only a deposit with a valid refund address and key is refunded"));
    }

    private static byte[] depositKey(VaultPins pins, ProgrammableDepositDatumV1 datum) {
        return UserExits.concat(pins.depositKeyPrefix(), datum.depositId(pins.vaultId()).bytes());
    }

    private static Map<AssetId, BigInteger> nonZero(VaultPins pins, BigInteger quantity) {
        return quantity.signum() == 0 ? Map.of() : Map.of(pins.asset(), quantity);
    }

    private static VaultPins requireProgrammable(VaultPins pins) {
        if (pins.programmable().isEmpty()) throw new IllegalArgumentException("not a CIP-113 vault");
        return pins;
    }
}
