package org.yanoproject.x.framework.config;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppChainConfigParserTest {
    private static final String MEMBER = "a".repeat(64);
    private static final String SIGNING_KEY = "b".repeat(64);

    @Test
    void flatAndIndexedHostProjectionPreserveExistingConfiguration() {
        Map<String, Object> values = base();
        values.put("effects.enabled", "true");
        values.put("observers.deposits.type", "deposit");
        Map<String, Object> flat = new LinkedHashMap<>();
        values.forEach((key, value) -> flat.put("yano.app-chain." + key, value));
        assertThat(AppChainConfigParser.parseChains(flat, false)).containsExactly(AppChainConfigParser.parse(values));
        assertThat(AppChainConfigParser.parseChains(Map.of("yano.app-chain.chains", List.of(values)), false))
                .containsExactly(AppChainConfigParser.parse(values));
    }

    /** ADR 008.1.1 I1.2b: the node-local accepted-message settings reach the runtime from flat and indexed config. */
    @Test
    void acceptedMessageSettingsAreForwardedFromFlatAndIndexedConfig() {
        Map<String, Object> values = base();
        values.put("pool.local-submit-limit-percent", 60);
        values.put("message.resequence.max-attempts", "5");
        values.put("message.resequence.max-per-commit", "32");
        values.put("block.propose-on-commit", false);
        values.put("block.min-interval-ms", "250");
        Map<String, Object> flat = new LinkedHashMap<>();
        values.forEach((key, value) -> flat.put("yano.app-chain." + key, value));
        for (AppChainConfig config : List.of(AppChainConfigParser.parseChains(flat, false).getFirst(),
                AppChainConfigParser.parseChains(Map.of("yano.app-chain.chains", List.of(values)), false)
                        .getFirst())) {
            assertThat(config.pluginSettings())
                    .containsEntry("pool.local-submit-limit-percent", "60")
                    .containsEntry("message.resequence.max-attempts", "5")
                    .containsEntry("message.resequence.max-per-commit", "32")
                    .containsEntry("block.propose-on-commit", "false")
                    .containsEntry("block.min-interval-ms", "250");
        }
    }

    @Test
    void standaloneProfileIsAdditiveAndCannotBeSilentlyOverridden() {
        Map<String, Object> values = base();
        var parsed = AppChainConfigParser.parseChains(Map.of("yano.app-chain.chains", List.of(values)), true);
        assertThat(parsed.getFirst().pluginSettings()).containsEntry("consensus.operating-profile", "standalone-v1");
        values.put("consensus.operating-profile", "cardano");
        assertThatThrownBy(() -> AppChainConfigParser.parseChains(
                Map.of("yano.app-chain.chains", List.of(values)), true)).hasMessageContaining("operating-profile");
        values.put("consensus.operating-profile", "standalone-v1");
        assertThatThrownBy(() -> AppChainConfigParser.parseChains(
                Map.of("yano.app-chain.chains", List.of(values)), false)).hasMessageContaining("yano.mode=app-ledger");
    }

    @Test
    void parsesTheRuntimeShapeAndForwardsOnlyDeclaredExtensionNamespaces() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("chain-id", "orders");
        values.put("signing-key", SIGNING_KEY);
        values.put("members", MEMBER);
        values.put("sequencer.proposer", MEMBER);
        values.put("block.max-messages", "12");
        values.put("effects.enabled", "true");
        values.put("effects.max-per-block", "42");
        values.put("observation.l1-network-genesis-id", "01".repeat(32));
        values.put("observations.profile-cbor-hex", "a100");
        values.put("consensus.max-byzantine-members", "1");
        values.put("state.commitment-profile", "mpf-blake2b256-v1");
        values.put("capabilities.authenticated-snapshots.enabled", "true");
        values.put("unowned.value", "ignored");

        AppChainConfig config = AppChainConfigParser.parse(values);

        assertThat(config.chainId()).isEqualTo("orders");
        assertThat(config.maxBlockMessages()).isEqualTo(12);
        assertThat(config.blockMaxBytes()).isEqualTo(AppChainConfig.DEFAULT_BLOCK_MAX_BYTES);
        assertThat(config.pluginSettings()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "sequencer.proposer", MEMBER,
                "effects.enabled", "true",
                "effects.max-per-block", "42",
                "observation.l1-network-genesis-id", "01".repeat(32),
                "observations.profile-cbor-hex", "a100",
                "consensus.max-byzantine-members", "1",
                "state.commitment-profile", "mpf-blake2b256-v1",
                "capabilities.authenticated-snapshots.enabled", "true"));
        assertThat(AppChainConfigSemantics.validate(config)).containsExactly(MEMBER);
    }

    @Test
    void sharedFrameworkAndEffectsRulesFailBeforeSideEffects() {
        Map<String, Object> invalidMember = base();
        invalidMember.put("members", "not-hex");
        assertThatThrownBy(() -> AppChainConfigSemantics.validate(
                AppChainConfigParser.parse(invalidMember)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("member key")
                .hasMessageContaining("not-hex");

        Map<String, Object> invalidEffects = base();
        invalidEffects.put("effects.enabled", "true");
        invalidEffects.put("effects.max-payload-bytes", "16777217");
        AppChainConfig parsed = AppChainConfigParser.parse(invalidEffects);
        assertThatThrownBy(() -> AppChainEffectsConfig.from(parsed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16777216");
    }

    /** ADR-010 F7 / bloxbean/yano#164: the l1-anchored gate waits for a stability-deep anchor. */
    @Test
    void l1AnchoredDefaultGateRequiresAStabilityDepth() {
        Map<String, Object> values = base();
        values.put("effects.enabled", "true");
        values.put("effects.default-gate", "l1-anchored");
        AppChainConfig withoutDepth = AppChainConfigParser.parse(values);
        assertThatThrownBy(() -> AppChainEffectsConfig.from(withoutDepth).consensusProfile(withoutDepth))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("l1.stability-depth > 0");

        values.put("l1.stability-depth", "2");
        AppChainConfig withDepth = AppChainConfigParser.parse(values);
        assertThat(AppChainEffectsConfig.from(withDepth).consensusProfile(withDepth).effectsDefaultGate())
                .isEqualTo(FinalityGate.L1_ANCHORED);
    }

    /** ADR-071 D5 (T7): max-ttl-seconds is in the consensus profile, and zero or less is a configuration error. */
    @Test
    void maxTtlSecondsIsPositiveAndInTheConsensusProfile() {
        Map<String, Object> values = base();
        values.put("max-ttl-seconds", "60");
        AppChainConfig sixty = AppChainConfigParser.parse(values);
        assertThat(AppChainEffectsConfig.from(sixty).consensusProfile(sixty).maxTtlSeconds()).isEqualTo(60);
        AppChainConfig unset = AppChainConfigParser.parse(base());
        assertThat(AppChainEffectsConfig.from(unset).consensusProfile(unset).maxTtlSeconds())
                .isEqualTo(AppChainConfig.DEFAULT_MAX_TTL_SECONDS);

        for (String invalid : new String[] {"0", "-1"}) {
            values.put("max-ttl-seconds", invalid);
            assertThatThrownBy(() -> AppChainConfigParser.parse(values))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max-ttl-seconds must be > 0");
        }
    }

    /**
     * ADR-071 D5: a locally submitted message expires default-ttl-seconds after submission, and no block may carry
     * one that expires more than max-ttl-seconds after it, so the default may not exceed the bound.
     */
    @Test
    void defaultTtlSecondsNeverExceedsMaxTtlSeconds() {
        assertThat(AppChainConfigParser.parse(base()).defaultTtlSeconds()).isEqualTo(600);
        Map<String, Object> values = base();
        values.put("max-ttl-seconds", "60");
        assertThat(AppChainConfigParser.parse(values).defaultTtlSeconds()).isEqualTo(60);
        values.put("default-ttl-seconds", "30");
        assertThat(AppChainConfigParser.parse(values).defaultTtlSeconds()).isEqualTo(30);
        values.put("default-ttl-seconds", "60");
        assertThat(AppChainConfigParser.parse(values).defaultTtlSeconds()).isEqualTo(60);
        values.put("default-ttl-seconds", "61");
        assertThatThrownBy(() -> AppChainConfigParser.parse(values))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("default-ttl-seconds (61) must be <= max-ttl-seconds (60)");
    }

    /**
     * ADR-071 D5: a node stamps its own messages at most max-ttl-seconds less the forward skew (in whole seconds)
     * ahead, so a max-ttl-seconds at or below the skew leaves no TTL and the node refuses to start.
     */
    @Test
    void maxTtlSecondsMustExceedTheForwardSkew() {
        Map<String, Object> values = base();
        values.put("max-ttl-seconds", "6");
        assertThat(AppChainConfigParser.parse(values).maxTtlSeconds()).isEqualTo(6);
        for (String invalid : new String[] {"5", "1"}) {
            values.put("max-ttl-seconds", invalid);
            assertThatThrownBy(() -> AppChainConfigParser.parse(values))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max-ttl-seconds (" + invalid
                            + ") must exceed block-time.max-forward-skew-ms (5000 ms)");
        }

        values.put("block-time.max-forward-skew-ms", "2001");
        values.put("max-ttl-seconds", "3");
        assertThatThrownBy(() -> AppChainConfigParser.parse(values))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-ttl-seconds (3) must exceed block-time.max-forward-skew-ms (2001 ms)");
        values.put("max-ttl-seconds", "4");
        assertThat(AppChainConfigParser.parse(values).maxTtlSeconds()).isEqualTo(4);
    }

    @Test
    void semanticFailuresIdentifyTheOffendingPublicProposer() {
        Map<String, Object> values = base();
        String proposer = "c".repeat(64);
        values.put("sequencer.proposer", proposer);

        assertThatThrownBy(() -> AppChainConfigSemantics.validate(
                AppChainConfigParser.parse(values)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(proposer);
    }

    @Test
    void theFixedProposerMustBeAMemberWhereverItIsConfigured() {
        AppChainConfig outside = AppChainConfig.builder("orders").signingKeyHex(SIGNING_KEY)
                .memberKeysHex(java.util.Set.of(MEMBER)).threshold(1)
                .pluginSettings(Map.of("sequencer.mode", "fixed", "sequencer.proposer", "c".repeat(64))).build();
        assertThatThrownBy(() -> AppChainConfigSemantics.validate(outside))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Fixed proposer").hasMessageContaining("c".repeat(64));

        AppChainConfig missing = AppChainConfig.builder("orders").signingKeyHex(SIGNING_KEY)
                .memberKeysHex(java.util.Set.of(MEMBER)).threshold(1)
                .pluginSettings(Map.of("sequencer.mode", "fixed")).build();
        assertThatThrownBy(() -> AppChainConfigSemantics.validate(missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("needs sequencer.proposer");

        AppChainConfig member = AppChainConfig.builder("orders").signingKeyHex(SIGNING_KEY)
                .memberKeysHex(java.util.Set.of(MEMBER)).threshold(1)
                .pluginSettings(Map.of("sequencer.mode", "fixed", "sequencer.proposer", MEMBER)).build();
        assertThat(AppChainConfigSemantics.validate(member)).containsExactly(MEMBER);

        AppChainConfig rotating = AppChainConfig.builder("orders").signingKeyHex(SIGNING_KEY)
                .memberKeysHex(java.util.Set.of(MEMBER)).threshold(1)
                .pluginSettings(Map.of("sequencer.mode", "rotating")).build();
        assertThat(AppChainConfigSemantics.validate(rotating)).containsExactly(MEMBER);
    }

    @Test
    void strictValidationRejectsUnknownKeysOnlyInFullyOwnedDomains() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("effects.result.signers", MEMBER);
        settings.put("effects.executors.custom.endpoint", "plugin-owned");
        settings.put("machines.custom.option", "plugin-owned");

        AppChainConfigParser.validateStrict(settings);

        settings.put("effects.result.signerz", MEMBER);
        assertThatThrownBy(() -> AppChainConfigParser.validateStrict(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("effects.result.signerz");
        assertThat(AppChainConfigParser.strictOwnershipDomains())
                .containsExactlyInAnyOrder("effects.result.", "state.", "block-time.", "topics.",
                        "anchor-profile.", "anchor.publication.", "storage.");

        settings.remove("effects.result.signerz");
        // membership. stays open for plugin strategies, but the consensus-committed handoff
        // switch is exact: a near-miss spelling fails instead of silently reading as off.
        settings.put("membership.custom-strategy.option", "plugin-owned");
        settings.put("membership.anchor-handoff", "true");
        settings.put("membership.anchor-handoff-gate", "asset-anchor-v1");
        AppChainConfigParser.validateStrict(settings);
        for (String typo : new String[] {"membership.anchor-handof", "membership.anchorhandoff",
                "membership.anchor.handoff", "membership.handoff", "membership.anchor-handoff-gates"}) {
            settings.put(typo, "true");
            assertThatThrownBy(() -> AppChainConfigParser.validateStrict(settings))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(typo)
                    .hasMessageContaining("membership.anchor-handoff");
            settings.remove(typo);
        }
        settings.remove("membership.custom-strategy.option");
        settings.remove("membership.anchor-handoff");
        settings.remove("membership.anchor-handoff-gate");
        settings.put("block-time.max-forward-skew-ms", "2000");
        settings.put("topics.mode", "enabled");
        settings.put("topics.creation.registrars.keys", MEMBER);
        AppChainConfigParser.validateStrict(settings);
        for (String unknown : new String[] {"block-time.skew", "topics.creation.registrars.keys[0]"}) {
            settings.put(unknown, "1");
            assertThatThrownBy(() -> AppChainConfigParser.validateStrict(settings))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(unknown);
            settings.remove(unknown);
        }

        settings.put("state.genesis-idd", "ab".repeat(32));
        assertThatThrownBy(() -> AppChainConfigParser.parse(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("state.genesis-idd");
    }

    @Test
    void forwardsAndValidatesTheCompleteConsensusStateIdentity() {
        Map<String, Object> values = base();
        values.put(StateCommitmentIdentity.PROFILE_SETTING, "mpf-blake2b256-v1");
        values.put(StateCommitmentIdentity.FINGERPRINT_SETTING,
                java.util.HexFormat.of().formatHex(
                        StateCommitmentProfiles.MPF.formatFingerprint()));
        values.put(StateCommitmentIdentity.GENESIS_ID_SETTING, "ab".repeat(32));
        values.put(StateCommitmentIdentity.L1_PROOF_REQUIRED_SETTING, "true");
        values.put("storage.tier", "prune-history");
        values.put("state.proof-pruning.retain-heights", "10000");
        values.put("state.proof-pruning.interval-seconds", "3600");
        values.put("state.proof-pruning.mark-threads", "4");

        AppChainConfig config = AppChainConfigParser.parse(values);
        StateCommitmentIdentity identity = StateCommitmentIdentity.fromSettings(
                config.pluginSettings());

        assertThat(identity.profile().id()).isEqualTo("mpf-blake2b256-v1");
        assertThat(identity.genesisId()).isEqualTo(java.util.HexFormat.of()
                .parseHex("ab".repeat(32)));
        assertThat(config.pluginSettings())
                .containsEntry(StateCommitmentIdentity.L1_PROOF_REQUIRED_SETTING, "true");
        assertThat(config.pluginSettings())
                .containsEntry("storage.tier", "prune-history")
                .containsEntry("state.proof-pruning.retain-heights", "10000")
                .containsEntry("state.proof-pruning.interval-seconds", "3600")
                .containsEntry("state.proof-pruning.mark-threads", "4");
    }

    private static Map<String, Object> base() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("chain-id", "orders");
        values.put("signing-key", SIGNING_KEY);
        values.put("members", MEMBER);
        values.put("threshold", "1");
        return values;
    }
}
