package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * ADR-059 D8g §7, design §2.1 (R12, R17), Codex E6-E8: the shared fixture for the payments client's wallet proof
 * saving ({@code examples/payments-client}), and the proof that the set it names works in the exit builder.
 *
 * <p>{@code wallet-export-scenario-v1.json} holds:</p>
 * <ul>
 *   <li>{@code keyVectors}: the physical state keys a client derives, per layout (standalone and the composite
 *       component {@code payments}), each from the support module's own derivation: exit leaf, claim leaf and status,
 *       claim sequence and index, domain status, forced record, a dedicated vault's deposit
 *       ({@code DedicatedUserExits.depositKey}) and an open-vault lane deposit ({@code OpenVaultTxBuilder.depositKey},
 *       scoped by {@code laneOf(assets)});</li>
 *   <li>{@code scenario}: a standalone open-vault world anchored at height 1,001, from the holder's side: the vaults,
 *       the account's balances (lane B listed with zero amounts), every output at the open vault and the forced inbox,
 *       node-shaped proof envelopes of every state key and of every derived key without a record, and
 *       {@code expectedKeys}: {@code FrozenSnapshotPlan.openVault} for the holder with both lanes named, plus the
 *       domain status and the holder's pending forced request.</li>
 * </ul>
 *
 * <p>The test computes everything and compares it with the file; on a mismatch it writes what it computed to
 * {@code build/wallet-export-scenario-v1.json} for review. A second test builds an {@code ANCHORED} snapshot of
 * exactly {@code expectedKeys}, enters exit mode, and asks discovery with no node: the other depositor's credited
 * lane output is accepted by proof, and the holder's balance exit, claim exit and refund are ready.</p>
 */
class WalletExportScenarioTest {
    static final Path FILE = Path.of(System.getProperty("exitapp.test.resources", "src/test/resources"))
            .resolve("wallet-export-scenario-v1.json");
    static final Path OUT = Path.of(System.getProperty("exitapp.test.resources", "src/test/resources"))
            .getParent().getParent().getParent().resolve("build/wallet-export-scenario-v1.json");
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final long HEIGHT = 1_001;
    /** The holder: claim seed 4 pays {@code 0x60 ‖ filled(28, 0x84)}. */
    static final byte[] HOLDER = filled(28, 0x84);
    static final byte[] OTHER = filled(28, 0x45);
    static final PayoutConfirmation PAYOUTS = new PayoutConfirmation(AssetPaymentsContract.PREFIX, "payouts", DOMAIN,
            DAY, vault -> Optional.empty());

    /** The world, and what the holder's side reads of it. */
    record Scenario(ExitAppFixtures.Open world, ClaimLeafV1 claim, ResolvedOutput otherCredited,
                    ResolvedOutput holderUncredited, ResolvedOutput holderUnrecorded, ResolvedOutput request,
                    Hash32 requestId, byte[] account) {
    }

