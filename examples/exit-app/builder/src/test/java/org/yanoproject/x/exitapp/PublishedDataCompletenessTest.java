package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineProvider;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcomeCommitment;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * ADR-059 D8g §7 (r28), M4a criterion (12): exit discovery from published data alone. The node here serves only what a
 * {@code published} chain discloses: proofs of disclosed keys ({@link TestChain.FakeNodes}, which every exit-app test
 * uses, so every exit builder already runs under this rule), and the ledger's own query views evaluated over the
 * disclosed state only, with no domain API. A read of any redacted key fails. With one {@code RESERVED} and one
 * {@code PAID} claim paying the wallet, discovery lists the first and not the second, standalone and in a composite.
 */
class PublishedDataCompletenessTest {

    /** The ledger's machine, for its query views only (its settings need just a domain and one vault). */
    static AppStateMachine ledger(ExitAppFixtures.Dedicated d) {
        Map<String, String> settings = new LinkedHashMap<>();
        String m = "machines.asset-payments.";
        settings.put(m + "domain.address-network-id", "0");
        settings.put(m + "domain.network-magic", "42");
        settings.put(m + "domain.genesis-id", GENESIS.hex());
        settings.put(m + "deposit-observer-id", "deposits");
        settings.put(m + "payout-observer-id", "payouts");
        settings.put(m + "vaults.0.asset", "lovelace");
        settings.put(m + "vaults.0.script-hash", Codec.hex(d.pins().vaultScriptHash()));
        settings.put(m + "vaults.0.address", Codec.bech32(d.pins().vaultAddress()));
        int message = 64 * 1024;
        AppChainConsensusProfile profile = new AppChainConsensusProfile(AppChainConsensusProfile.SCHEMA_VERSION,
                message, 100, message + AppChainConfig.BLOCK_ENVELOPE_HEADROOM_BYTES
                + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES, 1, 1,
                AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS, false, false, 0, 0, 0, 0,
                FinalityGate.APP_FINAL, EffectOutcomeCommitment.PER_EFFECT, false, List.of());
        return new AssetPaymentsStateMachineProvider().create(new AppStateMachineContext() {
            @Override public String chainId() { return "payments-1"; }
            @Override public Map<String, String> settings() { return settings; }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() { return Optional.of(profile); }
        });
    }

    /** Published data as a node: disclosed proofs, the ledger's views over disclosed state, no domain API. */
    static final class PublishedNodes implements Nodes {
        final ExitAppFixtures.Dedicated world;
        final TestChain.FakeNodes proofs;
        final AppStateMachine ledger;
        final List<String> reads = new ArrayList<>();

        PublishedNodes(ExitAppFixtures.Dedicated world) {
            this.world = world;
            this.proofs = new TestChain.FakeNodes(world);
            this.ledger = ledger(world);
        }

        @Override public boolean configured() { return true; }

        @Override
        public Optional<JsonNode> proof(long height, byte[] key) {
            return proofs.proof(height, key);
        }

        @Override
        public Optional<byte[]> query(String path, byte[] params) {
            ProofKeyLayout layout = world.layout();
            return Optional.of(ledger.query(path, params, new AppQueryContext() {
                @Override
                public Optional<byte[]> get(byte[] localKey) {
                    byte[] physical = layout.physicalKey(localKey);
                    Disclosure.requireDisclosed(physical);
                    reads.add(Codec.hex(physical));
                    return world.nativeProof(physical, 0).map(proof -> proof.value());
                }
                @Override public byte[] stateRoot() { return world.root(); }
                @Override public long committedHeight() { return 1_001; }
            }));
        }

        /** Offline: published data has no domain API, so the account listing is not available. */
        @Override
        public Optional<JsonNode> plugin(String path) {
            return Optional.empty();
        }
    }

    /** The newest claims a node scan reads; the fixture's reserved claim lies past them (Codex D10). */
    static final int SCAN_LIMIT = 4;

