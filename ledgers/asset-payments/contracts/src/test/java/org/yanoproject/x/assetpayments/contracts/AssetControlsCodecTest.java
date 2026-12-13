package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Authority;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.KycPolicyV1;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Role;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1.Roles;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-066 codecs: {@code AssetControlsV1} (canonical key order, the D2 rules), {@code IssuerCommandV1} with every
 * action, the governance actions 7-9 and the control records, each round-tripping and refusing non-canonical bytes.
 */
class AssetControlsCodecTest {
    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    static final Authority ADMIN = Authority.of(2, filled(28, 0x03), filled(28, 0x01), filled(28, 0x02));
    static final Hash32 VAULT = Hash32.of(filled(32, 0x11));
    static final Hash32 REASON = Hash32.of(filled(32, 0x22));

    static AssetControlsV1 controls() {
        return new AssetControlsV1(ADMIN, AssetControlsV1.FREEZE | AssetControlsV1.FORCED_TRANSFER,
                Roles.NONE.with(Role.FREEZER, Optional.of(Authority.of(1, filled(28, 0x09)))), Optional.empty());
    }

    @Test
    void controlsRoundTripWithKeysInCanonicalOrder() {
        AssetControlsV1 controls = controls();
        assertThat(controls.admin().keys().getFirst()).isEqualTo(filled(28, 0x01));
        byte[] bytes = controls.encode();
        assertThat(AssetControlsV1.decode(bytes)).isEqualTo(controls);
        // [admin=[2, [k1, k2, k3]], 3, [[1, [k9]], [], [], []], []]
        String k = "581c";
        assertThat(HexFormat.of().formatHex(bytes)).isEqualTo("84" + "8202" + "83" + k + "01".repeat(28) + k
                + "02".repeat(28) + k + "03".repeat(28) + "03" + "84" + "8201" + "81" + k + "09".repeat(28)
                + "80" + "80" + "80" + "80");
        assertThat(controls.holder(Role.FREEZER)).isEqualTo(Authority.of(1, filled(28, 0x09)));
        assertThat(controls.holder(Role.FORCED_TRANSFER)).isEqualTo(ADMIN);
        // Keys out of order are not canonical.
        byte[] swapped = bytes.clone();
        System.arraycopy(filled(28, 0x02), 0, swapped, 6, 28);
        System.arraycopy(filled(28, 0x01), 0, swapped, 6 + 30, 28);
        assertThatThrownBy(() -> AssetControlsV1.decode(swapped)).isInstanceOf(IllegalArgumentException.class);
        // The KYC policy round-trips inside the controls (a format M1b applies).
        AssetControlsV1 kyc = new AssetControlsV1(ADMIN, AssetControlsV1.FREEZE | AssetControlsV1.KYC, Roles.NONE,
                Optional.of(new KycPolicyV1(true, false, List.of(filled(28, 0x0c)))));
        assertThat(AssetControlsV1.decode(kyc.encode())).isEqualTo(kyc);
    }

