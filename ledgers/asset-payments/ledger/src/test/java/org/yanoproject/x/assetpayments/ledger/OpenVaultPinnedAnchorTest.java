package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-065 genesis cross-checks of the observers and the settlement executor that the open vault's gate, freeze and
 * scripts depend on: C2 (O5) the anchor observer watches the pinned anchor, unconditionally; Q2 the exit-mode observer
 * watches the vault scripts' exit-mode thread; O8 the bootstrap observer watches this domain and open vault; Q3 the
 * executor's open vault, its continuation floor included, is the genesis one; Q4 an omitted backend is aiken.
 */
class OpenVaultPinnedAnchorTest {
    static final String E = AssetPaymentsSettings.EXECUTOR;

    static Map<String, String> settings() {
        return new LinkedHashMap<>(OpenVaultFixture.openSettings());
    }

    static void valid(Map<String, String> settings) {
        assertThatCode(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, settings)).doesNotThrowAnyException();
    }

    static void invalid(Map<String, String> settings, String message) {
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, settings))
                .hasMessageContaining(message);
    }

    @Test
    void theAnchorObserverMustWatchThePinnedIdentityUnconditionally() {
        valid(settings());
        Map<String, String> unpinned = settings();
        unpinned.keySet().removeIf(key -> key.startsWith("anchor-profile.pinned."));
        invalid(unpinned, "anchor-profile.pinned");
        Map<String, String> unwatched = settings();
        unwatched.keySet().removeIf(key -> key.startsWith("observers." + OpenVaultFixture.ANCHOR + ".anchor."));
        invalid(unwatched, "anchor-profile.pinned");
        Map<String, String> other = settings();
        other.put("anchor-profile.pinned.script-hash", "53".repeat(28));
        invalid(other, "script-hash");
        // Hex pins compare case-insensitively, as the handoff gate's do.
        Map<String, String> upper = settings();
        upper.put("anchor-profile.pinned.genesis-id", "33".repeat(32).toUpperCase());
        valid(upper);
    }

    @Test
    void theExitModeObserverMustWatchTheVaultScriptsThread() {
        Map<String, String> missing = settings();
        missing.remove("observers." + OpenVaultFixture.EXIT + ".exit-mode.policy-id");
        invalid(missing, "exit-mode.policy-id is required");
        Map<String, String> executor = withExecutor(settings());
        valid(executor);
        executor.put(E + "exit-mode.script-hash", "32".repeat(28));
        invalid(executor, "exit-mode thread");
    }

    @Test
    void theBootstrapObserverMustWatchThisDomainAndOpenVault() {
        Map<String, String> shard = settings();
        shard.put("observers." + OpenVaultFixture.BOOTSTRAP + ".open-vault.shard-policy", "aa".repeat(28));
        invalid(shard, "open-vault.shard-policy");
        Map<String, String> address = settings();
        address.put("observers." + OpenVaultFixture.BOOTSTRAP + ".open-vault.shard-address",
                OpenVaultFixture.OPEN_ADDRESS);
        invalid(address, "open-vault.shard-address");
        Map<String, String> domain = settings();
        domain.put("observers." + OpenVaultFixture.BOOTSTRAP + ".domain.chain-id", "other");
        invalid(domain, "domain.chain-id");
    }

    static Map<String, String> withExecutor(Map<String, String> settings) {
        String m = "machines.asset-payments.open-vault.";
        for (String key : new String[] {"script-hash", "address", "shard-policy", "shard-address", "backend",
                "continuation-floor"}) {
            String value = settings.get(m + key);
            if (value != null) settings.put(E + "open-vault." + key, value);
        }
        settings.put(E + "exit-mode.policy-id", OpenVaultFixture.EXIT_POLICY);
        settings.put(E + "exit-mode.script-hash", OpenVaultFixture.EXIT_SCRIPT);
        settings.put(E + "forced-inbox.policy-id", OpenVaultFixture.INBOX_POLICY);
        OpenVaultFixture.ANCHOR_IDENTITY.forEach((key, value) -> settings.put(E + "anchor." + key, value));
        return settings;
    }

    /** Q3 (O1): a genesis floor of 2 ADA against an executor (and so a script) built for 5 ADA is refused. */
    @Test
    void theGenesisFloorIsBoundToTheExecutorsScriptFloor() {
        Map<String, String> settings = withExecutor(settings());
        settings.put("machines.asset-payments.open-vault.continuation-floor", "2400000");
        settings.put(E + "open-vault.continuation-floor", "2400000");
        valid(settings);
        settings.put(E + "open-vault.continuation-floor", "5000000");
        invalid(settings, "open-vault.continuation-floor");
        Map<String, String> script = withExecutor(settings());
        script.put(E + "open-vault.script-hash", "0d".repeat(28));
        invalid(script, "open-vault.script-hash");
    }

    /** Q4: a genesis, its observers and its executor that all omit the backend agree on aiken. */
    @Test
    void anOmittedBackendIsAikenEverywhere() {
        Map<String, String> settings = withExecutor(settings());
        settings.keySet().removeIf(key -> key.endsWith("open-vault.backend"));
        valid(settings);
        assertThatCode(() -> {
            AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, settings);
            if (!parsed.openVault().orElseThrow().backend().equals("aiken")) throw new AssertionError("backend");
            AssetPaymentsSettings explicit = AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, withExecutor(settings()));
            if (!parsed.digest().equals(explicit.digest())) throw new AssertionError("digest");
        }).doesNotThrowAnyException();
        Map<String, String> julc = withExecutor(settings());
        julc.keySet().removeIf(key -> key.endsWith("open-vault.backend"));
        julc.put(E + "open-vault.backend", "julc");
        invalid(julc, "open-vault.backend");
    }

    /** Q12: a node that settles an open-vault chain must configure the executor's open-vault block. */
    @Test
    void aSettlingNodeMustConfigureTheOpenVault() {
        Map<String, String> settings = withExecutor(settings());
        settings.keySet().removeIf(key -> key.startsWith(E + "open-vault."));
        invalid(settings, "open-vault.* is required");
        // A node without the executor at all is not settling: no requirement.
        Map<String, String> none = settings();
        valid(none);
    }

    /** Q13: the executor's anchor pins, from which it derives the open vault, are the chain's pinned anchor. */
    @Test
    void theExecutorsAnchorIsThePinnedAnchor() {
        Map<String, String> settings = withExecutor(settings());
        settings.put(E + "anchor.format-fingerprint", "45".repeat(32));
        invalid(settings, "anchor.format-fingerprint");
        Map<String, String> upper = withExecutor(settings());
        upper.put(E + "anchor.script-hash", "52".repeat(28).toUpperCase());
        valid(upper);
    }

    /** Q22 (O12): numbers compare as parsed integers; a blank address names the missing key. */
    @Test
    void numericSettingsCompareAsNumbersAndBlanksAreNamed() {
        Map<String, String> padded = withExecutor(settings());
        padded.put(E + "open-vault.continuation-floor", "0" + padded.get(E + "open-vault.continuation-floor"));
        valid(padded);
        Map<String, String> blank = withExecutor(settings());
        blank.put(E + "open-vault.address", " ");
        invalid(blank, "open-vault.address is required");
        Map<String, String> word = withExecutor(settings());
        word.put(E + "open-vault.continuation-floor", "two");
        invalid(word, "must be an integer");
    }
}
