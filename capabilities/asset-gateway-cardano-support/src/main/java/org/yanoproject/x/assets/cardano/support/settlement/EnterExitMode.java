package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;
import org.yanoproject.x.proofs.MpfNormalizedProof;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The permissionless {@code EnterExitMode} (ADR-059 D8g §3, ADR-065 D16): spends the domain's exit-mode thread with
 * one trigger redeemer and continues it as {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)}, taken from the
 * referenced live anchor ({@code stateRoot}, {@code height}, {@code updatedAtMs}), exactly as
 * {@code ExitModeThreadValidator} requires. Anyone can submit it: the transaction needs no signature but the fee
 * payer's, and pays nothing to anyone but the fee payer. The continuation keeps the thread's lovelace and token; any
 * other token on the thread goes to the fee payer in a separate min-ADA output, since {@code EXIT} holds only the
 * thread token. When today's min-UTxO of the larger {@code EXIT} datum needs more lovelace than the thread holds, the
 * fee payer tops it up (the script allows any lovelace beside the thread token), and that top-up stays locked in the
 * terminal thread.
 *
 * <p>The triggers, with {@code lb} the validity lower bound in L1 time:
 * <ul>
 *   <li>{@link StaleAnchor} (a): {@code lb >= anchor.updatedAtMs + heartbeatTimeoutMs};</li>
 *   <li>{@link CensoredRequest} (b): a forced request at the inbox address, unrecorded past its deadline both in L1
 *       time and in anchor time, with the exclusion proof of {@code forcedKeyPrefix ‖ requestId} under the anchored
 *       root;</li>
 *   <li>{@link ProlongedPause} (c): the anchored domain status is {@code PAUSED} or {@code HALTED} and
 *       {@code lb >= sinceMs + maxPauseMs}.</li>
 * </ul>
 * {@link #build} checks the chosen trigger first and refuses with {@link UserExits.Refused} and a plain reason (with
 * the time from which it would hold, where there is one) unless it holds; then it builds the transaction and
 * evaluates its script, so a refusal or a failing script never reaches L1.
 */
public final class EnterExitMode {
    private static final long BOUND_DAY = 86_400_000L;
    private static final long BOUND_CEILING = 30 * BOUND_DAY;

    private EnterExitMode() {
    }

    /**
     * The exit-mode thread validator's parameters (D4 step 3.3) that the builder checks off chain.
     *
     * @param exitPolicyId     the thread token's policy (the token is named with {@code exitScriptHash})
     * @param exitScriptHash   the thread validator's hash, the thread address's payment credential
     * @param inboxPolicyId    the forced inbox's policy id, which is also its script hash (one script, two purposes)
     * @param addressNetworkId the network id of the continuation's enterprise address
     */
    public record Pins(byte[] exitPolicyId, byte[] exitScriptHash, VaultPins.Anchor anchor, byte[] inboxPolicyId,
                       long heartbeatTimeoutMs, long forcedDeadlineMs, long maxPauseMs, byte[] forcedKeyPrefix,
                       byte[] domainStatusKey, int addressNetworkId) {
        public Pins {
            exitPolicyId = hash28(exitPolicyId, "exit-mode policy id");
            exitScriptHash = hash28(exitScriptHash, "exit-mode script hash");
            Objects.requireNonNull(anchor, "anchor");
            inboxPolicyId = hash28(inboxPolicyId, "inbox policy id");
            forcedKeyPrefix = Objects.requireNonNull(forcedKeyPrefix, "forced key prefix").clone();
            domainStatusKey = Objects.requireNonNull(domainStatusKey, "domain status key").clone();
            // D8g §8: out of these bounds the script fires no trigger at all.
            if (!within(heartbeatTimeoutMs, BOUND_DAY) || !within(forcedDeadlineMs, BOUND_DAY)
                    || !within(maxPauseMs, 3 * BOUND_DAY)) {
                throw new IllegalArgumentException("the exit-mode timeouts are outside their D8g §8 bounds, so no"
                        + " trigger can fire");
            }
            if (addressNetworkId < 0 || addressNetworkId > 15) throw new IllegalArgumentException("network id");
        }

        @Override
        public byte[] exitPolicyId() {
            return exitPolicyId.clone();
        }

        @Override
        public byte[] exitScriptHash() {
            return exitScriptHash.clone();
        }

        @Override
        public byte[] inboxPolicyId() {
            return inboxPolicyId.clone();
        }

        @Override
        public byte[] forcedKeyPrefix() {
            return forcedKeyPrefix.clone();
        }

        @Override
        public byte[] domainStatusKey() {
            return domainStatusKey.clone();
        }

        /** The thread token: named with the thread validator's hash (carrier-token provenance). */
        public AssetId threadToken() {
            return AssetId.of(exitPolicyId, exitScriptHash);
        }

        /** The thread's one enterprise script address. */
        public byte[] threadAddress() {
            return enterpriseScript(exitScriptHash, addressNetworkId);
        }

        /** The inbox's enterprise script address, where every forced request sits. */
        public byte[] inboxAddress() {
            return enterpriseScript(inboxPolicyId, addressNetworkId);
        }

        /** The forced request's record key, {@code forcedKeyPrefix ‖ requestId}. */
        public byte[] forcedKey(Hash32 requestId) {
            return concat(forcedKeyPrefix, requestId.bytes());
        }

        private static boolean within(long value, long floor) {
            return value >= floor && value <= BOUND_CEILING;
        }
    }

