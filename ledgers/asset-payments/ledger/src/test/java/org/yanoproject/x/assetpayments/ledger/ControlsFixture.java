package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.L1_BLOCK;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.DOMAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 test fixture: the payments genesis with USDM as a CIP-113 vault of the Yano X test substandard that declares
 * {@code FREEZE}, {@code FORCED_TRANSFER} and {@code PAUSE}, a 2-of-3 issuer admin and assigned role holders, the
 * forced inbox and exit-mode observer (the escape hatch D1 requires), and helpers that build issuer commands.
 */
final class ControlsFixture {
    static final String M = "machines.asset-payments.";
    static final String C = M + "vaults.1.controls.";

    /** The issuer admin, 2-of-3. */
    static final TestWallet ADMIN1 = TestWallet.of(0x41);
    static final TestWallet ADMIN2 = TestWallet.of(0x42);
    static final TestWallet ADMIN3 = TestWallet.of(0x43);
    /** The freezer role, 1-of-1. */
    static final TestWallet FREEZER = TestWallet.of(0x51);
    /** The forcedTransfer role, 2-of-2. */
    static final TestWallet ENFORCER1 = TestWallet.of(0x52);
    static final TestWallet ENFORCER2 = TestWallet.of(0x53);
    /** The pauser role, 1-of-1. */
    static final TestWallet PAUSER = TestWallet.of(0x54);
    static final Hash32 REASON = Hash32.of(filled(32, 0x6e));

    private ControlsFixture() {
    }

    static String keys(TestWallet... wallets) {
        return String.join(",", Arrays.stream(wallets).map(w -> HexFormat.of().formatHex(w.keyHash())).toList());
    }

