package org.yanoproject.x.framework.api.appchain.outcomes;

import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;

import java.util.List;
import java.util.Objects;

/**
 * A composed proof that an outcome record was committed (ADR-059 D14 outcome-proof contract, ADR-071 D2): the record,
 * its Merkle path to the block's outcome list root, the block's entry value (which carries that root and the record
 * count), and a state proof of the entry under a chosen state root, which may be any later root, such as the latest
 * L1-anchored one: entries are never deleted.
 *
 * <p>Every field is untrusted until {@code OutcomeProofVerifier.verifyFor} (in {@code framework/proof-verifier})
 * checks it against the expected source and lookup key and a root the caller trusts. The proof carries no state key:
 * the verifier derives the entry key from the record's height.</p>
 *
 * @param record         the encoded {@link OutcomeRecordV1}
 * @param count          the block's record count, as the entry states it
 * @param merklePath     the record's path, one step per tree level
 * @param entryValue     the encoded entry of the record's block ({@code FinalizedBlockMessageRootIndex.BlockRecord})
 * @param stateHeight    the height of the state root the entry is proved under
 * @param stateRoot      that state root
 * @param stateProofWire the state proof of the record block's entry key with value {@code entryValue} under
 *                       {@code stateRoot}
 */
public record OutcomeProof(byte[] record,
                           int count,
                           List<EffectProofStep> merklePath,
                           byte[] entryValue,
                           long stateHeight,
                           byte[] stateRoot,
                           byte[] stateProofWire) {

    public OutcomeProof {
        record = Objects.requireNonNull(record, "record").clone();
        merklePath = List.copyOf(Objects.requireNonNull(merklePath, "merklePath"));
        entryValue = Objects.requireNonNull(entryValue, "entryValue").clone();
        stateRoot = Objects.requireNonNull(stateRoot, "stateRoot").clone();
        stateProofWire = Objects.requireNonNull(stateProofWire, "stateProofWire").clone();
    }

    @Override public byte[] record() { return record.clone(); }
    @Override public byte[] entryValue() { return entryValue.clone(); }
    @Override public byte[] stateRoot() { return stateRoot.clone(); }
    @Override public byte[] stateProofWire() { return stateProofWire.clone(); }
}
