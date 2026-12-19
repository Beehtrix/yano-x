package org.yanoproject.x.ed25519.differential;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

import org.yanoproject.x.ed25519.differential.Ed25519TestCurve.Point;

import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.BASE;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.IDENTITY;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.L;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.ORDER_8;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.P;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.add;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.challenge;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.encode;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.littleEndian;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.multiply;
import static org.yanoproject.x.ed25519.differential.Ed25519TestCurve.scalarBytes;

/**
 * Ed25519 inputs for the differential test of ADR-059 D13 §1.
 * <p>
 * {@link #published()} reads three vector files copied from cardano-client-lib v0.8.0-pre8's tests: RFC 8032 §7.1
 * and Wycheproof {@code ed25519_test.json} ({@code fixed-vectors.txt}), the crafted probes and the twelve
 * ed25519-speccheck cases of "Taming the many EdDSAs" ({@code probes.txt}), and a generated corpus of small-order,
 * mixed-order and non-canonical inputs ({@code libsodium-corpus.txt}), each with libsodium 1.0.20's verdict.
 * <p>
 * {@link #generate} builds a seeded corpus of honest signatures, keys and nonces with small-order parts, signatures
 * over small-order keys, and mutations of each: bit flips in R, S, A and the message, S at or above L, R and A
 * replaced by small-order or non-canonical encodings, given a small-order part or the sign bit flipped, and random
 * bytes.
 */
public final class Ed25519Corpus {
    private static final HexFormat HEX = HexFormat.of();
    private static final List<String> FILES = List.of("fixed-vectors.txt", "probes.txt", "libsodium-corpus.txt");

    /** One input; {@code libsodium} is {@code "1"}, {@code "0"}, {@code "E"} (a refused length) or empty. */
    public record Case(String category, byte[] key, byte[] message, byte[] signature, String libsodium) {
        @Override
        public String toString() {
            return category + " " + HEX.formatHex(key) + " " + HEX.formatHex(message) + " "
                    + HEX.formatHex(signature);
        }
    }

    private static final List<Point> TORSION = torsion();
    private static final List<byte[]> SPECIAL_ENCODINGS = specialEncodings();

    private Ed25519Corpus() {
    }

