package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcome;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.smartWallet;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.envelope;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intent;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intentId;

/**
 * ADR-066 I63: the standalone machine after D7 against the frozen machine before it
 * ({@link LegacyAssetPaymentsStateMachine}). {@link PaymentsHarness} runs every block on both, from the same
 * pre-state, and requires the same state (so the same receipts and markers), the same effects, the same failure,
 * the same admission answers and the same diagnostics. This class drives random message sequences (fixed seeds) of
 * every intent kind, owner, session and rotation signed, with controls and KYC on and off, among L1 observations,
 * issuer commands, attestations, governance and effect results; and the §10 I63 cases by name.
 */
class AssetPaymentsKernelParityTest {
    static final int BLOCKS = 40;
    static final long[] SEEDS = {1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233, 377, 610, 987, 1_597, 2_584, 4_181,
            6_765, 10_946};

    enum Config {
        /** USDM and EURC controlled with KYC required both ways, effects on. */
        CONTROLS_AND_KYC(true, true),
        /** USDM controlled, no KYC, effects on. */
        CONTROLS(true, false),
        /** No controls, effects off. */
        UNCONTROLLED(false, false);

        final boolean controls;
        final boolean kyc;

        Config(boolean controls, boolean kyc) {
            this.controls = controls;
            this.kyc = kyc;
        }

        Ledger ledger() {
            return switch (this) {
                case CONTROLS_AND_KYC -> new Ledger(AssetControlsKycTest.settings(true, true), true);
                case CONTROLS -> new Ledger(ControlsFixture.settings(), true);
                case UNCONTROLLED -> new Ledger(ControlsFixture.uncontrolled(), false);
            };
        }
    }

    /** One random sequence and what it sent, so a later block can replay or reuse it. */
    static final class Run {
        final Random random;
        final Config config;
        final Ledger ledger;
        final List<TestWallet> wallets = new ArrayList<>();
        /** The account's current owner key (owner rotation changes it). */
        final Map<String, TestWallet> owners = new HashMap<>();
        final List<Message> sent = new ArrayList<>();
        final List<IntentEnvelopeV1> envelopes = new ArrayList<>();
        /** Grant id to the account and the session seed it names. */
        final Map<Hash32, Object[]> grants = new LinkedHashMap<>();
        final List<Map.Entry<EffectId, EffectIntent>> resolved = new ArrayList<>();
        int rotations = 0x90;
        int kycSeq = 1;
        int blocks;

        Run(Config config, long seed) {
            this.config = config;
            this.random = new Random(seed * 31 + config.ordinal());
            this.ledger = config.ledger();
            for (int i = 1; i <= 6; i++) {
                TestWallet wallet = TestWallet.of(i);
                wallets.add(wallet);
                owners.put(hex(wallet.accountId()), wallet);
            }
        }

        TestWallet wallet() {
            return wallets.get(random.nextInt(wallets.size()));
        }

        TestWallet owner(TestWallet account) {
            return owners.get(hex(account.accountId()));
        }

        long amount() {
            return switch (random.nextInt(6)) {
                case 0 -> 1;
                case 1 -> random.nextInt(20) + 1;
                case 2 -> random.nextInt(2_000_000) + 1;
                case 3 -> random.nextInt(200) + 1;
                default -> random.nextInt(30) + 1;
            };
        }

        AssetId asset() {
            return switch (random.nextInt(config.kyc ? 3 : 2)) {
                case 0 -> USDM;
                case 1 -> AssetId.ADA;
                default -> EURC;
            };
        }

        IntentEnvelopeV1 env(TestWallet account, String action, byte[] body) {
            long notAfter = random.nextInt(25) == 0 ? ledger.now() - 1 : ledger.now() + 600_000;
            return envelope(account.accountId(), action, new IntentEnvelopeV1.Owner(), ++ledger.chain.nonce,
                    notAfter, body);
        }

