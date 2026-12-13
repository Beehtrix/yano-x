package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1.Status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.DepositRecovery.Action.*;
import static org.yanoproject.x.assetpayments.ledger.DepositRecovery.When.*;

/**
 * ADR-065 D7-D9, D16: the recovery guidance for every case, and the vectors the reference client's mirror is checked
 * against ({@code PAYMENTS_VECTORS_WRITE=true} rewrites the file).
 */
class DepositRecoveryTest {
    static final Path FILE = Path.of("src/test/resources/asset-payments/recovery-vectors-v1.json");
    final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    record Case(String name, DepositRecovery.Input input, List<DepositRecovery.Option> options) { }

    static DepositRecovery.Input normal(Status status, Reason reason, long height, boolean dedicated,
                                        DepositRecovery.Lane lane, boolean neverListable) {
        return normal(status, reason, height, dedicated, lane, neverListable ? DepositRecovery.Listability.NEVER
                : DepositRecovery.Listability.LISTABLE, null);
    }

    static DepositRecovery.Input normal(Status status, Reason reason, long height, boolean dedicated,
                                        DepositRecovery.Lane lane, DepositRecovery.Listability listability,
                                        String verdict) {
        return new DepositRecovery.Input(false, OptionalLong.empty(), Optional.of(new DepositRecovery.Record(status,
                reason, height)), dedicated, Optional.ofNullable(lane), listability, Optional.ofNullable(verdict),
                Optional.empty(), Optional.empty());
    }

    static DepositRecovery.Input exit(Status status, Reason reason, long height, boolean dedicated) {
        return exit(status, reason, height, dedicated, OptionalLong.of(50), Optional.of(true));
    }

    static DepositRecovery.Input exit(Status status, Reason reason, long height, boolean dedicated,
                                      OptionalLong frozenHeight, Optional<Boolean> exitBalance) {
        return new DepositRecovery.Input(true, frozenHeight, Optional.of(new DepositRecovery.Record(status, reason,
                height)), dedicated, Optional.empty(), DepositRecovery.Listability.LISTABLE, Optional.empty(),
                Optional.empty(), exitBalance);
    }

    static DepositRecovery.Option o(DepositRecovery.Action action, DepositRecovery.When when) {
        return new DepositRecovery.Option(action, when);
    }

    static final DepositRecovery.Lane CREDITABLE = new DepositRecovery.Lane("ACTIVE", true);
    static final DepositRecovery.Lane GATED = new DepositRecovery.Lane("ACTIVE", false);
    static final DepositRecovery.Lane PAUSED = new DepositRecovery.Lane("DEPOSITS_PAUSED", false);
    static final DepositRecovery.Lane RETIRED = new DepositRecovery.Lane("RETIRED", false);
    static final DepositRecovery.Lane WINDING = new DepositRecovery.Lane("WIND_DOWN", false);

