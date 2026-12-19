package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * The asset-payments ledger's apply cost per message for one block of session-signed transfers (default 1,000), the
 * payments chain's common message. Not a test; run its {@code main} with the test runtime class path and
 * {@code -Dpayments.parity=false} (the parity reference would apply every block twice). Each run builds a fresh
 * funded ledger, signs the block's intents, then times only the block's application through the test harness.
 */
public final class AssetPaymentsApplyBenchmark {
    private static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    private static final long EXPIRY = T0 + 60_000;
    private static final TestWallet ALICE = TestWallet.of(1);
    private static final TestWallet BOB = TestWallet.of(2);

    private AssetPaymentsApplyBenchmark() {
    }

    public static void main(String[] arguments) {
        int messages = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 1_000;
        int runs = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 8;
        int warmups = arguments.length > 2 ? Integer.parseInt(arguments[2]) : 4;
        if (!"false".equals(System.getProperty("payments.parity"))) {
            throw new IllegalStateException("run with -Dpayments.parity=false");
        }
        List<Double> perMessage = new ArrayList<>();
        for (int run = 0; run < warmups + runs; run++) {
            double micros = run(messages);
            if (run >= warmups) perMessage.add(micros);
            System.out.printf("%s %d: %.1f us/message (%.1f ms/block)%n", run < warmups ? "warmup" : "run",
                    run + 1, micros, micros * messages / 1_000);
        }
        List<Double> sorted = perMessage.stream().sorted().toList();
        System.out.printf("%d-message block: median %.1f us/message, min %.1f, max %.1f (%d runs, %d cores)%n",
                messages, sorted.get(sorted.size() / 2), sorted.getFirst(), sorted.getLast(), sorted.size(),
                Runtime.getRuntime().availableProcessors());
    }

    private static double run(int count) {
        Builder builder = new Builder();
        PaymentsHarness ledger = new PaymentsHarness();
        ledger.block(T0, builder.register(ALICE), builder.register(BOB));
        ledger.block(T0 + 1_000, builder.deposit(ALICE, 10L * count));
        byte[] sessionSeed = HexFormat.of().parseHex("33".repeat(32));
        IntentEnvelopeV1 grant = builder.envelope(WalletAuthorizer.AUTHORIZE_SESSION, OWNER,
                new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                        List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(USDM_VAULT,
                        BigInteger.TEN, BigInteger.valueOf(10L * count))), List.of(), T0 + 50_000).encode());
        ledger.block(T0 + 2_000, intent(owner(ALICE, grant)));
        IntentEnvelopeV1.Session session = new IntentEnvelopeV1.Session(intentId(grant));
        Message[] block = new Message[count];
        for (int i = 0; i < count; i++) {
            block[i] = intent(session(sessionSeed, builder.envelope(AssetPaymentsContract.TRANSFER, session,
                    new PaymentsBodies.Transfer(USDM, BOB.accountId(), BigInteger.ONE).encode())));
        }
        long started = System.nanoTime();
        ledger.block(T0 + 3_000, block);
        long elapsed = System.nanoTime() - started;
        if (!ledger.balance(USDM_VAULT, BOB).equals(BigInteger.valueOf(count))) {
            throw new IllegalStateException("not every transfer was accepted: " + ledger.balance(USDM_VAULT, BOB));
        }
        return elapsed / 1_000.0 / count;
    }

    private static final class Builder {
        private final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER,
                observerSettings());
        private int nonce;

        IntentEnvelopeV1 envelope(String action, IntentEnvelopeV1.Authorizer who, byte[] body) {
            return PaymentsHarness.envelope(ALICE.accountId(), action, who, ++nonce, EXPIRY, body);
        }

        Message register(TestWallet wallet) {
            return intent(owner(wallet, PaymentsHarness.envelope(wallet.accountId(),
                    WalletAuthorizer.REGISTER_ACCOUNT, OWNER, ++nonce, EXPIRY, PaymentsBodies.REGISTER_ACCOUNT)));
        }

        Message deposit(TestWallet beneficiary, long tokens) {
            String datum = HexFormat.of().formatHex(new DepositDatumV1(beneficiary.accountId(),
                    beneficiary.address(), beneficiary.keyHash()).encode());
            String policy = HexFormat.of().formatHex(USDM.policyId());
            TransactionOutput output = TransactionOutput.builder().address(USDM_ADDRESS).amounts(List.of(
                    Amount.builder().unit("lovelace").quantity(BigInteger.valueOf(1_500_000)).build(),
                    Amount.builder().unit(policy + "." + HexFormat.of().formatHex(USDM.assetName()))
                            .policyId(policy).assetNameBytes(USDM.assetName()).quantity(BigInteger.valueOf(tokens))
                            .build())).inlineDatum(datum).build();
            TransactionBody tx = TransactionBody.builder().txHash("40".repeat(32)).outputs(List.of(output)).build();
            return observer.observe(1_000, filled(32, 0xb1), Block.builder().transactionBodies(List.of(tx)).build())
                    .stream().map(PaymentsHarness::deposit).findFirst().orElseThrow();
        }
    }
}
