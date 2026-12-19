package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * ADR-065 D7-D9, D16 and 059-D8g: what the owner of a deposit can do to recover it. The node computes it from the
 * facts it holds at the response's committed point: the mode (the recorded exit-mode freeze and its frozen height),
 * the record (status, reason, height), the vault kind, the lane's state, the ledger's own verdict on a claim of this
 * record and on a release of it, whether the token can be listed, and, for a credited record in exit mode, whether
 * the holder's exit leaf in the frozen root holds a balance (known only when the freeze was recorded at the frozen
 * height; otherwise the frozen root is named as the condition). The reference client renders this guidance; it does
 * not compute it.
 * {@code recovery-vectors-v1.json} pins the guidance's shape and every case.
 *
 * <ul>
 *   <li>Normal mode. A credited record needs nothing. A dedicated vault's record never changes, so an uncredited one
 *       leaves only through a governed sweep. An open-vault held record ({@code PENDING_LISTING}) can always be
 *       released; it is claimed as the ledger's claim verdict says (now; when its lane is creditable; after making
 *       room under the balance limits; after registering), once its token is listed, or, when the token is not known,
 *       only if governance can list it. A token that can never be listed, or a winding-down or retired lane, is
 *       release only. Every other releasable reason is release only ({@code UNKNOWN_BENEFICIARY} after registering).
 *       A released record is refunded on L1 with {@code RefundReleased} once an anchor at or above its release height
 *       is on L1. Anything else is a governed sweep.</li>
 *   <li>Exit mode. Never a release or {@code RefundReleased}. A record at or below the frozen height: credited, its
 *       value is the holder's exit balance ({@code BalanceExit}) if the holder's exit leaf in the frozen root holds
 *       one (said as a condition unless established); uncredited, {@code RefundUncredited}. A record written after
 *       the frozen height is absent from the frozen root ({@code RefundAbsent}), except an open-vault record whose
 *       height a claim or release rewrote, and any record when the frozen height is unknown: then every frozen-root
 *       alternative is given with its condition, none picked. An output with no record is {@code RefundAbsent}.</li>
 * </ul>
 *
 * <p>Every refund pays the refund address in the deposit datum and is signed by its refund key: it needs a payable
 * refund address, and for a {@code DATUM_MALFORMED} record a valid refund address and refund key.
 */
final class DepositRecovery {
    enum Mode { NORMAL, EXIT }

    enum Action { CLAIM_DEPOSIT, RELEASE_DEPOSIT, REFUND_RELEASED, GOVERNED_SWEEP, REFUND_UNCREDITED, REFUND_ABSENT,
        BALANCE_EXIT }

    enum When { NOW, WHEN_CREDITABLE, ONCE_LISTED, IF_LISTABLE, AFTER_REGISTERING, AFTER_MAKING_ROOM, ONCE_ANCHORED,
        IF_CREDITED_AT_FROZEN_ROOT, IF_UNCREDITED_AT_FROZEN_ROOT, IF_ABSENT_AT_FROZEN_ROOT, IF_IN_FROZEN_EXIT_LEAF }

    enum Needs { PAYABLE_REFUND_ADDRESS, VALID_REFUND_ADDRESS_AND_KEY }

    /** Whether a token that is not listed can be listed (ADR-065 D6): known yes, known never, or not known. */
    enum Listability { LISTABLE, NEVER, UNKNOWN }

    enum Note { CREDIT_NOT_IN_HOLDER_BALANCE }

    /** The claim refusals whose deposit becomes claimable once the lane's credit gate opens (D6). */
    private static final Set<String> GATES = Set.of("DEPOSITS_PAUSED", "LANE_NOT_FUNDED", "NOT_BOOTSTRAPPED",
            "NOT_ANCHORED", "THREAD_NOT_PLACED", "LANE_NOT_LISTED");

    /** A record's recovery-relevant fields. */
    record Record(DepositRecordV1.Status status, Reason reason, long height) {
        static Record of(DepositRecordV1 record) {
            return new Record(record.status(), record.reason(), record.height());
        }
    }

    /** A listed lane's registry status name and whether it credits now. */
    record Lane(String status, boolean creditable) { }

