package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.DecisionV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.AssetDepositClaimV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1.Status;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.OpenDepositClaimV1;
import org.yanoproject.x.assets.contracts.PayoutClaimV1;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.PayoutObservationV1;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.SweepCommitment;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.*;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-065 OV1 in the payments ledger (§10 "Ledger cases"): governed listing and its refusals, the credit gate
 * (funded, bootstrapped, anchored, enabled), open-vault admission with the payable refund-address rule, the held
 * index, {@code CLAIM_DEPOSIT} and {@code RELEASE_DEPOSIT} with their D10 record transitions, {@code TRANSFER} by
 * formula, owner rotation over lanes, payout confirmation of lane payouts and sweeps, retirement with held deposits,
 * the exit-mode freeze, and the lanes' active settlement queues.
 */
class AssetPaymentsOpenVaultTest {
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(4);
    Chain chain = new Chain(new PaymentsHarness(openSettings()));

    void start() {
        chain.block(chain.register(alice), chain.register(bob));
    }

    static Map<AssetId, BigInteger> of(AssetId asset, long quantity) {
        return Map.of(asset, BigInteger.valueOf(quantity));
    }

    RegistryEntryV1 registry(Hash32 vaultId) {
        return chain.ledger.get(AssetPaymentsContract.registryKey(vaultId)).map(RegistryEntryV1::decode)
                .orElseThrow();
    }

    /** The keys whose values differ between two snapshots of the state. */
    static Set<String> changed(Map<String, byte[]> before, Map<String, byte[]> after) {
        Set<String> keys = new java.util.TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        return keys.stream().filter(key -> !java.util.Arrays.equals(before.get(key), after.get(key)))
                .collect(Collectors.toCollection(java.util.TreeSet::new));
    }

    static String hexKey(byte[] key) {
        return HexFormat.of().formatHex(key);
    }

    // ------------------------------------------------------------------ genesis (D1, D6)

