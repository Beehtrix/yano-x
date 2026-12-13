package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedOutcome;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedReason;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedRecordV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.Chain;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.EXIT;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.EXIT_POLICY;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.EXIT_SCRIPT;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.L1_BLOCK;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.NEWT;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.Observed;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-059 D8g R3-R5 and ADR-065 D18 through the {@code asset-payments} state machine: every finalized forced request
 * gets exactly one {@code forced/<requestId>} record, {@code RESERVED} with the claim a voluntary withdrawal would
 * reserve, {@code REJECTED} for each listed reason, or (D18) {@code RELEASED} through the {@code RELEASE_DEPOSIT}
 * transition; it is processed while {@code PAUSED} and under any registry status, refused once exit mode is recorded,
 * and pruned by the token's burn. Replay is deterministic, and the settings enforce the D8g §8 bounds and R5.
 */
class AssetPaymentsForcedWithdrawalTest {
    static final String FORCED = "forced";
    static final String M = "machines.asset-payments.";

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    int requestSeed = 0x10;

    /** {@code base} plus a forced inbox (and the exit-mode observer it needs, when {@code base} has none). */
    static Map<String, String> forced(Map<String, String> base) {
        Map<String, String> settings = new LinkedHashMap<>(base);
        if (!settings.containsKey(M + "exit-mode-observer-id")) {
            settings.put(M + "exit-mode-observer-id", EXIT);
            settings.put("observers." + EXIT + ".type", "asset-exit-mode-v1");
            settings.put("observers." + EXIT + ".exit-mode.policy-id", EXIT_POLICY);
            settings.put("observers." + EXIT + ".exit-mode.script-hash", EXIT_SCRIPT);
        }
        settings.put(M + "forced.observer-id", FORCED);
        String o = "observers." + FORCED + ".";
        settings.put(o + "type", "asset-forced-withdrawal-v1");
        settings.put(o + "domain.address-network-id", "0");
        settings.put(o + "domain.network-magic", String.valueOf(NETWORK_MAGIC));
        settings.put(o + "domain.chain-id", CHAIN);
        settings.put(o + "domain.genesis-id", GENESIS);
        settings.put(o + "min-stability-depth", "1");
        settings.put(o + "forced-inbox.policy-id", "f1".repeat(28));
        return settings;
    }

    static Map<String, String> dedicated() {
        return forced(AssetPaymentsPayoutTest.settings());
    }

    static Map<String, String> open() {
        return forced(OpenVaultFixture.openSettings());
    }

    Chain chain(Map<String, String> settings) {
        return new Chain(new PaymentsHarness(settings));
    }