    static Scenario scenario() {
        ExitAppFixtures.Open o = new ExitAppFixtures.Open(OpenVaultBackend.AIKEN);
        ProofKeyLayout layout = ProofKeyLayout.standalone();
        byte[] account = WalletIdentity.paymentAccount(HOLDER, 0);
        Hash32 laneA = o.pins().laneId(LANE_A);
        o.put(Codec.concat(layout.exitKeyPrefix(), laneA.bytes(), account),
                new ExitLeafV1(HOLDER, laneA, BigInteger.valueOf(90), BigInteger.valueOf(1_500_000)).encode());
        // Another depositor's credited lane-A deposit, not yet accepted into custody (R17).
        ResolvedOutput otherCredited = o.deposit(LANE_A, 40, 3_000_000);
        o.record(otherCredited, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE);
        // The holder's own deposits: one recorded uncredited, one never recorded (R12).
        ResolvedOutput holderUncredited = holderDeposit(o, LANE_A, 7, 0);
        o.record(holderUncredited, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.UNKNOWN_BENEFICIARY);
        ResolvedOutput holderUnrecorded = holderDeposit(o, LANE_B, 5, 1);
        // A pending forced withdrawal of the holder at the inbox, with no record yet.
        ForcedRequests.Request forced = ForcedRequests.Request.withdrawal(account, laneA, Optional.empty(),
                Codec.enterpriseKey(HOLDER, 0), HOLDER);
        byte[] name = filled(32, 0x2f);
        ResolvedOutput request = o.add(new ResolvedOutput(outpoint(0x5f, 0), Codec.enterpriseScript(STAND_IN_INBOX, 0),
                BigInteger.valueOf(3_000_000), new TreeMap<>(Map.of(AssetId.of(STAND_IN_INBOX, name), BigInteger.ONE)),
                Optional.of(ExitAppFixtures.forcedDatum(forced, NOW_MS - HOUR)), Optional.empty()));
        // A reserved claim paying the holder, with its status and the claim index.
        ClaimLeafV1 claim = o.claim(LANE_A, 6, 4);
        o.put(layout.physicalKey(PAYOUTS.claimStatusKey(claim.claimId())),
                SettlementRecords.ClaimStatusV1.reserved(claim.claimId(), 900).encode());
        o.put(layout.physicalKey(AssetPaymentsContract.claimSequenceKey()), PaymentsRecords.encodeU64s(1));
        o.put(layout.physicalKey(AssetPaymentsContract.claimIndexKey(0)), claim.claimId().bytes());
        o.anchor(List.of(claim), HEIGHT);
        return new Scenario(o, claim, otherCredited, holderUncredited, holderUnrecorded, request, Hash32.of(name),
                account);
    }

    /** A deposit refundable to the holder's key ({@code DepositDatumV1}: beneficiary, refund address, refund key). */
    static ResolvedOutput holderDeposit(ExitAppFixtures.Open o, AssetId lane, long quantity, int index) {
        byte[] datum = new DepositDatumV1(filled(28, 0x33), Codec.enterpriseKey(HOLDER, 0), HOLDER).encode();
        return o.add(new ResolvedOutput(outpoint(0x5e, index), o.pins().address(), BigInteger.valueOf(2_500_000),
                new TreeMap<>(Map.of(lane, BigInteger.valueOf(quantity))), Optional.of(datum), Optional.empty()));
    }

    /** The keys a saved set must hold: the plan, the domain status, and the holder's pending forced request. */
    static List<byte[]> expectedKeys(Scenario s, List<ResolvedOutput> openOutputs) {
        ExitAppFixtures.Open o = s.world();
        Set<String> seen = new LinkedHashSet<>();
        List<byte[]> keys = new ArrayList<>();
        for (FrozenSnapshotPlan.Entry entry : FrozenSnapshotPlan.openVault(o.pins(),
                List.of(new FrozenSnapshotPlan.Holder(HOLDER, s.account())), List.of(LANE_A, LANE_B),
                List.of(s.claim()), openOutputs)) {
            if (seen.add(Codec.hex(entry.key()))) keys.add(entry.key());
        }
        ProofKeyLayout layout = ProofKeyLayout.standalone();
        for (byte[] key : List.of(layout.domainStatusKey(), Codec.concat(layout.forcedKeyPrefix(),
                s.requestId().bytes()))) {
            if (seen.add(Codec.hex(key))) keys.add(key);
        }
        return keys;
    }

    static ObjectNode output(ResolvedOutput out) {
        ObjectNode node = JSON.createObjectNode();
        node.put("txId", out.outpoint().txIdHex());
        node.put("index", out.outpoint().index());
        if (out.inlineDatum().isPresent()) node.put("datumHex", Codec.hex(out.inlineDatum().get()));
        else node.putNull("datumHex");
        ArrayNode units = node.putArray("units");
        out.assets().keySet().forEach(asset -> units.add(Codec.unit(asset)));
        node.put("lovelace", out.lovelace().toString());
        return node;
    }

