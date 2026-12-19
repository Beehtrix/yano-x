package org.yanoproject.x.client;

import org.yanoproject.x.proofs.cbor.CborBounds;
import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Tag;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.client.ProofVerifier;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof;
import org.yanoproject.x.proofs.MpfNormalizedProof;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Converts a verified MPF wire proof to the bounded L1 fold representation. */
public final class MpfProofConverter {
    private static final long TAG_BRANCH = 121;
    private static final long TAG_FORK = 122;
    private static final long TAG_LEAF = 123;

    private MpfProofConverter() {
    }

    /** Convert the canonical in-process proof envelope used by typed proof packages. */
    public static MpfNormalizedProof convert(
            StateProof proof) {
        Objects.requireNonNull(proof, "proof");
        var profile = proof.snapshot().identity().profile();
        return convert(new AppChainClient.Proof(
                HexFormat.of().formatHex(proof.canonicalKey()), "",
                HexFormat.of().formatHex(proof.snapshot().stateRoot()),
                HexFormat.of().formatHex(proof.nativeProof()),
                proof.value() == null ? null : HexFormat.of().formatHex(proof.value()),
                null, proof.snapshot().height(), 1, profile.id(),
                profile.backendFamily().name().toLowerCase(java.util.Locale.ROOT),
                profile.commitmentFormatId(),
                HexFormat.of().formatHex(profile.formatFingerprint()),
                HexFormat.of().formatHex(proof.snapshot().identity().genesisId()),
                profile.proofEncodingId(), profile.nativeVersioning(), profile.physicalDelete(),
                0L, AppChainClient.ProofPresence.valueOf(proof.presence().name()), null, null));
    }

