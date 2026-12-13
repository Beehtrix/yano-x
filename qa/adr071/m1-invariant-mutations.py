#!/usr/bin/env python3
"""ADR-071 M1: each invariant's test must fail when its rule is removed.

For every mutation: apply one source edit, run the named tests, record whether they failed, restore the file. A
mutation whose tests still pass is reported as SURVIVED. Run from the repository root:

    python3 -I qa/adr071/m1-invariant-mutations.py -PyanoVersion=... [other Gradle flags] > m1-invariant-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.

Every I15 comparison (block hash, height, messages root, leaf count) is its own mutation: the certificate test holds
the evidence block and its hash fixed and varies one field of the inclusion proof at a time, so each comparison alone
decides a verdict. The recorded run is m1-invariant-mutations.log.
"""
import pathlib
import subprocess
import sys

CORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/"
CLIENT = "sdk/client/src/main/java/org/yanoproject/x/client/MessageProofVerifier.java"
OUTCOME = "framework/proof-verifier/src/main/java/org/yanoproject/x/framework/proof/OutcomeProofVerifier.java"
ONCHAIN = "sdk/proof-onchain/src/main/java/org/yanoproject/x/proofs/onchain/BlockMessageRootOnChainVerifier.java"
ENTRY_TEST = ":framework:core:test --tests *BlockEntryKernelTest"