    /** The trigger the caller chose; {@link #build} checks that it holds. */
    public sealed interface Trigger permits StaleAnchor, CensoredRequest, ProlongedPause {
    }

    /** (a) The live anchor has not moved for {@code heartbeatTimeoutMs}. */
    public record StaleAnchor() implements Trigger {
    }

    /**
     * (b) {@code request} is the inbox output of the censored forced request; {@code absence} is a node's exclusion
     * proof of its record key under the live anchor's root (any node: it is checked here and on chain). An empty
     * absence means the node proved the record present, or could not prove either.
     */
    public record CensoredRequest(ResolvedOutput request, Optional<MpfNormalizedNonMembershipProof> absence)
            implements Trigger {
        public CensoredRequest {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(absence, "absence");
        }
    }

    /** (c) {@code status} is the domain status leaf's inclusion proof under the live anchor's root. */
    public record ProlongedPause(Optional<StateProof> status) implements Trigger {
        public ProlongedPause {
            Objects.requireNonNull(status, "status");
        }
    }

    /**
     * The L1 context of one {@code EnterExitMode}.
     *
     * @param thread        the exit-mode thread output (spent)
     * @param anchor        the live, pinned v2 anchor output (reference input); its root, height and time are frozen
     * @param script        the applied thread validator, carried in the witness set unless {@code scriptRefs} holds
     *                      an output with its reference script
     * @param funding       the fee payer's key-locked, lovelace-only inputs (fee, collateral) and change address
     * @param validFromMs   the L1 time of {@code validFromSlot}, the {@code lb} every trigger is checked at
     */
    public record Context(Pins pins, ResolvedOutput thread, ResolvedOutput anchor, Optional<PlutusV3Script> script,
                          List<ResolvedOutput> scriptRefs, PayoutTxBuilder.Funding funding, long validFromSlot,
                          long ttlSlot, long validFromMs, ProtocolParams protocolParams) {
        public Context {
            Objects.requireNonNull(pins, "pins");
            Objects.requireNonNull(thread, "thread");
            Objects.requireNonNull(anchor, "anchor");
            Objects.requireNonNull(script, "script");
            scriptRefs = List.copyOf(scriptRefs);
            Objects.requireNonNull(funding, "funding");
            Objects.requireNonNull(protocolParams, "protocol params");
            if (validFromSlot < 0 || ttlSlot <= validFromSlot || validFromMs < 0) {
                throw new IllegalArgumentException("validity");
            }
        }
    }

