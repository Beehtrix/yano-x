package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Role;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.ControlRecords.ForcedTransferRecordV1;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.FreezeAccount;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.ForcedTransfer;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.PauseTransfers;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.RotateAdmin;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.SetRole;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.UnfreezeAccount;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN3;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.authority;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.DOMAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 D3 and D2 (§10 "Admin and roles", "Issuer commands"): authentication first and nothing written when it
 * fails, the single-use marker keyed by {@code (vaultId, commandId)}, then refusals with receipts; M-of-N signatures,
 * the admin signing any role's action, {@code SetRole} and {@code RotateAdmin} with both admins, F25's
 * {@code THRESHOLD_TOO_LOW}, and the forced transfer of D5.
 */
class AssetControlsIssuerTest {
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    final TestWallet stranger = TestWallet.of(0x77);

    Ledger funded() {
        Ledger ledger = new Ledger();
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 100), ledger.usdm(bob, 10));
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(100));
        return ledger;
    }

    /** Runs {@code message} in its own block and asserts it changed no state at all. */
    static void writesNothing(Ledger ledger, Message message) {
        Map<String, byte[]> before = new TreeMap<>(ledger.ledger.state);
        ledger.block(message);
        assertThat(ledger.ledger.state.keySet()).isEqualTo(before.keySet());
        before.forEach((key, value) -> assertThat(ledger.ledger.state.get(key)).as(key).isEqualTo(value));
    }

    FreezeAccount freeze(TestWallet wallet) {
        return new FreezeAccount(wallet.accountId(), REASON);
    }

    ForcedTransfer forced(TestWallet from, TestWallet to, long amount) {
        return new ForcedTransfer(from.accountId(), to.accountId(), BigInteger.valueOf(amount), REASON);
    }

    // ------------------------------------------------------------------ authentication (D3 step 1)

    @Test
    void anUnauthenticatedCommandWritesNothing() {
        Ledger ledger = funded();
        // A stranger, one admin key of two, a role holder of another role, and the freezer for SetRole.
        writesNothing(ledger, ledger.issuer(freeze(alice), ledger.nextCommand(), stranger));
        writesNothing(ledger, ledger.issuer(freeze(alice), ledger.nextCommand(), ADMIN1));
        writesNothing(ledger, ledger.issuer(freeze(alice), ledger.nextCommand(), PAUSER));
        writesNothing(ledger, ledger.issuer(new PauseTransfers(true, REASON), ledger.nextCommand(), FREEZER));
        writesNothing(ledger, ledger.issuer(new SetRole(Role.PAUSER, Optional.empty()), ledger.nextCommand(),
                FREEZER));
        // M-of-N not met: one of the two forced-transfer keys.
        writesNothing(ledger, ledger.issuer(forced(alice, bob, 1), ledger.nextCommand(), ENFORCER1));
        // A valid signature over other bytes: a different body signed, this body sent.
        IssuerCommandV1.Body sent = new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(alice), ledger.nextCommand(),
                ledger.now() + 60_000);
        IssuerCommandV1.Body signed = new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(bob), sent.commandId(),
                sent.notAfterMs());
        byte[][] cose = FREEZER.signData(signed.encode());
        writesNothing(ledger, new Message(IssuerCommandV1.TOPIC, IssuerCommandV1.assemble(sent,
                List.of(IssuerCommandV1.signature(cose[0], cose[1]))).encode()));
        // A signature entry naming another key hash than the one that signed.
        byte[][] own = FREEZER.signData(sent.encode());
        writesNothing(ledger, new Message(IssuerCommandV1.TOPIC, IssuerCommandV1.assemble(sent, List.of(
                new IssuerCommandV1.Signature(PAUSER.keyHash(), own[0], own[1]))).encode()));
        // Wrong domain, a vault without controls, expired, and beyond the TTL bound.
        writesNothing(ledger, Ledger.issuer(new IssuerCommandV1.Body(Hash32.of(filled(32, 0x99)), USDM_VAULT,
                freeze(alice), ledger.nextCommand(), ledger.now() + 60_000), FREEZER));
        writesNothing(ledger, Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, EURC_VAULT, freeze(alice),
                ledger.nextCommand(), ledger.now() + 60_000), ADMIN1, ADMIN2));
        writesNothing(ledger, Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(alice),
                ledger.nextCommand(), ledger.now()), FREEZER));
        writesNothing(ledger, Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(alice),
                ledger.nextCommand(), ledger.now() + 1_000 + AssetPaymentsSettings.DEFAULT_ISSUER_MAX_TTL_MS + 1),
                FREEZER));
        // Malformed bytes.
        writesNothing(ledger, new Message(IssuerCommandV1.TOPIC, new byte[] {(byte) 0x82, 0x01, 0x02}));
        assertThat(ledger.ledger.get(AssetPaymentsContract.frozenKey(USDM_VAULT, alice.accountId()))).isEmpty();
        // The same command, correctly signed, is applied.
        assertThat(ledger.run(freeze(alice), FREEZER)).contains("");
    }

    @Test
    void admissionPreChecksTheSameRules() {
        Ledger ledger = funded();
        AppStateMachine machine = ledger.ledger.machine;
        Hash32 id = ledger.nextCommand();
        Message good = ledger.issuer(freeze(alice), id, FREEZER);
        assertThat(machine.validate(appMessage(good)).isAccepted()).isTrue();
        assertThat(machine.validateForBlock(appMessage(good), ledger.ledger.height + 1, ledger.ledger.writer())
                .isAccepted()).isTrue();
        Message weak = ledger.issuer(freeze(alice), ledger.nextCommand(), stranger);
        assertThat(machine.validateForBlock(appMessage(weak), ledger.ledger.height + 1, ledger.ledger.writer())
                .reason()).contains("UNAUTHENTICATED");
        assertThat(machine.validate(appMessage(new Message(IssuerCommandV1.TOPIC, new byte[] {1}))).isAccepted())
                .isFalse();
        ledger.block(good);
        assertThat(machine.validateForBlock(appMessage(good), ledger.ledger.height + 1, ledger.ledger.writer())
                .reason()).contains("REPLAYED");
    }

    static com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage appMessage(Message message) {
        return com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.builder()
                .messageId(new byte[32]).chainId(PaymentsHarness.CHAIN).topic(message.topic())
                .sender(message.sender()).senderSeq(1).expiresAt(4_000_000_000L).body(message.body())
                .authScheme(1).authProof(new byte[64]).build();
    }

    @Test
    void aReplayedCommandIdWritesNothingAndTheSameIdOnAnotherVaultIsItsOwn() {
        Ledger ledger = new Ledger(ControlsFixture.twoVaults());
        ledger.register(alice);
        Hash32 id = ledger.nextCommand();
        ledger.block(ledger.issuer(freeze(alice), id, FREEZER));
        assertThat(ledger.receipt(USDM_VAULT, id).orElseThrow().outcome())
                .isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(ledger.ledger.get(AssetPaymentsContract.issuerUsedKey(USDM_VAULT, id))).isPresent();
        // The same command again, and another action under the same id: nothing.
        writesNothing(ledger, ledger.issuer(freeze(alice), id, FREEZER));
        writesNothing(ledger, ledger.issuer(new UnfreezeAccount(alice.accountId()), id, FREEZER));
        // The same id on the other controlled vault is a different command (its admin signs: no freezer there).
        ledger.block(Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, EURC_VAULT, freeze(alice), id,
                ledger.now() + 60_000), ADMIN1, ADMIN3));
        assertThat(ledger.receipt(EURC_VAULT, id).orElseThrow().reason()).isEmpty();
        assertThat(ledger.ledger.get(AssetPaymentsContract.frozenKey(EURC_VAULT, alice.accountId()))).isPresent();
        // Two copies in one block: the first decides, the second is a replay.
        Hash32 twice = ledger.nextCommand();
        Map<String, byte[]> before = new TreeMap<>(ledger.ledger.state);
        ledger.block(ledger.issuer(new UnfreezeAccount(alice.accountId()), twice, FREEZER),
                ledger.issuer(new UnfreezeAccount(alice.accountId()), twice, FREEZER));
        assertThat(ledger.receipt(USDM_VAULT, twice).orElseThrow().reason()).isEmpty();
        assertThat(before).isNotEqualTo(ledger.ledger.state);
        // The marker is pruned after expiry plus skew; the kept receipt still refuses the replay.
        ledger.chain.time += 2 * 600_000;
        ledger.block();
        assertThat(ledger.ledger.get(AssetPaymentsContract.issuerUsedKey(USDM_VAULT, id))).isEmpty();
        assertThat(ledger.receipt(USDM_VAULT, id)).isPresent();
        writesNothing(ledger, ledger.issuer(freeze(alice), id, FREEZER));
    }

    /**
     * K1: a store failure while an issuer command or a governance action 7-9 runs escapes and fails the block, so no
     * node applies part of it; a healthy replay of the same command applies it whole.
     */
    @Test
    void aStoreFailureAbortsTheBlockAndAReplayAppliesTheCommand() {
        Ledger ledger = funded();
        byte[] leaf = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, bob.accountId());
        Hash32 id = ledger.nextCommand();
        Message command = ledger.issuer(forced(alice, bob, 5), id, ENFORCER1, ENFORCER2);
        Map<String, byte[]> before = new TreeMap<>(ledger.ledger.state);
        ledger.ledger.failRead = key -> java.util.Arrays.equals(key, leaf);
        assertThatThrownBy(() -> ledger.block(command)).isInstanceOf(IllegalStateException.class);
        ledger.ledger.failRead = key -> false;
        assertThat(ledger.ledger.state.keySet()).isEqualTo(before.keySet());
        assertThat(ledger.receipt(USDM_VAULT, id)).isEmpty();
        ledger.block(command);
        assertThat(ledger.receipt(USDM_VAULT, id).orElseThrow().reason()).isEmpty();
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(15));

        byte[] hold = AssetPaymentsContract.accountHoldKey(alice.accountId());
        ledger.ledger.failRead = key -> java.util.Arrays.equals(key, hold);
        assertThatThrownBy(() -> ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON)))
                .isInstanceOf(IllegalStateException.class);
        ledger.ledger.failRead = key -> false;
        assertThat(ledger.ledger.get(hold)).isEmpty();
        assertThat(ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON)).outcome())
                .isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
    }

    /**
     * R4: a store failure while an intent runs (here the recipient's balance read of a transfer, and the account read
     * authentication needs) escapes and fails the block; it is never an unauthenticated or rejected intent. A healthy
     * replay applies the transfer.
     */
    @Test
    void aStoreFailureAbortsAnIntentAndAReplayAppliesIt() {
        Ledger ledger = funded();
        org.yanoproject.x.walletauth.IntentEnvelopeV1 transfer = ledger.transfer(alice, PaymentsHarness.USDM, bob, 5);
        Message intent = ledger.chain.owner(alice, transfer);
        for (byte[] failing : List.of(PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, bob.accountId()),
                AssetPaymentsContract.accountKey(alice.accountId()))) {
            Map<String, byte[]> before = new TreeMap<>(ledger.ledger.state);
            ledger.ledger.failRead = key -> java.util.Arrays.equals(key, failing);
            assertThatThrownBy(() -> ledger.block(intent)).isInstanceOf(IllegalStateException.class);
            ledger.ledger.failRead = key -> false;
            assertThat(ledger.ledger.state.keySet()).isEqualTo(before.keySet());
            assertThat(ledger.ledger.receipt(transfer)).isEmpty();
        }
        ledger.block(intent);
        assertThat(ledger.chain.reason(transfer)).isEmpty();
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(15));
    }

    /**
     * H4: a store write that fails after earlier writes of the same command (a transition commits its writes in key
     * order, so the receipt and the forced-transfer record land before the destination's balance leaf) discards the
     * whole block: state and height are unchanged. Replaying the identical block then
     * gives exactly the state and effects of a clean run.
     */
    @Test
    void aWriteFailureAfterEarlierWritesDiscardsTheBlockAndTheReplayMatchesACleanRun() {
        Ledger failing = new Ledger(ControlsFixture.settings(), true);
        Ledger clean = new Ledger(ControlsFixture.settings(), true);
        for (Ledger ledger : List.of(failing, clean)) {
            ledger.register(alice, bob);
            ledger.block(ledger.usdm(alice, 100));
        }
        Hash32 id = failing.nextCommand();
        clean.nextCommand();
        long time = failing.now() + 1_000;
        Message command = Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, forced(alice, bob, 30), id,
                time + 60_000), ENFORCER1, ENFORCER2);
        byte[] root = failing.ledger.digest();
        long height = failing.ledger.height;
        byte[] receipt = AssetPaymentsContract.issuerReceiptKey(USDM_VAULT, id);
        byte[] destination = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, bob.accountId());
        java.util.List<byte[]> written = new java.util.ArrayList<>();
        failing.ledger.failWrite = key -> {
            if (java.util.Arrays.equals(key, destination)) return true;
            written.add(key);
            return false;
        };
        assertThatThrownBy(() -> failing.ledger.block(time, command)).isInstanceOf(IllegalStateException.class);
        // Earlier writes of the command reached the store before the failing one...
        assertThat(written).anyMatch(key -> java.util.Arrays.equals(key, receipt));
        // ...and the discarded block left nothing of them.
        failing.ledger.failWrite = key -> false;
        assertThat(failing.ledger.digest()).isEqualTo(root);
        assertThat(failing.ledger.height).isEqualTo(height);
        failing.ledger.block(time, command);
        clean.ledger.block(time, command);
        assertThat(failing.ledger.digest()).isEqualTo(clean.ledger.digest());
        assertThat(failing.ledger.height).isEqualTo(clean.ledger.height);
        assertThat(failing.ledger.emitted.stream().map(entry -> entry.getKey() + "/" + java.util.HexFormat.of()
                .formatHex(entry.getValue().payload())).toList()).isEqualTo(clean.ledger.emitted.stream()
                .map(entry -> entry.getKey() + "/" + java.util.HexFormat.of().formatHex(entry.getValue().payload())).toList());
        assertThat(failing.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(30));
    }

    /**
     * H2: admission whose read of committed state fails throws instead of refusing, so the engine keeps the message
     * in its pool for a later block rather than evicting it; a healthy read admits it.
     */
    @Test
    void aFailedReadDuringAdmissionKeepsTheMessageForRetry() {
        Ledger ledger = funded();
        AppStateMachine machine = ledger.ledger.machine;
        org.yanoproject.x.walletauth.IntentEnvelopeV1 transfer = ledger.transfer(alice, PaymentsHarness.USDM, bob, 1);
        Message intent = ledger.chain.owner(alice, transfer);
        Message issuer = ledger.issuer(freeze(bob), ledger.nextCommand(), FREEZER);
        byte[] account = AssetPaymentsContract.accountKey(alice.accountId());
        byte[] controlsKey = AssetPaymentsContract.controlsKey(USDM_VAULT);
        ledger.ledger.failRead = key -> java.util.Arrays.equals(key, account) || java.util.Arrays.equals(key,
                controlsKey);
        for (Message message : List.of(intent, issuer)) {
            assertThatThrownBy(() -> machine.validateForBlock(appMessage(message), ledger.ledger.height + 1,
                    ledger.ledger.writer())).isInstanceOf(IllegalStateException.class);
        }
        ledger.ledger.failRead = key -> false;
        for (Message message : List.of(intent, issuer)) {
            assertThat(machine.validateForBlock(appMessage(message), ledger.ledger.height + 1,
                    ledger.ledger.writer()).isAccepted()).isTrue();
        }
    }

    /** K9: the receipt keeps the signed reason of a freeze, forced transfer, pause and resume, and none otherwise. */
    @Test
    void theReceiptKeepsTheSignedReason() {
        Ledger ledger = funded();
        Hash32 resumeReason = Hash32.of(filled(32, 0x6f));
        Hash32 pause = ledger.nextCommand();
        Hash32 resume = ledger.nextCommand();
        Hash32 unfreeze = ledger.nextCommand();
        ledger.block(ledger.issuer(new PauseTransfers(true, REASON), pause, PAUSER));
        ledger.block(ledger.issuer(new PauseTransfers(false, resumeReason), resume, PAUSER));
        ledger.block(ledger.issuer(new UnfreezeAccount(alice.accountId()), unfreeze, FREEZER));
        assertThat(ledger.receipt(USDM_VAULT, pause).orElseThrow().reasonHash()).contains(REASON);
        assertThat(ledger.receipt(USDM_VAULT, resume).orElseThrow().reasonHash()).contains(resumeReason);
        assertThat(ledger.ledger.get(AssetPaymentsContract.issuerPauseKey(USDM_VAULT))).isEmpty();
        assertThat(ledger.receipt(USDM_VAULT, unfreeze).orElseThrow().reasonHash()).isEmpty();
        assertThat(ledger.receipt(USDM_VAULT, unfreeze).orElseThrow().reason()).isEqualTo("NOT_FROZEN");
    }

    /**
     * ADR-066 D3 (r14): issuer commands have their own expiry window, {@code controls.issuer-max-ttl-ms} (default
     * 24 h, at most 7 d), so signatures can be collected across people; intents keep theirs.
     */
    @Test
    void issuerCommandsHaveTheirOwnExpiryWindow() {
        Ledger ledger = funded();
        long next = ledger.now() + 1_000;
        long day = AssetPaymentsSettings.DEFAULT_ISSUER_MAX_TTL_MS;
        Hash32 within = ledger.nextCommand();
        ledger.block(Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(alice), within,
                next + day - 3_600_000), FREEZER));
        assertThat(ledger.receipt(USDM_VAULT, within)).isPresent();
        writesNothing(ledger, Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(bob),
                ledger.nextCommand(), ledger.now() + 1_000 + day + 1), FREEZER));
        // Exactly at the window's edge is still accepted.
        Hash32 edge = ledger.nextCommand();
        ledger.block(Ledger.issuer(new IssuerCommandV1.Body(DOMAIN, USDM_VAULT, freeze(bob), edge,
                ledger.now() + 1_000 + day), FREEZER));
        assertThat(ledger.receipt(USDM_VAULT, edge)).isPresent();
        // A chain may set it, within 7 days; it joins the settings digest.
        Map<String, String> custom = ControlsFixture.settings();
        custom.put(ControlsFixture.M + "controls.issuer-max-ttl-ms", String.valueOf(2 * day));
        AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, custom);
        assertThat(parsed.issuerMaxTtlMs()).isEqualTo(2 * day);
        assertThat(parsed.digest()).isNotEqualTo(AssetPaymentsSettings.parse(PaymentsHarness.CHAIN,
                ControlsFixture.settings()).digest());
        for (String bad : List.of("0", String.valueOf(AssetPaymentsSettings.MAX_ISSUER_MAX_TTL_MS + 1), "1.5")) {
            Map<String, String> refused = ControlsFixture.settings();
            refused.put(ControlsFixture.M + "controls.issuer-max-ttl-ms", bad);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, refused))
                    .hasMessageContaining("issuer-max-ttl-ms");
        }
        Map<String, String> plain = ControlsFixture.uncontrolled();
        plain.put(ControlsFixture.M + "controls.issuer-max-ttl-ms", String.valueOf(day));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, plain))
                .hasMessageContaining("needs a vault with issuer controls");
    }

    // ------------------------------------------------------------------ refusals with receipts (D3 step 3)

    @Test
    void anAbsentOrRelaxedPowerIsRefusedWithAReceipt() {
        Map<String, String> settings = ControlsFixture.settings();
        settings.put(ControlsFixture.C + "powers", "FREEZE");
        settings.keySet().removeIf(key -> key.startsWith(ControlsFixture.C + "roles.forced-transfer.")
                || key.startsWith(ControlsFixture.C + "roles.pauser."));
        Ledger freezeOnly = new Ledger(settings);
        freezeOnly.register(alice, bob);
        assertThat(freezeOnly.run(new PauseTransfers(true, REASON), ADMIN1, ADMIN2))
                .contains(ControlRecords.ISSUER_POWER_ABSENT);
        assertThat(freezeOnly.run(new SetRole(Role.PAUSER, Optional.of(authority(1, PAUSER))), ADMIN1, ADMIN2))
                .contains(ControlRecords.ISSUER_POWER_ABSENT);
        assertThat(freezeOnly.run(forced(alice, bob, 1), ADMIN1, ADMIN2)).contains(ControlRecords.ISSUER_POWER_ABSENT);
        // SetKycPolicy is refused for want of the KYC power, which this genesis does not declare.
        assertThat(freezeOnly.run(new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(true, true,
                List.of(filled(28, 0x0c)))), ADMIN1, ADMIN2)).contains(ControlRecords.ISSUER_POWER_ABSENT);

        // Members relax FREEZE: freezing is refused, and FORCED_TRANSFER went with it.
        Ledger ledger = funded();
        PaymentsGovernanceV1.DecisionV1 relaxed = ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(
                USDM_VAULT, AssetControlsV1.FREEZE));
        assertThat(relaxed.outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(relaxed.to()).isEqualTo(AssetControlsV1.PAUSE);
        assertThat(ledger.run(freeze(bob), FREEZER)).contains(ControlRecords.ISSUER_POWER_ABSENT);
        assertThat(ledger.run(forced(alice, bob, 1), ENFORCER1, ENFORCER2))
                .contains(ControlRecords.ISSUER_POWER_ABSENT);
        // With every power relaxed, RotateAdmin needs some power and is refused too.
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT, AssetControlsV1.ALL_POWERS));
        assertThat(ledger.controls().powers()).isZero();
        assertThat(ledger.run(new RotateAdmin(authority(2, ADMIN1, ADMIN2)), ADMIN1, ADMIN2))
                .contains(ControlRecords.ISSUER_POWER_ABSENT);
        // A refusal consumed the marker and wrote nothing else.
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(100));
    }

    @Test
    void everyCommandAfterExitModeIsRefused() {
        Ledger ledger = funded();
        ledger.block(ledger.chain.exitMode());
        assertThat(ledger.ledger.get(AssetPaymentsContract.exitModeKey())).isPresent();
        assertThat(ledger.run(freeze(alice), FREEZER)).contains("EXIT_MODE");
        assertThat(ledger.run(forced(alice, bob, 5), ENFORCER1, ENFORCER2)).contains("EXIT_MODE");
        assertThat(ledger.run(new RotateAdmin(authority(2, ADMIN1, ADMIN2)), ADMIN1, ADMIN2, ADMIN3))
                .contains("EXIT_MODE");
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(100));
        assertThat(ledger.ledger.get(AssetPaymentsContract.frozenKey(USDM_VAULT, alice.accountId()))).isEmpty();
    }

    @Test
    void assetStatusDoesNotAffectIssuerCommands() {
        Ledger ledger = funded();
        ledger.govern(new PaymentsGovernanceV1.AssetHold(USDM_VAULT, PaymentsGovernanceV1.HoldReason.FREEZE));
        assertThat(ledger.run(freeze(alice), FREEZER)).contains("");
        assertThat(ledger.run(forced(alice, bob, 5), ENFORCER1, ENFORCER2)).contains("");
    }

    // ------------------------------------------------------------------ admin and roles (D2)

    @Test
    void theAdminMaySignAnyActionInPlaceOfItsRoleHolder() {
        Ledger ledger = funded();
        assertThat(ledger.run(freeze(alice), ADMIN1, ADMIN3)).contains("");
        assertThat(ledger.run(new UnfreezeAccount(alice.accountId()), ADMIN2, ADMIN3)).contains("");
        assertThat(ledger.run(new PauseTransfers(true, REASON), ADMIN1, ADMIN2)).contains("");
        assertThat(ledger.run(new PauseTransfers(false, REASON), ADMIN1, ADMIN2)).contains("");
        assertThat(ledger.run(forced(alice, bob, 7), ADMIN1, ADMIN2)).contains("");
        // Mixed sets never add up: one admin key and one forced-transfer key are neither threshold.
        writesNothing(ledger, ledger.issuer(forced(alice, bob, 1), ledger.nextCommand(), ADMIN1, ENFORCER1));
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(17));
    }

    @Test
    void setRoleReplacesAHolderAtTheNextCommandAndKeepsTheThresholdRule() {
        Ledger ledger = funded();
        // F25: a 1-of-N forced-transfer holder is refused with a receipt, and nothing changes.
        AssetControlsV1 before = ledger.controls();
        assertThat(ledger.run(new SetRole(Role.FORCED_TRANSFER, Optional.of(authority(1, ENFORCER1, ENFORCER2))),
                ADMIN1, ADMIN2)).contains(ControlRecords.THRESHOLD_TOO_LOW);
        assertThat(ledger.controls()).isEqualTo(before);
        // Replace the freezer; in the same block the old holder's command no longer authenticates.
        Hash32 assign = ledger.nextCommand();
        Hash32 old = ledger.nextCommand();
        Hash32 fresh = ledger.nextCommand();
        ledger.block(ledger.issuer(new SetRole(Role.FREEZER, Optional.of(authority(1, PAUSER))), assign, ADMIN1,
                ADMIN2), ledger.issuer(freeze(alice), old, FREEZER), ledger.issuer(freeze(bob), fresh, PAUSER));
        assertThat(ledger.receipt(USDM_VAULT, assign).orElseThrow().reason()).isEmpty();
        assertThat(ledger.receipt(USDM_VAULT, old)).isEmpty();
        assertThat(ledger.receipt(USDM_VAULT, fresh).orElseThrow().reason()).isEmpty();
        assertThat(ledger.controls().roles().freezer()).contains(authority(1, PAUSER));
        // Removing the holder leaves the role with the admin only.
        assertThat(ledger.run(new SetRole(Role.FREEZER, Optional.empty()), ADMIN2, ADMIN3)).contains("");
        writesNothing(ledger, ledger.issuer(freeze(carol), ledger.nextCommand(), PAUSER));
        assertThat(ledger.run(freeze(carol), ADMIN2, ADMIN3)).contains("");
    }

    @Test
    void rotateAdminNeedsBothAdminsAndRetiresTheOldKeys() {
        Ledger ledger = funded();
        TestWallet next1 = TestWallet.of(0x61);
        TestWallet next2 = TestWallet.of(0x62);
        AssetControlsV1.Authority next = authority(2, next1, next2);
        // Only the old admin's signatures, or only the new admin's: nothing.
        writesNothing(ledger, ledger.issuer(new RotateAdmin(next), ledger.nextCommand(), ADMIN1, ADMIN2));
        writesNothing(ledger, ledger.issuer(new RotateAdmin(next), ledger.nextCommand(), next1, next2));
        // The old admin's threshold and only part of the new one's: nothing.
        writesNothing(ledger, ledger.issuer(new RotateAdmin(next), ledger.nextCommand(), ADMIN1, ADMIN2, next1));
        // F25: rotating to a 1-of-N admin while FORCED_TRANSFER is set is refused with a receipt.
        assertThat(ledger.run(new RotateAdmin(authority(1, next1, next2)), ADMIN1, ADMIN2, next1))
                .contains(ControlRecords.THRESHOLD_TOO_LOW);
        assertThat(ledger.run(new RotateAdmin(next), ADMIN1, ADMIN3, next1, next2)).contains("");
        assertThat(ledger.controls().admin()).isEqualTo(next);
        // A key valid only before the rotation authenticates nothing; the new admin does.
        writesNothing(ledger, ledger.issuer(new SetRole(Role.PAUSER, Optional.empty()), ledger.nextCommand(),
                ADMIN1, ADMIN2));
        writesNothing(ledger, ledger.issuer(forced(alice, bob, 1), ledger.nextCommand(), ADMIN1, ADMIN2));
        assertThat(ledger.run(new SetRole(Role.PAUSER, Optional.empty()), next1, next2)).contains("");
        // The roles were not touched by the rotation.
        assertThat(ledger.run(freeze(alice), FREEZER)).contains("");
    }

    @Test
    void governanceCannotSetTheAdminARoleThePolicyOrAPower() {
        Ledger ledger = funded();
        // Relax only clears: clearing a clear bit changes nothing, and no action sets one.
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT, AssetControlsV1.PAUSE));
        PaymentsGovernanceV1.DecisionV1 again = ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(
                USDM_VAULT, AssetControlsV1.PAUSE));
        assertThat(again.reason()).isEqualTo("NO_CHANGE");
        PaymentsGovernanceV1.DecisionV1 uncontrolled = ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(
                EURC_VAULT, AssetControlsV1.FREEZE));
        assertThat(uncontrolled.reason()).isEqualTo("NO_CONTROLS");
        assertThat(ledger.controls().admin()).isEqualTo(authority(2, ADMIN1, ADMIN2, ADMIN3));
        assertThat(ledger.controls().roles().freezer()).contains(authority(1, FREEZER));
        // The governance codec has no action beyond 9 and none that names an authority.
        byte[] unknown = new byte[] {(byte) 0x83, 0x01, 0x00, (byte) 0x81, 0x0a};
        assertThatThrownBy(() -> PaymentsGovernanceV1.Command.decode(unknown))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ forced transfer (D5, I61)

    @Test
    void aForcedTransferMovesAvailableBalanceAndWritesItsRecord() {
        Ledger ledger = funded();
        AssetAccounts.VaultCounters before = ledger.ledger.counters(USDM_VAULT);
        Hash32 id = ledger.nextCommand();
        ledger.block(ledger.issuer(forced(alice, bob, 30), id, ENFORCER1, ENFORCER2));
        assertThat(ledger.receipt(USDM_VAULT, id).orElseThrow().outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(ledger.usdmBalance(alice)).isEqualTo(BigInteger.valueOf(70));
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(40));
        // The destination leaf carries its own owner key; the min-ADA credits stay where they were.
        assertThat(ledger.ledger.leaf(USDM_VAULT, bob).orElseThrow().holderKeyHash()).isEqualTo(bob.keyHash());
        assertThat(ledger.ledger.minAda(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(2_000_000));
        // I61: the asset's total liabilities and reserved amounts are unchanged.
        assertThat(ledger.ledger.counters(USDM_VAULT)).isEqualTo(before);
        ForcedTransferRecordV1 record = ledger.ledger.get(AssetPaymentsContract.forcedTransferKey(0))
                .map(ForcedTransferRecordV1::decode).orElseThrow();
        assertThat(record).isEqualTo(new ForcedTransferRecordV1(USDM_VAULT, id, alice.accountId(), bob.accountId(),
                BigInteger.valueOf(30), REASON, ledger.ledger.height));
        assertThat(ledger.ledger.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0])).contains(1L);
        // No prior freeze is required, and a frozen source can be moved too.
        assertThat(ledger.run(freeze(alice), FREEZER)).contains("");
        assertThat(ledger.run(forced(alice, bob, 10), ENFORCER1, ENFORCER2)).contains("");
        ledger.ledger.checkInvariants();
    }

    @Test
    void aForcedTransferIsRefusedForEachOfItsChecks() {
        Ledger ledger = funded();
        ledger.register(carol);
        TestWallet unregistered = TestWallet.of(0x7a);
        // alice reserves 60 of her 100 in a withdrawal: only 40 is available.
        assertThat(ledger.intent(alice, ledger.withdraw(alice, USDM_VAULT, ControlsFixture.smartWallet(alice), 60,
                1_000_000))).isEmpty();
        AssetAccounts.VaultCounters reserved = ledger.ledger.counters(USDM_VAULT);
        assertThat(reserved.reserved()).isEqualTo(BigInteger.valueOf(60));
        assertThat(ledger.run(forced(alice, bob, 41), ENFORCER1, ENFORCER2)).contains("INSUFFICIENT_BALANCE");
        assertThat(ledger.run(forced(alice, alice, 1), ENFORCER1, ENFORCER2)).contains("SELF_TRANSFER");
        assertThat(ledger.run(forced(alice, unregistered, 1), ENFORCER1, ENFORCER2)).contains("UNKNOWN_RECIPIENT");
        assertThat(ledger.run(forced(unregistered, alice, 1), ENFORCER1, ENFORCER2)).contains("UNKNOWN_ACCOUNT");
        assertThat(ledger.run(forced(alice, bob, 0), ENFORCER1, ENFORCER2)).contains("BAD_AMOUNT");
        assertThat(ledger.run(freeze(bob), FREEZER)).contains("");
        assertThat(ledger.run(forced(alice, bob, 1), ENFORCER1, ENFORCER2)).contains(ControlRecords.RECIPIENT_FROZEN);
        PaymentsGovernanceV1.DecisionV1 hold = ledger.govern(new PaymentsGovernanceV1.AccountHold(carol.accountId(),
                REASON));
        assertThat(hold.outcome()).isEqualTo(PaymentsGovernanceV1.Outcome.APPLIED);
        assertThat(ledger.run(forced(alice, carol, 1), ENFORCER1, ENFORCER2)).contains(ControlRecords.RECIPIENT_HELD);
        // Exactly the available 40 moves; the reserved 60 is never touched.
        assertThat(ledger.run(new UnfreezeAccount(bob.accountId()), FREEZER)).contains("");
        assertThat(ledger.run(forced(alice, bob, 40), ENFORCER1, ENFORCER2)).contains("");
        assertThat(ledger.usdmBalance(alice)).isZero();
        assertThat(ledger.ledger.counters(USDM_VAULT).reserved()).isEqualTo(reserved.reserved());
        assertThat(ledger.ledger.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0])).contains(1L);
        ledger.ledger.checkInvariants();
    }

    @Test
    void aForcedTransferIntoABalanceAtTheU64MaximumIsRefused() {
        Ledger ledger = new Ledger();
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 5), ledger.usdm(bob, Long.MAX_VALUE), ledger.usdm(bob, Long.MAX_VALUE));
        assertThat(ledger.usdmBalance(bob)).isEqualTo(Quantities.MAX_U64.subtract(BigInteger.ONE));
        assertThat(ledger.run(forced(alice, bob, 2), ENFORCER1, ENFORCER2)).contains("BALANCE_OVERFLOW");
        assertThat(ledger.run(forced(alice, bob, 1), ENFORCER1, ENFORCER2)).contains("");
        assertThat(ledger.usdmBalance(bob)).isEqualTo(Quantities.MAX_U64);
    }

    @Test
    void aForcedTransferIsAllowedDuringAnIssuerPause() {
        Ledger ledger = funded();
        assertThat(ledger.run(new PauseTransfers(true, REASON), PAUSER)).contains("");
        assertThat(ledger.intent(alice, ledger.transfer(alice, PaymentsHarness.USDM, bob, 1)))
                .isEqualTo(ControlRecords.ASSET_PAUSED_BY_ISSUER);
        assertThat(ledger.run(forced(alice, bob, 5), ENFORCER1, ENFORCER2)).contains("");
        assertThat(ledger.usdmBalance(bob)).isEqualTo(BigInteger.valueOf(15));
    }
}