    @Test
    void genesisValidatesTheFloorAgainstTheLastHolderContinuation() {
        // (160 + 198-byte output) x 6465: a 29-byte address, u64 lovelace and quantity, a 32-byte asset name and
        // LaneContinuationV1(lane, [one id]) as inline datum.
        assertThat(AssetPaymentsSettings.lastHolderContinuationMinUtxo(29, 6_465)).isEqualTo(358L * 6_465);
        Map<String, String> settings = openSettings();
        settings.put("machines.asset-payments.open-vault.continuation-floor", String.valueOf(358L * 6_465 - 1));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).hasMessageContaining("min-UTxO");
        settings.put("machines.asset-payments.open-vault.continuation-floor", String.valueOf(358L * 6_465));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settings).openVault().orElseThrow().continuationFloor())
                .isEqualTo(358L * 6_465);
        settings.put("machines.asset-payments.open-vault.coins-per-utxo-byte-bound", "4310");
        settings.put("machines.asset-payments.open-vault.continuation-floor", String.valueOf(358L * 4_310));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settings).openVault()).isPresent();
    }

    @Test
    void genesisRequiresEveryObserverAndItsOwnPins() {
        AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(CHAIN, openSettings());
        assertThat(parsed.openVault().orElseThrow().maxLanes()).isEqualTo(64);
        assertThat(parsed.openVault().get().backend()).isEqualTo("aiken");
        assertThat(parsed.digest()).isNotEqualTo(AssetPaymentsSettings.parse(CHAIN, PaymentsHarness.settings())
                .digest());
        for (String missing : List.of("observers." + ANCHOR + ".type", "observers." + BOOTSTRAP + ".type",
                "observers." + EXIT + ".type", "machines.asset-payments.exit-mode-observer-id",
                "machines.asset-payments.anchor-observer-id", "machines.asset-payments.shard-bootstrap-observer-id",
                "observers." + OBSERVER + ".open-vault.script-hash")) {
            Map<String, String> settings = openSettings();
            settings.remove(missing);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).as(missing)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        Map<String, String> wrongAddress = openSettings();
        wrongAddress.put("machines.asset-payments.open-vault.address", enterprise(filled(28, 0x0d)));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, wrongAddress)).hasMessageContaining("address");
        // The "distinct script hashes" check covers the dedicated vaults; the open vault's hash is its own too.
        Map<String, String> shared = openSettings();
        shared.put("machines.asset-payments.open-vault.script-hash", HexFormat.of().formatHex(USDM_HASH));
        shared.put("machines.asset-payments.open-vault.address", USDM_ADDRESS);
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, shared)).hasMessageContaining("its own");
        Map<String, String> tooMany = openSettings();
        tooMany.put("machines.asset-payments.open-vault.max-lanes", "257");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, tooMany)).isInstanceOf(
                IllegalArgumentException.class);
        Map<String, String> typo = openSettings();
        typo.put("machines.asset-payments.open-vault.continuation-flor", "1");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, typo)).hasMessageContaining("unknown");
    }

    @Test
    void genesisLanesAreListedWithTheSameChecks() {
        Map<String, String> settings = openSettings();
        String l = "machines.asset-payments.open-vault.lanes.";
        settings.put(l + "0.asset", NEWT.toString());
        settings.put(l + "0.ticker", "NEWT");
        settings.put(l + "0.decimals", "3");
        chain = new Chain(new PaymentsHarness(settings));
        start();
        RegistryEntryV1 lane = registry(NEWT_LANE);
        assertThat(lane.asset()).isEqualTo(NEWT);
        assertThat(lane.scriptHash()).isEqualTo(OPEN_HASH);
        assertThat(lane.vaultAddress()).isEqualTo(OPEN_ADDRESS);
        assertThat(chain.ledger.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes))
                .contains(List.of(NEWT_LANE));
        for (String[] refused : new String[][] {{USDM.toString(), "XUSD"}, {"lovelace", "ADA2"},
                {TOKE.toString(), "usdm"}, {TOKE.toString(), "SEVENTEEN-CHARSXX"}, {TOKE.toString(), "TO KE"}}) {
            Map<String, String> bad = openSettings();
            bad.put(l + "0.asset", refused[0]);
            bad.put(l + "0.ticker", refused[1]);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, bad)).as(refused[0] + " " + refused[1])
                    .hasMessageContaining("refused");
        }
        // A CIP-113 asset's policy is never a lane.
        Map<String, String> cip113 = openSettings(AssetPaymentsCip113Test.settings());
        cip113.put(l + "0.asset", AssetId.ofHex(POLICY, "4e4557").toString());
        cip113.put(l + "0.ticker", "NEW");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, cip113)).hasMessageContaining("CIP113_POLICY");
    }

    // ------------------------------------------------------------------ ASSET_REGISTER (D6)

    @Test
    void assetRegisterListsALaneOnce() {
        start();
        DecisionV1 decision = chain.list(NEWT, "NEWT");
        assertThat(decision.outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(decision.subject()).contains(NEWT_LANE);
        RegistryEntryV1 entry = registry(NEWT_LANE);
        assertThat(entry).isEqualTo(new RegistryEntryV1(NEWT_LANE, NEWT, OPEN_HASH, OPEN_ADDRESS, AssetStatus.ACTIVE,
                0, chain.ledger.height, "NEWT", 6));
        assertThat(entry.custody()).isEmpty();
        assertThat(chain.ledger.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes))
                .contains(List.of(NEWT_LANE));
        PaymentsViewQueries.Info info = PaymentsViewQueries.Info.decode(chain.ledger.query(PaymentsViewQueries.INFO,
                new byte[0]));
        assertThat(info.vaults()).extracting(RegistryEntryV1::vaultId).endsWith(NEWT_LANE).hasSize(4);
    }

    @Test
    void assetRegisterRefusalsChangeNothingButTheDecision() {
        start();
        chain.list(NEWT, "NEWT");
        Map<PaymentsGovernanceV1.AssetRegister, String> refusals = new java.util.LinkedHashMap<>();
        refusals.put(new PaymentsGovernanceV1.AssetRegister(AssetId.ADA, "ADA2", 6), "ADA_IS_NOT_LISTABLE");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(USDM, "USDX", 6), "ALREADY_REGISTERED");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(NEWT, "NEWX", 6), "ALREADY_REGISTERED");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(TOKE, "usdm", 6), "TICKER_TAKEN");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(TOKE, "newt", 6), "TICKER_TAKEN");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(TOKE, "", 6), "BAD_TICKER");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(TOKE, "SEVENTEEN-CHARSXX", 6), "BAD_TICKER");
        refusals.put(new PaymentsGovernanceV1.AssetRegister(TOKE, "TOKE", 20), "BAD_DECIMALS");
        for (Map.Entry<PaymentsGovernanceV1.AssetRegister, String> refusal : refusals.entrySet()) {
            Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
            long sequence = chain.governed;
            DecisionV1 decision = chain.govern(refusal.getKey());
            assertThat(decision.reason()).as(refusal.getValue()).isEqualTo(refusal.getValue());
            assertThat(changed(before, chain.ledger.state)).containsExactlyInAnyOrder(
                    hexKey(AssetPaymentsContract.governanceHistoryKey(sequence)),
                    hexKey(AssetPaymentsContract.governanceSequenceKey()));
        }
        chain.ledger.writer().put(AssetPaymentsContract.domainStatusKey(),
                new DomainStatusV1(DomainStatusV1.Status.HALTED, 1, T0, 86_400_000L).encode());
        assertThat(chain.list(TOKE, "TOKE").reason()).isEqualTo("DOMAIN_HALTED");
    }

    @Test
    void assetRegisterIsRefusedAtTheLaneCapAndWithoutAnOpenVault() {
        Map<String, String> settings = openSettings();
        settings.put("machines.asset-payments.open-vault.max-lanes", "1");
        chain = new Chain(new PaymentsHarness(settings));
        start();
        assertThat(chain.list(NEWT, "NEWT").outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(chain.list(TOKE, "TOKE").reason()).isEqualTo("LANES_FULL");
        Chain plain = new Chain(new PaymentsHarness());
        plain.block();
        assertThat(plain.list(NEWT, "NEWT").reason()).isEqualTo("NO_OPEN_VAULT");
        // A CIP-113 policy is refused by the same rule the genesis check uses.
        List<RegistryEntryV1> cip113 = AssetPaymentsSettings.parse(CHAIN, AssetPaymentsCip113Test.settings())
                .vaults();
        assertThat(AssetPaymentsSettings.laneRefusal(AssetId.ofHex(POLICY, "4e4557"), "NEW", 6, cip113, Set.of(),
                Set.of(), 0, 64)).isEqualTo("CIP113_POLICY");
    }

    @Test
    void assetStatusOfALaneListedAfterGenesisPassesSubmissionAndIsDecidedInApply() {
        start();
        byte[] pause = new PaymentsGovernanceV1.Command(1, new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE,
                AssetStatus.DEPOSITS_PAUSED)).encode();
        assertThat(chain.ledger.machine.validatePrivilegedSystemSubmission(PaymentsGovernanceV1.TOPIC, pause)
                .isAccepted()).isTrue();
        // Before the listing the same command is decided, and refused, in apply().
        assertThat(chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED))
                .reason()).isEqualTo("UNKNOWN_VAULT");
        chain.list(NEWT, "NEWT");
        assertThat(chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED))
                .outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(registry(NEWT_LANE).status()).isEqualTo(AssetStatus.DEPOSITS_PAUSED);
        // A chain without an open vault keeps its genesis-registry submission check (I55).
        assertThat(new PaymentsHarness().machine.validatePrivilegedSystemSubmission(PaymentsGovernanceV1.TOPIC, pause)
                .reason()).isEqualTo("UNKNOWN_VAULT");
    }

    // ------------------------------------------------------------------ the credit gate (D6)

    @Test
    void depositsAndClaimsAreHeldUntilFundedBootstrappedAndAnchored() {
        start();
        chain.list(NEWT, "NEWT");
        List<Observed> held = new ArrayList<>();
        Runnable deposit = () -> {
            Observed observed = chain.deposit(alice, of(NEWT, 10));
            chain.block(observed.message());
            held.add(observed);
        };
        deposit.run();
        chain.block(chain.topUp(NEWT_LANE, FLOOR - 1).message());
        deposit.run();
        IntentEnvelopeV1 early = chain.claim(alice, held.getFirst().depositId());
        chain.block(chain.owner(alice, early));
        assertThat(chain.reason(early)).isEqualTo("LANE_NOT_FUNDED");
        chain.block(chain.topUp(NEWT_LANE, 1).message());
        assertThat(PaymentsRecords.decodeAmount(chain.ledger.get(AssetPaymentsContract.laneFloorKey(NEWT_LANE))
                .orElseThrow())).isEqualTo(BigInteger.valueOf(FLOOR));
        deposit.run();
        IntentEnvelopeV1 unbootstrapped = chain.claim(alice, held.getFirst().depositId());
        chain.block(chain.owner(alice, unbootstrapped));
        assertThat(chain.reason(unbootstrapped)).isEqualTo("NOT_BOOTSTRAPPED");
        chain.block(chain.shardBootstrap());
        deposit.run();
        chain.block(chain.anchor(true, MEMBERS, 2));
        deposit.run();
        IntentEnvelopeV1 unanchored = chain.claim(alice, held.getFirst().depositId());
        chain.block(chain.owner(alice, unanchored));
        assertThat(chain.reason(unanchored)).isEqualTo("NOT_ANCHORED");
        // An advance that does not carry the approved members does not open the gate.
        chain.block(chain.anchor(false, List.of(MEMBERS.get(0), MEMBERS.get(1)), 2));
        deposit.run();
        assertThat(held).allSatisfy(observed -> assertThat(chain.record(observed.depositId()).reason())
                .isEqualTo(Reason.PENDING_LISTING));
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();
        chain.block(chain.anchor(false, MEMBERS, 2));
        Observed credited = chain.deposit(alice, of(NEWT, 7));
        chain.block(credited.message());
        assertThat(chain.record(credited.depositId()).status()).isEqualTo(Status.CREDITED);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(7));
        assertThat(chain.ledger.minAda(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(1_500_000));
        assertThat(chain.held(alice)).hasSize(held.size());
    }

    boolean anchored() {
        return chain.ledger.get(AssetPaymentsContract.openVaultGateKey()).map(PaymentsRecords.OpenVaultGateV1::decode)
                .map(PaymentsRecords.OpenVaultGateV1::anchored).orElse(false);
    }

    @Test
    void aHeartbeatAtTheBootstrapHeightNeverOpensTheAnchorGate() {
        start();
        chain.block(chain.shardBootstrap(), chain.anchor(true, 2, MEMBERS, 2));
        assertThat(PaymentsRecords.OpenVaultGateV1.decode(chain.ledger.get(AssetPaymentsContract.openVaultGateKey())
                .orElseThrow()).anchorBootstrapHeight()).isEqualTo(2);
        // Re-published anchors at the bootstrap height (or below) carry the members but are no advance.
        chain.block(chain.anchor(false, 2, MEMBERS, 2), chain.anchor(false, 1, MEMBERS, 2));
        assertThat(anchored()).isFalse();
        chain.block(chain.anchor(false, 3, MEMBERS, 2));
        assertThat(anchored()).isTrue();
    }

    @Test
    void theAdvanceMustCarryTheApprovedInitialMembersEvenAfterAHandoff() {
        List<byte[]> handedOff = List.of(MEMBERS.get(0), MEMBERS.get(1), filled(32, 0x74));
        // The genesis set A hands off to B at height 3, before any advance (ADR-059 D8b, ADR-065 D6).
        org.yanoproject.x.framework.api.appchain.AppChainMembershipView changing = height -> height < 3
                ? new org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch(0,
                        MEMBERS.stream().map(HexFormat.of()::formatHex).toList(), 2)
                : new org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch(3,
                        handedOff.stream().map(HexFormat.of()::formatHex).toList(), 3);
        chain = new Chain(new PaymentsHarness(openSettings(), profile(1), changing));
        start();                                                                   // height 1
        chain.block(chain.shardBootstrap(), chain.anchor(true, 2, MEMBERS, 2));    // height 2
        chain.block(chain.anchor(false, 6, handedOff, 3));                         // height 3: B, the current epoch
        assertThat(anchored()).isFalse();
        chain.block(chain.anchor(false, 7, MEMBERS, 3));                           // A with B's threshold
        assertThat(anchored()).isFalse();
        chain.block(chain.anchor(false, 8, MEMBERS, 2));                           // the initial set A, higher
        assertThat(anchored()).isTrue();
    }

    @Test
    void anOpenVaultGenesisWithoutAMembershipViewRefusesToStart() {
        org.yanoproject.x.framework.api.appchain.AppStateMachineContext context =
                new org.yanoproject.x.framework.api.appchain.AppStateMachineContext() {
                    @Override public String chainId() { return CHAIN; }
                    @Override public Map<String, String> settings() { return openSettings(); }
                    @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile>
                            consensusProfile() { return Optional.of(profile(1)); }
                };
        assertThatThrownBy(() -> new AssetPaymentsStateMachineProvider().create(context))
                .hasMessageContaining("membership");
        // Gateway readiness gates: a chain without an open vault reads the genesis membership for its anchor gate too.
        org.yanoproject.x.framework.api.appchain.AppStateMachineContext plain =
                new org.yanoproject.x.framework.api.appchain.AppStateMachineContext() {
                    @Override public String chainId() { return CHAIN; }
                    @Override public Map<String, String> settings() { return PaymentsHarness.settings(); }
                    @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile>
                            consensusProfile() { return Optional.of(profile(1)); }
                };
        assertThatThrownBy(() -> new AssetPaymentsStateMachineProvider().create(plain))
                .hasMessageContaining("membership");
    }

    @Test
    void theOpenVaultStateIsReadableThroughCommittedQueries() {
        start();
        Observed held = chain.deposit(alice, of(NEWT, 3));
        chain.block(held.message());
        assertThat(chain.ledger.query(OpenVaultQueries.LANES, new byte[0])).isEmpty();
        assertThat(chain.ledger.query(OpenVaultQueries.EXIT_MODE, new byte[0])).isEmpty();
        chain.creditable(NEWT, "NEWT");
        assertThat(PaymentsRecords.decodeLanes(chain.ledger.query(OpenVaultQueries.LANES, new byte[0])))
                .containsExactly(NEWT_LANE);
        assertThat(PaymentsRecords.decodeHeld(chain.ledger.query(OpenVaultQueries.HELD, alice.accountId())))
                .extracting(PaymentsRecords.HeldEntry::depositId).containsExactly(held.depositId());
        assertThat(PaymentsRecords.decodeAmount(chain.ledger.query(OpenVaultQueries.LANE_FLOOR,
                NEWT_LANE.bytes()))).isEqualTo(BigInteger.valueOf(FLOOR));
        assertThat(PaymentsRecords.OpenVaultGateV1.decode(chain.ledger.query(OpenVaultQueries.OPEN_VAULT_GATE,
                new byte[0])).anchored()).isTrue();
        chain.block(chain.exitMode());
        assertThat(PaymentsRecords.ExitModeV1.decode(chain.ledger.query(OpenVaultQueries.EXIT_MODE, new byte[0]))
                .frozenHeight()).isEqualTo(3);
    }

    @Test
    void tickerUniquenessFoldsOnlyAsciiLetters() {
        assertThat(AssetPaymentsSettings.foldTicker("UsDm-1")).isEqualTo("usdm-1");
        // No locale or Unicode case mapping: a dotted capital I and a Kelvin sign stay themselves.
        assertThat(AssetPaymentsSettings.foldTicker("\u0130K\u212a")).isEqualTo("\u0130k\u212a");
        start();
        assertThat(chain.list(NEWT, "UsDm").reason()).isEqualTo("TICKER_TAKEN");
    }

    @Test
    void theInfoViewHoldsSixteenProgrammableVaultsAndTheLaneCap() {
        PaymentsRecords.RegistryEntryV1 cip113 = AssetPaymentsSettings.parse(CHAIN, AssetPaymentsCip113Test.settings())
                .vaults().get(1);
        PaymentsRecords.Cip113Custody pins = cip113.custody().orElseThrow();
        List<RegistryEntryV1> vaults = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_VAULTS; i++) {
            AssetId asset = AssetId.of(filled(28, 0x10 + i), filled(32, 0xee));
            vaults.add(new RegistryEntryV1(GatewayIds.vaultId(DOMAIN, asset, 0), asset, filled(28, 0x30 + i),
                    "addr_test1" + "x".repeat(100), AssetStatus.ACTIVE, Long.MAX_VALUE, Long.MAX_VALUE,
                    "T".repeat(16), 19, Optional.of(pins)));
        }
        for (int i = 0; i < AssetPaymentsContract.MAX_LANES; i++) {
            AssetId asset = AssetId.of(filled(28, i), filled(32, 0xdd));
            vaults.add(new RegistryEntryV1(GatewayIds.laneId(DOMAIN, asset), asset, OPEN_HASH,
                    "addr_test1" + "y".repeat(100), AssetStatus.WIND_DOWN, 0, Long.MAX_VALUE,
                    String.format("L%015d", i), 19));
        }
        PaymentsViewQueries.Info info = new PaymentsViewQueries.Info(filled(400, 1), Long.MAX_VALUE,
                "d".repeat(64), "p".repeat(64), Quantities.MAX_U64, Quantities.MAX_U64, vaults,
                Optional.of(filled(40, 2)), new AssetPaymentsSettings.DatumBounds(65_536, 64), Quantities.MAX_U64);
        byte[] encoded = info.encode();
        assertThat(encoded.length).isGreaterThan(65_536).isLessThan(PaymentsViewQueries.Info.MAX_INFO_BYTES);
        assertThat(PaymentsViewQueries.Info.decode(encoded).vaults()).isEqualTo(vaults);
    }

    @Test
    void aTopUpBeforeTheListingCountsAndALookAlikeFundsNothing() {
        start();
        chain.openGate();
        chain.block(chain.topUp(TOKE_LANE, FLOOR).message());
        Observed lookAlike = chain.output(VaultOutputShape.LANE_TOP_UP, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), FLOOR, of(TOKE, 1));
        chain.block(lookAlike.message());
        DepositRecordV1 junk = chain.record(lookAlike.depositId());
        assertThat(junk.status()).isEqualTo(Status.UNATTRIBUTED);
        assertThat(junk.vaultId()).isEqualTo(TOKE_LANE);
        assertThat(chain.ledger.get(AssetPaymentsContract.laneFloorKey(NEWT_LANE))).isEmpty();
        chain.list(TOKE, "TOKE");
        Observed deposit = chain.deposit(alice, of(TOKE, 5));
        chain.block(deposit.message());
        assertThat(chain.record(deposit.depositId()).status()).isEqualTo(Status.CREDITED);
    }

    @Test
    void anObservationDelayedAcrossAListingIsCreditedAndADedicatedAssetIsNeverListed() {
        start();
        Observed early = chain.deposit(alice, of(NEWT, 9));
        chain.creditable(NEWT, "NEWT");
        chain.block(early.message());
        assertThat(chain.record(early.depositId()).status()).isEqualTo(Status.CREDITED);
        Observed dedicated = chain.deposit(alice, of(USDM, 9));
        chain.block(dedicated.message());
        assertThat(chain.record(dedicated.depositId()).reason()).isEqualTo(Reason.DEDICATED_ASSET);
        assertThat(chain.record(dedicated.depositId()).vaultId()).isEqualTo(GatewayIds.laneId(DOMAIN, USDM));
        assertThat(chain.held(alice)).isEmpty();
    }

    @Test
    void anUnpayableRefundAddressIsMalformedWithZeroCreditInEveryLaneState() {
        start();
        HexFormat hex = HexFormat.of();
        List<byte[]> unpayable = List.of(hex.parseHex("61" + HexFormat.of().formatHex(alice.keyHash())),
                hex.parseHex("70" + HexFormat.of().formatHex(OPEN_HASH)),
                hex.parseHex("e0" + HexFormat.of().formatHex(alice.keyHash())));
        for (AssetId asset : List.of(TOKE, NEWT)) { // TOKE: held (not listed); NEWT: creditable
            if (asset.equals(NEWT)) chain.creditable(NEWT, "NEWT");
            for (byte[] refund : unpayable) {
                Observed observed = chain.deposit(alice, refund, of(asset, 10));
                chain.block(observed.message());
                assertThat(chain.record(observed.depositId()).reason()).isEqualTo(Reason.DATUM_MALFORMED);
            }
        }
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();
        assertThat(chain.held(alice)).isEmpty();
    }

    // ------------------------------------------------------------------ CLAIM_DEPOSIT (D8)

    @Test
    void claimDepositCreditsAHeldDepositOnceAtTheClaimHeight() {
        start();
        Observed held = chain.deposit(alice, of(NEWT, 25));
        chain.block(held.message());
        assertThat(chain.held(alice)).containsExactly(new PaymentsRecords.HeldEntry(held.depositId(), NEWT_LANE, NEWT));
        IntentEnvelopeV1 unlisted = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, unlisted));
        assertThat(chain.reason(unlisted)).isEqualTo("LANE_NOT_LISTED");
        chain.creditable(NEWT, "NEWT");
        // Listing does not credit held deposits by itself.
        assertThat(chain.record(held.depositId()).status()).isEqualTo(Status.UNCREDITED);
        IntentEnvelopeV1 wrongSigner = chain.claim(bob, held.depositId());
        chain.block(chain.owner(bob, wrongSigner));
        assertThat(chain.reason(wrongSigner)).isEqualTo("NOT_BENEFICIARY");
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, claim));
        assertThat(chain.reason(claim)).isEmpty();
        DepositRecordV1 record = chain.record(held.depositId());
        assertThat(record.status()).isEqualTo(Status.CREDITED);
        assertThat(record.height()).isEqualTo(chain.ledger.height); // I56: the claim's height
        assertThat(record.creditedAmount()).isEqualTo(BigInteger.valueOf(25));
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(25));
        assertThat(chain.ledger.minAda(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(1_500_000));
        assertThat(chain.ledger.counters(NEWT_LANE).credited()).isEqualTo(BigInteger.valueOf(25));
        assertThat(chain.held(alice)).isEmpty();
        assertThat(chain.ledger.get(AssetPaymentsContract.heldKey(alice.accountId()))).isEmpty();
        IntentEnvelopeV1 twice = chain.claim(alice, held.depositId());
        IntentEnvelopeV1 release = chain.release(alice, held.depositId());
        chain.block(chain.owner(alice, twice), chain.owner(alice, release));
        assertThat(chain.reason(twice)).isEqualTo("NOT_HELD");
        assertThat(chain.reason(release)).isEqualTo("NOT_RELEASABLE");
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(25));
    }

    @Test
    void claimDepositIsRefusedForAPausedOrWoundDownLaneAndAfterARelease() {
        start();
        chain.creditable(NEWT, "NEWT");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED));
        Observed paused = chain.deposit(alice, of(NEWT, 3));
        chain.block(paused.message());
        assertThat(chain.record(paused.depositId()).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.ACTIVE));
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.WIND_DOWN));
        Observed tokens = chain.deposit(alice, of(TOKE, 3));
        chain.block(tokens.message());
        chain.creditable(TOKE, "TOKE");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(TOKE_LANE, AssetStatus.DEPOSITS_PAUSED));
        IntentEnvelopeV1 pausedClaim = chain.claim(alice, tokens.depositId());
        chain.block(chain.owner(alice, pausedClaim));
        assertThat(chain.reason(pausedClaim)).isEqualTo("DEPOSITS_PAUSED");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(TOKE_LANE, AssetStatus.WIND_DOWN));
        IntentEnvelopeV1 woundDown = chain.claim(alice, tokens.depositId());
        chain.block(chain.owner(alice, woundDown));
        assertThat(chain.reason(woundDown)).isEqualTo("DEPOSITS_PAUSED");
        IntentEnvelopeV1 release = chain.release(alice, tokens.depositId());
        chain.block(chain.owner(alice, release));
        assertThat(chain.reason(release)).isEmpty();
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(TOKE_LANE, AssetStatus.ACTIVE));
        IntentEnvelopeV1 afterRelease = chain.claim(alice, tokens.depositId());
        chain.block(chain.owner(alice, afterRelease));
        assertThat(chain.reason(afterRelease)).isEqualTo("NOT_HELD");
        assertThat(chain.ledger.balance(TOKE_LANE, alice)).isZero();
    }

    @Test
    void claimAndReleaseAreNeverCarriedByASession() {
        start();
        Observed held = chain.deposit(alice, of(NEWT, 4));
        chain.block(held.message());
        chain.creditable(NEWT, "NEWT");
        byte[] sessionSeed = filled(32, 0x33);
        byte[] sessionKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed);
        IntentEnvelopeV1 grantIntent = chain.env(alice, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(NEWT_LANE, BigInteger.TEN, BigInteger.TEN)), List.of(),
                        chain.time + 500_000).encode());
        chain.block(chain.owner(alice, grantIntent));
        assertThat(chain.reason(grantIntent)).isEmpty();
        // A session cannot be granted the deposit actions, and a session-signed claim authenticates nothing.
        IntentEnvelopeV1 delegateClaim = chain.env(alice, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.CLAIM_DEPOSIT),
                        List.of(), List.of(), chain.time + 500_000).encode());
        chain.block(chain.owner(alice, delegateClaim));
        assertThat(chain.reason(delegateClaim)).isEqualTo("ACTION_NOT_DELEGABLE");
        IntentEnvelopeV1.Session who = new IntentEnvelopeV1.Session(PaymentsHarness.intentId(grantIntent));
        IntentEnvelopeV1 sessionClaim = envelope(alice.accountId(), AssetPaymentsContract.CLAIM_DEPOSIT, who,
                ++chain.nonce, chain.time + 60_000, new PaymentsBodies.DepositRef(held.depositId()).encode());
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        chain.block(intent(session(sessionSeed, sessionClaim)));
        assertThat(chain.ledger.receipt(sessionClaim)).isEmpty();
        assertThat(changed(before, chain.ledger.state)).isEmpty();
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
    }

    // ------------------------------------------------------------------ RELEASE_DEPOSIT (D9)

    @Test
    void everyReleasableReasonIsReleasedOnceAtTheReleaseHeight() {
        start();
        chain.creditable(NEWT, "NEWT");
        Observed pending = chain.deposit(alice, of(TOKE, 1));
        Observed dedicated = chain.deposit(alice, of(USDM, 1));
        Observed lovelace = chain.deposit(alice, Map.of());
        Observed mixed = chain.deposit(alice, Map.of(TOKE, BigInteger.ONE, NEWT, BigInteger.ONE));
        Observed unknown = chain.deposit(carol, of(NEWT, 1));
        Observed full = chain.deposit(alice, Map.of(NEWT, Quantities.MAX_U64));
        Observed overflow = chain.deposit(alice, of(NEWT, 1));
        chain.block(pending.message(), dedicated.message(), lovelace.message(), mixed.message(), unknown.message(),
                full.message(), overflow.message());
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED));
        Observed paused = chain.deposit(alice, of(NEWT, 1));
        chain.block(paused.message());
        Map<Observed, Reason> expected = new java.util.LinkedHashMap<>();
        expected.put(pending, Reason.PENDING_LISTING);
        expected.put(dedicated, Reason.DEDICATED_ASSET);
        expected.put(lovelace, Reason.NOT_A_TOKEN);
        expected.put(mixed, Reason.MIXED_ASSETS);
        expected.put(unknown, Reason.UNKNOWN_BENEFICIARY);
        expected.put(overflow, Reason.BALANCE_OVERFLOW);
        expected.put(paused, Reason.DEPOSITS_PAUSED);
        expected.forEach((observed, reason) -> assertThat(chain.record(observed.depositId()).reason()).as(
                reason.name()).isEqualTo(reason));
        chain.block(chain.register(carol)); // F11: an unknown beneficiary registers first
        for (Observed observed : expected.keySet()) {
            TestWallet owner = observed == unknown ? carol : alice;
            IntentEnvelopeV1 release = chain.release(owner, observed.depositId());
            chain.block(chain.owner(owner, release));
            assertThat(chain.reason(release)).as(chain.record(observed.depositId()).toString()).isEmpty();
            DepositRecordV1 record = chain.record(observed.depositId());
            assertThat(record.reason()).isEqualTo(Reason.RELEASED);
            assertThat(record.status()).isEqualTo(Status.UNCREDITED);
            assertThat(record.height()).isEqualTo(chain.ledger.height);
            IntentEnvelopeV1 twice = chain.release(owner, observed.depositId());
            chain.block(chain.owner(owner, twice));
            assertThat(chain.reason(twice)).isEqualTo("NOT_RELEASABLE");
        }
        assertThat(chain.held(alice)).isEmpty();
    }

    @Test
    void aDedicatedRecordAndAMalformedDepositAreNotReleasable() {
        start();
        Hash32 tx = chain.nextTx();
        Hash32 depositId = GatewayIds.depositId(USDM_VAULT, tx, 0);
        AssetDepositClaimV1 claim = new AssetDepositClaimV1(depositId, USDM_VAULT, tx, 0, 1_000, Hash32.of(L1_BLOCK),
                VaultOutputShape.DEPOSIT, new AssetDepositClaimV1.Account(carol.accountId()), BigInteger.TEN,
                BigInteger.valueOf(1_500_000), 0, Hash32.of(filled(32, 0xee)));
        List<Message> messages = new ArrayList<>(List.of(chain.anchorIfNeeded()));
        messages.add(deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(tx.bytes()), 0, 1_000,
                L1_BLOCK, claim.encode())));
        chain.block(messages.toArray(Message[]::new));
        assertThat(chain.record(depositId).reason()).isEqualTo(Reason.UNKNOWN_BENEFICIARY);
        chain.block(chain.register(carol));
        IntentEnvelopeV1 release = chain.release(carol, depositId);
        Observed malformed = chain.deposit(carol, HexFormat.of().parseHex("e0" + "11".repeat(28)), of(NEWT, 1));
        chain.block(chain.owner(carol, release), malformed.message());
        assertThat(chain.reason(release)).isEqualTo("NOT_OPEN_VAULT");
        assertThat(chain.record(depositId).reason()).isEqualTo(Reason.UNKNOWN_BENEFICIARY);
        IntentEnvelopeV1 releaseMalformed = chain.release(carol, malformed.depositId());
        chain.block(chain.owner(carol, releaseMalformed));
        assertThat(chain.reason(releaseMalformed)).isEqualTo("NOT_RELEASABLE");
    }

    // ------------------------------------------------------------------ the held index (D7)

    @Test
    void theHeldIndexStopsAt32ButEveryHeldDepositStaysClaimableById() {
        start();
        List<Observed> deposits = new ArrayList<>();
        for (int i = 0; i < 33; i++) deposits.add(chain.deposit(alice, of(NEWT, i + 1)));
        chain.block(deposits.subList(0, 20).stream().map(Observed::message).toArray(Message[]::new));
        chain.block(deposits.subList(20, 33).stream().map(Observed::message).toArray(Message[]::new));
        assertThat(chain.held(alice)).hasSize(32);
        Observed beyond = deposits.getLast();
        assertThat(chain.held(alice)).noneMatch(entry -> entry.depositId().equals(beyond.depositId()));
        assertThat(chain.record(beyond.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
        chain.creditable(NEWT, "NEWT");
        IntentEnvelopeV1 claimBeyond = chain.claim(alice, beyond.depositId());
        IntentEnvelopeV1 claimFirst = chain.claim(alice, deposits.getFirst().depositId());
        chain.block(chain.owner(alice, claimBeyond), chain.owner(alice, claimFirst));
        assertThat(chain.reason(claimBeyond)).isEmpty();
        assertThat(chain.reason(claimFirst)).isEmpty();
        assertThat(chain.held(alice)).hasSize(31);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isEqualTo(BigInteger.valueOf(34));
    }

    // ------------------------------------------------------------------ TRANSFER and ROTATE_OWNER (D2, D6)

    @Test
    void transferResolvesADedicatedVaultAndALaneByFormulaAndRotationRewritesLaneLeaves() {
        start();
        chain.creditable(NEWT, "NEWT");
        Observed lane = chain.deposit(alice, of(NEWT, 50));
        Hash32 tx = chain.nextTx();
        AssetDepositClaimV1 usdm = new AssetDepositClaimV1(GatewayIds.depositId(USDM_VAULT, tx, 0), USDM_VAULT, tx, 0,
                1_000, Hash32.of(L1_BLOCK), VaultOutputShape.DEPOSIT,
                new AssetDepositClaimV1.Account(alice.accountId()), BigInteger.valueOf(40),
                BigInteger.valueOf(1_500_000), 0, Hash32.of(filled(32, 0xee)));
        chain.block(lane.message(), deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(
                tx.bytes()), 0, 1_000, L1_BLOCK, usdm.encode())));
        IntentEnvelopeV1 toLane = chain.env(alice, AssetPaymentsContract.TRANSFER,
                new PaymentsBodies.Transfer(NEWT, bob.accountId(), BigInteger.valueOf(20)).encode());
        IntentEnvelopeV1 toVault = chain.env(alice, AssetPaymentsContract.TRANSFER,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.valueOf(15)).encode());
        IntentEnvelopeV1 unlisted = chain.env(alice, AssetPaymentsContract.TRANSFER,
                new PaymentsBodies.Transfer(TOKE, bob.accountId(), BigInteger.ONE).encode());
        chain.block(chain.owner(alice, toLane), chain.owner(alice, toVault), chain.owner(alice, unlisted));
        assertThat(chain.reason(toLane)).isEmpty();
        assertThat(chain.reason(toVault)).isEmpty();
        assertThat(chain.reason(unlisted)).isEqualTo("UNKNOWN_ASSET");
        assertThat(chain.ledger.balance(NEWT_LANE, bob)).isEqualTo(BigInteger.valueOf(20));
        assertThat(chain.ledger.balance(USDM_VAULT, bob)).isEqualTo(BigInteger.valueOf(15));

        TestWallet next = TestWallet.of(3);
        IntentEnvelopeV1 rotate = chain.env(alice, WalletAuthorizer.ROTATE_OWNER,
                WalletAuthorizer.rotationBody(next.credential()));
        chain.block(intent(rotation(alice, next, rotate)));
        assertThat(chain.reason(rotate)).isEmpty();
        assertThat(chain.ledger.leaf(NEWT_LANE, alice).orElseThrow().holderKeyHash()).isEqualTo(next.keyHash());
        assertThat(chain.ledger.leaf(USDM_VAULT, alice).orElseThrow().holderKeyHash()).isEqualTo(next.keyHash());
    }

    // ------------------------------------------------------------------ payouts (D5)

    Hash32 withdraw(TestWallet wallet, Hash32 vaultId, long amount, long vaultLovelace) {
        IntentEnvelopeV1 request = chain.env(wallet, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(vaultId, wallet.address(), BigInteger.valueOf(amount),
                        BigInteger.valueOf(vaultLovelace)).encode());
        chain.block(chain.owner(wallet, request));
        assertThat(chain.reason(request)).isEmpty();
        return Hash32.of(chain.ledger.get(AssetPaymentsContract.intentClaimKey(PaymentsHarness.intentId(request)))
                .orElseThrow());
    }

    Message payout(Hash32 laneId, PayoutObservationV1.Source source, Hash32 claimId, long quantity, long lovelace,
                   TestWallet recipient) {
        return payout(laneId, source, claimId, quantity, lovelace, recipient, AssetValue.EMPTY);
    }

    /** {@code swept}: output 0's native assets, reported only by an open-vault sweep. */
    Message payout(Hash32 laneId, PayoutObservationV1.Source source, Hash32 claimId, long quantity, long lovelace,
                   TestWallet recipient, AssetValue swept) {
        Hash32 tx = chain.nextTx();
        PayoutObservationV1 claim = new PayoutObservationV1(DOMAIN, laneId, tx, 1_000, Hash32.of(L1_BLOCK),
                claimId.bytes()[31] & 0x0f, 1, source, List.of(claimId), List.of(new PayoutClaimV1.Payout(
                recipient.address(), BigInteger.valueOf(quantity), BigInteger.valueOf(lovelace))),
                source == PayoutObservationV1.Source.CONTINUATION ? Optional.of(new PayoutClaimV1.Continuation(1,
                        BigInteger.ZERO, BigInteger.valueOf(FLOOR), 0, Hash32.of(filled(32, 0xcc))))
                        : Optional.empty(), true, source == PayoutObservationV1.Source.SWEEP_PAID
                ? Optional.of(PayoutObservationV1.sweptAssetsDigest(swept)) : Optional.empty());
        return Chain.l1(PAYOUTS, tx, 1, claim.encode());
    }

    SettlementRecords.ClaimStatus claimStatus(Hash32 claimId) {
        byte[] key = new PayoutConfirmation(AssetPaymentsContract.PREFIX, PAYOUTS, DOMAIN, 86_400_000L,
                id -> Optional.empty()).claimStatusKey(claimId);
        return chain.ledger.get(key).map(SettlementRecords.ClaimStatusV1::decode).orElseThrow().status();
    }

    @Test
    void lanePayoutsAreConfirmedByIdAgainstTheLaneQuantity() {
        start();
        chain.creditable(NEWT, "NEWT");
        Observed funds = chain.deposit(alice, of(NEWT, 100));
        Observed more = chain.deposit(alice, of(NEWT, 1));
        chain.block(funds.message(), more.message());
        Hash32 tokens = withdraw(alice, NEWT_LANE, 40, 1_300_000);
        Hash32 creditOnly = withdraw(alice, NEWT_LANE, 0, 1_200_000);
        // The second payout output carries an extra token next to the lane quantity; the observer reports the lane
        // quantity, so it confirms the same way.
        chain.block(payout(NEWT_LANE, PayoutObservationV1.Source.CONTINUATION, tokens, 40, 1_400_000, alice),
                payout(NEWT_LANE, PayoutObservationV1.Source.CONTINUATION, creditOnly, 0, 1_200_000, alice));
        assertThat(claimStatus(tokens)).isEqualTo(SettlementRecords.ClaimStatus.PAID);
        assertThat(claimStatus(creditOnly)).isEqualTo(SettlementRecords.ClaimStatus.PAID);
        assertThat(chain.ledger.counters(NEWT_LANE).paid()).isEqualTo(BigInteger.valueOf(40));
        assertThat(chain.ledger.counters(NEWT_LANE).lovelacePaid()).isEqualTo(BigInteger.valueOf(2_500_000));
        chain.ledger.checkInvariants();
    }

    @Test
    void anUnknownLaneIsIgnoredAndAKnownClaimUnderAnUnlistedLaneHalts() {
        start();
        chain.creditable(NEWT, "NEWT");
        chain.block(chain.deposit(alice, of(NEWT, 100)).message());
        Hash32 claimId = withdraw(alice, NEWT_LANE, 40, 1_300_000);
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        chain.block(payout(TOKE_LANE, PayoutObservationV1.Source.CONTINUATION, Hash32.of(filled(32, 0x99)), 1,
                1_000_000, alice));
        assertThat(changed(before, chain.ledger.state)).isEmpty();
        chain.block(payout(TOKE_LANE, PayoutObservationV1.Source.CONTINUATION, claimId, 40, 1_400_000, alice));
        assertThat(claimStatus(claimId)).isEqualTo(SettlementRecords.ClaimStatus.PAID_MISMATCH);
        assertThat(DomainStatusV1.decode(chain.ledger.get(AssetPaymentsContract.domainStatusKey()).orElseThrow())
                .status()).isEqualTo(DomainStatusV1.Status.HALTED);
    }

    @Test
    void aSweepIsConfirmedByItsSweepPaidIdUnderTheOpenVault() {
        start();
        Hash32 swept = chain.nextTx();
        SweepCommitment commitment = SweepCommitment.of(NEWT, swept, 0, BigInteger.valueOf(2_000_000),
                Map.of(NEWT, BigInteger.ONE, TOKE, BigInteger.ONE));
        Hash32 claimId = commitment.claimId(DOMAIN, OPEN, alice.address(), 0);
        ClaimLeafV1 leaf = commitment.leaf(claimId, OPEN, alice.address(), 1, T0);
        // No ledger path reserves sweeps yet (ADR-065 D11); the test writes the reserved governed claim.
        new PayoutConfirmation(AssetPaymentsContract.PREFIX, PAYOUTS, DOMAIN, 86_400_000L, id -> Optional.empty())
                .writeReserved(new org.yanoproject.x.assets.contracts.AssetAccounts.Store() {
                    @Override public Optional<byte[]> get(byte[] key) { return chain.ledger.get(key); }
                    @Override public void put(byte[] key, byte[] value) { chain.ledger.writer().put(key, value); }
                    @Override public void delete(byte[] key) { chain.ledger.writer().delete(key); }
                }, leaf);
        chain.block(payout(OPEN, PayoutObservationV1.Source.SWEEP_PAID, claimId, 0, 2_000_000, alice, leaf.value()));
        assertThat(claimStatus(claimId)).isEqualTo(SettlementRecords.ClaimStatus.PAID);
        assertThat(DomainStatusV1.decode(chain.ledger.get(AssetPaymentsContract.domainStatusKey()).orElseThrow())
                .status()).isEqualTo(DomainStatusV1.Status.ACTIVE);
        assertThat(leaf.value()).isEqualTo(AssetValue.of(Map.of(NEWT, BigInteger.ONE, TOKE, BigInteger.ONE)));
    }

    // ------------------------------------------------------------------ retirement (D9) and exit mode (D16)

    @Test
    void heldDepositsDoNotBlockRetirementAndStayReleasable() {
        start();
        Observed held = chain.deposit(alice, of(NEWT, 5));
        chain.block(held.message());
        chain.creditable(NEWT, "NEWT");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.WIND_DOWN));
        chain.time += 3_600_000;
        assertThat(chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.RETIRED))
                .outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        IntentEnvelopeV1 release = chain.release(alice, held.depositId());
        chain.block(chain.owner(alice, claim));
        chain.block(chain.owner(alice, release));
        assertThat(chain.reason(claim)).isEqualTo("DEPOSITS_PAUSED");
        assertThat(chain.reason(release)).isEmpty();
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.RELEASED);
    }

    @Test
    void theExitModeFreezeRefusesEveryIntentAndCredit() {
        start();
        Observed held = chain.deposit(alice, of(NEWT, 5));
        Observed lovelace = chain.deposit(alice, Map.of());
        chain.block(held.message(), lovelace.message());
        chain.creditable(NEWT, "NEWT");
        chain.block(chain.exitMode());
        assertThat(chain.ledger.get(AssetPaymentsContract.exitModeKey())).isPresent();
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        IntentEnvelopeV1 release = chain.release(alice, lovelace.depositId());
        IntentEnvelopeV1 register = chain.env(carol, WalletAuthorizer.REGISTER_ACCOUNT,
                PaymentsBodies.REGISTER_ACCOUNT);
        Observed late = chain.deposit(alice, of(NEWT, 6));
        chain.block(chain.owner(alice, claim), chain.owner(alice, release), chain.owner(carol, register),
                late.message(), chain.exitMode());
        assertThat(chain.reason(claim)).isEqualTo("EXIT_MODE");
        assertThat(chain.reason(release)).isEqualTo("EXIT_MODE");
        assertThat(chain.reason(register)).isEqualTo("EXIT_MODE");
        assertThat(chain.record(late.depositId()).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
        assertThat(chain.ledger.balance(NEWT_LANE, alice)).isZero();
        assertThat(PaymentsRecords.ExitModeV1.decode(chain.ledger.get(AssetPaymentsContract.exitModeKey())
                .orElseThrow()).height()).isLessThan(chain.ledger.height); // recorded once
    }

    /**
     * ADR-059 D8g §7: once exit mode is recorded, the machine names the frozen height as the node-local
     * proof-retention floor, so nodes keep every proof the user exits prove under the frozen root; before, none.
     */
    @Test
    void theRecordedFreezeNamesTheFrozenHeightAsTheProofRetentionFloor() {
        start();
        assertThat(chain.ledger.machine.proofRetentionFloor(chain.ledger.writer())).isEmpty();
        chain.block(chain.exitMode());
        assertThat(chain.ledger.machine.proofRetentionFloor(chain.ledger.writer())).hasValue(3);
        // An unreadable record keeps every proof.
        chain.ledger.writer().put(AssetPaymentsContract.exitModeKey(), new byte[] {1});
        assertThat(chain.ledger.machine.proofRetentionFloor(chain.ledger.writer())).hasValue(0);
    }

    /**
     * ADR-071 D9 (I14): every storage tier keeps the anchored versions from the latest L1-stable anchor on, so an
     * escape-hatch chain needs no proof-retention warning in any tier.
     */
    @Test
    void anEscapeHatchChainNeedsNoProofRetentionWarningInAnyTier() {
        Map<String, String> open = new HashMap<>(OpenVaultFixture.openSettings());
        AssetPaymentsSettings withHatch = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, open);
        for (String tier : List.of("archive", "prune-proofs", "prune-history")) {
            open.put("storage.tier", tier);
            assertThat(warnings(withHatch, open)).as(tier).isEmpty();
        }
    }

    private static List<String> warnings(AssetPaymentsSettings settings, Map<String, String> chain) {
        return DataAvailability.check(settings, Optional.empty(), chain, java.util.OptionalLong.empty()).warnings();
    }

    @Test
    void theFreezeAlsoServesAChainWithoutAnOpenVault() {
        // FW2: an exit-mode thread comes with the forced inbox, whose reserved claims need a payout observer.
        Map<String, String> settings = new HashMap<>(AssetPaymentsPayoutTest.settings());
        settings.put("machines.asset-payments.exit-mode-observer-id", EXIT);
        settings.put("observers." + EXIT + ".type", "asset-exit-mode-v1");
        settings.put("observers." + EXIT + ".exit-mode.policy-id", OpenVaultFixture.EXIT_POLICY);
        settings.put("observers." + EXIT + ".exit-mode.script-hash", OpenVaultFixture.EXIT_SCRIPT);
        OpenVaultFixture.forcedInbox(settings);
        chain = new Chain(new PaymentsHarness(settings));
        start();
        chain.block(chain.exitMode());
        IntentEnvelopeV1 transfer = chain.env(alice, AssetPaymentsContract.TRANSFER,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.ONE).encode());
        chain.block(chain.owner(alice, transfer));
        assertThat(chain.reason(transfer)).isEqualTo("EXIT_MODE");
    }

    // ------------------------------------------------------------------ active queues (D6)

    void creditUsdm(TestWallet wallet, long amount) {
        Hash32 tx = chain.nextTx();
        AssetDepositClaimV1 usdm = new AssetDepositClaimV1(GatewayIds.depositId(USDM_VAULT, tx, 0), USDM_VAULT, tx, 0,
                1_000, Hash32.of(L1_BLOCK), VaultOutputShape.DEPOSIT,
                new AssetDepositClaimV1.Account(wallet.accountId()), BigInteger.valueOf(amount),
                BigInteger.valueOf(1_500_000), 0, Hash32.of(filled(32, 0xee)));
        chain.block(deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(tx.bytes()), 0, 1_000,
                L1_BLOCK, usdm.encode())));
    }

    PaymentsRecords.ActiveQueuesV1 active() {
        return chain.ledger.get(AssetPaymentsContract.activeQueuesKey()).map(PaymentsRecords.ActiveQueuesV1::decode)
                .orElse(PaymentsRecords.ActiveQueuesV1.EMPTY);
    }

    @Test
    void everyActiveQueueDedicatedOrLaneIsFlushedFromTheActiveSet() {
        chain = new Chain(new PaymentsHarness(openSettings(), effectsProfile(16_384, 100)));
        start();
        chain.creditable(NEWT, "NEWT");
        chain.creditable(TOKE, "TOKE");
        chain.block(chain.deposit(alice, of(NEWT, 100)).message(), chain.deposit(alice, of(TOKE, 100)).message());
        creditUsdm(alice, 40);
        chain.ledger.refuse = effect -> true;
        Hash32 usdm = withdraw(alice, USDM_VAULT, 10, 1_400_000);
        Hash32 newt = withdraw(alice, NEWT_LANE, 10, 1_400_000);
        withdraw(alice, TOKE_LANE, 10, 1_400_000);
        PaymentsRecords.ActiveQueuesV1 active = active();
        // Entries are kept in their stable key order (id bytes), whatever order they became active in.
        assertThat(active.entries()).extracting(PaymentsRecords.ActiveQueue::id).containsExactlyElementsOf(
                java.util.stream.Stream.of(USDM_VAULT, NEWT_LANE, TOKE_LANE).sorted().toList());
        Map<Hash32, Integer> bits = active.entries().stream().collect(Collectors.toMap(
                PaymentsRecords.ActiveQueue::id, PaymentsRecords.ActiveQueue::shards));
        assertThat(bits.get(USDM_VAULT)).isEqualTo(1 << SettlementBatchV1.shardOf(usdm));
        assertThat(bits.get(NEWT_LANE)).isEqualTo(1 << SettlementBatchV1.shardOf(newt));
        int emitted = chain.ledger.emitted.size();
        chain.ledger.refuse = effect -> false;
        chain.block();
        assertThat(chain.ledger.emitted.size()).isEqualTo(emitted + 3);
        assertThat(chain.ledger.get(AssetPaymentsContract.activeQueuesKey())).isEmpty();
    }

    @Test
    void underAPartialEffectLimitEveryReadyQueueEventuallyEmits() {
        chain = new Chain(new PaymentsHarness(openSettings(), effectsProfile(16_384, 100)));
        start();
        chain.creditable(NEWT, "NEWT");
        chain.creditable(TOKE, "TOKE");
        for (int i = 0; i < 4; i++) {
            chain.block(chain.deposit(alice, of(NEWT, 25)).message(), chain.deposit(alice, of(TOKE, 25)).message());
            creditUsdm(alice, 25);
        }
        chain.ledger.refuse = effect -> true;
        Set<String> ready = new java.util.TreeSet<>();
        for (Hash32 vault : List.of(USDM_VAULT, NEWT_LANE, TOKE_LANE)) {
            for (int i = 0; i < 4; i++) {
                ready.add(vault.hex() + "/" + SettlementBatchV1.shardOf(withdraw(alice, vault, 5, 1_400_000)));
            }
        }
        assertThat(ready.size()).isGreaterThan(3);
        chain.ledger.refuse = effect -> false;
        chain.ledger.maxPerBlock = 1;
        int before = chain.ledger.emitted.size();
        for (int block = 0; block < ready.size(); block++) {
            chain.block();
            assertThat(chain.ledger.emitted.size()).as("one batch per block").isEqualTo(before + block + 1);
        }
        Set<String> flushed = new java.util.TreeSet<>();
        for (var entry : chain.ledger.emitted.subList(before, chain.ledger.emitted.size())) {
            SettlementBatchV1 batch = SettlementBatchV1.decode(entry.getValue().payload());
            assertThat(flushed.add(batch.vaultId().hex() + "/" + batch.shardIndex())).isTrue();
        }
        assertThat(flushed).isEqualTo(ready);
        assertThat(chain.ledger.get(AssetPaymentsContract.activeQueuesKey())).isEmpty();
    }

    /** A REQUEST_WITHDRAWAL to {@code recipient}; returns the claim id. */
    Hash32 withdrawTo(TestWallet wallet, Hash32 vaultId, byte[] recipient, long amount, long vaultLovelace) {
        IntentEnvelopeV1 request = chain.env(wallet, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(vaultId, recipient, BigInteger.valueOf(amount),
                        BigInteger.valueOf(vaultLovelace)).encode());
        chain.block(chain.owner(wallet, request));
        assertThat(chain.reason(request)).isEmpty();
        return Hash32.of(chain.ledger.get(AssetPaymentsContract.intentClaimKey(PaymentsHarness.intentId(request)))
                .orElseThrow());
    }

    /** A payable recipient whose claim, reserved next, routes to {@code shard} (claim ids bind the recipient). */
    byte[] recipientForShard(Hash32 vaultId, AssetId asset, long amount, int shard) {
        long sequence = chain.ledger.get(AssetPaymentsContract.claimSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        for (int salt = 0; ; salt++) {
            byte[] recipient = new byte[29];
            recipient[0] = 0x60;
            java.util.Arrays.fill(recipient, 1, 29, (byte) 0x5a);
            recipient[1] = (byte) salt;
            recipient[2] = (byte) (salt >>> 8);
            Hash32 claimId = GatewayIds.claimId(DOMAIN, vaultId,
                    org.yanoproject.x.assets.contracts.ClaimKind.USER_WITHDRAWAL, alice.accountId(), recipient,
                    AssetValue.single(asset, BigInteger.valueOf(amount)), BigInteger.ZERO, sequence);
            if (SettlementBatchV1.shardOf(claimId) == shard) return recipient;
        }
    }

    IntentEnvelopeV1 oneTokenWithdrawal(Hash32 laneId) {
        return chain.env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(laneId,
                alice.address(), BigInteger.ONE, BigInteger.ZERO).encode());
    }

    @Test
    void aWaitingPairIsNeverOvertakenByQueuesThatEmptyAndRefill() {
        // Codex's scenario (C12, C14): batch size 1, one effect per block. A holds two ready claims on one shard; B
        // and C hold one each. Each block, only the B or C queue that just emitted (so drained and left the active
        // set) is refilled. Refilled queues keep their key, so A's second claim emits within one pass of the keys.
        Map<String, String> settings = openSettings();
        settings.put("machines.asset-payments.settlement.batch-size", "1");
        settings.put("machines.asset-payments.settlement.min-queued-vault-lovelace", "0");
        chain = new Chain(new PaymentsHarness(settings, effectsProfile(16_384, 100)));
        start();
        chain.creditable(NEWT, "NEWT");
        chain.creditable(TOKE, "TOKE");
        chain.block(chain.deposit(alice, of(NEWT, 1_000)).message(), chain.deposit(alice, of(TOKE, 1_000)).message());
        creditUsdm(alice, 1_000);
        chain.ledger.refuse = effect -> true;
        Hash32 a1 = withdrawTo(alice, USDM_VAULT, recipientForShard(USDM_VAULT, USDM, 1, 7), 1, 0);
        Hash32 a2 = withdrawTo(alice, USDM_VAULT, recipientForShard(USDM_VAULT, USDM, 1, 7), 1, 0);
        assertThat(SettlementBatchV1.shardOf(a1)).isEqualTo(SettlementBatchV1.shardOf(a2)).isEqualTo(7);
        // B and C are queued once, before emissions are enabled.
        IntentEnvelopeV1 firstB = oneTokenWithdrawal(NEWT_LANE);
        IntentEnvelopeV1 firstC = oneTokenWithdrawal(TOKE_LANE);
        chain.block(chain.owner(alice, firstB), chain.owner(alice, firstC));
        assertThat(active().entries()).hasSize(3);
        chain.ledger.refuse = effect -> false;
        chain.ledger.maxPerBlock = 1;
        Set<Hash32> pending = new java.util.HashSet<>(List.of(a1, a2));
        List<Message> refills = new ArrayList<>();
        int blocks = 0;
        while (!pending.isEmpty()) {
            // A pass of the keys visits at most 16 shards of each of the three queues.
            assertThat(++blocks).as("A's claims are starved").isLessThanOrEqualTo(2 * 16 * 3);
            int before = chain.ledger.emitted.size();
            chain.block(refills.toArray(Message[]::new));
            assertThat(chain.ledger.emitted.size()).isLessThanOrEqualTo(before + 1);
            refills = new ArrayList<>();
            for (var entry : chain.ledger.emitted.subList(before, chain.ledger.emitted.size())) {
                SettlementBatchV1 batch = SettlementBatchV1.decode(entry.getValue().payload());
                pending.removeAll(batch.claimIds());
                // Only the queue that just drained is refilled, so it leaves the active set and comes back.
                if (!batch.vaultId().equals(USDM_VAULT)) {
                    refills.add(chain.owner(alice, oneTokenWithdrawal(batch.vaultId())));
                }
            }
        }
        assertThat(blocks).isLessThanOrEqualTo(6);
    }

    @Test
    void queuesWaitingOutTheBatchWindowLeaveTheStateUntouched() {
        Map<String, String> settings = openSettings();
        settings.put("machines.asset-payments.settlement.batch-wait-ms", "600000");
        chain = new Chain(new PaymentsHarness(settings, effectsProfile(16_384, 100)));
        start();
        chain.creditable(NEWT, "NEWT");
        chain.block(chain.deposit(alice, of(NEWT, 100)).message());
        int before = chain.ledger.emitted.size();
        withdraw(alice, NEWT_LANE, 10, 1_400_000);
        assertThat(chain.ledger.get(AssetPaymentsContract.activeQueuesKey())).isPresent();
        Map<String, byte[]> waiting = new TreeMap<>(chain.ledger.state);
        chain.block();
        chain.block();
        assertThat(changed(waiting, chain.ledger.state)).isEmpty();
        assertThat(chain.ledger.emitted.size()).isEqualTo(before);
    }

    @Test
    void theAccountViewHoldsEveryBalanceAndSixteenFullGrants() {
        List<PaymentsViewQueries.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_VAULTS + AssetPaymentsContract.MAX_LANES; i++) {
            Hash32 vaultId = Hash32.of(filled(32, i));
            leaves.add(new PaymentsViewQueries.Leaf(vaultId, Optional.of(new org.yanoproject.x.assets.contracts
                    .ExitLeafV1(filled(28, 0x11), vaultId, Quantities.MAX_U64, Quantities.MAX_U64).encode())));
        }
        List<PaymentsViewQueries.Grant> grants = new ArrayList<>();
        for (int g = 0; g < AssetPaymentsContract.MAX_GRANTS_PER_ACCOUNT; g++) {
            List<SessionGrantV1.Limit> limits = new ArrayList<>();
            List<PaymentsViewQueries.Usage> usage = new ArrayList<>();
            List<byte[]> recipients = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                Hash32 vaultId = Hash32.of(filled(32, 0x80 + i));
                limits.add(new SessionGrantV1.Limit(vaultId, Quantities.MAX_U64, Quantities.MAX_U64));
                usage.add(new PaymentsViewQueries.Usage(vaultId, Quantities.MAX_U64));
                recipients.add(filled(28, i));
            }
            SessionGrantV1 grant = new SessionGrantV1(Hash32.of(filled(32, g)), alice.accountId(), filled(32, 0x22),
                    List.of(AssetPaymentsContract.TRANSFER), limits, recipients, Long.MAX_VALUE);
            grants.add(new PaymentsViewQueries.Grant(grant, grant.encode(), usage));
        }
        PaymentsViewQueries.Account account = new PaymentsViewQueries.Account(Optional.of(filled(600, 3)), leaves,
                grants);
        byte[] encoded = account.encode();
        assertThat(encoded.length).isGreaterThan(65_536)
                .isLessThan(PaymentsViewQueries.Account.MAX_ACCOUNT_BYTES);
        PaymentsViewQueries.Account decoded = PaymentsViewQueries.Account.decode(encoded);
        assertThat(decoded.leaves()).hasSize(leaves.size());
        assertThat(decoded.grants()).hasSize(16);
        assertThat(decoded.encode()).isEqualTo(encoded);
    }

    @Test
    void aChainWithoutAnOpenVaultKeepsItsDedicatedFlush() {
        Map<String, String> settings = new java.util.LinkedHashMap<>(PaymentsHarness.settings());
        settings.put("machines.asset-payments.payout-observer-id", PAYOUTS);
        chain = new Chain(new PaymentsHarness(settings, effectsProfile(16_384, 100)));
        start();
        creditUsdm(alice, 40);
        int before = chain.ledger.emitted.size();
        withdraw(alice, USDM_VAULT, 10, 1_400_000);
        assertThat(chain.ledger.emitted.size()).isEqualTo(before + 1);
        assertThat(chain.ledger.get(AssetPaymentsContract.activeQueuesKey())).isEmpty();
    }

    @Test
    void afterTheFreezeNoBatchIsEmittedAndClosedBatchesAreNotRequeued() {
        chain = new Chain(new PaymentsHarness(openSettings(), effectsProfile(16_384, 100)));
        start();
        chain.creditable(NEWT, "NEWT");
        chain.block(chain.deposit(alice, of(NEWT, 100)).message(), chain.deposit(alice, of(NEWT, 1)).message());
        int before = chain.ledger.emitted.size();
        Hash32 emittedClaim = withdraw(alice, NEWT_LANE, 10, 1_400_000);
        assertThat(chain.ledger.emitted.size()).isEqualTo(before + 1);
        var batch = chain.ledger.emitted.getLast();
        chain.ledger.refuse = effect -> true;
        Hash32 queuedClaim = withdraw(alice, NEWT_LANE, 10, 1_400_000);
        chain.block(chain.exitMode());
        chain.ledger.refuse = effect -> false;
        chain.block();
        assertThat(chain.ledger.emitted.size()).isEqualTo(before + 1); // nothing emitted after the freeze
        long sequence = SettlementBatchV1.sequenceOf(batch.getValue().scope());
        assertThat(chain.ledger.get(AssetPaymentsContract.settleBatchKey(sequence))).isPresent();
        Map<String, byte[]> queues = new TreeMap<>(chain.ledger.state);
        chain.time += 1_000;
        chain.ledger.effectResult(chain.time, batch.getKey(), batch.getValue(),
                org.yanoproject.x.framework.api.appchain.effects.EffectOutcome.EXPIRED);
        assertThat(chain.ledger.get(AssetPaymentsContract.settleBatchKey(sequence))).isEmpty();
        // The closed batch's claim stays RESERVED for a proof Exit, and no queue grew.
        assertThat(claimStatus(emittedClaim)).isEqualTo(SettlementRecords.ClaimStatus.RESERVED);
        assertThat(claimStatus(queuedClaim)).isEqualTo(SettlementRecords.ClaimStatus.RESERVED);
        assertThat(changed(queues, chain.ledger.state)).allMatch(key -> !new String(HexFormat.of().parseHex(key),
                java.nio.charset.StandardCharsets.ISO_8859_1).startsWith("ap/settle-queue"));
        assertThat(chain.ledger.emitted.size()).isEqualTo(before + 1);
    }

    // ------------------------------------------------------------------ I55

    @Test
    void aChainWithoutAnOpenVaultIgnoresTheOpenVaultInputs() {
        chain = new Chain(new PaymentsHarness());
        start();
        Observed open = chain.deposit(alice, of(NEWT, 5));
        IntentEnvelopeV1 claim = chain.claim(alice, open.depositId());
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        // The anchor and shard-bootstrap inputs are every chain's (gateway readiness gates); the open vault's are not.
        chain.block(open.message(), chain.owner(alice, claim));
        assertThat(changed(before, chain.ledger.state)).isEmpty();
        assertThat(chain.ledger.state.keySet()).noneMatch(key -> {
            String ascii = new String(HexFormat.of().parseHex(key), java.nio.charset.StandardCharsets.ISO_8859_1);
            return ascii.startsWith("ap/lanes") || ascii.startsWith("ap/lane-floor/") || ascii.startsWith("ap/held/")
                    || ascii.startsWith("ap/active-queues") || ascii.startsWith("ap/exit-mode");
        });
    }
}
