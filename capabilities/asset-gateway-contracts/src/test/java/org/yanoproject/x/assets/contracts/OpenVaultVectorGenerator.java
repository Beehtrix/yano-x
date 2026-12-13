package org.yanoproject.x.assets.contracts;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Generates the ADR-065 OV1 open-vault vectors: {@code OpenVaultId}, lane ids, the {@code LaneContinuationV1} and
 * {@code LaneTopUpV1} datums, {@link OpenDepositClaimV1}, the held, claimed and released {@link DepositRecordV1}, the
 * open-vault payout form and {@link ExitModeObservationV1}. The committed {@code open-vault-vectors.properties} is
 * checked by {@link OpenVaultVectorTest} against this generator and by {@code scripts/verify-asset-gateway-vectors.py},
 * an independent Python implementation.
 */
public final class OpenVaultVectorGenerator {
    static final String FROZEN_ROOT = "aa".repeat(32);

    private OpenVaultVectorGenerator() {
    }

    static Map<String, String> vectors() {
        HexFormat hex = HexFormat.of();
        Map<String, String> out = new LinkedHashMap<>();
        Hash32 domain = GatewayIds.domainId(0, 1, "payments-1",
                Hash32.ofHex(AssetGatewayGoldenVectorGenerator.GENESIS), "asset-payments",
                "anchored-claim-vault-v1", 1);
        AssetId usdm = AssetId.ofHex(AssetGatewayGoldenVectorGenerator.POLICY, "5553444d");
        AssetId ff = AssetId.ofHex(AssetGatewayGoldenVectorGenerator.POLICY, "ff");
        Hash32 open = GatewayIds.openVaultId(domain);
        Hash32 lane = GatewayIds.laneId(domain, usdm);
        out.put("id.open-vault", open.hex());
        out.put("id.lane.usdm", lane.hex());
        out.put("id.lane.ff", GatewayIds.laneId(domain, ff).hex());
        Hash32 tx = Hash32.ofHex(AssetGatewayGoldenVectorGenerator.TX);
        Hash32 block = Hash32.ofHex(DepositVectorGenerator.BLOCK);
        out.put("datum.lane-continuation", hex.formatHex(new LaneContinuationV1(lane, List.of(tx)).encode()));
        out.put("datum.lane-continuation-empty", hex.formatHex(new LaneContinuationV1(lane, List.of()).encode()));
        out.put("datum.lane-top-up", hex.formatHex(new LaneTopUpV1(lane).encode()));

        byte[] account = hex.parseHex(DepositVectorGenerator.ACCOUNT);
        byte[] keyHash = hex.parseHex(AssetGatewayGoldenVectorGenerator.KEY_HASH);
        byte[] refund = hex.parseHex("60" + AssetGatewayGoldenVectorGenerator.KEY_HASH);
        DepositDatumV1 datum = new DepositDatumV1(account, refund, keyHash);
        BigInteger quantity = BigInteger.valueOf(49_504_950);
        BigInteger lovelace = BigInteger.valueOf(1_500_000);
        Hash32 single = CardanoValueCbor.hash(lovelace, Map.of(usdm, quantity));
        Hash32 held = GatewayIds.depositId(lane, tx, 2);
        out.put("id.deposit.lane", held.hex());
        out.put("claim.open-deposit", hex.formatHex(new OpenDepositClaimV1(held, lane, tx, 2, 4_242_424, block,
                VaultOutputShape.DEPOSIT, Optional.of(usdm), Optional.empty(), new OpenDepositClaimV1.Datum(datum),
                quantity, lovelace, 1, single).encode()));
        Hash32 topUpId = GatewayIds.depositId(lane, tx, 5);
        BigInteger floor = BigInteger.valueOf(3_000_000);
        out.put("claim.open-top-up", hex.formatHex(new OpenDepositClaimV1(topUpId, lane, tx, 5, 4_242_424, block,
                VaultOutputShape.LANE_TOP_UP, Optional.empty(), Optional.of(lane),
                new OpenDepositClaimV1.NotApplicable(), BigInteger.ZERO, floor, 0,
                CardanoValueCbor.hash(floor, Map.of())).encode()));
        Hash32 adaOnly = GatewayIds.depositId(open, tx, 6);
        BigInteger two = BigInteger.valueOf(2_000_000);
        out.put("claim.open-lovelace", hex.formatHex(new OpenDepositClaimV1(adaOnly, open, tx, 6, 4_242_424, block,
                VaultOutputShape.DEPOSIT, Optional.empty(), Optional.empty(), new OpenDepositClaimV1.Datum(datum),
                BigInteger.ZERO, two, 0, CardanoValueCbor.hash(two, Map.of())).encode()));

        DepositRecordV1 heldRecord = new DepositRecordV1(held, lane, tx, 2, 4_242_424, 77, VaultOutputShape.DEPOSIT,
                DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.PENDING_LISTING, account, quantity,
                lovelace, 0, single, BigInteger.ZERO, BigInteger.ZERO);
        out.put("record.held", hex.formatHex(heldRecord.encode()));
        out.put("record.claimed", hex.formatHex(heldRecord.claimed(99).encode()));
        out.put("record.released", hex.formatHex(heldRecord.released(101).encode()));

        Hash32 claimId = Hash32.ofHex(AssetGatewayGoldenVectorGenerator.TX);
        byte[] recipient = hex.parseHex("61" + AssetGatewayGoldenVectorGenerator.KEY_HASH);
        out.put("claim.open-payout", hex.formatHex(new PayoutObservationV1(domain, lane, tx, 4_242_424, block, 3, 1,
                PayoutObservationV1.Source.CONTINUATION, List.of(claimId),
                List.of(new PayoutClaimV1.Payout(recipient, BigInteger.valueOf(40), BigInteger.valueOf(1_200_000))),
                Optional.of(new PayoutClaimV1.Continuation(2, BigInteger.valueOf(60), BigInteger.valueOf(2_000_000),
                        0, single)), true).encode()));
        Hash32 nullifier = GatewayIds.escapeNullifier(lane, keyHash);
        out.put("claim.open-balance-exit", hex.formatHex(new BalanceExitObservationV1(domain, lane, tx, 4_242_424,
                block, 3, 1, nullifier, keyHash, new PayoutClaimV1.Payout(recipient, BigInteger.valueOf(40),
                BigInteger.valueOf(1_200_000)), new PayoutClaimV1.Continuation(2, BigInteger.valueOf(60),
                BigInteger.valueOf(2_000_000), 0, single), true).encode()));
        AssetValue swept = AssetValue.of(Map.of(usdm, BigInteger.TWO, ff, BigInteger.ONE));
        Hash32 sweptDigest = PayoutObservationV1.sweptAssetsDigest(swept);
        out.put("value.swept-assets.hash", sweptDigest.hex());
        out.put("claim.open-sweep", hex.formatHex(new PayoutObservationV1(domain, open, tx, 4_242_424, block, 4, 1,
                PayoutObservationV1.Source.SWEEP_PAID, List.of(claimId), List.of(new PayoutClaimV1.Payout(recipient,
                BigInteger.ZERO, BigInteger.valueOf(3_000_000))), Optional.empty(), true, Optional.of(sweptDigest))
                .encode()));
        out.put("claim.exit-mode", hex.formatHex(new ExitModeObservationV1(tx, 0, 4_242_424, block,
                Hash32.ofHex(FROZEN_ROOT), 1_234, 1_764_000_000_000L).encode()));
        return out;
    }

    public static void main(String[] args) {
        vectors().forEach((key, value) -> System.out.println(key + "=" + value));
    }
}
