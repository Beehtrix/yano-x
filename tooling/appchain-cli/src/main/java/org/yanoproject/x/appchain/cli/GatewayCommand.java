package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.SealedApp;

import com.bloxbean.cardano.client.common.model.Network;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.formats.Ed25519;
import org.yanoproject.x.appchain.gateway.BlockfrostL1;
import org.yanoproject.x.appchain.gateway.Deployment;
import org.yanoproject.x.appchain.gateway.DeploymentRecord;
import org.yanoproject.x.appchain.gateway.GatewayL1;
import org.yanoproject.x.appchain.gateway.Journal;
import org.yanoproject.x.appchain.gateway.SealedPlan;
import org.yanoproject.x.appchain.gateway.StepRunner;
import org.yanoproject.x.appchain.gateway.TxBuilder;
import org.yanoproject.x.appchain.gateway.Verification;
import org.yanoproject.x.appchain.gateway.Wallets;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;

import java.io.IOException;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * {@code gateway prepare | deploy | verify} (ADR-072 D5, D9): the asset gateway's L1 steps around the ceremony. The
 * lead prepares the seed transaction before {@code seal} and deploys after {@code anchor}; every operator verifies the
 * deploy record with its own node. Every paying step reads L1 first, persists its signed transaction before broadcast
 * and can be run again (I75); nothing is paid on a public network without the operator's confirmation (I76).
 */
final class GatewayCommand {
    static final String USAGE = "yano.sh appchain gateway prepare <app>.draft.yaml [--chain <id>] [--l1 <url>] [--yes]"
            + " | deploy [<app>] [--chain <id>] [--l1 <url>] [--output <dir>] [--anchor-bootstrap <tx>] [--yes]"
            + " | verify <app>.<chain>.gateway.json [--l1 <url>] [--timeout <seconds>]"
            + " | role owner|relayer [<app>] [--chain <id>] [--l1 <url>]"
            + " | manifest [<app>] [--chain <id>] [--output <dir>]  [--node-dir <dir>]";
    static final String DEPLOYER_KEY = "gateway.key";
    static final String ANCHOR_KEY = "anchor.key";
    /** The settlement fee wallet {@code gateway role} creates (ADR-072 D5 step 10). */
    static final String FEE_KEY = "settlement-fee.key";
    /** What {@code gateway role} funds the fee wallet with on DevKit, and asks for elsewhere, in ADA. */
    static final long FEE_WALLET_ADA = 50;
    /** Faucet headroom for fees on DevKit, in ADA. */
    static final long FEE_HEADROOM_ADA = 20;

    private final Terminal terminal;
    private final Distribution distribution;
    private StepRunner.Listener listener;

    GatewayCommand(Terminal terminal, Distribution distribution) {
        this.terminal = terminal;
        this.distribution = distribution;
        this.listener = (step, event, hash) -> terminal.say("  " + step + ": " + event + " " + hash);
    }

    /** Tests stop a run at a step event, as a crash would. */
    GatewayCommand listener(StepRunner.Listener value) {
        StepRunner.Listener print = this.listener;
        this.listener = (step, event, hash) -> {
            print.on(step, event, hash);
            value.on(step, event, hash);
        };
        return this;
    }

    int run(String[] arguments) throws IOException {
        if (arguments.length == 0) throw CliException.usage(USAGE);
        String[] rest = java.util.Arrays.copyOfRange(arguments, 1, arguments.length);
        Args args = new Args(rest, Set.of("chain", "node-dir", "l1", "output", "timeout", "anchor-bootstrap"), Set.of("yes"));
        NodeDir node = new NodeDir(args.path("node-dir", NodeDir.defaultDir()));
        return switch (arguments[0]) {
            case "prepare" -> prepare(node, args);
            case "deploy" -> deploy(node, args);
            case "verify" -> verify(node, args);
            case "role" -> role(node, args);
            case "manifest" -> manifest(node, args);
            default -> throw CliException.usage(USAGE);
        };
    }

    // ------------------------------------------------------------------ prepare