        Message signed(TestWallet account, IntentEnvelopeV1 envelope) {
            // Now and then the wrong key signs: unauthenticated, nothing written.
            TestWallet signer = random.nextInt(20) == 0 ? wallet() : owner(account);
            envelopes.add(envelope);
            return intent(PaymentsHarness.owner(signer, envelope));
        }

        void step() {
            List<Message> messages = new ArrayList<>();
            int count = 1 + random.nextInt(5);
            for (int i = 0; i < count; i++) {
                Message message = message();
                if (message != null) messages.add(message);
            }
            sent.addAll(messages);
            ledger.block(messages.toArray(Message[]::new));
            blocks++;
            if (random.nextInt(10) == 0) {
                TestWallet who = wallet();
                boolean held = ledger.ledger.get(AssetPaymentsContract.accountHoldKey(who.accountId())).isPresent();
                ledger.govern(held ? new PaymentsGovernanceV1.AccountResume(who.accountId())
                        : new PaymentsGovernanceV1.AccountHold(who.accountId(), REASON));
                blocks++;
            }
            if (!ledger.ledger.emitted.isEmpty() && random.nextInt(4) == 0) {
                Map.Entry<EffectId, EffectIntent> effect = ledger.ledger.emitted.get(
                        random.nextInt(ledger.ledger.emitted.size()));
                if (!resolved.contains(effect)) {
                    resolved.add(effect);
                    ledger.chain.time += 1_000;
                    ledger.ledger.effectResult(ledger.chain.time, effect.getKey(), effect.getValue(),
                            random.nextBoolean() ? EffectOutcome.CONFIRMED : EffectOutcome.FAILED);
                    blocks++;
                }
            }
        }

