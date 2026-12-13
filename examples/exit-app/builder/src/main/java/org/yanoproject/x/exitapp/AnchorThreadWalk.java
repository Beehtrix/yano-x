package org.yanoproject.x.exitapp;

import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * The anchor thread read from L1 alone, newest first, for {@link RebuildClient} (ADR-059 D8g §7, design §3.4 step 2):
 * from an anchor output, each step is the output's accepted v2 datum (height and root) and the label-7015 pointer of
 * the transaction that produced it (none for a heartbeat or the bootstrap), and the next older step is the anchor
 * output that transaction spent (the one input at the anchor address carrying the thread token). The walk ends at
 * the height-0 bootstrap output, and is read lazily, so a rebuild that stops at a checkpoint reads no further.
 *
 * <p>Nothing here is trusted beyond L1: the pointer only names bytes the rebuild checks, and the rebuilt root must
 * equal the target datum's root.</p>
 */
final class AnchorThreadWalk implements RebuildClient.AnchorThread {
    /** The most anchor outputs one walk reads. */
    static final int DEFAULT_MAX_STEPS = 100_000;

    private final L1 l1;
    private final Deployment deployment;
    private final ResolvedOutput newest;
    private final long targetHeight;
    private final byte[] targetRoot;
    private final int maxSteps;
    private final BiConsumer<byte[], PublicationPointerV1> seen;

    /**
     * @param newest       the live anchor output, where the walk starts
     * @param targetHeight the height of the root to rebuild (the live anchor's, or in exit mode the frozen height)
     * @param targetRoot   that root; newer steps are skipped until the walk reaches it
     * @param seen         told of every pointer read with the root its advance produced, before its objects are
     *                     fetched (for the stores' expected bytes and advisory base URLs)
     */
    AnchorThreadWalk(L1 l1, Deployment deployment, ResolvedOutput newest, long targetHeight, byte[] targetRoot,
                     int maxSteps, BiConsumer<byte[], PublicationPointerV1> seen) {
        this.l1 = l1;
        this.deployment = deployment;
        this.newest = newest;
        this.targetHeight = targetHeight;
        this.targetRoot = targetRoot.clone();
        this.maxSteps = maxSteps;
        this.seen = seen;
    }

    /** The chain id the anchor datum carries (field 1), the publication identity's chain id. */
    static String datumChainId(byte[] inlineDatum) {
        if (PlutusDataReader.read(inlineDatum) instanceof PlutusDataReader.Constr constr
                && constr.fields().size() > 1 && constr.fields().get(1) instanceof byte[] chainId) {
            return new String(chainId, StandardCharsets.UTF_8);
        }
        throw new UserExits.Refused("the anchor datum carries no chain id");
    }

    @Override
    public Iterator<RebuildClient.AnchorStep> walkBack() {
        return new Iterator<>() {
            private ResolvedOutput current = newest;
            private RebuildClient.AnchorStep next;
            private boolean positioned;
            private boolean ended;
            private int steps;

            @Override
            public boolean hasNext() {
                if (next == null && !ended) next = advance();
                return next != null;
            }

            @Override
            public RebuildClient.AnchorStep next() {
                if (!hasNext()) throw new NoSuchElementException();
                RebuildClient.AnchorStep out = next;
                next = null;
                return out;
            }

            private RebuildClient.AnchorStep advance() {
                while (true) {
                    if (current == null) {
                        ended = true;
                        return null;
                    }
                    if (++steps > maxSteps) {
                        throw new UserExits.Refused("the anchor thread is longer than " + maxSteps + " outputs back to"
                                + " the root in use; raise the walk bound");
                    }
                    ResolvedOutput output = current;
                    AnchorObservationV1.Anchored anchored = anchored(output);
                    boolean bootstrap = anchored.height() == 0;
                    current = bootstrap ? null : spent(output);
                    if (!positioned) {
                        if (anchored.height() < targetHeight) {
                            throw new UserExits.Refused("the anchor thread has no output at height " + targetHeight
                                    + " (root " + Codec.hex(targetRoot) + ")");
                        }
                        if (anchored.height() != targetHeight
                                || !Arrays.equals(anchored.stateRoot().bytes(), targetRoot)) {
                            continue;
                        }
                        positioned = true;
                    }
                    Optional<PublicationPointerV1> pointer = bootstrap ? Optional.empty()
                            : pointer(output.outpoint());
                    pointer.ifPresent(found -> seen.accept(anchored.stateRoot().bytes(), found));
                    return new RebuildClient.AnchorStep(anchored.height(), anchored.stateRoot().bytes(), pointer);
                }
            }
        };
    }

