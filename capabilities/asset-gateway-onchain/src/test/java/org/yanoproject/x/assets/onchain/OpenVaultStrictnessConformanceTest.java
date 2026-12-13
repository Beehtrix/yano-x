package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.Credential;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.TxCert;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * ADR-065 OV2 review round 1, on both backends:
 * <ul>
 *   <li>lane-clean is "lovelace, or exactly one native asset of the datum's lane", so a multi-asset value is never
 *       custody, even under {@code LaneContinuationV1(OpenVaultId, ids)} (S1, K2);</li>
 *   <li>strict decoding: the lane is exactly {@code Constr 0 [policy(28), name(<= 32)]}, every redeemer has exactly
 *       its D3 field count, and {@code DelegatedActionV1} is exactly {@code Constr 0 [hash, action]} (K3, S4, K4,
 *       K5);</li>
 *   <li>single-change negatives of the transaction-level rules, the delegated ones rejected by {@code e} itself (S2,
 *       S3, K6), a real ADA-lane case, and only-the-mode-changed cases;</li>
 *   <li>the K1 decision: in EXIT a deposit whose beneficiary is malformed is refundable to its own refund address.</li>
 * </ul>
 */
class OpenVaultStrictnessConformanceTest extends OpenVaultTestBase {
    private static final String E = "withdraw:e";
    private static final byte[] OTHER_KEY = filled(0x45, 28);

