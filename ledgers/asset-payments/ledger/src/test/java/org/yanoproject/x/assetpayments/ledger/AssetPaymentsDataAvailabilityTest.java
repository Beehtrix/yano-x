package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings.Store;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;

/**
 * ADR-059 r28 (D8g §7 and §9, D14, D18): the data-availability mode, checkpoint interval and receipt retention as
 * genesis settings, the startup checks per mode, the trust label's field, the disclosure rules and the retention.
 */
class AssetPaymentsDataAvailabilityTest {
    static final String M = "machines.asset-payments.";
    static final long DAY = 86_400_000L;

    static Map<String, String> with(Map<String, String> base, String... pairs) {
        Map<String, String> settings = new LinkedHashMap<>(base);
        for (int i = 0; i < pairs.length; i += 2) settings.put(M + pairs[i], pairs[i + 1]);
        return settings;
    }

    static AssetPaymentsSettings parse(Map<String, String> settings) {
        return AssetPaymentsSettings.parse(CHAIN, settings);
    }

    // ------------------------------------------------------------------ genesis settings

    @Test
    void theDefaultsNeedNoConfigurationAndAlwaysEnterTheDigest() {
        AssetPaymentsSettings defaults = parse(PaymentsHarness.settings());
        assertThat(defaults.dataAvailability()).isEqualTo(DataAvailability.DEFAULTS);
        assertThat(defaults.dataAvailability().mode()).isEqualTo(DataAvailability.Mode.MEMBER_RETENTION);
        assertThat(defaults.dataAvailability().checkpointIntervalBlocks()).isEqualTo(86_400);
        assertThat(defaults.dataAvailability().receiptRetentionMs()).isEqualTo(OutcomeKeys.FOREVER);
        // Spelling the defaults out changes nothing: they are in the digest either way.
        Hash32 explicit = parse(with(PaymentsHarness.settings(), "data-availability.mode", "member-retention",
                "data-availability.checkpoint-interval-blocks", "86400", "receipts.retention", "forever")).digest();
        assertThat(explicit).isEqualTo(defaults.digest());
        // Each setting changes the digest: chains that differ only here never share one.
        List<Hash32> digests = new ArrayList<>(List.of(defaults.digest()));
        digests.add(parse(with(PaymentsHarness.settings(), "data-availability.mode", "published")).digest());
        digests.add(parse(with(PaymentsHarness.settings(), "data-availability.mode", "none")).digest());
        digests.add(parse(with(PaymentsHarness.settings(), "data-availability.checkpoint-interval-blocks", "1000"))
                .digest());
        digests.add(parse(with(PaymentsHarness.settings(), "receipts.retention", "365")).digest());
        digests.add(parse(with(PaymentsHarness.settings(), "receipts.retention", "366")).digest());
        assertThat(digests).doesNotHaveDuplicates();
    }

