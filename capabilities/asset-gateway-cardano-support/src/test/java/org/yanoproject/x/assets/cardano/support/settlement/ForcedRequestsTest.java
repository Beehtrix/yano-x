package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_SLOT;

/**
 * ADR-059 D8g R1/R2 and ADR-065 D18, the user's side of the forced inbox: a withdrawal request, a D18 release request,
 * the burn of recorded requests (with each record's inclusion proof under the live anchor) and the exit-mode burn,
 * each built and evaluated against the applied {@code ForcedInboxValidator}; and every unmet precondition refused
 * with its reason before anything is built.
 */
class ForcedRequestsTest {
    static final long WINDOW = 600_000;
    static final byte[] REQUESTER = PayoutWorld.filled(28, 0xa7);
    static final byte[] REQUESTER_ADDRESS = PayoutWorld.cat(new byte[] {0x60}, REQUESTER);
    static final byte[] ACCOUNT = PayoutWorld.filled(28, 0xac);
    static final Program INBOX = inbox(ProofKeyLayout.standalone());
    static final PlutusV3Script SCRIPT = JulcScriptAdapter.fromProgram(INBOX);
    static final byte[] INBOX_HASH = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(INBOX));

    /** The forced inbox of these worlds' parameters, applied with {@code layout}'s forced key prefix. */
    static Program inbox(ProofKeyLayout layout) {
        return inbox(layout, PayoutWorld.APPLICATION);
    }

    /** The same inbox under an anchor that carries {@code anchorApplication} (a composite chain's machine id). */
    static Program inbox(ProofKeyLayout layout, byte[] anchorApplication) {
        return OpenVaultWorld.template("ForcedInboxValidator").applyParams(
                PlutusData.bytes(PayoutWorld.DOMAIN.bytes()), PlutusData.bytes(PayoutWorld.ANCHOR_POLICY),
                PlutusData.bytes(PayoutWorld.ANCHOR_NAME), PlutusData.bytes(PayoutWorld.ANCHOR_HASH),
                PlutusData.bytes(PayoutWorld.GENESIS.bytes()), PlutusData.bytes(anchorApplication),
                PlutusData.bytes(PayoutWorld.PROFILE), PlutusData.bytes(PayoutWorld.FINGERPRINT),
                PlutusData.bytes(PayoutWorld.EXIT_POLICY), PlutusData.bytes(layout.forcedKeyPrefix()),
                PlutusData.integer(WINDOW));
    }

    final OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
    final ForcedRequests.Pins pins = new ForcedRequests.Pins(INBOX_HASH, 0, WINDOW, OpenVaultWorld.FORCED_PREFIX,
            world.pins.anchor(), PayoutWorld.EXIT_POLICY);
    int seed = 0x30;

    ResolvedOutput own(long lovelace) {
        return world.add(new ResolvedOutput(PayoutWorld.outpoint(seed++, 0), REQUESTER_ADDRESS,
                BigInteger.valueOf(lovelace), new TreeMap<>(), Optional.empty(), Optional.empty()));
    }

    ForcedRequests.Context context(List<ResolvedOutput> funding, long windowMs) {
        return new ForcedRequests.Context(pins, Optional.of(SCRIPT), List.of(), new PayoutTxBuilder.Funding(funding,
                REQUESTER_ADDRESS), NOW_SLOT, NOW_SLOT + windowMs / 1_000, NOW_MS, NOW_MS + windowMs,
                PayoutWorld.PARAMS);
    }

    ForcedRequests.Context feeContext() {
        return new ForcedRequests.Context(pins, Optional.of(SCRIPT), List.of(), new PayoutTxBuilder.Funding(
                List.of(world.fee), PayoutWorld.FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 300, NOW_MS, NOW_MS + 300_000,
                PayoutWorld.PARAMS);
    }

    /** Evaluates every script of the transaction and checks value conservation, minted and burned tokens included. */
    void evaluate(Transaction tx, byte[] cbor, List<ResolvedOutput> resolved) {
        Result<List<EvaluationResult>> result;
        try {
            result = world.evaluator().evaluateTx(cbor, PayoutTxBuilder.utxos(resolved));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        assertThat(result.isSuccessful()).as(String.valueOf(result.getResponse())).isTrue();
        Map<String, BigInteger> balance = new TreeMap<>();
        for (var input : tx.getBody().getInputs()) {
            ResolvedOutput spent = resolved.stream().filter(out -> out.outpoint().txIdHex().equals(
                    input.getTransactionId()) && out.outpoint().index() == input.getIndex()).findFirst().orElseThrow();
            balance.merge("lovelace", spent.lovelace(), BigInteger::add);
            spent.assets().forEach((asset, quantity) -> balance.merge(asset.toString(), quantity, BigInteger::add));
        }
        if (tx.getBody().getMint() != null) {
            for (var multi : tx.getBody().getMint()) {
                for (var token : multi.getAssets()) {
                    balance.merge(AssetId.of(HexFormat.of().parseHex(multi.getPolicyId()), token.getNameAsBytes())
                            .toString(), token.getValue(), BigInteger::add);
                }
            }
        }
        balance.merge("lovelace", tx.getBody().getFee().negate(), BigInteger::add);
        for (var out : tx.getBody().getOutputs()) {
            balance.merge("lovelace", out.getValue().getCoin().negate(), BigInteger::add);
            if (out.getValue().getMultiAssets() == null) continue;
            for (var multi : out.getValue().getMultiAssets()) {
                for (var token : multi.getAssets()) {
                    balance.merge(AssetId.of(HexFormat.of().parseHex(multi.getPolicyId()), token.getNameAsBytes())
                            .toString(), token.getValue().negate(), BigInteger::add);
                }
            }
        }
        balance.forEach((unit, rest) -> assertThat(rest).as(unit).isZero());
    }

    ForcedRequests.Minted mint(ForcedRequests.Request request) {
        ForcedRequests.Minted minted = ForcedRequests.mint(context(List.of(own(10_000_000)), 300_000), request,
                world.evaluator());
        evaluate(minted.transaction(), minted.cbor(), minted.resolvedInputs());
        world.add(minted.request());
        return minted;
    }

    ForcedRequests.Request withdrawal(Optional<BigInteger> amount) {
        return ForcedRequests.Request.withdrawal(ACCOUNT, OpenVaultWorld.LANE_A_ID, amount,
                PayoutWorld.cat(new byte[] {0x61}, PayoutWorld.filled(28, 0x55)), REQUESTER);
    }

    // ------------------------------------------------------------------ R1

    @Test
    void aWithdrawalRequestIsMintedAtTheInboxSignedOnlyByTheRequester() {
        ForcedRequests.Minted minted = mint(withdrawal(Optional.of(BigInteger.valueOf(40))));
        Hash32 first = minted.resolvedInputs().stream().map(ResolvedOutput::outpoint).sorted().findFirst()
                .map(ResolvedOutput.Outpoint::txId).orElseThrow();
        assertThat(minted.requestId()).isEqualTo(GatewayIds.forcedRequestId(first, 0));
        assertThat(minted.transaction().getBody().getRequiredSigners()).singleElement()
                .satisfies(signer -> assertThat(signer).isEqualTo(REQUESTER));
        assertThat(minted.request().sameAddress(pins.inboxAddress())).isTrue();
        assertThat(minted.request().quantityOf(AssetId.of(INBOX_HASH, minted.requestId().bytes())))
                .isEqualTo(BigInteger.ONE);
        ForcedWithdrawalDatumV1 datum = ForcedWithdrawalDatumV1.decode(minted.request().inlineDatum().orElseThrow())
                .orElseThrow();
        assertThat(datum.postedAtMs()).isEqualTo(NOW_MS + 300_000);
        assertThat(datum.amount()).contains(BigInteger.valueOf(40));
        assertThat(ForcedRequests.requestId(pins, minted.request())).isEqualTo(minted.requestId());
    }

    @Test
    void aD18ReleaseRequestNamesTheDepositAndAll() {
        Hash32 depositId = GatewayIds.depositId(OpenVaultWorld.OPEN_ID, Hash32.of(PayoutWorld.filled(32, 0x44)), 2);
        ForcedRequests.Minted minted = mint(ForcedRequests.Request.release(pins, ACCOUNT, depositId, REQUESTER));
        ForcedWithdrawalDatumV1 datum = ForcedWithdrawalDatumV1.decode(minted.request().inlineDatum().orElseThrow())
                .orElseThrow();
        assertThat(datum.vaultId()).isEqualTo(depositId);
        assertThat(datum.all()).isTrue();
        assertThat(datum.recipient()).isEqualTo(REQUESTER_ADDRESS);
    }

    @Test
    void mintPreconditionsAreRefusedWithTheirReason() {
        assertThatThrownBy(() -> ForcedRequests.mint(context(List.of(own(10_000_000)), WINDOW + 1_000),
                withdrawal(Optional.empty()), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("validity window");
        assertThatThrownBy(() -> ForcedRequests.mint(new ForcedRequests.Context(pins, Optional.of(SCRIPT), List.of(),
                new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 300,
                NOW_MS, NOW_MS + 300_000, PayoutWorld.PARAMS), withdrawal(Optional.empty()), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("requester's own key")
                .hasMessageContaining("stake-key account");
        assertThatThrownBy(() -> ForcedRequests.mint(context(List.of(own(10_000_000)), 300_000),
                withdrawal(Optional.of(BigInteger.ZERO)), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("use ALL");
        assertThatThrownBy(() -> ForcedRequests.mint(context(List.of(own(10_000_000)), 300_000),
                ForcedRequests.Request.withdrawal(ACCOUNT, OpenVaultWorld.LANE_A_ID, Optional.empty(), new byte[0],
                        REQUESTER), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("recipient");
    }

    /** The inbox really runs: a {@code postedAtMs} other than the validity upper bound fails evaluation. */
    @Test
    void theInboxRejectsAPostedTimeOtherThanTheUpperBound() {
        ForcedRequests.Context skewed = new ForcedRequests.Context(pins, Optional.of(SCRIPT), List.of(),
                new PayoutTxBuilder.Funding(List.of(own(10_000_000)), REQUESTER_ADDRESS), NOW_SLOT, NOW_SLOT + 300,
                NOW_MS, NOW_MS + 299_000, PayoutWorld.PARAMS);
        assertThatThrownBy(() -> ForcedRequests.mint(skewed, withdrawal(Optional.empty()), world.evaluator()))
                .isInstanceOf(PayoutTxBuilder.BuildException.class).hasMessageContaining("Mint[0]");
    }

    // ------------------------------------------------------------------ R2

    @Test
    void recordedRequestsOfOneRequesterBurnTogetherWithOneSummedRefund() {
        ForcedRequests.Minted one = mint(withdrawal(Optional.of(BigInteger.TEN)));
        ForcedRequests.Minted two = mint(withdrawal(Optional.empty()));
        for (ForcedRequests.Minted minted : List.of(one, two)) {
            world.state.put(pins.forcedKey(minted.requestId()), new byte[] {(byte) 0x85, 1, 0, 0x40, 0, 7});
        }
        world.reanchor(1_001);
        ForcedRequests.Burned burned = ForcedRequests.burn(feeContext(), List.of(one.request(), two.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(key))),
                world.evaluator());
        evaluate(burned.transaction(), burned.cbor(), burned.resolvedInputs());
        assertThat(burned.requestIds()).containsExactly(one.requestId(), two.requestId());
        BigInteger requested = one.request().lovelace().add(two.request().lovelace());
        assertThat(burned.refund()).isEqualTo(requested);
        var refund = burned.transaction().getBody().getOutputs().getFirst();
        assertThat(SettleBodyCheck.addressBytes(refund)).isEqualTo(REQUESTER_ADDRESS);
        assertThat(burned.transaction().getBody().getRequiredSigners()).isNullOrEmpty();
    }

    /** R9: another policy's token on a request output goes back to the requester with the refund. */
    @Test
    void otherTokensOnARequestGoBackToTheRequester() {
        ForcedRequests.Minted minted = mint(withdrawal(Optional.empty()));
        AssetId extra = AssetId.of(PayoutWorld.filled(28, 0x3e), new byte[] {0x01});
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>(minted.request().assets());
        assets.put(extra, BigInteger.valueOf(7));
        ResolvedOutput carrying = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x7d, 0), pins.inboxAddress(),
                minted.request().lovelace(), assets, minted.request().inlineDatum(), Optional.empty()));
        world.state.put(pins.forcedKey(minted.requestId()), new byte[] {1});
        world.reanchor(1_001);
        ForcedRequests.Burned burned = ForcedRequests.burn(feeContext(), List.of(carrying),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(key))),
                world.evaluator());
        evaluate(burned.transaction(), burned.cbor(), burned.resolvedInputs());
        var refund = burned.transaction().getBody().getOutputs().getFirst();
        assertThat(SettleBodyCheck.addressBytes(refund)).isEqualTo(REQUESTER_ADDRESS);
        assertThat(SettleBodyCheck.assets(refund)).containsEntry(extra, BigInteger.valueOf(7)).hasSize(1);
        assertThat(refund.getValue().getCoin()).isGreaterThanOrEqualTo(carrying.lovelace());
    }

    /**
     * ADR-066 D8 item 3: the ledger of the composite component {@code payments} records a request at the component's
     * physical {@code forced/} key; its inbox is the same validator applied with that prefix (another policy). A
     * request is minted at it, and recorded requests burn with their inclusion proofs under the anchor.
     */
    @Test
    void aCompositeComponentsInboxMintsARequestAndBurnsItsRecord() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        Program composite = inbox(layout);
        byte[] hash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(composite));
        assertThat(hash).isNotEqualTo(INBOX_HASH);
        PlutusV3Script script = JulcScriptAdapter.fromProgram(composite);
        ForcedRequests.Pins componentPins = new ForcedRequests.Pins(hash, 0, WINDOW, layout.forcedKeyPrefix(),
                world.pins.anchor(), PayoutWorld.EXIT_POLICY);
        ForcedRequests.Context minting = new ForcedRequests.Context(componentPins, Optional.of(script), List.of(),
                new PayoutTxBuilder.Funding(List.of(own(10_000_000)), REQUESTER_ADDRESS), NOW_SLOT, NOW_SLOT + 300,
                NOW_MS, NOW_MS + 300_000, PayoutWorld.PARAMS);
        ForcedRequests.Minted minted = ForcedRequests.mint(minting, withdrawal(Optional.of(BigInteger.valueOf(40))),
                world.evaluator());
        evaluate(minted.transaction(), minted.cbor(), minted.resolvedInputs());
        world.add(minted.request());
        assertThat(minted.request().sameAddress(componentPins.inboxAddress())).isTrue();

        byte[] record = new byte[] {(byte) 0x85, 1, 0, 0x40, 0, 7};
        byte[] local = localForcedKey(minted.requestId());
        assertThat(componentPins.forcedKey(minted.requestId())).isEqualTo(layout.physicalKey(local));
        world.state.put(componentPins.forcedKey(minted.requestId()), record);
        world.reanchor(1_001);
        ForcedRequests.Context burning = new ForcedRequests.Context(componentPins, Optional.of(script), List.of(),
                new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 300,
                NOW_MS, NOW_MS + 300_000, PayoutWorld.PARAMS);
        ForcedRequests.Burned burned = ForcedRequests.burn(burning, List.of(minted.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(key))),
                world.evaluator());
        evaluate(burned.transaction(), burned.cbor(), burned.resolvedInputs());
        assertThat(burned.requestIds()).containsExactly(minted.requestId());

        // A record at the ledger's local key, which a composite never writes, does not burn it.
        ForcedRequests.Minted other = ForcedRequests.mint(new ForcedRequests.Context(componentPins,
                Optional.of(script), List.of(), new PayoutTxBuilder.Funding(List.of(own(10_000_000)),
                REQUESTER_ADDRESS), NOW_SLOT, NOW_SLOT + 300, NOW_MS, NOW_MS + 300_000, PayoutWorld.PARAMS),
                withdrawal(Optional.empty()), world.evaluator());
        world.add(other.request());
        byte[] otherLocal = localForcedKey(other.requestId());
        world.state.put(otherLocal, record);
        world.reanchor(1_002);
        assertThatThrownBy(() -> ForcedRequests.burn(burning, List.of(other.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(otherLocal))),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("the proof is not of");
    }

    /** The ledger's local {@code ap/forced/<RequestId>} key, which a composite component's state never holds. */
    private static byte[] localForcedKey(Hash32 requestId) {
        return PayoutWorld.cat(ProofKeyLayout.standalone().forcedKeyPrefix(), requestId.bytes());
    }

    @Test
    void anUnrecordedRequestOrAProofOfAnotherKeyIsRefused() {
        ForcedRequests.Minted minted = mint(withdrawal(Optional.empty()));
        world.reanchor(1_001);
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(minted.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.empty()), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("wait until an anchor covers");
        world.state.put(pins.forcedKey(Hash32.of(PayoutWorld.filled(32, 0x99))), new byte[] {1});
        world.reanchor(1_002);
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(minted.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(pins.forcedKey(
                        Hash32.of(PayoutWorld.filled(32, 0x99)))))), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("the proof is not of");
        // A recorded burn references this chain's pinned anchor only.
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(minted.request()),
                new ForcedRequests.Recorded(world.fee, key -> Optional.empty()), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("pinned anchor");
    }

    @Test
    void inExitModeAnyRequestBurnsWithoutARecord() {
        ForcedRequests.Minted minted = mint(withdrawal(Optional.empty()));
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(minted.request()),
                new ForcedRequests.InExitMode(world.exitMode), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not in exit mode");
        ResolvedOutput exit;
        try {
            exit = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x6f, 0), world.exitMode.address(),
                    world.exitMode.lovelace(), world.exitMode.assets(), Optional.of(ConstrPlutusData.of(1,
                    BytesPlutusData.of(world.state.root()), BigIntPlutusData.of(1_000), BigIntPlutusData.of(NOW_MS))
                    .serializeToBytes()), Optional.empty()));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        ForcedRequests.Burned burned = ForcedRequests.burn(feeContext(), List.of(minted.request()),
                new ForcedRequests.InExitMode(exit), world.evaluator());
        evaluate(burned.transaction(), burned.cbor(), burned.resolvedInputs());
    }

    @Test
    void burnPreconditionsAreRefusedWithTheirReason() {
        ForcedRequests.Minted mine = mint(withdrawal(Optional.empty()));
        ResolvedOutput other = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x7e, 0), pins.inboxAddress(),
                BigInteger.valueOf(2_000_000), PayoutWorld.assets(AssetId.of(INBOX_HASH, PayoutWorld.filled(32, 0x7e)),
                1), Optional.of(serialize(ForcedRequests.datum(ForcedRequests.Request.withdrawal(ACCOUNT,
                OpenVaultWorld.LANE_A_ID, Optional.empty(), REQUESTER_ADDRESS, PayoutWorld.filled(28, 0x01)),
                NOW_MS))), Optional.empty()));
        ForcedRequests.InExitMode normal = new ForcedRequests.InExitMode(world.exitMode);
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(mine.request(), other), normal,
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("different requesters");
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(world.fee), normal, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not at the forced inbox address");
        assertThatThrownBy(() -> ForcedRequests.burn(feeContext(), List.of(), normal, world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("no request");
        ResolvedOutput scriptFee = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x7f, 0), pins.inboxAddress(),
                BigInteger.valueOf(5_000_000), new TreeMap<>(), Optional.empty(), Optional.empty()));
        ForcedRequests.Context scriptFunded = new ForcedRequests.Context(pins, Optional.of(SCRIPT), List.of(),
                new PayoutTxBuilder.Funding(List.of(scriptFee), PayoutWorld.FEE_ADDRESS), NOW_SLOT, NOW_SLOT + 300,
                NOW_MS, NOW_MS + 300_000, PayoutWorld.PARAMS);
        world.state.put(pins.forcedKey(mine.requestId()), new byte[] {1});
        world.reanchor(1_001);
        assertThatThrownBy(() -> ForcedRequests.burn(scriptFunded, List.of(mine.request()),
                new ForcedRequests.Recorded(world.anchor, key -> Optional.of(world.state.proof(key))),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("key-held");
    }

    private static byte[] serialize(com.bloxbean.cardano.client.plutus.spec.PlutusData data) {
        try {
            return data.serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
