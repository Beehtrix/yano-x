package org.yanoproject.x.ed25519.differential;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Edwards25519 group arithmetic on {@link BigInteger}, written from RFC 8032 §5.1 for building test inputs only:
 * keys and nonces with small-order parts, and signatures over them. Slow and not constant time. It shares no code
 * with either verifier under test.
 */
final class Ed25519TestCurve {
    static final BigInteger P = BigInteger.TWO.pow(255).subtract(BigInteger.valueOf(19));
    static final BigInteger L = BigInteger.TWO.pow(252).add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.add(D).mod(P);
    private static final BigInteger SQRT_M1 = BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);

    /** A point in extended coordinates {@code (X, Y, Z, T)} with {@code x = X/Z}, {@code y = Y/Z}, {@code XY = ZT}. */
    record Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
    }

    static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    static final Point BASE = decode(hex("5866666666666666666666666666666666666666666666666666666666666666"));
    /** A point of order 8 (libsodium's small-order list holds its encoding). */
    static final Point ORDER_8 = decode(hex("26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05"));

    private Ed25519TestCurve() {
    }

    /** RFC 8032 §5.1.3 decoding; {@code null} when the bytes are not the canonical encoding of a point. */
    static Point decode(byte[] encoded) {
        byte[] bytes = encoded.clone();
        int sign = (bytes[31] >> 7) & 1;
        bytes[31] &= 0x7f;
        BigInteger y = littleEndian(bytes);
        if (y.compareTo(P) >= 0) return null;
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.modPow(BigInteger.valueOf(3), P);
        BigInteger x = u.multiply(v3).multiply(u.multiply(v3).multiply(v3).multiply(v).mod(P)
                .modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)).mod(P);
        BigInteger vx2 = v.multiply(x).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            if (!vx2.equals(u.negate().mod(P))) return null;
            x = x.multiply(SQRT_M1).mod(P);
        }
        if (x.signum() == 0 && sign == 1) return null;
        if (x.testBit(0) != (sign == 1)) x = P.subtract(x);
        return new Point(x, y, BigInteger.ONE, x.multiply(y).mod(P));
    }

    static byte[] encode(Point point) {
        BigInteger zInverse = point.z().modInverse(P);
        BigInteger x = point.x().multiply(zInverse).mod(P);
        BigInteger y = point.y().multiply(zInverse).mod(P);
        byte[] out = scalarBytes(y);
        if (x.testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    /** The unified addition of RFC 8032 §5.1.4. */
    static Point add(Point p, Point q) {
        BigInteger a = p.y().subtract(p.x()).multiply(q.y().subtract(q.x())).mod(P);
        BigInteger b = p.y().add(p.x()).multiply(q.y().add(q.x())).mod(P);
        BigInteger c = p.t().multiply(D2).multiply(q.t()).mod(P);
        BigInteger d = p.z().multiply(BigInteger.TWO).multiply(q.z()).mod(P);
        BigInteger e = b.subtract(a);
        BigInteger f = d.subtract(c);
        BigInteger g = d.add(c);
        BigInteger h = b.add(a);
        return new Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P));
    }

    static Point multiply(BigInteger scalar, Point point) {
        Point result = IDENTITY;
        for (int i = scalar.bitLength() - 1; i >= 0; i--) {
            result = add(result, result);
            if (scalar.testBit(i)) result = add(result, point);
        }
        return result;
    }

    /** {@code k = SHA-512(R || A || M) mod L}. */
    static BigInteger challenge(byte[] r, byte[] a, byte[] message) {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            sha512.update(r);
            sha512.update(a);
            sha512.update(message);
            return littleEndian(sha512.digest()).mod(L);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static BigInteger littleEndian(byte[] bytes) {
        byte[] bigEndian = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) bigEndian[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, bigEndian);
    }

    /** The 32-byte little-endian encoding of {@code value}, which must be below {@code 2^256}. */
    static byte[] scalarBytes(BigInteger value) {
        byte[] bigEndian = value.toByteArray();
        byte[] out = new byte[32];
        for (int i = 0; i < 32 && i < bigEndian.length; i++) out[i] = bigEndian[bigEndian.length - 1 - i];
        return out;
    }

    static byte[] hex(String hex) {
        return HexFormat.of().parseHex(hex);
    }
}
