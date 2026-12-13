package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-066 D7 (r16) baseline: one fixed scenario, run standalone (effects on) and as a composite's payments
 * component, whose per-block payment state, effects and receipts were recorded before ADR-059 r28 (at
 * {@code ae0a399f0}, receipts read from {@code ap/receipt/}) into {@code asset-payments/r28-baseline-v1.json}. This
 * source is identical in that tree and this one; only what it is compared with differs.
 */
final class R28Scenario {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    static final long EXPIRY = T0 + 600_000;

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    private int nonce = 77_000;

    IntentEnvelopeV1 env(TestWallet wallet, String action, byte[] body) {
        return envelope(wallet.accountId(), action, OWNER, ++nonce, EXPIRY, body);
    }

    PaymentsMessageV1 register(TestWallet wallet) {
        return owner(wallet, env(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
    }

    PaymentsMessageV1 transfer(TestWallet from, TestWallet to, long amount) {
        return owner(from, env(from, AssetPaymentsContract.TRANSFER,
                AssetPaymentsStateMachineTest.transferBody(USDM, to, amount)));
    }

    PaymentsMessageV1 withdraw(TestWallet wallet, long amount, long vaultLovelace) {
        return owner(wallet, env(wallet, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(USDM_VAULT, wallet.address(), BigInteger.valueOf(amount),
                        BigInteger.valueOf(vaultLovelace)).encode()));
    }

    Message[] deposits() {
        return new AssetPaymentsStateMachineTest().l1(
                AssetPaymentsStateMachineTest.output(ADA_ADDRESS, alice, AssetPaymentsStateMachineTest.lovelace(
                        10_000_000)),
                AssetPaymentsStateMachineTest.output(USDM_ADDRESS, alice, AssetPaymentsStateMachineTest.lovelace(
                        1_500_000), AssetPaymentsStateMachineTest.token(USDM, 100)));
    }

    /** One block's state (hex key to hex value) and effects (hex of {@link Parity#encode}). */
    record Block(TreeMap<String, String> state, List<String> effects) { }

    /**
     * Standalone with effects: registrations; deposits; an accepted transfer, an overdraft refused with a
     * {@code REJECTED} receipt and a withdrawal that reserves a claim and emits its settlement batch; an empty block.
     */
    List<Block> standalone(PaymentsHarness ledger) {
        List<Block> blocks = new java.util.ArrayList<>();
        int before = 0;
        List<Message[]> script = List.of(
                new Message[] {intent(register(alice)), intent(register(bob))},
                deposits(),
                new Message[] {intent(transfer(alice, bob, 25)), intent(transfer(bob, alice, 1_000)),
                        intent(withdraw(alice, 40, 1_400_000))},
                new Message[0]);
        for (int index = 0; index < script.size(); index++) {
            ledger.block(T0 + index * 1_000L, script.get(index));
            List<String> effects = ledger.emitted.subList(before, ledger.emitted.size()).stream()
                    .map(entry -> entry.getKey() + ":" + HexFormat.of().formatHex(Parity.encode(entry.getValue())))
                    .toList();
            before = ledger.emitted.size();
            blocks.add(new Block(hex(ledger.state), effects));
        }
        return blocks;
    }

    /**
     * The same intents through a composite's payments component: registrations and the deposit; an accepted
     * transfer beside the overdraft, whose cascade is rejected and leaves no receipt; an empty block.
     */
    List<Block> composite(AssetPaymentsCompositeTest.Composite chain) {
        List<Block> blocks = new java.util.ArrayList<>();
        chain.block(chain.intent(register(alice)), chain.intent(register(bob)));
        blocks.add(new Block(hex(chain.state), List.of()));
        chain.block(chain.l1(new AssetPaymentsStateMachineTest().l1(AssetPaymentsStateMachineTest.output(
                USDM_ADDRESS, alice, AssetPaymentsStateMachineTest.lovelace(1_500_000),
                AssetPaymentsStateMachineTest.token(USDM, 100)))));
        blocks.add(new Block(hex(chain.state), List.of()));
        chain.block(chain.intent(transfer(alice, bob, 25)), chain.intent(transfer(bob, alice, 1_000)));
        blocks.add(new Block(hex(chain.state), List.of()));
        chain.block();
        blocks.add(new Block(hex(chain.state), List.of()));
        return blocks;
    }

    static AssetPaymentsCompositeTest.Composite compositeChain() {
        return new AssetPaymentsCompositeTest().new Composite(BindingIrV1.Limits.DEFAULT, false);
    }

    private static TreeMap<String, String> hex(Map<String, byte[]> state) {
        TreeMap<String, String> out = new TreeMap<>();
        state.forEach((key, value) -> out.put(key, HexFormat.of().formatHex(value)));
        return out;
    }
}