    static ObjectNode vector(ArrayNode vectors, String layout, String kind) {
        ObjectNode vector = vectors.addObject();
        vector.put("layout", layout);
        vector.put("kind", kind);
        return vector;
    }

    /** The keys a client derives, from the support module's own derivations, under {@code layout}. */
    static void keyVectors(ArrayNode out, ProofKeyLayout layout, String name, ExitAppFixtures.Open open,
                           ExitAppFixtures.Dedicated dedicated) {
        byte[] account = WalletIdentity.paymentAccount(HOLDER, 0);
        Hash32 lane = open.pins().laneId(LANE_A);
        Hash32 claimId = Hash32.of(filled(32, 0x6c));
        Hash32 requestId = Hash32.of(filled(32, 0x2f));
        ObjectNode exit = vector(out, name, "exitLeaf");
        exit.put("vaultId", lane.hex()).put("accountId", Codec.hex(account));
        exit.put("keyHex", Codec.hex(Codec.concat(layout.exitKeyPrefix(), lane.bytes(), account)));
        vector(out, name, "claimLeaf").put("claimId", claimId.hex())
                .put("keyHex", Codec.hex(Codec.concat(layout.claimKeyPrefix(), claimId.bytes())));
        vector(out, name, "claimStatus").put("claimId", claimId.hex())
                .put("keyHex", Codec.hex(layout.physicalKey(PAYOUTS.claimStatusKey(claimId))));
        vector(out, name, "claimSeq").put("keyHex", Codec.hex(layout.physicalKey(
                AssetPaymentsContract.claimSequenceKey())));
        for (long sequence : List.of(0L, 1L, 300L)) {
            vector(out, name, "claimIndex").put("sequence", sequence).put("keyHex", Codec.hex(layout.physicalKey(
                    AssetPaymentsContract.claimIndexKey(sequence))));
        }
        vector(out, name, "domainStatus").put("keyHex", Codec.hex(layout.domainStatusKey()));
        vector(out, name, "forced").put("requestId", requestId.hex())
                .put("keyHex", Codec.hex(Codec.concat(layout.forcedKeyPrefix(), requestId.bytes())));
        ResolvedOutput dedicatedDeposit = new ResolvedOutput(outpoint(0x5d, 3), dedicated.pins().vaultAddress(),
                BigInteger.valueOf(2_000_000), new TreeMap<>(), Optional.empty(), Optional.empty());
        vector(out, name, "dedicatedDeposit").put("scope", dedicated.pins().vaultId().hex())
                .put("txId", dedicatedDeposit.outpoint().txIdHex()).put("index", 3)
                .put("keyHex", Codec.hex(DedicatedUserExits.depositKey(dedicated.pins(), dedicatedDeposit)));
        ResolvedOutput laneDeposit = new ResolvedOutput(outpoint(0x5d, 4), open.pins().address(),
                BigInteger.valueOf(2_000_000), new TreeMap<>(Map.of(LANE_A, BigInteger.TEN)), Optional.empty(),
                Optional.empty());
        ObjectNode openVector = vector(out, name, "openDeposit");
        openVector.put("scope", open.pins().laneOf(laneDeposit.assets()).hex())
                .put("txId", laneDeposit.outpoint().txIdHex()).put("index", 4);
        openVector.putArray("units").add(Codec.unit(LANE_A));
        openVector.put("keyHex", Codec.hex(OpenVaultTxBuilder.depositKey(open.pins(), laneDeposit)));
        assertThat(openVector.path("scope").asText()).isEqualTo(lane.hex());
    }

