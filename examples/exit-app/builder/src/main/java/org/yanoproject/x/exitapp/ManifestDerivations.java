package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.yanoproject.x.assets.cardano.support.settlement.EscapeHatchScripts;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The checks that re-derive a pinned script from its parameters, as the deployment tooling and the node do at startup
 * ({@code gw derive}, FW1 {@link EscapeHatchScripts}, {@link OpenVaultBackend}, {@link ProgrammableBackend}): the
 * forced inbox and the exit-mode thread validator, each dedicated vault, the open vault and its exit delegate, and
 * each CIP-113 vault's {@code h} and {@code e}. Together with {@link Deployment#of} (ids, addresses, shard scripts)
 * this binds every pinned hash the builder relies on to the deployment's parameters. It also applies the exit-mode
 * and inbox validators the user transactions carry as witness scripts.
 */
public final class ManifestDerivations {
    private static final String TEMPLATES = "META-INF/yano/exit-app/templates/";
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

    private ManifestDerivations() {
    }

    /** Every derivation that disagrees with the manifest; empty when all agree. */
    public static List<String> problems(Deployment deployment) {
        List<String> problems = new ArrayList<>();
        ExitManifest manifest = deployment.manifest();
        ExitManifest.ExitMode exit = manifest.exitMode();
        try {
            EscapeHatchScripts.requireDerived(escapeParameters(deployment), deployment.exitPins().exitScriptHash());
        } catch (RuntimeException mismatch) {
            problems.add("exitMode/forcedInbox: " + mismatch.getMessage());
        }
        for (Deployment.Dedicated d : deployment.dedicated()) {
            try {
                String derived = JulcScriptAdapter.scriptHash(dedicatedVault(deployment, d.pins()));
                if (!derived.equals(Codec.hex(d.pins().vaultScriptHash()))) {
                    problems.add("dedicatedVaults[index " + d.index() + "].scriptHash: the vault derived from its"
                            + " parameters is " + derived);
                }
            } catch (RuntimeException unavailable) {
                problems.add("dedicatedVaults[index " + d.index() + "]: " + unavailable.getMessage());
            }
        }
        deployment.open().ifPresent(open -> {
            try {
                open.pins().open().backend().requireDerived(openParameters(deployment), open.pins().scriptHash(),
                        open.pins().open().exitDelegateHash());
            } catch (RuntimeException mismatch) {
                problems.add("openVault: " + mismatch.getMessage());
            }
        });
        for (Deployment.Cip113 c : deployment.cip113()) {
            VaultPins pins = c.pins();
            VaultPins.Programmable p = pins.programmable().orElseThrow();
            ExitManifest.Cip113Vault v = manifest.cip113Vaults().stream().filter(x -> x.index() == c.index())
                    .findFirst().orElseThrow();
            try {
                p.backend().requireDerived(new ProgrammableBackend.Parameters(deployment.domainId(), pins.asset(),
                        v.ordinal(), deployment.networkId(), pins.anchor(), pins.shardPolicyId(),
                        pins.exitModePolicyId(), pins.exitModeScriptHash(), pins.claimKeyPrefix(),
                        pins.depositKeyPrefix(), deployment.exitPrefix(), pins.domainStatusKey(),
                        pins.maxSettleBatch(), pins.maxExitBatch(), pins.continuationFloor(),
                        manifest.profile().exitDelayFloorMs(), manifest.profile().exitDelayCeilingMs(),
                        exit.maxPauseMs(), p.deployment().plbHash(), p.deployment().maxInlineDatumBytes()),
                        pins.vaultScriptHash(), p.exitDelegateHash());
            } catch (RuntimeException mismatch) {
                problems.add("cip113Vaults[index " + c.index() + "]: " + mismatch.getMessage());
            }
        }
        return problems;
    }