        Message message() {
            TestWallet account = wallet();
            TestWallet other = wallet();
            switch (random.nextInt(19)) {
                case 0 -> {
                    return ledger.chain.owner(owner(account), ledger.chain.env(account,
                            WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
                }
                case 1, 2 -> {
                    return random.nextBoolean() || !config.kyc ? ledger.usdm(account, amount())
                            : ledger.cip113(EURC_VAULT, account, amount());
                }
                case 3 -> {
                    Message[] ada = ledger.ada(account, 2_000_000L + random.nextInt(5_000_000));
                    return ada.length == 0 ? null : ada[0];
                }
                case 4, 5, 6, 17 -> {
                    return signed(account, env(account, AssetPaymentsContract.TRANSFER,
                            new PaymentsBodies.Transfer(asset(), other.accountId(), BigInteger.valueOf(amount()))
                                    .encode()));
                }
                case 7 -> {
                    boolean ada = random.nextBoolean();
                    Hash32 vault = ada ? ADA_VAULT : USDM_VAULT;
                    byte[] recipient = ada ? account.address() : smartWallet(account);
                    long lovelace = ada ? 0 : random.nextInt(3) * 1_000_000L;
                    long amount = ada ? 1_000_000L + random.nextInt(3_000_000)
                            : lovelace == 0 ? 1 + random.nextInt(30) : random.nextInt(30);
                    return signed(account, env(account, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                            new PaymentsBodies.RequestWithdrawal(vault, recipient, BigInteger.valueOf(amount),
                                    BigInteger.valueOf(lovelace)).encode()));
                }
                case 8 -> {
                    byte[] seed = filled(32, 0x40 + random.nextInt(8));
                    byte[] key = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(seed);
                    long notAfter = ledger.now() + (random.nextBoolean() ? 2_000 + random.nextInt(6_000) : 900_000);
                    List<SessionGrantV1.Limit> limits = random.nextInt(4) == 0 ? List.of()
                            : List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.valueOf(1 + random.nextInt(40)),
                            BigInteger.valueOf(40 + random.nextInt(80))));
                    IntentEnvelopeV1 grant = env(account, WalletAuthorizer.AUTHORIZE_SESSION,
                            new PaymentsBodies.AuthorizeSession(key, List.of(AssetPaymentsContract.TRANSFER), limits,
                                    List.of(), notAfter).encode());
                    grants.put(intentId(grant), new Object[] {account, seed});
                    return signed(account, grant);
                }
                case 9, 10 -> {
                    if (grants.isEmpty()) return null;
                    Hash32 grantId = new ArrayList<>(grants.keySet()).get(random.nextInt(grants.size()));
                    TestWallet holder = (TestWallet) grants.get(grantId)[0];
                    byte[] seed = (byte[]) grants.get(grantId)[1];
                    IntentEnvelopeV1 spend = envelope(holder.accountId(), AssetPaymentsContract.TRANSFER,
                            new IntentEnvelopeV1.Session(grantId), ++ledger.chain.nonce, ledger.now() + 600_000,
                            new PaymentsBodies.Transfer(random.nextInt(5) == 0 ? AssetId.ADA : USDM,
                                    other.accountId(), BigInteger.valueOf(amount())).encode());
                    envelopes.add(spend);
                    return intent(PaymentsHarness.session(seed, spend));
                }
                case 11 -> {
                    if (grants.isEmpty()) return null;
                    Hash32 grantId = new ArrayList<>(grants.keySet()).get(random.nextInt(grants.size()));
                    TestWallet holder = random.nextInt(4) == 0 ? account : (TestWallet) grants.get(grantId)[0];
                    return signed(holder, env(holder, WalletAuthorizer.REVOKE_SESSION,
                            new PaymentsBodies.RevokeSession(grantId).encode()));
                }
                case 12 -> {
                    if (random.nextInt(3) != 0) return null;
                    TestWallet next = TestWallet.of(rotations++);
                    TestWallet current = owner(account);
                    IntentEnvelopeV1 rotate = env(account, WalletAuthorizer.ROTATE_OWNER,
                            WalletAuthorizer.rotationBody((random.nextInt(6) == 0 ? current : next).credential()));
                    envelopes.add(rotate);
                    Message message = intent(PaymentsHarness.rotation(current, next, rotate));
                    // The new key signs from the next block on, if the rotation lands.
                    owners.put(hex(account.accountId()), next);
                    pending.add(Map.entry(account, current));
                    return message;
                }
                case 13 -> {
                    // A replay of anything sent before, or a body that is no intent: a truncated intent, an
                    // unknown kind or version, an empty array, or arbitrary bytes.
                    if (!sent.isEmpty() && random.nextBoolean()) return sent.get(random.nextInt(sent.size()));
                    byte[] junk = switch (random.nextInt(5)) {
                        case 4 -> {
                            // Arbitrary bytes: declared lengths are checked against the input before decoding.
                            byte[] bytes = new byte[1 + random.nextInt(40)];
                            random.nextBytes(bytes);
                            yield bytes;
                        }
                        case 0 -> new byte[] {(byte) 0x84, 0x01, 0x09, 0x41, 0x00, 0x41, 0x00};
                        case 1 -> new byte[] {(byte) 0x84, 0x02, 0x00, 0x41, 0x00, 0x41, 0x00};
                        case 2 -> new byte[] {(byte) 0x80};
                        default -> {
                            byte[] whole = signed(account, env(account, AssetPaymentsContract.TRANSFER,
                                    new PaymentsBodies.Transfer(USDM, other.accountId(), BigInteger.ONE).encode()))
                                    .body();
                            yield java.util.Arrays.copyOf(whole, 1 + random.nextInt(whole.length - 1));
                        }
                    };
                    return new Message(AssetPaymentsContract.INTENT_TOPIC, junk);
                }
                case 14 -> {
                    if (!config.controls) return null;
                    Hash32 id = ledger.nextCommand();
                    return switch (random.nextInt(4)) {
                        case 0 -> ledger.issuer(new IssuerCommandV1.FreezeAccount(account.accountId(), REASON), id,
                                FREEZER);
                        case 1 -> ledger.issuer(new IssuerCommandV1.UnfreezeAccount(account.accountId()), id,
                                FREEZER);
                        case 2 -> ledger.issuer(new IssuerCommandV1.PauseTransfers(random.nextInt(3) == 0, REASON),
                                id, PAUSER);
                        default -> ledger.issuer(new IssuerCommandV1.ForcedTransfer(account.accountId(),
                                other.accountId(), BigInteger.valueOf(amount()), REASON), id, ENFORCER1, ENFORCER2);
                    };
                }
                case 15 -> {
                    if (!config.kyc) return null;
                    TestWallet verifier = random.nextBoolean() ? AssetControlsKycTest.V1 : AssetControlsKycTest.V2;
                    long expires = random.nextInt(5) == 0 ? 0 : ledger.now() + random.nextInt(8) * 1_000L;
                    return AssetControlsKycTest.attest(verifier, account, kycSeq++, expires);
                }
                case 16 -> {
                    Long amount = random.nextInt(3) == 0 ? null : (long) 1 + random.nextInt(40);
                    return ledger.forced(ledger.nextRequest(), account, USDM_VAULT, amount, smartWallet(account));
                }
                default -> {
                    // A refused registration body (BAD_BODY, no receipt asset) or an unknown recipient.
                    return random.nextBoolean()
                            ? signed(account, env(account, WalletAuthorizer.REGISTER_ACCOUNT,
                            new byte[] {(byte) 0x81, 0x01}))
                            : signed(account, env(account, AssetPaymentsContract.TRANSFER,
                            new PaymentsBodies.Transfer(USDM, TestWallet.of(0x7f).accountId(), BigInteger.ONE)
                                    .encode()));
                }
            }
        }

