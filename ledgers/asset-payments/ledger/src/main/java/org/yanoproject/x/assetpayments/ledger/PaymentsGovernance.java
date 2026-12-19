package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Command;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.DecisionV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Proposal;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Cip113Wiring;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The ledger's threshold-governed commands (ADR-059 D14 "{@code ASSET_*}, {@code PAUSE} / {@code RESUME}", D8a),
 * decided in {@code apply()} from finalized {@link PaymentsGovernanceV1#TOPIC} messages, the way the EUTxO bridge
 * decides its governed parameters: approvals from distinct members of the membership epoch at the block's height
 * accumulate on the exact command bytes, and the epoch's threshold decides the command.
 *
 * <p><b>Asset lifecycle</b> (D14). {@code ACTIVE}, {@code DEPOSITS_PAUSED}, {@code TRANSFERS_PAUSED} and
 * {@code WIND_DOWN} move freely among each other; {@code RETIRED} is terminal. It is accepted <b>only from
 * {@code WIND_DOWN}</b>, and only once the vault has been in {@code WIND_DOWN} for at least
 * {@code retire-after-wind-down-ms} of block time ({@code ap/wind-down/<VaultId>} records when it entered), a window
 * that covers the L1 stability depth and app finality. {@code WIND_DOWN} credits no deposit, so a deposit that was
 * already on L1 but not yet stable when the wind-down began is observed and resolved within the window, before
 * retirement can be decided: retirement never races a pending deposit. It is then refused while the vault has any
 * liability or unpaid claim: available or reserved value, in the vault's asset or in lovelace (min-ADA credits and
 * claims' {@code vaultLovelace}). A {@code PAID_MISMATCH} claim keeps its value reserved (D10), so it blocks
 * retirement until the incident procedure resolves it. Every finalized deposit is resolved in the block that carries
 * it ({@code CREDITED}, {@code UNCREDITED} or {@code UNATTRIBUTED}, D6), so the ledger holds no deposit awaiting a
 * decision; a deposit that lands on L1 after retirement is recorded {@code UNCREDITED(DEPOSITS_PAUSED)} and leaves
 * through the exit-mode {@code Refund} (D8f) or a governed sweep (D8d), as every uncredited deposit does. Neither the
 * {@code AssetId} nor the vault binding ever changes (D14).
 *
 * <p><b>Domain status leaf</b> (D8a). {@code PAUSE} moves it {@code ACTIVE → PAUSED}, {@code RESUME}
 * {@code PAUSED → ACTIVE}, each with the deciding block's height and timestamp as {@code since} and the leaf's exit
 * delay kept. The brake takes effect on L1 at the first anchor of that height or later, through the status leaf the
 * vault's {@code Exit} proves (V3), and members stop co-signing {@code Settle} once committed state is not
 * {@code ACTIVE} (D9). A {@code HALTED} leaf (D10 {@code PAID_MISMATCH}) is neither paused nor resumed here.
 *
 * <p><b>CIP-113 assets</b> (ADR-061 D14, D6). {@code ASSET_HOLD} moves a CIP-113 asset to {@code ISSUER_HOLD} and
 * {@code ASSET_RESUME} back to {@code ACTIVE}; neither touches the domain status leaf, so proof {@code Exit} keeps no
 * brake (I47). {@code ASSET_REWIRE} approves the head wiring version of the named deployment ({@code Cip113Wiring}).
 * {@code ASSET_STATUS} never moves an asset into or out of {@code ISSUER_HOLD}, and keeps a CIP-113 entry's custody
 * pins.
 *
 * <p><b>Listing</b> (ADR-065 D6). {@code ASSET_REGISTER} lists a native token as a lane of the open vault: one new
 * registry entry {@code RegistryEntryV1(laneId, asset, openVaultScriptHash, openVaultAddress, ACTIVE, 0, height,
 * ticker, decimals)} and its id appended to {@code ap/lanes}. It is refused, with the reason in its decision record
 * and nothing else changed, without an open vault, for ADA, for an asset that already has a registry entry
 * (dedicated or lane, I29), at {@code max-lanes}, for a CIP-113 policy, for a ticker that is not 1-16 printable
 * characters or equals an existing ticker ignoring ASCII case, for decimals outside 0-19, and while the domain is
 * {@code HALTED}. No command rebinds or removes a lane; lanes use {@code ASSET_STATUS} like any vault.
 *
 * <p><b>Accounts and issuer controls</b> (ADR-066 D6). {@code ACCOUNT_HOLD} writes {@code ap/account-hold/<account>},
 * which refuses the account's transfers in and out and its voluntary withdrawals for every asset; it is refused
 * {@code NO_ESCAPE_HATCH} on a chain without {@code forced.*}, so a hold is always escapable. {@code ACCOUNT_RESUME}
 * removes it. {@code ASSET_CONTROLS_RELAX} clears issuer power bits of a controlled vault ({@code ap/controls/}), never
 * sets one; clearing {@code FREEZE} clears {@code FORCED_TRANSFER} and makes every freeze of the vault inert, and
 * clearing {@code PAUSE} ends an issuer pause. Members never set the admin, a role, the KYC policy or a power. The
 * decision's {@code from} and {@code to} are 0 / 1 (not held / held) for a hold and the power bits for a relax.
 *
 * <p><b>Replay safety.</b> A command names the number of governance commands decided so far; deciding one, applied
 * or refused, advances that number, writes its {@link DecisionV1} history record and voids every open proposal.
 * Every input that does not count (malformed, from a non-member, stale, a repeated approval) changes nothing but the
 * deterministic pruning of expired proposals.
 *
 * <p><b>Proposal capacity.</b> A member holds at most one open proposal it started; its newer command replaces it
 * while no other member has approved it, and is refused once one has, so no member's approval is ever dropped.
 * Approving another member's proposal uses no slot. One member can therefore never crowd out the others: a
 * {@code PAUSE} started by any member always gets a slot.
 */
final class PaymentsGovernance {
    /** What one governance message did; node-local diagnostics only. */
    enum Result {
        NO_MEMBERSHIP, MALFORMED, NOT_A_MEMBER, STALE, REPEATED, REPLACE_REFUSED, PROPOSALS_FULL, PENDING, APPLIED,
        REFUSED
    }

    private final AppChainMembershipView membership;
    private final byte[] domainStatusKey;
    private final long retireAfterWindDownMs;
    /** The wiring state of the domain's CIP-113 deployment, by its params policy; empty for any other policy. */
    private final Function<byte[], Optional<Cip113Wiring>> wiring;
    /** ADR-065: the genesis settings {@code ASSET_REGISTER} needs; empty for a ledger built without them. */
    private final Optional<AssetPaymentsSettings> settings;

    PaymentsGovernance(AppChainMembershipView membership, byte[] domainStatusKey, long retireAfterWindDownMs) {
        this(membership, domainStatusKey, retireAfterWindDownMs, policy -> Optional.empty());
    }

    PaymentsGovernance(AppChainMembershipView membership, byte[] domainStatusKey, long retireAfterWindDownMs,
                       Function<byte[], Optional<Cip113Wiring>> wiring) {
        this(membership, domainStatusKey, retireAfterWindDownMs, wiring, Optional.empty());
    }

    PaymentsGovernance(AppChainMembershipView membership, byte[] domainStatusKey, long retireAfterWindDownMs,
                       Function<byte[], Optional<Cip113Wiring>> wiring, Optional<AssetPaymentsSettings> settings) {
        this.settings = settings;
        this.membership = membership;
        this.domainStatusKey = domainStatusKey.clone();
        this.retireAfterWindDownMs = retireAfterWindDownMs;
        this.wiring = wiring;
    }

    Result process(AssetAccounts.Store state, byte[] sender, byte[] body, AppBlock block) {
        if (membership == null) return Result.NO_MEMBERSHIP;
        Command command;
        try {
            command = Command.decode(body);
        } catch (IllegalArgumentException malformed) {
            return Result.MALFORMED;
        }
        AppChainMembershipEpoch epoch = membership.epochAt(block.height());
        if (epoch == null || sender == null || sender.length != 32
                || !epoch.members().contains(HexFormat.of().formatHex(sender))) {
            return Result.NOT_A_MEMBER;
        }
        long sequence = sequence(state);
        if (command.sequence() != sequence) return Result.STALE;

        List<Proposal> stored = state.get(AssetPaymentsContract.governanceProposalsKey())
                .map(PaymentsGovernanceV1::decodeProposals).orElse(List.of());
        List<Proposal> live = new ArrayList<>();
        for (Proposal proposal : stored) {
            // An approval binds the epoch it was given in and lives for the approval window.
            if (proposal.epochFromHeight() == epoch.fromHeight()
                    && block.height() - proposal.firstHeight() < PaymentsGovernanceV1.APPROVAL_WINDOW_BLOCKS) {
                live.add(proposal);
            }
        }
        boolean pruned = live.size() != stored.size();
        byte[] bytes = command.encode();
        int index = -1;
        for (int i = 0; i < live.size(); i++) {
            if (live.get(i).sameCommand(bytes)) index = i;
        }
        Proposal proposal;
        if (index < 0) {
            // The sender's newer command replaces the proposal it started before, so the table holds at most one
            // proposal per member of the epoch and no member can crowd out the others (D15 PAUSE). A proposal other
            // members have approved is not replaced: their approvals stay until it decides or expires.
            if (live.stream().anyMatch(open -> open.proposedBy(sender) && open.approvers().size() > 1)) {
                if (pruned) writeProposals(state, live);
                return Result.REPLACE_REFUSED;
            }
            live.removeIf(open -> open.proposedBy(sender));
            if (live.size() >= PaymentsGovernanceV1.MAX_OPEN_PROPOSALS) {
                // Unreachable while an epoch has at most MAX_APPROVERS members; kept as a bound on the record.
                if (pruned) writeProposals(state, live);
                return Result.PROPOSALS_FULL;
            }
            proposal = new Proposal(bytes, epoch.fromHeight(), block.height(), sender, List.of(sender));
            live.add(proposal);
        } else {
            if (live.get(index).contains(sender)) {
                if (pruned) writeProposals(state, live);
                return Result.REPEATED;
            }
            proposal = live.get(index).with(sender);
            live.set(index, proposal);
        }
        if (proposal.approvers().size() < epoch.threshold()) {
            writeProposals(state, live);
            return Result.PENDING;
        }
        DecisionV1 decision = decide(state, sequence, bytes, command, proposal.approvers(), block);
        state.put(AssetPaymentsContract.governanceHistoryKey(sequence), decision.encode());
        state.put(AssetPaymentsContract.governanceSequenceKey(), PaymentsRecords.encodeU64s(sequence + 1));
        state.delete(AssetPaymentsContract.governanceProposalsKey());
        return decision.outcome() == PaymentsGovernanceV1.Outcome.APPLIED ? Result.APPLIED : Result.REFUSED;
    }

    static long sequence(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.governanceSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
    }

    private static void writeProposals(AssetAccounts.Store state, List<Proposal> proposals) {
        if (proposals.isEmpty()) {
            state.delete(AssetPaymentsContract.governanceProposalsKey());
        } else {
            state.put(AssetPaymentsContract.governanceProposalsKey(), PaymentsGovernanceV1.encodeProposals(proposals));
        }
    }

    private DecisionV1 decide(AssetAccounts.Store state, long sequence, byte[] bytes, Command command,
                              List<byte[]> approvers, AppBlock block) {
        return switch (command.action()) {
            case PaymentsGovernanceV1.AssetStatusChange change -> assetStatus(state, sequence, bytes, change,
                    approvers, block);
            case PaymentsGovernanceV1.Pause ignored -> domainStatus(state, sequence, bytes, approvers, block,
                    DomainStatusV1.Status.ACTIVE, DomainStatusV1.Status.PAUSED);
            case PaymentsGovernanceV1.Resume ignored -> domainStatus(state, sequence, bytes, approvers, block,
                    DomainStatusV1.Status.PAUSED, DomainStatusV1.Status.ACTIVE);
            case PaymentsGovernanceV1.AssetHold hold -> hold(state, sequence, bytes, hold.vaultId(), approvers, block,
                    true);
            case PaymentsGovernanceV1.AssetResume resume -> hold(state, sequence, bytes, resume.vaultId(), approvers,
                    block, false);
            case PaymentsGovernanceV1.AssetRewire rewire -> rewire(state, sequence, bytes, rewire, approvers, block);
            case PaymentsGovernanceV1.AssetRegister register -> register(state, sequence, bytes, register, approvers,
                    block);
            case PaymentsGovernanceV1.AccountHold hold -> accountHold(state, sequence, bytes, hold, approvers, block);
            case PaymentsGovernanceV1.AccountResume resume -> accountResume(state, sequence, bytes, resume, approvers,
                    block);
            case PaymentsGovernanceV1.AssetControlsRelax relax -> relax(state, sequence, bytes, relax, approvers,
                    block);
        };
    }

    /** ADR-066 D6 {@code ACCOUNT_HOLD}: only on a chain whose escape hatch is configured (D1). */
    private DecisionV1 accountHold(AssetAccounts.Store state, long sequence, byte[] bytes,
                                   PaymentsGovernanceV1.AccountHold hold, List<byte[]> approvers, AppBlock block) {
        byte[] key = AssetPaymentsContract.accountHoldKey(hold.accountId());
        int from = state.get(key).isPresent() ? 1 : 0;
        if (settings.flatMap(AssetPaymentsSettings::forced).isEmpty()
                || settings.flatMap(AssetPaymentsSettings::exitModeObserverId).isEmpty()) {
            return refused(sequence, bytes, block, approvers, Optional.empty(), from, ControlRecords.NO_ESCAPE_HATCH);
        }
        if (from == 1) return refused(sequence, bytes, block, approvers, Optional.empty(), from, "ALREADY_HELD");
        state.put(key, new ControlRecords.AccountHoldV1(hold.reasonHash(), sequence, block.height()).encode());
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.empty(), 0, 1,
                PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /** ADR-066 D6 {@code ACCOUNT_RESUME}. */
    private static DecisionV1 accountResume(AssetAccounts.Store state, long sequence, byte[] bytes,
                                            PaymentsGovernanceV1.AccountResume resume, List<byte[]> approvers,
                                            AppBlock block) {
        byte[] key = AssetPaymentsContract.accountHoldKey(resume.accountId());
        if (state.get(key).isEmpty()) {
            return refused(sequence, bytes, block, approvers, Optional.empty(), 0, "NOT_HELD");
        }
        state.delete(key);
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.empty(), 1, 0,
                PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /** ADR-066 D6 {@code ASSET_CONTROLS_RELAX}: clear-only, on a vault whose genesis declared controls. */
    private static DecisionV1 relax(AssetAccounts.Store state, long sequence, byte[] bytes,
                                    PaymentsGovernanceV1.AssetControlsRelax relax, List<byte[]> approvers,
                                    AppBlock block) {
        Optional<Hash32> subject = Optional.of(relax.vaultId());
        Optional<AssetControlsV1> current = AssetControls.controls(state, relax.vaultId());
        if (current.isEmpty()) return refused(sequence, bytes, block, approvers, subject, 0, "NO_CONTROLS");
        AssetControlsV1 next = current.get().relaxed(relax.powers());
        int from = current.get().powers();
        if (next.powers() == from) return refused(sequence, bytes, block, approvers, subject, from, "NO_CHANGE");
        state.put(AssetPaymentsContract.controlsKey(relax.vaultId()), next.encode());
        byte[] pause = AssetPaymentsContract.issuerPauseKey(relax.vaultId());
        if (!next.has(AssetControlsV1.PAUSE) && state.get(pause).isPresent()) state.delete(pause);
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, subject, from,
                next.powers(), PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /** ADR-065 D6 {@code ASSET_REGISTER}: the seven conditions, then one registry entry and one {@code ap/lanes} id. */
    private DecisionV1 register(AssetAccounts.Store state, long sequence, byte[] bytes,
                                PaymentsGovernanceV1.AssetRegister register, List<byte[]> approvers, AppBlock block) {
        AssetId asset = register.asset();
        int active = AssetStatus.ACTIVE.code();
        Optional<AssetPaymentsSettings.OpenVault> open = settings.flatMap(AssetPaymentsSettings::openVault);
        if (open.isEmpty()) {
            return refused(sequence, bytes, block, approvers, Optional.empty(), active, "NO_OPEN_VAULT");
        }
        Hash32 domainId = settings.get().domainId();
        Optional<Hash32> subject = asset.isAda() ? Optional.empty() : Optional.of(GatewayIds.laneId(domainId, asset));
        // The registry as committed: the dedicated entries (their asset, custody and ticker never change) and the
        // listed lanes' entries.
        List<RegistryEntryV1> dedicated = new ArrayList<>();
        Set<String> tickers = new HashSet<>();
        for (RegistryEntryV1 vault : settings.get().vaults()) {
            RegistryEntryV1 entry = state.get(AssetPaymentsContract.registryKey(vault.vaultId()))
                    .map(RegistryEntryV1::decode).orElse(vault);
            dedicated.add(entry);
            if (!entry.ticker().isEmpty()) tickers.add(AssetPaymentsSettings.foldTicker(entry.ticker()));
        }
        List<Hash32> lanes = state.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes)
                .orElse(List.of());
        Set<AssetId> laneAssets = new HashSet<>();
        for (Hash32 laneId : lanes) {
            Optional<RegistryEntryV1> entry = state.get(AssetPaymentsContract.registryKey(laneId))
                    .map(RegistryEntryV1::decode);
            entry.ifPresent(found -> {
                laneAssets.add(found.asset());
                tickers.add(AssetPaymentsSettings.foldTicker(found.ticker()));
            });
        }
        String refusal = AssetPaymentsSettings.laneRefusal(asset, register.ticker(), register.decimals(), dedicated,
                laneAssets, tickers, lanes.size(), open.get().maxLanes());
        // I29 against committed state too: an entry under either id refuses the listing whatever the lists say.
        if (refusal == null && (state.get(AssetPaymentsContract.registryKey(GatewayIds.vaultId(domainId, asset,
                GatewayIds.DEDICATED_ORDINAL))).isPresent()
                || state.get(AssetPaymentsContract.registryKey(subject.orElseThrow())).isPresent())) {
            refusal = "ALREADY_REGISTERED";
        }
        if (refusal == null && DomainStatusV1.decode(state.get(domainStatusKey).orElseThrow(() ->
                new IllegalStateException("the domain status leaf is written at genesis"))).status()
                == DomainStatusV1.Status.HALTED) {
            refusal = "DOMAIN_HALTED";
        }
        if (refusal != null) return refused(sequence, bytes, block, approvers, subject, active, refusal);
        Hash32 laneId = subject.orElseThrow();
        RegistryEntryV1 entry = new RegistryEntryV1(laneId, asset, open.get().scriptHash(), open.get().address(),
                AssetStatus.ACTIVE, 0, block.height(), register.ticker(), (int) register.decimals());
        state.put(AssetPaymentsContract.registryKey(laneId), entry.encode());
        List<Hash32> next = new ArrayList<>(lanes);
        next.add(laneId);
        state.put(AssetPaymentsContract.lanesKey(), PaymentsRecords.encodeLanes(next));
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, subject, active, active,
                PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /** {@code ASSET_HOLD} ({@code hold}) or {@code ASSET_RESUME} of one CIP-113 asset (ADR-061 D14). */
    private DecisionV1 hold(AssetAccounts.Store state, long sequence, byte[] bytes, Hash32 vaultId,
                            List<byte[]> approvers, AppBlock block, boolean hold) {
        Optional<RegistryEntryV1> entry = state.get(AssetPaymentsContract.registryKey(vaultId))
                .map(RegistryEntryV1::decode);
        int from = entry.map(e -> e.status().code()).orElse(AssetStatus.ACTIVE.code());
        Cip113Governance.Result result = hold ? Cip113Governance.hold(state, vaultId)
                : Cip113Governance.resume(state, vaultId);
        if (result != Cip113Governance.Result.APPLIED) {
            return refused(sequence, bytes, block, approvers, Optional.of(vaultId), from, result.name());
        }
        int to = (hold ? AssetStatus.ISSUER_HOLD : AssetStatus.ACTIVE).code();
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.of(vaultId),
                from, to, PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /** {@code ASSET_REWIRE}: the named deployment's head version, approved with the reviewed delegates (D6). */
    private DecisionV1 rewire(AssetAccounts.Store state, long sequence, byte[] bytes,
                              PaymentsGovernanceV1.AssetRewire rewire, List<byte[]> approvers, AppBlock block) {
        Optional<Cip113Wiring> deployment = wiring.apply(rewire.paramsPolicy());
        if (deployment.isEmpty()) {
            return refused(sequence, bytes, block, approvers, Optional.empty(), 0, "UNKNOWN_DEPLOYMENT");
        }
        Cip113Wiring.Result result = deployment.get().rewire(state, new ProgrammableDepositDatumV1.Outpoint(
                rewire.versionTxId(), rewire.versionIndex()), rewire.transferDelegate(), rewire.thirdPartyDelegate(),
                rewire.unfrackingDelegate());
        if (result != Cip113Wiring.Result.APPROVED) {
            return refused(sequence, bytes, block, approvers, Optional.empty(), 0, result.name());
        }
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.empty(), 0, 0,
                PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    private DecisionV1 assetStatus(AssetAccounts.Store state, long sequence, byte[] bytes,
                                          PaymentsGovernanceV1.AssetStatusChange change, List<byte[]> approvers,
                                          AppBlock block) {
        Hash32 vaultId = change.vaultId();
        AssetStatus to = change.status();
        Optional<RegistryEntryV1> entry = state.get(AssetPaymentsContract.registryKey(vaultId))
                .map(RegistryEntryV1::decode);
        if (entry.isEmpty()) {
            return refused(sequence, bytes, block, approvers, Optional.of(vaultId), to.code(), "UNKNOWN_VAULT");
        }
        AssetStatus from = entry.get().status();
        String refusal = null;
        if (from == to) {
            refusal = "NO_CHANGE";
        } else if (to == AssetStatus.ISSUER_HOLD) {
            refusal = "USE_ASSET_HOLD";
        } else if (from == AssetStatus.ISSUER_HOLD) {
            refusal = "USE_ASSET_RESUME";
        } else if (from == AssetStatus.RETIRED) {
            refusal = "RETIRED_IS_FINAL";
        } else if (to == AssetStatus.RETIRED && from != AssetStatus.WIND_DOWN) {
            refusal = "NOT_WOUND_DOWN";
        } else if (to == AssetStatus.RETIRED && !windDownElapsed(state, vaultId, block.timestamp())) {
            refusal = "WIND_DOWN_WINDOW";
        } else if (to == AssetStatus.RETIRED) {
            AssetAccounts.VaultCounters counters = new AssetAccounts(AssetPaymentsContract.PREFIX, state)
                    .counters(vaultId);
            if (counters.reserved().signum() != 0 || counters.lovelaceReserved().signum() != 0) {
                refusal = "UNPAID_CLAIMS";
            } else if (counters.available().signum() != 0 || counters.lovelaceAvailable().signum() != 0) {
                refusal = "OUTSTANDING_LIABILITIES";
            } else if (!liabilitiesZero(counters)) {
                // I4 says credited − paid = available + reserved; a nonzero remainder is ledger inconsistency.
                refusal = "LEDGER_INCONSISTENT";
            }
        }
        if (refusal != null) {
            return refused(sequence, bytes, block, approvers, Optional.of(vaultId), from.code(), refusal);
        }
        // withStatus keeps every other field, a CIP-113 entry's custody pins included.
        state.put(AssetPaymentsContract.registryKey(vaultId), entry.get().withStatus(to).encode());
        if (to == AssetStatus.WIND_DOWN) {
            state.put(AssetPaymentsContract.windDownKey(vaultId),
                    PaymentsRecords.encodeU64s(block.height(), block.timestamp()));
        } else {
            state.delete(AssetPaymentsContract.windDownKey(vaultId));
        }
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.of(vaultId),
                from.code(), to.code(), PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    /**
     * Whether the vault has been in {@code WIND_DOWN} for the retirement window. A missing record (never written for a
     * vault in {@code WIND_DOWN}, which genesis and every governed move write) counts as not elapsed.
     */
    private boolean windDownElapsed(AssetAccounts.Store state, Hash32 vaultId, long blockTimeMs) {
        return state.get(AssetPaymentsContract.windDownKey(vaultId))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 2)[1])
                .filter(sinceMs -> blockTimeMs - sinceMs >= retireAfterWindDownMs)
                .isPresent();
    }

    private static boolean liabilitiesZero(AssetAccounts.VaultCounters counters) {
        return counters.credited().subtract(counters.paid()).equals(BigInteger.ZERO)
                && counters.lovelaceCredited().subtract(counters.lovelacePaid()).equals(BigInteger.ZERO);
    }

    private DecisionV1 domainStatus(AssetAccounts.Store state, long sequence, byte[] bytes, List<byte[]> approvers,
                                    AppBlock block, DomainStatusV1.Status required, DomainStatusV1.Status next) {
        DomainStatusV1 current = DomainStatusV1.decode(state.get(domainStatusKey)
                .orElseThrow(() -> new IllegalStateException("the domain status leaf is written at genesis")));
        if (current.status() != required) {
            String reason = current.status() == DomainStatusV1.Status.HALTED ? "DOMAIN_HALTED"
                    : required == DomainStatusV1.Status.ACTIVE ? "NOT_ACTIVE" : "NOT_PAUSED";
            return refused(sequence, bytes, block, approvers, Optional.empty(), current.status().code(), reason);
        }
        state.put(domainStatusKey, new DomainStatusV1(next, block.height(), block.timestamp(),
                current.exitDelayMs()).encode());
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, Optional.empty(),
                current.status().code(), next.code(), PaymentsGovernanceV1.Outcome.APPLIED, "");
    }

    private static DecisionV1 refused(long sequence, byte[] bytes, AppBlock block, List<byte[]> approvers,
                                      Optional<Hash32> subject, int status, String reason) {
        return new DecisionV1(sequence, bytes, block.height(), block.timestamp(), approvers, subject, status, status,
                PaymentsGovernanceV1.Outcome.REFUSED, reason);
    }
}