    /**
     * Convert a verified MPF inclusion proof wire to its normalized fold form. The asset gateway's runtime relayer
     * repeats this inclusion path in
     * {@code org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs#normalize}
     * (capabilities/asset-gateway-cardano-support), so it needs no SDK client; a change to either must be made to
     * both, and that module's {@code NodeStateProofsTest.nativeProofsNormalizeToTheSdkFolds} checks that they agree.
     */
    public static MpfNormalizedProof convert(AppChainClient.Proof proof) {
        Objects.requireNonNull(proof, "proof");
        if (proof.valueHex() == null) {
            throw new IllegalArgumentException(
                    "proof-gated withdrawal requires an inclusion proof");
        }
        if (proof.committedHeight() == null || proof.committedHeight() < 0) {
            throw new IllegalArgumentException(
                    "proof-gated withdrawal requires a root-fixed committed height");
        }
        if (!ProofVerifier.verifyInternalConsistency(proof)) {
            throw new IllegalArgumentException(
                    "node supplied an invalid MPF inclusion proof");
        }
        byte[] root = hex(proof.stateRootHex(), "state root");
        byte[] key = hex(proof.keyHex(), "key");
        byte[] value = hex(proof.valueHex(), "value");
        byte[] wire = hex(proof.proofWireHex(), "proof wire");
        byte[] path = MpfNormalizedProof.nibbles(
                Blake2bUtil.blake2bHash256(key));

        List<DataItem> decoded;
        try {
            CborBounds.requireWithin(wire);
            decoded = new CborDecoder(
                    new ByteArrayInputStream(wire)).decode();
        } catch (Exception failure) {
            throw new IllegalArgumentException(
                    "invalid MPF proof CBOR", failure);
        }
        if (decoded.size() != 1 || !(decoded.getFirst() instanceof Array steps)) {
            throw new IllegalArgumentException(
                    "MPF proof must contain one step array");
        }
        if (steps.getDataItems().size() > MpfNormalizedProof.MAX_FOLDS) {
            throw new IllegalArgumentException("MPF proof contains too many steps");
        }
        int cursor = 0;
        List<MpfNormalizedProof.FoldStep> forward = new ArrayList<>();
        for (DataItem item : steps.getDataItems()) {
            if (!(item instanceof Array step)) {
                throw new IllegalArgumentException(
                        "MPF proof step must be an array");
            }
            long tag = tag(step);
            int skip = uint(step, 0, "skip");
            int nextCursor = Math.addExact(cursor, Math.addExact(skip, 1));
            if (nextCursor > MpfNormalizedProof.PATH_NIBBLES) {
                throw new IllegalArgumentException(
                        "MPF proof consumes beyond the hashed key path");
            }
            byte[] prefix = java.util.Arrays.copyOfRange(
                    path, cursor, nextCursor - 1);
            int nibble = path[nextCursor - 1] & 0xFF;
            List<byte[]> neighbors;
            byte[] branchValueHash = new byte[0];
            if (tag == TAG_BRANCH) {
                if (step.getDataItems().size() != 2
                        && step.getDataItems().size() != 3) {
                    throw new IllegalArgumentException(
                            "MPF branch step has the wrong shape");
                }
                byte[] joined = bytes(step.getDataItems().get(1), "neighbors");
                if (joined.length != MpfNormalizedProof.HASH_BYTES * 4) {
                    throw new IllegalArgumentException(
                            "MPF branch step requires four 32-byte neighbors");
                }
                neighbors = new ArrayList<>(4);
                for (int i = 0; i < 4; i++) {
                    neighbors.add(java.util.Arrays.copyOfRange(
                            joined,
                            i * MpfNormalizedProof.HASH_BYTES,
                            (i + 1) * MpfNormalizedProof.HASH_BYTES));
                }
                if (step.getDataItems().size() == 3) {
                    branchValueHash = exact(
                            bytes(step.getDataItems().get(2), "branch value hash"),
                            MpfNormalizedProof.HASH_BYTES,
                            "branch value hash");
                }
            } else if (tag == TAG_FORK) {
                if (step.getDataItems().size() != 2
                        || !(step.getDataItems().get(1) instanceof Array neighbor)
                        || tag(neighbor) != TAG_BRANCH
                        || neighbor.getDataItems().size() != 3) {
                    throw new IllegalArgumentException(
                            "MPF fork step has the wrong shape");
                }
                int neighborNibble = uint(neighbor, 0, "fork nibble");
                if (neighborNibble > 15 || neighborNibble == nibble) {
                    throw new IllegalArgumentException(
                            "MPF fork neighbor nibble is invalid");
                }
                byte[] neighborPrefix = bytes(
                        neighbor.getDataItems().get(1), "fork prefix");
                requireNibbles(neighborPrefix, "fork prefix");
                byte[] neighborRoot = exact(
                        bytes(neighbor.getDataItems().get(2), "fork root"),
                        MpfNormalizedProof.HASH_BYTES,
                        "fork root");
                neighbors = MpfNormalizedProof.sparseNeighbors(
                        nibble,
                        neighborNibble,
                        Blake2bUtil.blake2bHash256(
                                concatenate(neighborPrefix, neighborRoot)));
            } else if (tag == TAG_LEAF) {
                neighbors = leafNeighbors(step, nibble, nextCursor);
            } else {
                throw new IllegalArgumentException(
                        "unsupported MPF proof step tag " + tag);
            }
            forward.add(new MpfNormalizedProof.FoldStep(
                    cursor, prefix, nibble, neighbors, branchValueHash));
            cursor = nextCursor;
        }
        List<MpfNormalizedProof.FoldStep> folds = new ArrayList<>(forward);
        Collections.reverse(folds);
        MpfNormalizedProof converted = new MpfNormalizedProof(
                root,
                key,
                value,
                MpfNormalizedProof.encodeLeafSuffix(
                        java.util.Arrays.copyOfRange(
                                path, cursor, MpfNormalizedProof.PATH_NIBBLES)),
                folds,
                proof.committedHeight());
        if (!converted.verify()) {
            throw new IllegalArgumentException(
                    "normalized MPF proof does not reconstruct its state root");
        }
        return converted;
    }

