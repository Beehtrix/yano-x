package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;

import java.util.List;
import java.util.Objects;

/**
 * A composed proof that an outcome record was committed (ADR-059 D14 outcome-proof contract): the record, its Merkle
 * path to the block's outcome list root, the {@code ~ox/root/<height>} leaf value, and a state proof of that leaf
 * under a chosen state root, which may be any later root that still holds the leaf, such as the latest L1-anchored
 * one.
 *
 * <p>Every field is untrusted until {@code OutcomeProofVerifier.verifyFor} (in {@code framework/proof-verifier})
 * checks it against the expected source and lookup key and a root the caller trusts.</p>
 *
 * @param record         the encoded {@link OutcomeRecordV1}
 * @param count          the block's record count, as the leaf states it
 * @param merklePath     the record's path, one step per tree level
 * @param rootValue      the encoded {@link OutcomeRootV1}: the leaf value
 * @param stateKey       {@code ~ox/root/<height>}
 * @param stateHeight    the height of the state root the leaf is proved under
 * @param stateRoot      that state root
 * @param stateProofWire the state proof of {@code stateKey} with value {@code rootValue} under {@code stateRoot}
 */
public record OutcomeProof(byte[] record,
                           int count,
                           List<EffectProofStep> merklePath,
                           byte[] rootValue,
                           byte[] stateKey,
                           long stateHeight,
                           byte[] stateRoot,
                           byte[] stateProofWire) {

    public OutcomeProof {
        record = Objects.requireNonNull(record, "record").clone();
        merklePath = List.copyOf(Objects.requireNonNull(merklePath, "merklePath"));
        rootValue = Objects.requireNonNull(rootValue, "rootValue").clone();
        stateKey = Objects.requireNonNull(stateKey, "stateKey").clone();
        stateRoot = Objects.requireNonNull(stateRoot, "stateRoot").clone();
        stateProofWire = Objects.requireNonNull(stateProofWire, "stateProofWire").clone();
    }

    @Override public byte[] record() { return record.clone(); }
    @Override public byte[] rootValue() { return rootValue.clone(); }
    @Override public byte[] stateKey() { return stateKey.clone(); }
    @Override public byte[] stateRoot() { return stateRoot.clone(); }
    @Override public byte[] stateProofWire() { return stateProofWire.clone(); }
}