    private int prepare(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        if (args.positional(0) == null) throw CliException.usage(USAGE);
        Path draftFile = Path.of(args.positional(0));
        Draft draft = Draft.parse(NodeDir.read(draftFile));
        Draft.Chain chain = plannedChain(draft, args.value("chain"));
        JsonNode plan = chain.gateway();
        if (plan.has("open-vault")) {
            throw CliException.failure("gateway prepare deploys dedicated vaults; this plan has an open vault, which"
                    + " a later release deploys");
        }
        int vaults = plan.path("vaults").size();
        if (vaults == 0) throw CliException.failure("Chain " + chain.id() + "'s gateway plan has no vaults");
        int seedOutputs = 2 + vaults;
        node.requireIdentity();
        if (!node.requireIdentity().name().equals(draft.lead())) {
            throw CliException.failure("The lead (" + draft.lead() + ") prepares the seed transaction, on its own node");
        }
        Network network = network(draft.network(), magic(draft.network()));
        Wallets.Wallet deployer = wallet(node, DEPLOYER_KEY, network, "gateway deployer");
        Wallets.Wallet anchor = wallet(node, ANCHOR_KEY, network, "anchor");
        BlockfrostL1 l1 = l1(draft.network(), args.value("l1"));
        Journal record = Journal.open(JoinCommand.prepareRecord(node, draft.name(), chain.id()));
        String recordedOutputs = record.field("seedOutputs").orElse(null);
        if (record.field("seedTx").isPresent() && !Integer.toString(seedOutputs).equals(recordedOutputs)) {
            throw CliException.failure("The prepare record " + JoinCommand.prepareRecord(node, draft.name(), chain.id())
                    + " holds a seed transaction for " + recordedOutputs + " seed outputs; this plan needs "
                    + seedOutputs + ". Prepare a new draft for the changed plan (nothing was deleted)");
        }
        // I74: every seed this node's deployer wallet still holds for any prepared ceremony stays out of selection.
        Set<String> reserved = reservedSeeds(node);

        BigInteger seedCost = Deployment.seedCost(seedOutputs);
        terminal.say("Gateway deployer wallet: " + deployer.address());
        terminal.say("Anchor wallet:           " + anchor.address() + "  (receives seed output 0, the anchor thread's"
                + " seed)");
        terminal.say("The seed transaction makes " + seedOutputs + " seed outputs (" + ada(seedCost) + " ADA plus the"
                + " fee); gateway deploy later pays about " + ada(deployEstimate(vaults)) + " ADA for the reference"
                + " scripts and floor top-ups.");
        // D9: a seed transaction already on L1, from the record or from the draft (a lost record), is reused only when
        // its outputs are this plan's seed outputs.
        String candidate = record.field("seedTx").orElse(plan.path("seed-tx").asText(null));
        java.util.Optional<GatewayL1.Transaction> landed = candidate == null || candidate.isBlank()
                ? java.util.Optional.empty() : l1.transaction(candidate);
        if (landed.isPresent()) {
            java.util.Optional<String> mismatch = Deployment.seedMismatch(landed.get(), anchor.address(),
                    deployer.address(), seedOutputs);
            if (mismatch.isPresent()) {
                throw CliException.failure("The recorded seed transaction does not fit this plan: " + mismatch.get()
                        + ". Prepare a new draft for the changed plan (nothing was deleted)");
            }
        } else {
            BigInteger needed = seedCost.add(deployEstimate(vaults));
            fund(draft.network(), l1, deployer, needed, reserved, args);
        }
        int depth = DevKit.is(draft.network()) || "devnet".equals(draft.network()) ? 2 : 36;
        StepRunner runner = new StepRunner(l1, record, depth, 2000, timeout(args), (step, event, hash) -> {
            if (StepRunner.PERSISTED.equals(event)) {
                record.field("seedOutputs", Integer.toString(seedOutputs));
                record.field("seedTx", hash);
            }
            listener.on(step, event, hash);
        });
        TxBuilder builder = new TxBuilder(l1.backend(), reserved, ttlSlots(draft.network()));
        StepRunner.Step step = Deployment.seed(l1, builder, deployer, anchor.address(), seedOutputs);
        if (landed.isPresent()) {
            String found = landed.get().hash();
            step = new StepRunner.Step(step.name(), () -> java.util.Optional.of(found), step.conflict(), step.build());
            record.field("seedOutputs", Integer.toString(seedOutputs));
        }
        String seedTx;
        try {
            seedTx = runner.run(step);
        } catch (StepRunner.StepRefused | IllegalStateException | IllegalArgumentException refused) {
            throw CliException.failure("The seed transaction is not done: " + refused.getMessage());
        }
        record.field("seedTx", seedTx);
        ObjectNode updated = ((ObjectNode) plan.deepCopy()).put("seed-tx", seedTx);
        List<Draft.Chain> chains = new ArrayList<>();
        for (Draft.Chain other : draft.chains()) {
            chains.add(other.id().equals(chain.id()) ? other.withGateway(updated) : other);
        }
        NodeDir.write(draftFile, new Draft(draft.name(), draft.invite(), draft.network(), draft.operators(),
                draft.threshold(), draft.membership(), draft.sequencing(), chains).toYaml());
        terminal.ok("Seed transaction " + seedTx + " is stable; wrote seed-tx into " + draftFile.getFileName());
        terminal.next("the coordinator seals:  yano.sh appchain seal " + draftFile.getFileName());
        return 0;
    }