    public static List<Case> published() {
        List<Case> cases = new ArrayList<>();
        for (String file : FILES) {
            try (InputStream in = Ed25519Corpus.class.getResourceAsStream("/ed25519-differential/" + file)) {
                if (in == null) throw new IllegalStateException("missing vector file " + file);
                String source = file.substring(0, file.indexOf('.'));
                for (String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\n")) {
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    String[] f = line.split(" ", -1);
                    cases.add(new Case(source + "/" + f[0], HEX.parseHex(f[1]), HEX.parseHex(f[2]),
                            HEX.parseHex(f[3]), f[4]));
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
        return cases;
    }

    /** {@code families} seeded families, each a base case and {@code variants} mutations of it. */
    public static void generate(long seed, int families, int variants, Consumer<Case> sink) {
        Random random = new Random(seed);
        for (int family = 0; family < families; family++) {
            Case base = base(random);
            sink.accept(base);
            for (int v = 0; v < variants; v++) sink.accept(variant(base, random));
        }
    }

    private static Case base(Random random) {
        byte[] message = new byte[random.nextInt(4) == 0 ? 0 : random.nextInt(96)];
        random.nextBytes(message);
        int kind = random.nextInt(10);
        if (kind <= 3) {
            BigInteger a = scalar(random);
            BigInteger r = scalar(random);
            return signed("honest", a, multiply(a, BASE), r, multiply(r, BASE), message);
        }
        if (kind <= 6) {
            // A = aB + jT and R = rB + iT. Half the time i is chosen so that SB - kA = R holds exactly.
            BigInteger a = scalar(random);
            Point key = add(multiply(a, BASE), TORSION.get(random.nextInt(8)));
            BigInteger r = scalar(random);
            Point nonceBase = multiply(r, BASE);
            if (random.nextBoolean()) {
                for (int i = 0; i < 8; i++) {
                    Case c = signed("mixedExact", a, key, r, add(nonceBase, TORSION.get(i)), message);
                    if (equationHolds(c)) return c;
                }
            }
            return signed("mixed", a, key, r, add(nonceBase, TORSION.get(random.nextInt(8))), message);
        }
        if (kind == 7) {
            // A small-order key: A = jT with S = 0, and R chosen so that R = -kA holds when one fits.
            byte[] key = encode(TORSION.get(random.nextInt(8)));
            for (int i = 0; i < 8; i++) {
                byte[] nonce = encode(TORSION.get(i));
                Case c = new Case("smallOrderKey", key, message, concat(nonce, new byte[32]), "");
                if (equationHolds(c)) return c;
            }
            return new Case("smallOrderKey", key, message,
                    concat(encode(TORSION.get(random.nextInt(8))), scalarBytes(scalar(random))), "");
        }
        if (kind == 8) {
            byte[] key = new byte[32];
            byte[] signature = new byte[64];
            random.nextBytes(key);
            random.nextBytes(signature);
            return new Case("random", key, message, signature, "");
        }
        // An honest signature with S replaced by S + nL, still below 2^256.
        BigInteger a = scalar(random);
        BigInteger r = scalar(random);
        Case honest = signed("honest", a, multiply(a, BASE), r, multiply(r, BASE), message);
        byte[] signature = honest.signature().clone();
        BigInteger s = littleEndian(slice(signature, 32, 64));
        BigInteger big = s.add(L.multiply(BigInteger.valueOf(1 + random.nextInt(15))));
        if (big.bitLength() <= 256) System.arraycopy(scalarBytes(big), 0, signature, 32, 32);
        return new Case("nonCanonicalS", honest.key(), message, signature, "");
    }

    private static Case variant(Case base, Random random) {
        byte[] key = base.key().clone();
        byte[] message = base.message().clone();
        byte[] signature = base.signature().clone();
        String what;
        switch (random.nextInt(12)) {
            case 0 -> {
                flip(signature, random.nextInt(256));
                what = "flipR";
            }
            case 1 -> {
                flip(signature, 256 + random.nextInt(256));
                what = "flipS";
            }
            case 2 -> {
                flip(key, random.nextInt(256));
                what = "flipA";
            }
            case 3 -> {
                if (message.length == 0) {
                    message = new byte[] {(byte) random.nextInt(256)};
                } else {
                    flip(message, random.nextInt(message.length * 8));
                }
                what = "flipM";
            }
            case 4 -> {
                BigInteger s = littleEndian(slice(signature, 32, 64));
                BigInteger big = s.add(L.multiply(BigInteger.valueOf(1 + random.nextInt(15))));
                if (big.bitLength() <= 256) System.arraycopy(scalarBytes(big), 0, signature, 32, 32);
                what = "bigS";
            }
            case 5 -> {
                BigInteger[] edges = {L, L.add(BigInteger.ONE), L.subtract(BigInteger.ONE), BigInteger.ZERO,
                        BigInteger.TWO.pow(252), BigInteger.TWO.pow(253), BigInteger.TWO.pow(256).subtract(
                        BigInteger.ONE)};
                System.arraycopy(scalarBytes(edges[random.nextInt(edges.length)]), 0, signature, 32, 32);
                what = "edgeS";
            }
            case 6 -> {
                System.arraycopy(SPECIAL_ENCODINGS.get(random.nextInt(SPECIAL_ENCODINGS.size())), 0,
                        signature, 0, 32);
                what = "specialR";
            }
            case 7 -> {
                key = SPECIAL_ENCODINGS.get(random.nextInt(SPECIAL_ENCODINGS.size())).clone();
                what = "specialA";
            }
            case 8 -> {
                key[31] ^= (byte) 0x80;
                what = "signBitA";
            }
            case 9 -> {
                signature[31] ^= (byte) 0x80;
                what = "signBitR";
            }
            case 10 -> {
                // A small-order part added to R or to A, when it decodes: SB - kA = R then holds only if they cancel.
                byte[] target = random.nextBoolean() ? key : signature;
                Point point = Ed25519TestCurve.decode(slice(target, 0, 32));
                if (point != null) {
                    System.arraycopy(encode(add(point, TORSION.get(1 + random.nextInt(7)))), 0, target, 0, 32);
                }
                what = target == key ? "torsionA" : "torsionR";
            }
            default -> {
                random.nextBytes(random.nextBoolean() ? key : signature);
                what = "randomBytes";
            }
        }
        return new Case(base.category() + "/" + what, key, message, signature, "");
    }

    /** Whether {@code SB - kA = R} holds exactly, the points compared by encoding (no cofactor). */
    private static boolean equationHolds(Case c) {
        Point a = Ed25519TestCurve.decode(c.key());
        if (a == null) return false;
        BigInteger k = challenge(slice(c.signature(), 0, 32), c.key(), c.message());
        BigInteger s = littleEndian(slice(c.signature(), 32, 64));
        Point negA = new Point(P.subtract(a.x()).mod(P), a.y(), a.z(), P.subtract(a.t()).mod(P));
        Point expected = add(multiply(s, BASE), multiply(k, negA));
        return Arrays.equals(encode(expected), slice(c.signature(), 0, 32));
    }

    private static Case signed(String category, BigInteger a, Point key, BigInteger r, Point nonce, byte[] message) {
        byte[] keyBytes = encode(key);
        byte[] nonceBytes = encode(nonce);
        BigInteger k = challenge(nonceBytes, keyBytes, message);
        BigInteger s = r.add(k.multiply(a)).mod(L);
        return new Case(category, keyBytes, message, concat(nonceBytes, scalarBytes(s)), "");
    }

    private static List<Point> torsion() {
        List<Point> points = new ArrayList<>();
        Point t = IDENTITY;
        for (int i = 0; i < 8; i++) {
            points.add(t);
            t = add(t, ORDER_8);
        }
        if (!Arrays.equals(encode(t), encode(IDENTITY))) {
            throw new IllegalStateException("the order-8 point is not of order 8");
        }
        return List.copyOf(points);
    }

    /** Every small-order point and every {@code y >= p}, each with both sign bits. */
    private static List<byte[]> specialEncodings() {
        List<byte[]> encodings = new ArrayList<>();
        for (Point t : TORSION) {
            byte[] e = encode(t);
            encodings.add(e.clone());
            e[31] ^= (byte) 0x80;
            encodings.add(e);
        }
        for (BigInteger y = P; y.bitLength() <= 255; y = y.add(BigInteger.ONE)) {
            byte[] e = scalarBytes(y);
            encodings.add(e.clone());
            e[31] ^= (byte) 0x80;
            encodings.add(e);
        }
        return List.copyOf(encodings);
    }

    private static BigInteger scalar(Random random) {
        BigInteger s;
        do {
            s = new BigInteger(253, random);
        } while (s.signum() == 0 || s.compareTo(L) >= 0);
        return s;
    }

    private static void flip(byte[] bytes, int bit) {
        bytes[bit / 8] ^= (byte) (1 << (bit % 8));
    }

    private static byte[] slice(byte[] bytes, int from, int to) {
        return Arrays.copyOfRange(bytes, from, to);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
