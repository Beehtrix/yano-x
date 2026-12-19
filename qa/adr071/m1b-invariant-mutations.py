#!/usr/bin/env python3
"""ADR-071 M1b: each rule of the outcome and historical-state on-chain verifiers must fail its tests when removed.

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed or is a declared expected survivor. Run from the repository root:

    python3 -I qa/adr071/m1b-invariant-mutations.py -PyanoVersion=... [other Gradle flags] > m1b-invariant-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.

Three outcome-path mutations are controls that survive by design: the folded root already rejects what each check
rejects. The record hash commits the ordinal and every leaf differs, so blake2b's input order rejects a swapped side, a
path that stops before the top folds to an inner node rather than the root, and an ordinal past the count names no
committed record. The verifier keeps those shape checks so that the paths it accepts are exactly the ones
ListCommitment.proof produces, as the Java verifier does. A pass-through step that carries a sibling is not hash-bound
(the fold ignores the sibling), so that check is a rule with its own test.
The recorded run is m1b-invariant-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

ONCHAIN = "sdk/proof-onchain/src/main/java/org/yanoproject/x/proofs/onchain/"
LIB = ONCHAIN + "BlockEntryOnChainLib.java"
OUTCOME = ONCHAIN + "BlockOutcomeOnChainVerifier.java"
HISTORICAL = ONCHAIN + "HistoricalStateOnChainVerifier.java"
OUTCOME_VALIDATOR = ONCHAIN + "BlockOutcomeAnchorValidator.java"
HISTORICAL_VALIDATOR = ONCHAIN + "HistoricalStateAnchorValidator.java"
T5 = ":sdk:proof-onchain:test --tests *BlockOutcomeOnChainVerifierTest"
T6 = ":sdk:proof-onchain:test --tests *HistoricalStateOnChainVerifierTest"
MESSAGE = ":sdk:proof-onchain:test --tests *BlockMessageRoot*"
ENTRY = ":sdk:proof-onchain:test --tests *EntryDecodingVectorsTest"
ALL = ":sdk:proof-onchain:test --tests *BlockOutcomeOnChainVerifierTest --tests *HistoricalStateOnChainVerifierTest"

MUTATIONS = [
    ("I11", "the entry key is derived from another height", LIB,
     "Builtins.integerToByteString(true, 8, height));",
     "Builtins.integerToByteString(true, 8, height.add(BigInteger.ONE)));", ALL),
    ("I11", "the shared entry key, read by the message-root verifier, is another height's", LIB,
     "Builtins.integerToByteString(true, 8, height));",
     "Builtins.integerToByteString(true, 8, height.add(BigInteger.ONE)));", MESSAGE),
    ("D1", "the decoder reads parentStateRoot from the wrong offset", LIB,
     "Builtins.sliceByteString(timestamp.next() + 2, 32, value), true);",
     "Builtins.sliceByteString(timestamp.next(), 32, value), true);", T6),
    ("D1", "the decoder reads outcomesRoot from the wrong offset", LIB,
     "Builtins.sliceByteString(messageCount.next() + 2, 32, value);",
     "Builtins.sliceByteString(messageCount.next(), 32, value);", T5),
    ("D2", "the decoder accepts an outcome count above 1,048,576", LIB,
     "|| outcomeCount.value().compareTo(BigInteger.valueOf(MAX_OUTCOMES)) > 0) {",
     "|| outcomeCount.value().signum() < 0) {", ENTRY),
    ("D2", "the decoder refuses an outcome count of exactly 1,048,576", LIB,
     "|| outcomeCount.value().compareTo(BigInteger.valueOf(MAX_OUTCOMES)) > 0) {",
     "|| outcomeCount.value().compareTo(BigInteger.valueOf(MAX_OUTCOMES - 1)) > 0) {", ENTRY),
    ("D2", "the decoder accepts a non-zero outcomes root with no outcomes", LIB,
     "        if (outcomeCount.value().signum() == 0\n                && !Builtins.equalsByteString(outcomesRoot,",
     "        if (outcomeCount.value().signum() < 0\n                && !Builtins.equalsByteString(outcomesRoot,", ENTRY),
    ("D1", "the decoder accepts a message count above 10,000", LIB,
     "        if (messageCount.value().compareTo(BigInteger.valueOf(MAX_MESSAGES)) > 0\n",
     "        if (messageCount.value().signum() < 0\n", ENTRY),
    ("D1", "the decoder refuses a message count of exactly 10,000", LIB,
     "        if (messageCount.value().compareTo(BigInteger.valueOf(MAX_MESSAGES)) > 0\n",
     "        if (messageCount.value().compareTo(BigInteger.valueOf(MAX_MESSAGES - 1)) > 0\n", ENTRY),
    ("T5", "the outcome verifier ignores the expected source", OUTCOME,
     "        return Builtins.equalsByteString(claim.source(), expectedSource)\n                && ",
     "        return ", T5),
    ("T5", "the outcome verifier ignores the expected lookup key", OUTCOME,
     "                && Builtins.equalsByteString(claim.lookupKey(), expectedLookupKey)\n", "", T5),
    ("T5", "the list root is not bound to the count (raw root compared)", OUTCOME,
     "Builtins.equalsByteString(bindCount(count, node), entry.outcomesRoot());",
     "Builtins.equalsByteString(node, entry.outcomesRoot());", T5),
    ("T5", "the count is read from the entry's message count", OUTCOME,
     "        long count = entry.outcomeCount().longValue();",
     "        long count = entry.messageCount().longValue();", T5),
    ("T5", "the list root is bound to the effects domain", OUTCOME,
     "            0x79, 0x61, 0x6e, 0x6f, 0x3a, 0x6f, 0x78, 0x3a, 0x6c, 0x69,",
     "            0x79, 0x61, 0x6e, 0x6f, 0x3a, 0x66, 0x78, 0x3a, 0x6c, 0x69,", T5),
    ("T5", "the record hash does not commit the claimed height", OUTCOME,
     "byte[] node = recordHash(claim.height().longValue(), ordinal,",
     "byte[] node = recordHash(claim.height().longValue() + 1, ordinal,", T5),
    ("T5", "control: a path shorter than the tree is accepted (the fold ends below the root)", OUTCOME,
     "return valid && width == 1 && ", "return valid && ", T5),
    ("I11", "the outcome verifier proves the entry of the next height", OUTCOME,
     "!BlockEntryOnChainLib.entryAt(claim.entryProof(), claim.height(), stateRoot)) {",
     "!BlockEntryOnChainLib.entryAt(claim.entryProof(), claim.height().add(BigInteger.ONE), stateRoot)) {", T5),
    ("T5", "control: the step side is not compared (hash order still binds it)", OUTCOME,
     "            if (width < 2 || side != expected\n", "            if (width < 2\n", T5),
    ("T5", "a pass-through step may carry a sibling", OUTCOME,
     "(side == PASS_THROUGH ? siblingLength != 0 : siblingLength != 32)",
     "(side == PASS_THROUGH ? false : siblingLength != 32)", T5),
    ("T5", "control: the ordinal is not bounded by the count (the record hash commits it)", OUTCOME,
     " || ordinal < 0 || ordinal >= count) {", ") {", T5),
    ("D11", "the outcome reference validator reads only v1 datums", OUTCOME_VALIDATOR,
     "MpfAnchorLib.acceptedAnchorState(context,", "MpfAnchorLib.acceptedAnchor(context,", T5),
    ("T6", "the historical verifier derives entry(H) instead of entry(H+1)", HISTORICAL,
     "height.add(BigInteger.ONE), anchoredRoot)) {", "height, anchoredRoot)) {", T6),
    ("T6", "the historical verifier trusts another field than parentStateRoot", HISTORICAL,
     "return entry.valid() ? entry.parentStateRoot() : Builtins.emptyByteString();",
     "return entry.valid() ? entry.messagesRoot() : Builtins.emptyByteString();", T6),
    ("T6", "the state proof is checked against the anchored root", HISTORICAL,
     "                && MpfOnChainVerifier.verifyInclusion(claim.stateProof(), root);",
     "                && MpfOnChainVerifier.verifyInclusion(claim.stateProof(), anchoredRoot);", T6),
    ("T6", "the absence proof is checked against the anchored root", HISTORICAL,
     "                && MpfOnChainVerifier.verifyAbsence(claim.stateProof(), root);",
     "                && MpfOnChainVerifier.verifyAbsence(claim.stateProof(), anchoredRoot);", T6),
    ("T6", "the historical reference validator does not fix the key", HISTORICAL_VALIDATOR,
     "                && Builtins.equalsByteString(claim.stateProof().key(), expectedStateKey)\n", "", T6),
    ("D11", "the historical reference validator reads only v1 datums", HISTORICAL_VALIDATOR,
     "MpfAnchorLib.acceptedAnchorState(context,", "MpfAnchorLib.acceptedAnchor(context,", T6),
]

EXPECTED_SURVIVORS = [
    'control: a path shorter than the tree is accepted (the fold ends below the root)',
    'control: the step side is not compared (hash order still binds it)',
    'control: the ordinal is not bounded by the count (the record hash commits it)',
]


if __name__ == "__main__":
    run(MUTATIONS, EXPECTED_SURVIVORS)