        /** Rotations sent in the current block, settled after it: a refused one leaves the old key the owner. */
        final List<Map.Entry<TestWallet, TestWallet>> pending = new ArrayList<>();

        void settleRotations() {
            for (Map.Entry<TestWallet, TestWallet> rotation : pending) {
                byte[] account = rotation.getKey().accountId();
                PaymentsRecords.AccountRecordV1 record = ledger.ledger.get(AssetPaymentsContract.accountKey(account))
                        .map(PaymentsRecords.AccountRecordV1::decode).orElse(null);
                TestWallet now = owners.get(hex(account));
                if (record == null || !java.util.Arrays.equals(record.keyHash(), now.keyHash())) {
                    owners.put(hex(account), rotation.getValue());
                }
            }
            pending.clear();
        }

        void run() {
            // Most accounts registered and funded (the last stays unregistered), and, with KYC, mostly verified.
            List<TestWallet> funded = wallets.subList(0, wallets.size() - 1);
            ledger.register(funded.toArray(TestWallet[]::new));
            List<Message> deposits = new ArrayList<>();
            for (TestWallet wallet : funded) {
                deposits.add(ledger.usdm(wallet, 100 + random.nextInt(200)));
                deposits.addAll(List.of(ledger.ada(wallet, 20_000_000L)));
                if (config.kyc) {
                    deposits.add(ledger.cip113(EURC_VAULT, wallet, 100 + random.nextInt(200)));
                    if (random.nextInt(4) != 0) {
                        deposits.add(AssetControlsKycTest.attest(AssetControlsKycTest.V1, wallet, kycSeq++,
                                ledger.now() + 10_000_000));
                    }
                }
            }
            ledger.block(deposits.toArray(Message[]::new));
            blocks += 2;
            for (int i = 0; i < BLOCKS; i++) {
                step();
                settleRotations();
                if (i == BLOCKS - 3 && random.nextInt(6) == 0) {
                    ledger.block(ledger.chain.exitMode());
                    blocks++;
                }
            }
        }
    }