    /** Normalize a root-fixed MPF absence proof for bounded off/on-chain consumers. */
    public static MpfNormalizedNonMembershipProof convertAbsence(AppChainClient.Proof proof) {
        Objects.requireNonNull(proof, "proof");
        if (proof.valueHex() != null || proof.presence() != AppChainClient.ProofPresence.ABSENT) {
            throw new IllegalArgumentException("MPF absence conversion requires a non-membership proof");
        }
        if (proof.committedHeight() == null || proof.committedHeight() < 0) {
            throw new IllegalArgumentException("MPF absence proof requires a root-fixed committed height");
        }
        if (!ProofVerifier.verifyInternalConsistency(proof)) {
            throw new IllegalArgumentException("node supplied an invalid MPF absence proof");
        }
        byte[] root = hex(proof.stateRootHex(), "state root");
        byte[] key = hex(proof.keyHex(), "key");
        byte[] wire = hex(proof.proofWireHex(), "proof wire");
        byte[] pathHash = Blake2bUtil.blake2bHash256(key);
        byte[] path = MpfNormalizedProof.nibbles(pathHash);
        List<DataItem> decoded;
        try {
            CborBounds.requireWithin(wire);
            decoded = new CborDecoder(new ByteArrayInputStream(wire)).decode();
        } catch (Exception failure) {
            throw new IllegalArgumentException("invalid MPF proof CBOR", failure);
        }
        if (decoded.size() != 1 || !(decoded.getFirst() instanceof Array steps)
                || steps.getDataItems().size() > MpfNormalizedProof.MAX_FOLDS + 1) {
            throw new IllegalArgumentException("MPF absence proof has an invalid step array");
        }
        int cursor = 0;
        List<MpfNormalizedProof.FoldStep> forward = new ArrayList<>();
        byte[] conflictingKeyHash = new byte[0];
        byte[] conflictingValueHash = new byte[0];
        byte[] conflictingSuffix = new byte[0];
        for (int index = 0; index < steps.getDataItems().size(); index++) {
            if (!(steps.getDataItems().get(index) instanceof Array step)) {
                throw new IllegalArgumentException("MPF proof step must be an array");
            }
            long kind = tag(step);
            boolean terminal = index == steps.getDataItems().size() - 1;
            // The proof is the one the key would have once inserted. A final Leaf is the leaf that holds the
            // key's place today. A final Fork is the branch that holds it today: the key's path leaves that
            // branch's compressed prefix, which is the shared skip, the neighbor's nibble and the neighbor's prefix.
            if (kind == TAG_FORK && terminal) {
                if (step.getDataItems().size() != 2
                        || !(step.getDataItems().get(1) instanceof Array neighbor)
                        || tag(neighbor) != TAG_BRANCH || neighbor.getDataItems().size() != 3) {
                    throw new IllegalArgumentException("MPF conflicting fork step has the wrong shape");
                }
                int skip = uint(step, 0, "conflicting fork skip");
                int neighborNibble = uint(neighbor, 0, "conflicting fork nibble");
                byte[] neighborPrefix = bytes(neighbor.getDataItems().get(1), "conflicting fork prefix");
                requireNibbles(neighborPrefix, "conflicting fork prefix");
                byte[] merkle = exact(bytes(neighbor.getDataItems().get(2), "conflicting fork root"),
                        32, "conflicting fork root");
                int prefixLength = Math.addExact(Math.addExact(skip, 1), neighborPrefix.length);
                if (neighborNibble > 15 || Math.addExact(cursor, prefixLength) >= MpfNormalizedProof.PATH_NIBBLES
                        || neighborNibble == path[cursor + skip]) {
                    throw new IllegalArgumentException("MPF conflicting fork does not leave the key's path");
                }
                byte[] prefix = new byte[prefixLength];
                System.arraycopy(path, cursor, prefix, 0, skip);
                prefix[skip] = (byte) neighborNibble;
                System.arraycopy(neighborPrefix, 0, prefix, skip + 1, neighborPrefix.length);
                conflictingSuffix = prefix;
                conflictingValueHash = merkle;
                break;
            }
            if (kind == TAG_LEAF && terminal) {
                if (step.getDataItems().size() != 3) {
                    throw new IllegalArgumentException("MPF conflicting leaf step has the wrong shape");
                }
                int common = uint(step, 0, "conflicting leaf skip");
                conflictingKeyHash = exact(bytes(step.getDataItems().get(1),
                        "conflicting key hash"), 32, "conflicting key hash");
                conflictingValueHash = exact(bytes(step.getDataItems().get(2),
                        "conflicting value hash"), 32, "conflicting value hash");
                byte[] conflictingPath = MpfNormalizedProof.nibbles(conflictingKeyHash);
                int observedCommon = 0;
                while (cursor + observedCommon < MpfNormalizedProof.PATH_NIBBLES
                        && path[cursor + observedCommon]
                        == conflictingPath[cursor + observedCommon]) observedCommon++;
                if (common != observedCommon || cursor + common >= MpfNormalizedProof.PATH_NIBBLES) {
                    throw new IllegalArgumentException("MPF conflicting leaf path is inconsistent");
                }
                conflictingSuffix = MpfNormalizedProof.encodeLeafSuffix(
                        java.util.Arrays.copyOfRange(conflictingPath, cursor,
                                MpfNormalizedProof.PATH_NIBBLES));
                break;
            }
            int skip = uint(step, 0, "skip");
            int nextCursor = Math.addExact(cursor, Math.addExact(skip, 1));
            if (nextCursor > MpfNormalizedProof.PATH_NIBBLES) {
                throw new IllegalArgumentException("MPF proof consumes beyond the hashed key path");
            }
            byte[] prefix = java.util.Arrays.copyOfRange(path, cursor, nextCursor - 1);
            int nibble = path[nextCursor - 1] & 0xFF;
            List<byte[]> neighbors;
            byte[] branchValueHash = new byte[0];
            if (kind == TAG_BRANCH) {
                if (step.getDataItems().size() != 2 && step.getDataItems().size() != 3) {
                    throw new IllegalArgumentException("MPF branch step has the wrong shape");
                }
                byte[] joined = bytes(step.getDataItems().get(1), "neighbors");
                if (joined.length != 128) {
                    throw new IllegalArgumentException("MPF branch requires four neighbor hashes");
                }
                neighbors = new ArrayList<>(4);
                for (int i = 0; i < 4; i++) {
                    neighbors.add(java.util.Arrays.copyOfRange(joined, i * 32, (i + 1) * 32));
                }
                if (step.getDataItems().size() == 3) {
                    branchValueHash = exact(bytes(step.getDataItems().get(2),
                            "branch value hash"), 32, "branch value hash");
                }
            } else if (kind == TAG_FORK) {
                if (step.getDataItems().size() != 2
                        || !(step.getDataItems().get(1) instanceof Array neighbor)
                        || tag(neighbor) != TAG_BRANCH || neighbor.getDataItems().size() != 3) {
                    throw new IllegalArgumentException("MPF fork step has the wrong shape");
                }
                int neighborNibble = uint(neighbor, 0, "fork nibble");
                if (neighborNibble > 15 || neighborNibble == nibble) {
                    throw new IllegalArgumentException("MPF fork neighbor nibble is invalid");
                }
                byte[] neighborPrefix = bytes(neighbor.getDataItems().get(1), "fork prefix");
                requireNibbles(neighborPrefix, "fork prefix");
                byte[] neighborRoot = exact(bytes(neighbor.getDataItems().get(2),
                        "fork root"), 32, "fork root");
                neighbors = MpfNormalizedProof.sparseNeighbors(nibble, neighborNibble,
                        Blake2bUtil.blake2bHash256(concatenate(neighborPrefix, neighborRoot)));
            } else if (kind == TAG_LEAF) {
                neighbors = leafNeighbors(step, nibble, nextCursor);
            } else {
                throw new IllegalArgumentException("unsupported MPF absence step tag " + kind);
            }
            forward.add(new MpfNormalizedProof.FoldStep(
                    cursor, prefix, nibble, neighbors, branchValueHash));
            cursor = nextCursor;
        }
        List<MpfNormalizedProof.FoldStep> folds = new ArrayList<>(forward);
        Collections.reverse(folds);
        MpfNormalizedNonMembershipProof converted = new MpfNormalizedNonMembershipProof(
                root, key, cursor, conflictingSuffix, conflictingKeyHash,
                conflictingValueHash, folds, proof.committedHeight());
        if (!converted.verify()) {
            throw new IllegalArgumentException("normalized MPF absence proof does not reconstruct its state root");
        }
        return converted;
    }