    @Test
    void controlsEnforceTheD2Rules() {
        assertThatThrownBy(() -> new AssetControlsV1(ADMIN, AssetControlsV1.FORCED_TRANSFER, Roles.NONE,
                Optional.empty())).hasMessageContaining("requires FREEZE");
        assertThatThrownBy(() -> new AssetControlsV1(Authority.of(1, filled(28, 1)), AssetControlsV1.FREEZE
                | AssetControlsV1.FORCED_TRANSFER, Roles.NONE, Optional.empty())).hasMessageContaining("threshold");
        assertThatThrownBy(() -> new AssetControlsV1(ADMIN, AssetControlsV1.FREEZE | AssetControlsV1.FORCED_TRANSFER,
                Roles.NONE.with(Role.FORCED_TRANSFER, Optional.of(Authority.of(1, filled(28, 5), filled(28, 6)))),
                Optional.empty())).hasMessageContaining("threshold");
        assertThatThrownBy(() -> new AssetControlsV1(ADMIN, AssetControlsV1.KYC, Roles.NONE, Optional.empty()))
                .hasMessageContaining("KYC");
        assertThatThrownBy(() -> Authority.of(1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Authority.of(2, filled(28, 1), filled(28, 1))).hasMessageContaining("duplicate");
        byte[][] nine = new byte[9][];
        for (int i = 0; i < 9; i++) nine[i] = filled(28, i + 1);
        assertThatThrownBy(() -> Authority.of(1, nine)).isInstanceOf(IllegalArgumentException.class);
        // Relax clears only, and clearing FREEZE clears FORCED_TRANSFER; clearing KYC drops the policy.
        AssetControlsV1 relaxed = controls().relaxed(AssetControlsV1.FREEZE);
        assertThat(relaxed.powers()).isZero();
        assertThat(controls().relaxed(AssetControlsV1.PAUSE).powers()).isEqualTo(controls().powers());
        // M-of-N counts distinct listed keys only.
        assertThat(ADMIN.satisfiedBy(List.of(filled(28, 1), filled(28, 9)))).isFalse();
        assertThat(ADMIN.satisfiedBy(List.of(filled(28, 1), filled(28, 3)))).isTrue();
    }

    @Test
    void everyIssuerActionRoundTrips() {
        byte[] account = filled(28, 0x31);
        byte[] other = filled(28, 0x32);
        List<IssuerCommandV1.Action> actions = List.of(new IssuerCommandV1.FreezeAccount(account, REASON),
                new IssuerCommandV1.UnfreezeAccount(account),
                new IssuerCommandV1.ForcedTransfer(account, other, Quantities.MAX_U64, REASON),
                new IssuerCommandV1.RotateAdmin(ADMIN),
                new IssuerCommandV1.SetRole(Role.PAUSER, Optional.of(Authority.of(1, filled(28, 7)))),
                new IssuerCommandV1.SetRole(Role.FORCED_TRANSFER, Optional.empty()),
                new IssuerCommandV1.PauseTransfers(true, REASON),
                new IssuerCommandV1.SetKycPolicy(new KycPolicyV1(false, true, List.of())));
        for (int i = 0; i < actions.size(); i++) {
            IssuerCommandV1.Body body = new IssuerCommandV1.Body(Hash32.of(filled(32, 0x0d)), VAULT, actions.get(i),
                    Hash32.of(filled(32, 0x40 + i)), 1_000);
            IssuerCommandV1 command = IssuerCommandV1.assemble(body, List.of(new IssuerCommandV1.Signature(
                    filled(28, 1), new byte[] {1}, new byte[] {2})));
            IssuerCommandV1 decoded = IssuerCommandV1.decode(command.encode());
            assertThat(decoded.body().encode()).isEqualTo(body.encode());
            assertThat(IssuerCommandV1.Body.decode(body.encode()).encode()).isEqualTo(body.encode());
            assertThat(decoded.encode()).isEqualTo(command.encode());
        }
        // The body bytes are pinned: [domain, vault, [1, account], command_id, not_after].
        IssuerCommandV1.Body unfreeze = new IssuerCommandV1.Body(Hash32.of(filled(32, 0x0d)), VAULT,
                new IssuerCommandV1.UnfreezeAccount(account), Hash32.of(filled(32, 0x0e)), 1_000);
        assertThat(HexFormat.of().formatHex(unfreeze.encode())).isEqualTo("85" + "5820" + "0d".repeat(32) + "5820"
                + "11".repeat(32) + "8201" + "581c" + "31".repeat(28) + "5820" + "0e".repeat(32) + "1903e8");
        // A paused flag is 0 or 1; an unknown action is malformed.
        assertThatThrownBy(() -> IssuerCommandV1.Body.decode(AssetCbor.encode(body(new Array(), 7))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** K8: the wire forms of a flag (0 / 1) and of an absent role holder ({@code []}), pinned byte for byte. */
    @Test
    void pauseFlagsAndAnAbsentRoleHolderHavePinnedBytes() {
        String reason = "5820" + "22".repeat(32);
        assertThat(HexFormat.of().formatHex(IssuerCommandV1.actionItemBytes(new IssuerCommandV1.PauseTransfers(true,
                REASON)))).isEqualTo("83" + "05" + "01" + reason);
        assertThat(HexFormat.of().formatHex(IssuerCommandV1.actionItemBytes(new IssuerCommandV1.PauseTransfers(false,
                REASON)))).isEqualTo("83" + "05" + "00" + reason);
        assertThat(HexFormat.of().formatHex(IssuerCommandV1.actionItemBytes(new IssuerCommandV1.SetRole(Role.PAUSER,
                Optional.empty())))).isEqualTo("83" + "04" + "02" + "80");
        assertThat(HexFormat.of().formatHex(IssuerCommandV1.actionItemBytes(new IssuerCommandV1.SetRole(
                Role.FREEZER, Optional.of(Authority.of(1, filled(28, 0x09)))))))
                .isEqualTo("83" + "04" + "00" + "8201" + "81" + "581c" + "09".repeat(28));
        // A flag of 2 is malformed.
        IssuerCommandV1.Body body = new IssuerCommandV1.Body(Hash32.of(filled(32, 0x0d)), VAULT,
                new IssuerCommandV1.PauseTransfers(true, REASON), Hash32.of(filled(32, 0x0e)), 1_000);
        byte[] bytes = body.encode();
        String hex = HexFormat.of().formatHex(bytes).replace("830501" + reason, "830502" + reason);
        assertThatThrownBy(() -> IssuerCommandV1.Body.decode(HexFormat.of().parseHex(hex)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Array body(Array ignored, int code) {
        Array array = new Array();
        array.add(AssetCbor.bstr(filled(32, 1)));
        array.add(AssetCbor.bstr(filled(32, 2)));
        Array action = new Array();
        action.add(AssetCbor.uint(code));
        action.add(AssetCbor.uint(0));
        array.add(action);
        array.add(AssetCbor.bstr(filled(32, 3)));
        array.add(AssetCbor.uint(1));
        return array;
    }

    @Test
    void aKeySignsACommandAtMostOnce() {
        IssuerCommandV1.Body body = new IssuerCommandV1.Body(Hash32.of(filled(32, 0x0d)), VAULT,
                new IssuerCommandV1.UnfreezeAccount(filled(28, 1)), Hash32.of(filled(32, 0x0e)), 1_000);
        IssuerCommandV1.Signature one = new IssuerCommandV1.Signature(filled(28, 5), new byte[] {1}, new byte[] {2});
        IssuerCommandV1.Signature same = new IssuerCommandV1.Signature(filled(28, 5), new byte[] {3}, new byte[] {4});
        assertThatThrownBy(() -> IssuerCommandV1.assemble(body, List.of(one, same)))
                .hasMessageContaining("at most once");
        assertThatThrownBy(() -> IssuerCommandV1.assemble(body, List.of())).isInstanceOf(
                IllegalArgumentException.class);
        // The same refusal at decode, for bytes built around the constructor.
        Array command = new Array();
        command.add(AssetCbor.decodeArray(body.encode()));
        Array signatures = new Array();
        for (IssuerCommandV1.Signature signature : List.of(one, same)) {
            Array entry = new Array();
            entry.add(AssetCbor.bstr(signature.keyHash()));
            entry.add(AssetCbor.bstr(signature.coseSign1()));
            entry.add(AssetCbor.bstr(signature.coseKey()));
            signatures.add(entry);
        }
        command.add(signatures);
        assertThatThrownBy(() -> IssuerCommandV1.decode(AssetCbor.encode(command)))
                .hasMessageContaining("at most once");
    }

    @Test
    void governanceActionsSevenToNineRoundTrip() {
        byte[] account = filled(28, 0x31);
        for (PaymentsGovernanceV1.Action action : List.<PaymentsGovernanceV1.Action>of(
                new PaymentsGovernanceV1.AccountHold(account, REASON), new PaymentsGovernanceV1.AccountResume(account),
                new PaymentsGovernanceV1.AssetControlsRelax(VAULT, AssetControlsV1.FREEZE | AssetControlsV1.PAUSE))) {
            PaymentsGovernanceV1.Command command = new PaymentsGovernanceV1.Command(4, action);
            assertThat(PaymentsGovernanceV1.Command.decode(command.encode())).isEqualTo(command);
        }
        assertThat(HexFormat.of().formatHex(new PaymentsGovernanceV1.Command(0,
                new PaymentsGovernanceV1.AccountResume(account)).encode()))
                .isEqualTo("830100" + "8208" + "581c" + "31".repeat(28));
        assertThatThrownBy(() -> new PaymentsGovernanceV1.AssetControlsRelax(VAULT, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentsGovernanceV1.AssetControlsRelax(VAULT, 16))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** ADR-066 D6a: the attestation body bytes, the 9-element message, and the stored entry (I65). */
    @Test
    void kycAttestationsAndEntriesRoundTrip() {
        KycAttestationV1.Body body = new KycAttestationV1.Body(Hash32.of(filled(32, 0x0d)), filled(28, 0x31),
                filled(28, 0x32), 5, 1_000, 2_000, REASON);
        assertThat(HexFormat.of().formatHex(body.encode())).isEqualTo("87" + "5820" + "0d".repeat(32) + "581c"
                + "31".repeat(28) + "581c" + "32".repeat(28) + "05" + "1903e8" + "1907d0" + "5820" + "22".repeat(32));
        assertThat(KycAttestationV1.Body.decode(body.encode())).isEqualTo(body);
        KycAttestationV1 message = KycAttestationV1.assemble(body, new byte[] {1}, new byte[] {2});
        byte[] bytes = message.encode();
        assertThat(AssetCbor.decodeArray(bytes).getDataItems()).hasSize(9);
        assertThat(KycAttestationV1.decode(bytes).body()).isEqualTo(body);
        // The message's first seven elements are exactly the signed body.
        assertThat(HexFormat.of().formatHex(bytes)).startsWith("89" + HexFormat.of().formatHex(body.encode())
                .substring(2));
        KycAttestationV1.EntryV1 entry = KycAttestationV1.EntryV1.of(body);
        assertThat(KycAttestationV1.EntryV1.decode(entry.encode())).isEqualTo(entry);
        assertThat(AssetCbor.decodeArray(entry.encode()).getDataItems()).hasSize(7);
        assertThat(entry.validAt(1_999)).isTrue();
        assertThat(entry.validAt(2_000)).isFalse();
        KycAttestationV1.Body revocation = new KycAttestationV1.Body(body.domainId(), body.account(),
                body.verifier(), 6, 1_500, 0, REASON);
        assertThat(revocation.revocation()).isTrue();
        assertThat(KycAttestationV1.EntryV1.of(revocation).validAt(0)).isFalse();
        assertThatThrownBy(() -> KycAttestationV1.decode(new byte[] {(byte) 0x87, 0x00}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void controlRecordsRoundTrip() {
        ControlRecords.IssuerReceiptV1 receipt = new ControlRecords.IssuerReceiptV1(VAULT, REASON, 2,
                Optional.of(REASON), PaymentsRecords.Outcome.REJECTED, ControlRecords.RECIPIENT_FROZEN, 9);
        assertThat(ControlRecords.IssuerReceiptV1.decode(receipt.encode())).isEqualTo(receipt);
        ControlRecords.IssuerReceiptV1 noReason = new ControlRecords.IssuerReceiptV1(VAULT, REASON, 3,
                Optional.empty(), PaymentsRecords.Outcome.ACCEPTED, "", 9);
        assertThat(ControlRecords.IssuerReceiptV1.decode(noReason.encode())).isEqualTo(noReason);
        // K9: freeze, forced transfer and pause carry their signed reason; the others carry none.
        assertThat(new IssuerCommandV1.PauseTransfers(false, REASON).reason()).contains(REASON);
        assertThat(new IssuerCommandV1.UnfreezeAccount(filled(28, 1)).reason()).isEmpty();
        ControlRecords.ForcedTransferRecordV1 record = new ControlRecords.ForcedTransferRecordV1(VAULT, REASON,
                filled(28, 1), filled(28, 2), BigInteger.TEN, REASON, 3);
        assertThat(ControlRecords.ForcedTransferRecordV1.decode(record.encode())).isEqualTo(record);
        assertThatThrownBy(() -> new ControlRecords.ForcedTransferRecordV1(VAULT, REASON, filled(28, 1),
                filled(28, 2), BigInteger.ZERO, REASON, 3)).isInstanceOf(IllegalArgumentException.class);
        ControlRecords.IssuerFlagV1 flag = new ControlRecords.IssuerFlagV1(REASON, VAULT, 4);
        assertThat(ControlRecords.IssuerFlagV1.decode(flag.encode())).isEqualTo(flag);
        ControlRecords.AccountHoldV1 hold = new ControlRecords.AccountHoldV1(REASON, 5, 6);
        assertThat(ControlRecords.AccountHoldV1.decode(hold.encode())).isEqualTo(hold);
        assertThat(PaymentsRecords.TrustLabel.controls(AssetControlsV1.FREEZE | AssetControlsV1.PAUSE))
                .containsExactly(PaymentsRecords.TrustLabel.ISSUER_CAN_FREEZE_ACCOUNTS,
                        PaymentsRecords.TrustLabel.ISSUER_CAN_PAUSE_TRANSFERS);
    }
}