    /** A built, unsigned {@code EnterExitMode}: only the fee payer signs it. */
    public record Built(Transaction transaction, byte[] cbor, Hash32 txId, List<ResolvedOutput> resolvedInputs,
                        BigInteger fee, ExitModeDatums.Exit frozen, ResolvedOutput continuation) {
        public Built {
            cbor = cbor.clone();
            resolvedInputs = List.copyOf(resolvedInputs);
        }

        @Override
        public byte[] cbor() {
            return cbor.clone();
        }
    }

    /** The live anchor as the thread validator reads it, or a refusal naming what is wrong with the output. */
    public static AnchorObservationV1.Anchored liveAnchor(Pins pins, ResolvedOutput anchor) {
        VaultPins.Anchor a = pins.anchor();
        boolean pinned = anchor.quantityOf(AssetId.of(a.threadPolicyId(), a.threadAssetName())).equals(BigInteger.ONE)
                && anchor.paymentCredential().filter(c -> c.script() && Arrays.equals(c.hash(), a.scriptHash()))
                .isPresent();
        if (!pinned) throw new UserExits.Refused("the anchor output is not this chain's pinned anchor thread");
        return anchor.inlineDatum().flatMap(datum -> GatewayDatums.acceptedAnchorV2(datum, a.genesisId(),
                        a.applicationId(), a.commitmentProfile(), a.formatFingerprint()))
                .orElseThrow(() -> new UserExits.Refused("the anchor's datum is not this chain's v2 anchor: exit mode"
                        + " freezes a v2 anchor only"));
    }

    /** The censored request's id: the one inbox token's name on {@code request}, at the exact inbox address. */
    public static Hash32 requestId(Pins pins, ResolvedOutput request) {
        if (!request.sameAddress(pins.inboxAddress())) {
            throw new UserExits.Refused("the request output is not at the forced inbox address");
        }
        List<AssetId> tokens = request.assets().keySet().stream()
                .filter(asset -> Arrays.equals(asset.policyId(), pins.inboxPolicyId())).toList();
        if (tokens.size() != 1 || !request.quantityOf(tokens.getFirst()).equals(BigInteger.ONE)
                || tokens.getFirst().assetName().length != Hash32.BYTES) {
            throw new UserExits.Refused("the request output carries no single forced-request token");
        }
        return Hash32.of(tokens.getFirst().assetName());
    }

    /**
     * Builds {@code EnterExitMode} with {@code trigger}, or refuses with the reason it does not hold yet. The
     * returned transaction is unsigned: the fee payer's key signs it.
     */
    public static Built build(Context context, Trigger trigger, TransactionEvaluator evaluator) {
        Pins pins = context.pins();
        requireNormalThread(pins, context.thread());
        AnchorObservationV1.Anchored anchor = liveAnchor(pins, context.anchor());
        long lb = context.validFromMs();
        List<ResolvedOutput> references = new ArrayList<>();
        references.add(context.anchor());
        PlutusData redeemer = switch (trigger) {
            case StaleAnchor stale -> {
                long staleAt = saturatedAdd(anchor.updatedAtMs(), pins.heartbeatTimeoutMs());
                if (lb < staleAt) {
                    throw new UserExits.Refused("the anchor is not stale: it was last updated at "
                            + Instant.ofEpochMilli(anchor.updatedAtMs()) + " and becomes stale at "
                            + Instant.ofEpochMilli(staleAt) + " (heartbeat timeout " + hours(pins.heartbeatTimeoutMs())
                            + " h)");
                }
                yield ConstrPlutusData.of(0);
            }
            case CensoredRequest censored -> {
                references.add(censored.request());
                yield censored(pins, anchor, lb, censored);
            }
            case ProlongedPause pause -> ConstrPlutusData.of(2, paused(pins, anchor, lb, pause).toPlutusData());
        };
        ExitModeDatums.Exit frozen = new ExitModeDatums.Exit(anchor.stateRoot(), anchor.height(),
                anchor.updatedAtMs());
        return assemble(context, redeemer, references, frozen, evaluator);
    }