    /**
     * A {@code Leaf} step on the path: the branch's only other child is that leaf, as in the Aiken library's
     * canonical proofs.
     */
    private static List<byte[]> leafNeighbors(Array step, int nibble, int nextCursor) {
        if (step.getDataItems().size() != 3) {
            throw new IllegalArgumentException("MPF leaf step has the wrong shape");
        }
        byte[] keyHash = exact(bytes(step.getDataItems().get(1), "leaf key hash"),
                MpfNormalizedProof.HASH_BYTES, "leaf key hash");
        byte[] valueHash = exact(bytes(step.getDataItems().get(2), "leaf value hash"),
                MpfNormalizedProof.HASH_BYTES, "leaf value hash");
        byte[] neighborPath = MpfNormalizedProof.nibbles(keyHash);
        int neighborNibble = neighborPath[nextCursor - 1] & 0xFF;
        if (neighborNibble == nibble) {
            throw new IllegalArgumentException("MPF leaf neighbor nibble is invalid");
        }
        byte[] leaf = MpfNormalizedProof.commitLeaf(
                MpfNormalizedProof.encodeLeafSuffix(java.util.Arrays.copyOfRange(
                        neighborPath, nextCursor, MpfNormalizedProof.PATH_NIBBLES)),
                valueHash);
        return MpfNormalizedProof.sparseNeighbors(nibble, neighborNibble, leaf);
    }