    static ObjectNode fixture() {
        Scenario s = scenario();
        ExitAppFixtures.Open o = s.world();
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        ObjectNode out = JSON.createObjectNode();
        out.put("version", 1);

        ArrayNode vectors = out.putArray("keyVectors");
        keyVectors(vectors, ProofKeyLayout.standalone(), "standalone", o, new ExitAppFixtures.Dedicated(TOKEN));
        ProofKeyLayout composite = ProofKeyLayout.composite("payments");
        keyVectors(vectors, composite, "composite:payments", new ExitAppFixtures.Open(OpenVaultBackend.AIKEN,
                composite), new ExitAppFixtures.Dedicated(TOKEN, composite));

        ObjectNode sc = out.putObject("scenario");
        sc.put("chainId", "payments-1");
        sc.putNull("componentId");
        sc.put("domainId", DOMAIN.hex());
        sc.put("openVaultId", o.pins().openVaultId().hex());
        sc.putObject("anchor").put("height", HEIGHT).put("stateRoot", Codec.hex(o.root()));
        sc.putObject("holder").put("keyHash", Codec.hex(HOLDER)).put("accountId", Codec.hex(s.account()));
        String openAddress = Codec.bech32(o.pins().address());
        ArrayNode vaults = sc.putArray("vaults");
        for (AssetId lane : List.of(LANE_A, LANE_B)) {
            ObjectNode vault = vaults.addObject();
            vault.put("vaultId", o.pins().laneId(lane).hex()).put("kind", "LANE").put("address", openAddress);
            vault.putObject("asset").put("unit", Codec.unit(lane));
        }
        sc.putObject("openVault").put("openVaultId", o.pins().openVaultId().hex()).put("address", openAddress);
        byte[] inbox = Codec.enterpriseScript(STAND_IN_INBOX, 0);
        sc.putObject("forcedInbox").put("address", Codec.bech32(inbox)).put("policyId", Codec.hex(STAND_IN_INBOX));
        ArrayNode balances = sc.putArray("balances");
        balances.addObject().put("vaultId", o.pins().laneId(LANE_A).hex()).put("available", "90")
                .put("minAdaCredit", "1500000").put("reserved", "1001").put("reservedMinAda", "1500000");
        balances.addObject().put("vaultId", o.pins().laneId(LANE_B).hex()).put("available", "0")
                .put("minAdaCredit", "0").put("reserved", "0").put("reservedMinAda", "0");
        ObjectNode claims = sc.putObject("reservedClaims");
        claims.putObject(s.claim().claimId().hex()).put("unit", Codec.unit(LANE_A))
                .put("recipientHex", Codec.hex(s.claim().recipient())).put("vaultId", s.claim().vaultId().hex());

        List<ResolvedOutput> openOutputs = l1.outputsAt(o.pins().address());
        List<ResolvedOutput> inboxOutputs = l1.outputsAt(inbox);
        ObjectNode outputs = sc.putObject("outputs");
        ArrayNode openList = outputs.putArray(openAddress);
        openOutputs.forEach(item -> openList.add(output(item)));
        ArrayNode inboxList = outputs.putArray(Codec.bech32(inbox));
        inboxOutputs.forEach(item -> inboxList.add(output(item)));

        // Every state key, and every derived key without a record: the deposits at the open vault, the forced
        // records of the inbox requests, every lane's exit leaf of the holder, the claim's status, sequence and index.
        Set<String> keys = new LinkedHashSet<>();
        ExitAppFixtures.entries(o).forEach(kv -> keys.add(Codec.hex(kv[0])));
        ProofKeyLayout layout = ProofKeyLayout.standalone();
        for (ResolvedOutput item : openOutputs) {
            if (item.inlineDatum().isEmpty() || item.assets().size() != 1) continue;
            keys.add(Codec.hex(OpenVaultTxBuilder.depositKey(o.pins(), item)));
        }
        for (ResolvedOutput item : inboxOutputs) {
            item.assets().keySet().stream().filter(asset -> java.util.Arrays.equals(asset.policyId(), STAND_IN_INBOX))
                    .forEach(asset -> keys.add(Codec.hex(Codec.concat(layout.forcedKeyPrefix(), asset.assetName()))));
        }
        for (AssetId lane : List.of(LANE_A, LANE_B)) {
            keys.add(Codec.hex(Codec.concat(layout.exitKeyPrefix(), o.pins().laneId(lane).bytes(), s.account())));
        }
        keys.add(Codec.hex(layout.physicalKey(AssetPaymentsContract.claimIndexKey(1))));
        List<byte[]> expected = expectedKeys(s, openOutputs);
        expected.forEach(key -> keys.add(Codec.hex(key)));
        ObjectNode proofs = sc.putObject("proofs");
        for (String key : new java.util.TreeSet<>(keys)) {
            proofs.set(key, TestChain.envelope(o, Codec.HEX.parseHex(key), HEIGHT));
        }
        ArrayNode expectedKeys = sc.putArray("expectedKeys");
        expected.forEach(key -> expectedKeys.add(Codec.hex(key)));
        ObjectNode roles = sc.putObject("outpoints");
        roles.put("otherCredited", Codec.outpoint(s.otherCredited().outpoint()));
        roles.put("holderUncredited", Codec.outpoint(s.holderUncredited().outpoint()));
        roles.put("holderUnrecorded", Codec.outpoint(s.holderUnrecorded().outpoint()));
        roles.put("forcedRequest", Codec.outpoint(s.request().outpoint()));
        return out;
    }

