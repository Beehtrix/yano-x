package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.contracts.ExitManifestV1;
import org.yanoproject.x.proofs.cbor.CborBounds;
import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.TxEvaluationGateway;
import org.yanoproject.api.model.TxEvaluationResult;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptBodyCheck;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBodyCheck;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.SettleBodyCheck;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectExecutor;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecution;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutorOperationalSnapshot;
import org.yanoproject.x.framework.api.appchain.effects.PendingEffect;
import org.yanoproject.x.framework.cardano.api.effects.AppChainEffectContext;
import org.yanoproject.x.framework.cardano.api.effects.AppEffectExecutorFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The {@code asset-settlement} effect-executor contribution (ADR-059 D1, D9), activated per chain by
 * {@code effects.executors.asset-settlement.*} ({@link AssetSettlementSettings}). One executor serves every vault of a
 * chain (D8h §7).
 *
 * <p>Every member registers the co-sign service, which answers {@code ~bridge/asset-settlement/sign} with its own
 * D8h body check against its own L1 view and committed state. Only the {@code owner=true} node (single-owner pinning)
 * also gets the executor that drives {@code asset.settlement.batch} effects; every other member gets a product that
 * owns no effect type, because a chain with effects enabled and no executor product fails activation, and members
 * must not race to submit the same batch.
 *
 * <p>The members' co-sign service checks both co-signed bodies: a {@code Settle} with {@link SettleBodyCheck} and a
 * co-signed {@code Accept} with {@link AcceptBodyCheck} (D8h §1). The owner also batches credited deposits into
 * {@code Accept}s ({@link DepositAcceptor}, {@code accept.interval-ms}); any node with {@code exit-relayer.enabled}
 * relays {@code EXIT_ELIGIBLE} claims by proof {@code Exit} ({@link ExitRelayTask}), with state proofs from this
 * node at the referenced live anchor's height, or in exit mode the claims {@code RESERVED} in the frozen root with
 * proofs at the frozen height, and a relaying non-owner also submits proved {@code Accept}s. They
 * run on a timer owned by the executor product, which stops it on close; on the owner they share the {@code Settle}
 * executor's assembly lock, pending-spend holds and fee wallet ({@link OwnerAssembly}), and a relaying non-owner has
 * its own.
 */
