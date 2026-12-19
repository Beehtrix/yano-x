package org.yanoproject.x.walletauth;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WalletSignatureBatchTest {
    private static final byte[] SEED = HexFormat.of().parseHex("21".repeat(32));
    private static final byte[] KEY = KeyGenUtil.getPublicKeyFromPrivateKey(SEED);

    @Test
    void outcomesInsideTheBatchAreTheOrderedOutcomes() {
        List<byte[][]> cases = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            byte[] message = ("intent " + i).getBytes(StandardCharsets.US_ASCII);
            byte[] signature = WalletEd25519.sign(message, SEED);
            if (i % 3 == 0) signature[i % 64] ^= 1;
            cases.add(new byte[][] {message, signature});
        }
        WalletSignatureBatch batch = new WalletSignatureBatch();
        cases.forEach(c -> batch.addSession(c[0], c[1], KEY));
        assertThat(batch.size()).isGreaterThanOrEqualTo(WalletSignatureBatch.PARALLEL_THRESHOLD);
        List<Boolean> inside = new ArrayList<>();
        batch.verifyThenRun(() -> cases.forEach(c -> inside.add(WalletEd25519.verify(c[1], c[0], KEY))));
        List<Boolean> ordered = cases.stream().map(c -> WalletEd25519.verifyUncached(c[1], c[0], KEY)).toList();
        assertThat(inside).isEqualTo(ordered);
        assertThat(ordered).contains(true, false);
    }

    @Test
    void aCheckAheadThatThrowsIsNotReusedAndTheOrderedCheckDecides() {
        List<byte[][]> cases = new ArrayList<>();
        for (int i = 0; i < 90; i++) {
            byte[] message = ("intent " + i).getBytes(StandardCharsets.US_ASCII);
            byte[] signature = WalletEd25519.sign(message, SEED);
            if (i % 5 == 0) signature[i % 64] ^= 1;
            cases.add(new byte[][] {message, signature});
        }
        // Every third check ahead throws (an exception or a linkage error), valid signatures among them.
        WalletSignatureBatch batch = new WalletSignatureBatch((signature, message, key) -> {
            int i = Integer.parseInt(new String(message, StandardCharsets.US_ASCII).substring(7));
            if (i % 6 == 0) throw new IllegalStateException("verifier unavailable");
            if (i % 6 == 3) throw new LinkageError("verifier unavailable");
            return WalletEd25519.verifyOrThrow(signature, message, key);
        });
        cases.forEach(c -> batch.addSession(c[0], c[1], KEY));
        List<Boolean> inside = new ArrayList<>();
        batch.verifyThenRun(() -> cases.forEach(c -> inside.add(WalletEd25519.verify(c[1], c[0], KEY))));
        List<Boolean> serial = cases.stream().map(c -> WalletEd25519.verifyUncached(c[1], c[0], KEY)).toList();
        assertThat(inside).isEqualTo(serial);
        assertThat(inside.get(3)).isTrue(); // its check ahead threw; the ordered check accepted it
    }

    @Test
    void theChecksAheadAreWhatTheOrderedRulesReadInsteadOfComputing() {
        List<byte[][]> cases = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            byte[] message = ("ahead " + i).getBytes(StandardCharsets.US_ASCII);
            byte[] signature = WalletEd25519.sign(message, SEED);
            if (i % 4 == 0) signature[i % 64] ^= 1;
            cases.add(new byte[][] {message, signature});
        }
        AtomicInteger ahead = new AtomicInteger();
        // The checks ahead run on other threads and fill the node's memory, as production does.
        WalletSignatureBatch batch = new WalletSignatureBatch((signature, message, key) -> {
            ahead.incrementAndGet();
            return WalletEd25519.verifyOrThrow(signature, message, key);
        });
        cases.forEach(c -> batch.addSession(c[0], c[1], KEY));
        long before = WalletEd25519.computedVerdicts();
        long[] computedInOrder = new long[1];
        List<Boolean> inside = new ArrayList<>();
        batch.verifyThenRun(() -> {
            long ahead0 = WalletEd25519.computedVerdicts();
            cases.forEach(c -> inside.add(WalletEd25519.verifyOrThrow(c[1], c[0], KEY)));
            computedInOrder[0] = WalletEd25519.computedVerdicts() - ahead0;
        });
        assertThat(ahead.get()).isEqualTo(cases.size());
        assertThat(WalletEd25519.computedVerdicts() - before).isEqualTo(cases.size());
        assertThat(computedInOrder[0]).isZero();
        assertThat(inside).isEqualTo(cases.stream().map(c -> WalletEd25519.verifyUncached(c[1], c[0], KEY)).toList());
    }

    @Test
    void bytesNotQueuedAreVerifiedInOrderAndChangingQueuedBytesChangesNoOutcome() {
        WalletSignatureBatch batch = new WalletSignatureBatch();
        byte[] message = "queued".getBytes(StandardCharsets.US_ASCII);
        byte[] signature = WalletEd25519.sign(message, SEED);
        for (int i = 0; i < WalletSignatureBatch.PARALLEL_THRESHOLD; i++) batch.addSession(message, signature, KEY);
        // The caller changes a queued array: the check ahead verifies what it then holds, and each outcome is still
        // the one of the bytes the ordered rules verify.
        signature[0] ^= 1;
        byte[] other = "not queued".getBytes(StandardCharsets.US_ASCII);
        byte[] otherSignature = WalletEd25519.sign(other, SEED);
        List<Boolean> seen = new ArrayList<>();
        batch.verifyThenRun(() -> {
            seen.add(WalletEd25519.verify(signature, message, KEY));
            seen.add(WalletEd25519.verify(otherSignature, other, KEY));
            seen.add(WalletEd25519.verify(otherSignature, message, KEY));
        });
        assertThat(seen).containsExactly(false, true, false);
    }

    @Test
    void malformedCoseIsLeftToTheOrderedRulesAndFailuresPropagate() {
        WalletSignatureBatch batch = new WalletSignatureBatch();
        batch.addCose(new byte[] {1, 2, 3}, new byte[] {4});
        batch.addCose(null, null);
        assertThat(batch.size()).isZero();
        assertThatThrownBy(() -> batch.verifyThenRun(() -> {
            throw new IllegalStateException("store unavailable");
        })).isInstanceOf(IllegalStateException.class);
        for (int i = 0; i < WalletSignatureBatch.PARALLEL_THRESHOLD; i++) {
            batch.addSession(new byte[] {(byte) i}, new byte[64], KEY);
        }
        assertThatThrownBy(() -> batch.verifyThenRun(() -> {
            throw new IllegalStateException("store unavailable");
        })).isInstanceOf(IllegalStateException.class);
    }
}