    /**
     * One RESERVED and one PAID claim, each with its status, and the claim sequence and index the ledger keeps. The
     * reserved claim is the oldest, past the newest {@link #SCAN_LIMIT} entries: index entries 2.. name claims of
     * other wallets that published data no longer holds.
     */
    static List<ClaimLeafV1> claims(ExitAppFixtures.Dedicated d) {
        ClaimLeafV1 reserved = d.claim(5, 1);
        ClaimLeafV1 paid = d.claim(6, 2);
        ProofKeyLayout layout = d.layout();
        PayoutConfirmation keys = new PayoutConfirmation(AssetPaymentsContract.PREFIX, "payouts", DOMAIN, DAY,
                vault -> Optional.empty());
        d.put(layout.physicalKey(keys.claimStatusKey(reserved.claimId())),
                SettlementRecords.ClaimStatusV1.reserved(reserved.claimId(), 900).encode());
        d.put(layout.physicalKey(keys.claimStatusKey(paid.claimId())), SettlementRecords.ClaimStatusV1
                .reserved(paid.claimId(), 900).resolve(SettlementRecords.ClaimStatus.PAID,
                        Hash32.of(filled(32, 0x7a)), 950).encode());
        long total = SCAN_LIMIT + 4;
        d.put(layout.physicalKey(AssetPaymentsContract.claimSequenceKey()), PaymentsRecords.encodeU64s(total));
        d.put(layout.physicalKey(AssetPaymentsContract.claimIndexKey(0)), reserved.claimId().bytes());
        d.put(layout.physicalKey(AssetPaymentsContract.claimIndexKey(1)), paid.claimId().bytes());
        for (long i = 2; i < total; i++) {
            d.put(layout.physicalKey(AssetPaymentsContract.claimIndexKey(i)), filled(32, 0x40 + (int) i));
        }
        d.anchor(List.of(reserved, paid), 1_001);
        return List.of(reserved, paid);
    }

    void discoversTheReservedClaimAndNotThePaidOne(ExitAppFixtures.Dedicated d) {
        List<ClaimLeafV1> claims = claims(d);
        ClaimLeafV1 reserved = claims.get(0);
        ClaimLeafV1 paid = claims.get(1);
        ExitPlanner planner = new ExitPlanner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d), () -> NOW_MS + 30_000,
                new ExitPlanner.Settings(ExitPlanner.Settings.DEFAULT.shardMaxSteps(), SCAN_LIMIT,
                        ExitPlanner.Settings.DEFAULT.fundingTarget(), ExitPlanner.Settings.DEFAULT.maxFundingInputs()));
        PublishedNodes published = new PublishedNodes(d);
        WalletIdentity wallet = WalletIdentity.of(List.of(reserved.recipient(), paid.recipient()), 0, List.of());

        ObjectNode result = new Discovery(planner).discover(wallet, new Proofs(Optional.empty(), published));

        assertThat(DiscoveryTest.exits(result, "EXIT_CLAIM")).extracting(exit -> exit.path("action")
                .path("claimId").asText()).containsExactly(reserved.claimId().hex());
        // The listing came from published data, the whole index paged: the claim sequence, index, leaves and statuses.
        ProofKeyLayout layout = d.layout();
        assertThat(published.reads).contains(Codec.hex(layout.physicalKey(AssetPaymentsContract.claimSequenceKey())),
                Codec.hex(layout.physicalKey(AssetPaymentsContract.claimIndexKey(0))),
                Codec.hex(Codec.concat(layout.claimKeyPrefix(), paid.claimId().bytes())));
    }

    @Test
    void offlineDiscoveryListsAReservedClaimAndExcludesAPaidOne() {
        discoversTheReservedClaimAndNotThePaidOne(new ExitAppFixtures.Dedicated(TOKEN));
    }

    @Test
    void offlineDiscoveryInACompositeReadsOnlyTheComponentsDisclosedKeys() {
        discoversTheReservedClaimAndNotThePaidOne(new ExitAppFixtures.Dedicated(TOKEN,
                ProofKeyLayout.composite("payments")));
    }

    @Test
    void aReadOfARedactedKeyFails() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        PublishedNodes published = new PublishedNodes(d);
        Hash32 id = Hash32.of(filled(32, 0x31));
        assertThatThrownBy(() -> published.proof(1_001, AssetPaymentsContract.intentMarkerKey(id)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("redacts");
        assertThatThrownBy(() -> published.proof(1_001, AssetPaymentsContract.receiptKey(id)))
                .isInstanceOf(AssertionError.class);
        // The node-side account listing reads settlement batches, which are redacted: offline it is not served, and
        // discovery scans the disclosed claims instead.
        assertThatThrownBy(() -> published.query("asset-payments/intent-used", id.bytes()))
                .isInstanceOf(AssertionError.class);
        // Every rule the ledger declares is one this test enforces.
        assertThat(ledger(d).publicStatePrefixes()).allMatch(rule -> Disclosure.RULES.rules().contains(rule));
    }
}