    /** Registers alice and bob and credits alice 10 ADA, and 100 USDM with 1.5 ADA of min-ADA credit. */
    void fund(Chain chain) {
        chain.block(chain.register(alice), chain.register(bob));
        chain.block(new AssetPaymentsStateMachineTest().l1(output(ADA_ADDRESS, alice, lovelace(10_000_000)),
                output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 100))));
    }

    Hash32 nextRequestId() {
        return Hash32.of(filled(32, requestSeed++));
    }

    /** A finalized inbox output observation, as {@code asset-forced-withdrawal-v1} reports it. */
    Message request(Chain chain, Hash32 requestId, Optional<ForcedWithdrawalDatumV1> datum, Hash32 domain) {
        Hash32 tx = chain.nextTx();
        return Chain.l1(FORCED, tx, 0, ForcedWithdrawalObservationV1.request(domain, tx, 0, 1_000,
                Hash32.of(L1_BLOCK), requestId, datum).encode());
    }

    Message request(Chain chain, Hash32 requestId, TestWallet account, Hash32 vault, Long amount, byte[] recipient,
                    TestWallet requester) {
        return request(chain, requestId, Optional.of(new ForcedWithdrawalDatumV1(account.accountId(), vault,
                Optional.ofNullable(amount).map(BigInteger::valueOf), recipient, requester.keyHash(), T0)), DOMAIN);
    }

    Message burn(Chain chain, Hash32 requestId) {
        Hash32 tx = chain.nextTx();
        return Chain.l1(FORCED, tx, 1, ForcedWithdrawalObservationV1.burn(DOMAIN, tx, 1, 1_000, Hash32.of(L1_BLOCK),
                requestId).encode());
    }

    static Optional<ForcedRecordV1> record(Chain chain, Hash32 requestId) {
        return chain.ledger.get(AssetPaymentsContract.forcedKey(requestId)).map(ForcedRecordV1::decode);
    }

    static ForcedReason reason(Chain chain, Hash32 requestId) {
        ForcedRecordV1 record = record(chain, requestId).orElseThrow();
        assertThat(record.outcome()).isEqualTo(ForcedOutcome.REJECTED);
        return record.reason();
    }

    static Hash32 claimOf(Chain chain, Hash32 requestId) {
        ForcedRecordV1 record = record(chain, requestId).orElseThrow();
        assertThat(record.outcome()).isEqualTo(ForcedOutcome.RESERVED);
        return record.id().orElseThrow();
    }

    static Optional<ClaimLeafV1> leaf(Chain chain, Hash32 claimId) {
        return chain.ledger.get(AssetPaymentsWithdrawalTest.RECORDS.claimLeafKey(claimId)).map(ClaimLeafV1::decode);
    }

    // ------------------------------------------------------------------ RESERVED (R3)

    @Test
    void aForcedWithdrawalReservesExactlyTheClaimAVoluntaryOneReserves() {
        Chain forced = chain(dedicated());
        Chain voluntary = chain(dedicated());
        fund(forced);
        fund(voluntary);
        Hash32 requestId = nextRequestId();
        forced.block(request(forced, requestId, alice, USDM_VAULT, 40L, alice.address(), alice));
        IntentEnvelopeV1 withdrawal = voluntary.env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(USDM_VAULT, alice.address(), BigInteger.valueOf(40),
                        BigInteger.valueOf(1_500_000)).encode());
        voluntary.block(voluntary.owner(alice, withdrawal));
        assertThat(voluntary.reason(withdrawal)).isEmpty();

        Hash32 claimId = claimOf(forced, requestId);
        assertThat(claimId).isEqualTo(AssetPaymentsWithdrawalTest.expectedClaimId(USDM_VAULT, USDM, alice,
                alice.address(), 40, 1_500_000, 0));
        assertThat(record(forced, requestId).orElseThrow().height()).isEqualTo(forced.ledger.height);
        // The same leaf, status, balances, counters, index and queue as the voluntary claim.
        assertThat(leaf(forced, claimId)).isEqualTo(leaf(voluntary, claimId)).isPresent();
        assertThat(forced.ledger.balance(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(60));
        assertThat(forced.ledger.minAda(USDM_VAULT, alice)).isZero();
        assertThat(forced.ledger.counters(USDM_VAULT)).isEqualTo(voluntary.ledger.counters(USDM_VAULT));
        Map<String, byte[]> withoutIntent = new TreeMap<>(voluntary.ledger.state);
        Map<String, byte[]> withoutRequest = new TreeMap<>(forced.ledger.state);
        withoutRequest.remove(HexFormat.of().formatHex(AssetPaymentsContract.forcedKey(requestId)));
        // The voluntary chain additionally holds the intent's window marker and intent-claim link.
        for (String key : List.copyOf(withoutIntent.keySet())) {
            if (!withoutRequest.containsKey(key)) withoutIntent.remove(key);
        }
        assertThat(withoutRequest.keySet()).isEqualTo(withoutIntent.keySet());
        String window = HexFormat.of().formatHex("ap/rw/intents/".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (String key : withoutRequest.keySet()) {
            // The window's bucket and meta hold the voluntary chain's extra intent.
            if (key.startsWith(window)) continue;
            assertThat(withoutRequest.get(key)).as(key).isEqualTo(withoutIntent.get(key));
        }
        assertThat(AssetPaymentsWithdrawalTest.status(forced.ledger, claimId).orElseThrow().status())
                .isEqualTo(SettlementRecords.ClaimStatus.RESERVED);
        forced.ledger.checkInvariants();
    }

    @Test
    void allWithdrawsTheWholeBalanceAndATokenClaimCarriesTheCappedCredit() {
        Chain chain = chain(dedicated());
        fund(chain);
        Hash32 ada = nextRequestId();
        Hash32 usdm = nextRequestId();
        chain.block(request(chain, ada, alice, ADA_VAULT, null, alice.address(), alice),
                request(chain, usdm, alice, USDM_VAULT, null, alice.address(), alice));
        ClaimLeafV1 adaClaim = leaf(chain, claimOf(chain, ada)).orElseThrow();
        assertThat(adaClaim.value()).isEqualTo(AssetValue.single(AssetId.ADA, BigInteger.valueOf(10_000_000)));
        assertThat(adaClaim.vaultLovelace()).isZero();
        assertThat(adaClaim.kind()).isEqualTo(ClaimKind.USER_WITHDRAWAL);
        ClaimLeafV1 tokenClaim = leaf(chain, claimOf(chain, usdm)).orElseThrow();
        assertThat(tokenClaim.value()).isEqualTo(AssetValue.single(USDM, BigInteger.valueOf(100)));
        assertThat(tokenClaim.vaultLovelace()).isEqualTo(BigInteger.valueOf(1_500_000));
        assertThat(chain.ledger.balance(ADA_VAULT, alice)).isZero();
        assertThat(chain.ledger.balance(USDM_VAULT, alice)).isZero();
        // ALL of an empty token balance is a credit-only claim of the remaining credit, or BELOW_MINIMUM.
        chain.block(new AssetPaymentsStateMachineTest().l1(output(USDM_ADDRESS, bob, lovelace(1_200_000),
                token(USDM, 5))));
        Hash32 bobAll = nextRequestId();
        chain.block(request(chain, bobAll, bob, USDM_VAULT, 5L, bob.address(), bob));
        assertThat(leaf(chain, claimOf(chain, bobAll)).orElseThrow().vaultLovelace())
                .isEqualTo(BigInteger.valueOf(1_200_000));
        Hash32 empty = nextRequestId();
        chain.block(request(chain, empty, bob, USDM_VAULT, null, bob.address(), bob));
        assertThat(reason(chain, empty)).isEqualTo(ForcedReason.BELOW_MINIMUM);
        chain.ledger.checkInvariants();
    }

    // ------------------------------------------------------------------ REJECTED (R3)

    @Test
    void everyRejectionReasonIsRecordedAndWritesNothingElse() {
        Chain chain = chain(dedicated());
        fund(chain);
        byte[] scriptAddress = HexFormat.of().parseHex("70" + "11".repeat(28));
        Map<Message, ForcedReason> expected = new LinkedHashMap<>();
        Map<Message, Hash32> ids = new LinkedHashMap<>();
        java.util.function.BiConsumer<Message, ForcedReason> expect = (message, reason) -> expected.put(message,
                reason);
        Hash32 id;
        ids.put(request(chain, id = nextRequestId(), Optional.empty(), DOMAIN), id);
        expect.accept(last(ids), ForcedReason.MALFORMED);
        ids.put(request(chain, id = nextRequestId(), Optional.of(new ForcedWithdrawalDatumV1(alice.accountId(),
                USDM_VAULT, Optional.of(BigInteger.ONE), alice.address(), alice.keyHash(), T0)),
                Hash32.of(filled(32, 0x99))), id);
        expect.accept(last(ids), ForcedReason.WRONG_DOMAIN);
        ids.put(request(chain, id = nextRequestId(), carol, USDM_VAULT, 1L, carol.address(), carol), id);
        expect.accept(last(ids), ForcedReason.UNKNOWN_ACCOUNT);
        ids.put(request(chain, id = nextRequestId(), alice, USDM_VAULT, 1L, bob.address(), bob), id);
        expect.accept(last(ids), ForcedReason.NOT_OWNER);
        ids.put(request(chain, id = nextRequestId(), alice, Hash32.of(filled(32, 0x42)), 1L, alice.address(), alice),
                id);
        expect.accept(last(ids), ForcedReason.UNKNOWN_VAULT);
        ids.put(request(chain, id = nextRequestId(), alice, USDM_VAULT, 1L, scriptAddress, alice), id);
        expect.accept(last(ids), ForcedReason.INFEASIBLE_RECIPIENT);
        ids.put(request(chain, id = nextRequestId(), alice, ADA_VAULT, 1L, alice.address(), alice), id);
        expect.accept(last(ids), ForcedReason.BELOW_MINIMUM);
        ids.put(request(chain, id = nextRequestId(), alice, USDM_VAULT, 101L, alice.address(), alice), id);
        expect.accept(last(ids), ForcedReason.INSUFFICIENT_BALANCE);

        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        chain.block(expected.keySet().toArray(Message[]::new));
        for (Map.Entry<Message, ForcedReason> entry : expected.entrySet()) {
            assertThat(reason(chain, ids.get(entry.getKey()))).as(entry.getValue().name()).isEqualTo(entry.getValue());
        }
        // Only the records were written: no balance, claim, index or queue changed.
        Map<String, byte[]> after = new TreeMap<>(chain.ledger.state);
        ids.values().forEach(requestId -> after.remove(HexFormat.of().formatHex(
                AssetPaymentsContract.forcedKey(requestId))));
        assertThat(after.keySet()).isEqualTo(before.keySet());
        after.forEach((key, value) -> assertThat(value).as(key).isEqualTo(before.get(key)));
    }

    static Message last(Map<Message, Hash32> ids) {
        return List.copyOf(ids.keySet()).getLast();
    }

    @Test
    void noRegistryStatusAndNoPauseRejectsAForcedWithdrawal() {
        Chain chain = chain(dedicated());
        fund(chain);
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT, PaymentsRecords.AssetStatus.WIND_DOWN));
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(ADA_VAULT,
                PaymentsRecords.AssetStatus.TRANSFERS_PAUSED));
        chain.govern(new PaymentsGovernanceV1.Pause());
        // A voluntary withdrawal of the same balance is refused while the vault winds down; the forced one is not.
        Hash32 usdm = nextRequestId();
        Hash32 ada = nextRequestId();
        chain.block(request(chain, usdm, alice, USDM_VAULT, 10L, alice.address(), alice),
                request(chain, ada, alice, ADA_VAULT, 2_000_000L, alice.address(), alice));
        assertThat(claimOf(chain, usdm)).isNotNull();
        assertThat(claimOf(chain, ada)).isNotNull();
        assertThat(chain.ledger.balance(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(90));
    }

    @Test
    void theOwnerIsTheAccountsCurrentCredentialAfterARotation() {
        Chain chain = chain(dedicated());
        fund(chain);
        IntentEnvelopeV1 rotate = chain.env(alice, WalletAuthorizer.ROTATE_OWNER,
                WalletAuthorizer.rotationBody(carol.credential()));
        chain.block(intent(rotation(alice, carol, rotate)));
        assertThat(chain.reason(rotate)).isEmpty();
        Hash32 old = nextRequestId();
        Hash32 current = nextRequestId();
        chain.block(request(chain, old, alice, USDM_VAULT, 10L, alice.address(), alice),
                request(chain, current, alice, USDM_VAULT, 10L, alice.address(), carol));
        assertThat(reason(chain, old)).isEqualTo(ForcedReason.NOT_OWNER);
        assertThat(claimOf(chain, current)).isNotNull();
    }

    @Test
    void afterTheExitModeFreezeEveryRequestIsDomainFrozen() {
        Chain chain = chain(dedicated());
        fund(chain);
        chain.block(chain.exitMode());
        Hash32 id = nextRequestId();
        chain.block(request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice));
        assertThat(reason(chain, id)).isEqualTo(ForcedReason.DOMAIN_FROZEN);
        assertThat(chain.ledger.balance(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(100));
        // A freeze in the same block, after the request, leaves the request processed.
        Chain same = chain(dedicated());
        fund(same);
        Hash32 first = nextRequestId();
        same.block(request(same, first, alice, USDM_VAULT, 10L, alice.address(), alice), same.exitMode());
        assertThat(claimOf(same, first)).isNotNull();
    }

    // ------------------------------------------------------------------ exactly one record, pruning (R3, R4)

    @Test
    void aRedeliveredRequestIsANoOpAndTheBurnPrunesItsRecord() {
        Chain chain = chain(dedicated());
        fund(chain);
        Hash32 id = nextRequestId();
        Message request = request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice);
        chain.block(request);
        chain.block(request);
        chain.block(request(chain, id, alice, USDM_VAULT, 20L, alice.address(), alice));
        Hash32 claimId = claimOf(chain, id);
        assertThat(chain.ledger.balance(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(90));
        assertThat(chain.ledger.get(AssetPaymentsContract.claimSequenceKey()).map(bytes ->
                PaymentsRecords.decodeU64s(bytes, 1)[0])).contains(1L);
        // The query and the burn.
        assertThat(PaymentsViewQueries.decodeSingle(chain.ledger.query(PaymentsViewQueries.FORCED, id.bytes())))
                .map(ForcedRecordV1::decode).contains(ForcedRecordV1.reserved(claimId, record(chain, id)
                        .orElseThrow().height()));
        chain.block(burn(chain, id));
        assertThat(record(chain, id)).isEmpty();
        assertThat(PaymentsViewQueries.decodeSingle(chain.ledger.query(PaymentsViewQueries.FORCED, id.bytes())))
                .isEmpty();
        // The reserved claim is untouched by pruning; a burn of a pruned or never-recorded token changes nothing.
        assertThat(leaf(chain, claimId)).isPresent();
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        chain.block(burn(chain, id), burn(chain, nextRequestId()));
        assertThat(chain.ledger.state.keySet()).isEqualTo(before.keySet());
    }

    @Test
    void replayIsDeterministic() {
        List<Map<String, byte[]>> states = new java.util.ArrayList<>();
        for (int run = 0; run < 2; run++) {
            requestSeed = 0x10;
            Chain chain = chain(open());
            chain.block(chain.register(alice), chain.register(bob));
            Observed held = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
            chain.block(held.message(), new AssetPaymentsStateMachineTest().l1(output(USDM_ADDRESS, alice,
                    lovelace(1_500_000), token(USDM, 100)))[0]);
            Hash32 one = nextRequestId();
            Hash32 two = nextRequestId();
            chain.block(request(chain, one, alice, USDM_VAULT, 7L, alice.address(), alice),
                    request(chain, two, alice, held.depositId(), null, alice.address(), alice),
                    request(chain, nextRequestId(), bob, USDM_VAULT, 1L, bob.address(), bob));
            chain.block(burn(chain, one));
            states.add(new TreeMap<>(chain.ledger.state));
        }
        assertThat(states.get(1).keySet()).isEqualTo(states.get(0).keySet());
        states.get(0).forEach((key, value) -> assertThat(states.get(1).get(key)).as(key).isEqualTo(value));
    }

    // ------------------------------------------------------------------ RELEASED (ADR-065 D18)

    @Test
    void aForcedReleaseIsTheReleaseDepositTransition() {
        Chain forced = chain(open());
        Chain voluntary = chain(open());
        Observed[] held = new Observed[2];
        int index = 0;
        for (Chain chain : List.of(forced, voluntary)) {
            chain.block(chain.register(alice));
            held[index] = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
            chain.block(held[index].message());
            assertThat(chain.record(held[index].depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
            assertThat(chain.held(alice)).hasSize(1);
            index++;
        }
        Hash32 id = nextRequestId();
        forced.block(request(forced, id, alice, held[0].depositId(), null, carol.address(), alice));
        IntentEnvelopeV1 release = voluntary.release(alice, held[1].depositId());
        voluntary.block(voluntary.owner(alice, release));
        assertThat(voluntary.reason(release)).isEmpty();

        ForcedRecordV1 record = record(forced, id).orElseThrow();
        assertThat(record).isEqualTo(ForcedRecordV1.released(held[0].depositId(), forced.ledger.height));
        assertThat(forced.record(held[0].depositId()).encode()).isEqualTo(voluntary.record(held[1].depositId())
                .encode());
        assertThat(forced.record(held[0].depositId()).reason()).isEqualTo(Reason.RELEASED);
        assertThat(forced.held(alice)).isEmpty();
        // A released record is no longer releasable.
        Hash32 again = nextRequestId();
        forced.block(request(forced, again, alice, held[0].depositId(), null, alice.address(), alice));
        assertThat(reason(forced, again)).isEqualTo(ForcedReason.NOT_RELEASABLE);
    }

    @Test
    void anUnregisteredBeneficiaryReleasesWithItsPaymentKey() {
        Chain chain = chain(open());
        Observed held = chain.deposit(carol, Map.of(NEWT, BigInteger.ONE));
        chain.block(held.message());
        assertThat(chain.record(held.depositId()).status()).isEqualTo(DepositRecordV1.Status.UNCREDITED);
        Hash32 stranger = nextRequestId();
        Hash32 owner = nextRequestId();
        chain.block(request(chain, stranger, carol, held.depositId(), null, carol.address(), bob),
                request(chain, owner, carol, held.depositId(), null, carol.address(), carol));
        assertThat(reason(chain, stranger)).isEqualTo(ForcedReason.NOT_OWNER);
        assertThat(record(chain, owner).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RELEASED);
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.RELEASED);
    }

    /** FW3: an unregistered beneficiary's own key releases whether its account id is a payment or a stake one. */
    @Test
    void anUnregisteredStakeKeyBeneficiaryReleasesWithItsStakeKey() {
        Chain chain = chain(open());
        byte[] stakeKey = filled(28, 0x5c);
        byte[] stakeAccount = WalletAuthorizer.accountId(new org.yanoproject.x.walletauth.CardanoCredential(
                org.yanoproject.x.walletauth.CardanoCredential.Kind.STAKE_KEY, stakeKey, 0));
        Observed held = chain.output(org.yanoproject.x.assets.contracts.VaultOutputShape.DEPOSIT, Optional.empty(),
                new org.yanoproject.x.assets.contracts.OpenDepositClaimV1.Datum(
                        new org.yanoproject.x.assets.contracts.DepositDatumV1(stakeAccount, carol.address(),
                                carol.keyHash())), 1_500_000, Map.of(NEWT, BigInteger.ONE));
        chain.block(held.message());
        Hash32 wrongKind = nextRequestId();
        Hash32 owner = nextRequestId();
        chain.block(request(chain, wrongKind, Optional.of(new ForcedWithdrawalDatumV1(stakeAccount, held.depositId(),
                        Optional.empty(), carol.address(), carol.keyHash(), T0)), DOMAIN),
                request(chain, owner, Optional.of(new ForcedWithdrawalDatumV1(stakeAccount, held.depositId(),
                        Optional.empty(), carol.address(), stakeKey, T0)), DOMAIN));
        assertThat(reason(chain, wrongKind)).isEqualTo(ForcedReason.NOT_OWNER);
        assertThat(record(chain, owner).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RELEASED);
    }

    /**
     * A store failure is not a decision: it propagates, so the block's application fails as a whole and a replay
     * decides the request once, instead of one node recording a rejection where another reserves.
     */
    @Test
    void aStoreFailurePropagatesAndRecordsNothing() {
        Chain chain = chain(dedicated());
        fund(chain);
        byte[] account = AssetPaymentsContract.accountKey(alice.accountId());
        chain.ledger.failRead = key -> java.util.Arrays.equals(key, account);
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        Hash32 id = nextRequestId();
        Message request = request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice);
        assertThatThrownBy(() -> chain.block(request)).isInstanceOf(IllegalStateException.class);
        chain.ledger.failRead = key -> false;
        assertThat(record(chain, id)).isEmpty();
        assertThat(chain.ledger.state.keySet()).isEqualTo(before.keySet());
    }

    /**
     * Codex round 3: a store read that throws IllegalArgumentException is still the store's failure, never the
     * request's MALFORMED: it propagates, and a healthy replay of the same observation reserves.
     */
    @Test
    void aStoreReadFailingWithIllegalArgumentPropagatesAndAReplayReserves() {
        Chain chain = chain(dedicated());
        fund(chain);
        byte[] account = AssetPaymentsContract.accountKey(alice.accountId());
        chain.ledger.failRead = key -> java.util.Arrays.equals(key, account);
        chain.ledger.readFailure = () -> new IllegalArgumentException("store reports a bad key");
        Hash32 id = nextRequestId();
        Message request = request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice);
        assertThatThrownBy(() -> chain.block(request)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("store reports");
        assertThat(record(chain, id)).isEmpty();
        chain.ledger.failRead = key -> false;
        chain.block(request);
        assertThat(record(chain, id).orElseThrow().outcome()).isEqualTo(ForcedOutcome.RESERVED);
    }

    /** Codex round 3: a store failure while recording the freeze escapes, so a replay records it. */
    @Test
    void aStoreFailureWhileRecordingTheFreezeEscapesAndAReplayFreezes() {
        Chain chain = chain(dedicated());
        fund(chain);
        byte[] freeze = AssetPaymentsContract.exitModeKey();
        chain.ledger.failRead = key -> java.util.Arrays.equals(key, freeze);
        chain.ledger.readFailure = () -> new IllegalArgumentException("store reports a bad key");
        Message exit = chain.exitMode();
        assertThatThrownBy(() -> chain.block(exit)).isInstanceOf(IllegalArgumentException.class);
        chain.ledger.failRead = key -> false;
        assertThat(chain.ledger.get(freeze)).isEmpty();
        chain.block(exit);
        assertThat(chain.ledger.get(freeze)).isPresent();
        Hash32 id = nextRequestId();
        chain.block(request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice));
        assertThat(reason(chain, id)).isEqualTo(ForcedReason.DOMAIN_FROZEN);
    }

    /** The same rule for a deposit: a store failure escapes and the replayed observation credits once. */
    @Test
    void aStoreFailureWhileCreditingADepositEscapesAndAReplayCredits() {
        Chain chain = chain(dedicated());
        chain.block(chain.register(alice));
        Message[] deposit = new AssetPaymentsStateMachineTest().l1(output(ADA_ADDRESS, alice, lovelace(5_000_000)));
        byte[] prefix = "ap/deposit/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        chain.ledger.failRead = key -> key.length > prefix.length
                && java.util.Arrays.equals(java.util.Arrays.copyOf(key, prefix.length), prefix);
        assertThatThrownBy(() -> chain.block(deposit)).isInstanceOf(IllegalStateException.class);
        chain.ledger.failRead = key -> false;
        assertThat(chain.ledger.balance(ADA_VAULT, alice)).isZero();
        chain.block(deposit);
        chain.block(deposit);
        assertThat(chain.ledger.balance(ADA_VAULT, alice)).isEqualTo(BigInteger.valueOf(5_000_000));
    }

    /** FW5: a deterministic input error while deciding is MALFORMED, its partial writes dropped. */
    @Test
    void aDeterministicInputErrorIsMalformed() {
        Chain chain = chain(dedicated());
        fund(chain);
        chain.ledger.writer().put(AssetPaymentsContract.accountKey(alice.accountId()), new byte[] {0x01});
        Map<String, byte[]> before = new TreeMap<>(chain.ledger.state);
        Hash32 id = nextRequestId();
        chain.block(request(chain, id, alice, USDM_VAULT, 10L, alice.address(), alice));
        assertThat(reason(chain, id)).isEqualTo(ForcedReason.MALFORMED);
        Map<String, byte[]> after = new TreeMap<>(chain.ledger.state);
        after.remove(HexFormat.of().formatHex(AssetPaymentsContract.forcedKey(id)));
        assertThat(after.keySet()).isEqualTo(before.keySet());
    }

    @Test
    void forcedReleaseRefusals() {
        Chain chain = chain(open());
        chain.block(chain.register(alice), chain.register(bob));
        Observed held = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        Message usdm = new AssetPaymentsStateMachineTest().l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                token(USDM, 100)))[0];
        chain.block(held.message(), usdm);
        Hash32 credited = GatewayIds.depositId(USDM_VAULT, Hash32.of(filled(32, 0x40)), 0);
        Map<Hash32, ForcedReason> expected = new LinkedHashMap<>();
        List<Message> messages = new java.util.ArrayList<>();
        Hash32 id;
        messages.add(request(chain, id = nextRequestId(), alice, held.depositId(), 10L, alice.address(), alice));
        expected.put(id, ForcedReason.MALFORMED);
        messages.add(request(chain, id = nextRequestId(), alice, Hash32.of(filled(32, 0x43)), null, alice.address(),
                alice));
        expected.put(id, ForcedReason.UNKNOWN_VAULT);
        messages.add(request(chain, id = nextRequestId(), bob, held.depositId(), null, bob.address(), bob));
        expected.put(id, ForcedReason.NOT_OWNER);
        messages.add(request(chain, id = nextRequestId(), alice, held.depositId(), null, alice.address(), bob));
        expected.put(id, ForcedReason.NOT_OWNER);
        // A dedicated vault's credited record is not an open-vault record that RELEASE_DEPOSIT would release.
        messages.add(request(chain, id = nextRequestId(), alice, credited, null, alice.address(), alice));
        expected.put(id, ForcedReason.NOT_RELEASABLE);
        chain.block(messages.toArray(Message[]::new));
        assertThat(chain.record(credited).status()).isEqualTo(DepositRecordV1.Status.CREDITED);
        expected.forEach((requestId, reason) -> assertThat(reason(chain, requestId)).as(reason.name())
                .isEqualTo(reason));
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
        // After the freeze, a release request is DOMAIN_FROZEN too.
        chain.block(chain.exitMode());
        Hash32 frozen = nextRequestId();
        chain.block(request(chain, frozen, alice, held.depositId(), null, alice.address(), alice));
        assertThat(reason(chain, frozen)).isEqualTo(ForcedReason.DOMAIN_FROZEN);
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
    }

    @Test
    void withoutAnOpenVaultADepositIdIsAnUnknownVaultWithNoLookup() {
        Chain chain = chain(dedicated());
        fund(chain);
        Hash32 depositId = GatewayIds.depositId(USDM_VAULT, Hash32.of(filled(32, 0x40)), 1);
        assertThat(chain.ledger.depositRecord(depositId)).isPresent();
        Hash32 id = nextRequestId();
        chain.block(request(chain, id, alice, depositId, null, alice.address(), alice));
        assertThat(reason(chain, id)).isEqualTo(ForcedReason.UNKNOWN_VAULT);
    }

    @Test
    void aListedLaneIsWithdrawnLikeADedicatedVault() {
        Chain chain = chain(open());
        chain.block(chain.register(alice));
        chain.creditable(NEWT, "NEWT");
        Observed deposit = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        chain.block(deposit.message());
        Hash32 lane = GatewayIds.laneId(DOMAIN, NEWT);
        assertThat(chain.ledger.balance(lane, alice)).isEqualTo(BigInteger.TEN);
        Hash32 id = nextRequestId();
        chain.block(request(chain, id, alice, lane, null, alice.address(), alice));
        ClaimLeafV1 leaf = leaf(chain, claimOf(chain, id)).orElseThrow();
        assertThat(leaf.vaultId()).isEqualTo(lane);
        assertThat(leaf.value()).isEqualTo(AssetValue.single(NEWT, BigInteger.TEN));
    }

    // ------------------------------------------------------------------ settings (R5, D8g §8, I55)

    @Test
    void theForcedInboxIsPartOfTheDigestOnlyWhenConfigured() {
        AssetPaymentsSettings plain = AssetPaymentsSettings.parse(CHAIN, AssetPaymentsPayoutTest.settings());
        AssetPaymentsSettings withExit = AssetPaymentsSettings.parse(CHAIN, dedicated());
        assertThat(plain.forced()).isEmpty();
        assertThat(withExit.forced()).hasValueSatisfying(forced -> {
            assertThat(forced.observerId()).isEqualTo(FORCED);
            assertThat(forced.deadlineMs()).isEqualTo(72L * 3_600_000);
            assertThat(forced.heartbeatTimeoutMs()).isEqualTo(72L * 3_600_000);
        });
        Map<String, String> other = dedicated();
        other.put(M + "forced.deadline-ms", String.valueOf(96L * 3_600_000));
        assertThat(AssetPaymentsSettings.parse(CHAIN, other).digest()).isNotEqualTo(withExit.digest());
        // Only a chain with the inbox accepts its topic.
        Message request = request(chain(dedicated()), nextRequestId(), alice, USDM_VAULT, 1L, alice.address(), alice);
        com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message =
                com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.builder().topic(request.topic())
                        .body(request.body()).build();
        assertThat(machine(AssetPaymentsPayoutTest.settings()).validate(message).isAccepted()).isFalse();
        assertThat(machine(dedicated()).validate(message).isAccepted()).isTrue();
    }

    @Test
    void theTimingsAreBoundedAndTheDeadlineLeavesTheR5Margin() {
        Map<String, String> settings = dedicated();
        settings.put(M + "forced.deadline-ms", String.valueOf(23L * 3_600_000));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).hasMessageContaining("§8");
        settings.put(M + "forced.deadline-ms", String.valueOf(31L * 24 * 3_600_000));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).hasMessageContaining("§8");
        settings.put(M + "forced.deadline-ms", String.valueOf(24L * 3_600_000));
        settings.put(M + "forced.heartbeat-timeout-ms", "1000");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).hasMessageContaining("heartbeat");
        settings.put(M + "forced.heartbeat-timeout-ms", String.valueOf(24L * 3_600_000));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settings).forced()).isPresent();
    }

    /**
     * C2: R5 is checked on the chain's real {@code l1.stability-depth} and this node's
     * {@code anchor.max-interval-minutes}, which the plugin settings never carry: the chain's settings go through the
     * framework's config parser, and the provider reads them from the consensus profile and the context, as the
     * runtime builds them. With a 24 h deadline, 10 x (depth x 20 s + interval) must be at most 86,400 s.
     */
    @Test
    void r5IsCheckedOnTheFrameworkDepthAndAnchorIntervalThroughTheConfigParser() {
        Map<String, String> settings = dedicated();
        settings.put(M + "forced.deadline-ms", String.valueOf(24L * 3_600_000));
        settings.put(M + "forced.heartbeat-timeout-ms", String.valueOf(24L * 3_600_000));
        // A follower checks the depth term alone: 433 x 20 s exceeds 8,640 s, 432 x 20 s does not.
        assertThat(viaConfigParser(settings, Map.of("l1.stability-depth", "432"))).isNotNull();
        assertThatThrownBy(() -> viaConfigParser(settings, Map.of("l1.stability-depth", "433")))
                .hasMessageContaining("R5");
        // An anchoring node adds its own cadence: at 60 minutes the depth is bounded by 252.
        Map<String, Object> leader = new LinkedHashMap<>(Map.of("l1.stability-depth", "252", "anchor.enabled",
                "true", "anchor.signing-key", "11".repeat(32), "anchor.max-interval-minutes", "60"));
        assertThat(viaConfigParser(settings, leader)).isNotNull();
        leader.put("l1.stability-depth", "253");
        assertThatThrownBy(() -> viaConfigParser(settings, leader)).hasMessageContaining("R5");
        Map<String, Object> anchoring = new LinkedHashMap<>(Map.of("l1.stability-depth", "1", "anchor.enabled",
                "true", "anchor.signing-key", "11".repeat(32), "anchor.max-interval-minutes", "143"));
        assertThat(viaConfigParser(settings, anchoring)).isNotNull();
        anchoring.put("anchor.max-interval-minutes", "144");
        assertThatThrownBy(() -> viaConfigParser(settings, anchoring)).hasMessageContaining("R5");
        // A follower of that same chain (depth 253, a cadence it cannot see) is not refused.
        assertThat(viaConfigParser(settings, Map.of("l1.stability-depth", "253",
                "anchor.max-interval-minutes", "144"))).isNotNull();
    }

    /** The chain's settings through {@code AppChainConfigParser} into the provider, as the runtime wires them. */
    static org.yanoproject.x.framework.api.appchain.AppStateMachine viaConfigParser(Map<String, String> settings,
                                                                                   Map<String, ?> framework) {
        Map<String, Object> raw = new LinkedHashMap<>(settings);
        raw.putAll(framework);
        raw.put("chain-id", CHAIN);
        raw.put("state-machine", "asset-payments");
        org.yanoproject.x.framework.api.appchain.AppChainConfig config =
                org.yanoproject.x.framework.config.AppChainConfigParser.parse(raw);
        return new AssetPaymentsStateMachineProvider().create(
                new org.yanoproject.x.framework.api.appchain.AppStateMachineContext() {
                    @Override public String chainId() { return config.chainId(); }
                    @Override public Map<String, String> settings() { return config.pluginSettings(); }
                    @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile>
                    consensusProfile() {
                        return Optional.of(profile(config.l1StabilityDepth()));
                    }
                    @Override public java.util.OptionalLong anchorMaxIntervalMs() {
                        return config.anchorMaxIntervalMs();
                    }
                    @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainMembershipView>
                    membershipView() {
                        return Optional.of(MEMBERSHIP);
                    }
                });
    }

    /** R7: a forced inbox needs the named payout and exit-mode observers defined, the latter pinned to the thread. */
    @Test
    void aForcedInboxNeedsItsPayoutAndExitModeObserverDefinitions() {
        for (String missing : List.of("observers." + AssetPaymentsPayoutTest.PAYOUTS + ".type",
                "observers." + EXIT + ".type", "observers." + EXIT + ".exit-mode.policy-id",
                "observers." + EXIT + ".exit-mode.script-hash")) {
            Map<String, String> settings = dedicated();
            settings.remove(missing);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings)).as(missing)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // With a settling node, the exit-mode observer watches the executor's thread.
        Map<String, String> settles = OpenVaultPinnedAnchorTest.withExecutor(new LinkedHashMap<>(open()));
        settles.put("observers." + EXIT + ".exit-mode.script-hash", "32".repeat(28));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settles)).hasMessageContaining("exit-mode");
    }

    /** FW2: a chain that runs the exit-mode thread (an exit-mode observer or an open vault) runs the inbox too. */
    @Test
    void anExitModeThreadOrAnOpenVaultRequiresTheForcedInbox() {
        Map<String, String> exitOnly = dedicated();
        exitOnly.keySet().removeIf(key -> key.startsWith(M + "forced."));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, exitOnly)).hasMessageContaining("forced.* is"
                + " required");
        Map<String, String> openWithout = new LinkedHashMap<>(OpenVaultFixture.openSettings());
        openWithout.keySet().removeIf(key -> key.startsWith(M + "forced."));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, openWithout)).hasMessageContaining("forced.* is"
                + " required");
        // I55: a chain with neither needs nothing, and its digest has no forced field.
        assertThat(AssetPaymentsSettings.parse(CHAIN, AssetPaymentsPayoutTest.settings()).forced()).isEmpty();
    }

    /** FW1: a settling node's executor derives the scripts from exactly this genesis' escape-hatch values. */
    @Test
    void aSettlingNodesExecutorCarriesThisGenesisEscapeHatchValues() {
        String e = "effects.executors.asset-settlement.";
        Map<String, String> settles = OpenVaultPinnedAnchorTest.withExecutor(new LinkedHashMap<>(open()));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settles).forced()).isPresent();
        Map<String, String> noInbox = new LinkedHashMap<>(settles);
        noInbox.remove(e + "forced-inbox.policy-id");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, noInbox)).hasMessageContaining("is required");
        Map<String, String> otherInbox = new LinkedHashMap<>(settles);
        otherInbox.put(e + "forced-inbox.policy-id", "ab".repeat(28));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, otherInbox)).hasMessageContaining("differs");
        Map<String, String> deadline = new LinkedHashMap<>(settles);
        deadline.put(e + "forced-deadline-ms", String.valueOf(96L * 3_600_000));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, deadline)).hasMessageContaining("differs");
        // ADR-066 D8: the executor derives the key prefixes from its component-id, which must be this genesis'.
        Map<String, String> component = new LinkedHashMap<>(settles);
        component.put(e + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, component)).hasMessageContaining("differs")
                .hasMessageContaining("component-id");
        Map<String, String> heartbeat = new LinkedHashMap<>(settles);
        heartbeat.put(e + "heartbeat-timeout-ms", String.valueOf(48L * 3_600_000));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, heartbeat)).hasMessageContaining("differs");
    }

    @Test
    void theInboxNeedsItsObserversAndAMatchingDomain() {
        Map<String, String> unknown = dedicated();
        unknown.put(M + "forced.inbox", "x");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, unknown)).hasMessageContaining("unknown forced");
        Map<String, String> noPayout = forced(PaymentsHarness.settings());
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, noPayout))
                .hasMessageContaining("payout-observer-id");
        Map<String, String> noExit = dedicated();
        noExit.remove(M + "exit-mode-observer-id");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, noExit))
                .hasMessageContaining("exit-mode-observer-id");
        Map<String, String> wrongType = dedicated();
        wrongType.put("observers." + FORCED + ".type", "asset-exit-mode-v1");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, wrongType)).hasMessageContaining("type");
        Map<String, String> missing = dedicated();
        missing.remove("observers." + FORCED + ".type");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, missing)).hasMessageContaining("type");
        Map<String, String> otherChain = dedicated();
        otherChain.put("observers." + FORCED + ".domain.chain-id", "payments-2");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, otherChain)).hasMessageContaining("chain-id");
        Map<String, String> shared = dedicated();
        shared.put(M + "forced.observer-id", EXIT);
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, shared)).isInstanceOf(
                IllegalArgumentException.class);
    }
}