    @Test
    void theFileIsWhatTheSupportModuleDerives() throws Exception {
        JsonNode computed = JSON.readTree(JSON.writeValueAsString(fixture()));
        JsonNode file = Files.exists(FILE) ? JSON.readTree(FILE.toFile()) : null;
        if (!computed.equals(file)) {
            Files.createDirectories(OUT.getParent());
            JSON.writeValue(OUT.toFile(), computed);
        }
        assertThat(computed).as("regenerate from " + OUT.toAbsolutePath()).isEqualTo(file);
    }

    @Test
    void theExpectedSetAloneLetsTheHolderAcceptAnotherDepositorsOutputAndExitWithNoNode() throws Exception {
        Scenario s = scenario();
        ExitAppFixtures.Open o = s.world();
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        List<byte[]> keys = expectedKeys(s, l1.outputsAt(o.pins().address()));
        // The saved set covers the other depositor's credited record, which no holder-only filter would keep (R17).
        String otherRecord = Codec.hex(OpenVaultTxBuilder.depositKey(o.pins(), s.otherCredited()));
        assertThat(keys).extracting(Codec::hex).contains(otherRecord,
                Codec.hex(OpenVaultTxBuilder.depositKey(o.pins(), s.holderUnrecorded())));
        ObjectNode file = JSON.createObjectNode();
        file.put("version", 1);
        file.put("mode", "ANCHORED");
        file.put("height", HEIGHT);
        file.put("stateRoot", Codec.hex(o.root()));
        ObjectNode proofs = file.putObject("proofs");
        for (byte[] key : keys) proofs.set(Codec.hex(key), TestChain.envelope(o, key, HEIGHT));
        file.putObject("claims").put(s.claim().claimId().hex(), Codec.unit(LANE_A));
        file.putObject("requests");
        Snapshot snapshot = Snapshot.parse(file);
        o.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), l1);

        ObjectNode result = new Discovery(planner).discover(DiscoveryTest.wallet(HOLDER),
                new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertThat(result.path("mode").asText()).isEqualTo("EXIT");
        Hash32 laneA = o.pins().laneId(LANE_A);
        assertThat(DiscoveryTest.exits(result, "ACCEPT_PROVED")).anySatisfy(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("vault").path("vaultId").asText()).isEqualTo(laneA.hex());
            assertThat(exit.path("detail").path("deposits").asInt()).isGreaterThanOrEqualTo(1);
        });
        assertThat(DiscoveryTest.exits(result, "BALANCE_EXIT")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("vault").path("vaultId").asText()).isEqualTo(laneA.hex());
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("90");
        });
        assertThat(DiscoveryTest.exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit ->
                assertThat(exit.path("state").asText()).isEqualTo("READY"));
        assertThat(DiscoveryTest.exits(result, "REFUND_ABSENT")).anySatisfy(exit ->
                assertThat(exit.path("action").path("outpoint").asText())
                        .isEqualTo(Codec.outpoint(s.holderUnrecorded().outpoint())));
    }
}