    static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    @Test
    void randomSequencesMatchTheMachineBeforeTheKernelBlockByBlock() {
        assertThat(Parity.ENABLED).as("parity with the reference (on by default)").isTrue();
        int sequences = 0;
        long blocks = 0;
        Map<PaymentsRecords.Outcome, Integer> outcomes = new java.util.EnumMap<>(PaymentsRecords.Outcome.class);
        Map<String, Integer> reasons = new java.util.TreeMap<>();
        int effects = 0;
        for (Config config : Config.values()) {
            for (long seed : SEEDS) {
                Run run = new Run(config, seed);
                run.run();
                sequences++;
                blocks += run.ledger.ledger.parityBlocks;
                assertThat(run.ledger.ledger.parityBlocks).as(config + " seed " + seed)
                        .isGreaterThanOrEqualTo(run.blocks);
                effects += run.ledger.ledger.emitted.size();
                for (IntentEnvelopeV1 envelope : run.envelopes) {
                    run.ledger.ledger.receipt(envelope).ifPresent(receipt -> {
                        outcomes.merge(receipt.outcome(), 1, Integer::sum);
                        reasons.merge(receipt.reason().isEmpty() ? "ACCEPTED " + receipt.action()
                                : receipt.reason(), 1, Integer::sum);
                    });
                }
            }
        }
        System.out.println("I63 differential: " + sequences + " sequences, " + blocks + " blocks compared, "
                + effects + " effects, receipts " + outcomes + " " + reasons);
        assertThat(sequences).isEqualTo(Config.values().length * SEEDS.length);
        assertThat(outcomes.getOrDefault(PaymentsRecords.Outcome.ACCEPTED, 0)).isGreaterThan(100);
        assertThat(outcomes.getOrDefault(PaymentsRecords.Outcome.REJECTED, 0)).isGreaterThan(100);
        assertThat(effects).isPositive();
        assertThat(reasons).containsKeys("ACCEPTED " + AssetPaymentsContract.TRANSFER,
                "ACCEPTED " + AssetPaymentsContract.REQUEST_WITHDRAWAL,
                "ACCEPTED " + WalletAuthorizer.AUTHORIZE_SESSION,
                "ACCEPTED " + WalletAuthorizer.ROTATE_OWNER, "INSUFFICIENT_BALANCE", "BAD_BODY", "ACCOUNT_FROZEN",
                "KYC_REQUIRED");
    }

    // ------------------------------------------------------------------ the §10 I63 cases by name