    static List<Case> cases() {
        Status u = Status.UNCREDITED;
        Status c = Status.CREDITED;
        return List.of(
                new Case("normal-credited", normal(c, Reason.NONE, 9, false, CREDITABLE, false), List.of()),
                new Case("normal-no-record", new DepositRecovery.Input(false, OptionalLong.empty(), Optional.empty(),
                        false, Optional.empty(), DepositRecovery.Listability.LISTABLE, Optional.empty(),
                        Optional.empty(), Optional.empty()), List.of()),
                new Case("normal-held-verdict-ok", normal(u, Reason.PENDING_LISTING, 9, false, GATED,
                        DepositRecovery.Listability.LISTABLE, ""), List.of(o(CLAIM_DEPOSIT, NOW), o(RELEASE_DEPOSIT,
                        NOW))),
                new Case("normal-held-verdict-gate", normal(u, Reason.PENDING_LISTING, 9, false, CREDITABLE,
                        DepositRecovery.Listability.LISTABLE, "NOT_ANCHORED"),
                        List.of(o(CLAIM_DEPOSIT, WHEN_CREDITABLE), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-verdict-overflow", normal(u, Reason.PENDING_LISTING, 9, false, CREDITABLE,
                        DepositRecovery.Listability.LISTABLE, "BALANCE_OVERFLOW"),
                        List.of(o(CLAIM_DEPOSIT, AFTER_MAKING_ROOM), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-verdict-unregistered", normal(u, Reason.PENDING_LISTING, 9, false, CREDITABLE,
                        DepositRecovery.Listability.LISTABLE, "ACCOUNT_NOT_REGISTERED"),
                        List.of(o(CLAIM_DEPOSIT, AFTER_REGISTERING), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-verdict-not-beneficiary", normal(u, Reason.PENDING_LISTING, 9, false,
                        CREDITABLE, DepositRecovery.Listability.LISTABLE, "NOT_BENEFICIARY"),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-release-verdict-unregistered", new DepositRecovery.Input(false,
                        OptionalLong.empty(), Optional.of(new DepositRecovery.Record(u, Reason.UNKNOWN_BENEFICIARY, 9)),
                        false, Optional.of(CREDITABLE), DepositRecovery.Listability.LISTABLE, Optional.empty(),
                        Optional.of("ACCOUNT_NOT_REGISTERED"), Optional.empty()),
                        List.of(o(RELEASE_DEPOSIT, AFTER_REGISTERING))),
                new Case("normal-release-verdict-registered", new DepositRecovery.Input(false,
                        OptionalLong.empty(), Optional.of(new DepositRecovery.Record(u, Reason.UNKNOWN_BENEFICIARY, 9)),
                        false, Optional.of(CREDITABLE), DepositRecovery.Listability.LISTABLE, Optional.empty(),
                        Optional.of(""), Optional.empty()), List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-unknown-token", normal(u, Reason.PENDING_LISTING, 9, false, null,
                        DepositRecovery.Listability.UNKNOWN, "LANE_NOT_LISTED"),
                        List.of(o(CLAIM_DEPOSIT, IF_LISTABLE), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-creditable", normal(u, Reason.PENDING_LISTING, 9, false, CREDITABLE, false),
                        List.of(o(CLAIM_DEPOSIT, NOW), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-gated", normal(u, Reason.PENDING_LISTING, 9, false, GATED, false),
                        List.of(o(CLAIM_DEPOSIT, WHEN_CREDITABLE), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-paused", normal(u, Reason.PENDING_LISTING, 9, false, PAUSED, false),
                        List.of(o(CLAIM_DEPOSIT, WHEN_CREDITABLE), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-retired", normal(u, Reason.PENDING_LISTING, 9, false, RETIRED, false),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-wind-down", normal(u, Reason.PENDING_LISTING, 9, false, WINDING, false),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-unlisted", normal(u, Reason.PENDING_LISTING, 9, false, null, false),
                        List.of(o(CLAIM_DEPOSIT, ONCE_LISTED), o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-held-never-listable", normal(u, Reason.PENDING_LISTING, 9, false, null, true),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-unknown-beneficiary", normal(u, Reason.UNKNOWN_BENEFICIARY, 9, false, CREDITABLE,
                        false), List.of(o(RELEASE_DEPOSIT, AFTER_REGISTERING))),
                new Case("normal-balance-overflow", normal(u, Reason.BALANCE_OVERFLOW, 9, false, CREDITABLE, false),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-not-a-token", normal(u, Reason.NOT_A_TOKEN, 9, false, null, false),
                        List.of(o(RELEASE_DEPOSIT, NOW))),
                new Case("normal-released", normal(u, Reason.RELEASED, 12, false, null, false),
                        List.of(o(REFUND_RELEASED, ONCE_ANCHORED))),
                new Case("normal-datum-malformed", normal(u, Reason.DATUM_MALFORMED, 9, false, null, false),
                        List.of(o(GOVERNED_SWEEP, NOW))),
                new Case("normal-unattributed", normal(Status.UNATTRIBUTED, Reason.NOT_A_DEPOSIT, 9, false, null,
                        false), List.of(o(GOVERNED_SWEEP, NOW))),
                new Case("normal-dedicated-uncredited", normal(u, Reason.BALANCE_OVERFLOW, 9, true, null, false),
                        List.of(o(GOVERNED_SWEEP, NOW))),
                new Case("normal-dedicated-credited", normal(c, Reason.NONE, 9, true, null, false), List.of()),
                new Case("exit-no-record", new DepositRecovery.Input(true, OptionalLong.of(50), Optional.empty(),
                        false, Optional.empty(), DepositRecovery.Listability.LISTABLE, Optional.empty(),
                        Optional.empty(), Optional.empty()), List.of(o(REFUND_ABSENT, NOW))),
                new Case("exit-credited-balance-moved", exit(c, Reason.NONE, 40, false, OptionalLong.of(50),
                        Optional.of(false)), List.of()),
                new Case("exit-credited-balance-unknown", exit(c, Reason.NONE, 40, true, OptionalLong.of(50),
                        Optional.empty()), List.of(o(BALANCE_EXIT, IF_IN_FROZEN_EXIT_LEAF))),
                new Case("exit-frozen-height-unknown-held", exit(u, Reason.PENDING_LISTING, 40, false,
                        OptionalLong.empty(), Optional.empty()), List.of(o(REFUND_UNCREDITED,
                        IF_UNCREDITED_AT_FROZEN_ROOT), o(REFUND_ABSENT, IF_ABSENT_AT_FROZEN_ROOT))),
                new Case("exit-frozen-height-unknown-claimed", exit(c, Reason.NONE, 40, false, OptionalLong.empty(),
                        Optional.of(true)), List.of(o(BALANCE_EXIT, IF_CREDITED_AT_FROZEN_ROOT),
                        o(REFUND_UNCREDITED, IF_UNCREDITED_AT_FROZEN_ROOT), o(REFUND_ABSENT,
                        IF_ABSENT_AT_FROZEN_ROOT))),
                new Case("exit-frozen-height-unknown-dedicated-credited", exit(c, Reason.NONE, 40, true,
                        OptionalLong.empty(), Optional.of(true)), List.of(o(BALANCE_EXIT, IF_CREDITED_AT_FROZEN_ROOT),
                        o(REFUND_ABSENT, IF_ABSENT_AT_FROZEN_ROOT))),
                new Case("exit-datum-malformed-after-root", exit(u, Reason.DATUM_MALFORMED, 60, false),
                        List.of(o(REFUND_ABSENT, NOW))),
                new Case("exit-credited-in-root", exit(c, Reason.NONE, 40, false), List.of(o(BALANCE_EXIT, NOW))),
                new Case("exit-credited-at-frozen-height", exit(c, Reason.NONE, 50, true),
                        List.of(o(BALANCE_EXIT, NOW))),
                new Case("exit-held-in-root", exit(u, Reason.PENDING_LISTING, 40, false),
                        List.of(o(REFUND_UNCREDITED, NOW))),
                new Case("exit-released-in-root", exit(u, Reason.RELEASED, 40, false),
                        List.of(o(REFUND_UNCREDITED, NOW))),
                new Case("exit-held-after-root", exit(u, Reason.PENDING_LISTING, 60, false),
                        List.of(o(REFUND_ABSENT, NOW))),
                new Case("exit-dedicated-credited-after-root", exit(c, Reason.NONE, 60, true),
                        List.of(o(REFUND_ABSENT, NOW))),
                new Case("exit-claimed-after-root", exit(c, Reason.NONE, 60, false),
                        List.of(o(REFUND_UNCREDITED, IF_UNCREDITED_AT_FROZEN_ROOT),
                                o(REFUND_ABSENT, IF_ABSENT_AT_FROZEN_ROOT))),
                new Case("exit-released-after-root", exit(u, Reason.RELEASED, 60, false),
                        List.of(o(REFUND_UNCREDITED, IF_UNCREDITED_AT_FROZEN_ROOT),
                                o(REFUND_ABSENT, IF_ABSENT_AT_FROZEN_ROOT))),
                new Case("exit-datum-malformed-in-root", exit(u, Reason.DATUM_MALFORMED, 40, false),
                        List.of(o(REFUND_UNCREDITED, NOW))),
                new Case("exit-unattributed", exit(Status.UNATTRIBUTED, Reason.NOT_A_DEPOSIT, 40, false), List.of()));
    }

    @Test
    void everyCaseGivesItsOptionsAndNeverAReleaseInExitMode() {
        for (Case entry : cases()) {
            DepositRecovery.Guidance guidance = DepositRecovery.of(entry.input());
            assertThat(guidance.options()).as(entry.name()).isEqualTo(entry.options());
            if (entry.input().frozen()) {
                assertThat(guidance.mode()).isEqualTo(DepositRecovery.Mode.EXIT);
                assertThat(guidance.options()).extracting(DepositRecovery.Option::action)
                        .doesNotContain(RELEASE_DEPOSIT, REFUND_RELEASED, CLAIM_DEPOSIT, GOVERNED_SWEEP);
            }
            if (entry.input().dedicated()) {
                assertThat(guidance.options()).extracting(DepositRecovery.Option::action)
                        .doesNotContain(RELEASE_DEPOSIT, REFUND_RELEASED, CLAIM_DEPOSIT);
            }
            if (entry.input().record().map(DepositRecovery.Record::reason).filter(Reason.DATUM_MALFORMED::equals)
                    .isPresent() && !guidance.options().isEmpty() && entry.input().frozen()) {
                assertThat(guidance.needs()).as(entry.name())
                        .contains(DepositRecovery.Needs.VALID_REFUND_ADDRESS_AND_KEY);
            }
            boolean refunds = guidance.options().stream().anyMatch(option -> List.of(REFUND_RELEASED,
                    REFUND_UNCREDITED, REFUND_ABSENT, RELEASE_DEPOSIT).contains(option.action()));
            assertThat(guidance.needs().isPresent()).as(entry.name() + " conditions a refund on its address")
                    .isEqualTo(refunds);
        }
        assertThat(DepositRecovery.of(exit(Status.UNCREDITED, Reason.DATUM_MALFORMED, 40, false)).needs())
                .contains(DepositRecovery.Needs.VALID_REFUND_ADDRESS_AND_KEY);
        assertThat(DepositRecovery.of(normal(Status.UNCREDITED, Reason.RELEASED, 12, false, null, false))
                .anchorHeight()).contains(12L);
        assertThat(DepositRecovery.of(exit(Status.CREDITED, Reason.NONE, 40, false, OptionalLong.of(50),
                Optional.of(false))).note()).contains(DepositRecovery.Note.CREDIT_NOT_IN_HOLDER_BALANCE);
    }

    @Test
    void theClientsVectorsMatch() throws Exception {
        ObjectNode root = json.createObjectNode();
        root.put("description", "asset-payments recovery guidance v1 (ADR-065 D7-D9, D16); the reference client "
                + "mirrors DepositRecovery and must give the same guidance for every input");
        ArrayNode list = root.putArray("cases");
        for (Case entry : cases()) {
            ObjectNode item = list.addObject();
            item.put("name", entry.name());
            ObjectNode input = item.putObject("input");
            input.put("frozen", entry.input().frozen());
            if (entry.input().frozenHeight().isPresent()) {
                input.put("frozenHeight", entry.input().frozenHeight().getAsLong());
            } else {
                input.putNull("frozenHeight");
            }
            entry.input().record().ifPresentOrElse(record -> {
                ObjectNode node = input.putObject("record");
                node.put("status", record.status().name());
                node.put("reason", record.reason().name());
                node.put("height", record.height());
            }, () -> input.putNull("record"));
            input.put("dedicated", entry.input().dedicated());
            entry.input().lane().ifPresentOrElse(lane -> {
                ObjectNode node = input.putObject("lane");
                node.put("status", lane.status());
                node.put("creditable", lane.creditable());
            }, () -> input.putNull("lane"));
            input.put("listability", entry.input().listability().name());
            input.put("claimVerdict", entry.input().claimVerdict().orElse(null));
            input.put("releaseVerdict", entry.input().releaseVerdict().orElse(null));
            if (entry.input().exitBalance().isPresent()) {
                input.put("exitBalance", entry.input().exitBalance().get());
            } else {
                input.putNull("exitBalance");
            }
            item.set("guidance", json.valueToTree(DepositRecovery.of(entry.input()).view()));
        }
        byte[] generated = json.writeValueAsBytes(root);
        if ("true".equals(System.getenv("PAYMENTS_VECTORS_WRITE"))) Files.write(FILE, generated);
        assertThat(Files.readString(FILE).strip()).isEqualTo(new String(generated).strip());
    }
}