    private static PlutusData censored(Pins pins, AnchorObservationV1.Anchored anchor, long lb,
                                       CensoredRequest censored) {
        Hash32 requestId = requestId(pins, censored.request());
        long posted = postedAtMs(censored.request()).orElseThrow(() -> new UserExits.Refused("the request's datum is"
                + " not a well-formed ForcedWithdrawalV1"));
        long deadline = saturatedAdd(posted, pins.forcedDeadlineMs());
        String request = "forced request " + requestId.hex();
        if (lb < deadline) {
            throw new UserExits.Refused(request + " is within its deadline: posted at " + Instant.ofEpochMilli(posted)
                    + ", the ledger has until " + Instant.ofEpochMilli(deadline) + " to record it");
        }
        if (anchor.updatedAtMs() < deadline) {
            throw new UserExits.Refused("the live anchor (updated at " + Instant.ofEpochMilli(anchor.updatedAtMs())
                    + ") predates " + request + "'s deadline " + Instant.ofEpochMilli(deadline) + ": the trigger needs"
                    + " an anchor after the deadline (or the anchor going stale, trigger a)");
        }
        byte[] key = pins.forcedKey(requestId);
        MpfNormalizedNonMembershipProof absence = censored.absence().orElseThrow(() -> new UserExits.Refused(request
                + " has no absence proof under the anchored root (height " + anchor.height() + "): the ledger"
                + " recorded it (it was processed), or this node cannot prove it; ask another node"));
        if (!Arrays.equals(absence.key(), key) || !Arrays.equals(absence.stateRoot(), anchor.stateRoot().bytes())
                || !absence.verify()) {
            throw new UserExits.Refused("the absence proof is not of " + request + "'s record key under the anchored"
                    + " root");
        }
        return ConstrPlutusData.of(1, BytesPlutusData.of(requestId.bytes()), UserExits.absenceData(absence));
    }

    private static StateProof paused(Pins pins, AnchorObservationV1.Anchored anchor, long lb, ProlongedPause pause) {
        StateProof proof = pause.status().filter(p -> Arrays.equals(p.key(), pins.domainStatusKey())
                && provesUnder(p, anchor.stateRoot())).orElseThrow(() -> new UserExits.Refused("no proof of the"
                + " domain status leaf under the anchored root (height " + anchor.height() + "); ask another node"));
        DomainStatusV1 status;
        try {
            status = DomainStatusV1.decode(proof.value());
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the anchored domain status leaf does not decode");
        }
        if (status.status() == DomainStatusV1.Status.ACTIVE) {
            throw new UserExits.Refused("the anchored domain status is ACTIVE: there is no pause to time out");
        }
        long expires = saturatedAdd(status.sinceMs(), pins.maxPauseMs());
        if (lb < expires) {
            throw new UserExits.Refused("the domain is " + status.status() + " since "
                    + Instant.ofEpochMilli(status.sinceMs()) + "; the pause becomes prolonged at "
                    + Instant.ofEpochMilli(expires) + " (max pause " + hours(pins.maxPauseMs()) + " h)");
        }
        return proof;
    }

    // ------------------------------------------------------------------ assembly