MUTATIONS = [
    ("I1", "the kernel no longer refuses an existing entry", CORE + "BlockEntryKernel.java",
     "        if (state.get(key).isPresent()) {\n", "        if (false) {\n", ENTRY_TEST),
    ("I1", "the system-input pipeline writes no entry", CORE + "SystemInputKernel.java",
     "        BlockEntryKernel.write(block, outcomeResult, parentStateRoot, state);\n", "", ENTRY_TEST),
    ("I1", "the effects-only pipeline writes no entry", CORE + "FxBlockApplier.java",
     "            BlockEntryKernel.write(context.block(), outcomeResult, parentStateRoot, state);\n", "", ENTRY_TEST),
    ("I1", "an application write under ~yano/ is no longer refused", CORE + "FxKernel.java",
     "                if (AppChainConsensusProfileCommitment.isReserved(key)) {\n", "                if (false) {\n",
     ENTRY_TEST),
    ("I2", "messagesRoot is not the header's", CORE + "BlockEntryKernel.java",
     "                block.messagesRoot(), block.messages().size(),", "                new byte[32], block.messages().size(),",
     ENTRY_TEST),
    ("I2", "messageCount is not the header's", CORE + "BlockEntryKernel.java",
     "                block.messagesRoot(), block.messages().size(),",
     "                block.messagesRoot(), Math.min(1, block.messages().size()),", ENTRY_TEST),
    ("I2", "outcomesRoot is not the list root", CORE + "OutcomeKernel.java",
     "            return new Result(block.height(), records, OutcomeKeys.outcomesRoot(hashes));",
     "            return new Result(block.height(), records, OutcomeKeys.outcomesRoot(hashes.subList(0, 1)));",
     ENTRY_TEST),
    ("I2", "timestampMs is not the header's", CORE + "BlockEntryKernel.java",
     "outcomes.root(), outcomes.count(), block.timestamp(),", "outcomes.root(), outcomes.count(), block.timestamp() + 1,",
     ENTRY_TEST),
    ("I3", "parentStateRoot is the block's own root so far", CORE + "BlockEntryKernel.java",
     "                Objects.requireNonNull(parentStateRoot, \"parentStateRoot\"));",
     "                state.stateRoot());", ENTRY_TEST),
    ("I3", "the applier passes no parent root", CORE + "FxBlockApplier.java",
     "                    machine, context, candidate, reader, store.observationReader(), baseRoot);",
     "                    machine, context, candidate, reader, store.observationReader(), new byte[32]);", ENTRY_TEST),
    ("I3", "the engine passes no parent root", CORE + "AppChainEngine.java",
     "stateMachine, machineContext, machineState, fxReader, observationReader, baseRoot);",
     "stateMachine, machineContext, machineState, fxReader, observationReader, new byte[32]);",
     ":framework:cardano:integrationTest --tests *BlockEntryProofClusterIntegrationTest"),
    ("I11", "the message verifier takes the key the package names", CLIENT,
     "                    FinalizedBlockMessageRootIndex.blockKey(\n                            bundle.messageInclusionProof().blockHeight()));",
     "                    bundle.blockMessageRootProof().proof().canonicalKey());",
     ":sdk:client:test --tests *MessageProofVerifierEntryTest"),
    ("I11", "the outcome verifier derives the key from the proof's state height", OUTCOME,
     "                FinalizedBlockMessageRootIndex.blockKey(record.height()), proof.entryValue(),",
     "                FinalizedBlockMessageRootIndex.blockKey(proof.stateHeight()), proof.entryValue(),",
     ":framework:proof-verifier:test --tests *OutcomeProofVerifierTest"),
    ("I11", "the on-chain verifier derives another height's key", ONCHAIN,
     "Builtins.integerToByteString(true, 8, height));", "Builtins.integerToByteString(true, 8, height.add(BigInteger.ONE)));",
     ":sdk:proof-onchain:test --tests *BlockMessageRoot*"),
    ("I15", "certificate evidence is accepted for any block", CLIENT,
     "                    && evidenceCoversProvenBlock(bundle.evidence(), bundle);", ";",
     ":sdk:client:test --tests *MessageProofVerifierCertificateTest"),
    ("I15", "the evidence block's hash is not compared", CLIENT,
     "                && Arrays.equals(AppBlockCodec.blockHash(block), inclusion.blockHash())\n", "",
     ":sdk:client:test --tests *MessageProofVerifierCertificateTest"),
    ("I15", "the evidence block's height is not compared", CLIENT,
     "                && block.height() == inclusion.blockHeight()\n", "",
     ":sdk:client:test --tests *MessageProofVerifierCertificateTest"),
    ("I15", "the evidence block's leaf count is not compared", CLIENT,
     "                && block.messages().size() == inclusion.leafCount()\n", "",
     ":sdk:client:test --tests *MessageProofVerifierCertificateTest"),
    ("I15", "the evidence block's messages root is not compared", CLIENT,
     "                && Arrays.equals(block.messagesRoot(), inclusion.messagesRoot());",
     "                ;", ":sdk:client:test --tests *MessageProofVerifierCertificateTest"),
    ("I15", "the portable bundle ignores the certified message count",
     "sdk/client/src/main/java/org/yanoproject/x/client/PortableProofBundle.java",
     "                trustedBlock.messagesRoot(), messageProof.messageId())\n                && messageProof.leafCount() == trustedBlock.messageCount();",
     "                trustedBlock.messagesRoot(), messageProof.messageId());",
     ":sdk:client:test --tests *PortableProofBundleTest"),
]


def main():
    flags = sys.argv[1:]
    results = []
    for invariant, name, path, old, new, tests in MUTATIONS:
        file = pathlib.Path(path)
        source = file.read_text()
        if source.count(old) != 1:
            raise SystemExit(f"{invariant} {name}: the rule matches {source.count(old)} times in {path}")
        file.write_text(source.replace(old, new))
        try:
            command = ["./gradlew", *tests.split(), *flags, "--offline", "-q"]
            run = subprocess.run(command, capture_output=True, text=True)
            failed = run.returncode != 0
            compiled = "Compilation failed" not in run.stderr and "error:" not in run.stderr
        finally:
            file.write_text(source)
        verdict = "KILLED" if failed and compiled else "COMPILE-ERROR" if failed else "SURVIVED"
        results.append((invariant, name, verdict, tests))
        print(f"{invariant:4} {verdict:13} {name}  [{tests}]", flush=True)
    survived = [r for r in results if r[2] != "KILLED"]
    print(f"\n{len(results) - len(survived)} of {len(results)} mutations killed by their tests")


if __name__ == "__main__":
    main()
