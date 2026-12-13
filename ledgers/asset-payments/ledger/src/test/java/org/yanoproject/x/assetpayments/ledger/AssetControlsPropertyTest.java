package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.smartWallet;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/**
 * ADR-066 I61 as a property over random sequences of intents and issuer commands (fixed seeds, so every run is the
 * same): transfers, voluntary withdrawals, freezes, unfreezes, holds, pauses and forced transfers, several per block.
 * After every block the asset's total liabilities (available plus reserved) are unchanged, reserved amounts change
 * only by withdrawals, the balances sum to the available counter (I4), and each applied forced transfer moved exactly
 * its amount between its two accounts.
 */
class AssetControlsPropertyTest {
    static final int STEPS = 40;

    @Test
    void forcedTransfersNeverChangeTotalLiabilitiesOrReservedAmounts() {
        for (long seed : new long[] {1, 7, 42, 1_066, 20_261_201}) run(seed);
    }

    void run(long seed) {
        Random random = new Random(seed);
        List<TestWallet> accounts = List.of(TestWallet.of(1), TestWallet.of(2), TestWallet.of(3), TestWallet.of(4));
        Ledger ledger = new Ledger();
        ledger.register(accounts.toArray(TestWallet[]::new));
        ledger.block(accounts.stream().map(wallet -> ledger.usdm(wallet, 50 + random.nextInt(100)))
                .toArray(Message[]::new));
        AssetAccounts.VaultCounters genesis = ledger.ledger.counters(USDM_VAULT);
        BigInteger liabilities = genesis.available().add(genesis.reserved());
        int forcedApplied = 0;
        for (int step = 0; step < STEPS; step++) {
            List<Message> messages = new ArrayList<>();
            List<Hash32> forcedIds = new ArrayList<>();
            List<IssuerCommandV1.ForcedTransfer> forcedActions = new ArrayList<>();
            boolean withdrawals = false;
            int count = 1 + random.nextInt(3);
            for (int i = 0; i < count; i++) {
                TestWallet from = accounts.get(random.nextInt(accounts.size()));
                TestWallet to = accounts.get(random.nextInt(accounts.size()));
                long amount = random.nextInt(70);
                switch (random.nextInt(9)) {
                    case 0, 1 -> messages.add(ledger.chain.owner(from, ledger.transfer(from, USDM, to,
                            Math.max(1, amount))));
                    case 2 -> {
                        withdrawals = true;
                        messages.add(ledger.chain.owner(from, ledger.withdraw(from, USDM_VAULT, smartWallet(from),
                                Math.max(1, amount / 4), random.nextInt(2) * 500_000L)));
                    }
                    case 3 -> messages.add(ledger.issuer(new IssuerCommandV1.FreezeAccount(from.accountId(), REASON),
                            ledger.nextCommand(), FREEZER));
                    case 4 -> messages.add(ledger.issuer(new IssuerCommandV1.UnfreezeAccount(from.accountId()),
                            ledger.nextCommand(), FREEZER));
                    case 5 -> messages.add(ledger.issuer(new IssuerCommandV1.PauseTransfers(random.nextBoolean(),
                            REASON), ledger.nextCommand(), PAUSER));
                    default -> {
                        IssuerCommandV1.ForcedTransfer action = new IssuerCommandV1.ForcedTransfer(from.accountId(),
                                to.accountId(), BigInteger.valueOf(amount), REASON);
                        Hash32 id = ledger.nextCommand();
                        forcedIds.add(id);
                        forcedActions.add(action);
                        messages.add(ledger.issuer(action, id, ENFORCER1, ENFORCER2));
                    }
                }
            }
            if (random.nextInt(8) == 0) {
                // A member hold or resume of one account, as its own governed block.
                TestWallet who = accounts.get(random.nextInt(accounts.size()));
                boolean held = ledger.ledger.get(AssetPaymentsContract.accountHoldKey(who.accountId())).isPresent();
                ledger.govern(held ? new PaymentsGovernanceV1.AccountResume(who.accountId())
                        : new PaymentsGovernanceV1.AccountHold(who.accountId(), REASON));
            }
            AssetAccounts.VaultCounters before = ledger.ledger.counters(USDM_VAULT);
            List<BigInteger> balances = accounts.stream().map(ledger::usdmBalance).toList();
            ledger.block(messages.toArray(Message[]::new));
            AssetAccounts.VaultCounters after = ledger.ledger.counters(USDM_VAULT);

            assertThat(after.available().add(after.reserved())).as("I61 liabilities, step " + step)
                    .isEqualTo(liabilities);
            assertThat(after.credited()).isEqualTo(genesis.credited());
            if (!withdrawals) assertThat(after.reserved()).as("reserved, step " + step).isEqualTo(before.reserved());
            assertThat(accounts.stream().map(ledger::usdmBalance).reduce(BigInteger.ZERO, BigInteger::add))
                    .isEqualTo(after.available());
            ledger.ledger.checkInvariants();
            if (!withdrawals && messages.size() == forcedIds.size()) {
                // Only forced transfers in this block: each applied one moved exactly its amount.
                List<BigInteger> expected = new ArrayList<>(balances);
                for (int i = 0; i < forcedIds.size(); i++) {
                    ControlRecords.IssuerReceiptV1 receipt = ledger.receipt(USDM_VAULT, forcedIds.get(i))
                            .orElseThrow();
                    if (receipt.outcome() != PaymentsRecords.Outcome.ACCEPTED) continue;
                    forcedApplied++;
                    IssuerCommandV1.ForcedTransfer action = forcedActions.get(i);
                    int from = index(accounts, action.from());
                    int to = index(accounts, action.to());
                    expected.set(from, expected.get(from).subtract(action.amount()));
                    expected.set(to, expected.get(to).add(action.amount()));
                }
                assertThat(accounts.stream().map(ledger::usdmBalance).toList()).isEqualTo(expected);
            }
        }
        long records = ledger.ledger.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        assertThat(records).as("forced transfers applied with seed " + seed).isPositive()
                .isGreaterThanOrEqualTo(forcedApplied);
        for (long sequence = 0; sequence < records; sequence++) {
            ControlRecords.ForcedTransferRecordV1 record = ledger.ledger.get(AssetPaymentsContract
                    .forcedTransferKey(sequence)).map(ControlRecords.ForcedTransferRecordV1::decode).orElseThrow();
            assertThat(record.amount()).isPositive();
            assertThat(record.from()).isNotEqualTo(record.to());
        }
    }

    static int index(List<TestWallet> accounts, byte[] accountId) {
        for (int i = 0; i < accounts.size(); i++) {
            if (java.util.Arrays.equals(accounts.get(i).accountId(), accountId)) return i;
        }
        throw new IllegalArgumentException("unknown account");
    }
}