    private static Built assemble(Context context, PlutusData redeemer, List<ResolvedOutput> references,
                                  ExitModeDatums.Exit frozen, TransactionEvaluator evaluator) {
        Pins pins = context.pins();
        ProtocolParams pp = context.protocolParams();
        ResolvedOutput thread = context.thread();
        PlutusData exitDatum = ConstrPlutusData.of(1, BytesPlutusData.of(frozen.frozenRoot().bytes()),
                BigIntPlutusData.of(frozen.frozenHeight()), BigIntPlutusData.of(frozen.frozenAtMs()));
        AssetId token = pins.threadToken();
        TransactionOutput continuation = PayoutTxBuilder.output(pins.threadAddress(), thread.lovelace(),
                Map.of(token, BigInteger.ONE), exitDatum);
        BigInteger min = PayoutTxBuilder.coveredMinAda(continuation, pp);
        BigInteger supplement = BigInteger.ZERO;
        if (min.compareTo(thread.lovelace()) > 0) {
            continuation.getValue().setCoin(min);
            supplement = min.subtract(thread.lovelace());
        }
        List<TransactionOutput> outputs = new ArrayList<>();
        outputs.add(continuation);
        // The thread's policy lets its NORMAL output carry other tokens; the EXIT continuation may hold only the
        // thread token, so anything else on the thread goes to the fee payer in an output of its own (min-ADA from
        // the funding).
        Map<AssetId, BigInteger> others = new TreeMap<>(thread.assets());
        others.remove(token);
        if (!others.isEmpty()) {
            TransactionOutput carried = PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO,
                    others, null);
            BigInteger carriedMin = PayoutTxBuilder.coveredMinAda(carried, pp);
            carried.getValue().setCoin(carriedMin);
            supplement = supplement.add(carriedMin);
            outputs.add(carried);
        }
        int changeIndex = outputs.size();
        outputs.add(PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO, Map.of(), null));

        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        spent.put(thread.outpoint(), thread);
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
        ExUnits placeholder = ExUnits.builder().mem(new BigInteger(pp.getMaxTxExMem()))
                .steps(new BigInteger(pp.getMaxTxExSteps())).build();
        List<Redeemer> redeemers = new ArrayList<>();
        redeemers.add(Redeemer.builder().tag(RedeemerTag.Spend).index(BigInteger.valueOf(order.indexOf(
                thread.outpoint()))).data(redeemer).exUnits(placeholder).build());

        Map<ResolvedOutput.Outpoint, ResolvedOutput> resolved = new LinkedHashMap<>(spent);
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> referenced = new TreeMap<>();
        boolean referencedScript = false;
        for (ResolvedOutput ref : context.scriptRefs()) {
            if (ref.referenceScript().filter(s -> Arrays.equals(s.scriptHash(), pins.exitScriptHash())).isPresent()) {
                referenced.put(ref.outpoint(), ref);
                referencedScript = true;
            }
        }
        for (ResolvedOutput ref : references) referenced.put(ref.outpoint(), ref);
        resolved.putAll(referenced);
        TransactionWitnessSet witnesses = new TransactionWitnessSet();
        witnesses.setRedeemers(redeemers);
        if (!referencedScript) {
            PlutusV3Script script = context.script().orElseThrow(() -> new PayoutTxBuilder.BuildException("the"
                    + " exit-mode thread validator is neither given nor referenced"));
            if (!Arrays.equals(scriptHash(script), pins.exitScriptHash())) {
                throw new PayoutTxBuilder.BuildException("the given script is not the pinned exit-mode validator");
            }
            witnesses.setPlutusV3Scripts(new ArrayList<>(List.of(script)));
        }
        ResolvedOutput collateral = context.funding().inputs().stream()
                .max((a, b) -> a.lovelace().compareTo(b.lovelace())).orElseThrow();
        TransactionBody body = TransactionBody.builder()
                .inputs(order.stream().map(PayoutTxBuilder::input).toList())
                .outputs(outputs)
                .fee(BigInteger.ZERO)
                .ttl(context.ttlSlot())
                .validityStartInterval(context.validFromSlot())
                .collateral(List.of(PayoutTxBuilder.input(collateral.outpoint())))
                .referenceInputs(new ArrayList<>(referenced.keySet().stream().map(PayoutTxBuilder::input).toList()))
                .build();
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        BigInteger fee = PayoutTxBuilder.balance(tx, changeIndex, context.funding(), supplement, collateral,
                resolved.values(), pp, evaluator, 0);
        byte[] cbor = PayoutTxBuilder.serialize(tx);
        Hash32 txId = Hash32.ofHex(TransactionUtil.getTxHash(tx));
        byte[] datum;
        try {
            datum = exitDatum.serializeToBytes();
        } catch (Exception failure) {
            throw new PayoutTxBuilder.BuildException("datum serialization", failure);
        }
        ResolvedOutput next = new ResolvedOutput(new ResolvedOutput.Outpoint(txId, 0), pins.threadAddress(),
                continuation.getValue().getCoin(), new TreeMap<>(Map.of(token, BigInteger.ONE)), Optional.of(datum),
                Optional.empty());
        return new Built(tx, cbor, txId, List.copyOf(resolved.values()), fee, frozen, next);
    }

    private static void requireNormalThread(Pins pins, ResolvedOutput thread) {
        boolean pinned = thread.sameAddress(pins.threadAddress())
                && thread.quantityOf(pins.threadToken()).equals(BigInteger.ONE);
        if (!pinned) throw new UserExits.Refused("the output is not this domain's exit-mode thread");
        UserExits.Mode mode = UserExits.mode(thread);
        if (mode.exit()) {
            throw new UserExits.Refused("the domain is already in exit mode (frozen at height " + mode.frozenHeight()
                    + "): exit mode is terminal; use the exit-mode ways out");
        }
    }

    /**
     * {@code postedAtMs} of a well-formed {@code ForcedWithdrawalV1} inline datum, read as the script reads it
     * ({@code GatewayTx.forcedPostedAtMs}): {@code Constr 0} of a 28-byte account, a 32-byte vault id, an amount
     * ({@code Constr 0 [1 .. 2^64-1]} or {@code Constr 1 []}), a 1-128-byte recipient, a 28-byte requester key hash
     * and a non-negative time.
     */
    static Optional<Long> postedAtMs(ResolvedOutput request) {
        try {
            List<PlutusData> f = GatewayPlutus.constr(PlutusData.deserialize(request.inlineDatum().orElseThrow()), 0,
                    6).getData().getPlutusDataList();
            ConstrPlutusData amount = (ConstrPlutusData) f.get(2);
            List<PlutusData> amountFields = amount.getData().getPlutusDataList();
            boolean amountValid = amount.getAlternative() == 0 ? amountFields.size() == 1
                    && GatewayPlutus.integer(amountFields.getFirst()).signum() > 0
                    && GatewayPlutus.integer(amountFields.getFirst()).bitLength() <= 64
                    : amount.getAlternative() == 1 && amountFields.isEmpty();
            int recipient = GatewayPlutus.bytes(f.get(3)).length;
            BigInteger posted = GatewayPlutus.integer(f.get(5));
            boolean valid = GatewayPlutus.bytes(f.get(0)).length == 28 && GatewayPlutus.bytes(f.get(1)).length == 32
                    && amountValid && recipient >= 1 && recipient <= 128 && GatewayPlutus.bytes(f.get(4)).length == 28
                    && posted.signum() >= 0 && posted.bitLength() < 63;
            return valid ? Optional.of(posted.longValueExact()) : Optional.empty();
        } catch (Exception malformed) {
            return Optional.empty();
        }
    }

    /** True when {@code proof} reconstructs {@code root}. */
    static boolean provesUnder(StateProof proof, Hash32 root) {
        try {
            List<MpfNormalizedProof.FoldStep> folds = new ArrayList<>();
            for (StateProof.Fold fold : proof.folds()) {
                folds.add(new MpfNormalizedProof.FoldStep(Math.toIntExact(fold.cursor()), fold.prefix(), fold.nibble(),
                        fold.neighbors(), fold.branchValueHash()));
            }
            return new MpfNormalizedProof(root.bytes(), proof.key(), proof.value(), proof.leafSuffix(), folds, 0)
                    .verify();
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    static byte[] scriptHash(PlutusV3Script script) {
        try {
            return script.getScriptHash();
        } catch (Exception failure) {
            throw new PayoutTxBuilder.BuildException("script hash", failure);
        }
    }

    private static byte[] enterpriseScript(byte[] hash, int networkId) {
        return concat(new byte[] {(byte) (0x70 | networkId)}, hash);
    }

    private static byte[] hash28(byte[] value, String name) {
        if (value == null || value.length != 28) throw new IllegalArgumentException(name + " is 28 bytes");
        return value.clone();
    }

    private static long hours(long ms) {
        return ms / 3_600_000L;
    }

    private static long saturatedAdd(long left, long right) {
        long sum = left + right;
        return ((left ^ sum) & (right ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