    private AnchorObservationV1.Anchored anchored(ResolvedOutput output) {
        VaultPinsAnchor a = new VaultPinsAnchor(deployment);
        return output.inlineDatum().flatMap(datum -> GatewayDatums.acceptedAnchorV2(datum, a.genesis, a.application,
                a.profile, a.fingerprint)).orElseThrow(() -> new UserExits.Refused("anchor output " + output.outpoint()
                + " does not carry this chain's anchor datum"));
    }

    /** The anchor output the transaction that produced {@code output} spent. */
    private ResolvedOutput spent(ResolvedOutput output) {
        L1.TxIo io = l1.transaction(output.outpoint().txId()).orElseThrow(() -> new UserExits.Refused(
                "the L1 API does not show anchor transaction " + output.outpoint().txIdHex()
                        + ", which a rebuild from published data walks"));
        AssetId thread = deployment.anchorToken();
        byte[] address = deployment.anchorAddress();
        List<ResolvedOutput> anchors = io.inputs().stream().filter(in -> in.sameAddress(address)
                && in.quantityOf(thread).equals(BigInteger.ONE)).toList();
        if (anchors.size() != 1) {
            throw new UserExits.Refused("anchor transaction " + output.outpoint().txIdHex() + " spends "
                    + anchors.size() + " anchor outputs, not one");
        }
        return anchors.getFirst();
    }

    /**
     * The pointer of the transaction that produced {@code outpoint}: the auxiliary data's label 7015, read from the
     * transaction's bytes (element 3, {@code txs/{hash}/cbor}), never re-encoded; when the API does not serve those
     * bytes, from its metadata rows ({@code txs/{hash}/metadata/cbor}). None for a transaction without auxiliary
     * data, or whose auxiliary data is not exactly a pointer (the rebuild then refuses if it needed one).
     */
    private Optional<PublicationPointerV1> pointer(ResolvedOutput.Outpoint outpoint) {
        Optional<byte[]> tx = l1.transactionCbor(outpoint.txId());
        if (tx.isPresent()) {
            Optional<byte[]> aux = auxiliaryData(tx.get());
            if (aux.isEmpty()) return Optional.empty();
            try {
                return Optional.of(PublicationPointerV1.decodeAuxiliaryData(aux.get()));
            } catch (RuntimeException notAPointer) {
                return Optional.empty();
            }
        }
        List<L1.Metadatum> rows = l1.transactionMetadata(outpoint.txId()).orElseThrow(() -> new UserExits.Refused(
                "the L1 API serves neither the bytes (txs/{hash}/cbor) nor the metadata (txs/{hash}/metadata/cbor) of"
                        + " anchor transaction " + outpoint.txIdHex() + ", which a rebuild from published data reads"
                        + " its pointer from: use a Blockfrost-compatible API that serves one of them"));
        return pointerOfMetadata(rows);
    }

    /**
     * The pointer in metadata rows: exactly one row, label 7015 (an advance carries no other label), whose CBOR is
     * the wrapped auxiliary data {@code {7015: pointer}} or the pointer metadatum itself, each decoded strictly.
     * Anything else is no pointer.
     */
    static Optional<PublicationPointerV1> pointerOfMetadata(List<L1.Metadatum> rows) {
        if (rows.size() != 1 || !rows.getFirst().label().equals(String.valueOf(PublicationPointerV1.LABEL))) {
            return Optional.empty();
        }
        byte[] cbor = rows.getFirst().cbor();
        try {
            return Optional.of(PublicationPointerV1.decodeAuxiliaryData(cbor));
        } catch (RuntimeException notWrapped) {
            try {
                return Optional.of(PublicationPointerV1.decode(cbor));
            } catch (RuntimeException notAPointer) {
                return Optional.empty();
            }
        }
    }