    /**
     * The applied exit-mode thread validator and forced inbox of {@code deployment}, each checked against its pinned
     * hash: the scripts {@code EnterExitMode} and the forced requests carry when the manifest pins no reference script.
     */
    public static Deployment.EscapeScripts escapeScripts(ExitManifest manifest) {
        Deployment unchecked = Deployment.of(manifest, Deployment.EscapeScripts.NONE);
        VaultPins.Anchor a = unchecked.anchor();
        PlutusData[] anchor = anchorData(a);
        var exitPins = unchecked.exitPins();
        List<PlutusData> exit = new ArrayList<>(List.of(PlutusData.bytes(exitPins.exitPolicyId())));
        exit.addAll(List.of(anchor));
        exit.addAll(List.of(PlutusData.bytes(exitPins.inboxPolicyId()),
                PlutusData.integer(exitPins.heartbeatTimeoutMs()), PlutusData.integer(exitPins.forcedDeadlineMs()),
                PlutusData.integer(exitPins.maxPauseMs()), PlutusData.bytes(exitPins.forcedKeyPrefix()),
                PlutusData.bytes(exitPins.domainStatusKey())));
        Program exitProgram = template("ExitModeThreadValidator").applyParams(exit.toArray(PlutusData[]::new));
        List<PlutusData> inbox = new ArrayList<>(List.of(PlutusData.bytes(unchecked.domainId().bytes())));
        inbox.addAll(List.of(anchor));
        inbox.addAll(List.of(PlutusData.bytes(exitPins.exitPolicyId()), PlutusData.bytes(exitPins.forcedKeyPrefix()),
                PlutusData.integer(manifest.forcedInbox().maxMintWindowMs())));
        Program inboxProgram = template("ForcedInboxValidator").applyParams(inbox.toArray(PlutusData[]::new));
        Optional<PlutusV3Script> exitScript = Optional.empty();
        Optional<PlutusV3Script> inboxScript = Optional.empty();
        if (JulcScriptAdapter.scriptHash(exitProgram).equals(Codec.hex(exitPins.exitScriptHash()))) {
            exitScript = Optional.of(JulcScriptAdapter.fromProgram(exitProgram));
        }
        if (JulcScriptAdapter.scriptHash(inboxProgram).equals(Codec.hex(exitPins.inboxPolicyId()))) {
            inboxScript = Optional.of(JulcScriptAdapter.fromProgram(inboxProgram));
        }
        return new Deployment.EscapeScripts(exitScript, inboxScript);
    }

    static EscapeHatchScripts.Parameters escapeParameters(Deployment deployment) {
        var exitPins = deployment.exitPins();
        return new EscapeHatchScripts.Parameters(deployment.domainId(), deployment.anchor(), exitPins.exitPolicyId(),
                exitPins.inboxPolicyId(), exitPins.heartbeatTimeoutMs(), exitPins.forcedDeadlineMs(),
                exitPins.maxPauseMs(), exitPins.forcedKeyPrefix(), exitPins.domainStatusKey(),
                deployment.manifest().forcedInbox().maxMintWindowMs());
    }

    static OpenVaultBackend.Parameters openParameters(Deployment deployment) {
        var pins = deployment.open().orElseThrow().pins();
        ExitManifest manifest = deployment.manifest();
        return new OpenVaultBackend.Parameters(deployment.domainId(), deployment.networkId(), deployment.anchor(),
                pins.shardPolicyId(), pins.exitModePolicyId(), pins.exitModeScriptHash(), pins.claimKeyPrefix(),
                pins.depositKeyPrefix(), pins.exitKeyPrefix(), pins.domainStatusKey(), pins.maxSettleBatch(),
                pins.maxExitBatch(), pins.continuationFloor(), manifest.profile().exitDelayFloorMs(),
                manifest.profile().exitDelayCeilingMs(), pins.maxPauseMs());
    }

    /** {@code AssetVaultValidator} applied with a dedicated vault's parameters, in the D4 order. */
    static Program dedicatedVault(Deployment deployment, VaultPins pins) {
        ExitManifest manifest = deployment.manifest();
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(deployment.domainId().bytes()),
                PlutusData.bytes(pins.asset().policyId()), PlutusData.bytes(pins.asset().assetName()),
                PlutusData.integer(0), PlutusData.integer(deployment.networkId())));
        params.addAll(List.of(anchorData(pins.anchor())));
        params.addAll(List.of(PlutusData.bytes(pins.shardPolicyId()), PlutusData.bytes(pins.exitModePolicyId()),
                PlutusData.bytes(pins.exitModeScriptHash()), PlutusData.bytes(pins.claimKeyPrefix()),
                PlutusData.bytes(pins.depositKeyPrefix()), PlutusData.bytes(deployment.exitPrefix()),
                PlutusData.bytes(pins.domainStatusKey()), PlutusData.integer(pins.maxSettleBatch()),
                PlutusData.integer(pins.maxExitBatch()), PlutusData.integer(pins.continuationFloor().longValueExact()),
                PlutusData.integer(manifest.profile().exitDelayFloorMs()),
                PlutusData.integer(manifest.profile().exitDelayCeilingMs()), PlutusData.integer(pins.maxPauseMs())));
        return template("AssetVaultValidator").applyParams(params.toArray(PlutusData[]::new));
    }

    private static PlutusData[] anchorData(VaultPins.Anchor a) {
        return new PlutusData[] {PlutusData.bytes(a.threadPolicyId()), PlutusData.bytes(a.threadAssetName()),
                PlutusData.bytes(a.scriptHash()), PlutusData.bytes(a.genesisId()), PlutusData.bytes(a.applicationId()),
                PlutusData.bytes(a.commitmentProfile()), PlutusData.bytes(a.formatFingerprint())};
    }

    private static Program template(String name) {
        String resource = TEMPLATES + name + ".plutus.json";
        try (InputStream in = Objects.requireNonNull(ManifestDerivations.class.getClassLoader()
                .getResourceAsStream(resource), resource)) {
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }
}