    @Test
    void genesisRefusesOutOfRangeSettingsAndNamesThem() {
        for (String retention : List.of("364", "0", "-1", "365.5", "1y", "365d", "Forever", "")) {
            if (retention.isEmpty()) continue; // empty means "not configured": the default applies
            assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "receipts.retention", retention)))
                    .as(retention).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(M + "receipts.retention");
        }
        assertThat(parse(with(PaymentsHarness.settings(), "receipts.retention", "365")).dataAvailability()
                .receiptRetentionMs()).isEqualTo(365 * DAY);
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(),
                "data-availability.checkpoint-interval-blocks", "999")))
                .hasMessageContaining(M + "data-availability.checkpoint-interval-blocks");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(),
                "data-availability.checkpoint-interval-blocks", "lots")))
                .hasMessageContaining(M + "data-availability.checkpoint-interval-blocks");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "data-availability.mode", "public")))
                .hasMessageContaining(M + "data-availability.mode");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "data-availability.modes", "none")))
                .hasMessageContaining("unknown setting " + M + "data-availability.modes");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "receipts.keep", "forever")))
                .hasMessageContaining("unknown setting " + M + "receipts.keep");
    }

    /** D13: only the specified minima apply, plus the representation bound of milliseconds. */
    @Test
    void largeValuesAreAcceptedUpToWhatMillisecondsCanCount() {
        assertThat(parse(with(PaymentsHarness.settings(), "data-availability.checkpoint-interval-blocks",
                String.valueOf(Long.MAX_VALUE))).dataAvailability().checkpointIntervalBlocks())
                .isEqualTo(Long.MAX_VALUE);
        long maxDays = Long.MAX_VALUE / DAY;
        assertThat(parse(with(PaymentsHarness.settings(), "receipts.retention", String.valueOf(maxDays)))
                .dataAvailability().receiptRetentionMs()).isEqualTo(maxDays * DAY);
        assertThat(parse(with(PaymentsHarness.settings(), "receipts.retention", "1000000")).dataAvailability()
                .retentionText()).isEqualTo("1000000");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "receipts.retention",
                String.valueOf(maxDays + 1)))).hasMessageContaining("use forever");
        assertThatThrownBy(() -> parse(with(PaymentsHarness.settings(), "receipts.retention",
                "99999999999999999999"))).hasMessageContaining(M + "receipts.retention");
    }

    @Test
    void aComponentConfigurationCarriesTheSettings() {
        Map<String, String> standalone = with(PaymentsHarness.settings(), "data-availability.mode", "none",
                "receipts.retention", "400");
        Map<String, Object> component = AssetPaymentsSettings.componentConfigurationOf(standalone);
        assertThat(component).containsEntry("data-availability.mode", "none")
                .containsEntry("receipts.retention", "400")
                .containsEntry("data-availability.checkpoint-interval-blocks", "");
    }

    // ------------------------------------------------------------------ retention and disclosure

    @Test
    void retentionIsTheGenesisSettingAndExitModeNeverPausesIt() {
        PaymentsHarness forever = new PaymentsHarness(PaymentsHarness.settings());
        assertThat(forever.machine.outcomeRetentionMs(forever.writer())).hasValue(OutcomeKeys.FOREVER);
        PaymentsHarness year = new PaymentsHarness(with(PaymentsHarness.settings(), "receipts.retention", "365"));
        assertThat(year.machine.outcomeRetentionMs(year.writer())).hasValue(365 * DAY);
        // A recorded exit mode changes nothing: no exit reads receipts (G9).
        year.writer().put(AssetPaymentsContract.exitModeKey(), new byte[] {1});
        assertThat(year.machine.outcomeRetentionMs(year.writer())).hasValue(365 * DAY);
    }

    @Test
    void theDisclosedSetIsExactlyWhatExitsNeed() {
        AppStateMachine machine = PaymentsHarness.machine(PaymentsHarness.settings());
        assertThat(machine.publicStatePrefixes()).extracting(rule -> new String(rule.localPrefix(),
                StandardCharsets.US_ASCII)).containsExactlyInAnyOrder("ap/claim/", "ap/claim-status/", "ap/deposit/",
                "ap/x/", "ap/forced/", "ap/domain-status", "ap/account/", "ap/registry/", "ap/lanes", "ap/claim-seq",
                "ap/claim-index/", "ap/held/", "ap/domain", "ap/exit-mode");
        assertThat(machine.publicStatePrefixes()).allMatch(rule -> rule.kind() == DisclosureRule.KIND_PREFIX
                && rule.component() == null);
        Hash32 id = Hash32.of(new byte[32]);
        byte[] account = new byte[28];
        for (byte[] disclosed : List.of(AssetPaymentsContract.domainKey(), AssetPaymentsContract.domainStatusKey(),
                AssetPaymentsContract.registryKey(id), AssetPaymentsContract.accountKey(account),
                AssetPaymentsContract.claimSequenceKey(), AssetPaymentsContract.claimIndexKey(3),
                AssetPaymentsContract.forcedKey(id), AssetPaymentsContract.lanesKey(),
                AssetPaymentsContract.heldKey(account), AssetPaymentsContract.exitModeKey(),
                PaymentsHarness.KEYS.exitLeafKey(id, account))) {
            assertThat(discloses(machine, disclosed)).as(new String(disclosed, StandardCharsets.US_ASCII)).isTrue();
        }
        for (byte[] redacted : List.of(AssetPaymentsContract.usedKey(id), AssetPaymentsContract.usedQueueKey(0),
                AssetPaymentsContract.grantKey(id), AssetPaymentsContract.usageKey(id, id),
                AssetPaymentsContract.receiptKey(id), AssetPaymentsContract.intentClaimKey(id),
                AssetPaymentsContract.settleQueueKey(id, 0, 0), AssetPaymentsContract.settleBatchKey(0),
                AssetPaymentsContract.governanceHistoryKey(0), AssetPaymentsContract.accountHoldKey(account),
                AssetPaymentsContract.forcedTransferKey(0), AssetPaymentsContract.laneFloorKey(id),
                AssetPaymentsContract.issuerReceiptKey(id, id), AssetPaymentsContract.controlsKey(id),
                AssetPaymentsContract.openVaultGateKey(), AssetPaymentsContract.activeQueuesKey(),
                OutcomeKeys.rootKey(1))) {
            assertThat(discloses(machine, redacted)).as(new String(redacted, StandardCharsets.US_ASCII)).isFalse();
        }
    }

    static boolean discloses(AppStateMachine machine, byte[] key) {
        return machine.publicStatePrefixes().stream().anyMatch(rule -> key.length >= rule.localPrefix().length
                && Arrays.equals(key, 0, rule.localPrefix().length, rule.localPrefix(), 0,
                rule.localPrefix().length));
    }

    // ------------------------------------------------------------------ startup checks (framework addition 12)

    static AnchorPublicationSettings node(boolean coSigning, boolean anchoring, boolean enabled, int minRetrievable,
                                          List<Store> stores, boolean pruning, boolean floor) {
        return new AnchorPublicationSettings(coSigning, anchoring, enabled, minRetrievable, stores, true, 600_000,
                600_000, pruning, floor, OptionalLong.empty());
    }

    static Store s3(String alias, boolean independent) {
        return new Store(alias, "s3", "s3/" + alias, independent);
    }

    static Store file(String alias) {
        return new Store(alias, Store.FILE, "file/" + alias, false);
    }

    static DataAvailability.Startup check(Map<String, String> settings, AnchorPublicationSettings node) {
        return check(settings, node, OptionalLong.empty());
    }

    static DataAvailability.Startup check(Map<String, String> settings, AnchorPublicationSettings node,
                                          OptionalLong anchorInterval) {
        return DataAvailability.check(parse(settings), Optional.of(node), settings, anchorInterval);
    }

    static Map<String, String> escapeHatch(String mode) {
        return with(AssetPaymentsForcedWithdrawalTest.dedicated(), "data-availability.mode", mode);
    }

    @Test
    void memberRetentionRefusesAPruningMemberWithoutTheAnchorFloor() {
        Map<String, String> settings = escapeHatch("member-retention");
        assertThat(check(settings, node(true, false, false, 2, List.of(), false, false)).warnings()).isEmpty();
        assertThatThrownBy(() -> check(settings, node(true, false, false, 2, List.of(), true, false)))
                .hasMessageContaining("yano.app-chain.state.proof-pruning.l1-stable-anchor-floor=true")
                .hasMessageContaining("yano.app-chain.machines.asset-payments.data-availability.mode=member-retention");
        assertThat(check(settings, node(true, false, false, 2, List.of(), true, true)).warnings()).isEmpty();
        // A follower that prunes is warned, not refused.
        assertThat(check(settings, node(false, false, false, 2, List.of(), true, false)).warnings())
                .singleElement().asString().contains("l1-stable-anchor-floor=true");
        // Stores configured anyway are ignored, with a warning.
        assertThat(check(settings, node(true, false, false, 2, List.of(s3("a", true)), false, false)).warnings())
                .singleElement().asString().contains("ignored");
    }

    @Test
    void outsidePublishedACoSigningNodeWithPublicationEnabledRefusesToStart() {
        for (String mode : List.of("member-retention", "none")) {
            assertThatThrownBy(() -> check(escapeHatch(mode), node(true, false, true, 2,
                    List.of(s3("a", true), s3("b", false)), false, false)))
                    .as(mode).hasMessageContaining("yano.app-chain.anchor.publication.enabled=false");
            // A follower's flag is not checked.
            assertThat(check(escapeHatch(mode), node(false, false, true, 2, List.of(), false, false)).warnings())
                    .isEmpty();
        }
    }

    @Test
    void noneOnlyWarns() {
        assertThat(check(escapeHatch("none"), node(true, true, false, 2, List.of(), true, false)).warnings())
                .singleElement().asString().contains("l1-stable-anchor-floor=true");
        assertThat(check(with(PaymentsHarness.settings(), "data-availability.mode", "none"),
                node(true, false, false, 2, List.of(), true, false)).warnings()).isEmpty();
    }

    @Test
    void publishedRefusesACoSignerThatCannotCheckPublication() {
        Map<String, String> settings = escapeHatch("published");
        List<Store> two = List.of(s3("a", true), s3("b", false));
        assertThatThrownBy(() -> check(settings, node(true, false, false, 2, two, false, false)))
                .hasMessageContaining("yano.app-chain.anchor.publication.enabled=true");
        assertThatThrownBy(() -> check(settings, node(true, false, true, 1, two, false, false)))
                .hasMessageContaining("yano.app-chain.anchor.publication.min-retrievable is 1");
        assertThatThrownBy(() -> check(settings, node(true, false, true, 2, List.of(s3("a", true)), false, false)))
                .hasMessageContaining("yano.app-chain.anchor.publication.stores names 1 distinct");
        assertThatThrownBy(() -> check(settings, node(true, false, true, 2, two, true, false)))
                .hasMessageContaining("yano.app-chain.state.proof-pruning.l1-stable-anchor-floor=true");
        // P4 wired the publication gate: a co-signer configured right starts, with no warning.
        assertThat(check(settings, node(true, false, true, 2,
                List.of(s3("a", true), s3("b", false), s3("c", false)), true, true)).warnings()).isEmpty();
        // Two stores with two required start too, with the one-outage warning.
        assertThat(check(settings, node(true, false, true, 2, two, false, false)).warnings())
                .singleElement().asString().contains("exactly");
        // A follower of a published chain starts.
        assertThat(check(settings, node(false, false, false, 2, List.of(), false, false)).warnings()).isEmpty();
    }

    @Test
    void publishedOnATestNetworkWarnsAndLabelsADemoSetup() {
        AnchorPublicationSettings files = node(false, false, true, 2, List.of(file("one"), file("two")), false,
                false);
        DataAvailability.Startup demo = check(escapeHatch("published"), files);
        assertThat(DataAvailability.notices(DataAvailability.Mode.PUBLISHED, Optional.of(files), false))
                .containsExactly(DataAvailability.FILE_ONLY, DataAvailability.NO_INDEPENDENT_STORE);
        assertThat(DataAvailability.notices(DataAvailability.Mode.PUBLISHED, Optional.of(files), true))
                .endsWith(DataAvailability.REDUCED);
        assertThat(DataAvailability.notices(DataAvailability.Mode.MEMBER_RETENTION, Optional.of(files), true))
                .isEmpty();
        assertThat(DataAvailability.notices(DataAvailability.Mode.PUBLISHED, Optional.of(node(false, false, false,
                2, List.of(), false, false)), false)).isEmpty();
        assertThat(demo.warnings()).hasSize(3).anyMatch(warning -> warning.contains("exactly"))
                .anyMatch(warning -> warning.contains("demos only"))
                .anyMatch(warning -> warning.contains(".independent=true"));
    }

    @Test
    void publishedOnAMainnetDomainNeedsAnIndependentStoreAndNeverCountsFileStores() {
        Map<String, String> mainnet = escapeHatch("published");
        mainnet.replaceAll((key, value) -> key.endsWith("domain.address-network-id") ? "1" : value);
        assertThat(parse(mainnet).addressNetworkId()).isEqualTo(DataAvailability.MAINNET_NETWORK_ID);
        assertThatThrownBy(() -> check(mainnet, node(true, false, true, 2, List.of(s3("a", false), s3("b", false)),
                false, false))).hasMessageContaining("mainnet domain")
                .hasMessageContaining(".independent=true");
        assertThatThrownBy(() -> check(mainnet, node(true, false, true, 2, List.of(s3("a", true), file("f")),
                false, false))).hasMessageContaining("1 distinct non-file store targets");
        // With an independent store and two counted targets, a mainnet co-signer starts.
        assertThat(check(mainnet, node(true, false, true, 2, List.of(s3("a", true), s3("b", false), s3("c", false)),
                false, false)).warnings()).isEmpty();
    }

    @Test
    void publishedChecksTheAnchoringNodesTimingAgainstTheEscapeHatch() {
        Map<String, String> settings = escapeHatch("published");
        List<Store> stores = List.of(s3("a", true), s3("b", false), s3("c", false));
        // The default 72 h timeouts leave 7.2 h for the cadence and the two timeouts.
        assertThat(check(settings, node(true, true, true, 2, stores, false, false),
                OptionalLong.of(3_600_000)).warnings()).isEmpty();
        assertThatThrownBy(() -> check(settings, node(true, true, true, 2, stores, false, false),
                OptionalLong.of(8 * 3_600_000L))).hasMessageContaining("anchor.max-interval-minutes")
                .hasMessageContaining("yano.app-chain.anchor.publication.publish-timeout-ms");
    }

    /** G12: startup, signing and backfill share one mainnet policy; a co-signer where they disagree refuses. */
    @Test
    void aCoSignerWhoseL1DisagreesWithTheDomainNetworkRefusesToStart() {
        List<Store> stores = List.of(s3("a", true), s3("b", false), s3("c", false));
        AnchorPublicationSettings onMainnet = new AnchorPublicationSettings(true, false, true, 2, stores, true,
                600_000, 600_000, false, false, OptionalLong.of(DataAvailability.MAINNET_PROTOCOL_MAGIC));
        assertThatThrownBy(() -> check(escapeHatch("published"), onMainnet))
                .hasMessageContaining("domain.address-network-id=0").hasMessageContaining("disagree on mainnet");
        Map<String, String> mainnet = escapeHatch("published");
        mainnet.replaceAll((key, value) -> key.endsWith("domain.address-network-id") ? "1" : value);
        assertThat(check(mainnet, onMainnet).warnings()).isEmpty();
        AnchorPublicationSettings onTestnet = new AnchorPublicationSettings(true, false, true, 2, stores, true,
                600_000, 600_000, false, false, OptionalLong.of(42));
        assertThatThrownBy(() -> check(mainnet, onTestnet)).hasMessageContaining("disagree on mainnet");
    }

    /** The one-outage warning counts distinct target ids, as reads do: two aliases of one target count once. */
    @Test
    void theStoreCountWarningCountsDistinctTargets() {
        Store first = new Store("a", "s3", "bucket-1", false);
        Store alias = new Store("a2", "s3", "bucket-1", true);
        Store second = new Store("b", "s3", "bucket-2", false);
        assertThat(check(escapeHatch("published"), node(true, false, true, 2, List.of(first, alias, second), false,
                false)).warnings()).anyMatch(warning -> warning.contains("names exactly"));
    }

    /** Trigger (c): the hint is the resume height only while the anchored status is PAUSED and the tip ACTIVE. */
    @Test
    void theTargetHintNamesTheResumeHeightOnlyForAnAnchoredPause() {
        AppStateMachine machine = PaymentsHarness.machine(escapeHatch("published"));
        byte[] key = AssetPaymentsContract.domainStatusKey();
        AppStateReader paused = reader(key, new DomainStatusV1(DomainStatusV1.Status.PAUSED, 3, 0, 0).encode());
        AppStateReader active = reader(key, new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 9, 0, 0).encode());
        AppStateReader activeEarlier = reader(key, new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 0, 0, 0)
                .encode());
        assertThat(machine.anchorTargetHint(active, paused, 5)).hasValue(9);
        assertThat(machine.anchorTargetHint(active, activeEarlier, 5)).as("paused and resumed after the anchor")
                .isEmpty();
        assertThat(machine.anchorTargetHint(paused, paused, 5)).isEmpty();
        assertThat(PaymentsHarness.machine(escapeHatch("member-retention")).anchorTargetHint(active, paused, 5))
                .isEmpty();
    }

    private static AppStateReader reader(byte[] key, byte[] value) {
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] requested) {
                return Arrays.equals(requested, key) ? Optional.of(value.clone()) : Optional.empty();
            }

            @Override
            public byte[] stateRoot() {
                return new byte[32];
            }
        };
    }

    // ------------------------------------------------------------------ the trust label (D8g §9, D18)

    @Test
    void theDataAvailabilityViewIsGenesisDerivedOnly() {
        PaymentsHarness harness = new PaymentsHarness(PaymentsHarness.settings());
        var view = PaymentsViewQueries.DataAvailabilityView.decode(harness.query(
                PaymentsViewQueries.DATA_AVAILABILITY, new byte[0]));
        assertThat(view).isEqualTo(new PaymentsViewQueries.DataAvailabilityView("member-retention",
                "MEMBER_RETENTION", 86_400, "forever"));
        assertThat(DataAvailability.Mode.NONE.label()).isEqualTo("OPERATORS_ONLY");
        assertThat(DataAvailability.Mode.PUBLISHED.meaning()).contains("every operator gone");
    }
}
