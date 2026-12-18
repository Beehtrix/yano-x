package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Withdrawal;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeCredential;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeRegistration;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.VetoableEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.rollback.RollbackCapableStore;
import org.yanoproject.api.utxo.UtxoReadView;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.runtime.appchain.AnchorConfirmations;
import org.yanoproject.x.framework.runtime.appchain.AppChainEngine;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.metaPutBytes;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.signer;

/**
 * ADR-059 framework additions on the script anchor, against a fake L1 UTxO view:
 * <ul>
 *   <li>6: co-sign body hardening (cross-protocol bodies, unknown inputs, the member's own
 *       key, mint/certificate/withdrawal);</li>
 *   <li>5: anchor v2 advances bound to the validity window, pure heartbeats, and the
 *       member-side v2 rules;</li>
 *   <li>3: a pinned identity that is never adopted from a sign request;</li>
 *   <li>4 (anchor side): a committed pending membership as the anchor's next set, co-signed
 *       by the anchor datum's members.</li>
 * </ul>
 */
class ScriptAnchorProfileTest {

    private static final Logger log = LoggerFactory.getLogger(ScriptAnchorProfileTest.class);
    private static final String CHAIN_ID = "profile-chain";
    private static final byte[] L1_TIP_HASH = fill(32, 0x55);
    private static final long ZERO_TIME_MS = 1_700_000_000_000L;
    private static final AnchorProfileSettings.SlotTime SLOT_TIME =
            new AnchorProfileSettings.SlotTime(0, ZERO_TIME_MS, 1_000);
    private static final AnchorProfileSettings V2 =
            new AnchorProfileSettings(2, 600_000, SLOT_TIME, null);
    private static final ProtocolParams DEVNET_PARAMS = loadDevnetParams();
    private static final Network NETWORK = new Network(0, 42);

    @TempDir
    Path tempDir;

    private final List<byte[]> submitted = new ArrayList<>();
    /** Leader submissions fail while set (a failed round); every attempt is counted. */
    private final AtomicBoolean failSubmit = new AtomicBoolean();
    private final AtomicInteger submitAttempts = new AtomicInteger();
    /** While set, the leader's submit reaches L1 but reports a failure. */
    private final AtomicBoolean acceptThenFail = new AtomicBoolean();
    /** While set, sign requests reach no member (the co-sign round times out). */
    private final AtomicBoolean dropSignRequests = new AtomicBoolean();
    private final long[] tip = {5};
    private final AtomicLong l1Slot = new AtomicLong(500);
    private final AddressedUtxoState utxoState = new AddressedUtxoState();
    /** While cleared, the services see no L1 view (the supplier returns null). */
    private final AtomicBoolean l1Readable = new AtomicBoolean(true);

    private final List<AppLedgerStore> ledgers = new ArrayList<>();
    private final AppMessageSigner leaderSigner = signer("11".repeat(32));
    private final AppMessageSigner followerSigner = signer("22".repeat(32));
    private final AppMessageSigner newcomerSigner = signer("33".repeat(32));
    private Set<String> members;
    private String wallet;

    @BeforeEach
    void setUp() {
        members = Set.of(leaderSigner.publicKeyHex().toLowerCase(), followerSigner.publicKeyHex().toLowerCase());
    }

    @AfterEach
    void tearDown() {
        ledgers.forEach(AppLedgerStore::close);
    }

    // =================================================================== addition 6

    @Test
    void followerRefusesCrossProtocolAndUnsafeBodies() throws Exception {
        Pair pair = pair(AnchorProfileSettings.defaults(), false, () -> Optional.empty());
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService probe = probe(AnchorProfileSettings.defaults(), false, Optional::empty,
                followerSigner, witnesses);

        // The honest body is accepted and witnessed.
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(1);

        // A body spending the anchor plus another script input (cross-protocol capture).
        String otherScript = AddressProvider.getEntAddress(Credential.fromScript(fill(28, 0x77)), NETWORK)
                .getAddress();
        utxoState.put(otherScript, List.of(new Utxo(new Outpoint("ab".repeat(32), 0), otherScript,
                BigInteger.valueOf(5_000_000), List.of(), null, null, null, null, false, 50, 0, null)));
        assertRefused(probe, witnesses, fixture, body -> body.getInputs().add(
                new TransactionInput("ab".repeat(32), 0)));

        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "hazard");

