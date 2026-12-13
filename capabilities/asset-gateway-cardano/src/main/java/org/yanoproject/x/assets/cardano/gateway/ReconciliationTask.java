package org.yanoproject.x.assets.cardano.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs;
import org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableSettlement;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation.Report;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation.Verdict;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.LaneTopUpV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * This node's periodic L1 reconciliation (ADR-059 D15), read-only and node-local: per vault it scans every output at
 * the vault address in its own L1 view, reads the vault's counters, deposit records and {@code RESERVED} claims from
 * committed state, and the shards' live nullifier roots, and reports {@link VaultReconciliation} per unit.
 *
 * <p>Every L1 read of a pass is taken inside one point-pinned read of the L1 view, so all of them share one named
 * point, slot <b>and</b> block hash ({@link NodeL1View#snapshot}); committed reads are pinned per vault to one height,
 * read before and after and read again when it moved (at most {@link #ATTEMPTS} times), otherwise reported
 * {@code UNAVAILABLE}. A view that cannot name its applied point (no slot, or no block hash) is {@code UNAVAILABLE},
 * never a {@code DISCREPANCY}, and so is any other unavailable read, so a partial or unnamed view never alerts.
 *
 * <p><b>Outputs.</b> The latest reports ({@link #lastReports()}); the {@link TaskProduct#RECONCILIATION} executor
 * snapshot (a {@code DISCREPANCY} pass is a terminal {@code CONFLICT} failure, an {@code UNAVAILABLE} one retryable)
 * in the app-chain status and metrics; a WARN line per discrepant vault with its explanation, and an INFO line when a
 * vault's verdict changes; and, when {@code reconciliation.report-file} is set, the whole report as JSON, replaced
 * atomically each pass. It never writes consensus state: on a discrepancy the runbook's governed {@code PAUSE} is the
 * members' decision (D15).
 */
final class ReconciliationTask {
    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationTask.class);
    static final int ATTEMPTS = 3;

    private final NodeL1View l1;
    private final CommittedClaims committed;
    private final List<VaultPins> vaults;
    private final Optional<Path> reportFile;
    private final LongSupplier clock;
    private final TaskProduct product = new TaskProduct(TaskProduct.RECONCILIATION);
    private final Map<Hash32, Verdict> verdicts = new HashMap<>();
    private volatile List<Report> last = List.of();

    /** ADR-065: the open vault, reconciled per listed lane with one open-vault bucket; empty without one. */
    private final Optional<AssetSettlementSettings> openVault;
    private List<String> lastDoctor = List.of();
    private final Optional<NodeStateProofs.AtHeight> proofs;
    /** The per-address safety cap of the pinned L1 read (Q48, O20). */
    private final long maxAddressOutputs;

    ReconciliationTask(NodeL1View l1, CommittedClaims committed, List<VaultPins> vaults, Optional<Path> reportFile,
                       LongSupplier clock) {
        this(l1, committed, vaults, reportFile, clock, Optional.empty());
    }

    ReconciliationTask(NodeL1View l1, CommittedClaims committed, List<VaultPins> vaults, Optional<Path> reportFile,
                       LongSupplier clock, Optional<AssetSettlementSettings> openVault) {
        this(l1, committed, vaults, reportFile, clock, openVault, Optional.empty());
    }

    /** With this node's proof service, which the open vault's doctor probes in exit mode. */
    ReconciliationTask(NodeL1View l1, CommittedClaims committed, List<VaultPins> vaults, Optional<Path> reportFile,
                       LongSupplier clock, Optional<AssetSettlementSettings> openVault,
                       Optional<NodeStateProofs.AtHeight> proofs) {
        this.proofs = Objects.requireNonNull(proofs, "proofs");
        this.openVault = openVault.filter(settings -> settings.openVault().isPresent());
        this.maxAddressOutputs = openVault.map(settings -> settings.tasks().reconciliationMaxAddressOutputs())
                .orElse(NodeL1View.DEFAULT_MAX_ADDRESS_OUTPUTS);
        this.l1 = Objects.requireNonNull(l1, "l1");
        this.committed = Objects.requireNonNull(committed, "committed");
        this.vaults = List.copyOf(vaults);
        this.reportFile = Objects.requireNonNull(reportFile, "report file");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    TaskProduct product() {
        return product;
    }

    List<Report> lastReports() {
        return last;
    }

    /** This node's assembly, whose pending inserts the open-vault attribution adds as candidate groups (Q20). */
    private volatile OwnerAssembly assembly;

    void useAssembly(OwnerAssembly assembly) {
        this.assembly = assembly;
    }

    /** The L1 point of the current pass's latest snapshot, once one was established (Q57). */
    private Optional<VaultReconciliation.L1Point> passPoint = Optional.empty();
    /**
     * The units still triggering when the previous pass exhausted its retakes (O24, Q62); empty after any pass that
     * did not exhaust them.
     */
    private Set<Hash32> exhaustedLastPass = Set.of();
    /** The units currently marked persistent, so the transition into persistence is logged once (Q63). */
    private Set<Hash32> persistent = Set.of();
    /** The prefix of the note that marks a report persistent (O24, Q68). */
    static final String PERSISTENT = "persistent: ";

    /**
     * The persistent note of one row (Q68): a dedicated vault is itself the persistent unit; a lane triggered the
     * retake on this pass, while the unit that has been short on consecutive passes is its open vault.
     */
    private String persistentNote(Hash32 id) {
        Hash32 unit = unitOf(id);
        if (unit.equals(id)) {
            return PERSISTENT + "this vault has been short above the L1 snapshot on consecutive passes";
        }
        return PERSISTENT + "the open vault " + unit + " has been short above the L1 snapshot on consecutive passes;"
                + " this lane triggered the retake on this pass";
    }

    private static boolean isPersistent(Report report) {
        return report.notes().stream().anyMatch(note -> note.startsWith(PERSISTENT));
    }

    /**
     * One pass over every vault; returns one line per vault. A pass that fails in any way replaces the previous
     * verdicts with UNAVAILABLE (Q58); every row carries the point of the snapshot its attempt acquired, when it
     * acquired one (Q57, Q60). The checked reports are published first; the open vault's doctor then runs once, after
     * the reconciliation reads and outside its retries, and cannot change them (Q59, Q64).
     */
    synchronized String runOnce() {
        passPoint = Optional.empty();
        List<Report> reports;
        try {
            reports = pass();
        } catch (RuntimeException failure) {
            reports = unavailableAll("the pass failed: " + failure);
        }
        Optional<VaultReconciliation.L1Point> point = passPoint;
        if (point.isPresent()) {
            reports = reports.stream().map(report -> report.l1Point().isPresent() ? report
                    : report.withPoint(point.get())).toList();
        }
        reports.forEach(this::log);
        // Q63: the transition into persistence is logged once, even while the verdict stays UNAVAILABLE.
        // Q66: keyed by unit (a dedicated vault, or the open vault), one WARN per unit entering persistence, naming
        // the vaults or lanes whose shortfall it is.
        Map<Hash32, List<Hash32>> nowPersistent = new LinkedHashMap<>();
        for (Report report : reports) {
            if (isPersistent(report)) {
                nowPersistent.computeIfAbsent(unitOf(report.vaultId()), unit -> new ArrayList<>())
                        .add(report.vaultId());
            }
        }
        nowPersistent.forEach((unit, ids) -> {
            if (!persistent.contains(unit)) {
                LOG.warn("asset reconciliation: unit {} is persistently newer than the L1 snapshot for {} (treat as a"
                        + " possible alert)", unit, ids);
            }
        });
        persistent = Set.copyOf(nowPersistent.keySet());
        last = List.copyOf(reports);
        boolean conflict = reports.stream().anyMatch(report -> report.verdict() == Verdict.DISCREPANCY);
        boolean unavailable = reports.stream().anyMatch(report -> report.verdict() == Verdict.UNAVAILABLE);
        product.record(conflict ? TaskProduct.Pass.CONFLICT
                : unavailable ? TaskProduct.Pass.WAITING : TaskProduct.Pass.ACTED);
        reportFile.ifPresent(this::write);
        // Q64: diagnostics only after the checked reports are published.
        if (openVault.isPresent()) doctor();
        controlsDoctor();
        afterQueueDoctor();
        Optional<String> inbox = inboxDoctor();
        String outcome = String.join("; ", reports.stream().map(report -> "vault " + report.vaultId() + " "
                + report.verdict() + persistence(report)).toList());
        // ADR-059 R5 / I24: an orphaned forced request, or an undecided scan, shows in the pass's outcome too.
        return inbox.map(line -> outcome.isEmpty() ? line : outcome + "; " + line).orElse(outcome);
    }

    /** Q66: the summary's persistence mark of one row, naming its unit when the row is a lane. */
    private String persistence(Report report) {
        if (!isPersistent(report)) return "";
        Hash32 unit = unitOf(report.vaultId());
        return unit.equals(report.vaultId()) ? " (persistent)" : " (persistent, open vault " + unit + ")";
    }

    /**
     * One L1 snapshot with what it covers (O19, Q49): {@code coveredHeight} is the committed height read immediately
     * BEFORE the snapshot (committed state at that height reflects only L1 observations that were stable before the
     * snapshot, so the snapshot covers it), and {@code ownGroups} this node's pending insert groups, captured before
     * the snapshot too.
     */
    private record Taken(Optional<Long> coveredHeight, Map<Integer, List<List<Hash32>>> ownGroups,
                         NodeL1View.L1Snapshot snapshot) {
    }

    /** Captures the covered height, then this node's pending insert groups, then the snapshot of {@code addresses}. */
    private Optional<Taken> take(List<byte[]> addresses) {
        Optional<Long> covered = committedHeight();
        OwnerAssembly own = assembly;
        Map<Integer, List<List<Hash32>>> groups = own == null || openVault.isEmpty() ? Map.of()
                : own.pendingGroups(openVault.get().openVault().orElseThrow().pins().openVaultId());
        return l1.snapshot(addresses, maxAddressOutputs).map(snapshot -> new Taken(covered, groups, snapshot));
    }

    /**
     * One pass (Q23, Q25, Q30, Q32, Q40-Q43, Q46, Q51-Q53, O16, O19): read the covered height H0, then take ONE
     * snapshot of every L1 address of the pass (the exit-mode thread, every vault address, the open-vault address and
     * the shard addresses) inside one point-pinned read ({@link NodeL1View#snapshot}), decide the mode from it, and
     * compute every report; so every row of a pass has one L1 point and one mode. Exit mode is the ledger's recorded
     * freeze, or the thread verified in {@code EXIT} in the snapshot by the observer's strict decoder (O14, Q30, Q39);
     * then the pass reports, per address, the raw custody and no verdict (ADR-065 D16 r12), the committed height
     * informational only (Q43). Normal mode needs the flag confirmed not recorded by the members' rule (O18, Q47) and
     * the thread verified {@code NORMAL}; otherwise every report is UNAVAILABLE. Committed reads stay pinned per vault
     * (one height before and after). The flag is read again after a normal pass by the same rule (Q46): recorded
     * reports the snapshot in exit mode, unconfirmed leaves no verdict. A {@code DISCREPANCY} or {@code FLOOR_SHORT}
     * computed from committed state above H0 may reflect an L1 observation the snapshot predates (O19): the WHOLE pass
     * is taken again, reading the vaults that triggered it first, right after the new snapshot (O22), at most
     * {@link #ATTEMPTS} times, and otherwise every report is UNAVAILABLE. {@code IN_FLIGHT} is not an alert and stands.
     */
    private List<Report> pass() {
        Optional<NodeL1View.ThreadPins> thread = threadPins();
        List<byte[]> addresses = new ArrayList<>();
        thread.ifPresent(pins -> addresses.add(pins.address()));
        for (VaultPins pins : vaults) {
            addresses.add(pins.vaultAddress());
            addresses.add(pins.shardAddress());
        }
        openVault.ifPresent(settings -> {
            OpenVaultPins open = settings.openVault().orElseThrow().pins();
            addresses.add(open.address());
            addresses.add(open.shardAddress());
        });
        Set<Hash32> first = new LinkedHashSet<>();
        Set<Hash32> previous = exhaustedLastPass;
        exhaustedLastPass = Set.of(); // Q62: only a pass that exhausts its retakes sets it again
        Set<Hash32> stillTriggering = Set.of();
        Set<Hash32> triggeringIds = Set.of();
        List<Report> finalReports = List.of();
        boolean coveredUnknown = false;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            passPoint = Optional.empty(); // Q60: a failed attempt never carries a discarded attempt's point
            Optional<Taken> taken = take(addresses);
            if (taken.isEmpty()) {
                return failedSnapshot("the L1 view could not be acquired or names no applied point (slot and block"
                        + " hash), or applies kept landing during its pinned read");
            }
            NodeL1View.L1Snapshot snapshot = taken.get().snapshot();
            passPoint = Optional.of(snapshot.point());
            Optional<Boolean> flag = committed.exitModeRule(openVault.isPresent());
            NodeL1View.ThreadMode mode = threadMode(thread, snapshot);
            boolean exit = flag.orElse(false) || mode == NodeL1View.ThreadMode.EXIT;
            if (!exit && (flag.isEmpty() || mode != NodeL1View.ThreadMode.NORMAL)) {
                return unavailableAll("the exit mode cannot be established (ledger flag "
                        + flag.map(String::valueOf).orElse("unconfirmed") + ", thread " + mode + ")");
            }
            if (exit) return exitModeReports(snapshot);
            List<Report> reports = normalReports(taken.get(), first);
            finalReports = reports;
            // Q46: the flag again, by the same rule. A freeze recorded while committed state was read reports the same
            // L1 snapshot in exit mode; a flag that cannot be confirmed now leaves no verdict.
            Optional<Boolean> after = committed.exitModeRule(openVault.isPresent());
            if (after.isEmpty()) return unavailableAll("the exit-mode flag could not be confirmed after the pass");
            if (after.get()) return exitModeReports(snapshot);
            Optional<Long> covered = taken.get().coveredHeight();
            // Q65: an unknown covered height (or report height) still retakes, conservatively, but only a shortfall
            // whose two heights are known and ordered counts toward persistence.
            Set<Hash32> newer = new LinkedHashSet<>();
            Set<Hash32> knownNewer = new LinkedHashSet<>();
            Set<Hash32> knownIds = new LinkedHashSet<>();
            for (Report report : reports) {
                if (!SHORTFALLS.contains(report.verdict())) continue;
                boolean known = covered.isPresent() && report.height() >= 0;
                if (known && report.height() <= covered.get()) continue;
                newer.add(unitOf(report.vaultId()));
                if (known) {
                    knownNewer.add(unitOf(report.vaultId()));
                    knownIds.add(report.vaultId());
                }
            }
            if (newer.isEmpty()) return reports;
            // O22, O23: the retake reads every unit that triggered so far right after its snapshot, before committed
            // state moves on.
            first.addAll(newer);
            stillTriggering = Set.copyOf(knownNewer);
            triggeringIds = Set.copyOf(knownIds);
            coveredUnknown = covered.isEmpty();
        }
        // O24, Q62: a unit still triggering when this pass exhausted its retakes, as it was when the previous pass
        // exhausted them, is marked persistent: an alert that a snapshot slower than the app block interval keeps
        // turning into UNAVAILABLE.
        Set<Hash32> exhausted = stillTriggering;
        Set<Hash32> ids = triggeringIds;
        exhaustedLastPass = exhausted;
        String why = coveredUnknown
                ? "committed state could not be checked against the L1 snapshot: covered height unknown"
                : "committed state newer than the L1 snapshot";
        // Q66, Q67: one UNAVAILABLE row per row of the final attempt (no committed read again, so no lane can drop
        // out); only the vaults or lanes whose shortfall it is are marked, never their healthy siblings.
        List<Report> rows = new ArrayList<>();
        for (Report report : finalReports) {
            Report row = Report.unavailable(report.vaultId(), report.asset(), why);
            Hash32 unit = unitOf(report.vaultId());
            rows.add(ids.contains(report.vaultId()) && exhausted.contains(unit) && previous.contains(unit)
                    ? row.withNote(persistentNote(report.vaultId())) : row);
        }
        return rows;
    }

    /**
     * The alerting verdicts a newer committed state could explain away (O19). {@code IN_FLIGHT} is not an alert and
     * stands (O22): retaking on it would not converge under traffic.
     */
    private static final Set<Verdict> SHORTFALLS = Set.of(Verdict.DISCREPANCY, Verdict.FLOOR_SHORT);

    /** The unit a report belongs to: a dedicated vault's id, or the open vault's id for a lane or its bucket. */
    private Hash32 unitOf(Hash32 reportId) {
        for (VaultPins pins : vaults) {
            if (pins.vaultId().equals(reportId)) return reportId;
        }
        return openVault.map(settings -> settings.openVault().orElseThrow().pins().openVaultId()).orElse(reportId);
    }

    /**
     * Q55: no snapshot could be taken. When the ledger flag establishes exit mode, one address-scoped UNAVAILABLE row
     * per custody address with the reason and no point; otherwise every report is UNAVAILABLE.
     */
    private List<Report> failedSnapshot(String why) {
        if (!committed.exitModeRule(openVault.isPresent()).orElse(false)) return unavailableAll(why);
        List<Report> reports = new ArrayList<>();
        custodyAddresses().forEach((id, address) -> reports.add(Report.unavailableAddress(id, address,
                Optional.empty(), "exit mode: " + why)));
        return reports;
    }

    /** Every custody address an exit-mode pass reports: each dedicated vault's, then the open vault's. */
    private Map<Hash32, byte[]> custodyAddresses() {
        Map<Hash32, byte[]> addresses = new LinkedHashMap<>();
        for (VaultPins pins : vaults) addresses.put(pins.vaultId(), pins.vaultAddress());
        openVault.ifPresent(settings -> {
            OpenVaultPins open = settings.openVault().orElseThrow().pins();
            addresses.put(open.openVaultId(), open.address());
        });
        return addresses;
    }

    private static NodeL1View.ThreadMode threadMode(Optional<NodeL1View.ThreadPins> thread,
                                                    NodeL1View.L1Snapshot snapshot) {
        return thread.map(pins -> NodeL1View.threadMode(snapshot, pins)).orElse(NodeL1View.ThreadMode.UNKNOWN);
    }

    /** The domain's one exit-mode thread, from the first dedicated vault's pins or the open vault's. */
    private Optional<NodeL1View.ThreadPins> threadPins() {
        if (!vaults.isEmpty()) return Optional.of(NodeL1View.ThreadPins.of(vaults.getFirst()));
        return openVault.map(settings -> {
            OpenVaultPins open = settings.openVault().orElseThrow().pins();
            return NodeL1View.ThreadPins.of(open.addressNetworkId(), open.exitModeScriptHash(),
                    open.exitModePolicyId());
        });
    }

    /**
     * Every report of a normal pass, in the canonical order (each dedicated vault, then the open vault's lanes and
     * bucket). The units in {@code first} (O22: those whose shortfall triggered this retake) are read first, right
     * after the snapshot, then the rest.
     */
    private List<Report> normalReports(Taken taken, Set<Hash32> first) {
        Map<Hash32, Supplier<List<Report>>> units = new LinkedHashMap<>();
        for (VaultPins pins : vaults) {
            units.put(pins.vaultId(), () -> {
                try {
                    return List.of(reconcile(pins, taken.snapshot()));
                } catch (RuntimeException failure) {
                    return List.of(unavailable(pins, "the pass failed: " + failure));
                }
            });
        }
        openVault.ifPresent(settings -> {
            OpenVaultPins open = settings.openVault().orElseThrow().pins();
            units.put(open.openVaultId(), () -> {
                try {
                    return reconcileOpen(settings, taken);
                } catch (RuntimeException failure) {
                    return openUnavailable(open, committed.lanes().orElse(List.of()), "the pass failed: " + failure);
                }
            });
        });
        Map<Hash32, List<Report>> read = new HashMap<>();
        units.forEach((id, unit) -> {
            if (first.contains(id)) read.put(id, unit.get());
        });
        units.forEach((id, unit) -> {
            if (!read.containsKey(id)) read.put(id, unit.get());
        });
        List<Report> reports = new ArrayList<>();
        units.keySet().forEach(id -> reports.addAll(read.get(id)));
        return reports;
    }

    /**
     * ADR-065 D16 (r12): the exit-mode pass. Per address (each dedicated vault's and the open vault's), the raw custody
     * at the snapshot's named point, unclassified and with no verdict; an address the snapshot could not read whole is
     * UNAVAILABLE alone. The committed height is informational only and never invalidates the L1 totals (Q43).
     */
    private List<Report> exitModeReports(NodeL1View.L1Snapshot snapshot) {
        long height = committedHeight().orElse(-1L);
        java.util.OptionalLong frozen = committed.exitModeFrozenHeight();
        List<Report> reports = new ArrayList<>();
        custodyAddresses().forEach((id, address) -> reports.add(snapshot.at(address)
                .map(outputs -> VaultReconciliation.exitModeAddress(id, address, snapshot.point(), outputs, height,
                        frozen))
                .orElseGet(() -> Report.unavailableAddress(id, address, Optional.of(snapshot.point()),
                        "exit mode: the address could not be read whole at the pass's named point: "
                                + snapshot.failure(address)))));
        return reports;
    }

    private void doctor() {
        try {
            // ADR-065 C7: the doctor check of the bootstraps, logged when it changes.
            List<String> warnings = OpenVaultDoctor.check(openVault.get().openVault().orElseThrow().pins(), l1,
                    committed, proofs);
            if (!warnings.equals(lastDoctor)) warnings.forEach(warning -> LOG.warn("{}", warning));
            lastDoctor = warnings;
        } catch (RuntimeException unavailable) {
            // The doctor reads only; an unavailable view is told by the reports.
        }
    }

    private String lastAfterQueue = "";

    /**
     * ADR-066 D8 (Codex N18): the doctor flags after-commit events the payments ledger dropped because its queue was
     * full or an event could not be encoded; a binding never fired for them. Logged when the count changes.
     */
    private void afterQueueDoctor() {
        try {
            committed.afterQueueDrops().ifPresent(drops -> {
                String line = afterQueueWarning(drops[0], drops[1]);
                if (!line.equals(lastAfterQueue) && !line.isEmpty()) LOG.warn("{}", line);
                lastAfterQueue = line;
            });
        } catch (RuntimeException unavailable) {
            // The doctor reads only.
        }
    }

    private volatile ForcedInboxGuard inboxGuard;
    private List<ForcedInboxGuard.Orphan> lastOrphans = List.of();

    /** ADR-059 R5 / I24: the doctor also checks the forced inbox for requests the ledger never recorded. */
    void useInboxGuard(ForcedInboxGuard guard) {
        this.inboxGuard = guard;
    }

    /** The orphans the last pass found (logged loudly whenever the set changes). */
    List<ForcedInboxGuard.Orphan> inboxOrphans() {
        return lastOrphans;
    }

    /** The pass's line for the forced inbox: the orphans, or why the scan could not decide; empty when clean. */
    private Optional<String> inboxDoctor() {
        ForcedInboxGuard guard = inboxGuard;
        if (guard == null) return Optional.empty();
        try {
            ForcedInboxGuard.Scan scan = guard.scan(false);
            if (scan.unknown().isPresent()) {
                return Optional.of("forced inbox check undecided: " + scan.unknown().get());
            }
            if (!scan.orphans().equals(lastOrphans) && !scan.orphans().isEmpty()) {
                LOG.error("{}", guard.describe(scan.orphans()));
            }
            lastOrphans = scan.orphans();
            return scan.orphans().isEmpty() ? Optional.empty() : Optional.of(guard.describe(scan.orphans()));
        } catch (RuntimeException unavailable) {
            return Optional.of("forced inbox check undecided: " + unavailable);
        }
    }

    /** The doctor's line for a drop count, or empty when nothing was dropped. */
    static String afterQueueWarning(long dropped, long lastDroppedId) {
        return dropped == 0 ? "" : "asset-payments: " + dropped + " after-commit event(s) were dropped (last id "
                + lastDroppedId + "): bindings on them never fired; drain the queue or raise afterEventsPerBlock"
                + " (ADR-066 D8; node-local check, never consensus)";
    }

    private List<String> lastControls = List.of();
    private Map<Hash32, ControlsListingDoctor.Outcome> lastOutcomes = Map.of();

    /**
     * ADR-066 D1: the listing check of issuer controls (node-local). Each vault's outcome is logged when it changes: a
     * pass at INFO, a refusal as an error, a registry node out of this node's view as a warning.
     */
    private void controlsDoctor() {
        try {
            List<ControlsListingDoctor.Outcome> outcomes = ControlsListingDoctor.outcomes(vaults, l1, committed);
            for (ControlsListingDoctor.Outcome outcome : ControlsListingDoctor.changed(lastOutcomes, outcomes)) {
                switch (outcome.kind()) {
                    case PASSED -> LOG.info("{}", outcome.line());
                    case REFUSED -> LOG.error("{}", outcome.line());
                    case NOT_VISIBLE -> LOG.warn("{}", outcome.line());
                }
            }
            Map<Hash32, ControlsListingDoctor.Outcome> next = new LinkedHashMap<>();
            outcomes.forEach(outcome -> next.put(outcome.vaultId(), outcome));
            lastOutcomes = next;
            lastControls = outcomes.stream().filter(outcome -> outcome.kind() == ControlsListingDoctor.Outcome.Kind
                    .REFUSED).map(ControlsListingDoctor.Outcome::line).toList();
        } catch (RuntimeException unavailable) {
            // The doctor reads only; an unavailable view is told by the reports.
        }
    }

    /** The latest listing errors of issuer controls (ADR-066 D1); empty when none. */
    List<String> controlsListingErrors() {
        return lastControls;
    }

    private List<Report> unavailableAll(String why) {
        List<Report> reports = new ArrayList<>();
        for (VaultPins pins : vaults) reports.add(unavailable(pins, why));
        openVault.ifPresent(settings -> reports.addAll(openUnavailable(settings.openVault().orElseThrow().pins(),
                committed.lanes().orElse(List.of()), why)));
        return reports;
    }

    /**
     * Every shard's live UTxO of a shard address, read whole in the pass's snapshot (Q19): empty when the address could
     * not be read completely, so a truncated page never hides a shard thread.
     */
    private static Optional<Map<Integer, Optional<Hash32>>> shardRoots(VaultPins pins,
                                                                       NodeL1View.L1Snapshot snapshot) {
        Optional<List<ResolvedOutput>> outputs = snapshot.at(pins.shardAddress());
        if (outputs.isEmpty()) return Optional.empty();
        Map<Integer, Optional<Hash32>> roots = new HashMap<>();
        for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
            AssetId token = pins.shardToken(shard);
            int index = shard;
            roots.put(shard, outputs.get().stream().filter(out -> out.quantityOf(token).equals(BigInteger.ONE))
                    .findFirst().flatMap(ResolvedOutput::inlineDatum).flatMap(GatewayDatums::shardDatum)
                    .filter(datum -> datum.shardIndex() == index).map(GatewayDatums.ShardDatum::nullifierRoot));
        }
        return Optional.of(roots);
    }

    /**
     * One dedicated vault in normal mode: its L1 side is the pass's snapshot; its committed side is pinned to one
     * height (the counters read before and after), read again when it moved.
     */
    private Report reconcile(VaultPins pins, NodeL1View.L1Snapshot snapshot) {
        Optional<List<ResolvedOutput>> outputs = snapshot.at(pins.vaultAddress());
        if (outputs.isEmpty()) {
            return unavailable(pins, "the L1 view could not read the vault address whole: "
                    + snapshot.failure(pins.vaultAddress()));
        }
        Optional<Map<Integer, Optional<Hash32>>> roots = shardRoots(pins, snapshot);
        if (roots.isEmpty()) {
            return unavailable(pins, "the L1 view could not read the whole shard address: "
                    + snapshot.failure(pins.shardAddress()));
        }
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Optional<SettlementQueries.CountersView> before = committed.counters(pins.vaultId());
            if (before.isEmpty()) return unavailable(pins, "the committed counters are unavailable");
            Optional<CommittedClaims.Index> index = committed.index();
            if (index.isEmpty()) return unavailable(pins, "the committed claim index is unavailable");
            Map<Hash32, Optional<DepositRecordV1>> records = new HashMap<>();
            for (ResolvedOutput out : outputs.get()) {
                if (PayoutTxBuilder.accepted(out, pins)) continue;
                // ADR-061 D6: a CIP-113 deposit's record is keyed by its origin, and only deposit-shaped outputs
                // carry one.
                Optional<Hash32> id = pins.cip113() ? ProgrammableSettlement.depositIdOf(pins, out)
                        : Optional.of(GatewayIds.depositId(pins.vaultId(), out.outpoint().txId(),
                        out.outpoint().index()));
                if (id.isEmpty()) continue;
                Hash32 depositId = id.get();
                Optional<Optional<DepositRecordV1>> record = committed.depositLookup(depositId);
                if (record.isEmpty()) return unavailable(pins, "a committed deposit record is unavailable");
                records.put(depositId, record.get());
            }
            Set<Integer> ahead = new TreeSet<>();
            for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                Optional<Hash32> root = roots.get().get(shard);
                // A shard not on L1 (not bootstrapped) has paid nothing, so it is never ahead.
                if (root.isPresent() && !ShardMirror.of(shard, index.get().paid(pins.vaultId(), shard))
                        .matches(root.get())) {
                    ahead.add(shard);
                }
            }
            Optional<SettlementQueries.CountersView> after = committed.counters(pins.vaultId());
            if (after.isEmpty() || after.get().height() != before.get().height()) {
                continue; // committed state moved during the reads: read it again against the same snapshot
            }
            List<ClaimLeafV1> reserved = index.get().reserved(pins.vaultId()).stream()
                    .map(ExitRelayer.Candidate::leaf).toList();
            VaultReconciliation.Consensus consensus = new VaultReconciliation.Consensus(before.get().height(),
                    before.get().counters(), id -> records.getOrDefault(id, Optional.empty()), reserved, ahead);
            VaultReconciliation.L1Scan scan = new VaultReconciliation.L1Scan(Optional.of(snapshot.point()),
                    outputs.get(), true);
            if (pins.cip113()) {
                var deployment = pins.programmable().orElseThrow().deployment();
                return VaultReconciliation.reconcileProgrammable(VaultReconciliation.Vault.of(pins), consensus, scan,
                        deployment.plbHash(), deployment.networkId());
            }
            return VaultReconciliation.reconcile(VaultReconciliation.Vault.of(pins), consensus, scan);
        }
        return unavailable(pins, "committed state kept moving during the pass");
    }

    /**
     * The committed height this node reads now: the first dedicated vault's counters, or without one the first listed
     * lane's; empty when unreadable.
     */
    private Optional<Long> committedHeight() {
        if (!vaults.isEmpty()) {
            return committed.counters(vaults.getFirst().vaultId()).map(SettlementQueries.CountersView::height);
        }
        Optional<List<Hash32>> lanes = committed.lanes();
        if (lanes.isEmpty()) return Optional.empty();
        if (lanes.get().isEmpty()) return Optional.of(0L);
        return committed.counters(lanes.get().getFirst()).map(SettlementQueries.CountersView::height);
    }

    /**
     * ADR-065 D12, D16: the open vault's pass. Its L1 side (the open address and the shard address) is the pass's
     * snapshot; its committed side is one height (Q18): the height is read with the lane list, exactly those lanes are
     * resolved once, every lane's counters must be at that height, and afterwards the height and the lane list are
     * read again, the committed reads retried on any change.
     * Every output's record is read under the id the deposit observer reports; the in-flight payouts of each lane are
     * attributed per shard (Q11, Q20); then {@link VaultReconciliation#reconcileOpen}: one report per lane and one for
     * the open-vault bucket.
     */
    private List<Report> reconcileOpen(AssetSettlementSettings settings, Taken taken) {
        NodeL1View.L1Snapshot snapshot = taken.snapshot();
        OpenVaultPins open = settings.openVault().orElseThrow().pins();
        Optional<List<ResolvedOutput>> outputs = snapshot.at(open.address());
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Optional<Long> height = committedHeight();
            Optional<List<Hash32>> listed = committed.lanes();
            if (height.isEmpty() || listed.isEmpty()) {
                return openUnavailable(open, listed.orElse(List.of()), "the committed height or the committed lanes"
                        + " are unavailable");
            }
            List<VaultPins> resolved = OpenVaultLanes.resolve(settings, committed, listed.get());
            if (resolved.size() != listed.get().size()) {
                // Q10 (O2): a listed lane whose registry entry this node cannot resolve is never left out.
                return openUnavailable(open, listed.get(), "a listed lane's registry entry cannot be resolved");
            }
            Map<Hash32, SettlementQueries.CountersView> counters = new HashMap<>();
            List<VaultPins> lanes = new ArrayList<>();
            boolean moved = false;
            for (VaultPins lane : resolved) {
                Optional<SettlementQueries.CountersView> view = committed.counters(lane.vaultId());
                if (view.isEmpty()) return openUnavailable(open, listed.get(), "lane counters unavailable");
                if (view.get().height() != height.get()) moved = true;
                counters.put(lane.vaultId(), view.get());
                lanes.add(lane);
            }
            if (moved) continue;
            Optional<CommittedClaims.Index> index = committed.index();
            if (outputs.isEmpty()) {
                return openUnavailable(open, listed.get(), "the L1 view could not read the open address whole: "
                        + snapshot.failure(open.address()));
            }
            if (index.isEmpty()) return openUnavailable(open, listed.get(), "the committed claim index is unavailable");
            Map<Hash32, Optional<DepositRecordV1>> records = new HashMap<>();
            boolean missing = false;
            for (ResolvedOutput out : outputs.get()) {
                if (lanes.stream().anyMatch(lane -> PayoutTxBuilder.accepted(out, lane))) continue;
                Hash32 id = out.assets().isEmpty() ? out.inlineDatum().flatMap(LaneTopUpV1::decode)
                        .map(LaneTopUpV1::laneId).orElse(open.laneOf(out.assets())) : open.laneOf(out.assets());
                Hash32 depositId = GatewayIds.depositId(id, out.outpoint().txId(), out.outpoint().index());
                Optional<Optional<DepositRecordV1>> record = committed.depositLookup(depositId);
                if (record.isEmpty()) {
                    missing = true;
                    break;
                }
                records.put(depositId, record.get());
            }
            if (missing) return openUnavailable(open, listed.get(), "a committed deposit record is unavailable");

            // Q11, Q20 (O3, O9): each shard's in-flight payouts are the reserved claims whose nullifiers, with the
            // committed inserts, the live lane continuations' paid ids and this node's own pending inserts, explain
            // its live root; a shard that cannot be explained falls back, alone, to its lanes' reserved claims.
            Set<Hash32> laneIds = new LinkedHashSet<>(listed.get());
            // Q29: only accepted custody of a listed lane is payout evidence; look-alikes never are.
            List<List<Hash32>> continuations = VaultReconciliation.continuationGroups(outputs.get(), lanes);
            Set<Hash32> pendingIds = new java.util.HashSet<>();
            List<String> fallbacks = new ArrayList<>();
            if (!lanes.isEmpty()) {
                Optional<Map<Integer, Optional<Hash32>>> roots = shardRoots(lanes.getFirst(), snapshot);
                if (roots.isEmpty()) {
                    return openUnavailable(open, listed.get(), "the L1 view could not read the whole shard address: "
                            + snapshot.failure(lanes.getFirst().shardAddress()));
                }
                List<ClaimLeafV1> reservedAll = new ArrayList<>();
                for (Hash32 lane : laneIds) {
                    index.get().reserved(lane).forEach(candidate -> reservedAll.add(candidate.leaf()));
                }
                for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                    Optional<Hash32> root = roots.get().get(shard);
                    if (root.isEmpty()) continue;
                    int s = shard;
                    List<Hash32> paid = index.get().paid(laneIds, shard);
                    List<List<Hash32>> groups = new ArrayList<>(continuations);
                    // Q28, Q49: one group per pending transaction of this node, each all-or-nothing, as captured
                    // before the snapshot.
                    groups.addAll(taken.ownGroups().getOrDefault(shard, List.of()));
                    List<ClaimLeafV1> reservedOnShard = reservedAll.stream()
                            .filter(leaf -> SettlementBatchV1.shardOf(leaf.claimId()) == s).toList();
                    VaultReconciliation.Attribution attribution = VaultReconciliation.attributeShard(shard,
                            root.get(), paid, groups, reservedOnShard);
                    pendingIds.addAll(attribution.pending());
                    if (attribution.conservative()) fallbacks.add(Integer.toString(shard));
                }
            }

            // Q9, Q18: the height and the lane list are those the committed reads started from.
            if (!height.equals(committedHeight()) || !listed.equals(committed.lanes())) continue;
            List<VaultReconciliation.OpenLane> openLanes = new ArrayList<>();
            for (VaultPins lane : lanes) {
                List<ClaimLeafV1> reserved = index.get().reserved(lane.vaultId()).stream()
                        .map(ExitRelayer.Candidate::leaf).toList();
                SettlementQueries.CountersView view = counters.get(lane.vaultId());
                openLanes.add(new VaultReconciliation.OpenLane(lane, new VaultReconciliation.Consensus(view.height(),
                        view.counters(), id -> records.getOrDefault(id, Optional.empty()), reserved, Set.of(),
                        Optional.of(pendingIds))));
            }
            List<Report> reports = new ArrayList<>(VaultReconciliation.reconcileOpen(open, openLanes,
                    id -> records.getOrDefault(id, Optional.empty()), new VaultReconciliation.L1Scan(
                    Optional.of(snapshot.point()), outputs.get(), true), height.get()).all());
            if (fallbacks.isEmpty()) return reports;
            String note = "shards " + fallbacks + " hold inserts this scan cannot attribute to a lane; their reserved"
                    + " claims are counted as possibly in flight (conservative)";
            return reports.stream().map(report -> report.withNote(note)).toList();
        }
        return openUnavailable(open, committed.lanes().orElse(List.of()), "committed state kept moving during the"
                + " pass");
    }

    /** The open vault's pass is UNAVAILABLE: every listed lane and the bucket (Q10). */
    private static List<Report> openUnavailable(OpenVaultPins open, List<Hash32> lanes, String why) {
        List<Report> reports = new ArrayList<>();
        for (Hash32 lane : lanes) reports.add(Report.unavailable(lane, AssetId.ADA, why));
        reports.add(Report.unavailable(open.openVaultId(), AssetId.ADA, why));
        return reports;
    }

    private static Report unavailable(VaultPins pins, String why) {
        return Report.unavailable(pins.vaultId(), pins.asset(), why);
    }

    private void log(Report report) {
        Verdict previous = verdicts.put(report.vaultId(), report.verdict());
        if (report.verdict() == Verdict.DISCREPANCY) {
            for (VaultReconciliation.Unit unit : report.units()) {
                if (unit.verdict() != Verdict.DISCREPANCY) continue;
                LOG.warn("asset reconciliation DISCREPANCY: vault {} unit {} at committed height {}, L1 {}: {}",
                        report.vaultId(), unit.unit(), report.height(), report.l1Point().map(point -> "slot "
                                + point.slot() + " block " + point.blockHash()).orElse("unknown"),
                        unit.explanation());
            }
        } else if (previous != report.verdict()) {
            LOG.info("asset reconciliation: vault {} is {} (was {}){}", report.vaultId(), report.verdict(),
                    previous == null ? "unknown" : previous, report.notes().isEmpty() ? "" : ": " + report.notes());
        }
    }

    private void write(Path file) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", "yano-x-asset-reconciliation-v1");
        document.put("generatedAtMs", clock.getAsLong());
        document.put("vaults", last.stream().map(Report::toMap).toList());
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, Json.write(document) + "\n", StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            LOG.warn("asset reconciliation report {} could not be written: {}", file, failure.toString());
        }
    }

    /** The few JSON shapes a report holds: maps, lists, strings, numbers, booleans. */
    static final class Json {
        private Json() {
        }

        static String write(Object value) {
            StringBuilder out = new StringBuilder();
            append(out, value);
            return out.toString();
        }

        private static void append(StringBuilder out, Object value) {
            switch (value) {
                case null -> out.append("null");
                case Map<?, ?> map -> {
                    out.append('{');
                    boolean first = true;
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (!first) out.append(',');
                        first = false;
                        string(out, String.valueOf(entry.getKey()));
                        out.append(':');
                        append(out, entry.getValue());
                    }
                    out.append('}');
                }
                case List<?> list -> {
                    out.append('[');
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) out.append(',');
                        append(out, list.get(i));
                    }
                    out.append(']');
                }
                case Number number -> out.append(number);
                case Boolean bool -> out.append(bool);
                default -> string(out, value.toString());
            }
        }

        private static void string(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                            out.append(String.format("\\u%04x", (int) c));
                        } else {
                            out.append(c);
                        }
                    }
                }
            }
            out.append('"');
        }
    }
}
