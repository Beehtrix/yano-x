package org.yanoproject.x.assets.contracts;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Generates the ADR-059 M4a forced-withdrawal vectors: a request id, the {@code ForcedWithdrawalV1} inline datum in
 * Plutus Data (exact and {@code ALL}) and the four {@link ForcedWithdrawalObservationV1} forms (an exact request, an
 * {@code ALL} request, a malformed request and a burn). The committed {@code forced-vectors.properties} is checked by
 * {@link ForcedVectorTest} against this generator and by {@code scripts/verify-asset-gateway-vectors.py}, an
 * independent Python implementation.
 */
public final class ForcedVectorGenerator {
    static final String RECIPIENT = "61" + AssetGatewayGoldenVectorGenerator.KEY_HASH;
    static final long POSTED_AT_MS = 1_764_000_000_000L;

    private ForcedVectorGenerator() {
    }

    /** {@code Constr 0 [account, vault, amount, recipient, requester, posted]}, tag 121 form, definite lists. */
    static byte[] datum(byte[] account, Hash32 vault, Optional<BigInteger> amount, byte[] recipient,
                        byte[] requester, long postedAtMs) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(HexFormat.of().parseHex("d8799f"));
        out.writeBytes(bstr(account));
        out.writeBytes(bstr(vault.bytes()));
        // Constr 0 [int] (exact) or Constr 1 [] (ALL).
        out.writeBytes(amount.map(value -> concat(HexFormat.of().parseHex("d8799f"), uint(value),
                new byte[] {(byte) 0xff})).orElse(HexFormat.of().parseHex("d87a80")));
        out.writeBytes(bstr(recipient));
        out.writeBytes(bstr(requester));
        out.writeBytes(uint(BigInteger.valueOf(postedAtMs)));
        out.write(0xff);
        return out.toByteArray();
    }

    static Map<String, String> vectors() {
        HexFormat hex = HexFormat.of();
        Map<String, String> out = new LinkedHashMap<>();
        Hash32 domain = GatewayIds.domainId(0, 1, "payments-1",
                Hash32.ofHex(AssetGatewayGoldenVectorGenerator.GENESIS), "asset-payments",
                "anchored-claim-vault-v1", 1);
        Hash32 tx = Hash32.ofHex(AssetGatewayGoldenVectorGenerator.TX);
        Hash32 block = Hash32.ofHex(DepositVectorGenerator.BLOCK);
        Hash32 vault = GatewayIds.vaultId(domain, AssetId.ofHex(AssetGatewayGoldenVectorGenerator.POLICY, "5553444d"),
                0);
        byte[] account = hex.parseHex(DepositVectorGenerator.ACCOUNT);
        byte[] requester = hex.parseHex(AssetGatewayGoldenVectorGenerator.KEY_HASH);
        byte[] recipient = hex.parseHex(RECIPIENT);
        Hash32 requestId = GatewayIds.forcedRequestId(tx, 3);
        out.put("id.forced-request", requestId.hex());
        out.put("datum.forced-exact", hex.formatHex(datum(account, vault, Optional.of(BigInteger.valueOf(40)),
                recipient, requester, POSTED_AT_MS)));
        out.put("datum.forced-all", hex.formatHex(datum(account, vault, Optional.empty(), recipient, requester,
                POSTED_AT_MS)));
        ForcedWithdrawalDatumV1 exact = new ForcedWithdrawalDatumV1(account, vault,
                Optional.of(BigInteger.valueOf(40)), recipient, requester, POSTED_AT_MS);
        ForcedWithdrawalDatumV1 all = new ForcedWithdrawalDatumV1(account, vault, Optional.empty(), recipient,
                requester, POSTED_AT_MS);
        out.put("claim.forced-request", hex.formatHex(ForcedWithdrawalObservationV1.request(domain, tx, 0, 4_242_424,
                block, requestId, Optional.of(exact)).encode()));
        out.put("claim.forced-request-all", hex.formatHex(ForcedWithdrawalObservationV1.request(domain, tx, 0,
                4_242_424, block, requestId, Optional.of(all)).encode()));
        out.put("claim.forced-malformed", hex.formatHex(ForcedWithdrawalObservationV1.request(domain, tx, 1,
                4_242_424, block, requestId, Optional.empty()).encode()));
        out.put("claim.forced-burn", hex.formatHex(ForcedWithdrawalObservationV1.burn(domain, tx, 2, 4_242_424,
                block, requestId).encode()));
        return out;
    }

    private static byte[] bstr(byte[] value) {
        return concat(head(2, value.length), value);
    }

    private static byte[] uint(BigInteger value) {
        if (value.bitLength() > 63) {
            byte[] out = new byte[9];
            out[0] = 0x1b;
            for (int i = 0; i < 8; i++) out[1 + i] = (byte) value.shiftRight(8 * (7 - i)).intValue();
            return out;
        }
        return head(0, value.longValueExact());
    }

    private static byte[] head(int major, long n) {
        if (n < 24) return new byte[] {(byte) ((major << 5) | n)};
        int size = n < 0x100 ? 1 : n < 0x10000 ? 2 : n < 0x1_0000_0000L ? 4 : 8;
        int extra = switch (size) {
            case 1 -> 24;
            case 2 -> 25;
            case 4 -> 26;
            default -> 27;
        };
        byte[] out = new byte[1 + size];
        out[0] = (byte) ((major << 5) | extra);
        for (int i = 0; i < size; i++) out[1 + i] = (byte) (n >>> (8 * (size - 1 - i)));
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    public static void main(String[] args) {
        vectors().forEach((key, value) -> System.out.println(key + "=" + value));
    }
}