        // An input this node cannot resolve (fail closed), including collateral. Status tells
        // an unresolvable input (a lagging or filtered view) apart from a body hazard.
        assertRefused(probe, witnesses, fixture, body -> body.getInputs().add(
                new TransactionInput("cd".repeat(32), 3)));
        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "unresolvable-input");
        assertThat((String) probe.status().get("lastCosignRefusal")).contains("cd".repeat(32) + "#3");
        assertThat((String) probe.status().get("lastError")).startsWith("Co-sign refused: unresolvable input");
        assertRefused(probe, witnesses, fixture, body -> body.setCollateral(new ArrayList<>(List.of(
                new TransactionInput("cd".repeat(32), 4)))));

        // An input locked by the member's own key: its witness would authorize that spend.
        String ownAddress = AddressProvider.getEntAddress(
                Credential.fromKey(Blake2bUtil.blake2bHash224(followerSigner.publicKey())), NETWORK).getAddress();
        utxoState.put(ownAddress, List.of(new Utxo(new Outpoint("ef".repeat(32), 1), ownAddress,
                BigInteger.valueOf(9_000_000), List.of(), null, null, null, null, false, 50, 0, null)));
        assertRefused(probe, witnesses, fixture, body -> body.getInputs().add(
                new TransactionInput("ef".repeat(32), 1)));

        // Mint, certificate and withdrawal.
        assertRefused(probe, witnesses, fixture, body -> body.setMint(new ArrayList<>(List.of(
                MultiAsset.builder().policyId("aa".repeat(28)).assets(new ArrayList<>(List.of(
                        Asset.builder().name("0x01").value(BigInteger.ONE).build()))).build()))));
        assertRefused(probe, witnesses, fixture, body -> body.setCerts(new ArrayList<>(List.of(
                new StakeRegistration(StakeCredential.fromKeyHash(fill(28, 0x01)))))));
        assertRefused(probe, witnesses, fixture, body -> body.setWithdrawals(new ArrayList<>(List.of(
                new Withdrawal(AddressProvider.getRewardAddress(Credential.fromKey(fill(28, 0x02)), NETWORK)
                        .getAddress(), BigInteger.ONE)))));
        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "hazard");
        assertThat((String) probe.status().get("lastError")).startsWith("Co-sign refused: body hazard");

        // The honest body is still accepted afterwards, which clears the stale refusal.
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(2);
        assertThat(probe.status()).doesNotContainKeys("lastCosignRefusalKind", "lastCosignRefusal", "lastError");
    }


    /** Review P2-1: a filtered UTxO store is checked at startup and surfaced in status. */
    @Test
    void filteredUtxoViewFailsWhereCertainAndWarnsWhereNot() throws Exception {
        Pair pair = pair(AnchorProfileSettings.defaults(), false, () -> Optional.empty());
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        String scriptCredential = fixture.scriptHash();

        // Unfiltered (default, or enabled with no lists): nothing to report.
        pair.leader().checkUtxoViewFilter(L1UtxoViewFilter.fromGlobals(Map.of()));
        pair.leader().checkUtxoViewFilter(L1UtxoViewFilter.fromGlobals(Map.of(L1UtxoViewFilter.ENABLED, "true")));
        assertThat(pair.leader().status()).doesNotContainKey("utxoViewFiltered");

        // The leader's own wallet filtered out: certain misconfiguration, startup fails.
        L1UtxoViewFilter scriptOnly = L1UtxoViewFilter.fromGlobals(Map.of(L1UtxoViewFilter.ENABLED, "true",
                L1UtxoViewFilter.PAYMENT_CREDENTIALS, scriptCredential));
        assertThatThrownBy(() -> pair.leader().checkUtxoViewFilter(scriptOnly))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("anchor wallet")
                .hasMessageContaining(L1UtxoViewFilter.ADDRESSES);
        // The known anchor script address filtered out: startup fails on any member that
        // holds the identity.
        L1UtxoViewFilter walletOnly = L1UtxoViewFilter.fromGlobals(Map.of(L1UtxoViewFilter.ENABLED, "true",
                L1UtxoViewFilter.ADDRESSES, List.of(wallet)));
        assertThatThrownBy(() -> pair.leader().checkUtxoViewFilter(walletOnly))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("anchor script address");

        // A filtered follower that cannot resolve the leader's fee input refuses, and says why.
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService probe = probe(AnchorProfileSettings.defaults(), false, Optional::empty,
                followerSigner, witnesses);
        probe.checkUtxoViewFilter(L1UtxoViewFilter.fromGlobals(Map.of(L1UtxoViewFilter.ENABLED, "true",
                L1UtxoViewFilter.ADDRESSES, fixture.scriptAddress())));
        assertRefused(probe, witnesses, fixture, body -> body.getInputs().add(
                new TransactionInput("cd".repeat(32), 3)));
        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "unresolvable-input");
        assertThat((String) probe.status().get("lastCosignRefusal")).contains(L1UtxoViewFilter.ENABLED);

        // Both admitted: the leader starts, with a prominent warning in status. A follower
        // (which cannot know the leader's wallet) gets the same warning once the chain is
        // known to anchor with a script, and none before (a metadata or unanchored chain).
        L1UtxoViewFilter both = L1UtxoViewFilter.fromGlobals(Map.of(L1UtxoViewFilter.ENABLED, "true",
                L1UtxoViewFilter.ADDRESSES, wallet + ", " + fixture.scriptAddress()));
        pair.leader().checkUtxoViewFilter(both);
        pair.follower().checkUtxoViewFilter(both);
        assertThat(pair.leader().status()).containsEntry("utxoViewFiltered", true);
        assertThat((String) pair.leader().status().get("utxoViewWarning")).contains("leader's wallet");
        assertThat(pair.follower().status()).doesNotContainKey("utxoViewWarning");
        utxoState.put(fixture.scriptAddress(), List.of(anchorUtxo(fixture.advanceHash(),
                fixture.advanceOutIndex(), fixture.advanceOut(), fixture.policy(), 200)));
        pair.leader().onL1Block(200, l1Hash(200), List.of(fixture.advanceHash()));
        assertThat(tickConfirmed(pair.follower())).isNotNull();
        assertThat(pair.follower().status()).containsEntry("utxoViewFiltered", true);
        assertThat((String) pair.follower().status().get("utxoViewWarning")).contains("leader's wallet");

    }

    /** Review P3: switching anchor-profile.version on an existing thread fails with its cause. */
    @Test
    void persistedIdentityFromAnotherValidatorVersionFailsStartup() throws Exception {
        Pair pair = pair(AnchorProfileSettings.defaults(), false, Optional::empty);
        bootstrapAndAdvance(pair, 9);
        pair.leader().verifyPersistedScriptHash();
        pair.follower().verifyPersistedScriptHash();

        ScriptAnchorService switched = service(true, pair.leaderLedger(), leaderSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), V2), (topic, body) -> { });
        switched.wireAnchorProfile(V2);
        assertThatThrownBy(switched::verifyPersistedScriptHash)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("anchor-profile.version=2")
                .hasMessageContaining("different validator");
        // No identity yet: nothing to compare.
        ScriptAnchorService fresh = service(true, ledger("fresh"), leaderSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), V2), (topic, body) -> { });
        fresh.verifyPersistedScriptHash();
    }

    // =================================================================== addition 5

    @Test
    void v2AdvanceBindsUpdatedAtToTheValidityUpperBoundAndHeartbeatsKeepTheAnchorFresh() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);

        AnchorDatumCodec.AnchorDatum genesis = AnchorDatumCodec.decode(
                fixture.bootstrapOut().getInlineDatum().serializeToBytes());
        assertThat(genesis.version()).isEqualTo(2);
        assertThat(genesis.updatedAtMs()).isEqualTo(ZERO_TIME_MS + 500_000);

        TransactionBody body = fixture.advance().getBody();
        assertThat(body.getValidityStartInterval()).isEqualTo(500);
        assertThat(body.getTtl()).isEqualTo(1_100); // 600 000 ms window at 1 s slots
        AnchorDatumCodec.AnchorDatum advanced = AnchorDatumCodec.decode(
                fixture.advanceOut().getInlineDatum().serializeToBytes());
        assertThat(advanced.version()).isEqualTo(2);
        assertThat(advanced.height()).isEqualTo(9);
        assertThat(advanced.updatedAtMs()).isEqualTo(ZERO_TIME_MS + 1_100_000);
        assertThat(fixture.advance().getWitnessSet().getVkeyWitnesses()).hasSize(3);

        // L1 confirms the advance; the follower observes it.
        String advanceHash = fixture.advanceHash();
        Utxo advancedUtxo = anchorUtxo(advanceHash, fixture.advanceOutIndex(), fixture.advanceOut(),
                fixture.policy(), 200);
        utxoState.put(fixture.scriptAddress(), List.of(advancedUtxo));
        pair.leader().onL1Block(200, l1Hash(200), List.of(advanceHash));
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(9);
        assertThat(tickConfirmed(pair.follower())).isNotNull();
        assertThat(pair.follower().status()).containsEntry("anchorVersion", 2)
                .containsEntry("anchorUpdatedAtMs", advanced.updatedAtMs());

        // No new blocks and the anchor is fresh: no heartbeat.
        TransactionOutput change = outputTo(fixture.advance(), wallet);
        utxoState.put(wallet, List.of(walletUtxo(advanceHash,
                fixture.advance().getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        AtomicLong now = new AtomicLong(advanced.updatedAtMs() + 59 * 60_000L);
        pair.leader().setWallClock(now::get);
        pair.leader().tick();
        assertThat(submitted).hasSize(2);

        // max-interval-minutes (60) elapsed: the leader sends a pure heartbeat.
        now.set(advanced.updatedAtMs() + 61 * 60_000L);
        l1Slot.set(4_000);
        pair.leader().tick();
        assertThat(submitted).hasSize(3);
        Transaction heartbeat = Transaction.deserialize(submitted.get(2));
        TransactionOutput heartbeatOut = outputTo(heartbeat, fixture.scriptAddress());
        AnchorDatumCodec.AnchorDatum beat = AnchorDatumCodec.decode(heartbeatOut.getInlineDatum().serializeToBytes());
        assertThat(beat.height()).isEqualTo(9);
        assertThat(beat.blockHash()).isEqualTo(advanced.blockHash());
        assertThat(beat.stateRoot()).isEqualTo(advanced.stateRoot());
        assertThat(beat.memberKeys()).hasSize(2);
        assertThat(beat.updatedAtMs()).isEqualTo(ZERO_TIME_MS + 4_600_000);
        assertThat(heartbeat.getBody().getTtl()).isEqualTo(4_600);
        assertThat(heartbeat.getWitnessSet().getVkeyWitnesses()).hasSize(3); // follower co-signed

        // Member-side heartbeat rules, against the confirmed advance (height 9).
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService probe = probe(V2, false, Optional::empty, followerSigner, witnesses);
        Fixture beatFixture = new Fixture(fixture.bootstrap(), fixture.bootstrapOut(), fixture.bootstrapHash(),
                fixture.scriptAddress(), fixture.policy(), fixture.scriptHash(), heartbeat, heartbeatOut,
                heartbeat.getBody().getOutputs().indexOf(heartbeatOut), txHash(submitted.get(2)));
        deliverRequest(probe, heartbeat.getBody(), beatFixture);
        assertThat(witnesses).hasValue(1);
        // Not newer than the anchored updatedAtMs (time rules hold: ub = 1100).
        assertRefused(probe, witnesses, beatFixture, stale -> {
            stale.setValidityStartInterval(500);
            stale.setTtl(1_100);
            outputTo(stale, fixture.scriptAddress()).setInlineDatum(AnchorDatumCodec.encode(
                    beat.withUpdatedAtMs(advanced.updatedAtMs())));
        });
        // Same height but a different member threshold: not a pure heartbeat.
        assertRefused(probe, witnesses, beatFixture, reshaped -> outputTo(reshaped, fixture.scriptAddress())
                .setInlineDatum(AnchorDatumCodec.encode(new AnchorDatumCodec.AnchorDatum(2, beat.chainId(),
                        beat.chainGenesisId(), beat.applicationId(), beat.commitmentProfileId(),
                        beat.formatFingerprint(), beat.height(), beat.blockHash(), beat.stateRoot(),
                        beat.memberKeys(), 1, beat.updatedAtMs()))));
        // Review M4-F2: a heartbeat whose window opens a week after the member's L1 tip
        // (4 000) is not co-signed, so it cannot be stockpiled to refresh the anchor later.
        long weekAhead = 4_000 + 7 * 86_400;
        deliverRequest(probe, window(beatFixture, weekAhead, weekAhead + 600), beatFixture);
        assertTipBound(probe, witnesses, 1, "after my L1 tip");

        // The heartbeat is journaled without an anchored-range event, on both nodes.
        String heartbeatHash = txHash(submitted.get(2));
        List<AnchorService.ConfirmedAnchor> events = new ArrayList<>();
        pair.leader().setConfirmationListener(events::add);
        pair.leader().onL1Block(300, l1Hash(300), List.of(heartbeatHash));
        assertThat(events).isEmpty();
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(9);
        assertThat(pair.leader().status()).containsEntry("lastAnchorTx", heartbeatHash);
        utxoState.put(fixture.scriptAddress(), List.of(anchorUtxo(heartbeatHash,
                heartbeat.getBody().getOutputs().indexOf(heartbeatOut), heartbeatOut, fixture.policy(), 300)));
        assertThat(tickConfirmed(pair.follower())).isNull();
        assertThat(pair.follower().status()).containsEntry("lastAnchorTx", heartbeatHash);
        assertThat(AnchorConfirmations.decode(
                pair.followerLedger().metaBytes(AnchorConfirmations.META_KEY)))
                .extracting(AnchorConfirmations.Confirmation::toHeight).containsExactly(9L, 9L);
        // A rollback of the heartbeat restores the advance as the frontier.
        pair.follower().onL1Rollback(250);
        assertThat(pair.follower().lastAnchoredHeight()).isEqualTo(9);
        assertThat(pair.follower().status()).containsEntry("lastAnchorTx", advanceHash);
    }

    /**
     * Review P2-4: the v2 time trigger runs from the anchor's updatedAtMs, not from the last
     * round start, so pending blocks below every-blocks and a failed round never let the
     * anchor go stale for another full interval.
     */
    @Test
    void v2TimeTriggerFollowsTheAnchorAgeThroughFailedRounds() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        AnchorDatumCodec.AnchorDatum advanced = AnchorDatumCodec.decode(
                fixture.advanceOut().getInlineDatum().serializeToBytes());
        utxoState.put(fixture.scriptAddress(), List.of(anchorUtxo(fixture.advanceHash(),
                fixture.advanceOutIndex(), fixture.advanceOut(), fixture.policy(), 200)));
        pair.leader().onL1Block(200, l1Hash(200), List.of(fixture.advanceHash()));
        TransactionOutput change = outputTo(fixture.advance(), wallet);
        utxoState.put(wallet, List.of(walletUtxo(fixture.advanceHash(),
                fixture.advance().getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(9);
        // The confirmation journal is not L1-stable before slot 200; it is at 200.
        assertThat(AnchorService.stableAnchorAbsenceReason(pair.leaderLedger(), 150))
                .contains("l1.stability-depth deep");
        assertThat(AnchorService.stableAnchorAbsenceReason(pair.leaderLedger(), 200)).isNull();

        // Three pending blocks (below every-blocks 10) and a fresh anchor: no round.
        tip[0] = 12;
        AtomicLong now = new AtomicLong(advanced.updatedAtMs() + 30 * 60_000L);
        pair.leader().setWallClock(now::get);
        int attempts = submitAttempts.get();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts);

        // The anchor is max-interval old: a round starts at once (the last round START was
        // moments ago, which under the v1 rule would hold it back a full interval).
        now.set(advanced.updatedAtMs() + 61 * 60_000L);
        l1Slot.set(4_000);
        failSubmit.set(true);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
        assertThat(pair.leader().status()).containsKey("lastError");

        // The round failed; the anchor is still stale, so the very next tick retries.
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 2);

        failSubmit.set(false);
        pair.leader().tick();
        assertThat(submitted).hasSize(3);
        AnchorDatumCodec.AnchorDatum next = AnchorDatumCodec.decode(outputTo(
                Transaction.deserialize(submitted.get(2)), fixture.scriptAddress()).getInlineDatum().serializeToBytes());
        assertThat(next.height()).isEqualTo(12);
        assertThat(next.updatedAtMs()).isEqualTo(ZERO_TIME_MS + 4_600_000);
    }

    /**
     * A first advance that the submit path rejects is retried by the next tick once the backoff has passed, against
     * the current tip, without waiting for every-blocks or the anchor age.
     */
    @Test
    void retriesRejectedFirstAdvanceOnNextTick() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        AtomicLong rounds = pinClocks(pair, boot);

        // tip 1 is below every-blocks (10); the first advance is due at once and is rejected.
        tip[0] = 1;
        failSubmit.set(true);
        int attempts = submitAttempts.get();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
        assertThat(pair.leader().status()).containsKey("lastError");

        // tip 6: still below every-blocks and the anchor is fresh; the retry waits for the backoff.
        failSubmit.set(false);
        tip[0] = 6;
        pair.leader().tick();
        rounds.addAndGet(29_000);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);

        // Backoff passed: the same leader retries against the current tip.
        rounds.addAndGet(1_001);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 2);
        assertThat(submitted).hasSize(2);
        Transaction advance = Transaction.deserialize(submitted.get(1));
        TransactionOutput advanceOut = outputTo(advance, boot.scriptAddress());
        assertThat(AnchorDatumCodec.decode(advanceOut.getInlineDatum().serializeToBytes()).height()).isEqualTo(6);

        // Once that advance confirms, the retry is spent: one new block starts no round.
        String advanceHash = txHash(submitted.get(1));
        utxoState.put(boot.scriptAddress(), List.of(anchorUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(advanceOut), advanceOut, boot.policy(), 200)));
        TransactionOutput change = outputTo(advance, wallet);
        utxoState.put(wallet, List.of(walletUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        pair.leader().onL1Block(200, l1Hash(200), List.of(advanceHash));
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(6);
        tip[0] = 7;
        rounds.addAndGet(120_000);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 2);
    }

    /** The same retry applies when a co-sign round times out below the threshold. */
    @Test
    void retriesAfterACosignRoundTimesOutBelowThreshold() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        AtomicLong rounds = pinClocks(pair, boot);

        tip[0] = 1;
        dropSignRequests.set(true);
        int attempts = submitAttempts.get();
        pair.leader().tick(); // round starts; the follower never sees it
        rounds.addAndGet(30_001);
        pair.leader().tick(); // times out with 1/2 signatures
        assertThat(pair.leader().status().get("lastError")).asString().contains("below threshold");
        assertThat(submitAttempts.get()).isEqualTo(attempts);

        dropSignRequests.set(false);
        tip[0] = 6;
        rounds.addAndGet(29_000);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts);

        rounds.addAndGet(1_001);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
        assertThat(AnchorDatumCodec.decode(outputTo(Transaction.deserialize(submitted.get(1)), boot.scriptAddress())
                .getInlineDatum().serializeToBytes()).height()).isEqualTo(6);
    }

    /**
     * A round that times out at 2/3 witnesses retries with the responsive pair; when that retry's submit is rejected,
     * the next round still follows after the backoff.
     */
    @Test
    void aTimedOutRoundWhoseSubsetSubmitFailsIsRetriedAfterTheBackoff() throws Exception {
        String absent = newcomerSigner.publicKeyHex().toLowerCase();
        members = Set.of(leaderSigner.publicKeyHex().toLowerCase(), followerSigner.publicKeyHex().toLowerCase(),
                absent);
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        assertThat(AnchorDatumCodec.decode(boot.bootstrapOut().getInlineDatum().serializeToBytes()).memberKeys())
                .hasSize(3);
        AtomicLong rounds = pinClocks(pair, boot);

        tip[0] = 1;
        int attempts = submitAttempts.get();
        pair.leader().tick(); // 2/3 witnesses; the third member never answers
        assertThat(submitAttempts.get()).isEqualTo(attempts);

        failSubmit.set(true);
        rounds.addAndGet(30_001);
        pair.leader().tick(); // timeout: the responsive pair co-signs at once; its submit is rejected
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);

        failSubmit.set(false);
        tip[0] = 6;
        rounds.addAndGet(29_000);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);

        rounds.addAndGet(1_001);
        pair.leader().tick(); // a fresh round with all three members
        rounds.addAndGet(30_001);
        pair.leader().tick(); // times out again; the pair submits
        assertThat(submitAttempts.get()).isEqualTo(attempts + 2);
        Transaction advance = Transaction.deserialize(submitted.get(1));
        assertThat(AnchorDatumCodec.decode(outputTo(advance, boot.scriptAddress()).getInlineDatum()
                .serializeToBytes()).height()).isEqualTo(6);
        assertThat(advance.getBody().getRequiredSigners()).hasSize(2);
    }

    /** A failure that persists starts at most one round per backoff. */
    @Test
    void aPersistentFailureRetriesAtMostOncePerBackoff() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        AtomicLong rounds = pinClocks(pair, boot);

        tip[0] = 1;
        failSubmit.set(true);
        int attempts = submitAttempts.get();
        pair.leader().tick();
        for (int retry = 1; retry <= 3; retry++) {
            pair.leader().tick();
            rounds.addAndGet(29_000);
            pair.leader().tick();
            assertThat(submitAttempts.get()).isEqualTo(attempts + retry);
            rounds.addAndGet(1_001);
            pair.leader().tick();
            assertThat(submitAttempts.get()).isEqualTo(attempts + retry + 1);
        }
    }

    /**
     * Once the anchor moves by any route (here a submit whose outcome was lost but which reached L1), no retry is
     * owed, even when the tip is already past it: a block below every-blocks starts no round.
     */
    @Test
    void noRetryIsOwedOnceTheAnchorMoves() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        AtomicLong rounds = pinClocks(pair, boot);

        tip[0] = 1;
        acceptThenFail.set(true);
        int attempts = submitAttempts.get();
        pair.leader().tick();
        acceptThenFail.set(false);
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
        assertThat(submitted).hasSize(2);

        // The lost submission confirms on L1; the leader reconciles its frontier from the thread output.
        Transaction advance = Transaction.deserialize(submitted.get(1));
        TransactionOutput advanceOut = outputTo(advance, boot.scriptAddress());
        String advanceHash = txHash(submitted.get(1));
        utxoState.put(boot.scriptAddress(), List.of(anchorUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(advanceOut), advanceOut, boot.policy(), 200)));
        TransactionOutput change = outputTo(advance, wallet);
        utxoState.put(wallet, List.of(walletUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        tip[0] = 2; // the tip is already past the anchor when the leader next looks
        pair.leader().onL1Block(200, l1Hash(200), List.of(advanceHash));
        pair.leader().tick();
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(1);

        rounds.addAndGet(60_000);
        pair.leader().tick();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
    }

    /** A heartbeat moves the anchor without changing its height; a retry armed before it is dropped too. */
    @Test
    void noRetryIsOwedOnceAHeartbeatMovesTheAnchor() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        AnchorDatumCodec.AnchorDatum advanced = AnchorDatumCodec.decode(
                fixture.advanceOut().getInlineDatum().serializeToBytes());
        utxoState.put(fixture.scriptAddress(), List.of(anchorUtxo(fixture.advanceHash(),
                fixture.advanceOutIndex(), fixture.advanceOut(), fixture.policy(), 200)));
        pair.leader().onL1Block(200, l1Hash(200), List.of(fixture.advanceHash()));
        TransactionOutput change = outputTo(fixture.advance(), wallet);
        utxoState.put(wallet, List.of(walletUtxo(fixture.advanceHash(),
                fixture.advance().getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(9);
        AtomicLong rounds = new AtomicLong(1_000_000);
        pair.leader().setRoundClock(rounds::get);

        // The anchor is max-interval old on an idle chain: a heartbeat reaches L1 but its submit reports a failure.
        pair.leader().setWallClock(() -> advanced.updatedAtMs() + 61 * 60_000L);
        l1Slot.set(4_000);
        acceptThenFail.set(true);
        int attempts = submitAttempts.get();
        pair.leader().tick();
        acceptThenFail.set(false);
        assertThat(submitted).hasSize(3);
        Transaction heartbeat = Transaction.deserialize(submitted.get(2));
        TransactionOutput heartbeatOut = outputTo(heartbeat, fixture.scriptAddress());
        assertThat(AnchorDatumCodec.decode(heartbeatOut.getInlineDatum().serializeToBytes()).height()).isEqualTo(9);

        // The heartbeat confirms: same height, a fresh anchor.
        String heartbeatHash = txHash(submitted.get(2));
        utxoState.put(fixture.scriptAddress(), List.of(anchorUtxo(heartbeatHash,
                heartbeat.getBody().getOutputs().indexOf(heartbeatOut), heartbeatOut, fixture.policy(), 300)));
        TransactionOutput beatChange = outputTo(heartbeat, wallet);
        utxoState.put(wallet, List.of(walletUtxo(heartbeatHash,
                heartbeat.getBody().getOutputs().indexOf(beatChange), beatChange.getValue().getCoin().longValue())));
        pair.leader().onL1Block(300, l1Hash(300), List.of(heartbeatHash));
        tip[0] = 10;
        pair.leader().tick();
        assertThat(pair.leader().status()).containsEntry("lastAnchorTx", heartbeatHash);

        // One new block, below every-blocks, after the backoff: no round.
        rounds.addAndGet(60_000);
        pair.leader().tick();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
    }

    /**
     * A late confirmation that lands while the replacement round is still collecting witnesses: when that round then
     * times out, the retry is bound to the anchor it was built against, which is no longer the anchor, so none is owed.
     */
    @Test
    void noRetryIsOwedWhenTheAnchorMovedDuringTheFailedRound() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture boot = bootstrap(pair);
        AtomicLong rounds = pinClocks(pair, boot);

        tip[0] = 1;
        int attempts = submitAttempts.get();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
        Transaction advance = Transaction.deserialize(submitted.get(1));
        String advanceHash = txHash(submitted.get(1));

        // Not observed in time: the leader restarts the round, which the follower does not see.
        dropSignRequests.set(true);
        rounds.addAndGet(120_001);
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);

        // The first advance lands late, while the replacement round is still open.
        TransactionOutput advanceOut = outputTo(advance, boot.scriptAddress());
        utxoState.put(boot.scriptAddress(), List.of(anchorUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(advanceOut), advanceOut, boot.policy(), 200)));
        TransactionOutput change = outputTo(advance, wallet);
        utxoState.put(wallet, List.of(walletUtxo(advanceHash,
                advance.getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        tip[0] = 2;
        pair.leader().onL1Block(200, l1Hash(200), List.of(advanceHash));
        pair.leader().tick();
        assertThat(pair.leader().lastAnchoredHeight()).isEqualTo(1);

        // The replacement round times out below threshold.
        rounds.addAndGet(30_001);
        pair.leader().tick();
        assertThat(pair.leader().status().get("lastError")).asString().contains("below threshold");

        // After the backoff, one pending block below every-blocks starts no round.
        dropSignRequests.set(false);
        rounds.addAndGet(30_001);
        pair.leader().tick();
        pair.leader().tick();
        assertThat(submitAttempts.get()).isEqualTo(attempts + 1);
    }

    @Test
    void aLedgerValidationRejectionIsSummarizedAsBoundedRuleNamesOnly() {
        String secret = "token=abc123";
        Throwable rejected = new IllegalStateException("wrapped", new TransactionValidationException(List.of(
                new VetoableEvent.Rejection("OutsideValidityIntervalUTxO", "slot 5 outside [7, 607) " + secret),
                new VetoableEvent.Rejection("Fee Rule\n" + "x".repeat(100), secret),
                new VetoableEvent.Rejection("CollateralRule", secret),
                new VetoableEvent.Rejection("ExtraRule", secret))));
        String summary = ScriptAnchorService.validationRejection(rejected);
        assertThat(summary).startsWith("OutsideValidityIntervalUTxO, Fee?Rule?x").contains("..., CollateralRule")
                .endsWith(", +1 more").doesNotContain(secret).doesNotContain("\n").doesNotContain("ExtraRule");
        assertThat(summary.length()).isLessThan(200);
        assertThat(ScriptAnchorService.validationRejection(new IllegalStateException("submit rejected"))).isNull();
    }

    /** A collected rejection names what it collected, as constructor names only. */
    @Test
    void aCollectedRejectionNamesTheConstructorsItCollected() {
        String secret = "token=abc123";
        Throwable rejected = new TransactionValidationException(List.of(
                new VetoableEvent.Rejection("CollectErrors", "UTXOS.CollectErrors: BadTranslation "
                        + "TimeTranslationPastHorizon ttl 1100 is at or past the forecast horizon (slot 1000) for "
                        + "PlutusV3; NoCostModel PlutusV2; " + secret + "; NoRedeemer spending[0]; Extra x"),
                new VetoableEvent.Rejection("FeeTooSmallUTxO", secret)));
        assertThat(ScriptAnchorService.validationRejection(rejected)).isEqualTo(
                "CollectErrors[TimeTranslationPastHorizon|NoCostModel|?|+2], FeeTooSmallUTxO");

        String overlong = "A" + "b".repeat(60);
        assertThat(ScriptAnchorService.validationRejection(new TransactionValidationException(List.of(
                new VetoableEvent.Rejection("CollectErrors", "BadTranslation " + overlong + " for PlutusV3"))))
        ).isEqualTo("CollectErrors[?]");

        String many = "UTXOS.CollectErrors: " + "NoCostModel PlutusV3; ".repeat(10_000) + "NoRedeemer spending[0]";
        assertThat(ScriptAnchorService.validationRejection(new TransactionValidationException(List.of(
                new VetoableEvent.Rejection("CollectErrors", many))))
        ).isEqualTo("CollectErrors[NoCostModel|NoCostModel|NoCostModel|+9998]");

        String padded = " ".repeat(120) + "NoCostModel PlutusV3; NoRedeemer x; ";
        assertThat(ScriptAnchorService.validationRejection(new TransactionValidationException(List.of(
                new VetoableEvent.Rejection("CollectErrors", padded))))
        ).isEqualTo("CollectErrors[NoCostModel|NoRedeemer]");
    }

    /** Pins the leader's wall clock to the bootstrap datum (the age trigger stays false) and its round clock. */
    private static AtomicLong pinClocks(Pair pair, Fixture boot) {
        long updatedAt = AnchorDatumCodec.decode(boot.bootstrapOut().getInlineDatum().serializeToBytes()).updatedAtMs();
        pair.leader().setWallClock(() -> updatedAt);
        AtomicLong rounds = new AtomicLong(1_000_000);
        pair.leader().setRoundClock(rounds::get);
        return rounds;
    }

    @Test
    void v2MembersRefuseBodiesThatBreakTheTimeOrHeartbeatRules() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService probe = probe(V2, false, Optional::empty, followerSigner, witnesses);

        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(1);

        // updatedAtMs is not the upper bound.
        assertRefused(probe, witnesses, fixture, body -> body.setTtl(1_099));
        // The window is wider than max-window-ms.
        assertRefused(probe, witnesses, fixture, body -> body.setValidityStartInterval(499));
        // No lower bound.
        assertRefused(probe, witnesses, fixture, body -> body.setValidityStartInterval(0));
        // A v1 datum on a v2 chain.
        assertRefused(probe, witnesses, fixture, body -> {
            TransactionOutput out = outputTo(body, fixture.scriptAddress());
            AnchorDatumCodec.AnchorDatum next = AnchorDatumCodec.decode(out.getInlineDatum().serializeToBytes());
            out.setInlineDatum(AnchorDatumCodec.encode(new AnchorDatumCodec.AnchorDatum(1, next.chainId(),
                    next.chainGenesisId(), next.applicationId(), next.commitmentProfileId(),
                    next.formatFingerprint(), next.height(), next.blockHash(), next.stateRoot(),
                    next.memberKeys(), next.threshold())));
        });
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(2);
    }

    /**
     * Review M4-F2: a member bounds the proposed validity window against its own L1 tip, so a
     * leader cannot stockpile co-signed far-future heartbeats (or reuse expired ones).
     */
    @Test
    void v2MembersBoundTheValidityWindowByTheirOwnL1Tip() throws Exception {
        Pair pair = pair(V2, false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9); // window [500, 1100), local tip 500
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService probe = probe(V2, false, Optional::empty, followerSigner, witnesses);

        // A normal window starting at the tip is accepted, as is one starting at the bound.
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(1);
        deliverRequest(probe, window(fixture, 800, 1_100), fixture); // tip + 300 000 ms
        assertThat(witnesses).hasValue(2);

        // A window a week ahead of the member's tip: refused against the tip bound.
        long weekAhead = 500 + 7 * 86_400;
        deliverRequest(probe, window(fixture, weekAhead, weekAhead + 600), fixture);
        assertTipBound(probe, witnesses, 2, "after my L1 tip");
        // Just past the start bound.
        deliverRequest(probe, window(fixture, 801, 1_100), fixture);
        assertTipBound(probe, witnesses, 2, "after my L1 tip");
        // An empty window (ttl == start).
        deliverRequest(probe, window(fixture, 1_100, 1_100), fixture);
        assertHazard(probe, witnesses, 2, "non-empty");

        // The member's tip moved past the window's end: the honest body has expired.
        l1Slot.set(1_100);
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertHazard(probe, witnesses, 2, "already ended");
        // No local L1 tip at all: nothing to bound the window by, so fail closed.
        l1Slot.set(0);
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertTipBound(probe, witnesses, 2, "no local L1 tip");

        // Back at the leader's tip the honest body is accepted again.
        l1Slot.set(500);
        deliverRequest(probe, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(3);
    }

    /** The fixture's advance with validity [startSlot, ttlSlot) and updatedAtMs at the bound. */
    private static TransactionBody window(Fixture fixture, long startSlot, long ttlSlot) throws Exception {
        TransactionBody body = Transaction.deserialize(fixture.advance().serialize()).getBody();
        body.setValidityStartInterval(startSlot);
        body.setTtl(ttlSlot);
        TransactionOutput out = outputTo(body, fixture.scriptAddress());
        AnchorDatumCodec.AnchorDatum datum = AnchorDatumCodec.decode(out.getInlineDatum().serializeToBytes());
        out.setInlineDatum(AnchorDatumCodec.encode(datum.withUpdatedAtMs(SLOT_TIME.toPosixMs(ttlSlot))));
        return body;
    }

    private static void assertTipBound(ScriptAnchorService probe, AtomicInteger witnesses, int expected,
                                       String detail) {
        assertThat(witnesses).hasValue(expected);
        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "l1-tip-bound");
        assertThat((String) probe.status().get("lastCosignRefusal")).contains(detail);
        assertThat((String) probe.status().get("lastError")).contains("L1 view is behind");
    }

    private static void assertHazard(ScriptAnchorService probe, AtomicInteger witnesses, int expected,
                                     String detail) {
        assertThat(witnesses).hasValue(expected);
        assertThat(probe.status()).containsEntry("lastCosignRefusalKind", "hazard");
        assertThat((String) probe.status().get("lastCosignRefusal")).contains(detail);
    }

    @Test
    void v2ProfileNeedsASlotTimeOffThePublicNetworksAndBuiltinV2Artifacts() {
        assertThatThrownBy(() -> AnchorProfileSettings.from(Map.of(AnchorProfileSettings.VERSION, "2"), 42))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(AnchorProfileSettings.SLOT_ZERO);
        assertThat(AnchorProfileSettings.from(Map.of(AnchorProfileSettings.VERSION, "2"),
                AnchorProfileSettings.PREVIEW_MAGIC).slotTime().toPosixMs(10)).isEqualTo(1_666_656_010_000L);
        assertThatThrownBy(() -> AnchorProfileSettings.from(Map.of(AnchorProfileSettings.VERSION, "3"), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnchorProfileSettings.from(Map.of("anchor-profile.unknown", "1"), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnchorProfileSettings.from(Map.of(AnchorProfileSettings.SLOT_ZERO, "1"), 42))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AnchorProfileSettings.from(Map.of(), 42)).isEqualTo(AnchorProfileSettings.defaults());

        AnchorScriptArtifacts v1 = new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults());
        AnchorScriptArtifacts v2 = new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), V2);
        assertThat(v1.version()).isEqualTo(1);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(AnchorScriptArtifacts.scriptHash(v2.validator(fill(28, 1))))
                .isNotEqualTo(AnchorScriptArtifacts.scriptHash(v1.validator(fill(28, 1))));
        ScriptAnchorService mismatched = service(true, ledger("mismatch"), leaderSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults()), (topic, body) -> { });
        assertThatThrownBy(() -> mismatched.wireAnchorProfile(V2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // =================================================================== addition 3

    @Test
    void pinnedIdentityIsInstalledFromConfigurationAndNeverAdoptedFromARequest() throws Exception {
        Pair pair = pair(AnchorProfileSettings.defaults(), false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        byte[] policy = HexUtil.decodeHexString(fixture.policy());
        byte[] scriptHash = HexUtil.decodeHexString(fixture.scriptHash());

        AnchorProfileSettings pinned = pinnedProfile(policy, CHAIN_ID.getBytes(StandardCharsets.UTF_8), scriptHash);
        AtomicInteger witnesses = new AtomicInteger();
        ScriptAnchorService follower = probe(pinned, false, Optional::empty, followerSigner, witnesses);
        follower.installPinnedIdentity();
        assertThat(follower.bootstrapped()).isTrue();
        assertThat(follower.status()).containsEntry("threadPolicyId", fixture.policy())
                .containsEntry("identityCandidatePending", false)
                .containsEntry("identityPinned", true);
        deliverRequest(follower, fixture.advance().getBody(), fixture);
        assertThat(witnesses).hasValue(1);
        // Idempotent across restarts; a rollback never clears a pinned identity.
        follower.installPinnedIdentity();
        follower.onL1Rollback(-1);
        assertThat(follower.bootstrapped()).isTrue();

        // A request for any other identity is refused: no adoption while pinned.
        AnchorProfileSettings otherPolicy = pinnedProfile(fill(28, 0x42),
                CHAIN_ID.getBytes(StandardCharsets.UTF_8), AnchorScriptArtifacts.scriptHash(
                        new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults())
                                .validator(fill(28, 0x42))));
        AtomicInteger otherWitnesses = new AtomicInteger();
        ScriptAnchorService pinnedElsewhere = probe(otherPolicy, false, Optional::empty, followerSigner,
                otherWitnesses);
        pinnedElsewhere.installPinnedIdentity();
        deliverRequest(pinnedElsewhere, fixture.advance().getBody(), fixture);
        assertThat(otherWitnesses).hasValue(0);
        assertThat(pinnedElsewhere.status()).containsEntry("identityCandidatePending", false);

        // A pinned thread asset name that does not match the thread UTxO: never the anchor.
        AtomicInteger wrongNameWitnesses = new AtomicInteger();
        ScriptAnchorService wrongName = probe(pinnedProfile(policy, "other".getBytes(StandardCharsets.UTF_8),
                scriptHash), false, Optional::empty, followerSigner, wrongNameWitnesses);
        wrongName.installPinnedIdentity();
        deliverRequest(wrongName, fixture.advance().getBody(), fixture);
        assertThat(wrongNameWitnesses).hasValue(0);
    }

    @Test
    void pinnedLeaderMintsItsPinnedThreadOnceWhenItIsNotYetOnL1() throws Exception {
        // A chain that pins its identity from genesis (an ADR-065 open vault requires it) installs the pin before the
        // thread exists; the leader must still be able to mint exactly that thread from the pinned seed.
        Pair pair = pinnedPair("cc".repeat(32), 0);
        assertThat(pair.leader().bootstrapped()).isTrue();

        // I74: the seed is spent only as the mint's identity input; fees and collateral come from another output.
        Fixture fixture = bootstrap(pair, walletUtxo("fe".repeat(32), 0, 20_000_000));
        assertThat(Transaction.deserialize(submitted.getFirst()).getBody().getCollateral())
                .noneMatch(input -> input.getTransactionId().equals("cc".repeat(32)));
        assertThat(fixture.policy()).isEqualTo(HexUtil.encodeHexString(pinnedPolicy("cc".repeat(32), 0)));
        assertThat(submitted).hasSize(1);

        // Once the thread is live, the pinned leader never mints again, even after the pin is re-installed (a
        // restart), which clears the bootstrap slot: the live thread alone decides.
        assertThat(pair.leader().bootstrap()).containsEntry("alreadyBootstrapped", true);
        pair.leader().installPinnedIdentity();
        assertThat(pair.leader().bootstrap()).containsEntry("alreadyBootstrapped", true);
        assertThat(submitted).hasSize(1);
    }

    @Test
    void pinnedLeaderUsesThePinnedSeedAmongLargerWalletOutputs() throws Exception {
        Pair pair = pinnedPair("cc".repeat(32), 1);
        utxoState.put(wallet, List.of(walletUtxo("dd".repeat(32), 0, 900_000_000),
                walletUtxo("cc".repeat(32), 1, 50_000_000), walletUtxo("ee".repeat(32), 3, 500_000_000)));

        Map<String, Object> boot = pair.leader().bootstrap();

        assertThat(boot).containsEntry("threadPolicyId", HexUtil.encodeHexString(pinnedPolicy("cc".repeat(32), 1)));
        Transaction tx = Transaction.deserialize(submitted.getFirst());
        assertThat(tx.getBody().getInputs()).anyMatch(input -> input.getTransactionId().equals("cc".repeat(32))
                && input.getIndex() == 1);
    }

    @Test
    void coinSelectionNeverPagesThroughThePinnedSeed() {
        // I74 (ADR-072): only the pinned bootstrap spends the pinned seed, which it names explicitly; coin selection
        // for fees, collateral or a wallet input never sees it.
        Pair pair = pinnedPair("cc".repeat(32), 1);
        Utxo seed = walletUtxo("cc".repeat(32), 1, 50_000_000);
        Utxo other = walletUtxo("dd".repeat(32), 0, 900_000_000);
        assertThat(pair.leader().notPinnedSeed(seed)).isFalse();
        assertThat(pair.leader().notPinnedSeed(other)).isTrue();
        assertThat(pair.leader().notPinnedSeed(walletUtxo("cc".repeat(32), 0, 50_000_000))).isTrue();
        utxoState.put(wallet, List.of(other, seed));
        NodeUtxoSupplier selection = new NodeUtxoSupplier(() -> utxoState, pair.leader()::notPinnedSeed);
        assertThat(selection.getPage(wallet, 50, 0, null)).extracting(u -> u.getTxHash() + "#" + u.getOutputIndex())
                .containsExactly("dd".repeat(32) + "#0");
        assertThat(selection.getTxOutput("cc".repeat(32), 1)).isPresent();
    }

    @Test
    void theRegisteredBootstrapCheckRunsJustBeforeTheBootstrapAndNotOnceTheThreadExists() throws Exception {
        // ADR-072 T9: an undecided check waits (retryable), a found request refuses, and neither submits anything.
        Pair pair = pinnedPair("cc".repeat(32), 0);
        AtomicInteger calls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Optional<
                org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal>> answer =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.of(
                        new org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal(
                                "forced-inbox-undecided", "the inbox could not be checked", true)));
        pair.leader().useBootstrapCheck(() -> () -> {
            calls.incrementAndGet();
            return answer.get();
        });
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000),
                walletUtxo("fe".repeat(32), 0, 20_000_000)));

        assertThatThrownBy(() -> pair.leader().bootstrap()).hasMessageContaining("reason=forced-inbox-undecided")
                .hasMessageContaining("[retryable]").hasMessageContaining("the inbox could not be checked");
        answer.set(Optional.of(new org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal(
                "forced-inbox-orphan", "redo the launch ceremony", false)));
        assertThatThrownBy(() -> pair.leader().bootstrap()).hasMessageContaining("reason=forced-inbox-orphan")
                .hasMessageNotContaining("[retryable]").hasMessageContaining("redo the launch ceremony");
        assertThat(pair.leader().status().get("lastError")).asString().contains("reason=forced-inbox-orphan");
        // Codex 1: a pinned anchor whose node registered no check (its executor is not running) waits.
        pair.leader().useBootstrapCheck(() -> null);
        assertThatThrownBy(() -> pair.leader().bootstrap()).hasMessageContaining("reason=bootstrap-check-missing")
                .hasMessageContaining("[retryable]");
        pair.leader().useBootstrapCheck(() -> () -> {
            throw new IllegalStateException("view closed");
        });
        assertThatThrownBy(() -> pair.leader().bootstrap()).hasMessageContaining("reason=bootstrap-check-failed")
                .hasMessageContaining("[retryable]");
        assertThat(submitted).isEmpty();

        pair.leader().useBootstrapCheck(() -> () -> {
            calls.incrementAndGet();
            return answer.get();
        });
        answer.set(Optional.empty());
        Fixture fixture = bootstrap(pair, walletUtxo("fe".repeat(32), 0, 20_000_000));
        assertThat(submitted).hasSize(1);
        assertThat(fixture.policy()).isEqualTo(HexUtil.encodeHexString(pinnedPolicy("cc".repeat(32), 0)));
        int before = calls.get();
        answer.set(Optional.of(new org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal(
                "forced-inbox-orphan", "redo the launch ceremony", false)));
        assertThat(pair.leader().bootstrap()).containsEntry("alreadyBootstrapped", true);
        assertThat(calls).hasValue(before);
    }

    @Test
    void aWalletHoldingOnlyThePinnedSeedIsAskedForFundsAndSubmitsNothing() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));

        assertThatThrownBy(() -> pair.leader().bootstrap())
                .hasStackTraceContaining("holds only the pinned seed");
        assertThat(pair.leader().status().get("lastError")).asString().contains("reason=pinned-wallet-unfunded");
        assertThat(submitted).isEmpty();
    }

    @Test
    void pinnedLeaderRefusesWhenThePinnedSeedIsSpentAndTheThreadIsNotVisible() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("dd".repeat(32), 0, 900_000_000)));

        assertThatThrownBy(() -> pair.leader().bootstrap())
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining(ScriptAnchorService.PINNED_SEED_MISSING);
        assertThat(pair.leader().status().get("lastError")).asString().contains("reason=pinned-seed-missing");
        assertThat(submitted).isEmpty();
    }

    @Test
    void pinnedLeaderSubmitsNothingWhileTheThreadStateIsUnknown() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));

        l1Readable.set(false);
        assertThatThrownBy(() -> pair.leader().bootstrap())
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining(ScriptAnchorService.PINNED_THREAD_UNKNOWN);
        assertThat(pair.leader().status().get("lastError")).asString()
                .contains("reason=pinned-thread-state-unknown");
        l1Readable.set(true);
        utxoState.staleReads.set(true);
        assertThatThrownBy(() -> pair.leader().bootstrap())
                .hasStackTraceContaining(ScriptAnchorService.PINNED_THREAD_UNKNOWN);
        assertThat(submitted).isEmpty();
    }

    @Test
    void pinnedLeaderSubmitsNothingWhenTheWalletCannotBeReadConsistently() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));
        utxoState.staleSubjects.add(wallet);

        assertThatThrownBy(() -> pair.leader().bootstrap())
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining(ScriptAnchorService.PINNED_SEED_UNREADABLE);
        assertThat(pair.leader().status().get("lastError")).asString().contains("reason=pinned-seed-unreadable");
        assertThat(submitted).isEmpty();
    }

    @Test
    void anyLiveTokenOfThePinnedPolicyCountsAsMinted() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));
        String policy = HexUtil.encodeHexString(pinnedPolicy("cc".repeat(32), 0));
        String scriptAddress = AddressProvider.getEntAddress(Credential.fromScript(AnchorScriptArtifacts.scriptHash(
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults())
                        .validator(pinnedPolicy("cc".repeat(32), 0)))), NETWORK).getAddress();
        utxoState.put(scriptAddress, List.of(new Utxo(new Outpoint("ab".repeat(32), 0), scriptAddress,
                BigInteger.valueOf(2_000_000), List.of(new AssetAmount(policy, "6f74686572", BigInteger.ONE)),
                null, null, null, null, false, 90, 0, null)));

        assertThat(pair.leader().bootstrap()).containsEntry("alreadyBootstrapped", true);
        assertThat(submitted).isEmpty();
    }

    @Test
    void aStalePositiveReadOfThePinnedValidatorIsUnknownNotMinted() {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));
        String scriptAddress = livePinnedToken("cc".repeat(32), 0);
        utxoState.staleSubjects.add(scriptAddress);

        assertThatThrownBy(() -> pair.leader().bootstrap())
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining(ScriptAnchorService.PINNED_THREAD_UNKNOWN);
        assertThat(utxoState.currencyChecks).containsEntry(scriptAddress, 1);
        assertThat(submitted).isEmpty();
    }

    @Test
    void theWalletReadStopsAtThePinnedSeedThenChecksItIsCurrent() throws Exception {
        Pair pair = pinnedPair("cc".repeat(32), 0);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000),
                walletUtxo("dd".repeat(32), 0, 900_000_000), walletUtxo("ee".repeat(32), 1, 500_000_000)));

        assertThat(pair.leader().bootstrap()).containsKey("txHash");

        assertThat(utxoState.reads).containsEntry(wallet, 1);
        assertThat(utxoState.currencyChecks).containsEntry(wallet, 1);
        assertThat(submitted).hasSize(1);
    }

    /** Puts a token of the pinned policy (another name, no datum) at the pinned validator; returns its address. */
    private String livePinnedToken(String txHash, int index) {
        String policy = HexUtil.encodeHexString(pinnedPolicy(txHash, index));
        String scriptAddress = AddressProvider.getEntAddress(Credential.fromScript(AnchorScriptArtifacts.scriptHash(
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults())
                        .validator(pinnedPolicy(txHash, index)))), NETWORK).getAddress();
        utxoState.put(scriptAddress, List.of(new Utxo(new Outpoint("ab".repeat(32), 0), scriptAddress,
                BigInteger.valueOf(2_000_000), List.of(new AssetAmount(policy, "6f74686572", BigInteger.ONE)),
                null, null, null, null, false, 90, 0, null)));
        return scriptAddress;
    }

    @Test
    void pinnedLeaderNamesTheFieldThatDiffersFromThePin() {
        byte[] policy = pinnedPolicy("cc".repeat(32), 0);
        byte[] scriptHash = AnchorScriptArtifacts.scriptHash(
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults()).validator(policy));
        Pair pair = pair(pinnedProfile(policy, "other".getBytes(StandardCharsets.UTF_8), scriptHash), false,
                Optional::empty);
        pair.leader().installPinnedIdentity();
        pair.leader().useBootstrapCheck(() -> Optional::empty);
        utxoState.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000),
                walletUtxo("fe".repeat(32), 0, 20_000_000)));

        assertThatThrownBy(() -> pair.leader().bootstrap())
                .hasStackTraceContaining("the bootstrap's thread name is not the pinned thread name");
        assertThat(pair.leader().status().get("lastError")).asString().contains("reason=pinned-thread-name-mismatch");
        assertThat(submitted).isEmpty();
    }

    /** A leader and follower pinned to the identity the wallet output {@code txHash#index} derives. */
    private Pair pinnedPair(String txHash, int index) {
        byte[] policy = pinnedPolicy(txHash, index);
        byte[] scriptHash = AnchorScriptArtifacts.scriptHash(
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults()).validator(policy));
        Pair pair = pair(pinnedProfile(policy, CHAIN_ID.getBytes(StandardCharsets.UTF_8), scriptHash), false,
                Optional::empty);
        pair.leader().installPinnedIdentity();
        pair.leader().useBootstrapCheck(() -> Optional::empty);
        return pair;
    }

    private static byte[] pinnedPolicy(String txHash, int index) {
        return AnchorScriptArtifacts.scriptHash(new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults())
                .threadPolicy(HexUtil.decodeHexString(txHash), index));
    }

    @Test
    void pinnedIdentityFailsClosedOnEveryMismatch() throws Exception {
        Pair pair = pair(AnchorProfileSettings.defaults(), false, Optional::empty);
        Fixture fixture = bootstrapAndAdvance(pair, 9);
        byte[] policy = HexUtil.decodeHexString(fixture.policy());
        byte[] scriptHash = HexUtil.decodeHexString(fixture.scriptHash());
        byte[] name = CHAIN_ID.getBytes(StandardCharsets.UTF_8);

        assertPinRejected(new AnchorProfileSettings.PinnedIdentity(policy, name, fill(28, 9),
                fill(32, 0x31), "ordered-log", "mpf-blake2b256-v1", formatFingerprint()), "script-hash");
        assertPinRejected(new AnchorProfileSettings.PinnedIdentity(policy, name, scriptHash,
                fill(32, 0x32), "ordered-log", "mpf-blake2b256-v1", formatFingerprint()), "genesis-id");
        assertPinRejected(new AnchorProfileSettings.PinnedIdentity(policy, name, scriptHash,
                fill(32, 0x31), "other-app", "mpf-blake2b256-v1", formatFingerprint()), "application-id");
        assertPinRejected(new AnchorProfileSettings.PinnedIdentity(policy, name, scriptHash,
                fill(32, 0x31), "ordered-log", "jmt-blake2b256-v1", formatFingerprint()), "commitment-profile");
        assertPinRejected(new AnchorProfileSettings.PinnedIdentity(policy, name, scriptHash,
                fill(32, 0x31), "ordered-log", "mpf-blake2b256-v1", fill(32, 0x01)), "format-fingerprint");

        // A node that already persisted (adopted or bootstrapped) a different identity.
        AppLedgerStore persisted = ledger("persisted");
        metaPutBytes(persisted, "anchor_script_policy_id", fill(28, 0x42));
        metaPutBytes(persisted, "anchor_script_hash", fill(28, 0x43));
        ScriptAnchorService node = service(false, persisted, followerSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults()), (topic, body) -> { });
        node.wireAnchorProfile(pinnedProfile(policy, name, scriptHash));
        assertThatThrownBy(node::installPinnedIdentity)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("persisted anchor identity");

        assertThatThrownBy(() -> AnchorProfileSettings.from(Map.of(
                AnchorProfileSettings.PINNED_THREAD_POLICY_ID, fixture.policy()), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("every key");
    }

    // =================================================================== addition 4

    @Test
    void handoffCarriesTheCommittedPendingSetSignedByTheAnchorDatumMembers() throws Exception {
        String newcomer = newcomerSigner.publicKeyHex().toLowerCase();
        Set<String> next = new TreeSet<>(members);
        next.add(newcomer);
        AtomicReference<Optional<MembershipHandoff>> pending = new AtomicReference<>(Optional.empty());
        Pair pair = pair(AnchorProfileSettings.defaults(), true, pending::get);
        Fixture boot = bootstrap(pair);
        pending.set(Optional.of(new MembershipHandoff(3, next, 2, 10)));

        // D8b step 2: the advance carries the pending set, co-signed by the CURRENT anchor
        // datum's members (the bootstrap set).
        tip[0] = 9;
        pair.leader().tick();
        assertThat(submitted).hasSize(2);
        Transaction advance = Transaction.deserialize(submitted.get(1));
        TransactionOutput out = outputTo(advance, boot.scriptAddress());
        AnchorDatumCodec.AnchorDatum datum = AnchorDatumCodec.decode(out.getInlineDatum().serializeToBytes());
        assertThat(datum.memberKeys()).hasSize(3);
        assertThat(datum.threshold()).isEqualTo(2);
        assertThat(advance.getBody().getRequiredSigners()).hasSize(2);
        assertThat(advance.getWitnessSet().getVkeyWitnesses()).hasSize(3);

        // A member without the handoff gate refuses a datum that differs from its epoch.
        Fixture fixture = new Fixture(boot.bootstrap(), boot.bootstrapOut(), boot.bootstrapHash(),
                boot.scriptAddress(), boot.policy(), boot.scriptHash(), advance, out,
                advance.getBody().getOutputs().indexOf(out), txHash(submitted.get(1)));
        AtomicInteger ungated = new AtomicInteger();
        deliverRequest(probe(AnchorProfileSettings.defaults(), false, Optional::empty, followerSigner, ungated),
                advance.getBody(), fixture);
        assertThat(ungated).hasValue(0);

        // Once the handoff anchor is on L1, the next advance is co-signed by the NEW set,
        // which the validator now authorizes against, although consensus has not activated it.
        utxoState.put(boot.scriptAddress(), List.of(anchorUtxo(fixture.advanceHash(), fixture.advanceOutIndex(),
                out, boot.policy(), 200)));
        pair.leader().onL1Block(200, l1Hash(200), List.of(fixture.advanceHash()));
        TransactionOutput change = outputTo(advance, wallet);
        utxoState.put(wallet, List.of(walletUtxo(fixture.advanceHash(),
                advance.getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        // The datum's members include the newcomer, who is not yet a consensus member and may
        // not answer: the round starts with old ∩ new (2, meeting the datum threshold) instead
        // of waiting out a timeout, and completes at once.
        tip[0] = 20;
        assertThat(pair.leader().status()).containsEntry("pendingHandoffMembers", 3);
        pair.leader().tick();
        assertThat(submitted).hasSize(3);
        Transaction handoffSigned = Transaction.deserialize(submitted.get(2));
        assertThat(handoffSigned.getBody().getRequiredSigners()).hasSize(2);
        assertThat(handoffSigned.getWitnessSet().getVkeyWitnesses()).hasSize(3);
        assertThat(AnchorDatumCodec.decode(outputTo(handoffSigned, boot.scriptAddress()).getInlineDatum()
                .serializeToBytes()).memberKeys()).hasSize(3);
    }

    // ================================================================= fixtures

    private record Pair(ScriptAnchorService leader, ScriptAnchorService follower,
                        AppLedgerStore leaderLedger, AppLedgerStore followerLedger) {
    }

    private record Fixture(Transaction bootstrap, TransactionOutput bootstrapOut, String bootstrapHash,
                           String scriptAddress, String policy, String scriptHash,
                           Transaction advance, TransactionOutput advanceOut, int advanceOutIndex,
                           String advanceHash) {
    }

    private Pair pair(AnchorProfileSettings profile, boolean handoff,
                      java.util.function.Supplier<Optional<MembershipHandoff>> pending) {
        AppLedgerStore leaderLedger = ledger("leader");
        AppLedgerStore followerLedger = ledger("follower");
        ScriptAnchorService[] follower = new ScriptAnchorService[1];
        ScriptAnchorService[] leader = new ScriptAnchorService[1];
        leader[0] = service(true, leaderLedger, leaderSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), profile),
                (topic, body) -> deliver(follower[0], leaderSigner.publicKey(), topic, body));
        follower[0] = service(false, followerLedger, followerSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), profile),
                (topic, body) -> deliver(leader[0], followerSigner.publicKey(), topic, body));
        for (ScriptAnchorService service : List.of(leader[0], follower[0])) {
            service.wireAnchorProfile(profile);
            service.wireMembershipHandoff(handoff, pending);
        }
        wallet = leader[0].anchorAddress();
        return new Pair(leader[0], follower[0], leaderLedger, followerLedger);
    }

    private ScriptAnchorService probe(AnchorProfileSettings profile, boolean handoff,
                                      java.util.function.Supplier<Optional<MembershipHandoff>> pending,
                                      AppMessageSigner member, AtomicInteger witnesses) {
        ScriptAnchorService probe = service(false, ledger("probe-" + witnesses.hashCode() + "-" + ledgers.size()),
                member, new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), profile),
                (topic, body) -> {
                    if (ScriptAnchorService.TOPIC_SIG.equals(topic)) {
                        witnesses.incrementAndGet();
                    }
                });
        probe.wireAnchorProfile(profile);
        probe.wireMembershipHandoff(handoff, pending);
        return probe;
    }

    private ScriptAnchorService service(boolean leader, AppLedgerStore ledger, AppMessageSigner member,
                                        AnchorScriptArtifacts artifacts,
                                        java.util.function.BiConsumer<String, byte[]> diffuser) {
        AppChainConfig.AnchorConfig config = leader
                ? new AppChainConfig.AnchorConfig(true, "aa".repeat(32), 10, 60, 7014,
                        AppChainConfig.AnchorConfig.DEFAULT_VALIDITY_SLOTS,
                        AppChainConfig.AnchorConfig.DEFAULT_FALLBACK_FEE_LOVELACE,
                        AppChainConfig.AnchorConfig.MODE_SCRIPT, null)
                : new AppChainConfig.AnchorConfig(false, "", 0, 0, 0);
        ScriptAnchorService service = new ScriptAnchorService(CHAIN_ID, "ordered-log", config, ledger,
                leader ? cbor -> {
                    submitAttempts.incrementAndGet();
                    if (failSubmit.get()) {
                        throw new IllegalStateException("submit rejected");
                    }
                    submitted.add(cbor);
                    if (acceptThenFail.get()) {
                        throw new IllegalStateException("submit outcome lost");
                    }
                    return txHash(cbor);
                } : cbor -> {
                    throw new AssertionError("A follower never submits");
                },
                () -> l1Readable.get() ? utxoState : null, this::blockAt, () -> tip[0], artifacts, member, () -> members, () -> 2,
                diffuser, leader, 42, log);
        service.wireTxPricing(() -> DEVNET_PARAMS, () -> new AppChainEngine.L1Ref(l1Slot.get(), L1_TIP_HASH));
        service.wireCanonicalHashAtSlot(ScriptAnchorProfileTest::l1Hash);
        return service;
    }

    private Fixture bootstrap(Pair pair, Utxo... others) throws Exception {
        List<Utxo> held = new ArrayList<>(List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));
        held.addAll(List.of(others));
        utxoState.put(wallet, held);
        Map<String, Object> boot = pair.leader().bootstrap();
        Transaction bootstrap = Transaction.deserialize(submitted.getFirst());
        String bootstrapHash = (String) boot.get("txHash");
        String scriptAddress = (String) boot.get("scriptAddress");
        String policy = (String) boot.get("threadPolicyId");
        pair.leader().onL1Block(100, l1Hash(100), List.of(bootstrapHash));
        TransactionOutput bootstrapOut = outputTo(bootstrap, scriptAddress);
        utxoState.put(scriptAddress, List.of(anchorUtxo(bootstrapHash,
                bootstrap.getBody().getOutputs().indexOf(bootstrapOut), bootstrapOut, policy, 100)));
        TransactionOutput change = outputTo(bootstrap, wallet);
        utxoState.put(wallet, List.of(walletUtxo(bootstrapHash,
                bootstrap.getBody().getOutputs().indexOf(change), change.getValue().getCoin().longValue())));
        return new Fixture(bootstrap, bootstrapOut, bootstrapHash, scriptAddress, policy,
                (String) boot.get("scriptHash"), null, null, -1, null);
    }

    private Fixture bootstrapAndAdvance(Pair pair, long height) throws Exception {
        Fixture boot = bootstrap(pair);
        tip[0] = height;
        pair.leader().tick();
        assertThat(submitted).hasSize(2);
        Transaction advance = Transaction.deserialize(submitted.get(1));
        TransactionOutput out = outputTo(advance, boot.scriptAddress());
        return new Fixture(boot.bootstrap(), boot.bootstrapOut(), boot.bootstrapHash(), boot.scriptAddress(),
                boot.policy(), boot.scriptHash(), advance, out, advance.getBody().getOutputs().indexOf(out),
                txHash(submitted.get(1)));
    }

    private void assertRefused(ScriptAnchorService probe, AtomicInteger witnesses, Fixture fixture,
                               Consumer<TransactionBody> mutation) throws Exception {
        int before = witnesses.get();
        TransactionBody body = Transaction.deserialize(fixture.advance().serialize()).getBody();
        mutation.accept(body);
        deliverRequest(probe, body, fixture);
        assertThat(witnesses).hasValue(before);
    }

    private void deliverRequest(ScriptAnchorService target, TransactionBody body, Fixture fixture)
            throws Exception {
        deliver(target, leaderSigner.publicKey(), ScriptAnchorService.TOPIC_SIGN,
                ScriptAnchorService.encodeSignRequest(CborSerializationUtil.serialize(body.serialize(Era.Conway)),
                        HexUtil.decodeHexString(fixture.policy()), HexUtil.decodeHexString(fixture.scriptHash())));
    }

    private void assertPinRejected(AnchorProfileSettings.PinnedIdentity pin, String reason) {
        ScriptAnchorService node = service(false, ledger("pin-" + reason), followerSigner,
                new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults()), (topic, body) -> { });
        node.wireAnchorProfile(new AnchorProfileSettings(1, 600_000, null, pin));
        assertThatThrownBy(node::installPinnedIdentity)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(reason);
        assertThat(node.bootstrapped()).isFalse();
    }

    private AnchorProfileSettings pinnedProfile(byte[] policy, byte[] assetName, byte[] scriptHash) {
        return new AnchorProfileSettings(1, 600_000, null, new AnchorProfileSettings.PinnedIdentity(
                policy, assetName, scriptHash, fill(32, 0x31), "ordered-log", "mpf-blake2b256-v1",
                formatFingerprint()));
    }

    private static byte[] formatFingerprint() {
        return stateIdentity().profile().formatFingerprint();
    }

    private AppLedgerStore ledger(String name) {
        AppLedgerStore ledger = openStore(tempDir.resolve(name + "-" + ledgers.size()).toString(), log,
                stateIdentity());
        ledgers.add(ledger);
        return ledger;
    }

    private static StateCommitmentIdentity stateIdentity() {
        return StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, fill(32, 0x31));
    }

    private void deliver(ScriptAnchorService target, byte[] sender, String topic, byte[] body) {
        if (target == null || (dropSignRequests.get() && ScriptAnchorService.TOPIC_SIGN.equals(topic))) {
            return;
        }
        target.onAnchorMessage(AppMessage.builder()
                .messageId(new byte[32])
                .chainId(CHAIN_ID)
                .topic(topic)
                .sender(sender)
                .body(body)
                .build());
    }

    private AppBlock blockAt(long height) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN_ID, height, new byte[32],
                0, new byte[0], 1_000_000 + height, new byte[32], fill(32, (int) height),
                List.of(), new byte[32], FinalityCert.empty());
    }

    private static AnchorService.ConfirmedAnchor tickConfirmed(ScriptAnchorService service) {
        List<AnchorService.ConfirmedAnchor> confirmed = new ArrayList<>();
        service.setConfirmationListener(confirmed::add);
        try {
            service.tick();
        } finally {
            service.setConfirmationListener(anchor -> { });
        }
        return confirmed.isEmpty() ? null : confirmed.getLast();
    }

    private static TransactionOutput outputTo(Transaction tx, String address) {
        return outputTo(tx.getBody(), address);
    }

    private static TransactionOutput outputTo(TransactionBody body, String address) {
        return body.getOutputs().stream()
                .filter(o -> address.equals(o.getAddress()))
                .findFirst().orElseThrow();
    }

    private Utxo walletUtxo(String txHash, int index, long lovelace) {
        return new Utxo(new Outpoint(txHash, index), wallet, BigInteger.valueOf(lovelace),
                List.of(), null, null, null, null, false, 0, 0, null);
    }

    private static Utxo anchorUtxo(String txHash, int index, TransactionOutput anchorOut, String policyIdHex,
                                   long slot) {
        String assetName = anchorOut.getValue().getMultiAssets().stream()
                .filter(ma -> policyIdHex.equalsIgnoreCase(ma.getPolicyId()))
                .flatMap(ma -> ma.getAssets().stream())
                .map(asset -> {
                    String hex = asset.getNameAsHex();
                    return hex.startsWith("0x") ? hex.substring(2) : hex;
                })
                .findFirst().orElse("");
        return new Utxo(new Outpoint(txHash, index), anchorOut.getAddress(), anchorOut.getValue().getCoin(),
                List.of(new AssetAmount(policyIdHex, assetName, BigInteger.ONE)),
                null, anchorOut.getInlineDatum().serializeToBytes(), null, null, false, slot, 0, null);
    }

    private static String txHash(byte[] txCbor) {
        try {
            return com.bloxbean.cardano.client.transaction.util.TransactionUtil.getTxHash(
                    Transaction.deserialize(txCbor));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] l1Hash(long slot) {
        return fill(32, (int) (slot % 251) + 1);
    }

    private static byte[] fill(int len, int b) {
        byte[] bytes = new byte[len];
        java.util.Arrays.fill(bytes, (byte) b);
        return bytes;
    }

    private static ProtocolParams loadDevnetParams() {
        try (InputStream input = Objects.requireNonNull(ScriptAnchorProfileTest.class
                .getResourceAsStream("/cardano-fixtures/devnet-protocol-param.json"), "devnet params")) {
            return ProtocolParamsMapper.fromNodeProtocolParamToCardanoClient(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8), 0);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Address-keyed UTxO view (the shared fake "L1"). */
    private final class AddressedUtxoState implements UtxoState, RollbackCapableStore {
        private final Map<String, List<Utxo>> byAddress = new HashMap<>();
        private final AtomicBoolean staleReads = new AtomicBoolean();
        private final Set<String> staleSubjects = new java.util.HashSet<>();
        /** Per address: how many outputs a read view handed out, and how many currency checks it ran. */
        private final Map<String, Integer> reads = new HashMap<>();
        private final Map<String, Integer> currencyChecks = new HashMap<>();

        void put(String address, List<Utxo> utxos) {
            byAddress.put(address, new ArrayList<>(utxos));
        }

        @Override
        public List<Utxo> getUtxosByAddress(String address, int page, int pageSize) {
            return page <= 1 ? byAddress.getOrDefault(address, List.of()) : List.of();
        }

        @Override
        public List<Utxo> getUtxosByPaymentCredential(String credential, int page, int pageSize) {
            return List.of();
        }

        /**
         * A consistent read of one address; {@link #staleReads} (every address) or {@link #staleSubjects} (those
         * addresses) makes its final currency check fail.
         */
        @Override
        public UtxoReadView openUtxoReadView(String subject, boolean credential, boolean descending) {
            java.util.Iterator<Utxo> outputs = List.copyOf(byAddress.getOrDefault(subject, List.of())).iterator();
            return new UtxoReadView() {
                @Override public Optional<Utxo> next() {
                    if (!outputs.hasNext()) return Optional.empty();
                    reads.merge(subject, 1, Integer::sum);
                    return Optional.of(outputs.next());
                }
                @Override public Optional<Utxo> getUtxo(Outpoint outpoint) {
                    return AddressedUtxoState.this.getUtxo(outpoint);
                }
                @Override public void checkCurrent() {
                    currencyChecks.merge(subject, 1, Integer::sum);
                    if (staleReads.get() || staleSubjects.contains(subject)) {
                        throw new IllegalStateException("the chain moved");
                    }
                }
                @Override public void close() { }
            };
        }

        @Override
        public Optional<Utxo> getUtxo(Outpoint outpoint) {
            return byAddress.values().stream().flatMap(List::stream)
                    .filter(u -> u.outpoint().equals(outpoint)).findFirst();
        }

        @Override
        public List<Utxo> getOutputsByTxHash(String txHash) {
            return byAddress.values().stream().flatMap(List::stream)
                    .filter(utxo -> txHash.equals(utxo.outpoint().txHash())).toList();
        }

        @Override public boolean isEnabled() { return true; }
        @Override public String storeName() { return "test-utxo"; }
        @Override public long getLatestAppliedSlot() { return l1Slot.get(); }
        @Override public AppliedPoint getLatestAppliedPoint() {
            return new AppliedPoint(l1Slot.get(), HexUtil.encodeHexString(L1_TIP_HASH));
        }
        @Override public long getRollbackFloorSlot() { return 0L; }
        @Override public void rollbackToSlot(long targetSlot) { }
    }
}
