package org.yanoproject.x.proofs.cbor;

import java.util.Arrays;

/**
 * A bounded walk over the item headers of encoded CBOR (RFC 8949), run before the bytes reach a decoder. It allocates
 * nothing per item, so a decoder that sizes a buffer or a collection from a declared length never sizes it beyond
 * the input. A sequence of top-level items is accepted; callers that require exactly one still check that after
 * decoding. Two checks:
 *
 * <ul>
 *   <li>{@link #requireWithin(byte[], int, int)}, for fixed-shape contract values: every declared length fits the
 *   remaining input, nesting and item count are within the caller's bounds, the input ends exactly with the last
 *   item, and the input is well formed: no indefinite length on an integer or a tag, a two-byte simple value is at
 *   least 32, an indefinite map holds whole key and value pairs, and a break closes only an indefinite item.</li>
 *   <li>{@link #requireWithinInputSize(byte[])}, for general Cardano data decoded by a CBOR library: only the
 *   declared lengths, the exact end, and nesting and item count bounded by the input's own size. Well-formedness is
 *   left to the decoder: the walk reads every header as the decoder does, so it refuses only a declared length the
 *   input cannot hold, a header the input cuts short, or a reserved header the decoder refuses too.
 *   {@link #requireLengthsWithin(byte[], int, int)} makes the same checks with a caller's depth and item bounds.</li>
 * </ul>
 *
 * <p>This class lives in the dependency-free proof contracts so that modules outside the framework (contracts,
 * clients, the exit app, the gateway's support library) and modules on it can share one check. Framework codecs with
 * frozen per-contract limits keep using {@code CborStructurePreflight}; contract helpers with their own strict subset
 * (for example {@code AssetCbor}, {@code RoleWorkflowCbor}, {@code BindingCbor}) keep their own scans.
 */
public final class CborBounds {
    /** Default nesting bound: generous for fixed-shape contract values, far below a decoder's recursion limit. */
    public static final int DEFAULT_MAX_DEPTH = 128;
    /** Default item bound. */
    public static final int DEFAULT_MAX_ITEMS = 1 << 20;

    private CborBounds() {
    }

    /** {@link #requireWithin(byte[], int, int)} with the default bounds. */
    public static void requireWithin(byte[] input) {
        requireWithin(input, DEFAULT_MAX_DEPTH, DEFAULT_MAX_ITEMS);
    }

    /**
     * For general Cardano data: checks that every declared string length fits the remaining input, that an array
     * declares at most one item and a map at most one key and one value per byte pair left, and that the input ends
     * exactly with the last item, with nesting and item count bounded by the input's own size (every item takes at
     * least one byte). It reads headers as the decoder does (an indefinite length on an integer or a tag carries no
     * argument, a break closes only an indefinite item and is otherwise an item of its own, a two-byte simple value
     * has any value, an indefinite string's chunks are items like any other) and leaves well-formedness to the
     * decoder: whatever the decoder accepts passes, and a refusal is one the decoder makes too.
     *
     * @throws IllegalArgumentException when a declared length exceeds the remaining input, a header is cut short or
     *                                  reserved, an open item is not closed, or bytes follow the last item
     */
    public static void requireWithinInputSize(byte[] input) {
        int size = input == null ? 1 : Math.max(1, input.length);
        requireLengthsWithin(input, size, size);
    }

    /**
     * {@link #requireWithinInputSize}'s checks with a caller's nesting and item bounds: for fixed-shape values read
     * by a CBOR library, whose depth the contract bounds but whose well-formedness the decoder judges.
     *
     * @throws IllegalArgumentException when a declared length exceeds the remaining input, nesting exceeds
     *                                  {@code maxDepth}, the items exceed {@code maxItems}, a header is cut short or
     *                                  reserved, an open item is not closed, or bytes follow the last item
     */
    public static void requireLengthsWithin(byte[] input, int maxDepth, int maxItems) {
        if (input == null) throw refused("no input");
        if (maxDepth < 1 || maxItems < 1) throw new IllegalArgumentException("CBOR bounds must be positive");
        new Walk(input, maxDepth, maxItems, false).run();
    }

    /**
     * For fixed-shape contract values: checks every declared length, the nesting depth, the item count and the
     * well-formedness of {@code input} before decoding (see the class description).
     *
     * @throws IllegalArgumentException when a declared length exceeds the remaining input, nesting exceeds
     *                                  {@code maxDepth}, the items exceed {@code maxItems}, a header is truncated,
     *                                  reserved or not well formed, or bytes follow the last complete item
     */
    public static void requireWithin(byte[] input, int maxDepth, int maxItems) {
        if (input == null) throw refused("no input");
        if (maxDepth < 1 || maxItems < 1) throw new IllegalArgumentException("CBOR bounds must be positive");
        new Walk(input, maxDepth, maxItems, true).run();
    }

    private static IllegalArgumentException refused(String reason) {
        return new IllegalArgumentException("CBOR input refused before decoding: " + reason);
    }

