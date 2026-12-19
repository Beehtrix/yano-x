package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.*;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-065 OV1 replay and root parity: an open-vault scenario (a genesis lane funded by a top-up, a held deposit, the
 * shard bootstrap and the anchor gate, a credited deposit, a claim, a transfer, a release, a rescan of already applied
 * observations, the exit-mode freeze and a refused claim after it) applied through the framework's production commit
 * path (FxKernel, MPF) by {@link StateMachineConformance}. Independent runs, a kill-and-reopen at height 4 and a
 * checkpoint restore at height 5 must give byte-identical state roots at every height, as two nodes must.
 */
class AssetPaymentsOpenVaultConformanceTest {
    static final long HARNESS_T0 = 1_700_000_000_000L;
    static final long NOT_AFTER = HARNESS_T0 + 100_000;

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    int nonce;

    static Map<String, String> settings() {
        Map<String, String> settings = openSettings();
        String l = "machines.asset-payments.open-vault.lanes.0.";
        settings.put(l + "asset", NEWT.toString());
        settings.put(l + "ticker", "NEWT");
        return settings;
    }

    StateMachineConformance.CorpusMessage owner(TestWallet wallet, String action, byte[] body) {
        IntentEnvelopeV1 envelope = envelope(wallet.accountId(), action, new IntentEnvelopeV1.Owner(), ++nonce,
                NOT_AFTER, body);
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                PaymentsHarness.owner(wallet, envelope).encode());
    }

    static StateMachineConformance.CorpusMessage corpus(Message message) {
        return new StateMachineConformance.CorpusMessage(message.topic(), message.body());
    }

    @Test
    void openVaultStateIsIdenticalAcrossRunsRestartAndSnapshot() {
        Chain chain = new Chain(null);
        Observed topUp = chain.topUp(NEWT_LANE, FLOOR);
        Observed held = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        Observed lovelace = chain.deposit(alice, Map.of());
        Observed credited = chain.deposit(alice, Map.of(NEWT, BigInteger.valueOf(20)));
        Observed late = chain.deposit(alice, Map.of(NEWT, BigInteger.ONE));
        Map<Long, List<StateMachineConformance.CorpusMessage>> script = new LinkedHashMap<>();
        script.put(1L, List.of(owner(alice, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT),
                owner(bob, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)));
        script.put(2L, List.of(corpus(topUp.message()), corpus(held.message()), corpus(lovelace.message()),
                corpus(chain.shardBootstrap())));
        script.put(3L, List.of(corpus(chain.anchor(true, MEMBERS, 2)), corpus(chain.anchor(false, MEMBERS, 2)),
                corpus(chain.threadPlaced())));
        script.put(4L, List.of(corpus(credited.message()),
                owner(alice, AssetPaymentsContract.CLAIM_DEPOSIT,
                        new PaymentsBodies.DepositRef(held.depositId()).encode()),
                owner(alice, AssetPaymentsContract.TRANSFER,
                        new PaymentsBodies.Transfer(NEWT, bob.accountId(), BigInteger.valueOf(5)).encode())));
        script.put(5L, List.of(owner(alice, AssetPaymentsContract.RELEASE_DEPOSIT,
                        new PaymentsBodies.DepositRef(lovelace.depositId()).encode()),
                corpus(topUp.message()), corpus(held.message()), corpus(lovelace.message())));
        script.put(6L, List.of(corpus(chain.exitMode())));
        script.put(7L, List.of(corpus(late.message()), owner(alice, AssetPaymentsContract.CLAIM_DEPOSIT,
                new PaymentsBodies.DepositRef(late.depositId()).encode())));

        AssetAccounts keys = PaymentsHarness.KEYS;
        StateMachineConformance.Builder builder = StateMachineConformance.builder(new MemberChainProvider())
                .chainId(CHAIN)
                .settings(settings())
                .blocks(8)
                .messagesPerBlock(4)
                .runs(3)
                .restartAtHeight(4)
                .snapshotAtHeight(5)
                .messageGenerator((height, index, random) -> {
                    List<StateMachineConformance.CorpusMessage> planned = script.getOrDefault(height, List.of());
                    return index < planned.size() ? planned.get(index)
                            : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                });
        builder.stateProbe("alice.newt", keys.exitLeafKey(NEWT_LANE, alice.accountId()));
        builder.stateProbe("bob.newt", keys.exitLeafKey(NEWT_LANE, bob.accountId()));
        builder.stateProbe("counters.newt", keys.countersKey(NEWT_LANE));
        builder.stateProbe("held.alice", AssetPaymentsContract.heldKey(alice.accountId()));
        builder.stateProbe("floor.newt", AssetPaymentsContract.laneFloorKey(NEWT_LANE));
        builder.stateProbe("gate", AssetPaymentsContract.openVaultGateKey());
        builder.stateProbe("exit", AssetPaymentsContract.exitModeKey());
        for (Observed observed : List.of(held, lovelace, credited, late)) {
            builder.stateProbe("deposit." + observed.depositId().hex().substring(0, 8),
                    TestWallet.cat(AssetPaymentsContract.PREFIX, "deposit/".getBytes(
                            java.nio.charset.StandardCharsets.US_ASCII), observed.depositId().bytes()));
        }

        StateMachineConformance.Result result = builder.run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        assertThat(result.outcomesPerRun()).hasSize(4);
        Map<String, String> last = result.outcomesPerRun().getFirst().get(8L).stateValues();
        assertThat(leaf(last, "alice.newt").amount()).isEqualTo(BigInteger.valueOf(25)); // 20 + 10 claimed - 5
        assertThat(leaf(last, "bob.newt").amount()).isEqualTo(BigInteger.valueOf(5));
        assertThat(last.get("held.alice")).isEqualTo("<absent>");
        assertThat(last.get("exit")).isNotEqualTo("<absent>");
        DepositRecordV1 claimed = record(last, "deposit." + held.depositId().hex().substring(0, 8));
        assertThat(claimed.status()).isEqualTo(DepositRecordV1.Status.CREDITED);
        assertThat(claimed.height()).isEqualTo(4); // the claim's height (I56)
        assertThat(record(last, "deposit." + lovelace.depositId().hex().substring(0, 8)).reason())
                .isEqualTo(DepositAdmission.Reason.RELEASED);
        assertThat(record(last, "deposit." + late.depositId().hex().substring(0, 8)).reason())
                .isEqualTo(DepositAdmission.Reason.DEPOSITS_PAUSED);
        // The rescan at height 5 changes nothing beyond the release.
        assertThat(AssetAccounts.VaultCounters.decode(HexFormat.of().parseHex(last.get("counters.newt"))).credited())
                .isEqualTo(BigInteger.valueOf(30));
    }

    static ExitLeafV1 leaf(Map<String, String> values, String name) {
        return ExitLeafV1.decode(HexFormat.of().parseHex(values.get(name)));
    }

    static DepositRecordV1 record(Map<String, String> values, String name) {
        return DepositRecordV1.decode(HexFormat.of().parseHex(values.get(name)));
    }

    /** The depth-one provider of the ingress test, with the three governing members as the membership view. */
    static final class MemberChainProvider implements AppStateMachineProvider {
        private final AssetPaymentsIngressConformanceTest.StableChainProvider delegate =
                new AssetPaymentsIngressConformanceTest.StableChainProvider();

        @Override public String id() { return delegate.id(); }
        @Override public AppStateMachine create() { return delegate.create(); }

        @Override
        public AppStateMachine create(AppStateMachineContext context) {
            return delegate.create(new AppStateMachineContext() {
                @Override public String chainId() { return context.chainId(); }
                @Override public Map<String, String> settings() { return context.settings(); }
                @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                    return context.consensusProfile();
                }
                @Override public Optional<AppChainMembershipView> membershipView() {
                    return Optional.of(PaymentsHarness.MEMBERSHIP);
                }
            });
        }
    }
}
