package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * Discovery's state rules: an exit is {@code READY} only when its build would not be refused for a reason knowable
 * here; {@code NOT_YET} carries the time it can be; {@code BLOCKED} carries the reason; L1 items are never dropped.
 */
class DiscoveryTest {
    static final byte[] FEE_KEY = Arrays.copyOfRange(FEE_ADDRESS, 1, 29);

    static List<JsonNode> exits(ObjectNode result, String kind) {
        List<JsonNode> out = new ArrayList<>();
        result.path("exits").forEach(exit -> {
            if (exit.path("kind").asText().equals(kind)) out.add(exit);
        });
        return out;
    }

    static WalletIdentity wallet(byte[]... keys) {
        List<byte[]> addresses = new ArrayList<>();
        for (byte[] key : keys) addresses.add(Codec.enterpriseKey(key, 0));
        return WalletIdentity.of(addresses, 0, List.of());
    }

    @Test
    void inExitModeEveryWayOutOfTheWalletIsReadyWithItsAmountAndSigner() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 claim = d.claim(6, 4);
        byte[] holder = filled(28, 0x84);
        byte[] account = WalletIdentity.paymentAccount(holder, 0);
        byte[] exitKey = Codec.concat(EXIT_PREFIX, d.pins().vaultId().bytes(), account);
        d.put(exitKey, new ExitLeafV1(holder, d.pins().vaultId(), BigInteger.valueOf(700),
                BigInteger.valueOf(1_500_000)).encode());
        ResolvedOutput held = d.deposit(4);
        d.uncredited(held);
        ResolvedOutput unrecorded = d.deposit(5);
        d.anchor(List.of(claim), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "EXIT", List.of(Codec.concat(CLAIM_PREFIX,
                claim.claimId().bytes()), exitKey), Map.of(claim.claimId().hex(), "vault:0")));

        ObjectNode result = new Discovery(planner).discover(wallet(holder, REFUND_KEY),
                new Proofs(Optional.of(snapshot), new TestChain.FakeNodes(d)));

        assertThat(result.path("mode").asText()).isEqualTo("EXIT");
        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("amount").path("unit").asText()).isEqualTo(Codec.unit(TOKEN));
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("1004");
            assertThat(exit.path("signer").isNull()).isTrue();
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(claim.claimId().hex());
        });
        assertThat(exits(result, "BALANCE_EXIT")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("signer").asText()).isEqualTo(Codec.hex(holder));
            assertThat(exit.path("action").path("holderAccountId").asText()).isEqualTo(Codec.hex(account));
            assertThat(exit.path("action").path("recipient").asText())
                    .isEqualTo(Codec.hex(Codec.enterpriseKey(holder, 0)));
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("700");
        });
        assertThat(exits(result, "REFUND_UNCREDITED")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("signer").asText()).isEqualTo(Codec.hex(REFUND_KEY));
            assertThat(exit.path("action").path("outpoint").asText()).isEqualTo(Codec.outpoint(held.outpoint()));
        });
        assertThat(exits(result, "REFUND_ABSENT")).singleElement().satisfies(exit -> assertThat(
                exit.path("action").path("outpoint").asText()).isEqualTo(Codec.outpoint(unrecorded.outpoint())));
        assertThat(exits(result, "CONSOLIDATE")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            // A maintenance card pays nothing: no amount, its count in detail.
            assertThat(exit.path("amount").isNull()).isTrue();
            assertThat(exit.path("detail").path("outputs").asLong()).isGreaterThanOrEqualTo(2);
        });
        assertThat(exits(result, "ENTER_EXIT_MODE")).isEmpty();
    }

    @Test
    void aForcedBurnIsWorthTheRequestsLovelaceAndTokensButNotItsBurntInboxToken() {
        byte[] inbox = new byte[28];
        Arrays.fill(inbox, (byte) 0x88);
        byte[] other = new byte[28];
        Arrays.fill(other, (byte) 0x6a);
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        assets.put(AssetId.of(inbox, new byte[32]), BigInteger.ONE);
        ResolvedOutput request = new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex("11".repeat(32)), 0),
                new byte[29], BigInteger.valueOf(1_814_510), assets, Optional.empty(), Optional.empty());

        ObjectNode onlyTheToken = Discovery.burnRefund(request, inbox);
        assertThat(onlyTheToken.path("unit").asText()).isEqualTo("lovelace");
        assertThat(onlyTheToken.path("quantity").asText()).isEqualTo("1814510");
        assertThat(onlyTheToken.path("assets")).isEmpty();

        assets.put(AssetId.of(other, "OVNEW".getBytes()), BigInteger.TEN);
        ObjectNode withAnother = Discovery.burnRefund(new ResolvedOutput(request.outpoint(), request.address(),
                request.lovelace(), assets, Optional.empty(), Optional.empty()), inbox);
        // The unit stays lovelace; every carried token is listed (the inbox token is not).
        assertThat(withAnother.path("unit").asText()).isEqualTo("lovelace");
        assertThat(withAnother.path("quantity").asText()).isEqualTo("1814510");
        assertThat(withAnother.path("lovelace").asText()).isEqualTo("1814510");
        assertThat(withAnother.path("assets")).singleElement().satisfies(asset -> {
            assertThat(asset.path("unit").asText()).isEqualTo(HexFormat.of().formatHex(other)
                    + HexFormat.of().formatHex("OVNEW".getBytes()));
            assertThat(asset.path("quantity").asText()).isEqualTo("10");
        });
    }

    @Test
    void depositsFoundOnL1AreListedBlockedWhenNoProofSourceCoversThem() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        d.deposit(4);
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));

        ObjectNode result = new Discovery(planner).discover(wallet(REFUND_KEY), new Proofs(Optional.empty(),
                Nodes.NONE));

        assertThat(exits(result, "REFUND_UNCREDITED")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("no proof source");
            assertThat(exit.path("amount").path("lovelace").asText()).matches("[1-9][0-9]*");
        });
    }

    @Test
    void beforeExitModeAFreshClaimIsNotYetWithItsTimeAndAMaturedOneIsReady() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 matured = d.claim(5, 1);
        ClaimLeafV1 template = d.claim(7, 2);
        ClaimLeafV1 fresh = new ClaimLeafV1(template.claimId(), template.vaultId(), template.kind(), template.value(),
                template.vaultLovelace(), template.recipient(), template.reservedHeight(), NOW_MS - HOUR);
        d.anchor(List.of(matured, fresh), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                matured.claimId().bytes()), Codec.concat(CLAIM_PREFIX, fresh.claimId().bytes()), STATUS_KEY),
                Map.of(matured.claimId().hex(), "vault:0", fresh.claimId().hex(), "vault:0")));
        WalletIdentity wallet = WalletIdentity.of(List.of(matured.recipient(), fresh.recipient()), 0, List.of());

        ObjectNode result = new Discovery(planner).discover(wallet, new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertThat(result.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(result.path("proofSource").path("snapshot").path("matches").asBoolean()).isTrue();
        List<JsonNode> claims = exits(result, "EXIT_CLAIM");
        assertThat(claims).hasSize(2);
        assertThat(claims).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(matured.claimId().hex());
            assertThat(exit.path("state").asText()).isEqualTo("READY");
        });
        assertThat(claims).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(fresh.claimId().hex());
            assertThat(exit.path("state").asText()).isEqualTo("NOT_YET");
            assertThat(exit.path("readyAtMs").asLong()).isEqualTo(NOW_MS - HOUR + DAY + 30_000);
        });
        // The exit-mode triggers: the anchor is fresh (NOT_YET with its time), the status ACTIVE (BLOCKED).
        assertThat(exits(result, "ENTER_EXIT_MODE")).anySatisfy(exit -> {
            assertThat(exit.path("action").path("trigger").asText()).isEqualTo("stale");
            assertThat(exit.path("state").asText()).isEqualTo("NOT_YET");
        }).anySatisfy(exit -> {
            assertThat(exit.path("action").path("trigger").asText()).isEqualTo("paused");
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("ACTIVE");
        });
    }

    @Test
    void aSnapshotOfAnotherRootBlocksItsClaimsWithBothHeights() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 claim = d.claim(5, 1);
        d.anchor(List.of(claim), 1_001);
        Snapshot old = Snapshot.parse(TestChain.snapshot(d, 900, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                claim.claimId().bytes())), Map.of(claim.claimId().hex(), "vault:0")));
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));

        ObjectNode result = new Discovery(planner).discover(WalletIdentity.of(List.of(claim.recipient()), 0,
                List.of()), new Proofs(Optional.of(old), Nodes.NONE));

        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("the snapshot is of height 900");
        });
    }

    @Test
    void statusReportsTheModeTheAnchorAndEachTrigger() {
        ExitAppFixtures.Open o = TestChain.open();
        o.reanchor(1_001, NOW_MS - 80 * HOUR);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));

        ObjectNode status = new Discovery(planner).status(new Proofs(Optional.empty(), new TestChain.FakeNodes(o)));

        assertThat(status.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(status.path("anchor").path("height").asLong()).isEqualTo(1_001);
        assertThat(status.path("anchor").path("postedAtMs").asLong()).isEqualTo(NOW_MS - 80 * HOUR);
        List<String> names = new ArrayList<>();
        status.path("exitModeTriggers").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).containsExactly("stale", "censored", "paused");
        assertThat(status.path("exitModeTriggers").get(0).path("satisfied").asBoolean()).isTrue();
        assertThat(status.path("exitModeTriggers").get(1).path("reason").asText()).contains("no pending");
        assertThat(status.path("exitModeTriggers").get(2).path("satisfied").asBoolean()).isFalse();
    }

    // ------------------------------------------------------------------ fix round 1

    @Test
    void aCip113TokenClaimPayingTheWalletKeysSmartWalletIsFound() {
        ExitAppFixtures.Cip113 c = new ExitAppFixtures.Cip113();
        byte[] key = filled(28, 0x91);
        ClaimLeafV1 claim = c.claim(5, 1, key);
        c.anchor(List.of(claim), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.cip113Manifest(c),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(c));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(c, 1_001, "ANCHORED", List.of(Codec.concat(
                CLAIM_PREFIX, claim.claimId().bytes()), STATUS_KEY), Map.of(claim.claimId().hex(), "vault:1")));
        Proofs proofs = new Proofs(Optional.of(snapshot), Nodes.NONE);

        ObjectNode result = new Discovery(planner).discover(wallet(key), proofs);

        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("vault").path("kind").asText()).isEqualTo("CIP113");
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("501");
        });
        assertThat(exits(new Discovery(planner).discover(wallet(filled(28, 0x92)), proofs), "EXIT_CLAIM")).isEmpty();
    }

    @Test
    void enteredClaimIdsAreAlwaysListedAndBlockedWithTheReasonWhenTheyCannotLeaveFromThisWallet() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 foreign = d.claim(5, 1);
        d.anchor(List.of(foreign), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(
                CLAIM_PREFIX, foreign.claimId().bytes()), STATUS_KEY), Map.of(foreign.claimId().hex(), "vault:0")));
        Hash32 unknown = Hash32.of(filled(32, 0x3c));

        ObjectNode result = new Discovery(planner).discover(wallet(filled(28, 0x92)), new Proofs(
                Optional.of(snapshot), Nodes.NONE), List.of(foreign.claimId(), unknown));

        List<JsonNode> claims = exits(result, "EXIT_CLAIM");
        assertThat(claims).hasSize(2);
        assertThat(claims).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(foreign.claimId().hex());
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("no key of this wallet");
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("1001");
        }).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(unknown.hex());
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("no proof source knows claim");
            assertThat(exit.path("amount").isNull()).isTrue();
        });
    }

    @Test
    void anEnteredClaimIdWithItsSavedProofIsReadyFromASnapshotWithoutAClaimsIndex() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 leaf = d.claim(5, 1);
        d.anchor(List.of(leaf), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        ObjectNode file = TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                leaf.claimId().bytes()), STATUS_KEY), Map.of());
        file.remove("claims");
        Proofs proofs = new Proofs(Optional.of(Snapshot.parse(file)), Nodes.NONE);
        WalletIdentity wallet = WalletIdentity.of(List.of(leaf.recipient()), 0, List.of());

        assertThat(exits(new Discovery(planner).discover(wallet, proofs), "EXIT_CLAIM")).as("not entered")
                .isEmpty();
        ObjectNode result = new Discovery(planner).discover(wallet, proofs, List.of(leaf.claimId()));

        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(leaf.claimId().hex());
            assertThat(exit.path("state").asText()).as(exit.toString()).isEqualTo("READY");
            assertThat(exit.path("vault").path("vaultId").asText()).isEqualTo(d.pins().vaultId().hex());
        });
    }

    @Test
    void anAccountsWithdrawalsAreFollowedPageByPage() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 newer = d.claim(5, 1);
        ClaimLeafV1 older = d.claim(6, 2);
        d.anchor(List.of(newer, older), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        TestChain.FakeNodes proofs = new TestChain.FakeNodes(d);
        List<String> pages = new ArrayList<>();
        Nodes node = new Nodes() {
            @Override
            public boolean configured() {
                return true;
            }

            @Override
            public Optional<JsonNode> proof(long height, byte[] key) {
                return proofs.proof(height, key);
            }

            @Override
            public Optional<byte[]> query(String path, byte[] params) {
                if (!path.equals(SettlementQueries.CLAIM)) return Optional.empty();
                for (ClaimLeafV1 leaf : List.of(newer, older)) {
                    if (Arrays.equals(params, leaf.claimId().bytes())) {
                        return Optional.of(SettlementQueries.encodeClaim(Optional.of(leaf.encode()), Optional.of(
                                SettlementRecords.ClaimStatusV1.reserved(leaf.claimId(), 1_000).encode())));
                    }
                }
                return Optional.empty();
            }

            @Override
            public Optional<JsonNode> plugin(String path) {
                pages.add(path);
                ObjectNode page = TestChain.JSON.createObjectNode();
                boolean first = !path.contains("before=");
                page.putArray("withdrawals").addObject().put("status", "RESERVED")
                        .put("claimId", (first ? newer : older).claimId().hex());
                if (first) page.put("nextBefore", 40);
                else page.putNull("nextBefore");
                return Optional.of(page);
            }
        };
        WalletIdentity wallet = WalletIdentity.of(List.of(newer.recipient(), older.recipient()), 0, List.of());

        ObjectNode result = new Discovery(planner).discover(wallet, new Proofs(Optional.empty(), node));

        assertThat(exits(result, "EXIT_CLAIM")).extracting(exit -> exit.path("action").path("claimId").asText())
                .containsExactlyInAnyOrder(newer.claimId().hex(), older.claimId().hex());
        int accounts = wallet.accountIds().size();
        assertThat(pages).hasSize(2 * accounts).anyMatch(path -> path.endsWith("&before=40"));
    }

    @Test
    void theWalletsOwnCensoredRequestIsEvaluatedBeforeOlderOnesAndTheRestAreCounted() {
        ExitAppFixtures.Open o = TestChain.open();
        byte[] stranger = filled(28, 0x44);
        for (int i = 0; i < Discovery.MAX_EVALUATED_REQUESTS + 2; i++) {
            request(o, i, stranger, NOW_MS - 3 * DAY + i);
        }
        ResolvedOutput own = request(o, 0xff, FEE_KEY, NOW_MS - HOUR);
        o.anchor(List.of(), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));
        Proofs proofs = new Proofs(Optional.empty(), new TestChain.FakeNodes(o));

        ObjectNode status = new Discovery(planner).status(proofs);
        List<JsonNode> censored = new ArrayList<>();
        status.path("exitModeTriggers").forEach(t -> {
            if (t.path("name").asText().equals("censored")) censored.add(t);
        });
        assertThat(censored).hasSize(Discovery.MAX_EVALUATED_REQUESTS + 1);
        assertThat(censored).noneMatch(t -> t.path("request").asText().equals(Codec.outpoint(own.outpoint())));
        assertThat(censored.getLast().path("unevaluated").asInt()).isEqualTo(3);
        assertThat(censored.getLast().has("request")).isFalse();

        ObjectNode result = new Discovery(planner).discover(wallet(FEE_KEY), proofs);
        assertThat(exits(result, "ENTER_EXIT_MODE")).anySatisfy(exit ->
                assertThat(exit.path("action").path("request").asText()).isEqualTo(Codec.outpoint(own.outpoint())));
    }

    /** A pending forced withdrawal at the inbox, posted at {@code postedAtMs} by {@code requester}. */
    private static ResolvedOutput request(ExitAppFixtures.Open o, int seed, byte[] requester, long postedAtMs) {
        byte[] account = WalletIdentity.paymentAccount(requester, 0);
        ForcedRequests.Request request = ForcedRequests.Request.withdrawal(account, o.pins().laneId(LANE_A),
                Optional.empty(), Codec.enterpriseKey(requester, 0), requester);
        byte[] name = filled(32, 0x10);
        name[0] = (byte) seed;
        name[1] = (byte) (seed >> 8);
        TreeMap<AssetId, BigInteger> token = new TreeMap<>(Map.of(AssetId.of(STAND_IN_INBOX, name), BigInteger.ONE));
        return o.add(new ResolvedOutput(outpoint(0x5e, seed), Codec.enterpriseScript(STAND_IN_INBOX, 0),
                BigInteger.valueOf(3_000_000), token, Optional.of(ExitAppFixtures.forcedDatum(request, postedAtMs)),
                Optional.empty()));
    }

    @Test
    void aLaneCreatedAfterTheManifestIsFoundFromTheOpenVaultsCustodyWithOrWithoutANode() {
        ExitAppFixtures.Open o = TestChain.open();
        byte[] key = FEE_KEY;
        byte[] account = WalletIdentity.paymentAccount(key, 0);
        Hash32 laneB = o.pins().laneId(LANE_B);
        byte[] exitKey = Codec.concat(EXIT_PREFIX, laneB.bytes(), account);
        o.put(exitKey, new ExitLeafV1(key, laneB, BigInteger.valueOf(90), BigInteger.valueOf(1_500_000)).encode());
        o.deposit(LANE_B, 9, 3_000_000);
        o.anchor(List.of(), 1_001);
        o.enterExitMode();
        ObjectNode manifest = TestChain.openManifest(o, STAND_IN_INBOX);
        ArrayNode lanes = (ArrayNode) manifest.path("openVault").path("lanes");
        lanes.remove(1);
        assertThat(lanes).singleElement().satisfies(l -> assertThat(l.path("unit").asText())
                .isEqualTo(Codec.unit(LANE_A)));
        TestChain.FakeL1 l1 = new TestChain.FakeL1(o);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(manifest, Deployment.EscapeScripts.NONE), l1);
        assertThat(planner.deployment().target(laneB)).isEmpty();
        assertThat(planner.target(laneB, Nodes.NONE).asset()).isEqualTo(LANE_B);

        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(o, 1_001, "EXIT", List.of(exitKey), Map.of()));
        for (Proofs proofs : List.of(new Proofs(Optional.of(snapshot), Nodes.NONE),
                new Proofs(Optional.empty(), new TestChain.FakeNodes(o)))) {
            ObjectNode result = new Discovery(planner).discover(wallet(key), proofs);
            assertThat(exits(result, "BALANCE_EXIT")).as("%s", proofs.nodes().configured() ? "node" : "snapshot")
                    .singleElement().satisfies(exit -> {
                        assertThat(exit.path("vault").path("unit").asText()).isEqualTo(Codec.unit(LANE_B));
                        assertThat(exit.path("vault").path("vaultId").asText()).isEqualTo(laneB.hex());
                        assertThat(exit.path("reason").asText("")).doesNotContain("not listed");
                    });
        }
    }
}