public final class AssetSettlementExecutorFactory implements AppEffectExecutorFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AssetSettlementExecutorFactory.class);
    public static final String SCHEME = "asset-settlement";

    @Override
    public String scheme() {
        return SCHEME;
    }

    /** Config-only creation cannot wire the node-coupled stack; the runtime always calls the context overload. */
    @Override
    public List<AppEffectExecutor> create(String chainId, Map<String, String> config) {
        return List.of();
    }

    @Override
    public List<AppEffectExecutor> create(String chainId, Map<String, String> config, AppChainEffectContext context) {
        return create(config, context, System::currentTimeMillis, true);
    }

    /** The context overload with this node's wall clock, which tests replace, and no timer: tests run the passes. */
    static List<AppEffectExecutor> create(Map<String, String> config, AppChainEffectContext context,
                                          LongSupplier clock) {
        return create(config, context, clock, false);
    }

    static List<AppEffectExecutor> create(Map<String, String> config, AppChainEffectContext context,
                                          LongSupplier clock, boolean schedule) {
        if (context == null) return List.of();
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config);
        if (settings.openVault().isPresent()) {
            LOG.warn("{}", OpenVaultDoctor.STARTUP_NOTE);
            LOG.warn("{}", OpenVaultDoctor.DELEGATE_NOTE);
        }
        NodeL1View l1 = new NodeL1View(context.l1UtxoView());
        // ADR-066 D8 item 4: on a composite chain the ledger's queries are its component's scoped paths.
        CommittedClaims committed = new CommittedClaims((path, request) -> {
            AppQueryResult result = context.query(settings.layout().queryPath(path), request);
            return result == null ? null : result.payload();
        });
        byte[] memberKey = context.memberSigner().publicKey();
        byte[] memberKeyHash = Blake2bUtil.blake2bHash224(memberKey);
        AssetCosignService cosign = new AssetCosignService(context::diffuse, context.memberSigner(),
                bodyCheck(settings, l1, committed, memberKeyHash, context, clock), settings.roundTimeout());
        context.registerBridgeDiffusionHandler(cosign);
        TransactionEvaluator evaluator = evaluator(context::txEvaluation);
        NodeServices node = new NodeServices(settings, l1, committed, context.protocolParams(), evaluator,
                context::submitTx, clock, NodeServices.proofsOf(context));
        int network = settings.vaults().domain().addressNetworkId();
        Optional<ForcedInboxGuard> inboxGuard = inboxGuard(config, settings, context, l1, committed, clock);
        AssetSettlementSettings.Tasks taskSettings = settings.tasks();
        // D15: every node may reconcile; it only reads its own L1 view and committed state.
        ReconciliationTask reconciliation = taskSettings.reconciliationIntervalMs() > 0
                ? new ReconciliationTask(l1, committed, settings.pins(), taskSettings.reconciliationReport(), clock,
                Optional.of(settings), Optional.of(NodeServices.proofsOf(context)))
                : null;
        if (reconciliation != null) inboxGuard.ifPresent(reconciliation::useInboxGuard);
        if (!settings.owner()) {
            if (!taskSettings.exitRelayer()) {
                CosignOnly product = new CosignOnly(cosign, null, null, reconciliation);
                product.publishDocuments(ExitManifestV1.documents(config));
                if (schedule && reconciliation != null) {
                    SettlementTasks tasks = new SettlementTasks(context.chainId());
                    tasks.every(taskSettings.reconciliationIntervalMs(), "asset reconciliation",
                            reconciliation::runOnce);
                    product.ownTasks(tasks);
                }
                return products(product, null, null, reconciliation);
            }
            // A relaying non-owner assembles alone, with its own fee wallet; it also proves Accepts (Fable P2-2), so
            // custody keeps flowing into the vault while the owner is down.
            FeeWallet wallet = new FeeWallet(taskSettings.relayerSeed().orElseThrow(), network, memberKey,
                    "exit-relayer.fee-wallet.key-file");
            OwnerAssembly assembly = new OwnerAssembly(clock.getAsLong(), settings.slots(),
                    OwnerAssembly.ttlFileFor(settings.pendingTtlFile(), context.chainId(), wallet.address()),
                    l1.appliedTipSlot());
            if (reconciliation != null) reconciliation.useAssembly(assembly);
            ExitRelayTask relayer = new ExitRelayTask(node, assembly, wallet);
            DepositAcceptor acceptor = taskSettings.acceptIntervalMs() > 0
                    ? DepositAcceptor.provedOnly(node, assembly, wallet) : null;
            CosignOnly product = new CosignOnly(cosign, relayer, acceptor, reconciliation);
            product.publishDocuments(ExitManifestV1.documents(config));
            if (schedule) {
                SettlementTasks tasks = new SettlementTasks(context.chainId());
                tasks.every(taskSettings.exitRelayIntervalMs(), "exit relayer", relayer::runOnce);
                if (acceptor != null) {
                    tasks.every(taskSettings.acceptIntervalMs(), "proved deposit acceptor", acceptor::runOnce);
                }
                if (reconciliation != null) {
                    tasks.every(taskSettings.reconciliationIntervalMs(), "asset reconciliation",
                            reconciliation::runOnce);
                }
                product.ownTasks(tasks);
            }
            return products(product, acceptor, relayer, reconciliation);
        }
        FeeWallet wallet = new FeeWallet(settings.feeWalletSeed().orElseThrow(() ->
                new IllegalArgumentException("the settlement owner needs fee-wallet.key-file")), network, memberKey,
                "fee-wallet.key-file");
        OwnerAssembly assembly = new OwnerAssembly(clock.getAsLong(), settings.slots(),
                OwnerAssembly.ttlFileFor(settings.pendingTtlFile(), context.chainId(), wallet.address()),
                    l1.appliedTipSlot());
        if (reconciliation != null) reconciliation.useAssembly(assembly);
        AssetSettlementExecutor executor = new AssetSettlementExecutor(settings, l1, committed, cosign,
                context.protocolParams(), evaluator, context::submitTx, clock, memberKey, assembly, wallet);
        DepositAcceptor acceptor = taskSettings.acceptIntervalMs() > 0
                ? new DepositAcceptor(node, cosign, memberKey, assembly, wallet) : null;
        ExitRelayTask relayer = taskSettings.exitRelayer() ? new ExitRelayTask(node, assembly, wallet) : null;
        executor.wire(acceptor, relayer);
        executor.publishDocuments(ExitManifestV1.documents(config));
        if (schedule && (acceptor != null || relayer != null || reconciliation != null)) {
            SettlementTasks tasks = new SettlementTasks(context.chainId());
            if (acceptor != null) tasks.every(taskSettings.acceptIntervalMs(), "deposit acceptor", acceptor::runOnce);
            if (relayer != null) tasks.every(taskSettings.exitRelayIntervalMs(), "exit relayer", relayer::runOnce);
            if (reconciliation != null) {
                tasks.every(taskSettings.reconciliationIntervalMs(), "asset reconciliation", reconciliation::runOnce);
            }
            executor.ownTasks(tasks);
        }
        return products(executor, acceptor, relayer, reconciliation);
    }

    /**
     * ADR-059 R5 / I24 (M4a): on a node that settles or anchors (both carry this executor), a forced request the ledger
     * never recorded refuses the start while the chain has no live anchor yet, so anchoring never begins on a domain
     * anyone can end by trigger (b); after launch it is a loud alert, here and in every reconciliation pass
     * ({@link ForcedInboxGuard}). Before launch a scan that cannot decide (the L1 view or committed state cannot be
     * read) refuses the start too, so the anchor bootstrap never follows an unchecked inbox. The chain is launched when
     * L1 shows a live anchor or committed state has recorded the anchor bootstrap.
     *
     * <p>ADR-072 T9: the guard also becomes the check the anchor leader runs inside its bootstrap, just before it
     * submits: a fresh scan from an L1 view at most the stability window old ({@link ForcedInboxGuard#bootstrapCheck}).
     */
    static Optional<ForcedInboxGuard> inboxGuard(Map<String, String> config, AssetSettlementSettings settings,
                                                 AppChainEffectContext context, NodeL1View l1,
                                                 CommittedClaims committed, LongSupplier clock) {
        return inboxGuard(config, settings, context, l1, committed, INBOX_CHECK_WAIT_MS, clock);
    }

    /**
     * How long, before launch, startup waits for an undecided inbox scan to decide (a starting node may not follow L1
     * yet) before it refuses the start.
     */
    static final long INBOX_CHECK_WAIT_MS = 180_000L;
    private static final long INBOX_CHECK_POLL_MS = 2_000L;

    static Optional<ForcedInboxGuard> inboxGuard(Map<String, String> config, AssetSettlementSettings settings,
                                                 AppChainEffectContext context, NodeL1View l1,
                                                 CommittedClaims committed, long waitMs, LongSupplier clock) {
        String inbox = config.get(AssetSettlementSettings.FORCED_INBOX);
        if (inbox == null || inbox.isBlank()) return Optional.empty();
        ForcedInboxGuard guard = new ForcedInboxGuard(HexFormat.of().parseHex(inbox.trim()),
                settings.vaults().domain().addressNetworkId(), context.l1UtxoView(), l1, committed, settings.slots(),
                settings.stabilityWindow().toMillis());
        long deadline = System.currentTimeMillis() + waitMs;
        boolean launched;
        ForcedInboxGuard.Scan scan;
        while (true) {
            // Launched: a live anchor on L1, or the anchor bootstrap already recorded in committed state (a restart
            // whose L1 view is not readable yet).
            launched = (!settings.pins().isEmpty() && l1.anchor(settings.pins().getFirst())
                    .filter(anchored -> anchored.datum().height() >= 1).isPresent())
                    || committed.openVaultGate().map(CommittedClaims.Gate::anchorBootstrap).orElse(false);
            // Before launch any unrecorded request is an orphan (L1 delivery has no baseline yet); after it, only one
            // unrecorded past the stability window plus the margin.
            scan = guard.scan(!launched);
            if (launched || scan.unknown().isEmpty() || System.currentTimeMillis() >= deadline) break;
            LOG.warn("forced inbox check undecided before launch, retrying: {}", scan.unknown().get());
            try {
                Thread.sleep(INBOX_CHECK_POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (scan.unknown().isPresent()) {
            // Before launch an undecided scan refuses the start, so the anchor bootstrap waits for a decided one.
            if (!launched) throw new IllegalStateException(guard.undecided(scan.unknown().get()));
            LOG.warn("forced inbox check deferred to the reconciliation passes: {}", scan.unknown().get());
        } else if (!scan.orphans().isEmpty()) {
            if (!launched) throw new IllegalStateException(guard.refusal(scan.orphans()));
            LOG.error("{}; the chain is past launch, so this node runs: alert only", guard.describe(scan.orphans()));
        }
        context.registerAnchorBootstrapCheck(() -> guard.bootstrapCheck(clock.getAsLong(),
                settings.stabilityWindow().toMillis()));
        return Optional.of(guard);
    }

    /**
     * The chain's products on this node: the one that owns the tasks first, then one {@link TaskProduct} per task
     * that runs here, whose executor snapshot is that task's status and metrics (D15a).
     */
    private static List<AppEffectExecutor> products(AppEffectExecutor owner, DepositAcceptor acceptor,
                                                    ExitRelayTask relayer, ReconciliationTask reconciliation) {
        List<AppEffectExecutor> products = new ArrayList<>();
        products.add(owner);
        if (acceptor != null) products.add(acceptor.product());
        if (relayer != null) products.add(relayer.product());
        if (reconciliation != null) products.add(reconciliation.product());
        return List.copyOf(products);
    }

    /**
     * The members' body check, for a co-signed {@code Accept} or a {@code Settle}: the vault the request spends (the
     * first configured vault with a resolved input at its address), against this node's own state, with the validity
     * interval bounded by this node's own L1 time (its clock on the pinned slot clock). Only that vault is checked, so
     * its refusal is the one reported.
     */
    static java.util.function.Function<byte[], SettleBodyCheck.Outcome> bodyCheck(
            AssetSettlementSettings settings, NodeL1View l1, CommittedClaims committed, byte[] memberKeyHash,
            AppChainEffectContext context, LongSupplier clock) {
        return tx -> {
            var params = context.protocolParams().get();
            if (params == null) {
                return new SettleBodyCheck.Refused(new SettleBodyCheck.Refusal(
                        SettleBodyCheck.Refusal.Kind.UNRESOLVED_INPUT, "no protocol parameters yet"));
            }
            SettleBodyCheck.Tip tip = new SettleBodyCheck.Tip(settings.slots().slotAt(clock.getAsLong()),
                    settings.slots().slotLengthMs());
            // ADR-065 D16 (Q1): once the ledger records the exit-mode freeze, members sign no Settle and no co-signed
            // Accept of any vault, dedicated or lane; a freeze-enabled domain whose flag cannot be read refuses too.
            Optional<String> frozen = frozen(settings, committed);
            if (frozen.isPresent()) return refusal(frozen.get());
            Optional<VaultPins> spent = spentVault(tx, settings.pins(), l1);
            if (spent.isEmpty() && settings.openVault().isPresent()) {
                Optional<SettleBodyCheck.Outcome> open = openBodyCheck(tx, settings, l1, committed, memberKeyHash,
                        params, tip);
                if (open.isPresent()) return open.get();
            }
            // No input at any vault (or none resolved): the first vault's check reports why.
            VaultPins pins = spent.orElse(settings.pins().getFirst());
            if (pins.cip113()) return cip113BodyCheck(tx, pins, l1, committed, memberKeyHash, params, tip);
            if (AcceptBodyCheck.isAcceptRequest(tx)) {
                return AcceptBodyCheck.check(tx, pins, memberKeyHash, l1::resolve, committed,
                        PayoutTxBuilder.costModels(params), tip);
            }
            return SettleBodyCheck.check(tx, pins, memberKeyHash, l1::resolve, committed,
                    PayoutTxBuilder.costModels(params), tip);
        };
    }

    /**
     * ADR-061 D13: a CIP-113 vault's co-sign request, checked whole by {@link ProgrammableBodyCheck} against this
     * member's own live wiring, registry, anchor and committed state (deposits by origin, the asset's hold).
     */
    static SettleBodyCheck.Outcome cip113BodyCheck(byte[] tx, VaultPins pins, NodeL1View l1, CommittedClaims committed,
                                                   byte[] memberKeyHash,
                                                   com.bloxbean.cardano.client.api.model.ProtocolParams params,
                                                   SettleBodyCheck.Tip tip) {
        Optional<ProgrammableBodyCheck.View> view;
        try {
            view = Cip113Runtime.memberView(pins, l1, committed, Transaction.deserialize(tx));
        } catch (org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.Drift drift) {
            return new SettleBodyCheck.Refused(new SettleBodyCheck.Refusal(SettleBodyCheck.Refusal.Kind.HAZARD,
                    "CIP-113 wiring drift: " + drift.getMessage()));
        } catch (Exception malformed) {
            return new SettleBodyCheck.Refused(new SettleBodyCheck.Refusal(SettleBodyCheck.Refusal.Kind.HAZARD,
                    "the request does not decode"));
        }
        if (view.isEmpty()) {
            return new SettleBodyCheck.Refused(new SettleBodyCheck.Refusal(
                    SettleBodyCheck.Refusal.Kind.UNRESOLVED_INPUT, "the live CIP-113 params, anchor or exit-mode"
                    + " thread is not in my UTxO view"));
        }
        if (ProgrammableBodyCheck.isAcceptRequest(tx, pins.vaultScriptHash())) {
            return ProgrammableBodyCheck.checkAccept(tx, pins, view.get(), memberKeyHash, l1::resolve, committed,
                    PayoutTxBuilder.costModels(params), tip);
        }
        return ProgrammableBodyCheck.checkSettle(tx, pins, view.get(), memberKeyHash, l1::resolve, committed,
                committed::held, PayoutTxBuilder.costModels(params), tip);
    }

    /**
     * ADR-065 D12: a request that spends the open vault, checked for the lane its lead redeemer names: that lane must
     * be listed in this member's committed state, and the lane's pins (derived from the committed registry, never from
     * the request) then bind every input, claim leaf and continuation ({@link SettleBodyCheck},
     * {@link AcceptBodyCheck}). After the ledger records the exit-mode freeze, members sign neither (D16). Empty when
     * no input is at the open address.
     */
    static Optional<SettleBodyCheck.Outcome> openBodyCheck(byte[] tx, AssetSettlementSettings settings, NodeL1View l1,
                                                           CommittedClaims committed, byte[] memberKeyHash,
                                                           com.bloxbean.cardano.client.api.model.ProtocolParams params,
                                                           SettleBodyCheck.Tip tip) {
        byte[] openAddress = settings.openVault().orElseThrow().pins().address();
        Transaction decoded;
        try {
            CborBounds.requireWithinInputSize(tx);
            decoded = Transaction.deserialize(tx);
        } catch (Exception malformed) {
            return Optional.empty();
        }
        java.util.TreeMap<ResolvedOutput.Outpoint, ResolvedOutput> inputs = new java.util.TreeMap<>();
        for (TransactionInput input : decoded.getBody().getInputs()) {
            ResolvedOutput.Outpoint outpoint = new ResolvedOutput.Outpoint(Hash32.ofHex(input.getTransactionId()),
                    input.getIndex());
            l1.resolve(outpoint).ifPresent(out -> inputs.put(outpoint, out));
        }
        List<ResolvedOutput.Outpoint> order = new ArrayList<>();
        for (TransactionInput input : decoded.getBody().getInputs()) {
            order.add(new ResolvedOutput.Outpoint(Hash32.ofHex(input.getTransactionId()), input.getIndex()));
        }
        order.sort(null);
        int lead = -1;
        for (int i = 0; i < order.size(); i++) {
            ResolvedOutput out = inputs.get(order.get(i));
            if (out != null && out.sameAddress(openAddress)) {
                lead = i;
                break;
            }
        }
        if (lead < 0) return Optional.empty();
        int leadIndex = lead;
        Optional<AssetId> lane = decoded.getWitnessSet() == null || decoded.getWitnessSet().getRedeemers() == null
                ? Optional.empty() : decoded.getWitnessSet().getRedeemers().stream()
                .filter(r -> r.getTag() == RedeemerTag.Spend && r.getIndex().intValue() == leadIndex).findFirst()
                .flatMap(r -> OpenVaultPlutus.laneOfRedeemer(r.getData()));
        if (lane.isEmpty()) return Optional.of(refusal("the lead open-vault input names no lane"));
        Optional<VaultPins> pins = OpenVaultLanes.listedLane(settings, committed, lane.get());
        if (pins.isEmpty()) return Optional.of(refusal("the lane " + lane.get() + " is not listed in my state"));
        if (AcceptBodyCheck.isAcceptRequest(tx)) {
            return Optional.of(AcceptBodyCheck.check(tx, pins.get(), memberKeyHash, l1::resolve, committed,
                    PayoutTxBuilder.costModels(params), tip));
        }
        return Optional.of(SettleBodyCheck.check(tx, pins.get(), memberKeyHash, l1::resolve, committed,
                PayoutTxBuilder.costModels(params), tip));
    }

    /**
     * Why no Settle or co-signed Accept may be built or signed now, or empty: the ledger has recorded the exit-mode
     * freeze, or the flag cannot be confirmed (ADR-065 D16, Q47): on a freeze-enabled domain (one with an open vault,
     * whose genesis requires the exit-mode observer) any failed read; on a domain without one, any failure but a
     * confirmed {@code UNSUPPORTED} (a consumer that does not serve the flag is not frozen).
     */
    static Optional<String> frozen(AssetSettlementSettings settings, CommittedClaims committed) {
        Optional<Boolean> recorded = committed.exitModeRule(settings.openVault().isPresent());
        if (recorded.isEmpty()) {
            return Optional.of("the exit-mode freeze flag cannot be confirmed (ADR-065 D16, fail closed)");
        }
        if (recorded.get()) {
            return Optional.of("the ledger has recorded the exit-mode freeze (ADR-065 D16)");
        }
        return Optional.empty();
    }

    private static SettleBodyCheck.Outcome refusal(String detail) {
        return new SettleBodyCheck.Refused(new SettleBodyCheck.Refusal(SettleBodyCheck.Refusal.Kind.HAZARD, detail));
    }

    /** The first configured vault with an input of {@code tx} at its address, resolved in this node's own view. */
    static Optional<VaultPins> spentVault(byte[] tx, List<VaultPins> vaults, NodeL1View l1) {
        List<ResolvedOutput> inputs = new ArrayList<>();
        try {
            for (TransactionInput input : Transaction.deserialize(tx).getBody().getInputs()) {
                l1.resolve(new ResolvedOutput.Outpoint(Hash32.ofHex(input.getTransactionId()), input.getIndex()))
                        .ifPresent(inputs::add);
            }
        } catch (Exception malformed) {
            return Optional.empty();
        }
        return vaults.stream().filter(pins -> inputs.stream().anyMatch(in -> in.sameAddress(pins.vaultAddress())))
                .findFirst();
    }

    /** The node's phase-2 evaluator as a cardano-client-lib evaluator. */
    static TransactionEvaluator evaluator(Supplier<TxEvaluationGateway> gateway) {
        return (cbor, inputs) -> {
            TxEvaluationGateway evaluation = gateway.get();
            if (evaluation == null || !evaluation.isTransactionEvaluationAvailable()) {
                return Result.error("transaction evaluation is unavailable");
            }
            try {
                List<EvaluationResult> results = new ArrayList<>();
                for (TxEvaluationResult result : evaluation.evaluateTransaction(cbor)) {
                    EvaluationResult converted = new EvaluationResult();
                    converted.setRedeemerTag(switch (result.tag().trim().toLowerCase(Locale.ROOT)) {
                        case "spend" -> RedeemerTag.Spend;
                        case "mint" -> RedeemerTag.Mint;
                        case "cert" -> RedeemerTag.Cert;
                        case "reward" -> RedeemerTag.Reward;
                        default -> throw new IllegalArgumentException("unsupported redeemer tag " + result.tag());
                    });
                    converted.setIndex(result.index());
                    converted.setExUnits(ExUnits.builder().mem(BigInteger.valueOf(result.memory()))
                            .steps(BigInteger.valueOf(result.steps())).build());
                    results.add(converted);
                }
                return Result.success("evaluated").withValue(results);
            } catch (Exception failure) {
                return Result.error(String.valueOf(failure.getMessage()));
            }
        };
    }

    /**
     * The co-sign service's operational status: {@code DEGRADED} with a {@code CONFIGURATION} failure while this
     * member's last refusal was {@code l1-tip-bound}, which an honest owner's body triggers only when this member's
     * clock lags the owner's by more than the allowed skew (D8h §1 step 0). Unknown otherwise.
     */
    static EffectExecutorOperationalSnapshot cosignSnapshot(AssetCosignService cosign) {
        boolean tipBound = cosign.lastRefusal()
                .map(refusal -> refusal.kind() == SettleBodyCheck.Refusal.Kind.L1_TIP_BOUND).orElse(false);
        if (!tipBound) return EffectExecutorOperationalSnapshot.unknown();
        return new EffectExecutorOperationalSnapshot(EffectExecutorOperationalSnapshot.Readiness.DEGRADED, 0, 0, 0, 0,
                0, EffectExecutorOperationalSnapshot.AgeBucket.NEVER,
                EffectExecutorOperationalSnapshot.AgeBucket.UNKNOWN,
                EffectExecutorOperationalSnapshot.FailureCode.CONFIGURATION);
    }

    /**
     * {@code snapshot} (the {@code Settle} attempts, D15a), {@code DEGRADED} with a {@code CONFIGURATION} failure while
     * this member's last co-sign refusal was {@code l1-tip-bound} (see {@link #cosignSnapshot}).
     */
    static EffectExecutorOperationalSnapshot withCosign(EffectExecutorOperationalSnapshot snapshot,
                                                        AssetCosignService cosign) {
        boolean tipBound = cosign.lastRefusal()
                .map(refusal -> refusal.kind() == SettleBodyCheck.Refusal.Kind.L1_TIP_BOUND).orElse(false);
        if (!tipBound) return snapshot;
        return new EffectExecutorOperationalSnapshot(EffectExecutorOperationalSnapshot.Readiness.DEGRADED,
                snapshot.attempts(), snapshot.successes(), snapshot.retryableFailures(), snapshot.terminalFailures(),
                snapshot.inFlight(), snapshot.lastSuccessAge(), snapshot.lastFailureAge(),
                EffectExecutorOperationalSnapshot.FailureCode.CONFIGURATION);
    }

    /**
     * A member that co-signs but never settles: it owns no effect type. When it relays exits (and proves
     * {@code Accept}s) or reconciles, it owns their timer and stops it on close.
     */
    static final class CosignOnly implements AppEffectExecutor {
        private final AssetCosignService cosign;
        private final ExitRelayTask relayer;
        private final DepositAcceptor acceptor;
        private final ReconciliationTask reconciliation;
        private volatile AutoCloseable tasks;

        CosignOnly(AssetCosignService cosign, ExitRelayTask relayer, DepositAcceptor acceptor,
                   ReconciliationTask reconciliation) {
            this.cosign = cosign;
            this.relayer = relayer;
            this.acceptor = acceptor;
            this.reconciliation = reconciliation;
        }

        Optional<ReconciliationTask> reconciliation() {
            return Optional.ofNullable(reconciliation);
        }

        Optional<ExitRelayTask> relayer() {
            return Optional.ofNullable(relayer);
        }

        Optional<DepositAcceptor> acceptor() {
            return Optional.ofNullable(acceptor);
        }

        void ownTasks(AutoCloseable tasks) {
            this.tasks = tasks;
        }

        private volatile Map<String, String> documents = Map.of();

        void publishDocuments(Map<String, String> documents) {
            this.documents = Map.copyOf(documents);
        }

        @Override
        public Optional<String> publicDocument(String name) {
            return Optional.ofNullable(documents.get(name));
        }

        @Override
        public void close() {
            AutoCloseable owned = tasks;
            if (owned == null) return;
            try {
                owned.close();
            } catch (Exception ignored) {
                // Bounded shutdown: the scheduler is stopped whatever the close reports.
            }
        }

        @Override
        public EffectExecutorOperationalSnapshot operationalSnapshot() {
            return cosignSnapshot(cosign);
        }

        @Override
        public String id() {
            return SCHEME;
        }

        @Override
        public Set<String> effectTypes() {
            return Set.of();
        }

        @Override
        public boolean supports(String effectType) {
            return false;
        }

        @Override
        public EffectExecution execute(EffectExecutionContext ctx, PendingEffect effect) {
            throw new IllegalStateException("the co-sign-only " + SCHEME + " product owns no effect type (got "
                    + (effect == null ? "null" : effect.type()) + "; " + SettlementBatchV1.EFFECT_TYPE
                    + " runs on the owner)");
        }
    }
}