    private static final class Walk {
        private static final long INDEFINITE = -1;
        private static final int MAP = -2;
        private final byte[] input;
        private final int maxDepth;
        private final int maxItems;
        private final boolean strict;
        /** Per open frame: items still expected, or {@link #INDEFINITE} until a break. Grown as nesting is met. */
        private long[] remaining = new long[16];
        /** Per open frame: the major type of an indefinite string's chunks, {@link #MAP} for a map, or -1. */
        private int[] kind = new int[16];
        /** Per open indefinite frame: the items it holds so far, so a map knows a key from a value. */
        private long[] held = new long[16];
        private int depth;
        private int offset;
        private int items;

        Walk(byte[] input, int maxDepth, int maxItems, boolean strict) {
            this.input = input;
            this.maxDepth = maxDepth;
            this.maxItems = maxItems;
            this.strict = strict;
        }

        void run() {
            while (offset < input.length || depth > 0) {
                if (depth > 0 && remaining[depth] == 0) {
                    depth--;
                    continue;
                }
                if (offset >= input.length) throw refused("input ends inside an item");
                int initial = input[offset++] & 0xff;
                if (initial == 0xff && closes()) {
                    depth--;
                    continue;
                }
                if (depth > 0) {
                    if (remaining[depth] == INDEFINITE) held[depth]++;
                    else remaining[depth]--;
                }
                if (++items > maxItems) throw refused("more than " + maxItems + " items");
                int major = initial >>> 5;
                int info = initial & 0x1f;
                // Strict: an indefinite string holds definite chunks of its own kind. Otherwise the decoder judges its
                // chunks (it reads a tagged or nested indefinite chunk); the walk still checks their lengths.
                if (strict && depth > 0 && kind[depth] >= 0 && (major != kind[depth] || info == 31)) {
                    throw refused("an indefinite string holds a chunk of another kind");
                }
                if (info == 31) {
                    switch (major) {
                        case 0, 1 -> {
                            if (strict) throw refused("indefinite length on an integer");
                        }
                        case 6 -> {
                            if (strict) throw refused("indefinite length on a tag");
                            open(1, -1);
                        }
                        case 7 -> {
                            // A break that closes nothing: refused when strict; read as an item otherwise.
                            if (strict) throw refused("unexpected break");
                        }
                        default -> open(INDEFINITE, major == 2 || major == 3 ? major : major == 5 ? MAP : -1);
                    }
                    continue;
                }
                long argument = argument(info);
                switch (major) {
                    case 0, 1 -> { }
                    case 7 -> {
                        // RFC 8949 §3.3: a simple value below 32 has a one-byte form only.
                        if (strict && info == 24 && argument < 32) {
                            throw refused("a two-byte simple value below 32");
                        }
                    }
                    case 2, 3 -> {
                        if (Long.compareUnsigned(argument, input.length - offset) > 0) {
                            throw refused("a string declares more bytes than remain");
                        }
                        offset += (int) argument;
                    }
                    case 4 -> {
                        if (Long.compareUnsigned(argument, input.length - offset) > 0) {
                            throw refused("an array declares more items than bytes remain");
                        }
                        if (argument > 0) open(argument, -1);
                        else requireDepth(depth + 1);
                    }
                    case 5 -> {
                        if (Long.compareUnsigned(argument, (input.length - offset) / 2) > 0) {
                            throw refused("a map declares more entries than bytes remain");
                        }
                        if (argument > 0) open(argument * 2, -1);
                        else requireDepth(depth + 1);
                    }
                    case 6 -> open(1, -1);
                    default -> throw refused("unknown major type");
                }
            }
        }

        /**
         * Whether a break at this position closes the innermost item. Strict: only an indefinite item, and a map
         * only after a whole pair (a break elsewhere is refused). Otherwise, as the decoder reads it: an indefinite
         * array or string, or an indefinite map at a key position; anywhere else the break is an item of its own.
         */
        private boolean closes() {
            boolean indefinite = depth > 0 && remaining[depth] == INDEFINITE;
            boolean keyPosition = indefinite && (kind[depth] != MAP || held[depth] % 2 == 0);
            if (strict) {
                if (!indefinite) throw refused("unexpected break");
                if (!keyPosition) throw refused("a map key has no value");
                return true;
            }
            return keyPosition;
        }

        private void open(long count, int frameKind) {
            requireDepth(depth + 1);
            depth++;
            if (depth == remaining.length) {
                int grown = (int) Math.min(Math.min((long) remaining.length * 2, (long) maxDepth + 1),
                        Integer.MAX_VALUE);
                remaining = Arrays.copyOf(remaining, grown);
                kind = Arrays.copyOf(kind, grown);
                held = Arrays.copyOf(held, grown);
            }
            remaining[depth] = count;
            kind[depth] = frameKind;
            held[depth] = 0;
        }

        private void requireDepth(int next) {
            if (next > maxDepth) throw refused("nesting deeper than " + maxDepth);
        }

        /** The header's argument as an unsigned 64-bit value. */
        private long argument(int info) {
            if (info < 24) return info;
            int width = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw refused("reserved header");
            };
            if (input.length - offset < width) throw refused("input ends inside a header");
            long value = 0;
            for (int i = 0; i < width; i++) value = value << 8 | (input[offset++] & 0xff);
            return value;
        }
    }
}