    /** {@code VaultId(domain, (policy, name), 1)}, hand-encoded so it also covers assets the contracts refuse. */
    static Hash32 rawLaneId(byte[] policy, byte[] name) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes("yano-asset-gateway-vault-v1\0".getBytes(StandardCharsets.US_ASCII));
        body.write(0x83);
        body.writeBytes(bstr(DOMAIN.bytes()));
        body.write(0x82);
        body.writeBytes(bstr(policy));
        body.writeBytes(bstr(name));
        body.write(0x01);
        return Hash32.of(GatewayFixtures.blake2b256(body.toByteArray()));
    }

    private static byte[] bstr(byte[] value) {
        byte[] head = value.length < 24 ? new byte[] {(byte) (0x40 | value.length)}
                : new byte[] {0x58, (byte) value.length};
        return GatewayFixtures.concat(head, value);
    }

    /** A Consolidate of lovelace-only custody of the lane {@code (policy, name)}, whatever that lane is. */
    static Supplier<Tx> consolidateLovelaceLane(byte[] policy, byte[] name) {
        return () -> {
            Hash32 lane = rawLaneId(policy, name);
            OpenConsolidate consolidate = new OpenConsolidate();
            consolidate.redeemerLane = PlutusData.constr(0, PlutusData.bytes(policy), PlutusData.bytes(name));
            consolidate.inputs = new ArrayList<>(List.of(
                    vaultInput(ref(0x61, 0), lovelace(3_000_000), laneContinuation(lane, List.of())),
                    vaultInput(ref(0x61, 1), lovelace(FLOOR), laneTopUp(lane))));
            consolidate.continuationDatum = laneContinuation(lane, List.of());
            return consolidate.tx();
        };
    }

    /**
     * A Settle of one claim from lovelace-only custody of the lane {@code (policy, name)}, whatever that lane is: the
     * claim debits {@code quantity} of the lane asset and {@code vaultLovelace} lovelace, and the payout carries
     * exactly {@code vaultLovelace} lovelace. With {@code quantity = 0} it is a credit-only claim; for the ADA "lane"
     * ({@code ("", "")}) the lane asset is lovelace itself, so {@code quantity = vaultLovelace} keeps every other rule
     * satisfied. Only the spend script runs (no delegation).
     */
    static Supplier<Tx> settleLovelaceLane(byte[] policy, byte[] name, long quantity, long vaultLovelace) {
        return () -> {
            Hash32 lane = rawLaneId(policy, name);
            byte[] recipient = GatewayFixtures.enterpriseKeyAddress(filled(0x81, 28));
            ClaimFx claim = new ClaimFx(shardId(0, 1), 0, quantity, vaultLovelace, recipient, 101, NOW - 2 * DAY);
            long inLovelace = FLOOR + vaultLovelace + 10_000_000L;
            Inserts inserts = new ShardTrie(0).seed(4).plan(List.of(claim.id()));
            Tx tx = new Tx();
            tx.spend(vaultInput(VAULT_REF, lovelace(inLovelace), laneContinuation(lane, List.of(shardId(3, 1)))),
                    settleRedeemer(List.of(claim), 0, PlutusData.constr(0, PlutusData.bytes(policy),
                            PlutusData.bytes(name))));
            tx.spend(shardInput(0, inserts), inserts.redeemer());
            tx.spend(keyInput(FEE_REF, 50_000_000L), null);
            tx.output(payTo(recipient, lovelace(vaultLovelace)));
            tx.output(out(vaultAddress(), lovelace(inLovelace - vaultLovelace), laneContinuation(lane,
                    List.of(claim.id()))));
            tx.output(shardOutput(0, inserts));
            tx.output(payTo(GatewayFixtures.enterpriseKeyAddress(filled(0xee, 28)), lovelace(40_000_000L)));
            tx.reference(anchorInput(anchorDatum(2, filled(0x55, 32), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
            tx.reference(exitModeInput(normalMode()));
            tx.signedByMembers(THRESHOLD);
            return tx;
        };
    }

    static Supplier<Tx> consolidateWith(Consumer<OpenConsolidate> change) {
        return OpenVaultDelegationConformanceTest.consolidateWith(change);
    }

    static Supplier<Tx> refund(RefundKind kind, Consumer<OpenRefund> change) {
        return OpenVaultAcceptRefundConformanceTest.refundWith(kind, change);
    }

    // ------------------------------------------------------------------ transaction changes

    static void certificate(Tx tx) {
        tx.certificates.add(new TxCert.RegStaking(new Credential.PubKeyCredential(new PubKeyHash(OTHER_KEY)),
                Optional.empty()));
    }

    static void shardMint(Tx tx) {
        tx.mint = token(SHARD_POLICY, new byte[] {0}, 1);
    }

    static void foreignScript(Tx tx) {
        tx.spend(OpenVaultAcceptRefundConformanceTest.foreignScriptInput(), null);
    }

    /** The vault output, moved to the open vault's script credential with a stake key. */
    static void stakedContinuation(Tx tx) {
        for (int i = 0; i < tx.outputs.size(); i++) {
            TxOut out = tx.outputs.get(i);
            if (out.address().equals(vaultAddress())) {
                tx.outputs.set(i, new TxOut(GatewayFixtures.scriptAddressWithStake(VAULT_HASH, OTHER_KEY), out.value(),
                        out.datum(), out.referenceScript()));
            }
        }
    }

    /** The last vault input, moved to the open vault's script credential with a stake key. */
    static void stakedVaultInput(Tx tx) {
        for (int i = tx.inputs.size() - 1; i >= 0; i--) {
            Spent spent = tx.inputs.get(i);
            TxOut out = spent.input().resolved();
            if (out.address().equals(vaultAddress())) {
                tx.inputs.set(i, new Spent(new TxInInfo(spent.input().outRef(), new TxOut(
                        GatewayFixtures.scriptAddressWithStake(VAULT_HASH, OTHER_KEY), out.value(), out.datum(),
                        out.referenceScript())), spent.redeemer()));
                return;
            }
        }
    }

    static void secondVaultOutput(Tx tx) {
        tx.output(out(vaultAddress(), lovelace(2_000_000), laneTopUp(LANE_A_ID)));
    }

    /** The first vault input carries only its datum's hash (the transaction witnesses the preimage). */
    static void datumHashCustody(Tx tx) {
        Spent spent = tx.inputs.getFirst();
        TxOut out = spent.input().resolved();
        PlutusData datum = ((OutputDatum.OutputDatumInline) out.datum()).datum();
        tx.inputs.set(0, new Spent(datumHashVaultInput(tx, spent.input().outRef(), out.value(), datum),
                spent.redeemer()));
    }

    /** The exit-mode thread, and nothing else, moved to EXIT. */
    static void exitModeOnly(Tx tx) {
        tx.references.replaceAll(r -> r.resolved().address().equals(GatewayFixtures.scriptAddress(EXIT_HASH))
                ? exitModeInput(exitMode(filled(0x55, 32))) : r);
    }

    /** The lead redeemer (and every input carrying it) replaced by {@code redeemer}. */
    static Consumer<Tx> leadRedeemer(java.util.function.UnaryOperator<PlutusData> change) {
        return tx -> {
            PlutusData lead = tx.inputs.getFirst().redeemer();
            PlutusData replacement = change.apply(lead);
            tx.replaceRedeemer(lead, replacement);
            for (int i = 0; i < tx.scriptWithdrawals.size(); i++) {
                ScriptWithdrawal w = tx.scriptWithdrawals.get(i);
                tx.scriptWithdrawals.set(i, new ScriptWithdrawal(w.hash(), w.amount(), delegatedAction(replacement)));
            }
        };
    }

    static PlutusData withField(PlutusData data, PlutusData extra) {
        PlutusData.ConstrData constr = (PlutusData.ConstrData) data;
        List<PlutusData> fields = new ArrayList<>(constr.fields());
        fields.add(extra);
        return PlutusData.constr(constr.tag(), fields.toArray(new PlutusData[0]));
    }

    static PlutusData withTag(PlutusData data, int tag) {
        return PlutusData.constr(tag, ((PlutusData.ConstrData) data).fields().toArray(new PlutusData[0]));
    }

    /** The lane field (the last) of a lane-carrying redeemer replaced by {@code lane}. */
    static PlutusData withLane(PlutusData redeemer, PlutusData lane) {
        PlutusData.ConstrData constr = (PlutusData.ConstrData) redeemer;
        List<PlutusData> fields = new ArrayList<>(constr.fields());
        fields.set(fields.size() - 1, lane);
        return PlutusData.constr(constr.tag(), fields.toArray(new PlutusData[0]));
    }

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        Supplier<Tx> settle = () -> settle().tx();
        Supplier<Tx> exit = () -> exit().tx();
        Supplier<Tx> accept = () -> new OpenAccept().tx();
        Supplier<Tx> balanceExit = () -> new OpenBalanceExit().tx();
        Supplier<Tx> consolidate = () -> new OpenConsolidate().tx();
        Supplier<Tx> released = refund(RefundKind.RELEASED, r -> { });
        Supplier<Tx> uncredited = refund(RefundKind.UNCREDITED, r -> { });
        Supplier<Tx> absent = refund(RefundKind.ABSENT, r -> { });
        PlutusData laneA = laneData(LANE_A);

        // ---- S1 / K2: lane-clean is one asset of the datum's lane, never a multi-asset value
        c.add(ok("K2: LaneContinuationV1(OpenVaultId) over two assets is not custody: a governed SweepExit takes it",
                () -> {
                    OpenSweep sweep = new OpenSweep();
                    sweep.datum = laneContinuation(OPEN_ID, List.of());
                    return sweep.tx();
                }));
        c.add(ok("K2: LaneContinuationV1(OpenVaultId, ids) over two assets is sweepable", () -> {
            OpenSweep sweep = new OpenSweep();
            sweep.datum = laneContinuation(OPEN_ID, List.of(shardId(0, 9)));
            return sweep.tx();
        }));
        c.add(bad("K2: Settle naming lane A spends a lane-A look-alike with an extra asset", () -> {
            OpenPayout payout = settle();
            payout.extraInputs.add(vaultInput(ref(0x61, 9), value(2_000_000, LANE_A, 4, STRAY, 1),
                    laneContinuation(LANE_A_ID, List.of())));
            return payout.tx();
        }));
        c.add(badAt("K2: Consolidate of a lane-A look-alike with an extra asset", E, consolidateWith(k ->
                k.inputs.add(vaultInput(ref(0x61, 2), value(2_000_000, LANE_A, 4, STRAY, 1),
                        laneContinuation(LANE_A_ID, List.of()))))));

        // ---- strict lane decoding (K3, S4)
        c.add(bad("K3: Settle with the lane under constructor 1", post(settle, leadRedeemer(r ->
                withLane(r, withTag(laneA, 1))))));
        c.add(bad("K3: Settle with a third lane field", post(settle, leadRedeemer(r ->
                withLane(r, withField(laneA, PlutusData.integer(0)))))));
        c.add(bad("K3: AcceptCosigned with the lane under constructor 1", post(accept, leadRedeemer(r ->
                withLane(r, withTag(laneA, 1))))));
        c.add(badAt("K3: BalanceExit with the lane under constructor 1", E, post(balanceExit, leadRedeemer(r ->
                withLane(r, withTag(laneA, 1))))));
        c.add(badAt("K3: Consolidate with a third lane field", E, post(consolidate, leadRedeemer(r ->
                withLane(r, withField(laneA, PlutusData.integer(0)))))));
        byte[] policy = filled(0x7d, 28);
        c.add(ok("K3: a lane name of 32 bytes", consolidateLovelaceLane(policy, filled(0x41, 32))));
        c.add(badAt("K3: a lane name of 33 bytes", E, consolidateLovelaceLane(policy, filled(0x41, 33))));
        c.add(ok("9: the ADA-lane shape with lane A is valid (lovelace-only custody)",
                consolidateLovelaceLane(LANE_A.policyId(), LANE_A.assetName())));
        c.add(badAt("9: a real ADA lane: custody and continuation under VaultId(domain, (\"\", \"\"), 1)", E,
                consolidateLovelaceLane(new byte[0], new byte[0])));
        // S5: the spend script's own lane checks, each a single change next to a passing twin (no delegation).
        String spend = "spend:" + HexFormatShort.of(VAULT_REF);
        c.add(ok("S5: Settle from lovelace-only lane-A custody (credit-only claim)",
                settleLovelaceLane(LANE_A.policyId(), LANE_A.assetName(), 0, 1_500_000)));
        c.add(ok("S5: Settle from lovelace-only custody of a lane with a 32-byte name",
                settleLovelaceLane(policy, filled(0x41, 32), 0, 1_500_000)));
        c.add(badAt("S5: Settle from lovelace-only custody of a lane with a 33-byte name", spend,
                settleLovelaceLane(policy, filled(0x41, 33), 0, 1_500_000)));
        c.add(badAt("S5: a real ADA lane in Settle: custody and continuation under VaultId(domain, (\"\", \"\"), 1)",
                spend, settleLovelaceLane(new byte[0], new byte[0], 1_500_000, 1_500_000)));
        c.add(ok("9: VaultId(domain, ADA, 1) is the hand-encoded ADA lane id", () -> {
            assertAdaLaneId();
            return consolidateLovelaceLane(LANE_A.policyId(), LANE_A.assetName()).get();
        }));

        // ---- exact arities (K4, K5)
        c.add(bad("K4: Settle with an extra field", post(settle, leadRedeemer(r -> withField(r,
                PlutusData.integer(0))))));
        c.add(bad("K4: Exit with an extra field", post(exit, leadRedeemer(r -> withField(r, PlutusData.integer(0))))));
        c.add(bad("K4: AcceptCosigned without its lane", post(accept, leadRedeemer(r -> PlutusData.constr(3)))));
        c.add(bad("K4: RefundReleased with an extra field", post(released, leadRedeemer(r -> withField(r,
                PlutusData.integer(0))))));
        c.add(bad("K4: RefundUncredited with an extra field", post(uncredited, leadRedeemer(r -> withField(r,
                PlutusData.integer(0))))));
        c.add(bad("K4: RefundAbsent with an extra field", post(absent, leadRedeemer(r -> withField(r,
                PlutusData.integer(0))))));
        c.add(bad("K4: BalanceExit with an extra field", post(balanceExit, leadRedeemer(r -> withField(r,
                PlutusData.integer(0))))));
        c.add(badAt("K5: DelegatedActionV1 under constructor 1", E, post(consolidate, tx -> tx.scriptWithdrawals.set(
                0, new ScriptWithdrawal(DELEGATE_HASH, 0, withTag(tx.scriptWithdrawals.getFirst().redeemer(), 1))))));
        c.add(badAt("K5: DelegatedActionV1 with a third field", E, post(consolidate, tx -> tx.scriptWithdrawals.set(
                0, new ScriptWithdrawal(DELEGATE_HASH, 0, withField(tx.scriptWithdrawals.getFirst().redeemer(),
                        PlutusData.integer(0)))))));
        c.add(bad("An unknown constructor 11 with a RefundReleased payload, in NORMAL", post(released,
                leadRedeemer(r -> withTag(r, 11)))));

        // ---- S2 / K6: delegated actions, rejected by e itself
        List<Object[]> delegated = List.of(new Object[] {"RefundAbsent", absent},
                new Object[] {"RefundUncredited", uncredited}, new Object[] {"BalanceExit", balanceExit},
                new Object[] {"Consolidate", consolidate});
        for (Object[] d : delegated) {
            String name = (String) d[0];
            @SuppressWarnings("unchecked")
            Supplier<Tx> base = (Supplier<Tx>) d[1];
            c.add(badAt("S2: " + name + " with a certificate", E, post(base,
                    OpenVaultStrictnessConformanceTest::certificate)));
            c.add(badAt("S2: " + name + " with a shard-policy mint", E, post(base,
                    OpenVaultStrictnessConformanceTest::shardMint)));
            c.add(badAt("S2: " + name + " with another script input", E, post(base,
                    OpenVaultStrictnessConformanceTest::foreignScript)));
        }
        c.add(badAt("S2: Consolidate with a vault input at a staked address", E, post(consolidate,
                OpenVaultStrictnessConformanceTest::stakedVaultInput)));
        c.add(badAt("S2: BalanceExit with a vault input at a staked address", E, () -> {
            OpenBalanceExit exitTx = new OpenBalanceExit();
            exitTx.followers = 1;
            Tx tx = exitTx.tx();
            stakedVaultInput(tx);
            return tx;
        }));
        c.add(badAt("S2: BalanceExit without the holder's signature", E, post(balanceExit, tx -> tx.signers.clear())));
        c.add(badAt("S2: Consolidate continuation at a staked address", E, post(consolidate,
                OpenVaultStrictnessConformanceTest::stakedContinuation)));

        // ---- S3 / K6: the spend script's transaction rules
        for (Object[] d : List.of(new Object[] {"Settle", settle}, new Object[] {"Exit", exit},
                new Object[] {"AcceptCosigned", accept})) {
            String name = (String) d[0];
            @SuppressWarnings("unchecked")
            Supplier<Tx> base = (Supplier<Tx>) d[1];
            c.add(bad("S3: " + name + " with a certificate", post(base,
                    OpenVaultStrictnessConformanceTest::certificate)));
            c.add(bad("S3: " + name + " with an extra withdrawal", post(base, tx -> tx.withdrawal = true)));
            c.add(bad("S3: " + name + " with a shard-policy mint", post(base,
                    OpenVaultStrictnessConformanceTest::shardMint)));
            c.add(bad("S3: " + name + " continuation at a staked address", post(base,
                    OpenVaultStrictnessConformanceTest::stakedContinuation)));
            c.add(bad("S3: " + name + " with a second vault output", post(base,
                    OpenVaultStrictnessConformanceTest::secondVaultOutput)));
        }
        c.add(bad("S3: Settle over datum-hash custody", post(settle,
                OpenVaultStrictnessConformanceTest::datumHashCustody)));
        c.add(bad("S3: Exit over datum-hash custody", post(exit,
                OpenVaultStrictnessConformanceTest::datumHashCustody)));
        c.add(bad("S3: AcceptCosigned of a datum-hash deposit", post(accept,
                OpenVaultStrictnessConformanceTest::datumHashCustody)));
        c.add(bad("S3: an immature Exit claim", () -> {
            OpenPayout payout = exit();
            payout.claims = new ArrayList<>(payout.claims.stream().map(claim -> claim.withAtMs(NOW - HOUR)).toList());
            return payout.tx();
        }));
        c.add(bad("S3: an Exit claim of a disallowed kind (SWEEP_UNATTRIBUTED)", () -> {
            OpenPayout payout = exit();
            payout.claims = new ArrayList<>(List.of(payout.claims.getFirst().withKind(1)));
            return payout.tx();
        }));
        c.add(bad("S3: a Settle claim of a disallowed kind (SWEEP_OPERATIONAL)", () -> {
            OpenPayout payout = settle();
            payout.claims = new ArrayList<>(List.of(payout.claims.getFirst().withKind(2)));
            return payout.tx();
        }));
        c.add(bad("S3: AcceptCosigned with a shard input", post(accept, tx -> tx.spend(
                OpenVaultAcceptRefundConformanceTest.shardDust(), null))));

        // ---- only the mode changed
        c.add(bad("Settle in EXIT, only the mode changed", post(settle,
                OpenVaultStrictnessConformanceTest::exitModeOnly)));
        c.add(bad("RefundReleased in EXIT, only the mode changed", post(released,
                OpenVaultStrictnessConformanceTest::exitModeOnly)));

        // ---- K1 decision (ADR-065): EXIT refunds a deposit whose beneficiary is malformed
        c.add(ok("K1 decision: in EXIT, RefundUncredited refunds a deposit with a malformed beneficiary to its own "
                + "refund address", refund(RefundKind.UNCREDITED, r -> r.datum = PlutusData.constr(0,
                PlutusData.integer(7), PlutusData.bytes(REFUND_ADDRESS), PlutusData.bytes(REFUND_KEY)))));
        c.add(ok("K1 decision: in EXIT, RefundUncredited refunds a deposit with a short beneficiary", refund(
                RefundKind.UNCREDITED, r -> r.datum = PlutusData.constr(0, PlutusData.bytes(filled(0xa1, 5)),
                        PlutusData.bytes(REFUND_ADDRESS), PlutusData.bytes(REFUND_KEY)))));
        return c;
    }

    private static void assertAdaLaneId() {
        org.assertj.core.api.Assertions.assertThat(rawLaneId(new byte[0], new byte[0]))
                .isEqualTo(GatewayIds.vaultId(DOMAIN, AssetId.ADA, 1));
        org.assertj.core.api.Assertions.assertThat(rawLaneId(LANE_A.policyId(), LANE_A.assetName()))
                .isEqualTo(LANE_A_ID);
    }

    @TestFactory
    Stream<DynamicTest> reviewRoundOne() {
        return dynamic(cases());
    }
}
