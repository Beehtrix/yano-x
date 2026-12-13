package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.AppObservationEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationAnchorType;
import org.yanoproject.x.framework.api.appchain.observation.ObservationDefinition;
import org.yanoproject.x.framework.api.appchain.observation.ObservationHashes;
import org.yanoproject.x.framework.api.appchain.observation.ObservationIntent;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.observation.ObservationReporterMode;
import org.yanoproject.x.framework.api.appchain.observation.ObservationSourceConfiguration;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The read-only "a tick is needed" predicate a follower's round timer uses: true exactly when the heartbeat would
 * emit, and never builds, journals or signs a tick itself.
 */
class ObservationHeartbeatProbeTest {

    private static final String CHAIN_ID = "heartbeat-probe";

    @Test
    void dueWorkAtAnAlreadyCommittedSlotIsNoTickWork(@TempDir Path directory) throws Exception {
        heartbeatScenario(directory, 1, (ledger, apply, runtime) -> {
            apply.accept(2, 100L); // opens one due round; the per-block bound leaves the second due
            assertThat(ledger.observationReader().highWaterSlot()).isEqualTo(100);
            assertThat(runtime.heartbeatNeeded(100)).as("a subscription is still due at slot 100").isTrue();
            assertThat(runtime.tickWorkDue(100)).as("but no tick at slot 100 is admissible").isFalse();
            assertThat(runtime.tickWorkDue(101)).as("once L1 advances it is tick work again").isTrue();
        });
    }

    @Test
    void heartbeatNeededMatchesTheHeartbeatAndIsReadOnly(@TempDir Path directory) throws Exception {
        heartbeatScenario(directory, 10, (ledger, apply, runtime) -> {
            Map<String, Long> before = runtime.status();
            assertThat(runtime.heartbeatNeeded(99)).as("not yet due").isFalse();
            for (int probe = 0; probe < 50; probe++) {
                assertThat(runtime.heartbeatNeeded(100)).as("due at the stable slot").isTrue();
                assertThat(runtime.tickWorkDue(100)).as("slot 100 is above the committed 90").isTrue();
            }
            assertThat(runtime.status()).as("the probe journals nothing").isEqualTo(before);

            AtomicInteger envelopes = new AtomicInteger();
            assertThat(runtime.heartbeat(99, body -> {
                envelopes.incrementAndGet();
                return null;
            })).isEqualTo(Optional.empty());
            Optional<AppMessage> tick = runtime.heartbeat(100, body -> {
                envelopes.incrementAndGet();
                return AppMessage.builder().chainId(CHAIN_ID).topic("~obs/tick/v1").body(body)
                        .sender(new byte[32]).senderSeq(1).expiresAt(Long.MAX_VALUE)
                        .messageId(new byte[32]).authScheme(0).authProof(new byte[64]).build();
            });
            assertThat(tick).as("the heartbeat agrees with the probe").isPresent();
            assertThat(envelopes).hasValue(1);
        });
    }

    private interface Scenario {
        void run(AppLedgerStore ledger, BlockApplier apply, ObservationRuntime runtime) throws Exception;
    }

    private interface BlockApplier {
        void accept(long height, long slot);
    }

    /**
     * One member; block 1 at slot 90 watches two slot subscriptions due at 100. {@code roundsPerBlock} bounds how
     * many due rounds one block opens.
     */
    private static void heartbeatScenario(Path directory, int roundsPerBlock, Scenario scenario) throws Exception {
        AppMessageSigner member = new AppMessageSigner(HexUtil.encodeHexString(filled(31)));
        AppMessageSigner attestor = new AppMessageSigner(HexUtil.encodeHexString(filled(32)));
        ObservationDefinition definition = new ObservationDefinition(1, "delivery", 1, filled(1), filled(2),
                filled(3), filled(4), ObservationReporterMode.ACTIVE_MEMBERS,
                ObservationHashes.activeMemberRuleDigest(), 0, 1, 1, false, "fixture-attested-v1",
                ObservationSourceConfiguration.attestedSourceDigest("source", List.of(attestor.publicKey())),
                "identity-v1", ObservationSettings.ATTESTATION_EVIDENCE, ObservationSettings.EXACT_POLICY,
                filled(6), filled(7), "one-source-v1", "source-version-v1", "digest-v1", 1, 1024, 1024, 1024, 1, 1);
        ObservationProfileV1 profile = new ObservationProfileV1(1, true, 1, 2, 1, 2, 2, 1, 1,
                List.of(definition), 100, 10, 100, roundsPerBlock, 100, 1, 1, 4096, 1024, 8192, 10, 16_384, 1, 20,
                3);
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(filled(31)))
                .memberKeysHex(Set.of(member.publicKeyHex())).proposerKeyHex(member.publicKeyHex())
                .l1StabilityDepth(2)
                .pluginSettings(Map.of(ObservationSettings.PROFILE_HEX, HexUtil.encodeHexString(profile.encode()),
                        "observations.attestors.delivery", attestor.publicKeyHex(),
                        "observations.providers.delivery.source-id", "source"))
                .stateCommitmentIdentity(TestStateCommitments.MPF).build();
        MemberGroup members = new MemberGroup(Set.of(member.publicKeyHex()), 1);
        ObservationSettings settings = ObservationSettings.from(config, members);
        EffectsSettings effects = EffectsSettings.from(config);
        AppChainConsensusProfile consensus = effects.consensusProfile(config);
        SystemInputKernel kernel = new SystemInputKernel(effects, new ConsensusProfileGuard(consensus),
                new ObservationProfileGuard(profile), new ObservationKernel(profile,
                TestStateCommitments.MPF.genesisId(), CHAIN_ID, AppChainConsensusProfileCommitment.digest(consensus), 0,
                height -> new AppChainMembershipEpoch(0, List.of(member.publicKeyHex()), 1),
                settings.verifierRegistry()));
        AppStateMachine machine = new AppStateMachine() {
            @Override public String id() { return "heartbeat-app"; }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter emitter) { }
            @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                        AppEffectEmitter emitter, AppObservationEmitter observations) {
                if (context.block().height() == 1) {
                    for (String key : List.of("slots-1", "slots-2")) {
                        observations.watch(new ObservationIntent("delivery", key, new byte[0],
                                ObservationAnchorType.VERIFIED_L1_SLOT, 100, 105, 110, 10, 0));
                    }
                }
            }
        };
        try (AppLedgerStore ledger = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger(ObservationHeartbeatProbeTest.class), TestStateCommitments.MPF)) {
            BlockApplier apply = (height, slot) -> FxBlockApplier.applyAndCommit(ledger, kernel, machine,
                    new AppBlock(AppBlock.BLOCK_VERSION, CHAIN_ID, height, ledger.tipHash(), slot,
                            slot > 0 ? new byte[32] : new byte[0], height, AppBlockCodec.messagesRoot(List.of()),
                            new byte[32], List.of(), new byte[32], FinalityCert.empty()));
            apply.accept(1, 90);
            try (ObservationRuntime runtime = new ObservationRuntime(settings,
                    ObservationProviders.of(Map.of("delivery", request -> {
                        throw new AssertionError("no acquisition expected");
                    })), ledger, member, members, CHAIN_ID, TestStateCommitments.MPF.genesisId(),
                    AppChainConsensusProfileCommitment.digest(consensus), (topic, body) -> {
                        throw new AssertionError("the probe diffuses nothing");
                    }, 1, 100, 1024 * 1024, LoggerFactory.getLogger(ObservationHeartbeatProbeTest.class))) {
                scenario.run(ledger, apply, runtime);
            }
        }
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