    private static long tag(Array value) {
        Tag tag = value.getTag();
        return tag == null ? TAG_BRANCH : tag.getValue();
    }

    private static int uint(Array value, int index, String field) {
        if (index >= value.getDataItems().size()
                || !(value.getDataItems().get(index)
                instanceof UnsignedInteger integer)) {
            throw new IllegalArgumentException(
                    "MPF " + field + " must be an unsigned integer");
        }
        try {
            return integer.getValue().intValueExact();
        } catch (ArithmeticException failure) {
            throw new IllegalArgumentException(
                    "MPF " + field + " exceeds integer range", failure);
        }
    }

    private static byte[] bytes(DataItem value, String field) {
        if (!(value instanceof ByteString bytes)) {
            throw new IllegalArgumentException(
                    "MPF " + field + " must be bytes");
        }
        return bytes.getBytes();
    }

    private static byte[] hex(String value, String field) {
        try {
            return HexFormat.of().parseHex(
                    Objects.requireNonNull(value, field));
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException(
                    "MPF " + field + " is not canonical hexadecimal", failure);
        }
    }

    private static byte[] exact(
            byte[] value,
            int length,
            String field
    ) {
        if (value.length != length) {
            throw new IllegalArgumentException(
                    "MPF " + field + " must contain " + length + " bytes");
        }
        return value;
    }

    private static void requireNibbles(byte[] value, String field) {
        for (byte nibble : value) {
            if ((nibble & 0xFF) > 15) {
                throw new IllegalArgumentException(
                        "MPF " + field + " contains a value outside 0-15");
            }
        }
    }

    private static byte[] concatenate(byte[] left, byte[] right) {
        ByteArrayOutputStream output =
                new ByteArrayOutputStream(left.length + right.length);
        output.writeBytes(left);
        output.writeBytes(right);
        return output.toByteArray();
    }
}