    /** Two settlement queues ready in one block with one effect slot: one batch now, the other in the next block. */
    @Test
    void twoReadySettlementQueuesWithOneEffectSlot() {
        Ledger ledger = new Ledger(ControlsFixture.uncontrolled(), true);
        TestWallet alice = TestWallet.of(1);
        ledger.register(alice);
        List<Message> funding = new ArrayList<>(List.of(ledger.ada(alice, 20_000_000L)));
        funding.add(ledger.usdm(alice, 100));
        ledger.block(funding.toArray(Message[]::new));
        ledger.ledger.maxPerBlock = 1;
        IntentEnvelopeV1 ada = ledger.withdraw(alice, ADA_VAULT, alice.address(), 2_000_000, 0);
        IntentEnvelopeV1 usdm = ledger.withdraw(alice, USDM_VAULT, smartWallet(alice), 10, 2_000_000);
        int before = ledger.ledger.emitted.size();
        ledger.block(ledger.chain.owner(alice, ada), ledger.chain.owner(alice, usdm));
        assertThat(ledger.chain.reason(ada)).isEmpty();
        assertThat(ledger.chain.reason(usdm)).isEmpty();
        assertThat(ledger.ledger.emitted).hasSize(before + 1);
        ledger.block();
        assertThat(ledger.ledger.emitted).hasSize(before + 2);
        assertThat(ledger.ledger.emitted.get(before).getKey().height())
                .isLessThan(ledger.ledger.emitted.get(before + 1).getKey().height());
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /** The 16-grant expiry fixture of {@link AssetPaymentsStateMachineTest}, run against the reference too. */
    @Test
    void theSixteenGrantExpiryFixture() {
        AssetPaymentsStateMachineTest fixture = new AssetPaymentsStateMachineTest();
        fixture.expiredGrantsArePrunedBeforeTheGrantLimitIsCounted();
        assertThat(fixture.ledger.parityBlocks).isPositive().isEqualTo(fixture.ledger.height);
    }

    /**
     * Business-refused intents consume their single-use markers and write a {@code REJECTED} receipt: one with the
     * receipt's asset and amount ({@code INSUFFICIENT_BALANCE} on a transfer), one without ({@code BAD_BODY} on a
     * registration).
     */
    @Test
    void businessRefusedIntentsConsumeTheirMarkersWithAndWithoutAReceiptAssetAndAmount() {
        Ledger ledger = new Ledger(ControlsFixture.uncontrolled(), false);
        TestWallet alice = TestWallet.of(1);
        TestWallet bob = TestWallet.of(2);
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 5));
        IntentEnvelopeV1 tooMuch = ledger.transfer(alice, USDM, bob, 6);
        IntentEnvelopeV1 badBody = ledger.chain.env(alice, WalletAuthorizer.REGISTER_ACCOUNT,
                new byte[] {(byte) 0x81, 0x01});
        ledger.block(ledger.chain.owner(alice, tooMuch), ledger.chain.owner(alice, badBody));
        PaymentsRecords.ReceiptV1 about = ledger.ledger.receipt(tooMuch).orElseThrow();
        assertThat(about.outcome()).isEqualTo(PaymentsRecords.Outcome.REJECTED);
        assertThat(about.reason()).isEqualTo("INSUFFICIENT_BALANCE");
        assertThat(about.asset()).contains(USDM);
        assertThat(about.amount()).isEqualTo(BigInteger.valueOf(6));
        PaymentsRecords.ReceiptV1 none = ledger.ledger.receipt(badBody).orElseThrow();
        assertThat(none.outcome()).isEqualTo(PaymentsRecords.Outcome.REJECTED);
        assertThat(none.reason()).isEqualTo("BAD_BODY");
        assertThat(none.asset()).isEmpty();
        assertThat(none.amount()).isZero();
        for (IntentEnvelopeV1 refused : List.of(tooMuch, badBody)) {
            assertThat(ledger.ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(refused)))).isPresent();
        }
        // Consumed: the same message again writes nothing.
        byte[] digest = ledger.ledger.digest();
        ledger.block(ledger.chain.owner(alice, tooMuch));
        assertThat(ledger.ledger.digest()).isEqualTo(digest);
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /**
     * Z4: when the machine's store fails the second of two writes to one key in a block, the reference fails that
     * same write, by its position, not the first write to the key; both blocks fail alike and the block is discarded.
     */
    @Test
    void aFailedWriteIsReplayedAtItsPositionNotByItsKey() {
        Ledger ledger = new Ledger(ControlsFixture.uncontrolled(), false);
        // Under the parallel executor (executorParityTest) a failed attempt is applied again serially (ADR-067 D7),
        // where this one-shot failure no longer fails; the position rule is the serial path's.
        org.junit.jupiter.api.Assumptions.assumeTrue(ledger.ledger.executorThreads == 0);
        TestWallet alice = TestWallet.of(1);
        TestWallet bob = TestWallet.of(2);
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 50));
        // Alice pays twice in the block, so her exit leaf is written twice.
        byte[] leaf = PaymentsHarness.KEYS.exitLeafKey(PaymentsHarness.USDM_VAULT, alice.accountId());
        int[] seen = {0};
        ledger.ledger.failWrite = key -> java.util.Arrays.equals(key, leaf) && ++seen[0] == 2;
        byte[] before = ledger.ledger.digest();
        long height = ledger.ledger.height;
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ledger.block(
                ledger.chain.owner(alice, ledger.transfer(alice, USDM, bob, 1)),
                ledger.chain.owner(alice, ledger.transfer(alice, USDM, bob, 2))))
                .isExactlyInstanceOf(IllegalStateException.class).hasMessage("store unavailable");
        assertThat(seen[0]).isEqualTo(2);
        assertThat(ledger.ledger.digest()).isEqualTo(before);
        assertThat(ledger.ledger.height).isEqualTo(height);
        ledger.ledger.failWrite = key -> false;
    }
}
