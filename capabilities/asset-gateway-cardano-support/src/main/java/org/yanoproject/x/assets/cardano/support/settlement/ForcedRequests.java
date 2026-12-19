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
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The user's side of the forced-withdrawal inbox (ADR-059 D8g R1, R2; ADR-065 D18): one multi-purpose
 * {@code ForcedInboxValidator} whose policy id is its script hash and whose enterprise address is the inbox.
 *
 * <ul>
 *   <li>{@link #mint}: the R1 request. One token named {@code requestId = blake2b-256("forced\0" ‖ first input)} in
 *       one output at the inbox address, with the {@code ForcedWithdrawalV1} inline datum, {@code postedAtMs} equal
 *       to the validity upper bound and a window of at most {@code maxMintWindowMs}. The requester funds it from its
 *       own key, so it is the only signer. A withdrawal names a vault or lane id and an exact amount or {@code ALL};
 *       a D18 release names the held deposit's {@code DepositId} and {@code ALL} (the recipient is ignored).</li>
 *   <li>{@link #burn}: the R2 burn of one requester's requests, refunding at least their summed lovelace, and every
 *       other token they carry, to the requester's key, the fee and collateral from key-held inputs and no other
 *       script input: either with each record's inclusion proof under the referenced live anchor ({@link Recorded}), or with the exit-mode thread in
 *       {@code EXIT} ({@link InExitMode}).</li>
 * </ul>
 * Every builder checks its preconditions first and refuses with {@link UserExits.Refused} and a plain reason; then it
 * builds and evaluates the script, so a refusal or a failing script never reaches L1.
 */
public final class ForcedRequests {
    private static final HexFormat HEX = HexFormat.of();

    private ForcedRequests() {
    }

    /**
     * The inbox script's parameters that the builders check off chain.
     *
     * @param inboxPolicyId    the {@code ForcedInboxValidator} hash: request-token policy and inbox credential
     * @param maxMintWindowMs  the longest validity window of a request mint
     * @param forcedKeyPrefix  the record key prefix, {@code ap/forced/} for a standalone ledger
     * @param anchor           the pinned anchor identity a recorded burn references
     * @param exitPolicyId     the exit-mode thread's policy (the token is named with the thread validator's hash)
     */
    public record Pins(byte[] inboxPolicyId, int addressNetworkId, long maxMintWindowMs, byte[] forcedKeyPrefix,
                       VaultPins.Anchor anchor, byte[] exitPolicyId) {
        public Pins {
            inboxPolicyId = hash28(inboxPolicyId, "inbox policy id");
            exitPolicyId = hash28(exitPolicyId, "exit-mode policy id");
            forcedKeyPrefix = Objects.requireNonNull(forcedKeyPrefix, "forced key prefix").clone();
            Objects.requireNonNull(anchor, "anchor");
            if (addressNetworkId < 0 || addressNetworkId > 15) throw new IllegalArgumentException("network id");
            if (maxMintWindowMs <= 0) throw new IllegalArgumentException("mint window");
        }

        @Override
        public byte[] inboxPolicyId() {
            return inboxPolicyId.clone();
        }

        @Override
        public byte[] exitPolicyId() {
            return exitPolicyId.clone();
        }

        @Override
        public byte[] forcedKeyPrefix() {
            return forcedKeyPrefix.clone();
        }

        /** The inbox's exact enterprise script address. */
        public byte[] inboxAddress() {
            return concat(new byte[] {(byte) (0x70 | addressNetworkId)}, inboxPolicyId);
        }

        /** The record key of a request, {@code forcedKeyPrefix ‖ requestId}. */
        public byte[] forcedKey(Hash32 requestId) {
            return concat(forcedKeyPrefix, requestId.bytes());
        }

        /** The requester's enterprise key address, where a burn refunds. */
        public byte[] keyAddress(byte[] keyHash) {
            return concat(new byte[] {(byte) (0x60 | addressNetworkId)}, keyHash);
        }
    }

    /**
     * What a request asks for: {@code vaultId} is a vault or lane id (a withdrawal), or a {@code DepositId} (a D18
     * release, always {@code ALL}).
     *
     * @param amount the exact amount, or empty for {@code ALL}
     */
    public record Request(byte[] accountId, Hash32 vaultId, Optional<BigInteger> amount, byte[] recipient,
                          byte[] requesterKeyHash) {
        public Request {
            accountId = Objects.requireNonNull(accountId, "account id").clone();
            Objects.requireNonNull(vaultId, "vault id");
            Objects.requireNonNull(amount, "amount");
            recipient = Objects.requireNonNull(recipient, "recipient").clone();
            requesterKeyHash = Objects.requireNonNull(requesterKeyHash, "requester key hash").clone();
        }

        /** A forced withdrawal of {@code amount} (or {@code ALL}) of {@code vaultId} to {@code recipient}. */
        public static Request withdrawal(byte[] accountId, Hash32 vaultId, Optional<BigInteger> amount,
                                         byte[] recipient, byte[] requesterKeyHash) {
            return new Request(accountId, vaultId, amount, recipient, requesterKeyHash);
        }

        /**
         * ADR-065 D18: a forced release of the held deposit {@code depositId} of {@code beneficiary}; the recipient
         * field is required by the datum and ignored by the ledger, so it is the requester's own key address.
         */
        public static Request release(Pins pins, byte[] beneficiary, Hash32 depositId, byte[] requesterKeyHash) {
            return new Request(beneficiary, depositId, Optional.empty(), pins.keyAddress(requesterKeyHash),
                    requesterKeyHash);
        }

        @Override
        public byte[] accountId() {
            return accountId.clone();
        }

        @Override
        public byte[] recipient() {
            return recipient.clone();
        }

        @Override
        public byte[] requesterKeyHash() {
            return requesterKeyHash.clone();
        }
    }

    /**
     * The L1 context of one transaction.
     *
     * @param script      the applied inbox script, carried in the witness set unless {@code scriptRefs} holds an
     *                    output with its reference script
     * @param funding     key-locked, lovelace-only inputs (fee, collateral, the request's min-ADA) and the change
     *                    address; for a mint they are the requester's own
     * @param validFromMs the L1 time of {@code validFromSlot}
     * @param ttlMs       the L1 time of {@code ttlSlot}: a request's {@code postedAtMs}, the validity upper bound
     */
    public record Context(Pins pins, Optional<PlutusV3Script> script, List<ResolvedOutput> scriptRefs,
                          PayoutTxBuilder.Funding funding, long validFromSlot, long ttlSlot, long validFromMs,
                          long ttlMs, ProtocolParams protocolParams) {
        public Context {
            Objects.requireNonNull(pins, "pins");
            Objects.requireNonNull(script, "script");
            scriptRefs = List.copyOf(scriptRefs);
            Objects.requireNonNull(funding, "funding");
            Objects.requireNonNull(protocolParams, "protocol params");
            if (validFromSlot < 0 || ttlSlot <= validFromSlot || validFromMs < 0 || ttlMs <= validFromMs) {
                throw new IllegalArgumentException("validity");
            }
        }
    }

    /** A built, unsigned request mint; {@code request} is its inbox output. */
    public record Minted(Transaction transaction, byte[] cbor, Hash32 txId, Hash32 requestId, ResolvedOutput request,
                         List<ResolvedOutput> resolvedInputs, BigInteger fee) {
        public Minted {
            cbor = cbor.clone();
            resolvedInputs = List.copyOf(resolvedInputs);
        }

        @Override
        public byte[] cbor() {
            return cbor.clone();
        }
    }

    /** A built, unsigned burn: only the fee payer signs it. */
    public record Burned(Transaction transaction, byte[] cbor, Hash32 txId, List<Hash32> requestIds,
                         BigInteger refund, List<ResolvedOutput> resolvedInputs, BigInteger fee) {
        public Burned {
            cbor = cbor.clone();
            requestIds = List.copyOf(requestIds);
            resolvedInputs = List.copyOf(resolvedInputs);
        }

        @Override
        public byte[] cbor() {
            return cbor.clone();
        }
    }

    /** How a burn proves it may burn (R2). */
    public sealed interface BurnPath permits Recorded, InExitMode {
    }

    /**
     * The records are anchored: {@code anchor} is the live pinned v2 anchor output, and {@code proofs} holds each
     * request's {@code forced/<requestId>} inclusion proof under its root (any node's; checked here and on chain).
     */
    public record Recorded(ResolvedOutput anchor, StateProof.Source proofs) implements BurnPath {
        public Recorded {
            Objects.requireNonNull(anchor, "anchor");
            Objects.requireNonNull(proofs, "proofs");
        }
    }

    /** The exit-mode thread is {@code EXIT}: {@code thread} is the domain's thread output. */
    public record InExitMode(ResolvedOutput thread) implements BurnPath {
        public InExitMode {
            Objects.requireNonNull(thread, "thread");
        }
    }

    // ------------------------------------------------------------------ R1: the request

    /** Builds the R1 request mint of {@code request}, or refuses with the reason it would fail. */
    public static Minted mint(Context context, Request request, TransactionEvaluator evaluator) {
        Pins pins = context.pins();
        checkRequest(request);
        if (context.ttlMs() - context.validFromMs() > pins.maxMintWindowMs()) {
            throw new UserExits.Refused("the validity window (" + (context.ttlMs() - context.validFromMs())
                    + " ms) is longer than the inbox's " + pins.maxMintWindowMs() + " ms");
        }
        List<ResolvedOutput> funding = context.funding().inputs();
        for (ResolvedOutput input : funding) {
            boolean own = input.paymentCredential().filter(c -> !c.script()
                    && Arrays.equals(c.hash(), request.requesterKeyHash())).isPresent();
            if (!own || !input.assets().isEmpty()) {
                throw new UserExits.Refused("fund the request from lovelace-only outputs of the requester's own key "
                        + HEX.formatHex(request.requesterKeyHash()) + ", the only key that signs it: its enterprise"
                        + " address (for a stake-key account, the enterprise address whose payment credential is the"
                        + " stake key hash, not a base address)");
            }
        }
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        for (ResolvedOutput input : funding) spent.put(input.outpoint(), input);
        ResolvedOutput.Outpoint first = spent.firstKey();
        Hash32 requestId = GatewayIds.forcedRequestId(first.txId(), first.index());
        AssetId token = AssetId.of(pins.inboxPolicyId(), requestId.bytes());
        PlutusData datum = datum(request, context.ttlMs());
        ProtocolParams pp = context.protocolParams();
        TransactionOutput inbox = PayoutTxBuilder.output(pins.inboxAddress(), BigInteger.ZERO,
                Map.of(token, BigInteger.ONE), datum);
        BigInteger inboxLovelace = PayoutTxBuilder.coveredMinAda(inbox, pp);
        inbox.getValue().setCoin(inboxLovelace);
        List<TransactionOutput> outputs = new ArrayList<>(List.of(inbox,
                PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO, Map.of(), null)));
        List<Redeemer> redeemers = new ArrayList<>(List.of(redeemer(RedeemerTag.Mint, 0, ConstrPlutusData.of(0),
                1, pp)));
        MultiAsset mint = new MultiAsset(HEX.formatHex(pins.inboxPolicyId()), List.of(
                new Asset("0x" + requestId.hex(), BigInteger.ONE)));
        Assembled built = assemble(context, new ArrayList<>(spent.values()), List.of(), outputs, redeemers, mint,
                inboxLovelace, List.of(request.requesterKeyHash()), evaluator);
        ResolvedOutput output = new ResolvedOutput(new ResolvedOutput.Outpoint(built.txId(), 0), pins.inboxAddress(),
                inboxLovelace, new TreeMap<>(Map.of(token, BigInteger.ONE)), Optional.of(serialize(datum)),
                Optional.empty());
        return new Minted(built.tx(), built.cbor(), built.txId(), requestId, output, built.resolved(), built.fee());
    }

    /** The inline datum {@code ForcedWithdrawalV1(account, vault, amount | ALL, recipient, requester, postedAtMs)}. */
    public static PlutusData datum(Request request, long postedAtMs) {
        PlutusData amount = request.amount()
                .<PlutusData>map(value -> ConstrPlutusData.of(0, BigIntPlutusData.of(value)))
                .orElse(ConstrPlutusData.of(1));
        return ConstrPlutusData.of(0, BytesPlutusData.of(request.accountId()),
                BytesPlutusData.of(request.vaultId().bytes()), amount, BytesPlutusData.of(request.recipient()),
                BytesPlutusData.of(request.requesterKeyHash()), BigIntPlutusData.of(postedAtMs));
    }

    private static void checkRequest(Request request) {
        if (request.accountId().length != ForcedWithdrawalDatumV1.ACCOUNT_BYTES) {
            throw new UserExits.Refused("the account id is 28 bytes");
        }
        if (request.requesterKeyHash().length != ForcedWithdrawalDatumV1.KEY_HASH_BYTES) {
            throw new UserExits.Refused("the requester key hash is 28 bytes");
        }
        int recipient = request.recipient().length;
        if (recipient < 1 || recipient > ForcedWithdrawalDatumV1.MAX_RECIPIENT_BYTES) {
            throw new UserExits.Refused("the recipient is 1 to 128 address bytes");
        }
        if (request.amount().filter(a -> a.signum() <= 0 || a.compareTo(Quantities.MAX_U64) > 0).isPresent()) {
            throw new UserExits.Refused("an exact amount is 1 .. 2^64 - 1; use ALL for the whole balance");
        }
    }

    // ------------------------------------------------------------------ R2: the burn

    /**
     * Builds the R2 burn of {@code requests}, one requester's inbox outputs, refunding their summed lovelace to the
     * requester's key, or refuses with the reason it would fail.
     */
    public static Burned burn(Context context, List<ResolvedOutput> requests, BurnPath path,
                              TransactionEvaluator evaluator) {
        Pins pins = context.pins();
        if (requests.isEmpty()) throw new UserExits.Refused("there is no request to burn");
        byte[] requester = null;
        BigInteger requested = BigInteger.ZERO;
        // R9: an inbox output may also carry other policies' tokens (R1 constrains only its own policy); they go back
        // to the requester with the lovelace, never to the fee payer's change.
        TreeMap<AssetId, BigInteger> carried = new TreeMap<>();
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        Map<ResolvedOutput.Outpoint, Hash32> ids = new LinkedHashMap<>();
        for (ResolvedOutput request : requests) {
            Hash32 requestId = requestId(pins, request);
            ForcedWithdrawalDatumV1 datum = request.inlineDatum().flatMap(ForcedWithdrawalDatumV1::decode)
                    .orElseThrow(() -> new UserExits.Refused("forced request " + requestId.hex() + " has no"
                            + " well-formed ForcedWithdrawalV1 datum"));
            if (requester != null && !Arrays.equals(requester, datum.requesterKeyHash())) {
                throw new UserExits.Refused("the requests name different requesters; burn each requester's requests"
                        + " in its own transaction");
            }
            requester = datum.requesterKeyHash();
            requested = requested.add(request.lovelace());
            request.assets().forEach((asset, quantity) -> {
                if (!Arrays.equals(asset.policyId(), pins.inboxPolicyId())) {
                    carried.merge(asset, quantity, BigInteger::add);
                }
            });
            if (spent.put(request.outpoint(), request) != null) {
                throw new UserExits.Refused("request " + request.outpoint() + " is listed twice");
            }
            ids.put(request.outpoint(), requestId);
        }
        List<ResolvedOutput> references = new ArrayList<>();
        Map<ResolvedOutput.Outpoint, PlutusData> spendRedeemers = new LinkedHashMap<>();
        switch (path) {
            case Recorded recorded -> {
                AnchorObservationV1.Anchored anchor = liveAnchor(pins, recorded.anchor());
                references.add(recorded.anchor());
                ids.forEach((outpoint, requestId) -> {
                    String what = "the record forced/" + requestId.hex();
                    StateProof proof = recorded.proofs().inclusion(pins.forcedKey(requestId)).orElseThrow(() ->
                            new UserExits.Refused(what + " is not proved under the live anchor's root (height "
                                    + anchor.height() + "): wait until an anchor covers the record, or ask another"
                                    + " node"));
                    if (!Arrays.equals(proof.key(), pins.forcedKey(requestId))
                            || !EnterExitMode.provesUnder(proof, anchor.stateRoot())) {
                        throw new UserExits.Refused("the proof is not of " + what + " under the live anchor's root"
                                + " (height " + anchor.height() + ")");
                    }
                    spendRedeemers.put(outpoint, ConstrPlutusData.of(0, proof.toPlutusData()));
                });
            }
            case InExitMode exit -> {
                ResolvedOutput thread = exit.thread();
                if (!isThread(thread, pins.exitPolicyId())) {
                    throw new UserExits.Refused("the output is not this domain's exit-mode thread");
                }
                if (!UserExits.mode(thread).exit()) {
                    throw new UserExits.Refused("the domain is not in exit mode: burn a request with its anchored"
                            + " record instead");
                }
                references.add(thread);
                ids.keySet().forEach(outpoint -> spendRedeemers.put(outpoint, ConstrPlutusData.of(1)));
            }
        }
        for (ResolvedOutput input : context.funding().inputs()) {
            if (!input.assets().isEmpty() || input.paymentCredential().map(ResolvedOutput.PaymentCredential::script)
                    .orElse(true)) {
                throw new UserExits.Refused("the fee and collateral come from key-held, lovelace-only inputs: the burn"
                        + " may spend no script input but the inbox's");
            }
            if (spent.put(input.outpoint(), input) != null) {
                throw new UserExits.Refused("a funding input is also a request");
            }
        }
        ProtocolParams pp = context.protocolParams();
        TransactionOutput refund = PayoutTxBuilder.output(pins.keyAddress(requester), requested, carried, null);
        BigInteger supplement = PayoutTxBuilder.coveredMinAda(refund, pp).subtract(requested).max(BigInteger.ZERO);
        refund.getValue().setCoin(requested.add(supplement));
        List<TransactionOutput> outputs = new ArrayList<>(List.of(refund,
                PayoutTxBuilder.output(context.funding().changeAddress(), BigInteger.ZERO, Map.of(), null)));
        List<ResolvedOutput.Outpoint> order = new ArrayList<>(spent.keySet());
        int scripts = spendRedeemers.size() + 1;
        List<Redeemer> redeemers = new ArrayList<>();
        spendRedeemers.forEach((outpoint, data) -> redeemers.add(redeemer(RedeemerTag.Spend, order.indexOf(outpoint),
                data, scripts, pp)));
        redeemers.add(redeemer(RedeemerTag.Mint, 0, ConstrPlutusData.of(1), scripts, pp));
        List<Asset> burned = new ArrayList<>();
        ids.values().stream().sorted().forEach(id -> burned.add(new Asset("0x" + id.hex(), BigInteger.ONE.negate())));
        MultiAsset mint = new MultiAsset(HEX.formatHex(pins.inboxPolicyId()), burned);
        Assembled built = assemble(context, new ArrayList<>(spent.values()), references, outputs, redeemers, mint,
                supplement, List.of(), evaluator);
        return new Burned(built.tx(), built.cbor(), built.txId(), List.copyOf(ids.values()), refund.getValue()
                .getCoin(), built.resolved(), built.fee());
    }

    /** The request id of an inbox output: the name of its one request token, at the exact inbox address. */
    public static Hash32 requestId(Pins pins, ResolvedOutput request) {
        if (!request.sameAddress(pins.inboxAddress())) {
            throw new UserExits.Refused("output " + request.outpoint() + " is not at the forced inbox address");
        }
        List<AssetId> tokens = request.assets().keySet().stream()
                .filter(asset -> Arrays.equals(asset.policyId(), pins.inboxPolicyId())).toList();
        if (tokens.size() != 1 || !request.quantityOf(tokens.getFirst()).equals(BigInteger.ONE)
                || tokens.getFirst().assetName().length != Hash32.BYTES) {
            throw new UserExits.Refused("output " + request.outpoint() + " carries no single forced-request token");
        }
        return Hash32.of(tokens.getFirst().assetName());
    }

    private static AnchorObservationV1.Anchored liveAnchor(Pins pins, ResolvedOutput anchor) {
        VaultPins.Anchor a = pins.anchor();
        boolean pinned = anchor.quantityOf(AssetId.of(a.threadPolicyId(), a.threadAssetName())).equals(BigInteger.ONE)
                && anchor.paymentCredential().filter(c -> c.script() && Arrays.equals(c.hash(), a.scriptHash()))
                .isPresent();
        if (!pinned) throw new UserExits.Refused("the anchor output is not this chain's pinned anchor thread");
        return anchor.inlineDatum().flatMap(datum -> GatewayDatums.acceptedAnchorV2(datum, a.genesisId(),
                        a.applicationId(), a.commitmentProfile(), a.formatFingerprint()))
                .orElseThrow(() -> new UserExits.Refused("the anchor's datum is not this chain's v2 anchor"));
    }

    // ------------------------------------------------------------------ assembly

    private record Assembled(Transaction tx, byte[] cbor, Hash32 txId, List<ResolvedOutput> resolved,
                             BigInteger fee) {
    }

    private static Redeemer redeemer(RedeemerTag tag, int index, PlutusData data, int scripts, ProtocolParams pp) {
        ExUnits placeholder = ExUnits.builder()
                .mem(new BigInteger(pp.getMaxTxExMem()).divide(BigInteger.valueOf(scripts)))
                .steps(new BigInteger(pp.getMaxTxExSteps()).divide(BigInteger.valueOf(scripts))).build();
        return Redeemer.builder().tag(tag).index(BigInteger.valueOf(index)).data(data).exUnits(placeholder).build();
    }

    private static Assembled assemble(Context context, List<ResolvedOutput> inputs, List<ResolvedOutput> references,
                                      List<TransactionOutput> outputs, List<Redeemer> redeemers, MultiAsset mint,
                                      BigInteger supplement, List<byte[]> requiredSigners,
                                      TransactionEvaluator evaluator) {
        Pins pins = context.pins();
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        inputs.forEach(input -> spent.put(input.outpoint(), input));
        Map<ResolvedOutput.Outpoint, ResolvedOutput> resolved = new LinkedHashMap<>(spent);
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> referenced = new TreeMap<>();
        boolean referencedScript = false;
        for (ResolvedOutput ref : context.scriptRefs()) {
            if (ref.referenceScript().filter(s -> Arrays.equals(s.scriptHash(), pins.inboxPolicyId())).isPresent()) {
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
                    + " forced inbox script is neither given nor referenced"));
            if (!Arrays.equals(EnterExitMode.scriptHash(script), pins.inboxPolicyId())) {
                throw new PayoutTxBuilder.BuildException("the given script is not the pinned forced inbox");
            }
            witnesses.setPlutusV3Scripts(new ArrayList<>(List.of(script)));
        }
        ResolvedOutput collateral = context.funding().inputs().stream()
                .max((a, b) -> a.lovelace().compareTo(b.lovelace())).orElseThrow();
        TransactionBody body = TransactionBody.builder()
                .inputs(spent.keySet().stream().map(PayoutTxBuilder::input).toList())
                .outputs(outputs)
                .fee(BigInteger.ZERO)
                .ttl(context.ttlSlot())
                .validityStartInterval(context.validFromSlot())
                .mint(new ArrayList<>(List.of(mint)))
                .collateral(List.of(PayoutTxBuilder.input(collateral.outpoint())))
                .referenceInputs(new ArrayList<>(referenced.keySet().stream().map(PayoutTxBuilder::input).toList()))
                .requiredSigners(requiredSigners.stream().map(byte[]::clone).toList())
                .build();
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        BigInteger fee = PayoutTxBuilder.balance(tx, 1, context.funding(), supplement, collateral, resolved.values(),
                context.protocolParams(), evaluator, 0);
        byte[] cbor = PayoutTxBuilder.serialize(tx);
        return new Assembled(tx, cbor, Hash32.ofHex(TransactionUtil.getTxHash(tx)), List.copyOf(resolved.values()),
                fee);
    }

    private static byte[] serialize(PlutusData data) {
        try {
            return data.serializeToBytes();
        } catch (Exception failure) {
            throw new PayoutTxBuilder.BuildException("datum serialization", failure);
        }
    }

    private static byte[] hash28(byte[] value, String name) {
        if (value == null || value.length != 28) throw new IllegalArgumentException(name + " is 28 bytes");
        return value.clone();
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }

    /**
     * The inbox's exit-mode rule: exactly one token of {@code exitPolicyId}, at quantity 1, at the enterprise script
     * address whose hash is that token's name (carrier-token provenance). The inbox cannot pin the thread validator's
     * hash, which takes the inbox's policy id.
     */
    static boolean isThread(ResolvedOutput thread, byte[] exitPolicyId) {
        List<Map.Entry<AssetId, BigInteger>> tokens = thread.assets().entrySet().stream()
                .filter(entry -> Arrays.equals(entry.getKey().policyId(), exitPolicyId)).toList();
        if (tokens.size() != 1 || !BigInteger.ONE.equals(tokens.getFirst().getValue())) return false;
        byte[] address = thread.address();
        return address.length == 29 && ((address[0] & 0xff) >>> 4) == 7
                && Arrays.equals(Arrays.copyOfRange(address, 1, 29), tokens.getFirst().getKey().assetName());
    }
}