    /** The raw bytes of a transaction's auxiliary data ({@code [body, witnesses, valid, aux]}); empty when null. */
    static Optional<byte[]> auxiliaryData(byte[] tx) {
        CborSpan span = new CborSpan(tx);
        int[] elements = span.arrayElements(0);
        if (elements.length < 3 || span.end(0) != tx.length) {
            throw new UserExits.Refused("an anchor transaction's bytes are not a transaction");
        }
        int index = elements.length >= 4 ? 3 : 2;
        int start = elements[index];
        int end = span.end(start);
        if (end - start == 1 && (tx[start] & 0xff) == 0xf6) return Optional.empty();
        return Optional.of(Arrays.copyOfRange(tx, start, end));
    }

    /** The anchor identity the datum must carry. */
    private record VaultPinsAnchor(byte[] genesis, byte[] application, byte[] profile, byte[] fingerprint) {
        VaultPinsAnchor(Deployment deployment) {
            this(deployment.anchor().genesisId(), deployment.anchor().applicationId(),
                    deployment.anchor().commitmentProfile(), deployment.anchor().formatFingerprint());
        }
    }

    /** A minimal CBOR walker: item boundaries only, nothing decoded or re-encoded. */
    static final class CborSpan {
        private static final int MAX_DEPTH = 64;
        private final byte[] bytes;

        CborSpan(byte[] bytes) {
            this.bytes = bytes;
        }

        /** The start offsets of the elements of the array at {@code offset}. */
        int[] arrayElements(int offset) {
            int initial = at(offset);
            if (initial >>> 5 != 4) throw malformed();
            int info = initial & 0x1f;
            int position = offset + 1;
            java.util.ArrayList<Integer> starts = new java.util.ArrayList<>();
            if (info == 31) {
                while (at(position) != 0xff) {
                    starts.add(position);
                    position = end(position);
                }
            } else {
                long[] head = argument(offset);
                position = (int) head[1];
                for (long i = 0; i < head[0]; i++) {
                    starts.add(position);
                    position = end(position);
                }
            }
            return starts.stream().mapToInt(Integer::intValue).toArray();
        }

        /** The offset just past the item at {@code offset}. */
        int end(int offset) {
            return end(offset, 0);
        }

        private int end(int offset, int depth) {
            if (depth > MAX_DEPTH) throw malformed();
            int initial = at(offset);
            int major = initial >>> 5;
            int info = initial & 0x1f;
            if (info == 31) {
                if (major < 2 || major > 5) throw malformed();
                int position = offset + 1;
                while (at(position) != 0xff) position = end(position, depth + 1);
                return position + 1;
            }
            long[] head = argument(offset);
            int position = (int) head[1];
            return switch (major) {
                case 0, 1, 7 -> position;
                case 2, 3 -> {
                    if (head[0] > bytes.length - position) throw malformed();
                    yield position + (int) head[0];
                }
                case 4, 5 -> {
                    long items = head[0] * (major == 5 ? 2 : 1);
                    if (items > bytes.length) throw malformed();
                    for (long i = 0; i < items; i++) position = end(position, depth + 1);
                    yield position;
                }
                case 6 -> end(position, depth + 1);
                default -> throw malformed();
            };
        }

        /** {argument, offset past the head}. */
        private long[] argument(int offset) {
            int info = at(offset) & 0x1f;
            if (info < 24) return new long[] {info, offset + 1};
            int size = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw malformed();
            };
            long value = 0;
            for (int i = 0; i < size; i++) value = (value << 8) | at(offset + 1 + i);
            if (value < 0) throw malformed();
            return new long[] {value, offset + 1 + size};
        }

        private int at(int offset) {
            if (offset < 0 || offset >= bytes.length) throw malformed();
            return bytes[offset] & 0xff;
        }

        private static UserExits.Refused malformed() {
            return new UserExits.Refused("an anchor transaction's bytes are not well-formed CBOR");
        }
    }
}