    /**
     * @param frozen       the ledger has recorded exit mode
     * @param frozenHeight the frozen root's app height, when known
     * @param record       the record, or empty for an output with no record
     * @param dedicated    the record is a dedicated vault's
     * @param lane         the record's lane, when it is listed now
     * @param listability  whether the record's token, when not listed, can be listed
     * @param claimVerdict   the ledger's verdict on a claim of this record by its beneficiary ("" when it applies)
     * @param releaseVerdict the ledger's verdict on a release of this record by its beneficiary ("" when it applies)
     * @param exitBalance    whether the holder's exit leaf for the record's vault in the frozen root holds a balance,
     *                       when established
     */
    record Input(boolean frozen, OptionalLong frozenHeight, Optional<Record> record, boolean dedicated,
                 Optional<Lane> lane, Listability listability, Optional<String> claimVerdict,
                 Optional<String> releaseVerdict, Optional<Boolean> exitBalance) { }

    record Option(Action action, When when) { }

    record Guidance(Mode mode, List<Option> options, Optional<Needs> needs, Optional<Long> anchorHeight,
                    Optional<Note> note) {
        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("mode", mode.name());
            List<Object> list = new ArrayList<>();
            for (Option option : options) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("action", option.action().name());
                item.put("when", option.when().name());
                list.add(item);
            }
            view.put("options", list);
            view.put("refundNeeds", needs.map(Enum::name).orElse(null));
            view.put("anchorHeight", anchorHeight.orElse(null));
            view.put("note", note.map(Enum::name).orElse(null));
            return view;
        }
    }

    private DepositRecovery() {
    }

    static Guidance of(Input input) {
        return input.frozen() ? exit(input) : normal(input);
    }

    private static Guidance normal(Input input) {
        List<Option> options = new ArrayList<>();
        if (input.record().isEmpty()) return guidance(Mode.NORMAL, options, null, null, null);
        Record record = input.record().get();
        if (record.status() == DepositRecordV1.Status.UNATTRIBUTED) {
            options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
            return guidance(Mode.NORMAL, options, null, null, null);
        }
        if (record.status() != DepositRecordV1.Status.UNCREDITED) {
            return guidance(Mode.NORMAL, options, null, null, null);
        }
        if (input.dedicated()) {
            options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
            return guidance(Mode.NORMAL, options, null, null, null);
        }
        Reason reason = record.reason();
        if (reason == Reason.RELEASED) {
            options.add(new Option(Action.REFUND_RELEASED, When.ONCE_ANCHORED));
            return guidance(Mode.NORMAL, options, Needs.PAYABLE_REFUND_ADDRESS, record.height(), null);
        }
        if (reason == Reason.PENDING_LISTING) {
            if (input.lane().isPresent()) {
                Lane lane = input.lane().get();
                // A lane that no longer accepts deposits never credits a claim again (D9 retirement).
                if (!lane.status().equals("WIND_DOWN") && !lane.status().equals("RETIRED")) {
                    claimWhen(input.claimVerdict(), lane.creditable())
                            .ifPresent(when -> options.add(new Option(Action.CLAIM_DEPOSIT, when)));
                }
            } else if (input.listability() == Listability.LISTABLE) {
                options.add(new Option(Action.CLAIM_DEPOSIT, When.ONCE_LISTED));
            } else if (input.listability() == Listability.UNKNOWN) {
                options.add(new Option(Action.CLAIM_DEPOSIT, When.IF_LISTABLE));
            }
            releaseWhen(input.releaseVerdict(), When.NOW)
                    .ifPresent(when -> options.add(new Option(Action.RELEASE_DEPOSIT, when)));
            return guidance(Mode.NORMAL, options, releasable(options), null, null);
        }
        if (DepositRecordV1.RELEASABLE.contains(reason)) {
            releaseWhen(input.releaseVerdict(), reason == Reason.UNKNOWN_BENEFICIARY ? When.AFTER_REGISTERING
                    : When.NOW).ifPresent(when -> options.add(new Option(Action.RELEASE_DEPOSIT, when)));
            return guidance(Mode.NORMAL, options, releasable(options), null, null);
        }
        options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
        return guidance(Mode.NORMAL, options, null, null, null);
    }

    /** When the ledger's claim verdict lets the claim apply; empty when it never can for this signer and record. */
    private static Optional<When> claimWhen(Optional<String> verdict, boolean creditable) {
        if (verdict.isEmpty()) return Optional.of(creditable ? When.NOW : When.WHEN_CREDITABLE);
        String code = verdict.get();
        if (code.isEmpty()) return Optional.of(When.NOW);
        if (GATES.contains(code)) return Optional.of(When.WHEN_CREDITABLE);
        if (code.equals("BALANCE_OVERFLOW")) return Optional.of(When.AFTER_MAKING_ROOM);
        if (code.equals("UNKNOWN_BENEFICIARY") || code.equals(OpenVaultViews.ACCOUNT_NOT_REGISTERED)) {
            return Optional.of(When.AFTER_REGISTERING);
        }
        return Optional.empty();
    }

    /** When the ledger's release verdict lets the release apply; the fallback when no verdict is given. */
    private static Optional<When> releaseWhen(Optional<String> verdict, When fallback) {
        if (verdict.isEmpty()) return Optional.of(fallback);
        if (verdict.get().isEmpty()) return Optional.of(When.NOW);
        if (verdict.get().equals(OpenVaultViews.ACCOUNT_NOT_REGISTERED)) return Optional.of(When.AFTER_REGISTERING);
        return Optional.empty();
    }

    /** A release leads to a refund to the datum's refund address. */
    private static Needs releasable(List<Option> options) {
        return options.stream().anyMatch(option -> option.action() == Action.RELEASE_DEPOSIT)
                ? Needs.PAYABLE_REFUND_ADDRESS : null;
    }

    private static Guidance exit(Input input) {
        List<Option> options = new ArrayList<>();
        if (input.record().isEmpty()) {
            options.add(new Option(Action.REFUND_ABSENT, When.NOW));
            return guidance(Mode.EXIT, options, Needs.PAYABLE_REFUND_ADDRESS, null, null);
        }
        Record record = input.record().get();
        if (record.status() == DepositRecordV1.Status.UNATTRIBUTED
                || record.status() == DepositRecordV1.Status.OPERATIONAL) {
            return guidance(Mode.EXIT, options, null, null, null);
        }
        boolean credited = record.status() == DepositRecordV1.Status.CREDITED;
        // CLAIM_DEPOSIT and RELEASE_DEPOSIT rewrite an open-vault record's height to the transition's.
        boolean rewritten = !input.dedicated() && (credited || record.reason() == Reason.RELEASED);
        Needs needs = record.reason() == Reason.DATUM_MALFORMED ? Needs.VALID_REFUND_ADDRESS_AND_KEY
                : Needs.PAYABLE_REFUND_ADDRESS;
        OptionalLong frozenHeight = input.frozenHeight();
        if (frozenHeight.isPresent() && record.height() <= frozenHeight.getAsLong()) {
            if (credited) {
                if (input.exitBalance().isEmpty()) {
                    options.add(new Option(Action.BALANCE_EXIT, When.IF_IN_FROZEN_EXIT_LEAF));
                    return guidance(Mode.EXIT, options, null, null, null);
                }
                if (!input.exitBalance().get()) {
                    return guidance(Mode.EXIT, options, null, null, Note.CREDIT_NOT_IN_HOLDER_BALANCE);
                }
                options.add(new Option(Action.BALANCE_EXIT, When.NOW));
                return guidance(Mode.EXIT, options, null, null, null);
            }
            options.add(new Option(Action.REFUND_UNCREDITED, When.NOW));
            return guidance(Mode.EXIT, options, needs, null, null);
        }
        if (frozenHeight.isEmpty()) {
            // Which root the record is in cannot be established: every alternative, with its condition.
            if (credited) options.add(new Option(Action.BALANCE_EXIT, When.IF_CREDITED_AT_FROZEN_ROOT));
            if (!credited || rewritten) {
                options.add(new Option(Action.REFUND_UNCREDITED, When.IF_UNCREDITED_AT_FROZEN_ROOT));
            }
            options.add(new Option(Action.REFUND_ABSENT, When.IF_ABSENT_AT_FROZEN_ROOT));
            return guidance(Mode.EXIT, options, needs, null, null);
        }
        if (rewritten) {
            options.add(new Option(Action.REFUND_UNCREDITED, When.IF_UNCREDITED_AT_FROZEN_ROOT));
            options.add(new Option(Action.REFUND_ABSENT, When.IF_ABSENT_AT_FROZEN_ROOT));
        } else {
            options.add(new Option(Action.REFUND_ABSENT, When.NOW));
        }
        return guidance(Mode.EXIT, options, needs, null, null);
    }

    private static Guidance guidance(Mode mode, List<Option> options, Needs needs, Long anchorHeight, Note note) {
        return new Guidance(mode, List.copyOf(options), Optional.ofNullable(needs), Optional.ofNullable(anchorHeight),
                Optional.ofNullable(note));
    }
}