    // ------------------------------------------------------------------ deploy

    private int deploy(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        SealedApp app = args.positional(0) == null ? node.onlyApp() : node.app(args.positional(0));
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, args.value("chain"));
        if (!node.requireIdentity().name().equals(genesis.lead())) {
            throw CliException.failure("The lead (" + genesis.lead() + ") deploys the gateway with its deployer wallet");
        }
        long magic = magic(genesis.network());
        GatewayDerivation.Derived derived = derived(genesis, chain, magic);
        Network network = network(genesis.network(), magic);
        Path deployerKey = node.path("secrets", DEPLOYER_KEY);
        if (!Files.isRegularFile(deployerKey)) {
            throw CliException.failure("This node has no deployer wallet (" + deployerKey + "); the node that ran"
                    + " gateway prepare deploys");
        }
        Wallets.Wallet deployer = wallet(node, DEPLOYER_KEY, network, "gateway deployer");
        BlockfrostL1 l1 = l1(genesis.network(), args.value("l1"));
        Set<String> seeds = new java.util.LinkedHashSet<>(Deployment.seeds(derived));
        seeds.addAll(reservedSeeds(node));
        Journal journal = Journal.open(node.path("gateway", genesis.name(), chain.id() + ".journal.json"));
        int depth = Integer.parseInt(chain.settings().getOrDefault("l1.stability-depth", "2"));
        StepRunner runner = new StepRunner(l1, journal, depth, 2000, timeout(args), listener);
        TxBuilder builder = new TxBuilder(l1.backend(), seeds, ttlSlots(genesis.network()));
        List<StepRunner.Step> steps = Deployment.steps(l1, l1.backend(), builder, deployer, network, derived);
        // A3: only the steps not done yet are paid for; with none left there is nothing to fund or confirm.
        BigInteger outstanding = Deployment.outstandingCost(runner, steps, derived);
        boolean pending = steps.stream().anyMatch(step -> !runner.finished(step));
        if (pending) {
            // A4: no paying step runs for a gateway that can never anchor.
            Path anchorKey = node.path("secrets", ANCHOR_KEY);
            if (!Files.isRegularFile(anchorKey)) {
                throw CliException.failure("This node has no anchor wallet (" + anchorKey + "), which holds seed"
                        + " output 0; the node that ran gateway prepare deploys");
            }
            String anchorWallet = Wallets.wallet(NodeDir.read(anchorKey).strip(), network).address();
            java.util.Optional<String> gone = Deployment.anchorSeedGone(l1, anchorWallet, network, derived);
            if (gone.isPresent()) throw CliException.failure("The gateway is not deployed: " + gone.get());
            terminal.say("Deploying " + genesis.name() + "/" + chain.id() + "'s gateway from " + deployer.address()
                    + ": the exit-mode thread, " + derived.vaults().size() + " shard set(s), the reference scripts"
                    + " and the floor top-ups (about " + ada(outstanding) + " ADA plus fees still to pay)");
            fund(genesis.network(), l1, deployer, outstanding, seeds, args);
        } else {
            terminal.say("Every step of " + genesis.name() + "/" + chain.id() + "'s gateway is done on L1; nothing"
                    + " is paid");
        }
        Map<String, String> transactions = new LinkedHashMap<>();
        try {
            for (StepRunner.Step step : steps) {
                transactions.put(step.name(), runner.run(step));
            }
        } catch (StepRunner.StepRefused | IllegalStateException | IllegalArgumentException refused) {
            throw CliException.failure("The gateway is not deployed: " + refused.getMessage());
        }
        Map<String, String> references = Deployment.referenceOutpoints(l1, network, derived);
        java.util.Optional<String> bootstrap = anchorBootstrap(node, args, l1, network, derived, genesis.name(),
                chain.id());
        DeploymentRecord record = new DeploymentRecord(genesis.name(), chain.id(), genesis.network(),
                java.util.HexFormat.of().formatHex(derived.plan().seedTxId()), bootstrap, transactions, references);
        Path output = args.path("output", Path.of(".")).resolve(genesis.name() + "." + chain.id() + ".gateway.json");
        NodeDir.write(output, record.toJson());
        terminal.ok("Deployed; wrote the deploy record " + output);
        if (record.anchorBootstrap().isEmpty()) {
            terminal.warn("The record names no anchor bootstrap: run  yano.sh appchain anchor " + genesis.name()
                    + " --chain " + chain.id() + "  first, then deploy again to record it (or name it with"
                    + " --anchor-bootstrap <tx>)");
        }
        terminal.next("send " + output.getFileName() + " to every operator; each runs  yano.sh appchain gateway"
                + " verify " + output.getFileName());
        return 0;
    }

    /**
     * The anchor bootstrap the record names. {@code --anchor-bootstrap <tx>} is recorded only once L1 shows it spends
     * seed output 0 and places the pinned thread; without it, the bootstrap is found as the applied spend of seed
     * output 0: the hash this node's {@code anchor} recorded, once L1 shows it is the bootstrap, or else the spend
     * found from this node's anchor wallet (Codex 10: a lost bootstrap answer leaves nothing to record otherwise).
     * Empty while the thread is not minted.
     */
    private static java.util.Optional<String> anchorBootstrap(NodeDir node, Args args, BlockfrostL1 l1,
                                                              Network network, GatewayDerivation.Derived derived,
                                                              String app, String chainId)
            throws IOException {
        String given = args.value("anchor-bootstrap");
        if (given != null) {
            String hash = given.strip().toLowerCase(java.util.Locale.ROOT);
            if (!hash.matches("[0-9a-f]{64}")) {
                throw CliException.usage("--anchor-bootstrap takes a transaction hash (64 hex digits)");
            }
            java.util.Optional<String> differs = Deployment.notAnchorBootstrap(l1, hash, network, derived);
            if (differs.isPresent()) {
                throw CliException.failure("--anchor-bootstrap names no anchor bootstrap of this gateway: "
                        + differs.get());
            }
            return java.util.Optional.of(hash);
        }
        Anchoring.Lead lead = Anchoring.lead(node, app, chainId);
        java.util.Optional<String> recorded = java.util.Optional.ofNullable(lead).map(Anchoring.Lead::submittedBootstrap);
        Path anchorKey = node.path("secrets", ANCHOR_KEY);
        java.util.Optional<String> anchorWallet = Files.isRegularFile(anchorKey)
                ? java.util.Optional.of(Wallets.wallet(NodeDir.read(anchorKey).strip(), network).address())
                : java.util.Optional.empty();
        return Deployment.anchorBootstrap(l1, recorded, anchorWallet, network, derived);
    }

    // ------------------------------------------------------------------ verify

    private int verify(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        if (args.positional(0) == null) throw CliException.usage(USAGE);
        DeploymentRecord record;
        try {
            record = DeploymentRecord.parse(NodeDir.read(Path.of(args.positional(0))));
        } catch (IllegalArgumentException invalid) {
            throw CliException.failure(args.positional(0) + ": " + invalid.getMessage());
        }
        SealedApp app = node.app(record.application());
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, record.chain());
        if (!genesis.network().equals(record.network())) {
            throw CliException.failure("The record is for " + record.network() + ", the application runs on "
                    + genesis.network());
        }
        long magic = magic(genesis.network());
        GatewayDerivation.Derived derived = derived(genesis, chain, magic);
        Network network = network(genesis.network(), magic);
        if (!java.util.HexFormat.of().formatHex(derived.plan().seedTxId()).equals(record.seedTx())) {
            throw CliException.failure("The record's seed transaction " + record.seedTx() + " is not the sealed one");
        }
        // D5: verify reads L1 through the operator's own node.
        String url = args.value("l1") != null ? args.value("l1")
                : NodeClient.local(node).base() + "/api/v1/";
        BlockfrostL1 l1 = new BlockfrostL1(url);
        Verification verification = new Verification(l1, derived, network, new Verification.AnchorSet(
                genesis.members().stream().map(SealedApp.Member::publicKey).toList(), genesis.threshold()));
        List<Verification.Finding> findings;
        try {
            findings = verification.verify(record);
        } catch (IllegalArgumentException unsupported) {
            throw CliException.failure(unsupported.getMessage());
        } catch (IllegalStateException unreachable) {
            throw CliException.failure("Cannot verify through " + l1.origin() + ": " + unreachable.getMessage()
                    + "; start this node first");
        }
        findings.forEach(finding -> terminal.say("  " + (finding.note() ? "note  " : finding.ok() ? "ok    "
                : "FAILED") + "  " + finding.text()));
        if (!Verification.passed(findings)) {
            throw CliException.failure("The deployment does not match the sealed gateway. Do not use its vaults; the"
                    + " readiness gate keeps them closed. If a seed was spent by another transaction, the gateway"
                    + " needs a new ceremony (nothing was deleted)");
        }
        terminal.ok("The bootstrap transactions match the sealed gateway");
        waitReady(node, chain, derived, timeout(args));
        // Only the canonical keys and outpoints this verification checked reach the node's configuration.
        GatewayNode.store(node, genesis.name(), chain.id(), new java.util.TreeMap<>(verification.checkedReferences()));
        NodeConfig.write(node, node.joined());
        terminal.ok("Wrote the reference-script outpoints into this node's configuration");
        terminal.next("restart this node for its settlement executor to use them:  yano.sh appchain stop  then"
                + "  yano.sh appchain start");
        return 0;
    }

    // ------------------------------------------------------------------ role

    /**
     * D5 step 10: makes this node the gateway's owner or an exit relayer. It needs the reference-script outpoints
     * {@code gateway verify} wrote; it creates the fee wallet in {@code secrets/} (never printed), funds it on DevKit
     * or waits for the operator to, and records the role in this node's executor settings. The executor takes the
     * role at its next start.
     */
    private int role(NodeDir node, Args args) throws IOException {
        args.maxPositionals(2, USAGE);
        GatewayNode.Role role = GatewayNode.Role.of(args.positional(0));
        SealedApp app = args.positional(1) == null ? node.onlyApp() : node.app(args.positional(1));
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, args.value("chain"));
        List<String> missing = org.yanoproject.x.assets.contracts.ExitManifestV1.missing(
                GatewayNode.executorSettings(node, genesis.network(), genesis.name(), chain));
        if (!missing.isEmpty()) {
            throw CliException.failure("This node has not verified the gateway's reference scripts (" + String.join(
                    ", ", missing) + "); run  yano.sh appchain gateway verify " + genesis.name() + "." + chain.id()
                    + ".gateway.json  first");
        }
        long magic = magic(genesis.network());
        Network network = network(genesis.network(), magic);
        Path pendingTtl = node.path("data", "settlement-pending-ttl").toAbsolutePath();
        Wallets.Wallet fee = GatewayNode.feeWallet(node, network, chain.id(), pendingTtl,
                created -> terminal.ok("Created the settlement fee wallet key in " + created));
        BlockfrostL1 l1;
        if (args.value("l1") != null || DevKit.is(genesis.network())) {
            l1 = l1(genesis.network(), args.value("l1"));
        } else {
            l1 = new BlockfrostL1(NodeClient.local(node).base() + "/api/v1/");
            requireNetwork(l1, genesis.network());
        }
        BigInteger wanted = BigInteger.valueOf(FEE_WALLET_ADA * 1_000_000);
        BigInteger have = l1.unspent(fee.address()).stream().map(GatewayL1.Output::lovelace)
                .reduce(BigInteger.ZERO, BigInteger::add);
        if (have.compareTo(wanted) < 0) {
            if (DevKit.is(genesis.network())) {
                DevKit.fund(fee.address(), FEE_WALLET_ADA);
                terminal.ok("Funded the settlement fee wallet with " + FEE_WALLET_ADA + " test ADA from DevKit's"
                        + " faucet");
            } else {
                terminal.say("Send " + ada(wanted.subtract(have)) + " ADA to the settlement fee wallet "
                        + fee.address() + " (it pays " + (role == GatewayNode.Role.OWNER ? "Settle and Accept"
                        : "relayed exit") + " fees and collateral); this command continues once it arrives.");
            }
            awaitBalance(l1, fee, wanted, Set.of(), timeout(args));
        }
        GatewayNode.role(node, genesis.name(), chain.id(), role, node.path("secrets", FEE_KEY).toAbsolutePath()
                .toString(), pendingTtl.toString());
        NodeConfig.write(node, node.joined());
        terminal.ok("This node is " + (role == GatewayNode.Role.OWNER ? "the gateway's owner: it builds and submits"
                + " Settle and Accept" : "an exit relayer: it relays eligible exits") + ", paying from "
                + fee.address() + "; every member still co-signs");
        terminal.next("restart this node for its settlement executor to take the role:  yano.sh appchain stop  then"
                + "  yano.sh appchain start", "then  yano.sh appchain status  shows the role as active");
        return 0;
    }

    // ------------------------------------------------------------------ manifest

    /**
     * D5 step 12, D8: writes this node's {@code yano-x-exit-manifest/v1} for the exit app and prints its digest. It is
     * built with the function the node's payments/deployment route uses; a running node serving a different one
     * refuses.
     */
    private int manifest(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        SealedApp app = args.positional(0) == null ? node.onlyApp() : node.app(args.positional(0));
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, args.value("chain"));
        String manifest;
        try {
            manifest = org.yanoproject.x.assets.contracts.ExitManifestV1.json(GatewayNode.executorSettings(node,
                    genesis.network(), genesis.name(), chain), GatewayNode.dataAvailability(chain));
        } catch (IllegalArgumentException incomplete) {
            throw CliException.failure("No manifest yet: " + incomplete.getMessage());
        }
        String digest = org.yanoproject.x.assets.contracts.ExitManifestV1.digest(manifest);
        NodeClient client = NodeClient.local(node);
        if (client.ready()) {
            JsonNode served = client.get("/api/v1/plugins/org.yanoproject.x.asset-payments/chains/" + chain.id()
                    + "/payments/info").map(info -> info.path("gateway").path("manifest")).orElse(null);
            String servedDigest = served == null || served.isNull() ? null : served.path("digest").asText(null);
            if (servedDigest == null) {
                terminal.warn("This node does not serve a manifest yet; restart it after gateway verify so its"
                        + " payments/deployment serves this one");
            } else if (!servedDigest.equals(digest)) {
                throw CliException.failure("This node serves a different manifest (digest " + servedDigest + ") than"
                        + " its configuration gives (" + digest + "); restart it so it runs its current configuration");
            }
        }
        Path output = args.path("output", Path.of(".")).resolve(genesis.name() + "." + chain.id()
                + ".exit-manifest.json");
        NodeDir.write(output, manifest);
        terminal.ok("Wrote " + output + "  digest " + digest);
        terminal.next("compare the digest with every operator's  yano.sh appchain status ; the exit app pins it");
        return 0;
    }

    /** D6: waits until this node's ledger lists every vault's address in payments/info (the readiness gate). */
    private void waitReady(NodeDir node, SealedApp.ChainGenesis chain, GatewayDerivation.Derived derived,
                           long timeoutMillis) {
        NodeClient client = NodeClient.local(node);
        String path = "/api/v1/plugins/org.yanoproject.x.asset-payments/chains/" + chain.id() + "/payments/info";
        long deadline = System.currentTimeMillis() + timeoutMillis;
        terminal.say("Waiting for the ledger's readiness gate (the anchor advance after the bootstrap, the shard"
                + " bootstrap and the exit-mode thread placement) …");
        String unmet = "no answer from payments/info";
        while (true) {
            JsonNode info = client.get(path).orElse(null);
            if (info != null) {
                if (ready(info, derived)) {
                    terminal.ok("Every vault is ready on this node's ledger");
                    return;
                }
                unmet = info.path("gateway").path("unmet").toString();
            }
            if (System.currentTimeMillis() > deadline) {
                throw CliException.notReady("The gateway is not ready on this node yet (unmet: " + unmet + "); run"
                        + " gateway verify again later");
            }
            Devnet.sleep(5000);
        }
    }

    /**
     * ADR-072 D6: the ledger reports the gateway ready, and lists every derived vault as ready at its derived address
     * (an unready vault's address is not offered).
     */
    static boolean ready(JsonNode info, GatewayDerivation.Derived derived) {
        Map<String, String> expected = new LinkedHashMap<>();
        derived.vaults().forEach(vault -> expected.put(vault.vaultId().hex(), vault.address()));
        return ready(info, expected);
    }

    /** {@link #ready(JsonNode, GatewayDerivation.Derived)} for the vault addresses by vault id. */
    static boolean ready(JsonNode info, Map<String, String> addressesByVaultId) {
        if (!info.path("gateway").path("ready").asBoolean(false)) return false;
        for (Map.Entry<String, String> vault : addressesByVaultId.entrySet()) {
            boolean listed = false;
            for (JsonNode entry : info.path("vaults")) {
                if (vault.getKey().equals(entry.path("vaultId").asText()) && entry.path("ready").asBoolean(false)
                        && vault.getValue().equals(entry.path("address").asText())) {
                    listed = true;
                }
            }
            if (!listed) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ shared

    private GatewayDerivation.Derived derived(SealedApp.Genesis genesis, SealedApp.ChainGenesis chain, long magic) {
        try {
            var expansion = org.yanoproject.x.devtools.AppChainGenesisDerivations.requireSealed(distribution.plugins(),
                    chain.id(), genesis.network(), OptionalLong.of(magic), chain.settings());
            return SealedPlan.derive(chain.id(), magic, expansion.effectiveGenesisId(), chain.settings());
        } catch (IOException | IllegalArgumentException | IllegalStateException refused) {
            throw CliException.failure("Chain " + chain.id() + "'s gateway cannot be derived: " + refused.getMessage());
        }
    }

    private static Draft.Chain plannedChain(Draft draft, String id) {
        List<Draft.Chain> planned = draft.chains().stream().filter(chain -> chain.gateway() != null)
                .filter(chain -> id == null || chain.id().equals(id)).toList();
        if (planned.size() != 1) {
            throw CliException.failure(planned.isEmpty() ? "No chain " + (id == null ? "" : id + " ")
                    + "of the draft has a gateway: block" : "Name the chain with --chain");
        }
        return planned.getFirst();
    }

    private static SealedApp.ChainGenesis plannedChain(SealedApp.Genesis genesis, String id) {
        List<SealedApp.ChainGenesis> planned = genesis.chains().stream().filter(GatewayNode::planned)
                .filter(chain -> id == null || chain.id().equals(id)).toList();
        if (planned.size() != 1) {
            throw CliException.failure(planned.isEmpty() ? "No chain " + (id == null ? "" : id + " ")
                    + "of " + genesis.name() + " has a gateway" : "Name the chain with --chain");
        }
        return planned.getFirst();
    }

    static long magic(String network) {
        return DevKit.networkMagic(network).orElseThrow(() -> CliException.failure("A gateway runs on devkit,"
                + " preview, preprod or mainnet, not " + network));
    }

    private static Network network(String network, long magic) {
        return Wallets.network("mainnet".equals(network) ? 1 : 0, magic);
    }

    private static BlockfrostL1 l1(String network, String override) {
        BlockfrostL1 l1;
        if (override != null) {
            l1 = new BlockfrostL1(override);
        } else if (DevKit.is(network)) {
            l1 = new BlockfrostL1(DevKit.info().storeUrl());
        } else {
            throw CliException.failure("Name a Blockfrost-compatible L1 API for " + network + " with --l1 <url> (the"
                    + " lead's own Yano node, or a provider)");
        }
        requireNetwork(l1, network);
        return l1;
    }

    /** #4: the L1 endpoint is on the application's network before anything is read, signed or paid. */
    static void requireNetwork(BlockfrostL1 l1, String network) {
        long expected = magic(network);
        long reported;
        try {
            reported = l1.networkMagic();
        } catch (IllegalStateException unreadable) {
            throw CliException.failure("Cannot tell which network " + l1.origin() + " serves: "
                    + unreadable.getMessage());
        }
        if (reported != expected) {
            throw CliException.failure("The L1 API " + l1.origin() + " serves network magic " + reported + ", but the"
                    + " application runs on " + network + " (magic " + expected + "); nothing was read or signed");
        }
    }

    /** I74: the seed outputs 1..n-1 of every seed transaction this node prepared (its deployer wallet holds them). */
    static Set<String> reservedSeeds(NodeDir node) throws IOException {
        Set<String> reserved = new java.util.TreeSet<>();
        Path root = node.path("gateway");
        if (!Files.isDirectory(root)) return reserved;
        try (var files = Files.walk(root, 2)) {
            for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".prepare.json")).toList()) {
                Journal record = Journal.open(file);
                String seedTx = record.field("seedTx").orElse(null);
                String outputs = record.field("seedOutputs").orElse(null);
                if (seedTx == null) continue;
                if (outputs == null) {
                    throw CliException.failure("The prepare record " + file + " names seed transaction " + seedTx
                            + " without its seed output count; prepare that chain again");
                }
                for (int i = 1; i < Integer.parseInt(outputs); i++) reserved.add(seedTx + "#" + i);
            }
        }
        return reserved;
    }

    /**
     * I76: a payment on mainnet needs the operator to type the network's name, which {@code --yes} never implies.
     * Every paying command calls this before it pays on mainnet.
     */
    static void requireTypedMainnet(Terminal terminal, String network, String what) {
        if (!"mainnet".equals(network)) return;
        String typed = terminal.ask(what + " on Cardano mainnet. Type mainnet to continue", "", null);
        if (!"mainnet".equals(typed == null ? "" : typed.strip())) {
            throw CliException.failure("Not confirmed; nothing was paid");
        }
    }

    /**
     * A step's validity window. A script's evaluation needs its upper bound inside the L1's time horizon (the era's
     * safe zone past the tip): 3k/f slots on the public networks, 300 on DevKit's genesis.
     */
    private static long ttlSlots(String network) {
        return DevKit.is(network) ? 150 : 7200;
    }

    private static long timeout(Args args) {
        return 1000L * (args.integer("timeout") == null ? 900 : args.integer("timeout"));
    }

    /** Creates a wallet key in {@code secrets/} when absent; the seed is never printed. */
    private Wallets.Wallet wallet(NodeDir node, String file, Network network, String what) {
        Path key = node.path("secrets", file);
        if (!Files.isRegularFile(key)) {
            NodeDir.writeSecret(key, Ed25519.newSeed() + "\n");
            terminal.ok("Created the " + what + " wallet key in " + key);
        }
        return Wallets.wallet(NodeDir.read(key).strip(), network);
    }

    /**
     * Makes sure the deployer holds {@code needed} lovelace outside the seeds: DevKit's faucet pays it; on a public
     * network the operator confirms the cost (I76: on mainnet by typing the network's name, which {@code --yes}
     * never implies) and sends the ADA.
     */
    private void fund(String network, GatewayL1 l1, Wallets.Wallet deployer, BigInteger needed, Set<String> seeds,
                      Args args) {
        BigInteger have = l1.unspent(deployer.address()).stream().filter(output -> !seeds.contains(output.outpoint()))
                .map(GatewayL1.Output::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
        BigInteger headroom = BigInteger.valueOf(FEE_HEADROOM_ADA * 1_000_000);
        if (DevKit.is(network)) {
            if (have.compareTo(needed.add(headroom)) < 0) {
                long ada = needed.add(headroom).subtract(have).divide(BigInteger.valueOf(1_000_000)).longValue() + 1;
                DevKit.fund(deployer.address(), ada);
                terminal.ok("Funded the deployer with " + ada + " test ADA from DevKit's faucet");
                awaitBalance(l1, deployer, needed, seeds, timeout(args));
            }
            return;
        }
        if ("mainnet".equals(network)) {
            requireTypedMainnet(terminal, network, "This pays about " + ada(needed) + " ADA plus fees");
        } else if (!args.flag("yes") && !terminal.confirm("This pays about " + ada(needed) + " ADA plus fees on "
                + network + ". Continue?", false)) {
            throw CliException.failure("Not confirmed; nothing was paid");
        }
        if (have.compareTo(needed) < 0) {
            terminal.say("Send at least " + ada(needed.add(headroom).subtract(have)) + " ADA to " + deployer.address()
                    + "; this command continues once it arrives.");
            awaitBalance(l1, deployer, needed, seeds, timeout(args));
        }
    }

    private void awaitBalance(GatewayL1 l1, Wallets.Wallet deployer, BigInteger needed, Set<String> seeds,
                              long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            BigInteger have = l1.unspent(deployer.address()).stream()
                    .filter(output -> !seeds.contains(output.outpoint()))
                    .map(GatewayL1.Output::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
            if (have.compareTo(needed) >= 0) return;
            if (System.currentTimeMillis() > deadline) {
                throw CliException.notReady("The wallet " + deployer.address() + " holds " + ada(have)
                        + " ADA, not the " + ada(needed) + " ADA needed; run the command again once it arrives");
            }
            Devnet.sleep(3000);
        }
    }

    private static BigInteger deployEstimate(int vaults) {
        // A vault's reference script is about 69 ADA and its shard's about 22 ADA (ADR-072 §5 D5), plus a 2-ADA floor.
        return BigInteger.valueOf(95_000_000L * vaults);
    }

    private static String ada(BigInteger lovelace) {
        return new java.math.BigDecimal(lovelace).movePointLeft(6).setScale(1, RoundingMode.UP).toPlainString();
    }
}