    /** The genesis without controls: CIP-113 USDM, a payout observer and the escape hatch. */
    static Map<String, String> uncontrolled() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsCip113Test.settings());
        settings.put(M + "payout-observer-id", OpenVaultFixture.PAYOUTS);
        AssetPaymentsPayoutTest.payoutSettings().forEach((key, value) ->
                settings.put("observers." + OpenVaultFixture.PAYOUTS + "." + key, value));
        settings.put("observers." + OpenVaultFixture.PAYOUTS + ".type", "asset-vault-payout-v1");
        String p = "observers." + OpenVaultFixture.PAYOUTS + ".vaults.1.";
        settings.put(p + "custody", "cip113");
        settings.put(p + "cip113.plb-hash", HexFormat.of().formatHex(AssetPaymentsCip113Test.PLB));
        settings.put(p + "cip113.exit-delegate-hash", "e0".repeat(28));
        return OpenVaultFixture.mirror(AssetPaymentsForcedWithdrawalTest.forced(settings));
    }

    /** {@link #uncontrolled()} plus USDM's controls. */
    static Map<String, String> settings() {
        Map<String, String> settings = uncontrolled();
        settings.put(C + "powers", "FREEZE,FORCED_TRANSFER,PAUSE");
        settings.put(C + "admin.threshold", "2");
        settings.put(C + "admin.keys", keys(ADMIN1, ADMIN2, ADMIN3));
        settings.put(C + "roles.freezer.threshold", "1");
        settings.put(C + "roles.freezer.keys", keys(FREEZER));
        settings.put(C + "roles.forced-transfer.threshold", "2");
        settings.put(C + "roles.forced-transfer.keys", keys(ENFORCER1, ENFORCER2));
        settings.put(C + "roles.pauser.threshold", "1");
        settings.put(C + "roles.pauser.keys", keys(PAUSER));
        return settings;
    }

    /**
     * {@link #settings()} with EURC as a second controlled CIP-113 vault of the same deployment, with the same admin
     * and no assigned roles.
     */
    static Map<String, String> twoVaults() {
        Map<String, String> settings = settings();
        for (String key : List.copyOf(settings.keySet())) {
            for (String prefix : List.of(M + "vaults.1.cip113.", "observers." + PaymentsHarness.OBSERVER + ".vaults.1.",
                    "observers." + OpenVaultFixture.PAYOUTS + ".vaults.1.")) {
                if (key.startsWith(prefix) && !key.endsWith(".asset") && !key.endsWith(".script-hash")
                        && !key.endsWith(".address") && !key.contains("shard")) {
                    settings.put(key.replace(".vaults.1.", ".vaults.2."), settings.get(key));
                }
            }
        }
        settings.put(M + "vaults.2.custody", "cip113");
        settings.put(M + "vaults.2.controls.powers", "FREEZE,FORCED_TRANSFER,PAUSE");
        settings.put(M + "vaults.2.controls.admin.threshold", "2");
        settings.put(M + "vaults.2.controls.admin.keys", keys(ADMIN1, ADMIN2, ADMIN3));
        return OpenVaultFixture.mirror(settings);
    }

    static AssetControlsV1.Authority authority(int threshold, TestWallet... wallets) {
        return new AssetControlsV1.Authority(threshold, Arrays.stream(wallets).map(TestWallet::keyHash).toList());
    }

    /** A CIP-113 smart wallet of {@code wallet} under the deployment's PLB: what a USDM withdrawal pays. */
    static byte[] smartWallet(TestWallet wallet) {
        byte[] address = new byte[57];
        address[0] = 0x10;
        System.arraycopy(AssetPaymentsCip113Test.PLB, 0, address, 1, 28);
        System.arraycopy(wallet.keyHash(), 0, address, 29, 28);
        return address;
    }

    /** A chain with its own counters: commands, deposits, forced requests and governance. */
    static final class Ledger {
        final OpenVaultFixture.Chain chain;
        final PaymentsHarness ledger;
        int command = 1;
        int deposit = 0x30;
        int request = 0x10;
        final AssetPaymentsStateMachineTest observer = new AssetPaymentsStateMachineTest();

        Ledger(Map<String, String> settings) {
            this(settings, false);
        }

        /** With {@code effects}, settlement batches are emitted and recorded ({@link PaymentsHarness#emitted}). */
        Ledger(Map<String, String> settings, boolean effects) {
            this.ledger = new PaymentsHarness(settings, effects);
            this.chain = new OpenVaultFixture.Chain(ledger);
        }

        Ledger() {
            this(ControlsFixture.settings());
        }

        void block(Message... messages) {
            chain.block(messages);
        }

        long now() {
            return chain.time;
        }

        Hash32 nextCommand() {
            return Hash32.of(filled(32, 0x80 + command++));
        }

        /** An issuer command on USDM, valid for ten minutes from the next block. */
        Message issuer(IssuerCommandV1.Action action, Hash32 commandId, TestWallet... signers) {
            return issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, action, commandId, now() + 600_000), signers);
        }

        static Message issuer(IssuerCommandV1.Body body, TestWallet... signers) {
            List<IssuerCommandV1.Signature> signatures = Arrays.stream(signers).map(wallet -> {
                byte[][] cose = wallet.signData(body.encode());
                return IssuerCommandV1.signature(cose[0], cose[1]);
            }).toList();
            return new Message(IssuerCommandV1.TOPIC, IssuerCommandV1.assemble(body, signatures).encode());
        }

        /** Runs one issuer command in its own block and returns its receipt's reason ("" applied), or empty. */
        Optional<String> run(IssuerCommandV1.Action action, TestWallet... signers) {
            Hash32 id = nextCommand();
            block(issuer(action, id, signers));
            return receipt(USDM_VAULT, id).map(ControlRecords.IssuerReceiptV1::reason);
        }

        Optional<ControlRecords.IssuerReceiptV1> receipt(Hash32 vaultId, Hash32 commandId) {
            return ledger.get(AssetPaymentsContract.issuerReceiptKey(vaultId, commandId))
                    .map(ControlRecords.IssuerReceiptV1::decode);
        }

        AssetControlsV1 controls() {
            return ledger.get(AssetPaymentsContract.controlsKey(USDM_VAULT)).map(AssetControlsV1::decode)
                    .orElseThrow();
        }

        void register(TestWallet... wallets) {
            block(Arrays.stream(wallets).map(chain::register).toArray(Message[]::new));
        }

        /** A credited CIP-113 deposit of {@code quantity} USDM and 2 ADA of min-ADA credit for {@code wallet}. */
        Message usdm(TestWallet wallet, long quantity) {
            int fill = deposit++;
            byte[] refund = smartWallet(wallet);
            ProgrammableDepositDatumV1 datum = new ProgrammableDepositDatumV1(wallet.accountId(), refund,
                    wallet.keyHash(), Hash32.of(filled(32, fill)), 0, 0);
            return AssetPaymentsCip113Test.deposit(fill + 0x40, datum,
                    List.of(AssetPaymentsCip113Test.outpoint(fill)), 0L,
                    List.of(AssetPaymentsCip113Test.outpoint(0xa0)), quantity);
        }

        /** A credited CIP-113 deposit into {@code vault} (USDM or, with {@link #twoVaults()}, EURC). */
        Message cip113(Hash32 vault, TestWallet wallet, long quantity) {
            int fill = deposit++;
            ProgrammableDepositDatumV1 datum = new ProgrammableDepositDatumV1(wallet.accountId(), smartWallet(wallet),
                    wallet.keyHash(), Hash32.of(filled(32, fill)), 0, 0);
            List<ProgrammableDepositDatumV1.Outpoint> inputs = List.of(AssetPaymentsCip113Test.outpoint(fill));
            List<org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1.Withdrawal> withdrawals = List.of(
                    new org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1.Withdrawal(
                            AssetPaymentsCip113Test.D, Optional.of(0L)),
                    new org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1.Withdrawal(
                            AssetPaymentsCip113Test.T, Optional.of(0L)));
            Hash32 tx = Hash32.of(filled(32, fill + 0x40));
            byte[] claim = new org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1(vault, tx, 0,
                    1_000 + fill, Hash32.of(AssetPaymentsCip113Test.BLOCK),
                    org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1.Shape.DEPOSIT,
                    Optional.of(new org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1.Deposit(datum,
                            datum.originSpent(inputs, 0))), BigInteger.valueOf(quantity),
                    BigInteger.valueOf(2_000_000), 0, Hash32.of(filled(32, 0x5e)), Optional.of(withdrawals), false,
                    Optional.of(List.of(AssetPaymentsCip113Test.outpoint(0xa0)))).encode();
            return PaymentsHarness.deposit(new org.yanoproject.x.framework.api.appchain.l1view.L1Observation(
                    PaymentsHarness.OBSERVER, new org.yanoproject.x.framework.api.appchain.l1view.L1Observation
                    .TransactionAnchor(tx.bytes()), 0, 1_000 + fill, AssetPaymentsCip113Test.BLOCK, claim));
        }

        /** An ADA deposit of {@code lovelace} to {@code wallet}, through the real deposit observer. */
        Message[] ada(TestWallet wallet, long lovelace) {
            return observer.l1(AssetPaymentsStateMachineTest.output(
                    PaymentsHarness.ADA_ADDRESS, wallet, AssetPaymentsStateMachineTest.lovelace(lovelace)));
        }

        IntentEnvelopeV1 transfer(TestWallet from, AssetId asset, TestWallet to, long amount) {
            return chain.env(from, AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(asset, to.accountId(), BigInteger.valueOf(amount)).encode());
        }

        IntentEnvelopeV1 withdraw(TestWallet from, Hash32 vault, byte[] recipient, long amount, long lovelace) {
            return chain.env(from, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(
                    vault, recipient, BigInteger.valueOf(amount), BigInteger.valueOf(lovelace)).encode());
        }

        /** Submits one owner intent in its own block and returns its receipt's reason ("" accepted). */
        String intent(TestWallet owner, IntentEnvelopeV1 envelope) {
            block(chain.owner(owner, envelope));
            return chain.reason(envelope);
        }

        Hash32 nextRequest() {
            return Hash32.of(filled(32, request++));
        }

        /** A finalized forced-withdrawal request; {@code amount} null is {@code ALL}. */
        Message forced(Hash32 requestId, TestWallet account, Hash32 vault, Long amount, byte[] recipient) {
            Hash32 tx = chain.nextTx();
            return OpenVaultFixture.Chain.l1(AssetPaymentsForcedWithdrawalTest.FORCED, tx, 0,
                    ForcedWithdrawalObservationV1.request(DOMAIN, tx, 0, 1_000, Hash32.of(L1_BLOCK), requestId,
                            Optional.of(new ForcedWithdrawalDatumV1(account.accountId(), vault,
                                    Optional.ofNullable(amount).map(BigInteger::valueOf), recipient,
                                    account.keyHash(), PaymentsHarness.T0))).encode());
        }

        Optional<PaymentsRecords.ForcedRecordV1> forcedRecord(Hash32 requestId) {
            return ledger.get(AssetPaymentsContract.forcedKey(requestId)).map(PaymentsRecords.ForcedRecordV1::decode);
        }

        PaymentsGovernanceV1.DecisionV1 govern(PaymentsGovernanceV1.Action action) {
            return chain.govern(action);
        }

        BigInteger usdmBalance(TestWallet wallet) {
            return ledger.balance(USDM_VAULT, wallet);
        }
    }
}
