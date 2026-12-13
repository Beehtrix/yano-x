package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR-066 I63: the comparisons {@link PaymentsHarness} makes between the machine under test and the frozen
 * {@link LegacyAssetPaymentsStateMachine} on every block. A difference is an {@link AssertionError}, never a
 * {@link RuntimeException}, so a harness that discards a failing block cannot mistake it for a store failure.
 */
final class Parity {
    /** On unless {@code -Dpayments.parity=false}. */
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("payments.parity", "true"));
    /** Blocks compared in this JVM, for the test report. */
    static final AtomicLong BLOCKS = new AtomicLong();

    private Parity() {
    }

    static void sameAdmission(Object actual, Object expected, String what) {
        if (actual instanceof AppStateMachine.AdmissionResult result
                && expected instanceof AppStateMachine.AdmissionResult reference) {
            if (result.isAccepted() != reference.isAccepted() || !Objects.equals(result.reason(), reference.reason())
                    || !result.details().equals(reference.details())) {
                throw new AssertionError("I63: " + what + " differs: " + describe(result) + " vs "
                        + describe(reference));
            }
            return;
        }
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError("I63: " + what + " differs: " + actual + " vs " + expected);
        }
    }

    private static String describe(AppStateMachine.AdmissionResult result) {
        return (result.isAccepted() ? "accept" : "reject " + result.reason()) + " " + result.details();
    }

    static void sameOutcome(long height, RuntimeException actual, RuntimeException expected) {
        BLOCKS.incrementAndGet();
        if (actual == null && expected == null) return;
        if (actual == null || expected == null || actual.getClass() != expected.getClass()
                || !Objects.equals(actual.getMessage(), expected.getMessage())) {
            AssertionError error = new AssertionError("I63: block " + height + " failed differently: " + actual
                    + " vs " + expected);
            if (actual != null) error.addSuppressed(actual);
            if (expected != null) error.addSuppressed(expected);
            throw error;
        }
    }

    /** G5: the same puts and deletes in the same order, up to and including a write that fails. */
    static void sameWrites(long height, List<String> actual, List<String> expected) {
        for (int i = 0; i < Math.min(actual.size(), expected.size()); i++) {
            if (!actual.get(i).equals(expected.get(i))) {
                throw new AssertionError("I63: write " + i + " differs at height " + height + ": " + actual.get(i)
                        + " vs " + expected.get(i));
            }
        }
        if (actual.size() != expected.size()) {
            throw new AssertionError("I63: " + actual.size() + " writes at height " + height + ", the reference "
                    + expected.size());
        }
    }

    static void sameState(long height, TreeMap<String, byte[]> actual, TreeMap<String, byte[]> expected) {
        if (!actual.keySet().equals(expected.keySet())) {
            TreeMap<String, String> extra = new TreeMap<>();
            actual.keySet().stream().filter(key -> !expected.containsKey(key)).forEach(key -> extra.put(key, "+"));
            expected.keySet().stream().filter(key -> !actual.containsKey(key)).forEach(key -> extra.put(key, "-"));
            throw new AssertionError("I63: state keys differ at height " + height + ": " + extra);
        }
        for (Map.Entry<String, byte[]> entry : actual.entrySet()) {
            if (!Arrays.equals(entry.getValue(), expected.get(entry.getKey()))) {
                throw new AssertionError("I63: state differs at height " + height + " key " + entry.getKey() + ": "
                        + HexFormat.of().formatHex(entry.getValue()) + " vs "
                        + HexFormat.of().formatHex(expected.get(entry.getKey())));
            }
        }
    }

    /** ADR-059 r28: a key under the retired {@code ap/receipt/} prefix, which only the reference still writes. */
    static boolean isLegacyReceipt(byte[] key) {
        byte[] prefix = "ap/receipt/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return key.length == prefix.length + 32 && Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
    }

    /**
     * ADR-059 r28 (ADR-066 D7 r16): the machine emits, in order, exactly the receipts the reference wrote into state:
     * one record per receipt, keyed by the intent id that ends the reference's key, with the same {@code ReceiptV1}
     * bytes. The machine's state holds no {@code ap/receipt/} key.
     */
    static void sameReceipts(long height,
                             List<org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1> emitted,
                             List<byte[][]> referenceWrites) {
        if (emitted.size() != referenceWrites.size()) {
            throw new AssertionError("r28: " + emitted.size() + " receipts emitted at height " + height
                    + ", the reference wrote " + referenceWrites.size());
        }
        for (int i = 0; i < emitted.size(); i++) {
            var record = emitted.get(i);
            byte[] key = referenceWrites.get(i)[0];
            byte[] intentId = Arrays.copyOfRange(key, key.length - 32, key.length);
            if (record.height() != height || record.ordinal() != i || !Arrays.equals(record.lookupKey(), intentId)
                    || !Arrays.equals(record.body(), referenceWrites.get(i)[1])) {
                throw new AssertionError("r28: receipt " + i + " differs at height " + height);
            }
        }
    }

    /** The intents' single-use marker keys and their queue (ADR-059 D14), hex, as the trace and state write them. */
    private static final List<String> MARKER_PREFIXES = List.of("ap/used/", "ap/used-queue/", "ap/used-queue-meta")
            .stream().map(prefix -> HexFormat.of().formatHex(prefix.getBytes(java.nio.charset.StandardCharsets
                    .US_ASCII))).toList();

    static boolean isMarker(String hexKey) {
        return MARKER_PREFIXES.stream().anyMatch(hexKey::startsWith);
    }

    /** A write trace without the marker writes ({@code put <key> <value>} or {@code delete <key>}). */
    static List<String> withoutMarkers(List<String> trace) {
        return trace.stream().filter(write -> !isMarker(write.substring(write.indexOf(' ') + 1))).toList();
    }

    /**
     * ADR-059 r28, the one documented difference of the marker sweep: in a block whose budget exceeds 64, the
     * machine may delete more expired intent markers at block start than the frozen reference (budget 64). Every
     * other entry must be identical; the queue tails must agree; the machine's head may only be ahead; and every
     * marker the reference still holds and the machine has deleted must be expired at this block's time (its
     * {@code notAfterMs + maxForwardSkewMs} is before it), so deleting it can never readmit an intent.
     */
    static void sameStateAfterWiderSweep(long height, long blockTimeMs, TreeMap<String, byte[]> actual,
                                         TreeMap<String, byte[]> expected) {
        TreeMap<String, byte[]> actualRest = new TreeMap<>(actual);
        TreeMap<String, byte[]> expectedRest = new TreeMap<>(expected);
        actualRest.keySet().removeIf(Parity::isMarker);
        expectedRest.keySet().removeIf(Parity::isMarker);
        sameState(height, actualRest, expectedRest);
        String meta = HexFormat.of().formatHex(org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract
                .usedQueueMetaKey());
        long[] mine = metaOf(actual.get(meta));
        long[] theirs = metaOf(expected.get(meta));
        if (mine[1] != theirs[1] || mine[0] < theirs[0]) {
            throw new AssertionError("r28: the marker queue at height " + height + " is [" + mine[0] + ", " + mine[1]
                    + "), the reference's [" + theirs[0] + ", " + theirs[1] + ")");
        }
        long skew = AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS;
        for (Map.Entry<String, byte[]> entry : actual.entrySet()) {
            if (isMarker(entry.getKey()) && !entry.getKey().equals(meta)
                    && !Arrays.equals(entry.getValue(), expected.get(entry.getKey()))) {
                throw new AssertionError("r28: the machine holds marker entry " + entry.getKey() + " at height "
                        + height + " differently from the reference");
            }
        }
        String used = MARKER_PREFIXES.getFirst();
        for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
            if (!entry.getKey().startsWith(used) || actual.containsKey(entry.getKey())) continue;
            long notAfter = org.yanoproject.x.assetpayments.contracts.PaymentsRecords.decodeU64s(entry.getValue(),
                    1)[0];
            if (notAfter + skew >= blockTimeMs) {
                throw new AssertionError("r28: the machine deleted an unexpired marker " + entry.getKey()
                        + " at height " + height);
            }
        }
    }

    private static long[] metaOf(byte[] value) {
        return value == null ? new long[] {0, 0}
                : org.yanoproject.x.assetpayments.contracts.PaymentsRecords.decodeU64s(value, 2);
    }

    static void sameEffects(long height, List<Map.Entry<EffectId, EffectIntent>> actual,
                            List<Map.Entry<EffectId, EffectIntent>> expected) {
        if (actual.size() != expected.size()) {
            throw new AssertionError("I63: " + actual.size() + " effects at height " + height + ", the reference "
                    + expected.size());
        }
        for (int i = 0; i < actual.size(); i++) {
            if (!actual.get(i).getKey().equals(expected.get(i).getKey())
                    || !Arrays.equals(encode(actual.get(i).getValue()), encode(expected.get(i).getValue()))) {
                throw new AssertionError("I63: effect " + i + " differs at height " + height);
            }
        }
    }

    /** Every field of an effect intent, length-prefixed, for byte comparison and digests. */
    static byte[] encode(EffectIntent intent) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] part : List.of(intent.type().getBytes(java.nio.charset.StandardCharsets.UTF_8), intent.payload(),
                intent.scope().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                intent.gate().name().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                intent.result().name().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Long.toString(intent.expiryBlocks()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                intent.sourceMessageId() == null ? new byte[0] : intent.sourceMessageId())) {
            out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(part.length).array());
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
