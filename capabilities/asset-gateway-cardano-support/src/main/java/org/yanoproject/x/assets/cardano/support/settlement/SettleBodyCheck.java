package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.plutus.spec.CostMdls;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The member body check of ADR-059 D8h §1 for a co-signed {@code Settle}, run by every member before it signs and by
 * the owner before it signs its own body (r7, I28). It is a pure function of the full unsigned transaction, the
 * member's own L1 UTxO view and its own committed state, and fails closed: anything it cannot positively verify is
 * refused.
 *
 * <ol start="0">
 *   <li>The request is the full unsigned transaction: no vkey witnesses; the member recomputes
 *       {@code script_data_hash} from the witnessed redeemers and datums and refuses a missing or different one. The
 *       request must be in the form this library re-serializes it to, byte for byte, so the hash the member signs is
 *       the id of exactly the transaction it received. Its validity interval is bounded by the member's own L1 time:
 *       a TTL is required, at most {@link #MAX_TTL_AHEAD_MS} past the member's tip, and the start at most
 *       {@link #MAX_START_SKEW_MS} after it, so a signature cannot be stockpiled for later use.</li>
 *   <li>Every input and collateral input resolves in the member's own view, and none is locked by the member's own
 *       key, so its witness authorizes nothing else.</li>
 *   <li>At least one input is at the pinned vault address; the only script inputs are this vault's own (at its exact
 *       address) and exactly one shard input carrying this vault's shard thread token; collateral is key-locked.</li>
 *   <li>Mint, certificates, withdrawals, votes and proposals are empty; the reference inputs include the pinned, live
 *       anchor (its datum accepted against the pinned identity) and the exit-mode thread in {@code NORMAL}.</li>
 *   <li>(§1 step 5) The lead vault input carries {@code Settle}, every other vault input the same redeemer or
 *       {@code Follow}, and the shard inserts exactly the paid ids. Every claim is one of the member's own
 *       {@code RESERVED} {@code USER_WITHDRAWAL} claims of this vault, with exactly the committed fields, reserved at
 *       or below the referenced anchor's height (V12). The outputs satisfy V5-V7 against those committed leaves: output
 *       {@code i} pays {@code claim[i]}'s recipient its exact asset quantity and at least its {@code vaultLovelace},
 *       output {@code k} is the exact continuation with the exact value equation, and no other output pays the vault.
 *       Vault inputs are accepted custody (V10). The shard input holds only its thread token, and exactly one output
 *       pays the shard script: at the exact shard address, with only lovelace (at least the input's) and the thread
 *       token, no reference script, and the datum {@code ShardDatumV1(1, shard, root)} whose root is the fold of the
 *       redeemer's inserts from the input's root ({@link ShardFold}). The domain status leaf is {@code ACTIVE}.</li>
 *   <li>The required signers name at least the referenced anchor's threshold of distinct members (V9).</li>
 * </ol>
 */
public final class SettleBodyCheck {
    /**
     * How far past the member's own L1 tip a body's TTL may lie: the owner's validity window (at most 10 minutes) plus
     * {@link #MAX_START_SKEW_MS} of clock skew between the owner and the member (review M4-F2's bound, reused).
     */
    public static final long MAX_TTL_AHEAD_MS = 900_000;
    /** How far past the member's own L1 tip a body's validity start may lie. */
    public static final long MAX_START_SKEW_MS = 300_000;

    private SettleBodyCheck() {
    }

    /**
     * The member's own L1 time in slots, read from its own clock and pinned slot length, that bounds a body's
     * validity interval.
     */
    public record Tip(long slot, long slotLengthMs) {
        public Tip {
            if (slot < 0 || slotLengthMs < 1) throw new IllegalArgumentException("tip slot and slot length");
        }

        long slotsWithin(long millis) {
            return millis / slotLengthMs;
        }
    }

    /** Why a body was refused; the {@code BodyRefusal} pattern of the script-anchor co-sign service. */
    public record Refusal(Kind kind, String detail) {
        public enum Kind {
            /** An input is not in this member's UTxO view: an availability problem, not a forged body. */
            UNRESOLVED_INPUT("unresolvable-input"),
            /** The body is unsafe to sign. */
            HAZARD("hazard"),
            /**
             * The body's validity interval is not bounded by this member's own L1 time: a TTL too far past its tip, or
             * a start after it. A member whose clock lags the owner's by more than the skew refuses honest bodies, so
             * this kind is reported apart, as the script-anchor service's {@code l1-tip-bound}.
             */
            L1_TIP_BOUND("l1-tip-bound");

            private final String label;

            Kind(String label) {
                this.label = label;
            }

            public String label() {
                return label;
            }
        }

        static Refusal unresolved(String detail) {
            return new Refusal(Kind.UNRESOLVED_INPUT, detail);
        }

        static Refusal hazard(String detail) {
            return new Refusal(Kind.HAZARD, detail);
        }

        static Refusal tipBound(String detail) {
            return new Refusal(Kind.L1_TIP_BOUND, detail);
        }
    }

    /** The member's committed state: its claims and its domain status leaf. */
    public interface Committed {
        Optional<SettlementQueries.ClaimView> claim(Hash32 claimId);

        Optional<DomainStatusV1> domainStatus();
    }

    /** A verified body: the hash to sign, the paid ids in order, and the referenced anchor. */
    public record Verified(byte[] bodyHash, List<Hash32> claimIds, int shardIndex,
                           AnchorObservationV1.Anchored anchor) {
        public Verified {
            bodyHash = bodyHash.clone();
            claimIds = List.copyOf(claimIds);
        }

        @Override
        public byte[] bodyHash() {
            return bodyHash.clone();
        }
    }

    /** Either a verified body or a refusal. */
    public sealed interface Outcome permits Signable, Refused {
    }

    public record Signable(Verified verified) implements Outcome {
    }

    public record Refused(Refusal refusal) implements Outcome {
    }

    /**
     * Checks one co-sign request.
     *
     * @param ownKeyHash the 28-byte hash of this member's signing key
     * @param l1View     this member's own L1 UTxO view (unspent outputs only)
     */
    public static Outcome check(byte[] fullUnsignedTx, VaultPins pins, byte[] ownKeyHash,
                                Function<ResolvedOutput.Outpoint, Optional<ResolvedOutput>> l1View,
                                Committed committed, CostMdls costModels, Tip tip) {
        return guarded(() -> checkOrThrow(fullUnsignedTx, pins, ownKeyHash, l1View, committed, costModels, tip));
    }

    /** Runs one check, turning a step's refusal, or any decoding failure, into a {@link Refused} outcome. */
    static Outcome guarded(java.util.function.Supplier<Outcome> check) {
        try {
            return check.get();
        } catch (BodyChecks.RefusedException refused) {
            return new Refused(refused.refusal());
        } catch (RuntimeException malformed) {
            return new Refused(Refusal.hazard("the request does not decode: " + malformed.getMessage()));
        }
    }

    private static BodyChecks.RefusedException hazard(String detail) {
        return BodyChecks.hazard(detail);
    }

    private static Outcome checkOrThrow(byte[] fullUnsignedTx, VaultPins pins, byte[] ownKeyHash,
                                        Function<ResolvedOutput.Outpoint, Optional<ResolvedOutput>> l1View,
                                        Committed committed, CostMdls costModels, Tip tip) {
        // §0: the request form, its validity interval and its script data hash.
        Transaction tx = BodyChecks.requestForm(fullUnsignedTx, costModels, tip);
        TransactionBody body = tx.getBody();
        var witnesses = tx.getWitnessSet();

        // §3: nothing but spends.
        BodyChecks.onlySpends(body);

        // §1, §2: every input resolves; only this vault's inputs and one shard input are script-locked.
        TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> spent = new TreeMap<>();
        List<ResolvedOutput> vaultInputs = new ArrayList<>();
        ResolvedOutput shardInput = null;
        int shardIndex = -1;
        for (TransactionInput input : body.getInputs()) {
            ResolvedOutput resolved = BodyChecks.resolve(input, l1View);
            if (spent.put(resolved.outpoint(), resolved) != null) throw hazard("duplicate input");
            ResolvedOutput.PaymentCredential credential = BodyChecks.credential(resolved, ownKeyHash);
            if (!credential.script()) continue;
            if (Arrays.equals(credential.hash(), pins.vaultScriptHash())) {
                if (!resolved.sameAddress(pins.vaultAddress())) throw hazard("a vault input is off the exact address");
                if (!PayoutTxBuilder.accepted(resolved, pins)) throw hazard("a vault input is not accepted custody");
                vaultInputs.add(resolved);
            } else if (Arrays.equals(credential.hash(), pins.shardScriptHash()) && shardInput == null) {
                shardIndex = shardTokenIndex(resolved, pins);
                if (shardIndex < 0 || !resolved.sameAddress(pins.shardAddress())) {
                    throw hazard("the shard input does not carry exactly one of this vault's thread tokens");
                }
                if (!PayoutTxBuilder.shardOnly(resolved, pins, shardIndex)) {
                    throw hazard("the shard input holds a native asset besides its thread token");
                }
                shardInput = resolved;
            } else {
                throw hazard("it spends a script input other than this vault and its one shard");
            }
        }
        if (vaultInputs.isEmpty()) throw hazard("no input is at the pinned vault address");
        if (shardInput == null) throw hazard("no shard input");
        BodyChecks.keyCollateral(body, l1View, ownKeyHash);

        // §3: the pinned live anchor and the exit-mode thread, both referenced.
        AnchorObservationV1.Anchored anchor = BodyChecks.pinnedAnchorInNormalMode(body, pins, l1View);

        // §1 step 5: the redeemers.
        List<ResolvedOutput.Outpoint> order = new ArrayList<>(spent.keySet());
        Map<ResolvedOutput.Outpoint, PlutusData> redeemers = BodyChecks.spendRedeemers(witnesses, order);
        Set<ResolvedOutput.Outpoint> scripted = new HashSet<>();
        vaultInputs.forEach(in -> scripted.add(in.outpoint()));
        scripted.add(shardInput.outpoint());
        if (!redeemers.keySet().equals(scripted)) throw hazard("redeemers do not match the script inputs");
        ResolvedOutput.Outpoint lead = order.stream().filter(outpoint -> vaultInputs.stream()
                .anyMatch(in -> in.outpoint().equals(outpoint))).findFirst().orElseThrow();
        PlutusData leadRedeemer = redeemers.get(lead);
        GatewayPlutus.DecodedSettle settle;
        try {
            if (pins.openVault()) {
                // ADR-065 D12: Settle(claims, shard, lane); the lane is the one these pins were derived for, so every
                // input below is accepted custody of redeemer.lane and every claim leaf names laneId(redeemer.lane).
                OpenVaultPlutus.DecodedSettle open = OpenVaultPlutus.decodeSettle(leadRedeemer);
                if (!open.lane().equals(pins.asset())) throw hazard("Settle names another lane");
                settle = open.settle();
            } else {
                settle = GatewayPlutus.decodeSettle(leadRedeemer);
            }
        } catch (BodyChecks.RefusedException refused) {
            throw refused;
        } catch (RuntimeException notSettle) {
            throw hazard("the lead vault input does not carry Settle");
        }
        for (ResolvedOutput vault : vaultInputs) {
            PlutusData data = redeemers.get(vault.outpoint());
            if (!vault.outpoint().equals(lead) && !GatewayPlutus.isFollow(data) && !data.equals(leadRedeemer)) {
                throw hazard("a vault input carries another action");
            }
        }
        List<Hash32> ids = settleAction(pins, vaultInputs, shardInput, shardIndex, settle,
                redeemers.get(shardInput.outpoint()), body.getOutputs(), committed, anchor);
        BodyChecks.quorumOfRequiredSigners(body, anchor);
        byte[] bodyHash = HexFormat.of().parseHex(TransactionUtil.getTxHash(tx));
        return new Signable(new Verified(bodyHash, ids, shardIndex, anchor));
    }

    /**
     * The {@code Settle} action of §1 step 5, shared by the native vault and a CIP-113 vault (ADR-061 D13): the
     * shard inserts exactly the paid ids and folds to the shard continuation; every claim is one of the member's own
     * {@code RESERVED} user claims of this vault with exactly the committed fields, reserved at or below the referenced
     * anchor (V12); the domain is {@code ACTIVE}; and the outputs satisfy V5 to V7: output {@code i} pays
     * {@code claim[i]}, output {@code k} is the exact continuation, and no other output pays the vault. A CIP-113
     * payout of the asset goes to a key-owned smart wallet of the pinned deployment (D7), and no other output is at
     * the vault smart wallet or has {@code h} as its payment credential (V15). Returns the paid ids in order.
     */
    static List<Hash32> settleAction(VaultPins pins, List<ResolvedOutput> vaultInputs, ResolvedOutput shardInput,
                                     int shardIndex, GatewayPlutus.DecodedSettle settle, PlutusData shardRedeemer,
                                     List<TransactionOutput> outputs, Committed committed,
                                     AnchorObservationV1.Anchored anchor) {
        List<GatewayPlutus.RedeemerClaim> claims = settle.claims();
        if (claims.isEmpty() || claims.size() > pins.maxSettleBatch()) throw hazard("batch size outside the profile");
        if (settle.shardIndex() != shardIndex) throw hazard("Settle names another shard");
        List<Hash32> ids = claims.stream().map(GatewayPlutus.RedeemerClaim::claimId).toList();
        if (new HashSet<>(ids).size() != ids.size()) throw hazard("a claim is paid twice");
        List<Hash32> inserts;
        try {
            inserts = GatewayPlutus.decodeShardInserts(shardRedeemer);
        } catch (RuntimeException malformed) {
            throw hazard("the shard redeemer does not decode");
        }
        if (!inserts.equals(ids)) throw hazard("the shard inserts differ from the paid claims");
        byte[] shardRoot = shardInput.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .filter(datum -> datum.shardIndex() == settle.shardIndex())
                .map(datum -> datum.nullifierRoot().bytes())
                .orElseThrow(() -> hazard("the shard input has no shard datum of its index"));
        byte[] postInsertRoot = ShardFold.postInsertRoot(shardRoot, shardIndex, shardRedeemer)
                .orElseThrow(() -> hazard("the shard inserts do not fold from the shard input's root"));

        // Every claim is a committed, RESERVED user claim of this vault, with exactly these fields (V12 included).
        DomainStatusV1 status = committed.domainStatus().orElseThrow(() -> hazard("no committed domain status"));
        if (status.status() != DomainStatusV1.Status.ACTIVE) throw hazard("the domain is not ACTIVE");
        List<ClaimLeafV1> leaves = new ArrayList<>();
        for (GatewayPlutus.RedeemerClaim claim : claims) {
            if (SettlementBatchV1.shardOf(claim.claimId()) != shardIndex) throw hazard("claim of another shard");
            SettlementQueries.ClaimView view = committed.claim(claim.claimId())
                    .orElseThrow(() -> hazard("unknown claim " + claim.claimId()));
            ClaimLeafV1 leaf = view.leaf();
            if (view.status().status() != ClaimStatus.RESERVED) throw hazard("claim " + claim.claimId() + " is resolved");
            if (leaf.kind() != ClaimKind.USER_WITHDRAWAL) throw hazard("a governed claim in Settle");
            if (!leaf.vaultId().equals(pins.vaultId())) {
                throw hazard(pins.openVault() ? "a claim of another lane or vault" : "a claim of another vault");
            }
            if (!leafMatches(leaf, claim, pins.asset())) throw hazard("claim fields differ from the committed leaf");
            if (leaf.reservedHeight() > anchor.height()) {
                throw hazard("claim " + claim.claimId() + " is reserved above the referenced anchor (V12)");
            }
            leaves.add(leaf);
        }

        // V5-V7 against the committed leaves.
        int k = leaves.size();
        if (outputs.size() <= k) throw hazard("too few outputs");
        BigInteger quantity = BigInteger.ZERO;
        BigInteger vaultLovelace = BigInteger.ZERO;
        for (int i = 0; i < k; i++) {
            ClaimLeafV1 leaf = leaves.get(i);
            TransactionOutput out = outputs.get(i);
            byte[] raw = addressBytes(out);
            Optional<ResolvedOutput.PaymentCredential> credential = ResolvedOutput.paymentCredential(raw);
            BigInteger claimQuantity = leaf.value().quantityOf(pins.asset());
            if (!Arrays.equals(raw, leaf.recipient()) || credential.isEmpty() || !payable(pins, raw, credential.get(),
                    claimQuantity.signum() > 0)) {
                throw hazard("output " + i + " does not pay claim " + leaf.claimId() + "'s recipient");
            }
            Map<AssetId, BigInteger> assets = assets(out);
            boolean amounts = pins.adaVault()
                    ? assets.isEmpty() && out.getValue().getCoin().compareTo(claimQuantity) >= 0
                    : assets.equals(claimQuantity.signum() == 0 ? Map.of() : Map.of(pins.asset(), claimQuantity))
                    && out.getValue().getCoin().compareTo(leaf.vaultLovelace()) >= 0;
            if (!amounts) throw hazard("output " + i + " does not pay claim " + leaf.claimId() + "'s amount");
            quantity = quantity.add(claimQuantity);
            vaultLovelace = vaultLovelace.add(leaf.vaultLovelace());
        }
        BigInteger inLovelace = vaultInputs.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO,
                BigInteger::add);
        BigInteger inAsset = vaultInputs.stream().map(in -> pins.adaVault() ? BigInteger.ZERO : in.quantityOf(pins.asset()))
                .reduce(BigInteger.ZERO, BigInteger::add);
        TransactionOutput continuation = outputs.get(k);
        BigInteger expectedLovelace = inLovelace.subtract(pins.adaVault() ? quantity : vaultLovelace);
        BigInteger expectedAsset = pins.adaVault() ? BigInteger.ZERO : inAsset.subtract(quantity);
        Map<AssetId, BigInteger> continuationAssets = assets(continuation);
        boolean continuationValid = Arrays.equals(addressBytes(continuation), pins.vaultAddress())
                && continuation.getScriptRef() == null
                && continuation.getValue().getCoin().equals(expectedLovelace)
                && expectedLovelace.compareTo(pins.continuationFloor()) >= 0
                && continuationAssets.equals(expectedAsset.signum() == 0 ? Map.of() : Map.of(pins.asset(), expectedAsset))
                && continuation.getInlineDatum() != null
                && continuationIds(pins, continuation.getInlineDatum()).equals(Optional.of(ids));
        if (!continuationValid) throw hazard("output " + k + " is not the exact vault continuation");
        TransactionOutput shardContinuation = null;
        for (int i = 0; i < outputs.size(); i++) {
            Optional<ResolvedOutput.PaymentCredential> credential =
                    ResolvedOutput.paymentCredential(addressBytes(outputs.get(i)));
            if (credential.isEmpty() || !credential.get().script()) continue;
            if (i != k && Arrays.equals(addressBytes(outputs.get(i)), pins.vaultAddress())) {
                throw hazard("another output pays the vault");
            }
            if (i != k && paysVault(pins, addressBytes(outputs.get(i)), credential.get())) {
                throw hazard("another output pays the vault");
            }
            if (Arrays.equals(credential.get().hash(), pins.shardScriptHash())) {
                if (shardContinuation != null) throw hazard("two outputs pay the shard script");
                shardContinuation = outputs.get(i);
            }
        }
        if (shardContinuation == null) throw hazard("no shard continuation");
        boolean shardValid = Arrays.equals(addressBytes(shardContinuation), pins.shardAddress())
                && shardContinuation.getScriptRef() == null
                && assets(shardContinuation).equals(Map.of(pins.shardToken(shardIndex), BigInteger.ONE))
                && shardContinuation.getValue().getCoin().compareTo(shardInput.lovelace()) >= 0
                && shardContinuation.getInlineDatum() != null
                && GatewayDatums.shardDatum(datumBytes(shardContinuation.getInlineDatum()))
                .equals(Optional.of(new GatewayDatums.ShardDatum(shardIndex, Hash32.of(postInsertRoot))));
        if (!shardValid) throw hazard("the shard continuation is not the exact post-insert shard");
        return ids;
    }

    /**
     * A payout recipient (D7, 059-D7): a key payment address; for a CIP-113 vault, a claim of the asset pays only a
     * key-owned smart wallet of the pinned deployment, and a lovelace-only claim either of them.
     */
    private static boolean payable(VaultPins pins, byte[] raw, ResolvedOutput.PaymentCredential credential,
                                   boolean carriesAsset) {
        if (pins.programmable().isEmpty()) return !credential.script();
        ProgrammableVaultTxAssembler.Deployment deployment = pins.programmable().get().deployment();
        boolean smartWallet = org.yanoproject.x.assets.contracts.CardanoAddresses.payableSmartWallet(raw,
                deployment.plbHash(), deployment.networkId());
        return smartWallet || (!carriesAsset && !credential.script());
    }

    /** An output that pays the vault other than its continuation: its script hash, or for CIP-113 also {@code e}. */
    private static boolean paysVault(VaultPins pins, byte[] raw, ResolvedOutput.PaymentCredential credential) {
        if (Arrays.equals(credential.hash(), pins.vaultScriptHash())) return true;
        if (pins.open().map(o -> Arrays.equals(credential.hash(), o.exitDelegateHash())).orElse(false)) return true;
        return pins.programmable().map(p -> Arrays.equals(credential.hash(), p.exitDelegateHash())).orElse(false);
    }

    private static boolean leafMatches(ClaimLeafV1 leaf, GatewayPlutus.RedeemerClaim claim, AssetId asset) {
        BigInteger quantity = leaf.value().quantityOf(asset);
        boolean onlyVaultAsset = leaf.value().isEmpty() || leaf.value().isOnly(asset);
        return onlyVaultAsset
                && leaf.claimId().equals(claim.claimId())
                && claim.kind() == leaf.kind().code()
                && quantity.equals(claim.quantity())
                && leaf.vaultLovelace().equals(claim.vaultLovelace())
                && Arrays.equals(leaf.recipient(), claim.recipient())
                && leaf.reservedHeight() == claim.reservedHeight()
                && leaf.reservedAtMs() == claim.reservedAtMs();
    }

    static int shardTokenIndex(ResolvedOutput shard, VaultPins pins) {
        int found = -1;
        for (Map.Entry<AssetId, BigInteger> entry : shard.assets().entrySet()) {
            AssetId asset = entry.getKey();
            if (!Arrays.equals(asset.policyId(), pins.shardPolicyId())) continue;
            int index = ShardBackend.shardIndexOf(asset.assetName(), pins.vaultScriptHash());
            if (found >= 0 || index < 0 || !entry.getValue().equals(BigInteger.ONE)) return -1;
            found = index;
        }
        return found < SettlementBatchV1.SHARDS ? found : -1;
    }

    private static byte[] datumBytes(PlutusData datum) {
        try {
            return datum.serializeToBytes();
        } catch (Exception malformed) {
            return new byte[0];
        }
    }

    /**
     * The ids of the continuation datum the pins require: {@code VaultContinuationV1(ids)} for a dedicated vault, and
     * {@code LaneContinuationV1(laneId, ids)} of this lane for the open vault (ADR-065 D4); empty for anything else.
     */
    private static Optional<List<Hash32>> continuationIds(VaultPins pins, PlutusData datum) {
        try {
            if (!pins.openVault()) return Optional.of(GatewayPlutus.decodeContinuation(datum));
            OpenVaultPlutus.ContinuationDatum lane = OpenVaultPlutus.decodeLaneContinuation(datum);
            return lane.laneId().equals(pins.vaultId()) ? Optional.of(lane.ids()) : Optional.empty();
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    static byte[] addressBytes(TransactionOutput out) {
        return new Address(out.getAddress()).getBytes();
    }

    static Map<AssetId, BigInteger> assets(TransactionOutput out) {
        Map<AssetId, BigInteger> assets = new TreeMap<>();
        if (out.getValue().getMultiAssets() == null) return assets;
        for (MultiAsset multi : out.getValue().getMultiAssets()) {
            for (var token : multi.getAssets()) {
                if (token.getValue().signum() == 0) continue;
                assets.merge(AssetId.of(HexFormat.of().parseHex(multi.getPolicyId()), token.getNameAsBytes()),
                        token.getValue(), BigInteger::add);
            }
        }
        return assets;
    }
}
